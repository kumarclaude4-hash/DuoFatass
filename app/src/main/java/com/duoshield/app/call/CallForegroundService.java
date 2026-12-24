package com.duoshield.app.call;

import android.Manifest;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import com.duoshield.app.R;
import com.duoshield.app.notifications.NotificationHelper;
import com.duoshield.app.notifications.NotificationStyler;

/**
 * Foreground service that keeps the call process alive when the user backgrounds the app.
 *
 * <p>WhatsApp, Signal, and every production VoIP app run calls as a foreground service.
 * Without it, the OS can kill the process while the user is in another app, which
 * closes the WebRTC PeerConnection and drops the call.  With it, the process is
 * protected and an ongoing notification (with End / Mute quick actions) keeps the
 * user aware of the active call.
 *
 * <h3>Lifecycle</h3>
 * <ul>
 *   <li>Started from {@link CallActivity#onCreate} via {@code ACTION_START}.</li>
 *   <li>Stopped from {@link CallActivity#onDestroy} via {@code ACTION_STOP}.</li>
 * </ul>
 *
 * <h3>Notification actions</h3>
 * The "End" and "Mute" notification buttons send local broadcasts that
 * {@link CallActivity} listens for via a registered {@link android.content.BroadcastReceiver}.
 * If {@link CallActivity} has already been destroyed (call ended naturally), the
 * broadcasts are simply ignored.
 */
public class CallForegroundService extends Service {

    private static final String TAG = "CallForegroundService";

    // ── Intent actions ────────────────────────────────────────────────────────
    public static final String ACTION_START   = "com.duoshield.call.START";
    public static final String ACTION_STOP    = "com.duoshield.call.STOP";
    public static final String ACTION_END     = "com.duoshield.call.END";
    public static final String ACTION_MUTE    = "com.duoshield.call.MUTE";
    public static final String ACTION_REFRESH = "com.duoshield.call.REFRESH";

    /** Refreshes the ongoing notification (mute label/icon + chronometer) if a call is live. */
    public static void refresh(Context ctx) {
        if (ctx == null || !CallSession.isLive()) return;
        try {
            Intent i = new Intent(ctx.getApplicationContext(), CallForegroundService.class);
            i.setAction(ACTION_REFRESH);
            ctx.getApplicationContext().startService(i);
        } catch (Exception ignored) { }
    }

    // ── Extras (for ACTION_START) ─────────────────────────────────────────────
    public static final String EXTRA_PARTNER_NAME = "partner_name";
    public static final String EXTRA_CALL_ID      = "call_id";
    public static final String EXTRA_IS_VIDEO     = "is_video";

    // ── Local broadcasts delivered to CallActivity ─────────────────────────────
    /** Broadcast sent to {@link CallActivity} when the notification "End" button is tapped. */
    public static final String BROADCAST_END_CALL    = "com.duoshield.action.END_CALL";
    /** Broadcast sent to {@link CallActivity} when the notification "Mute" button is tapped. */
    public static final String BROADCAST_TOGGLE_MUTE = "com.duoshield.action.TOGGLE_MUTE";

    // Keep outside NotificationStyler's [9000, 10499] incoming/missed call ID range.
    private static final int NOTIFICATION_ID = 10500;

    private String  lastPartnerName = "DuoShield";
    private String  lastCallId      = null;
    private boolean lastIsVideo     = false;

    // ─────────────────────────────────────────────────────────────────────────

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;

        String action = intent.getAction();
        Log.d(TAG, "onStartCommand: " + action);

