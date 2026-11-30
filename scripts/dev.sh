#!/usr/bin/env bash
# =============================================================================
# Jeopardy local developer script (specs 002 to 005). One entry point for the local stack.
#
#   ./scripts/dev.sh doctor            check prerequisites and free ports
#   ./scripts/dev.sh up [--tools|--bi] start Kafka, MongoDB (+schema), ClickHouse, Postgres; create topics
#   ./scripts/dev.sh status            health of every service, schema drift, topics
#   ./scripts/dev.sh schema [verify]   re-apply (default) or verify the MongoDB schema
#   ./scripts/dev.sh topics            create / check the Jeopardy topics locally
#   ./scripts/dev.sh build             build the Java modules (no tests)
#   ./scripts/dev.sh test [quick|all]  quick: engine-core + UI unit tests; all: every suite (needs Docker)
#   ./scripts/dev.sh bench [seconds]   short MongoDB latency benchmark against the local replica set
#   ./scripts/dev.sh lanes             publish config/ adapters and apply config/lanes.local.json
#   ./scripts/dev.sh processor         run jeopardy-event-processor on :8081 (spec 003)
#   ./scripts/dev.sh engine            run jeopardy-engine on :8082 (spec 004)
#   ./scripts/dev.sh console           run jeopardy-console with the UI on :8083 (spec 005; local sign-in admin/admin123)
#   ./scripts/dev.sh produce           send the synthetic OMS samples (samples/oms) to the source topics
#   ./scripts/dev.sh api               run the old Postgres API on :8080 (removed in spec 005 batch B)
#   ./scripts/dev.sh ui                run the React UI dev server on :5173 (proxies /api to the console on :8083)
#   ./scripts/dev.sh logs [service]    follow container logs
#   ./scripts/dev.sh down              stop containers, keep data
#   ./scripts/dev.sh reset [--yes]     stop containers and DELETE local data volumes
#
# Everything is local and plaintext; nothing here touches AWS MSK, Vault or the enterprise MongoDB.
# See docs/development/local-setup.md.
# =============================================================================
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

KAFKA_LOCAL="${KAFKA_LOCAL:-localhost:29092}"
MONGO_LOCAL_URI="${MONGO_LOCAL_URI:-mongodb://localhost:27017/?replicaSet=rs0&directConnection=true}"
TOOLS_JAR="tools/platform-tools/target/platform-tools-0.1.0-SNAPSHOT.jar"
API_JAR="services/jeopardy-api/target/jeopardy-api-0.1.0-SNAPSHOT.jar"
PROCESSOR_JAR="services/jeopardy-engine/event-processor/target/event-processor-0.1.0-SNAPSHOT-exec.jar"
ENGINE_JAR="services/jeopardy-engine/engine-app/target/engine-app-0.1.0-SNAPSHOT-exec.jar"
CONSOLE_JAR="services/jeopardy-console/target/jeopardy-console-0.1.0-SNAPSHOT-exec.jar"
CORE_SERVICES=(kafka kafka-init mongo mongo-init clickhouse postgres db-migrate)

if [ -t 1 ]; then
  BOLD=$'\033[1m'; GREEN=$'\033[32m'; RED=$'\033[31m'; YELLOW=$'\033[33m'; RESET=$'\033[0m'
else
  BOLD=""; GREEN=""; RED=""; YELLOW=""; RESET=""
fi
ok()   { printf '%s  ok%s    %s\n' "$GREEN" "$RESET" "$*"; }
warn() { printf '%s  warn%s  %s\n' "$YELLOW" "$RESET" "$*"; }
bad()  { printf '%s  FAIL%s  %s\n' "$RED" "$RESET" "$*"; }
step() { printf '\n%s%s%s\n' "$BOLD" "$*" "$RESET"; }
die()  { printf '%sERROR:%s %s\n' "$RED" "$RESET" "$*" >&2; exit 1; }

compose() { docker compose "$@"; }

# ---------------------------------------------------------------------------- helpers

version_ge() { # version_ge <have> <need>: true when have >= need (dotted numbers)
  [ "$(printf '%s\n%s\n' "$2" "$1" | sort -V | head -n1)" = "$2" ]
}

