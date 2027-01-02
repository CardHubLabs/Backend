# 웹·앱과 운영 화면 연동 작업 · V066–V068

이 문서는 프론트엔드 담당자에게 전달하는 작업 목록이다. 모든 API 경로 앞에 `/api/v1`을 붙인다. 기본 응답은 `{ "data": …, "meta": … }`이다. 날짜와 시간은 화면에서 한국 시간으로 표시한다. 운영자 작업은 관리자 권한과 기존 인증·CSRF 규칙을 유지한다.

## 1. 서비스 공개 범위

- [ ] 시작할 때 `GET /selling-policy`를 조회한다. `checkoutEnabled`가 거짓이면 신규 주문 버튼을 닫는다. 주문 조회, 결제 결과 복구, 발송, 환불, 분쟁, 탈퇴 대기는 계속 제공한다.
- [ ] `testMode=true`는 심사용이다. 화면에 테스트 결제임을 표시한다. `businessEnabled=false`이면 사업자 신청과 승인 버튼을 숨긴다. 기존 사업자 주문은 주문 당시 정보와 반품 절차를 유지한다.
- [ ] `checkoutBlockers`는 여러 개가 올 수 있다. `CHECKOUT_DISABLED`, `SANDBOX_DISABLED`, `RELEASE_REVIEW_PENDING`, `AGE_POLICY_PENDING`, `IDENTITY_REVIEW_PENDING`, `IDENTITY_UNAVAILABLE`, `BUSINESS_REVIEW_PENDING`은 운영자가 확인할 진단 값이다. 고객에게는 “현재 새 주문을 받지 않습니다”로 안내한다. 조회 실패 시 결제를 허용하지 않는다.
- [ ] 수수료는 응답의 `feeBps`, `feeWaived`, `feeWaivedUntil`을 유지한다. 이번 버전에 판매 수수료 3% 적용은 포함하지 않았다.
- [ ] iOS와 Android는 각각 `GET /app-config?platform=IOS|ANDROID` 응답으로 최소 빌드, 점검, 기능 허용, 결제 상태를 판단한다. 웹은 앱 설정에 의존하지 않는다.

## 2. 가입, 동의와 본인확인

1. 기존 `GET /users/me` 및 프로필 등록 절차로 가입을 완료한다. 구매·희망가 등록 전에는 `GET /users/me/eligibility`, 판매 등록 전에는 `?selling=true`를 호출한다. `eligible`은 회원의 거래 요건을 의미한다. 구매에는 별도 `checkoutEnabled`, 판매에는 기존 판매자 인증과 매물 조건도 필요하다.
2. `reasons`에 따라 누락된 단계로 이동한다. `ONBOARDING_REQUIRED`는 가입 정보, `TERMS_REQUIRED`와 `PRIVACY_REQUIRED`는 최신 문서, `VERIFICATION_REQUIRED`는 본인확인, `WITHDRAWAL_PENDING`은 탈퇴 대기다. `INACTIVE`와 `BUSINESS_DISABLED`에서는 신규 거래를 제한한다. 기존 거래 문의와 반품은 유지한다.
3. `consentRequired`는 판매 정책에서 읽는다. 회원 응답의 `termsAccepted`, `privacyAccepted`와 문서 버전을 대조한다. 문서를 보여 주고 두 항목 모두 사용자가 동의한 뒤 `POST /users/me/consents`로 보낸다. 과거 동의를 새 버전에 자동 복사하지 않는다.

```json
{
  "termsVersion": "2027-02",
  "privacyVersion": "2027-02",
  "acceptTerms": true,
  "acceptPrivacy": true
}
```

예시 버전은 요청 시점에 받은 `termsVersion`과 `privacyVersion`으로 대체한다. 409이면 정책을 새로 읽는다. `GET /users/me/consents`는 문서별 `document`, `version`, `accepted_at` 내역을 반환한다.

