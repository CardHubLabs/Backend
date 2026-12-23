# 백엔드 변경 내역 · V033–V039

**대상**은 `feat/backend-release-readiness` 브랜치의 `8747eff` 이후부터 `2abd889`까지다. 기준일은 2026년 12월 23일이다. 아래는 로컬에서 검증한 구현 내용이며 운영 배포와 실결제 개방은 별도다.

**가장 크게 바뀐 세 가지**

- 같은 카드 번호라도 검색 결과의 그림과 판매 가격이 같은 판본을 가리킨다.
- 결제 응답이 끊기면 결제사에 상태를 조회한다. 승인 결과를 모르는 동안에는 매물 예약을 유지한다.
- 반품이 멈추면 양쪽에 알리고 운영자가 증빙을 검토한다. 분쟁을 종결해도 정산 보류는 별도로 해제한다.

프론트 담당자는 [이번 버전의 연동 우선순위](frontend-integration-guide.md)부터 확인한다. 화면별 작업과 요청 예시는 Frontend 저장소의 `docs/backend-integration-v033-v039.md`에 있다. 이전 기능은 [출시 준비 내역](backend-release-implementation.md)과 [등급별 참고가](reference-prices.md)에 정리했다.

## 1. 검색과 가격

| 상황 | 서버가 반환하는 결과 |
|---|---|
| 검색어가 카드명·번호에 맞지 않음 | 번호가 비어 있는 카드를 포함해 일치하지 않는 행을 제외한다. |
| `리자몽`, `루피`처럼 한글 이름이나 별칭으로 검색 | 게임별 검색 사전을 활용한다. `nameKo`에는 검증된 카드명만 채운다. 정식 명칭을 확인할 수 없으면 비어 있을 수 있다. |
| 일반판이 대표 그림이고 패러렐만 판매 중 | 기본 목록에서는 대표 그림을 유지한다. 대표판에 가격이 없으면 다른 그림의 가격을 붙이지 않는다. |
| `onlyListed=true`, 가격 범위 또는 가격순 정렬 | 조건에 맞는 판매 판본 중 최저 매물가를 기준으로 판본을 고른다. 선택한 그림·판본 ID·가격을 한 행으로 반환한다. 내림차순도 카드마다 선택한 최저가를 큰 순서로 정렬한다. |
| 영문 대표 목록에서 다른 언어의 매물이 판매 중 | 같은 영문 그림에 연결된 언어별 호가를 `activeAsks`에 담는다. `language=EN`에서는 연결된 다른 언어의 호가가 최저가일 수 있다. |

`GET /api/v1/catalog/cards`의 검색어는 `query`다. `editionVariantId`는 선택된 판본이고 `id`는 카드다. 목록에 `editionVersionType`, `printType`, `sourceName`을 추가했다. 상세의 `Variant`에도 `sourceName`을 추가했다. `sourceName`은 원본 판본명이며 한글 정식 명칭과 구분한다.

- [카탈로그 검색](../src/main/java/com/kant/cardhub/catalog/infrastructure/CatalogSearch.java)은 카드마다 보여 줄 판본을 고른 뒤 목록을 정렬하고 페이지를 나눈다.
- [한글 이름 사전](../src/main/java/com/kant/cardhub/catalog/sync/CatalogNames.java)은 워커 시작 시 비어 있는 `name_ko`를 보완한다. 새로 동기화하는 카드에도 같은 기준을 쓴다. 사전을 다시 만들 때만 Backend 루트에서 `node ops/catalog-names.mjs ../Frontend`를 실행한다. 실행 중에는 저장소에 포함된 TSV를 읽는다.
- TCGdex는 요청·관심·매물 등 우선 대상 처리 후 아직 상세를 받지 않은 카드도 순차 수집한다. 도장, 특수 호일, 크기와 세부 판형을 보존한다. `variantId=generated`의 추정 마감은 `UNKNOWN`으로 표시한다. 과거의 포괄적인 판본과 충돌하면 검토 대상으로 남긴다.
- 판본을 식별하기 어려운 외부 가격은 제외한다. TCGplayer 신규 가격 수집과 공개 조회를 중단했다. 외부 참고가와 운영자 확인가는 구매확정 실거래 통계에 합산하지 않는다.
- 공식 현지판이 늦게 들어와도 기존 거래용 판본의 ID를 유지한다. 관리자가 같은 게임·언어·판형을 확인해 연결하면 공식판의 참고가를 함께 읽는다. 별도 매물 이력이 있는 공식판은 연결을 거부한다. 연결을 해제하면 공식판에서 가져온 참고가도 빠진다.

