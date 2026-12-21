# 포켓몬 카드 수집

현재 정책은 [거래용 데이터 운영 문서](marketplace-data.md)를 따른다. 세트별 목록으로 기본 카탈로그를 만들고 판매 준비 요청을 먼저 처리한다. 판매 중·관심 등록·최근 7일 조회·우선 수집 카드는 기본 24시간 주기로 상세 정보를 갱신한다.

V032 적용 후 처음 한 번, 디지털 세트를 제외한 영문 카드 50종을 최근 조회 순과 원본 ID 순으로 골라 우선 수집 대상으로 지정한다. 운영자는 카드별 우선 수집을 켜고 끌 수 있다. [등급별 참고가 공개 조건](reference-prices.md)을 충족한 가격만 공개한다.

워커 설정은 `CARDHUB_WORKER_ENABLED=true`다. Compose의 worker에는 설정되어 있다. 아래 Spring 설정을 환경별로 바꿀 수 있다.

| 설정 | 기본값 |
| --- | --- |
| `cardhub.catalog.tcgdex.base-url` | `https://api.tcgdex.net/v2` |
| `cardhub.catalog.tcgdex.request-delay-ms` | `500` |
| `cardhub.catalog.tcgdex.initial-delay-ms` | `60000` |
| `cardhub.catalog.tcgdex.poll-delay-ms` | `5000` |
| `cardhub.catalog.tcgdex.batch-size` | `50` |

시리즈 ID가 `tcgp`인 디지털 Pocket 세트는 제외한다. 시리즈 식별이 안 되거나 세트 응답이 비어 있으면 해당 세트를 재시도하며 기존 카드에는 영향을 주지 않는다. 영문판과 일문판은 같은 원본 ID라도 서로 다른 세트와 카드다. 기존 시드 또는 관리자 데이터와 충돌할 수 있는 카드는 자동으로 합치지 않고 검토 기록에 남긴다. 이미지가 없는 카드는 이미지 없이 저장한다. 제공된 이미지는 `high.webp` 주소를 참조한다.

인쇄본·매물 등록 가능 여부와 해외 참고가 정책은 [거래용 데이터 운영 문서](marketplace-data.md)를 따른다. 기존 Variant UUID와 관리자 설정은 유지한다.

운영 상태는 기존 동기화 기록과 대기열에서 확인한다. `catalog_sync_runs`의 TCGDEX 행은 전체 수집이 아니라 짧은 작업 배치 하나를 나타내며 `fetched_count`는 성공한 HTTP 응답 수다. 강제 종료된 배치는 `RUNNING`으로 남을 수 있으나 완료된 체크포인트는 유지된다.

```sql
SELECT id, started_at, finished_at, status, fetched_count, imported_count, review_count, error
FROM catalog_sync_runs WHERE source = 'TCGDEX' ORDER BY started_at DESC LIMIT 20;

SELECT language, count(*) AS total, count(card_id) AS imported,
       count(*) FILTER (WHERE failures > 0) AS failed_or_retrying,
       count(*) FILTER (WHERE last_error IS NOT NULL AND failures = 0) AS review
FROM tcgdex_cards GROUP BY language;

SELECT source_key, reason, payload FROM catalog_sync_reviews
WHERE run_id = '<실행 UUID>' ORDER BY id;
```

미수집·재시도 세트와 카드의 다음 작업 시간은 `tcgdex_sets.next_scan_at`, `tcgdex_cards.next_fetch_at`, 마지막 오류는 `last_error`에서 확인한다. API 데이터·이미지의 누락과 최신성은 제공자에 따라 달라지며, 서비스 공개 전 데이터와 이미지의 사용 조건을 확인해야 한다.
