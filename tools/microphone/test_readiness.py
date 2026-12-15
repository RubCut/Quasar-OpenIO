#!/usr/bin/env python3
"""Host regressions: python3 tools/microphone/test_readiness.py

Execute the packaged controller functions with a simulated /proc and read-only
command replies. No Android tools, root, real mounts or audio services are used.
"""

import hashlib
import json
import os
from pathlib import Path
import shlex
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
ASSETS = ROOT / "app/src/main/assets/microphone"
CONTROLLER = (ASSETS / "control.sh").read_text()
LIBRARY, _ = CONTROLLER.rsplit('\nmain "$@"', 1)
AUDIOSERVER = "u:r:audioserver:s0"
HAL = "u:r:hal_audio_default:s0"
ROOT_MOUNT = "17 0 251:0 / / ro,relatime - ext4 /dev/root ro,seclabel\n"
PARENT_NOSUID = "1389 17 0:32 /system-bin /system/bin rw,nosuid,nodev - tmpfs tmpfs rw,seclabel\n"
FILE_OVERRIDE = "1600 1389 251:0 /bin/audioserver /system/bin/audioserver ro - ext4 /dev/root ro,seclabel\n"

MOCKS = r'''
bounded() (
    seconds=$1; shift
    case "$1" in
        id)
            case "$2" in -u) printf '%s\n' "$MOCK_UID";; -Z) printf '%s\n' "$MOCK_CONTEXT";; *) return 99;; esac;;
        getprop)
            case "$2" in
                init.svc.audioserver) printf '%s\n' "$MOCK_AUDIOSERVER_STATE";;
                init.svc.vendor.audio-hal-2-0) printf '%s\n' "$MOCK_HAL_STATE";;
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
        readlink|tr|awk) "$@";;
        *) printf 'unexpected command: %s\n' "$*" >> "$TEST_MUTATIONS"; return 99;;
    esac
)
# Tripwires at every side-effect entry reachable from apply. A rejected apply
# must not even install its EXIT rollback trap or inspect/prepare the stage.
check_stage() { echo stage-check >> "$TEST_MUTATIONS"; return 91; }
prepare_trial() { echo journal >> "$TEST_MUTATIONS"; return 99; }
write_atomic() { echo journal-write >> "$TEST_MUTATIONS"; return 99; }
with_lock() { echo lock >> "$TEST_MUTATIONS"; return 99; }
stop_audio() { echo stop >> "$TEST_MUTATIONS"; return 99; }
audio_step() { echo audio-action >> "$TEST_MUTATIONS"; return 99; }
bind_file() { echo mount >> "$TEST_MUTATIONS"; return 99; }
rollback() { echo rollback >> "$TEST_MUTATIONS"; return 99; }
nohup() { echo watchdog >> "$TEST_MUTATIONS"; return 99; }
trap() { echo trap >> "$TEST_MUTATIONS"; builtin trap "$@"; }
'''


class ReadinessTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="openio-readiness-")
        self.addCleanup(self.temporary.cleanup)
        self.directory = Path(self.temporary.name)
        self.proc = self.directory / "proc"
        self.stage = self.directory / "stage"
        self.mutations = self.directory / "mutations"
        self.queries = self.directory / "binder-queries"
        for name in ("self", "1"):
            namespace = self.proc / name / "ns"
            namespace.mkdir(parents=True)
            (namespace / "mnt").symlink_to("mnt:[4026531840]")
        self.mountinfo = self.proc / "1/mountinfo"
        self.mountinfo.write_text(ROOT_MOUNT + PARENT_NOSUID + FILE_OVERRIDE)
        self.set_domain(11626, AUDIOSERVER)
        self.set_domain(9077, HAL)
        self.env = dict(os.environ, MOCK_UID="0", MOCK_CONTEXT="context=u:r:init:s0",
                        MOCK_AUDIOSERVER_STATE="running", MOCK_HAL_STATE="running",
                        MOCK_GETPROP_STATUS="0",
                        MOCK_AUDIOSERVER_PIDS="11626", MOCK_HAL_PIDS="9077",
                        MOCK_BINDER_UID="0", MOCK_BINDER_CONTEXT="context=u:r:shell:s0",
                        MOCK_BINDER_EXTRA="", MOCK_BINDER_STATUS="0", MOCK_UNAVAILABLE="",
                        TEST_MUTATIONS=str(self.mutations), TEST_BINDER_QUERIES=str(self.queries))

    def set_domain(self, pid, domain, terminator=b"\0"):
        path = self.proc / str(pid) / "attr/current"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(domain.encode() + terminator)

    def run_controller(self, command="readiness", expected=0, extra=""):
        # Redirect only the proc filesystem paths in an in-memory copy. The
        # shipped controller has no environment overrides for its trust checks.
        library = LIBRARY.replace("/proc/", str(self.proc) + "/")
        script = (library + "\nTASK_BASE=" + shlex.quote(str(self.stage)) +
                  "\n" + MOCKS + "\n" + extra + '\nmain "$1"\n')
        result = subprocess.run(["bash", "-c", script, "test", command], env=self.env,
                                capture_output=True, text=True, timeout=5)
        self.assertEqual(result.returncode, expected, result.stdout + result.stderr)
        return result

    def assert_no_mutations(self):
        self.assertFalse(self.mutations.exists(), self.mutations.read_text() if self.mutations.exists() else "")

    def assert_rejected_without_mutation(self, message):
        # Preserve an existing failed journal as well as the absent-stage case.
        self.stage.mkdir()
        (self.stage / "phase").write_text("rollback-failed\n")
        (self.stage / "watchdog.log").write_text("preserve existing evidence\n")
        before = {p.name: p.read_bytes() for p in self.stage.iterdir()}
        for command in ("readiness", "apply"):
            with self.subTest(command=command):
                result = self.run_controller(command, expected=1)
                self.assertIn(message, result.stderr)
                self.assert_no_mutations()
                self.assertEqual({p.name: p.read_bytes() for p in self.stage.iterdir()}, before)

    def test_readiness_needs_no_stage_and_per_file_override_wins(self):
        self.run_controller()
        self.assertFalse(self.stage.exists())
        self.assert_no_mutations()
        self.assertEqual(self.queries.read_text().splitlines(), ["media.audio_policy", "media.audio_flinger"])

    def test_parent_nosuid_blocks_apply_before_any_mutation(self):
        self.mountinfo.write_text(ROOT_MOUNT + PARENT_NOSUID)
        self.assert_rejected_without_mutation("mount suppresses domain transition")

    def test_longest_mountpoint_wins_regardless_of_line_order(self):
        self.mountinfo.write_text(FILE_OVERRIDE + ROOT_MOUNT + PARENT_NOSUID)
        self.run_controller()

    def test_recorded_stock_bind_overrides_nosuid_parent(self):
        # Exact mount rows from restored-audioserver-mount.json; the alias
        # mount under /dev must not affect selection for /system/bin/audioserver.
        self.mountinfo.write_text(ROOT_MOUNT + PARENT_NOSUID +
            "1072 1389 251:0 /system/bin/audioserver /system/bin/audioserver ro,relatime shared:1 - ext4 /dev/root ro,seclabel,block_validity,delalloc,barrier,user_xattr,acl\n"
            "1073 1119 251:0 /system/bin/audioserver /dev/yandex-ksu/system-bin/audioserver ro,relatime shared:1 - ext4 /dev/root ro,seclabel,block_validity,delalloc,barrier,user_xattr,acl\n")
        self.run_controller()

    def test_nested_mount_nosuid_overrides_safe_root(self):
        self.mountinfo.write_text(ROOT_MOUNT + PARENT_NOSUID.replace("/system/bin", "/system"))
        self.assert_rejected_without_mutation("mount suppresses domain transition")

    def test_mount_prefix_requires_path_component_boundary(self):
        self.mountinfo.write_text(ROOT_MOUNT + PARENT_NOSUID.replace("/system/bin", "/system/bi"))
        self.run_controller()

    def test_nosuid_on_file_override_is_rejected(self):
        self.mountinfo.write_text(ROOT_MOUNT + FILE_OVERRIDE.replace(" ro -", " ro,nosuid -"))
        self.assert_rejected_without_mutation("mount suppresses domain transition")

    def test_missing_mountinfo_fails_closed(self):
        self.mountinfo.unlink()
        self.assert_rejected_without_mutation("cannot determine audioserver executable mount")

    def test_empty_mountinfo_fails_closed(self):
        self.mountinfo.write_text("")
        self.assert_rejected_without_mutation("cannot determine audioserver executable mount")

    def test_ambiguous_covering_mount_fails_closed(self):
        self.mountinfo.write_text(ROOT_MOUNT + FILE_OVERRIDE + FILE_OVERRIDE)
        self.assert_rejected_without_mutation("cannot determine audioserver executable mount")

    def test_wrong_audioserver_domain_blocks_apply_before_mutation(self):
        self.set_domain(11626, "u:r:init:s0")
        self.assert_rejected_without_mutation("unexpected audio process domain: audioserver")

    def test_wrong_hal_domain_is_rejected(self):
        self.set_domain(9077, "u:r:init:s0")
        self.assert_rejected_without_mutation("unexpected audio process domain: android.hardware.audio@2.0-service")

    def test_manual_working_process_with_stopped_init_service_is_rejected(self):
        self.env["MOCK_AUDIOSERVER_STATE"] = "stopped"
        self.assert_rejected_without_mutation("init audio service is not running: audioserver")
        self.assertFalse(self.queries.exists())

    def test_stopped_hal_service_is_rejected(self):
        self.env["MOCK_HAL_STATE"] = "stopped"
        self.assert_rejected_without_mutation("init audio service is not running: vendor.audio-hal-2-0")

    def test_failed_property_query_with_running_output_is_rejected(self):
        self.env["MOCK_GETPROP_STATUS"] = "1"
        self.assert_rejected_without_mutation("cannot read init audio service state")

    def test_duplicate_audio_processes_are_rejected(self):
        self.env["MOCK_AUDIOSERVER_PIDS"] = "11626 9871"
        self.assert_rejected_without_mutation("expected one audio process: audioserver")

    def test_missing_audio_process_is_rejected(self):
        self.env["MOCK_HAL_PIDS"] = ""
        self.assert_rejected_without_mutation("expected one audio process: android.hardware.audio@2.0-service")

    def test_unreadable_process_domain_is_rejected(self):
        (self.proc / "11626/attr/current").unlink()
        self.assert_rejected_without_mutation("cannot read audio process domain")

    def test_proc_domain_with_newline_is_accepted(self):
        self.set_domain(11626, AUDIOSERVER, b"\n")
        self.set_domain(9077, HAL, b"\n")
        self.run_controller()

    def test_non_root_readiness_is_rejected(self):
        self.env["MOCK_UID"] = "1041"
        self.assert_rejected_without_mutation("root required")

    def test_non_init_controller_context_is_rejected(self):
        self.env["MOCK_CONTEXT"] = "context=u:r:shell:s0"
        self.assert_rejected_without_mutation("require existing init context")

    def test_non_init_mount_namespace_is_rejected(self):
        link = self.proc / "self/ns/mnt"
        link.unlink()
        link.symlink_to("mnt:[1234]")
        self.assert_rejected_without_mutation("init mount namespace mismatch")

    def test_apply_reaches_stage_check_only_after_successful_readiness(self):
        self.run_controller("apply", expected=1)
        self.assertEqual(self.mutations.read_text(), "stage-check\n")
        self.assertEqual(self.queries.read_text().splitlines(), ["media.audio_policy", "media.audio_flinger"])
        self.assertFalse(self.stage.exists())

    def test_both_binder_services_are_required_before_apply(self):
        for name in ("media.audio_policy", "media.audio_flinger"):
            with self.subTest(name=name):
                self.env["MOCK_UNAVAILABLE"] = name
                self.run_controller("apply", expected=1)
                self.assert_no_mutations()
                self.assertFalse(self.stage.exists())

    def test_exact_binder_validation_still_rejects_unexpected_replies(self):
        for key, value in (("MOCK_BINDER_UID", "2000"),
                           ("MOCK_BINDER_CONTEXT", "u:r:init:s0"),
                           ("MOCK_BINDER_EXTRA", "\n"),
                           ("MOCK_BINDER_EXTRA", "extra"),
                           ("MOCK_BINDER_STATUS", "1"),
                           ("MOCK_BINDER_STATUS", "137")):
            with self.subTest(key=key, value=value):
                original = self.env[key]
                self.env[key] = value
                self.run_controller("apply", expected=1)
                self.assert_no_mutations()
                self.env[key] = original

    def test_bare_binder_context_is_still_accepted(self):
        self.env["MOCK_BINDER_CONTEXT"] = "u:r:shell:s0"
        self.run_controller()

    def test_start_audio_requires_correct_process_domains_in_both_modes(self):
        extra = r'''
audio_guard() { return 0; }
wait_property() { return 0; }
audio_step() { printf '%s %s\n' "$4" "$5" >> "$TEST_MUTATIONS"; }
clock_value() {
    if [ -e "$TEST_MUTATIONS.clock" ]; then echo 106
    else : > "$TEST_MUTATIONS.clock"; echo 100; fi
}
main() { start_audio "$1" 0123456789abcdef0123456789abcdef; }
'''
        for mode in ("apply", "restore"):
            for pid, expected_domain in ((11626, AUDIOSERVER), (9077, HAL)):
                for domain in (expected_domain, "u:r:init:s0"):
                    with self.subTest(mode=mode, pid=pid, domain=domain):
                        self.set_domain(pid, domain)
                        self.mutations.unlink(missing_ok=True)
                        self.queries.unlink(missing_ok=True)
                        self.mutations.with_suffix(".clock").unlink(missing_ok=True)
                        result = self.run_controller(mode, expected=0 if domain == expected_domain else 1, extra=extra)
                        self.assertEqual(self.mutations.read_text().splitlines(), [
                            "ctl.start vendor.audio-hal-2-0", "ctl.start audioserver"])
                        if domain != expected_domain:
                            self.assertIn("unexpected audio process domain", result.stderr)
                            self.assertFalse(self.queries.exists())
                        else:
                            self.assertEqual(self.queries.read_text().splitlines(), ["media.audio_policy", "media.audio_flinger"])
                        self.set_domain(pid, expected_domain)


class PackagingTests(unittest.TestCase):
    def test_bundle_and_staged_manifest_match_all_packaged_files(self):
        metadata = json.loads((ASSETS / "bundle.json").read_text())
        self.assertEqual(metadata["controller_sha256"], hashlib.sha256((ASSETS / "control.sh").read_bytes()).hexdigest())
        staged = {}
        for line in (ASSETS / "staged.sha256").read_text().splitlines():
            digest, name = line.split("  ", 1)
            self.assertNotIn(name, staged)
            staged[name] = digest
        self.assertEqual(set(staged), {p.name for p in ASSETS.iterdir()} - {"staged.sha256"})
        self.assertEqual(set(metadata["files"]), set(staged) - {"bundle.json"})
        for name, digest in staged.items():
            with self.subTest(name=name):
                self.assertEqual(hashlib.sha256((ASSETS / name).read_bytes()).hexdigest(), digest)
                if name in metadata["files"]:
                    self.assertEqual(metadata["files"][name], digest)


if __name__ == "__main__":
    unittest.main(verbosity=2)
