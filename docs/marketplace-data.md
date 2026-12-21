# 거래용 카탈로그와 시세

카드 공급원은 포켓몬 EN/JA의 TCGdex와 원피스 EN의 OPTCG다. 공식 카드 대표 이미지는 제공자 URL을 사용하며 전량 복사하지 않는다. 신규 정상 수집에서 HP·기술·효과는 저장하지 않고, 카드·세트·언어·인쇄본 식별 정보만 남긴다. 기존 효과/원본 속성 필드는 호환성을 위해 삭제하지 않는다.

## 목록과 상세 준비

포켓몬 세트의 카드 목록으로 `cards`와 원본 연결을 먼저 생성한다. 상세를 수집하지 않은 카드는 `INDEXED`이며 목록에 나타나지만 Variant를 판매할 수 없다. `GET /api/v1/catalog/cards/{cardId}` 또는 `POST /api/v1/catalog/cards/{cardId}/prepare`가 비동기 상세 수집을 예약한다. POST는 준비 전 202, 준비 완료 200을 반환한다. `PENDING` 요청은 합치고 재시도 대기시간을 유지한다. `READY` 카드의 마지막 정상 상세는 외부 연결 실패로 삭제되지 않는다. 충돌은 `REVIEW`와 기존 검토 테이블에 남긴다. 판매 등록에는 `READY` 카드의 listable Variant가 필요하다.

TCGdex `variants_detailed`의 인쇄본 및 외부 상품 ID를 우선 사용한다. 기존 단일 finish UUID는 모호하지 않은 경우 유지한다. 기존 일반화된 finish에 여러 상세 인쇄본이 대응하면 자동 분할하지 않는다. Boolean 플래그만 있는 데이터에서 초판 조합을 추정하지 않는다.

포켓몬은 상세 요청을 먼저 처리하고 판매 중·관심 등록·최근 7일 내 조회·우선 수집 카드의 상세를 갱신한다. 최초 색인 후 최근 조회 순서와 원본 ID를 기준으로 디지털 상품을 제외한 영문 카드 50종을 우선 수집 목록에 넣는다. 기본 TTL은 24시간이다. 목록은 매일 갱신하며 전체 카드 상세를 매월 다시 받는 작업은 중단했다. 원피스는 첫 동기화부터 영문 인쇄본 전체의 가격과 기본 정보를 같은 응답에서 저장한다. V032 이전에만 동기화했다면 첫 실행 때 한 번 더 수집한다.

## 일반·감정 매물과 국내 시세

기존 일반 매물 요청은 `cardCondition`을 보내고 `grading`을 생략한다. 감정 매물은 `cardCondition: null`과 다음 객체를 보낸다.

```json
{"company":"PSA","grade":"10","label":null,"certNumber":"12345678"}
```

감정사는 PSA/BGS/CGC/SGC이며 등급과 인증번호 규칙은 프론트엔드와 같다. PSA 인증번호는 필수이고 그 밖의 인증번호는 선택이다. 인증번호가 있으면 6~10자리 숫자로 검증한다. 이는 진품 인증 결과가 아니다. 특수 라벨은 별도 값으로 보존한다.

상태·감정 정보는 주문에 복사해 보존한 뒤 구매확정 거래로 전달한다. 이후 매물 수정으로 과거 거래 구간을 바꾸지 않는다. 국내 시세의 상품 금액은 배송비를 제외하며, 언어·인쇄본은 Variant로, 일반 카드 상태와 감정사·정확한 등급·라벨은 segment로 구분한다. 정보가 없는 과거 거래는 특정 segment로 추정하지 않는다. 환불 등으로 제외된 거래와 관리자 차단 매물의 거래는 집계에서 빠진다.

- `GET /api/v1/market/cards/{variantId}`: 전체 `segments`를 반환한다. 구간을 선택하지 않으면 기존 단일 가격 필드는 null이다.
- `?condition=NEAR_MINT`: 해당 일반 카드 상태 가격을 선택한다.
- `?gradingCompany=PSA&grade=10`: 해당 감정 구간 가격을 선택한다. 라벨이 있으면 `label`도 지정한다.
- 거래가 없으면 가격은 null, 거래량은 0이다. 판매 매물만 있는 구간에도 최저 판매가를 제공한다.

## 등급별 참고가와 환율

설치 순서, 응답 예시와 검증 결과는 [등급별 참고가 변경 내역](reference-prices.md)에 정리했다.

카드 상세의 시세 영역과 판매 등록·수정은 `GET /api/v1/market/cards/{variantId}/reference-prices/by-segment`를 사용한다. 응답의 `variantId`를 확인하고 `segments[].key`의 상태·감정사·등급·라벨 네 값이 모두 같은 가격만 묶는다. 네 값이 모두 null이면 **미감정 전체 · 상태 미구분**으로 별도 표시한다. 기존 단일 구간용 `/reference-prices`는 자동 수집 가격 조회에 사용할 수 있다.

