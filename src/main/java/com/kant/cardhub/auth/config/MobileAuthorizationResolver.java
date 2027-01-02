package com.kant.cardhub.auth.config;

import com.kant.cardhub.auth.application.MobileGrants;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.*;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;

final class MobileAuthorizationResolver implements OAuth2AuthorizationRequestResolver {
    private final DefaultOAuth2AuthorizationRequestResolver delegate;
    private final MobileGrants grants;
    private static final String ATTR = MobileAuthorizationResolver.class.getName();
    record Handoff(String state,String provider,String ticket) implements java.io.Serializable {}

    MobileAuthorizationResolver(ClientRegistrationRepository registrations, MobileGrants grants) {
        this.grants=grants;
        delegate=new DefaultOAuth2AuthorizationRequestResolver(registrations,"/oauth2/authorization");
    }

    @Override public OAuth2AuthorizationRequest resolve(HttpServletRequest request) {
        return bind(request,delegate.resolve(request));
    }
    @Override public OAuth2AuthorizationRequest resolve(HttpServletRequest request,String id) {
        return bind(request,delegate.resolve(request,id));
    }

    private OAuth2AuthorizationRequest bind(HttpServletRequest request,OAuth2AuthorizationRequest authorization) {
        if(authorization==null) return null;
        var session=request.getSession();
        session.removeAttribute(ATTR);
        var ticket=request.getParameter("foil_ticket");
        if(ticket!=null) {
            String provider=authorization.getAttribute("registration_id");
            try { grants.open(ticket,provider); }
            catch (com.kant.cardhub.common.error.BusinessException e) {
                throw new OAuth2AuthenticationException("invalid_request");
            }
            session.setAttribute(ATTR,new Handoff(authorization.getState(),provider,ticket));
        }
        return authorization;
    }

    static Handoff failedHandoff(HttpServletRequest request) {
        var session=request.getSession(false);
        if (session==null || !(session.getAttribute(ATTR) instanceof Handoff handoff)) return null;
        if (!handoff.state().equals(request.getParameter("state")) ||
                !request.getRequestURI().equals(request.getContextPath()+"/login/oauth2/code/"+handoff.provider()))
            return null;
        session.removeAttribute(ATTR);
        return handoff;
    }

    static String ticket(HttpServletRequest request,String provider) {
        var session=request.getSession(false);
        if(session==null || !(session.getAttribute(ATTR) instanceof Handoff handoff)) return null;
        session.removeAttribute(ATTR);
        if(!handoff.state().equals(request.getParameter("state")) || !handoff.provider().equals(provider))
            throw new OAuth2AuthenticationException("invalid_state");
        return handoff.ticket();
    }
}
