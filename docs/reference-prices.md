# 등급별 참고가 수집과 조회

구매확정 거래가 없는 카드에도 판매자가 참고할 수 있는 가격을 제공한다. 같은 언어·판본의 외부 가격과 운영자가 확인한 가격을 등급별로 묶어 한 번에 조회한다. **Foil 실거래가에는 구매확정 거래만 반영한다.** 참고가를 차트, 거래 통계, 가격 알림, 정산, 판매가 오입력 판정에 사용하지 않는다.

## 주요 변경 사항

| 영역 | 변경 내용 |
| --- | --- |
| 원피스 | 영문 인쇄본을 동기화할 때 OPTCG 응답의 시장가도 저장한다. 조회나 관심 등록 이력이 없는 카드도 수집한다. |
| 포켓몬 | TCGdex에서 영문 실물 카드 50종을 처음 한 번 우선 수집 대상으로 지정한다. 운영자가 개별 카드의 우선 수집을 추가하거나 해제할 수 있다. |
| 등급별 조회 | 단일 구간 조회를 유지하면서 자동 수집 가격과 운영자 확인 가격을 함께 반환하는 공개 API를 추가했다. |
| 관리자 | 언어판과 등급별로 검증한 가격을 등록·수정·비공개 처리한다. 이전 버전과 작업자 이력을 보관한다. |
| 데이터베이스 | [Flyway V032](../src/main/resources/db/migration/V032__printing_price_guide.sql)에 가격 언어, 수집 이력, 우선 수집 설정, 검증 가격 테이블을 추가했다. |

## 어떤 가격을 공개하는가

`variantId`는 거래할 인쇄본과 언어를 식별한다. 다른 언어판·그림·가공 방식의 가격을 가져오거나 미감정 가격에 배수를 곱해 PSA 10을 추정하지 않는다.

| 경로 | 반영 조건과 갱신 방식 |
| --- | --- |
| OPTCG | 세트·카드 번호·이미지 ID에 대응하는 영문판에 USD 시장가를 연결한다. 가격 수집이 포함된 성공 이력이 없으면 워커 시작 약 60초 뒤 수집을 시작하고 매일 한국 시간 03시에 갱신한다. |
| TCGdex / Cardmarket | 상품 ID, 인쇄 방식, 가격에 명시된 언어가 맞는 EUR 추세가만 공개한다. 최초 50종은 최근 조회와 원본 ID 순으로 선정한다. 이후 상세 요청을 우선 처리하며 판매 중·관심 등록·최근 7일 조회·우선 수집 카드는 기본 24시간 주기로 갱신한다. |
| TCGGraph | 기본값은 비활성이다. 운영자가 연결한 상품의 게임·언어·ID를 대조한다. 감정 가격은 감정사와 등급이 명확해야 한다. 여러 감정사를 합친 `grader=any`는 특정 등급 가격에서 제외한다. |
| 운영자 확인 | 원문으로 판본·등급·금액·기준일을 확인하고 공개할 출처명을 입력한다. 별도 유료 API 없이도 PSA 10 등 확인한 가격을 제공할 수 있다. |

자동 수집 가격은 원본 기준일이 있고 미래 시점이 아니며, 가격 언어와 판본 언어가 일치해야 한다. TCGplayer 가격은 등급별 응답에서 제외한다. USD·EUR는 ECB 기준 환율이 있을 때만 원화 환산액과 환율 기준일을 제공한다. 원화로 등록한 가격은 원래 금액을 사용한다.

## 공개 API

`GET /api/v1/market/cards/{variantId}/reference-prices/by-segment`

카탈로그의 카드 ID와 거래 판본의 `variantId`를 구분한다. 아래는 영문 원피스 카드에서 미감정 가격 한 건을 반환하는 `data` 예시다. 식별자는 설명용이다.

```json
{
  "variantId": "00000000-0000-4000-8000-000000000001",
  "rawStatus": "CHECKED",
  "gradedStatus": "UNAVAILABLE",
  "segments": [
    {
      "key": { "condition": null, "gradingCompany": null, "grade": null, "label": null },
      "quotes": [
        {
          "provider": "OPTCG",
          "currency": "USD",
          "priceKind": "MARKET",
          "productId": "example-printing",
          "amount": 13.05,
          "sourceUpdatedAt": "2026-12-21T00:00:00Z",
          "fetchedAt": "2026-12-21T18:10:17Z",
          "stale": false,
          "krwReference": 17399,
          "fxDate": "2026-12-21",
          "sourceName": null
        }
      ]
    }
  ]
}
```

