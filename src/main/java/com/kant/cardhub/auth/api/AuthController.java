package com.kant.cardhub.auth.api;

import com.kant.cardhub.auth.application.AuthSessionService;
import com.kant.cardhub.auth.application.AuthTokens;
import com.kant.cardhub.common.api.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    @org.springframework.beans.factory.annotation.Autowired
    private com.kant.cardhub.auth.application.AppleIdentity apple;
    private final AuthSessionService authSessionService;
    private final AuthCookieService authCookieService;
    private final ObjectProvider<ClientRegistrationRepository> registrations;

    public AuthController(
            AuthSessionService authSessionService,
            AuthCookieService authCookieService,
            ObjectProvider<ClientRegistrationRepository> registrations
    ) {
        this.authSessionService = authSessionService;
        this.authCookieService = authCookieService;
        this.registrations = registrations;
    }

    @GetMapping("/providers")
    ApiResponse<List<String>> providers() {
        ClientRegistrationRepository repository = registrations.getIfAvailable();
        var enabled=new java.util.ArrayList<String>();
        if(repository!=null) Stream.of("kakao","naver","google")
                .filter(id -> repository.findByRegistrationId(id)!=null).forEach(enabled::add);
        if(apple!=null && apple.enabled()) enabled.add("apple");
        return ApiResponse.success(enabled);
    }

    @GetMapping("/csrf")
    ApiResponse<Map<String, String>> csrf(CsrfToken csrfToken) {
        return ApiResponse.success(Map.of(
                "headerName", csrfToken.getHeaderName(),
                "parameterName", csrfToken.getParameterName(),
                "token", csrfToken.getToken()
        ));
    }

    @PostMapping("/reissue")
    ApiResponse<TokenResponse> reissue(
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        AuthTokens tokens;
        try {
            tokens = authSessionService.reissue(authCookieService.readRefreshToken(request),
                    request.getHeader("User-Agent"), request.getRemoteAddr());
        } catch (com.kant.cardhub.common.error.BusinessException ex) {
            // A concurrent tab can be writing the replacement cookie during a 409.
            switch (ex.errorCode()) {
                case INVALID_REFRESH_TOKEN, REFRESH_TOKEN_REUSED -> authCookieService.clear(response);
                default -> { }
            }
            throw ex;
        }
        authCookieService.write(response, tokens.refreshToken());
        return ApiResponse.success(TokenResponse.from(tokens));
    }

    @PostMapping("/logout")
    ResponseEntity<ApiResponse<Void>> logout(
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        authSessionService.logout(authCookieService.readRefreshToken(request));
        authCookieService.clear(response);
        return ResponseEntity.ok(ApiResponse.empty());
    }
}
