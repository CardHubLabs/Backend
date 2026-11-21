package com.kant.cardhub.market.reference;

import tools.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;

/** Only explicitly identified products and matching printing buckets are usable quotes. */
public final class ExternalPriceMapping {
    private ExternalPriceMapping() {}
    public static void pokemon(ReferencePriceStore store,UUID variant,JsonNode printing,String finish,boolean uniqueProductFinish,boolean foilBucketUnambiguous) {
        store.attempted("TCGPLAYER"); store.attempted("CARDMARKET");
        JsonNode pricing=printing.path("pricing"), ids=printing.path("thirdParty");
        JsonNode tcg=pricing.path("tcgplayer");
        String bucket=switch(finish){case "NORMAL"->"normal";case "HOLO"->"holofoil";case "REVERSE_HOLO"->"reverse-holofoil";default->null;};
        // Flags alone cannot identify edition+finish. Detailed stamps are retained but not used to invent prices.
        if(bucket!=null && !printing.hasNonNull("stamps") && !printing.hasNonNull("subtype")) {
            JsonNode price=tcg.path(bucket);
            if(price.isMissingNode() && finish.equals("HOLO")) price=tcg.path("holo");
            String product=ids.path("tcgplayer").asText("");
            if("USD".equals(tcg.path("unit").asText())&&!product.isEmpty()&&product.equals(price.path("productId").asText("")))
                store.put(variant,"TCGPLAYER","USD","MARKET",product,decimal(price.get("marketPrice")),instant(tcg.get("updated")));
        }
        JsonNode cm=pricing.path("cardmarket");
        String product=ids.path("cardmarket").asText("");
        if("EUR".equals(cm.path("unit").asText())&&!product.isEmpty()&&product.equals(cm.path("idProduct").asText(""))&&bucket!=null && (finish.equals("NORMAL")||uniqueProductFinish||foilBucketUnambiguous)) {
            String field=finish.equals("NORMAL")||uniqueProductFinish?"trend":"trend-holo";
            store.put(variant,"CARDMARKET","EUR","TREND",product,decimal(cm.get(field)),instant(cm.get("updated")));
        }
    }
    public static BigDecimal decimal(JsonNode node) {return node!=null&&node.isNumber()?node.decimalValue():null;}
    public static Instant instant(JsonNode node) {
        if(node==null||node.isNull())return null;
        try {if(node.isNumber())return Instant.ofEpochMilli(node.asLong());return Instant.parse(node.asText());}
        catch(RuntimeException e){try{return LocalDate.parse(node.asText()).atStartOfDay().toInstant(ZoneOffset.UTC);}catch(RuntimeException ignored){return null;}}
    }
}
