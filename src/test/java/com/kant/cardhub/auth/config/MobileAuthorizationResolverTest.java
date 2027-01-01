package com.kant.cardhub.auth.config;

import com.kant.cardhub.auth.application.MobileGrants;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.client.registration.*;
import org.springframework.security.oauth2.core.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class MobileAuthorizationResolverTest {
    private final ClientRegistration provider = ClientRegistration.withRegistrationId("google")
        .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
        .clientId("test-client").clientSecret("test-value")
        .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
        .authorizationUri("https://oauth.example.test/authorize")
        .tokenUri("https://oauth.example.test/token").build();
    private final MobileGrants grants = mock(MobileGrants.class);
    private final MobileAuthorizationResolver resolver = new MobileAuthorizationResolver(
            new InMemoryClientRegistrationRepository(provider),grants);

    @Test
    void mobileHandoffIsBoundToTheProviderAndSpringStateAndNeverForwardedUpstream() {
        var request=new MockHttpServletRequest("GET","/oauth2/authorization/google");
        request.setServletPath(request.getRequestURI());
        String ticket=MobileGrants.random();
        request.setParameter("foil_ticket",ticket);
        var oauth=resolver.resolve(request);
        verify(grants).open(ticket,"google");
        assertThat(oauth.getAuthorizationRequestUri()).doesNotContain(ticket);
        request.setParameter("state",oauth.getState());
        assertThat(MobileAuthorizationResolver.ticket(request,"google")).isEqualTo(ticket);
        assertThat(MobileAuthorizationResolver.ticket(request,"google")).isNull();
        resolver.resolve(request);
        request.setParameter("state","stale");
        assertThatThrownBy(()->MobileAuthorizationResolver.ticket(request,"google"))
            .isInstanceOf(OAuth2AuthenticationException.class);
    }
}
