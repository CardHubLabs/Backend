package com.kant.cardhub.operations;

import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.security.CurrentUserId;
import jakarta.validation.Valid;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class CertificateController {
    private final CertificateService certificates;
    private final JdbcTemplate db;
    private final MarketAudit audit;

    @GetMapping("/certs/{company}/{certNumber}")
    public ApiResponse<CertificateService.Verification> get(@PathVariable String company,@PathVariable String certNumber) {
        return ApiResponse.success(certificates.lookup(null,company,certNumber));
    }

    @GetMapping("/admin/certificate-warnings")
    public ApiResponse<List<Map<String,Object>>> warnings(@RequestParam(defaultValue="0") int page) {
        return ApiResponse.success(db.queryForList("""
            select listing_id,cert,result,subject,grading_grade,grade,item_status,checked_at
            from psa_warnings order by checked_at,listing_id limit 50 offset ?
            """,MarketAudit.offset(page)));
    }

    @PostMapping("/admin/listings/{id}/certificate-review")
    @Transactional
    public ApiResponse<Void> review(@CurrentUserId UUID actor,@PathVariable UUID id,
                                     @Valid @RequestBody OperationsController.Reason reason) {
        MarketAudit.changed(db.update("""
            insert into psa_review_log(listing_id,fingerprint,actor_id)
            select listing_id,fingerprint,? from psa_warnings where listing_id=? and seller_id<>?
            """,actor,id,actor));
        audit.record(actor,"CERT_REVIEW",id,reason.reason());
        return ApiResponse.empty();
    }
}
