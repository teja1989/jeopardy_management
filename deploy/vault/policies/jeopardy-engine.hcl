# Vault policy: jeopardy-engine (spec 001, FR-040). Read-only, own paths only.
# Render per environment: sed 's/ENV/prod/g' jeopardy-engine.hcl | vault policy write jeopardy-prod-engine -

# MSK bootstrap servers and CA certificate (PEM text)
path "secret/data/jeopardy/ENV/kafka" {
  capabilities = ["read"]
}

# ClickHouse: analytics writer
path "secret/data/jeopardy/ENV/clickhouse" {
  capabilities = ["read"]
}

# MongoDB connection string for the engine's own database user
path "secret/data/jeopardy/ENV/engine" {
  capabilities = ["read"]
}
