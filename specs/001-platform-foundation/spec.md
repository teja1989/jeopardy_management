# Feature Specification: Platform foundation (Phase 0)

**Feature:** `001-platform-foundation` · **Created:** 2026-11-29 · **Status:** In review
**Design:** [ADR-016](../../docs/architecture/adr-016-jeopardy-engine-v2.md) · **Constitution:** [v1.0.0](../../.specify/memory/constitution.md)

**Input:** "Prove the platform before building on it. Create the MongoDB collections and indexes, the Jeopardy MSK topics and the Vault layout. Let the apps load the MSK certificate from Vault on Cloud Foundry. Measure MongoDB transaction latency from Cloud Foundry. Remove the infrastructure the new design no longer uses."

## User scenarios and testing

### User story 1: provision MongoDB the same way everywhere (priority P1)

A platform engineer creates every Jeopardy collection and index in a new environment with one command, and checks an existing environment for drift without changing it.

**Why P1:** every later phase writes to these collections. A missing or different index is a silent performance or correctness bug.

**Independent test:** run the script against an empty MongoDB 6.0 replica set, run it again, then run the verify mode.

**Acceptance scenarios**
1. **Given** an empty database, **when** the engineer runs the apply script, **then** every collection and index in the schema definition exists with the specified keys and options.
2. **Given** a database already provisioned, **when** the script runs again, **then** it reports no changes and exits 0.
3. **Given** a database where an index has the same name but different options, **when** the script runs, **then** it stops with a message naming the collection and index, exits non-zero, and changes nothing else.
4. **Given** any database, **when** the engineer runs verify mode, **then** it lists missing, different and unexpected indexes, changes nothing, and exits non-zero if anything differs.

### User story 2: measure MongoDB transaction latency from Cloud Foundry (priority P1)

Before any build, a platform engineer measures whether the enterprise MongoDB sustains the engine's write pattern from Cloud Foundry, and gets a clear go or no-go.

**Why P1:** the design's capacity depends on this number. If it fails, the design changes before code is written.

**Independent test:** run the benchmark against a MongoDB 6.0 replica set at a fixed rate and check the report and the consistency check.

**Acceptance scenarios**
1. **Given** a connection string and a database name ending in `_bench`, **when** the benchmark runs for a set duration at a target rate, **then** it reports throughput, latency percentiles, transaction retries and errors as JSON and as a readable summary.
2. **Given** the run finished, **when** the consistency check runs, **then** each journey's version equals the number of distinct events applied to it, and injected duplicate events are counted as skipped, not applied.
3. **Given** a p99 above the budget, throughput below the target, or any error, **when** the run ends, **then** the exit code is non-zero and the summary says which limit failed.
4. **Given** a database name that does not end in `_bench`, **when** the benchmark starts, **then** it refuses to run and changes nothing.

### User story 3: provision Jeopardy's MSK topics consistently (priority P2)

A platform engineer creates or checks Jeopardy's own MSK topics from one definition file, over TLS, without risking existing topics.

**Independent test:** run the script against a Kafka broker: create, re-run, and detect drift.

**Acceptance scenarios**
1. **Given** the definitions file and a broker without the topics, **when** the script runs, **then** each topic exists with the defined partitions, replication and configs.
2. **Given** the topics exist and match, **when** the script runs again, **then** it reports no changes.
3. **Given** a topic whose partitions or configs differ, **when** the script runs, **then** it reports the drift and changes nothing unless the matching explicit flag is given. It never deletes topics and never reduces partitions.
4. **Given** `--dry-run`, **when** the script runs, **then** it prints the planned actions and changes nothing.

### User story 4: load the MSK certificate from Vault on Cloud Foundry (priority P2)

An app on Cloud Foundry, which has no secret file mounts, connects to MSK over TLS using the CA certificate as PEM text from Vault.

**Independent test:** connect to a TLS-only broker with the certificate given as text.

**Acceptance scenarios**
1. **Given** the PEM certificate as text, **when** the app starts, **then** it connects over TLS with hostname verification and can produce and consume.
2. **Given** both a truststore file and PEM text, **when** the app starts, **then** it fails at startup naming the conflicting variables.
3. **Given** text that is not a PEM certificate, **when** the app starts, **then** it fails at startup naming the variable, without printing the value.

