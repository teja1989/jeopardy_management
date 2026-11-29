# Vault policy: jeopardy-event-processor (spec 001, FR-040). Read-only, own paths only.
# Render per environment: sed 's/ENV/prod/g' jeopardy-event-processor.hcl | vault policy write jeopardy-prod-event-processor -

# MSK bootstrap servers and CA certificate (PEM text)
path "secret/data/jeopardy/ENV/kafka" {
  capabilities = ["read"]
}

# ClickHouse: raw_events archive writer
path "secret/data/jeopardy/ENV/clickhouse" {
  capabilities = ["read"]
}

# MongoDB connection string for the event processor's own database user
path "secret/data/jeopardy/ENV/event-processor" {
  capabilities = ["read"]
}
