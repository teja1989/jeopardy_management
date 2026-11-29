# Vault policy: jeopardy-console (spec 001, FR-040). Read-only, own paths only.
# Render per environment: sed 's/ENV/prod/g' jeopardy-console.hcl | vault policy write jeopardy-prod-console -

# MSK bootstrap servers and CA certificate (PEM text): live updates and alerts
path "secret/data/jeopardy/ENV/kafka" {
  capabilities = ["read"]
}

# ClickHouse: analytics and raw payload lookup
path "secret/data/jeopardy/ENV/clickhouse" {
  capabilities = ["read"]
}

# MongoDB connection string for the console's own database user, Teams webhook URLs, SSO client secret
path "secret/data/jeopardy/ENV/console" {
  capabilities = ["read"]
}
