package com.kant.cardhub.advertising;

import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import com.kant.cardhub.common.security.CurrentUserId;
import com.kant.cardhub.common.security.SensitiveDataCipher;
import com.kant.cardhub.operations.MarketAudit;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/v1/admin")
@RequiredArgsConstructor
public class AdAdminController {
    private final JdbcTemplate db;
    private final MarketAudit audit;
    private final SensitiveDataCipher cipher;
    private final ObjectMapper json;
    private final AdMedia media;

    public record Contact(@NotBlank @Size(max=80) String name, @NotBlank @Email @Size(max=160) String email,
                          @NotBlank @Pattern(regexp="[+0-9 ()-]{7,32}") String phone) {}
    public record Advertiser(@NotBlank @Size(max=80) String brand, @NotBlank @Size(max=120) String company,
                             @NotNull @Valid Contact contact, @NotBlank @Size(max=2048) String website,
                             @Size(max=500) String note, @NotNull Boolean enabled, long version) {}
    public record Campaign(@NotNull UUID advertiserId, UUID renewedFrom,
                           @NotBlank @Size(max=120) String title, @NotBlank @Size(max=180) String alternative,
                           @NotNull UUID desktopId, @NotNull UUID mobileId,
                           @NotBlank @Size(max=2048) String destination,
                           @NotEmpty Set<AdDelivery.@NotNull Platform> platforms,
                           @NotNull Instant startsAt, @NotNull Instant endsAt, @Positive long amountKrw, long version) {}
    public record Action(@Positive long version, @NotBlank @Size(max=250) String reason) {}

