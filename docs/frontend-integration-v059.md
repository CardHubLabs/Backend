# V059 비공개 심사 사이트 프론트엔드 작업 목록

**심사자가 일회용 초대 코드로 접속해 사업자 정보를 확인하고 테스트 결제와 품목별 반품까지 진행할 수 있어야 한다.** 이 문서는 백엔드 브랜치에 포함된 API와 배포 설정을 기준으로 작성했다. 프론트 구현과 화면 검수는 프론트 팀에서 별도로 진행한다.

API 경로 앞에는 `/api/v1`을 붙인다. 성공 응답은 `data`에서 읽는다. 표의 필드명은 실제 응답에 맞춰 대소문자와 밑줄을 그대로 썼다.

## 1. 심사 사이트와 로그인부터 준비한다

- [ ] 프론트 저장소 루트에 `Dockerfile.review`와 `.dockerignore`를 준비한다. 빌드에 로컬 `.env*`, 인증 정보, `.git`, `.next`, `node_modules`가 섞이지 않게 한다. 컨테이너는 `0.0.0.0:3000`에서 서비스한다. [Compose 설정](../ops/review/compose.yaml)의 `frontend`와 `x-public`을 기준으로 한다.
- [ ] 아래 공개 인자를 빌드 시점에 받고 실행 환경에도 동일하게 적용한다. 서버 렌더링에서만 `FOIL_INTERNAL_API_URL=http://api:8080`을 사용한다. 내부 주소와 서버 비밀값을 브라우저에 넘기지 않는다.
- [ ] 초대 확인은 앞단의 `/__review`가 처리한다. 초대 후 기존 소셜 로그인과 `/auth/callback` 흐름을 유지한다. 초대 만료 시 API가 본문 없는 401을 반환할 수 있다. 세션 갱신이 불가능하면 재시도를 멈추고 초대 화면으로 안내한다. 초대 코드와 쿠키를 로그에 남기지 않는다.
- [ ] 상단과 결제 화면에 ‘비공개 심사 · 테스트 결제’를 표시한다. 푸터에 Foil 운영자와 문의처를 표시하고 이용약관·개인정보·반품 안내로 연결한다. 내부 검수 중 비어 있는 사업자 정보는 임의로 채우지 않는다.

| 공개 빌드 인자 | 프론트에서 사용할 값 |
| --- | --- |
| `NEXT_PUBLIC_APP_URL`, `NEXT_PUBLIC_API_BASE_URL` | 같은 심사 사이트의 HTTPS 주소. API 경로를 한 번만 붙인다. |
| `NEXT_PUBLIC_CARDHUB_DATA_MODE`, `NEXT_PUBLIC_CARDHUB_LIVE_SALES`, `NEXT_PUBLIC_FOIL_REVIEW` | 각각 `live`, `1`, `1`. 새 주문 가능 여부는 아래 판매 정책까지 확인한다. |
| `NEXT_PUBLIC_CARDHUB_UPLOAD_ORIGIN`, `NEXT_PUBLIC_CARDHUB_PHOTO_ORIGIN` | 업로드는 전달받은 S3 원본 주소, 검증된 사진 표시는 심사 사이트의 `/media/` 경로를 사용한다. |
| `NEXT_PUBLIC_TOSS_CLIENT_KEY` | `test_ck_`로 시작하는 테스트 클라이언트 키만 허용한다. 웹훅 서명과 결제 승인·취소는 백엔드가 처리한다. |
| `NEXT_PUBLIC_SUPPORT_EMAIL`, `NEXT_PUBLIC_FOIL_OPERATOR` | 문의 이메일과 [운영자 공개 정보](../ops/review/config.example.json)의 `OPERATOR` 객체다. 후자는 Base64URL을 풀고 UTF-8 JSON으로 읽는다. |

## 2. 주문과 결제 버튼을 판매 정책에 맞춘다

주문 진입과 결제 직전에 `GET /selling-policy`를 새로 조회한다. 아래 기준은 심사 사이트에 적용한다.

| 응답 또는 상황 | 화면 동작 |
| --- | --- |
| `testMode=true`, `checkoutEnabled=true` | 테스트 키와 사업자 고지를 확인한 뒤 테스트 주문·결제 버튼을 연다. |
| `checkoutEnabled=false` 또는 HTTP 422 `CHECKOUT_DISABLED` | 새 주문과 결제를 막고 중단 안내를 표시한다. 기존 주문 조회, 가능한 취소, 문의와 반품은 유지한다. |
| `testMode=false`, 필드 누락, 조회 실패, 키 불일치 | 결제창을 열지 않는다. 설정 확인 안내와 정책 재조회만 제공한다. |
| 승인 결과가 불확실하거나 같은 요청을 다시 누른 경우 | 주문 상태를 먼저 조회한다. 주문 생성이나 결제 승인을 자동 반복하지 않는다. |

