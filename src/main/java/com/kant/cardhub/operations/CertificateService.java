package com.kant.cardhub.operations;

import com.kant.cardhub.listing.domain.Grading;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class CertificateService {
    private final JdbcTemplate db;
    private final boolean enabled;
    @org.springframework.beans.factory.annotation.Autowired
    public CertificateService(JdbcTemplate db,@Value("${PSA_API_TOKEN:}") String token,
                              @Value("${PSA_LOOKUP_ENABLED:}") String configured) {
        this(db,Boolean.parseBoolean(configured)?"enabled":token);
    }
    CertificateService(JdbcTemplate db,String token) {
        this.db=db;
        this.enabled=!token.isBlank();
    }
    public record Record(String certNumber,String cardName,String setName,String year,String grade,String itemStatus) {}
    public record Verification(String status,Instant checkedAt,String lookupUrl,Record record,
                               Map<String,String> images,List<String> mismatch) {}

    public Verification listing(UUID id,Grading grading) {
        if(grading==null || grading.getCertNumber()==null) return null;
        return lookup(id,grading.getCompany(),grading.getCertNumber());
    }

    public Verification lookup(UUID listing,String company,String cert) {
        if(!cert.matches("[0-9]{6,10}")) throw new IllegalArgumentException("인증번호를 확인해 주세요.");
        if(!"PSA".equals(company)) return new Verification("UNSUPPORTED",null,null,null,null,List.of());
        String url="https://www.psacard.com/cert/"+cert+"/psa";
        var unavailable=new Verification("UNAVAILABLE",null,url,null,null,List.of());
        if(!enabled) return unavailable;
        return db.query("""
            select v.* from psa_comparison v where cert=? and
              ((?::uuid is null and exists(select 1 from available_listings where id=v.listing_id)) or v.listing_id=?)
              order by v.listing_id limit 1
            """,(r,n)->{
                String status=r.getString("result");
                var time=r.getTimestamp("checked_at");
                var problems=new ArrayList<String>();
                if("MISMATCH".equals(status)) {
                    if(r.getBoolean("grade_diff")) problems.add("grade");
                    if(r.getBoolean("name_diff")) problems.add("cardName");
                }
                Record record=Set.of("FOUND","DEACTIVATED").contains(r.getString("state"))?
                        new Record(cert,r.getString("subject"),r.getString("set_name"),r.getString("issue_year"),
                                   r.getString("grade"),r.getString("item_status")):null;
                return new Verification(status,time==null?null:time.toInstant(),url,record,null,problems);
            },cert,listing,listing).stream().findFirst().orElse(unavailable);
    }
}
