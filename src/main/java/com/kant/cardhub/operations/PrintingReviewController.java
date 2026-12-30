package com.kant.cardhub.operations;

import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.error.*;
import com.kant.cardhub.common.security.CurrentUserId;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/admin/printing-reviews")
public class PrintingReviewController {
    private final JdbcTemplate db;
    private final MarketAudit audit;
    public record Decision(@NotNull UUID expectedCardId,@NotBlank String fingerprint,
            @NotBlank @Size(max=500) String evidence,boolean retire,boolean priceVerified,
            @Size(max=200) String verifiedName,UUID targetCardId) {}
    private static final String DETAIL="""
        select p.*,v.card_id,v.source_image_id,v.source_name,v.image_url,c.card_number,c.name,
          md5(jsonb_build_array(v.card_id,v.source_image_id,v.source_name,v.image_url,v.updated_at,p.state)::text) fingerprint
        from printing_reviews p join card_variants v on p.variant_id=v.id join cards c on c.id=v.card_id
        where p.variant_id=?
        """;

    @GetMapping("/{id}")
    public ApiResponse<Map<String,Object>> get(@PathVariable UUID id) {
        return ApiResponse.success(db.queryForList(DETAIL,id).stream().findFirst().orElseThrow(PrintingReviewController::conflict));
    }

    @PostMapping("/{id}")
    @Transactional
    public ApiResponse<Void> decide(@CurrentUserId UUID actor,@PathVariable UUID id,@RequestBody @Valid Decision input) {
        var item=db.queryForList(DETAIL+" for update of p,v",id).stream().findFirst().orElseThrow(PrintingReviewController::conflict);
        if(!"OPEN".equals(item.get("state")) || !input.expectedCardId().equals(item.get("card_id"))
                || !input.fingerprint().equals(item.get("fingerprint"))) throw conflict();
        String issue=item.get("problem").toString();
        if(!input.retire()) {
            if("UNLIMITED_ART".equals(issue)) {
                if(item.get("image_url")==null || input.targetCardId()!=null) throw conflict();
            } else if(!input.priceVerified() || input.verifiedName()==null || input.verifiedName().isBlank()) throw conflict();
            if("WRONG_CARD".equals(issue)) {
                MarketAudit.changed(db.update("""
                    update card_variants v set card_id=c.id from cards c join cards old on old.card_set_id=c.card_set_id
                    where v.id=? and old.id=v.card_id and c.id=? and c.card_number='OP09-051' and c.name like 'Buggy%'
                    and not exists(select from listings l where l.card_variant_id=v.id and l.status='RESERVED')
                    and not exists(select from card_variants dep where v.id in (dep.english_variant_id,dep.official_variant_id))
                    """,id,input.targetCardId()));
            } else if(input.targetCardId()!=null) throw conflict();
        }
        MarketAudit.changed(db.update("""
            update printing_reviews set state=?,reviewed_at=now(),reviewed_by=? where variant_id=? and state='OPEN'
            """,input.retire()?"RETIRED":"RELEASED",actor,id));
        if(!"UNLIMITED_ART".equals(issue)) db.update("""
            update card_variants set source_name=coalesce(?,source_name),is_listable=?,updated_at=now() where id=?
            """,input.retire()?null:input.verifiedName(),!input.retire(),id);
        audit.record(actor,input.retire()?"PRINTING_RETIRED":"PRINTING_VERIFIED",id,input.evidence());
        return ApiResponse.empty();
    }
    private static BusinessException conflict() {return new BusinessException(ErrorCode.CONFLICT);}
}
