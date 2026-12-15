#!/usr/bin/env python3
"""Exercise process watchdog signals and release fencing with fake /proc data."""

import os
from pathlib import Path
import shlex
import subprocess
import tempfile
import unittest


SOURCE = (Path(__file__).resolve().parents[2] /
          "app/src/main/assets/root/standalone-controller.sh").read_text()
LIBRARY = SOURCE.rsplit('\nmain "$@"', 1)[0]
SDK = "com.yandex.io.sdk"
OWNER = "quasar.rubcut.openio"
HOST = r'''
bounded() (
    exec 9>&-
    shift
    if [ "$1" = kill ]; then
        printf '%s\n' "$*" >> "$TEST_SIGNALS"
        return 0
    fi
    "$@"
)
born() { cat "$TEST_PROC/$1/born" 2>/dev/null; }
pidof() { printf '%s\n' "$TEST_PIDS"; }
'''


class SdkWatchdogTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="openio-sdk-watchdog-")
        self.addCleanup(self.temporary.cleanup)
        self.directory = Path(self.temporary.name)
        self.state = self.directory / "state"
        self.state.mkdir()
        self.proc = self.directory / "proc"
        self.proc.mkdir()
        self.signals = self.directory / "signals"
        self.env = dict(os.environ, TEST_PROC=str(self.proc), TEST_SIGNALS=str(self.signals),
                        TEST_PIDS="")

    def process(self, pid, name, born="100"):
        directory = self.proc / str(pid)
        directory.mkdir(exist_ok=True)
        (directory / "born").write_text(born + "\n")
        (directory / "cmdline").write_bytes(name.encode() + b"\0")

    def journal(self, name, value):
        (self.state / name).write_text(value + "\n")

    def run_shell(self, command, expected=0, **env):
        source = LIBRARY.replace('"/proc/', '"' + str(self.proc) + '/')
        script = source + "\nSTATE=" + shlex.quote(str(self.state)) + "\n" + HOST + "\n" + command
        result = subprocess.run(["bash", "-c", script], env=dict(self.env, **env),
                                text=True, capture_output=True, timeout=5)
        self.assertEqual(result.returncode, expected, result.stdout + result.stderr)
        return result.stdout.strip()

    def test_stop_signals_only_verified_sdk_process(self):
        self.process(101, SDK)
        self.process(102, OWNER)
        self.run_shell("stop_processes", TEST_PIDS="101 102 999")
        self.assertEqual(self.signals.read_text(), "kill -KILL 101\n")

    def test_reused_pid_is_not_killed(self):
        self.process(101, SDK)
        self.run_shell('''
        born() {
            if [ -f "$STATE/checked" ]; then echo 200;
            else touch "$STATE/checked"; echo 100; fi
        }
        stop_processes
        ''', TEST_PIDS="101")
        self.assertFalse(self.signals.exists())

    def test_revival_with_new_pid_is_killed(self):
        self.process(101, SDK)
        self.process(202, SDK, "200")
        self.run_shell('TEST_PIDS=101; stop_processes; TEST_PIDS=202; stop_processes')
        self.assertEqual(self.signals.read_text(), "kill -KILL 101\nkill -KILL 202\n")

    def test_release_fences_a_waiting_watchdog_before_start(self):
        self.process(101, SDK)
        self.journal("owner", "1:10")
        self.journal("guard", "2:20")
        self.run_shell('''
        watched_pid=1; watched_born=10; watch_identity=2:20
        lock
        restore
        flock -u 0 0<&9
        exec 9>&-
        lock
        if watch_current; then stop_processes; fi
        ''', TEST_PIDS="101")
        self.assertFalse(self.signals.exists())

    def test_reacquire_fences_old_watchdog_for_same_owner(self):
        self.journal("owner", "1:10")
        self.journal("guard", "3:30")
        self.run_shell('watched_pid=1; watched_born=10; watch_identity=2:20; watch_current', expected=1)

    def test_owner_pid_reuse_is_not_live(self):
        self.process(1, OWNER, "200")
        self.run_shell("owner_live 1 100", expected=1)

    def test_unrelated_guard_pid_is_not_accepted(self):
        self.process(2, "/system/bin/unrelated", "20")
        self.journal("guard", "2:20")
        self.run_shell("guard_live", expected=1)


if __name__ == "__main__":
    unittest.main()
