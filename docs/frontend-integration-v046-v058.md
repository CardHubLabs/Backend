# V046–V058 프론트 연동 안내

> 이 문서는 V058 당시의 비교 결과다. 심사 환경의 판매 정책, 사업자 정보, 품목별 반품, 환불 상태와 운영 화면은 [V059 프론트엔드 작업 목록](frontend-integration-v059.md)을 먼저 확인한다.

프론트 `0fad8c2a3c`와 비교했다. 경로 앞에는 `/api/v1`을 붙인다. 새 주소 전체 목록은 문서 끝에 있다. 기존 프론트의 요청 주소·메서드, 쿼리, 본문, 읽는 응답 필드는 호환된다. 새 주소를 호출하는 화면이 아직 없어 새 백엔드 사본으로 돌린 계약 검사 중 미연결 주소 검사가 실패한다. 화면별로 연결한 뒤 사본을 갱신하고 다시 확인한다.

## 1. 결제와 환불부터 연결한다

- `GET /users/me/orders`, `GET /users/me/sales`에 `status`를 전달할 수 있다. 목록의 `shipBy`, `reviewed`와 주문 상세의 `approvedAt`, `paymentMethod`, `items[].returnedAt`를 사용한다. 구조화된 주소가 있는 발송 전 결제 완료 주문에만 배송 메모 수정을 제공한다. `409`면 주문을 다시 읽는다.
- 중복 예약과 전체 한도는 `RESERVATION_LIMIT_EXCEEDED`, 반복 미결제에 따른 일시 제한은 `RESERVATION_COOLDOWN`으로 안내한다. 결제 결과가 불확실하면 주문 상세를 다시 조회한다. 새 주문 생성이나 새 결제 키 발급을 자동 재시도하지 않는다.
- 매물·상점과 결제 직전에 판매자의 `/sellers/{id}/business`를 확인한다. 사업자 주문 상세는 `/orders/{id}/business`에서 주문 시점 고지 정보와 철회 기한을 읽는다. 조회 실패를 일반 판매자로 처리하지 않는다.
- 사업자 묶음 주문에서 부분 반품을 신청할 때 선택값은 `items[].id`다. 이미 반품된 품목을 제외한다. 같은 본문으로 먼저 견적을 받고 품목·상품가·원배송비·반송 운임 부담 주체·잔액을 보여 준 다음 신청한다.

```json
{
  "itemIds": ["00000000-0000-4000-8000-000000000001"],
  "category": "DAMAGED",
  "reason": "카드 모서리가 파손돼 도착했습니다."
}
```

사유는 `WITHDRAWAL`, `WRONG_ITEM`, `DAMAGED`, `FAKE`다. 기존에 같은 주문·사유로 연 분쟁이 있으면 `ticketId`를 추가한다. 새 신청은 응답의 `ticketId`를 문의·운송장 화면에 넘긴다. 기본 기간이 지났어도 하자 접수 경로는 남긴다.

운영자 승인 → 구매자의 반송 운송장 → 판매자 또는 운영자의 수령 확인 순으로 기존 문의 API를 쓴다. 운영자가 `GET /admin/returns/{ticket}`로 품목·잔액과 수령을 확인한 다음 `POST /admin/returns/{ticket}/refund`로 처리한다. `UNKNOWN`은 결과 확인 중이며 같은 티켓으로 재조회한다. `APPROVED` 후 주문·후기·보유·매출을 다시 읽는다. 환불 이력은 `/orders/{id}/refunds`에서 `item_ids`, `requested_at`, `decided_at`, `completed_at`, `refund_due_at`을 사용한다. 일반 주문 전체 환불은 `item_ids`가 빈 배열이다.

## 2. 사업자 심사와 정산을 분리한다

