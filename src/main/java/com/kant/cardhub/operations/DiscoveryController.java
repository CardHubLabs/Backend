package com.kant.cardhub.operations;

import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.error.*;
import com.kant.cardhub.common.security.CurrentUserId;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1")
public class DiscoveryController {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final Clock clock;
    private static final Set<String> SELL=Set.of("cardId","manualName","price","shippingFee","gradingGrade",
            "gradingCert","agreed","photos","priceGap","cardCondition","gradingCompany","description","language","grade","condition");
    private static final Set<String> CHECKOUT=Set.of("recipient","phone","postalCode","address1","address2","memo","agreed");
    private static final Pattern PHONE=Pattern.compile("[0-9]{9}");
    private static final Pattern BOT=Pattern.compile("bot|crawler|spider|headless|slurp|preview",Pattern.CASE_INSENSITIVE);
    private static final int MAX_BYTES=16384;
    public record Event(String type,UUID cardId,UUID listingId,String query,Integer resultCount,Integer rank,String fields,String at) {}
    public record Payload(UUID deviceId,List<Event> events) {}
    public record ListingStats(long viewers7d) {}
    private Instant refresh=Instant.MIN;
    private List<String> cached=List.of();

    @PostMapping("/events")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void collect(HttpServletRequest request) throws IOException {
        if(BOT.matcher(Objects.toString(request.getHeader("User-Agent"),"")).find()) return;
        byte[] bytes=request.getInputStream().readNBytes(MAX_BYTES+1);
        if(bytes.length>MAX_BYTES) throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        Payload payload;
        try { payload=json.readValue(bytes,Payload.class); }
        catch(tools.jackson.core.JacksonException ex) {throw new BusinessException(ErrorCode.VALIDATION_ERROR);}
        if(payload==null||payload.deviceId()==null||payload.events()==null||payload.events().size()>20)
            throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        UUID device=payload.deviceId();
        db.query("select pg_advisory_xact_lock(?)",(r,n)->0,device.getLeastSignificantBits());
        int left=60-db.queryForObject("""
            select count(*) from discovery_events where device=sha256(uuid_send(?))
            and received_at>=clock_timestamp()-interval '1 minute'
            """,Integer.class,device);
        for(Event event:payload.events()) {
            if(left<=0) break;
            if(event!=null && event.type()!=null) left-=recordEvent(device,event);
        }
    }

    static String term(String query) {
        if(query==null) return null;
        String s=java.text.Normalizer.normalize(query,java.text.Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT);
        if(s.contains("@") || PHONE.matcher(s.replaceAll("(?U)[\\s()./–-]","")).find()) return null;
        s=s.replaceAll("(?U)\\s+"," ");
        int length=s.codePointCount(0,s.length());
        if(length<2 || s.codePoints().anyMatch(Character::isISOControl)) return null;
        return s.substring(0,s.offsetByCodePoints(0,Math.min(length,40)));
    }

    private int recordEvent(UUID device,Event e) {
        String term=null,fields=null;
        UUID target=null;
        Integer results=null,rank=null;
        switch(e.type()) {
            case "CARD_VIEW","WATCH_ADD","SELL_START","SUGGEST_PICK" -> {
                target=e.cardId();
                if(target==null && !"SELL_START".equals(e.type())) return 0;
                if(target!=null && !db.queryForObject("select exists(select 1 from cards where id=?)",Boolean.class,target)) return 0;
                if("SUGGEST_PICK".equals(e.type())) {
                    term=term(e.query()); rank=e.rank();
                    if(term==null || rank==null || rank<0 || rank>100) return 0;
                }
            }
            case "LISTING_VIEW","CART_ADD" -> {
                target=e.listingId();
                if(target==null || !db.queryForObject("select exists(select 1 from available_listings where id=?)",Boolean.class,target)) return 0;
            }
            case "SEARCH" -> {
                term=term(e.query()); results=e.resultCount();
                if(term==null || (results!=null && results<0)) return 0;
            }
            case "SELL_BLOCKED","CHECKOUT_BLOCKED" -> {
                var allowed="SELL_BLOCKED".equals(e.type())?SELL:CHECKOUT;
                var keys=new TreeSet<>(Arrays.asList(Objects.toString(e.fields(),"").split(",",-1)));
                if(!allowed.containsAll(keys)) return 0;
                fields=String.join(",",keys);
            }
            case "SELL_DONE" -> { }
            default -> { return 0; }
        }
        return db.update("""
            insert into discovery_events(device,kind,target,term,results,pick_rank,fields)
            select sha256(uuid_send(?)),?,?,?,?,?,? where ? not in ('CARD_VIEW','LISTING_VIEW') or not exists (
                select 1 from discovery_events where device=sha256(uuid_send(?)) and kind=? and target=?
                  and received_at>=clock_timestamp()-interval '30 minutes')
            """,device,e.type(),target,term,results,rank,fields,e.type(),device,e.type(),target);
    }

    @GetMapping("/search/popular")
    public synchronized ApiResponse<List<String>> popular() {
        if(!clock.instant().isBefore(refresh)) {
            cached=db.queryForList("""
                select term from discovery_events where kind='SEARCH' and results>0 and received_at>=now()-interval '7 days'
                group by term having count(distinct device)>=3 order by count(distinct device) desc,term limit 10
                """,String.class);
            refresh=clock.instant().plusSeconds(300);
        }
        return ApiResponse.success(cached);
    }

    @GetMapping("/admin/search-misses")
    public ApiResponse<List<Map<String,Object>>> misses() {
        return ApiResponse.success(db.queryForList("""
            select term,count(*) as searches from discovery_events where kind='SEARCH' and results=0
            and received_at>=now()-interval '7 days' group by term order by searches desc,term limit 100
            """));
    }

    @GetMapping("/admin/events/funnel")
    public ApiResponse<Map<String,Object>> funnel() {
        var rates=db.queryForMap("""
            with starts as (
              select device,min(received_at) started from discovery_events
              where kind='SELL_START' and received_at>=now()-interval '8 days'
              group by device,(received_at at time zone 'Asia/Seoul')::date
            ) select count(*) as starts,count(*) filter(where exists(select 1 from discovery_events d where d.device=s.device
              and d.kind='SELL_DONE' and d.received_at between s.started and s.started+interval '24 hours')) as completed
              from starts s where started<=now()-interval '24 hours'
            """);
        rates.put("blocked",db.queryForList("""
            select kind,field,count(*) as total from discovery_events cross join lateral unnest(string_to_array(fields,',')) field
            where received_at>=now()-interval '7 days' group by kind,field order by total desc
            """));
        rates.put("payments",db.queryForMap("""
            select count(*) as reservations,count(p.id) as approvals from orders o
            left join payments p on p.order_id=o.id and p.status='APPROVED' where o.created_at>=now()-interval '7 days'
            """));
        return ApiResponse.success(rates);
    }

    @GetMapping("/listings/{id}/stats")
    public ApiResponse<ListingStats> stats(@CurrentUserId UUID seller,@PathVariable UUID id) {
        if(!db.queryForObject("select exists(select 1 from listings where id=? and seller_id=?)",Boolean.class,id,seller))
            throw new BusinessException(ErrorCode.FORBIDDEN);
        return ApiResponse.success(new ListingStats(db.queryForObject("""
            select count(distinct device) from discovery_events where kind='LISTING_VIEW' and target=?
             and received_at>=now()-interval '7 days'
            """,Long.class,id)));
    }
}
