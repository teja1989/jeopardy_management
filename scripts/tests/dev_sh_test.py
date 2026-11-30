"""Tests for scripts/dev.sh (spec 002, FR-042). Run: python3 -m unittest discover -s scripts/tests -p '*_test.py'"""
import os
import pathlib
import stat
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
DEV = ROOT / "scripts" / "dev.sh"
COMMANDS = ["doctor", "up", "status", "schema", "topics", "build", "test", "bench", "lanes", "processor", "engine", "console",
            "produce", "scenario", "ui", "logs", "down", "reset"]


def run(args, env=None):
    return subprocess.run(["bash", str(DEV), *args], cwd=ROOT, capture_output=True, text=True, env=env, timeout=120)


def fake_bin(tmp, name, script):
    p = pathlib.Path(tmp) / name
    p.write_text("#!/usr/bin/env bash\n" + script)
    p.chmod(p.stat().st_mode | stat.S_IEXEC)


class DevScriptTest(unittest.TestCase):

    def test_002_FR_042_help_lists_every_command(self):
        """002/FR-042 help documents every command"""
        out = run(["help"]).stdout
        for c in COMMANDS:
            self.assertIn(f"dev.sh {c}", out, c)

    def test_002_FR_042_unknown_command_fails(self):
        """002/FR-042 an unknown command prints usage and exits non-zero"""
        r = run(["launch-rockets"])
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("unknown command", r.stderr)

    def test_002_FR_042_doctor_reads_java_version_despite_tool_options_banner(self):
        """002/FR-042 doctor reads the Java version even when JAVA_TOOL_OPTIONS prints a banner first"""
        with tempfile.TemporaryDirectory() as tmp:
            fake_bin(tmp, "java", 'echo "Picked up JAVA_TOOL_OPTIONS: -Dfoo=bar" >&2\n'
                                  'echo \'openjdk version "21.0.5" 2024-10-15\' >&2\n')
            env = dict(os.environ, PATH=tmp + os.pathsep + os.environ["PATH"])
            out = run(["doctor"], env=env).stdout
            self.assertIn("Java 21", out)
            self.assertNotIn("Java 21+ required", out)

    def test_002_FR_042_doctor_rejects_old_java_with_a_fix(self):
        """002/FR-042 doctor fails on Java 17 and says what is required"""
        with tempfile.TemporaryDirectory() as tmp:
            fake_bin(tmp, "java", 'echo \'openjdk version "17.0.9" 2023-10-17\' >&2\n')
            env = dict(os.environ, PATH=tmp + os.pathsep + os.environ["PATH"])
            r = run(["doctor"], env=env)
            self.assertNotEqual(r.returncode, 0)
            self.assertIn("Java 21+ required (found 17)", r.stdout)

    def test_002_FR_042_reset_requires_confirmation(self):
        """002/FR-042 reset deletes nothing without typing 'reset' (or --yes)"""
        r = subprocess.run(["bash", str(DEV), "reset"], cwd=ROOT, input="no\n", capture_output=True, text=True, timeout=60)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("cancelled", r.stderr)

    def test_002_FR_042_script_passes_shellcheck(self):
        """002/FR-042 dev.sh is shellcheck-clean (skipped when shellcheck is not installed)"""
        from shutil import which
        if not which("shellcheck"):
            self.skipTest("shellcheck not installed")
        r = subprocess.run(["shellcheck", str(DEV)], capture_output=True, text=True)
        self.assertEqual(r.returncode, 0, r.stdout)


if __name__ == "__main__":
    unittest.main()
