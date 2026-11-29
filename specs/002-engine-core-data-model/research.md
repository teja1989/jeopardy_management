# Research: Engine core and data model (spec 002)

## Decisions

| Topic | Decision | Why | Rejected |
|---|---|---|---|
| Port style | Same method bodies, Flink touchpoints replaced by small stand-ins | Behaviour proven by the original 17 scenarios; lowest drift risk | Rewrite the engine "cleanly" (would need new tests to prove equivalence) |
| Test driver | In-memory driver that reproduces MiniCluster semantics (merge by delay, explicit watermarks, final MAX watermark) | Same assertions; 0.3 s instead of minutes | Keep Flink as a test dependency |
| Stored workflow | Reference (id, version), re-attached exactly from a registry folded from all publications | Smaller documents; no deserialization risk when workflow classes change (the same risk Flink's Kryo state had); never silently switch versions | Java-serialized copy per entity; JSON copy needing a full codec for immutable classes |
| Journey granularity | One document per journey | One writer per journey after re-keying; one compare-and-set; companion orders stay together | One document per entity (more transactions, cross-document consistency) |
| Duplicate handling | Throw out of the transaction | A failed insert aborts the transaction server-side; returning normally fails at commit | Check-then-insert (still races) |
| Migrations | Built-in runner over `schema.json`, version and checksum in `schema_migrations` | One definition shared with the DBA script; no framework | Mongock (another dependency to keep driver-compatible) |
| Local MongoDB | Single-node replica set initiated by the health check | Transactions need a replica set; no separate init container | Standalone (no transactions) |
| Dev tooling | `scripts/dev.sh` with `doctor`, tested by Python unittest and a full-stack smoke test | Works anywhere bash and Docker run; actionable errors | Makefile (worse error messages, harder to test) |

## Findings while building

- **The scenario tests didn't cover timer cleanup.** Deleting the "cancel timers on completion" call left every Stage 3 scenario green, because a stale timer is ignored when it fires. Harmless under Flink, but in v2 every stale timer is a MongoDB document the scheduler would claim. Closed with FR-006 and a contract test that fails on that change.
- **The registry falls back to the latest workflow version** when the exact one is missing (`getBlueprintVersion`). Fine in Flink, where state carried its own copy; wrong once state stores a reference. Added `getExactBlueprintVersion`.
- **The ETA scorer read the wall clock** when given no time, which made replays non-deterministic. Now it uses the epoch.
- **Spec 001 benchmark bug:** with `--cleanup` it counted events after dropping the database, so it always reported 0 stored. Found by running it through `dev.sh bench`; fixed, and the test now asserts the count.
- **`java -version` prints `Picked up JAVA_TOOL_OPTIONS ...` first** when that variable is set. `doctor` read the wrong line; fixed, with a regression test.

## Where the remaining Flink logic lives

Ported later from git history (`main` at `75c52f1`, path `services/jeopardy-flink/`):

| Flink class | Becomes | Spec |
|---|---|---|
| `Stage2AsyncBpmnCorrelator`, `Stage2OutOfOrderBufferFunction` | parent-process lookup and parking in the event processor, using `ProcessRegistryStore` and `DeadLetterStore` | 003 |
| `BatchedClickHouseSink`, `CheckpointedBatchFlusher` | ClickHouse writer fed from the outbox | 004 |
| `KafkaJsonSerializationSchemas` (UI update and alert JSON) | notification payloads, kept compatible with the console | 004 |
