"""Local stack smoke test (spec 002, SC-004). Needs Docker, Java 21 and Maven, so it only runs when DEV_STACK_SMOKE=1
(the local-stack-smoke CI job sets it). Run: DEV_STACK_SMOKE=1 python3 -m unittest scripts/tests/dev_stack_smoke_test.py"""
import os
import pathlib
import subprocess
import time
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
DEV = str(ROOT / "scripts" / "dev.sh")


def dev(*args, timeout=900):
    r = subprocess.run(["bash", DEV, *args], cwd=ROOT, capture_output=True, text=True, timeout=timeout)
    return r.returncode, r.stdout + r.stderr


@unittest.skipUnless(os.environ.get("DEV_STACK_SMOKE") == "1", "set DEV_STACK_SMOKE=1 to run against Docker")
class DevStackSmokeTest(unittest.TestCase):

    def test_002_SC_004_clean_checkout_to_green_stack(self):
        """002/SC-004 doctor, up and status succeed and the stack is green within 5 minutes; schema verify and a
        short benchmark pass against it"""
        code, out = dev("doctor")
        self.assertEqual(code, 0, out)
        started = time.monotonic()
        code, out = dev("up")
        self.assertEqual(code, 0, out)
        code, out = dev("status")
        elapsed = time.monotonic() - started
        self.assertEqual(code, 0, out)
        self.assertNotIn("FAIL", out)
        self.assertLess(elapsed, 300, f"stack took {elapsed:.0f}s to come up green")
        code, out = dev("schema", "verify")
        self.assertEqual(code, 0, out)
        self.assertIn('"differences":0', out)
        code, out = dev("bench", "5")
        self.assertEqual(code, 0, out)
        self.assertIn('"verdict":"PASS"', out)


if __name__ == "__main__":
    unittest.main()
