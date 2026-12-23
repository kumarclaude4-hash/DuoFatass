package com.duoshield.app.call;

import android.Manifest;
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
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.duoshield.app.R;
import com.duoshield.app.db.AppDatabase;
import com.duoshield.app.db.CallRecord;
import com.duoshield.app.notifications.NotificationStyler;
import com.google.firebase.firestore.FirebaseFirestore;
import com.google.firebase.firestore.ListenerRegistration;

import java.util.ArrayList;
import java.util.List;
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
    private final Handler timeoutHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService historyExecutor = Executors.newSingleThreadExecutor();
    private ListenerRegistration callStateListener;
    private boolean handled = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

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

        // FIX #5: Notification "Decline" action sends auto_decline=true.
        // Handle it before building the UI — read callId above first so declineCall() can use it.
        if (getIntent().getBooleanExtra("auto_decline", false)) {
            declineCall();
            return;
        }

        TextView tvName    = findViewById(R.id.tvIncomingCallerName);
        TextView tvType    = findViewById(R.id.tvIncomingCallType);
        TextView tvInitial = findViewById(R.id.tvIncomingAvatarInitial);

        tvName.setText(callerName);
        tvInitial.setText(callerName.substring(0, 1).toUpperCase());
        tvType.setText(isVideo ? "Incoming video call" : "Incoming voice call");

        ImageView btnAccept  = findViewById(R.id.btnAcceptCall);
        ImageView btnDecline = findViewById(R.id.btnDeclineCall);
        if (isVideo) {
            btnAccept.setImageResource(R.drawable.ic_videocam);
            btnAccept.setContentDescription("Accept video call");
        }

        btnAccept.setOnClickListener(v -> acceptCall());
        btnDecline.setOnClickListener(v -> declineCall());

        if (getIntent().getBooleanExtra("auto_answer", false)) {
            acceptCall();
            return;
        }

        startRinging();
        startTimeout();
        watchCallerCancel();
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
        try {
            Uri ringtoneUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
            ringtone = RingtoneManager.getRingtone(this, ringtoneUri);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                ringtone.setLooping(true);
            }
            ringtone.play();
        } catch (Exception e) {
            Log.w(TAG, "Ringtone failed: " + com.duoshield.app.util.LogRedact.error(e));
        }

        vibrator = (Vibrator) getSystemService(VIBRATOR_SERVICE);
        if (vibrator != null && vibrator.hasVibrator()) {
            long[] pattern = {0, 500, 500};
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createWaveform(pattern, 0));
            } else {
                vibrator.vibrate(pattern, 0);
            }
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
        stopRinging();
        stopWatchingCallerCancel();
        NotificationStyler.cancelIncomingCall(this, callId);
        timeoutHandler.removeCallbacksAndMessages(null);
        historyExecutor.shutdown();
    }
}
