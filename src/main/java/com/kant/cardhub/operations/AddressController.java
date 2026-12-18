package com.kant.cardhub.operations;

import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import com.kant.cardhub.common.security.CurrentUserId;
import com.kant.cardhub.common.security.SensitiveDataCipher;
import com.kant.cardhub.order.api.OrderController.ShippingAddressRequest;
import com.kant.cardhub.order.application.ShippingAddressCodec;
import com.kant.cardhub.order.domain.ShippingAddressSnapshot;
import com.kant.cardhub.user.application.ActiveUserLock;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/users/me/addresses")
@RequiredArgsConstructor
public class AddressController {
    private final JdbcTemplate db;
    private final ActiveUserLock users;
    private final SensitiveDataCipher cipher;
    private final ShippingAddressCodec codec;

    public record Input(@NotBlank @Size(max=10) String label, @NotNull @Valid ShippingAddressRequest address,
                        boolean makeDefault) {}
    public record Saved(UUID id, String label, ShippingAddressSnapshot address, boolean isDefault) {}

    @GetMapping
    public ApiResponse<List<Saved>> list(@CurrentUserId UUID user) {
        return ApiResponse.success(db.query("""
            select * from saved_addresses where user_id=? order by is_default desc,created_at,id
            """,(rs,n) -> new Saved(rs.getObject("id",UUID.class),rs.getString("label"),
                codec.decode(cipher.decrypt(new SensitiveDataCipher.EncryptedValue(
                    rs.getString("address_ciphertext"),rs.getString("key_version")))),rs.getBoolean("is_default")),user));
    }

    @PostMapping
    @Transactional
    public ApiResponse<UUID> create(@CurrentUserId UUID user, @Valid @RequestBody Input input) {
        users.requireActive(user);
        UUID id = UUID.randomUUID();
        var value = cipher.encrypt(codec.encode(input.address().toDomain()));
        db.update("""
            insert into saved_addresses(id,user_id,label,address_ciphertext,key_version,is_default)
            values(?,?,?,?,?,not exists(select 1 from saved_addresses where user_id=?))
            """, id,user,input.label().trim(),value.ciphertext(),value.keyVersion(),user);
        if (input.makeDefault()) selectDefault(user,id);
        return ApiResponse.success(id);
    }

    @PatchMapping("/{id}")
    @Transactional
    public ApiResponse<Void> update(@CurrentUserId UUID user, @PathVariable UUID id, @Valid @RequestBody Input input) {
        users.requireActive(user);
        var value = cipher.encrypt(codec.encode(input.address().toDomain()));
        requireOwned(db.update("""
            update saved_addresses set label=?,address_ciphertext=?,key_version=? where id=? and user_id=?
            """,input.label().trim(),value.ciphertext(),value.keyVersion(),id,user));
        if (input.makeDefault()) selectDefault(user,id);
        return ApiResponse.empty();
    }

    @PutMapping("/{id}/default")
    @Transactional
    public ApiResponse<Void> makeDefault(@CurrentUserId UUID user, @PathVariable UUID id) {
        users.requireActive(user);
        selectDefault(user,id);
        return ApiResponse.empty();
    }

    private void selectDefault(UUID user, UUID id) {
        db.update("update saved_addresses set is_default=false where user_id=? and is_default",user);
        requireOwned(db.update("update saved_addresses set is_default=true where user_id=? and id=?",user,id));
    }

    @DeleteMapping("/{id}")
    @Transactional
    public ApiResponse<Void> delete(@CurrentUserId UUID user, @PathVariable UUID id) {
        users.requireActive(user);
        requireOwned(db.update("delete from saved_addresses where id=? and user_id=?",id,user));
        db.update("""
            update saved_addresses set is_default=true where id=(
                select id from saved_addresses where user_id=? order by created_at,id limit 1)
            and not exists (select 1 from saved_addresses where user_id=? and is_default)
            """,user,user);
        return ApiResponse.empty();
    }

    private void requireOwned(int count) {
        if (count != 1) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
}