4. `GET /users/me/verification`에서 `available`, `status`, `validUntil`을 확인한다. `available=false`는 연동 준비 중이다. `NONE`, `EXPIRED`, `FAILED`, `REVOKED`이면 새로 시작한다. `PENDING`에서는 재시작 시 기존 요청이 무효화된다는 점을 안내한다.
5. `POST /identity-verifications`에 빈 본문으로 요청하고 `id`, `expiresAt`, `redirectUrl`을 받는다. 로컬 검증에서만 `testCode`를 받는다. `POST /identity-verifications/{id}/complete`에 `{"proof":"발급받은 값"}`을 한 번 보낸다. 로컬에서는 `testCode`가 이 값이다. HTTP 성공만으로 인증 성공을 표시하지 않는다. `status=VERIFIED`와 거래 자격을 다시 확인한다. 실인증 제공자 화면과 복귀 방식은 계약 후 확정한다. 인증 자료를 URL 분석 로그나 저장소에 남기지 않는다.
6. 앱 OAuth에서 등록된 호스트의 `/app/login?error=access_denied&state=…`는 취소, `error=oauth_failed`는 실패다. 먼저 저장한 state와 일치하는지 확인한다. 실패 시 코드 교환을 호출하지 않는다. 잘못된 state나 만료된 요청은 앱 복귀가 없을 수 있어 다시 시작 버튼도 둔다.

## 3. 홈 광고 한 자리

- [ ] 홈 진입 때 한 번 `GET /ads/home?platform=WEB`을 보낸다. 모바일 브라우저는 `MOBILE_WEB`, 앱은 `IOS` 또는 `ANDROID`다. 로그인 쿠키·인증 헤더는 제외한다. 렌더 반복, 사전 로딩, 스크롤 복귀에 따른 재요청을 막는다.
- [ ] `data=null`, 시간 초과, 네트워크 오류, 이미지 실패 시 공간을 접는다. 카드·매물 조회를 기다리게 하지 않는다. 광고와 일반 추천 목록을 섞지 않는다.
- [ ] `label`의 “광고”와 `advertiser`를 표시한다. PC는 `desktopUrl`, 나머지는 `mobileUrl`을 쓰고 대체 문구는 `alternative`다. 두 경로는 API 원점 기준이다. 문자열은 모두 일반 텍스트로 출력한다.
- [ ] `destination`은 승인된 외부 HTTPS 링크다. 웹에서는 새 창의 `rel="sponsored noopener noreferrer"`를 설정하고 앱에서는 외부 브라우저로 연다. 사용자·주문 정보, 광고 토큰을 덧붙이지 않는다.
- [ ] 로드된 배너 면적의 50% 이상이 보이는 상태가 연속 1초 이상 유지될 때 `POST /ads/impressions`에 `{"token":"응답 UUID"}`를 전송한다. 문서나 앱이 백그라운드에 들어가면 타이머를 초기화한다. 클릭 시 같은 본문을 `POST /ads/clicks`로 전송하고 통계 성공을 기다리지 않고 이동한다. 15분이 지난 토큰은 집계하지 않는다.
- [ ] `GET /ads/contact`의 `data.email`로 광고 문의 메일 링크를 만든다. 값이 없으면 링크를 숨긴다. 광고주용 회원가입이나 온라인 결제 단계는 없다.

## 4. 운영자 광고 화면

광고주 연락처와 분쟁 증빙을 열 때 `X-Access-Reason` 헤더를 사용한다. 브라우저에서 한글 사유는 `encodeURIComponent(reason)`으로 한 번 인코딩해서 보낸다. 줄바꿈 없이 250자 이내로 작성한다.

아래 경로에는 `/api/v1/admin`을 붙인다. 일반 사용자에게 운영자 응답을 캐시하거나 공유하지 않는다.

