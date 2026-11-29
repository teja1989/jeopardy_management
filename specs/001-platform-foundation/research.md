# Research: platform foundation (spec 001)

## Decisions

| Topic | Decision | Why | Alternatives rejected |
|---|---|---|---|
| Schema definition | One data file, `db/mongo/schema.json`, read by the mongosh script now and the Java migrations later | One source, so apply, verify, the benchmark and spec 002 can't disagree | Separate JS and Java definitions (they would drift) |
| Apply behaviour on conflicts | Stop and name the index; never drop or rebuild automatically | Rebuilding an index on a large production collection is an operational decision, not a script's | Auto drop and re-create (silent and slow) |
| Benchmark transaction | The engine's real write shape, not a generic insert test | The number has to predict `jeopardy-engine`, not MongoDB in general | YCSB-style generic load (misleading for multi-document transactions) |
| Benchmark pacing | Fixed-rate schedule; the run ends on the schedule or the clock, whichever comes first | A slow server must end the run on time and fail the throughput check. The integration test caught a version that could run for hours. | Closed loop "as fast as possible" (hides latency at the target rate) |
| Benchmark safety | Only databases ending in `_bench`; URI only from the environment; seeded journeys | Can't touch the real `jeopardy` database. The URI never appears in process lists, task commands or logs. | A flag for the URI |
| Topic provisioning | Java Kafka AdminClient tool using the same TLS library as the apps | Same TLS behaviour as production (PEM from Vault); testable against a real broker; no `jq` or Kafka CLI needed on the operator's machine | Bash with `kafka-topics.sh` (untestable here, different TLS setup) |
| Kafka TLS on CF | `<P>SSL_TRUSTSTORE_CERTIFICATES` PEM text, using Kafka's native PEM truststore | CF has no secret file mounts; Vault supplies text. No temp files with secrets on disk. | Writing the PEM to a temp file at startup |
| Shared TLS code | `libs/jeopardy-kafka-tls`, built through a root aggregator `pom.xml` | Stops the copy-per-app drift; the API already uses it | Keep copies (three copies would have existed) |
| Testcontainers version | 1.21.4 | 1.20.x speaks Docker API 1.32, which Docker 29 rejects (minimum 1.40). 1.21.x negotiates the version. | Pin Docker's minimum API version (environment-specific hack) |
| Vault policy check | A strict parser test: every `path` block must parse, and capabilities must be exactly `read` | A typo can't hide an extra grant | Manual review only |

## Local measurements (development container, not your environment)

MongoDB 6.0.28 single-node replica set in Docker, 16 threads, 250 tx/s target, 20 s measured window, 1% duplicates:

| Metric | Value |
|---|---|
| Achieved | 250.0 tx/s |
| Latency | p50 4.5 ms · p95 6.6 ms · p99 11.5 ms · max 38.5 ms |
| Counts | 4,937 committed · 63 duplicates skipped · 0 transient retries · 0 errors |
| Consistency | Passed |

A local single node commits majority writes without network hops. Expect a 3-node enterprise cluster reached from Cloud Foundry to be several times slower. That is exactly what SC-003 measures.

## SC-003 results (to fill in after the Cloud Foundry runs)

| Run | Date | Verdict | Achieved | p99 | Notes |
|---|---|---|---|---|---|
| 250/s, 10 min | | | | | |
| 1,000/s, 10 min | | | | | |

Paste the two JSON lines below.

```
(pending)
```

## Open risks
- **MSK client authentication.** If MSK accepts TLS without client certificates, Kafka ACLs can't tell Jeopardy's apps apart, so write access to `jeopardy.*` topics depends on network controls. Confirm with the MSK owners. Mutual TLS (`KAFKA_SSL_KEYSTORE_*`, already supported) would allow per-app ACLs.
- **The JRE path inside CF tasks** depends on the Java buildpack version. The quickstart shows how to check it.
