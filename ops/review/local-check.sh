#!/usr/bin/env bash
# Run from a clean workspace with sibling Backend/ and Frontend/. Never reads the deployment JSON.
set -euo pipefail
cd -- "$(dirname -- "$0")"
export MSYS_NO_PATHCONV=1
for script in ./*.sh; do bash -n "$script"; done
CHECK_COMPOSE=1 node --test review.test.mjs
if command -v cfn-lint >/dev/null; then cfn-lint -r ap-northeast-2 -t seoul.yaml
else echo "Install cfn-lint to also validate seoul.yaml locally. The backend CI runs it."; fi
case "${1:-}" in
  "") exit 0 ;;
  --containers) ;;
  *) exit 2 ;;
esac
bash smoke-edge.sh
docker pull postgres:16-alpine
docker build -t foil-review-api:localcheck ../..
docker build -t foil-review-web:localcheck -f ../../../Frontend/Dockerfile.review \
  --build-arg NEXT_PUBLIC_APP_URL=https://review.foil.test \
  --build-arg NEXT_PUBLIC_API_BASE_URL=https://review.foil.test \
  --build-arg NEXT_PUBLIC_CARDHUB_DATA_MODE=live \
  --build-arg NEXT_PUBLIC_CARDHUB_LIVE_SALES=1 \
  --build-arg NEXT_PUBLIC_CARDHUB_UPLOAD_ORIGIN=https://foil-review-check.s3.ap-northeast-2.amazonaws.com \
  --build-arg NEXT_PUBLIC_CARDHUB_PHOTO_ORIGIN=https://review.foil.test \
  --build-arg NEXT_PUBLIC_SUPPORT_EMAIL=qa@foil.test \
  --build-arg NEXT_PUBLIC_TOSS_CLIENT_KEY=test_ck_onlylocalvalue \
  --build-arg NEXT_PUBLIC_FOIL_REVIEW=1 ../../../Frontend
bash smoke-stack.sh
