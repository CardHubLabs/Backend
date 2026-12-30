# 프론트 개발 인수인계

## V046–V058 연동 우선순위

Frontend `0fad8c2a3c`를 기준으로 [사업자 주문·품목 반품·묶음 정산과 신규 화면 연동](frontend-integration-v046-v058.md)을 먼저 확인한다. [공개 전 검수](backend-changes-v046-v058.md)에 운영자가 확인할 증빙을 정리했다. 아래는 이전 버전의 이력이다.

## V040–V045 연동 우선순위

Frontend `3fdc798e` 기준이다. 아래 경로 앞에 `/api/v1`을 붙인다. [가격과 거래 처리 기준](backend-changes-v040-v045.md)에서 상태별 처리 이유를 확인할 수 있다.

### 1. 운영자 배송 완료 화면을 함께 배포한다

현재 `features/operations/search-api.ts`의 `markDelivered`는 본문 없이 요청한다. 새 서버에서는 이 요청이 400으로 거절된다. `GET /admin/orders/{orderId}`에서 주문과 함께 오는 `carrierCode`, `trackingNumber`, `shippedAt`, `shipBy`를 보여 주고 증빙을 확인하게 한다.

`POST /admin/orders/{orderId}/shipment/delivered`에 다음 형식의 본문을 보낸다.

```json
{
  "evidenceRef": "배송조회-검토기록-1234",
  "deliveredAt": "2026-12-24T05:30:00Z"
}
```

`evidenceRef`는 1~120자다. 실제 증빙을 찾을 수 있는 참조번호를 받는다. 배송 시각을 모르면 `deliveredAt`을 생략한다. 발송 10일 경과는 운영자에게 확인을 요청하는 기준이다. 사용자의 화면에서 임의로 배송 완료 처리하거나 자동 확정 시계를 시작하지 않는다.

### 2. 주문과 결제에서 오류 코드별로 행동을 안내한다

| 응답 | 처리 |
|---|---|
| 422 `CHECKOUT_DISABLED` | 신규 주문·결제 중단을 안내한다. 이미 접수한 결과 조회는 유지한다. |
| 422 `SELLER_NOT_READY` | 해당 매물을 다시 확인한다. 다른 판매자의 주문까지 막지 않는다. |
| 409 `RESERVATION_LIMIT_EXCEEDED` | 같은 판매자의 대기 주문 또는 전체 5건을 확인할 수 있도록 내 구매 목록을 연다. |
| 429 `RESERVATION_COOLDOWN` | 반복 미결제로 한 시간 동안 새 예약이 제한됨을 안내한다. 기존 주문은 계속 처리한다. |
| 409 `RESERVATION_EXPIRED` | 기존 결제창을 닫고 매물 상태를 갱신한다. |
| 409 `PAYMENT_IN_PROGRESS`, `PAYMENT_ALREADY_PROCESSED` | 주문의 결제 결과를 다시 조회한다. 결제 요청을 새 키로 반복하지 않는다. |

- `GET /users/me`가 `SUSPENDED`를 반환해도 내 주문·판매·문의·정산 조회와 기존 거래 처리로 이동할 수 있어야 한다. 신규 매물 등록과 새 주문은 숨긴다.
- 운영자가 결제 실패를 확인할 때는 기존 `POST /admin/payments/{id}/confirm-failure`에 최신 `confirmAttemptCount`를 `attempt`로 보낸다. `failureConfirmable`을 검토할 때 `UNSUPPORTED_PAYMENT_METHOD`와 `PROVIDER_IDENTITY_MISMATCH`도 고려한다. 승인 여부가 불확실하면 재조회만 허용하고 최종 처리는 서버 응답을 따른다.
- 환불 실패 확정에는 최신 환불 응답의 `attempt`와 `processingCount`, 결제사 확인 번호 `providerReference`와 `reason`을 보낸다. 성공 후 주문과 환불 상태를 다시 읽는다. 실패 확정 요청은 실제 환불을 실행하지 않는다.

### 3. 새 주소 7개를 연결한다

