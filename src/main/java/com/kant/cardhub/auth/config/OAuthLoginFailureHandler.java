package com.kant.cardhub.auth.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.stereotype.Component;

import java.io.IOException;

@Component
class OAuthLoginFailureHandler implements AuthenticationFailureHandler {

    private final OAuthLoginRedirect redirect;
    @org.springframework.beans.factory.annotation.Autowired
    private com.kant.cardhub.auth.application.MobileGrants grants;

    OAuthLoginFailureHandler(OAuthLoginRedirect redirect) {
        this.redirect = redirect;
    }

    @Override
    public void onAuthenticationFailure(
            HttpServletRequest request,
            HttpServletResponse response,
            AuthenticationException exception
    ) throws IOException {
        boolean accessDenied = exception instanceof OAuth2AuthenticationException oauth
                && OAuth2ErrorCodes.ACCESS_DENIED.equals(oauth.getError().getErrorCode());
        var handoff=MobileAuthorizationResolver.failedHandoff(request);
        var error=accessDenied ? OAuthLoginRedirect.Error.ACCESS_DENIED : OAuthLoginRedirect.Error.OAUTH_FAILED;
        if (handoff==null) redirect.failure(request,response,error);
        else redirect.mobileFailure(request,response,error,grants,handoff.ticket(),handoff.provider());
    }
}
