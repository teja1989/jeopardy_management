#!/usr/bin/env bash
# Deploys one Jeopardy app to the current CF target (spec 007, FR-002). Called by the platform team's pipeline:
#
#   deploy/cloudfoundry/push.sh <env> <app> <jar>
#     env: dev | test | prod      app: event-processor | engine | console
#
# Refuses to run when the vars file holds anything that looks like a secret or a CHANGE_ME placeholder, or when the
# app's Vault service is not in the space. Pushes with the rolling strategy: new instances must pass their health
# check before old ones stop, and a failed check stops the rollout with the old version still serving.
# DRY_RUN=1 prints the cf commands instead of running them.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

die() { echo "push.sh: $*" >&2; exit 1; }
run() {
  if [ "${DRY_RUN:-0}" = "1" ]; then
    echo "+ $*"
  else
    "$@"
  fi
}

[ $# -eq 3 ] || die "usage: push.sh <dev|test|prod> <event-processor|engine|console> <jar>"
env="$1"; app="$2"; jar="$3"

case "$env" in dev|test|prod) ;; *) die "unknown environment '$env' (dev, test or prod)";; esac
case "$app" in event-processor|engine|console) ;; *) die "unknown app '$app' (event-processor, engine or console)";; esac
[ -f "$jar" ] || die "jar not found: $jar"

vars="$here/vars/$env.yml"
manifest="$here/manifest-$app.yml"
[ -f "$vars" ] || die "vars file not found: $vars"
[ -f "$manifest" ] || die "manifest not found: $manifest"

# No secrets in the vars file: keys or values that look like credentials, or URIs carrying a user and password
if grep -Ein '^[[:space:]]*[a-z_]*(password|secret|token|api_key|apikey|private_key|credential)[a-z_]*[[:space:]]*:' "$vars" >&2 \
   || grep -Ein '://[^/[:space:]]+:[^@/[:space:]]+@' "$vars" >&2; then
  die "$vars looks like it contains a secret; secrets belong in Vault (deploy/vault/README.md)"
fi
if grep -n 'CHANGE_ME' "$vars" >&2; then
  [ "${ALLOW_PLACEHOLDERS:-0}" = "1" ] || die "$vars still has CHANGE_ME placeholders (set them, or ALLOW_PLACEHOLDERS=1 for a dry run)"
fi

name="jeopardy-$app"
service="$name-vault"
if [ "${DRY_RUN:-0}" != "1" ]; then
  cf service "$service" >/dev/null 2>&1 || die "service '$service' not found in this space; create it first (runbook: First deploy)"
fi

echo "Deploying $name to $env from $jar"
run cf push "$name" -f "$manifest" -p "$jar" --vars-file "$vars" --var "env=$env" --strategy rolling

policy="$here/autoscaler-$app.json"
if [ -f "$policy" ]; then
  run cf attach-autoscaling-policy "$name" "$policy"
fi
echo "Deployed $name to $env"
