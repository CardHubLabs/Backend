package com.kant.cardhub.advertising;

import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import com.kant.cardhub.storage.application.PhotoValidation;
import com.kant.cardhub.storage.application.PublicPhoto;
import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class AdMedia {
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private final JdbcTemplate db;

    public UUID upload(String type, InputStream stream) throws IOException {
        byte[] bytes = stream.readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES || !PhotoValidation.validImage(type, bytes)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        }
        byte[] clean = PublicPhoto.sanitize(type, bytes);
        if (clean.length > MAX_BYTES) throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        UUID id = UUID.randomUUID();
        db.update("insert into ad_creatives(id,media_type,pixels) values(?,?,?)", id, type, clean);
        return id;
    }

    public ResponseEntity<byte[]> image(UUID id, boolean preview, String... platforms) {
        return db.query("""
            select media_type,pixels from ad_creatives m where id=? and
                (? or exists(select 1 from ad_inventory c where c.status='ACTIVE'
                   and c.platforms && ?::text[] and m.id in (c.desktop_id,c.mobile_id)))
            """, (rs,n) -> ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .contentType(MediaType.parseMediaType(rs.getString(1))).body(rs.getBytes(2)),
                id, preview, platforms).stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    }
}
