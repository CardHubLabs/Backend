package com.kant.cardhub.catalog.sync;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Identifies printings conservatively: ambiguity is retained for operator review. */
public final class OnePieceSnapshot {
    private OnePieceSnapshot() {}
    public record Printing(String key, String setCode, String setName, String number, String name,
                           String imageId, String image, String rarity, String effect, String attributes,
                           String versionType, String printType, String payload) {}
    public record Review(String key, String reason, String payload) {}
    public record Prepared(List<Printing> printings, List<Review> reviews) {}

    public static Prepared prepare(OnePieceSourceClient.Snapshot snapshot, ObjectMapper mapper) {
        Map<String, Printing> unique = new LinkedHashMap<>();
        Map<String, Boolean> conflicts = new LinkedHashMap<>();
        List<Review> reviews = new ArrayList<>();
        for (var source : snapshot.rows()) {
            JsonNode row = source.data();
            String number = text(row, "card_set_id");
            String imageId = text(row, "card_image_id");
            String name = text(row, "card_name");
            String payload = row.toString();
            if ((number == null && !source.category().equals("don")) || imageId == null || name == null || (number != null && number.length() > 50) || imageId.length() > 255
                    || name.length() > 200 || source.setCode().length() > 50 || source.setName().length() > 150) {
                reviews.add(new Review(null, "Missing or invalid card number, image ID, name or set", payload));
                continue;
            }
            String key = source.category() + ":" + source.setCode() + ":" + (number == null ? "" : number) + ":" + imageId;
            // Preserve source identity even where the publisher supplied an image ID as the card number.
            if(number!=null && number.matches("P-(029_r1|030_r1|041_r1|061_r1|05[789]_p1|060_p1)"))
                number=number.substring(0,5);
            if ("OP05-067".equals(number) && "OP09-051_p2".equals(imageId)) {
                if(!"OP-09".equals(source.setCode()) || !name.startsWith("Buggy")) {
                    reviews.add(new Review(imageId,"Mismatched OP09-051 card number",payload));
                    continue;
                }
                number="OP09-051";
            }
            if (key.length() > 500) {
                reviews.add(new Review(null, "Source key exceeds limit", payload));
                continue;
            }
            String image = text(row, "card_image");
            String rarity = text(row, "rarity");
            if ((image != null && image.length() > 1000) || (rarity != null && rarity.length() > 100)) {
                reviews.add(new Review(key, "Image URL or rarity exceeds limit", payload));
                continue;
            }
            String normalized = name.toLowerCase(Locale.ROOT);
            String version = normalized.contains("manga") ? "MANGA"
                    : source.category().equals("promo") ? "PROMO"
                    : normalized.contains("parallel") || imageId.matches("(?i).*_(p|pr)[0-9]+.*") ? "PARALLEL"
                    : number != null && imageId.equalsIgnoreCase(number) ? "NORMAL" : "UNKNOWN";
            String print = normalized.matches(".*\\b(holo|foil)\\b.*") ? "HOLO" : "UNKNOWN";
            ObjectNode attributes = mapper.createObjectNode();
            for (String field : List.of("date_scraped", "don_id", "optcg_don_name", "card_color","card_cost","card_type","set_id", "set_name")) {
                JsonNode value = row.get(field);
                if ((value==null || value.isNull()) && field.startsWith("card_")) value=row.get(field.substring(5));
                if (value != null && !value.isNull()) attributes.set(field, value);
            }
            if (normalized.matches(".*\\bsp\\b.*") || normalized.contains("special rare"))
                attributes.put("special",true);
            if (normalized.contains("reprint")) attributes.put("reprint",true);
            Printing current = new Printing(key, source.setCode(), source.setName(), number, name, imageId,
                    image, rarity, null, attributes.toString(), version, print, payload);
            Printing previous = unique.putIfAbsent(key, current);
            if (previous != null && (!previous.name().equals(current.name()) || !equal(previous.image(), current.image()))) {
                conflicts.put(key, true);
                reviews.add(new Review(key, "Conflicting records share a source identifier", previous.payload()));
                reviews.add(new Review(key, "Conflicting records share a source identifier", current.payload()));
            }
        }
        conflicts.keySet().forEach(unique::remove);
        List<Printing> printings = new ArrayList<>(unique.values());
        printings.sort(Comparator.comparingInt(p -> p.versionType().equals("NORMAL") ? 0 : 1));
        return new Prepared(List.copyOf(printings), List.copyOf(reviews));
    }
    private static boolean equal(Object a, Object b) { return java.util.Objects.equals(a, b); }
    private static String text(JsonNode row, String field) {
        JsonNode node = row.get(field);
        if (node == null || node.isNull() || !node.isValueNode()) return null;
        String value = node.asText("").trim();
        return value.isEmpty() ? null : value;
    }
}
