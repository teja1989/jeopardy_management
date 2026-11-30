# Feature Specification: Production readiness for the MVP launch (Phase 6)

**Feature:** `007-production-readiness` · **Created:** 2026-11-30 · **Status:** Batch A in progress
**Design:** [ADR-016](../../docs/architecture/adr-016-jeopardy-engine-v2.md) · **Constitution:** [v1.0.0](../../.specify/memory/constitution.md) · **Builds on:** [001](../001-platform-foundation/) to [006](../006-replay-triage/)

**Input:** take the three apps to production on Cloud Foundry for the MVP: deployable, observable, operable, proven at 10× load, and documented for the MongoDB DBAs, DevOps and developers.

**Decisions taken before writing (asked and answered):**
- **Scope.** 006 batch B (re-ingest from ClickHouse, dead-letter screen) moves to future scope. MVP = everything merged up to PR #15 plus this phase.
- **Volume.** About 40k orders/day. The source topics carry about **40M raw messages/day** (Flowable noise included; peak about 3,000 msg/s), of which about **2M/day are signal** events the engine applies (peak about 250/s). The event processor is sized and load-tested on raw messages (10× = 30,000 msg/s); the engine and MongoDB on signal (10× = 2,500/s).
- **Monitoring tool:** not decided. Deliver vendor-neutral: a catalogue of metrics, thresholds and alerts, plus Prometheus scrape and alert rules and Grafana dashboards as the reference implementation.
- **Deployment:** the platform team's own pipeline. This repo delivers manifests, per-environment vars files and a scripted, idempotent `cf push` the pipeline calls; no deploy workflow here.
- **Go-live:** LIVE from day one. Teams alerts go to a pilot channel for the first week, then to the real channels. No shadow period, so nothing needs backfilling.
- **Readiness guides:** three (MongoDB DBAs, DevOps/platform, developers), in the repo and as shareable pages; sizing from the volumes above and the load test.
- **Two batches, two PRs.** **A (this PR):** deployment pack, Vault wiring on CF, metrics and alerts, runbook, go-live checklist, corrected ADR and roadmap. **B:** load test and failure drills with recorded results, then the three readiness guides sized from them.

## User scenarios

### Story 1: the platform team deploys the apps (P1)
Their pipeline runs `deploy/cloudfoundry/push.sh prod event-processor` (then engine, console) with the vars file for the environment. Each app starts, logs in to Vault with its own AppRole from its bound service, applies the MongoDB schema (engine), and reports healthy.
- **Given** a vars file and the bound Vault service, **then** no secret is in the manifest, the vars file or the pipeline log.
- **Given** a new version, **then** the push is zero-downtime (rolling) and a failed health check stops the rollout with the old version still serving.

### Story 2: on-call knows something is wrong before the business does (P1)
- **Given** the engine falling behind, MSK lag growing, MongoDB transactions slowing, dead letters arriving, outbox rows not delivered, ClickHouse down or a lane silent, **then** an alert fires with a severity, and the runbook says what it means and what to do.

### Story 3: go live (P1)
- **Given** the go-live checklist, **then** each gate (Vault, MSK topics and ACLs, MongoDB users and schema, ClickHouse schema, CF benchmark, smoke test, pilot Teams channel) is ticked with evidence before lanes go LIVE.

### Story 4: proven at 10× (P1, batch B)
- **Given** 30,000 raw msg/s into the processor and 2,500 signal events/s into the engine for 30 minutes, **then** engine lag stays under one minute and nothing is lost.

## Requirements

### Batch A
- **FR-001:** Each app MUST have a CF manifest (memory, disk, instances, health check on its actuator health endpoint, Java 21 buildpack settings, graceful shutdown timeout) and a vars file per environment (dev, test, prod) holding only non-secret settings.
- **FR-002:** `deploy/cloudfoundry/push.sh <env> <app>` MUST validate its inputs, refuse a vars file that contains anything that looks like a secret, push with a rolling strategy and fail when the app does not become healthy.
- **FR-003:** Each app MUST be able to log in to Vault with the AppRole credentials of its bound user-provided service (`jeopardy-<app>-vault`), with `VAULT_ROLE_ID`/`VAULT_SECRET_ID` still accepted.
- **FR-004:** Autoscaling MUST be defined per app: the processor and console on CPU; the engine at a fixed count (its throughput is bounded by journey-topic partitions, not CPU).
- **FR-005:** A metric and alert catalogue MUST list, for every alert, the metric, threshold, duration, severity and the runbook section; Prometheus alert rules and Grafana dashboards MUST implement it and be checked by a test (every alert names an existing metric and a runbook section).
- **FR-006:** A runbook MUST cover each alert, the routine operations (deploy, rollback, scale, pause a lane, publish a config fix, replay, rotate a secret) and the known failure modes.
- **FR-007:** A go-live checklist MUST list every gate with how to check it, including the CF MongoDB benchmark (001/SC-003) and the pilot Teams channel.
- **FR-008:** ADR-016 and the roadmap MUST state the confirmed volumes (raw vs signal) and that 006 batch B is future scope; the v1 production readiness document MUST be marked superseded.

### Batch B
- **FR-020:** A load generator MUST replay the 40M/day profile (about 95% noise, the scenario's order shapes) at a chosen rate into the source topics.
- **FR-021:** Failure drills MUST be scripted and recorded: event processor instance killed, ClickHouse down, MongoDB primary step-down, engine instance killed.
- **FR-022:** Three readiness guides (MongoDB DBAs, DevOps/platform, developers) MUST be in the repo and published as shareable pages, with sizing from the load test.

## Success criteria
- **SC-001 (batch A):** A fresh CF space reaches three healthy apps from the manifests, the push script and the Vault services alone, following the runbook.
- **SC-002 (batch B):** At 10× (30,000 raw msg/s, 2,500 signal events/s) engine lag stays under one minute and every drill loses no event.

## Assumptions
- CF has Java 21 buildpack, App Autoscaler and outbound access to MSK, MongoDB, ClickHouse and Vault.
- One MongoDB 6.0 replica set (ADR-016); sharding is the next step only if the benchmark or load test shows it is needed.
- The journey topic keeps 96 partitions (ADR-016): the engine's ceiling is 96 consumer threads across instances.
