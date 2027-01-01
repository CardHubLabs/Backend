package com.kant.cardhub.auth.application;

import com.kant.cardhub.auth.config.AuthProperties;
import com.kant.cardhub.common.security.SensitiveDataCipher;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jwt.*;
import java.net.URI;
import java.security.KeyFactory;
import java.security.interfaces.ECPrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

@Component
public class AppleIdentity {
    private static final String ISSUER="https://appleid.apple.com";
    private final String client,team,keyId,callback;
    private final ECPrivateKey key;
    private final RestClient http;
    private final JwtDecoder decoder;
    public record Identity(String sub,String refreshToken) {}

    public AppleIdentity(@Value("${APPLE_CLIENT_ID:}") String client,@Value("${APPLE_TEAM_ID:}") String team,
                         @Value("${APPLE_KEY_ID:}") String keyId,@Value("${APPLE_PRIVATE_KEY_BASE64:}") String encoded,
                         AuthProperties auth) throws Exception {
        this.client=client; this.team=team; this.keyId=keyId;
        var url=URI.create(auth.oauthSuccessUrl());
        callback="https://"+url.getRawAuthority()+"/api/v1/auth/apple/callback";
        var factory=new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3000);
        factory.setReadTimeout(7000);
        http=RestClient.builder().requestFactory(factory).baseUrl(ISSUER).build();
        if(List.of(client,team,keyId,encoded).stream().allMatch(String::isBlank)) {
            key=null; decoder=null; return;
        }
        if(List.of(client,team,keyId,encoded).stream().anyMatch(String::isBlank) || !"https".equals(url.getScheme()))
            throw new IllegalStateException("Apple login requires all settings and an HTTPS callback");
        key=(ECPrivateKey)KeyFactory.getInstance("EC").generatePrivate(
                new PKCS8EncodedKeySpec(Base64.getDecoder().decode(encoded)));
        var verifier=NimbusJwtDecoder.withJwkSetUri(ISSUER+"/auth/keys").build();
        verifier.setJwtValidator(JwtValidators.createDefaultWithIssuer(ISSUER));
        decoder=verifier;
    }

    public boolean enabled() { return key!=null; }

    public String login(String state,String nonce) {
        if(!enabled()) throw MobileGrants.denied();
        // No scopes: only the stable subject is needed. Browser returns via top-level GET.
        return UriComponentsBuilder.fromUriString(ISSUER+"/auth/authorize")
                .queryParam("client_id",client).queryParam("redirect_uri",callback)
                .queryParam("response_type","code").queryParam("response_mode","query")
                .queryParam("state",state).queryParam("nonce",nonce).build().encode().toUriString();
    }

    private LinkedMultiValueMap<String,String> clientAuth() {
        if (!enabled()) throw MobileGrants.denied();
        Instant now=Instant.now();
        var signed=new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(keyId).build(),
                new JWTClaimsSet.Builder().issuer(team).subject(client).audience(ISSUER)
                        .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(300))).build());
        try { signed.sign(new ECDSASigner(key)); }
        catch(JOSEException ex) {throw new IllegalStateException("Apple client authentication failed");}
        var form=new LinkedMultiValueMap<String,String>();
        form.add("client_id",client);
        form.add("client_secret",signed.serialize());
        return form;
    }

    public Identity verify(String code,String nonce) {
        var form=clientAuth();
        form.add("code",code);
        form.add("grant_type","authorization_code");
        form.add("redirect_uri",callback);
        var result=http.post().uri("/auth/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form).retrieve().body(Map.class);
        if(result==null || !(result.get("id_token") instanceof String raw)
                || !(result.get("refresh_token") instanceof String refresh) || refresh.isBlank()) throw MobileGrants.denied();
        Jwt token=decoder.decode(raw);
        if(token.getExpiresAt()==null || !token.getAudience().contains(client)
                || !nonce.equals(token.getClaimAsString("nonce")) || token.getSubject()==null || token.getSubject().isBlank())
            throw MobileGrants.denied();
        return new Identity(token.getSubject(),refresh);
    }

    public void revoke(String token) {
        var form=clientAuth();
        form.add("token",token);
        form.add("token_type_hint","refresh_token");
        http.post().uri("/auth/revoke").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form).retrieve().toBodilessEntity();
    }
}
