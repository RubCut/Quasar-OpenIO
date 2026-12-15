#!/system/bin/sh
# Reversible OpenIO runtime route: exact vendor file binds, existing init context.
# No system/audioserver unmount, root/SELinux/init configuration changes.
set -eu

TASK_BASE=/data/vendor/openio-mic-trial
PRIMARY=/vendor/lib/hw/audio.primary.amlogic.so
EFFECT=/vendor/lib/soundfx/libyandexvqe.so
POLICY=/vendor/etc/audio_policy_configuration.xml
LEASE_SECONDS=120
ACTIVE_LEASE_SECONDS=30
MAX_SECONDS=2147483647
LOCK_ATTEMPTS=300
ROLLBACK_LOCK_ATTEMPTS=1500

fail() { echo "openio-mic-trial: $*" >&2; return 1; }
# Close lock descriptors in children: a killed controller cannot leave a lock
# owned by its command. SIGKILL timeout also bounds commands ignoring TERM.
bounded() (
    seconds=$1; shift
    exec 8>&- 9>&-
    timeout -s KILL "$seconds" "$@"
)
uptime_seconds() { bounded 2 cut -d . -f 1 /proc/uptime; }
decimal_seconds() {
    case "$1" in ''|*[!0-9]*|0[0-9]*) return 1;; esac
    [ "${#1}" -le 9 ]
}
clock_value() (
    value=$(uptime_seconds) || return 1
    decimal_seconds "$value" || return 1
    printf '%s\n' "$value"
)
valid_token() {
    case "$1" in ''|*[!0123456789abcdef]*) return 1;; esac
    [ "${#1}" = 32 ]
}
phase() { bounded 2 cat "$TASK_BASE/phase"; }
generation() { bounded 2 cat "$TASK_BASE/trial.lock/generation"; }
write_atomic() (
    # Unique inode per writer; never expose an inode still open by another writer.
    temporary=$(bounded 3 mktemp "$1.tmp.XXXXXX") || return 1
    if ! printf '%s\n' "$2" > "$temporary"; then
        bounded 3 rm -f "$temporary" || true
        return 1
    fi
    if ! bounded 3 mv -f "$temporary" "$1"; then
        bounded 3 rm -f "$temporary" || true
        return 1
    fi
)
root_check() { [ "$(bounded 2 id -u)" = 0 ] || fail 'root required'; }
init_check() (
    root_check || return 1
    # Preserve extra newlines; allow only the command's single final newline.
    init_context=$(bounded 2 id -Z && printf '.') || return 1
    init_context=${init_context%.}
    init_context=${init_context%"
"}
    init_context=${init_context#context=}
    [ "$init_context" = 'u:r:init:s0' ] || { fail 'service actions require existing init context'; return 1; }
    trial_ns=$(bounded 2 readlink /proc/self/ns/mnt) || return 1
    init_ns=$(bounded 2 readlink /proc/1/ns/mnt) || return 1
    [ "$trial_ns" = "$init_ns" ] || fail 'init mount namespace mismatch'
)
audio_process_check() (
    process=$1; expected_domain=$2
    pid=$(bounded 2 pidof "$process") || { fail "audio process unavailable: $process"; return 1; }
    case "$pid" in
        ''|0|*[!0-9]*) fail "expected one audio process: $process ($pid)"; return 1;;
    esac
    # This kernel terminates attr/current with NUL; other kernels use a newline.
    domain=$(bounded 2 tr -d '\000' < "/proc/$pid/attr/current") || {
        fail "cannot read audio process domain: $process ($pid)"; return 1;
    }
    [ "$domain" = "$expected_domain" ] || {
        fail "unexpected audio process domain: $process ($pid): $domain"; return 1;
    }
    current_pid=$(bounded 2 pidof "$process") || return 1
    [ "$current_pid" = "$pid" ] || {
        fail "audio process changed during readiness check: $process"; return 1;
    }
)
audio_services_check() (
    for service in audioserver vendor.audio-hal-2-0; do
        state=$(bounded 1 getprop "init.svc.$service") || {
            fail "cannot read init audio service state: $service"; return 1;
        }
        [ "$state" = running ] || {
            fail "init audio service is not running: $service"; return 1;
        }
    done
    audio_process_check audioserver u:r:audioserver:s0 || return 1
    audio_process_check android.hardware.audio@2.0-service u:r:hal_audio_default:s0
)
audioserver_mount_check() (
    # A working process/hash does not prove the next init exec can transition.
    # Use the longest path-component match: a per-file bind overrides its parent.
    covering=$(bounded 2 awk -v target=/system/bin/audioserver '
        $5 == "/" || $5 == target || index(target, $5 "/") == 1 {
            width=length($5)
            if (width > longest) {
                longest=width; mountpoint=$5; options=$6; matches=1
            } else if (width == longest) matches++
        }
        END {
            if (longest == 0 || matches != 1 || options == "") exit 1
            print mountpoint " " options
        }' /proc/1/mountinfo) || {
        fail 'cannot determine audioserver executable mount'; return 1;
    }
    case ",${covering##* }," in
        *,nosuid,*) fail "audioserver executable mount suppresses domain transition: $covering"; return 1;;
    esac
)
audio_readiness() (
    # Read-only, independent of any stage, journal, locks or cleanup traps.
    init_check || return 1
    audioserver_mount_check || return 1
    audio_services_check || return 1
    binder_check media.audio_policy || return 1
    binder_check media.audio_flinger
)
acquire_lock() {
    # Android mksh marks `exec N>>file` N>2 CLOEXEC; N>&N does not clear it.
    # dup N to command stdin (a different fd) for toybox flock. The shell's
    # original N retains the same open file description, hence the lock, after
    # flock exits. Never reopen the path here: that would lock a different OFD.
    local attempt=0
    while ! flock -n 0 0<&"$1"; do
        attempt=$((attempt + 1))
        [ "$attempt" -lt "$2" ] || { fail 'lock wait timed out'; return 1; }
        sleep 0.1 || return 1
    done
}
with_lock() (
    exec 9>>"$TASK_BASE/operation.lock" || return 1
    acquire_lock 9 "$LOCK_ATTEMPTS" || return 1
    "$@"
)
same_generation() (
    current=$(generation) || return 1
    [ "$current" = "$1" ]
)
trial_live() (
    same_generation "$1" || return 1
    current=$(bounded 2 cat "$TASK_BASE/token") || return 1
    [ "$current" = "$1" ] || return 1
    [ ! -e "$TASK_BASE/cancel.$1" ] && [ ! -L "$TASK_BASE/cancel.$1" ] || return 1
    state=$(phase) || return 1
    case "$state" in prepared|stopping|starting|active) return 0;; esac
    return 1
)
live_action() (
    expected=$1; shift
    trial_live "$expected" || return 1
    result=0
    "$@" || result=1
    # Cancellation is published without waiting for this lock. A completed
    # blocking action must never be followed by another action from this apply.
    trial_live "$expected" || return 1
    return "$result"
)
trial_step() { with_lock live_action "$@"; }
restore_action() (
    expected=$1; shift
    same_generation "$expected" || return 1
    "$@"
)
audio_step() (
    mode=$1; expected=$2; shift 2
    case "$mode" in
        apply) trial_step "$expected" bounded 3 "$@";;
        restore) with_lock restore_action "$expected" bounded 3 "$@";;
        *) return 1;;
    esac
)
audio_guard() {
    case "$1" in
        apply) with_lock trial_live "$2";;
        restore) with_lock same_generation "$2";;
        *) return 1;;
    esac
}
prepare_audio() (
    audio_guard "$1" "$2" || return 1
    prepare_audioserver || return 1
    audio_guard "$1" "$2"
)
wait_property() (
    began_wait=$(clock_value) || return 1
    attempts=0
    while :; do
        audio_guard "$3" "$4" || return 1
        property=$(bounded 1 getprop "$1") || return 1
        if [ "$property" = "$2" ]; then audio_guard "$3" "$4"; return $?; fi
        now_wait=$(clock_value) || return 1
        [ "$now_wait" -ge "$began_wait" ] && [ $((now_wait - began_wait)) -lt 8 ] || return 1
        attempts=$((attempts + 1))
        [ "$attempts" -lt 40 ] || return 1
        sleep 0.2 || return 1
    done
)
stop_audio() {
    audio_step "$1" "$2" setprop ctl.stop audioserver || return 1
    wait_property init.svc.audioserver stopped "$1" "$2" || return 1
    audio_step "$1" "$2" setprop ctl.stop vendor.audio-hal-2-0 || return 1
    wait_property init.svc.vendor.audio-hal-2-0 stopped "$1" "$2"
}
binder_check() (
    [ "$#" = 1 ] || { fail 'one audio Binder service required'; return 1; }
    case "$1" in
        media.audio_policy|media.audio_flinger) ;;
        *) fail 'Binder service outside audio whitelist'; return 1;;
    esac
    # Init cannot see these services on this firmware. Only read-only queries
    # enter the parent-verified root shell domain; service actions stay in init.
    # Sentinel preserves extra output/newlines for exact identity/result checks.
    reply=$(bounded 3 su -Z u:r:shell:s0 -c "id -u && id -Z && service check $1" && printf '.') || {
        fail "shell-domain Binder query failed: $1"; return 1;
    }
    case "$reply" in
        "0