## 2. 매물·회원·알림

| 구분 | 변경 내용 |
|---|---|
| 매물 등록·수정 | 배송비는 0원부터 50,000원까지다. 상품가는 기존 500원부터 100,000,000원까지다. 기존 초과 행은 일괄 수정하지 않고 운영 점검 대상에 포함한다. |
| 감정 인증번호 | 같은 판매자가 같은 감정사·인증번호를 중복 등록하면 `409 CONFLICT`다. 판매 중·예약·숨김·거래 미종결 판매분을 검사한다. 다른 판매자와 겹치면 등록을 허용하고 운영 검토 목록에 기록한다. |
| 사진 | 공개본을 만들 때 위치 정보 등 메타데이터를 제거한다. 본인이 이미 검증하거나 연결한 업로드의 `complete` 재호출은 종전 결과를 반환한다. 발급 후 15분 안에 매물 연결까지 마쳐야 한다. 만료된 대기 사진과 검증 후 하루 이상 미사용 사진의 정리 쿼리를 수정했다. |
| 계정 | 소셜 가입 시 이메일을 공개 별명으로 쓰지 않고 길이를 30자로 제한한다. 나이는 한국 날짜로 계산한다. 정지 회원도 기존 거래·문의에 필요한 일부 경로에 접근할 수 있다. |
| 알림 | 주문에 카드명과 총액, 가격 제안에 카드명·금액과 해당 기한을 표시한다. 구매자가 역제안을 수락했을 때 판매자에게 결제 대기를 안내한다. 휴무 중 등록·가격 변경은 영업 재개 시 유효한 매물만 다시 평가한다. |
| 요청 오류 | 매개변수 형식 오류는 `400`, 지원하지 않는 본문 형식은 `415`로 처리한다. 오류 본문에 `code`, `message`, `traceId`, `fieldErrors`를 담는다. |

## 3. 결제와 환불

[결제 복구](../src/main/java/com/kant/cardhub/payment/application/PaymentApplicationService.java)와 [환불 처리](../src/main/java/com/kant/cardhub/payment/application/RefundTransactionService.java)는 결제사 호출 전후의 DB 처리를 분리한다.

1. 최초 `POST /payments/confirm`만 승인을 요청한다. 동일한 `Idempotency-Key`와 동일한 요청이 다시 오면 저장된 상태를 돌려준다. 같은 키에 다른 내용은 거부한다.
2. `CONFIRMING`과 `UNKNOWN`은 확인 중이다. 재조회는 결제 키로 조회만 하며 조회 실패나 404만으로 예약을 풀지 않는다. 승인 정보의 결제 키·주문번호·금액·결제수단이 맞지 않으면 수동 검토로 넘긴다.
3. 시도 횟수가 10회 이상인데 결과가 계속 불명확하면 자동 재시도를 멈춘다. 관리자는 기존 재조회 API로 다시 확인할 수 있다. 관리자가 직접 실패로 확정하려면 아래 조건을 모두 충족해야 한다.
4. 결제 실패가 확정되면 주문을 취소하고 해당 주문이 보유한 예약을 해제한다. 승인되면 매물을 판매 완료로 전환한다.

**관리자가 결제 실패를 확정할 수 있는 조건**은 `UNKNOWN`, `manualReviewRequired=true`, `providerCode=NOT_FOUND_PAYMENT`, `confirmAttemptCount>=10`, 예약 만료, 최신 시도 횟수 일치다. 주문 당사자는 처리할 수 없다. 결제사에 별도로 확인한 참조번호와 사유를 감사 기록에 남긴다. 서버는 입력한 참조번호의 진위를 자동으로 확인하지 않는다.

| 환불 상황 | 처리 방식 |
|---|---|
| 구매자가 요청한 `REQUESTED` | 관리자 결정을 기다린다. 시간이 지나도 자동 승인하지 않는다. |
| 판매자 취소·관리자 환불이 `REQUESTED`에 멈춤 | 2분 이상 갱신되지 않으면 워커가 재개한다. |
| `PROCESSING` 또는 `UNKNOWN`이 2분 이상 지속 | 같은 환불 요청의 멱등 키를 유지한다. 처리 10회부터 자동 복구를 멈추고 관리자 확인을 기다린다. |
| 결제사 취소 응답 유실·거절 | 이미 취소된 결제는 원거래 정보·전액 취소·잔액 0을 확인한다. 명시적 거절은 원거래 일치, 승인 유지, 잔액 전액을 확인한 뒤에만 실패로 처리한다. |
| 실패 후 다시 신청 | `attempt`를 올리고 `requestedAt`과 처리 횟수를 새로 시작한다. 이전 신청의 늦은 결과는 무시한다. |

