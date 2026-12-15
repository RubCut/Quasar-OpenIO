#!/usr/bin/env python3
"""Host regressions for stale-stage recovery and audioserver preparation.

Run: python3 tools/microphone/test_recovery.py
No root, Android tools, mounts or real audio services are used.
"""

import os
from pathlib import Path
import shlex
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
CONTROLLER = (ROOT / "app/src/main/assets/microphone/control.sh").read_text()
LIBRARY, _ = CONTROLLER.rsplit('\nmain "$@"', 1)
TOKEN = "0123456789abcdef0123456789abcdef"
AUDIOSERVER = "u:r:audioserver:s0"
HAL = "u:r:hal_audio_default:s0"
ROOT_MOUNT = "17 0 251:0 / / ro,relatime - ext4 /dev/root ro,seclabel\n"
PARENT_NOSUID = "1389 17 0:32 /system-bin /system/bin rw,nosuid,nodev - tmpfs tmpfs rw,seclabel\n"
FILE_OVERRIDE = "1600 1389 251:0 /bin/audioserver /system/bin/audioserver ro - ext4 /dev/root ro,seclabel\n"

MOCKS = r'''
bounded() (
    seconds=$1; shift
    exec 8>&- 9>&-
    case "$1" in
        getprop)
            case "$2" in
                init.svc.audioserver) printf '%s\n' "$MOCK_AUDIOSERVER_STATE";;
                init.svc.vendor.audio-hal-2-0) printf '%s\n' "$MOCK_HAL_STATE";;
                ro.build.version.incremental) printf '5000000921\n';;
                ro.product.device) printf 'yandexstation_2\n';;
                ro.build.version.sdk) printf '28\n';;
                *) return 99;;
            esac
            return "$MOCK_GETPROP_STATUS";;
        pidof)
            case "$2" in
                audioserver) printf '%s\n' "$MOCK_AUDIOSERVER_PIDS";;
                android.hardware.audio@2.0-service) printf '%s\n' "$MOCK_HAL_PIDS";;
                *) return 99;;
            esac;;
        su)
            [ "$seconds" = 3 ] && [ "$#" = 5 ] && [ "$2" = -Z ] &&
                [ "$3" = u:r:shell:s0 ] && [ "$4" = -c ] || return 99
            case "$5" in
                'id -u && id -Z && service check media.audio_policy') name=media.audio_policy;;
                'id -u && id -Z && service check media.audio_flinger') name=media.audio_flinger;;
                *) return 99;;
            esac
            printf '%s\n' "$name" >> "$TEST_BINDER_QUERIES"
            suffix=found
            [ "$name" != "$MOCK_UNAVAILABLE" ] || suffix='not found'
            printf '%s\n%s\nService %s: %s\n' "$MOCK_BINDER_UID" "$MOCK_BINDER_CONTEXT" "$name" "$suffix"
            printf '%s' "$MOCK_BINDER_EXTRA"
            return "$MOCK_BINDER_STATUS";;
        *) "$@";;
    esac
)
'''


class RecoveryTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="openio-recovery-")
        self.addCleanup(self.temporary.cleanup)
        self.directory = Path(self.temporary.name)
        self.stage = self.directory / "stage"
        (self.stage / "trial.lock").mkdir(parents=True)
        (self.stage / "trial.lock/generation").write_text(TOKEN + "\n")
        (self.stage / "token").write_text(TOKEN + "\n")
        self.proc = self.directory / "proc"
        (self.proc / "1").mkdir(parents=True)
        (self.proc / "self").mkdir(parents=True)
        (self.proc / "1/mountinfo").write_text(ROOT_MOUNT + FILE_OVERRIDE)
        (self.proc / "self/mountinfo").write_text(ROOT_MOUNT + FILE_OVERRIDE)
        (self.proc / "uptime").write_text("100.50 50.00\n")
        self.set_domain(100, AUDIOSERVER)
        self.set_domain(200, HAL)
        for pid in (100, 200):
            (self.proc / str(pid) / "maps").write_text("")
            (self.proc / str(pid) / "mountinfo").write_text(ROOT_MOUNT)
        self.log = self.directory / "commands"
        self.queries = self.directory / "binder-queries"
        self.env = dict(
            os.environ,
            MOCK_AUDIOSERVER_STATE="running", MOCK_HAL_STATE="running",
            MOCK_GETPROP_STATUS="0", MOCK_AUDIOSERVER_PIDS="100", MOCK_HAL_PIDS="200",
            MOCK_BINDER_UID="0", MOCK_BINDER_CONTEXT="u:r:shell:s0",
            MOCK_BINDER_EXTRA="", MOCK_BINDER_STATUS="0", MOCK_UNAVAILABLE="",
            TEST_LOG=str(self.log), TEST_BINDER_QUERIES=str(self.queries),
        )

    def set_domain(self, pid, domain):
        path = self.proc / str(pid) / "attr/current"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(domain.encode() + b"\0")

    def set_phase(self, phase):
        (self.stage / "phase").write_text(phase + "\n")

    def run_controller(self, command, expected=0, extra="", env=None):
        library = LIBRARY.replace("/proc/", str(self.proc) + "/")
        script = (library + "\nTASK_BASE=" + shlex.quote(str(self.stage)) + "\n" + MOCKS +
                  "\ninit_check() { return 0; }\n" + extra + '\nmain "$1"\n')
        result = subprocess.run(
            ["bash", "-c", script, "test", command],
            env=dict(self.env, **(env or {})),
            capture_output=True, text=True, timeout=10,
        )
        self.assertEqual(result.returncode, expected, result.stdout + result.stderr)
        return result

    def log_lines(self):
        return self.log.read_text().splitlines() if self.log.exists() else []

    # recover_stock ---------------------------------------------------------

    def test_recover_stock_marks_all_stale_phases_restored_without_audio_actions(self):
        for state in ("active", "stopping", "starting", "rolling-back",
                      "rollback-failed", "accepted", "prepared"):
            with self.subTest(state=state):
                self.set_phase(state)
                stale = self.stage / "source.lease"
                stale.write_bytes(b"stale lease from previous boot")
                cancel = self.stage / ("cancel." + TOKEN)
                if cancel.exists():
                    cancel.rmdir()
                extra = 'check_stage() { return 0; }\n'
                self.run_controller("recover-stock", extra=extra)
                self.assertEqual((self.stage / "phase").read_text(), "restored\n")
                self.assertTrue(cancel.is_dir() and not cancel.is_symlink())
                self.assertEqual(stale.read_bytes(), b"stale lease from previous boot")
                self.assertEqual(self.log_lines(), [])
                self.assertEqual(self.queries.read_text().splitlines(),
                                 ["media.audio_policy", "media.audio_flinger"])
                self.queries.unlink()

    def test_recover_stock_rejects_restored_unknown_and_unhealthy_stack(self):
        extra = 'check_stage() { return 0; }\n'
        (self.stage / "phase").write_text("restored\n")
        self.run_controller("recover-stock", expected=1, extra=extra)
        self.assertEqual((self.stage / "phase").read_text(), "restored\n")
        scenarios = [
            ("wrong-domain",
             lambda: self.set_domain(100, "u:r:init:s0"),
             "unexpected audio process domain"),
            ("stopped-service",
             lambda: self.env.update(MOCK_HAL_STATE="stopped"),
             "init audio service is not running"),
            ("missing-binder",
             lambda: self.env.update(MOCK_UNAVAILABLE="media.audio_flinger"),
             "Binder unavailable"),
            ("staged-mapping",
             lambda: (self.proc / "200/maps").write_text(
                 str(self.stage) + "/libyandexvqe.proxy.so\n"),
             "still has staged code loaded"),
            ("target-bind",
             lambda: (self.proc / "100/mountinfo").write_text(
                 ROOT_MOUNT + "1601 17 0:1 / /vendor/lib/hw/audio.primary.amlogic.so ro - ext4 /dev/root\n"),
             ""),
        ]
        for name, mutate, expected_text in scenarios:
            with self.subTest(scenario=name):
                self.setUp_external_env()
                self.set_domain(100, AUDIOSERVER)
                (self.proc / "200/maps").write_text("")
                (self.proc / "100/mountinfo").write_text(ROOT_MOUNT)
                self.set_phase("active")
                mutate()
                result = self.run_controller("recover-stock", expected=1, extra=extra)
                if expected_text:
                    self.assertIn(expected_text, result.stderr)
                self.assertEqual((self.stage / "phase").read_text(), "active\n")
        self.setUp_external_env()

    def setUp_external_env(self):
        self.env.update(
            MOCK_AUDIOSERVER_STATE="running", MOCK_HAL_STATE="running",
            MOCK_GETPROP_STATUS="0", MOCK_AUDIOSERVER_PIDS="100", MOCK_HAL_PIDS="200",
            MOCK_BINDER_UID="0", MOCK_BINDER_CONTEXT="u:r:shell:s0",
            MOCK_BINDER_EXTRA="", MOCK_BINDER_STATUS="0", MOCK_UNAVAILABLE="",
        )

    def test_recover_stock_rejects_unsafe_or_symlinked_lease(self):
        extra = 'check_stage() { return 0; }\n'
        self.set_phase("active")
        outside = self.directory / "outside"
        outside.write_text("outside")
        stale = self.stage / "source.lease"
        stale.symlink_to(outside)
        self.run_controller("recover-stock", expected=1, extra=extra)
        self.assertEqual((self.stage / "phase").read_text(), "active\n")
        stale.unlink()
        stale.mkdir()
        self.run_controller("recover-stock", expected=1, extra=extra)
        self.assertEqual((self.stage / "phase").read_text(), "active\n")

    def test_recover_stock_cancel_race_accepts_real_directory_not_symlink(self):
        extra = 'check_stage() { return 0; }\n'
        self.set_phase("active")
        cancel = self.stage / ("cancel." + TOKEN)
        cancel.mkdir()
        self.run_controller("recover-stock", extra=extra)
        self.assertEqual((self.stage / "phase").read_text(), "restored\n")
        cancel.rmdir()
        outside = self.directory / "outside"
        outside.mkdir()
        cancel.symlink_to(outside)
        self.set_phase("active")
        self.run_controller("recover-stock", expected=1, extra=extra)
        self.assertEqual((self.stage / "phase").read_text(), "active\n")

    # prepare_audioserver ---------------------------------------------------

    def prepare_extra(self, *, hash_bad=False):
        stock_fixture = self.directory / "stock-audioserver"
        stock_fixture.write_text("verified stock")
        view = self.directory / "stock-view"
        proc_mountinfo = self.proc / "1/mountinfo"
        self_mountinfo = self.proc / "self/mountinfo"
        override = ROOT_MOUNT + PARENT_NOSUID + FILE_OVERRIDE
        return f'''
mktemp() {{
    mkdir -p {shlex.quote(str(view))}
    printf '%s\\n' {shlex.quote(str(view))}
}}
mount() {{
    printf '%s\\n' "mount $*" >> "$TEST_LOG"
    if [ "$1" = -o ] && [ "$2" = bind ] && [ "$3" = / ]; then
        mkdir -p "$4/system/bin"
        cp {shlex.quote(str(stock_fixture))} "$4/system/bin/audioserver"
        return 0
    fi
    if [ "$1" = -o ] && [ "$2" = bind ] && [ "$4" = /system/bin/audioserver ]; then
        printf '%s' {shlex.quote(override)} > {shlex.quote(str(proc_mountinfo))}
        printf '%s' {shlex.quote(override)} > {shlex.quote(str(self_mountinfo))}
        return 0
    fi
    return 99
}}
umount() {{ printf '%s\\n' "umount $*" >> "$TEST_LOG"; return 0; }}
rmdir() {{ printf '%s\\n' "rmdir $*" >> "$TEST_LOG"; return 0; }}
stat() {{
    case "$2" in
        %u:%a) printf '0:755\\n';;
        %d:%i) printf '251:12345\\n';;
        *) return 99;;
    esac
}}
ls() {{ printf '%s\\n' 'u:object_r:audioserver_exec:s0'; }}
sha256sum() {{
    printf '{"0000000000000000000000000000000000000000000000000000000000000000" if hash_bad else "0fa9e61d9d30b6179aaea103a0963d5574dbe138371dfc0c082cf6ca10d23c23"}  %s\\n' "$1"
}}
prepare_audioserver
'''

    def prepare_env(self):
        return {
            "TEST_LOG": str(self.log),
            "TEST_VIEW": str(self.directory / "stock-view"),
        }

    def test_prepare_audioserver_skips_mounting_when_override_is_already_safe(self):
        self.run_controller("readiness", extra='prepare_audioserver\n')
        self.assertFalse(self.log.exists())

    def test_prepare_audioserver_binds_verified_stock_before_restart(self):
        (self.proc / "1/mountinfo").write_text(ROOT_MOUNT + PARENT_NOSUID)
        (self.proc / "self/mountinfo").write_text(ROOT_MOUNT + PARENT_NOSUID)
        self.log.write_text("")
        self.run_controller("readiness", extra=self.prepare_extra(), env=self.prepare_env())
        lines = self.log_lines()
        binds = [line for line in lines if line.startswith("mount -o bind")]
        self.assertEqual(len(binds), 2, lines)
        self.assertIn("mount -o bind / " + str(self.directory / "stock-view"), binds[0])
        self.assertIn("mount -o bind " + str(self.directory / "stock-view/system/bin/audioserver") +
                      " /system/bin/audioserver", binds[1])
        self.assertEqual(lines[-2:], ["umount " + str(self.directory / "stock-view"),
                                      "rmdir " + str(self.directory / "stock-view")])
        self.assertFalse(any("/system/bin/audioserver" in line and line.startswith("umount")
                             for line in lines), lines)

    def test_prepare_audioserver_failure_leaves_mount_unattempted_and_cleans_view(self):
        (self.proc / "1/mountinfo").write_text(ROOT_MOUNT + PARENT_NOSUID)
        (self.proc / "self/mountinfo").write_text(ROOT_MOUNT + PARENT_NOSUID)
        self.log.write_text("")
        result = self.run_controller("readiness", expected=1,
                                     extra=self.prepare_extra(hash_bad=True),
                                     env=self.prepare_env())
        self.assertIn("stock executable hash mismatch", result.stderr)
        lines = self.log_lines()
        binds = [line for line in lines if line.startswith("mount -o bind")]
        self.assertEqual(len(binds), 1, lines)
        self.assertFalse(binds[0].endswith("/system/bin/audioserver"), binds[0])
        self.assertIn("umount " + str(self.directory / "stock-view"), lines)
        self.assertTrue(any(line.startswith("rmdir ") for line in lines), lines)

    # rollback / start_audio ordering --------------------------------------

    def rollback_extra(self, prepare_rc=0):
        return f'''
root_check() {{ return 0; }}
rollback_begin() {{ printf '0:0\\n'; }}
sha256sum() {{ return 0; }}
prepare_audioserver() {{
    printf '%s\\n' prepare >> "$TEST_LOG"
    return {prepare_rc}
}}
stop_audio() {{ printf '%s\\n' "stop $1 $2" >> "$TEST_LOG"; return 0; }}
remove_own_mount() {{ printf '%s\\n' "remove $1" >> "$TEST_LOG"; return 0; }}
start_audio() {{ printf '%s\\n' "start $1 $2" >> "$TEST_LOG"; return 0; }}
write_atomic() {{ printf '%s\\n' "$2" > "$1"; }}
'''

    def test_rollback_prepares_executable_before_stopping_audio(self):
        self.set_phase("active")
        (self.stage / "stock-targets.sha256").write_text("")
        self.run_controller("rollback", extra=self.rollback_extra(0))
        lines = self.log_lines()
        self.assertEqual(lines, [
            "prepare",
            "stop restore " + TOKEN,
            "remove /vendor/etc/audio_policy_configuration.xml",
            "remove /vendor/lib/soundfx/libyandexvqe.so",
            "remove /vendor/lib/hw/audio.primary.amlogic.so",
            "start restore " + TOKEN,
        ])
        self.assertEqual((self.stage / "phase").read_text(), "restored\n")

    def test_rollback_prepare_failure_never_stops_or_starts_audio(self):
        self.set_phase("active")
        result = self.run_controller("rollback", expected=1, extra=self.rollback_extra(1))
        self.assertIn("rollback incomplete", result.stderr)
        self.assertEqual(self.log_lines(), ["prepare"])
        self.assertEqual((self.stage / "phase").read_text(), "rollback-failed\n")
        self.assertFalse(any("stop" in line or "start" in line for line in self.log_lines()))

    def start_audio_extra(self, prepare_rc=0):
        return f'''
prepare_audioserver() {{
    printf '%s\\n' prepare >> "$TEST_LOG"
    return {prepare_rc}
}}
audio_guard() {{ return 0; }}
wait_property() {{ return 0; }}
audio_step() {{ printf '%s\\n' "step $*" >> "$TEST_LOG"; return 0; }}
main() {{ start_audio restore {TOKEN}; }}
'''

    def test_start_audio_prepares_before_any_service_action(self):
        self.run_controller("readiness", extra=self.start_audio_extra(0))
        lines = self.log_lines()
        self.assertEqual(lines[0], "prepare")
        self.assertEqual(lines[1:], [
            "step restore " + TOKEN + " setprop ctl.start vendor.audio-hal-2-0",
            "step restore " + TOKEN + " setprop ctl.start audioserver",
        ])

    def test_start_audio_prepare_failure_never_starts_services(self):
        self.run_controller("readiness", expected=1, extra=self.start_audio_extra(1))
        self.assertEqual(self.log_lines(), ["prepare"])

    def test_rollback_begin_restored_or_prepared_only_skips_audio_when_stock_is_live(self):
        extra = f'''
assert_unmounted() {{ return 0; }}
sha256sum() {{ return 0; }}
audio_services_check() {{ return 0; }}
binder_check() {{ return 0; }}
write_atomic() {{ printf '%s\\n' "$2" > "$1"; }}
rollback_begin {TOKEN}
'''
        (self.stage / "phase").write_text("restored\n")
        result = self.run_controller("readiness", extra=extra)
        self.assertEqual(result.stdout.strip(), "done:0")
        for broken in ("audio_services_check() { return 1; }",
                       "binder_check() { return 1; }"):
            with self.subTest(broken=broken):
                script_extra = f'''
assert_unmounted() {{ return 0; }}
sha256sum() {{ return 0; }}
audio_services_check() {{ return 0; }}
binder_check() {{ return 0; }}
write_atomic() {{ printf '%s\\n' "$2" > "$1"; }}
{broken}
rollback_begin {TOKEN}
main() {{ return 0; }}
'''
                (self.stage / "phase").write_text("restored\n")
                result = self.run_controller("readiness", extra=script_extra)
                self.assertEqual(result.stdout.strip(), "0:0")
                self.assertEqual((self.stage / "phase").read_text(), "rolling-back\n")
        (self.stage / "phase").write_text("prepared\n")
        result = self.run_controller("readiness", extra=extra)
        self.assertEqual(result.stdout.strip(), "1:0")
        self.assertEqual((self.stage / "phase").read_text(), "rolling-back\n")

    def test_start_audio_nosuid_mount_check_rejects_before_start(self):
        (self.proc / "1/mountinfo").write_text(ROOT_MOUNT + PARENT_NOSUID)
        self.log.write_text("")
        result = self.run_controller("readiness", expected=1, extra=self.start_audio_extra(0))
        self.assertIn("mount suppresses domain transition", result.stderr)
        self.assertEqual(self.log_lines(), ["prepare"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
