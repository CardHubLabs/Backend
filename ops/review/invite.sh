#!/usr/bin/env bash
set -euo pipefail
case "${1:-}" in
  issue|examiner|revoke) ;;
  *) echo 'issue <hours> | examiner <hours> | revoke <id>'; exit 2 ;;
esac
gate=$(docker ps -q --filter label=com.docker.compose.project=foil-review --filter label=com.docker.compose.service=gate)
test -n "$gate"
docker exec "$gate" node /gate.mjs "$1" "${2:?hours or id required}"