- `rawStatus`와 `gradedStatus`는 수집 상태다. `PENDING`은 대기 중, `CHECKED`는 조회 완료, `UNAVAILABLE`은 확인된 자료 없음, `FAILED`는 갱신 실패를 뜻한다. 해당 구간의 `quotes`가 있으면 수집 상태와 함께 표시한다.
- 외부 가격은 기준일과 언어가 확인돼야 공개한다. 포켓몬은 상품 ID·인쇄 방식·가격의 언어가 맞아야 하며 언어 통합 가격과 모호한 인쇄본을 제외한다. TCGplayer 가격은 등급별 조회 응답에서 제외한다. 원피스는 OPTCG의 세트·카드 번호·이미지 ID에 대응하는 영문 인쇄본만 사용한다.
- TCGGraph는 기본적으로 꺼져 있다. 운영자가 연결한 상품의 게임·언어·ID와 감정사·등급·라벨이 명확한 자료만 반영한다. `grader=any`를 특정 감정사로 간주하지 않는다.
- 자동 수집 후 24시간 또는 원본 갱신 후 48시간, 직접 확인한 가격은 기준일로부터 7일을 넘기면 `stale=true`다. 갱신 실패 시 직전 가격과 지연 상태를 함께 표시한다. 환율이 없으면 원본 통화만 표시한다.
- 실거래는 `/market/cards/{variantId}`의 같은 구간에서 가져온다. 30일간 구매확정 1~2건은 최근 거래가, 3건 이상은 중앙값을 표시한다. 최저 매물과 외부 참고가는 거래 통계·차트·알림·정산·가격 오입력 판정에서 제외한다.

### 운영자 확인 가격

카드 상세에서 판본과 언어를 고른 뒤 **참고가 관리**를 연다. 원문에서 카드 번호, 그림, 언어, 판형, 상태 또는 감정사·등급·라벨을 대조한다. 공개할 출처명과 거래 기준일, 실제 확인한 금액을 입력한다. 금액은 KRW 정수 또는 USD·EUR 소수점 두 자리까지 받는다. 호가나 다른 등급의 가격으로 채우지 않는다.

| 관리자 API | 동작 |
|---|---|
| `GET /api/v1/admin/verified-prices/{target}/editions/{language}` | 해당 판본의 공개 중인 확인 가격과 우선 수집 상태를 조회한다. |
| `PUT /api/v1/admin/verified-prices/{target}/editions/{language}` | 기존 언어판 또는 영문 대표 ID로 등록한다. 수정할 때는 현재 기록 ID를 `previousId`에 포함한다. |
| `DELETE /api/v1/admin/verified-prices/{variant}/{id}` | 해당 가격의 공개를 중단한다. 수정·삭제 전 버전과 감사 이력은 보존한다. |
| `PUT /api/v1/admin/verified-prices/{target}/priority?enabled=true` | 해당 TCGdex 카드의 일일 갱신을 유지한다. 해제 시 false를 사용한다. |

ECB 공개 XML에서 EUR와 USD의 원화 참고 환율을 하루 한 번 저장한다. 원본 기준일을 보존하며 국내 거래 결제에는 적용하지 않는다. 외부 API와 환율 호출은 워커에서만 이루어진다.

## 이미지·운영

카탈로그 API는 `thumbnailUrl`과 `imageUrl`을 제공한다. TCGdex는 low/high WebP, 별도 썸네일 없는 원피스는 같은 URL이다. 프론트엔드 카드 목록은 low, 상세는 high를 선택한다. TCGdex 이미지는 이미 준비된 크기이므로 Next 이미지 서버의 추가 변환을 거치지 않는다.

판매 사진 원본은 유지하고 표시용 320px JPEG 썸네일을 별도 저장한다. JDK 디코더가 지원하지 않는 형식(WebP 등) 또는 썸네일 생성 실패에는 원본을 표시한다. 디코딩 가능한 최대 픽셀 수를 제한한다. 미첨부 PENDING 업로드는 기존 만료 시각에, VERIFIED 업로드는 검증 후 24시간에 원본과 썸네일을 함께 정리한다.

관리자 권한으로 `/actuator/metrics`에서 다음 값을 확인할 수 있다.

- `cardhub.source.requests`, `cardhub.source.bytes`: 공급자별 요청과 응답 전송량
- `cardhub.catalog.cache_hits`: 정상 상세 캐시 사용
- `cardhub.reference_price.attempted`, `cardhub.reference_price.matched`: 공급자별 가격 매핑 시도/성공
- `cardhub.photos.original_bytes`, `cardhub.photos.thumbnail_bytes`: 처리된 사진 용량
- `cardhub.photos.stored_original_bytes`, `cardhub.photos.stored_original_count`: 보관 중 원본 사진 용량/수

V026 마이그레이션은 기존 UUID와 거래 연결을 유지하며, 구간을 섞은 예전 가격 캐시를 비운다. 로컬/운영 DB 전체 수집과 기존 프론트엔드 목 데이터 전환은 별도의 실행 작업이다. 테스트는 격리된 PostgreSQL에서 수행한다.

## 적용과 검증

백엔드 시작 시 Flyway가 참고가용 V032를 포함한 미적용 마이그레이션을 실행한다. 수집을 담당하는 프로세스는 `CARDHUB_WORKER_ENABLED=true`로 실행한다. 기본 설정에서 포켓몬 작업은 시작 후 60초부터 처리한다. 원피스는 첫 수집이 필요한 경우 시작 후 60초부터 실행하며, 이후 매일 한국 시간 오전 3시에 수집한다. 환율은 시작 후 90초부터 확인한다. 일반 API 프로세스는 기본값인 false를 유지할 수 있다.

`./gradlew check`는 Docker가 사용 가능한 환경에서 임시 PostgreSQL 마이그레이션과 거래 구간·주문 스냅샷·중복 준비 요청·가격 매핑·이미지 처리를 검증한다. 실제 공급자 표본 검증은 외부 서비스에 호출하므로 별도로 실행한다.

```sh
CARDHUB_LIVE_MARKETPLACE_TEST=true ./gradlew test --tests 'com.kant.cardhub.market.MarketplacePostgresTest.realSourcesProvideOnlyIdentifiedReferenceQuotes'
```

표본은 영문 `swsh3-136`과 일문 `SV2a-201`이며, 서비스 DB 대신 테스트 컨테이너에 저장한다. 표본에서 가격이 없는 경우에도 조회가 완료됐는지, 언어가 다른 가격이 들어오지 않았는지 검사한다.
