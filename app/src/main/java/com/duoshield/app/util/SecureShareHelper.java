package com.duoshield.app.util;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import androidx.core.content.FileProvider;
import java.io.File;
import java.io.FileOutputStream;

/**
 * Shares decrypted media bytes with other apps via {@code ACTION_SEND}.
 *
 * <p>The previous implementation re-downloaded the Supabase blob (which is
 * AES-GCM ciphertext) and shared the raw ciphertext as a "JPEG".  Recipients
 * received an undecodable file, and expired signed URLs caused silent failures
 * (BUG-E02).
 *
 * <p>Callers must now pass already-decrypted bytes from memory.  This
 * eliminates the HTTP round-trip, the signed-URL race, and the ciphertext-
 * sharing bug.  The {@code share_*.jpg} temp file is removed by
 * {@link TempFileCleaner} (BUG-SD02 fix also included in Wave-1).
 */
public class SecureShareHelper {

    public static void shareImage(Context ctx, byte[] decryptedBytes) {
        final Context appCtx = ctx.getApplicationContext();
        SharedExecutors.executeIo(appCtx, () -> {
            // S08-M2: write into the FileProvider-scoped shared/media/ subdir
            // rather than the cache root, so the grant below is not scoped to
            // the whole cache directory.
            File out = new File(SharedCacheDir.media(appCtx),
                    "share_" + System.currentTimeMillis() + ".jpg");
            try (FileOutputStream fos = new FileOutputStream(out)) {
                fos.write(decryptedBytes);
            } catch (Exception e) {
                android.util.Log.e("SecureShareHelper", "Failed to write share temp file (" + com.duoshield.app.util.LogRedact.error(e) + ")");
                return;
            }
            try {
                Uri uri = FileProvider.getUriForFile(appCtx,
                    appCtx.getPackageName() + ".provider", out);
                Intent intent = new Intent(Intent.ACTION_SEND);
                intent.setType("image/jpeg");
                intent.putExtra(Intent.EXTRA_STREAM, uri);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
                appCtx.startActivity(Intent.createChooser(intent, "Share Image")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception e) {
                android.util.Log.e("SecureShareHelper", "Failed to launch share chooser (" + com.duoshield.app.util.LogRedact.error(e) + ")");
            }
        });
    }

    /**
     * Shares an already-decrypted video that lives at {@code plainFile}.
     *
     * <p>Copies the plaintext into the FileProvider-scoped {@code shared/media/} subdir
     * (same posture as {@link #shareImage}) rather than exposing the player's live
     * scratch/cache file directly — the shared copy is disposable and swept by
     * {@link TempFileCleaner}, and the grant stays scoped to one file rather than the
     * whole cache dir. Copy runs on a background thread since a video can be large.
     */
    public static void shareVideo(Context ctx, File plainFile) {
        if (plainFile == null || !plainFile.exists() || plainFile.length() == 0) {
            android.util.Log.w("SecureShareHelper", "shareVideo: source file missing/empty");
            return;
        }
        final Context appCtx = ctx.getApplicationContext();
        SharedExecutors.executeIo(appCtx, () -> {
            File out = new File(SharedCacheDir.media(appCtx),
                    "share_" + System.currentTimeMillis() + ".mp4");
            try (java.io.FileInputStream in = new java.io.FileInputStream(plainFile);
                 FileOutputStream fos = new FileOutputStream(out)) {
                byte[] buf = new byte[256 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) fos.write(buf, 0, n);
            } catch (Exception e) {
                android.util.Log.e("SecureShareHelper", "Failed to write share video temp file (" + com.duoshield.app.util.LogRedact.error(e) + ")");
                return;
            }
            try {
                Uri uri = FileProvider.getUriForFile(appCtx,
                    appCtx.getPackageName() + ".provider", out);
                Intent intent = new Intent(Intent.ACTION_SEND);
                intent.setType("video/mp4");
                intent.putExtra(Intent.EXTRA_STREAM, uri);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
                appCtx.startActivity(Intent.createChooser(intent, "Share Video")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception e) {
                android.util.Log.e("SecureShareHelper", "Failed to launch video share chooser (" + com.duoshield.app.util.LogRedact.error(e) + ")");
            }
        });
    }

    /**
     * Downloads, decrypts, and opens an E2EE document via {@link FileProvider}
     * inside {@code cache/shared/media/}. Falls back to a share chooser if no
     * viewer app is installed for the document's MIME type.
     */
    public static void openDocument(Context ctx, String b2Path, String mediaKey,
                                    String displayName, String mimeType,
                                    Runnable onDone) {
        final Context appCtx = ctx.getApplicationContext();
        final String safeName = sanitizeDocumentName(displayName);
        final File out = new File(SharedCacheDir.media(appCtx),
                "doc_" + System.currentTimeMillis() + "_" + safeName);

        B2StorageHelper.loadMediaToFile(appCtx, b2Path, mediaKey, out, false,
                new B2StorageHelper.FileCallback() {
                    @Override
                    public void onReady(File ready) {
                        if (onDone != null) onDone.run();
                        try {
                            Uri uri = FileProvider.getUriForFile(appCtx,
                                    appCtx.getPackageName() + ".provider", ready);
                            String resolvedMime = resolveDocumentMime(safeName, mimeType);
                            Intent view = new Intent(Intent.ACTION_VIEW);
                            view.setDataAndType(uri, resolvedMime);
                            view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                                    | Intent.FLAG_ACTIVITY_NEW_TASK);
                            try {
                                appCtx.startActivity(view);
                            } catch (android.content.ActivityNotFoundException noViewer) {
                                Intent share = new Intent(Intent.ACTION_SEND);
                                share.setType(resolvedMime);
                                share.putExtra(Intent.EXTRA_STREAM, uri);
                                share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                                        | Intent.FLAG_ACTIVITY_NEW_TASK);
                                appCtx.startActivity(Intent.createChooser(share, "Open or share document")
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                            }
                        } catch (Exception e) {
                            android.util.Log.e("SecureShareHelper",
                                    "Failed to open document (" + com.duoshield.app.util.LogRedact.error(e) + ")");
                            android.widget.Toast.makeText(appCtx,
                                    "Could not open document.", android.widget.Toast.LENGTH_SHORT).show();
                        }
                    }

                    @Override
                    public void onError(Exception e) {
                        if (onDone != null) onDone.run();
                        android.util.Log.e("SecureShareHelper",
                                "Document download failed (" + com.duoshield.app.util.LogRedact.error(e) + ")");
                        android.widget.Toast.makeText(appCtx,
                                "Failed to download document.", android.widget.Toast.LENGTH_SHORT).show();
                    }
                });
    }

    private static String sanitizeDocumentName(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "document.bin";
        String clean = raw.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
        while (clean.startsWith(".")) clean = clean.substring(1);
        if (clean.isEmpty()) return "document.bin";
        if (clean.length() > 80) clean = clean.substring(clean.length() - 80);
        return clean;
    }

    private static String resolveDocumentMime(String fileName, String declaredMime) {
        if (declaredMime != null && !declaredMime.isEmpty()
                && !"application/octet-stream".equals(declaredMime)
                && !"*/*".equals(declaredMime)) {
            return declaredMime;
        }
        int dot = fileName.lastIndexOf('.');
        if (dot > 0 && dot < fileName.length() - 1) {
            String ext = fileName.substring(dot + 1).toLowerCase(java.util.Locale.US);
            String mapped = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (mapped != null && !mapped.isEmpty()) return mapped;
        }
        return "application/octet-stream";
    }
}
