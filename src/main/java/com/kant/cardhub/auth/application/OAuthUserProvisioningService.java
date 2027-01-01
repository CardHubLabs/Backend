package com.kant.cardhub.auth.application;

import com.kant.cardhub.auth.domain.SocialAccount;
import com.kant.cardhub.auth.domain.SocialProvider;
import com.kant.cardhub.auth.infrastructure.SocialAccountRepository;
import com.kant.cardhub.user.domain.User;
import com.kant.cardhub.user.infrastructure.UserRepository;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

@Service
public class OAuthUserProvisioningService {

    private final SocialAccountRepository socialAccountRepository;
    private final UserRepository userRepository;

    public OAuthUserProvisioningService(
            SocialAccountRepository socialAccountRepository,
            UserRepository userRepository
    ) {
        this.socialAccountRepository = socialAccountRepository;
        this.userRepository = userRepository;
    }

    @Transactional
    public User provision(String registrationId, OAuth2User principal) {
        SocialProvider provider = SocialProvider.fromRegistrationId(registrationId);
        OAuthProfile profile = profile(provider, principal.getAttributes());
        return socialAccountRepository.findByProviderAndProviderSubject(provider, profile.subject())
                .map(SocialAccount::getUser)
                .orElseGet(() -> create(provider, profile));
    }

    public String subject(String registrationId, OAuth2User principal) {
        return profile(SocialProvider.fromRegistrationId(registrationId),principal.getAttributes()).subject();
    }

    private User create(SocialProvider provider, OAuthProfile profile) {
        String alias = profile.nickname();
        if (alias == null || alias.isBlank() || alias.contains("@") || alias.equalsIgnoreCase(profile.email()))
            alias = "CardHub 사용자";
        alias = alias.strip();
        if (alias.codePointCount(0, alias.length()) > 30)
            alias = alias.substring(0, alias.offsetByCodePoints(0, 30));
        User user = userRepository.save(new User(profile.email(), alias));
        socialAccountRepository.save(new SocialAccount(user, provider, profile.subject()));
        return user;
    }

    @SuppressWarnings("unchecked")
    private OAuthProfile profile(SocialProvider provider, Map<String, Object> attributes) {
        return switch (provider) {
            case APPLE -> new OAuthProfile(string(attributes.get("sub")),null,null);
            case GOOGLE -> new OAuthProfile(
                    string(attributes.get("sub"), attributes.get("id")),
                    nullableString(attributes.get("email")),
                    nullableString(attributes.get("name"))
            );
            case KAKAO -> {
                Map<String, Object> account = map(attributes.get("kakao_account"));
                Map<String, Object> properties = map(attributes.get("properties"));
                Map<String, Object> profile = map(account.get("profile"));
                yield new OAuthProfile(
                        string(attributes.get("id")),
                        null,
                        firstNonBlank(profile.get("nickname"), properties.get("nickname"))
                );
            }
            case NAVER -> {
                Map<String, Object> response = map(attributes.get("response"));
                yield new OAuthProfile(
                        string(response.get("id")),
                        nullableString(response.get("email")),
                        firstNonBlank(response.get("nickname"), response.get("name"))
                );
            }
        };
    }

    private Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private String string(Object... candidates) {
        String value = firstNonBlank(candidates);
        if (value != null) {
            return value;
        }
        throw new IllegalArgumentException("OAuth provider did not return a required value");
    }

    private String firstNonBlank(Object... candidates) {
        for (Object candidate : candidates) {
            if (candidate != null && !candidate.toString().isBlank()) {
                return candidate.toString();
            }
        }
        return null;
    }

    private String nullableString(Object value) {
        return value == null || value.toString().isBlank() ? null : value.toString();
    }

    private record OAuthProfile(String subject, String email, String nickname) {
    }
}
