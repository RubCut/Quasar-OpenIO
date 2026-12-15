#!/usr/bin/env python3
"""Host checks of RootMicrophoneBridge's production shell guard; no root/device.

Run: python3 tools/microphone/test_bridge_liveness.py
Real files/hard links model target inode identity. Only /proc paths and the HAL
PID query are redirected to local fixtures; all guard decisions run unchanged.
"""

import os
from pathlib import Path
import shlex
import subprocess
import tempfile
import textwrap
import unittest


ROOT = Path(__file__).resolve().parents[2]
SOURCE = ROOT / "app/src/main/java/quasar/rubcut/openio/data/audio/RootMicrophoneBridge.kt"
GUARD = textwrap.dedent(SOURCE.read_text().split('private val ROUTE_VALIDATION = """', 1)[1]
                        .split('""".trimIndent()', 1)[0]).replace("${'$'}", "$")
GENERATION = "0123456789abcdef0123456789abcdef"
OTHER_GENERATION = "fedcba9876543210fedcba9876543210"
HAL_PID = "28877"
AUDIOSERVER_PID = "11626"
REPLACEMENT_PID = "29654"
TARGETS = {
    "/vendor/lib/hw/audio.primary.amlogic.so": "audio.primary.proxy.so",
    "/vendor/etc/audio_policy_configuration.xml": "audio_policy_configuration.proxy.xml",
    "/vendor/lib/soundfx/libyandexvqe.so": "libyandexvqe.proxy.so",
}


class BridgeLivenessTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="bridge-liveness-")
        self.addCleanup(self.temporary.cleanup)
        self.directory = Path(self.temporary.name)
        self.stage = self.directory / "stage"
        (self.stage / "trial.lock").mkdir(parents=True)
        (self.stage / "trial.lock/generation").write_text(GENERATION + "\n")
        (self.stage / "token").write_text(GENERATION + "\n")
        (self.stage / "phase").write_text("active\n")
        (self.stage / "effect-proxy").write_text("1\n")
        self.proc = self.directory / "proc"
        (self.proc / "1").mkdir(parents=True)
        for pid, domain in ((HAL_PID, b"u:r:hal_audio_default:s0\0"),
                            (AUDIOSERVER_PID, b"u:r:audioserver:s0\0"),
                            (REPLACEMENT_PID, b"u:r:hal_audio_default:s0\0")):
            path = self.proc / pid / "attr/current"
            path.parent.mkdir(parents=True)
            path.write_bytes(domain)
        self.pids = self.directory / "hal-pids"
        self.pids.write_text(HAL_PID + "\n")
        self.audio_pids = self.directory / "audioserver-pids"
        self.audio_pids.write_text(AUDIOSERVER_PID + "\n")
        self.mountinfo = self.proc / "1/mountinfo"
        rows = []
        for i, (target, name) in enumerate(TARGETS.items(), 20):
            source = self.stage / name
            source.write_text("proxy " + name)
            local = self.directory / target.lstrip("/")
            local.parent.mkdir(parents=True, exist_ok=True)
            os.link(source, local)
            rows.append(f"{i} 1 1:1 / {local} ro,relatime - ext4 /fixture ro\n")
        self.mountinfo.write_text("".join(rows))

    def run_guard(self, expected=0, adopt=False, between="", during=""):
        library = GUARD.replace("/proc/", str(self.proc) + "/")
        for target in TARGETS:
            library = library.replace(target, str(self.directory / target.lstrip("/")))
        script = "\n".join([
            "set -eu",
            "stage=" + shlex.quote(str(self.stage)),
            "expected_generation=" + shlex.quote("" if adopt else GENERATION),
            "expected_hal=" + ("0" if adopt else HAL_PID),
            library,
            # Commands other than these two run on the real host fixtures.
            'bounded() { seconds=$1; shift; case "$1" in',
            "id) printf '0\\n';;",
            "pidof) case \"$2\" in audioserver) cat " + shlex.quote(str(self.audio_pids)) +
            ";; *) cat " + shlex.quote(str(self.pids)) + ";; esac;;",
            '*) timeout -s KILL "$seconds" "$@";; esac; }',
            during,
            "validate_route || exit 1",
            between,
            "validate_route" if between else ":",
        ])
        result = subprocess.run(["bash", "-c", script], capture_output=True, text=True, timeout=5)
        self.assertEqual(result.returncode, expected, result.stdout + result.stderr)
        return result

    def test_valid_route_and_active_stage_adoption(self):
        self.run_guard()
        self.run_guard(adopt=True)

    def test_muted_route_needs_no_source_lease(self):
        self.assertFalse((self.stage / "source.lease").exists())
        self.run_guard()
        self.assertFalse((self.stage / "source.lease").exists())

    def test_restoring_restored_and_accepted_are_not_live(self):
        for state in ("starting", "rolling-back", "restored", "rollback-failed", "accepted"):
            with self.subTest(state=state):
                (self.stage / "phase").write_text(state + "\n")
                self.run_guard(expected=1)

    def test_cancel_directory_and_dangling_symlink_are_rejected(self):
        cancel = self.stage / ("cancel." + GENERATION)
        cancel.mkdir()
        self.run_guard(expected=1)
        cancel.rmdir()
        cancel.symlink_to("missing")
        self.run_guard(expected=1)

    def test_changed_generation_or_token_is_rejected(self):
        for name in ("trial.lock/generation", "token"):
            with self.subTest(name=name):
                path = self.stage / name
                path.write_text(OTHER_GENERATION + "\n")
                self.run_guard(expected=1)
                path.write_text(GENERATION + "\n")

    def test_each_stock_replacement_fails_even_with_identical_bytes(self):
        for target, name in TARGETS.items():
            with self.subTest(target=target):
                local = self.directory / target.lstrip("/")
                local.unlink()
                local.write_bytes((self.stage / name).read_bytes())
                self.run_guard(expected=1)
                local.unlink()
                os.link(self.stage / name, local)

    def test_unmounted_writable_and_ambiguous_binds_fail(self):
        original = self.mountinfo.read_text()
        for rows in ("", original.replace("ro,relatime", "rw,relatime"), original + original):
            with self.subTest(rows=rows):
                self.mountinfo.write_text(rows)
                self.run_guard(expected=1)

    def test_effect_bind_is_required_only_when_enabled(self):
        local = self.directory / "vendor/lib/soundfx/libyandexvqe.so"
        local.unlink()
        local.write_text("stock")
        self.run_guard(expected=1)
        (self.stage / "effect-proxy").write_text("0\n")
        self.run_guard()

    def test_replacement_missing_or_duplicate_hal_is_rejected(self):
        for value in (REPLACEMENT_PID, "", HAL_PID + " " + REPLACEMENT_PID):
            with self.subTest(value=value):
                self.pids.write_text(value + "\n")
                self.run_guard(expected=1)

    def test_wrong_or_unreadable_domains_fail(self):
        for pid, original in ((HAL_PID, "u:r:hal_audio_default:s0\n"),
                              (AUDIOSERVER_PID, "u:r:audioserver:s0\n")):
            with self.subTest(pid=pid):
                domain = self.proc / pid / "attr/current"
                for value in ("u:r:init:s0\n", None):
                    if value is None:
                        domain.unlink()
                    else:
                        domain.write_text(value)
                    self.run_guard(expected=1)
                domain.write_text(original)

    def test_missing_or_duplicate_audioserver_is_rejected(self):
        for value in ("", AUDIOSERVER_PID + " " + REPLACEMENT_PID):
            with self.subTest(value=value):
                self.audio_pids.write_text(value + "\n")
                self.run_guard(expected=1)
        self.audio_pids.write_text(AUDIOSERVER_PID + "\n")
        self.run_guard()

    def test_hal_replacement_during_inspection_is_caught_by_final_pid_check(self):
        mutation = '''
            eval "$(declare -f own_bind | sed '1s/own_bind/original_own_bind/')"
            own_bind() {
                original_own_bind "$@" || return 1
                printf '%s\\n' ''' + REPLACEMENT_PID + ' > ' + shlex.quote(str(self.pids)) + '''
            }
        '''
        self.run_guard(expected=1, during=mutation)

    def test_failed_read_with_plausible_stdout_is_not_authoritative(self):
        mutation = '''
            eval "$(declare -f bounded | sed '1s/bounded/original_bounded/')"
            bounded() {
                original_bounded "$@" || return 1
                case "$*" in *"cat $stage/phase") return 1;; esac
            }
        '''
        self.run_guard(expected=1, during=mutation)

    def test_rollback_or_hal_replacement_after_lease_ready_fails_final_check(self):
        mutations = [
            'printf "restored\\n" > "$stage/phase"',
            'mkdir "$stage/cancel.' + GENERATION + '"',
            'printf "' + REPLACEMENT_PID + '\\n" > ' + shlex.quote(str(self.pids)),
        ]
        for mutation in mutations:
            with self.subTest(mutation=mutation):
                self.run_guard(expected=1, between=mutation)
                (self.stage / "phase").write_text("active\n")
                cancel = self.stage / ("cancel." + GENERATION)
                if cancel.exists():
                    cancel.rmdir()
                self.pids.write_text(HAL_PID + "\n")

    def test_cancel_during_bind_inspection_is_caught_by_final_generation_check(self):
        mutation = '''
            eval "$(declare -f own_bind | sed '1s/own_bind/original_own_bind/')"
            own_bind() {
                original_own_bind "$@" || return 1
                mkdir -p "$stage/cancel.'''+ GENERATION + '''"
            }
        '''
        self.run_guard(expected=1, during=mutation)


if __name__ == "__main__":
    unittest.main()
