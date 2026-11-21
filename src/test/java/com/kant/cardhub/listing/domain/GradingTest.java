package com.kant.cardhub.listing.domain;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
class GradingTest {
 @Test void validatesCompanyScaleCertificateAndExclusiveRawCondition(){
  var psa=new Grading("PSA","10",null," #12345678 ");assertThat(psa.getCertNumber()).isEqualTo("12345678");
  assertThatThrownBy(()->new Grading("PSA","9.5",null,"12345678")).isInstanceOf(IllegalArgumentException.class);
  assertThatThrownBy(()->new Grading("PSA","10",null,null)).isInstanceOf(IllegalArgumentException.class);
  assertThatThrownBy(()->Grading.validate(CardCondition.MINT,psa)).isInstanceOf(IllegalArgumentException.class);
  assertThatThrownBy(()->Grading.validate(null,null)).isInstanceOf(IllegalArgumentException.class);
  Grading.validate(null,psa);Grading.validate(CardCondition.NEAR_MINT,null);
 }
}
