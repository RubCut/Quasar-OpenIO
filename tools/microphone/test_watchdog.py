#!/usr/bin/env python3
"""Deterministic host regressions: python3 tools/microphone/test_watchdog.py.

Run the packaged shell functions with real host flock/atomic journal writes and
controlled clock/process barriers. No Android commands, mounts or devices run.
"""

import os
import re
from pathlib import Path
import select
import shlex
import signal
import subprocess
import tempfile
import unittest

from test_readiness import LIBRARY


TOKEN = "0123456789abcdef0123456789abcdef"
OTHER_TOKEN = "fedcba9876543210fedcba9876543210"
ACTIVE_LIMIT = int(re.search(r"^ACTIVE_LEASE_SECONDS=(\d+)$", LIBRARY, re.M).group(1))

HOST = r'''
exec 6<&0 7>&1
checkpoint() {
    printf '%s\n' "$1" >&7
    IFS= read -r response <&6 || return 99
    [ "$response" = continue ]
}
root_check() { return 0; }
init_check() { return 0; }
uptime_seconds() { cat "$TEST_CLOCK"; }
flock() {
    local status=0
    command flock "$@" || status=$?
    if [ "$status" != 0 ] && [ "$TEST_BLOCK_ON_LOCK" = 1 ]; then
        checkpoint lock-busy || return 99
    fi
    return "$status"
}
bounded() (
    seconds=$1; shift
    exec 8>&- 9>&-
    case "$1" in
        cat)
            if [ "$2" = "$TASK_BASE/lease" ] && [ -n "$TEST_TICK_ON_LEASE_READ" ]; then
                printf '%s\n' "$TEST_TICK_ON_LEASE_READ" > "$TEST_CLOCK"
            fi
            "$@";;
        mv)
            "$@" || return 1
            if [ "$4" = "$TASK_BASE/lease" ] && [ "$TEST_PAUSE_AFTER_LEASE" = 1 ]; then
                checkpoint lease-written || return 1
            fi
            if [ "$4" = "$TASK_BASE/phase" ] && [ "$TEST_CANCEL_AFTER_PHASE" = 1 ]; then
                mkdir "$TASK_BASE/cancel.$TEST_TOKEN" || return 1
            fi;;
        mkdir)
            "$@" || return 1
            if [ "$2" = "$TASK_BASE/cancel.$TEST_TOKEN" ] && [ "$TEST_PAUSE_AFTER_CANCEL" = 1 ]; then
                checkpoint cancel-written || return 1
            fi;;
        mktemp|rm) "$@";;
        *) echo "unexpected host command: $*" >&2; return 99;;
    esac
)
# The watchdog's dispatch is exercised, but stock service restoration is only
# a tripwire. It must run after the decision lock has been released.
rollback() (
    printf '%s\n' "$1" >> "$TEST_ROLLBACKS"
    exec 9>>"$TASK_BASE/operation.lock" || return 1
    command flock -n 0 0<&9 || { echo 'rollback called under operation lock' >&2; return 1; }
    [ -d "$TASK_BASE/cancel.$1" ] || return 1
    write_atomic "$TASK_BASE/phase" restored
)
'''


class WatchdogTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="openio-watchdog-")
        self.addCleanup(self.temporary.cleanup)
        self.directory = Path(self.temporary.name)
        self.stage = self.directory / "stage"
        (self.stage / "trial.lock").mkdir(parents=True)
        self.clock = self.directory / "clock"
        self.rollbacks = self.directory / "rollbacks"
        self.env = dict(os.environ, TEST_CLOCK=str(self.clock), TEST_ROLLBACKS=str(self.rollbacks),
                        TEST_TOKEN=TOKEN, TEST_BLOCK_ON_LOCK="0", TEST_PAUSE_AFTER_LEASE="0",
                        TEST_PAUSE_AFTER_CANCEL="0", TEST_TICK_ON_LEASE_READ="",
                        TEST_CANCEL_AFTER_PHASE="0")
        self.journal("trial.lock/generation", TOKEN)
        self.journal("token", TOKEN)
        self.journal("phase", "active")
        self.journal("lease", "100")
        self.journal("began", "90")
        self.set_clock(100)

    def journal(self, name, value):
        (self.stage / name).write_text(str(value) + "\n")

    def set_clock(self, value):
        self.clock.write_text(str(value) + "\n")

    @property
    def cancel(self):
        return self.stage / ("cancel." + TOKEN)

    def start(self, command, **environment):
        script = (LIBRARY + "\nTASK_BASE=" + shlex.quote(str(self.stage)) + "\n" + HOST +
                  "\n" + command + "\n")
        process = subprocess.Popen(["bash", "-c", script], env=dict(self.env, **environment),
                                   stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                   text=True, start_new_session=True)
        self.addCleanup(self.stop, process)
        return process

    @staticmethod
    def stop(process):
        # A failed barrier assertion must also release command-substitution
        # children that still own pipes/locks after their parent shell exits.
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        process.communicate(timeout=5)
        for stream in (process.stdin, process.stdout, process.stderr):
            if stream and not stream.closed:
                stream.close()

    def finish(self, process, expected=0):
        stdout, stderr = process.communicate(timeout=5)
        self.assertEqual(process.returncode, expected, stdout + stderr)
        return stdout.strip(), stderr

    def run_shell(self, command, expected=0, **environment):
        return self.finish(self.start(command, **environment), expected=expected)

    def event(self, process, expected):
        ready, _, _ = select.select([process.stdout], [], [], 5)
        self.assertTrue(ready, "missing process barrier: " + expected)
        self.assertEqual(process.stdout.readline().strip(), expected)

    @staticmethod
    def resume(process):
        process.stdin.write("continue\n")
        process.stdin.flush()

    def decision(self, expected="live", **environment):
        stdout, _ = self.run_shell('with_lock watchdog_check_locked "$TEST_TOKEN"', **environment)
        self.assertEqual(stdout, expected)

    def test_activation_renews_aged_preparation_lease_before_active(self):
        self.journal("phase", "starting")
        self.set_clock(110)
        self.run_shell('with_lock activate_locked "$TEST_TOKEN"')
        self.assertEqual((self.stage / "phase").read_text(), "active\n")
        self.assertEqual((self.stage / "lease").read_text(), "110\n")
        self.assertEqual((self.stage / "began").read_text(), "90\n")
        self.decision()
        self.assertFalse(self.cancel.exists())

    def test_watchdog_waits_for_complete_activation_snapshot(self):
        self.journal("phase", "starting")
        self.set_clock(110)
        activation = self.start('with_lock activate_locked "$TEST_TOKEN"', TEST_PAUSE_AFTER_LEASE="1")
        self.event(activation, "lease-written")
        self.assertEqual((self.stage / "phase").read_text(), "starting\n")
        watchdog = self.start('with_lock watchdog_check_locked "$TEST_TOKEN"', TEST_BLOCK_ON_LOCK="1")
        self.event(watchdog, "lock-busy")
        self.resume(activation)
        self.finish(activation)
        self.resume(watchdog)
        stdout, _ = self.finish(watchdog)
        self.assertEqual(stdout, "live")
        self.assertFalse(self.cancel.exists())

    def test_second_boundary_reads_lease_before_sampling_now(self):
        # Model the old interleaving: now=100, heartbeat lease=101, read lease.
        # The clock reaches 101 at the read barrier; only a later sample is valid.
        self.journal("lease", "101")
        self.decision(TEST_TICK_ON_LEASE_READ="101")
        self.assertFalse(self.cancel.exists())

    def test_waiting_watchdog_uses_completed_renewal_and_current_clock(self):
        self.set_clock(100 + ACTIVE_LIMIT - 1)
        heartbeat = self.start('with_lock heartbeat_locked "$TEST_TOKEN"', TEST_PAUSE_AFTER_LEASE="1")
        self.event(heartbeat, "lease-written")
        watchdog = self.start('with_lock watchdog_check_locked "$TEST_TOKEN"', TEST_BLOCK_ON_LOCK="1")
        self.event(watchdog, "lock-busy")
        self.set_clock(100 + ACTIVE_LIMIT)  # The original lease expires during this wait.
        self.resume(heartbeat)
        self.finish(heartbeat)
        self.resume(watchdog)
        stdout, _ = self.finish(watchdog)
        self.assertEqual(stdout, "live")
        self.assertFalse(self.cancel.exists())

    def test_lock_wait_does_not_hide_real_expiry(self):
        self.set_clock(100 + ACTIVE_LIMIT - 1)
        holder = self.start('with_lock checkpoint lock-held')
        self.event(holder, "lock-held")
        watchdog = self.start('with_lock watchdog_check_locked "$TEST_TOKEN"', TEST_BLOCK_ON_LOCK="1")
        self.event(watchdog, "lock-busy")
        self.set_clock(100 + ACTIVE_LIMIT)
        self.resume(holder)
        self.finish(holder)
        self.resume(watchdog)
        stdout, _ = self.finish(watchdog)
        self.assertEqual(stdout, "rollback")
        self.assertTrue(self.cancel.is_dir())

    def test_active_lease_is_live_before_deadline(self):
        self.set_clock(100 + ACTIVE_LIMIT - 1)
        self.decision()
        self.assertFalse(self.cancel.exists())

    def test_active_lease_cancels_at_exact_deadline(self):
        self.set_clock(100 + ACTIVE_LIMIT)
        self.decision("rollback")
        self.assertTrue(self.cancel.is_dir())

    def test_preparation_limit_remains_120_seconds(self):
        self.journal("phase", "starting")
        self.set_clock(219)
        self.decision()
        self.set_clock(220)
        self.decision("rollback")
        self.assertTrue(self.cancel.is_dir())

    def test_real_backwards_clock_before_lease_cancels(self):
        self.set_clock(99)
        self.decision("rollback")
        self.assertTrue(self.cancel.is_dir())

    def test_real_backwards_clock_before_began_cancels(self):
        self.journal("lease", "98")
        self.journal("began", "100")
        self.set_clock(99)
        self.decision("rollback")
        self.assertTrue(self.cancel.is_dir())

    def test_expiry_cancellation_fences_renewal_before_rollback(self):
        self.set_clock(100 + ACTIVE_LIMIT)
        watchdog = self.start('with_lock watchdog_check_locked "$TEST_TOKEN"', TEST_PAUSE_AFTER_CANCEL="1")
        self.event(watchdog, "cancel-written")
        heartbeat = self.start('with_lock heartbeat_locked "$TEST_TOKEN"', TEST_BLOCK_ON_LOCK="1")
        self.event(heartbeat, "lock-busy")
        self.resume(watchdog)
        stdout, _ = self.finish(watchdog)
        self.assertEqual(stdout, "rollback")
        self.resume(heartbeat)
        self.finish(heartbeat, expected=1)
        self.assertEqual((self.stage / "lease").read_text(), "100\n")

    def test_activation_cannot_succeed_after_external_cancellation(self):
        self.journal("phase", "starting")
        self.set_clock(110)
        self.run_shell('with_lock activate_locked "$TEST_TOKEN"', expected=1, TEST_CANCEL_AFTER_PHASE="1")
        self.assertTrue(self.cancel.is_dir())
        self.decision("rollback")

    def test_activation_rejects_preexisting_cancellation(self):
        self.journal("phase", "starting")
        self.cancel.mkdir()
        self.run_shell('with_lock activate_locked "$TEST_TOKEN"', expected=1)
        self.assertEqual((self.stage / "phase").read_text(), "starting\n")
        self.assertEqual((self.stage / "lease").read_text(), "100\n")

    def test_generation_mismatch_disarms_old_watchdog_and_rejects_writers(self):
        self.journal("trial.lock/generation", OTHER_TOKEN)
        self.decision("done")
        for function in ("heartbeat_locked", "activate_locked"):
            with self.subTest(function=function):
                self.run_shell(f'with_lock {function} "$TEST_TOKEN"', expected=1)
        self.assertFalse(self.cancel.exists())

    def test_token_mismatch_fails_closed(self):
        self.journal("token", OTHER_TOKEN)
        self.run_shell('with_lock watchdog_check_locked "$TEST_TOKEN"', expected=1)
        self.run_shell('with_lock heartbeat_locked "$TEST_TOKEN"', expected=1)

    def test_restored_and_uncancelled_accepted_phases_disarm_watchdog(self):
        for phase in ("restored", "accepted"):
            with self.subTest(phase=phase):
                self.journal("phase", phase)
                self.set_clock(1000)
                self.decision("done")
                self.assertFalse(self.cancel.exists())

    def test_cancelled_acceptance_still_rolls_back(self):
        self.journal("phase", "accepted")
        self.cancel.mkdir()
        self.decision("rollback")

    def test_dangling_cancel_symlink_cannot_disarm_watchdog(self):
        self.journal("phase", "accepted")
        self.cancel.symlink_to(self.stage / "absent")
        self.decision("rollback")

    def test_invalid_timer_journal_fails_closed(self):
        for name, value in (("lease", ""), ("lease", "0100"), ("began", "bad")):
            with self.subTest(name=name, value=value):
                self.journal("lease", "100")
                self.journal("began", "90")
                self.journal(name, value)
                _, stderr = self.run_shell('with_lock watchdog_check_locked "$TEST_TOKEN"', expected=1)
                self.assertIn("invalid timer journal", stderr)

    def test_watchdog_restores_after_expiry_outside_operation_lock(self):
        self.set_clock(100 + ACTIVE_LIMIT)
        self.run_shell('watchdog "$TEST_TOKEN"')
        self.assertEqual(self.rollbacks.read_text(), TOKEN + "\n")
        self.assertEqual((self.stage / "phase").read_text(), "restored\n")

    def test_watchdog_does_not_restore_completed_trial(self):
        self.journal("phase", "restored")
        self.run_shell('watchdog "$TEST_TOKEN"')
        self.assertFalse(self.rollbacks.exists())


if __name__ == "__main__":
    unittest.main(verbosity=2)
