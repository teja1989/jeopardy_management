"""Writes grafana-jeopardy.json (spec 007, FR-005). Edit the panels here, then run: python3 make-dashboard.py"""
import json
import pathlib

PANELS = [
    # (title, unit, [(legend, PromQL)])
    ("Source messages read per second (all lanes)", "ops", [
        ("{{lane}}", 'sum by (lane) (rate(jeopardy_lane_records_total[5m]))')]),
    ("Noise share of source messages", "percentunit", [
        ("noise", 'sum(rate(jeopardy_lane_noise_total[5m])) / sum(rate(jeopardy_lane_records_total[5m]))')]),
    ("Canonical events published per second", "ops", [
        ("{{lane}}", 'sum by (lane) (rate(jeopardy_lane_events_published_total[5m]))')]),
    ("Engine events applied per second", "ops", [
        ("{{outcome}}", 'sum by (outcome) (rate(jeopardy_engine_events_total[5m]))')]),
    ("Engine behind event time", "ms", [
        ("watermark lag", 'max(jeopardy_engine_watermark_lag_ms)')]),
    ("Kafka consumer lag (max records behind on a partition)", "short", [
        ("{{application}}", 'max by (application) (kafka_consumer_fetch_manager_records_lag_max)')]),
    ("Outbox waiting to be delivered", "short", [
        ("{{type}}", 'max by (type) (jeopardy_engine_outbox_unsent)')]),
    ("Dead letters per 15 minutes", "short", [
        ("{{lane}} {{stage}}", 'sum by (lane, stage) (increase(jeopardy_lane_dead_letters_total[15m]))')]),
    ("Engine batch time (average)", "s", [
        ("batch", 'sum(rate(jeopardy_engine_batch_seconds_sum[5m])) / sum(rate(jeopardy_engine_batch_seconds_count[5m]))')]),
    ("MongoDB command time (average)", "s", [
        ("{{application}}", 'sum by (application) (rate(mongodb_driver_commands_seconds_sum[5m])) / sum by (application) (rate(mongodb_driver_commands_seconds_count[5m]))')]),
    ("MongoDB connection waits", "short", [
        ("{{application}}", 'max by (application) (mongodb_driver_pool_waitqueuesize)')]),
    ("Raw archive gaps open", "short", [
        ("gaps", 'max(jeopardy_archive_gaps_open)')]),
    ("Heap used", "percentunit", [
        ("{{application}} {{instance}}", 'sum by (application, instance) (jvm_memory_used_bytes{area="heap"}) / sum by (application, instance) (jvm_memory_max_bytes{area="heap"})')]),
    ("Console requests per second by status", "reqps", [
        ("{{status}}", 'sum by (status) (rate(http_server_requests_seconds_count{application="jeopardy-console"}[5m]))')]),
]


def dashboard():
    panels = []
    for i, (title, unit, targets) in enumerate(PANELS):
        panels.append({
            "id": i + 1, "type": "timeseries", "title": title,
            "gridPos": {"h": 8, "w": 12, "x": (i % 2) * 12, "y": (i // 2) * 8},
            "datasource": {"type": "prometheus", "uid": "${datasource}"},
            "fieldConfig": {"defaults": {"unit": unit}, "overrides": []},
            "targets": [{"refId": chr(65 + j), "expr": expr, "legendFormat": legend}
                        for j, (legend, expr) in enumerate(targets)],
        })
    return {
        "title": "Jeopardy pipeline", "uid": "jeopardy-pipeline", "schemaVersion": 39, "version": 1,
        "time": {"from": "now-6h", "to": "now"}, "refresh": "30s", "tags": ["jeopardy"],
        "templating": {"list": [{"name": "datasource", "type": "datasource", "query": "prometheus"}]},
        "panels": panels,
    }


if __name__ == "__main__":
    out = pathlib.Path(__file__).with_name("grafana-jeopardy.json")
    out.write_text(json.dumps(dashboard(), indent=2) + "\n")
    print(f"wrote {out} ({len(PANELS)} panels)")
