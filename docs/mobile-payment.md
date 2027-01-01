# 앱에서 주문하고 결제 결과 복구하기

웹과 앱 모두 기존 주문과 토스 승인 API를 사용한다. 사용자가 구매하는 상품은 배송되는 실물 카드다. [토스 결제 흐름](https://docs.tosspayments.com/guides/v2/get-started/payment-flow)에 맞춰 구매자 인증 후 서버가 승인 결과를 확인한다. 실결제는 계약과 운영 검수 후 별도로 연다.

## 결제 순서

1. `GET /api/v1/app-config?platform=ANDROID` 또는 `IOS`에서 `checkoutEnabled`와 `testMode`를 확인한다. 앱 요청에 `Authorization`과 `X-App-Build`를 보낸다.
2. 구매 버튼을 눌렀을 때 UUID 등 고유한 `Idempotency-Key`를 만들고 `POST /api/v1/orders` 또는 `/api/v1/orders/group`에 사용한다. 단건은 `listingId`와 선택 사항인 `offerId`, 묶음은 `listingIds`를 보낸다. 배송지는 웹에서 사용하는 `shippingAddressSnapshot` 구조를 따른다. 요청이 끝나기 전에 앱이 종료될 수 있으므로 요청 키를 먼저 보존한다. 키는 최대 100자의 영숫자 및 `_.:-`이며 개인정보를 넣지 않는다.
3. 같은 구매자와 같은 요청 키, 같은 주문 내용이면 기존 주문을 반환한다. 배송지·품목 등을 바꿔 같은 키를 보내면 409가 발생한다. 예약 시간이 연장되지 않는다. 네트워크가 끊겼을 때는 같은 키와 본문으로 재시도한다. 웹의 기존 주문 요청은 헤더를 생략해도 된다.
4. `POST /api/v1/orders/{id}/payment-attempts`로 `orderId`, `tossOrderId`, `amount`, `expiresAt`, `idempotencyKey`를 받는다. 다른 회원의 주문, 만료, 이미 승인 처리 중인 건은 진행할 수 없다. 결제 시작 전 재호출은 기존 시도 키를 반환한다. 주문 생성 키와 결제 승인 키를 각각 구별해 저장한다.
5. 토스 결제창의 주문번호에는 `tossOrderId`, 금액에는 서버의 `amount`를 쓴다. 앱 복귀 경로는 같은 환경의 HTTPS `/app/payment/success`와 `/app/payment/fail`이다. 앱은 외부 결제 앱 호출과 복귀를 실제 단말에서 확인한다. 결제창의 주문번호를 내부 UUID로 사용하면 안 된다.
6. 성공 복귀 시 저장된 주문번호·금액과 대조한 후 `POST /api/v1/payments/confirm`을 호출한다. 헤더 `Idempotency-Key`는 서버가 준 `app:…` 값이다. 본문은 내부 UUID `orderId`, 토스가 발급한 `paymentKey`, `tossOrderId`, `amount`다. 복귀 URL만으로 완료 화면을 확정하지 않는다.

## 앱 종료·중복 탭·결제 앱 전환

| 관찰한 상태 | 화면과 서버 요청 |
|---|---|
| 주문 응답 전 종료 | 기존 요청 키와 같은 주문 입력으로 재조회 성격의 재요청 |
| 복귀 링크 유실·사용자 취소·응답 유실 | `GET /api/v1/orders/{id}`와 `GET /api/v1/orders/{id}/payment`를 먼저 조회 |
| 결제 기록 없음 | 승인 전일 수 있다. 승인 결과를 확인할 수 없으면 재결제 버튼을 막고 문의 동선 제공 |
| `202`, `CONFIRMING` 또는 `UNKNOWN` | 결과 확인 중 표시. 간격을 늘려 상태 조회 후 대기가 길어지면 주문 상세와 문의로 이동 |
| `APPROVED` | 서버 주문 상태를 새로 받아 완료 처리. 중복 복귀는 조회만 수행 |
| `FAILED`, 승인 정보 불일치 | 실패 사유와 예약 상태 표시. 결제사 확인이나 운영 검토가 필요한 경우 임의 해제 금지 |

테스트에서 단건·묶음·수락가·배송비, 앱 강제 종료, 이중 탭, 만료, 잘못된 결제 키, 금액 불일치, 웹훅이 먼저 도착한 경우를 확인한다. 카드·간편결제와 기존 반품·부분 환불·정산 규칙은 채널에 따라 바뀌지 않는다. 결제 키·비밀 키·복귀 쿼리는 로그나 분석 도구에 보내지 않는다.
