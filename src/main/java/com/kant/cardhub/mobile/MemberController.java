package com.kant.cardhub.mobile;

import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.error.*;
import com.kant.cardhub.common.security.CurrentUserId;
import com.kant.cardhub.user.application.TradeAccess;
import java.time.Instant;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/users/me")
@RequiredArgsConstructor
public class MemberController {
    private final JdbcTemplate db;
    private final TradeAccess access;
    private final WithdrawalService withdrawal;

    public record Block(UUID id, String nickname, Instant blockedAt) {}

    @GetMapping("/blocks")
    public ApiResponse<List<Block>> blocks(@CurrentUserId UUID user,@RequestParam(defaultValue="0") int page) {
        if(page<0) throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        return ApiResponse.success(db.query("""
            select u.id,u.nickname,b.created_at from member_blocks b join users u on u.id=b.blocked_id
            where owner_id=? order by b.created_at desc,u.id limit 50 offset ?
            """,(r,n)->new Block(r.getObject(1,UUID.class),r.getString(2),r.getTimestamp(3).toInstant()),user,50L*page));
    }

    @PutMapping("/blocks/{id}")
    @Transactional
    public ApiResponse<Void> block(@CurrentUserId UUID user,@PathVariable UUID id) {
        if (user.equals(id)) throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        if (db.queryForList("select id from users where id in (?,?) and status<>'WITHDRAWN' order by id for update",
                user,id).size()!=2) throw new BusinessException(ErrorCode.USER_NOT_FOUND);
        access.lockPair(user,id);
        db.update("insert into member_blocks(owner_id,blocked_id) values (?,?) on conflict do nothing",user,id);
        db.update("delete from shop_follows where (user_id=? and seller_id=?) or (user_id=? and seller_id=?)",user,id,id,user);
        db.update("""
            with expired as (
                update offers f set status='EXPIRED',updated_at=now(),version=version+1
                 where ((seller_id=? and buyer_id=?) or (seller_id=? and buyer_id=?))
                   and status in ('PENDING','COUNTERED','ACCEPTED')
                   and not exists(select from order_items i join orders o on o.id=i.order_id
                                  where i.source_offer_id=f.id or (i.reserved_offer_id=f.id and o.status='PAYMENT_PENDING'))
                returning id
            ) insert into offer_actions(id,offer_id,action_type,created_at)
                select gen_random_uuid(),id,'EXPIRED',now() from expired
            """,user,id,id,user);
        return ApiResponse.empty();
    }

    @DeleteMapping("/blocks/{id}")
    @Transactional
    public ApiResponse<Void> unblock(@CurrentUserId UUID user,@PathVariable UUID id) {
        access.lockPair(user,id);
        db.update("delete from member_blocks where owner_id=? and blocked_id=?",user,id);
        return ApiResponse.empty();
    }

    @GetMapping("/withdrawal-request")
    public ApiResponse<WithdrawalService.Status> status(@CurrentUserId UUID user) {
        return ApiResponse.success(withdrawal.status(user));
    }

    @PostMapping("/withdrawal-request")
    public ApiResponse<WithdrawalService.Status> request(@CurrentUserId UUID user) {
        return ApiResponse.success(withdrawal.request(user));
    }

    @DeleteMapping("/withdrawal-request")
    public ApiResponse<Void> cancel(@CurrentUserId UUID user) {
        withdrawal.cancel(user);
        return ApiResponse.empty();
    }
}
