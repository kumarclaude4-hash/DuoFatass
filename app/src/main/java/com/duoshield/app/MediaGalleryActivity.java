package com.duoshield.app;

import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.ui.PlayerView;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.PagerSnapHelper;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import com.duoshield.app.ui.MediaGalleryItem;
import com.duoshield.app.util.B2StorageHelper;
import com.duoshield.app.util.ChunkedMediaDataSource;
import com.duoshield.app.util.DevicePerformanceTier;
import com.duoshield.app.util.LogRedact;
import com.duoshield.app.util.MediaMetaFormatter;
import com.duoshield.app.util.MediaStoreWipeHelper;
import com.duoshield.app.util.SecureShareHelper;
import com.github.chrisbanes.photoview.PhotoView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Unified horizontal-swipe gallery for encrypted photos and videos in a conversation.
 *
 * <p>Uses {@link RecyclerView} + {@link PagerSnapHelper} so users can swipe left/right
 * across consecutive photos, videos, and multi-item albums with zero extra dependencies.
 * Only a single {@link ExoPlayer} instance is active at any time (bound to the currently
 * snapped video page) and decrypted scratch files are deleted immediately on page change
 * and activity teardown.
 */
public class MediaGalleryActivity extends BaseActivity {

    private static final String TAG = "MediaGallery";

    public static final String EXTRA_SESSION_TOKEN   = "gallery_session_token";
    public static final String EXTRA_CONVERSATION_ID = FullScreenImageActivity.EXTRA_CONVERSATION_ID;
    public static final String EXTRA_MY_UID          = FullScreenImageActivity.EXTRA_MY_UID;
    public static final String EXTRA_PARTNER_UID     = FullScreenImageActivity.EXTRA_PARTNER_UID;

    @Override
    protected boolean showsReturnToCallBar() {
        return false;
    }

    private String sessionToken;
    private List<MediaGalleryItem> items;
    private int currentPosition = -1;

    private String conversationId;
    private String myUid;
    private String partnerUid;

    private RecyclerView galleryPager;
    private LinearLayoutManager layoutManager;
    private PagerSnapHelper snapHelper;
    private GalleryAdapter adapter;

    private View topBar;
    private View bottomBar;
    private View composerRow;
    private TextView tvTitle;
    private TextView tvSubtitle;
    private TextView tvCaption;

    private boolean chromeVisible = true;
    private volatile int currentRotationDegrees = 0;

    // Single active ExoPlayer owned by the activity so swiping never leaks decoders.
    private ExoPlayer activePlayer;
    private PlayerView activePlayerView;
    private File activePlaybackFile;
    private final AtomicInteger videoLoadGeneration = new AtomicInteger(0);

    // Active photo page's decoded bitmap for Rotate / export fallback.
    private Bitmap activePhotoBitmap;
    private Bitmap activePhotoDisplayBitmap;

    private final ExecutorService decodeExecutor = Executors.newSingleThreadExecutor();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        sessionToken = getIntent().getStringExtra(EXTRA_SESSION_TOKEN);
        MediaGalleryItem.Session session = MediaGalleryItem.Store.get(sessionToken);
        if (session == null || session.items.isEmpty()) {
            finish();
            return;
        }
        items = session.items;

        conversationId = getIntent().getStringExtra(EXTRA_CONVERSATION_ID);
        myUid          = getIntent().getStringExtra(EXTRA_MY_UID);
        partnerUid     = getIntent().getStringExtra(EXTRA_PARTNER_UID);

        setContentView(R.layout.activity_media_gallery);

        galleryPager = findViewById(R.id.gallery_pager);
        topBar       = findViewById(R.id.top_bar);
        bottomBar    = findViewById(R.id.bottom_bar);
        composerRow  = findViewById(R.id.composer_row);
        tvTitle      = findViewById(R.id.tv_title);
        tvSubtitle   = findViewById(R.id.tv_subtitle);
        tvCaption    = findViewById(R.id.tv_caption);

        ImageButton btnClose   = findViewById(R.id.btn_close);
        ImageButton btnSave    = findViewById(R.id.btn_save);
        ImageButton btnForward = findViewById(R.id.btn_forward);
        ImageButton btnRotate  = findViewById(R.id.btn_rotate);
        ImageButton btnShare   = findViewById(R.id.btn_share);

        if (btnClose   != null) btnClose.setOnClickListener(v -> finish());
        if (btnSave    != null) btnSave.setOnClickListener(v -> saveCurrentToGallery());
        if (btnForward != null) btnForward.setOnClickListener(v -> forwardCurrent());
        if (btnRotate  != null) btnRotate.setOnClickListener(v -> rotateCurrent());
        if (btnShare   != null) btnShare.setOnClickListener(v -> shareCurrent());

        bindComposerActions();