- 사업자 신청의 `business`에는 `name`, `owner`, `registrationNo`, `mailOrderRegistration`, `address`, `supportPhone`, `supportEmail`, `returnAddress`를 보낸다. 사업자 번호와 전화번호에는 숫자만 보낸다. 개인 연락처와 증빙 참조는 별도 필드로 받아 비공개로 유지한다.
- 운영자 열람은 사유를 남긴다. 승인 본문의 `review`에는 현재 `verificationId`, `accountId`, `contactsVerified`, `accountOwnerVerified`, `evidenceRef`가 필요하다. 등록증·대표·국내 개인사업자 여부를 각각 확인한다. 법인 신청은 받지 않는다.
- `GET /admin/work-queue`의 `WATCH`는 검토 표시다. `RISK`는 지급 제한 사유가 있는 주문이다. `PAYOUT`에서도 지급 전 계좌와 보류 사유를 재검사한다. 정지 판매자는 거래 검토와 본인·계좌 확인 후 해당 주문만 보류 해제한다. 다른 주문이나 계정 상태를 변경하지 않는다.
- `GET /admin/settlements?status=SCHEDULED&sort=oldest`에서 동일 계좌끼리 선택한다. `withdraw_until`이 지나지 않은 사업자 주문은 지급하지 않는다. `watch_reasons`는 운영자에게만 보여 준다. 미회수액은 `item_recovery_due`다.
- 새 묶음마다 `requestId`를 생성하고 재시도 때 재사용한다. 서버가 선점한 목록·합계·계좌를 확인한 다음 외부 이체 증빙을 `pay`로 등록한다. 미송금이 확인된 경우만 `cancel`을 사용한다. 송금 도중 보류된 주문은 이체 증빙을 확인하고 `record-transfer`를 사용한다. 이후 반품에 따른 회수는 해당 티켓에 기록한다.
- 관리자 검색 결과에 회원 `role`, 주문 `autoConfirmHeld`, 차단을 반영한 매물 상태가 들어간다. 숨긴 매물 사진은 관리자 상세의 `images`에서 확인한다. 배송 기한 전 알림 `SHIPMENT_DUE`와 초과 알림 `SHIPMENT_OVERDUE`를 구분한다.

## 3. 카드·상점·후기·제안 화면을 연결한다

- 카드 목록은 `query` 또는 `q`, `color`, `cost`, `cardType`, `sort=popular`를 받는다. `editionVariantId`와 그림을 한 쌍으로 쓴다. `otherAsks`를 사용하면 다른 판본의 매물가를 얻기 위해 카드마다 재조회할 필요가 없다. `reference-desc`는 미감정 참고가 순서다. 개별 검증 가격 수정·삭제는 `sourceVariantId`와 기존 가격 ID를 사용한다.
- 상점은 닉네임 검색과 팔로우를 지원한다. `reviewCount`는 후기 수, `reviewerCount`는 서로 다른 작성자 수다. `sold90d`, `onTime90d`, `sellerCancelled90d`, `followerCount`를 구분한다. 주문 후기는 주문별 조회로 확인한다. 공개에서 사라진 후기가 이미 작성된 상태일 수 있다.
- 제안 설정에는 현재 `version`을 보내고 변경 충돌 시 다시 읽는다. 최저 제안가는 500원 이상이고 판매가 이하다. `offerAgreed`가 켜지면 예비 제안을 받되 두 번째 합의는 막는다. 수락 후에도 다른 구매자가 먼저 결제할 수 있다.
- 구매 희망가는 판매자에게 자동 체결 권한을 주지 않는다. `variantId`로 언어·판본을 고정하고 미감정은 `minCondition`, 감정은 `company`·`grade`와 필요한 경우 `label`을 보낸다. 공개 최고가 조회도 같은 조건이다. 가격은 배송비 제외 원화다. 등록자가 직접 취소하거나 7일 후 만료된다. 일치하는 판본에 희망가가 없으면 `data`는 null이다.
- 매물 상세의 `verification`에서 PSA 결과를 읽는다. `MATCH`는 PSA 기록 일치다. `MISMATCH`, `DEACTIVATED`, `NOT_FOUND`는 검토 안내를 표시한다. `PENDING`, `UNAVAILABLE`, `UNSUPPORTED`는 위험 배지 없이 조회 링크가 있을 때만 제공한다. 운영자 확인과 매물 차단은 별도 동작이다.
- 보유 항목의 `itemIds`에서 한 장을 골라 `REGRADE` 또는 `REMOVE`를 적용한다. 요청별 UUID를 재사용해 중복 적용을 방지한다. 관심 언어 설정은 `KO`, `EN`, `JA` 중 선택하며 빈 배열이면 기존 판본 기준으로 알림을 받는다.

## 4. 검색 통계와 운영 점검

프론트의 `app/api/events/route.ts`는 현재 자체 로그를 쓴다. 개인정보 안내 검수 후 같은 출처의 이 경로에서 서버의 `POST /events`로 전달한다. 쿠키·인증 헤더는 전달하지 않는다. 브라우저의 사용자 에이전트는 봇 판별에 사용한다. UUID 형식의 `deviceId`와 `lib/track.ts` 이벤트 배열을 보낸다. 본문은 16 KiB, 한 요청은 최대 20건이며 성공 응답은 204다. 기기별 분당 60건 한도, 같은 카드·매물의 30분 중복 제외를 적용한다.

