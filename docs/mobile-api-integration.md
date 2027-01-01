# 웹·앱 공통 API와 화면별 연동 작업

웹과 iOS, Android가 같은 `/api/v1`, 회원, 장바구니, 주문 및 결제 원장을 쓴다. 기존 경로는 유지한다. 아래 경로는 `/api/v1` 기준이다. 앱 화면과 웹 화면은 각각 클라이언트 저장소에서 구현해야 한다.

| DB 변경 | 서버에서 바뀐 부분 | 클라이언트에서 할 일 |
|---|---|---|
| V060 | 구매자별 주문 요청 키와 주문별 결제 시도 | [주문 복구 및 결제](mobile-payment.md) 구현 |
| V061 | 앱 로그인 코드, Apple, 기기별 로그인 세션 | [시스템 브라우저 로그인](mobile-auth.md) 및 기기 관리 |
| V062 | 기기 등록, 알림 설정, 전송 대기열 | [푸시 알림](mobile-push.md) 권한과 이동 처리 |
| V063–064 | 양방향 차단, 공개 목록 필터, 탈퇴 대기 및 완료 | 신고·차단·회원 탈퇴 화면과 웹 탈퇴 안내 페이지 |
| V065 | 운영체제별 앱 최소 버전과 점검 상태 | 앱 시작·복귀 시 버전과 기능 상태 확인 |

## 앱 시작과 웹 호환성

1. 앱을 열 때와 오래 있다가 돌아올 때 `GET /app-config?platform=IOS` 또는 `ANDROID`를 호출한다. 앱 자체 빌드 번호는 양의 정수로 관리한다. `1.2.0` 같은 버전 문자열은 사용하지 않는다.
2. `data.maintenance`가 켜졌으면 점검 안내를, `featuresEnabled=false`이면 배포 대기 안내를 표시한다. `minBuild` 미만은 `storeUrl`로 업데이트를 유도하고 `recommendedBuild` 미만은 나중에 업데이트할 수 있게 한다. 스토어 주소가 없으면 임의 링크를 만들지 않는다.
3. 결제 시작에는 `checkoutEnabled=true`가 필요하다. `testMode`는 심사 사이트의 테스트 결제 표시다. 설정 조회가 실패하면 새 결제 시작을 보류하고, 이미 시작한 결제 상태 조회·환불·문의는 계속 제공한다.
4. 앱은 API에 `X-App-Build`를 보낸다. 앱 로그인 시작과 계정 연결, 새 주문·결제 시도·매물·희망가·가격 제안은 서버도 상태를 확인한다. 플랫폼은 서명된 로그인 세션에서 판단한다. 빌드 번호는 호환성 안내에 사용한다.
5. 웹은 기존 로그인 쿠키·CSRF 흐름을 유지한다. 로그인한 웹과 앱 모두 공개 매물·상점·후기 GET 요청에 사용자 Bearer 토큰을 보내야 차단 결과가 반영된다. 사용자별 응답을 CDN이나 공용 페이지 캐시에 공유하지 않는다.

성공 응답은 `data`와 `meta`를 포함한다. 오류 응답은 `code`, `message`, `traceId`, `fieldErrors`를 확인한다. 알 수 없는 코드와 추가 필드는 기본 안내로 처리한다. 고객지원에는 `traceId`만 전달한다.

| 응답 | 화면 처리 |
|---|---|
| 401 | 갱신을 한 번만 시도하고 실패하면 재로그인 |
| 403 | 권한·정지 안내와 허용된 기존 거래 동선 유지 |
| 409 `APP_UNAVAILABLE` 또는 로그인 시작의 409 `CONFLICT` | 앱 설정 재조회 후 노출 여부 재결정 |
| 409 거래 충돌 | 주문과 매물 상태 재조회. 사용자 확인 없이 새 키로 재주문하지 않음 |
| 422 `ONBOARDING_REQUIRED` | `GET /users/me` 확인 후 기존 `PATCH /users/me`로 가입 정보 완성 |
| 429 | 연속 요청을 멈추고 간격을 늘려 재시도 |

## 신고·차단과 탈퇴

- `POST /support`에 `category=LISTING`, `listingId`, `body` 또는 `category=USER`, `reportedUserId`, `body`를 보낸다. 후기 신고는 `POST /reviews/{id}/reports`와 `reason`을 쓴다. 신고 화면과 신고 결과 안내를 제공한다.
- `PUT /users/me/blocks/{userId}`는 반복 호출이 가능하다. `GET /users/me/blocks?page=0`은 한 번에 최대 50명의 `id`, `nickname`, `blockedAt`을 준다. `DELETE /users/me/blocks/{userId}`는 내가 건 차단만 푼다. 상대방의 차단 사실을 직접 노출하지 않는다.
- 차단 시 양쪽 팔로우와 미사용 제안이 종료된다. 차단을 풀어도 복구되지 않는다. 공개 매물·상점·후기 목록을 새로 받고 이전 캐시를 지운다. 새 주문·팔로우·제안은 차단된다. 기존 주문 상세, 배송, 환불과 고객지원에는 계속 접근할 수 있다.
- `GET /users/me/withdrawal-request`의 `activeTransactions`와 `status`를 확인하고, 복구 불가능한 탈퇴에 대해 명시적으로 확인받은 뒤 `POST /users/me/withdrawal-request`를 호출한다. 요청 본문은 없다. `COMPLETED`이면 토큰과 개인정보 캐시를 즉시 지운다. `PENDING`이면 미결 주문·진행 중인 문의·정산·회수 항목의 처리 동선과 취소 버튼을 남긴다. 대기 중 `DELETE /users/me/withdrawal-request`로 신청을 철회할 수 있다.
- 대기 중에는 판매 매물과 구매 희망가가 공개 목록에서 빠지고 새 거래를 막는다. 워커가 미완료 사유를 주기적으로 다시 확인한다. 거래·정산·신고 보존 기록과 삭제되는 정보는 실제 보관 정책에 맞춰 안내한다. 기존 `DELETE /users/me`는 즉시 탈퇴만 처리하며 진행 중 거래가 있으면 거절한다.
- 운영 화면은 `GET /admin/work-queue?kind=REPORT_OVERDUE`로 24시간 이상 열린 신고를 확인한다. 기존 문의·후기 신고 처리 화면과 연결한다. 공개 글의 일부 위협·불법 거래 표현은 입력 단계에서도 차단된다. 신고 검토와 이미지 검수는 운영팀이 계속 수행한다.

## 사진 첨부

1. 카메라·사진 권한을 사용하는 시점에 요청한다. HEIC 사진은 회전과 위치정보를 정리한 JPEG 등으로 변환한다. 매물 사진은 JPEG, PNG, WebP 한 장당 최대 10MiB다.
2. `POST /uploads/presign`에 `filename, contentType, fileSize`를 보내고 `uploadUrl`에 같은 Content-Type과 원본 바이트로 PUT한다. 서명 URL에 Foil 인증 헤더나 쿠키를 전달하지 않는다.
3. `POST /uploads/{uploadSessionId}/complete`가 성공한 뒤 등록에 `uploadSessionIds`를 사용한다. 중단 시 `expiresAt`을 확인하고 만료된 URL은 다시 발급한다.
4. 문의 증빙은 `POST /support/{id}/evidence`에 JPEG 또는 PNG 바이트를 직접 보낸다. 한 파일 5MiB, 한 문의에 작성자별 최대 10개다. 공개 이미지 URL로 바꾸지 않는다.

[심사 체크리스트](mobile-store-review.md) · [운영 배포 절차](production-deployment.md) · [기존 화면 연동](frontend-integration-v059.md)
