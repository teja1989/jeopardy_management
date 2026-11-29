# Implementation Plan: Platform foundation (Phase 0)

**Spec:** [spec.md](./spec.md) · **Branch:** `ccr-03362946-8am1gq` · **Date:** 2026-11-29

## Summary

Phase 0 proves the platform and lays shared groundwork. It builds no app yet. It delivers:
- a single MongoDB schema definition with an apply/verify script;
- a tested Java tool for the MongoDB latency benchmark and MSK topic provisioning;
- PEM-text Kafka TLS for Cloud Foundry;
- least-privilege Vault policies;
- removal of the Kubernetes, Terraform and Valkey infrastructure.

## Technical context

| Item | Value |
|---|---|
| Language | Java 21; JavaScript for the mongosh script |
| Key libraries | MongoDB Java driver 5.1, Kafka clients 3.8 (tools) / 3.7 (shared lib compile), Jackson 2.17 |
| Storage | MongoDB 6.0 replica set (enterprise); AWS MSK |
| Testing | JUnit 5, AssertJ, Testcontainers 1.21 with `mongo:6.0` and `apache/kafka:3.8.1`; mongosh in the MongoDB container |
| Target platform | Cloud Foundry (tools run as tasks); operator workstation for schema and topics |
| Performance goal | Benchmark tool sustains 250 tx/s locally with p99 < 50 ms (SC-002) |
| Constraints | No secrets in repo, manifests or output; no writes outside `*_bench` databases from the benchmark |

## Constitution check

| Principle | How this phase complies |
|---|---|
| I. Zero silent data loss | n/a (no event path yet). The benchmark's consistency check proves the transaction shape loses nothing. |
| II. One writer, idempotent | Benchmark uses deterministic `_id` deduplication and a version compare-and-set, the same as the engine will |
| III. Deterministic core | n/a this phase |
| IV. Event time | n/a this phase |
| V. Configuration first | Topics and schema are data files; partition counts are never hard-coded in apps |
| VI. Spec-driven, test-first | Every FR/SC is named in a test or marked manual (SC-003); `scripts/check-spec-trace.py` runs in CI |
| VII. Secure by default | URI only from the environment; PEM from Vault; hostname verification forced; read-only per-app policies, with a strict parser test |
| VIII. Easy to triage | Tools print one machine-readable line plus a readable summary, with clear exit codes |
| IX. Simplicity | One tool jar and one shared library; no new runtime services |
| X. One vocabulary | Collection and field names come from ADR-016 and live in one schema file |

No violations.

## Project structure (this phase)

```text
pom.xml                                  # build aggregator (new)
libs/jeopardy-kafka-tls/                 # shared Kafka TLS settings (moved from the API, + PEM text)
tools/platform-tools/                    # bench + topics CLI, CF manifest, all phase tests
db/mongo/schema.json                     # single schema definition
db/mongo/jeopardy-schema.js              # mongosh apply / verify
infra/msk/topics.json                    # Jeopardy topics
deploy/vault/{README.md,policies/*.hcl}  # secrets layout and policies
scripts/check-spec-trace.py              # requirement-to-test traceability gate
.specify/memory/constitution.md          # project constitution
specs/README.md, specs/001-…/            # roadmap and this spec
docs/architecture/adr-016-…md            # design
```

**Removed:** `deploy/k8s`, `deploy/k8s-overlays`, `deploy/terraform`, `scripts/deploy.sh`, and the Valkey service.

## Design notes

- **Index names** are MongoDB defaults (`field_dir_…`). Apply and verify match on name, then compare keys, `unique`, `expireAfterSeconds` and `partialFilterExpression`. Any other difference counts as a conflict.
- **Benchmark pacing** is a shared fixed-rate schedule (one slot per `1/rate`). Each thread claims the next slot and waits for it. The run stops at the end of the schedule or the clock, whichever is first.
  - **Latency** is measured per transaction, not from the slot time, so the throughput check is what catches a server that falls behind.
  - **Duplicates** are re-sends of an event the same thread already committed. This models Kafka redelivery.
- **The topic tool** compares only the configs the definition names, so broker defaults don't create noise.
  - Partition increases warn when a topic is keyed, because keys remap.
  - A dry run marks planned creates as remaining work (exit 4), so CI can gate on it.

## Risks

See [research.md](./research.md#open-risks): MSK client authentication, and the JRE path in CF tasks.
