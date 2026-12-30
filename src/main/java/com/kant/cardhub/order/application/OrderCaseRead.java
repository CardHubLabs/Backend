package com.kant.cardhub.order.application;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class OrderCaseRead {
    private final JdbcTemplate db;

    public record State(String refundStatus, UUID openTicketId, String returnStatus,
                        String sellerNickname, String firstItemName, int itemCount,boolean reviewed,java.time.Instant approvedAt,String paymentMethod) {}
    public static final State EMPTY=new State(null,null,null,null,null,0,false,null,null);

    public State one(UUID id) {
        return get(List.of(id)).getOrDefault(id,EMPTY);
    }

    /** Called only after participant or administrator authorization. */
    public Map<UUID,State> get(List<UUID> ids) {
        if (ids.isEmpty()) return Map.of();
        return db.query("""
            select o.id,r.status,t.id,t.return_status,u.nickname,i.listing_title,i.item_count,
                exists(select 1 from reviews v where v.order_id=o.id),p.approved_at,p.payment_method
            from orders o left join payments p on p.order_id=o.id join users u on u.id=o.seller_id
            left join lateral (
                select oi.listing_title, count(*) over() as item_count
                from order_items oi where oi.order_id=o.id
                order by oi.created_at,oi.id limit 1
            ) i on true
            left join refunds r on r.order_id=o.id
            left join lateral (
                select s.id,ret.status as return_status from support_tickets s
                left join order_returns ret on ret.ticket_id=s.id
                where s.order_id=o.id and s.status='OPEN' and s.dispute
                order by s.created_at desc,s.id limit 1
            ) t on true
            where o.id=any(cast(? as uuid[]))
            """,rs->{
                var result=new LinkedHashMap<UUID,State>();
                while (rs.next()) result.put(rs.getObject(1,UUID.class),
                    new State(rs.getString(2),rs.getObject(3,UUID.class),rs.getString(4),
                              rs.getString(5),rs.getString(6),rs.getInt(7),rs.getBoolean(8),rs.getTimestamp(9)==null?null:rs.getTimestamp(9).toInstant(),rs.getString(10)));
                return result;
            },(Object)ids.toArray(UUID[]::new));
    }
}
