# Tasks: Production readiness (Phase 6)

**Spec:** [spec.md](./spec.md) · **Plan:** [plan.md](./plan.md)

## Batch A
- [x] T001 Manifests, vars per environment, autoscaler policies
- [x] T002 `push.sh` with tests; shellcheck in CI
- [x] T003 Vault AppRole from the bound CF service, tested per app
- [x] T004 MongoDB and engine Kafka client metrics
- [x] T005 Alert catalogue, Prometheus rules, Grafana dashboard, metric-name and runbook-link test; promtool in CI
- [x] T006 Runbook and go-live checklist
- [x] T007 ADR volumes, roadmap (006 batch B future scope), v1 readiness document superseded
- [x] T008 Overview for users vs admin System health (005/FR-078)

## Batch B (next PR)
- [ ] T020 Load generator and 10× run
- [ ] T021 Failure drills
- [ ] T022 Readiness guides (MongoDB DBAs, DevOps, developers), repo + shareable pages

## Test catalogue

| ID | Test or check |
|---|---|
| FR-001 | `cf_push_test.py` (every manifest variable set in every environment; manifests are valid YAML) |
| FR-002 | `cf_push_test.py` (rolling push, refusals: arguments, jar, secrets, placeholders, missing Vault service) |
| FR-003 | `VaultOnCloudFoundryTest` in event-processor, engine-app and console (mutation-checked) |
| FR-004 | `cf_push_test.py` (engine has no autoscaler; instances × consumers ≤ 96 in every environment) |
| FR-005 | `monitoring_test.py` (metrics exist in code or scrape, mutation-checked; severity; catalogue complete; no secret in scrape config); CI `promtool check rules` |
| FR-006 | `monitoring_test.py` (every alert's runbook section exists); manual: routine operations reviewed against the CLI (`platform-tools` usage) |
| FR-007 | manual: go-live checklist in `docs/operations/runbook.md`, every gate with its check; CF benchmark (001/SC-003) still open |
| FR-008 | manual: ADR-016 volumes, `specs/README.md`, superseded banner on the v1 document |
| FR-020 | manual: batch B |
| FR-021 | manual: batch B |
| FR-022 | manual: batch B |
| SC-001 | manual: first deploy to a CF space by the platform team, following the runbook |
| SC-002 | manual: batch B |
