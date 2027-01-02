package com.kant.cardhub.auth.application;

import com.kant.cardhub.auth.config.AuthProperties;
import com.kant.cardhub.auth.domain.SocialAccount;
import com.kant.cardhub.auth.domain.SocialProvider;
import com.kant.cardhub.auth.infrastructure.SocialAccountRepository;
import com.kant.cardhub.common.error.*;
import com.kant.cardhub.common.security.SensitiveDataCipher;
import com.kant.cardhub.user.domain.User;
import com.kant.cardhub.user.domain.UserStatus;
import com.kant.cardhub.user.infrastructure.UserRepository;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class MobileGrants {
    private final JdbcTemplate db;
    private final UserRepository users;
    private final AuthSessionService sessions;
    private final SocialAccountRepository accounts;
    private final OAuthUserProvisioningService provisioning;
    private final AuthProperties properties;
    private final SensitiveDataCipher cipher;
    private final ObjectProvider<ClientRegistrationRepository> registrations;
    private final AppleIdentity apple;
    private static final SecureRandom RANDOM = new SecureRandom();

    public record Start(String authorizationUrl) {}
    public record Exchange(AuthTokens tokens,boolean linked) {}
    public record BrowserResult(String location, User webUser) {}

    public static String random() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static String challenge(String verifier) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(HexFormat.of().parseHex(TokenHash.sha256(verifier)));
    }

    private String origin() {
        var uri = URI.create(properties.oauthSuccessUrl());
        if (!"https".equals(uri.getScheme()) || uri.getHost()==null || uri.getUserInfo()!=null)
            throw new BusinessException(ErrorCode.CONFLICT,"앱 로그인은 등록된 HTTPS 주소가 필요합니다.");
        return "https://" + uri.getRawAuthority();
    }

    public Start start(String provider,String platform,String challenge,String state,UUID linkUser) {
        if ("apple".equals(provider)) {
            if (!apple.enabled()) throw denied();
        } else {
            var repo=registrations.getIfAvailable();
            if (repo==null || repo.findByRegistrationId(provider)==null) throw denied();
        }
        String base=origin();
        String ticket=random();
        db.update("""
            insert into mobile_grants(ticket_hash,platform,provider,challenge,client_state,link_user,expires_at)
            values(?,?,?,?,?,?,now()+interval '10 minutes')
            """,TokenHash.sha256(ticket),platform,provider,challenge,state,linkUser);
        String path="apple".equals(provider)?"/api/v1/auth/apple/authorize":"/oauth2/authorization/"+provider;
        return new Start(base+path+"?foil_ticket="+ticket);
    }

    public void open(String ticket,String provider) {
        if(ticket==null || !ticket.matches("[A-Za-z0-9_-]{43}") || db.update("""
              update mobile_grants set opened_at=now() where ticket_hash=? and provider=?
              and opened_at is null and expires_at>now()
              """,TokenHash.sha256(ticket),provider)!=1) throw denied();
    }

    // The client state comes only from the opened grant. Never forward provider descriptions or incoming URLs.
    @Transactional
    public String failed(String ticket,String provider,boolean cancelled) {
        if (ticket==null || !ticket.matches("[A-Za-z0-9_-]{43}")) return null;
        var states=db.queryForList("""
            delete from mobile_grants where ticket_hash=? and provider=? and platform in ('IOS','ANDROID')
              and opened_at is not null and code_hash is null and expires_at>now() returning client_state
            """,String.class,TokenHash.sha256(ticket),provider);
        if(states.isEmpty()) return null;
        return org.springframework.web.util.UriComponentsBuilder.fromUriString(origin()+"/app/login")
                .queryParam("error",cancelled?"access_denied":"oauth_failed")
                .queryParam("state","{state}").encode().buildAndExpand(states.getFirst()).toUriString();
    }

    @Transactional
    public BrowserResult authorized(String ticket,String provider,OAuth2User principal,String appleRefresh) {
        var grant = db.queryForList("""
            select platform,client_state,link_user from mobile_grants where ticket_hash=? and provider=?
            and opened_at is not null and code_hash is null and expires_at>now() for update
            """,TokenHash.sha256(ticket),provider).stream().findFirst().orElseThrow(MobileGrants::denied);
        String subject=provisioning.subject(provider,principal);
        UUID link=(UUID)grant.get("link_user");
        User user=link==null?provisioning.provision(provider,principal):null;
        if(user!=null && user.getStatus()==UserStatus.WITHDRAWN) throw denied();
        var encrypted=appleRefresh!=null?cipher.encrypt(appleRefresh):null;
        if (user!=null) {
            // JDBC writes below reference a newly provisioned JPA user in this transaction.
            users.flush();
            if (encrypted!=null) {
                // Even a first-time signup abandoned at the app handoff must remain revocable.
                saveApple(user.getId(),encrypted.ciphertext(),encrypted.keyVersion());
                encrypted=null;
            }
        }
        if ("WEB".equals(grant.get("platform")) && link==null) {
            db.update("delete from mobile_grants where ticket_hash=?",TokenHash.sha256(ticket));
            return new BrowserResult(properties.oauthSuccessUrl(),user);
        }
        String code=random();
        db.update("""
              update mobile_grants set code_hash=?,subject=?,login_user=?,apple_token=?,key_version=?,
                  expires_at=now()+interval '60 seconds' where ticket_hash=?
              """,TokenHash.sha256(code),subject,user==null?null:user.getId(),
                encrypted==null?null:encrypted.ciphertext(),encrypted==null?null:encrypted.keyVersion(),TokenHash.sha256(ticket));
        return new BrowserResult(origin()+"/app/login?code="+code+"&state="+grant.get("client_state"),null);
    }

    @Transactional
    public Exchange exchange(String code,String verifier,String state,JwtAuthenticationToken actor,HttpServletRequest request) {
        var row=db.queryForList("""
            delete from mobile_grants where code_hash=? and expires_at>now()
            returning platform,challenge,client_state,link_user,login_user,subject,provider,apple_token,key_version
            """,TokenHash.sha256(code)).stream().findFirst().orElseThrow(MobileGrants::denied);
        if (!state.equals(row.get("client_state")) || !MessageDigest.isEqual(
                challenge(verifier).getBytes(StandardCharsets.US_ASCII),
                row.get("challenge").toString().getBytes(StandardCharsets.US_ASCII))) throw denied();
        UUID link=(UUID)row.get("link_user");
        UUID id=link==null?(UUID)row.get("login_user"):link;
        if (link!=null) requireRecent(actor,link);
        User user=users.findByIdForUpdate(id).orElseThrow(MobileGrants::denied);
        if (link!=null) {
            SocialProvider provider=SocialProvider.fromRegistrationId(row.get("provider").toString());
            String sub=row.get("subject").toString();
            if (user.getStatus()!=UserStatus.ACTIVE || accounts.findByProviderAndProviderSubject(provider,sub).isPresent()
                    || accounts.existsByUser_IdAndProvider(link,provider)) throw new BusinessException(ErrorCode.CONFLICT);
            accounts.save(new SocialAccount(user,provider,sub));
        }
        if(row.get("apple_token")!=null) saveApple(id,(String)row.get("apple_token"),(String)row.get("key_version"));
        return new Exchange(link==null?sessions.createMobile(user,request.getHeader("User-Agent"),request.getRemoteAddr(),
                row.get("platform").toString()):null,link!=null);
    }

    public void requireRecent(JwtAuthenticationToken auth,UUID user) {
        if(auth==null || !user.toString().equals(auth.getName()) || auth.getToken().getClaimAsString("sid")==null
                || !Boolean.TRUE.equals(db.queryForObject("""
                  select exists(select 1 from auth_sessions where user_id=? and family_id=? and revoked_at is null
                     and expires_at>now() and authenticated_at>now()-interval '5 minutes')
                  """,Boolean.class,user,UUID.fromString(auth.getToken().getClaimAsString("sid")))))
            throw new BusinessException(ErrorCode.UNAUTHORIZED,"소셜 로그인을 다시 진행해 주세요.");
    }

    private void saveApple(UUID user,String token,String version) {
        db.update("""
            insert into apple_credentials(user_id,ciphertext,key_version) values (?,?,?)
            on conflict(user_id) do update set ciphertext=excluded.ciphertext,key_version=excluded.key_version
            """,user,token,version);
    }

    static BusinessException denied() { return new BusinessException(ErrorCode.UNAUTHORIZED); }
}
