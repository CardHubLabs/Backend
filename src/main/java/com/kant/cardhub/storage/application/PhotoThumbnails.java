package com.kant.cardhub.storage.application;

import org.springframework.stereotype.Service;
import io.micrometer.core.instrument.MeterRegistry;
import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;

/** Originals are retained; unsupported decoders use the original as the display fallback. */
@Service
public class PhotoThumbnails {
    private final ObjectStoragePort storage;private final MeterRegistry metrics;
    public PhotoThumbnails(ObjectStoragePort storage,MeterRegistry metrics){this.storage=storage;this.metrics=metrics;}
    public String create(String key) {
        try {
            byte[] bytes=storage.read(key);if(bytes==null||bytes.length>UploadService.MAX_FILE_SIZE)return null;
            metrics.counter("cardhub.photos.original_bytes").increment(bytes.length);
            try(var stream=ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
                var readers=ImageIO.getImageReaders(stream);if(!readers.hasNext())return null;
                var reader=readers.next();
                try {
                    reader.setInput(stream);int width=reader.getWidth(0),height=reader.getHeight(0);
                    if(width<=0||height<=0||(long)width*height>40_000_000)return null;
                    double scale=Math.min(1.0,320.0/Math.max(width,height));
                    var params=reader.getDefaultReadParam();
                    int subsampling=Math.max(1,Math.max(width,height)/640);
                    params.setSourceSubsampling(subsampling,subsampling,0,0);
                    BufferedImage image=reader.read(0,params),small=new BufferedImage(Math.max(1,(int)(width*scale)),Math.max(1,(int)(height*scale)),BufferedImage.TYPE_INT_RGB);
                    Graphics2D g=small.createGraphics();g.setColor(Color.WHITE);g.fillRect(0,0,small.getWidth(),small.getHeight());
                    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,RenderingHints.VALUE_INTERPOLATION_BICUBIC);g.drawImage(image,0,0,small.getWidth(),small.getHeight(),null);g.dispose();
                    var out=new ByteArrayOutputStream();if(!ImageIO.write(small,"jpg",out))return null;
                    String thumbnail=key+".thumb.jpg";storage.write(thumbnail,"image/jpeg",out.toByteArray());
                    metrics.counter("cardhub.photos.thumbnail_bytes").increment(out.size());return thumbnail;
                } finally {reader.dispose();}
            }
        } catch(Exception e){org.slf4j.LoggerFactory.getLogger(getClass()).warn("Photo thumbnail generation failed for {}",key,e);return null;}
    }
}
