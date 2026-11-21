package com.kant.cardhub.market.api;

import com.kant.cardhub.catalog.domain.GameCode;
import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.market.application.PublicMarketRead;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/market")
public class PublicMarketController {
    private final PublicMarketRead market;

    public PublicMarketController(PublicMarketRead market) {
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
