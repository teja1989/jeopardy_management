#!/usr/bin/env bash
# Rewrites metric-names.txt from the three apps running locally (spec 007, FR-005). Run the 5-item scenario first
# (./scripts/dev.sh scenario) so counters have been incremented and appear. Uses the local-only actuator password.
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
out="$here/metric-names.txt"
pattern='^(jeopardy_|mongodb_driver_|kafka_consumer_fetch_manager_records_lag|jvm_memory_used_bytes|jvm_memory_max_bytes|jvm_gc_pause_seconds|process_cpu_usage|system_cpu_usage|http_server_requests_seconds|executor_|up$|application_ready_time_seconds|process_uptime_seconds|logback_events_total|disk_free_bytes|jvm_threads_live_threads)'
{
  echo "# Prometheus series names exported by the three apps, scraped from a local run of the 5-item scenario"
  echo "# (spec 007, FR-005). Regenerate: deploy/monitoring/scrape-metric-names.sh. Alert rules may only use these."
  for port in 8081 8082 8083; do
    curl -fsS -u "ops:${ACTUATOR_PASSWORD:-local}" "http://localhost:$port/actuator/prometheus" | grep -v '^#' | sed 's/[{ ].*//'
  done | grep -E "$pattern" | sort -u
} > "$out"
echo "wrote $out"