port_free() {
  local port="$1"
  if command -v ss >/dev/null 2>&1; then
    if ss -ltn "sport = :$port" 2>/dev/null | grep -q LISTEN; then return 1; fi
  elif command -v lsof >/dev/null 2>&1; then
    if lsof -iTCP:"$port" -sTCP:LISTEN >/dev/null 2>&1; then return 1; fi
  fi
  return 0
}

ours_on_port() { # true when the port is published by one of this project's containers
  docker ps --filter "name=jeopardy-" --format '{{.Ports}}' 2>/dev/null | grep -q ":$1->"
}

wait_healthy() { # wait_healthy <container> <seconds>
  local name="$1" limit="$2" waited=0 state
  while :; do
    state="$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$name" 2>/dev/null || echo missing)"
    [ "$state" = "healthy" ] && return 0
    [ "$waited" -ge "$limit" ] && { bad "$name is '$state' after ${limit}s (see: ./scripts/dev.sh logs ${name#jeopardy-})"; return 1; }
    sleep 2; waited=$((waited + 2))
  done
}

wait_completed() { # wait_completed <container> <seconds>: one-shot container exited 0
  local name="$1" limit="$2" waited=0 status code
  while :; do
    status="$(docker inspect -f '{{.State.Status}}' "$name" 2>/dev/null || echo missing)"
    if [ "$status" = "exited" ]; then
      code="$(docker inspect -f '{{.State.ExitCode}}' "$name")"
      [ "$code" = "0" ] && return 0
      bad "$name exited with code $code"; docker logs --tail 20 "$name" >&2 || true; return 1
    fi
    [ "$waited" -ge "$limit" ] && { bad "$name did not finish in ${limit}s"; return 1; }
    sleep 2; waited=$((waited + 2))
  done
}

ensure_tools_jar() {
  if [ ! -f "$TOOLS_JAR" ]; then
    step "Building platform tools (first run only)"
    mvn -B -q -f pom.xml -pl tools/platform-tools -am package -DskipTests
  fi
}

# ---------------------------------------------------------------------------- commands

cmd_doctor() {
  step "Prerequisites"
  local failed=0 v
  if command -v docker >/dev/null 2>&1; then
    if docker info >/dev/null 2>&1; then ok "Docker daemon running"; else bad "Docker is installed but the daemon is not running (start Docker Desktop / dockerd)"; failed=1; fi
    if docker compose version >/dev/null 2>&1; then ok "Docker Compose v2"; else bad "Docker Compose v2 missing (docker compose ...)"; failed=1; fi
  else
    bad "Docker not found: install Docker Desktop or Docker Engine"; failed=1
  fi
  if command -v java >/dev/null 2>&1; then
    # The version line, not the first line: JAVA_TOOL_OPTIONS makes the JVM print "Picked up ..." first.
    v="$(java -version 2>&1 | grep -m1 ' version "' | sed -E 's/.*version "([0-9]+).*/\1/')"
    if [ "${v:-0}" -ge 21 ] 2>/dev/null; then ok "Java $v"; else bad "Java 21+ required (found ${v:-unknown})"; failed=1; fi
  else
    bad "Java 21+ not found"; failed=1
  fi
  if command -v mvn >/dev/null 2>&1; then
    v="$(mvn -v 2>/dev/null | head -n1 | sed -E 's/.*Maven ([0-9.]+).*/\1/')"
    if version_ge "${v:-0}" "3.9"; then ok "Maven $v"; else bad "Maven 3.9+ required (found ${v:-unknown})"; failed=1; fi
  else
    bad "Maven 3.9+ not found"; failed=1
  fi
  if command -v node >/dev/null 2>&1; then
    v="$(node -v | tr -d v)"
    if version_ge "$v" "18"; then ok "Node $v (UI)"; else warn "Node 18+ recommended for the UI (found $v)"; fi
  else
    warn "Node not found: only needed for ./scripts/dev.sh ui and UI tests"
  fi
  if command -v python3 >/dev/null 2>&1; then ok "Python 3 (spec traceability check)"; else warn "python3 not found: needed for the spec traceability check"; fi

  step "Ports"
  local p
  for p in 29092 27017 8123 9000 5432; do
    if port_free "$p"; then ok "port $p free"
    elif ours_on_port "$p"; then ok "port $p in use by the Jeopardy stack"
    else bad "port $p is taken by another process (set the matching *_PORT in .env or stop it)"; failed=1; fi
  done
  [ "$failed" -eq 0 ] && printf '\n%sReady.%s Next: ./scripts/dev.sh up\n' "$GREEN" "$RESET"
  return "$failed"
}

