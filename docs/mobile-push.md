# 앱 푸시 알림 연동

기존 서비스 알림함이 원본이다. 앱이 꺼져 있거나 푸시가 누락돼도 앱을 열면 알림함과 해당 주문을 다시 조회한다.

## 클라이언트 작업

- iOS는 APNs 키를 해당 Firebase 프로젝트에 등록하고 Android는 배포용 패키지명과 Firebase 구성을 맞춘다. 테스트와 운영 앱의 프로젝트와 토큰을 분리한다.
- 사용자가 허용한 후 설치 단위 UUID를 만든다. 앱 세션의 Bearer로 `PUT /api/v1/users/me/devices/{id}`에 `{"token":"FCM 등록 토큰"}`을 보낸다. FCM이 토큰을 교체할 때와 재로그인할 때 다시 등록한다. 하드웨어 식별자를 사용하지 않는다.
- `GET /api/v1/users/me/notification-settings`로 설정을 읽는다. `PUT`에는 네 항목을 모두 담는다. 기본값은 `{"trades":true,"support":true,"prices":false,"listings":false}`다. 시세와 관심 매물 알림은 명시적으로 켠 경우만 발송한다. 기기 알림 권한과 서비스 설정을 따로 안내한다.
- 권한을 철회하거나 회원을 바꾸기 전 `DELETE /api/v1/users/me/devices/{id}`를 호출한다. 개별·전체 로그아웃, 세션 만료, 탈퇴 때도 서버가 연결을 제거한다.
- 잠금 화면은 일반 문구만 보여 준다. `notificationId`로 중복 알림을 무시하고 `type, referenceType, referenceId`로 허용 목록에 있는 화면만 연다. 항상 현재 사용자의 API 권한을 재확인한다. 로그인 정보가 바뀌었거나 대상이 사라졌으면 알림함으로 이동한다.

## 발송과 복구

알림이 저장되는 트랜잭션에 `push_outbox`가 함께 기록된다. 롤백되면 푸시도 사라진다. 워커가 발송 직전에 세션, 수신 설정과 읽음 상태를 재확인한다. 이미 읽었거나 하루가 지난 건은 건너뛴다. 발송 실패로 주문을 취소하지 않는다.

워커는 작업을 2분간 선점한다. 통신 실패는 간격을 늘려 최대 6회 시도한다. FCM에서 `UNREGISTERED`를 확인하면 그 토큰만 제거한다. 중단 후 재시도 과정에서 같은 알림이 재전송될 수 있다. 대기열 기록은 30일 후 정리한다.

1. `CARDHUB_PUSH_ENABLED`는 기본적으로 꺼져 있다. 운영 전 별도 Firebase 프로젝트에서 FCM API와 발송 권한을 준비한다. `FCM_PROJECT_ID`가 서비스 계정 파일의 대상과 일치해야 한다.
2. `GOOGLE_APPLICATION_CREDENTIALS`는 워커가 읽는 외부 파일 경로다. 운영 Compose는 `/etc/foil/production-push/service-account.json`, 심사는 `/etc/foil/review-push/service-account.json`을 컨테이너의 `/etc/foil/push`에 읽기 전용으로 연결한다. 호스트에서 컨테이너 UID 10001에 읽기 권한을 준다.
3. 워커를 재시작하고 `worker_health`의 `device-push`, `push_outbox`의 `READY/FAILED`, [운영 점검 SQL](../ops/production/monitor.sql)을 확인한다. 푸시 장애 시 발송 기능을 끄고 알림함은 유지한다.
4. 앱 전경·백그라운드·종료, 권한 거부, 토큰 갱신, 다중 기기, 같은 기기에서 다른 회원 로그인, 읽음 처리와 주문 권한 변경을 실기기에서 확인한다.