| 요청 | 화면에서 쓸 정보 |
|---|---|
| `GET /admin/work-queue?kind=DELIVERY_DELAY&page=0` | 전체 분류별 `counts`와 선택한 분류의 `items`를 50개씩 받는다. 분류는 생략할 수 있다. 항목 키는 `kind`, `id`, `order_id`, `since`다. |
| `GET /admin/listings/{id}` | 신고·중복 인증번호 검토에 사용한다. `order_id`, `order_no`, `settlement_id`, `settlement_status`, `risk_review_required`로 거래와 지급 보류 여부를 확인한다. |
| `POST /admin/certificate-reviews/{id}/{other}/complete` | 목록의 `listing_id`와 `other_listing_id`를 순서대로 넣고 본문에 `reason`을 보낸다. |
| `POST /admin/orders/{id}/risk-review` | 분쟁 처리 후 검토 사유 `reason`을 보낸다. 지급 보류 해제는 별도 작업이다. |
| `POST /admin/refunds/{id}/confirm-failure` | 미환불을 확인한 운영자가 위의 환불 실패 확정 필드 4개를 보낸다. |
| `GET /admin/verified-prices?staleOnly=true&page=0&size=20` | 오래된 등록가부터 카드명·판본·기준일·출처를 확인한다. 전체 목록은 `staleOnly=false`다. 다음 페이지는 `hasNext`로 판단한다. |
| `GET /market/reference-prices/batch?variantIds=UUID1,UUID2` | 한 번에 판본 1~50개를 받는다. 판본별 값이 없으면 해당 키의 값은 `null`이다. |

대기열 분류는 미발송 `UNSHIPPED`, 배송 지연 `DELIVERY_DELAY`, 결제 `PAYMENT`, 환불 `REFUND`, 답변 대기 `SUPPORT`, 거래 검토 `RISK`, 배송비 초과 `FREIGHT`, 판본 확인 `PRINTING`이다. 주문 날짜나 일부 페이지에서 건수를 추정할 필요가 없다. 결제 정보 없이 만료된 주문은 결제 대기열에서 `id`가 `order_id`와 같으므로 주문 상세로 연결한다.

### 4. 카드 검색과 가격 알림

- `GET /catalog/cards`에서 `price-desc`는 매물가, `reference-desc`는 표시 중인 판본의 미감정 참고가다. `referencePrice`에서 `krwReference`, 출처, 기준 시각, `stale`을 읽는다. 세부 상태를 구분하지 않은 값에는 **미감정 전체 · 상태 미구분**을 붙인다. 가격이 없으면 0원으로 표시하지 않는다.
- `GET /catalog/cards`와 `GET /listings`의 `condition=NEAR_MINT`는 미감정 니어민트 이상이다. 민트도 포함한다. 감정사·감정 등급과 함께 전송하지 않는다. 등급별 시장 응답은 `volume7d`, `volume30d`, `volume90d`, `excludedCount30d`로 집계 구간을 구분한다.
- `POST /price-alerts`에서 `cardVariantId`와 `targetPrice`를 보내면 매물이 없어도 원화 알림을 설정할 수 있다. 500~100,000,000원의 정수만 받는다. `thresholdPercentage`와 `listingId`는 빼고 원하는 상태 또는 감정 등급만 함께 보낸다. 예를 들어 `{"cardVariantId":"40000000-0000-0000-0000-000000000001","gradingCompany":"PSA","grade":"10","targetPrice":50000}`은 해당 PSA 10의 최저 매물가가 5만 원 이하일 때 한 번 알린다. 이미 조건을 만족하면 바로 알린다.
- `features/live/price-alerts-api.ts`의 알림가 계산에서 `targetPrice`가 있으면 해당 값을 그대로 사용한다. 이때 비율과 기준가는 0이다. 비율 알림은 기존 방식대로 계산한다.

### 5. 화면에서 중복 조회를 줄인다

| 화면 | 응답 사용법 |
|---|---|
| 매물·제안 | 매물 상세의 `myOffer`는 본인의 진행 중 제안만 내려온다. 로그인별 응답을 공유 캐시하지 않는다. `GET /users/me/offers`에 선택한 `status`를 보낼 수 있다. |
| 장바구니·관심·제안 | `card`에 판본, 세트, 번호, 희귀도와 이미지가 있다. 장바구니는 `effectiveStatus`로 상태를 표시하고 `available`로 주문 가능 여부를 판단한다. |
| 주문 | 요약과 상세에 `sellerNickname`, `firstItemName`, `itemCount`가 있다. 항목의 `card`는 현재 카탈로그 정보다. 계약 금액과 상태는 주문에 저장된 값을 표시한다. |
| 상점·자산·도감 | 상점에 세트와 판본 정보가 추가됐다. 평가 손익은 시세가 있는 보유분 원가 `pricedCost`를 사용한다. 도감의 `buyableMissingCount`와 `lowestAsk`는 본인 매물을 제외하고 영문 대표 판본에 연결된 언어판을 합산한다. |
| 운영·문의 | 운영 거래에 `card`, 외부 상품 연결 목록에 카드명과 판본 정보가 있다. 문의 목록의 `last_message_at`, `last_author_role`, 상세의 `lastMessageAt`, `lastAuthorRole`, 증빙의 `owner_role`을 사용한다. |
| 알림 | `DELIVERED`, `DELIVERY_DELAY`, `REVIEW_RECEIVED`, `LISTING_MODERATION`의 표시 문구와 이동 경로를 추가한다. |