## 3. 개인사업자 신청과 판매자 고지를 연결한다

- [ ] 개인 신청은 기존 `POST /users/me/seller/verification`을 유지한다. 국내 개인사업자는 `POST /sellers/business-applications`로 신청하고 `PUT /users/me/payout-account`로 계좌를 등록한다. `GET /users/me/seller`의 `ready`로 판매 가능 여부를 판단한다.
- [ ] 신청 본문의 `business`에는 `name`, `owner`, `registrationNo`(숫자 10자리), `mailOrderRegistration`, `address`, `supportPhone`, `supportEmail`, `returnAddress`를 보낸다. 최상위 `contactPhone`, `contactEmail`, `registrationProofRef`, `ownerProofRef`는 비공개다. 서류 원본은 전송하지 않고 증빙 참조값만 보낸다.
- [ ] 운영자 목록 `GET /admin/sellers`의 `seller_type`으로 `INDIVIDUAL`과 `SOLE_TRADER`를 구분한다. 사업자는 `POST /admin/sellers/{id}/business-inspection`에 열람 사유 `reason`을 보내고, 필요하면 `POST /admin/sellers/{id}/inspect`로 연락처와 계좌를 확인한다.
- [ ] 사업자 승인 시 `POST /admin/sellers/{id}/business-verification`의 `review`에 최신 `verificationId`, `accountId`, `contactsVerified`, `accountOwnerVerified`, `evidenceRef`를 넣는다. 최상위 `registrationChecked`, `ownerChecked`, `domesticSoleTrader`는 운영자가 각각 확인한다. 목록의 `verification_id`, `account_id`가 변경되면 다시 심사한다.
- [ ] 상점·매물·주문 직전에는 `GET /sellers/{id}/business`의 공개 정보를 표시한다. 정상 응답의 `data=null`과 조회 실패를 구분한다. 조회 실패 시 결제를 보류한다. 주문 상세에는 `GET /orders/{id}/business`의 주문 당시 `business`, `policyVersion`, `withdrawalDays`, `withdrawUntil`을 사용한다. 기한이 비어 있으면 날짜를 추정하지 않는다.

## 4. 사업자 주문은 반품할 카드를 선택하게 한다

구매자에게 `SHIPPED`, `DELIVERED`, `CONFIRMED` 상태의 사업자 주문에서 품목 선택을 제공한다. 개인 판매자 주문은 기존 `POST /orders/{id}/return` 경로를 유지한다. 사업자 주문은 한 장을 샀거나 전체를 반품해도 아래 복수형 경로를 쓴다.

1. 주문의 `items[].id` 중 `returnedAt`이 없는 항목만 선택한다. 카드 번호나 매물 ID를 보내면 안 된다. 한 주문에서 처리 중인 반품은 한 건만 허용한다.
2. `POST /orders/{id}/returns/estimate`에 아래 형식으로 보낸다. 사유는 `WITHDRAWAL`, `WRONG_ITEM`, `DAMAGED`, `FAKE` 중 하나이며 설명은 1~500자다. 기존에 같은 구매자·주문·사유로 열린 분쟁이 있으면 `ticketId`를 추가한다.

```json
{
  "itemIds": ["00000000-0000-4000-8000-000000000001"],
  "category": "DAMAGED",
  "reason": "묶음 중 한 장의 모서리가 파손됐습니다."
}
```

3. 응답의 상품가 `goods`, 원배송비 환급액 `shipping`, 환불액 `amount`, 환불 뒤 결제 잔액 `remaining`, 반송비 부담자 `returnPayer`를 표시한다. `BUYER`는 구매자, `SELLER`는 판매자다. 반송비 금액을 임의로 차감하지 않는다. 품목이나 사유를 바꾸면 견적을 다시 받는다.
4. 구매자가 확인하면 같은 본문을 `POST /orders/{id}/returns`에 한 번 보낸다. 응답의 `ticketId`로 문의를 열고 `estimate`를 표시한다. 응답이 끊기거나 409가 오면 주문·환불 내역부터 다시 읽는다.

**금액 확인 예시**

