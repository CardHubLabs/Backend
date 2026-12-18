# 백엔드 변경 내역 · 2027년 2월 출시 준비

> 이 문서는 V028 기준이다. V029~V031의 [판본별 매물 등록, 자산, 반품, 정산 담당 지정과 대사](backend-release-implementation.md) 및 [현재 프론트 요청 형식](frontend-integration-guide.md)을 함께 확인한다. 지급 전 담당자 지정이 필요하다.

2026년 12월 17일 · `release/2027-02` · `5cb5805` → `855c802` · 연동 프론트 `73159e7f`

판매자 심사부터 가격 합의, 주문, 발송, 분쟁, 전액 환불, 수동 정산까지 연결했다. **운영 프로필에서는 기본적으로 신규 주문과 최초 결제 승인이 닫혀 있다.** 출시 일정과 외부 승인 현황은 [출시 준비 계획](release-2027-02.md)에서 관리한다.

## 기존 클라이언트에 영향을 주는 변경

| 구간 | 변경 사항 | 연동 시 주의점 |
| --- | --- | --- |
| 매물 등록·재공개·주문 | 판매자와 정산 계좌의 인증을 검사한다. | 판매자 프로필의 `ready`를 확인한다. 기존 판매자도 심사가 필요하다. |
| 매물 수정 | 목록과 상세에 `version`을 추가했다. `PATCH /api/v1/listings/{listingId}` 요청에 이 값이 필수다. | 누락은 입력 오류다. 저장 사이에 버전이 달라지면 `409`를 반환한다. 최신 매물을 다시 읽는다. |
| 가격 제안 | 역제안이나 합의가 유효하면 가격 인하만 허용한다. 매물 숨김·삭제, 가격 인상, 배송비·상태·감정·설명 변경을 거절한다. | 합의 주문의 상품 금액은 현재 판매가와 합의가 중 작은 값이다. 제안 유효 시간은 생성부터 48시간이다. |
| 주문 상세 | `paymentInFlight`, `shipBy`, `feeBps`, `disputeOpen`과 주문 항목의 `listPrice`를 추가했다. | 결제 처리 중 재결제를 막고 분쟁 중 구매확정과 발송을 제한한다. 판매자는 결제 완료부터 배송 완료까지 배송지를 조회한다. |
| 환불 | 구매자 조회에 `decisionReason`, 관리자 조회에 `decisionReason`과 `attempt`를 추가했다. | 운영자 거절 사유와 결제사 처리 결과를 구분한다. 이번 범위는 전액 환불이다. |

매물과 제안은 [ListingService](../src/main/java/com/kant/cardhub/listing/application/ListingService.java)와 [OfferService](../src/main/java/com/kant/cardhub/offer/application/OfferService.java)에서 처리한다. 주문을 만들 때는 제안을 예약하고 결제 승인 시 사용을 확정한다. 미결제 취소·예약 만료·결제 확정 실패 후에는 매물이 구매 가능하고 제안 기한이 남아 있으면 같은 제안으로 재주문할 수 있다.

## 새 API 21개

아래 경로는 공통 접두사 `/api/v1`을 생략했다. 호출자는 로그인한 계정에서 결정한다. `/admin`으로 시작하는 경로는 `ADMIN` 권한이 필요하다. 페이지 조회는 `page=0`부터 50건씩 제공한다. 경로와 응답 형식은 [OperationsController](../src/main/java/com/kant/cardhub/operations/OperationsController.java)에서 확인할 수 있다.

### 회원·거래 당사자

| 메서드 | 경로 | 처리 내용 |
| --- | --- | --- |
| GET | `/users/me/seller` | 인증 상태, 은행명과 계좌 끝 네 자리 조회 |
| POST | `/users/me/seller/verification` | `sellerType=INDIVIDUAL`, `phone`, `email`로 개인 판매자 심사 신청 |
| PUT | `/users/me/payout-account` | `bank`, `number`, `holder`로 계좌 등록 또는 교체 |
| GET | `/users/me/settlements` | 본인 주문별 정산 금액과 상태 조회 |
| POST | `/orders/{id}/seller-cancel` | 해당 판매자가 발송 전 취소 사유 `reason`을 제출하고 전액 환불 처리 시작 |
| POST | `/support` | `category`, `body`와 유형에 맞는 대상 ID로 문의·신고·분쟁 접수 |
| GET | `/users/me/support` | 본인 접수 내역과 답변 조회 |

