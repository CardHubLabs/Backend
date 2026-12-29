package com.kant.cardhub.listing.domain;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import java.util.Map;
import java.util.Set;

/** Seller-supplied grading information; this is not an authentication result. */
@Embeddable
@lombok.EqualsAndHashCode
public class Grading {
    private static final Set<String> HALF_STEPS = Set.of("10","9.5","9","8.5","8","7.5","7","6.5","6","5.5",
            "5","4.5","4","3.5","3","2.5","2","1.5","1");
    private static final Map<String, Set<String>> SCALES = Map.of(
        "PSA", Set.of("10","9","8.5","8","7.5","7","6.5","6","5.5","5","4.5","4","3.5","3","2.5","2","1.5","1","AUTH"),
        "BGS", HALF_STEPS, "CGC", HALF_STEPS, "SGC", HALF_STEPS);
    @Column(name="grading_company", length=10) private String company;
    @Column(name="grading_grade", length=10) private String grade;
    @Column(name="grading_label", length=50) private String label;
    @Column(name="grading_cert_number", length=30) private String certNumber;
    protected Grading() {}
    @JsonCreator
    public Grading(@JsonProperty("company") String company, @JsonProperty("grade") String grade,
                   @JsonProperty("label") String label, @JsonProperty("certNumber") String certNumber) {
        this.company=clean(company); this.grade=clean(grade); this.label=canonicalLabel(company,label);
        this.certNumber=clean(certNumber);
        if (this.certNumber!=null && this.certNumber.startsWith("#")) this.certNumber=clean(this.certNumber.substring(1));
        validateGrade(this.company,this.grade);
        if (this.label!=null && this.label.length()>50) throw new IllegalArgumentException("감정 라벨은 50자 이하입니다.");
        if (("PSA".equals(this.company) && this.certNumber==null) || (this.certNumber!=null && !this.certNumber.matches("[0-9]{6,10}")))
            throw new IllegalArgumentException("감정 인증번호는 6~10자리 숫자여야 합니다. PSA는 인증번호가 필수입니다.");
    }
    public static String canonicalLabel(String company,String input) {
        String text=clean(input);
        if(text==null) return null;
        text=text.replaceAll("\\s+"," ");
        String words=text.toUpperCase(java.util.Locale.ROOT).replaceAll("젬\\s*민트","GEM MINT")
                .replace("민트","MINT").replace("프리스틴","PRISTINE").replaceAll("블랙\\s*라벨","BLACK LABEL");
        String names=java.util.Arrays.stream(words.split("[\\s/+-]+"))
                .filter(w->!w.matches("PSA|BGS|BECKETT|CGC|SGC|10|[1-9](\\.5)?|GEM|GM|MT|MINT|NM|NEAR|EX|EXCELLENT|VG|VERY|GOOD|GD|FAIR|FR|POOR|PR|AUTH|AUTHENTIC|ALTERED"))
                .collect(java.util.stream.Collectors.joining(" "));
        if(names.isBlank()) return null;
        if(names.matches("BLACK( (LABEL|PRISTINE))*")) return "Black Label";
        if(names.matches("PRISTINE( PRISTINE)*")) return "CGC".equals(company)||"SGC".equals(company)?"Pristine":null;
        return text;
    }
    public String getCompany(){return company;} public String getGrade(){return grade;}
    public String getLabel(){return label;} public String getCertNumber(){return certNumber;}
    public static void validateGrade(String company,String grade) {
        if(!SCALES.getOrDefault(company==null?"":company,Set.of()).contains(grade==null?"":grade)) throw new IllegalArgumentException("감정사와 등급을 확인해 주세요.");
    }
    public static void validate(CardCondition condition, Grading grading) {
        if ((condition==null)==(grading==null)) throw new IllegalArgumentException("일반 카드 상태 또는 감정 정보 중 하나를 입력해 주세요.");
    }
    private static String clean(String s){return s==null||s.isBlank()?null:s.trim();}
}