프론트 계약 사본을 갱신할 때 새 주소 7개와 요청 필드 `evidenceRef`, `targetPrice`를 함께 반영한다. 연동 전이라면 계약 검사에서 미호출 주소와 누락된 요청 필드가 보고된다. 기존 주소·쿼리·응답 필드 검사도 함께 실행한다.

## V033–V039 연동 우선순위

Backend `feat/backend-release-readiness`의 `2abd889`와 Frontend `da769aae` 기준이다. [백엔드 변경 내역과 신규 API 9개](backend-changes-v033-v039.md)에서 요청 조건을 확인할 수 있다. 화면별 수정 파일·요청 예시·인수 체크리스트는 Frontend 저장소의 `docs/backend-integration-v033-v039.md`에 있다.

| 순서 | 프론트에서 반영할 내용 | 확인할 결과 |
|---|---|---|
| 1 | 계약 사본을 대상 커밋에서 다시 추출하고 타입·응답 검사·테스트 데이터를 함께 갱신한다. | `main`에 아직 없는 필드와 새 경로가 검사에 포함된다. |
| 2 | 검색 결과의 `editionVariantId`, 그림, 최저가를 함께 사용한다. 판본별 가격은 기존 시세 영역에 표시한다. | 패러렐만 판매 중인 경우 기본 목록과 가격순에서 각각 올바른 그림이 열린다. |
| 3 | `manualReviewRequired`, `nextReconcileAt`, 주문의 환불·반품 상태와 `openTicketId`를 읽는다. | 결제 확인 중에 재결제를 유도하지 않고, 문의 알림에서 원문까지 바로 열린다. |
| 4 | 반품 `DISPUTED`와 `CANCELED`를 구분하고 증빙 기반 조치·공식 판본 연결·인증번호 검토를 운영 화면에 붙인다. | 반품 취소와 주문 취소를 구분하고, 대사 미수집과 정산 보류 사유를 알 수 있다. |
| 5 | 내 매물은 서버 검색·정렬·페이지를 사용하고, 여러 판본의 시세는 50개씩 묶어 읽는다. | 페이지를 바꿔도 정렬이 유지되고 없는 가격을 0원으로 표시하지 않는다. |

---

## 이전 버전의 기본 연동 기록

2026년 12월 19일 · 확인한 프론트 `main` 커밋 `7e5d1d16` · 대응 백엔드 `release/2027-02`

**프론트 소스는 이번 작업에서 변경하지 않았다.** 아래는 프론트 담당자의 구현 목록이다. 기존 화면과 버튼을 유지하고 데이터 조회·제출과 필요한 상태 표시를 연결한다. [백엔드 변경 및 운영 절차](backend-release-implementation.md)도 함께 확인한다.

## 1. 작업 순서

| 순서 | 대상 | 해야 할 일 |
| --- | --- | --- |
| 1 · 배포 전 필수 | `features/live/contracts.ts`, `sales-api.ts`, `sales.tsx`, 매물 수정 폼 | 등록 시 필수 언어와 앞·뒷면 사진 역할을 보낸다. 수정 시 `version`을 보낸다. 구형 요청은 실패한다. |
| 2 · 거래 전 필수 | `card-detail.tsx`, `card-detail-query.ts`, `variant-market.ts`, 관심·알림 | 선택한 판본 ID로 매물·시세·차트·최근 거래·관심·가격 알림을 함께 바꾼다. |
| 3 · 거래 전 필수 | 프로필, 판매자 신청, 주소록, 주문·결제·배송, 문의, 운영자 | 판본과 주문 상태, 반품·증빙, 지급 담당 지정 및 대사를 연결한다. |
| 4 · 첫 출시 포함 | 자산·도감·판매자 상점·PSA 10 | 라이브 모드에서 비어 있거나 예시 데이터를 쓰는 화면을 실제 API로 교체한다. |
| 5 · 검수 | 모바일·데스크톱·운영자 | 권한, 장애, 새로고침, 재시도, 가격 없는 카드와 환불 복원까지 확인한다. |

