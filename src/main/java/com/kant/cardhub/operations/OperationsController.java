package com.kant.cardhub.operations;

import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.security.CurrentUserId;
import com.kant.cardhub.payment.application.RefundProcessingService;
import com.kant.cardhub.payment.application.RefundRequestService;
import com.kant.cardhub.payment.domain.RefundStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class OperationsController {
    private final SellerService sellers;
    private final SettlementService settlements;
    private final SupportService support;
    private final MarketAudit audit;
    private final RefundRequestService refunds;
    private final RefundProcessingService processor;
    private final com.kant.cardhub.payment.application.PaymentReviewService paymentResults;

    public record FailureReview(@NotBlank @Size(max=300) String reason,
                                @NotBlank @Size(max=120) String providerReference,
                                @jakarta.validation.constraints.Positive int attempt) {}

    @PostMapping("/admin/payments/{id}/confirm-failure")
    public ApiResponse<Void> confirmFailure(@CurrentUserId UUID actor,@PathVariable UUID id,
                                            @RequestBody @Valid FailureReview input) {
        paymentResults.paymentFailure(actor,id,input.attempt(),input.providerReference(),input.reason());
        return ApiResponse.empty();
    }

    public record RefundFailureReview(@NotBlank @Size(max=300) String reason,
            @NotBlank @Size(max=120) String providerReference, @jakarta.validation.constraints.Positive int attempt, @jakarta.validation.constraints.Positive int processingCount) {}

    @PostMapping("/admin/refunds/{id}/confirm-failure")
    public ApiResponse<Void> refundFailure(@CurrentUserId UUID actor,@PathVariable UUID id,
                                           @RequestBody @Valid RefundFailureReview input) {
        paymentResults.refundFailure(actor,id,input.attempt(),input.processingCount(),input.providerReference(),input.reason());
        return ApiResponse.empty();
    }

    public record Reason(@NotBlank @Size(max=500) String reason) {}
    public record Reply(@NotBlank @Size(max=2000) String body) {}

    @GetMapping("/users/me/seller")
    public ApiResponse<SellerService.Profile> profile(@CurrentUserId UUID user) {
        return ApiResponse.success(sellers.profile(user));
    }

    @PostMapping("/users/me/seller/verification")
    public ApiResponse<SellerService.Profile> apply(@CurrentUserId UUID user,
                                                   @RequestBody @Valid SellerService.Application request) {
        return ApiResponse.success(sellers.apply(user,request));
    }

    @PutMapping("/users/me/payout-account")
    public ApiResponse<SellerService.Profile> account(@CurrentUserId UUID user,
                                                     @RequestBody @Valid SellerService.Account request) {
        return ApiResponse.success(sellers.account(user,request));
    }

    @GetMapping("/users/me/settlements")
    public ApiResponse<List<Map<String,Object>>> mine(@CurrentUserId UUID user,
                                                       @RequestParam(defaultValue="0") int page) {
        return ApiResponse.success(settlements.list(user,page));
    }

    @PostMapping("/orders/{id}/seller-cancel")
    public ApiResponse<RefundStatus> cancelSale(@CurrentUserId UUID user, @PathVariable UUID id,
                                                @RequestBody @Valid Reason input) {
        return ApiResponse.success(processor.approve(refunds.cancelSale(user,id,input.reason()).getId()));
    }

    @PostMapping("/support")
    public ApiResponse<UUID> createTicket(@CurrentUserId UUID user, @RequestBody @Valid SupportService.Request input) {
        return ApiResponse.success(support.create(user,input));
    }

    @GetMapping("/users/me/support")
    public ApiResponse<List<Map<String,Object>>> myTickets(@CurrentUserId UUID user,
                                                            @RequestParam(defaultValue="0") int page) {
        return ApiResponse.success(support.list(user,page));
    }

    @GetMapping("/admin/support")
    public ApiResponse<List<Map<String,Object>>> tickets(@RequestParam(defaultValue="0") int page) {
        return ApiResponse.success(support.list(null,page));
    }

    @PostMapping("/admin/support/{id}/resolve")
    public ApiResponse<Void> resolve(@CurrentUserId UUID actor, @PathVariable UUID id,
                                     @RequestBody @Valid Reply input) {
        support.resolve(actor,id,input.body());
        return ApiResponse.empty();
    }

    @PostMapping("/admin/orders/{id}/refund")
    public ApiResponse<RefundStatus> refund(@CurrentUserId UUID actor, @PathVariable UUID id,
                                            @RequestBody @Valid Reason input) {
        return ApiResponse.success(processor.approve(refunds.adminRefund(actor,id,input.reason()).getId()));
    }

    @PostMapping("/admin/refunds/{id}/reject")
    public ApiResponse<Void> reject(@CurrentUserId UUID actor, @PathVariable UUID id,
                                    @RequestBody @Valid Reason input) {
        refunds.reject(actor,id,input.reason());
        return ApiResponse.empty();
    }

    @GetMapping("/admin/sellers")
    public ApiResponse<List<Map<String,Object>>> pendingSellers(@RequestParam(defaultValue="0") int page) {
        return ApiResponse.success(sellers.pending(page));
    }

    @PostMapping("/admin/sellers/{id}/inspect")
    public ApiResponse<SellerService.Evidence> inspect(@CurrentUserId UUID actor, @PathVariable UUID id,
                                                       @RequestBody @Valid Reason input) {
        return ApiResponse.success(sellers.inspect(actor,id,input.reason()));
    }

    @PostMapping("/admin/sellers/{id}/verify")
    public ApiResponse<SellerService.Profile> verify(@CurrentUserId UUID actor, @PathVariable UUID id,
                                                     @RequestBody @Valid SellerService.Review review) {
        return ApiResponse.success(sellers.verify(actor,id,review));
    }

    @PostMapping("/admin/sellers/{id}/reject")
    public ApiResponse<SellerService.Profile> rejectSeller(@CurrentUserId UUID actor, @PathVariable UUID id,
                                                          @Valid @RequestBody SellerService.Reject input) {
        return ApiResponse.success(sellers.reject(actor,id,input));
    }

    @GetMapping("/admin/sellers/{id}/history")
    public ApiResponse<List<Map<String,Object>>> decisions(@PathVariable UUID id, @RequestParam(defaultValue="0") int page) {
        return ApiResponse.success(sellers.history(id,page));
    }

    @GetMapping("/admin/settlements")
    public ApiResponse<List<Map<String,Object>>> ledger(@RequestParam(defaultValue="0") int page,
            @RequestParam(required=false) List<String> status,@RequestParam(defaultValue="newest") String sort) {
        if(!List.of("oldest","newest").contains(sort)) throw new IllegalArgumentException("정렬을 확인해 주세요.");
        return ApiResponse.success(settlements.list(null,page,status==null?List.of():status,sort.equals("oldest")));
    }

    @GetMapping("/admin/settlements/{id}/history")
    public ApiResponse<List<Map<String,Object>>> history(@PathVariable UUID id) {
        return ApiResponse.success(settlements.history(id));
    }

    @PostMapping("/admin/settlements/{id}/claim")
    public ApiResponse<Void> claim(@CurrentUserId UUID actor, @PathVariable UUID id) {
        settlements.change(actor,id,SettlementService.Action.CLAIM,null,null);
        return ApiResponse.empty();
    }

    @PostMapping("/admin/settlements/{id}/cancel-claim")
    public ApiResponse<Void> cancelClaim(@CurrentUserId UUID actor, @PathVariable UUID id, @RequestBody @Valid Reason input) {
        settlements.change(actor,id,SettlementService.Action.CANCEL_CLAIM,null,input.reason());
        return ApiResponse.empty();
    }

    @PostMapping("/admin/settlements/{id}/record-transfer")
    public ApiResponse<Void> recordTransfer(@CurrentUserId UUID actor, @PathVariable UUID id,
                                           @RequestBody @Valid SettlementService.Receipt receipt) {
        settlements.change(actor,id,SettlementService.Action.RECORD_TRANSFER,receipt,null);
        return ApiResponse.empty();
    }

    @PostMapping("/admin/settlements/{id}/pay")
    public ApiResponse<Void> pay(@CurrentUserId UUID actor, @PathVariable UUID id,
                                 @RequestBody @Valid SettlementService.Receipt receipt) {
        settlements.change(actor,id,SettlementService.Action.PAY,receipt,null);
        return ApiResponse.empty();
    }

    @PostMapping("/admin/settlements/{id}/recover")
    public ApiResponse<Void> recover(@CurrentUserId UUID actor, @PathVariable UUID id,
                                     @RequestBody @Valid SettlementService.Receipt receipt) {
        settlements.change(actor,id,SettlementService.Action.RECOVER,receipt,null);
        return ApiResponse.empty();
    }

    @PostMapping("/admin/settlements/{id}/hold")
    public ApiResponse<Void> hold(@CurrentUserId UUID actor, @PathVariable UUID id,
                                  @RequestBody @Valid Reason input) {
        settlements.change(actor,id,SettlementService.Action.HOLD,null,input.reason());
        return ApiResponse.empty();
    }

    @PostMapping("/admin/settlements/{id}/release")
    public ApiResponse<Void> release(@CurrentUserId UUID actor, @PathVariable UUID id,
                                     @RequestBody @Valid Reason input) {
        settlements.change(actor,id,SettlementService.Action.RELEASE,null,input.reason());
        return ApiResponse.empty();
    }

    @GetMapping("/admin/audit-logs")
    public ApiResponse<List<Map<String,Object>>> audit(@RequestParam(required=false) UUID targetId,
                                                        @RequestParam(defaultValue="0") int page) {
        return ApiResponse.success(audit.history(targetId,page));
    }
}
