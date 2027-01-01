#!/usr/bin/env bash
# Read-only check for a separate Seoul-enabled project. Never changes the default CLI profile.
set -euo pipefail
profile=${1:?provide a separate Seoul CLI profile}
if [[ $profile == foil || $profile == default || ! $profile =~ ^[a-zA-Z0-9_.-]+$ ]]; then
  echo "Use a separate verified Seoul deployment profile." >&2; exit 1
fi
[[ $(aws configure get region --profile "$profile") == ap-northeast-2 ]]
[[ ${SELECTED_REGION_CONFIRMED:-} == ap-northeast-2 && ${ADVANCED_FEATURES_CONFIRMED:-} == yes ]]
[[ ${BILLING_CHECKED:-} == yes && ${DEPLOYMENT_PROJECT_ID:-} =~ ^[0-9]{12}$ ]]
[[ $(aws sts get-caller-identity --profile "$profile" --region ap-northeast-2 --query Account --output text) == "$DEPLOYMENT_PROJECT_ID" ]]
[[ $(aws freetier get-account-plan-state --profile "$profile" --region ap-northeast-2 --query accountPlanType --output text) == PAID ]]
echo 'Target and plan checked. No resources created.'
