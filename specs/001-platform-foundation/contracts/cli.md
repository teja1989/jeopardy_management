# Contract: platform tools command line (spec 001)

Scripts and pipelines rely on this contract. Change it only with a spec amendment.

## `platform-tools bench`

| Input | Source |
|---|---|
| `MONGODB_URI` | environment only (never a flag) |
| `--database` / `BENCH_DATABASE` | must end in `_bench`; default `jeopardy_bench` |
| `--threads`, `--duration`, `--warmup`, `--rate`, `--journeys`, `--event-bytes`, `--duplicate-ratio`, `--p99-budget-ms`, `--cleanup`, `--seed` | flag, else `BENCH_<NAME>`, else the default |

**Output**
- **stdout:** exactly one JSON line with these keys: `tool` (always `jeopardy-mongo-latency-bench`), `verdict`, `failures[]`, `settings`, `hosts`, `measuredSeconds`, `targetRate`, `achievedRate`, `committed`, `duplicatesSkipped`, `transientRetries`, `casRetries`, `errors`, `latencyMs{p50,p95,p99,max}`, `consistency{passed,eventsStored,problems[]}`.
- **stderr:** a readable summary.

**Exit codes**

| Exit | Verdict |
|---|---|
| 0 | `PASS` |
| 1 | `FAIL` or `INTERRUPTED` |
| 2 | configuration error, or the server has no transactions |
| 3 | `CONSISTENCY_FAILED` |

## `platform-tools topics`

| Input | Source |
|---|---|
| `KAFKA_BOOTSTRAP_SERVERS` (or `--bootstrap`) | environment |
| TLS | `KAFKA_SECURITY_PROTOCOL`, `KAFKA_SSL_TRUSTSTORE_LOCATION` or `KAFKA_SSL_TRUSTSTORE_CERTIFICATES`, optional `KAFKA_SSL_KEYSTORE_*` |
| `--file` | default `infra/msk/topics.json` |
| `--dry-run`, `--apply-config`, `--allow-partition-increase` | flags |
| `KAFKA_ADMIN_TIMEOUT_MS` | default 60000 |

**Output**
- **stdout:** one line per topic action, `<KIND> <topic>[: detail]`. `KIND` is one of `CREATE`, `OK`, `PARTITIONS_BELOW`, `PARTITIONS_ABOVE`, `CONFIG_DIFFERS`, `PARTITIONS_INCREASED`, `CONFIG_APPLIED`.
- **stderr:** the Kafka security summary, which never includes secrets.

**Exit codes**

| Exit | Meaning |
|---|---|
| 0 | nothing left to do |
| 4 | drift remains (including dry-run creates) |
| 1 | the broker refused the request or couldn't be reached |
| 2 | usage error |

## `db/mongo/jeopardy-schema.js` (mongosh)

| Input | Default |
|---|---|
| `MODE` | `apply` (or `verify`) |
| `JEOPARDY_DB` | the `database` in `schema.json` |
| `SCHEMA_FILE` | `db/mongo/schema.json` |

The last stdout line is JSON: `{"mode","database","changes"}` for apply, `{"mode","database","differences"}` for verify.

**Exit codes**

| Exit | Meaning |
|---|---|
| 0 | apply done, or verify found no differences |
| 1 | a conflict (apply) or differences (verify) |
| 2 | usage or file error |