cmd_up() {
  local services=("${CORE_SERVICES[@]}")
  for arg in "$@"; do
    case "$arg" in
      --tools) services+=(kafka-ui) ;;
      --bi) services+=(grafana) ;;
      *) die "unknown option for up: $arg" ;;
    esac
  done
  docker info >/dev/null 2>&1 || die "Docker is not running. Run ./scripts/dev.sh doctor"
  step "Starting containers"
  # Naming a profiled service (kafka-ui, grafana) on the command line enables it.
  compose up -d "${services[@]}"
  step "Waiting for services"
  wait_healthy jeopardy-kafka 180 && ok "Kafka on $KAFKA_LOCAL"
  wait_healthy jeopardy-mongo 180 && ok "MongoDB replica set on localhost:27017"
  wait_completed jeopardy-mongo-init 120 && ok "MongoDB schema applied (db/mongo/schema.json)"
  wait_healthy jeopardy-clickhouse 180 && ok "ClickHouse on localhost:8123"
  wait_healthy jeopardy-postgres 120 && ok "Postgres on localhost:5432 (current API only)"
  wait_completed jeopardy-db-migrate 120 && ok "Postgres migrations applied"
  wait_completed jeopardy-kafka-init 120 && ok "Source topics created"
  cmd_topics
  step "Local stack is up"
  cat <<EOF
  Kafka (MSK stand-in)  $KAFKA_LOCAL
  MongoDB               $MONGO_LOCAL_URI
  ClickHouse            http://localhost:8123  (user jeopardy / jeopardy)
  Postgres              localhost:5432/jeopardy (until spec 005)

  Next:  ./scripts/dev.sh status    ./scripts/dev.sh api    ./scripts/dev.sh ui
EOF
}

cmd_topics() {
  ensure_tools_jar
  step "Jeopardy topics (infra/msk/topics.local.json)"
  KAFKA_BOOTSTRAP_SERVERS="$KAFKA_LOCAL" KAFKA_ADMIN_TIMEOUT_MS=30000 \
    java -jar "$TOOLS_JAR" topics --file=infra/msk/topics.local.json | sed 's/^/  /'
}

cmd_schema() {
  local mode="${1:-apply}"
  case "$mode" in apply|verify) ;; *) die "schema takes 'apply' or 'verify'" ;; esac
  step "MongoDB schema: $mode"
  compose run --rm -e MODE="$mode" mongo-init
}

cmd_status() {
  local failed=0
  step "Containers"
  compose ps --format 'table {{.Name}}\t{{.Status}}' || true
  step "Checks"
  if docker exec jeopardy-kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --list >/tmp/jeopardy-topics.$$ 2>/dev/null; then
    for t in jeopardy.journey-events.v1 jeopardy.notifications.v1 domain.order.events flowable.activity.events; do
      if grep -qx "$t" /tmp/jeopardy-topics.$$; then ok "topic $t"; else bad "topic $t missing (./scripts/dev.sh topics)"; failed=1; fi
    done
    rm -f /tmp/jeopardy-topics.$$
  else
    bad "Kafka not reachable"; failed=1
  fi
  if docker exec jeopardy-mongo mongosh --quiet --eval 'quit(rs.status().myState === 1 ? 0 : 1)' >/dev/null 2>&1; then
    ok "MongoDB primary"
    if compose run --rm -e MODE=verify mongo-init >/dev/null 2>&1; then ok "MongoDB schema matches schema.json"; else bad "MongoDB schema drift (./scripts/dev.sh schema verify for details)"; failed=1; fi
  else
    bad "MongoDB not primary"; failed=1
  fi
  if curl -fsS http://localhost:8123/ping >/dev/null 2>&1; then ok "ClickHouse"; else bad "ClickHouse not reachable"; failed=1; fi
  if docker exec jeopardy-postgres pg_isready -q >/dev/null 2>&1; then ok "Postgres"; else bad "Postgres not ready"; failed=1; fi
  if curl -fsS http://localhost:8080/actuator/health >/dev/null 2>&1; then ok "API on :8080"; else warn "API not running (./scripts/dev.sh api)"; fi
  return "$failed"
}

