#!/usr/bin/env bash
# Waits until the Central Portal has validated the deployment that a Gradle log says was uploaded.
# Usage: await-validation.sh <gradle log>
# Needs MAVEN_CENTRAL_USERNAME and MAVEN_CENTRAL_PASSWORD (the Portal user token). It never publishes.
set -euo pipefail

log=$1
status_url=${STATUS_URL:-https://central.sonatype.com/api/v1/publisher/status}
attempts=${ATTEMPTS:-60}
pause=${PAUSE_SECONDS:-10}

id=$(sed -n 's/.*deployment id: \([0-9a-f-]\{36\}\).*/\1/p' "$log" | head -n 1)
if [ -z "$id" ]; then
  echo "::error::No deployment id in the Gradle log, so validation cannot be checked"
  exit 1
fi

token=$(printf '%s:%s' "$MAVEN_CENTRAL_USERNAME" "$MAVEN_CENTRAL_PASSWORD" | base64 | tr -d '\n')
echo "::add-mask::$token"

state=UNKNOWN
for ((i = 1; i <= attempts; i++)); do
  response=$(curl -sS --max-time 30 -X POST -H "Authorization: Bearer $token" "$status_url?id=$id" || true)
  state=$(printf '%s' "$response" | jq -r '.deploymentState // "UNKNOWN"' 2>/dev/null || echo UNKNOWN)
  state=${state:-UNKNOWN}
  echo "Deployment $id: $state"
  case "$state" in
    VALIDATED | PUBLISHING | PUBLISHED)
      echo "Validated. Review it and publish it at https://central.sonatype.com/publishing/deployments"
      exit 0
      ;;
    FAILED)
      echo "::error::Central rejected deployment $id. Drop it in the Portal, fix the problem and release again."
      printf '%s' "$response" | jq '.errors // .' || true
      exit 1
      ;;
  esac
  sleep "$pause"
done

echo "::error::Deployment $id was still $state after $((attempts * pause)) seconds. Check the Portal."
exit 1