### User story 5: least-privilege secrets layout (priority P3)

A security reviewer sees, per app, exactly which Vault paths it can read. No app can read another app's database credentials.

**Independent test:** automated checks over the policy files.

**Acceptance scenarios**
1. **Given** the policy files, **when** checked, **then** each grants only `read` on the documented paths for its app and environment.
2. **Given** the event processor's policy, **when** checked, **then** it cannot read the console's secrets (Teams webhooks, SSO).

### User story 6: remove infrastructure the design no longer uses (priority P3)

A new engineer finds no Kubernetes, Terraform or Valkey material that contradicts ADR-016.

**Acceptance scenarios**
1. **Given** the repository, **when** the legacy check runs, **then** no Kubernetes packs, Terraform, Valkey service or Kubernetes deploy targets remain, and the docs that describe them are marked superseded.

### Edge cases
- MongoDB is a standalone server, not a replica set. Transactions are impossible, so the benchmark must fail fast with a clear message instead of reporting nonsense.
- The benchmark is stopped early. It still prints a report for the completed part and exits non-zero.
- Transient transaction errors (write conflicts, primary step-down). These are retried within the transaction's retry budget, counted, and reported; they are not errors unless retries are exhausted.
- The topic script is run against a cluster where the user has no create permission. It must exit non-zero with the broker's error, not report success.
- The PEM text has surrounding whitespace or Windows line endings, as copied from Vault. It must be accepted.

## Requirements

### Functional requirements

**MongoDB schema**
- **FR-001:** The schema MUST be defined once, as data (collection, key, options), and applied by a script that creates every collection and index from ADR-016 in a configurable database (default `jeopardy`).
- **FR-002:** Applying the schema MUST be idempotent: a second run makes no changes and exits 0.
- **FR-003:** TTL indexes MUST exist only on completion fields (`closedAt`, `resolvedAt`, `sentAt`, `firedAt`, `receivedAt`, `lastSeenAt`, `finishedAt`, `createdAt` on `replay_diffs`) with the durations in ADR-016. Open or unresolved documents never carry those fields, so they never expire.
- **FR-004:** At most one active workflow per (`orderType`, `itemType`, `entityLevel`) MUST be enforced by a unique partial index.
- **FR-005:** `routing_rules` MUST be unique on (`templateId`, `errorCode`).
- **FR-006:** The work-queue indexes on `fallouts` MUST be partial on `status: "OPEN"`.
- **FR-007:** An index whose name exists with different keys or options MUST stop the run with a message naming the collection and index, and a non-zero exit.
- **FR-008:** A verify mode MUST compare the live database with the definition and report missing, different and unexpected indexes, without writing, and exit non-zero on any difference.

**Latency benchmark**
- **FR-010:** The benchmark MUST execute the engine's transaction shape in one multi-document transaction with majority write concern:
  1. insert a canonical event with a deterministic `_id` (a duplicate key means skip);
  2. read the journey and update it with a version compare-and-set;
  3. upsert an SLA timer;
  4. insert an outbox message.
- **FR-011:** Threads, duration, warm-up, target rate, number of journeys, document size and duplicate ratio MUST be configurable by command-line flags or environment variables.
- **FR-012:** The report MUST include achieved throughput, p50/p95/p99/max latency, committed transactions, duplicates skipped, transient-error retries and errors, as one JSON line and a readable summary.
- **FR-013:** The exit code MUST be non-zero when p99 exceeds the budget (default 50 ms), achieved throughput is below 95% of the target, or any error occurred.
- **FR-014:** The benchmark MUST refuse a database name that does not end in `_bench`. It MUST only drop its own database, and only when asked.
- **FR-015:** After the run, a consistency check MUST confirm that each journey's `version` equals the number of distinct events applied to it, and that the event count equals committed transactions.
- **FR-016:** The connection string MUST be read from the environment and MUST never be printed. Any credentials in output are masked.
- **FR-017:** The benchmark MUST fail fast with a clear message when the server does not support transactions (not a replica set).
- **FR-018:** The benchmark MUST be runnable on Cloud Foundry as a task, with a manifest in the repo.

