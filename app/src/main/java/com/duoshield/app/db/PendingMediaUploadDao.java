package com.duoshield.app.db;

import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;

import com.duoshield.app.models.PendingMediaUpload;

import java.util.List;

@Dao
public interface PendingMediaUploadDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    void insert(PendingMediaUpload upload);

    @Query("SELECT * FROM pending_media_uploads WHERE attemptCount < 8 AND nextAttemptAt <= :now ORDER BY createdAt ASC LIMIT :limit")
    List<PendingMediaUpload> getReady(long now, int limit);

    @Query("UPDATE pending_media_uploads SET attemptCount = :attempts, nextAttemptAt = :nextAt, lastError = :error WHERE id = :id")
    void recordFailure(String id, int attempts, long nextAt, String error);

    @Query("UPDATE pending_media_uploads SET multipartUploadId = :uploadId, completedPartsJson = :partsJson WHERE id = :id")
    void updateMultipartCheckpoint(String id, String uploadId, String partsJson);

    @Query("UPDATE pending_media_uploads SET albumItemsJson = :albumItemsJson, multipartUploadId = NULL, completedPartsJson = NULL WHERE id = :id")
    void updateAlbumItemsJson(String id, String albumItemsJson);

    @Query("UPDATE pending_media_uploads SET attemptCount = 0, nextAttemptAt = :now, lastError = NULL WHERE id = :id")
    void resetForRetry(String id, long now);

    @Query("DELETE FROM pending_media_uploads WHERE id = :id")
    void delete(String id);

    @Query("SELECT * FROM pending_media_uploads WHERE id = :id LIMIT 1")
    PendingMediaUpload getById(String id);

    @Query("SELECT COUNT(*) FROM pending_media_uploads")
    int count();

    @Query("SELECT COUNT(*) FROM pending_media_uploads WHERE conversationId = :conversationId")
    int countForConversation(String conversationId);
}