상품가 10,000원과 20,000원, 원배송비 3,000원을 결제한 주문에서 첫 장만 반품하면 환불액은 10,000원, 잔액은 23,000원이다. 이후 남은 장까지 반품하면 원배송비를 포함한 23,000원을 환불하고 잔액은 0원이 된다.

## 5. 반품 승인과 환불 완료를 구분한다

`GET /support/{ticket}`의 `returns[].item_refund`가 참이면 일반 전액 환불 버튼을 숨긴다. 아래 `{ticket}`에는 문의 ID를 사용한다.

| 담당 | API와 처리 조건 |
| --- | --- |
| 운영자 | `POST /admin/support/{ticket}/return-decision`에 `approve`, `reason`을 보낸다. 반품 승인 후에는 구매자에게 반송을 안내한다. |
| 구매자 | 반품 상태가 `APPROVED`이면 `POST /support/{ticket}/return-shipment`에 `carrierCode`, `trackingNumber`를 보낸다. |
| 판매자 또는 운영자 | 반품 상태가 `SHIPPED`이면 실물 확인 후 `POST /support/{ticket}/return-received`로 수령을 기록한다. |
| 운영자 | `GET /admin/returns/{ticket}`에서 `items`, `amount`, `remaining`, `refund_due_at`을 확인한다. `return_status=RECEIVED`이면서 `state=REQUESTED`일 때만 환불 버튼을 열고 `POST /admin/returns/{ticket}/refund`에 `reason`을 보낸다. |

- [ ] 환불 상태 `PROCESSING`과 `UNKNOWN`은 ‘결과 확인 중’으로 표시한다. 백엔드 워커가 결제사 기록을 재조회한다. 프론트에서는 같은 티켓의 상세만 갱신하고 환불 요청을 자동 재전송하지 않는다.
- [ ] 환불 상태 `APPROVED`이면 주문과 환불 이력을 갱신한다. 잔액이 있으면 반품한 품목만 완료로 표시한다. 주문 전체의 환불 완료 여부는 갱신된 주문 상태로 판단한다. `CLOSED`는 문의에서 거절·취소 사유를 확인한다.
- [ ] 주문 당사자는 `GET /orders/{id}/refunds`의 `status`, `item_ids`, `amount`, `remaining`, `return_payer`, `requested_at`, `decided_at`, `completed_at`, `refund_due_at`을 읽는다. 일반 환불은 `item_ids`가 빈 배열이고 품목별 필드는 null일 수 있다.
- [ ] 운영자 `GET /admin/work-queue`에서 `ITEM_REFUND`와 `RECOVERY`는 행의 `id`로 반품 상세에, `order_id`로 주문에 연결한다. `workers`의 `item-refunds`, `refund-deadlines`가 `stale`이면 지연을 표시한다. 심사 환경에서는 지급 선점·이체·이체 증빙·회수 등록을 제공하지 않는다.

## 6. 프론트 인수 검사

- [ ] 초대 만료·회수 뒤 API 접근이 막히고 로그인이나 세션 갱신이 반복되지 않는다.
- [ ] `/`, `/login`, `/terms`, `/privacy`가 정상 응답하고 약관 HTML에 ‘비공개 심사’가 표시된다. 심사 제출 전 운영자 정보와 공개 연락처를 확인한다.
- [ ] 결제 중단, 정책 조회 실패, 환경 불일치에서는 결제창이 열리지 않는다. 허용 상태에서만 토스 테스트 결제 성공·실패·취소를 확인한다.
- [ ] 개인과 개인사업자의 주문 전 고지를 비교한다. 주문 뒤 판매자 정보가 바뀌어도 주문 당시 고지가 유지되고 비공개 연락처와 증빙은 공개 화면에 나오지 않는다.
- [ ] 두 장 중 한 장만 반품한 뒤 남은 한 장까지 반품한다. 중복 신청, 처리 결과 미확정, 반품 거절·취소, 이미 환불된 품목 재선택도 확인한다.
- [ ] 프론트의 API 계약 사본을 이번 백엔드 커밋으로 갱신하고 화면 테스트와 타입 검사, 빌드를 실행한다. 두 저장소의 검수 커밋과 결과를 함께 기록한다.

기존 상점·후기·제안·검색 및 정산 연동은 [V046–V058 안내](frontend-integration-v046-v058.md)를 참고한다. 심사 환경 구동과 통합 검사는 [배포 절차](../ops/review/README.md)에 정리했다.