기존 프론트 `release/2027-02`에 있는 판매자·주문·운영·문의 화면을 먼저 비교하고 `main`에 필요한 동작만 적용한다. 현재 `main`의 레이아웃과 헤더를 유지한다. API 타입과 알림 종류는 최신 백엔드 계약에 맞춰 갱신한다. 서버 비밀 키는 프론트 환경변수에 넣지 않는다.

### 공통 규칙

- 이하 경로 앞에 `/api/v1`을 붙인다. 표준 성공 응답의 `data`를 사용한다. `features/live`의 API 래퍼가 이미 `data`를 풀어 주는 경우 한 번 더 접근하지 않는다. 증빙 사진 다운로드는 이미지 원본이다.
- 카탈로그, 공개 매물·시세, 공개 상점과 PSA 10은 비로그인 조회가 가능하다. `/users/me/**`, `/holdings`, 거래·업로드·지원 요청은 로그인, `/admin/**`은 관리자 권한이 필요하다. 비공개 조회 캐시는 계정별로 분리하고 로그아웃 때 폐기한다.
- `NEXT_PUBLIC_CARDHUB_DATA_MODE=live`, `NEXT_PUBLIC_API_BASE_URL=http://localhost:8080`, `NEXT_PUBLIC_APP_URL=http://localhost:3000`으로 로컬 라이브 모드를 확인한다. 현재 프론트의 판매 경로에는 `NEXT_PUBLIC_CARDHUB_LIVE_SALES=1`도 필요하다. 운영 플래그는 별도 검수 대상이다.
- 페이지 번호는 0부터다. `items/hasNext`, `items/totalPages`, `content/totalPages`가 서로 다르므로 각 응답 타입을 사용한다. 운영·정산·문의 목록처럼 SQL 행을 직접 반환하는 응답에는 `order_id`, `claimed_by` 등 밑줄 표기 키가 있다.

## 2. 영문 대표와 언어 선택

| 식별자 | 용도 |
| --- | --- |
| `cardId` | 카탈로그 카드 페이지와 상세 준비 |
| `editionVariantId` 또는 선택한 영문 `variant.id` | 현재 그림·판형의 영문 대표 ID다. 판매 등록의 `cardVariantId`에 넣는다. |
| `editions[].variantId` | `JA` 일판, `KO` 한글판, `EN` 영문판의 실제 매물·가격·관심·알림 조회에 사용한다. |
| `listing.id` | 특정 실물 매물의 사진·판매자·가격 제안·장바구니·주문에 사용한다. |

1. `GET /catalog/cards?gameCode=POKEMON&language=EN` 또는 `gameCode=ONE_PIECE`로 목록을 표시한다. 검색어는 `query`, 팩은 `packKey`다. `activeAsks`는 선택한 인쇄본의 언어별 호가다. 가격에 언어를 명시한다. `activeLowestAsk`가 비어 있어도 타 언어 매물이 있을 수 있다.
2. `GET /catalog/cards/{cardId}`와 필요한 경우 `POST /catalog/cards/{cardId}/prepare`로 상세 정보를 확보한다. 클릭한 영문 인쇄본을 유지하고, 영문 대표 이미지는 언어 전환 후에도 예시로 표시한다. 내부 버전 문자열이나 해시를 카드명·버튼에 쓰지 않는다.
3. `GET /catalog/variants/{englishVariantId}/editions`를 조회한다. 아래는 응답의 `data` 예시다.

```json
[
  {"language":"EN","cardId":"30000000-0000-0000-0000-000000000001","variantId":"40000000-0000-0000-0000-000000000001","sellerDeclared":false},
  {"language":"KO","cardId":"30000000-0000-0000-0000-000000000001","variantId":"40000000-0000-0000-0000-000000000042","sellerDeclared":true}
]
```

4. 이 예시에서 일판을 선택하면 일판 매물·시세를 빈 상태로 표시한다. **판매 등록 버튼은 유지한다.** 구매자가 확인할 데이터가 아직 없어도 판매자는 영문 기준 ID와 `JA`를 보내 새 매물을 등록할 수 있다. 등록 성공 후 `editions`, 매물, 호가와 상점 정보를 다시 조회한다.
5. `sellerDeclared=true`는 공식 현지판 정보가 없는 거래용 판본이다. 실물 이미지는 매물의 `images`를 보여 준다. 판매자 사진을 영문 예시 이미지로 덮지 않는다.
6. 언어 전환 시 이전 요청을 취소하거나 응답을 무시한다. 쿼리 키에는 선택한 판본 ID, 상태·감정사·등급·라벨, 정렬과 페이지를 넣는다. 뒤로 가기와 새로고침에서도 선택이 유지되게 한다.