        layoutManager = new LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false);
        galleryPager.setLayoutManager(layoutManager);
        galleryPager.setHasFixedSize(true);
        galleryPager.setItemViewCacheSize(2);

        snapHelper = new PagerSnapHelper();
        snapHelper.attachToRecyclerView(galleryPager);

        adapter = new GalleryAdapter();
        galleryPager.setAdapter(adapter);

        galleryPager.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView rv, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    int pos = findSnappedPosition();
                    if (pos != RecyclerView.NO_POSITION && pos != currentPosition) {
                        onPageSelected(pos);
                    }
                }
            }
        });

        int start = session.startIndex;
        galleryPager.scrollToPosition(start);
        galleryPager.post(() -> {
            if (!isFinishing() && !isDestroyed()) {
                onPageSelected(start);
            }
        });
    }

    private int findSnappedPosition() {
        View snapView = snapHelper.findSnapView(layoutManager);
        if (snapView == null) return RecyclerView.NO_POSITION;
        return layoutManager.getPosition(snapView);
    }

    private MediaGalleryItem currentItem() {
        if (items == null || currentPosition < 0 || currentPosition >= items.size()) return null;
        return items.get(currentPosition);
    }

    @UnstableApi
    private void onPageSelected(int position) {
        if (isFinishing() || isDestroyed() || items == null
                || position < 0 || position >= items.size()) {
            return;
        }
        releaseActiveVideo();
        activePhotoBitmap = null;
        activePhotoDisplayBitmap = null;
        currentRotationDegrees = 0;
        currentPosition = position;

        MediaGalleryItem item = items.get(position);
        bindHeaderAndCaption(item, position);

        // Reset any previous rotation on the current ViewHolder's view
        RecyclerView.ViewHolder vh = galleryPager.findViewHolderForAdapterPosition(position);
        if (vh instanceof PageViewHolder) {
            PageViewHolder pvh = (PageViewHolder) vh;
            pvh.playerView.setRotation(0f);
            if (item.isVideo()) {
                // Keep bottom composer tucked away when video controls sit at the bottom
                if (composerRow != null) composerRow.setVisibility(View.GONE);
                startVideoOnHolder(pvh, item);
            } else {
                updateComposerVisibility(item);
                if (pvh.decodedBitmap != null && !pvh.decodedBitmap.isRecycled()) {
                    activePhotoBitmap = pvh.decodedBitmap;
                }
            }
        } else if (item.isVideo()) {
            if (composerRow != null) composerRow.setVisibility(View.GONE);
            // Retry once after layout completes if ViewHolder wasn't laid out yet
            galleryPager.post(() -> {
                if (isFinishing() || isDestroyed() || currentPosition != position) return;
                RecyclerView.ViewHolder later = galleryPager.findViewHolderForAdapterPosition(position);
                if (later instanceof PageViewHolder) {
                    startVideoOnHolder((PageViewHolder) later, item);
                }
            });
        } else {
            updateComposerVisibility(item);
        }
    }

    private void bindHeaderAndCaption(MediaGalleryItem item, int position) {
        if (tvTitle != null) {
            String sender = (item.senderName != null && !item.senderName.trim().isEmpty())
                    ? item.senderName.trim()
                    : (item.isVideo() ? "Video" : "Photo");
            tvTitle.setText(sender);
        }
        if (tvSubtitle != null) {
            StringBuilder sb = new StringBuilder();
            if (item.timestamp > 0) {
                sb.append(MediaMetaFormatter.relativeDateTime(item.timestamp));
            }
            if (items.size() > 1) {
                if (sb.length() > 0) sb.append(" \u2022 ");
                sb.append(position + 1).append(" of ").append(items.size());
            }
            if (sb.length() > 0) {
                tvSubtitle.setText(sb.toString());
                tvSubtitle.setVisibility(View.VISIBLE);
            } else {
                tvSubtitle.setVisibility(View.GONE);
            }
        }
        if (tvCaption != null) {
            if (item.caption != null && !item.caption.trim().isEmpty()) {
                tvCaption.setText(item.caption.trim());
                tvCaption.setVisibility(View.VISIBLE);
            } else {
                tvCaption.setText("");
                tvCaption.setVisibility(View.GONE);
            }
        }
        updateBottomBarVisibility();
    }

    private void updateComposerVisibility(MediaGalleryItem item) {
        if (composerRow == null) return;
        boolean hasChatCtx = !item.isVideo()
                && conversationId != null && !conversationId.isEmpty()
                && myUid != null && !myUid.isEmpty()
                && item.messageId != null && !item.messageId.isEmpty();
        composerRow.setVisibility(hasChatCtx ? View.VISIBLE : View.GONE);
        updateBottomBarVisibility();
    }

    private void updateBottomBarVisibility() {
        if (bottomBar == null) return;
        boolean hasCaption = tvCaption != null && tvCaption.getVisibility() == View.VISIBLE;
        boolean hasComposer = composerRow != null && composerRow.getVisibility() == View.VISIBLE;
        if (!hasCaption && !hasComposer) {
            bottomBar.setVisibility(View.GONE);
        } else if (chromeVisible) {
            bottomBar.setVisibility(View.VISIBLE);
            bottomBar.setAlpha(1f);
        }
    }

    private void toggleChrome() {
        chromeVisible = !chromeVisible;
        animateBar(topBar, chromeVisible);
        boolean hasBottomContent = (tvCaption != null && tvCaption.getVisibility() == View.VISIBLE)
                || (composerRow != null && composerRow.getVisibility() == View.VISIBLE);
        if (hasBottomContent) {
            animateBar(bottomBar, chromeVisible);
        } else if (bottomBar != null) {
            bottomBar.setVisibility(View.GONE);
        }
    }

    private void syncChrome(boolean show) {
        chromeVisible = show;
        animateBar(topBar, show);
        boolean hasBottomContent = (tvCaption != null && tvCaption.getVisibility() == View.VISIBLE)
                || (composerRow != null && composerRow.getVisibility() == View.VISIBLE);
        if (hasBottomContent) {
            animateBar(bottomBar, show);
        } else if (bottomBar != null) {
            bottomBar.setVisibility(View.GONE);
        }
    }

    private void animateBar(View bar, boolean show) {
        if (bar == null) return;
        bar.animate().cancel();
        if (show) {
            bar.setVisibility(View.VISIBLE);
            bar.animate().alpha(1f).setDuration(160).start();
        } else {
            bar.animate().alpha(0f).setDuration(160)
                    .withEndAction(() -> bar.setVisibility(View.GONE)).start();
        }
    }

    // ── Composer actions (Reply + Quick Reactions) ────────────────────────────

    private void bindComposerActions() {
        View replyCapsule = findViewById(R.id.reply_capsule);
        View btnHeart     = findViewById(R.id.btn_react_heart);
        View btnLaugh     = findViewById(R.id.btn_react_laugh);
        View btnReactMore = findViewById(R.id.btn_react_more);

        if (replyCapsule != null) {
            replyCapsule.setOnClickListener(v -> {
                MediaGalleryItem item = currentItem();
                if (item == null || conversationId == null || item.messageId == null) return;
                FullScreenImageActivity.pendingReplyConversationId = conversationId;
                FullScreenImageActivity.pendingReplyMessageId = item.messageId;
                finish();
            });
        }
        if (btnHeart != null) {
            btnHeart.setOnClickListener(v -> sendQuickReaction("\u2764\uFE0F"));
        }
        if (btnLaugh != null) {
            btnLaugh.setOnClickListener(v -> sendQuickReaction("\uD83D\uDE02"));
        }
        if (btnReactMore != null) {
            btnReactMore.setOnClickListener(v -> {
                final String[] emojis = {
                        "\u2764\uFE0F", "\uD83D\uDE02", "\uD83D\uDE2E", "\uD83D\uDE22",
                        "\uD83D\uDE4F", "\uD83D\uDC4D", "\uD83D\uDD25", "\uD83C\uDF89"
                };
                new androidx.appcompat.app.AlertDialog.Builder(this)
                        .setTitle("React")
                        .setItems(emojis, (d, which) -> sendQuickReaction(emojis[which]))
                        .show();
            });
        }
    }

    private void sendQuickReaction(String emoji) {
        MediaGalleryItem item = currentItem();
        if (item == null || conversationId == null || myUid == null || item.messageId == null) return;
        com.google.firebase.firestore.FirebaseFirestore.getInstance()
                .collection("chats").document(conversationId)
                .collection("messages").document(item.messageId)
                .update("reactions." + myUid, emoji)
                .addOnSuccessListener(unused -> {
                    if (!isFinishing() && !isDestroyed()) {
                        Toast.makeText(this, "Reacted " + emoji, Toast.LENGTH_SHORT).show();
                    }
                })
                .addOnFailureListener(e -> {
                    if (!isFinishing() && !isDestroyed()) {
                        Toast.makeText(this, "Could not add reaction", Toast.LENGTH_SHORT).show();
                    }
                });
    }

    // ── Top-bar actions (Rotate, Forward, Share, Save) ────────────────────────

    private void rotateCurrent() {
        MediaGalleryItem item = currentItem();
        if (item == null) return;
        RecyclerView.ViewHolder vh = galleryPager.findViewHolderForAdapterPosition(currentPosition);
        if (!(vh instanceof PageViewHolder)) return;
        PageViewHolder pvh = (PageViewHolder) vh;

        currentRotationDegrees = (currentRotationDegrees + 90) % 360;
        if (item.isVideo()) {
            pvh.playerView.animate().rotation(currentRotationDegrees).setDuration(180).start();
        } else {
            Bitmap src = pvh.decodedBitmap != null ? pvh.decodedBitmap : activePhotoBitmap;
            if (src == null || src.isRecycled()) return;
            android.graphics.Matrix m = new android.graphics.Matrix();
            m.postRotate(currentRotationDegrees);
            try {
                Bitmap rotated = Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
                activePhotoDisplayBitmap = rotated;
                pvh.photoView.setImageBitmap(rotated);
            } catch (OutOfMemoryError oom) {
                Toast.makeText(this, "Not enough memory to rotate", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void forwardCurrent() {
        MediaGalleryItem item = currentItem();
        if (item == null || conversationId == null || myUid == null || partnerUid == null
                || item.messageId == null) {
            Toast.makeText(this, "Forward is unavailable for this media", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent picker = new Intent(this, ConversationListActivity.class);
        picker.putExtra(ConversationListActivity.EXTRA_FORWARD_MODE, true);
        picker.putExtra(ConversationListActivity.EXTRA_FORWARD_MESSAGE_ID, item.messageId);
        picker.putExtra(ConversationListActivity.EXTRA_FORWARD_SOURCE_CONVERSATION, conversationId);
        picker.putExtra(ConversationListActivity.EXTRA_FORWARD_SOURCE_SENDER, "");
        picker.putExtra(ConversationListActivity.EXTRA_FORWARD_MEDIA_URL, item.url);
        picker.putExtra(ConversationListActivity.EXTRA_FORWARD_MEDIA_KEY, item.mediaKey);
        picker.putExtra(ConversationListActivity.EXTRA_FORWARD_MEDIA_TYPE, item.type);
        picker.putExtra(ConversationListActivity.EXTRA_FORWARD_MEDIA_CHUNKED, item.chunked);
        picker.putExtra(ConversationListActivity.EXTRA_FORWARD_CAPTION,
                item.caption != null ? item.caption : "");
        picker.putExtra(ConversationListActivity.EXTRA_FORWARD_TEXT, item.caption);
        picker.putExtra(ConversationListActivity.EXTRA_FORWARD_TIMESTAMP,
                item.timestamp > 0 ? item.timestamp : System.currentTimeMillis());
        startActivity(picker);
    }

    private void shareCurrent() {
        MediaGalleryItem item = currentItem();
        if (item == null || item.url == null) return;
        if (item.isVideo()) {
            File ready = activePlaybackFile;
            if (ready != null && ready.exists() && ready.length() > 0) {
                SecureShareHelper.shareVideo(this, ready);
                return;
            }
            if (!B2StorageHelper.isB2Path(item.url)) {
                Toast.makeText(this, "Cannot share this video", Toast.LENGTH_SHORT).show();
                return;
            }
            Toast.makeText(this, "Preparing\u2026", Toast.LENGTH_SHORT).show();
            File scratch;
            try {
                scratch = File.createTempFile("vid_share_", ".mp4", getCacheDir());
            } catch (Exception e) {
                Toast.makeText(this, "Share failed", Toast.LENGTH_SHORT).show();
                return;
            }
            B2StorageHelper.loadMediaToFile(this, item.url, item.mediaKey, scratch, item.chunked,
                    new B2StorageHelper.FileCallback() {
                        @Override public void onReady(File plainFile) {
                            if (isDestroyed() || isFinishing()) return;
                            SecureShareHelper.shareVideo(MediaGalleryActivity.this, plainFile);
                        }
                        @Override public void onError(Exception e) {
                            //noinspection ResultOfMethodCallIgnored
                            scratch.delete();
                            if (isDestroyed() || isFinishing()) return;
                            Toast.makeText(MediaGalleryActivity.this, "Share failed", Toast.LENGTH_SHORT).show();
                        }
                    });
            return;
        }

        // Photo share
        Toast.makeText(this, "Preparing\u2026", Toast.LENGTH_SHORT).show();
        final int rotDeg = currentRotationDegrees;
        if (B2StorageHelper.isB2Path(item.url)) {
            B2StorageHelper.loadMedia(this, item.url, item.mediaKey, new B2StorageHelper.MediaCallback() {
                @Override public void onLoaded(byte[] plainBytes) {
                    decodeExecutor.execute(() -> {
                        byte[] out = withRotationBaked(plainBytes, rotDeg);
                        runOnUiThread(() -> {
                            if (!isDestroyed() && !isFinishing()) {
                                SecureShareHelper.shareImage(MediaGalleryActivity.this, out);
                            }
                        });
                    });
                }
                @Override public void onError(Exception e) {
                    if (!isDestroyed() && !isFinishing()) {
                        Toast.makeText(MediaGalleryActivity.this, "Share failed", Toast.LENGTH_SHORT).show();
                    }
                }
            });
        } else {
            decodeExecutor.execute(() -> {
                try (InputStream in = new URL(item.url).openStream();
                     ByteArrayOutputStream buf = new ByteArrayOutputStream()) {
                    byte[] b = new byte[8192];
                    int r;
                    while ((r = in.read(b)) != -1) buf.write(b, 0, r);
                    byte[] out = withRotationBaked(buf.toByteArray(), rotDeg);
                    runOnUiThread(() -> {
                        if (!isDestroyed() && !isFinishing()) {
                            SecureShareHelper.shareImage(MediaGalleryActivity.this, out);
                        }
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> {
                        if (!isDestroyed() && !isFinishing()) {
                            Toast.makeText(MediaGalleryActivity.this, "Share failed", Toast.LENGTH_SHORT).show();
                        }
                    });
                }
            });
        }
    }

    private void saveCurrentToGallery() {
        MediaGalleryItem item = currentItem();
        if (item == null || item.url == null) return;
        Toast.makeText(this, "Saving\u2026", Toast.LENGTH_SHORT).show();

        if (item.isVideo()) {
            if (!B2StorageHelper.isB2Path(item.url)) {
                Toast.makeText(this, "Cannot save this video format", Toast.LENGTH_SHORT).show();
                return;
            }
            File ready = activePlaybackFile;
            if (ready != null && ready.exists() && ready.length() > 0) {
                decodeExecutor.execute(() -> writeVideoToGallery(ready, false));
                return;
            }
            File scratch;
            try {
                scratch = File.createTempFile("vid_save_", ".mp4", getCacheDir());
            } catch (Exception e) {
                Toast.makeText(this, "Save failed", Toast.LENGTH_SHORT).show();
                return;
            }
            B2StorageHelper.loadMediaToFile(this, item.url, item.mediaKey, scratch, item.chunked,
                    new B2StorageHelper.FileCallback() {
                        @Override public void onReady(File plainFile) {
                            decodeExecutor.execute(() -> writeVideoToGallery(plainFile, true));
                        }
                        @Override public void onError(Exception e) {
                            //noinspection ResultOfMethodCallIgnored
                            scratch.delete();
                            if (!isDestroyed() && !isFinishing()) {
                                Toast.makeText(MediaGalleryActivity.this, "Save failed", Toast.LENGTH_SHORT).show();
                            }
                        }
                    });
            return;
        }

        // Photo save
        final int rotDeg = currentRotationDegrees;
        if (B2StorageHelper.isB2Path(item.url)) {
            B2StorageHelper.loadMedia(this, item.url, item.mediaKey, new B2StorageHelper.MediaCallback() {
                @Override public void onLoaded(byte[] plainBytes) {
                    decodeExecutor.execute(() -> {
                        byte[] out = withRotationBaked(plainBytes, rotDeg);
                        writeImageToGallery(out);
                    });
                }
                @Override public void onError(Exception e) {
                    if (!isDestroyed() && !isFinishing()) {
                        Toast.makeText(MediaGalleryActivity.this, "Save failed", Toast.LENGTH_SHORT).show();
                    }
                }
            });
        } else {
            decodeExecutor.execute(() -> {
                try (InputStream in = new URL(item.url).openStream();
                     ByteArrayOutputStream buf = new ByteArrayOutputStream()) {
                    byte[] b = new byte[8192];
                    int r;
                    while ((r = in.read(b)) != -1) buf.write(b, 0, r);
                    writeImageToGallery(withRotationBaked(buf.toByteArray(), rotDeg));
                } catch (Exception e) {
                    runOnUiThread(() -> {
                        if (!isDestroyed() && !isFinishing()) {
                            Toast.makeText(MediaGalleryActivity.this, "Save failed", Toast.LENGTH_SHORT).show();
                        }
                    });
                }
            });
        }
    }

    private void writeImageToGallery(byte[] bytes) {
        try {
            String filename = "DuoShield_" + System.currentTimeMillis() + ".jpg";
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Images.Media.DISPLAY_NAME, filename);
            cv.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                cv.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/DuoShield");
                cv.put(MediaStore.Images.Media.IS_PENDING, 1);
            }
            Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) throw new Exception("MediaStore insert returned null");
            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                if (out == null) throw new Exception("openOutputStream returned null");
                out.write(bytes);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                cv.clear();
                cv.put(MediaStore.Images.Media.IS_PENDING, 0);
                getContentResolver().update(uri, cv, null, null);
            }
            MediaStoreWipeHelper.recordUri(this, uri);
            runOnUiThread(() -> {
                if (!isDestroyed() && !isFinishing()) {
                    Toast.makeText(this, "Saved to gallery", Toast.LENGTH_SHORT).show();
                }
            });
        } catch (Exception e) {
            Log.e(TAG, "Save image failed (" + LogRedact.error(e) + ")");
            runOnUiThread(() -> {
                if (!isDestroyed() && !isFinishing()) {
                    Toast.makeText(this, "Save failed", Toast.LENGTH_SHORT).show();
                }
            });
        }
    }

    private void writeVideoToGallery(File plainFile, boolean deleteAfter) {
        try {
            String filename = "DuoShield_" + System.currentTimeMillis() + ".mp4";
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Video.Media.DISPLAY_NAME, filename);
            cv.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                cv.put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/DuoShield");
                cv.put(MediaStore.Video.Media.IS_PENDING, 1);
            }
            Uri uri = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) throw new Exception("MediaStore insert returned null");
            try (InputStream in = new FileInputStream(plainFile);
                 OutputStream out = getContentResolver().openOutputStream(uri)) {
                if (out == null) throw new Exception("openOutputStream returned null");
                byte[] buf = new byte[256 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                cv.clear();
                cv.put(MediaStore.Video.Media.IS_PENDING, 0);
                getContentResolver().update(uri, cv, null, null);
            }
            MediaStoreWipeHelper.recordUri(this, uri);
            runOnUiThread(() -> {
                if (!isDestroyed() && !isFinishing()) {
                    Toast.makeText(this, "Saved to gallery", Toast.LENGTH_SHORT).show();
                }
            });
        } catch (Exception e) {
            Log.e(TAG, "Save video failed (" + LogRedact.error(e) + ")");
            runOnUiThread(() -> {
                if (!isDestroyed() && !isFinishing()) {
                    Toast.makeText(this, "Save failed", Toast.LENGTH_SHORT).show();
                }
            });
        } finally {
            if (deleteAfter && plainFile != null) {
                //noinspection ResultOfMethodCallIgnored
                plainFile.delete();
            }
        }
    }

    private byte[] withRotationBaked(byte[] src, int degrees) {
        if (src == null || degrees == 0) return src;
        android.graphics.Matrix m = new android.graphics.Matrix();
        m.postRotate(degrees);
        Bitmap full = null, rotated = null;
        try {
            full = BitmapFactory.decodeByteArray(src, 0, src.length);
            if (full == null) return src;
            rotated = Bitmap.createBitmap(full, 0, 0, full.getWidth(), full.getHeight(), m, true);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            rotated.compress(Bitmap.CompressFormat.JPEG, 95, out);
            return out.toByteArray();
        } catch (OutOfMemoryError oom) {
            Bitmap shown = activePhotoDisplayBitmap;
            if (shown != null && !shown.isRecycled()) {
                try {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    shown.compress(Bitmap.CompressFormat.JPEG, 95, out);
                    return out.toByteArray();
                } catch (OutOfMemoryError ignored) {
                    return src;
                }
            }
            return src;
        } catch (Exception e) {
            Log.w(TAG, "Rotate-on-export failed (" + LogRedact.error(e) + ")");
            return src;
        } finally {
            if (rotated != null && rotated != full) rotated.recycle();
            if (full != null && full != activePhotoBitmap && full != activePhotoDisplayBitmap) full.recycle();
        }
    }

    // ── Single-player video management ────────────────────────────────────────

    @UnstableApi
    private ExoPlayer buildPlayer() {
        boolean low = DevicePerformanceTier.get(this) == DevicePerformanceTier.LOW;
        DefaultTrackSelector trackSelector = new DefaultTrackSelector(this);
        if (low) {
            trackSelector.setParameters(trackSelector.buildUponParameters()
                    .setMaxVideoSize(854, 480)
                    .setMaxVideoFrameRate(30));
        }
        DefaultRenderersFactory renderersFactory = new DefaultRenderersFactory(this)
                .setEnableDecoderFallback(true);
        ExoPlayer.Builder builder = new ExoPlayer.Builder(this, renderersFactory)
                .setTrackSelector(trackSelector);
        if (low) {
            builder.setLoadControl(new DefaultLoadControl.Builder()
                    .setBufferDurationsMs(15_000, 30_000, 1_000, 2_000)
                    .build());
        }
        return builder.build();
    }

    @UnstableApi
    private void startVideoOnHolder(PageViewHolder holder, MediaGalleryItem item) {
        final int gen = videoLoadGeneration.incrementAndGet();
        holder.playerView.setControllerVisibilityListener(
                (PlayerView.ControllerVisibilityListener) visibility ->
                        syncChrome(visibility == View.VISIBLE));
        activePlayerView = holder.playerView;

        if (item.url == null) return;
        if (B2StorageHelper.isB2Path(item.url) && item.chunked) {
            holder.progress.setVisibility(View.VISIBLE);
            ExoPlayer p = buildPlayer();
            activePlayer = p;
            holder.playerView.setPlayer(p);
            p.addListener(new Player.Listener() {
                @Override public void onPlaybackStateChanged(int state) {
                    if (videoLoadGeneration.get() != gen) return;
                    if (state == Player.STATE_READY || state == Player.STATE_ENDED) {
                        holder.progress.setVisibility(View.GONE);
                    } else if (state == Player.STATE_BUFFERING) {
                        holder.progress.setVisibility(View.VISIBLE);
                    }
                }
                @Override public void onPlayerError(@NonNull PlaybackException error) {
                    if (videoLoadGeneration.get() != gen) return;
                    holder.progress.setVisibility(View.GONE);
                    if (!isDestroyed() && !isFinishing()) {
                        Toast.makeText(MediaGalleryActivity.this, "Failed to play video", Toast.LENGTH_SHORT).show();
                    }
                }
            });
            MediaItem mi = MediaItem.fromUri(
                    Uri.fromParts(ChunkedMediaDataSource.SCHEME, item.url, null));
            p.setMediaSource(new ProgressiveMediaSource.Factory(
                    new ChunkedMediaDataSource.Factory(item.url, item.mediaKey))
                    .createMediaSource(mi));
            p.prepare();
            p.play();
            return;
        }

        if (B2StorageHelper.isB2Path(item.url)) {
            holder.progress.setVisibility(View.VISIBLE);
            File dest;
            try {
                dest = File.createTempFile("vid_view_", ".mp4", getCacheDir());
            } catch (Exception e) {
                holder.progress.setVisibility(View.GONE);
                Toast.makeText(this, "Failed to prepare video", Toast.LENGTH_SHORT).show();
                return;
            }
            activePlaybackFile = dest;
            B2StorageHelper.loadMediaToFile(this, item.url, item.mediaKey, dest,
                    new B2StorageHelper.FileCallback() {
                        @Override public void onReady(File plainFile) {
                            if (isDestroyed() || isFinishing() || videoLoadGeneration.get() != gen) {
                                //noinspection ResultOfMethodCallIgnored
                                plainFile.delete();
                                return;
                            }
                            holder.progress.setVisibility(View.GONE);
                            ExoPlayer p = buildPlayer();
                            activePlayer = p;
                            holder.playerView.setPlayer(p);
                            p.setMediaItem(MediaItem.fromUri(Uri.fromFile(plainFile)));
                            p.prepare();
                            p.play();
                        }
                        @Override public void onError(Exception e) {
                            //noinspection ResultOfMethodCallIgnored
                            dest.delete();
                            if (isDestroyed() || isFinishing() || videoLoadGeneration.get() != gen) return;
                            holder.progress.setVisibility(View.GONE);
                            Toast.makeText(MediaGalleryActivity.this, "Failed to load video", Toast.LENGTH_SHORT).show();
                        }
                    });
        } else {
            holder.progress.setVisibility(View.GONE);
            ExoPlayer p = buildPlayer();
            activePlayer = p;
            holder.playerView.setPlayer(p);
            p.setMediaItem(MediaItem.fromUri(Uri.parse(item.url)));
            p.prepare();
            p.play();
        }
    }

    private void releaseActiveVideo() {
        videoLoadGeneration.incrementAndGet();
        if (activePlayerView != null) {
            activePlayerView.setPlayer(null);
            activePlayerView.setControllerVisibilityListener((PlayerView.ControllerVisibilityListener) null);
            activePlayerView = null;
        }
        if (activePlayer != null) {
            try {
                activePlayer.stop();
                activePlayer.release();
            } catch (Exception ignored) {}
            activePlayer = null;
        }
        if (activePlaybackFile != null) {
            //noinspection ResultOfMethodCallIgnored
            activePlaybackFile.delete();
            activePlaybackFile = null;
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (activePlayer != null) {
            activePlayer.pause();
        }
    }

    @Override
    protected void onDestroy() {
        releaseActiveVideo();
        decodeExecutor.shutdownNow();
        if (!isChangingConfigurations()) {
            MediaGalleryItem.Store.clear(sessionToken);
        }
        super.onDestroy();
    }

    // ── Pager Adapter ─────────────────────────────────────────────────────────

    private static int calculateInSampleSize(BitmapFactory.Options options, int reqW, int reqH) {
        int rawH = options.outHeight;
        int rawW = options.outWidth;
        if (reqW <= 0 || reqH <= 0) return 1;
        int inSampleSize = 1;
        if (rawH > reqH || rawW > reqW) {
            int halfH = rawH / 2;
            int halfW = rawW / 2;
            while ((halfH / inSampleSize) >= reqH && (halfW / inSampleSize) >= reqW) {
                inSampleSize *= 2;
            }
        }
        return inSampleSize;
    }

    static final class PageViewHolder extends RecyclerView.ViewHolder {
        final PhotoView photoView;
        final PlayerView playerView;
        final ProgressBar progress;
        String boundUrl;
        Bitmap decodedBitmap;

        PageViewHolder(@NonNull View itemView) {
            super(itemView);
            photoView  = itemView.findViewById(R.id.page_photo_view);
            playerView = itemView.findViewById(R.id.page_player_view);
            progress   = itemView.findViewById(R.id.page_progress);
        }
    }

    private final class GalleryAdapter extends RecyclerView.Adapter<PageViewHolder> {

        @NonNull
        @Override
        public PageViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_media_gallery_page, parent, false);
            return new PageViewHolder(v);
        }

        @Override
        public void onBindViewHolder(@NonNull PageViewHolder h, int position) {
            MediaGalleryItem item = items.get(position);
            h.boundUrl = item.url;
            h.decodedBitmap = null;
            h.playerView.setPlayer(null);
            h.playerView.setRotation(0f);

            if (item.isVideo()) {
                h.photoView.setVisibility(View.GONE);
                h.playerView.setVisibility(View.VISIBLE);
                h.progress.setVisibility(View.GONE);
            } else {
                h.playerView.setVisibility(View.GONE);
                h.photoView.setVisibility(View.VISIBLE);
                h.photoView.setImageDrawable(null);
                h.photoView.setAllowParentInterceptOnEdge(true);
                h.photoView.setOnPhotoTapListener((view, x, y) -> toggleChrome());
                h.photoView.setOnOutsidePhotoTapListener(view -> toggleChrome());
                loadPhotoIntoHolder(h, item, position);
            }
        }

        @Override
        public void onViewRecycled(@NonNull PageViewHolder h) {
            super.onViewRecycled(h);
            if (h.playerView == activePlayerView) {
                releaseActiveVideo();
            }
            h.boundUrl = null;
            h.decodedBitmap = null;
            h.photoView.setImageDrawable(null);
        }

        @Override
        public int getItemCount() {
            return items != null ? items.size() : 0;
        }

        private void loadPhotoIntoHolder(PageViewHolder h, MediaGalleryItem item, int position) {
            if (item.url == null) return;
            h.progress.setVisibility(View.VISIBLE);
            final String expectedUrl = item.url;

            if (B2StorageHelper.isB2Path(item.url)) {
                byte[] cached = B2StorageHelper.getCached(item.url);
                if (cached != null) {
                    decodeAndBind(h, cached, expectedUrl, position);
                    return;
                }
                B2StorageHelper.loadMedia(MediaGalleryActivity.this, item.url, item.mediaKey,
                        new B2StorageHelper.MediaCallback() {
                            @Override public void onLoaded(byte[] plainBytes) {
                                decodeAndBind(h, plainBytes, expectedUrl, position);
                            }
                            @Override public void onError(Exception e) {
                                if (isDestroyed() || isFinishing()) return;
                                if (!expectedUrl.equals(h.boundUrl)) return;
                                h.progress.setVisibility(View.GONE);
                                Log.e(TAG, "Gallery photo load error (" + LogRedact.error(e) + ")");
                                Toast.makeText(MediaGalleryActivity.this,
                                        "Failed to load image", Toast.LENGTH_SHORT).show();
                            }
                        });
            } else {
                h.progress.setVisibility(View.GONE);
                Glide.with(MediaGalleryActivity.this).load(item.url).into(h.photoView);
            }
        }

        private void decodeAndBind(PageViewHolder h, byte[] plainBytes,
                                   String expectedUrl, int position) {
            if (isDestroyed() || isFinishing() || decodeExecutor.isShutdown()) return;
            int reqW = h.photoView.getWidth() > 0 ? h.photoView.getWidth()
                    : getResources().getDisplayMetrics().widthPixels;
            int reqH = h.photoView.getHeight() > 0 ? h.photoView.getHeight()
                    : getResources().getDisplayMetrics().heightPixels;
            decodeExecutor.execute(() -> {
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(plainBytes, 0, plainBytes.length, opts);
                opts.inSampleSize = calculateInSampleSize(opts, reqW, reqH);
                opts.inJustDecodeBounds = false;
                Bitmap bmp = BitmapFactory.decodeByteArray(plainBytes, 0, plainBytes.length, opts);
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing() || !expectedUrl.equals(h.boundUrl)) return;
                    h.progress.setVisibility(View.GONE);
                    if (bmp != null) {
                        h.decodedBitmap = bmp;
                        h.photoView.setImageBitmap(bmp);
                        if (position == currentPosition) {
                            activePhotoBitmap = bmp;
                        }
                    } else {
                        Glide.with(MediaGalleryActivity.this).load(plainBytes).into(h.photoView);
                    }
                });
            });
        }
    }
}
