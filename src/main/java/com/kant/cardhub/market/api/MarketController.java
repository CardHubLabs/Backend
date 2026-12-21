package com.kant.cardhub.market.api;

import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.listing.domain.CardCondition;
import com.kant.cardhub.listing.domain.Grading;
import com.kant.cardhub.market.application.MarketApplicationService;
import com.kant.cardhub.market.application.MarketSegments;
import com.kant.cardhub.market.reference.PriceGuide;
import com.kant.cardhub.trade.domain.Trade;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/market/cards/{variantId}")
public class MarketController {

    private final MarketApplicationService marketService;
    private final com.kant.cardhub.market.application.MarketSegments segments;
    private final com.kant.cardhub.market.reference.ReferencePriceStore references;

    private final PriceGuide guide;

    public MarketController(MarketApplicationService marketService, MarketSegments segments, com.kant.cardhub.market.reference.ReferencePriceStore references, PriceGuide guide) {
        this.guide = guide;
        this.marketService = marketService;
        this.segments = segments; this.references = references;
    }

    @GetMapping
    public ApiResponse<MarketResponse> market(@PathVariable UUID variantId,
            @RequestParam(required=false) String condition, @RequestParam(required=false) String gradingCompany,
            @RequestParam(required=false) String grade, @RequestParam(required=false) String label) {
        marketService.get(variantId);
        boolean selected = condition != null || gradingCompany != null || grade != null || label != null;
        if (selected) validateComparison(condition, gradingCompany, grade, label);
        var all = segments.get(variantId);
        var choice = selected ? all.stream().filter(v -> java.util.Objects.equals(condition,v.condition())
                && java.util.Objects.equals(gradingCompany,v.gradingCompany()) && java.util.Objects.equals(grade,v.grade())
                && java.util.Objects.equals(label,v.label())).findFirst().orElse(null) : null;
        return ApiResponse.success(new MarketResponse(variantId,
                choice==null?null:choice.recentPrice(),choice==null?null:choice.average7d(),choice==null?null:choice.median7d(),
                choice==null?null:choice.average30d(),choice==null?null:choice.median30d(),choice==null?null:choice.average90d(),
                choice==null?null:choice.median90d(),choice==null?null:choice.activeLowestPrice(),
                choice==null?(selected?0:all.stream().mapToLong(v->v.volume30d()).sum()):choice.volume30d(), java.time.Instant.now(), all));
    }

    @GetMapping("/history")
    public ApiResponse<MarketSegments.History> history(@PathVariable UUID variantId,
            @RequestParam(required = false) String condition, @RequestParam(required = false) String gradingCompany,
            @RequestParam(required = false) String grade, @RequestParam(required = false) String label) {
        validateComparison(condition, gradingCompany, grade, label);
        marketService.get(variantId);
        return ApiResponse.success(segments.history(variantId, condition, gradingCompany, grade, label));
    }

    private static void validateComparison(String condition, String company, String grade, String label) {
        if (condition != null) {
            CardCondition.valueOf(condition);
            if (company != null || grade != null || label != null) {
                throw new IllegalArgumentException("일반 카드에는 감정 정보를 지정할 수 없습니다.");
            }
        } else {
            Grading.validateGrade(company, grade);
        }
    }

    @GetMapping("/reference-prices/by-segment")
    public ApiResponse<PriceGuide.Guide> priceGuide(@PathVariable UUID variantId) {
        marketService.get(variantId);
        return ApiResponse.success(guide.get(variantId));
    }

    @GetMapping("/reference-prices")
    public ApiResponse<java.util.List<com.kant.cardhub.market.reference.ReferencePriceStore.Quote>> referencePrices(
            @PathVariable UUID variantId, @RequestParam(required=false) String gradingCompany, @RequestParam(required=false) String grade, @RequestParam(required=false) String label) {
        marketService.get(variantId);
        if (gradingCompany==null && grade==null && label==null) return ApiResponse.success(references.get(variantId));
        validateComparison(null,gradingCompany,grade,label);
        return ApiResponse.success(references.get(variantId,gradingCompany+":"+grade+":"+(label==null?"":label.trim())));
    }

    @GetMapping("/trades")
    public ApiResponse<List<TradeResponse>> recentTrades(
            @PathVariable UUID variantId,
            @RequestParam(defaultValue = "20") int limit,
            @RequestParam(required=false) String condition, @RequestParam(required=false) String gradingCompany,
            @RequestParam(required=false) String grade, @RequestParam(required=false) String label
    ) {
        boolean selected = condition!=null || gradingCompany!=null || grade!=null || label!=null;
        if (selected) validateComparison(condition,gradingCompany,grade,label);
        var trades=selected ? marketService.recentTrades(variantId,limit,condition,gradingCompany,grade,label)
                : marketService.recentTrades(variantId,limit);
        return ApiResponse.success(trades.stream()
                .map(TradeResponse::from).toList());
    }

    public record MarketResponse(
            UUID cardVariantId,
            Long recentPrice,
            Long average7d,
            Long median7d,
            Long average30d,
            Long median30d,
            Long average90d,
            Long median90d,
            Long activeLowestPrice,
            long volume30d,
            Instant calculatedAt,
            java.util.List<com.kant.cardhub.market.application.MarketSegments.Segment> segments
    ) {

    }

    public record TradeResponse(UUID id, UUID listingId, long price, Instant occurredAt, com.kant.cardhub.listing.domain.CardCondition condition, com.kant.cardhub.listing.domain.Grading grading) {
        static TradeResponse from(Trade trade) {
            return new TradeResponse(trade.getId(), trade.getListingId(), trade.getPrice(), trade.getOccurredAt(), trade.getCardCondition(), trade.getGrading());
        }
    }
}