### 선택한 판본으로 함께 조회할 데이터

아래 `{v}`에는 실제 언어에 대응하는 `variantId`가 들어간다.

| API | 화면 처리 |
| --- | --- |
| `GET /listings?cardVariantId={v}&sort=total` | 상품가와 배송비를 구분한다. 감정 매물은 `gradingCompany=PSA&grade=10` 등으로 조회한다. `tier=RAW`는 일반 카드 전체다. 일반 상태별로 가격을 안내할 때는 열려 있는 매물 페이지 일부에서 최저가를 추산하지 않는다. |
| `GET /market/cards/{v}` | `segments`에서 비교 가능한 상태를 고른다. `?condition=NEAR_MINT` 또는 `?gradingCompany=PSA&grade=10`을 보낸다. BGS Black Label 등은 `label`도 정확히 넣는다. |
| `GET /market/cards/{v}/history` | 위 상태 조건을 붙인다. 한국 시간 기준 최근 90일의 일별 중앙값·거래 건수다. 거래가 없는 날짜를 0원으로 만들지 않는다. |
| `GET /market/cards/{v}/trades?limit=20` | 같은 조건으로 최근 거래를 표시한다. 조건 생략 시 해당 언어의 모든 상태가 나온다. |
| `GET /market/cards/{v}/reference-prices/by-segment` | 카드 상세와 판매 등록·수정에서 해당 판본의 구간별 자동·수동 참고가를 한 번에 받는다. [구간과 수집 상태](marketplace-data.md)를 참고한다. |
| `GET /market/cards/{v}/reference-prices` | 일반 카드는 조건 없이, 감정 카드는 감정사·등급·라벨을 지정한다. `provider`, `currency`, `amount`, `sourceUpdatedAt`, `fetchedAt`, `stale`을 확인한다. `krwReference`와 `fxDate`가 있으면 환산액·환율일을 표시한다. |
| `POST` 또는 `DELETE /favorites/card-variants/{v}` | 해당 판본의 관심 등록과 해제 |
| `POST /price-alerts` | `{"cardVariantId":"40000000-0000-0000-0000-000000000042","condition":"NEAR_MINT","thresholdPercentage":10}`처럼 보낸다. 감정 카드에는 `condition` 대신 `gradingCompany`, `grade`, 선택 `label`을 넣는다. |

국내 구매확정 실거래, 현재 판매 호가, 외부 참고가는 각각 별도로 표시한다. [등급별 조회](reference-prices.md)에서 일치하는 가격이 없으면 `data.segments`는 빈 배열이다. 이때 `rawStatus`와 `gradedStatus`로 수집 상태를 안내한다. 기존 단일 구간 조회는 `data`가 빈 배열이다. 다른 언어·판본·등급의 가격으로 대신하지 않는다. `stale` 또는 수집 실패 시 직전 가격에 갱신 지연을 표시한다.

가격 알림의 하락률은 1~99%이며 기본 10%다. 응답의 `segment`는 `*`, 일반 상태 코드 또는 `PSA:10:` 같은 구분값이다. 활성 알림은 최대 20개다.

## 3. 판매 등록과 수정

판매 전 `GET /users/me/seller`의 `ready`를 확인한다. 미신청자는 개인 판매자 신청 화면으로 안내한다. 판매자는 실물 언어를 직접 선택하고 가격을 입력한다.

1. 사진마다 `POST /uploads/presign`에 `{"filename":"front.jpg","contentType":"image/jpeg","fileSize":245320}`을 보낸다. 장당 10MB 이하의 JPEG·PNG·WebP가 가능하다.
2. 받은 `uploadUrl`에 같은 Content-Type과 실제 파일 바이트로 PUT한다. 서명된 외부 URL에 서비스 인증 헤더를 붙이지 않는다.
3. `POST /uploads/{uploadSessionId}/complete`를 호출한다. 성공한 세션만 사용한다. 앞면과 뒷면이 각각 한 장 있어야 하며 나머지 최대 네 장은 `EXTRA`다. 같은 파일을 두 번 올릴 수 없다.
4. `POST /listings` 요청을 아래 형식으로 바꾼다. 예시 ID는 실제 응답으로 치환한다.

