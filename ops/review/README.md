# Foil 비공개 심사 환경

앱과 시스템 브라우저에서 함께 쓸 수 있는 기간제 초대, Apple·Firebase 선택 설정과 앱 연결 파일은 [앱 심사 준비](../../docs/mobile-store-review.md)를 참조하세요. 이 서울 스택은 시드니로 지정된 프로젝트에 배포할 수 없습니다. 먼저 [대상 확인 절차](../../docs/production-deployment.md)를 따르세요.

**실제 값이 없어도 1단계는 실행할 수 있다.** 2단계부터 AWS 비용이 발생할 수 있다. 별도 프로젝트와 도메인, 입점 사전 협의가 끝난 뒤 진행한다. [사업자등록과 토스 심사 준비표](../../docs/merchant-review.md)도 함께 쓴다.

## 1. 내 PC에서 먼저 검증

빠른 검사와 `smoke-edge.sh`는 백엔드만으로 실행한다. `--containers` 전체 검사와 심사 배포에는 `foil/Backend`와 `foil/Frontend`를 나란히 두고, 프론트 팀이 `Dockerfile.review`와 [V059 화면 연동](../../docs/frontend-integration-v059.md)을 준비한 검수 버전을 사용한다. 백엔드 브랜치에는 프론트 코드가 포함되지 않는다.

Node 24, Git Bash, Docker Desktop의 Linux 컨테이너와 최근 Compose v2가 필요하다. 개발용 `.env`, `.env.local`, 운영 DB와 AWS 자격 증명은 사용하지 않는다. 이미지와 패키지 다운로드에는 인터넷이 필요하다.

```powershell
# foil 폴더에서 빠른 검사
& 'C:\Program Files\Git\bin\bash.exe' Backend/ops/review/local-check.sh

# 임시 HTTPS와 실제 두 이미지, PostgreSQL 16, API, 워커, Next.js까지 검사
& 'C:\Program Files\Git\bin\bash.exe' Backend/ops/review/local-check.sh --containers

# 비워 둔 항목을 확인한다. 이 명령은 예시 파일에서 의도적으로 종료 코드 1을 반환한다.
node Backend/ops/review/check.mjs Backend/ops/review/config.example.json
```

- 빠른 검사는 셸 문법, 발급·만료·재사용·회수, 설정값 분리와 Compose 외부 포트 구성을 검사한다. `cfn-lint`가 설치돼 있으면 인프라도 검사한다. 백엔드 CI는 이 검사를 실행한다.
- 전체 검사는 자체 서명 인증서로 Nginx 앞단을 먼저 검사하고, 둘째 단계에서는 외부 연결이 없는 Docker 네트워크에서 실제 애플리케이션을 실행한다. 테스트 주소는 `review.foil.test`로 고정된다. 현재 실행 중인 로컬 서비스의 포트를 점유하지 않는다. 종료 시 해당 임시 컨테이너·네트워크를 정리하며 `:localcheck` 이미지는 남긴다.
- `Review API, policy, unsigned webhook, OAuth redirect and Next.js OK`와 `Review worker heartbeat OK`를 확인하고 마지막 SQL까지 종료 코드가 0인지 본다. Google 인증 화면 이동 주소와 가짜 키로 서명한 웹훅을 확인한다. 외부 사업자의 실제 로그인이나 결제 승인, AWS 권한은 5단계에서만 확인할 수 있다.

## 2. AWS 서울 리전 준비

현재 템플릿, 설정 검사, 배포 스크립트는 서울(`ap-northeast-2`) 전용이다. 시드니(`ap-southeast-2`) 프로젝트에서는 리전별 설정과 검증 절차를 함께 변경하기 전까지 아래 배포 단계를 실행하지 않는다.

`seoul.yaml`은 기존 VPC에 심사 환경 한 개를 만든다. DNS가 켜진 VPC, 인터넷 게이트웨이로 나가는 공개 서브넷 하나와 서로 다른 가용 영역의 비공개 DB 서브넷 두 개를 선택한다. 전용 계정을 권장한다. 계정별 버킷과 CloudFront 리소스 이름을 사용하므로 같은 계정의 두 번째 스택과 이름이 겹친다.

