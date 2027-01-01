package com.kant.cardhub.common.security;

import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/** Only applied to public text. Private reports may quote prohibited content. */
public final class PublicContent {
    private static final Pattern SEPARATORS=Pattern.compile("[\\p{Cf}\\p{Z}\\p{P}\\s]+");
    private static final Pattern UNSAFE=Pattern.compile("찾아가서죽이|죽여버리겠다|아동성착취|불법촬영물판매|마약판매|killyourself");
    private PublicContent() {}

    public static void check(String text) {
        if(text==null) return;
        String compact=SEPARATORS.matcher(Normalizer.normalize(text,Normalizer.Form.NFKC)).replaceAll("");
        if(UNSAFE.matcher(compact.toLowerCase(Locale.ROOT)).find())
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,"공개할 수 없는 표현이 포함되어 있습니다.");
    }
}
