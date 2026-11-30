# Metrics and alerts catalogue (spec 007, FR-005)

Vendor-neutral: whichever monitoring tool is chosen, these are the alerts, on these metrics, with these thresholds.
The Prometheus implementation is [`deploy/monitoring/alerts.yml`](../../deploy/monitoring/alerts.yml), the
dashboard [`grafana-jeopardy.json`](../../deploy/monitoring/grafana-jeopardy.json). A test
(`scripts/tests/monitoring_test.py`) checks that every alert and panel uses a metric the apps really export and
links to a runbook section that exists.

Every app exposes its metrics at `/actuator/prometheus` (basic auth: user `ops`, password in Vault under
`actuator-password`), tagged `application=<app name>`.

## Alerts

| Alert | Metric | Fires when | Severity | Runbook |
|---|---|---|---|---|
| `JeopardyAppDown` | `up` (from the scraper) | an instance does not answer for 2 min | critical | [link](./runbook.md#jeopardyappdown) |
| `EngineBehindEventTime` | `jeopardy_engine_watermark_lag_ms` | > 5 min for 10 min | warning | [link](./runbook.md#enginebehindeventtime) |
| `EngineBehindEventTimeCritical` | `jeopardy_engine_watermark_lag_ms` | > 15 min for 10 min | critical | [link](./runbook.md#enginebehindeventtime) |
| `EngineConsumerLag` | `kafka_consumer_fetch_manager_records_lag_max` (engine) | > 20,000 records on a partition for 10 min | warning | [link](./runbook.md#engineconsumerlag) |
| `ProcessorConsumerLag` | `kafka_consumer_fetch_manager_records_lag_max` (processor) | > 200,000 records on a partition for 10 min | warning | [link](./runbook.md#processorconsumerlag) |
| `EngineBatchesFailing` | `jeopardy_engine_batch_failures_total` | > 3 failed batches in 10 min | critical | [link](./runbook.md#enginebatchesfailing) |
| `LaneBatchesFailing` | `jeopardy_lane_batch_failures_total` | > 3 failed batches on a lane in 10 min | critical | [link](./runbook.md#lanebatchesfailing) |
| `DeadLettersArriving` | `jeopardy_lane_dead_letters_total` | > 50 in 15 min on a lane and stage | warning | [link](./runbook.md#deadlettersarriving) |
| `NotificationsNotDelivered` | `jeopardy_engine_outbox_unsent{type="NOTIFICATION"}` | > 1,000 for 10 min | critical | [link](./runbook.md#notificationsnotdelivered) |
| `AnalyticsNotDelivered` | `jeopardy_engine_outbox_unsent{type=~"ANALYTICS.*"}` | > 50,000 for 30 min | warning | [link](./runbook.md#analyticsnotdelivered) |
| `RawArchiveGaps` | `jeopardy_archive_gaps_open` | > 0 for 30 min | warning | [link](./runbook.md#rawarchivegaps) |
| `MongoCommandsSlow` | `mongodb_driver_commands_seconds_sum / _count` | average > 50 ms for 10 min | warning | [link](./runbook.md#mongocommandsslow) |
| `MongoPoolWaiting` | `mongodb_driver_pool_waitqueuesize` | > 10 for 5 min | warning | [link](./runbook.md#mongopoolwaiting) |
| `JvmHeapHigh` | `jvm_memory_used_bytes / jvm_memory_max_bytes` (heap) | > 90% for 10 min | warning | [link](./runbook.md#jvmheaphigh) |
| `ConsoleErrors` | `http_server_requests_seconds_count` (console, status 5xx) | > 5% of requests for 10 min | warning | [link](./runbook.md#consoleerrors) |

Thresholds are starting values for the MVP. Batch B's load test may move the lag thresholds.

## Also watched inside the console

The console's own checks (Admin → System health; Teams at HIGH, spec 005) overlap with these on purpose: engine
behind, source topic silent, new dead letters, undelivered outbox rows, orders no workflow matched. They work with no
monitoring tool at all. The Prometheus alerts above add what the console cannot see about itself (an app down,
JVM, MongoDB latency, Kafka lag).

## Main metrics

| Metric | App | Meaning |
|---|---|---|
| `jeopardy_lane_records_total{lane}` | processor | source messages read |
| `jeopardy_lane_noise_total{lane}` | processor | of which dropped as noise |
| `jeopardy_lane_events_published_total{lane}` | processor | canonical events published to the journey topic |
| `jeopardy_lane_dead_letters_total{lane,stage}` | processor | dead letters by stage |
| `jeopardy_archive_gaps_open` | processor | raw-archive offset ranges not yet stored |
| `jeopardy_engine_events_total{outcome}` | engine | events applied, duplicates, dead letters |
| `jeopardy_engine_watermark_lag_ms` | engine | wall clock minus the event time processed up to |
| `jeopardy_engine_batch_seconds` | engine | time per batch (one MongoDB transaction per event) |
| `jeopardy_engine_outbox_unsent{type}` | engine | outbox rows not yet delivered |
| `mongodb_driver_commands_seconds{command}` | all | MongoDB command time |
| `kafka_consumer_fetch_manager_records_lag_max` | processor, engine | records behind on the worst partition |
