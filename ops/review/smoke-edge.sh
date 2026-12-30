#!/usr/bin/env bash
# Disposable containers, no exposed ports and no AWS or merchant credentials.
set -euo pipefail
cd -- "$(dirname -- "$0")"
export MSYS_NO_PATHCONV=1
name="foil-check-$$-$RANDOM"
host=review.test
docker network create "$name" >/dev/null
cleanup() {
  docker rm -f "$name-web" "$name-gate" >/dev/null 2>&1 || true
  docker volume rm "$name-cert" >/dev/null 2>&1 || true
  docker network rm "$name" >/dev/null 2>&1 || true
}
trap cleanup EXIT
docker volume create "$name-cert" >/dev/null
docker run -d --name "$name-gate" --network "$name" --network-alias gate --network-alias api --network-alias frontend \
  -v "$name-cert:/tls" -e REVIEW_HOST="$host" node:24-bookworm sleep 300 >/dev/null
docker exec -i "$name-gate" sh -c 'cat >/gate.mjs' <gate.mjs
docker exec -i "$name-gate" sh -c 'cat >/verify.sh' <verify.sh
docker exec "$name-gate" sh -c 'mkdir /invites; openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj /CN=review.test -addext subjectAltName=DNS:review.test -keyout /tls/privkey.pem -out /tls/fullchain.pem 2>/dev/null'
docker exec -d "$name-gate" node /gate.mjs serve
docker exec -d "$name-gate" node -e '
const server = require("node:http").createServer;
server((req,res)=>{res.statusCode=req.url==="/api/v1/webhooks/toss"?401:200;res.end("api");}).listen(8080);
server((req,res)=>res.end("site")).listen(3000);'
docker create --name "$name-web" --network "$name" --network-alias "$host" \
  -v "$name-cert:/etc/letsencrypt/live/$host:ro" -e REVIEW_HOST="$host" -e CDN_DOMAIN=dtest.cloudfront.net \
  -e 'NGINX_ENVSUBST_FILTER=^(REVIEW_HOST|CDN_DOMAIN)$' nginx:stable-alpine sh -c 'mkdir -p /etc/nginx/templates && cp /tmp/source.template /etc/nginx/templates/default.conf.template && exec /docker-entrypoint.sh nginx -g "daemon off;"' >/dev/null
docker cp nginx.conf.template "$name-web:/tmp/source.template"
docker start "$name-web" >/dev/null
sleep 2
docker exec "$name-web" nginx -t || { docker logs "$name-web"; exit 1; }
docker exec -i -e CURL_CA_BUNDLE=/tls/fullchain.pem "$name-gate" bash -e <<'END'
bash /verify.sh review.test
code=$(node /gate.mjs issue 1 | sed -n "s/.*invite: '\\([^']*\\)'.*/\\1/p")
curl -fsS -c /cookie -H 'Origin: https://review.test' -d "code=$code" https://review.test/__review
test "$(curl -fsS -b /cookie https://review.test/api/v1/selling-policy)" = api
test "$(curl -fsS -b /cookie https://review.test/)" = site
echo 'Validated gated site and API through nginx.'
END
