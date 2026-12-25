package com.duoshield.app.util;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;
import com.duoshield.app.models.Message;
import java.util.UUID;

/**
 * Forwards a message to the current conversation.
 *
 * <p><b>Text messages</b> are re-sent via {@link MessageBuilder} with the
 * {@code forwarded} flag set to {@code true}; no text prefix is added.
 *
 * <p><b>Media messages</b> (image / video / voice) are <em>re-encrypted</em>
 * with a fresh per-file AES-256-GCM key before forwarding (BUG-MB02).  The
 * original key is intentionally not reused: sharing the same {@code mediaKey}
 * across two separate conversations would allow a compromised conversation
 * partner to decrypt the other conversation's media.  The file bytes are
 * downloaded from B2 (or legacy Supabase), decrypted with the original key,
 * re-encrypted with a new key, and re-uploaded to B2 at a new path — ensuring
 * forward isolation.
 */
public class ForwardMessageHelper {

    private static final String TAG = "ForwardMessageHelper";

    public static void forward(Context ctx, Message msg,
                               String convId, String myUid, String partnerUid) {
        if (msg == null) return;
        com.duoshield.app.security.SafetyNumberSendPolicy.BackgroundSendDecision trust =
                com.duoshield.app.security.SafetyNumberSendPolicy.evaluateBackgroundSend(
                        false,
                        VerificationStore.isMismatch(ctx, partnerUid),
                        VerificationStore.isSafetyNumberChanged(ctx, partnerUid));
        if (trust != com.duoshield.app.security.SafetyNumberSendPolicy.BackgroundSendDecision.ALLOW) {
            Toast.makeText(ctx,
                    trust == com.duoshield.app.security.SafetyNumberSendPolicy.BackgroundSendDecision.BLOCK_QR_MISMATCH
                            ? "Cannot forward — contact's safety number failed verification."
                            : "Cannot forward — contact's safety number changed. Verify in chat first.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        String type = msg.getMediaType();
        if (type == null) type = "text";

        switch (type) {
            case "image":
            case "video":
            case "voice":
            case "file": {
                String origPath = msg.getMediaUrl();
                String origKey  = msg.getMediaKey();

                if (origPath == null || origPath.isEmpty()) {
                    Toast.makeText(ctx, "Cannot forward — media not available",
                            Toast.LENGTH_SHORT).show();
                    return;
                }

                final Context appCtx = ctx.getApplicationContext();
                final String mediaType = type;
                final String caption = msg.getCaption();
                final boolean wasChunked = msg.isChunked();

                java.io.File tmpPlain;
                try {
                    tmpPlain = java.io.File.createTempFile("fwd_plain_", ".tmp", appCtx.getCacheDir());
                } catch (Exception e) {
                    Toast.makeText(ctx, "Cannot forward — storage error", Toast.LENGTH_SHORT).show();
                    return;
                }

                // Stream download + decrypt to temp file (supports large/chunked videos without OOM)
                B2StorageHelper.loadMediaToFile(appCtx, origPath, origKey, tmpPlain, wasChunked,
                        new B2StorageHelper.FileCallback() {
                            @Override
                            public void onReady(java.io.File plainFile) {
                                reEncryptFileAndUploadToB2(appCtx, plainFile, mediaType, caption,
                                        convId, myUid, partnerUid);
                            }

                            @Override
                            public void onError(Exception e) {
                                //noinspection ResultOfMethodCallIgnored
                                tmpPlain.delete();
                                Log.e(TAG, "B2 download failed for forward (" + com.duoshield.app.util.LogRedact.error(e) + ")");
                                new Handler(Looper.getMainLooper()).post(() ->
                                    Toast.makeText(appCtx, "Cannot forward — download failed",
                                        Toast.LENGTH_SHORT).show());
                            }
                        });
                break;
            }
            default: {
                String plaintext = msg.getText() != null ? msg.getText() : "";
                if (plaintext.isEmpty()) {
                    Toast.makeText(ctx, "Nothing to forward", Toast.LENGTH_SHORT).show();
                    return;
                }
                MessageBuilder.sendTextMessage(ctx, convId, myUid, partnerUid,
                        plaintext, null, null, /* forwarded= */ true);
                break;
            }
        }
    }

    /**
     * Re-encrypts {@code plainBytes} with a fresh AES-256-GCM key and uploads to B2.
     * Always targets B2 regardless of where the original was stored.
     */
    private static void reEncryptFileAndUploadToB2(Context ctx, java.io.File plainFile,
                                                    String mediaType, String caption,
                                                    String convId, String myUid,
                                                    String partnerUid) {
        if (plainFile == null || !plainFile.exists() || plainFile.length() == 0) {
            if (plainFile != null) plainFile.delete();
            new Handler(Looper.getMainLooper()).post(() ->
                Toast.makeText(ctx, "Cannot forward — download failed",
                    Toast.LENGTH_SHORT).show());
            return;
        }

        new Thread(() -> {
            java.io.File encTmp = null;
            try {
                encTmp = java.io.File.createTempFile("fwd_enc_", ".tmp", ctx.getCacheDir());
                String ext  = "voice".equals(mediaType) ? ".3gp"
                            : "video".equals(mediaType) ? ".mp4"
                            : "file".equals(mediaType)  ? ".bin" : ".jpg";
                String mime = "voice".equals(mediaType) ? "audio/3gpp"
                            : "video".equals(mediaType) ? "video/mp4"
                            : "file".equals(mediaType)  ? "application/octet-stream" : "image/jpeg";
                String objectKey = "media/" + convId + "/" + UUID.randomUUID() + ext;
                boolean chunked = "video".equals(mediaType) && plainFile.length() > (50L * 1024 * 1024);
                android.net.Uri fileUri = android.net.Uri.fromFile(plainFile);
                String freshKey = chunked
                        ? B2StorageHelper.encryptUriToChunkedFile(ctx.getContentResolver(), fileUri, objectKey, encTmp)
                        : B2StorageHelper.encryptUriToFile(ctx.getContentResolver(), fileUri, encTmp);
                String stored = B2StorageHelper.uploadFileFromDisk(encTmp, objectKey, mime, null);

                MessageBuilder.sendMediaMessage(ctx, convId, myUid, partnerUid,
                        stored, mediaType, freshKey, caption, chunked, /* forwarded= */ true);
            } catch (Exception e) {
                Log.e(TAG, "Re-encrypt + B2 re-upload failed for forward (" + com.duoshield.app.util.LogRedact.error(e) + ")");
                new Handler(Looper.getMainLooper()).post(() ->
                    Toast.makeText(ctx, "Forward failed — check connection",
                        Toast.LENGTH_SHORT).show());
            } finally {
                //noinspection ResultOfMethodCallIgnored
                plainFile.delete();
                if (encTmp != null) {
                    //noinspection ResultOfMethodCallIgnored
                    encTmp.delete();
                }
            }
        }, "forward-reencrypt-b2").start();
    }
}