cmd_build() {
  step "Building Java modules (tests skipped)"
  mvn -B -q -f pom.xml -pl libs/jeopardy-kafka-tls,tools/platform-tools,services/jeopardy-engine/engine-core,services/jeopardy-engine/engine-store,services/jeopardy-engine/event-processor,services/jeopardy-engine/engine-app,services/jeopardy-console,services/jeopardy-api -am package -DskipTests
  ok "built"
}

cmd_test() {
  local scope="${1:-quick}"
  case "$scope" in
    quick)
      step "engine-core (pure Java, no Docker)"
      mvn -B -q -f pom.xml -pl services/jeopardy-engine/engine-core -am test
      ok "engine-core"
      if command -v npm >/dev/null 2>&1 && [ -d apps/jeopardy-ui/node_modules ]; then
        step "UI unit tests"; (cd apps/jeopardy-ui && npm test --silent -- --run) && ok "UI"
      else
        warn "UI tests skipped (run: cd apps/jeopardy-ui && npm ci)"
      fi
      ;;
    all)
      docker info >/dev/null 2>&1 || die "Docker is required for the integration tests"
      step "All Java suites (real MongoDB 6.0 and Kafka via Testcontainers)"
      mvn -B -f pom.xml verify
      step "Spec traceability"; python3 scripts/check-spec-trace.py
      if command -v npm >/dev/null 2>&1 && [ -d apps/jeopardy-ui/node_modules ]; then
        step "UI"; (cd apps/jeopardy-ui && npm test --silent -- --run && npx tsc --noEmit)
      fi
      ok "all suites"
      ;;
    *) die "test takes 'quick' or 'all'" ;;
  esac
}

cmd_bench() {
  local seconds="${1:-10}"
  ensure_tools_jar
  step "MongoDB latency benchmark (${seconds}s at 100 tx/s, database jeopardy_bench)"
  MONGODB_URI="$MONGO_LOCAL_URI" java -jar "$TOOLS_JAR" bench --duration="$seconds" --warmup=2 --rate=100 \
    --threads=8 --journeys=2000 --cleanup=true
}

cmd_lanes() {
  ensure_tools_jar
  step "Publishing adapters and workflows from config/"
  MONGODB_URI="$MONGO_LOCAL_URI" java -jar "$TOOLS_JAR" config publish --dir=config --actor=local-dev | sed 's/^/  /'
  step "Applying config/lanes.local.json"
  MONGODB_URI="$MONGO_LOCAL_URI" java -jar "$TOOLS_JAR" lanes apply --file=config/lanes.local.json --actor=local-dev | sed 's/^/  /'
}

cmd_processor() {
  [ -f "$PROCESSOR_JAR" ] || { step "Building the event processor"; mvn -B -q -f pom.xml -pl services/jeopardy-engine/event-processor -am package -DskipTests; }
  step "Event processor on http://localhost:8081 (actuator user ops / local-only password 'local')"
  MONGODB_URI="$MONGO_LOCAL_URI" \
  KAFKA_BOOTSTRAP_SERVERS="$KAFKA_LOCAL" \
  CLICKHOUSE_URL="${CLICKHOUSE_URL:-http://localhost:8123}" \
  CLICKHOUSE_USER="${CLICKHOUSE_USER:-jeopardy}" \
  CLICKHOUSE_PASSWORD="${CLICKHOUSE_PASSWORD:-jeopardy}" \
  ACTUATOR_PASSWORD="${ACTUATOR_PASSWORD:-local}" \
    exec java -jar "$PROCESSOR_JAR"
}

cmd_engine() {
  [ -f "$ENGINE_JAR" ] || { step "Building the journey engine"; mvn -B -q -f pom.xml -pl services/jeopardy-engine/engine-app -am package -DskipTests; }
  step "Journey engine on http://localhost:8082 (actuator user ops / local-only password 'local')"
  MONGODB_URI="$MONGO_LOCAL_URI" \
  KAFKA_BOOTSTRAP_SERVERS="$KAFKA_LOCAL" \
  ACTUATOR_PASSWORD="${ACTUATOR_PASSWORD:-local}" \
    exec java -jar "$ENGINE_JAR"
}

