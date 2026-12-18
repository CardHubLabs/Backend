# 거래용 카탈로그와 시세

카드 공급원은 포켓몬 EN/JA의 TCGdex와 원피스 EN의 OPTCG다. 공식 카드 대표 이미지는 제공자 URL을 사용하며 전량 복사하지 않는다. 신규 정상 수집에서 HP·기술·효과는 저장하지 않고, 카드·세트·언어·인쇄본 식별 정보만 남긴다. 기존 효과/원본 속성 필드는 호환성을 위해 삭제하지 않는다.

## 목록과 상세 준비

포켓몬 세트의 카드 목록으로 `cards`와 원본 연결을 먼저 생성한다. 상세를 수집하지 않은 카드는 `INDEXED`이며 목록에 나타나지만 Variant를 판매할 수 없다. `GET /api/v1/catalog/cards/{cardId}` 또는 `POST /api/v1/catalog/cards/{cardId}/prepare`가 비동기 상세 수집을 예약한다. POST는 준비 전 202, 준비 완료 200을 반환한다. `PENDING` 요청은 합치고 재시도 대기시간을 유지한다. `READY` 카드의 마지막 정상 상세는 외부 연결 실패로 삭제되지 않는다. 충돌은 `REVIEW`와 기존 검토 테이블에 남긴다. 판매 등록에는 `READY` 카드의 listable Variant가 필요하다.

TCGdex `variants_detailed`의 인쇄본 및 외부 상품 ID를 우선 사용한다. 기존 단일 finish UUID는 모호하지 않은 경우 유지한다. 기존 일반화된 finish에 여러 상세 인쇄본이 대응하면 자동 분할하지 않는다. Boolean 플래그만 있는 데이터에서 초판 조합을 추정하지 않는다.

상세는 요청된 카드와 판매 중·관심 등록·최근 7일 내 상세 조회 카드에 한해 갱신한다. 기본 TTL은 24시간이다. 목록은 매일 갱신하며 전체 카드 상세를 매월 다시 받는 작업은 중단했다. 원피스의 가격과 기본 정보는 동일한 세트 응답을 재사용한다.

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

## 해외 참고가와 환율

`GET /api/v1/market/cards/{variantId}/reference-prices`는 국내 거래와 분리된 최신 해외 참고가를 반환한다. 공급자·통화·가격 종류·외부 상품 ID·원본 갱신일·수집일·stale·원화 참고 환산액·환율 기준일이 포함된다. 감정사/등급 조건을 지정하면 일반 카드 참고가를 반환하지 않는다. 해외 감정 시세 API는 연결하지 않았다.

포켓몬 가격은 명시된 외부 상품 ID와 인쇄본별 가격 bucket이 일치해야 한다. 0/음수/null 가격, 통화 불일치와 모호한 Cardmarket foil bucket은 사용하지 않는다. 원피스는 해당 인쇄본의 원본 식별키를 보존한다. 수집 실패나 가격 누락으로 마지막 가격을 0으로 덮지 않는다. 24시간 이상 수집되지 않았거나 원본 갱신일이 2일 이상 지난 가격은 stale이다. 표본 데이터라도 공급자의 ID 매핑 정확성은 제공자에 의존한다.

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

백엔드 시작 시 Flyway가 V026을 적용한다. 수집을 담당하는 프로세스는 `CARDHUB_WORKER_ENABLED=true`로 실행한다. 기본 설정에서 포켓몬 작업은 시작 후 60초부터 처리한다. 원피스는 첫 수집이 필요한 경우 시작 후 60초부터 실행하며, 이후 매일 한국 시간 오전 3시에 수집한다. 환율은 시작 후 90초부터 확인한다. 일반 API 프로세스는 기본값인 false를 유지할 수 있다.

`./gradlew check`는 Docker가 사용 가능한 환경에서 임시 PostgreSQL 마이그레이션과 거래 구간·주문 스냅샷·중복 준비 요청·가격 매핑·이미지 처리를 검증한다. 실제 공급자 표본 검증은 외부 서비스에 호출하므로 별도로 실행한다.

```sh
CARDHUB_LIVE_MARKETPLACE_TEST=true ./gradlew test --tests 'com.kant.cardhub.market.MarketplacePostgresTest.realSourcesProvideOnlyIdentifiedReferenceQuotes'
```

표본은 영문 `swsh3-136`과 일문 `SV2a-201`이며, 서비스 DB 대신 테스트 컨테이너에 저장한다. 최신 응답에 식별 가능한 가격이 없으면 해당 검증은 실패할 수 있다.