| 자원 | 설정과 확인 사항 |
| --- | --- |
| EC2 | Amazon Linux 2023 x86_64, t3.medium, 암호화된 40 GiB 디스크와 고정 IPv4. SSM Session Manager 사용. 22, 3000, 8080, 5432는 인터넷에서 열지 않는다. 80은 인증서 발급·갱신 때만 리스너를 띄우고 사이트는 443만 사용한다. |
| DB | PostgreSQL 16, db.t4g.micro, Single-AZ, 암호화, 20 GiB, 자동 백업 7일. 호스트 보안 그룹에서만 접속한다. 서울 리전에서 주문 가능한 16.x 버전과 인스턴스 조합을 배포 직전에 확인한다. |
| 사진 | 비공개 S3로 수명이 제한된 PUT URL을 사용한다. CORS는 지정한 사이트의 PUT만 허용한다. CloudFront OAC는 `listing-images/verified/`만 읽고 viewer-request 함수가 EC2 고정 IP를 확인한다. nginx가 초대 쿠키를 검사하고 `/media/`로 제공한다. [AWS OAC 안내](https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/private-content-restricting-access-to-s3.html) |
| 비밀 값 | Secrets Manager에서 앱용 JSON과 RDS 관리자를 분리한다. EC2 역할에는 앱용 시크릿, KMS 데이터 키, 해당 버킷의 사진 경로 및 로그 쓰기 권한을 준다. 호스트의 Docker 관리 권한이 있으면 앱 환경 변수도 볼 수 있으므로 운영 계정을 제한한다. |
| 관측 | API·워커는 CloudWatch Logs `/foil/review`에 14일 보관한다. EC2 이상 및 DB 여유 공간 3 GiB 미만은 SNS 알림을 받는다. 구독 확인 메일을 승인하고 경보 수신을 시험한다. Budgets는 계정 전체의 실제 월 비용 80%와 100%에서 알린다. 자동 지출 차단 기능은 없다. |

비용에는 EC2·EBS·공인 IPv4·RDS·CloudFront·S3·KMS·Secrets Manager·로그와 도메인을 포함한다. 단일 서버의 점검·장애 중에는 이용할 수 없다. 아래는 **비용이 발생하는 인프라 명령**이다. 심사 계정의 CLI 프로필, 네트워크 ID와 예산은 별도로 지정한다. 먼저 변경 세트만 만들고 예상 비용과 IAM 권한을 검토한다.

```bash
cd Backend/ops/review
export AWS_REGION=ap-northeast-2
aws sts get-caller-identity --profile "$AWS_PROFILE"
aws cloudformation validate-template --template-body file://seoul.yaml
aws cloudformation deploy --stack-name foil-review --template-file seoul.yaml \
  --capabilities CAPABILITY_IAM --no-execute-changeset \
  --parameter-overrides Vpc="$VPC" PublicSubnet="$PUBLIC_SUBNET" \
  DbSubnetA="$DB_A" DbSubnetB="$DB_B" ReviewHost="$HOSTNAME_REVIEW" \
  AlertEmail="$ALERT_EMAIL" BudgetUSD="$BUDGET_USD"
```

계정·리전·변경 세트를 확인한 담당자가 CloudFormation에서 실행한다. 완료 후 Outputs의 `IPv4`로 심사 호스트의 A 레코드를 지정한다. DNS 프록시와 별도 IPv6 주소는 두지 않는다. `Instance`에 SSM으로 접속해 Docker Engine과 Compose v2.30 이상, Node 24, Git, AWS CLI v2, PostgreSQL 16 클라이언트, OpenSSL, certbot, curl을 준비한다. 이미지 빌드에 메모리가 부족하면 같은 소스와 공개 설정을 쓰는 별도 빌드 머신에서 빌드하고 검증한 이미지를 이 서버에 가져온다.

## 3. DB, 인증서, 로그인과 설정

