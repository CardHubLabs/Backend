package com.kant.cardhub.advertising;

import com.kant.cardhub.common.api.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/ads")
@RequiredArgsConstructor
@Slf4j
public class AdController {
    private final AdDelivery delivery;
    private final AdMedia media;
    @Value("${FOIL_AD_CONTACT:}") private String contact;
    private static final Pattern AUTOMATED = Pattern.compile("bot|spider|crawl|preview|headless|slurp|facebookexternalhit",
            Pattern.CASE_INSENSITIVE);

    public record Event(@NotNull UUID token) {}

    private static boolean automated(HttpServletRequest request) {
        String agent = request.getHeader("User-Agent");
        return agent==null || agent.isBlank() || AUTOMATED.matcher(agent).find()
                || "prefetch".equalsIgnoreCase(request.getHeader("Purpose"))
                || "prefetch".equalsIgnoreCase(request.getHeader("Sec-Purpose"));
    }

    @GetMapping("/contact")
    public ApiResponse<?> contact() {
        return ApiResponse.success(contact.isBlank() ? null : Map.of("email",contact));
    }

    @GetMapping("/home")
    public ApiResponse<AdDelivery.Banner> home(@RequestParam AdDelivery.Platform platform,
                                              HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
        if (automated(request) || !"GET".equals(request.getMethod())) return ApiResponse.success(null);
        try {
            return ApiResponse.success(delivery.issue(platform));
        } catch (DataAccessException | TransactionException unavailable) {
            log.warn("Ad selection unavailable ({})", unavailable.getClass().getSimpleName());
            return ApiResponse.success(null);
        }
    }

    @GetMapping("/creatives/{id}")
    public ResponseEntity<byte[]> image(@PathVariable UUID id) {
        return delivery.enabled() ? media.image(id,false,delivery.platforms()) : ResponseEntity.notFound().build();
    }

    @PostMapping("/impressions")
    public ApiResponse<Void> impression(@RequestBody @Valid Event event, HttpServletRequest request) {
        if (!automated(request)) delivery.record(event.token(),false);
        return ApiResponse.empty();
    }

    @PostMapping("/clicks")
    public ApiResponse<Void> click(@RequestBody @Valid Event event, HttpServletRequest request) {
        if (!automated(request)) delivery.record(event.token(),true);
        return ApiResponse.empty();
    }
}
