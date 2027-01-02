package com.kant.cardhub.auth.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.IOException;

@Component
class OAuthLoginRedirect {

    enum Error {
        ACCESS_DENIED("access_denied"),
        ACCOUNT_UNAVAILABLE("account_unavailable"),
        OAUTH_FAILED("oauth_failed");

        private final String code;

        Error(String code) {
            this.code = code;
        }
    }

    private final AuthProperties properties;

    OAuthLoginRedirect(AuthProperties properties) {
        this.properties = properties;
    }

    void success(HttpServletRequest request, HttpServletResponse response) throws IOException {
        clearTemporaryAuthentication(request);
        response.sendRedirect(properties.oauthSuccessUrl());
    }

    void failure(HttpServletRequest request, HttpServletResponse response, Error error) throws IOException {
        clearTemporaryAuthentication(request);
        String url = UriComponentsBuilder.fromUriString(properties.oauthSuccessUrl())
                .replaceQueryParam("error", error.code)
                .build()
                .encode()
                .toUriString();
        response.sendRedirect(url);
    }

    void mobileFailure(HttpServletRequest request,HttpServletResponse response,Error error,
                       com.kant.cardhub.auth.application.MobileGrants grants,String ticket,String provider)
            throws IOException {
        if (ticket!=null) {
            try {
                String url=grants.failed(ticket,provider,error==Error.ACCESS_DENIED);
                if (url!=null) {
                    clearTemporaryAuthentication(request);
                    response.setHeader("Cache-Control","no-store");
                    response.sendRedirect(url);
                    return;
                }
            } catch (org.springframework.dao.DataAccessException unavailable) {
                // A missing or unverifiable grant must never produce a client deep link.
            }
        }
        failure(request,response,error);
    }

    private void clearTemporaryAuthentication(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        SecurityContextHolder.clearContext();
    }
}