### 등급을 구분하는 기준

같은 판본에서 `key`의 네 필드가 모두 일치할 때만 같은 등급으로 묶는다. 특수 라벨이 붙은 감정 카드는 별도로 구분한다.

| 표시 구간 | `condition` | `gradingCompany` | `grade` | `label` |
| --- | --- | --- | --- | --- |
| 미감정 전체 · 상태 미구분 | `null` | `null` | `null` | `null` |
| 니어민트 | `NEAR_MINT` | `null` | `null` | `null` |
| PSA 10 | `null` | `PSA` | `"10"` | `null` |

`rawStatus`와 `gradedStatus`는 각각 미감정·감정 가격의 자동 수집 상태를 나타낸다. `PENDING`은 수집 대기 또는 진행, `CHECKED`는 조회 완료, `UNAVAILABLE`은 수집 경로 없음, `FAILED`는 갱신 실패를 뜻한다. **가격 유무는 `segments[].quotes`로 판단한다.** 조회를 마쳐도 일치하는 가격이 없을 수 있고, 자동 수집 경로가 없어도 운영자가 등록한 값은 공개된다.

- `sourceUpdatedAt`은 가격 기준 시점이고 `fetchedAt`은 수집 또는 확인 시점이다. 운영자 확인 가격은 `provider=VERIFIED`이며 `sourceName`을 공개한다.
- 자동 가격은 수집 후 24시간 또는 원본 갱신 후 48시간을 넘기면 `stale=true`다. 직접 확인한 가격은 기준일의 한국 시간 자정부터 7일을 기준으로 한다. 갱신에 실패하면 남아 있는 가격에 지연 상태를 함께 표시할 수 있다.
- 기존 `GET /api/v1/market/cards/{variantId}/reference-prices`는 단일 구간의 자동 수집 가격 조회용이다. 실거래와 현재 최저 매물은 계속 `GET /api/v1/market/cards/{variantId}`에서 조회한다.

## 관리자 API

`ADMIN` 권한이 필요하다. 아래 경로의 공통 접두사는 `/api/v1/admin/verified-prices`다. `target`에는 해당 판본 ID 또는 연결된 영문 대표 판본 ID를 사용한다.

| 요청 | 동작 |
| --- | --- |
| `GET /{target}/editions/{language}` | 언어판의 `variantId`, TCGdex 우선 수집 여부 `priority`, 공개 중인 가격 `entries`를 조회한다. 아직 해당 언어판이 없으면 `variantId`가 `null`일 수 있다. |
| `PUT /{target}/editions/{language}` | 해당 언어판에 등록하거나 기존 가격을 수정한다. 성공 응답의 `data`는 **판본 ID**다. |
| `DELETE /{variant}/{id}` | 실제 언어판 ID와 가격 기록 ID로 해당 가격의 공개를 중단한다. |
| `PUT /{target}/priority?enabled=true` | 연결된 TCGdex 카드를 우선 수집 대상으로 지정한다. 해제할 때는 `false`를 사용한다. |

다음은 `PUT` 요청 형식을 보여 주는 가상 데이터다. 실제 등록에는 원문에서 확인한 값만 사용한다.

```json
{
  "condition": null,
  "gradingCompany": "PSA",
  "grade": "10",
  "label": null,
  "amount": 57000,
  "currency": "KRW",
  "sourceName": "검증용 예시",
  "priceDate": "2026-12-21",
  "previousId": null
}
```

- 금액은 양수이며 원화는 정수, USD·EUR는 소수점 둘째 자리까지 허용한다. 출처명은 최대 120자, 기준일은 1900년 1월 1일부터 한국 시간 오늘까지다.
- 신규 등록은 `previousId=null`을 사용한다. 수정할 때는 `GET` 응답에서 해당 등급의 `entries[].id`를 넣는다. 다른 작업자가 먼저 수정해 `409 Conflict`가 발생하면 다시 조회하고 최신 기록을 확인한다.
- 판본·등급별로 확인 가격 한 건만 활성 상태로 유지한다. 수정·삭제 전 기록은 `retired_at`과 `retired_by`로 보존한다. 감사 로그에는 `PRICE_CREATE`, `PRICE_UPDATE`, `PRICE_REMOVE`, `PRICE_PRIORITY`를 기록한다.

## 적용 순서