```json
{
  "cardVariantId": "40000000-0000-0000-0000-000000000001",
  "language": "KO",
  "cardCondition": "NEAR_MINT",
  "price": 30000,
  "shippingFee": 3000,
  "description": "슬리브에 보관했습니다.",
  "photos": [
    {"uploadSessionId":"10000000-0000-0000-0000-000000000011","side":"FRONT"},
    {"uploadSessionId":"10000000-0000-0000-0000-000000000012","side":"BACK"}
  ]
}
```

- `uploadSessionIds`만 보내던 이전 본문은 사용할 수 없다. `cardVariantId`는 영문 대표, 응답의 `cardVariantId`는 실제 판본이므로 서로 다를 수 있다. `images[].side`가 없는 예전 매물은 정렬 순서대로 표시한다.
- 일반 상태는 `MINT`, `NEAR_MINT`, `LIGHT_PLAYED`, `MODERATELY_PLAYED`, `HEAVILY_PLAYED` 중 하나다. 감정 카드는 `cardCondition`을 빼고 `"grading":{"company":"PSA","grade":"10","certNumber":"12345678"}`처럼 제출한다. 인증번호는 문자열이며 PSA는 필수다. 등급 라벨은 선택 사항이다.
- 상품가 500~100,000,000원, 배송비 0원 이상, 설명 최대 2,000자다. 판매자 기재 감정 정보에 공식 인증 완료 표시를 붙이지 않는다.
- `PATCH /listings/{listingId}`는 최근 조회한 `version`과 상태 또는 감정 정보, 설명, 가격, 배송비를 보낸다. 충돌 시 새 상태를 조회하고 변경점을 확인한다. 언어와 사진 변경은 이 수정 API의 대상이 아니다.
- 상세의 `sellerNickname`, `sellerRating`, `sellerReviewCount`, `sellerConfirmedSales`를 상점과 연결한다. 판매자 사진과 배송비를 결제 직전에도 확인한다.

## 4. 회원·판매자·상점

| 화면 | 연결 내용 |
| --- | --- |
| 프로필 | `GET /users/me`의 `onboardingCompleted` 확인 후 `PATCH /users/me`에 `nickname`, `birthDate`, 명시적으로 동의한 `termsAccepted`를 제출한다. |
| 판매자 신청 | `POST /users/me/seller/verification`에 `sellerType=INDIVIDUAL`, 하이픈 없는 010 전화번호 11자리와 `email`을 보낸다. `PUT /users/me/payout-account`에는 `bank`, 숫자 문자열 `number` 8~20자리, `holder`를 보낸다. |
| 심사 상태 | `GET /users/me/seller`의 `NOT_APPLIED`, `ACCOUNT_REQUIRED`, `PENDING`, `REJECTED`, `APPROVED`를 구분한다. 반려 시 `rejectionReason`과 재신청 동작을 제공한다. 승인 후에도 `ready`를 재확인한다. |
| 내 상점 | `GET /users/me/shop`의 `profile`, `revenue`, `awaitingShipment`, `overdue`, `offers`, `scheduled`, `held`, `paid`, `reserved`, `sold`를 연결한다. `PATCH /users/me/shop`에는 `intro` 최대 300자, `paused`, `pauseReason` 최대 150자를 보낸다. |
| 판매자 공개 상점 | `GET /sellers/{sellerId}`와 `GET /sellers/{sellerId}/listings?sort=recent&page=0&size=24`를 사용한다. `game`, `q`, `price-asc` 또는 `price-desc` 정렬도 지원한다. 휴무 중 기존 주문 관리는 계속 제공한다. |
| 내 정산 | `GET /users/me/settlements?page=0`에서 주문별 상품가·배송비·수수료·순지급액과 지급 상태를 보여 준다. 은행 증빙과 운영자 전용 동작을 판매자에게 노출하지 않는다. |

### 배송지와 주문

`GET /users/me/addresses`, `POST /users/me/addresses`, `PATCH /users/me/addresses/{id}`, `PUT /users/me/addresses/{id}/default`, `DELETE /users/me/addresses/{id}`를 사용한다. 첫 주소가 기본이 된다. 수정에도 전체 주소 본문을 보낸다.

