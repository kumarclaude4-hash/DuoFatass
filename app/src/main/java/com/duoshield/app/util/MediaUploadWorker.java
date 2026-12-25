package com.duoshield.app.util;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.duoshield.app.crypto.GroupCipherHelper;
import com.duoshield.app.crypto.SealedMediaEnvelope;
import com.duoshield.app.models.Group;
import com.duoshield.app.crypto.signal.SignalCipherHelper;
import com.duoshield.app.db.AppDatabase;
import com.duoshield.app.db.B2CleanupWorker;
import com.duoshield.app.models.OutboxMessage;
import com.duoshield.app.models.PendingMediaUpload;
import com.google.android.gms.tasks.Tasks;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.firestore.FieldValue;
import com.google.firebase.firestore.FirebaseFirestore;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * WorkManager-backed background uploader for already-encrypted media staged in
 * {@code cacheDir/pending_uploads/*.enc}.
 *
 * <p>Survives Activity destruction, screen lock, network switches, and process death.
 * Plaintext media is never read or stored by this worker — callers encrypt to disk
 * first and enqueue only the ciphertext path plus SQLCipher-protected metadata.
 *
 * <p>Once the Backblaze B2 upload finishes, the worker Signal-seals the media key and
 * caption, hands the message envelope off to {@code outbox_messages} (so Firestore
 * retries never re-upload the binary object), deletes the staged ciphertext file, and
 * attempts an immediate Firestore commit.
 */
public final class MediaUploadWorker extends Worker {
    private static final String TAG = "MediaUploadWorker";
    public static final String UNIQUE_WORK = "duoshield-media-upload";
    public static final String STAGING_DIR_NAME = "pending_uploads";
    public static final String KEY_PROGRESS_MSG_ID = "msg_id";
    public static final String KEY_PROGRESS_CONV_ID = "conversation_id";
    public static final String KEY_PROGRESS_PCT = "pct";

    private static final int BATCH_SIZE = 10;

    public MediaUploadWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    /** Returns (and creates if needed) the private cache directory for staged ciphertext uploads. */
    public static File getStagingDir(Context context) {
        File dir = new File(context.getApplicationContext().getCacheDir(), STAGING_DIR_NAME);
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    /**
     * Enqueues an immediate background upload pass. Uses {@link ExistingWorkPolicy#APPEND_OR_REPLACE}
     * so a newly queued upload starts immediately or chains cleanly behind an active upload
     * without clobbering in-flight work.
     */
    public static void enqueueNow(Context context) {
        WorkManager.getInstance(context.getApplicationContext())
                .enqueueUniqueWork(UNIQUE_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, buildRequest());
    }

    /**
     * Resumes any pending uploads after process restart without interrupting an active worker.
     */
    public static void enqueueIfPending(Context context) {
        WorkManager.getInstance(context.getApplicationContext())
                .enqueueUniqueWork(UNIQUE_WORK, ExistingWorkPolicy.KEEP, buildRequest());
    }

    private static OneTimeWorkRequest buildRequest() {
        Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build();
        return new OneTimeWorkRequest.Builder(MediaUploadWorker.class)
                .setConstraints(constraints)
                .setBackoffCriteria(
                        BackoffPolicy.EXPONENTIAL,
                        MediaUploadPolicy.BASE_BACKOFF_SECONDS,
                        TimeUnit.SECONDS)
                .addTag(UNIQUE_WORK)
                .build();
    }

    @NonNull
    @Override
    public Result doWork() {
        final Context appCtx = getApplicationContext();
        final AppDatabase database;
        try {
            database = AppDatabase.getInstance(appCtx);
        } catch (Exception error) {
            Log.w(TAG, "Media upload worker DB unavailable; retrying (" + LogRedact.error(error) + ")");
            return Result.retry();
        }

        final List<PendingMediaUpload> ready;
        try {
            ready = database.pendingMediaUploadDao().getReady(System.currentTimeMillis(), BATCH_SIZE);
        } catch (Exception error) {
            Log.w(TAG, "Failed to query pending media uploads; retrying (" + LogRedact.error(error) + ")");
            return Result.retry();
        }
        if (ready.isEmpty()) return Result.success();

        String activeUid = FirebaseAuth.getInstance().getCurrentUser() != null
                ? FirebaseAuth.getInstance().getCurrentUser().getUid() : null;
        if (activeUid == null) {
            // Cold background wake before FirebaseAuth restores session — retry safely.
            return Result.retry();
        }

        final File stagingDir = getStagingDir(appCtx);
        final FirebaseFirestore firestore = FirebaseFirestore.getInstance();
        boolean retry = false;

        for (PendingMediaUpload job : ready) {
            if (isStopped()) return Result.retry();

            // Never upload media queued by a previous account on this device.
            if (!activeUid.equals(job.senderUid)) {
                deleteQuietly(job.localEncPath);
                database.pendingMediaUploadDao().delete(job.id);
                continue;
            }

            File encFile = job.localEncPath != null ? new File(job.localEncPath) : null;
            if (encFile == null || !encFile.isFile()
                    || !MediaUploadPolicy.isValidStagedEncFile(stagingDir, encFile)) {
                Log.w(TAG, "Staged ciphertext missing or invalid for " + LogRedact.metadata(job.id));
                database.messageDao().updateStatus(job.id, "failed");
                database.pendingMediaUploadDao().delete(job.id);
                continue;
            }

            try {
                emitProgress(job.id, job.conversationId, 0);
                final AtomicInteger lastReportedPct = new AtomicInteger(0);
                String storagePath = B2StorageHelper.uploadFileFromDiskResumable(
                        encFile,
                        job.objectKey,
                        job.mimeType != null ? job.mimeType : "application/octet-stream",
                        job.multipartUploadId,
                        job.completedPartsJson,
                        (uploadId, partsJson) -> database.pendingMediaUploadDao()
                                .updateMultipartCheckpoint(job.id, uploadId, partsJson),
                        pct -> {
                            int prev = lastReportedPct.get();
                            if (pct == 100 || pct - prev >= 2) {
                                if (lastReportedPct.compareAndSet(prev, pct)) {
                                    emitProgress(job.id, job.conversationId, pct);
                                }
                            }
                        });
                emitProgress(job.id, job.conversationId, 100);

                if (job.isGroup) {
                    commitGroupUpload(appCtx, database, firestore, job, storagePath);
                    database.pendingMediaUploadDao().delete(job.id);
                    deleteQuietly(job.localEncPath);
                    continue;
                }

                // Signal-seal the AES-256 mediaKey and optional caption before any Firestore write.
                String envelope = SealedMediaEnvelope.encode(job.mediaKey, job.caption, null);
                SignalCipherHelper.EncryptResult sealed =
                        SignalCipherHelper.encrypt(appCtx, job.partnerUid, envelope);

                // Durable handoff to outbox_messages BEFORE removing pending_media_uploads:
                // if Firestore fails or the process dies next, MessageOutboxWorker retries
                // the Firestore write without ever re-uploading the binary object to B2.
                OutboxMessage queued = new OutboxMessage(
                        job.id, job.conversationId, job.partnerUid, job.senderUid,
                        sealed.ciphertextB64, sealed.sigType, job.mediaType,
                        null, null, job.expiresAt, job.createdAt);
                queued.setMediaMetadata(storagePath, null, job.sealedThumb, null, job.chunked);
                if ("voice".equals(job.mediaType)) {
                    queued.setVoiceMetadata(job.waveformJson, job.durationMs);
                }
                database.outboxDao().insert(queued);
                database.pendingMediaUploadDao().delete(job.id);
                deleteQuietly(job.localEncPath);

                // Schedule 24h B2 retention cleanup and outbox fallback.
                if (B2StorageHelper.isB2Path(storagePath)) {
                    B2CleanupWorker.schedule(appCtx, storagePath, job.conversationId, job.id);
                }
                MessageOutboxWorker.enqueue(appCtx);

                // Attempt immediate Firestore commit so the recipient gets the message right away.
                commitToFirestoreBestEffort(appCtx, database, firestore, job, storagePath, sealed);
            } catch (Exception error) {
                int attempts = job.attemptCount + 1;
                String errMsg = safeMessage(error);
                Log.w(TAG, "Background media upload failed for " + LogRedact.metadata(job.id)
                        + " (attempt " + attempts + "): " + LogRedact.error(error));
                if (MediaUploadPolicy.isTerminalFailure(attempts, errMsg)) {
                    deleteQuietly(job.localEncPath);
                    database.pendingMediaUploadDao().delete(job.id);
                    database.messageDao().updateStatus(job.id, "failed");
                } else {
                    long delay = MediaUploadPolicy.computeBackoffMs(attempts);
                    database.pendingMediaUploadDao().recordFailure(
                            job.id, attempts, System.currentTimeMillis() + delay, errMsg);
                    retry = true;
                }
            }
        }

        return retry ? Result.retry() : Result.success();
    }

    private void commitGroupUpload(Context appCtx, AppDatabase database,
                                   FirebaseFirestore firestore,
                                   PendingMediaUpload job, String storagePath) throws Exception {
        Group g = database.groupDao().getGroupById(job.conversationId);
        if (g == null || g.groupKey == null || g.groupKey.isEmpty()) {
            throw new IllegalStateException("Group key unavailable for background upload");
        }
        if (!FirebaseCostGuard.getInstance(appCtx).reserveWrite(1)) {
            throw new IllegalStateException("Daily write budget reached; retrying later");
        }
        byte[] aad = GroupCipherHelper.buildAad(job.conversationId, job.senderUid, job.id);
        String envelope = SealedMediaEnvelope.encode(job.mediaKey, job.caption, null);
        String sealedText = GroupCipherHelper.encrypt(envelope, g.groupKey, aad);

        Map<String, Object> doc = new HashMap<>();
        doc.put("id", job.id);
        doc.put("sender", job.senderUid);
        doc.put("text", sealedText);
        doc.put("aadV1", true);
        doc.put("isEncrypted", true);
        doc.put("type", job.mediaType);
        doc.put("mediaType", job.mediaType);
        doc.put("path", storagePath);
        doc.put("status", "sent");
        doc.put("timestamp", FieldValue.serverTimestamp());
        if (job.sealedThumb != null && !job.sealedThumb.isEmpty()) {
            doc.put("thumb", job.sealedThumb);
        }

        Tasks.await(
                firestore.collection("groups").document(job.conversationId)
                        .collection("messages").document(job.id).set(doc),
                30, TimeUnit.SECONDS);
        database.messageDao().updateStatus(job.id, "sent");
        String preview = (job.caption != null && !job.caption.isEmpty())
                ? job.caption
                : ("video".equals(job.mediaType) ? "Video \uD83C\uDFAC" : "Photo \uD83D\uDDBC");
        database.groupDao().updateLastMessage(job.conversationId, preview, job.createdAt);
        try {
            Tasks.await(
                    firestore.collection("groups").document(job.conversationId)
                            .update("lastActivity", FieldValue.serverTimestamp()),
                    10, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // Non-critical metadata nudge; message itself already committed.
        }
    }

    private void commitToFirestoreBestEffort(Context appCtx, AppDatabase database,
                                             FirebaseFirestore firestore,
                                             PendingMediaUpload job, String storagePath,
                                             SignalCipherHelper.EncryptResult sealed) {
        if (!FirebaseCostGuard.getInstance(appCtx).reserveWrite(1)) {
            return;
        }
        Map<String, Object> doc = new HashMap<>();
        doc.put("id", job.id);
        doc.put("conversationId", job.conversationId);
        doc.put("sender", job.senderUid);
        doc.put("text", sealed.ciphertextB64);
        doc.put("sigType", sealed.sigType);
        doc.put("path", storagePath);
        doc.put("mediaType", job.mediaType);
        doc.put("isEncrypted", true);
        doc.put("type", job.mediaType);
        doc.put("expiresAt", job.expiresAt);
        doc.put("timestamp", FieldValue.serverTimestamp());
        doc.put("status", "sent");
        if (job.sealedThumb != null && !job.sealedThumb.isEmpty()) {
            doc.put("thumb", job.sealedThumb);
        }
        if (job.chunked) {
            doc.put("chunked", true);
        }
        if ("voice".equals(job.mediaType)) {
            if (job.waveformJson != null && !job.waveformJson.isEmpty()) {
                try {
                    org.json.JSONArray arr = new org.json.JSONArray(job.waveformJson);
                    ArrayList<Integer> amplitudes = new ArrayList<>();
                    for (int i = 0; i < arr.length(); i++) {
                        amplitudes.add(arr.optInt(i, 0));
                    }
                    doc.put("amplitudes", amplitudes);
                } catch (org.json.JSONException ignored) {
                    Log.w(TAG, "Ignoring malformed voice waveform for " + LogRedact.metadata(job.id));
                }
            }
            if (job.durationMs > 0) {
                doc.put("durationMs", job.durationMs);
            }
        }

        try {
            Tasks.await(
                    firestore.collection("chats").document(job.conversationId)
                            .collection("messages").document(job.id).set(doc),
                    30, TimeUnit.SECONDS);
            database.outboxDao().delete(job.id);
            database.messageDao().updateStatus(job.id, "sent");
            ConversationMetaUpdater.update(
                    appCtx, job.conversationId, job.senderUid, job.partnerUid, "Encrypted message");
        } catch (Exception error) {
            // Non-fatal: the OutboxMessage row and MessageOutboxWorker already guarantee delivery.
            Log.w(TAG, "Direct Firestore commit deferred to outbox for " + LogRedact.metadata(job.id)
                    + ": " + LogRedact.error(error));
        }
    }

    private void emitProgress(String msgId, String conversationId, int pct) {
        setProgressAsync(new Data.Builder()
                .putString(KEY_PROGRESS_MSG_ID, msgId)
                .putString(KEY_PROGRESS_CONV_ID, conversationId)
                .putInt(KEY_PROGRESS_PCT, pct)
                .build());
    }

    private static void deleteQuietly(String path) {
        if (path == null || path.isEmpty()) return;
        try {
            File f = new File(path);
            if (f.exists()) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        } catch (Exception ignored) {
            // Best-effort cleanup; TempFileCleaner sweeps stale staged files as fallback.
        }
    }

    private static String safeMessage(Exception error) {
        String message = error.getMessage();
        return message == null || message.trim().isEmpty() ? "temporary failure" : message;
    }
}
