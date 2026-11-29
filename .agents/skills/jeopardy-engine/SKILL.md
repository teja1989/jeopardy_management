---
name: jeopardy-engine
description: >-
  Guides work in services/jeopardy-engine (Jeopardy Engine v2, ADR-016): the
  pure-Java engine-core (event adapters, workflows, journey engine, ETA scorer),
  engine-store (MongoDB schema runner, journey state, event log, SLA timers,
  outbox, dead letters, process registry, config, atomic unit of work), and the
  event-processor and engine apps added by specs 003 and 004.
---

# Jeopardy engine (v2) skill

## Before editing
1. Read `.specify/memory/constitution.md`, `specs/README.md` and the active spec under `specs/NNN-*/`.
2. Work spec-first: requirement IDs (`FR-NNN`, `SC-NNN`) go in test `@DisplayName`s as `NNN/ID`; `scripts/check-spec-trace.py` must pass.

## Rules that are easy to break
- **engine-core stays pure.** No framework, Kafka, MongoDB or HTTP imports; no clock reads or I/O on the processing path (`JourneyEngineContractTest` enforces this). Wall-clock time is a parameter and is used only for stale-alert paging.
- **Same function for live and replay.** Never add a code path that only one of them takes.
- **Persist references, not copies.** Journeys store `blueprintId` + `blueprintVersion`; `JourneyStore` re-attaches the exact version via `CompiledBlueprintRegistry.getExactBlueprintVersion` and fails loudly when it is missing. Never use the falling-back `getBlueprintVersion` for stored state.
- **One transaction per input.** `JourneyUnitOfWork` appends the event (dedupe by `_id`), saves the journey with a version check, mirrors timers into `sla_timers` and writes the outbox in one MongoDB transaction. Duplicates leave the transaction by throwing (a failed insert aborts it server-side).
- **Schema changes go in `db/mongo/schema.json`** (bump `version`), never in code. `SchemaManager` and `jeopardy-schema.js` both read it.
- **Test against real MongoDB 6.0** (Testcontainers `mongo:6.0`), not mocks.

## Verify
`mvn -B -f pom.xml -pl services/jeopardy-engine/engine-store -am verify` and `python3 scripts/check-spec-trace.py`.