```json
{
  "label": "집",
  "makeDefault": true,
  "address": {
    "recipientName": "김구매",
    "phoneNumber": "01000000000",
    "postalCode": "04524",
    "addressLine1": "서울특별시 중구 예시로 1",
    "addressLine2": "101호",
    "deliveryMemo": "문 앞에 놓아 주세요."
  }
}
```

- `POST /orders` 또는 `POST /orders/group`에는 선택한 주소의 `address` 객체를 `shippingAddressSnapshot`에 넣는다. 기존 문자열 주소를 동시에 보내지 않는다. 나중에 주소록을 수정해도 주문 당시 주소가 유지된다.
- `GET /orders/{orderId}`의 `items[].language`, `englishVariantId`, `grading`, `cardCondition`과 `paymentInFlight`, `shipBy`, `feeBps`, `disputeOpen`, `reviewed`를 사용한다. 과거 주문의 비어 있는 필드를 허용한다. 진행 중인 분쟁에서는 구매확정 동작을 제한한다.
- `POST /payments/confirm`의 `Idempotency-Key`를 같은 결제 재시도에서 유지한다. `202` 또는 `UNKNOWN`, `CONFIRMING`이면 `GET /orders/{orderId}/payment`로 확인한다. 새 결제를 유도하지 않는다.
- 리뷰 작성 시 `AS_DESCRIBED`와 `WORSE_THAN_DESCRIBED`, `FAST_SHIP`과 `LATE_SHIP`은 각각 서로 동시에 선택할 수 없도록 한다.
- 배송 전 구매자 `POST /orders/{id}/refund-request`, 판매자 `POST /orders/{id}/seller-cancel`에는 `reason`을 전달한다. `GET /orders/{id}/refund`로 결과를 확인한다. 주문 단위 전액 환불만 지원한다.

## 5. 분쟁·반품·운영자

1. `POST /support`에 `{"category":"DAMAGED","orderId":"80000000-0000-0000-0000-000000000001","body":"포장이 손상됐습니다."}`를 보낸다. 주문 분쟁 유형은 `FAKE`, `WRONG_ITEM`, `DAMAGED`, `NOT_SHIPPED`, `NOT_RECEIVED`다. 일반 문의는 `OTHER`, 매물 신고는 `LISTING`과 `listingId`, 사용자 신고는 `USER`와 `reportedUserId`를 사용한다.
2. `GET /users/me/support`와 `GET /support/{ticketId}`에서 목록과 `messages`, `evidence`, `returns`를 조회한다. `POST /support/{ticketId}/messages`의 본문은 `{"body":"확인 부탁드립니다."}`다.
3. `POST /support/{ticketId}/evidence`에 JPEG·PNG 바이트를 직접 보낸다. 장당 최대 5MB, 사건당 사용자별 최대 10장이다. `GET /support/{ticketId}/evidence/{fileId}`는 인증된 요청으로 받아 임시 객체 URL로 표시한 뒤 해제한다. 공개 이미지 주소나 분석 로그에 넣지 않는다.
4. 배송 이후 구매자가 `POST /orders/{id}/return`에 `ticketId`와 `reason`을 보낸다. 운영자가 `POST /admin/support/{ticketId}/return-decision`에 `approve`와 `reason`을 제출한다. 승인 후 구매자는 `POST /support/{ticketId}/return-shipment`에 `carrierCode`와 `trackingNumber`를 보낸다.
5. 판매자 또는 운영자는 `POST /support/{ticketId}/return-received`로 수령을 확인한다. 수령 확인과 환불 완료는 별도 상태다. 운영자는 `POST /admin/orders/{orderId}/refund`에 `reason`을 제출한다. 전액 환불 완료 후 `POST /admin/support/{ticketId}/resolve`에 `body`를 보낸다.
6. 인앱 알림 유형 `SELLER_REVIEW`, `RETURN_UPDATE`, `DISPUTE_UPDATE`에 이동 경로를 연결하고 기존 정산·환불 알림을 유지한다.

### 관리자 화면

