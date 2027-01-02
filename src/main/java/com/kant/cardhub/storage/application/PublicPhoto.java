package com.kant.cardhub.storage.application;

import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import javax.imageio.ImageIO;
import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;

/** Re-encode decoded images without metadata. For WebP keep only pixel and animation chunks. */
public final class PublicPhoto {
    private PublicPhoto() {}

    public static byte[] sanitize(String type, byte[] bytes) {
        try {
            if (type.equals("image/webp")) return webp(bytes);
            var image=ImageIO.read(new ByteArrayInputStream(bytes));
            var output=new ByteArrayOutputStream();
            if (image!=null && ImageIO.write(image,type.equals("image/png")?"png":"jpeg",output)
                    && output.size()<=UploadService.MAX_FILE_SIZE) return output.toByteArray();
        } catch (IOException | RuntimeException malformed) {
            // Do not fall back to publishing the original upload.
        }
        throw new BusinessException(ErrorCode.VALIDATION_ERROR,"공개용 사진을 만들 수 없습니다.");
    }

    private static byte[] webp(byte[] bytes) {
        var input=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        var output=new ByteArrayOutputStream();
        output.write(bytes,0,12);
        input.position(12);
        boolean image=false;
        while (input.hasRemaining()) {
            int at=input.position();
            String chunk=new String(bytes,at,4,StandardCharsets.US_ASCII);
            int size=input.getInt(at+4);
            if (size<0 || size>input.remaining()-8) throw new IllegalArgumentException();
            int end=at+8+size+(size&1);
            input.position(end);
            switch (chunk) {
                case "VP8X" -> {
                    if(size!=10) throw new IllegalArgumentException();
                    output.write(bytes,at,8);
                    output.write(bytes[at+8] & ~0x0c);
                    output.write(bytes,at+9,9);
                }
                case "ANIM","ALPH","ICCP" -> output.write(bytes,at,end-at);
                case "VP8 ","VP8L","ANMF" -> {
                    if(size==0) throw new IllegalArgumentException();
                    output.write(bytes,at,end-at);
                    image=true;
                }
                default -> { /* EXIF, XMP and unknown ancillary chunks are private. */ }
            }
        }
        if (!image) throw new IllegalArgumentException();
        var result=output.toByteArray();
        ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN).putInt(4,result.length-8);
        return result;
    }
}
