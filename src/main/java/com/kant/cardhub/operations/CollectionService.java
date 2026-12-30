package com.kant.cardhub.operations;

import com.kant.cardhub.catalog.domain.GameCode;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.util.*;

/** Replay the immutable order snapshots. Refunded orders drop out, including from historical valuations. */
@Service
@RequiredArgsConstructor
@Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
public class CollectionService {
    private final JdbcTemplate db;
    private final Clock clock;
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    public record Segment(UUID variantId, String condition, String gradingCompany, String grade, String label) {}
    public record Card(UUID cardId, UUID englishVariantId, String gameCode, String name, String language, String imageUrl,
                       UUID setId, String setName, String cardNumber, String rarity, String versionType,
                       String printType, String sourceName) {}
    public record Holding(Card card, Segment segment, int quantity, long costBasis, long averageCost, Long unitPrice, Long value,List<UUID> itemIds) {}
    public record Sale(UUID orderId, Segment segment, LocalDate date, long price, long fee, Long cost, Long profit, Card card) {}
    public record Portfolio(int quantity, long cost, long value, long unrealizedProfit, int unpriced,
                            long realizedProfit, int salesWithoutCost, List<Holding> holdings, List<Sale> sales, long pricedCost) {}
    public record Point(LocalDate date, long value, long costBasis, int unpriced, long pricedCost) {}
    record Change(UUID orderId, Card card, Segment segment, LocalDate date, boolean purchase, long price, long fee,
                  UUID itemId, boolean correction, Segment replacement) {
        Change(UUID orderId,Card card,Segment segment,LocalDate date,boolean purchase,long price,long fee) {
            this(orderId,card,segment,date,purchase,price,fee,null,false,null);
        }
    }
    record Quote(LocalDate date,long price) {}
    record Balance(Card card,int quantity,long total) {
        long average() { return Math.round(total/(double)quantity); }
    }

    private List<Change> changes(UUID user, GameCode game) {
        return db.query("""
            with items as (
              select i.*,o.buyer_id,o.fee_bps,coalesce(o.confirmed_at,o.created_at) settled,
                sum(i.unit_price) over(partition by o.id order by i.id) subtotal
              from orders o join order_items i on i.order_id=o.id
              where i.returned_at is null and (o.buyer_id=? or o.seller_id=?) and (o.status='CONFIRMED' or
                  (o.status='REFUND_REQUESTED' and o.refund_origin='CONFIRMED'))
            )
            select i.*,adj.action,adj.company,adj.grade,adj.label,coalesce(adj.created_at,i.settled) event_time,
                v.language,coalesce(en.card_id,v.card_id) card_id,coalesce(v.image_url,en.image_url,c.thumbnail_url,c.image_url) image_url,
                s.id set_id,s.name set_name,c.card_number,coalesce(v.rarity,c.rarity) rarity,v.version_type,v.print_type,v.source_name,
                g.code,coalesce(i.english_variant_snapshot,v.english_variant_id,
                    case when v.language='EN' then v.id end) anchor
            from items i join card_variants v on v.id=i.card_variant_id
            left join card_variants en on en.id=coalesce(i.english_variant_snapshot,v.english_variant_id)
            join cards c on c.id=v.card_id join card_sets s on s.id=c.card_set_id join card_games g on g.id=s.game_id
            cross join lateral (
                select null::text action,null::text company,null::text grade,null::text label,null::timestamptz created_at
                union all
                select action,company,grade,label,created_at from holding_corrections
                where item_id=i.id and owner_id=i.buyer_id and owner_id=?
            ) adj
            where (?::text is null or g.code=?) order by event_time,i.order_id,i.id,adj.action nulls first
            """,(r,n)->{
            long price=r.getLong("unit_price"),subtotal=r.getLong("subtotal");
            int bps=r.getInt("fee_bps");
            // The last won of a grouped order must match its settlement.
            long fee=SettlementService.fee(subtotal,bps)-SettlementService.fee(subtotal-price,bps);
            return new Change(r.getObject("order_id",UUID.class),
                new Card(r.getObject("card_id",UUID.class),r.getObject("anchor",UUID.class),r.getString("code"),
                    r.getString("listing_title"),Objects.requireNonNullElse(r.getString("language_snapshot"),r.getString("language")),
                    r.getString("image_url"),r.getObject("set_id",UUID.class),r.getString("set_name"),
                    r.getString("card_number"),r.getString("rarity"),r.getString("version_type"),
                    r.getString("print_type"),r.getString("source_name")),
                new Segment(r.getObject("card_variant_id",UUID.class),r.getString("card_condition_snapshot"),
                    r.getString("grading_company"),r.getString("grading_grade"),r.getString("grading_label")),
                r.getTimestamp("event_time").toInstant().atZone(SEOUL).toLocalDate(),
                user.equals(r.getObject("buyer_id",UUID.class)),price,fee,r.getObject("id",UUID.class),
                r.getString("action")!=null,"REGRADE".equals(r.getString("action"))?
                   new Segment(r.getObject("card_variant_id",UUID.class),null,r.getString("company"),
                        r.getString("grade"),r.getString("label")):null);
        },user,user,user,game==null?null:game.name(),game==null?null:game.name());
    }

