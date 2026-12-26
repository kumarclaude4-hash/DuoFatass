package com.duoshield.app.models;

import androidx.annotation.NonNull;
import androidx.room.Entity;
import androidx.room.Index;
import androidx.room.PrimaryKey;

/**
 * Durable background-upload queue entry for already-encrypted media staged on disk.
 *
 * <p>Security invariant: {@link #localEncPath} MUST point exclusively to an AES-256-GCM
 * ciphertext file (either single-shot or chunked v2) inside the app's private cache
 * staging directory. Plaintext media is never persisted for background upload.
 *
 * <p>This table lives inside the SQLCipher-encrypted {@code duoshield_db} database so
 * {@link #mediaKey} and {@link #caption} are protected at rest and Signal-sealed before
 * any Firestore write occurs.
 */
@Entity(tableName = "pending_media_uploads", indices = {@Index(value = "nextAttemptAt")})
public class PendingMediaUpload {
    @PrimaryKey
    @NonNull
    public String id;
    public String conversationId;
    public String partnerUid;
    public String senderUid;
    public String mediaType;
    public String mimeType;
    public String objectKey;
    public String localEncPath;
    public String mediaKey;
    public String sealedThumb;
    public String caption;
    public boolean chunked;
    public long expiresAt;
    public long createdAt;
    public int attemptCount;
    public long nextAttemptAt;
    public String lastError;
    public String waveformJson;
    public int durationMs;
    public boolean isGroup;
    public String multipartUploadId;
    public String completedPartsJson;
    public String albumItemsJson;

    public PendingMediaUpload(@NonNull String id, String conversationId, String partnerUid,
                              String senderUid, String mediaType, String mimeType,
                              String objectKey, String localEncPath, String mediaKey,
                              String sealedThumb, String caption, boolean chunked,
                              long expiresAt, long createdAt) {
        this.id = id;
        this.conversationId = conversationId;
        this.partnerUid = partnerUid;
        this.senderUid = senderUid;
        this.mediaType = mediaType;
        this.mimeType = mimeType;
        this.objectKey = objectKey;
        this.localEncPath = localEncPath;
        this.mediaKey = mediaKey;
        this.sealedThumb = sealedThumb;
        this.caption = caption;
        this.chunked = chunked;
        this.expiresAt = expiresAt;
        this.createdAt = createdAt;
        this.nextAttemptAt = createdAt;
    }

    public void setVoiceMetadata(String waveformJson, int durationMs) {
        this.waveformJson = waveformJson;
        this.durationMs = durationMs;
    }
}
