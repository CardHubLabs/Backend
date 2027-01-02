package com.kant.cardhub.operations;

import com.kant.cardhub.catalog.domain.GameCode;
import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import com.kant.cardhub.common.security.CurrentUserId;
import com.kant.cardhub.storage.application.ObjectStoragePort;
import com.kant.cardhub.user.application.ActiveUserLock;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class ShopController {
    private final JdbcTemplate db;
    private final com.kant.cardhub.user.application.TradeAccess access;
    private final ActiveUserLock users;
    private final SellerService sellers;
    private final ObjectStoragePort storage;
    private final com.kant.cardhub.notification.application.ListingEngagementService alerts;

    public record Settings(@Size(max=300) String intro, Boolean paused, @Size(max=150) String pauseReason) {}
    public record Profile(UUID sellerId, String nickname, String intro, boolean paused, String pauseReason,
                          Double rating, long reviewCount, long sellerConfirmedSales, long listingCount,long reviewerCount,
                          String joinedAt,long sellerCancelled90d,long sold90d,long onTime90d,long followerCount) {}
    public record Dashboard(Profile profile, long revenue, long awaitingShipment, long overdue,
                            long offers, long scheduled, long held, long paid, long reserved, long sold) {}
    public record Page<T>(List<T> items, int page, int size, boolean hasNext) {
        static <T> Page<T> of(List<T> rows, int page, int size) {
            return new Page<>(rows.stream().limit(size).toList(),page,size,rows.size()>size);
        }
    }
    public record Product(UUID id, UUID variantId, UUID englishVariantId, UUID cardId, String name,
                          String gameCode, String language, String condition, String gradingCompany, String grade,
                          long price, long shippingFee, String photoUrl,
                          UUID setId, String setName, String cardNumber, String rarity, String versionType,
                          String printType, String sourceName, String imageUrl,java.time.Instant createdAt) {}
    public record PsaCard(UUID cardId, UUID englishVariantId, String name, String imageUrl, String language,
                          UUID variantId, long count, long lowestTotal, UUID cheapestListingId) {}

    private Profile profile(UUID seller) {
        return db.query("""
            select u.nickname,p.intro,u.shop_paused,p.pause_reason,
              (select avg(rating) from public_reviews where seller_id=u.id),
              (select count(*) from public_reviews where seller_id=u.id),
              (select count(*) from orders where seller_id=u.id and status='CONFIRMED'),
              (select count(*) from available_listings where seller_id=u.id),
              (select count(distinct buyer_id) from public_reviews where seller_id=u.id),
              to_char(u.created_at at time zone 'Asia/Seoul','YYYY-MM'),
              (select count(*) from orders o join refunds r on r.order_id=o.id where o.seller_id=u.id and o.refund_actor='SELLER'
                  and o.status='REFUNDED' and r.updated_at>=now()-interval '90 days'),
              (select count(*) from orders where seller_id=u.id and status='CONFIRMED' and confirmed_at>=now()-interval '90 days'),
              (select count(*) from orders o join shipments s on s.order_id=o.id where o.seller_id=u.id and o.status='CONFIRMED'
                 and o.confirmed_at>=now()-interval '90 days' and s.created_at<=o.ship_by),
              (select count(*) from shop_follows where seller_id=u.id)
            from users u join seller_profiles p on p.user_id=u.id
            join payout_accounts a on a.seller_id=u.id and a.retired_at is null
            where u.id=? and u.status='ACTIVE' and viewer_can_see(u.id) and p.verified_at is not null and a.verified_at is not null
            """,(r,n)->new Profile(seller,r.getString(1),r.getString(2),r.getBoolean(3),r.getString(4),
                r.getBigDecimal(5)==null ? null : r.getDouble(5),r.getLong(6),r.getLong(7),r.getLong(8),r.getLong(9),r.getString(10),r.getLong(11),r.getLong(12),r.getLong(13),r.getLong(14)),seller)
            .stream().findFirst().orElseThrow(()->new BusinessException(ErrorCode.USER_NOT_FOUND));
    }

    public record ShopHit(UUID sellerId,String nickname,boolean paused) {}
    @GetMapping("/sellers")
    public ApiResponse<Page<ShopHit>> find(@RequestParam @Size(min=1,max=60) String q,
                                          @RequestParam(defaultValue="0") int page) {
        if(q.isBlank()) throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        return ApiResponse.success(Page.of(db.query("""
            select u.id,u.nickname,u.shop_paused from users u join seller_profiles p on u.id=p.user_id
            join payout_accounts a on a.seller_id=u.id and a.retired_at is null
            where u.status='ACTIVE' and viewer_can_see(u.id) and p.verified_at is not null and a.verified_at is not null
              and strpos(lower(u.nickname),lower(?))>0 order by lower(u.nickname),u.id limit 21 offset ?
            """,(r,n)->new ShopHit(r.getObject(1,UUID.class),r.getString(2),r.getBoolean(3)),q.strip(),offset(page,20)),page,20));
    }
    @GetMapping("/users/me/following")
    public ApiResponse<List<ShopHit>> following(@CurrentUserId UUID user,@RequestParam(defaultValue="0") int page) {
        return ApiResponse.success(db.query("""
            select u.id,u.nickname,u.shop_paused from shop_follows f join users u on f.seller_id=u.id
            where f.user_id=? and u.status='ACTIVE' and viewer_can_see(u.id) order by f.created_at desc,u.id limit 50 offset ?
            """,(r,n)->new ShopHit(r.getObject(1,UUID.class),r.getString(2),r.getBoolean(3)),user,offset(page,50)));
    }

    @Transactional
    @PostMapping("/sellers/{id}/follow")
    public ApiResponse<Void> follow(@CurrentUserId UUID user,@PathVariable UUID id) {
        if(user.equals(id)) throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        users.requireActive(user);
        access.requireContact(user,id);
        profile(id);
        db.update("insert into shop_follows(user_id,seller_id) values (?,?) on conflict do nothing",user,id);
        return ApiResponse.empty();
    }

    @DeleteMapping("/sellers/{id}/follow")
    public ApiResponse<Void> unfollow(@CurrentUserId UUID user,@PathVariable UUID id) {
        db.update("delete from shop_follows where user_id=? and seller_id=?",user,id);
        return ApiResponse.empty();
    }

    @GetMapping("/sellers/{id}")
    public ApiResponse<Profile> seller(@PathVariable UUID id) { return ApiResponse.success(profile(id)); }

    @GetMapping("/users/me/shop")
    public ApiResponse<Dashboard> mine(@CurrentUserId UUID user) {
        var profile = profile(user);
        return ApiResponse.success(db.queryForObject("""
            select coalesce(sum(item_subtotal-coalesce((
                    select sum(goods) from item_refunds r where r.order_id=orders.id and r.state='APPROVED'
                ),0)) filter(where status='CONFIRMED'),0),
                count(*) filter(where status='PAID' and not dispute_open), count(*) filter(where status='PAID' and not dispute_open and ship_by<now()),
                (select count(*) from offers where seller_id=? and status='PENDING' and expires_at>now()),
                (select coalesce(sum(amount),0) from settlements where seller_id=? and status='SCHEDULED'),
                (select coalesce(sum(amount),0) from settlements where seller_id=? and status='HELD'),
                (select coalesce(sum(amount),0) from settlements where seller_id=? and status='PAID'),
                (select count(*) from listings where seller_id=? and status='RESERVED'),
                (select count(*) from listings where seller_id=? and status='SOLD')
            from orders where seller_id=?
            """,(r,n)->new Dashboard(profile,r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),
                r.getLong(5),r.getLong(6),r.getLong(7),r.getLong(8),r.getLong(9)),user,user,user,user,user,user,user));
    }

    @PatchMapping("/users/me/shop")
    @Transactional
    public ApiResponse<Profile> update(@CurrentUserId UUID user, @Valid @RequestBody Settings settings) {
        users.requireActive(user);
        sellers.requireReady(user);
        com.kant.cardhub.common.security.PublicContent.check(settings.intro());
        com.kant.cardhub.common.security.PublicContent.check(settings.pauseReason());
        boolean wasPaused=profile(user).paused();
        boolean paused = settings.paused()==null ? wasPaused : settings.paused();
        db.update("update users set shop_paused=? where id=?",paused,user);
        db.update("""
            update seller_profiles set intro=coalesce(?,intro),
                pause_reason=case when ? then coalesce(?,pause_reason) end where user_id=?
            """,settings.intro(),paused,settings.pauseReason(),user);
        if (wasPaused && !paused) alerts.resume(user);
        return seller(user);
    }

    private static final String PRODUCTS = """
            from available_listings l join card_variants v on v.id=l.card_variant_id
            join card_variants en on en.id=coalesce(v.english_variant_id,v.id)
            join cards c on c.id=en.card_id join card_sets s on s.id=c.card_set_id
            join card_games g on g.id=s.game_id
            """;

    @GetMapping("/sellers/{id}/listings")
    public ApiResponse<Page<Product>> listings(@PathVariable UUID id,
            @RequestParam(required=false) GameCode game, @RequestParam(defaultValue="") @Size(max=120) String q,
            @RequestParam(defaultValue="price-desc") String sort, @RequestParam(defaultValue="0") int page,
            @RequestParam(defaultValue="24") @Min(1) @Max(100) int size) {
        profile(id);
        String order = switch (sort) {
            case "price-desc" -> "l.price desc";
            case "price-asc" -> "l.price";
            case "recent" -> "l.created_at desc";
            default -> throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        };
        var rows = db.query("""
            select l.id,v.id,en.id,c.id,coalesce(c.name_ko,v.source_name,c.name),g.code,v.language,l.card_condition,
              l.grading_company,l.grading_grade,l.price,l.shipping_fee,
              (select coalesce(thumbnail_storage_key,storage_key) from listing_images where listing_id=l.id order by sort_order limit 1),
              s.id,s.name,c.card_number,coalesce(v.rarity,c.rarity),v.version_type,v.print_type,v.source_name,
              coalesce(v.image_url,en.image_url,c.thumbnail_url,c.image_url),l.created_at
            """+ PRODUCTS + """
            where l.seller_id=? and (?::varchar is null or g.code=?)
              and cardhub_matches(?,concat_ws(' ',c.name,c.name_ko,c.name_en,c.name_ja,c.card_number,s.name,
                  c.rarity,v.rarity,l.grading_company,l.grading_grade))
            order by
            """ + order + ",l.id limit ? offset ?", (r,n)-> new Product(r.getObject(1,UUID.class),r.getObject(2,UUID.class),
                r.getObject(3,UUID.class),r.getObject(4,UUID.class),r.getString(5),r.getString(6),r.getString(7),
                r.getString(8),r.getString(9),r.getString(10),r.getLong(11),r.getLong(12),
                r.getString(13)==null?null:storage.publicUrl(r.getString(13)),
                r.getObject(14,UUID.class),r.getString(15),r.getString(16),r.getString(17),
                r.getString(18),r.getString(19),r.getString(20),r.getString(21),r.getTimestamp(22).toInstant()),
            id,game==null?null:game.name(),game==null?null:game.name(),q,size+1,offset(page,size));
        return ApiResponse.success(Page.of(rows,page,size));
    }

    @GetMapping("/games/{slug}/psa10")
    public ApiResponse<Page<PsaCard>> psa(@PathVariable String slug, @RequestParam(defaultValue="0") int page,
            @RequestParam(defaultValue="24") @Min(1) @Max(100) int size) {
        var game = switch (slug) {
            case "pokemon" -> "POKEMON";
            case "one-piece" -> "ONE_PIECE";
            default -> throw new BusinessException(ErrorCode.CATALOG_NOT_FOUND);
        };
        var rows = db.query("""
            select * from (
                select c.id card_id,en.id anchor,coalesce(c.name_ko,c.name) name,en.image_url,v.language,
                    v.id variant_id,count(*) over(partition by en.id) as available,
                    l.price+l.shipping_fee total,l.id listing_id,
                    row_number() over(partition by en.id order by l.price+l.shipping_fee,l.id) rn
            """ + PRODUCTS + """
                where g.code=? and l.grading_company='PSA' and trim(l.grading_grade) ~ '^10([.]0+)?$'
            ) ranked where rn=1 order by total,anchor limit ? offset ?
            """,(r,n)->new PsaCard(r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getString(3),
                r.getString(4),r.getString(5),r.getObject(6,UUID.class),r.getLong(7),r.getLong(8),
                r.getObject(9,UUID.class)),game,size+1,offset(page,size));
        return ApiResponse.success(Page.of(rows,page,size));
    }

    static long offset(int page,int size) {
        if (page<0 || size<1 || size>100) throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        return (long)page*size;
    }
}
