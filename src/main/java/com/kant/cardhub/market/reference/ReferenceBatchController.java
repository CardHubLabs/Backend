package com.kant.cardhub.market.reference;

import com.kant.cardhub.common.api.ApiResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/market/reference-prices")
@RequiredArgsConstructor
public class ReferenceBatchController {
    private final ReferencePriceStore prices;

    @GetMapping("/batch")
    public ApiResponse<Map<UUID,ReferencePriceStore.Quote>> batch(@RequestParam List<UUID> variantIds) {
        return ApiResponse.success(prices.rawBatch(variantIds));
    }
}