- `GET /admin/search?kind=ORDER&q=...&status=...`에서 `USER`, `LISTING`, `ORDER`, `PAYMENT`, `REFUND`, `SETTLEMENT`, `SUPPORT`를 검색한다.
- `GET /admin/sellers`에서 신청 건을 확인하고 `POST /admin/sellers/{id}/inspect`에 열람 사유를 보낸다. 승인에는 `verificationId`, `accountId`, `contactsVerified`, `accountOwnerVerified`, `evidenceRef`가 필요하다. 반려는 `POST /admin/sellers/{id}/reject`에 두 ID와 `reason`을 보낸다. 심사 이력은 `GET /admin/sellers/{id}/history`다.
- `GET /admin/settlements`에서 `claimed_by`, `claimed_at`과 보류 여부를 확인한다. `POST /admin/settlements/{id}/claim`에 성공한 담당자만 은행 송금을 진행한다. 이체 후 `pay`에 `reference`, `accountId`, `amount`를 제출한다. 결과 불명 시 자동으로 다시 송금하지 않는다. `cancel-claim`과 `record-transfer`의 처리 조건은 [운영 절차](backend-release-implementation.md)를 따른다.
- `GET /admin/reconciliation?day=YYYY-MM-DD`의 `synced=false`는 미조회다. `differences`의 내역을 운영자에게 보여 주고 `POST /admin/reconciliation/sync?day=YYYY-MM-DD`로 지난 날짜만 다시 조회한다.
- `GET /admin/external-printings`에 있는 연결 상태와 오류를 표시한다. 운영자가 대조한 상품만 `PUT /admin/external-printings/{variantId}`에 `productId`, `reason`으로 연결한다.

## 6. 자산·도감·PSA 10

| 화면 | API와 표시 기준 |
| --- | --- |
| 보유 목록 | `GET /holdings?game=POKEMON`. 실제 판본과 상태별 보유 수량이다. `game` 생략 시 전체 게임을 받는다. |
| 자산 | `GET /users/me/portfolio`. `quantity`, `cost`, `value`, `unrealizedProfit`, `realizedProfit`, `unpriced`, `salesWithoutCost`, `holdings`, `sales`를 사용한다. 항목의 `costBasis`는 총원가, `averageCost`는 평균 단가다. |
| 자산 차트 | `GET /users/me/collection/value-history?range=30d`. `7d`, `30d`, `90d`, `1y` 중 선택한다. `points`의 날짜, 평가액, 원가, 미평가 수량을 표시한다. |
| 도감 | `GET /users/me/dex?game=ONE_PIECE&owned=true&page=0&size=48`. `game`, `setId`, `owned`는 선택이다. `total`과 `owned`는 인쇄본 종류 수, `items[].quantity`는 언어와 상태를 합한 보유 장수다. `packs`는 세트별 진행률에 사용한다. |
| PSA 10 | `GET /games/pokemon/psa10` 또는 `GET /games/one-piece/psa10`. 영문 대표별로 묶은 공개 매물 수와 배송비 포함 최저 총액을 표시한다. 상세 진입 시 `englishVariantId`와 최저 매물의 `language`, `variantId`를 함께 전달한다. |

구매확정·판매확정·전액 환불 후 자산, 도감, 주문 내역, 판매 요약과 관련 시세 캐시를 무효화한다. 원가 없는 판매의 손익과 가격 없는 보유 카드는 미확인으로 표시한다. 서버가 수량을 계산하므로 프론트에서 주문 내역을 다시 합산하지 않는다.

## 7. 프론트 인수 시험

- [ ] 두 게임에서 캐릭터 이름이 같은 다른 일러스트를 연다. 언어 전환 후에도 선택한 그림이 유지되고 호가·최근 거래·차트·알림 대상이 같은 판본이다.
- [ ] 공식 현지판 정보가 없는 영문 카드에서 한글판 첫 매물을 올리고 일판·영문판에 섞이지 않는지 확인한다.
- [ ] 앞·뒷면 누락, 중복 파일, 다른 사용자의 업로드, 중복 PSA 인증번호, 오래된 `version`이 거절된다. 400은 입력 오류, 401은 로그인, 403은 접근 제한, 409는 상태 재조회, 422는 업무 조건 안내로 처리한다.
- [ ] 판매자 반려와 재신청, 휴무·영업 재개, 주소 기본값 변경, 결제 대기 중 새로고침을 확인한다.
- [ ] 묶음 주문의 한 장에 문제가 있어도 전액 환불 안내가 나온다. 다른 사용자는 증빙에 접근할 수 없다. 환불 뒤 양측 보유 수량과 정산이 복원된다.
- [ ] 두 운영자의 지급 담당 지정은 한 명만 성공한다. 지급 도중 분쟁이 발생한 경우 자동 재지급 버튼이 나타나지 않는다.
- [ ] 가격 미확보, 환율 없음, 시세 갱신 지연, 빈 도감, 미평가 자산과 실제 0원을 구분한다.
