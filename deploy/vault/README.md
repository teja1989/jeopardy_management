# Secrets in Vault (spec 001, FR-040, FR-041)

Every Jeopardy app reads its secrets from Vault at startup. Nothing secret goes in the repo, CF manifests or logs.

## Path layout (KV version 2, mounted at `secret/`)

| Path | Keys | Read by |
|---|---|---|
| `secret/jeopardy/<env>/kafka` | `bootstrap-servers`, `truststore-pem` (the MSK CA certificate(s) as PEM text) | all three apps |
| `secret/jeopardy/<env>/clickhouse` | `url`, `username`, `password` | all three apps |
| `secret/jeopardy/<env>/event-processor` | `mongodb-uri` (its own MongoDB user), `actuator-password` (metrics and lanes endpoints) | `jeopardy-event-processor` |
| `secret/jeopardy/<env>/engine` | `mongodb-uri` (its own MongoDB user), `actuator-password` (metrics endpoints) | `jeopardy-engine` |
| `secret/jeopardy/<env>/console` | `mongodb-uri` (its own MongoDB user), `session-secret` (signs the session cookie, 32+ random characters), `channel-key` (encrypts Teams webhook URLs, 32+ random characters), `azure-client-secret` (Azure AD app registration), `azure-openai-api-key` (assistant; optional), `actuator-password` | `jeopardy-console` |

Policies read with the `secret/data/...` prefix, because that is how KV v2 exposes reads. Each policy in [`policies/`](./policies/) grants only `read`, and only on its app's paths, so:
- the event processor can't read Teams webhooks or SSO secrets;
- no app can read another app's database credentials.

The automated check is `VaultPoliciesTest` in `tools/platform-tools`.

## One-time setup per environment

```bash
ENV=prod
for app in event-processor engine console; do
  sed "s/ENV/${ENV}/g" deploy/vault/policies/jeopardy-${app}.hcl \
    | vault policy write jeopardy-${ENV}-${app} -
  vault write auth/approle/role/jeopardy-${ENV}-${app} \
    token_policies=jeopardy-${ENV}-${app} token_ttl=1h token_max_ttl=4h secret_id_ttl=0
done

# The CA certificate from the MSK console or your PKI team, as PEM text:
vault kv put secret/jeopardy/${ENV}/kafka \
  bootstrap-servers="b-1.example.kafka.us-east-1.amazonaws.com:9094,b-2.example.kafka.us-east-1.amazonaws.com:9094" \
  truststore-pem=@msk-ca.pem
```

## Cloud Foundry wiring

Cloud Foundry has no secret file mounts, so each app logs in to Vault with an AppRole at startup:

1. **Store the AppRole credentials** as a user-provided service per app:
   ```bash
   cf create-user-provided-service jeopardy-engine-vault -p '{"role-id":"…","secret-id":"…"}'
   ```
   The values come from `vault read auth/approle/role/jeopardy-prod-engine/role-id` and `vault write -f …/secret-id`. They're typed once by an operator and never committed.
2. **Each app uses Spring Cloud Vault** (added with the apps in specs 003–005). It reads `role-id`/`secret-id` from `VCAP_SERVICES`, logs in, and maps the keys above to environment-style settings:
   - `bootstrap-servers` becomes `KAFKA_BOOTSTRAP_SERVERS`;
   - `truststore-pem` becomes `KAFKA_SSL_TRUSTSTORE_CERTIFICATES`, plus `KAFKA_SECURITY_PROTOCOL=SSL` in the manifest.
3. **The Kafka TLS library** (`libs/jeopardy-kafka-tls`) builds a PEM truststore from that text, with no file and hostname verification always on.

### Benchmark task (spec 001) before the apps exist

The latency benchmark reads `MONGODB_URI` from its environment. Set it from Vault just before the run, and remove it after:

```bash
cf set-env jeopardy-platform-tools MONGODB_URI "$(vault kv get -field=mongodb-uri secret/jeopardy/${ENV}/engine)"
```

Then follow [`specs/001-platform-foundation/quickstart.md`](../../specs/001-platform-foundation/quickstart.md). The benchmark only writes to a database whose name ends in `_bench`, so the engine's user needs `readWrite` on `jeopardy_bench` for the run. Revoke it after.
