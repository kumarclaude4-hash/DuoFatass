package com.duoshield.app.ui;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Toast;
import androidx.activity.result.ActivityResult;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.widget.Toolbar;
import com.duoshield.app.BaseActivity;
import com.duoshield.app.ChatMediaActivity;
import com.duoshield.app.R;
import com.duoshield.app.ui.KeyOrbitView;
import com.duoshield.app.contacts.AccountIdValidator;
import com.duoshield.app.contacts.ContactManager;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.tabs.TabLayout;
import com.google.android.material.textfield.TextInputEditText;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.WriterException;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import com.journeyapps.barcodescanner.BarcodeEncoder;
import com.journeyapps.barcodescanner.ScanContract;
import com.journeyapps.barcodescanner.ScanIntentResult;
import com.journeyapps.barcodescanner.ScanOptions;
import java.io.InputStream;

/**
 * "New Message" screen — adds a contact by Account ID, QR camera scan,
 * gallery QR image, or deep-link (duoshield://add/{id}).
 *
 * Features:
 *  - Tab 0 "Enter Account ID": type/paste ID; Copy + QR + Share own ID buttons.
 *  - Tab 1 "Scan QR Code": camera scan OR pick from gallery.
 *  - Clipboard auto-paste on open when clipboard holds a valid ID.
 *  - Deep-link handling: duoshield://add/{userId}.
 */
public class AddContactActivity extends BaseActivity {

    private ContactManager              contactManager;
    private String                      myUserId;

    private TextInputEditText           etPartnerUserId;
    private LinearLayout                tabEnterIdContent;
    private LinearLayout                tabScanQrContent;
    private LinearProgressIndicator     progressPairing;
    private MaterialButton              btnPair;
    private MaterialButton              btnScanQr;
    private MaterialButton              btnGallery;
    private View                        keyOrbitFrame;
    private KeyOrbitView                keyOrbitView;

    private final ActivityResultLauncher<ScanOptions> scanLauncher =
            registerForActivityResult(new ScanContract(), this::onScanResult);

