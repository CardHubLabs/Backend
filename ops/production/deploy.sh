#!/usr/bin/env bash
# Run via SSM on the production EC2 host only. Default is an inspection, never a release.
set -euo pipefail
umask 077
cd -- "$(dirname -- "$0")"
action=${1:-check}
case "$action" in
  check|deploy|rollback|open|monitor) ;;
  *) echo "check | deploy | rollback | open | monitor"; exit 2;;
esac
[[ $(id -u) == 0 ]]
exec 9>/run/foil-production.lock
flock -n 9
: "${PRODUCTION_SECRET:?set the production secret ARN}"
[[ $PRODUCTION_SECRET =~ ^arn:aws:secretsmanager:ap-northeast-2:[0-9]{12}:secret:[A-Za-z0-9_./+=@-]+$ ]]
[[ $API_IMAGE =~ ^ghcr\.io/cardhublabs/backend@sha256:[0-9a-f]{64}$ ]]
[[ $WEB_IMAGE =~ ^[a-z0-9./_-]+@sha256:[0-9a-f]{64}$ ]]
[[ $EDGE_IMAGE =~ ^(docker\.io/library/)?nginx@sha256:[0-9a-f]{64}$ ]]
token=$(curl -fsS --max-time 3 -X PUT -H 'X-aws-ec2-metadata-token-ttl-seconds: 60' http://169.254.169.254/latest/api/token)
[[ $(curl -fsS --max-time 3 -H "X-aws-ec2-metadata-token: $token" http://169.254.169.254/latest/meta-data/placement/region) == ap-northeast-2 ]]
unset token
[[ -s /etc/foil/rds.pem ]]
install -d -m 700 /run/foil-production /var/lib/foil-production
CONFIG_DIR=$(mktemp -d /run/foil-production/deploy.XXXXXXXX)
trap 'rm -f -- "$CONFIG_DIR"/{app,db,public,worker}.env "$CONFIG_DIR/db.pgpass"; rmdir -- "$CONFIG_DIR"' EXIT
aws secretsmanager get-secret-value --region ap-northeast-2 --secret-id "$PRODUCTION_SECRET" \
    --query SecretString --output text | node check.mjs "$CONFIG_DIR" "$action"
host=$(sed -n 's/^PUBLIC_HOST=//p' "$CONFIG_DIR/public.env")
compose() {
  env -i PATH="$PATH" HOME="$HOME" CONFIG_DIR="$CONFIG_DIR" API_IMAGE="$API_IMAGE" \
    WEB_IMAGE="$WEB_IMAGE" EDGE_IMAGE="$EDGE_IMAGE" \
    docker compose --env-file "$CONFIG_DIR/public.env" -f compose.yaml "$@"
}
query() {
  env -i PATH="$PATH" PGSSLMODE=verify-full PGSSLROOTCERT=/etc/foil/rds.pem PGPASSFILE="$CONFIG_DIR/db.pgpass" \
    PGCONNECT_TIMEOUT=5 psql -h "$(cut -d: -f1 "$CONFIG_DIR/db.pgpass")" -U foil_app -d foil_prod -w -X -qAt -v ON_ERROR_STOP=1 "$@"
}
flag() { grep -qx "$1=true" "$CONFIG_DIR/app.env"; }
push=false
if flag CARDHUB_PUSH_ENABLED; then push=true; fi
links=()
if flag CARDHUB_IOS_ENABLED; then links+=(apple-app-site-association); fi
if flag CARDHUB_ANDROID_ENABLED; then links+=(assetlinks.json); fi
query -c 'select current_database()' | grep -qx foil_prod
if [[ $action == monitor ]]; then
  alerts=$(query -v push="$push" -f monitor.sql)
  if [[ -n $alerts ]]; then printf '%s\n' "$alerts"; exit 1; fi
  exit 0
fi
compose --profile migration config --quiet
test -s "/etc/letsencrypt/live/$host/privkey.pem"
openssl x509 -in "/etc/letsencrypt/live/$host/fullchain.pem" -checkend 86400 -noout
openssl x509 -in "/etc/letsencrypt/live/$host/fullchain.pem" -checkhost "$host" -noout | grep -q 'does match'
for file in "${links[@]}"; do test -s "/etc/foil/production-links/$file"; done
if grep -qx CARDHUB_PUSH_ENABLED=true "$CONFIG_DIR/app.env"; then
  test -s /etc/foil/production-push/service-account.json
fi
[[ $action == check ]] && { echo 'Configuration verified. No services changed.'; exit 0; }
[[ ${RESTORE_VERIFIED:-} == yes && ${RELEASE_APPROVED:-} == yes ]]
if [[ $action == rollback ]]; then [[ ${SCHEMA_COMPATIBLE:-} == yes ]]; fi
if [[ $action == open ]]; then
  [[ ${LIVE_APPROVED:-} == yes ]]
  # Only release the exact tested set of images after the checkout-closed rehearsal.
  [[ $(tail -n1 /var/lib/foil-production/releases.log) == "deploy $API_IMAGE $WEB_IMAGE $EDGE_IMAGE" ]]
  curl -fsS --max-time 10 --resolve "$host:443:127.0.0.1" "https://$host/api/v1/selling-policy" |
    node --input-type=module -e '
      import {readFileSync} from "node:fs";
      const {data}=JSON.parse(readFileSync(0,"utf8"));
      if(data.checkoutEnabled!==false || data.testMode!==false || !Array.isArray(data.checkoutBlockers)
          || data.checkoutBlockers.includes("IDENTITY_UNAVAILABLE")) process.exit(1);
    '
  node --input-type=module - "$CONFIG_DIR/app.env" <<'NODE'
import {readFileSync} from 'node:fs';
import {execFileSync} from 'node:child_process';
const env=Object.fromEntries(readFileSync(process.argv[2],'utf8').trimEnd().split('\n')
  .map(line=>[line.slice(0,line.indexOf('=')),line.slice(line.indexOf('=')+1)]));
execFileSync('bash',['../check-release.sh'],{stdio:'inherit',env:{...env,PATH:process.env.PATH,
  SPRING_PROFILES_ACTIVE:'prod,oauth',CARDHUB_CHECKOUT_ENABLED:'false'}});
NODE
fi
compose --profile migration pull
compose stop edge worker api frontend
trap 'compose stop edge || true' ERR
if [[ $action == deploy ]]; then compose --profile migration run --rm --no-deps migrate; fi
schema=$(cat schema-version)
[[ $schema =~ ^[0-9]+$ ]]
query -c "select max(version::int) from flyway_schema_history where success" | grep -qx "$schema"
start=$(query -c 'select now()')
compose up -d --force-recreate --no-deps api worker frontend
ok=false
for attempt in {1..60}; do
  if compose run --rm --no-deps -T --entrypoint sh edge -ec '
    wget -qO- http://api:8080/actuator/health/readiness | grep -q "\"status\":\"UP\""
    wget -qO- http://frontend:3000/terms >/dev/null
    wget -qO- http://api:8080/api/v1/selling-policy
  ' 2>/dev/null | node --input-type=module -e '
    import {readFileSync} from "node:fs";
    try {
      const {data}=JSON.parse(readFileSync(0,"utf8"));
      if (data.testMode!==false || data.checkoutEnabled!==(process.argv[1]==="open")) process.exit(1);
    } catch {process.exit(1)}
  ' "$action"; then ok=true; break; fi
  sleep 3
done
[[ $ok == true ]]
for attempt in {1..30}; do
  jobs=$(query -v push="$push" -v since="$start" -f ../review/worker-ready.sql)
  [[ $jobs == ready ]] && break
  sleep 3
done
[[ $jobs == ready ]]
compose ps --status running --services | grep -qx worker
if [[ $action == open ]]; then
  reconciliation=$(query -f ../reconcile.sql)
  alarms=$(query -v push="$push" -f monitor.sql)
  [[ -z $reconciliation && -z $alarms ]]
  for platform in IOS ANDROID; do
    if flag "CARDHUB_${platform}_ENABLED"; then
      query -c "select count(*) from app_releases where platform='$platform' and features_enabled and not maintenance" | grep -qx 1
    fi
  done
fi
compose run --rm --no-deps edge nginx -t
compose up -d --force-recreate --no-deps edge
for file in "${links[@]}"; do
  curl -fsS --retry 5 --retry-connrefused --max-time 10 --resolve "$host:443:127.0.0.1" \
    "https://$host/.well-known/$file" | cmp - "/etc/foil/production-links/$file"
done
printf '%s %s %s %s\n' "$action" "$API_IMAGE" "$WEB_IMAGE" "$EDGE_IMAGE" >>/var/lib/foil-production/releases.log
echo 'Production services verified.'