1. `/etc/foil/rds.pem`에 AWS가 제공하는 [서울 리전 인증서 번들](https://truststore.pki.rds.amazonaws.com/ap-northeast-2/ap-northeast-2-bundle.pem)을 설치한다. 컨테이너의 UID 10001이 읽을 수 있도록 공개 CA 파일만 0644로 둔다. DB 호스트는 RDS 엔드포인트를 그대로 쓴다. [PostgreSQL TLS 검증](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/PostgreSQL.Concepts.General.SSL.html)은 `verify-full`이다.
2. 운영 담당자가 관리용 시크릿 권한으로 초기 연결을 한 번 수행한다. SSM을 통해 접속한 호스트에서 `PGHOST`에 DB 엔드포인트를 지정하고 아래를 실행한다. 관리용 암호와 새 `foil_app` 암호는 psql 입력 프롬프트에서만 입력한다. `foil_app`은 심사 DB 스키마를 마이그레이션하는 전용 계정이다. 운영 DB 권한은 주지 않는다. 재배포 때 이 스크립트를 다시 실행하지 않는다.
3. 인증서 발급 전 DNS가 올바른지 확인한다. certbot 자동 갱신 타이머를 설정하고 갱신 후 `docker kill --signal=HUP foil-review-edge-1`로 nginx 설정을 다시 읽는다. 갱신 모의실행도 확인한다.

```bash
export PGSSLMODE=verify-full PGSSLROOTCERT=/etc/foil/rds.pem
psql -X -W -U foil_owner -d foil_review -f db-bootstrap.sql
certbot certonly --standalone -d "$HOSTNAME_REVIEW" -m "$ALERT_EMAIL"
certbot renew --dry-run
```

소셜 로그인 세 곳의 **심사용** 앱에서 웹 원본에 `https://<심사 호스트>`를, 콜백에 각각 `/login/oauth2/code/google`, `/login/oauth2/code/kakao`, `/login/oauth2/code/naver`를 붙인 전체 URL을 등록한다. 심사 계정을 각 개발 앱에 허용한다. 로그인 성공 후 프론트는 `/auth/callback`으로 돌아온다. 토스 결제창은 `/payments/success`와 `/payments/fail`로 복귀한다.

[토스 테스트 환경](https://docs.tosspayments.com/guides/v2/get-started/environment)의 **같은 테스트 상점**에서 결제창용 `test_ck_`와 `test_sk_`, 서명 확인용 64자리 보안 키를 준비한다. [키 구분](https://docs.tosspayments.com/reference/using-api/api-keys)을 확인한다. 테스트 웹훅은 `PAYMENT_STATUS_CHANGED`를 `https://<심사 호스트>/api/v1/webhooks/toss`로 등록한다. 이 POST만 초대 없이 API에 전달한다. [토스 서명 규칙](https://docs.tosspayments.com/reference/using-api/webhook-events)에 맞춰 원문·시간·서명을 확인하고 5분을 벗어나면 거절한다. 서버 시계를 동기화한다.

`config.example.json`의 구조대로 `ReviewSecret`의 SecretString에 JSON을 입력한다. 값은 저장소 외부에서 관리한다. 채팅이나 명령행 인자에 비밀 값을 쓰지 않는다.

| 항목 | 채울 값 |
| --- | --- |
| `AUDIENCE`, `TEST_CHECKOUT` | 처음엔 `internal`과 `false`. 테스트 주문 검수 때만 `true`를 사용한다. `examiner`는 테스트 주문이 열려 있고 사업자 정보가 모두 채워진 경우에만 통과한다. 두 환경 모두 초대가 필요하다. 초대를 누구에게 전달할지는 운영팀이 결정한다. |
| `REVIEW_HOST`, `SUPPORT_EMAIL` | 스킴·경로 없는 호스트와 실제 문의 가능한 공개 메일 |
| `S3_BUCKET`, `CDN_DOMAIN`, `KMS_KEY_ID`, `RDS_ENDPOINT` | 스택의 `PhotoBucket`, `CdnDomain`, `EncryptionKey`, `DatabaseEndpoint` |
| `DB_USERNAME`, `DB_PASSWORD`, `JWT_SECRET` | `foil_app`, 전용 암호 20자 이상, 별도로 생성한 무작위 JWT 비밀 값 32바이트 이상 |
| 각 `*_CLIENT_ID`와 `*_CLIENT_SECRET` | 위 세 소셜 앱의 발급값. 프론트에 넣지 않는다. |
| `TOSS_CLIENT_KEY`, `TOSS_SECRET_KEY`, `TOSS_SECURITY_KEY` | 테스트 결제창 키 쌍과 보안 키. 클라이언트 키만 브라우저로 보낸다. 결제를 잠근 상태에서도 서버 기동 검사를 위해 테스트용 값은 필요하다. |
| `OPERATOR` | 공개할 상호, 대표자, 사업자등록번호, 확인된 통신판매업 신고 정보, 전화, 사업장 주소, 개인정보 담당 창구, 검토한 정책 버전. 내부 테스트에서는 빈 문자열을 유지해도 된다. 증빙 원문을 넣지 않는다. |

## 4. 배포와 초대

서버에서 신뢰한 두 저장소의 검수 버전을 같은 상위 폴더에 체크아웃한다. 코드와 스크립트를 확인한 뒤 관리자 권한으로 실행한다. 환경 파일을 덮어쓰지 않도록 작업 트리에 변경이 있으면 중지한다. `REVIEW_SECRET`에는 시크릿의 **ARN**만 넣는다. `deploy.sh`가 임시 환경 파일을 `/run`에 만들고 종료 시 제거한다. 판정 실패 시 값 대신 확인할 항목을 출력한다. `docker compose config` 원문이나 `docker inspect` 출력은 공유하지 않는다.

```bash
cd Backend/ops/review
export REVIEW_SECRET="$REVIEW_CONFIG_ARN"
bash deploy.sh check
bash deploy.sh build
# 첫 배포 이후에는 배포 직전 복원 가능한 스냅샷과 시크릿 버전을 기록한다.
bash deploy.sh deploy
bash verify.sh "$HOSTNAME_REVIEW"
bash invite.sh issue 24
```

- 버전은 두 저장소의 커밋과 공개 빌드 설정 지문으로 구성된다. 공개 값이 바뀌면 이미지를 다시 빌드한다. 비밀 값만 바뀌어도 컨테이너 재생성이 필요하다. `deploy`는 외부 접속을 먼저 멈추고 Flyway를 한 번 실행한다. API와 프론트의 내부 응답, 결제 설정 및 워커 시작 이후의 환불 조회·기한 알림 작업 성공 기록을 확인하고 nginx를 켠다. 검사가 실패하면 접속을 닫은 채 원인을 확인한다.
- `invite.sh issue`에 1~168시간을 지정한다. `invite`는 1회용으로 전달하고 `id`만 발급 대장에 보관한다. HTTPS의 `/__review`에 코드를 입력하고 사이트 안에서 별도로 로그인한다. 브라우저나 기기를 바꾸면 새 초대를 발급한다. `bash invite.sh revoke "$INVITE_ID"`는 사용 전 코드와 사용 중 세션을 모두 차단한다. 만료·철회 후에는 이미 받은 화면을 새로고침하고 API가 401인지 확인한다.
- 공개된 HTTP 경로는 초대 폼과 서명 검증을 거치는 토스 POST이다. 내부 상태 확인 주소, 관리자 권한과 일반 로그인은 별개다. 운영팀은 별도 심사 계정을 승인 절차에 따라 관리자 역할로 지정한다. 자기 신청이나 자기 주문을 직접 심사할 수 없으므로 구매자·판매자·운영팀 계정을 분리한다. 테스트 계정에 실제 계좌나 주민번호를 사용하지 않는다.

## 5. 배포 후 합격 기준

- [ ] 무초대 상태에서 상품과 API를 읽지 못하고 서명 없는 웹훅은 401이다. 초대 만료와 회수, HTTPS 갱신, SSH 차단, DB 외부 접속 차단도 확인한다.
- [ ] 로그인 세 곳, 가입, 쿠키 갱신, 탈퇴, KMS 암복호화를 확인한다. 초기 카탈로그의 [원피스](../../docs/one-piece-catalog-sync.md)·[포켓몬](../../docs/tcgdex-catalog-sync.md) 동기화와 사용 권한을 확인한다. 미승인 자료는 심사에 사용하지 않는다.
- [ ] 판매자 정보와 계좌를 다른 운영팀 계정으로 검토한다. 서로 다른 실물 사진 두 장 이상을 올려 S3 PUT, 이미지 검증, 초대 후 사진 표시를 확인한다. 원본과 CDN 직접 접근은 차단돼야 한다.
- [ ] `TEST_CHECKOUT=false`에서 단일·묶음·제안 주문이 차단된다. 테스트 키로만 열고 주문금액, 승인, 거절, 중복 응답, 서명 재전송, 전액 취소, 부분 환불을 확인한다. 결제사 개발자센터에서 테스트 거래와 동일한 금액인지 대조한다. 실이체·지급완료·회수 기록은 차단된 상태여야 한다.
- [ ] 모의 택배사에서 주문마다 다른 12자리 운송장을 쓴다. `990000000001`처럼 앞 여섯 자리가 `990000`이면 다음 조회에서 배송 완료로, `980000000001`은 배송 중으로 처리한다. 실제 배송사 검수는 따로 진행한다.
- [ ] 사업자 묶음에서 한 장만 반품한다. 품목별 잔액·배송비와 반송비 부담, 반품 승인, 반송 등록, 수령, 운영팀 환불, 시세 제외와 정산 차감을 확인한다. 결과 불명은 재취소하지 않고 조회와 증빙으로 확인한다. 워커는 2분이 지난 미확정 건을 조회하며 환급 기한 임박·경과 알림을 확인한다.
- [ ] `psql -X -W -U foil_app -d foil_review -f review-check.sql`로 V065 이상, 실패한 마이그레이션 없음, 워커 갱신, 이체 기록 0건을 확인한다. 이어서 `../../ops/reconcile.sql`을 읽기 전용으로 실행해 불일치를 조사한다. 매일 한국 시간 03시 15분에 전일 대사를 수행한다. 테스트 상점의 [거래 대사 조회 범위](https://docs.tosspayments.com/guides/v2/get-started/environment)가 최근 3일이므로 다음 날 바로 확인한다.
- [ ] [심사 체크리스트](../../docs/merchant-review.md)에 익명화한 증빙과 잔여 문제를 남긴 뒤에만 심사자 초대를 발급한다.

## 6. 장애·복원·종료

1. 결제 문제 시 `TEST_CHECKOUT=false`로 재배포한다. 웹훅과 기존 주문 조회·취소·환불은 유지한다. 긴급한 정보 노출이라면 먼저 `docker stop foil-review-edge-1`로 앞단을 막고 웹훅 누락을 결제사 조회로 복구한다.
2. 호환되는 이전 버전으로 되돌릴 때는 이전 두 커밋, 공개 설정, 시크릿 버전과 이미지가 모두 일치하는지 확인한다. 스키마가 호환될 때만 `SCHEMA_COMPATIBLE=yes bash deploy.sh rollback`을 실행한다. 롤백은 마이그레이션을 건너뛴다. 적용한 SQL을 수정하거나 이력 행을 지우지 않는다.
3. 호환이 안 되면 보완 마이그레이션을 우선 검토한다. 복구 훈련은 RDS의 별도 인스턴스로 특정 시점을 복원하고 외부 접근·워커·결제를 끈 상태에서 SQL, 복호화, 장부, 사진 표본을 확인한다. 장애 시점 이후 테스트 PG 기록과 DB의 차이를 먼저 정리하고 새 엔드포인트를 반영한다. 복구 시간과 잃을 수 있는 데이터 구간을 기록하고 훈련용 인스턴스를 정리한다.
4. 심사 종료 시 초대를 회수하고 테스트 주문과 환불을 대조한다. 테스트 자료 파기 일정을 적용하고 OAuth·웹훅 등록을 정리한다. 스택 삭제 시에도 S3, KMS, 시크릿, DB 스냅샷은 남을 수 있다. 보존 사유와 비용을 확인하고 복구에 필요한 키를 함께 보존한다. 실서비스는 별도 계정·키·DB·배포 절차로 진행한다.
