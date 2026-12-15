#!/system/bin/sh
# Restore the original executable's mount flags beneath StationBreak's RAM
# shadow. Bind only this file; keep the system partition read-only.
set -eu
bounded() ( seconds=$1; shift; timeout -s KILL "$seconds" "$@"; )
fail() { echo "openio-audioserver: $*" >&2; exit 1; }
mount_info() {
    bounded 2 /vendor/xbin/busybox awk -v target=/system/bin/audioserver '
        BEGIN { longest=0; count=0 }
        $5 == "/" || $5 == target || index(target, $5 "/") == 1 {
            width=length($5)
            if (width > longest) { longest=width; line=$0; count=1 }
            else if (width == longest) count++
        }
        END { if (!longest || count != 1) exit 1; print line }' /proc/1/mountinfo
}
main() {
    [ "$(id -u)" = 0 ] || fail 'root required'
    case "$(id -Z)" in u:r:init:s0|context=u:r:init:s0) ;; *) fail 'init domain required';; esac
    [ "$(readlink /proc/self/ns/mnt)" = "$(readlink /proc/1/ns/mnt)" ] || fail 'init mount namespace required'
    covering=$(mount_info) || fail 'ambiguous executable mount'
    set -- $covering
    case ",$6," in *,nosuid,*) ;; *) return 0;; esac
    [ "$5" = /system/bin ] || fail 'unsupported nosuid mount'
    case "$covering" in *' - tmpfs tmpfs '*) ;; *) fail 'unexpected RAM shadow';; esac
    [ "$(getprop ro.build.version.incremental)" = 5000000921 ] &&
        [ "$(getprop ro.product.device)" = yandexstation_2 ] || fail 'firmware mismatch'
    # A nonrecursive view of / excludes the RAM mount on /system/bin.
    view=$(mktemp -d /dev/openio-stock-root.XXXXXX)
    mounted=0
    trap 'if [ "$mounted" = 1 ]; then bounded 5 umount "$view"; fi; rmdir "$view"' EXIT
    bounded 5 mount -o bind / "$view"
    mounted=1
    stock=$view/system/bin/audioserver
    [ -f "$stock" ] && [ ! -L "$stock" ] || fail 'stock executable missing'
    digest=$(bounded 5 sha256sum "$stock")
    [ "${digest%% *}" = 0fa9e61d9d30b6179aaea103a0963d5574dbe138371dfc0c082cf6ca10d23c23 ] || fail 'stock hash mismatch'
    [ "$(stat -c '%u:%a' "$stock")" = 0:755 ] || fail 'stock metadata mismatch'
    ls -Z "$stock" | grep -q 'u:object_r:audioserver_exec:s0' || fail 'stock label mismatch'
    bounded 5 mount -o bind "$stock" /system/bin/audioserver
    covering=$(mount_info) || fail 'cannot verify executable mount'
    set -- $covering
    [ "$5" = /system/bin/audioserver ] || fail 'file bind missing'
    case ",$6," in *,nosuid,*) fail 'file bind still nosuid';; esac
    case ",$6," in *,ro,*) ;; *) fail 'stock file is not read-only';; esac
    echo 'openio-audioserver: original read-only executable mount restored'
}
main "$@"