일반 문의 `OTHER`에는 대상 ID를 보내지 않는다. `LISTING`은 `listingId`, `USER`는 `reportedUserId`를 받는다. `FAKE`, `WRONG_ITEM`, `DAMAGED`, `NOT_SHIPPED`, `NOT_RECEIVED`는 구매자가 `orderId`로 접수하는 거래 분쟁이다.

### 운영자

| 메서드 | 경로 | 처리 내용 |
| --- | --- | --- |
| GET | `/admin/sellers` | 계좌까지 등록한 심사 대기자 조회 |
| POST | `/admin/sellers/{id}/inspect` | `reason`을 기록하고 심사용 연락처와 계좌 정보 열람 |
| POST | `/admin/sellers/{id}/verify` | 신청과 계좌 ID, 확인 결과 및 증빙 관리번호로 승인 |
| GET | `/admin/support` | 접수 내역과 처리 상태 조회 |
| POST | `/admin/support/{id}/resolve` | `body`에 답변을 입력하고 문의 또는 분쟁 종결 |
| POST | `/admin/orders/{id}/refund` | 결제 완료·발송·배송 완료·구매확정 주문의 전액 환불 처리 시작 |
| POST | `/admin/refunds/{id}/reject` | 처리 전 환불 요청을 `reason`과 함께 거절 |
| GET | `/admin/settlements` | 정산 목록과 금액 조회 |
| GET | `/admin/settlements/{id}/history` | 정산별 상태 변화와 증빙 기록 조회 |
| POST | `/admin/settlements/{id}/hold` | 지급 예정 건을 사유와 함께 보류 |
| POST | `/admin/settlements/{id}/release` | 분쟁 종결과 계좌 인증을 확인하고 보류 해제 |
| POST | `/admin/settlements/{id}/pay` | 은행에서 완료한 지급 증빙 기록 |
| POST | `/admin/settlements/{id}/recover` | 지급 후 환불한 거래의 실제 회수 증빙 기록 |
| GET | `/admin/audit-logs` | 운영자 조치 조회. `targetId`로 대상 필터 가능 |

판매자 심사에서는 `verificationId`와 `accountId`가 현재 신청과 일치해야 한다. 운영자가 연락처와 계좌 명의를 별도로 확인한 뒤 `contactsVerified`, `accountOwnerVerified`, `evidenceRef`를 제출한다. 본인 신청은 승인할 수 없다. [SellerService](../src/main/java/com/kant/cardhub/operations/SellerService.java)

## 데이터와 상태 변화

### 결제·환불·시세

- 결제 승인 시 발송 기한을 72시간 뒤로 설정한다. 워커는 15분마다 지연 주문을 조회하고 구매자와 판매자에게 각각 중복 없이 알린다.
- 환불을 시작할 때 주문의 기존 상태와 요청 주체를 기록한다. 거절되면 기존 상태로 복원하고, 결제 완료 상태로 돌아가면 발송 기한을 다시 설정한다. 재요청 회차별로 멱등 키를 구분하고 이전 회차의 늦은 응답은 반영하지 않는다.
- [TossPaymentGateway](../src/main/java/com/kant/cardhub/payment/infrastructure/TossPaymentGateway.java)는 원래 결제 키·주문번호·총액과 응답이 일치하고 `CANCELED` 및 잔액 0이 확인될 때 전액 환불을 완료한다. 이미 취소됐다는 응답은 원거래를 재조회한다. 확인이 안 되면 `UNKNOWN`으로 남긴다.
- 구매자 발송 전 환불이 완료되면 차단되지 않은 매물을 재공개한다. 판매자 취소와 운영자 환불은 매물을 숨긴다. 환불한 거래는 시세에서 제외하고 거래량을 갱신한다. [RefundTransactionService](../src/main/java/com/kant/cardhub/payment/application/RefundTransactionService.java)

### 분쟁·정산

수동 또는 자동 구매확정 시 거래 생성과 같은 트랜잭션에서 주문당 정산 한 건을 생성한다. 주문 생성 시 적용한 상품 수수료율을 보존한다. 기본 면제 시 0%, 면제를 끄면 5%다. 상품 합계에만 수수료를 적용해 원 단위 반올림하고 배송비를 더한다.