| 화면 | 요청 및 처리 |
| --- | --- |
| 광고주 목록·상세 | `GET /advertisers?page=0`와 `GET /advertisers/{id}`. 상세 열람은 `X-Access-Reason` 헤더에 실제 사유를 보낸다. |
| 광고주 등록·수정 | `POST /advertisers`, `PATCH /advertisers/{id}`에 `brand, company, contact, website, note, enabled, version` 전체를 전송한다. `contact`는 `name,email,phone`이다. 수정하면 기존 진행 광고도 재심사한다. |
| 소재 등록·미리보기 | `POST /ads/creatives`에 JPEG 또는 PNG 바이너리를 직접 보낸다. 파일별 최대 2 MiB다. 반환 UUID로 `GET /ads/creatives/{id}`를 호출한다. 인증된 미리보기만 이용하며 통계 요청은 보내지 않는다. |
| 광고 목록·상세 | `GET /ads?page=0&status=REVIEW&advertiserId=…`, `GET /ads/{id}`를 쓴다. 필터는 선택이다. 한 페이지 50건이다. 조회의 `advertiser_id,desktop_id,mobile_id,starts_at,ends_at,amount_krw,renewed_from`은 요청의 camelCase 키에 대응한다. |
| 등록·수정 | `POST /ads` 또는 `PATCH /ads/{id}`에 아래 전체 본문을 보낸다. 금액 단위는 원이다. 운영자 화면에서 한국 시간 입력을 절대 시각으로 변환한다. |
| 심사·입금·제어 | `POST /ads/{id}/{action}`에 `{"version":1,"reason":"실제 검토 사유"}`를 보낸다. `submit,approve,payment-confirm,pause,resume,cancel`을 지원한다. 응답 후 상세를 다시 조회한다. |
| 지표·이력 | `GET /ads/dashboard`, `GET /ads/{id}/history?page=0`, `GET /ads/{id}/statistics`, `GET /ads/{id}/report.csv`를 사용한다. CSV는 인증 후 파일로 저장한다. |

```json
{
  "advertiserId": "11111111-1111-4111-8111-111111111111",
  "title": "신제품 소개",
  "alternative": "신제품 출시 안내 보기",
  "desktopId": "22222222-2222-4222-8222-222222222222",
  "mobileId": "33333333-3333-4333-8333-333333333333",
  "destination": "https://shop.example.org/new",
  "platforms": ["WEB", "MOBILE_WEB"],
  "startsAt": "2027-04-01T00:00:00+09:00",
  "endsAt": "2027-05-01T00:00:00+09:00",
  "amountKrw": 150000,
  "renewedFrom": null,
  "version": 0
}
```

신규 등록 시 UUID는 서버가 반환한다. 수정·상태 변경에는 조회한 최신 `version`이 필요하다. 409가 오면 덮어쓰지 말고 최신 내역을 제시한다. `status`와 `payment`는 각각 표시한다. 승인 후 입금 대기도 `SCHEDULED`이므로 두 필드를 함께 확인한다. 재계약은 새 등록에서 `renewedFrom`에 같은 광고주의 이전 광고 ID를 넣는다. [광고 운영 절차](advertising.md)를 참고한다.

## 5. 고객지원과 운영 대기열

- [ ] `GET /support/{id}`에서 일반 회원에게는 본인이 제출한 첨부만 반환한다. 상대방의 첨부가 안 보이는 상태를 오류로 처리하지 않는다. `GET /support/{id}/evidence/{file}`에서 운영자는 `X-Access-Reason`을 보낸다. 브라우저 미리보기 URL을 닫을 때 해제한다.
- [ ] `GET /admin/work-queue`에 `AD_REVIEW`, `AD_EXPIRING`, `WITHDRAWAL_OVERDUE` 유형이 추가됐다. 앞의 두 유형의 `id`는 광고 ID이고 마지막은 회원 ID다. `order_id`가 비어 있을 수 있다. 마지막 실행이 없는 작업은 `stale=true`가 될 수 있다.
- [ ] 구매확정 후에도 사업자 주문의 철회 가능 기간이나 미처리 반품이 남으면 기존 탈퇴 요청은 `PENDING`으로 유지된다. 진행 상태 조회, 취소, 기존 거래 처리 경로를 제공한다.
