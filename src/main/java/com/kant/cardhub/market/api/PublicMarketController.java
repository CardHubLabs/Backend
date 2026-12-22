package com.kant.cardhub.market.api;

import com.kant.cardhub.catalog.domain.GameCode;
import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.market.application.PublicMarketRead;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import com.kant.cardhub.market.application.MarketSegments;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/market")
public class PublicMarketController {
    private final PublicMarketRead market;

    private final MarketSegments segments;

    @GetMapping("/cards/batch")
    public ApiResponse<Map<UUID,List<MarketSegments.Segment>>> batch(@RequestParam List<UUID> variantIds) {
        return ApiResponse.success(segments.batch(variantIds));
    }

    public PublicMarketController(PublicMarketRead market,MarketSegments segments) {
        this.segments=segments;
        this.market = market;
    }

    @GetMapping("/trades")
    public ApiResponse<PublicMarketRead.Slice<PublicMarketRead.RecentTrade>> trades(
            @RequestParam(required = false) GameCode gameCode,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size
    ) {
        return ApiResponse.success(market.trades(gameCode, page, size));
    }

    @GetMapping("/rankings")
    public ApiResponse<PublicMarketRead.Slice<PublicMarketRead.Ranking>> rankings(
            @RequestParam(required = false) GameCode gameCode,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size
    ) {
        return ApiResponse.success(market.rankings(gameCode, page, size));
    }
}
