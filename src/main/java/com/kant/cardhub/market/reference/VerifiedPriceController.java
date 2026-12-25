package com.kant.cardhub.market.reference;

import com.kant.cardhub.catalog.domain.CardLanguage;
import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.security.CurrentUserId;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/admin/verified-prices")
@RequiredArgsConstructor
public class VerifiedPriceController {
    private final VerifiedPrices prices;

    @GetMapping
    public ApiResponse<VerifiedPrices.Page> list(@RequestParam(defaultValue="0") int page,
                                                @RequestParam(defaultValue="20") int size,
                                                @RequestParam(defaultValue="false") boolean staleOnly) {
        return ApiResponse.success(prices.list(page,size,staleOnly));
    }

    @GetMapping("/{target}/editions/{language}")
    public ApiResponse<VerifiedPrices.Review> review(@PathVariable UUID target,@PathVariable CardLanguage language) {
        return ApiResponse.success(prices.review(target,language));
    }

    @PutMapping("/{target}/editions/{language}")
    public ApiResponse<UUID> save(@CurrentUserId UUID actor,@PathVariable UUID target,@PathVariable CardLanguage language,
                                  @Valid @RequestBody VerifiedPrices.Input input) {
        return ApiResponse.success(prices.save(actor,target,language,input));
    }

    @DeleteMapping("/{variant}/{id}")
    public ApiResponse<Void> remove(@CurrentUserId UUID actor,@PathVariable UUID variant,@PathVariable UUID id) {
        prices.remove(actor,variant,id);
        return ApiResponse.empty();
    }

    @PutMapping("/{target}/priority")
    public ApiResponse<Void> priority(@CurrentUserId UUID actor,@PathVariable UUID target,@RequestParam boolean enabled) {
        prices.prioritize(actor,target,enabled);
        return ApiResponse.empty();
    }
}