카드 조회 수는 `views7d`, `views30d`, 관심 추가는 `watches30d`다. 판매자 전용 매물 통계는 `viewers7d`로 고유 기기 수를 준다. 인기 검색어는 최근 7일에 결과가 있고 기기 3개 이상에서 검색한 단어 중 최대 10개다. 주문자 수나 거래 수로 표시하지 않는다. 빈 검색 결과와 판매·결제 입력 오류는 운영자만 조회한다.

## 연결할 새 주소

아래는 최신 백엔드로 임시 사본을 생성해 `tests/live-backend-contract.test.ts`에서 확인한 미연결 주소다. 실제 연결 후 프론트 폴더에서 `npm.cmd run contract:pull -- ../Backend WORKTREE`로 사본을 갱신한다. 화면에서 사용하지 않을 주소만 담당자와 협의해 사유를 기록한다. 필드명은 선택 필드까지 포함한다.

| 메서드와 경로 | 입력 |
| --- | --- |
| `DELETE /sellers/{id}/follow` | 없음 |
| `GET /admin/certificate-warnings` | 쿼리 page |
| `GET /admin/events/funnel` | 없음 |
| `GET /admin/printing-reviews/{id}` | 없음 |
| `GET /admin/returns/{ticket}` | 없음 |
| `GET /admin/review-reports` | 쿼리 page |
| `GET /admin/search-misses` | 없음 |
| `GET /admin/settlement-batches/{id}` | 없음 |
| `GET /admin/shipments/duplicates` | 쿼리 page |
| `GET /cards/{id}/bids/top` | 쿼리 variantId, minCondition, company, grade, label |
| `GET /certs/{company}/{certNumber}` | 없음 |
| `GET /listings/{id}/stats` | 없음 |
| `GET /orders/{id}/business` | 없음 |
| `GET /orders/{id}/refunds` | 없음 |
| `GET /orders/{orderId}/review` | 없음 |
| `GET /search/popular` | 없음 |
| `GET /sellers` | 쿼리 q, page |
| `GET /sellers/{id}/business` | 없음 |
| `GET /selling-policy` | 없음 |
| `GET /users/me/bids` | 쿼리 page |
| `GET /users/me/following` | 쿼리 page |
| `PATCH /listings/{id}/offer-settings` | 본문 offersEnabled, minOfferPrice, version |
| `PATCH /orders/{orderId}/shipping-memo` | 본문 deliveryMemo |
| `POST /admin/listings/{id}/certificate-review` | 본문 reason |
| `POST /admin/orders/{id}/watch-review` | 본문 reason |
| `POST /admin/printing-reviews/{id}` | 본문 expectedCardId, fingerprint, evidence, retire, priceVerified, verifiedName, targetCardId |
| `POST /admin/returns/{ticket}/recover` | 본문 reference, amount |
| `POST /admin/returns/{ticket}/refund` | 본문 reason |
| `POST /admin/reviews/{id}/moderation` | 본문 hidden, reason |
| `POST /admin/sellers/{id}/business-inspection` | 본문 reason |
| `POST /admin/sellers/{id}/business-verification` | 본문 review, registrationChecked, ownerChecked, domesticSoleTrader |
| `POST /admin/settlement-batches` | 본문 requestId, accountId, settlementIds |
| `POST /admin/settlement-batches/{id}/cancel` | 본문 reason |
| `POST /admin/settlement-batches/{id}/pay` | 본문 reference, amount, accountId |
| `POST /admin/settlement-batches/{id}/record-transfer` | 본문 reference, amount, accountId |
| `POST /bids` | 본문 variantId, minCondition, company, grade, label, price |
| `POST /bids/{id}/cancel` | 없음 |
| `POST /events` | 본문 deviceId, events |
| `POST /holdings/adjustments` | 본문 requestId, itemId, action, company, grade, label |
| `POST /notifications/read` | 본문 referenceType, referenceId, types, until |
| `POST /orders/{id}/returns` | 본문 itemIds, category, reason, ticketId |
| `POST /orders/{id}/returns/estimate` | 본문 itemIds, category, reason, ticketId |
| `POST /reviews/{id}/reports` | 본문 reason |
| `POST /sellers/business-applications` | 본문 business, contactPhone, contactEmail, registrationProofRef, ownerProofRef |
| `POST /sellers/{id}/follow` | 없음 |
| `POST /support/{id}/withdraw` | 없음 |
| `PUT /users/me/favorite-languages` | 본문 languages |
