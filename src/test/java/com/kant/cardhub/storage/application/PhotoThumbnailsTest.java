package com.kant.cardhub.storage.application;

import com.kant.cardhub.storage.infrastructure.LocalObjectStorageAdapter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.*;
import java.time.Instant;
import static org.assertj.core.api.Assertions.*;

class PhotoThumbnailsTest {
    @Test void preservesOriginalAndProducesSmallerDisplayImage() throws Exception {
        var storage=new LocalObjectStorageAdapter();var bytes=new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(800,1200,BufferedImage.TYPE_INT_RGB),"png",bytes);
        byte[] original=bytes.toByteArray();
        storage.presignUpload("photo.png","image/png",original.length,Instant.now().plusSeconds(60));storage.put("photo.png","image/png",original);
        var service=new PhotoThumbnails(storage,new SimpleMeterRegistry());
        String key=service.create("photo.png");
        assertThat(key).isEqualTo("photo.png.thumb.jpg");
        assertThat(storage.read("photo.png")).isEqualTo(original);
        var thumbnail=ImageIO.read(new ByteArrayInputStream(storage.read(key)));
        assertThat(thumbnail.getHeight()).isEqualTo(320);
        assertThat(thumbnail.getWidth()).isLessThan(320);
    }
}
