package com.kant.cardhub.auth.config;

import com.kant.cardhub.auth.api.AuthCookieService;
import com.kant.cardhub.auth.application.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/auth/apple")
@RequiredArgsConstructor
public class AppleLoginController {
    private final AppleIdentity apple;
    private final MobileGrants grants;
    private final OAuthLoginRedirect redirect;
    private final AuthSessionService sessions;
    private final AuthCookieService cookies;

    @GetMapping("/start")
    public void web(HttpServletResponse response) throws IOException {
        response.sendRedirect(grants.start("apple","WEB",MobileGrants.random(),MobileGrants.random(),null).authorizationUrl());
    }

    @GetMapping("/authorize")
    public void login(@RequestParam("foil_ticket") String ticket,HttpServletRequest request,HttpServletResponse response)
            throws IOException {
        grants.open(ticket,"apple");
        var session=request.getSession();
        String nonce=MobileGrants.random();
        session.setAttribute("appleTicket",ticket);
        session.setAttribute("appleNonce",nonce);
        response.sendRedirect(apple.login(ticket,nonce));
    }

    @GetMapping("/callback")
    public void callback(@RequestParam(required=false) String state,@RequestParam(required=false) String code,
                         HttpServletRequest request,HttpServletResponse response) throws IOException {
        var session=request.getSession(false);
        if (session==null || state==null || !state.equals(session.getAttribute("appleTicket"))) {
            redirect.failure(request,response,OAuthLoginRedirect.Error.OAUTH_FAILED); return;
        }
        if (code==null || request.getParameter("error")!=null) {
            boolean cancelled="access_denied".equals(request.getParameter("error"))
                    || "user_cancelled_authorize".equals(request.getParameter("error"));
            redirect.mobileFailure(request,response,cancelled?OAuthLoginRedirect.Error.ACCESS_DENIED:
                    OAuthLoginRedirect.Error.OAUTH_FAILED,grants,state,"apple");
            return;
        }
        var nonce=(String) session.getAttribute("appleNonce");
        session.invalidate();
        try {
            var identity=apple.verify(code,nonce);
            var principal=new DefaultOAuth2User(List.of(new SimpleGrantedAuthority("OAUTH2_USER")),
                    Map.of("sub",identity.sub()),"sub");
            var result=grants.authorized(state,"apple",principal,identity.refreshToken());
            if(result.webUser()!=null) {
                var tokens=sessions.create(result.webUser(),request.getHeader("User-Agent"),request.getRemoteAddr());
                cookies.write(response,tokens.refreshToken());
            }
            response.sendRedirect(result.location());
        } catch(RuntimeException failed) {
            redirect.mobileFailure(request,response,OAuthLoginRedirect.Error.OAUTH_FAILED,grants,state,"apple");
        }
    }
}