**MSK topics**
- **FR-020:** Jeopardy's topics MUST be defined in one file (name, partitions, replication factor, configs).
- **FR-021:** The provisioning tool MUST create missing topics and report drift in partitions and configs. It MUST NOT delete topics or reduce partitions. Configs change only with `--apply-config`; partitions increase only with `--allow-partition-increase`, which warns that keyed topics remap keys.
- **FR-022:** The tool MUST connect using the same `KAFKA_*` TLS settings as the apps (truststore file or PEM text from Vault), so it works with MSK's TLS listener exactly as production does.
- **FR-023:** `--dry-run` MUST print planned actions and change nothing.

**Kafka TLS from Vault**
- **FR-030:** `<PREFIX>SSL_TRUSTSTORE_CERTIFICATES` MUST accept the CA certificate(s) as PEM text and configure the Kafka client with a PEM truststore, with no file.
- **FR-031:** Setting both `…_TRUSTSTORE_LOCATION` and `…_TRUSTSTORE_CERTIFICATES` MUST fail at startup, naming both variables.
- **FR-032:** Text that is not a PEM certificate MUST fail at startup, naming the variable and never echoing its value. Surrounding whitespace and CRLF line endings MUST be accepted.
- **FR-033:** Hostname verification stays on with PEM text, as with files.

**Vault**
- **FR-040:** Each app MUST have a Vault policy granting only `read` on its own paths under `secret/data/jeopardy/<env>/`: the shared Kafka and ClickHouse paths it needs, plus its own app path.
- **FR-041:** The Vault path layout and the Cloud Foundry wiring (AppRole through a user-provided service, Spring Cloud Vault) MUST be documented.

**Legacy removal**
- **FR-050:** The Kubernetes packs, Kubernetes overlays, Terraform, the Valkey service and the Kubernetes and Terraform deploy targets MUST be removed. Docs that describe the v1 architecture MUST carry a superseded notice pointing to ADR-016.

### Key entities
- **Schema definition:** an ordered list of (collection, keys, options) records. It is the single source for apply and verify.
- **Topic definition:** name, partitions, replication factor, config map.
- **Benchmark report:** the run's settings, throughput, latency percentiles, counts and verdict.
- **Vault policy:** app, environment, the paths it can read.

## Success criteria

- **SC-001:** Applying the schema to an empty MongoDB 6.0 replica set completes in under 30 seconds. A second run reports 0 changes and verify reports 0 differences.
- **SC-002:** On a local single-node MongoDB 6.0 replica set, the benchmark sustains 250 transactions/s for 20 seconds with p99 under 50 ms, 0 errors, and a passing consistency check.
- **SC-003:** On Cloud Foundry against the enterprise cluster, run by the platform owner with the same tool, a sustained 250 tx/s at p99 ≤ 50 ms is the go threshold; 1,000 tx/s is the headroom target. The result is recorded in `research.md`. This is manual, because it needs your environment; the tool that measures it is covered by SC-002.
- **SC-004:** The topic script creates both topics on a fresh broker, a re-run reports 0 changes, and an injected config difference is reported and left unchanged without `--apply-config`.
- **SC-005:** An app given only PEM text connects to a TLS-only broker, produces and consumes.
- **SC-006:** The legacy check finds no Kubernetes, Terraform or Valkey files or service definitions.

## Assumptions

Defaults from the agreed design. Overrule any of them in review.
- MongoDB 6.0 replica set; database `jeopardy`; collections may be created by the app users.
- Topic defaults: `jeopardy.journey-events.v1` with 96 partitions and 7 days; `jeopardy.notifications.v1` with 12 partitions and 3 days. Both replication 3, `min.insync.replicas` 2, zstd compression.
- Vault KV version 2 mounted at `secret/`; apps authenticate with AppRole.
- The latency budget is p99 ≤ 50 ms per transaction. With 96 engine threads at 250 events/s, each thread has about 380 ms per event, so 50 ms leaves wide headroom while still catching a slow or remote cluster.
- **Out of scope here:** the Flink module and the API's PostgreSQL code. They are removed in spec 002 (Flink, after moving its pure-Java code into `engine-core`) and spec 005 (PostgreSQL, when the console's MongoDB data access replaces it). Deleting them now would remove the code those phases port and the tests they must keep passing.