    private static String host(String url) {
        try {
            URI uri = URI.create(url);
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getRawUserInfo()==null &&
                    uri.getPort()==-1 && uri.getHost()!=null && uri.getHost().matches("[a-zA-Z0-9.-]+[.][a-zA-Z]{2,}")) {
                return uri.getHost().toLowerCase(Locale.ROOT);
            }
        } catch (IllegalArgumentException invalid) {
            // Treat malformed URIs as validation errors.
        }
        throw new BusinessException(ErrorCode.VALIDATION_ERROR, "공식 사이트의 HTTPS 주소를 확인해 주세요.");
    }

    @GetMapping("/advertisers")
    public ApiResponse<?> advertisers(@RequestParam(defaultValue="0") int page) {
        return ApiResponse.success(db.queryForList("""
            select id,brand,company,website,enabled,version,created_at from advertisers
            order by created_at desc,id limit 50 offset ?
            """, MarketAudit.offset(page)));
    }

    @GetMapping("/advertisers/{id}")
    @Transactional
    public ApiResponse<?> advertiser(@CurrentUserId UUID actor, @PathVariable UUID id,
                                      @RequestHeader(value="X-Access-Reason",required=false) String reason) {
        reason = MarketAudit.accessReason(reason);
        var row = db.queryForList("select * from advertisers where id=?", id).stream().findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
        audit.record(actor, "AD_CONTACT_READ", id, reason);
        String clear = cipher.decrypt(new SensitiveDataCipher.EncryptedValue(
                (String)row.remove("contact_ciphertext"), (String)row.remove("contact_key")));
        row.put("contact", json.readTree(clear));
        return ApiResponse.success(row);
    }

    @PostMapping("/advertisers")
    @Transactional
    public ApiResponse<UUID> createAdvertiser(@CurrentUserId UUID actor, @RequestBody @Valid Advertiser a) {
        host(a.website());
        var contact = cipher.encrypt(json.writeValueAsString(a.contact()));
        UUID id = UUID.randomUUID();
        db.update("""
            insert into advertisers(id,brand,company,contact_ciphertext,contact_key,website,note,enabled)
            values(?,?,?,?,?,?,?,?)
            """, id,a.brand(),a.company(),contact.ciphertext(),contact.keyVersion(),a.website(),
                Objects.toString(a.note(),""),a.enabled());
        audit.record(actor,"ADVERTISER_CREATE",id,"광고주 등록");
        return ApiResponse.success(id);
    }

    @PatchMapping("/advertisers/{id}")
    @Transactional
    public ApiResponse<Void> editAdvertiser(@CurrentUserId UUID actor, @PathVariable UUID id,
                                             @RequestBody @Valid Advertiser a) {
        host(a.website());
        var contact = cipher.encrypt(json.writeValueAsString(a.contact()));
        // Previous approval is bound to the reviewed advertiser version.
        MarketAudit.changed(db.update("""
            update advertisers set brand=?,company=?,contact_ciphertext=?,contact_key=?,website=?,note=?,
                enabled=?,version=version+1 where id=? and version=?
            """, a.brand(),a.company(),contact.ciphertext(),contact.keyVersion(),a.website(),
                Objects.toString(a.note(),""),a.enabled(),id,a.version()));
        // Invalidate the campaign version too, including an operator's already open review screen.
        var affected = db.queryForList("""
            update ad_campaigns set version=version+1,approved_version=null,
                  lifecycle=case when lifecycle='DRAFT' then 'DRAFT' else 'REVIEW' end
            where advertiser_id=? and lifecycle<>'CANCELED' and ends_at>now() returning id
            """,UUID.class,id);
        for (var campaign : affected) history(campaign,actor,"OWNER_EDIT","광고주 변경 후 재심사");
        audit.record(actor,"ADVERTISER_EDIT",id,"광고주 수정");
        return ApiResponse.empty();
    }

    @PostMapping(value="/ads/creatives", consumes={"image/png","image/jpeg"})
    @Transactional
    public ApiResponse<UUID> upload(@CurrentUserId UUID actor, HttpServletRequest request) throws IOException {
        UUID id = media.upload(request.getContentType(), request.getInputStream());
        audit.record(actor,"AD_CREATIVE",id,"소재 등록");
        return ApiResponse.success(id);
    }

    @GetMapping("/ads/creatives/{id}")
    public ResponseEntity<byte[]> preview(@PathVariable UUID id) {
        return media.image(id,true);
    }

    @GetMapping("/ads")
    public ApiResponse<?> campaigns(@RequestParam(defaultValue="0") int page,
                                    @RequestParam(required=false) String status,
                                    @RequestParam(required=false) UUID advertiserId) {
        return ApiResponse.success(db.query("""
            select to_jsonb(c)::text from ad_inventory c where (?::text is null or status=?)
              and (?::uuid is null or advertiser_id=?) order by created_at desc,id limit 50 offset ?
            """, (rs,n)->json.readTree(rs.getString(1)),status,status,advertiserId,advertiserId,MarketAudit.offset(page)));
    }

    @GetMapping("/ads/{id}")
    public ApiResponse<JsonNode> details(@PathVariable UUID id) {
        return ApiResponse.success(db.query("select to_jsonb(c)::text from ad_inventory c where id=?",
                (rs,n)->json.readTree(rs.getString(1)),id).stream().findFirst()
                .orElseThrow(()->new BusinessException(ErrorCode.RESOURCE_NOT_FOUND)));
    }

    private String[] validate(Campaign c) {
        if (!c.startsAt().isBefore(c.endsAt()) || !c.endsAt().isAfter(Instant.now()))
            throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        var website = db.queryForList("""
            select website from advertisers where id=? and enabled
              and exists(select from ad_creatives where id=?)
              and exists(select from ad_creatives where id=?)
              and (?::uuid is null or exists(select from ad_campaigns where id=? and advertiser_id=?))
            """,String.class,c.advertiserId(),c.desktopId(),c.mobileId(),c.renewedFrom(),c.renewedFrom(),c.advertiserId());
        if (website.isEmpty() || !host(website.getFirst()).equals(host(c.destination())))
            throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        return c.platforms().stream().map(Enum::name).sorted().toArray(String[]::new);
    }

    @PostMapping("/ads")
    @Transactional
    public ApiResponse<UUID> create(@CurrentUserId UUID actor, @RequestBody @Valid Campaign c) {
        UUID id = UUID.randomUUID();
        db.update("""
            insert into ad_campaigns(id,advertiser_id,renewed_from,title,alternative,desktop_id,mobile_id,
                destination,platforms,starts_at,ends_at,amount_krw) values(?,?,?,?,?,?,?,?,?,?,?,?)
            """, id,c.advertiserId(),c.renewedFrom(),c.title(),c.alternative(),c.desktopId(),c.mobileId(),
                c.destination(),validate(c),java.sql.Timestamp.from(c.startsAt()),java.sql.Timestamp.from(c.endsAt()),c.amountKrw());
        history(id,actor,"CREATE","계약 등록");
        return ApiResponse.success(id);
    }

    @PatchMapping("/ads/{id}")
    @Transactional
    public ApiResponse<Void> edit(@CurrentUserId UUID actor,@PathVariable UUID id,@RequestBody @Valid Campaign c) {
        MarketAudit.changed(db.update("""
            update ad_campaigns set title=?,alternative=?,desktop_id=?,mobile_id=?,destination=?,platforms=?,
                starts_at=?,ends_at=?,amount_krw=?,version=version+1,lifecycle='REVIEW',approved_version=null
            where id=? and version=? and advertiser_id=? and renewed_from is not distinct from ?
              and ends_at>now() and lifecycle<>'CANCELED' and (payment='PENDING' or amount_krw=?)
            """, c.title(),c.alternative(),c.desktopId(),c.mobileId(),c.destination(),validate(c),
                java.sql.Timestamp.from(c.startsAt()),java.sql.Timestamp.from(c.endsAt()),c.amountKrw(),
                id,c.version(),c.advertiserId(),c.renewedFrom(),c.amountKrw()));
        history(id,actor,"EDIT","변경 후 재심사");
        return ApiResponse.empty();
    }

    @PostMapping("/ads/{id}/{action:submit|approve|payment-confirm|pause|resume|cancel}")
    @Transactional
    public ApiResponse<Void> transition(@CurrentUserId UUID actor,@PathVariable UUID id,
                                         @PathVariable String action,@RequestBody @Valid Action request) {
        // Acquire the advertiser before the campaign, in the same order as advertiser edits.
        db.queryForList("""
            select id from advertisers where id=(select advertiser_id from ad_campaigns where id=?) for share
            """,id);
        var row = db.queryForList("""
            select c.*,a.website,a.version as owner_version,a.enabled from ad_campaigns c
            join advertisers a on a.id=c.advertiser_id
            where c.id=? and c.ends_at>now() and c.lifecycle<>'CANCELED' for update of c
            """, id).stream().findFirst().orElseThrow(()->new BusinessException(ErrorCode.CONFLICT));
        String state = (String)row.get("lifecycle");
        String payment = (String)row.get("payment");
        Object approved = row.get("approved_version");
        boolean current = Objects.equals(approved,row.get("owner_version"));
        if ("payment-confirm".equals(action) && "CONFIRMED".equals(payment)) return ApiResponse.empty();
        switch (action) {
            case "submit" -> { require("DRAFT".equals(state)); state="REVIEW"; }
            case "approve" -> {
                require("REVIEW".equals(state));
                require(Boolean.TRUE.equals(row.get("enabled"))
                        && host((String)row.get("website")).equals(host((String)row.get("destination"))));
                state="APPROVED";
                approved=row.get("owner_version");
            }
            case "payment-confirm" -> payment="CONFIRMED";
            case "pause" -> { require("APPROVED".equals(state)); state="PAUSED"; }
            case "resume" -> { require("PAUSED".equals(state) && current); state="APPROVED"; }
            case "cancel" -> { state="CANCELED"; payment="CANCELED"; }
            default -> throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        }
        MarketAudit.changed(db.update("""
            update ad_campaigns set lifecycle=?,approved_version=?,payment=?,version=version+1,
                confirmed_at=case when ?='CONFIRMED' then coalesce(confirmed_at,now()) else confirmed_at end
            where id=? and version=?
            """, state,approved,payment,payment,id,request.version()));
        history(id,actor,action,request.reason());
        return ApiResponse.empty();
    }

    private static void require(boolean valid) {
        if (!valid) throw new BusinessException(ErrorCode.CONFLICT);
    }

    private void history(UUID id, UUID actor, String action, String reason) {
        db.update("""
            insert into ad_campaign_history(campaign_id,version,actor_id,action,reason,snapshot)
            select id,version,?,?,?,to_jsonb(c) from ad_inventory c where id=?
            """,actor,action,reason,id);
        audit.record(actor,"AD_"+action.toUpperCase(Locale.ROOT).replace('-','_'),id,reason);
    }

    @GetMapping("/ads/{id}/history")
    public ApiResponse<?> history(@PathVariable UUID id,@RequestParam(defaultValue="0") int page) {
        return ApiResponse.success(db.query("""
            select to_jsonb(h)::text from ad_campaign_history h where campaign_id=?
            order by version desc limit 50 offset ?
            """,(rs,n)->json.readTree(rs.getString(1)),id,MarketAudit.offset(page)));
    }

    @GetMapping("/ads/dashboard")
    public ApiResponse<?> dashboard() {
        return ApiResponse.success(db.queryForMap("""
            select count(*) filter (where status='ACTIVE') as active,
                count(*) filter (where status='REVIEW') as review,
                count(*) filter (where status='ACTIVE' and ends_at<now()+interval '7 days') as expiring,
                coalesce(sum(amount_krw) filter (where payment<>'CANCELED' and lifecycle<>'DRAFT'),0) as contracted_krw,
                coalesce(sum(amount_krw) filter (where payment='CONFIRMED'),0) as confirmed_krw,
                (select coalesce(sum(impressions),0) from ad_daily_stats) as impressions,
                (select coalesce(sum(clicks),0) from ad_daily_stats) as clicks from ad_inventory
            """));
    }

    @GetMapping("/ads/{id}/statistics")
    public ApiResponse<?> statistics(@PathVariable UUID id) {
        return ApiResponse.success(stats(id));
    }

    private List<Map<String,Object>> stats(UUID id) {
        return db.queryForList("""
            select day,platform,impressions,clicks,coalesce(round(100.0*clicks/nullif(impressions,0),2),0) as ctr_pct
            from ad_daily_stats where campaign_id=? order by day,platform
            """,id);
    }

    @GetMapping(value="/ads/{id}/report.csv",produces="text/csv")
    public ResponseEntity<String> report(@PathVariable UUID id) {
        StringBuilder csv = new StringBuilder("day,platform,impressions,clicks,ctr_pct\r\n");
        for (var r : stats(id)) {
            csv.append(r.get("day")).append(',').append(r.get("platform")).append(',')
               .append(r.get("impressions")).append(',').append(r.get("clicks")).append(',')
               .append(r.get("ctr_pct")).append("\r\n");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header("Content-Disposition","attachment; filename=ad-"+id+".csv").body(csv.toString());
    }
}
