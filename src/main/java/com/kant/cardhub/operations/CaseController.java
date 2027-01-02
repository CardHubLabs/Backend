package com.kant.cardhub.operations;

import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import com.kant.cardhub.common.security.CurrentUserId;
import com.kant.cardhub.notification.application.*;
import com.kant.cardhub.notification.domain.NotificationType;
import com.kant.cardhub.shipment.application.ShippingCarrierService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import static com.kant.cardhub.storage.application.PhotoValidation.validImage;
import java.io.*;
import java.util.*;

/** Evidence never goes through the public listing CDN. Participants are derived from the ticket and order. */
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class CaseController {
    private final JdbcTemplate db;
    private final ShippingCarrierService carriers;
    private final com.kant.cardhub.storage.application.ObjectStoragePort storage;
    private final MarketAudit audit;
    private final NotificationService notifications;
    private static final int MAX_BYTES=5*1024*1024;

    @GetMapping("/admin/certificate-reviews")
    public ApiResponse<List<Map<String,Object>>> certificateReviews(@RequestParam(defaultValue="0") int page) {
        return ApiResponse.success(db.queryForList("""
            select r.listing_id,r.other_listing_id,r.created_at,l.grading_company,l.grading_cert_number,
                   l.status,other.status as other_status
            from certificate_reviews r join listings l on l.id=r.listing_id
            join listings other on other.id=r.other_listing_id
            where r.reviewed_at is null and l.grading_company=other.grading_company and l.grading_cert_number=other.grading_cert_number
            order by r.created_at desc,r.listing_id,r.other_listing_id limit 50 offset ?
            """,Math.max(0L,page)*50));
    }

    public record ReviewReason(@NotBlank @Size(max=500) String reason) {}

    @Transactional
    @PostMapping("/admin/certificate-reviews/{id}/{other}/complete")
    public ApiResponse<Void> completeReview(@CurrentUserId UUID actor, @PathVariable UUID id,
            @PathVariable UUID other, @Valid @RequestBody ReviewReason input) {
        MarketAudit.changed(db.update("""
            update certificate_reviews r set reviewed_by=?,reviewed_at=now(),reason=?
            from listings a, listings b where r.listing_id=? and r.other_listing_id=?
              and a.id=r.listing_id and b.id=r.other_listing_id and r.reviewed_at is null
              and a.grading_company=b.grading_company and a.grading_cert_number=b.grading_cert_number
              and ? not in (a.seller_id,b.seller_id)
            """,actor,input.reason(),id,other,actor));
        audit.record(actor,"CERTIFICATE_REVIEW",id,input.reason());
        return ApiResponse.empty();
    }

    @GetMapping("/admin/listings/{id}")
    public ApiResponse<Map<String,Object>> listing(@PathVariable UUID id) {
        var row=db.queryForList("""
            select l.id,l.seller_id,l.card_variant_id,l.status,l.moderation_status,l.price,l.shipping_fee,
                l.card_condition,l.grading_label,l.grading_company,l.grading_grade,l.grading_cert_number,c.name,c.card_number,v.language,
                v.print_type,v.version_type,l.description,link.order_id,link.order_no,
                s.id as settlement_id,s.status as settlement_status,
                r.opened_at is not null and r.resolved_at is null as risk_review_required
            from listings l join card_variants v on v.id=l.card_variant_id join cards c on c.id=v.card_id
            left join lateral (
                select o.id as order_id,o.order_no from order_items i join orders o on o.id=i.order_id
                where i.listing_id=l.id and o.status not in ('REFUNDED','CANCELLED')
                order by o.created_at desc,o.id limit 1
            ) link on true
            left join settlements s on s.order_id=link.order_id
            left join order_risk_reviews r on r.order_id=link.order_id
            where l.id=?
            """,id).stream().findFirst().orElseThrow(()->new BusinessException(ErrorCode.LISTING_NOT_FOUND));
        row.put("images",db.query("""
            select id,storage_key,sort_order,thumbnail_storage_key,side from listing_images
            where listing_id=? order by sort_order,id
            """,(r,n)->new com.kant.cardhub.listing.application.ListingView.Image(r.getObject(1,UUID.class),
                storage.publicUrl(r.getString(2)),r.getInt(3),
                storage.publicUrl(java.util.Objects.requireNonNullElse(r.getString(4),r.getString(2))),
                com.kant.cardhub.listing.domain.ListingImage.Side.valueOf(r.getString(5))),id));
        return ApiResponse.success(row);
    }

    record Ticket(UUID id, UUID owner, UUID seller, UUID order, boolean open, boolean admin) {}
    public record ThreadView(UUID id, String body, String category, String status, UUID orderId,String orderNo,
                             UUID requesterId, UUID listingId,java.time.Instant createdAt,java.time.Instant lastMessageAt,String lastAuthorRole,
                             List<Map<String,Object>> messages, List<Map<String,Object>> evidence,
                             List<Map<String,Object>> returns) {}
    public record ReturnRequest(@NotNull UUID ticketId, @NotBlank @Size(max=500) String reason) {}
    public record Intervention(@NotBlank @Size(max=500) String reason, @NotNull UUID evidenceId) {}
    public record Correction(@NotNull @Valid Tracking tracking,@NotBlank @Size(max=500) String reason,
                             @NotNull UUID evidenceId) {}
    public record Decision(boolean approve,@NotBlank @Size(max=500) String reason) {}
    public record Tracking(@NotBlank @Size(max=40) String carrierCode,
                           @NotBlank @Pattern(regexp="[A-Za-z0-9]{5,60}") String trackingNumber) {}

    private Ticket ticket(UUID actor,UUID id,boolean write) {
        var t = db.query("""
            select t.user_id,o.seller_id,t.order_id,t.status,
                   exists(select 1 from users where id=? and role='ADMIN' and status='ACTIVE'
                       and id is distinct from t.reported_user_id)
            from support_tickets t left join orders o on o.id=t.order_id where t.id=?
            """ + (write?" for update of t":""),(r,n)->new Ticket(id,r.getObject(1,UUID.class),r.getObject(2,UUID.class),
                r.getObject(3,UUID.class),"OPEN".equals(r.getString(4)),r.getBoolean(5)),actor,id)
            .stream().findFirst().orElseThrow(()->new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
        if (!actor.equals(t.owner()) && !actor.equals(t.seller()) && !t.admin())
            throw new BusinessException(ErrorCode.FORBIDDEN);
        if (write && !t.open()) throw new BusinessException(ErrorCode.CONFLICT);
        return t;
    }

    @GetMapping("/support/{id}")
    public ApiResponse<ThreadView> thread(@CurrentUserId UUID actor,@PathVariable UUID id) {
        var t=ticket(actor,id,false);
        var info=db.queryForMap("""
            select s.*,o.order_no from support_activity s
            left join orders o on o.id=s.order_id where s.id=?
            """,id);
        return ApiResponse.success(new ThreadView(id,(String)info.get("body"),(String)info.get("category"),
            (String)info.get("status"),t.order(),(String)info.get("order_no"),
            t.owner(),(UUID)info.get("listing_id"),((java.sql.Timestamp)info.get("created_at")).toInstant(),
            ((java.sql.Timestamp)info.get("last_message_at")).toInstant(),(String)info.get("last_author_role"),
            db.queryForList("""
                select id,actor_id,body,created_at,
                    case when actor_id=? then 'REQUESTER' when actor_id=? then 'SELLER' else 'ADMIN' end as actor_role
                from support_replies where ticket_id=? order by created_at,id
                """,t.owner(),t.seller(),id),
            db.queryForList("""
                select id,owner_id,content_type,created_at,
                    case when owner_id=? then 'REQUESTER' when owner_id=? then 'SELLER' else 'ADMIN' end as owner_role
                from support_evidence where ticket_id=? and purged_at is null and (owner_id=? or ?)
                order by created_at,id
                """,t.owner(),t.seller(),id,actor,t.admin()),
            db.queryForList("""
                select r.*, exists(select 1 from item_refunds x where x.ticket_id=r.ticket_id) as item_refund
                from order_returns r where r.ticket_id=?
                """,id)));
    }

    @PostMapping("/support/{id}/messages")
    @Transactional
    public ApiResponse<UUID> reply(@CurrentUserId UUID actor,@PathVariable UUID id,
                                    @Valid @RequestBody OperationsController.Reply input) {
        var t=ticket(actor,id,true);
        UUID message=UUID.randomUUID();
        db.update("insert into support_replies(id,ticket_id,actor_id,body,created_at) values(?,?,?,?,now())",
                message,id,actor,input.body().trim());
        if (t.admin()) audit.record(actor,"SUPPORT_REPLY",id,null);
        if(!t.admin()) db.update("""
            insert into notifications(id,user_id,type,title,message,reference_type,reference_id,dedupe_key)
            select gen_random_uuid(),u.id,'SUPPORT_REPLY','고객이 답변했습니다.','문의 내용을 확인해 주세요.','SUPPORT',?,?||u.id
            from users u where role='ADMIN' and status='ACTIVE'
            """,id,"support-reply:"+message+":");
        notifyParties(t,actor,NotificationType.SUPPORT_REPLY,"문의에 새 답변이 도착했습니다.");
        return ApiResponse.success(message);
    }

    @PostMapping(value="/support/{id}/evidence",consumes={"image/jpeg","image/png"})
    @Transactional
    public ApiResponse<UUID> upload(@CurrentUserId UUID actor,@PathVariable UUID id,HttpServletRequest request)
            throws IOException {
        ticket(actor,id,false);
        if (request.getContentLengthLong()>MAX_BYTES) throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        byte[] content=request.getInputStream().readNBytes(MAX_BYTES+1);
        String type=request.getContentType().split(";")[0];
        if (content.length>MAX_BYTES || !validImage(type,content))
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,"5MB 이하의 JPEG 또는 PNG 사진을 제출해 주세요.");
        content=com.kant.cardhub.storage.application.PublicPhoto.sanitize(type,content);
        if (content.length>MAX_BYTES) throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        var t=ticket(actor,id,true);
        if (db.queryForObject("select count(*) from support_evidence where ticket_id=? and owner_id=?",Integer.class,id,actor)>=10)
            throw new BusinessException(ErrorCode.CONFLICT,"사건당 사진은 1인 10장까지 제출할 수 있습니다.");
        UUID evidence=UUID.randomUUID();
        db.update("insert into support_evidence(id,ticket_id,owner_id,content_type,content) values(?,?,?,?,?)",
                evidence,id,actor,type,content);
        notifyParties(t,actor,NotificationType.DISPUTE_UPDATE,"증빙이 추가되었습니다.");
        return ApiResponse.success(evidence);
    }


    @GetMapping("/support/{id}/evidence/{file}")
    @Transactional
    public ResponseEntity<byte[]> download(@CurrentUserId UUID actor,@PathVariable UUID id,@PathVariable UUID file,
                                            @RequestHeader(value="X-Access-Reason",required=false) String reason) {
        var t=ticket(actor,id,false);
        if (t.admin()) {
            audit.record(actor,"EVIDENCE_READ",file,MarketAudit.accessReason(reason));
        }
        return db.query("""
                select content_type,content from support_evidence
                where id=? and ticket_id=? and purged_at is null and (owner_id=? or ?)
                """,(r,n)->ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .header("X-Content-Type-Options","nosniff")
                    .contentType(MediaType.parseMediaType(r.getString(1)))
                    .body(com.kant.cardhub.storage.application.PublicPhoto.sanitize(r.getString(1),r.getBytes(2))),
                    file,id,actor,t.admin())
                .stream().findFirst().orElseThrow(()->new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    }

    @PostMapping("/orders/{id}/return")
    @Transactional
    public ApiResponse<Void> request(@CurrentUserId UUID actor,@PathVariable UUID id,
                                      @Valid @RequestBody ReturnRequest input) {
        if(Boolean.TRUE.equals(db.queryForObject("select exists(select 1 from business_orders where order_id=?)",Boolean.class,id)))
            throw new BusinessException(ErrorCode.CONFLICT,"사업자 판매는 반품할 품목을 선택해 주세요.");
        var status=db.query("select status from orders where id=? and buyer_id=? and dispute_open for update",
            (r,n)->r.getString(1),id,actor).stream().findFirst().orElseThrow(()->new BusinessException(ErrorCode.FORBIDDEN));
        var t=ticket(actor,input.ticketId(),true);
        if (!id.equals(t.order()) || !Set.of("SHIPPED","DELIVERED","CONFIRMED").contains(status))
            throw new BusinessException(ErrorCode.CONFLICT);
        MarketAudit.changed(db.update("""
            insert into order_returns(ticket_id,order_id,status,reason) values(?,?,'REQUESTED',?) on conflict do nothing
            """,t.id(),id,input.reason()));
        notifyParties(t,actor,NotificationType.RETURN_UPDATE,"반품 요청이 접수되었습니다.");
        return ApiResponse.empty();
    }

    @PostMapping("/admin/support/{id}/return-decision")
    @Transactional
    public ApiResponse<Void> decide(@CurrentUserId UUID actor,@PathVariable UUID id,@Valid @RequestBody Decision input) {
        var t=ticket(actor,id,true);
        if (!t.admin() || actor.equals(t.owner()) || actor.equals(t.seller())) throw new BusinessException(ErrorCode.FORBIDDEN);
        String state=input.approve()?"APPROVED":"REJECTED";
        MarketAudit.changed(db.update("""
            update order_returns set status=?,decision_reason=?,approved_at=case when ? then now() end,
                updated_at=now() where ticket_id=? and status='REQUESTED'
            """,state,input.reason(),input.approve(),id));
        audit.record(actor,"RETURN_"+state,id,input.reason());
        notifyParties(t,actor,NotificationType.RETURN_UPDATE,"반품 심사 결과가 도착했습니다.");
        return ApiResponse.empty();
    }

    @PostMapping("/support/{id}/return-shipment")
    @Transactional
    public ApiResponse<Void> ship(@CurrentUserId UUID actor,@PathVariable UUID id,@Valid @RequestBody Tracking input) {
        var t=ticket(actor,id,true);
        if (!actor.equals(t.owner())) throw new BusinessException(ErrorCode.FORBIDDEN);
        MarketAudit.changed(db.update("""
            update order_returns set status='SHIPPED',carrier_code=?,tracking_number=?,updated_at=now()
            where ticket_id=? and status='APPROVED'
            """,carriers.requireActiveCode(input.carrierCode()),input.trackingNumber(),id));
        notifyParties(t,actor,NotificationType.RETURN_UPDATE,"반송 운송장이 등록되었습니다.");
        return ApiResponse.empty();
    }

    @PostMapping("/support/{id}/return-received")
    @Transactional
    public ApiResponse<Void> receive(@CurrentUserId UUID actor,@PathVariable UUID id) {
        var t=ticket(actor,id,true);
        if (actor.equals(t.owner()) || !(actor.equals(t.seller()) || t.admin())) throw new BusinessException(ErrorCode.FORBIDDEN);
        MarketAudit.changed(db.update("update order_returns set status='RECEIVED',updated_at=now() where ticket_id=? and status='SHIPPED'",id));
        audit.record(actor,"RETURN_RECEIVED",id,null);
        notifyParties(t,actor,NotificationType.RETURN_UPDATE,"반품 수령을 확인했습니다.");
        return ApiResponse.empty();
    }

    @PostMapping("/admin/support/{id}/return-cancel")
    @Transactional
    public ApiResponse<Void> cancelReturn(@CurrentUserId UUID actor,@PathVariable UUID id,
                                           @Valid @RequestBody Intervention input) {
        var t=review(actor,id,input,"RETURN_CANCELED");
        MarketAudit.changed(db.update("""
            update order_returns set status='CANCELED',decision_reason=?,updated_at=now()
            where ticket_id=? and status in ('APPROVED','SHIPPED','DISPUTED')
            """,input.reason(),id));
        notifyParties(t,actor,NotificationType.RETURN_UPDATE,"운영자가 반품을 취소했습니다.");
        return ApiResponse.empty();
    }

    @PostMapping("/admin/support/{id}/return-dispute")
    @Transactional
    public ApiResponse<Void> disputeReturn(@CurrentUserId UUID actor,@PathVariable UUID id,
                                            @Valid @RequestBody Intervention input) {
        var t=review(actor,id,input,"RETURN_DISPUTED");
        MarketAudit.changed(db.update("""
            update order_returns set status='DISPUTED',decision_reason=?,updated_at=now()
            where ticket_id=? and status in ('APPROVED','SHIPPED','RECEIVED')
            """,input.reason(),id));
        notifyParties(t,actor,NotificationType.RETURN_UPDATE,"반품 증빙을 검토 중입니다. 환불과 정산이 보류됩니다.");
        return ApiResponse.empty();
    }

    @PatchMapping("/admin/support/{id}/return-shipment")
    @Transactional
    public ApiResponse<Void> correctTracking(@CurrentUserId UUID actor,@PathVariable UUID id,
                                              @Valid @RequestBody Correction input) {
        var t=review(actor,id,new Intervention(input.reason(),input.evidenceId()),"RETURN_TRACKING_CORRECTED");
        MarketAudit.changed(db.update("""
            update order_returns set status='SHIPPED',carrier_code=?,tracking_number=?,decision_reason=?,updated_at=now()
            where ticket_id=? and status in ('APPROVED','SHIPPED','DISPUTED')
            """,carriers.requireActiveCode(input.tracking().carrierCode()),input.tracking().trackingNumber(),input.reason(),id));
        notifyParties(t,actor,NotificationType.RETURN_UPDATE,"운영자가 반송 운송장을 정정했습니다.");
        return ApiResponse.empty();
    }

    private Ticket review(UUID actor, UUID id, Intervention input, String action) {
        var snapshot=ticket(actor,id,false);
        if (!snapshot.admin() || actor.equals(snapshot.owner()) || actor.equals(snapshot.seller()))
            throw new BusinessException(ErrorCode.FORBIDDEN);
        // Use the same lock order as refund and dispute resolution.
        if (db.queryForList("""
            select id from orders where id=? and dispute_open and status in ('SHIPPED','DELIVERED','CONFIRMED')
            for update
            """,UUID.class,snapshot.order()).isEmpty()) throw new BusinessException(ErrorCode.CONFLICT);
        var t=ticket(actor,id,true);
        MarketAudit.changed(db.update("""
            insert into return_actions(id,ticket_id,actor_id,action,reason,evidence_id)
            select ?,ticket_id,?,?,?,id from support_evidence where id=? and ticket_id=? and purged_at is null
            """,UUID.randomUUID(),actor,action,input.reason(),input.evidenceId(),id));
        audit.record(actor,action,id,input.reason());
        return t;
    }

    private void notifyParties(Ticket t,UUID actor,NotificationType type,String title) {
        for (UUID recipient:new UUID[]{t.owner(),t.seller()}) {
            if (recipient==null || recipient.equals(actor)) continue;
            notifications.send(new NotificationCommand(recipient,type,title,"고객센터에서 확인해 주세요.",
                "SUPPORT",t.id(),"증빙이 추가되었습니다.".equals(title)
                  ?"evidence:"+t.id()+":"+actor+":"+recipient+":"+java.time.Instant.now().getEpochSecond()/300
                  :"case:"+UUID.randomUUID()));
        }
    }
}