        if (ACTION_STOP.equals(action)) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }

        if (ACTION_END.equals(action)) {
            // Relay to CallActivity so it can tear down the PeerConnection cleanly.
            // setPackage() scopes this broadcast to our own app — required since the
            // receiving BroadcastReceiver is registered non-exported.
            sendBroadcast(new Intent(BROADCAST_END_CALL).setPackage(getPackageName()));
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }

        if (ACTION_MUTE.equals(action)) {
            // CallSession.toggleMute() -> setMuted() calls CallForegroundService.refresh()
            // so the notification updates from the committed mute state rather than guessing.
            sendBroadcast(new Intent(BROADCAST_TOGGLE_MUTE).setPackage(getPackageName()));
            return START_NOT_STICKY;
        }

        if (ACTION_REFRESH.equals(action)) {
            CallSession s = CallSession.current();
            if (s != null && CallSession.isLive()) {
                boolean canNotify = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
                        || ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                                == PackageManager.PERMISSION_GRANTED;
                android.app.NotificationManager nm = (android.app.NotificationManager)
                        getSystemService(NOTIFICATION_SERVICE);
                if (nm != null && canNotify) {
                    nm.notify(NOTIFICATION_ID,
                            buildNotification(lastPartnerName, lastCallId, lastIsVideo, s.isMuted()));
                }
            }
            return START_NOT_STICKY;
        }

        // ── ACTION_START ──────────────────────────────────────────────────────
        // If the call already ended before this delayed start arrived, satisfy the
        // Android 12–14 startForegroundService() contract briefly before stopping so
        // the OS never throws ForegroundServiceDidNotStartInTimeException.
        if (!CallSession.isLive()) {
            NotificationHelper.createChannel(this);
            NotificationStyler.cancelAllIncomingCalls(this);
            startForegroundSafe(buildNotification("DuoShield", null, false), false);
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        String  partnerName = intent.getStringExtra(EXTRA_PARTNER_NAME);
        String  callId      = intent.getStringExtra(EXTRA_CALL_ID);
        boolean isVideo     = intent.getBooleanExtra(EXTRA_IS_VIDEO, false);
        if (partnerName == null || partnerName.isEmpty()) partnerName = "DuoShield";
        lastPartnerName = partnerName;
        lastCallId      = callId;
        lastIsVideo     = isVideo;

        NotificationHelper.createChannel(this);
        NotificationStyler.cancelIncomingCall(this, callId);
        CallSession activeSession = CallSession.current();
        boolean isMuted = activeSession != null && activeSession.isMuted();
        Notification notification = buildNotification(partnerName, callId, isVideo, isMuted);

        if (!startForegroundSafe(notification, isVideo)) {
            stopSelf();
            return START_NOT_STICKY;
        }

        Log.d(TAG, "Foreground call service started — partner=" + partnerName + " video=" + isVideo);
        return START_NOT_STICKY;
    }

    private boolean startForegroundSafe(Notification notification, boolean isVideo) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                boolean hasMic = ContextCompat.checkSelfPermission(
                        this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
                boolean hasCam = ContextCompat.checkSelfPermission(
                        this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
                int serviceType = 0;
                if (hasMic) {
                    serviceType |= android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                }
                if (isVideo && hasCam) {
                    serviceType |= android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
                }
                if (serviceType == 0) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        Log.w(TAG, "Skipping foreground start — mic/camera permissions missing");
                        return false;
                    }
                    startForeground(NOTIFICATION_ID, notification);
                } else {
                    startForeground(NOTIFICATION_ID, notification, serviceType);
                }
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
            return true;
        } catch (SecurityException e) {
            Log.w(TAG, "startForeground rejected by OS (" + com.duoshield.app.util.LogRedact.error(e) + ")");
            return false;
        }
    }

    // ── Notification builder ──────────────────────────────────────────────────

    private Notification buildNotification(String partnerName, String callId, boolean isVideo) {
        return buildNotification(partnerName, callId, isVideo, false);
    }

    private Notification buildNotification(String partnerName, String callId, boolean isVideo, boolean isMuted) {
        int piFlags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                : PendingIntent.FLAG_UPDATE_CURRENT;

        // Tap notification → bring CallActivity to foreground
        Intent openIntent = new Intent(this, CallActivity.class);
        // Adopt the live call even when the previous call screen no longer exists.
        openIntent.putExtra(CallActivity.EXTRA_RESUME, true);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, openIntent, piFlags);

        // "End" action → stops call
        Intent endIntent = new Intent(this, CallForegroundService.class);
        endIntent.setAction(ACTION_END);
        PendingIntent endPi = PendingIntent.getService(this, 1, endIntent, piFlags);

        // "Mute" action → toggles mic
        Intent muteIntent = new Intent(this, CallForegroundService.class);
        muteIntent.setAction(ACTION_MUTE);
        PendingIntent mutePi = PendingIntent.getService(this, 2, muteIntent, piFlags);

        String contentText = isVideo ? "Video call in progress" : "Voice call in progress";
        if (isMuted) contentText += " · Muted";

        NotificationCompat.Builder b = new NotificationCompat.Builder(this, NotificationStyler.CH_CALLS_ONGOING)
                .setContentTitle(partnerName)
                .setContentText(contentText)
                .setSmallIcon(isVideo ? R.drawable.ic_call_video : R.drawable.ic_call_phone)
                .setOngoing(true)
                .setUsesChronometer(true)
                .setContentIntent(openPi)
                .addAction(isMuted ? R.drawable.ic_mic : R.drawable.ic_mic_off,
                        isMuted ? "Unmute" : "Mute", mutePi)
                .addAction(R.drawable.ic_call_end, "End", endPi)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setSilent(true)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC);
        CallSession activeSession = CallSession.current();
        if (activeSession != null && activeSession.callStartMs() > 0) {
            b.setWhen(activeSession.callStartMs());
        }
        return b.build();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