1. API와 워커가 같은 PostgreSQL에 연결되도록 설정한다. [Compose](../compose.yaml)는 워커에만 `CARDHUB_WORKER_ENABLED=true`를 설정한다. 무료 수집과 운영자 확인 가격에는 별도 TCGGraph 키가 필요 없다.
2. 백엔드 저장소에서 아래 명령을 실행한다. Flyway가 V032를 적용하고 워커가 수집을 시작한다. 기존 DB를 초기화할 필요가 없다.
3. API가 준비되면 프론트의 실데이터 모드에서 첫 수집이 끝난 판본을 조회한다. 참고가가 없어도 카드 상세와 매물 조회가 동작하는지 확인한다.

```powershell
docker compose up -d --build
docker compose ps
Invoke-RestMethod 'http://localhost:8080/actuator/health/readiness'
docker compose logs --tail 60 worker
```

V032는 `reference_prices.price_language`에 기존 OPTCG 영문판과 상품 연결이 확인된 TCGGraph의 언어를 채운다. `catalog_sync_runs.includes_prices`로 이전 동기화와 가격 포함 동기화를 구분한다. `tcgdex_control.pilot_started`와 `tcgdex_cards.price_priority`는 최초 선정과 이후 우선 수집에 사용한다. 운영자 확인 가격은 `verified_reference_prices`에 저장한다.

TCGGraph를 선택적으로 연결할 때는 API와 워커 양쪽에 `TCGGRAPH_ENABLED=true`를 적용하고 워커에만 `TCGGRAPH_API_KEY`를 공급한다. 설정 변경 후 컨테이너를 다시 생성한다. 실제 키는 저장소에 포함하지 않는다.

## 검증 결과와 남은 범위

2026-12-22 한국 시간 기준 로컬 DB에서 확인한 결과다. 수집 시점과 원본 제공 범위에 따라 값은 바뀐다. 아래 데이터는 코드에 포함되지 않는다.

| 확인 항목 | 결과 |
| --- | --- |
| 원피스 영문판 | 반영 5,662건 중 가격 5,498건을 확인했다. 이 중 4,574건은 정상, 924건은 갱신 지연이었다. |
| 포켓몬 우선 수집 50종 | 공개 조건을 만족한 가격은 0건이었다. Cardmarket의 언어·판본 일치를 확인할 수 없었고 TCGplayer 가격은 공개 대상에서 제외했다. |
| 구매확정 및 PSA 10 | 구매확정 거래가 0건이어도 원피스 참고가가 표시됐다. 실제 PSA 10 자료는 등록하지 않았고 유료 연동은 비활성 상태로 검증했다. |

JDK 21과 Docker 환경에서 Gradle `check`를 통과했다. Windows에서 다시 실행하려면 `.\gradlew.bat check`를 사용한다. [마이그레이션](../src/test/java/com/kant/cardhub/PostgreSqlMigrationTest.java)과 [가격 매핑 테스트](../src/test/java/com/kant/cardhub/market/MarketplacePostgresTest.java)는 Docker가 필요하다. [관리자 권한·수정 충돌·이력 테스트](../src/test/java/com/kant/cardhub/operations/ReleasePostgresTest.java)는 별도 로컬 테스트 DB에 `TEST_DB_URL`, `TEST_DB_USERNAME`, `TEST_DB_PASSWORD`를 설정해야 실행된다. URL 형식은 `jdbc:postgresql://localhost:포트/이름_test`이며 DB 이름에는 영문 소문자와 밑줄을 사용한다.

### 관련 코드와 운영 문서

- [원피스 수집](../src/main/java/com/kant/cardhub/catalog/sync/OnePieceCatalogStore.java) · [포켓몬 수집](../src/main/java/com/kant/cardhub/catalog/sync/TcgdexCatalogStore.java) · [외부 가격 매핑](../src/main/java/com/kant/cardhub/market/reference/ExternalPriceMapping.java) · [TCGGraph 연동](../src/main/java/com/kant/cardhub/market/reference/PrintingPrices.java)
- [등급별 조회](../src/main/java/com/kant/cardhub/market/reference/PriceGuide.java) · [환산과 갱신 지연 판정](../src/main/java/com/kant/cardhub/market/reference/ReferencePriceStore.java) · [관리자 API](../src/main/java/com/kant/cardhub/market/reference/VerifiedPriceController.java) · [검증 가격 저장](../src/main/java/com/kant/cardhub/market/reference/VerifiedPrices.java)
- [거래용 카탈로그와 시세 정책](marketplace-data.md) · [원피스 동기화 점검](one-piece-catalog-sync.md) · [프론트엔드 연동 가이드](frontend-integration-guide.md)
