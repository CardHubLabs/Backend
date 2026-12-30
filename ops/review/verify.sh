#!/usr/bin/env bash
set -euo pipefail
host=${1:?provide review hostname without https://}
[[ "$host" =~ ^[a-z0-9.-]+\.[a-z]{2,}$ ]] || exit 2
base="https://$host"
status() { curl --max-time 15 -sS -o /dev/null -w '%{http_code}' "$@"; }
test "$(status "$base/__review")" = 200
curl --max-time 15 -fsS "$base/" | grep -q 'action="/__review"'
for path in /api/v1/selling-policy /api/v1/auth/csrf /oauth2/authorization/google /login/oauth2/code/naver; do
  test "$(status "$base$path")" = 401
done
test "$(status "$base/api/v1/webhooks/toss")" = 405
test "$(status -H 'Content-Type: application/json' -d '{}' "$base/api/v1/webhooks/toss")" = 401
test "$(status -H "Origin: $base" -d 'code=invalid' "$base/__review")" = 401
echo "HTTPS, invitation gate and unsigned webhook rejection verified."
