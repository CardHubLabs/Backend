package com.kant.cardhub.catalog.api;

import com.kant.cardhub.common.security.CurrentUserId;
import com.kant.cardhub.catalog.domain.CardLanguage;
import com.kant.cardhub.catalog.infrastructure.CardVariantRepository;
import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import com.kant.cardhub.operations.MarketAudit;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/admin/catalog/variants")
@RequiredArgsConstructor
public class EditionReviewController {
    private final CardVariantRepository variants;
    private final MarketAudit audit;
    private final Clock clock;

    @GetMapping("/{englishId}/edition-candidates")
    public ApiResponse<List<CardVariantRepository.EditionCandidate>> candidates(@PathVariable UUID englishId,
            @RequestParam CardLanguage language,@RequestParam(defaultValue="") @Size(max=100) String q) {
        if (language==CardLanguage.EN) throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        return ApiResponse.success(variants.candidates(englishId,language.name(),q.trim()));
    }

    public record Review(UUID officialVariantId,@NotBlank @Size(max=400) String reason) {}

    /** Null removes verification. No relabeling of completed orders, sales, or active listings. */
    @PutMapping("/{tradingId}/official-edition")
    @Transactional
    public ApiResponse<Void> verify(@CurrentUserId UUID actor,@PathVariable UUID tradingId,
                                    @RequestBody @Valid Review input) {
        var trading=variants.lockPrinting(tradingId).orElseThrow(()->new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
        if (!trading.isSellerDeclared()) throw new BusinessException(ErrorCode.CONFLICT);
        var officialId=input.officialVariantId();
        var previous=trading.getOfficialVariantId();
        if (officialId!=null) {
            var official=variants.lockPrinting(officialId).orElseThrow(()->new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
            if (official.isSellerDeclared() || official.getEnglishVariantId()!=null
                    || official.getLanguage()!=trading.getLanguage() || official.getVersionType()!=trading.getVersionType()
                    || official.getPrintType()!=trading.getPrintType()
                    || !variants.gameIdOf(tradingId).equals(variants.gameIdOf(officialId)))
                throw new BusinessException(ErrorCode.VALIDATION_ERROR,"같은 게임, 언어, 판형인지 확인해 주세요.");
            if (variants.hasListings(officialId) || variants.findByOfficialVariantId(officialId)
                    .filter(v->!v.getId().equals(tradingId)).isPresent())
                throw new BusinessException(ErrorCode.CONFLICT,"이미 다른 거래에 사용 중인 공식 판본입니다.");
        }
        trading.verifyOfficial(officialId,clock.instant());
        variants.flush();
        audit.record(actor,"EDITION_VERIFY",tradingId,previous+" -> "+officialId+" / "+input.reason());
        return ApiResponse.empty();
    }
}
