package com.kant.cardhub.user.application;

import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import com.kant.cardhub.operations.CheckoutPolicy;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class TradeEligibility {
    private final JdbcTemplate db;
    private final CheckoutPolicy policy;
    private final Optional<IdentityProvider> provider;
    @Value("${cardhub.terms-version:2027-02}") private String terms;
    @Value("${cardhub.privacy-version:2027-02}") private String privacy;

    public record Status(boolean eligible, List<String> reasons, boolean termsAccepted,
                         boolean privacyAccepted, String termsVersion, String privacyVersion,
                         boolean verified, boolean verificationRequired, boolean checkoutEnabled) {}

    public Status status(UUID user,boolean selling) {
        return db.query("""
            select u.status,exists(select from withdrawal_requests where user_id=u.id),
              exists(select from terms_acceptances where user_id=u.id and terms_version=?),
              exists(select from privacy_acceptances where user_id=u.id and privacy_version=?),
              exists(select from identity_verifications where user_id=u.id and provider=?
                    and status='VERIFIED' and valid_until>now()),
              exists(select from seller_profiles where user_id=u.id and seller_type='SOLE_TRADER'),
              u.birth_date is not null and u.terms_agreed_at is not null
            from users u where u.id=?
            """,(rs,n)-> {
                var reasons = new ArrayList<String>();
                if (!"ACTIVE".equals(rs.getString(1))) reasons.add("INACTIVE");
                if (rs.getBoolean(2)) reasons.add("WITHDRAWAL_PENDING");
                if (!rs.getBoolean(7)) reasons.add("ONBOARDING_REQUIRED");
                if (policy.consentRequired() && !rs.getBoolean(3)) reasons.add("TERMS_REQUIRED");
                if (policy.consentRequired() && !rs.getBoolean(4)) reasons.add("PRIVACY_REQUIRED");
                if (policy.identityRequired() && !rs.getBoolean(5)) reasons.add("VERIFICATION_REQUIRED");
                if (selling && rs.getBoolean(6) && !policy.businessEnabled()) reasons.add("BUSINESS_DISABLED");
                return new Status(reasons.isEmpty(),List.copyOf(reasons),rs.getBoolean(3),rs.getBoolean(4),
                    terms,privacy,rs.getBoolean(5),policy.identityRequired(),!policy.blocked());
            },terms,privacy,provider.map(IdentityProvider::name).orElse(null),user)
            .stream().findFirst().orElseThrow(()->new BusinessException(ErrorCode.USER_NOT_FOUND));
    }

    public void require(UUID user,boolean selling) {
        if (!status(user,selling).eligible())
            throw new BusinessException(ErrorCode.CONFLICT,"거래 자격과 필수 동의 상태를 확인해 주세요.");
    }
}
