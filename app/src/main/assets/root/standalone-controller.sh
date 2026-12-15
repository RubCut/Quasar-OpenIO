#!/system/bin/sh
# Explicit process stop with a detached watchdog. No package state changes:
# package settings and Android service restart policy remain unchanged.
set -eu
STATE=/data/local/tmp/openio-sdk-watchdog
SDK=com.yandex.io.sdk
OWNER=quasar.rubcut.openio
SELF=$0
bounded() ( exec 9>&-; seconds=$1; shift; timeout -s KILL "$seconds" "$@"; )
born() {
    [ -r "/proc/$1/stat" ] || return 1
    bounded 2 sed 's/^.*) //' "/proc/$1/stat" | awk '{print $20}'
}
owner_live() {
    [ "$(born "$1")" = "$2" ] &&
        [ "$(bounded 2 tr '\000' '\n' < "/proc/$1/cmdline" | head -n 1)" = "$OWNER" ]
}
lock() {
    exec 9>>"$STATE/operation.lock"
    attempt=0
    until flock -n 0 0<&9; do
        attempt=$((attempt + 1)); [ "$attempt" -lt 100 ] || return 1
        sleep 0.1
    done
}
write_value() {
    temporary=$(mktemp "$STATE/$1.XXXXXX")
    printf '%s\n' "$2" > "$temporary"
    mv "$temporary" "$STATE/$1"
}
restore() {
    rm -f "$STATE/owner" "$STATE/guard"
}
guard_live() {
    [ -f "$STATE/guard" ] || return 1
    recorded=$(cat "$STATE/guard")
    [ "$(born "${recorded%:*}")" = "${recorded#*:}" ] &&
        bounded 2 tr '\000' '\n' < "/proc/${recorded%:*}/cmdline" | grep -Fxq "$SELF"
}
watch_current() {
    [ "$(cat "$STATE/owner" 2>/dev/null)" = "$watched_pid:$watched_born" ] &&
        [ "$(cat "$STATE/guard" 2>/dev/null)" = "$watch_identity" ]
}
stop_processes() {
    for target in $(pidof "$SDK" 2>/dev/null || true); do
        stamp=$(born "$target") || continue
        name=$(bounded 2 tr '\000' '\n' < "/proc/$target/cmdline" | head -n 1)
        [ "$name" = "$SDK" ] && [ "$(born "$target")" = "$stamp" ] || continue
        # A process can disappear between verification and kill.
        bounded 2 kill -KILL "$target" || [ ! -d "/proc/$target" ] || return 1
    done
}
watch() {
    watched_pid=$1; watched_born=$2
    watch_identity="$$:$(born "$$")"
    exec </dev/null >/dev/null 2>&1
    while owner_live "$watched_pid" "$watched_born"; do
        lock
        watch_current || exit 0
        # Recheck the request under the same lock as release. A stale guard
        # cannot kill the process after the user has pressed Start.
        stop_processes || true
        flock -u 0 0<&9
        exec 9>&-
        sleep 0.1
    done
    lock
    watch_current || exit 0
    # A bound capture service normally exits on binder death. Terminate only
    # this app's named capture process before stock may reacquire the input.
    for capture in $(pidof "$OWNER:microphone" 2>/dev/null || true); do
        bounded 2 kill -KILL "$capture" || true
    done
    # The independent HAL watchdog restores on its thirty-second lease expiry.
    attempt=0
    while [ -f /data/vendor/openio-mic-trial/phase ]; do
        phase=$(cat /data/vendor/openio-mic-trial/phase)
        case "$phase" in restored|prepared|rollback-failed) break;; esac
        attempt=$((attempt + 1)); [ "$attempt" -lt 60 ] || break
        # Permit a replacement OpenIO owner or explicit Start during recovery.
        stop_processes || true
        flock -u 0 0<&9
        exec 9>&-
        sleep 1
        lock
        watch_current || exit 0
    done
    restore
    bounded 10 cmd activity start-foreground-service --user 0 \
        -n "$SDK/com.yandex.devices.io.service.common.YandexIoBindableService" \
        -a ru.yandex.quasar.io.sdk.START_QUASAR_DAEMONS || true
}
main() {
    [ "$(id -u)" = 0 ] || return 1
    [ ! -L "$STATE" ] || return 1
    if [ ! -e "$STATE" ]; then mkdir "$STATE"; chmod 0700 "$STATE"; fi
    [ -d "$STATE" ] && [ "$(stat -c '%u:%a' "$STATE")" = 0:700 ] || return 1
    if [ "$1" = watch ]; then watch "$2" "$3"; return; fi
    lock
    case "$1" in
        acquire)
            pid=$2
            case "$pid" in ''|*[!0-9]*) return 1;; esac
            stamp=$(born "$pid")
            owner_live "$pid" "$stamp" || return 1
            if [ -f "$STATE/owner" ]; then
                previous=$(cat "$STATE/owner")
                if [ "$previous" != "$pid:$stamp" ]; then
                    old_pid=${previous%:*}; old_born=${previous#*:}
                    if owner_live "$old_pid" "$old_born"; then return 1; fi
                    restore || return 1
                fi
            fi
            write_value owner "$pid:$stamp"
            if ! guard_live; then
                nohup /system/bin/sh "$SELF" watch "$pid" "$stamp" </dev/null >/dev/null 2>&1 9>&- &
                guard=$!
                write_value guard "$guard:$(born "$guard")"
            fi
            stop_processes || { restore; return 1; }
            attempt=0
            while pidof "$SDK" >/dev/null 2>&1; do
                stop_processes || return 1
                attempt=$((attempt + 1)); [ "$attempt" -lt 30 ] || { restore; return 1; }
                sleep 0.1
            done
            echo 'STANDALONE guard=1';;
        status)
            [ -f "$STATE/owner" ] && [ -f "$STATE/guard" ] || { echo RELEASED; return; }
            owner=$(cat "$STATE/owner"); guard=$(cat "$STATE/guard")
            if owner_live "${owner%:*}" "${owner#*:}" &&
                    guard_live; then
                echo "STANDALONE guard=1 owner=${owner%:*} watch=$guard"
            else echo RELEASED; fi;;
        release) restore; echo RELEASED;;
        *) return 1;;
    esac
}
main "$@"