    private Map<Segment,List<Quote>> quotes(UUID user) {
        Map<Segment,List<Quote>> prices=new HashMap<>();
        db.query("""
            select t.card_variant_id,t.card_condition,t.grading_company,t.grading_grade,t.grading_label,
                (t.occurred_at at time zone 'Asia/Seoul')::date as day,t.price
            from public_trades t where t.card_variant_id in (
                select i.card_variant_id from order_items i join orders o on i.order_id=o.id
                where o.buyer_id=? and o.confirmed_at is not null)
            order by t.occurred_at,t.id
            """,r->{
            var key=new Segment(r.getObject(1,UUID.class),r.getString(2),r.getString(3),r.getString(4),r.getString(5));
            prices.computeIfAbsent(key,unused->new ArrayList<>()).add(new Quote(r.getObject(6,LocalDate.class),r.getLong(7)));
        },user);
        return prices;
    }

    static Long price(List<Quote> quotes,LocalDate day) {
        if (quotes==null) return null;
        int end=upperBound(quotes,day);
        if (end==0) return null;
        int start=upperBound(quotes,day.minusDays(30));
        if (start==end) return quotes.get(end-1).price();
        long[] values=quotes.subList(start,end).stream().mapToLong(Quote::price).sorted().toArray();
        return (values[(values.length-1)/2]+values[values.length/2]+1)/2;
    }

    private static int upperBound(List<Quote> rows,LocalDate day) {
        int lo=0,hi=rows.size();
        while (lo<hi) {
            int mid=(lo+hi)>>>1;
            if (rows.get(mid).date().isAfter(day)) hi=mid;
            else lo=mid+1;
        }
        return lo;
    }

    static final class Ledger {
        private final Map<Segment,Balance> balances=new LinkedHashMap<>();
        private final Map<Segment,LinkedHashSet<UUID>> inventory=new HashMap<>();
        private final Map<UUID,Segment> held=new HashMap<>();
        private final List<Sale> sales=new ArrayList<>();

