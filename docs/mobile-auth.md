# 앱 로그인과 기기 관리

유효한 앱 인증 도중 취소되면 등록된 서비스의 `/app/login?error=access_denied&state=…`로 돌아온다. 다른 실패는 `oauth_failed`다. 앱은 state를 먼저 확인하고 오류 응답에서 토큰 교환을 시도하지 않는다. 세션과 state가 일치하지 않거나 기한이 지나면 앱 링크를 발급하지 않는다. [화면별 처리](frontend-integration-v066-v068.md)를 참고한다.

모든 상대 경로의 기준은 `/api/v1`이다. 웹은 기존 HttpOnly 갱신 쿠키와 CSRF를 사용한다. 앱은 시스템 브라우저를 사용하고 앱 전용 응답에서 받은 갱신 토큰을 안전한 기기 저장소에 보관한다. [네이티브 앱 OAuth 권고](https://datatracker.ietf.org/doc/html/rfc8252)를 참고한다.

## 앱에서 로그인하기

1. `GET /auth/providers`에서 활성화된 `google`, `kakao`, `naver`, `apple`만 표시한다. 로그인마다 암호학적 난수로 새로운 `state`와 `codeVerifier`를 만든다. 각각 32바이트를 패딩 없는 base64url로 표현하면 된다. `codeChallenge`는 verifier ASCII 바이트의 SHA-256 결과를 패딩 없는 base64url로 인코딩한 값이다.
2. `POST /auth/mobile/start`에 `X-App-Build`와 아래 JSON을 보낸다. state는 base64url 문자 22~128자, verifier는 RFC 7636 허용 문자 43~128자다. 예시의 대괄호 부분은 실제 값으로 교체한다.

```json
{"provider":"google","platform":"IOS","codeChallenge":"[S256 결과 43자]","state":"[매번 새로 만든 값]"}
```

3. `data.authorizationUrl`을 같은 서비스의 허용된 HTTPS 호스트인지 확인하고 시스템 인증 브라우저에서 연다. 티켓은 한 번만 열 수 있고 유효 시간은 10분이다. 서버가 제공자 리다이렉트와 브라우저 세션을 확인한다. 브라우저를 닫았거나 실패한 경우 해당 로그인 시도만 취소한다.
4. `https://서비스도메인/app/login?code=…&state=…`를 앱이 받으면 스킴·호스트·경로·state를 먼저 대조한다. `POST /auth/mobile/exchange`에 `code`, `state`, `codeVerifier`를 보낸다. 코드는 60초 이내 한 번만 사용할 수 있다. 처음 로그인할 때는 이전 회원의 Authorization 헤더를 보내지 않는다.
5. `data.tokens.accessToken`, `accessTokenExpiresAt`, `refreshToken`을 확인한다. 갱신 토큰은 iOS Keychain 또는 Android Keystore로 보호된 저장소에 넣는다. 액세스 토큰은 메모리에 두고 `Authorization: Bearer …`로 보낸다. `GET /users/me`로 가입 완료 여부를 확인한다.

링크가 앱으로 열리지 않으면 브라우저 안내를 보고 앱으로 돌아와 새로 시도한다. URL, 코드, 쿠키, 인증 헤더, 키와 응답 본문은 로그·딥링크 분석·크래시 리포트에서 뺀다.

## 기기와 소셜 계정 관리

| 동작 | 요청과 주의점 |
|---|---|
| 갱신 | `POST /auth/mobile/refresh` 본문 `{"refreshToken":"…"}`. `data` 바로 아래 새 토큰 쌍을 원자적으로 저장 |
| 동시 갱신 | 앱 프로세스에서 한 요청만 보냄. 회전 후 5초 내 같은 토큰은 409, 이후 재사용은 해당 기기 세션을 폐기하므로 새로 로그인 |
| 로그아웃 | `POST /auth/mobile/logout`에 최신 refreshToken 전송 후 로컬 토큰·사용자별 캐시 제거 |
| 기기 목록 | `GET /users/me/sessions`의 `id, platform, signedInAt, expiresAt, current` 사용 |
| 기기 종료 | `DELETE /users/me/sessions/{id}` 또는 `POST /auth/logout-all`. 종료된 세션의 기기 푸시도 해제됨 |
| 소셜 연결 | 최근 5분 안에 로그인한 회원이 `POST /users/me/social-links`에 start와 같은 입력과 Bearer를 보냄. 교환에도 같은 회원의 유효한 Bearer 사용. 성공하면 `data.linked=true`이며 기존 세션 유지 |

이메일이 일치해도 회원은 자동 통합되지 않는다. 이미 타인에게 연결된 소셜 식별자나 중복 제공자는 거절한다. 기존 로그인 세션에서 재인증한 뒤 연결 기능을 사용한다. V061 이전에 발행된 세션 식별자 없는 액세스 토큰은 원래 만료 시각까지 유효할 수 있다.

## 제공자 설정

- `OAUTH_SUCCESS_URL`에 환경별 웹 성공 주소를 넣는다. 서버는 그 HTTPS 출처만 앱 복귀 주소로 사용한다. 기존 세 제공자의 등록 주소는 `/login/oauth2/code/{provider}`이다.
- Apple은 Services ID, Team ID, Key ID, 서명용 개인 키를 각각 `APPLE_CLIENT_ID`, `APPLE_TEAM_ID`, `APPLE_KEY_ID`, `APPLE_PRIVATE_KEY_BASE64`에 설정한다. 마지막 값은 PKCS#8 DER 바이트를 base64로 한 번 인코딩한다. 네 값을 모두 비우면 Apple 로그인이 꺼진다.
- Apple 콘솔에는 HTTPS `/api/v1/auth/apple/callback`을 등록한다. 웹 시작은 `GET /api/v1/auth/apple/start`다. 서버가 서명과 발급자, 대상, 만료, nonce를 검증하고 Apple의 고유 회원 식별자를 사용한다. 탈퇴 시 암호화한 갱신 토큰으로 연동을 해제하고 실패하면 워커가 재시도한다.
- [Apple 연결 도메인](https://developer.apple.com/documentation/xcode/supporting-associated-domains)과 [Android 웹사이트 연결](https://developer.android.com/training/app-links/configure-assetlinks)을 설정한다. 서버 파일과 인증서 준비는 [운영 절차](production-deployment.md)에 있다.