    private final ActivityResultLauncher<Intent> galleryLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(),
                    this::onGalleryResult);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_pairing);

        Toolbar toolbar = findViewById(R.id.toolbar);
        if (toolbar != null) {
            setSupportActionBar(toolbar);
            if (getSupportActionBar() != null) {
                getSupportActionBar().setTitle("New Message");
                getSupportActionBar().setDisplayHomeAsUpEnabled(true);
            }
            toolbar.setNavigationOnClickListener(v -> navigateBack());
        }

        contactManager    = new ContactManager(this);
        etPartnerUserId   = findViewById(R.id.etPartnerCode);
        tabEnterIdContent = findViewById(R.id.tabEnterIdContent);
        tabScanQrContent  = findViewById(R.id.tabScanQrContent);
        progressPairing   = findViewById(R.id.progressPairing);
        btnPair           = findViewById(R.id.btnPair);
        btnScanQr         = findViewById(R.id.btnScanQr);
        btnGallery        = findViewById(R.id.btnGallery);
        keyOrbitFrame     = findViewById(R.id.keyOrbitFrame);
        keyOrbitView      = findViewById(R.id.keyOrbitView);

        SharedPreferences prefs = getSharedPreferences("duoshield_prefs", MODE_PRIVATE);
        myUserId = prefs.getString("my_user_id", null);

        // Exported deep-link activity guard: if launched externally before sign-in/onboarding,
        // route through SplashActivity instead of exposing AddContactActivity unauthenticated.
        if (com.google.firebase.auth.FirebaseAuth.getInstance().getCurrentUser() == null
                && (myUserId == null || myUserId.isEmpty())) {
            Intent splash = new Intent(this, com.duoshield.app.SplashActivity.class);
            splash.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            startActivity(splash);
            finish();
            return;
        }

        android.widget.TextView tvMyCode = findViewById(R.id.tvMyCode);
        if (tvMyCode != null) {
            tvMyCode.setText(myUserId != null ? myUserId : "—");
        }

        // Tab switching
        TabLayout tabLayout = findViewById(R.id.tabLayout);
        if (tabLayout != null) {
            tabLayout.addTab(tabLayout.newTab().setText("Enter Account ID"));
            tabLayout.addTab(tabLayout.newTab().setText("Scan QR Code"));
            tabLayout.addOnTabSelectedListener(new TabLayout.OnTabSelectedListener() {
                @Override public void onTabSelected(TabLayout.Tab tab) { showTab(tab.getPosition()); }
                @Override public void onTabUnselected(TabLayout.Tab tab) {}
                @Override public void onTabReselected(TabLayout.Tab tab) {}
            });
        }

        // My ID buttons
        MaterialButton btnCopy = findViewById(R.id.btnCopyCode);
        if (btnCopy   != null) btnCopy.setOnClickListener(v -> copyMyId());

        MaterialButton btnShowQr = findViewById(R.id.btnShowQr);
        if (btnShowQr != null) btnShowQr.setOnClickListener(v -> showQrDialog());

        MaterialButton btnShare = findViewById(R.id.btnShare);
        if (btnShare  != null) btnShare.setOnClickListener(v -> shareMyId());

        // Scan tab buttons
        if (btnScanQr  != null) btnScanQr.setOnClickListener(v -> launchScanner());
        if (btnGallery != null) btnGallery.setOnClickListener(v -> launchGallery());

        // Next / Add Contact
        if (btnPair != null) {
            btnPair.setOnClickListener(v -> {
                String id = readPartnerInput();
                if (id.isEmpty()) {
                    Toast.makeText(this, "Enter your contact's Account ID.", Toast.LENGTH_SHORT).show();
                    return;
                }
                startAddContact(id);
            });
        }

        // Auto-paste clipboard if it holds a valid account ID
        tryPasteFromClipboard();

        // Handle deep-link: duoshield://add/<userId>
        handleDeepLink(getIntent());
    }

    // ── Deep link ─────────────────────────────────────────────────────────────

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleDeepLink(intent);
    }

    private void handleDeepLink(Intent intent) {
        if (intent == null) return;
        Uri data = intent.getData();
        if (data == null) return;
        // S08-L1 + Leap #23: deep links are attacker-controlled input from exported
        // ACTION_VIEW intents. Require exact action/scheme/host/single-segment path
        // plus canonical Account ID validation.
        String rawUserId = AccountIdValidator.parseDeepLinkAccountId(
                intent.getAction(), data.getScheme(), data.getHost(), data.getPath());
        String userId = AccountIdValidator.canonicalizeOrNull(rawUserId);
        if (userId != null && etPartnerUserId != null) {
            etPartnerUserId.setText(userId);
            Toast.makeText(this, "Account ID loaded from link", Toast.LENGTH_SHORT).show();
        } else if (Intent.ACTION_VIEW.equals(intent.getAction())) {
            Toast.makeText(this, "That link doesn't contain a valid Account ID.", Toast.LENGTH_SHORT).show();
        }
    }

    // ── Clipboard auto-paste ──────────────────────────────────────────────────

    private void tryPasteFromClipboard() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) return;
            ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return;
            CharSequence text = clip.getItemAt(0).getText();
            if (text == null) return;
            // S08-L1: shared with handleDeepLink() via AccountIdValidator so both entry
            // points enforce the identical canonical Account ID shape instead of
            // maintaining two copies of the format regex that could drift apart.
            String canonical = AccountIdValidator.canonicalizeOrNull(text.toString());
            if (canonical != null) {
                if (etPartnerUserId != null &&
                        (etPartnerUserId.getText() == null
                                || etPartnerUserId.getText().toString().isEmpty())) {
                    etPartnerUserId.setText(canonical);
                    Toast.makeText(this, "Account ID pasted from clipboard", Toast.LENGTH_SHORT).show();
                }
            }
        } catch (Exception ignored) {}
    }

    // ── Tabs ──────────────────────────────────────────────────────────────────

    private void showTab(int position) {
        if (tabEnterIdContent == null || tabScanQrContent == null) return;
        tabEnterIdContent.setVisibility(position == 0 ? View.VISIBLE : View.GONE);
        tabScanQrContent .setVisibility(position == 1 ? View.VISIBLE : View.GONE);
    }

    // ── My ID actions ─────────────────────────────────────────────────────────

    private void copyMyId() {
        if (myUserId == null || myUserId.isEmpty()) return;
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            ClipData clip = ClipData.newPlainText("user_id", myUserId);
            com.duoshield.app.util.ClipboardHelper.markSensitive(clip); // S08-L2
            cm.setPrimaryClip(clip);
        }
        Toast.makeText(this, "Account ID copied!", Toast.LENGTH_SHORT).show();
    }

    private void shareMyId() {
        if (myUserId == null || myUserId.isEmpty() || "—".equals(myUserId)) {
            Toast.makeText(this, "Your Account ID isn't ready yet.", Toast.LENGTH_SHORT).show();
            return;
        }
        String deepLink   = "duoshield://add/" + myUserId;
        String shareText  = "Add me on DuoShield!\n\n"
                + "Account ID: " + myUserId + "\n\n"
                + "Tap to open: " + deepLink;
        Intent shareIntent = new Intent(Intent.ACTION_SEND);
        shareIntent.setType("text/plain");
        shareIntent.putExtra(Intent.EXTRA_TEXT, shareText);
        startActivity(Intent.createChooser(shareIntent, "Share Account ID via…"));
    }

    private void showQrDialog() {
        if (myUserId == null || myUserId.isEmpty() || "—".equals(myUserId)) {
            Toast.makeText(this, "Your Account ID isn't ready yet. Restart the app.", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            BarcodeEncoder encoder = new BarcodeEncoder();
            Bitmap bitmap = encoder.encodeBitmap(myUserId, BarcodeFormat.QR_CODE, 600, 600);

            int dp16 = dp(16), dp8 = dp(8);

            LinearLayout container = new LinearLayout(this);
            container.setOrientation(LinearLayout.VERTICAL);
            container.setPadding(dp16, dp8, dp16, dp8);

            android.widget.TextView subtitle = new android.widget.TextView(this);
            subtitle.setText("Share your QR code or Account ID with your contact.");
            subtitle.setTextSize(13f);
            subtitle.setTextColor(0xFFC8C2D8);
            subtitle.setGravity(Gravity.CENTER_HORIZONTAL);
            subtitle.setPadding(0, 0, 0, dp16);
            container.addView(subtitle);

            ImageView qrView = new ImageView(this);
            qrView.setImageBitmap(bitmap);
            qrView.setBackgroundColor(Color.WHITE);
            int size = dp(260);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
            lp.gravity = Gravity.CENTER_HORIZONTAL;
            lp.setMargins(0, 0, 0, dp8);
            qrView.setLayoutParams(lp);
            container.addView(qrView);

            android.widget.TextView idLabel = new android.widget.TextView(this);
            idLabel.setText(myUserId);
            idLabel.setTextSize(15f);
            idLabel.setTypeface(android.graphics.Typeface.MONOSPACE);
            idLabel.setTextColor(0xFFF4F1FA);
            idLabel.setGravity(Gravity.CENTER_HORIZONTAL);
            idLabel.setLetterSpacing(0.06f);
            idLabel.setPadding(0, dp8, 0, 0);
            container.addView(idLabel);

            new AlertDialog.Builder(this)
                    .setTitle("Your QR Code")
                    .setView(container)
                    .setPositiveButton("Done", null)
                    .setNeutralButton("Share", (d, w) -> shareMyId())
                    .setNegativeButton("Copy ID", (d, w) -> copyMyId())
                    .show();

        } catch (WriterException e) {
            Toast.makeText(this, "Could not generate QR code.", Toast.LENGTH_SHORT).show();
        }
    }

    // ── Camera QR scan ────────────────────────────────────────────────────────

    private void launchScanner() {
        ScanOptions options = new ScanOptions();
        options.setDesiredBarcodeFormats(ScanOptions.QR_CODE);
        options.setPrompt("Scan your contact's DuoShield QR code");
        options.setBeepEnabled(false);
        options.setBarcodeImageEnabled(false);
        options.setOrientationLocked(false);
        scanLauncher.launch(options);
    }

    private void onScanResult(ScanIntentResult result) {
        if (result == null || result.getContents() == null) return;
        String canonical = AccountIdValidator.extractFromQrPayload(result.getContents());
        if (canonical == null) {
            Toast.makeText(this, "QR code doesn't contain a valid DuoShield Account ID.",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (etPartnerUserId != null) etPartnerUserId.setText(canonical);
        TabLayout tabLayout = findViewById(R.id.tabLayout);
        if (tabLayout != null && tabLayout.getTabAt(0) != null) {
            tabLayout.selectTab(tabLayout.getTabAt(0));
        }
        startAddContact(canonical);
    }

    // ── Gallery QR scan ───────────────────────────────────────────────────────

    private void launchGallery() {
        Intent intent = new Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI);
        intent.setType("image/*");
        galleryLauncher.launch(intent);
    }

    private void onGalleryResult(ActivityResult result) {
        if (result.getResultCode() != RESULT_OK || result.getData() == null) return;
        Uri imageUri = result.getData().getData();
        if (imageUri == null) return;

        showLoading(true);
        setInputsEnabled(false);

        new Thread(() -> {
            try {
                String decoded = decodeQrFromUri(imageUri);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    showLoading(false);
                    setInputsEnabled(true);
                    if (decoded == null || decoded.isEmpty()) {
                        Toast.makeText(this, "No QR code found in the selected image.",
                                Toast.LENGTH_SHORT).show();
                        return;
                    }
                    String canonical = AccountIdValidator.extractFromQrPayload(decoded);
                    if (canonical == null) {
                        Toast.makeText(this, "QR code doesn't contain a valid DuoShield Account ID.",
                                Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (etPartnerUserId != null) etPartnerUserId.setText(canonical);
                    TabLayout tabLayout = findViewById(R.id.tabLayout);
                    if (tabLayout != null && tabLayout.getTabAt(0) != null) {
                        tabLayout.selectTab(tabLayout.getTabAt(0));
                    }
                    startAddContact(canonical);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    showLoading(false);
                    setInputsEnabled(true);
                    Toast.makeText(this, "Could not read QR from image. Try a clearer photo.",
                            Toast.LENGTH_SHORT).show();
                });
            }
        }, "qr-gallery-decode").start();
    }

    /** Decodes a QR code from a gallery image URI using ZXing (bounded downsample). */
    private String decodeQrFromUri(Uri uri) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream isBounds = getContentResolver().openInputStream(uri)) {
            if (isBounds == null) throw new Exception("Cannot open image");
            BitmapFactory.decodeStream(isBounds, null, bounds);
        }
        int sampleSize = 1;
        int maxDim = Math.max(bounds.outWidth, bounds.outHeight);
        while (maxDim / sampleSize > 2048) {
            sampleSize *= 2;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sampleSize;
        Bitmap bitmap;
        try (InputStream is = getContentResolver().openInputStream(uri)) {
            if (is == null) throw new Exception("Cannot open image");
            bitmap = BitmapFactory.decodeStream(is, null, opts);
        }
        if (bitmap == null) throw new Exception("Cannot decode image");

        int   width  = bitmap.getWidth();
        int   height = bitmap.getHeight();
        int[] pixels = new int[width * height];
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
        bitmap.recycle();

        RGBLuminanceSource source = new RGBLuminanceSource(width, height, pixels);
        BinaryBitmap       binary = new BinaryBitmap(new HybridBinarizer(source));
        Result             qr     = new QRCodeReader().decode(binary);
        return qr.getText();
    }

    // ── Contact creation ──────────────────────────────────────────────────────

    private String readPartnerInput() {
        if (etPartnerUserId == null || etPartnerUserId.getText() == null) return "";
        return etPartnerUserId.getText().toString().trim();
    }

    private void startAddContact(String partnerId) {
        showLoading(true);
        setInputsEnabled(false);
        if (keyOrbitFrame != null) keyOrbitFrame.setVisibility(View.VISIBLE);

        contactManager.addContact(partnerId, new ContactManager.ContactCallback() {
            @Override
            public void onAdded(String chatId, String partnerUid, String partnerDisplayName) {
                runOnUiThread(() -> {
                    if (keyOrbitFrame != null) keyOrbitFrame.setVisibility(View.GONE);
                    openChat(chatId, partnerUid);
                });
            }

            @Override
            public void onError(String message) {
                runOnUiThread(() -> {
                    if (keyOrbitFrame != null) keyOrbitFrame.setVisibility(View.GONE);
                    showLoading(false);
                    setInputsEnabled(true);
                    Toast.makeText(AddContactActivity.this, message, Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private void openChat(String chatId, String partnerUid) {
        Intent i = new Intent(this, ChatMediaActivity.class);
        i.putExtra("conversation_id", chatId);
        i.putExtra("partner_uid", partnerUid);
        startActivity(i);
        finish();
    }

    // ── UI helpers ────────────────────────────────────────────────────────────

    private void showLoading(boolean show) {
        if (progressPairing != null)
            progressPairing.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    private void setInputsEnabled(boolean enabled) {
        if (btnPair         != null) btnPair.setEnabled(enabled);
        if (btnScanQr       != null) btnScanQr.setEnabled(enabled);
        if (btnGallery      != null) btnGallery.setEnabled(enabled);
        if (etPartnerUserId != null) etPartnerUserId.setEnabled(enabled);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