        void apply(Change c) {
            if(c.correction()) {
                Segment original=held.remove(c.itemId());
                if(original==null) return;
                inventory.get(original).remove(c.itemId());
                var previous=balances.get(original);
                long basis=previous.average();
                if(previous.quantity()==1) balances.remove(original);
                else balances.put(original,new Balance(c.card(),previous.quantity()-1,previous.total()-basis));
                if(c.replacement()!=null) apply(new Change(c.orderId(),c.card(),c.replacement(),c.date(),true,
                        basis,0,c.itemId(),false,null));
                return;
            }
            Balance current=balances.get(c.segment());
            if (c.purchase()) {
                if(c.itemId()!=null) {
                    held.put(c.itemId(),c.segment());
                    inventory.computeIfAbsent(c.segment(),key->new LinkedHashSet<>()).add(c.itemId());
                }
                int q=current==null?0:current.quantity();
                long cost=current==null?0:current.total();
                balances.put(c.segment(),new Balance(c.card(),q+1,cost+c.price()));
            } else {
                Long cost=current==null?null:current.average();
                sales.add(new Sale(c.orderId(),c.segment(),c.date(),c.price(),c.fee(),cost,
                        cost==null?null:c.price()-c.fee()-cost,c.card()));
                if (current==null) return;
                var ids=inventory.get(c.segment());
                if(ids!=null && !ids.isEmpty()) held.remove(ids.removeFirst());
                if (current.quantity()==1) balances.remove(c.segment());
                else balances.put(c.segment(),new Balance(current.card(),current.quantity()-1,current.total()-cost));
            }
        }