cmd_console() {
  command -v npm >/dev/null 2>&1 || die "Node/npm not found (the console bundles the React UI)"
  if [ ! -f "$CONSOLE_JAR" ] || [ "${1:-}" = "--rebuild" ]; then
    step "Building the UI and the console"
    (cd apps/jeopardy-ui && { [ -d node_modules ] || npm ci; } && npm run build)
    mvn -B -q -f pom.xml -pl services/jeopardy-console -am package -DskipTests
  fi
  step "Console on http://localhost:8083 (local sign-in admin / admin123; Azure AD in every other environment)"
  SPRING_PROFILES_ACTIVE=local \
  MONGODB_URI="$MONGO_LOCAL_URI" \
  KAFKA_BOOTSTRAP_SERVERS="$KAFKA_LOCAL" \
  ACTUATOR_PASSWORD="${ACTUATOR_PASSWORD:-local}" \
    exec java -jar "$CONSOLE_JAR"
}

cmd_produce() {
  step "Sending samples/oms/*.json to the local source topics"
  python3 - "$ROOT/samples/oms" <<'PY' | while IFS=$'\t' read -r topic line; do
import json, pathlib, sys
for f in sorted(pathlib.Path(sys.argv[1]).glob("*.json")):
    s = json.loads(f.read_text())
    value = s["payloadRaw"] if "payloadRaw" in s else json.dumps(s["payload"], separators=(",", ":"))
    print(s["topic"] + "\t" + value)
PY
    printf '%s\n' "$line" | docker exec -i jeopardy-kafka /opt/kafka/bin/kafka-console-producer.sh \
      --bootstrap-server localhost:9092 --topic "$topic" >/dev/null
    ok "$topic"
  done
}

cmd_api() {
  [ -f "$API_JAR" ] || { step "Building the API"; mvn -B -q -f pom.xml -pl services/jeopardy-api -am package -DskipTests; }
  step "API on http://localhost:8080 (admin / admin123 locally)"
  POSTGRES_JDBC_URL="${POSTGRES_JDBC_URL:-jdbc:postgresql://localhost:5432/jeopardy}" \
  KAFKA_BOOTSTRAP_SERVERS="$KAFKA_LOCAL" \
  JEOPARDY_CONFIG_PUBLISH_MODE="${JEOPARDY_CONFIG_PUBLISH_MODE:-POSTGRES}" \
  JEOPARDY_AUTH_REQUIRE_SECURE_SECRETS=false \
    exec java -jar "$API_JAR"
}

cmd_ui() {
  command -v npm >/dev/null 2>&1 || die "Node/npm not found"
  cd apps/jeopardy-ui
  [ -d node_modules ] || { step "Installing UI dependencies"; npm ci; }
  step "UI on http://localhost:5173 (proxies /api to :8080)"
  exec npm run dev
}

cmd_logs() { compose logs -f --tail 100 "$@"; }

cmd_down() { step "Stopping containers (data kept)"; compose --profile tools --profile bi down; }

cmd_reset() {
  if [ "${1:-}" != "--yes" ]; then
    printf 'This deletes all local Kafka, MongoDB, ClickHouse and Postgres data. Type "reset" to continue: '
    read -r answer
    [ "$answer" = "reset" ] || die "cancelled"
  fi
  step "Removing containers and local data volumes"
  compose --profile tools --profile bi down -v
}

usage() { sed -n '3,22p' "$0" | sed 's/^# \{0,1\}//'; }

main() {
  local cmd="${1:-help}"
  [ $# -gt 0 ] && shift
  case "$cmd" in
    doctor) cmd_doctor "$@" ;;
    up) cmd_up "$@" ;;
    status) cmd_status "$@" ;;
    schema) cmd_schema "$@" ;;
    topics) cmd_topics "$@" ;;
    build) cmd_build "$@" ;;
    test) cmd_test "$@" ;;
    bench) cmd_bench "$@" ;;
    lanes) cmd_lanes "$@" ;;
    processor) cmd_processor "$@" ;;
    engine)    cmd_engine "$@" ;;
    console)   cmd_console "$@" ;;
    produce) cmd_produce "$@" ;;
    api) cmd_api "$@" ;;
    ui) cmd_ui "$@" ;;
    logs) cmd_logs "$@" ;;
    down) cmd_down "$@" ;;
    reset) cmd_reset "$@" ;;
    help|-h|--help) usage ;;
    *) usage; die "unknown command: $cmd" ;;
  esac
}

main "$@"
