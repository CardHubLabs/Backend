package com.kant.cardhub.market.reference;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.slf4j.LoggerFactory;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.sql.Timestamp;
import java.util.HashMap;
import java.util.Map;

@Component
@ConditionalOnProperty(name="cardhub.worker.enabled",havingValue="true")
public class EcbRateWorker {
    private final JdbcTemplate jdbc;private final Clock clock;private final String url;
    private org.springframework.transaction.support.TransactionTemplate transactions;
    @org.springframework.beans.factory.annotation.Autowired
    public void setTransactions(org.springframework.transaction.PlatformTransactionManager manager){transactions=new org.springframework.transaction.support.TransactionTemplate(manager);}
    public EcbRateWorker(JdbcTemplate jdbc,Clock clock,@Value("${cardhub.market.fx-url:https://www.ecb.europa.eu/stats/eurofxref/eurofxref-daily.xml}") String url){this.jdbc=jdbc;this.clock=clock;this.url=url;}
    @Scheduled(initialDelay=90000,fixedDelay=3600000)
    public void refresh() {
        try {
            Integer fresh=jdbc.queryForObject("SELECT count(*) FROM fx_rates WHERE fetched_at>?",Integer.class,Timestamp.from(clock.instant().minus(Duration.ofDays(1))));
            if(fresh!=null&&fresh>=2)return;
            var request=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15)).header("User-Agent","CardHub rates/1.0").GET().build();
            var response=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build().send(request,HttpResponse.BodyHandlers.ofByteArray());
            if(response.statusCode()!=200)throw new IllegalStateException("ECB HTTP "+response.statusCode());
            save(response.body());
        } catch(InterruptedException e){Thread.currentThread().interrupt();}
        catch(Exception e){LoggerFactory.getLogger(getClass()).warn("ECB reference rate refresh failed; retaining last rates",e);}
    }
    public void save(byte[] xml) throws Exception {
        var factory=DocumentBuilderFactory.newInstance();factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities",false);factory.setFeature("http://xml.org/sax/features/external-parameter-entities",false);
        var doc=factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml));var nodes=doc.getElementsByTagName("Cube");
        Map<String,BigDecimal> rates=new HashMap<>();LocalDate date=null;
        for(int i=0;i<nodes.getLength();i++){var attrs=nodes.item(i).getAttributes();
            if(attrs.getNamedItem("time")!=null)date=LocalDate.parse(attrs.getNamedItem("time").getNodeValue());
            if(attrs.getNamedItem("currency")!=null)rates.put(attrs.getNamedItem("currency").getNodeValue(),new BigDecimal(attrs.getNamedItem("rate").getNodeValue()));}
        if(date==null||!rates.containsKey("KRW")||!rates.containsKey("USD")||rates.get("USD").signum()<=0||rates.get("KRW").signum()<=0)throw new IllegalArgumentException("Incomplete ECB rates");
        LocalDate rateDate=date;
        Runnable persist=()->{for(String currency:java.util.List.of("EUR","USD")){
            BigDecimal krw=currency.equals("EUR")?rates.get("KRW"):rates.get("KRW").divide(rates.get("USD"),10,RoundingMode.HALF_UP);
            jdbc.update("INSERT INTO fx_rates(currency,krw_rate,rate_date,fetched_at) VALUES(?,?,?,?) ON CONFLICT(currency) DO UPDATE SET krw_rate=EXCLUDED.krw_rate,rate_date=EXCLUDED.rate_date,fetched_at=EXCLUDED.fetched_at WHERE fx_rates.rate_date<=EXCLUDED.rate_date",currency,krw,rateDate,Timestamp.from(clock.instant()));
        }};
        if(transactions!=null)transactions.executeWithoutResult(status->persist.run());else persist.run();
    }
}
