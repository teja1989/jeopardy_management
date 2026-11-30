"""deploy/cloudfoundry/push.sh (spec 007, FR-002), run against a stub `cf` that records its calls."""
import os
import pathlib
import shutil
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
SRC = ROOT / "deploy" / "cloudfoundry"


class PushScriptTest(unittest.TestCase):
    """007/FR-001, 007/FR-002, 007/FR-004 push.sh validates inputs, refuses secrets and placeholders, needs the Vault service, pushes rolling"""

    def setUp(self):
        self.tmp = pathlib.Path(tempfile.mkdtemp())
        self.deploy = self.tmp / "cloudfoundry"
        shutil.copytree(SRC, self.deploy)
        for f in (self.deploy / "vars").glob("*.yml"):  # a filled-in copy, as the platform team would have
            f.write_text(f.read_text().replace("CHANGE_ME", "corp"))
        self.jar = self.tmp / "app.jar"
        self.jar.write_bytes(b"jar")
        self.log = self.tmp / "cf.log"
        bin_dir = self.tmp / "bin"
        bin_dir.mkdir()
        (bin_dir / "cf").write_text(
            "#!/usr/bin/env bash\n"
            f'echo "$*" >> {self.log}\n'
            'if [ "$1" = "service" ] && [ "${CF_SERVICE_MISSING:-0}" = "1" ]; then exit 1; fi\n'
            "exit 0\n")
        (bin_dir / "cf").chmod(0o755)
        self.env = dict(os.environ, PATH=f"{bin_dir}:{os.environ['PATH']}")

    def tearDown(self):
        shutil.rmtree(self.tmp)

    def push(self, *args, **extra_env):
        return subprocess.run([str(self.deploy / "push.sh"), *args], capture_output=True, text=True,
                              env=dict(self.env, **extra_env))

    def calls(self):
        return self.log.read_text().splitlines() if self.log.exists() else []

    def test_pushes_rolling_with_manifest_vars_and_autoscaling(self):
        r = self.push("prod", "event-processor", str(self.jar))
        self.assertEqual(r.returncode, 0, r.stderr)
        calls = self.calls()
        self.assertEqual(calls[0], "service jeopardy-event-processor-vault")
        push = calls[1]
        self.assertIn("push jeopardy-event-processor", push)
        self.assertIn("--strategy rolling", push)
        self.assertIn(f"-p {self.jar}", push)
        self.assertIn("vars/prod.yml", push)
        self.assertIn("--var env=prod", push)
        self.assertIn("attach-autoscaling-policy jeopardy-event-processor", calls[2])

    def test_engine_has_no_autoscaler(self):
        r = self.push("test", "engine", str(self.jar))
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertFalse(any("autoscaling" in c for c in self.calls()), "the engine's count is fixed by partitions")

    def test_bad_arguments_and_missing_jar_are_refused(self):
        self.assertNotEqual(self.push("staging", "engine", str(self.jar)).returncode, 0)
        self.assertNotEqual(self.push("prod", "api", str(self.jar)).returncode, 0)
        self.assertNotEqual(self.push("prod", "engine", str(self.tmp / "missing.jar")).returncode, 0)
        self.assertNotEqual(self.push("prod", "engine").returncode, 0)
        self.assertEqual(self.calls(), [], "nothing reaches cf")

    def test_secrets_in_vars_are_refused(self):
        vars_file = self.deploy / "vars" / "prod.yml"
        clean = vars_file.read_text()
        for leak in ("mongodb_password: hunter2\n", "kafka_uri: mongodb://svc:s3cret@db.corp:27017/x\n",
                     "teams_token: abc\n"):
            vars_file.write_text(clean + leak)
            r = self.push("prod", "console", str(self.jar))
            self.assertNotEqual(r.returncode, 0, leak)
            self.assertIn("secret", r.stderr)
        self.assertEqual(self.calls(), [])

    def test_placeholders_are_refused(self):
        shutil.copy(SRC / "vars" / "prod.yml", self.deploy / "vars" / "prod.yml")  # the repo copy has CHANGE_ME
        r = self.push("prod", "console", str(self.jar))
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("CHANGE_ME", r.stderr)
        self.assertEqual(self.calls(), [])

    def test_missing_vault_service_stops_before_push(self):
        r = self.push("prod", "engine", str(self.jar), CF_SERVICE_MISSING="1")
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("jeopardy-engine-vault", r.stderr)
        self.assertFalse(any(c.startswith("push") for c in self.calls()))

    def test_every_manifest_variable_is_set_in_every_environment(self):
        import re
        import yaml  # PyYAML
        for env in ("dev", "test", "prod"):
            defined = set(yaml.safe_load((SRC / "vars" / f"{env}.yml").read_text())) | {"env"}
            for manifest in SRC.glob("manifest-*.yml"):
                used = set(re.findall(r"\(\(([a-z_]+)\)\)", manifest.read_text()))
                self.assertEqual(used - defined, set(), f"{manifest.name} in {env}")
                yaml.safe_load(manifest.read_text())  # valid YAML

    def test_engine_threads_fit_the_journey_topic(self):
        import yaml
        for env in ("dev", "test", "prod"):
            v = yaml.safe_load((SRC / "vars" / f"{env}.yml").read_text())
            self.assertLessEqual(v["engine_instances"] * v["engine_consumers"], 96, env)

    def test_repo_vars_files_hold_no_secrets(self):
        r = subprocess.run(["grep", "-Ein", "(password|secret|token|api_key)[a-z_]*:|://[^/ ]+:[^@/ ]+@",
                            *map(str, (SRC / "vars").glob("*.yml"))], capture_output=True, text=True)
        self.assertEqual(r.stdout, "", "a secret-looking line in a committed vars file")


if __name__ == "__main__":
    unittest.main()