## 4. 배송·반품·정산

- 같은 택배사·운송장 번호는 **판매자, 구매자, 배송지 스냅샷**이 모두 같을 때만 여러 주문에 쓸 수 있다. 같은 주소라도 수령인이나 메모 등 저장된 정보가 다르면 거절될 수 있다.
- 택배사 배송 완료 시점이 결제 이후이고 운송장 등록보다 앞서면 완료를 인정한다. 이때 자동확정 계산은 운송장 등록 시점부터 시작한다. 미래 시점이나 과거로 역행하는 이벤트는 무시한다.
- 자동 구매확정은 배송 완료 후 7일 경과와 사전 알림 후 최소 24시간 경과를 모두 요구한다. 분쟁 종결이나 보류 해제 뒤에는 새 알림 기준으로 유예한다. 분쟁 이력이 있으면 이후 구매가 확정돼도 정산을 `HELD`로 생성한다.
- 반품 승인 후 72시간이 지났는데 운송장이 없으면 15분 주기 작업이 구매자와 판매자에게 한 번씩 알린다. 자동 취소·환불은 없다. 운영자는 열린 문의의 증빙과 사유로 아래 조치를 결정한다.

| 운영 조치 | 허용하는 기존 반품 상태 | 변경 후 | 후속 처리 |
|---|---|---|---|
| 반품 취소 | `APPROVED`, `SHIPPED`, `DISPUTED` | `CANCELED` | 문의 종결과 정산 보류 해제는 각각 별도 처리 |
| 반송 정보 정정 | `APPROVED`, `SHIPPED`, `DISPUTED` | `SHIPPED` | 정정한 운송장으로 수령 확인 |
| 분쟁 전환 | `APPROVED`, `SHIPPED`, `RECEIVED` | `DISPUTED` | 환불·문의 종결 차단. 증빙 확인 후 정정 또는 취소 |

`RECEIVED`는 반품 수령만 뜻한다. 환불을 완료해야 해당 상태의 분쟁을 종결할 수 있다. 반품 개입은 주문이 `SHIPPED`, `DELIVERED`, `CONFIRMED` 중 하나이고 분쟁이 열려 있을 때 거래 당사자가 아닌 관리자가 처리한다.

**토스 정산**은 한국 날짜로 결제일부터 어제까지 모든 날의 대사를 요구한다. 결제 당일이나 대사가 누락된 경우 담당 지정·보류 해제·지급을 차단한다. 차액이 있으면 지급을 막고 보류한다. `GET /admin/reconciliation?day=YYYY-MM-DD`의 `synced`와 `differences`를 함께 확인한다. 누락일은 `POST /admin/reconciliation/sync?day=YYYY-MM-DD`로 다시 수집한다. 이미 은행 송금이 진행된 건은 중복 송금하지 않도록 기존 송금 기록·미송금 확인 절차를 따른다.

## 5. 새 API와 기존 응답 변경

아래 경로 앞에는 `/api/v1`이 붙는다. 새 경로 중 시세 일괄 조회는 공개이며 나머지는 관리자 전용이다.

| 메서드와 경로 | 요청 또는 결과 |
|---|---|
| `GET /market/cards/batch` | `variantIds` 1–50개. 판본 UUID를 키로 하는 등급별 통계 배열 |
| `GET /admin/catalog/variants/{englishId}/edition-candidates` | `language=KO` 또는 `JA`, 선택 `q` 최대 100자. 최대 50개 후보 |
| `PUT /admin/catalog/variants/{tradingId}/official-edition` | `officialVariantId`, `reason` 최대 400자. 명시적 `null`로 연결 해제 |
| `GET /admin/certificate-reviews` | `page` 0부터, 50건씩. 매물 ID 쌍과 인증번호, 상태 |
| `GET /admin/orders/{orderId}` | `order`와 `photos` 배열을 반환한다. 사진마다 `listingId`, `url`이 있다. 배송지 원문과 구조화 주소는 비워 둔다. |
| `POST /admin/payments/{id}/confirm-failure` | 결제 ID로 호출. `attempt`, `providerReference` 최대 120자, `reason` 최대 300자 |
| `POST /admin/support/{id}/return-cancel` | 문의 ID로 호출. 같은 문의의 `evidenceId`, `reason` 최대 500자 |
| `PATCH /admin/support/{id}/return-shipment` | 위 증빙·사유와 `tracking.carrierCode`, `tracking.trackingNumber` |
| `POST /admin/support/{id}/return-dispute` | 같은 문의의 `evidenceId`, `reason` 최대 500자 |

