#!/usr/bin/env bash
# Run in the deployment environment. Do not print secrets.
set -euo pipefail
errors=0
require_value() {
  local name=$1
  if [[ -z "${!name:-}" ]]; then printf 'Missing %s\n' "$name" >&2; errors=1; fi
}
for key in DB_URL DB_USERNAME DB_PASSWORD JWT_SECRET KMS_KEY_ID S3_BUCKET CLOUDFRONT_BASE_URL \
  CORS_ALLOWED_ORIGINS OAUTH_SUCCESS_URL TOSS_SECRET_KEY TOSS_SECURITY_KEY SWEETTRACKER_API_KEY \
  GOOGLE_CLIENT_ID GOOGLE_CLIENT_SECRET NAVER_CLIENT_ID NAVER_CLIENT_SECRET KAKAO_CLIENT_ID KAKAO_CLIENT_SECRET; do
  require_value "$key"
done
checks=(CARDHUB_PG_APPROVED CARDHUB_MANUAL_SETTLEMENT_APPROVED CARDHUB_OFFERS_VERIFIED
        CARDHUB_AGE_POLICY_VERIFIED CARDHUB_IDENTITY_VERIFIED)
if [[ ${CARDHUB_BUSINESS_ENABLED:-false} == true ]]; then
  checks+=(CARDHUB_BUSINESS_POLICY_VERIFIED CARDHUB_PARTIAL_REFUND_VERIFIED CARDHUB_RETURN_CALENDAR_VERIFIED)
fi
for key in "${checks[@]}"; do
  if [[ "${!key:-false}" != "true" ]]; then printf 'Pending %s\n' "$key" >&2; errors=1; fi
done
profiles=",${SPRING_PROFILES_ACTIVE:-},"
if [[ "$profiles" != *,prod,* || "$profiles" != *,oauth,* || "$profiles" == *,local,* || "$profiles" == *,test,* \
   || "$profiles" == *,review,* || "${CARDHUB_REVIEW_CHECKOUT_ENABLED:-false}" != "false" \
   || "${TOSS_SECRET_KEY:-}" != live_sk_* || ! "${TOSS_SECURITY_KEY:-}" =~ ^[[:xdigit:]]{64}$ \
   || "${PAYMENT_PROVIDER:-toss}" != "toss" \
   || "${CIPHER_PROVIDER:-kms}" != "kms" || "${STORAGE_PROVIDER:-s3}" != "s3" \
   || "${SHIPMENT_PROVIDER:-sweettracker}" != "sweettracker" ]]; then
  printf 'Check production profile and provider settings\n' >&2
  errors=1
fi
if [[ "${CARDHUB_CHECKOUT_ENABLED:-false}" != "false" ]]; then
  printf 'This readiness check requires public checkout to remain disabled\n' >&2
  errors=1
fi
if [[ "$errors" != 0 ]]; then exit 1; fi
printf 'Required settings present. Verify provider credentials, reconciliation and approval evidence separately.\n'
