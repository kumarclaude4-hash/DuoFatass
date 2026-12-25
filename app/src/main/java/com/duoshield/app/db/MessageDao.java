package com.duoshield.app.db;

import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;
import androidx.room.RawQuery;
import androidx.sqlite.db.SupportSQLiteQuery;
import androidx.room.Update;
import java.util.List;
import com.duoshield.app.models.Message;

@Dao
public interface MessageDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    void insert(Message message);

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    void insertAll(List<Message> messages);

    @Update
    void updateMessage(Message message);

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY timestamp ASC")
    List<Message> getMessages(String conversationId);

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY timestamp DESC LIMIT :limit OFFSET :offset")
    List<Message> getMessagesPage(String conversationId, int limit, int offset);

    @Query("SELECT * FROM messages WHERE id = :messageId LIMIT 1")
    Message getMessageById(String messageId);

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId AND (status = 'pending' OR status = 'failed' OR status IS NULL) AND sender = :myUid")
    List<Message> getUndeliveredMessages(String conversationId, String myUid);

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId AND text LIKE '%' || :query || '%' ORDER BY timestamp DESC")
    List<Message> searchMessages(String conversationId, String query);

    /** Searches only the local decrypted-text FTS5 index. */
    @RawQuery(observedEntities = Message.class)
    List<Message> searchMessagesFts(SupportSQLiteQuery query);

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY timestamp DESC LIMIT :limit")
    List<Message> getLatestMessages(String conversationId, int limit);

    @Query("SELECT * FROM messages WHERE isDeleted = 0 ORDER BY timestamp DESC LIMIT :limit")
    List<Message> getLatestMessagesGlobal(int limit);

    @Query("UPDATE messages SET seen = 1, status = 'read' WHERE conversationId = :conversationId AND sender != :myUid")
    void markAllRead(String conversationId, String myUid);

    @Query("UPDATE messages SET status = :status WHERE id = :messageId")
    void updateStatus(String messageId, String status);

    // Monotonic receipt progression: never downgrades read -> delivered/sent or
    // delivered -> sent, and never overwrites decrypt_failed.
    @Query("UPDATE messages SET status = :status, "
         + "delivered = CASE WHEN :status IN ('delivered', 'read') THEN 1 ELSE delivered END, "
         + "seen = CASE WHEN :status = 'read' THEN 1 ELSE seen END "
         + "WHERE id = :messageId AND (status IS NULL OR status != 'decrypt_failed') "
         + "AND ((:status = 'read' AND status IN ('sent', 'delivered')) "
         + "  OR (:status = 'delivered' AND (status IS NULL OR status IN ('pending', 'uploading', 'sent'))) "
         + "  OR (:status = 'sent' AND (status IS NULL OR status IN ('pending', 'uploading', 'failed'))))")
    void advanceStatus(String messageId, String status);

    @Query("UPDATE messages SET media_items = :mediaItems, status = :status WHERE id = :messageId")
    void updateMediaItemsAndStatus(String messageId, String mediaItems, String status);

    // Used by EditMessageHelper to keep the local Room row in sync after the
    // sender edits a message (so the correct text survives an app restart).
    @Query("UPDATE messages SET text = :text WHERE id = :messageId")
    void updateText(String messageId, String text);

    // F42 fix: persist a full tombstone when a message is deleted-for-everyone.
    // Clears text, mediaUrl, mediaType, and mediaKey; sets isDeleted=1 so the
    // row survives app restart and renders as "⛔ Message deleted" on reload.
    @Query("UPDATE messages SET text = '\u26d4 Message deleted', mediaUrl = NULL, mediaType = NULL, mediaKey = NULL, isDeleted = 1 WHERE id = :messageId")
    void markTombstone(String messageId);

    @Query("UPDATE messages SET starred = :starred WHERE id = :messageId")
    void updateStarred(String messageId, boolean starred);

    // Persists the per-user reactions map (JSON uid -> emoji) so reactions survive an app
    // restart, the same way updateStatus keeps delivery ticks. Pass null to clear.
    @Query("UPDATE messages SET reactions = :json WHERE id = :messageId")
    void updateReactions(String messageId, String json);

    @Query("UPDATE messages SET isDeleted = 1 WHERE id = :messageId")
    void deleteMessage(String messageId);

    @Query("SELECT * FROM messages WHERE isDeleted = 0 ORDER BY timestamp ASC")
    List<Message> getAllActiveMessages();

    @Query("SELECT * FROM messages WHERE isDeleted = 0 AND timestamp > :sinceTs ORDER BY timestamp ASC")
    List<Message> getMessagesSince(long sinceTs);

    @Query("SELECT * FROM messages WHERE isDeleted = 0 AND timestamp > :sinceTs ORDER BY timestamp DESC")
    List<Message> getMessagesSinceDesc(long sinceTs);

    // Bug 16 fix: renamed parameter from :now to :currentTime to make the intent
    // explicit — callers must pass System.currentTimeMillis(), not an age-based cutoff.
    //
    // S08-H3: returns the number of rows actually deleted (Room supports this for
    // @Query DELETE) so SelfDestructWorker can tell whether anything expired this
    // pass and only pay the cost of purging Glide's disk cache when it did.
    @Query("DELETE FROM messages WHERE expiresAt > 0 AND expiresAt < :currentTime")
    int deleteExpired(long currentTime);

    @Query("DELETE FROM messages WHERE conversationId = :conversationId")
    void deleteAll(String conversationId);

    @Query("SELECT * FROM messages ORDER BY timestamp ASC")
    List<Message> getAllMessages();
}
