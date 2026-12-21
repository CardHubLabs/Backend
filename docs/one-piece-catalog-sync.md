# 원피스 영문 카탈로그 동기화

워커가 켜져 있으면 첫 성공 기록이 없을 때 시작 60초 후 수집한다. 초기 수집에 실패하면 한 시간 간격으로 재시도하고, 성공 여부와 관계없이 매일 한국 시간 03:00에 갱신한다. 워커 여러 대가 실행되어도 PostgreSQL advisory lock으로 한 번에 하나만 수집한다. DB 연결 풀은 2개 이상이어야 한다. `CARDHUB_WORKER_ENABLED=true`가 필요하며 Compose의 worker에는 이미 설정되어 있다. API 서버는 외부 API를 직접 호출하지 않는다.

`cardhub.catalog.one-piece.base-url`(기본 `https://optcgapi.com/api`), `cardhub.catalog.one-piece.request-delay-ms`(기본 500), `cardhub.catalog.one-piece.initial-delay-ms`(기본 60000), `cardhub.catalog.one-piece.cron`을 설정할 수 있다. 모든 HTTP 요청은 TLS 인증서를 검증한다. 기본 요청 간격과 순차 호출을 유지하고, 제공자의 이용 정책에 맞춰 조정한다.

세트 및 스타터 덱 목록과 각 카드, `/allPromos/`, `/allDonCards/`를 가져온다. 프로모 경로가 404면 문서상의 `/allPromoCards/`를 시도한다. 세트 목록·덱 목록·개별 응답이 비었거나 수집이 실패하면 기존 카탈로그를 변경하지 않는다. 전체 응답을 검증한 후 DB 트랜잭션 하나로 반영하며 원본에서 사라진 데이터도 삭제하지 않는다. 카드 번호가 없는 DON!!은 번호를 null로 저장하고 원본 이미지 ID로 식별한다. 이름이나 이미지가 충돌하는 원본 레코드와 필수 식별값이 없는 레코드는 반영하지 않고 검토 기록에 저장한다.

2026-11-05 확인 시 세트 22개와 스타터 덱 35개의 개별 경로가 모두 응답했고, 두 범주에서 총 4,249개 행이 반환됐다. 프로모는 1,082개, DON!!은 187개가 응답했다. 이는 원본 응답 건수이며 중복 제거와 검토를 거친 실제 저장 건수는 아니다. 응답과 제공 범위는 바뀔 수 있으며 실제 출시 카드 전체가 수록되어 있다는 뜻은 아니다. 이미지 URL은 원본을 사용하므로 서비스 공개 전 데이터 및 이미지 사용 조건을 확인해야 한다. 동기화할 때 식별된 영문 인쇄본마다 유효한 원본 가격을 별도 참고가로 저장한다.

같은 날 격리된 PostgreSQL에서 실제 API를 대상으로 전체 동기화를 실행한 결과 원본 5,518건 중 5,440건이 반영되고 78건이 검토 대상으로 기록되었다. 이 검증은 서비스 데이터베이스를 변경하지 않았다.

운영자는 DB에서 수집 상태와 검토 내용을 확인한다.

```sql
SELECT id, started_at, finished_at, status, fetched_count, imported_count, review_count, error
FROM catalog_sync_runs WHERE source = 'OPTCG' ORDER BY started_at DESC LIMIT 20;

SELECT source_key, reason, payload
FROM catalog_sync_reviews WHERE run_id = '<실행 UUID>' ORDER BY id;
```

`SUCCEEDED`는 검토 없이 반영, `REVIEW`는 일부 항목을 검토 대상으로 제외하고 반영, `FAILED`는 반영 실패를 뜻한다. 프로세스가 강제 종료되면 해당 실행은 `RUNNING`으로 남을 수 있다. 매물 등록 가능 여부, 관리자 이름과 언어별 이름, 기존 Variant UUID는 갱신 중 보존한다. 원본이 제공하는 영문 이름, 레어도, 이미지와 거래 식별 속성을 갱신한다. 새 수집에서는 게임 효과·능력치를 저장하지 않는다. `gameAttributes`는 원본 속성의 JSON 문자열이며 원본에 없는 값은 포함하지 않는다. 카드 상세의 DON!! `cardNumber`는 null일 수 있다.
