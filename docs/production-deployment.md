# 웹·앱 운영 배포와 복구

[V066–V068 변경과 점검](backend-changes-v066-v068.md)을 함께 읽는다. 심사와 운영 설정 검증기는 상위의 `ops/optional-services.mjs`를 참조한다. 배포 패키지에 이 파일과 `ops/production/schema-version`, `ops/review/worker-ready.sql`을 포함한다.

## 배포 전 중단 조건

현재 `foil` 프로젝트의 지정 리전은 시드니 `ap-southeast-2`다. [심사 스택](../ops/review/seoul.yaml)과 [운영 스택](../ops/production/seoul.yaml)은 **별도 서울 배포 환경**을 전제로 한다. 기존 `foil` 프로필로 두 스택을 실행하지 않는다. CLI의 region 값만 바꿔도 프로젝트의 지정 리전은 바뀌지 않는다.

1. AWS Settings → View all projects → Overview → Additional Info → Region에서 배포 대상이 서울 `ap-northeast-2`인지 확인한다. AWS Settings → Billing에서 유료 플랜, 지출 한도, 현재 사용액을 확인한다. 한도에 도달하면 서비스가 멈출 수 있으므로 결제 중 장애 대응과 알림 수신자를 정한다.
2. 서울 사용이 허용된 별도 프로젝트와 별도 CLI 프로필, 필요한 고급 기능을 준비한다. 지정 리전·프로젝트 ID·서비스 허용 범위가 확인되기 전에는 인프라를 만들지 않는다. [AWS 서비스 지원 목록](https://docs.aws.amazon.com/accounts/latest/reference/supported-services-sign-up-new.html)을 확인한다.
3. 준비된 환경에서만 `ops/production/preflight.sh`에 서울 프로필 이름을 전달한다. `SELECTED_REGION_CONFIRMED=ap-northeast-2`, `ADVANCED_FEATURES_CONFIRMED=yes`, `BILLING_CHECKED=yes`, `DEPLOYMENT_PROJECT_ID`는 실제 확인 결과로 설정한다. 프로필과 프로젝트 일치 여부, 유료 플랜을 읽기 전용으로 검사한다. 검사가 실패하면 배포를 중단한다.
4. 심사 환경은 실제 구매·정산과 운영 개인정보를 받지 않는다. 운영은 승인된 웹 이미지와 실제 도메인이 준비될 때까지 공개하지 않는다. 토스 계약, 실키, 지급 방식 서면 확인, 거래 예산, 본인확인, 연령 정책, 개인 간 거래와 환불 검수가 미완료이면 실결제는 닫는다. 사업자 판매를 켤 때 사업자 정책·부분 환불·철회 달력 검증을 추가한다.

## 구성과 비용

| 구성 | 이유와 운영 판단 |
|---|---|
| EC2 한 대, EIP, HTTPS Nginx | 초기 비용 절감을 위해 API, 워커, 웹 이미지를 한 호스트에 둔다. 교체·배포 중 짧은 중단이 있다. 복구 목표를 만족하지 못하면 호스트 다중화를 먼저 검토한다. |
| PostgreSQL 16 RDS, 비공개 서브넷 두 개 | 운영은 Multi-AZ, 삭제 방지, 14일 자동 백업이다. 대기 인스턴스 비용이 발생한다. 심사 전용은 소형 Single-AZ로 둔다. |
| 비공개 S3와 CloudFront | 원본은 비공개로 보관하고 검증된 사진만 서버 프록시에서 읽는다. 운영 버킷은 버전 관리를 켜고 이전 버전은 7일 후 정리한다. |
| KMS와 Secrets Manager | 회원·배송·정산·Apple 및 푸시 토큰 보호에 사용한다. 설정은 런타임에서만 읽고 마이그레이션용 비밀번호를 앱에 전달하지 않는다. |
| CloudWatch, SNS, 예산 | 호스트 상태, DB 여유 저장 공간·메모리와 예산 80%·100%를 감시한다. 구독 이메일을 승인하고 테스트 알림 수신을 확인한다. 예산 알림 자체는 비용을 차단하지 않는다. |

서울 전용 VPC, 인터넷 연결이 가능한 공개 서브넷과 **서로 다른 가용 영역**의 사설 DB 서브넷 두 개를 선택한다. CloudFormation 변경 세트를 검토해 예상 비용과 IAM 권한, 삭제·교체 리소스를 확인한 뒤 적용한다. 심사와 운영의 호스트, DB, KMS, 버킷, 인증 키, 도메인, 서비스 계정은 각각 구분한다. 운영 스택은 `ProductionHost`, `AlertEmail`, `BudgetUSD` 등을 입력받는다. 스택은 EC2 운영체제에 앱을 자동 설치하지 않는다.

## 호스트와 앱 링크

- SSM으로 관리한다. SSH와 DB 포트를 인터넷에 열지 않는다. Docker와 Compose v2.30 이상, Node 24, AWS CLI v2, psql 16, curl, OpenSSL, flock을 준비한다. 승인된 호스트만 배포할 수 있도록 권한을 제한한다. 방화벽에서 웹·Nginx 컨테이너의 EC2 메타데이터 접근을 막고 서버 컨테이너의 필요한 AWS 권한만 유지한다.
- DNS를 EIP에 연결한다. TLS 인증서와 자동 갱신·Nginx 재적용을 준비하고 RDS CA 묶음을 `/etc/foil/rds.pem`에 둔다. `ADMIN_CIDR`에는 운영 VPN 출구 IPv4 한 개를 `/32`로 등록한다. 운영자 API는 추가로 서버 ADMIN 권한을 요구한다.
- [DB 초기화 SQL](../ops/production/db-bootstrap.sql)을 새 운영 DB에 최초 한 번만 소유자로 실행한다. 비밀번호를 대화형으로 설정하고 `foil_migrator`와 `foil_app` 권한이 분리되었는지 확인한다. 운영 호스트에 DB 소유자 비밀번호를 상시 보관하지 않는다.
- [운영 입력 예시](../ops/production/config.example.json)를 기준으로 스택의 `ProductionSecret`에 실제 값을 등록한다. JWT·토스·Apple·OAuth 비밀 값은 저장소나 웹 이미지에 포함하지 않는다. 푸시를 켤 때만 [워커 전용 FCM 파일](mobile-push.md)을 준비한다.
- 웹 단독 배포에서는 아래 앱 연결 파일 준비를 건너뛴다. 앱을 추가할 때는 대상 플랫폼의 입력만 포함한다. [앱 연결 파일 입력 형식](../ops/mobile-links.example.json)에 Apple 앱 식별자 접두사와 번들 ID를 합친 `iosAppId`, Android 패키지명과 실제 앱 서명 인증서 SHA-256 지문을 넣는다. Android는 대문자 16진수와 콜론 형식이다. 디버그 인증서와 업로드용 키를 등록하지 않는다.

```bash
install -d -m 755 /etc/foil/production-links
node ops/mobile-links.mjs /etc/foil/mobile-links.json /etc/foil/production-links
ls -l /etc/foil/production-links
```

심사는 별도 입력과 `/etc/foil/review-links` 디렉터리를 쓴다. 사용할 플랫폼별로 `/.well-known/apple-app-site-association` 또는 `/.well-known/assetlinks.json`이 쿠키 없이 200과 JSON을 반환하는지 확인한다. 이전 배포에서 남은 불필요한 연결 파일도 확인한다. 앱은 `/app/login`, `/app/payment/success`, `/app/payment/fail` 및 지원하는 앱 경로만 처리한다. 연결 파일과 앱 설정은 서명 인증서가 바뀔 때 함께 교체한다.

## 배포와 롤백

1. 백엔드 CI에서 PostgreSQL 테스트와 Gradle 빌드, 설정 검사, HTTPS 모의 검증을 통과한다. GitHub `production-image` 환경에 승인자를 지정한다. 검증한 변경이 main에 들어간 뒤 수동 CI 실행에서 `publish`를 선택하면 GHCR에 백엔드 이미지를 발행한다. AWS 배포는 자동 실행되지 않는다.
2. SSM 세션에서 `PRODUCTION_SECRET`에 비밀 ARN, `API_IMAGE`에 `ghcr.io/cardhublabs/backend@sha256:…`, `WEB_IMAGE`에 별도 검증된 운영 웹 이미지, `EDGE_IMAGE`에 wget이 있는 Nginx Alpine 이미지의 `nginx@sha256:…`를 지정한다. 레지스트리 읽기 권한을 준비한다. 비밀 값은 명령행에 넣지 않는다.
3. `bash ops/production/deploy.sh check`로 대상 호스트의 리전, 인증서, DB TLS, 연결 파일, 환경 설정을 확인한다. 서비스는 변경되지 않는다.
4. 별도 복원 환경에서 RDS 시점 복구와 주문·결제 대사를 검증한다. 승인과 복구 훈련이 끝난 시점에만 `RESTORE_VERIFIED=yes`, `RELEASE_APPROVED=yes`를 지정한다. `deploy`는 이미지 다운로드, 기존 서비스 정지, 단일 Flyway 이관, API·워커·웹 확인, HTTPS 검사를 순서대로 실행한다. 결제는 꺼진다. 이 단계에서 443이 열리므로 출시 전에는 네트워크 접근을 운영 검수자에게 제한한다.
5. `app_releases`는 두 플랫폼 모두 꺼진 상태로 생성된다. 앱 공개 시 운영자가 해당 스토어의 실제 URL과 빌드를 확인하고 해당 플랫폼에 대해서만 아래 문장을 실행한다. `CARDHUB_IOS_ENABLED`와 `CARDHUB_ANDROID_ENABLED`도 사용할 플랫폼만 켠다. 두 환경에 같은 값을 일괄 복사하지 않는다. psql 변수는 검수된 값으로 지정한다.

```sql
UPDATE app_releases SET min_build=:'minimum'::integer,
  recommended_build=:'recommended'::integer, store_url=:'url',
  maintenance=false, features_enabled=true
WHERE platform=:'platform' AND current_database()=:'expected_db';
```

6. 지급 승인, 예산, 수수료, 배송과 환불 절차를 확인한다. `open`은 직전 배포 이미지와 일치하고 실결제가 닫혀 있으며 운영 본인확인 제공자가 연결됐을 때만 진행한다. `LIVE_APPROVED=yes`와 PG·지급 방식·제안·본인확인·연령 정책 승인이 필요하다. 사업자 승인 세 가지와 [앱 심사 체크리스트](mobile-store-review.md)는 해당 기능을 개방할 때 추가한다. 거래 대사, 필수 워커, 선택한 플랫폼과 결제 정책을 검증한다.
7. `bash ops/production/deploy.sh monitor`를 모니터링 시스템에서 일정 간격으로 실행해 실패 상태를 운영자에게 알린다. [점검 SQL](../ops/production/monitor.sql)은 워커 지연·푸시 실패·Apple 취소 재시도·탈퇴 대기·신고 지연을 집계한다. 별도로 `ops/reconcile.sql`과 결제사 내역, 정산 배분, 회수액을 대조한다. TLS 만료, 5xx 비율과 응답 지연도 외부에서 감시한다.
8. 장애 시 먼저 신규 결제를 닫고 앱 점검 상태를 설정한다. 직전 호환 이미지와 DB 호환성을 확인한 뒤 `SCHEMA_COMPATIBLE=yes`와 `rollback`을 사용한다. 이 경로는 DB를 되돌리지 않는다. V061 이전 서버는 새 세션 필수 열을 쓸 수 없으므로 그대로 복귀하면 안 된다. 비호환 시 이전 기능을 유지한 수정 이미지를 배포하거나 격리 복원본에서 이후 거래를 대사한 뒤 복구한다.
9. 심사 종료 시 초대와 테스트 키를 회수한다. 더 쓰지 않는 EC2·RDS·EIP·CDN 비용을 확인하고 보존·정리 대상을 구분한다. 스택 삭제 후에도 스냅샷, 버킷, 보존 키·비밀 값에는 비용이 남을 수 있다.
