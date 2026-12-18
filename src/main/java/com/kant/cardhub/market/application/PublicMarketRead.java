package com.kant.cardhub.market.application;

import com.kant.cardhub.catalog.domain.GameCode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class PublicMarketRead {
    private static final String TRADES = """
            select t.id, t.listing_id, t.price, t.occurred_at,
                   t.card_condition, t.grading_company, t.grading_grade, t.grading_label,
                   v.id as variant_id, v.language, case when v.seller_declared then v.version_type else v.version end as version, v.print_type,
                   c.id as card_id, coalesce(c.name_ko, c.name) as card_name,
                   coalesce(en.image_url,case when v.image_url = c.image_url then coalesce(c.thumbnail_url, v.image_url)
                        else v.image_url end) as thumbnail_url,
                   g.code as game_code
            from public_trades t
            join card_variants v on v.id = t.card_variant_id
            left join card_variants en on en.id = v.english_variant_id
            join cards c on c.id = coalesce(en.card_id,v.card_id)
            join card_sets s on s.id = c.card_set_id
            join card_games g on g.id = s.game_id
            where (cast(:game as varchar) is null or g.code = :game)
            """;

    public record CardLink(UUID cardId, String cardName, UUID variantId, GameCode gameCode,
                           String language, String version, String printType, String thumbnailUrl) {}
    public record Segment(String condition, String gradingCompany, String grade, String label) {}
    public record RecentTrade(UUID id, UUID listingId, CardLink card, Segment segment, long price, Instant occurredAt) {}
    public record Ranking(CardLink card, Segment segment, long volume30d, long median30d) {}

    public record Slice<T>(List<T> items, int page, int size, boolean hasNext) {
        private static <T> Slice<T> of(List<T> fetched, int page, int size) {
            boolean hasNext = fetched.size() > size;
            return new Slice<>(hasNext ? List.copyOf(fetched.subList(0, size)) : fetched, page, size, hasNext);
        }
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;

    public PublicMarketRead(NamedParameterJdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public Slice<RecentTrade> trades(GameCode game, int page, int size) {
        var rows = jdbc.query(TRADES + "order by t.occurred_at desc, t.id desc limit :limit offset :offset",
                parameters(game, page, size), (rs, index) -> new RecentTrade(
                        rs.getObject("id", UUID.class), rs.getObject("listing_id", UUID.class), card(rs), segment(rs),
                        rs.getLong("price"), rs.getTimestamp("occurred_at").toInstant()));
        return Slice.of(rows, page, size);
    }

    public Slice<Ranking> rankings(GameCode game, int page, int size) {
        var rows = jdbc.query("with recent as (" + TRADES + """
                  and t.occurred_at >= :since and (t.card_condition is not null or t.grading_company is not null)
                )
                select variant_id, language, version, print_type, card_id, card_name, thumbnail_url, game_code,
                       card_condition, grading_company, grading_grade, grading_label, count(*) as volume,
                       round((percentile_cont(0.5) within group (order by price))::numeric)::bigint as median
                from recent
                group by variant_id, language, version, print_type, card_id, card_name, thumbnail_url, game_code,
                         card_condition, grading_company, grading_grade, grading_label
                order by volume desc, variant_id, card_condition, grading_company, grading_grade, grading_label
                limit :limit offset :offset
                """, parameters(game, page, size).addValue("since", Timestamp.from(clock.instant().minus(Duration.ofDays(30)))),
                (rs, index) -> new Ranking(card(rs), segment(rs), rs.getLong("volume"), rs.getLong("median")));
        return Slice.of(rows, page, size);
    }

    private static MapSqlParameterSource parameters(GameCode game, int page, int size) {
        return new MapSqlParameterSource("game", game == null ? null : game.name())
                .addValue("limit", size + 1).addValue("offset", (long) page * size);
    }

    private static CardLink card(ResultSet rs) throws SQLException {
        return new CardLink(rs.getObject("card_id", UUID.class), rs.getString("card_name"),
                rs.getObject("variant_id", UUID.class), GameCode.valueOf(rs.getString("game_code")),
                rs.getString("language"), rs.getString("version"), rs.getString("print_type"), rs.getString("thumbnail_url"));
    }

    private static Segment segment(ResultSet rs) throws SQLException {
        return new Segment(rs.getString("card_condition"), rs.getString("grading_company"),
                rs.getString("grading_grade"), rs.getString("grading_label"));
    }
}
