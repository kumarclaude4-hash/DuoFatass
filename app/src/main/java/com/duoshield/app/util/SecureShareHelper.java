package com.duoshield.app.util;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import androidx.core.content.FileProvider;
import java.io.File;
import java.io.FileOutputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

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

    /**
     * Extensions that must never be launched via {@code ACTION_VIEW} from chat documents.
     * DuoShield holds {@code REQUEST_INSTALL_PACKAGES} exclusively for the SHA-256 +
     * signing-certificate-verified {@link AppUpdateHelper} pipeline; allowing arbitrary
     * chat documents to invoke package installers or executable/active-content viewers
     * would bypass update verification.
     */
    private static final Set<String> BLOCKED_EXTENSIONS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "apk", "apks", "xapk", "apkm", "aab", "apex",
                    "dex", "jar", "so", "sh", "bash", "bat", "cmd",
                    "exe", "msi", "dll", "scr", "com", "vbs", "js", "mjs",
                    "html", "htm", "xhtml", "mhtml", "svg"
            )));

    private static final Set<String> BLOCKED_MIME_TYPES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "application/vnd.android.package-archive",
                    "application/x-authorware-bin",
                    "application/java-archive",
                    "application/x-dex",
                    "application/x-executable",
                    "application/x-sharedlib",
                    "application/x-sh",
                    "application/x-shellscript",
                    "application/x-msdownload",
                    "application/x-msdos-program",
                    "application/x-dosexec",
                    "application/javascript",
                    "text/javascript",
                    "text/html",
                    "application/xhtml+xml",
                    "image/svg+xml"
            )));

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
                intent.setClipData(ClipData.newRawUri("Share Image", uri));
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
                Intent chooser = Intent.createChooser(intent, "Share Image");
                chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
                appCtx.startActivity(chooser);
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
                intent.setClipData(ClipData.newRawUri("Share Video", uri));
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
                Intent chooser = Intent.createChooser(intent, "Share Video");
                chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
                appCtx.startActivity(chooser);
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
        if (isBlockedDocument(safeName, mimeType)) {
            if (onDone != null) onDone.run();
            android.widget.Toast.makeText(appCtx,
                    "Opening executable or installer files is blocked for your safety.",
                    android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        final File out = new File(SharedCacheDir.media(appCtx),
                "doc_" + System.currentTimeMillis() + "_" + safeName);

        B2StorageHelper.loadMediaToFile(appCtx, b2Path, mediaKey, out, false,
                new B2StorageHelper.FileCallback() {
                    @Override
                    public void onReady(File ready) {
                        if (onDone != null) onDone.run();
                        try {
                            String resolvedMime = resolveDocumentMime(safeName, mimeType);
                            if (isBlockedDocument(safeName, resolvedMime)) {
                                // Defense in depth: scrub temp file and refuse launch.
                                try { ready.delete(); } catch (Exception ignored) {}
                                android.widget.Toast.makeText(appCtx,
                                        "Opening executable or installer files is blocked for your safety.",
                                        android.widget.Toast.LENGTH_LONG).show();
                                return;
                            }
                            Uri uri = FileProvider.getUriForFile(appCtx,
                                    appCtx.getPackageName() + ".provider", ready);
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
                                share.setClipData(ClipData.newRawUri(safeName, uri));
                                share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                                        | Intent.FLAG_ACTIVITY_NEW_TASK);
                                Intent chooser = Intent.createChooser(share, "Open or share document");
                                chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                                        | Intent.FLAG_ACTIVITY_NEW_TASK);
                                appCtx.startActivity(chooser);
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

    /**
     * Returns {@code true} if the document filename or declared MIME type represents
     * an Android package installer, executable, script, or active web content that
     * must never be launched via {@code ACTION_VIEW}. Pure JVM helper for unit tests.
     */
    static boolean isBlockedDocument(String fileName, String declaredMime) {
        if (declaredMime != null) {
            String normMime = normalizeMimeType(declaredMime);
            if (BLOCKED_MIME_TYPES.contains(normMime)) {
                return true;
            }
        }
        if (fileName != null) {
            String trimmed = fileName.trim();
            int dot = trimmed.lastIndexOf('.');
            if (dot >= 0 && dot < trimmed.length() - 1) {
                String ext = trimmed.substring(dot + 1).toLowerCase(Locale.US);
                if (BLOCKED_EXTENSIONS.contains(ext)) {
                    return true;
                }
            }
        }
        return false;
    }

    static String normalizeMimeType(String rawMime) {
        if (rawMime == null) return "";
        int semi = rawMime.indexOf(';');
        String base = (semi >= 0) ? rawMime.substring(0, semi) : rawMime;
        return base.trim().toLowerCase(Locale.US);
    }

    static String sanitizeDocumentName(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "document.bin";
        String clean = raw.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
        while (clean.contains("..")) clean = clean.replace("..", "_");
        clean = clean.replaceAll("_+", "_");
        while (clean.startsWith(".") || clean.startsWith("_")) clean = clean.substring(1);
        if (clean.isEmpty()) return "document.bin";
        if (clean.length() > 80) clean = clean.substring(clean.length() - 80);
        return clean;
    }

    private static String resolveDocumentMime(String fileName, String declaredMime) {
        String norm = normalizeMimeType(declaredMime);
        if (!norm.isEmpty()
                && !"application/octet-stream".equals(norm)
                && !"*/*".equals(norm)) {
            return norm;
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