| 사건 | 정산 상태와 후속 조치 |
| --- | --- |
| 구매확정 | 지급 가능하면 `SCHEDULED`, 인증 요건이 충족되지 않으면 `HELD` |
| 분쟁 접수 | 주문당 진행 중 분쟁은 한 건이다. 수동·자동 구매확정을 막고 지급 예정 정산을 `HELD`로 전환한다. |
| 분쟁 종결 | 기존 보류는 유지한다. 운영자가 별도 해제하면 `SCHEDULED`로 돌아간다. |
| 외부 지급 확인 | `reference`, `amount`, `accountId`를 확인하고 `PAID`로 기록한다. 동일 지급 증빙의 재전송은 중복 기록하지 않는다. |
| 지급 전 환불 완료 | 기존 정산을 `REVERSED`로 전환한다. |
| 지급 후 환불 완료 | `RECOVERY_REQUIRED`로 전환한다. 실제 회수 증빙을 기록하면 `RECOVERED`가 된다. |

**지급·회수 API는 은행 거래를 실행하지 않는다.** 응답 유실 시 은행 내역과 [정산 이력](../src/main/java/com/kant/cardhub/operations/SettlementService.java)을 대조한다. [대사 SQL](../ops/reconcile.sql)은 DB 내부 불일치를 찾는 읽기 전용 쿼리다.

### 데이터베이스 이관

[Flyway V028](../src/main/resources/db/migration/V028__marketplace_release.sql)은 판매자·계좌, 정산·지급 이력, 문의·답변, 관리자 감사 기록을 위한 테이블 7개를 추가한다. 주문에는 수수료율, 발송 기한, 분쟁 및 환불 정보가 추가된다. 주문 항목은 예약 중인 제안과 결제 완료된 제안을 구분한다.

기존 주문의 수수료율은 0으로 유지한다. 과거 구매확정 주문의 정산 증빙과 기존 판매자의 인증은 자동 이관되지 않는다. 배포 전 미완료 주문을 확인하고 미인증 매물, 과거 지급 내역, 정산 누락을 대조한다. [배포 및 복구 절차](runbook.md)

## 인증·운영 설정

- 같은 브라우저 정보와 IP 해시로 교체 직후 5초 안에 갱신 요청이 겹치면 `409`를 반환한다. 그 밖의 폐기된 토큰 재사용에는 기존 세션 무효화 처리를 적용한다. 탈퇴 시 세션의 브라우저 정보와 IP 해시, 판매자 연락처와 계좌 정보를 지운다.
- [운영 프로필](../src/main/resources/application-prod.yml)에서는 `CARDHUB_PG_APPROVED`, `CARDHUB_MANUAL_SETTLEMENT_APPROVED`, `CARDHUB_OFFERS_VERIFIED`, `CARDHUB_CHECKOUT_ENABLED`가 모두 참이어야 신규 주문과 최초 결제 승인이 가능하다. 설정은 확인 결과를 기록하는 수단이며 외부 기관의 승인을 자동 조회하지 않는다.
- `CARDHUB_MIGRATE_ONLY=true`로 JAR을 실행하면 Flyway 적용·검증 후 종료한다. API와 워커 실행에서는 이 값을 끈다. `CARDHUB_WORKER_ENABLED=true`인 프로세스에서만 발송 지연 점검이 실행된다. 미완료 가입 정리는 `CARDHUB_UNFINISHED_SIGNUP_CLEANUP`으로 별도 제어하며 기본값은 꺼짐이다.
- [출시 설정 점검](../ops/check-release.sh)은 필요한 설정과 승인 항목을 검사하며 공개 결제는 닫힌 상태를 전제로 한다. [환경 변수 예시](../.env.example)와 [CI 변경](../.github/workflows/ci.yml)을 함께 확인한다.

## 구현 커밋 검증 기록

Java 21과 PostgreSQL 16에서 `./gradlew check bootJar`가 통과했다. 기본 실행에서 153개가 통과했고 Docker가 필요한 시험 26개가 생략됐다. 해당 시험을 전용 PostgreSQL DB로 분리해 추가로 24개가 통과했다. 외부 공급처 호출 3개는 실행하지 않았다. 두 실행에서 테스트 매개변수 전개 방식이 달라 생략 건수에 차이가 있다.

[출시 통합 시험](../src/test/java/com/kant/cardhub/operations/ReleasePostgresTest.java)은 인증·권한, 합의가 재사용, 지급 중복, 환불 회차, 분쟁, 배송 지연과 탈퇴를 다룬다. 빈 DB에 마이그레이션 28개를 적용하고 재실행을 확인했다. 테스트 DB의 대사 SQL 결과는 0건이었다. 실제 PG·은행 대사와 실거래 검증은 남아 있다.
