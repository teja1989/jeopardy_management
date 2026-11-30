# Synthetic OMS samples (spec 003)

Made-up payloads in the shape of the OMS topics, used by the event processor's tests (`SamplesIntegrationTest`) and by
`./scripts/dev.sh produce`. They contain fake PII on purpose (SSN, email, phone) so tests can prove it is redacted
before anything is archived.

Each `NN-name.json` holds:
- `topic`: the source topic;
- `payload` (JSON) or `payloadRaw` (a string, for malformed records);
- `expected`: the canonical events the processor must publish for it (the golden file), in emit order. Each one has
  its `eventId`, `journeyKey` (the Kafka key), `entityKey`, `entityLevel`, `eventType` and how it was resolved.

They are processed in file-name order: later samples depend on earlier ones (the grandchild Flowable process resolves
through the parent registered by `02` and `03`).

**When your real topics are onboarded,** replace or add samples here with redacted copies of real records; the test
picks up every file, so the golden check then covers your real shapes too.
