"""deploy/monitoring (spec 007, FR-005): every alert and dashboard query uses metrics the apps really export, and
every alert has a severity and a runbook section that exists."""
import json
import pathlib
import re
import unittest

import yaml

ROOT = pathlib.Path(__file__).resolve().parents[2]
MON = ROOT / "deploy" / "monitoring"
RUNBOOK = ROOT / "docs" / "operations" / "runbook.md"
CATALOGUE = ROOT / "docs" / "operations" / "alerts.md"
JAVA = [ROOT / "services" / "jeopardy-engine", ROOT / "services" / "jeopardy-console"]
METRIC = re.compile(r"\b((?:jeopardy|mongodb|kafka|jvm|http|process|system)_[a-z0-9_]+|up)\b(?=\s*[{\[)/>=<!*+-]|\s*$)")


def registered_metrics():
    """Names the Java code registers, as Prometheus exports them (Micrometer naming)."""
    names = set()
    for root in JAVA:
        for f in root.rglob("src/main/java/**/*.java"):
            src = f.read_text(errors="ignore")
            for kind, name in re.findall(r'(counter|timer|gauge)\(\s*"(jeopardy\.[a-z0-9_.]+)"', src):
                base = name.replace(".", "_")
                if kind == "counter":
                    names.add(base + "_total")
                elif kind == "timer":
                    names.update({base + "_seconds_count", base + "_seconds_sum", base + "_seconds_max"})
                else:
                    names.add(base)
    return names


def exported():
    scraped = {l.strip() for l in (MON / "metric-names.txt").read_text().splitlines() if l.strip() and not l.startswith("#")}
    return registered_metrics() | scraped | {"up"}


def slugs(markdown):
    return {re.sub(r"[^a-z0-9 -]", "", h.strip().lower()).replace(" ", "-")
            for h in re.findall(r"^#{2,4} (.+)$", markdown, re.M)}


class MonitoringTest(unittest.TestCase):
    """007/FR-005, 007/FR-006 alerts and dashboards reference real metrics and runbook sections"""

    @classmethod
    def setUpClass(cls):
        cls.rules = yaml.safe_load((MON / "alerts.yml").read_text())["groups"][0]["rules"]
        cls.known = exported()

    def test_code_registered_metrics_are_found(self):
        self.assertIn("jeopardy_engine_watermark_lag_ms", registered_metrics())
        self.assertIn("jeopardy_lane_dead_letters_total", registered_metrics())

    def test_every_alert_uses_exported_metrics(self):
        for r in self.rules:
            used = set(METRIC.findall(r["expr"]))
            self.assertTrue(used, r["alert"])
            self.assertEqual(used - self.known, set(), r["alert"])

    def test_every_dashboard_query_uses_exported_metrics(self):
        dash = json.loads((MON / "grafana-jeopardy.json").read_text())
        for p in dash["panels"]:
            for t in p["targets"]:
                used = set(METRIC.findall(t["expr"]))
                self.assertTrue(used, p["title"])
                self.assertEqual(used - self.known, set(), p["title"])

    def test_every_alert_has_severity_and_an_existing_runbook_section(self):
        sections = slugs(RUNBOOK.read_text())
        for r in self.rules:
            self.assertIn(r["labels"]["severity"], {"warning", "critical"}, r["alert"])
            link = r["annotations"]["runbook"]
            self.assertTrue(link.startswith("docs/operations/runbook.md#"), r["alert"])
            self.assertIn(link.split("#", 1)[1], sections, r["alert"])

    def test_the_catalogue_lists_every_alert(self):
        text = CATALOGUE.read_text()
        for r in self.rules:
            self.assertIn(f"`{r['alert']}`", text, r["alert"])

    def test_no_secret_in_the_scrape_config(self):
        scrape = (MON / "prometheus-scrape.yml").read_text()
        self.assertNotRegex(scrape, r"password:\s*\S")
        self.assertIn("password_file", scrape)

    def test_a_wrong_metric_name_is_caught(self):
        self.assertNotIn("jeopardy_engine_lag_seconds", self.known)


if __name__ == "__main__":
    unittest.main()
