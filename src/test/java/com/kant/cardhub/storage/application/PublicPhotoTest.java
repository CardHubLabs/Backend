package com.kant.cardhub.storage.application;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class PublicPhotoTest {
    @Test
    void publishedJpegHasNoLocationData() throws Exception {
        var raw=new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(7,4,BufferedImage.TYPE_INT_RGB),"jpeg",raw);
        var tagged=new ByteArrayOutputStream();
        var metadata="Exif\0\0GPS_PRIVATE".getBytes(StandardCharsets.US_ASCII);
        tagged.write(raw.toByteArray(),0,2);
        tagged.write(new byte[]{-1,-31,0,(byte)(metadata.length+2)});
        tagged.write(metadata);
        tagged.write(raw.toByteArray(),2,raw.size()-2);
        var safe=PublicPhoto.sanitize("image/jpeg",tagged.toByteArray());
        assertThat(new String(safe,StandardCharsets.ISO_8859_1)).doesNotContain("GPS_PRIVATE");
        assertThat(ImageIO.read(new ByteArrayInputStream(safe)).getWidth()).isEqualTo(7);
    }
}
