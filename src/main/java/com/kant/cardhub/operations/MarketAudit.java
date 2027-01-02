package com.kant.cardhub.operations;

import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class MarketAudit {
    private final JdbcTemplate db;

    public void record(UUID actor, String action, UUID target, String reason) {
        db.update("""
            insert into admin_audit_logs(id,actor_id,action,target_id,reason,created_at)
            values(?,?,?,?,?,current_timestamp)
            """, UUID.randomUUID(), actor, action, target, reason);
    }

    public List<Map<String,Object>> history(UUID target, int page) {
        return db.queryForList("""
            select * from admin_audit_logs where (?::uuid is null or target_id=?)
            order by created_at desc,id limit 50 offset ?
            """, target, target, offset(page));
    }

    public boolean disputed(UUID orderId) {
        return Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from support_tickets where order_id=? and dispute and status='OPEN')
            """, Boolean.class, orderId));
    }

    public void requireClear(UUID orderId) {
        if (disputed(orderId)) throw new BusinessException(ErrorCode.CONFLICT, "진행 중인 거래 분쟁을 먼저 해결해 주세요.");
    }

    /** Browser headers are ASCII. Accept UTF-8 percent encoding without interpreting '+' as whitespace. */
    public static String accessReason(String header) {
        if (header!=null && header.length()<=2250) {
            try {
                String decoded = org.springframework.web.util.UriUtils.decode(header,java.nio.charset.StandardCharsets.UTF_8);
                if (!decoded.isBlank() && decoded.length()<=250 && decoded.indexOf('\uFFFD')<0
                        && decoded.codePoints().noneMatch(Character::isISOControl)) return decoded;
            } catch (IllegalArgumentException malformed) {
                // Fail without recording malformed bytes.
            }
        }
        throw new BusinessException(ErrorCode.VALIDATION_ERROR,"열람 사유를 입력해 주세요.");
    }

    public static long offset(int page) {
        if (page < 0) throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        return page * 50L;
    }

    public static void changed(int count) {
        if (count != 1) throw new BusinessException(ErrorCode.CONFLICT, "상태가 바뀌었습니다. 새로고침해 주세요.");
    }
}