u:r:shell:s0
Service $1: found
."|"0
context=u:r:shell:s0
Service $1: found
.") return 0;;
        *) fail "Binder unavailable or unexpected shell identity/output: $1"; return 1;;
    esac
)
start_audio() (
    prepare_audio "$1" "$2" || return 1
    audioserver_mount_check || return 1
    audio_step "$1" "$2" setprop ctl.start vendor.audio-hal-2-0 || return 1
    wait_property init.svc.vendor.audio-hal-2-0 running "$1" "$2" || return 1
    audio_step "$1" "$2" setprop ctl.start audioserver || return 1
    wait_property init.svc.audioserver running "$1" "$2" || return 1
    began_wait=$(clock_value) || return 1
    attempts=0
    while :; do
        audio_guard "$1" "$2" || return 1
        if audioserver_mount_check && audio_services_check && binder_check media.audio_policy && binder_check media.audio_flinger; then
            audio_guard "$1" "$2"; return $?
        fi
        now_wait=$(clock_value) || return 1
        [ "$now_wait" -ge "$began_wait" ] && [ $((now_wait - began_wait)) -lt 6 ] || return 1
        attempts=$((attempts + 1))
        [ "$attempts" -lt 25 ] || return 1
        sleep 0.2 || return 1
    done
)
is_mount() { bounded 2 awk -v target="$1" '$5 == target { found=1 } END { if (found) exit 0; exit 1 }' /proc/self/mountinfo; }
is_readonly_mount() {
    bounded 2 awk -v target="$1" '$5 == target { found=1; if ($6 !~ /(^|,)ro(,|$)/ || $6 ~ /(^|,)rw(,|$)/) bad=1 } END { if (found && bad == 0) exit 0; exit 1 }' /proc/self/mountinfo
}
check_mount_utility() (
    metadata=$(bounded 2 stat -c '%u:%a:%s' /vendor/xbin/busybox) || return 1
    # Root-owned, executable by root, no group/other write, exact byte size.
    case "$metadata" in
        0:[1357][0145][0145]:1133688|0:[0-7][1357][0145][0145]:1133688) ;;
        *) fail 'mount utility owner/mode/size mismatch'; return 1;;
    esac
    utility_hash=$(bounded 10 sha256sum /vendor/xbin/busybox) || return 1
    [ "$utility_hash" = '117df13e2627253ac88f9198032fff5ae9be18fbf0e54128bec1987a6efb3242  /vendor/xbin/busybox' ] || {
        fail 'mount utility hash mismatch'; return 1;
    }
)
same_inode() (
    target_inode=$(bounded 2 stat -c '%d:%i' "$1") || return 1
    source_inode=$(bounded 2 stat -c '%d:%i' "$2") || return 1
    [ "$target_inode" = "$source_inode" ]
)
# Resolve the most specific mount covering /system/bin/audioserver. Return the
# complete /proc/1/mountinfo row so field checks cannot confuse options/fstype.
audioserver_mount_line() {
    bounded 2 awk -v target=/system/bin/audioserver '
        $5 == "/" || $5 == target || index(target, $5 "/") == 1 {
            width=length($5)
            if (width > longest) { longest=width; line=$0; matches=1 }
            else if (width == longest) matches++
        }
        END {
            if (longest == 0 || matches != 1 || line == "") exit 1
            print line
        }' /proc/1/mountinfo
}
# Make the next init exec of audioserver able to transition to its own domain.
# The StationBreak RAM copy of /system/bin is nosuid; bind only the verified
# original executable from the read-only root filesystem, never touch /system.
prepare_audioserver() (
    init_check || return 1
    covering=$(audioserver_mount_line) || {
        fail 'cannot determine audioserver executable mount'; return 1;
    }
    set -- $covering
    # mountpoint=$5, mount options=$6, separator=$7, fstype=$8, source=$9.
    case ",${6:-}," in
        *,nosuid,*)
            [ "${5:-}" = /system/bin ] || { fail 'unsupported nosuid audioserver mount'; return 1; }
            [ "${7:-}" = - ] && [ "${8:-}" = tmpfs ] && [ "${9:-}" = tmpfs ] || {
                fail 'unexpected audioserver RAM shadow'; return 1;
            };;
        *)
            audioserver_mount_check || return 1
            return 0;;
    esac
    [ "$(bounded 2 getprop ro.build.version.incremental)" = 5000000921 ] || { fail 'firmware mismatch'; return 1; }
    [ "$(bounded 2 getprop ro.product.device)" = yandexstation_2 ] || { fail 'device mismatch'; return 1; }
    view=$(bounded 3 mktemp -d /dev/openio-stock-root.XXXXXX) || {
        fail 'cannot create root view directory'; return 1;
    }
    mounted=0
    trap 'if [ "$mounted" = 1 ]; then bounded 5 umount "$view" || true; fi; bounded 3 rmdir "$view" || true' EXIT
    # A nonrecursive view of / excludes the RAM mount on /system/bin.
    bounded 5 mount -o bind / "$view" || { fail 'cannot bind read-only root view'; return 1; }
    mounted=1
    stock=$view/system/bin/audioserver
    [ -f "$stock" ] && [ ! -L "$stock" ] || { fail 'stock executable missing'; return 1; }
    digest=$(bounded 5 sha256sum "$stock") || return 1
    [ "${digest%% *}" = 0fa9e61d9d30b6179aaea103a0963d5574dbe138371dfc0c082cf6ca10d23c23 ] || {
        fail 'stock executable hash mismatch'; return 1;
    }
    [ "$(bounded 2 stat -c '%u:%a' "$stock")" = 0:755 ] || { fail 'stock executable metadata mismatch'; return 1; }
    bounded 2 ls -Z "$stock" | grep -Fq 'u:object_r:audioserver_exec:s0' || {
        fail 'stock executable label mismatch'; return 1;
    }
    bounded 5 mount -o bind "$stock" /system/bin/audioserver || { fail 'cannot bind stock audioserver'; return 1; }
    audioserver_mount_check || return 1
    is_readonly_mount /system/bin/audioserver || { fail 'stock audioserver bind is not read-only'; return 1; }
    [ "$(bounded 2 stat -c '%d:%i' /system/bin/audioserver)" = "$(bounded 2 stat -c '%d:%i' "$stock")" ] || {
        fail 'stock audioserver bind inode mismatch'; return 1;
    }
    bounded 2 ls -Z /system/bin/audioserver | grep -Fq 'u:object_r:audioserver_exec:s0' || {
        fail 'audioserver bind label mismatch'; return 1;
    }
)
own_mount() { is_mount "$1" && same_inode "$1" "$2"; }
assert_unmounted() {
    local status=0
    is_mount "$1" || status=$?
    [ "$status" = 1 ] || { fail "target mounted or mountinfo unavailable: $1"; return 1; }
}
mount_pair() {
    case "$1:$2" in
        "$PRIMARY:$TASK_BASE/audio.primary.proxy.so"|"$EFFECT:$TASK_BASE/libyandexvqe.proxy.so"|"$POLICY:$TASK_BASE/audio_policy_configuration.proxy.xml") return 0;;
    esac
    fail 'target/source outside trial mount whitelist'
}
bind_file() {
    mount_pair "$1" "$2" || return 1
    assert_unmounted "$1" || return 1
    bounded 5 mount -o bind "$2" "$1" || return 1
    if [ "$#" = 3 ]; then trial_live "$3" || return 1; fi
    bounded 5 /vendor/xbin/busybox mount -o remount,bind,ro "$1" || return 1
    if [ "$#" = 3 ]; then trial_live "$3" || return 1; fi
    own_mount "$1" "$2" && is_readonly_mount "$1" || fail "bind verification failed: $1"
}
remove_own_mount() (
    mount_pair "$1" "$2" || return 1
    status=0
    is_mount "$1" || status=$?
    case "$status" in
        0) own_mount "$1" "$2" || { fail "foreign mount; refusing unmount: $1"; return 1; }
           bounded 5 umount "$1";;
        1) return 0;;
        *) fail "cannot inspect mount: $1";;
    esac
)
check_stage() (
    root_check || return 1
    [ "$(bounded 2 getprop ro.build.version.incremental)" = 5000000921 ] || { fail 'firmware mismatch'; return 1; }
    [ "$(bounded 2 getprop ro.build.version.sdk)" = 28 ] || { fail 'API mismatch'; return 1; }
    [ "$(bounded 2 getprop ro.product.device)" = yandexstation_2 ] || { fail 'device mismatch'; return 1; }
    [ "$(bounded 2 stat -c '%u' "$TASK_BASE")" = 0 ] || { fail 'stage must be root-owned'; return 1; }
    [ ! -L "$TASK_BASE" ] || { fail 'stage cannot be a symlink'; return 1; }
    (cd "$TASK_BASE" && bounded 10 sha256sum -c staged.sha256) || return 1
    bounded 10 sha256sum -c "$TASK_BASE/stock-targets.sha256" || return 1
    check_mount_utility || return 1
    effect=$(bounded 2 cat "$TASK_BASE/effect-proxy") || return 1
    case "$effect" in 0|1) ;; *) fail 'invalid effect-proxy flag'; return 1;; esac
    assert_unmounted "$PRIMARY" || return 1
    assert_unmounted "$POLICY" || return 1
    assert_unmounted "$EFFECT"
)
# A reboot removes runtime binds even if the previous Binder readiness check
# failed, leaving active/stopping/starting/rolling-back/rollback-failed stale.
# Reconcile that journal only after proving the live services use stock.
# This path must never stop/restart an already recovered audio stack.
recover_stock() (
    init_check || return 1
    expected=$(generation) || return 1
    valid_token "$expected" || return 1
    exec 8>>"$TASK_BASE/restore.lock" || return 1
    acquire_lock 8 "$ROLLBACK_LOCK_ATTEMPTS" || return 1
    exec 9>>"$TASK_BASE/operation.lock" || return 1
    acquire_lock 9 "$LOCK_ATTEMPTS" || return 1
    same_generation "$expected" || return 1
    state=$(phase) || return 1
    case "$state" in
        rollback-failed|active|stopping|starting|rolling-back|accepted|prepared) ;;
        *) return 1;;
    esac
    check_stage || return 1
    # A reboot leaves the previous boot's lease file behind. The live services
    # below are proven stock, so the file is stale metadata; reject only unsafe
    # non-regular/symlink entries and archive the whole stage afterwards.
    if [ -e "$TASK_BASE/source.lease" ] || [ -L "$TASK_BASE/source.lease" ]; then
        [ -f "$TASK_BASE/source.lease" ] && [ ! -L "$TASK_BASE/source.lease" ] || return 1
    fi
    audio_services_check || return 1
    for process in audioserver android.hardware.audio@2.0-service; do
        pid=$(bounded 2 pidof "$process") || return 1
        case "$pid" in ''|*[!0-9]*) return 1;; esac
        [ -r "/proc/$pid/maps" ] && [ -r "/proc/$pid/mountinfo" ] || return 1
        if bounded 2 grep -F "$TASK_BASE/" "/proc/$pid/maps"; then
            fail 'audio service still has staged code loaded'; return 1
        else
            [ "$?" = 1 ] || return 1
        fi
        for target in "$PRIMARY" "$EFFECT" "$POLICY"; do
            bounded 2 awk -v target="$target" '$5 == target { found=1 } END { if (found) exit 1; exit 0 }' "/proc/$pid/mountinfo" || return 1
        done
    done
    binder_check media.audio_policy && binder_check media.audio_flinger || return 1
    # Rollback publishes cancel.<generation> before taking either lock, so a
    # concurrent mkdir EEXIST is acceptable only for a real non-symlink dir.
    if ! bounded 3 mkdir "$TASK_BASE/cancel.$expected" 2>/dev/null; then
        [ -d "$TASK_BASE/cancel.$expected" ] && [ ! -L "$TASK_BASE/cancel.$expected" ] || return 1
    fi
    write_atomic "$TASK_BASE/phase" restored
)
rollback_begin() (
    same_generation "$1" || return 1
    journal=0
    previous=$(phase) || { previous=unknown; journal=1; }
    # Caller holds fd8 and fd9. Preserve a verified completed restoration;
    # a stale phase, mount, hash or broken stock audio must take the restore path.
    if [ "$previous" = restored ] && assert_unmounted "$PRIMARY" &&
            assert_unmounted "$POLICY" && assert_unmounted "$EFFECT" &&
            bounded 10 sha256sum -c "$TASK_BASE/stock-targets.sha256" >&2 &&
            audio_services_check && binder_check media.audio_policy &&
            binder_check media.audio_flinger; then
        printf 'done:%s\n' "$journal"
        return 0
    fi
    write_atomic "$TASK_BASE/phase" rolling-back || journal=1
    # A prepared trial has not touched init. Test all three targets explicitly,
    # and leave already healthy stock audio untouched.
    untouched=0
    if [ "$previous" = prepared ] && assert_unmounted "$PRIMARY" &&
            assert_unmounted "$POLICY" && assert_unmounted "$EFFECT" &&
            audio_services_check && binder_check media.audio_policy &&
            binder_check media.audio_flinger; then untouched=1; fi
    printf '%s:%s\n' "$untouched" "$journal"
)
rollback() (
    init_check || return 1
    expected=${1:-$(generation)}
    valid_token "$expected" || { fail 'cannot identify rollback generation'; return 1; }
    journal=0
    # Atomic per-generation cancellation BEFORE either lock; it remains present
    # even after rollback ends and cannot be overwritten by a late apply.
    if ! bounded 3 mkdir "$TASK_BASE/cancel.$expected" 2>/dev/null; then
        [ -d "$TASK_BASE/cancel.$expected" ] && [ ! -L "$TASK_BASE/cancel.$expected" ] || {
            fail 'cannot publish cancellation marker'; return 1;
        }
    fi
    exec 8>>"$TASK_BASE/restore.lock" || return 1
    acquire_lock 8 "$ROLLBACK_LOCK_ATTEMPTS" || return 1
    begin=$(with_lock rollback_begin "$expected") || { fail 'cannot begin serialized rollback'; return 1; }
    [ "${begin##*:}" = 0 ] || journal=1
    if [ "${begin%:*}" = done ]; then
        [ "$journal" = 0 ] || { fail 'rollback journal failed (stock_restored=1, journal_error=1)'; return 1; }
        return 0
    fi
    restored=0
    if [ "${begin%:*}" = 1 ]; then
        restored=1
    else
        # Prepare the executable mount before stopping anything. If preparation
        # fails, leave the already running audio stack untouched.
        if prepare_audio restore "$expected" && stop_audio restore "$expected"; then
            result=0
            with_lock restore_action "$expected" remove_own_mount "$POLICY" "$TASK_BASE/audio_policy_configuration.proxy.xml" || result=1
            with_lock restore_action "$expected" remove_own_mount "$EFFECT" "$TASK_BASE/libyandexvqe.proxy.so" || result=1
            with_lock restore_action "$expected" remove_own_mount "$PRIMARY" "$TASK_BASE/audio.primary.proxy.so" || result=1
            with_lock restore_action "$expected" bounded 10 sha256sum -c "$TASK_BASE/stock-targets.sha256" || result=1
            if [ "$result" = 0 ] && start_audio restore "$expected"; then restored=1; fi
        fi
    fi
    if [ "$restored" = 1 ]; then final=restored; else final=rollback-failed; fi
    with_lock restore_action "$expected" write_atomic "$TASK_BASE/phase" "$final" || journal=1
    if [ "$restored" != 1 ] || [ "$journal" != 0 ]; then
        fail "rollback incomplete or journal failed (stock_restored=$restored, journal_error=$journal)"
        return 1
    fi
)
heartbeat_locked() (
    expected=$1
    trial_live "$expected" || return 1
    now=$(clock_value) || return 1
    write_atomic "$TASK_BASE/lease" "$now" || return 1
    trial_live "$expected"
)
heartbeat() (
    root_check || return 1
    expected=$(generation) || return 1
    valid_token "$expected" || return 1
    with_lock heartbeat_locked "$expected"
)
activate_locked() (
    expected=$1
    trial_live "$expected" || return 1
    [ "$(phase)" = starting ] || { fail 'trial is not starting'; return 1; }
    now=$(clock_value) || return 1
    # Publish a fresh lease before the short active limit, in one operation.
    # The watchdog must hold the same lock to observe either journal value.
    write_atomic "$TASK_BASE/lease" "$now" || return 1
    write_atomic "$TASK_BASE/phase" active || return 1
    trial_live "$expected"
)
accept_locked() {
    trial_live "$1" || return 1
    [ "$(phase)" = active ] || { fail 'trial is not active'; return 1; }
    write_atomic "$TASK_BASE/phase" accepted || return 1
    # Rollback may publish cancellation even while this operation holds the lock.
    [ ! -e "$TASK_BASE/cancel.$1" ] || { fail 'accept cancelled by rollback'; return 1; }
}
accept_trial() (
    root_check || return 1
    expected=$(generation) || return 1
    valid_token "$expected" || return 1
    with_lock accept_locked "$expected"
)
watchdog_exit() {
    local code=$1
    trap - EXIT HUP INT TERM
    if [ "$watchdog_done" != 1 ]; then
        echo 'openio-mic-trial: unexpected watchdog exit; requesting stock restoration' >&2
        if ! rollback "$watchdog_token"; then
            echo 'openio-mic-trial: ERROR watchdog could not restore stock; manual rollback required' >&2
            code=1
        fi
    fi
    exit "$code"
}
watchdog_check_locked() (
    expected=$1
    current=$(generation) || return 1
    if [ "$current" != "$expected" ]; then echo done; return 0; fi
    current=$(bounded 2 cat "$TASK_BASE/token") || return 1
    [ "$current" = "$expected" ] || return 1
    state=$(phase) || return 1
    case "$state" in
        restored) echo done; return 0;;
        accepted)
            # A cancelled acceptance must still restore stock.
            if [ ! -e "$TASK_BASE/cancel.$expected" ] && [ ! -L "$TASK_BASE/cancel.$expected" ]; then
                echo done; return 0
            fi;;
        rollback-failed) fail 'watchdog found failed restoration; manual rollback required'; return 1;;
    esac
    if [ -e "$TASK_BASE/cancel.$expected" ] || [ -L "$TASK_BASE/cancel.$expected" ]; then
        echo rollback; return 0
    fi
    lease_limit=$LEASE_SECONDS
    [ "$state" != active ] || lease_limit=$ACTIVE_LEASE_SECONDS
    lease=$(bounded 2 cat "$TASK_BASE/lease") || return 1
    began=$(bounded 2 cat "$TASK_BASE/began") || return 1
    decimal_seconds "$lease" && decimal_seconds "$began" || { fail 'invalid timer journal'; return 1; }
    # Sample after acquiring the lock AND reading the timestamps. A heartbeat
    # crossing a second boundary must not look like the clock moved backwards.
    now=$(clock_value) || return 1
    if [ -e "$TASK_BASE/cancel.$expected" ] || [ -L "$TASK_BASE/cancel.$expected" ] ||
            [ "$now" -lt "$lease" ] || [ "$now" -lt "$began" ] ||
            [ $((now - lease)) -ge "$lease_limit" ] ||
            [ $((now - began)) -ge "$MAX_SECONDS" ]; then
        # Fence renewals before releasing the decision lock. Rollback itself
        # runs outside it and retains its independent cancellation/restore locks.
        if ! bounded 3 mkdir "$TASK_BASE/cancel.$expected" 2>/dev/null; then
            [ -d "$TASK_BASE/cancel.$expected" ] && [ ! -L "$TASK_BASE/cancel.$expected" ] || return 1
        fi
        echo rollback
    else
        echo live
    fi
)
watchdog() (
    watchdog_token=$1
    valid_token "$watchdog_token" || return 1
    watchdog_done=0
    trap 'watchdog_exit $?' EXIT
    trap 'exit 1' HUP INT TERM
    init_check || return 1
    write_atomic "$TASK_BASE/watchdog-ready" "$watchdog_token" || return 1
    while :; do
        decision=$(with_lock watchdog_check_locked "$watchdog_token") || return 1
        case "$decision" in
            done) watchdog_done=1; return 0;;
            rollback)
                rollback "$watchdog_token" || { fail 'watchdog restoration failed'; return 1; }
                watchdog_done=1
                return 0;;
            live) ;;
            *) fail 'invalid watchdog decision'; return 1;;
        esac
        sleep 1 || return 1
    done
)
prepare_trial() {
    # This stage is single-use; never recycle a generation or clear its cancel.
    mkdir "$TASK_BASE/trial.lock" || { fail 'trial journal already exists'; return 1; }
    write_atomic "$TASK_BASE/trial.lock/generation" "$1" || return 1
    write_atomic "$TASK_BASE/token" "$1" || return 1
    write_atomic "$TASK_BASE/began" "$2" || return 1
    write_atomic "$TASK_BASE/phase" prepared || return 1
    write_atomic "$TASK_BASE/lease" "$2"
}
apply_exit() {
    local code=$1
    trap - EXIT HUP INT TERM
    if [ "$code" != 0 ]; then
        if ! rollback "$apply_token"; then
            echo 'openio-mic-trial: ERROR apply cleanup failed; manual rollback required' >&2
        fi
    fi
    exit "$code"
}
apply_trial() (
    audio_readiness || return 1
    check_stage || return 1
    apply_token=$(bounded 2 od -An -N16 -tx1 /dev/urandom | bounded 2 tr -d ' \n') || return 1
    valid_token "$apply_token" || return 1
    began=$(clock_value) || return 1
    with_lock prepare_trial "$apply_token" "$began" || return 1
    trap 'apply_exit $?' EXIT
    trap 'exit 1' HUP INT TERM
    nohup /system/bin/sh "$TASK_BASE/control.sh" _watchdog "$apply_token" 8>&- 9>&- </dev/null >"$TASK_BASE/watchdog.log" 2>&1 &
    watchdog_pid=$!
    attempts=0
    while [ "$(bounded 2 cat "$TASK_BASE/watchdog-ready" 2>/dev/null || true)" != "$apply_token" ]; do
        kill -0 "$watchdog_pid" || { fail 'watchdog exited before readiness'; return 1; }
        attempts=$((attempts + 1))
        [ "$attempts" -le 20 ] || { fail 'watchdog readiness timeout'; return 1; }
        with_lock trial_live "$apply_token" || return 1
        sleep 0.1 || return 1
    done
    kill -0 "$watchdog_pid" || { fail 'watchdog did not start'; return 1; }
    trial_step "$apply_token" write_atomic "$TASK_BASE/watchdog-pid" "$watchdog_pid" || return 1
    prepare_audio apply "$apply_token" || return 1
    trial_step "$apply_token" write_atomic "$TASK_BASE/phase" stopping || return 1
    stop_audio apply "$apply_token" || return 1
    with_lock trial_live "$apply_token" || return 1
    trial_step "$apply_token" bind_file "$PRIMARY" "$TASK_BASE/audio.primary.proxy.so" "$apply_token" || return 1
    effect=$(bounded 2 cat "$TASK_BASE/effect-proxy") || return 1
    case "$effect" in
        1) trial_step "$apply_token" bind_file "$EFFECT" "$TASK_BASE/libyandexvqe.proxy.so" "$apply_token" || return 1;;
        0) ;; *) return 1;;
    esac
    trial_step "$apply_token" bind_file "$POLICY" "$TASK_BASE/audio_policy_configuration.proxy.xml" "$apply_token" || return 1
    trial_step "$apply_token" write_atomic "$TASK_BASE/phase" starting || return 1
    start_audio apply "$apply_token" || return 1
    with_lock activate_locked "$apply_token" || return 1
    trap - EXIT HUP INT TERM
    echo 'openio-mic-trial: active; watchdog restores on lease expiry'
)
main() {
    case "${1:-check}" in
        check) check_stage;;
        readiness) audio_readiness;;
        apply) apply_trial;;
        heartbeat) heartbeat;;
        rollback) rollback;;
        recover-stock) recover_stock;;
        accept) accept_trial;;
        _watchdog) [ "$#" = 2 ] && watchdog "$2";;
        *) fail 'usage: control.sh check|readiness|apply|heartbeat|rollback|recover-stock|accept';;
    esac
}
main "$@"
