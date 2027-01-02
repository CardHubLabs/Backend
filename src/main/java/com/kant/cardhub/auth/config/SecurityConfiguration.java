package com.kant.cardhub.auth.config;

import com.kant.cardhub.common.config.CorsProperties;
import com.kant.cardhub.common.error.TraceIdFilter;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.Cookie;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.time.Duration;
import java.util.List;

@Configuration
@EnableMethodSecurity
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class SecurityConfiguration {

    // Events never use authentication credentials, HTTP sessions or the refresh cookie.
    @Bean
    @org.springframework.core.annotation.Order(1)
    SecurityFilterChain eventIngestion(HttpSecurity http) throws Exception {
        return http.securityMatcher("/api/v1/events", "/api/v1/ads/**")
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(c -> c.disable()).cors(Customizer.withDefaults())
                .authorizeHttpRequests(a -> a.requestMatchers(HttpMethod.POST,
                                "/api/v1/events", "/api/v1/ads/impressions", "/api/v1/ads/clicks").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/ads/home", "/api/v1/ads/contact",
                                "/api/v1/ads/creatives/*").permitAll()
                        .anyRequest().denyAll()).build();
    }

    @Bean
    SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            ObjectProvider<ClientRegistrationRepository> clientRegistrations,
            OAuthLoginSuccessHandler successHandler,
            OAuthLoginFailureHandler failureHandler,
            AuthProperties authProperties,
            com.kant.cardhub.auth.application.MobileGrants grants,
            ActiveUserFilter activeUserFilter
    ) throws Exception {
        CookieCsrfTokenRepository csrfRepository = CookieCsrfTokenRepository.withHttpOnlyFalse();
        csrfRepository.setCookiePath("/");
        CsrfTokenRequestAttributeHandler csrfHandler = new CsrfTokenRequestAttributeHandler();
        csrfHandler.setCsrfRequestAttributeName("_csrf");
        http
                .cors(Customizer.withDefaults())
                .csrf(csrf -> csrf
                        .csrfTokenRepository(csrfRepository)
                        .csrfTokenRequestHandler(csrfHandler)
                        .requireCsrfProtectionMatcher(request -> {
                            String method = request.getMethod();
                            boolean unsafe = !("GET".equals(method) || "HEAD".equals(method)
                                    || "TRACE".equals(method) || "OPTIONS".equals(method));
                            if (!unsafe) {
                                return false;
                            }
                            if (request.getCookies() == null) {
                                return false;
                            }
                            for (Cookie cookie : request.getCookies()) {
                                if (authProperties.refreshCookieName().equals(cookie.getName())) {
                                    return true;
                                }
                            }
                            return false;
                        })
                )
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers("/api/v1/auth/logout-all").authenticated()
                        .requestMatchers(
                                "/api/v1/app-config",
                                "/actuator/health/**",
                                "/api/v1/auth/**",
                                "/api/v1/webhooks/toss",
                                "/oauth2/**",
                                "/login/**",
                                "/v3/api-docs/**",
                                "/swagger-ui/**",
                                "/swagger-ui.html"
                        ).permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/catalog/cards/*/prepare").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/listings/*/stats").authenticated()
                        .requestMatchers(HttpMethod.GET,
                                "/api/v1/catalog/**", "/api/v1/cards/*/bids/top", "/api/v1/certs/*/*", "/api/v1/search/popular",
                                "/api/v1/listings/**",
                                "/api/v1/market/**",
                                "/api/v1/selling-policy", "/api/v1/sellers/*/business", "/api/v1/sellers", "/api/v1/sellers/*/reviews", "/api/v1/sellers/*", "/api/v1/sellers/*/listings",
                                "/api/v1/games/*/psa10"
                        ).permitAll()
                        .requestMatchers("/actuator/metrics", "/actuator/metrics/**").hasRole("ADMIN")
                        .requestMatchers("/api/v1/admin/**").hasRole("ADMIN")
                        .anyRequest().authenticated()
                )
                .oauth2ResourceServer(resource -> resource
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter()))
                        .authenticationEntryPoint((request, response, exception) -> writeSecurityError(response, request, 401, "UNAUTHORIZED", "인증이 필요합니다."))
                )
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, exception) -> writeSecurityError(response, request, 401, "UNAUTHORIZED", "인증이 필요합니다."))
                        .accessDeniedHandler((request, response, exception) -> writeSecurityError(response, request, 403, "FORBIDDEN", "접근 권한이 없습니다."))
                )
                .addFilterAfter(activeUserFilter, BearerTokenAuthenticationFilter.class);

        if (clientRegistrations.getIfAvailable() != null) {
            var resolver=new MobileAuthorizationResolver(clientRegistrations.getIfAvailable(),grants);
            http.oauth2Login(oauth -> oauth.authorizationEndpoint(e->e.authorizationRequestResolver(resolver))
                    .successHandler(successHandler).failureHandler(failureHandler));
        }
        return http.build();
    }

    @Bean
    CorsConfigurationSource corsConfigurationSource(CorsProperties properties) {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(properties.origins());
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        configuration.setAllowedHeaders(List.of(HttpHeaders.AUTHORIZATION, HttpHeaders.CONTENT_TYPE, "X-XSRF-TOKEN", "X-Trace-Id", "Idempotency-Key",
                "X-Access-Reason", "X-App-Build"));
        configuration.setExposedHeaders(List.of("X-Trace-Id"));
        configuration.setAllowCredentials(true);
        configuration.setMaxAge(Duration.ofHours(1));
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }

    private JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtGrantedAuthoritiesConverter authorities = new JwtGrantedAuthoritiesConverter();
        authorities.setAuthoritiesClaimName("roles");
        authorities.setAuthorityPrefix("ROLE_");
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(authorities);
        return converter;
    }

    private void writeSecurityError(
            HttpServletResponse response,
            jakarta.servlet.http.HttpServletRequest request,
            int status,
            String code,
            String message
    ) throws java.io.IOException {
        Object trace = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":\"" + code + "\",\"message\":\"" + message
                + "\",\"traceId\":\"" + (trace == null ? "unknown" : trace) + "\",\"fieldErrors\":[]}");
    }
}
