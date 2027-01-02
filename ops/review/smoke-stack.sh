#!/usr/bin/env bash
# Starts existing, locally built images with disposable PostgreSQL. No outbound network.
set -euo pipefail
export MSYS_NO_PATHCONV=1
name="foil-offline-$$-$RANDOM"
api_image=${1:-foil-review-api:localcheck}
web_image=${2:-foil-review-web:localcheck}
docker image inspect "$api_image" "$web_image" postgres:16-alpine node:24-bookworm >/dev/null
docker network create --internal "$name" >/dev/null
cleanup() {
  if [[ $? -ne 0 ]]; then
    for service in api worker web; do docker logs "$name-$service" 2>&1 | tail -n 8 | cut -c1-450 || true; done
  fi
  for service in api worker web db; do docker rm -fv "$name-$service" >/dev/null 2>&1 || true; done
  docker network rm "$name" >/dev/null 2>&1 || true
}
trap cleanup EXIT
docker run -d --name "$name-db" --network "$name" --network-alias db \
  -e POSTGRES_USER=foil_app -e POSTGRES_DB=foil_review -e POSTGRES_PASSWORD=dummy postgres:16-alpine >/dev/null
for i in {1..30}; do docker exec "$name-db" pg_isready -U foil_app -d foil_review >/dev/null && break; sleep 1; done
db=(--network "$name" -e DB_URL=jdbc:postgresql://db:5432/foil_review -e DB_USERNAME=foil_app -e DB_PASSWORD=dummy)
docker run --rm "${db[@]}" -e CARDHUB_MIGRATE_ONLY=true "$api_image" >/dev/null
args=("${db[@]}" -e SPRING_PROFILES_ACTIVE=review,oauth -e SPRING_FLYWAY_ENABLED=false
  -e AWS_REGION=ap-northeast-2 -e AWS_EC2_METADATA_DISABLED=true -e JWT_SECRET=offline-only-testing-credential-for-smoke
  -e TOSS_SECRET_KEY=test_sk_onlylocalvalue -e TOSS_SECURITY_KEY="$(printf '%064d' 0)"
  -e CARDHUB_REVIEW_CHECKOUT_ENABLED=true -e CARDHUB_RECONCILIATION_ENABLED=true
  -e KMS_KEY_ID=alias/review -e S3_BUCKET=foil-review-check -e CLOUDFRONT_BASE_URL=https://review.foil.test/media
  -e CORS_ALLOWED_ORIGINS=https://review.foil.test -e OAUTH_SUCCESS_URL=https://review.foil.test/auth/callback
  -e GOOGLE_CLIENT_ID=dummy -e GOOGLE_CLIENT_SECRET=dummy -e KAKAO_CLIENT_ID=dummy -e KAKAO_CLIENT_SECRET=dummy
  -e NAVER_CLIENT_ID=dummy -e NAVER_CLIENT_SECRET=dummy -e JAVA_TOOL_OPTIONS=-XX:ActiveProcessorCount=2)
docker run -d --name "$name-api" --network-alias api "${args[@]}" -e CARDHUB_WORKER_ENABLED=false "$api_image" >/dev/null
docker run -d --name "$name-worker" "${args[@]}" -e CARDHUB_WORKER_ENABLED=true \
  -e SPRING_MAIN_WEB_APPLICATION_TYPE=none "$api_image" >/dev/null
docker run -d --name "$name-web" --network "$name" --network-alias frontend \
  -e FOIL_INTERNAL_API_URL=http://api:8080 "$web_image" >/dev/null
docker run --rm -i --network "$name" node:24-bookworm node --input-type=module <<'NODE'
import assert from 'node:assert/strict';
import {createHmac} from 'node:crypto';
const url="http://api:8080/api/v1/";
for(let tries=0;tries<45;tries++) {
  try { if((await fetch(url+"selling-policy")).ok) break; } catch {}
  await new Promise(resolve=>setTimeout(resolve,2000));
}
const {data} = await (await fetch(url+"selling-policy")).json();
assert.equal(data.testMode,true);
assert.equal(data.checkoutEnabled,true);
const webhook=await fetch(url+"webhooks/toss",{method:"POST",headers:{"Content-Type":"application/json"},body:"{}"});
assert.equal(webhook.status,401);
const time=new Date().toISOString();
const body=JSON.stringify({eventType:'PAYMENT_STATUS_CHANGED',data:{status:'DONE',paymentKey:'unrelated'}});
const signature=createHmac('sha256','0'.repeat(64)).update(body+':'+time).digest('base64');
const signed=await fetch(url+'webhooks/toss',{method:'POST',body,headers:{'Content-Type':'application/json',
  'tosspayments-webhook-transmission-time':time, 'tosspayments-webhook-signature':'v1:'+signature}});
assert.equal(signed.status,200);
assert.equal((await signed.json()).data.reconciliationEnqueued,false);
const auth=await fetch("http://api:8080/oauth2/authorization/google",{headers:{"X-Forwarded-Host":"review.foil.test","X-Forwarded-Proto":"https","X-Forwarded-Port":"443"},redirect:"manual"});
assert.equal(new URL(auth.headers.get("location")).searchParams.get("redirect_uri"),"https://review.foil.test/login/oauth2/code/google");
for (const path of ["/terms","/privacy","/login","/"]) {
  const res = await fetch("http://frontend:3000"+path);
  assert.equal(res.ok,true,path+" "+res.status);
  const html = await res.text();
  if (path==="/terms") assert.match(html,/비공개 심사/);
}
console.log("Review API, policy, unsigned webhook, OAuth redirect and Next.js OK");
NODE
for i in {1..30}; do
  ok=$(docker exec -i "$name-db" psql -U foil_app -d foil_review -v since=epoch -At -v ON_ERROR_STOP=1 <"$(dirname "$0")/worker-ready.sql")
  if [[ $ok == ready ]]; then
    echo 'Review worker heartbeat OK'
    docker exec -i "$name-db" psql -X -U foil_app -d foil_review <"$(dirname "$0")/review-check.sql" >/dev/null
    exit 0
  fi
  sleep 2
done
exit 1
