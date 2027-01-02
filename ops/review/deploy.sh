#!/usr/bin/env bash
# Launch only on the review EC2. No defaults for the target secret or version.
set -euo pipefail
umask 077
cd -- "$(dirname -- "$0")"
test "$(id -u)" = 0 || { echo 'Run on the review host as root.' >&2; exit 1; }
: "${REVIEW_SECRET:?set the review configuration secret ARN}"
[[ $REVIEW_SECRET =~ ^arn:aws:secretsmanager:ap-northeast-2:[0-9]{12}:secret:[A-Za-z0-9_./+=@-]+$ ]]
[[ -s /etc/foil/rds.pem ]]
exec 9>/run/foil-review.lock
flock -n 9 || exit 1
install -d -m 700 /run/foil-review /var/lib/foil
install -d -m 700 -o 1000 -g 1000 /var/lib/foil/invites
export CONFIG_DIR
CONFIG_DIR=$(mktemp -d /run/foil-review/deploy.XXXXXXXX)
trap 'rm -f -- "$CONFIG_DIR"/{app,db,public,worker}.env "$CONFIG_DIR/db.pgpass"; rmdir -- "$CONFIG_DIR"' EXIT
aws secretsmanager get-secret-value --region ap-northeast-2 --secret-id "$REVIEW_SECRET" \
  --query SecretString --output text | node check.mjs - "$CONFIG_DIR"
read_field() { sed -n "s/^$1=//p" "$CONFIG_DIR/$2.env"; }
host=$(read_field REVIEW_HOST public)
test -s "/etc/letsencrypt/live/$host/privkey.pem"
openssl x509 -in "/etc/letsencrypt/live/$host/fullchain.pem" -checkend 86400 -noout
openssl x509 -in "/etc/letsencrypt/live/$host/fullchain.pem" -checkhost "$host" -noout | grep -q 'does match'
for repo in ../.. ../../../Frontend; do
  test -z "$(git -C "$repo" status --porcelain)" || { echo 'Use clean, reviewed checkouts.' >&2; exit 1; }
done
export RELEASE
RELEASE="$(git -C ../.. rev-parse --short=12 HEAD)-$(git -C ../../../Frontend rev-parse --short=12 HEAD)-$(sha256sum "$CONFIG_DIR/public.env" | cut -c1-12)"
compose() {
  env -i PATH="$PATH" HOME="$HOME" RELEASE="$RELEASE" CONFIG_DIR="$CONFIG_DIR" \
    docker compose --env-file "$CONFIG_DIR/public.env" -f compose.yaml "$@"
}
compose --profile migration config --quiet
review_db() {
  env -i PATH="$PATH" PGSSLMODE=verify-full PGSSLROOTCERT=/etc/foil/rds.pem \
    PGPASSFILE="$CONFIG_DIR/db.pgpass" PGCONNECT_TIMEOUT=5 \
    psql -h "$(cut -d: -f1 "$CONFIG_DIR/db.pgpass")" -U foil_app -d foil_review -w -X -qAt -v ON_ERROR_STOP=1 "$@"
}
review_db -c 'select current_database()' | grep -qx foil_review
echo "Review package $RELEASE"
case "${1:-check}" in
  check) exit 0 ;;
  build) compose build api; compose build frontend; compose pull edge gate; exit 0 ;;
  deploy|rollback) ;;
  *) echo "check | build | deploy | rollback"; exit 2 ;;
esac
docker image inspect "foil-api:$RELEASE" "foil-web:$RELEASE" >/dev/null
if [[ $1 == rollback && ${SCHEMA_COMPATIBLE:-} != yes ]]; then
  echo "Verify rollback schema compatibility first." >&2
  exit 1
fi
compose stop edge worker api frontend gate
if [[ $1 == deploy ]]; then
  compose --profile migration run --rm --no-deps migrate
fi
start_time=$(review_db -c 'select now()')
compose up -d --no-build --force-recreate api worker frontend gate
# From inside the private network confirm the effective policy, independent of browser configuration.
ok=false
for attempt in {1..60}; do
  if compose exec -T gate node --input-type=module - "$(read_field CARDHUB_REVIEW_CHECKOUT_ENABLED app)" <<'NODE'
try {
  const get = async url => (await fetch(url,{signal:AbortSignal.timeout(3000)})).json();
  const ready = await get('http://api:8080/actuator/health/readiness');
  const { data } = await get('http://api:8080/api/v1/selling-policy');
  const web = await fetch('http://frontend:3000/terms',{signal:AbortSignal.timeout(5000)});
  if(ready.status!=='UP'||data.testMode!==true||data.checkoutEnabled!==(process.argv[2]==='true')||!web.ok) process.exit(1);
} catch { process.exit(1); }
NODE
  then ok=true; break; fi
  sleep 3
done
[[ $ok = true ]] || { echo 'Application not ready. Edge remains stopped.' >&2; exit 1; }
compose ps --status running --services | grep -qx worker
if [[ $1 == deploy ]]; then
  for attempt in {1..30}; do
    push=$(read_field CARDHUB_PUSH_ENABLED app)
    jobs=$(review_db -v push="${push:-false}" -v since="$start_time" -f worker-ready.sql)
    [[ $jobs == ready ]] && break
    sleep 3
  done
  [[ $jobs == ready ]] || { echo 'Worker did not report a successful run. Edge remains stopped.' >&2; exit 1; }
fi
compose run --rm --no-deps edge nginx -t
compose up -d --force-recreate --no-deps edge
sleep 2
if ! bash verify.sh "$host"; then compose stop edge; exit 1; fi
printf '%s %s\n' "$(date -u +%FT%TZ)" "$RELEASE" >>/var/lib/foil/releases.log
echo "Verified $RELEASE"
