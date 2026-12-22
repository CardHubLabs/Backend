package com.kant.cardhub.catalog.sync;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

@Component
@ConditionalOnProperty(name="cardhub.worker.enabled",havingValue="true")
public class CatalogNames implements ApplicationRunner {
    private static final Map<String, String> NAMES = load();
    private final JdbcTemplate db;

    public CatalogNames(JdbcTemplate db) { this.db = db; }

    private static Map<String, String> load() {
        Map<String,String> names = new HashMap<>();
        try (var reader = new BufferedReader(new InputStreamReader(Objects.requireNonNull(
                CatalogNames.class.getResourceAsStream("/catalog-names.tsv")), StandardCharsets.UTF_8))) {
            reader.lines().forEach(line -> {
                int split = line.lastIndexOf('\t');
                names.put(line.substring(0, split), line.substring(split + 1));
            });
        } catch (IOException e) { throw new UncheckedIOException(e); }
        return Map.copyOf(names);
    }

    public static String onePiece(String number) {
        return number == null ? null : NAMES.get("OP\t" + number.toLowerCase(Locale.ROOT));
    }

    public static String pokemon(String language, String set, String number, String id, String name) {
        if (id == null || set == null || number == null || name == null) return null;
        if ("JA".equals(language) && number.matches("[0-9]+")) {
            return NAMES.get("JA\t" + set.toLowerCase(Locale.ROOT) + "-" + number.replaceFirst("^0+(?!$)", ""));
        }
        return "EN".equals(language) ? NAMES.get("EN\t" + (id + "|" + name).toLowerCase(Locale.ROOT)) : null;
    }

    /** Only search aliases are translated. They never populate the official display name. */
    public static String search(String game, String query) {
        String key = query.toLowerCase(Locale.ROOT).replaceAll("[\\s.·・]", "");
        String exact = NAMES.get(game + "\t" + key);
        if (exact != null) return exact;
        var words = new StringJoiner(" ");
        var pieces = java.util.regex.Pattern.compile("[가-힣ぁ-ヿ]+|[^가-힣ぁ-ヿ\\s]+").matcher(query);
        while (pieces.find()) {
            String term = pieces.group();
            words.add(NAMES.getOrDefault(game + "\t" + term, term));
        }
        return words.toString();
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        var entries = db.query("""
            SELECT c.id,c.card_number,c.name_en,c.name_ja,t.language,t.set_source_id,t.source_id,
                   EXISTS(SELECT 1 FROM catalog_source_variants m JOIN card_variants v ON m.variant_id=v.id
                          WHERE m.source='OPTCG' AND v.card_id=c.id) AS optcg
            FROM cards c LEFT JOIN tcgdex_cards t ON t.card_id=c.id
            WHERE c.name_ko IS NULL
            """, (rs,n) -> {
                String number = rs.getString("card_number");
                String name = rs.getBoolean("optcg") ? onePiece(number)
                    : pokemon(rs.getString("language"), rs.getString("set_source_id"), number,
                            rs.getString("source_id"), Objects.toString(rs.getString("name_en"),rs.getString("name_ja")));
                return new Object[]{name, rs.getObject("id")};
            });
        db.batchUpdate("UPDATE cards SET name_ko=? WHERE id=? AND name_ko IS NULL",
                entries.stream().filter(e -> e[0]!=null).toList());
    }
}
