package com.kant.cardhub.market.reference;

import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.security.CurrentUserId;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/admin/external-printings")
@RequiredArgsConstructor
public class PrintingPriceController {
    private final PrintingPrices prices;
    private final com.kant.cardhub.catalog.application.CatalogService catalog;
    public record Mapping(@NotBlank @Pattern(regexp="[A-Za-z0-9_-]{1,160}") String productId,
                          @NotBlank @Size(max=300) String reason) {}

    @GetMapping
    public ApiResponse<List<PrintingPrices.Link>> list(@RequestParam(defaultValue="0") int page) {
        return ApiResponse.success(prices.links(page));
    }
    @PutMapping("/{englishId}/editions/{language}")
    @org.springframework.transaction.annotation.Transactional
    public ApiResponse<UUID> linkEdition(@CurrentUserId UUID actor,@PathVariable UUID englishId,
            @PathVariable com.kant.cardhub.catalog.domain.CardLanguage language,@Valid @RequestBody Mapping input) {
        UUID variant=catalog.tradingEdition(englishId,language);
        prices.link(actor,variant,input.productId(),input.reason());
        return ApiResponse.success(variant);
    }

    @PutMapping("/{variant}")
    public ApiResponse<Void> link(@CurrentUserId UUID actor,@PathVariable UUID variant,@Valid @RequestBody Mapping input) {
        prices.link(actor,variant,input.productId(),input.reason());
        return ApiResponse.empty();
    }
    @DeleteMapping("/{variant}")
    public ApiResponse<Void> remove(@CurrentUserId UUID actor,@PathVariable UUID variant) {
        prices.link(actor,variant,null,"연결 해제");
        return ApiResponse.empty();
    }
}
