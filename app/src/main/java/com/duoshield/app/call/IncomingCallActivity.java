package com.duoshield.app.call;

import android.Manifest;
import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.KeyguardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.duoshield.app.R;
import com.duoshield.app.db.AppDatabase;
import com.duoshield.app.db.CallRecord;
import com.duoshield.app.notifications.NotificationStyler;
import com.google.firebase.firestore.FirebaseFirestore;
import com.google.firebase.firestore.ListenerRegistration;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Full-screen incoming call screen, shown over the lock screen.
 *
 * <p>Auto-times out after 30 seconds, writing {@code status: "timeout"} and
 * showing a missed-call notification.
 */
public class IncomingCallActivity extends AppCompatActivity {

    private static final String TAG = "IncomingCallActivity";
    public static final String EXTRA_CALL_ID     = "call_id";
    public static final String EXTRA_CALLER_ID   = "caller_id";
    public static final String EXTRA_CALLER_NAME = "caller_name";
    public static final String EXTRA_IS_VIDEO    = "is_video";

    private static final int TIMEOUT_SECONDS    = 30;
    private static final int REQUEST_CALL_PERMS = 101;

    private String callId;
    private String callerId;
    private String callerName;
    private boolean isVideo;

    private Ringtone ringtone;
    private Vibrator vibrator;
    private boolean ringerSilenced = false;
    private boolean silencingKeyDown = false;
    private AnimatorSet pulseAnimator;
    private final Handler timeoutHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService historyExecutor = Executors.newSingleThreadExecutor();
    private ListenerRegistration callStateListener;
    private boolean handled = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        callId     = getIntent().getStringExtra(EXTRA_CALL_ID);
        callerId   = getIntent().getStringExtra(EXTRA_CALLER_ID);
        callerName = getIntent().getStringExtra(EXTRA_CALLER_NAME);
        isVideo    = getIntent().getBooleanExtra(EXTRA_IS_VIDEO, false);

        if (callerName == null || callerName.trim().isEmpty()) {
            callerName = "Unknown";
        } else {
            callerName = callerName.trim();
        }

        // Clear the ringing notification once this screen handles the call so it
        // cannot stay stuck over the active call or double-ring in parallel.
        NotificationStyler.cancelIncomingCall(this, callId);

        // Handle notification "Decline" BEFORE waking the screen or inflating the UI
        // so tapping Decline from the shade never flashes a full-screen activity.
        if (getIntent().getBooleanExtra("auto_decline", false)) {
            declineCall();
            return;
        }

        // Show over the lock screen
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(
                    android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED |
                    android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON |
                    android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }

        setContentView(R.layout.activity_incoming_call);
        applySystemBarInsets();

        TextView tvName    = findViewById(R.id.tvIncomingCallerName);
        TextView tvType    = findViewById(R.id.tvIncomingCallType);
        TextView tvInitial = findViewById(R.id.tvIncomingAvatarInitial);

        tvName.setText(callerName);
        tvInitial.setText(callerName.substring(0, 1).toUpperCase(Locale.US));

        TextView tvSafetyWarning = findViewById(R.id.tvIncomingSafetyWarning);
        if (tvSafetyWarning != null && callerId != null && !callerId.isEmpty()) {
            com.duoshield.app.security.SafetyNumberSendPolicy.BadgeState trustState =
                    com.duoshield.app.security.SafetyNumberSendPolicy.evaluateBadge(
                            false,
                            com.duoshield.app.util.VerificationStore.isMismatch(this, callerId),
                            com.duoshield.app.util.VerificationStore.isSafetyNumberChanged(this, callerId));
            if (trustState == com.duoshield.app.security.SafetyNumberSendPolicy.BadgeState.QR_MISMATCH) {
                tvSafetyWarning.setVisibility(View.VISIBLE);
                tvSafetyWarning.setText(R.string.incoming_call_safety_qr_mismatch);
                tvSafetyWarning.setTextColor(android.graphics.Color.WHITE);
                if (tvSafetyWarning.getBackground() != null) {
                    tvSafetyWarning.getBackground().mutate().setTint(
                            ContextCompat.getColor(this, R.color.ds_danger));
                }
            } else if (trustState == com.duoshield.app.security.SafetyNumberSendPolicy.BadgeState.KEY_CHANGED) {
                tvSafetyWarning.setVisibility(View.VISIBLE);
                tvSafetyWarning.setText(R.string.incoming_call_safety_key_changed);
                tvSafetyWarning.setTextColor(0xFF1A1200);
                if (tvSafetyWarning.getBackground() != null) {
                    tvSafetyWarning.getBackground().mutate().setTint(
                            ContextCompat.getColor(this, R.color.ds_warning));
                }
            }
        }
        tvType.setText(isVideo ? "Incoming video call" : "Incoming voice call");

