package com.kant.cardhub.operations;

import com.kant.cardhub.common.api.ApiResponse;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/admin/search")
public class OperationsSearch {
    private final JdbcTemplate db;
    public enum Kind { USER, ORDER, LISTING, PAYMENT, REFUND, SETTLEMENT, SUPPORT }
    public record Item(UUID id, String status, String display, UUID orderId, Instant createdAt,String role,Boolean autoConfirmHeld) {}

    // Do not include contacts, payment keys, shipping addresses, or evidence in search results.
    @GetMapping
    public ApiResponse<List<Item>> find(@RequestParam Kind kind, @RequestParam(defaultValue="") @Size(max=100) String q,
            @RequestParam(defaultValue="") @Size(max=32) String status, @RequestParam(defaultValue="0") int page) {
        String source=switch(kind) {
            case USER -> "select id,status,nickname,null::uuid,created_at from users";
            case ORDER -> "select id,status,order_no,id,created_at from orders";
            case LISTING -> """
                select l.id,case when l.moderation_status='BLOCKED' then 'BLOCKED' else l.status end,concat(coalesce(v.source_name,c.name),' ',c.name_ko,' ',c.card_number,' ',v.language),
                    (select o.id from order_items i join orders o on o.id=i.order_id
                     where i.listing_id=l.id and o.status not in ('REFUNDED','CANCELLED') order by o.created_at desc limit 1),l.created_at
                from listings l join card_variants v on v.id=l.card_variant_id join cards c on c.id=v.card_id
                """;
            case PAYMENT,REFUND,SETTLEMENT -> {
                String table=switch(kind) {
                    case PAYMENT -> "payments";
                    case REFUND -> "refunds";
                    default -> "settlements";
                };
                yield "select t.id,t.status,o.order_no,o.id,t.created_at from "+table+" t join orders o on o.id=t.order_id";
            }
            case SUPPORT -> """
                select t.id,t.status,concat(t.category,' ',o.order_no),t.order_id,t.created_at
                from support_tickets t left join orders o on o.id=t.order_id
                """;
        };
        String query="select result.*,u.role,s.auto_confirm_held from ("+source+"""
                ) result(id,status,display,order_id,created_at)
                left join users u on ? and u.id=result.id left join shipments s on s.order_id=result.order_id
                where (?='' or result.status=upper(?)) and cardhub_matches(?,concat(result.id,' ',result.display,' ',result.order_id))
                order by result.created_at desc,result.id limit 50 offset ?
                """;
        return ApiResponse.success(db.query(query,(r,i)->new Item(r.getObject(1,UUID.class),r.getString(2),
                r.getString(3),r.getObject(4,UUID.class),r.getTimestamp(5).toInstant(),r.getString(6),r.getObject(7,Boolean.class)),kind.name().equals("USER"),status,status,q,MarketAudit.offset(page)));
    }
}
