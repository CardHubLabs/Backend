#!/usr/bin/env bash
# Disposable containers, no exposed ports and no AWS or merchant credentials.
set -euo pipefail
cd -- "$(dirname -- "$0")"
export MSYS_NO_PATHCONV=1
name="foil-check-$$-$RANDOM"
host=prod.test
docker network create "$name" >/dev/null
cleanup() {
  docker rm -f "$name-web" "$name-gate" >/dev/null 2>&1 || true
  docker volume rm "$name-cert" >/dev/null 2>&1 || true
  docker network rm "$name" >/dev/null 2>&1 || true
}
trap cleanup EXIT
docker volume create "$name-cert" >/dev/null
docker run -d --name "$name-gate" --network "$name" --network-alias gate --network-alias api --network-alias frontend \
  -v "$name-cert:/tls" -e PUBLIC_HOST="$host" node:24-bookworm sleep 300 >/dev/null
docker exec "$name-gate" sh -c 'mkdir /invites; openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj /CN=prod.test -addext subjectAltName=DNS:prod.test -keyout /tls/privkey.pem -out /tls/fullchain.pem 2>/dev/null'
docker exec -d "$name-gate" node -e '
const server = require("node:http").createServer;
server((req,res)=>{res.statusCode=req.url==="/api/v1/webhooks/toss"?401:200;res.end("api");}).listen(8080);
server((req,res)=>res.end("site")).listen(3000);'
docker create --name "$name-web" --network "$name" --network-alias "$host" \
  -v "$name-cert:/etc/letsencrypt/live/$host:ro" -v "$name-cert:/etc/foil:ro" -e PUBLIC_HOST="$host" -e CDN_DOMAIN=dtest.cloudfront.net -e ADMIN_CIDR=192.0.2.88/32 \
  -e 'NGINX_ENVSUBST_FILTER=^(PUBLIC_HOST|CDN_DOMAIN|ADMIN_CIDR)$' nginx:stable-alpine sh -c 'mkdir -p /etc/nginx/templates && cp /tmp/source.template /etc/nginx/templates/default.conf.template && exec /docker-entrypoint.sh nginx -g "daemon off;"' >/dev/null
docker cp nginx.conf.template "$name-web:/tmp/source.template"
docker exec "$name-gate" sh -c 'mkdir /tls/links; echo "[]" >/tls/links/assetlinks.json; echo "{}" >/tls/links/apple-app-site-association'
docker start "$name-web" >/dev/null
sleep 2
docker exec "$name-web" nginx -t || { docker logs "$name-web"; exit 1; }
docker exec -i -e CURL_CA_BUNDLE=/tls/fullchain.pem "$name-gate" bash -e <<'END'
base=https://prod.test
test "$(curl -fsS "$base/.well-known/assetlinks.json")" = '[]'
test "$(curl -fsS "$base/.well-known/apple-app-site-association")" = '{}'
status() { curl --max-time 10 -sS -o /dev/null -w '%{http_code}' "$@"; }
test "$(status "$base/.well-known/privkey.pem")" = 404
test "$(status "$base/api/v1/admin/work-queue")" = 403
test "$(status "$base/api/v1/webhooks/toss")" = 405
test "$(curl -fsS "$base/api/v1/app-config?platform=IOS")" = api
test "$(curl -fsS "$base/")" = site
curl -fsS "$base/app/login?code=redacted" | grep -q 'Return to Foil'
head -c 5242880 /dev/zero >/tmp/sample
test "$(status -H 'Content-Type: image/png' --data-binary @/tmp/sample "$base/api/v1/support/00000000-0000-0000-0000-000000000000/evidence")" = 200
test "$(status --data-binary @/tmp/sample "$base/api/v1/listings")" = 413
echo 'Production edge verified with local stubs.'
END
