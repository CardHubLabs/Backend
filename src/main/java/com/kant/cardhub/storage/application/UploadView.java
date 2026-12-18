package com.kant.cardhub.storage.application;

import java.time.Instant;
import java.util.UUID;

public final class UploadView {
    private UploadView() {
    }

    public record Presigned(
            UUID uploadSessionId,
            String storageKey,
            String uploadUrl,
            Instant expiresAt
    ) {}

    public record Completed(UUID uploadSessionId, String storageKey, String publicUrl, String thumbnailUrl) {
        public Completed(UUID id,String key,String url){this(id,key,url,url);}
    }

    public record Attachment(UUID uploadSessionId, String storageKey, String publicUrl,String thumbnailStorageKey) {
        public Attachment(UUID id,String key,String url){this(id,key,url,null);}
    }
}