        ImageView btnAccept  = findViewById(R.id.btnAcceptCall);
        ImageView btnDecline = findViewById(R.id.btnDeclineCall);
        if (isVideo) {
            btnAccept.setImageResource(R.drawable.ic_videocam);
            btnAccept.setContentDescription("Accept video call");
        }

        btnAccept.setOnClickListener(v -> acceptCall());
        btnDecline.setOnClickListener(v -> declineCall());

        watchCallerCancel();

        if (getIntent().getBooleanExtra("auto_answer", false)) {
            acceptCall();
            return;
        }

        startPulseAnimation();
        startRinging();
        startTimeout();
    }

    private void applySystemBarInsets() {
        View root = findViewById(R.id.incomingCallRoot);
        View actionsBar = findViewById(R.id.incomingActionsBar);
        if (root == null) return;
        final int baseRootTop = root.getPaddingTop();
        final int baseActionsBottom = actionsBar != null ? actionsBar.getPaddingBottom() : 0;
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(v.getPaddingLeft(), baseRootTop + bars.top,
                    v.getPaddingRight(), v.getPaddingBottom());
            if (actionsBar != null) {
                actionsBar.setPadding(actionsBar.getPaddingLeft(), actionsBar.getPaddingTop(),
                        actionsBar.getPaddingRight(), baseActionsBottom + bars.bottom);
            }
            return insets;
        });
    }

    private void startPulseAnimation() {
        View outer = findViewById(R.id.incomingPulseOuter);
        View inner = findViewById(R.id.incomingPulseInner);
        if (outer == null || inner == null) return;
        stopPulseAnimation();

        ObjectAnimator innerScaleX = ObjectAnimator.ofFloat(inner, View.SCALE_X, 0.88f, 1.16f);
        ObjectAnimator innerScaleY = ObjectAnimator.ofFloat(inner, View.SCALE_Y, 0.88f, 1.16f);
        ObjectAnimator innerAlpha  = ObjectAnimator.ofFloat(inner, View.ALPHA, 0.55f, 0.0f);
        for (ObjectAnimator a : new ObjectAnimator[]{innerScaleX, innerScaleY, innerAlpha}) {
            a.setDuration(1500);
            a.setRepeatCount(ValueAnimator.INFINITE);
            a.setRepeatMode(ValueAnimator.RESTART);
        }

        ObjectAnimator outerScaleX = ObjectAnimator.ofFloat(outer, View.SCALE_X, 0.92f, 1.24f);
        ObjectAnimator outerScaleY = ObjectAnimator.ofFloat(outer, View.SCALE_Y, 0.92f, 1.24f);
        ObjectAnimator outerAlpha  = ObjectAnimator.ofFloat(outer, View.ALPHA, 0.35f, 0.0f);
        for (ObjectAnimator a : new ObjectAnimator[]{outerScaleX, outerScaleY, outerAlpha}) {
            a.setDuration(1500);
            a.setStartDelay(350);
            a.setRepeatCount(ValueAnimator.INFINITE);
            a.setRepeatMode(ValueAnimator.RESTART);
        }

        pulseAnimator = new AnimatorSet();
        pulseAnimator.setInterpolator(new AccelerateDecelerateInterpolator());
        pulseAnimator.playTogether(
                innerScaleX, innerScaleY, innerAlpha,
                outerScaleX, outerScaleY, outerAlpha);
        pulseAnimator.start();
    }

    private void stopPulseAnimation() {
        if (pulseAnimator != null) {
            pulseAnimator.cancel();
            pulseAnimator = null;
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int keyCode = event.getKeyCode();
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && !ringerSilenced) {
                // Hardware volume button silences the ringtone/vibration without declining the call.
                ringerSilenced = true;
                silencingKeyDown = true;
                stopRinging();
                return true;
            }
            if (event.getAction() == KeyEvent.ACTION_UP && silencingKeyDown) {
                silencingKeyDown = false;
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent == null) return;
        setIntent(intent);
        NotificationStyler.cancelIncomingCall(this, callId);
        if (intent.getBooleanExtra("auto_decline", false)) {
            declineCall();
        } else if (intent.getBooleanExtra("auto_answer", false)) {
            acceptCall();
        }
    }

    private void startRinging() {
        ringerSilenced = false;
        try {
            Uri ringtoneUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
            ringtone = RingtoneManager.getRingtone(this, ringtoneUri);
            if (ringtone != null) {
                ringtone.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build());
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    ringtone.setLooping(true);
                }
                ringtone.play();
            }
        } catch (Exception e) {
            Log.w(TAG, "Ringtone failed: " + com.duoshield.app.util.LogRedact.error(e));
        }

        vibrator = (Vibrator) getSystemService(VIBRATOR_SERVICE);
        if (vibrator != null && vibrator.hasVibrator()) {
            long[] pattern = {0, 500, 500};
            vibrator.vibrate(VibrationEffect.createWaveform(pattern, 0));
        }
    }

    private void stopRinging() {
        try { if (ringtone != null && ringtone.isPlaying()) ringtone.stop(); } catch (Exception ignored) {}
        try { if (vibrator != null) vibrator.cancel(); } catch (Exception ignored) {}
    }

    private void startTimeout() {
        timeoutHandler.postDelayed(() -> {
            if (!handled) {
                Log.d(TAG, "Call timed out after " + TIMEOUT_SECONDS + "s");
                onTimeout();
            }
        }, TIMEOUT_SECONDS * 1000L);
    }

    /**
     * FIX #2: Check RECORD_AUDIO (and CAMERA for video) before launching CallActivity.
     * The outgoing-call path already does this; this closes the gap on the callee side.
     */
    private void acceptCall() {
        if (handled) return;

        List<String> needed = new ArrayList<>();
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO);
        }
        if (isVideo && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CAMERA);
        }

        if (!needed.isEmpty()) {
            ActivityCompat.requestPermissions(
                    this, needed.toArray(new String[0]), REQUEST_CALL_PERMS);
            return; // result handled in onRequestPermissionsResult()
        }

        doAcceptCall();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode,
            @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_CALL_PERMS) return;

        boolean audioGranted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        for (int i = 0; i < permissions.length; i++) {
            if (Manifest.permission.RECORD_AUDIO.equals(permissions[i])
                    && grantResults[i] == PackageManager.PERMISSION_GRANTED) {
                audioGranted = true;
            }
            // Camera denied → graceful audio-only fallback (spec §3)
            if (Manifest.permission.CAMERA.equals(permissions[i])
                    && grantResults[i] != PackageManager.PERMISSION_GRANTED) {
                isVideo = false;
            }
        }

        if (audioGranted) {
            doAcceptCall();
        } else {
            Toast.makeText(this, "Microphone permission is required to accept a call",
                    Toast.LENGTH_LONG).show();
            declineCall();
        }
    }

    /** Actually launches CallActivity — called only once permissions are confirmed. */
    private void doAcceptCall() {
        handled = true;
        stopPulseAnimation();
        stopRinging();
        stopWatchingCallerCancel();
        NotificationStyler.cancelIncomingCall(this, callId);
        timeoutHandler.removeCallbacksAndMessages(null);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            KeyguardManager km = getSystemService(KeyguardManager.class);
            if (km != null) km.requestDismissKeyguard(this, null);
        }

        Intent intent = new Intent(this, CallActivity.class);
        // CallActivity lives in its own task (see AndroidManifest taskAffinity).
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.putExtra(CallActivity.EXTRA_CALL_ID,      callId);
        intent.putExtra(CallActivity.EXTRA_CALLER_ID,    callerId);
        intent.putExtra(CallActivity.EXTRA_IS_VIDEO,     isVideo);
        intent.putExtra(CallActivity.EXTRA_IS_CALLER,    false);
        intent.putExtra(CallActivity.EXTRA_PARTNER_NAME, callerName);
        // FIX #3: Pass myUid so CallActivity.saveCallRecord() works on the callee side.
        intent.putExtra(CallActivity.EXTRA_MY_UID,
                com.google.firebase.auth.FirebaseAuth.getInstance().getUid());
        startActivity(intent);
        finish();
    }

    private void declineCall() {
        if (handled) return;
        handled = true;
        stopPulseAnimation();
        stopRinging();
        stopWatchingCallerCancel();
        NotificationStyler.cancelIncomingCall(this, callId);
        timeoutHandler.removeCallbacksAndMessages(null);

        if (callId != null) {
            CallManager tmp = new CallManager(this);
            tmp.declineCall(callId);
        }
        saveMissedRecord(CallRecord.OUTCOME_DECLINED);
        finish();
    }

    private void onTimeout() {
        handled = true;
        stopPulseAnimation();
        stopRinging();
        stopWatchingCallerCancel();
        NotificationStyler.cancelIncomingCall(this, callId);

        if (callId != null) {
            CallManager tmp = new CallManager(this);
            tmp.timeoutCall(callId);
        }

        saveMissedRecord(CallRecord.OUTCOME_MISSED);
        NotificationStyler.showMissedCall(this, callerName, callId);
        finish();
    }

    private void saveMissedRecord(String outcome) {
        if (callerId == null) return;
        CallRecord record = new CallRecord();
        record.id              = UUID.randomUUID().toString();
        record.partnerId       = callerId;
        record.partnerName     = callerName != null ? callerName : callerId;
        record.isVideo         = isVideo;
        record.direction       = CallRecord.DIRECTION_INCOMING;
        record.outcome         = outcome;
        record.startedAt       = System.currentTimeMillis();
        record.durationSeconds = 0;
        historyExecutor.execute(() ->
                AppDatabase.getInstance(getApplicationContext()).callHistoryDao().insert(record));
    }

    private void watchCallerCancel() {
        if (callId == null || callId.isEmpty()) return;
        stopWatchingCallerCancel();
        callStateListener = FirebaseFirestore.getInstance()
                .collection("calls")
                .document(callId)
                .addSnapshotListener((snap, err) -> {
                    if (handled || err != null || snap == null) return;
                    String status = snap.exists() ? snap.getString("status") : "ended";
                    if (!snap.exists()
                            || "ended".equals(status)
                            || "cancelled".equals(status)
                            || "canceled".equals(status)
                            || "timeout".equals(status)
                            || "declined".equals(status)
                            || "busy".equals(status)) {
                        handled = true;
                        stopPulseAnimation();
                        stopRinging();
                        stopWatchingCallerCancel();
                        NotificationStyler.cancelIncomingCall(this, callId);
                        timeoutHandler.removeCallbacksAndMessages(null);
                        finish();
                    }
                });
    }

    private void stopWatchingCallerCancel() {
        if (callStateListener != null) {
            callStateListener.remove();
            callStateListener = null;
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopPulseAnimation();
        stopRinging();
        stopWatchingCallerCancel();
        if (isFinishing()) {
            NotificationStyler.cancelIncomingCall(this, callId);
        }
        timeoutHandler.removeCallbacksAndMessages(null);
        historyExecutor.shutdown();
    }
}
