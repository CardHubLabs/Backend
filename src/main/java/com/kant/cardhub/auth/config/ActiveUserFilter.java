package com.kant.cardhub.auth.config;

import com.kant.cardhub.common.error.TraceIdFilter;
import com.kant.cardhub.user.domain.UserStatus;
import com.kant.cardhub.user.infrastructure.UserRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

@Component
public class ActiveUserFilter extends OncePerRequestFilter {

    private final UserRepository userRepository;
    @org.springframework.beans.factory.annotation.Autowired
    private com.kant.cardhub.auth.infrastructure.AuthSessionRepository sessions;

    @org.springframework.beans.factory.annotation.Autowired
    private ViewerContext viewers;
    @org.springframework.beans.factory.annotation.Autowired
    private com.kant.cardhub.mobile.AppReleasePolicy releases;

    public ActiveUserFilter(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (!(authentication instanceof JwtAuthenticationToken)) {
            filterChain.doFilter(request, response);
            return;
        }

        UserStatus status;
        try {
            UUID userId = UUID.fromString(authentication.getName());
            String family = ((JwtAuthenticationToken) authentication).getToken().getClaimAsString("sid");
            if (family!=null && !sessions.existsByUser_IdAndFamilyIdAndRevokedAtIsNullAndExpiresAtAfter(
                    userId,UUID.fromString(family),java.time.Instant.now())) {
                SecurityContextHolder.clearContext();
                writeError(request,response,401,"UNAUTHORIZED","로그인이 종료되었습니다.");
                return;
            }
            status = userRepository.findStatusById(userId).orElse(UserStatus.WITHDRAWN);
        } catch (IllegalArgumentException exception) {
            status = UserStatus.WITHDRAWN;
        }

        boolean restricted = status == UserStatus.SUSPENDED && existingTradeRequest(request);
        if (status == UserStatus.ACTIVE || restricted) {
            String client=((JwtAuthenticationToken)authentication).getToken().getClaimAsString("client");
            String path=request.getRequestURI();
            if (("ANDROID".equals(client) || "IOS".equals(client)) && "POST".equals(request.getMethod()) &&
                    path.matches("/api/v1/(orders(/group|/[a-fA-F0-9-]{36}/payment-attempts)?|listings(/[a-fA-F0-9-]{36}/offers)?|offers/[a-fA-F0-9-]{36}/respond|bids)") &&
                    !releases.allowed(client,request.getHeader("X-App-Build"))) {
                writeError(request,response,409,"APP_UNAVAILABLE","앱 업데이트 또는 점검 상태를 확인해 주세요.");
                return;
            }
            if (("ANDROID".equals(client) || "IOS".equals(client)) && "POST".equals(request.getMethod())) {
                String key=request.getHeader("Idempotency-Key");
                if ((path.matches("/api/v1/orders(/group)?") && (key==null || key.isBlank()))
                        || (path.equals("/api/v1/payments/confirm") && (key==null || !key.startsWith("app:")))) {
                    writeError(request,response,400,"VALIDATION_ERROR","결제 또는 주문 요청 키를 확인해 주세요.");
                    return;
                }
            }
            if (!restricted && requiresOnboarding(request)
                    && !userRepository.findOnboardingCompletedById(UUID.fromString(authentication.getName())).orElse(false)) {
                writeError(request, response, 422, "ONBOARDING_REQUIRED", "가입 정보를 완성해야 합니다.");
                return;
            }
            if(viewers==null) filterChain.doFilter(request,response);
            else viewers.apply(UUID.fromString(authentication.getName()),request,response,filterChain);
            return;
        }
        SecurityContextHolder.clearContext();
        int httpStatus = status == UserStatus.SUSPENDED ? 403 : 401;
        String code = status == UserStatus.SUSPENDED ? "USER_SUSPENDED" : "UNAUTHORIZED";
        String message = status == UserStatus.SUSPENDED ? "정지된 사용자입니다." : "인증이 필요합니다.";
        writeError(request, response, httpStatus, code, message);
    }

    private static boolean existingTradeRequest(HttpServletRequest request) {
        String path=request.getRequestURI();
        String id="[0-9a-fA-F-]{36}";
        if (path.matches("/api/v1/(users/me/(withdrawal-request|sessions(/[a-fA-F0-9-]{36})?|devices/[a-fA-F0-9-]{36}|notification-settings|blocks(/[a-fA-F0-9-]{36})?)|auth/(logout-all|mobile/logout|mobile/refresh))")) return true;
        return switch(request.getMethod()) {
            case "GET" -> path.matches("/api/v1/(catalog|market|listings|sellers|certs|cards|search)(/.*)?") ||
                    path.matches("/api/v1/(users/me(/(orders|sales|support|settlements))?|shipping/carriers|orders/"+id+
                    "(/(payment|refund|refunds|shipment|business))?|support/"+id+"(/evidence/"+id+")?)");
            case "POST" -> path.matches("/api/v1/(orders/"+id+
                    "/(cancel|seller-cancel|confirm|shipment|auto-confirm/hold|return|returns|returns/estimate|refund-request)|support(/"+id+
                    "/(messages|evidence|return-shipment|return-received))?|auth/(logout|reissue))");
            case "PATCH" -> path.matches("/api/v1/orders/"+id+"/shipment");
            default -> false;
        };
    }

    private boolean requiresOnboarding(HttpServletRequest request) {
        String method = request.getMethod();
        if ("GET".equals(method) || "HEAD".equals(method) || "OPTIONS".equals(method)) {
            return false;
        }
        String path = request.getRequestURI();
        if (method.equals("POST") && path.equals("/api/v1/events")) return false;
        if (method.equals("POST") && path.matches("/api/v1/catalog/cards/[0-9a-fA-F-]{36}/prepare")) return false;
        if (path.matches("/api/v1/users/me/(withdrawal-request|consents|sessions/.+)")) return false;
        return !path.equals("/api/v1/users/me") && !path.startsWith("/api/v1/auth/");
    }

    private void writeError(
            HttpServletRequest request,
            HttpServletResponse response,
            int status,
            String code,
            String message
    ) throws IOException {
        Object trace = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":\"" + code + "\",\"message\":\"" + message
                + "\",\"traceId\":\"" + (trace == null ? "unknown" : trace) + "\",\"fieldErrors\":[]}");
    }
}