| 기존 API | 주요 변경 |
|---|---|
| `GET /users/me/listings` | `status`, `q`, `sort` 추가. 본인 매물 요약에 `pendingOfferCount`, `median30d`, `volume30d` 추가 |
| `POST /payments/confirm`, `GET /orders/{orderId}/payment` | `manualReviewRequired`, `nextReconcileAt` 추가 |
| `GET /admin/refunds` | `manualReviewRequired`, `processingCount`, `requestedAt` 추가. 기존 `attempt`는 신청 차수 |
| `GET /orders/{orderId}`, `GET /users/me/orders`, `GET /users/me/sales` | `refundActor`, `refundStatus`, `openTicketId`, `returnStatus` 추가 |
| `GET /support/{id}` | 문의의 `id`, `body`, `category`, `status`, `orderId`, `orderNo`, 메시지의 `actor_role`, 반품의 `approved_at`과 `overdue_notified_at` 추가 |

## 6. DB 변경과 검증 범위

| 마이그레이션 | 적용 내용 |
|---|---|
| [V033](../src/main/resources/db/migration/V033__catalog_search_and_printing.sql) | 검색 함수·인덱스, 원본 판본명, 기존 상세 재수집 예약 |
| [V034](../src/main/resources/db/migration/V034__listing_safeguards.sql) | 배송비 상한, 인증번호 검토 테이블, 이메일과 같은 닉네임 정리 |
| [V035](../src/main/resources/db/migration/V035__payment_recovery.sql) | 환불 신청 시각, 처리 횟수, 검토 여부와 복구 인덱스 |
| [V036](../src/main/resources/db/migration/V036__delivery_and_returns.sql) | 결제 시각, 합배송, 반품 상태와 개입 이력 |
| [V037](../src/main/resources/db/migration/V037__settlement_sync.sql) | 미수집 날짜와 정산 전 확인이 필요한 주문 조회 뷰 |
| [V038](../src/main/resources/db/migration/V038__paused_listing_events.sql) | 판매자 휴무 중 알림을 보류할 매물 기록 |
| [V039](../src/main/resources/db/migration/V039__official_editions.sql) | 공식 판본 연결, 검증된 참고가 출처 뷰, 추정 판형 정정 |

API와 워커를 같은 버전으로 맞춘다. 예약 작업 풀은 6개 스레드로 늘렸고 결제·환불 복구를 분리했다. `CARDHUB_WORKER_ENABLED`와 대사 작업용 `CARDHUB_RECONCILIATION_ENABLED`를 확인한다. [점검 SQL](../ops/reconcile.sql)은 장기 미확정 결제·환불, 반품 지연·분쟁, 대사 누락, 배송 지연 및 배송비 초과를 검사한다.

**확인 완료** · Java 21의 `check bootJar`, PostgreSQL 통합 테스트, Docker 이미지 빌드, 빈 DB에 Flyway 적용과 재실행, 점검 SQL, 임시 API의 한글·번호·불일치 검색과 시세 일괄 조회가 통과했다. 주요 회귀 테스트는 [검색과 판본](../src/test/java/com/kant/cardhub/market/MarketplacePostgresTest.java), [거래와 운영](../src/test/java/com/kant/cardhub/operations/ReleasePostgresTest.java), [토스 응답 모의 검증](../src/test/java/com/kant/cardhub/payment/infrastructure/TossPaymentGatewayTest.java)에 있다.

**남은 검증** · 토스 테스트 결제와 외부 카탈로그·시세 실시간 호출은 실행하지 않았다. [토스 테스트](../src/test/java/com/kant/cardhub/payment/infrastructure/TossSandboxTest.java)는 새 테스트 주문과 테스트 전용 키가 필요하다. 프론트 실화면과 운영 데이터 이관은 별도 검증 대상이다. 실결제 개방은 계약과 운영 검수 후 결정한다.
