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
            String candidate=legacyName(set,number);
            if(candidate==null) return null;
            String species=name.replaceFirst("(?i)\\s*(ex|V|VSTAR|VMAX|GX)$","");
            String ko=NAMES.get("SPECIES_JA\t"+species.toLowerCase(Locale.ROOT));
            return ko!=null && (candidate.equals(ko)||candidate.startsWith(ko+" ")) ? printedCase(name,candidate) : null;
        }
        return "EN".equals(language) ? printedCase(name,NAMES.get("EN\t" + (id + "|" + name).toLowerCase(Locale.ROOT))) : null;
    }

    private static String legacyName(String set,String number) {
        return set==null || number==null ? null : NAMES.get("JA\t"+set.toLowerCase(Locale.ROOT)+"-"+number.replaceFirst("^0+(?!$)", ""));
    }
    private static String printedCase(String original,String ko) {
        if(ko==null) return null;
        return original.endsWith(" EX") ? ko.replaceFirst("(?i) ex$"," EX") : ko;
    }

    static String verifiedEnglishName(String name,String illustrator) {
        if (name==null || illustrator==null) return null;
        String printed=NAMES.get("CARD\t"+name.toLowerCase(Locale.ROOT));
        String credit=illustrator.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]","");
        return printed!=null && !credit.isEmpty() && NAMES.containsKey("CREDIT\t"+credit+"|"+printed.toLowerCase(Locale.ROOT))
                ? printedCase(name,printed) : null;
    }

    static String rarity(String language,String id) {
        return "EN".equals(language) ? NAMES.get("RARITY\t"+id.toLowerCase(Locale.ROOT)) : null;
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
        var missing=db.query("""
            select c.id,t.source_id from tcgdex_cards t join cards c on c.id=t.card_id
            where t.language='EN' and c.rarity is null
            """,(rs,n)->new Object[]{rarity("EN",rs.getString(2)),rs.getObject(1)});
        db.batchUpdate("update cards set rarity=? where id=? and rarity is null",
                missing.stream().filter(row->row[0]!=null).toList());
        var entries = db.query("""
            SELECT c.id,c.name_ko,c.card_number,c.name_en,c.name_ja,t.language,t.set_source_id,t.source_id,
                   EXISTS(SELECT 1 FROM catalog_source_variants m JOIN card_variants v ON m.variant_id=v.id
                          WHERE m.source='OPTCG' AND v.card_id=c.id) AS optcg
            FROM cards c LEFT JOIN tcgdex_cards t ON t.card_id=c.id
            WHERE c.name_ko IS NULL OR t.language='JA' OR c.name_en LIKE '% EX'
            """, (rs,n) -> {
                String number = rs.getString("card_number");
                String name = rs.getBoolean("optcg") ? onePiece(number)
                    : pokemon(rs.getString("language"), rs.getString("set_source_id"), number,
                            rs.getString("source_id"), Objects.toString(rs.getString("name_en"),rs.getString("name_ja")));
                String old=rs.getString("name_ko");
                String legacy="JA".equals(rs.getString("language")) ? legacyName(rs.getString("set_source_id"),number)
                        : name==null ? null : name.replaceFirst(" EX$"," ex");
                return old!=null && !old.equals(legacy) || Objects.equals(old,name) ? null :
                        new Object[]{name, rs.getObject("id"),old};
            });
        db.batchUpdate("UPDATE cards SET name_ko=? WHERE id=? AND name_ko IS NOT DISTINCT FROM ?",
                entries.stream().filter(Objects::nonNull).toList());
    }
}
