package com.kant.cardhub.storage.application;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import javax.imageio.ImageIO;

public final class PhotoValidation {
    private PhotoValidation() {}

    public static boolean validImage(String type,byte[] bytes) {
        try (var stream=new javax.imageio.stream.MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers=ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) return false;
            var reader=readers.next();
            try {
                reader.setInput(stream);
                if (!type.equalsIgnoreCase("image/"+reader.getFormatName()) ||
                        (long)reader.getWidth(0)*reader.getHeight(0)>40_000_000) return false;
                var params=reader.getDefaultReadParam();
                params.setSourceSubsampling(8,8,0,0);
                return reader.read(0,params)!=null;
            } finally { reader.dispose(); }
        } catch (IOException | RuntimeException badImage) { return false; }
    }
}