        Portfolio snapshot(LocalDate date,Map<Segment,List<Quote>> quotes) {
            var rows=new ArrayList<Holding>();
            long cost=0,value=0,pricedCost=0;
            int quantity=0,unknown=0;
            for (var entry:balances.entrySet()) {
                Balance b=entry.getValue();
                Long unit=price(quotes.get(entry.getKey()),date);
                long basis=b.total();
                quantity+=b.quantity();
                cost+=basis;
                if (unit==null) unknown+=b.quantity();
                else { value+=unit*b.quantity(); pricedCost+=basis; }
                rows.add(new Holding(b.card(),entry.getKey(),b.quantity(),basis,b.average(),unit,
                        unit==null?null:unit*b.quantity(),List.copyOf(inventory.getOrDefault(entry.getKey(),new LinkedHashSet<>()))));
            }
            return new Portfolio(quantity,cost,value,value-pricedCost,unknown,
                sales.stream().filter(s->s.profit()!=null).mapToLong(Sale::profit).sum(),
                (int)sales.stream().filter(s->s.cost()==null).count(),rows,sales.reversed(),pricedCost);
        }
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public void correct(UUID owner,CollectionController.Correction input) {
        if(db.queryForList("""
             select o.id from orders o join order_items i on i.order_id=o.id where o.buyer_id=? and i.id=?
               and o.status='CONFIRMED' and not o.dispute_open and i.returned_at is null for update of o
             """,owner,input.itemId()).isEmpty()) throw new SecurityException();
        String label=null;
        if("REGRADE".equals(input.action())) {
            com.kant.cardhub.listing.domain.Grading.validateGrade(input.company(),input.grade());
            label=com.kant.cardhub.listing.domain.Grading.canonicalLabel(input.company(),input.label());
        } else if(!"REMOVE".equals(input.action()) || input.company()!=null || input.grade()!=null || input.label()!=null) {
            throw new IllegalArgumentException("보유 카드 변경 사유와 등급을 확인해 주세요.");
        }
        if(Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from holding_corrections where owner_id=? and item_id=? and id=?
                and action=? and (company,grade,label) is not distinct from (?,?,?))
            """,Boolean.class,owner,input.itemId(),input.requestId(),input.action(),input.company(),input.grade(),label))) return;
        var ledger=new Ledger();
        changes(owner,null).forEach(ledger::apply);
        if(!ledger.held.containsKey(input.itemId())) throw new com.kant.cardhub.common.error.BusinessException(
                com.kant.cardhub.common.error.ErrorCode.CONFLICT,"보유 중인 카드만 변경할 수 있습니다.");
        MarketAudit.changed(db.update("""
            insert into holding_corrections(id,owner_id,item_id,action,company,grade,label)
            values (?,?,?,?,?,?,?) on conflict do nothing
            """,input.requestId(),owner,input.itemId(),input.action(),input.company(),input.grade(),label));
    }

    public Portfolio portfolio(UUID user, GameCode game) {
        var ledger=new Ledger();
        changes(user,game).forEach(ledger::apply);
        return ledger.snapshot(LocalDate.now(clock.withZone(SEOUL)),quotes(user));
    }

    public List<Point> history(UUID user, GameCode game,int days) {
        var events=changes(user,game);
        var quotes=quotes(user);
        var ledger=new Ledger();
        var result=new ArrayList<Point>();
        LocalDate today=LocalDate.now(clock.withZone(SEOUL));
        int i=0;
        for (LocalDate d=today.minusDays(days-1); !d.isAfter(today); d=d.plusDays(1)) {
            while (i<events.size() && !events.get(i).date().isAfter(d)) ledger.apply(events.get(i++));
            var p=ledger.snapshot(d,quotes);
            result.add(new Point(d,p.value(),p.cost(),p.unpriced(),p.pricedCost()));
        }
        return result;
    }

    public record Entry(UUID cardId, UUID englishVariantId, String name, String cardNumber,
                        String imageUrl, int quantity, String gameCode, UUID setId, String setName,
                        String rarity, String versionType, String printType, Long lowestAsk) {}
    public record Pack(String gameCode,UUID setId,String setName,int total,int owned,int buyableMissingCount) {}
    public record Dex(int total,int owned,List<Pack> packs,List<Entry> items,int page,int size,boolean hasNext) {}

    public Dex dex(UUID user,GameCode game,UUID setId,Boolean owned,int page,int size) {
        var ledger=new Ledger();
        changes(user,game).forEach(ledger::apply);
        var counts=new HashMap<UUID,Integer>();
        for (var b:ledger.balances.values()) {
            if (b.card().englishVariantId()!=null) counts.merge(b.card().englishVariantId(),b.quantity(),Integer::sum);
        }
        var ids=counts.keySet().toArray(UUID[]::new);
        String base="""
             from cards c join card_sets s on c.card_set_id=s.id join card_games g on g.id=s.game_id
             left join card_variants v on v.card_id=c.id and v.language='EN'
             left join (
                select coalesce(a.english_variant_id,a.id) anchor,min(l.price) lowest
                from available_listings l join card_variants a on a.id=l.card_variant_id
                where l.seller_id<>? group by 1
             ) ask on ask.anchor=v.id
             where (v.id is not null or s.code like 'TCGDEX:EN:%') and c.detail_status<>'REVIEW'
               and (?::text is null or g.code=?) and (?::uuid is null or s.id=?)
            """;
        String code=game==null?null:game.name();
        var packs=db.query("""
            select g.code,s.id,s.name,count(*),count(*) filter(where v.id=any(?::uuid[])),
                count(*) filter(where ask.lowest is not null and not (v.id=any(?::uuid[])))
            """+base+" group by g.code,s.id,s.name order by g.code,s.name,s.id",
            (r,n)->new Pack(r.getString(1),r.getObject(2,UUID.class),r.getString(3),r.getInt(4),r.getInt(5),r.getInt(6)),
            ids,ids,user,code,code,setId,setId);
        var items=db.query("""
            select c.id,v.id,coalesce(c.name_ko,c.name),c.card_number,coalesce(v.image_url,c.thumbnail_url,c.image_url),
                    g.code,s.id,s.name,coalesce(v.rarity,c.rarity),v.version_type,v.print_type,ask.lowest
            """+base+"""
             and (?::boolean is null or coalesce(v.id=any(?::uuid[]),false)=?)
             order by s.name,c.card_number,c.id,v.id limit ? offset ?
            """,(r,n)->new Entry(r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getString(3),r.getString(4),
                r.getString(5),r.getObject(2)==null?0:counts.getOrDefault(r.getObject(2,UUID.class),0),
                r.getString(6),r.getObject(7,UUID.class),r.getString(8),r.getString(9),
                r.getString(10),r.getString(11),r.getObject(12,Long.class)),
            user,code,code,setId,setId,owned,ids,owned,size+1,ShopController.offset(page,size));
        return new Dex(packs.stream().mapToInt(Pack::total).sum(),packs.stream().mapToInt(Pack::owned).sum(),
                packs,items.stream().limit(size).toList(),page,size,items.size()>size);
    }
}
