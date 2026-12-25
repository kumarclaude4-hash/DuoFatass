package com.duoshield.app.notifications;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.app.RemoteInput;
import com.duoshield.app.ChatMediaActivity;
import com.duoshield.app.R;

public class NotificationStyler {

    public static final String CH_MESSAGES = "duoshield_messages";
    public static final String CH_SILENT        = "duoshield_silent";
    public static final String CH_CALLS         = "duoshield_calls";
    public static final String CH_CALLS_ONGOING = "duoshield_calls_ongoing";

    private static final int NOTIF_ID_CALL_BASE = 9000;

    /** Non-negative notification ID for an incoming call in [9000, 9999]. */
    public static int incomingCallNotifId(String callId) {
        if (callId == null || callId.isEmpty()) return NOTIF_ID_CALL_BASE;
        return NOTIF_ID_CALL_BASE + Math.floorMod(callId.hashCode(), 1000);
    }

    /** Cancels the ringing incoming-call notification for {@code callId}, if shown. */
    public static void cancelIncomingCall(Context ctx, String callId) {
        if (ctx == null) return;
        try {
            if (callId != null && !callId.isEmpty()) {
                NotificationManagerCompat.from(ctx).cancel(incomingCallNotifId(callId));
            }
            cancelAllIncomingCalls(ctx);
        } catch (Exception ignored) {}
    }

    /**
     * Sweeps every active incoming-call notification in the {@code [9000, 9999]} ID range so
     * no stale or duplicate ringing banner can ever sit over a live call or linger after hangup.
     */
    public static void cancelAllIncomingCalls(Context ctx) {
        if (ctx == null) return;
        try {
            NotificationManager nm = ctx.getSystemService(NotificationManager.class);
            if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                for (android.service.notification.StatusBarNotification sbn : nm.getActiveNotifications()) {
                    int id = sbn.getId();
                    if (id >= NOTIF_ID_CALL_BASE && id < NOTIF_ID_CALL_BASE + 1000) {
                        nm.cancel(id);
                    }
                }
            }
        } catch (Exception ignored) {}
    }

    public static void createChannels(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null) return;

        NotificationChannel messages = new NotificationChannel(
            CH_MESSAGES, "Messages", NotificationManager.IMPORTANCE_HIGH);
        messages.setDescription("Incoming DuoShield messages");
        messages.enableVibration(true);
        nm.createNotificationChannel(messages);

        NotificationChannel silent = new NotificationChannel(
            CH_SILENT, "Silent", NotificationManager.IMPORTANCE_LOW);
        silent.setDescription("Background events");
        nm.createNotificationChannel(silent);

        NotificationChannel calls = new NotificationChannel(
            CH_CALLS, "Calls", NotificationManager.IMPORTANCE_HIGH);
        calls.setDescription("Incoming voice and video calls");
        calls.enableVibration(true);
        calls.setSound(
            android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_RINGTONE),
            new android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build());
        nm.createNotificationChannel(calls);

        NotificationChannel callsOngoing = new NotificationChannel(
            CH_CALLS_ONGOING, "Ongoing calls", NotificationManager.IMPORTANCE_LOW);
        callsOngoing.setDescription("Active DuoShield voice and video calls");
        callsOngoing.enableVibration(false);
        callsOngoing.setSound(null, null);
        nm.createNotificationChannel(callsOngoing);
    }

    /**
     * Shows a full-screen-intent notification for an incoming call.
     * Used when the app is backgrounded or killed.
     */
    public static void showIncomingCall(Context ctx, String callerName,
                                        String callId, String callerId, boolean isVideo) {
        if (!NotificationManagerCompat.from(ctx).areNotificationsEnabled()) return;
        try {
            Intent fullScreenIntent = new Intent(ctx,
                    com.duoshield.app.call.IncomingCallActivity.class);
            fullScreenIntent.putExtra(
                    com.duoshield.app.call.IncomingCallActivity.EXTRA_CALL_ID, callId);
            fullScreenIntent.putExtra(
                    com.duoshield.app.call.IncomingCallActivity.EXTRA_CALLER_ID, callerId);
            fullScreenIntent.putExtra(
                    com.duoshield.app.call.IncomingCallActivity.EXTRA_CALLER_NAME, callerName);
            fullScreenIntent.putExtra(
                    com.duoshield.app.call.IncomingCallActivity.EXTRA_IS_VIDEO, isVideo);
            fullScreenIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK |
                    Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);

            int reqBase = callId != null ? Math.floorMod(callId.hashCode(), 100000) : 0;

            PendingIntent fullScreenPi = PendingIntent.getActivity(ctx, reqBase,
                    fullScreenIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            Intent answerIntent = new Intent(ctx,
                    com.duoshield.app.call.IncomingCallActivity.class);
            answerIntent.putExtra(
                    com.duoshield.app.call.IncomingCallActivity.EXTRA_CALL_ID, callId);
            answerIntent.putExtra(
                    com.duoshield.app.call.IncomingCallActivity.EXTRA_CALLER_ID, callerId);
            answerIntent.putExtra(
                    com.duoshield.app.call.IncomingCallActivity.EXTRA_CALLER_NAME, callerName);
            answerIntent.putExtra(
                    com.duoshield.app.call.IncomingCallActivity.EXTRA_IS_VIDEO, isVideo);
            answerIntent.putExtra("auto_answer", true);
            answerIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK |
                    Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent answerPi = PendingIntent.getActivity(ctx, reqBase + 2,
                    answerIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            Intent declineIntent = new Intent(ctx,
                    com.duoshield.app.call.IncomingCallActivity.class);
            declineIntent.putExtra(
                    com.duoshield.app.call.IncomingCallActivity.EXTRA_CALL_ID, callId);
            declineIntent.putExtra(
                    com.duoshield.app.call.IncomingCallActivity.EXTRA_CALLER_ID, callerId);
            declineIntent.putExtra(
                    com.duoshield.app.call.IncomingCallActivity.EXTRA_CALLER_NAME, callerName);
            declineIntent.putExtra(
                    com.duoshield.app.call.IncomingCallActivity.EXTRA_IS_VIDEO, isVideo);
            declineIntent.putExtra("auto_decline", true);
            declineIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK |
                    Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent declinePi = PendingIntent.getActivity(ctx, reqBase + 1,
                    declineIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            String title = callerName + (isVideo ? " • Video call" : " • Voice call");
            int answerIcon = isVideo ? R.drawable.ic_videocam : R.drawable.ic_call_phone;

            android.app.Notification publicCall = new NotificationCompat.Builder(ctx, CH_CALLS)
                    .setSmallIcon(R.drawable.ic_call_phone)
                    .setContentTitle("Incoming call")
                    .setCategory(NotificationCompat.CATEGORY_CALL)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .build();

            NotificationCompat.Builder builder = new NotificationCompat.Builder(ctx, CH_CALLS)
                    .setSmallIcon(R.drawable.ic_call_phone)
                    .setContentTitle("Incoming call")
                    .setContentText(title)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_CALL)
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    .setPublicVersion(publicCall)
                    .setAutoCancel(true)
                    .setOngoing(true)
                    .setTimeoutAfter(32_000L)
                    .setContentIntent(fullScreenPi)
                    .addAction(R.drawable.ic_call_end, "Decline", declinePi)
                    .addAction(answerIcon, "Answer", answerPi);

            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                    || (nm != null && nm.canUseFullScreenIntent())) {
                builder.setFullScreenIntent(fullScreenPi, true);
            }

            int notifId = incomingCallNotifId(callId);
            NotificationManagerCompat.from(ctx).notify(notifId, builder.build());
        } catch (Exception e) {
            android.util.Log.w("NotificationStyler", "showIncomingCall failed: " + com.duoshield.app.util.LogRedact.error(e));
        }
    }

    /** Shows a missed-call notification. */
    public static void showMissedCall(Context ctx, String callerName, String callId) {
        if (!NotificationManagerCompat.from(ctx).areNotificationsEnabled()) return;
        try {
            android.app.Notification publicMissed = new NotificationCompat.Builder(ctx, CH_MESSAGES)
                    .setSmallIcon(R.drawable.ic_call_phone)
                    .setContentTitle("Missed call")
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .build();
            NotificationCompat.Builder builder = new NotificationCompat.Builder(ctx, CH_MESSAGES)
                    .setSmallIcon(R.drawable.ic_call_phone)
                    .setContentTitle("Missed call")
                    .setContentText("Missed call from " + callerName)
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    .setPublicVersion(publicMissed)
                    .setAutoCancel(true);
            int notifId = NOTIF_ID_CALL_BASE + 1000 + (callId != null ? Math.floorMod(callId.hashCode(), 500) : 0);
            NotificationManagerCompat.from(ctx).notify(notifId, builder.build());
        } catch (Exception ignored) {}
    }

    /**
     * Shows a privacy-preserving notification for an incoming message.
     *
     * <p>The notification body is always a fixed string — it never contains
     * decrypted message content (BUG-N01).  This prevents plaintext from
     * leaking on the Android lock screen, Quick Settings, and notification
     * history (Android 11+).
     *
     * <p>The notification ID is derived from {@code convId} so each
     * conversation gets its own notification slot rather than every new
     * message overwriting notification ID 1001 (BUG-N02).
     *
     * <p>A {@code areNotificationsEnabled()} guard replaces the removed
     * {@code @SuppressLint("MissingPermission")} so silent drops on
     * Android 13+ are handled explicitly rather than suppressed (BUG-N03).
     */
    public static void showMessage(Context ctx, String title, String body,
                                   String convId, String partnerUid, String myUid, int badgeCount) {
        if (!NotificationManagerCompat.from(ctx).areNotificationsEnabled()) return;

        try {
            Intent openIntent = new Intent(ctx, ChatMediaActivity.class);
            openIntent.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            // Embed conversation context so ChatMediaActivity opens the correct chat,
            // even when the user has multiple conversations.
            if (convId != null && !convId.isEmpty()) {
                openIntent.putExtra("conversation_id", convId);
            }
            if (partnerUid != null && !partnerUid.isEmpty()) {
                openIntent.putExtra("partner_uid", partnerUid);
            }
            // F13 fix: derive per-conversation request codes so Android never reuses a
            // PendingIntent from a different conversation when FLAG_UPDATE_CURRENT is set.
            int convBase = (convId != null && !convId.isEmpty())
                    ? (convId.hashCode() & 0x0000FFFF) : 0;

            PendingIntent openPi = PendingIntent.getActivity(ctx, convBase, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            Intent markReadIntent = new Intent(ctx, MarkReadReceiver.class);
            markReadIntent.putExtra(MarkReadReceiver.EXTRA_CONV_ID, convId);
            markReadIntent.putExtra(MarkReadReceiver.EXTRA_MY_UID,  myUid);
            PendingIntent markReadPi = PendingIntent.getBroadcast(ctx, convBase | 0x10000, markReadIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            // deleteIntent: clears the badge when the user swipes away the notification.
            // Intentionally does NOT mark messages as read — swiping a notification
            // is not the same as opening the chat and reading the messages.
            Intent dismissIntent = new Intent(ctx, NotificationDismissReceiver.class);
            dismissIntent.putExtra(NotificationDismissReceiver.EXTRA_CONV_ID, convId);
            PendingIntent deletePi = PendingIntent.getBroadcast(ctx, convBase | 0x30000, dismissIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            RemoteInput remoteInput = new RemoteInput.Builder(MessageReplyReceiver.KEY_REPLY_TEXT)
                .setLabel("Reply").build();
            // F13 fix: include partnerUid so MessageReplyReceiver can encrypt without SharedPrefs
            Intent replyIntent = new Intent(ctx, MessageReplyReceiver.class);
            replyIntent.putExtra(MessageReplyReceiver.EXTRA_CONV_ID,     convId);
            replyIntent.putExtra(MessageReplyReceiver.EXTRA_MY_UID,      myUid);
            replyIntent.putExtra(MessageReplyReceiver.EXTRA_PARTNER_UID, partnerUid);
            PendingIntent replyPi = PendingIntent.getBroadcast(ctx, convBase | 0x20000, replyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);

            NotificationCompat.Action replyAction = new NotificationCompat.Action.Builder(
                R.drawable.ic_send, "Reply", replyPi)
                .addRemoteInput(remoteInput).build();

            // Fixed body — never contains decrypted content.
            // Per-conversation notification ID prevents messages from overwriting each other.
            int notifId = (convId != null && !convId.isEmpty()) ? convId.hashCode() : 1001;

            // Suppress notification-shade inline reply up front when App Lock is enabled
            // or when the partner has an unresolved safety-number change/mismatch.
            boolean allowInlineReply =
                    com.duoshield.app.security.SafetyNumberSendPolicy.evaluateBackgroundSend(
                            (com.duoshield.app.util.PinManager.hasPinSet(ctx) || com.duoshield.app.util.AppLockManager.shouldLock(ctx)),
                            com.duoshield.app.util.VerificationStore.isMismatch(ctx, partnerUid),
                            com.duoshield.app.util.VerificationStore.isSafetyNumberChanged(ctx, partnerUid))
                    == com.duoshield.app.security.SafetyNumberSendPolicy.BackgroundSendDecision.ALLOW;

            NotificationCompat.Builder builder = new NotificationCompat.Builder(ctx, CH_MESSAGES)
                .setSmallIcon(R.drawable.ic_secure)
                .setContentTitle("DuoShield")
                .setContentText("New Message")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setAutoCancel(true)
                .setContentIntent(openPi)
                .setDeleteIntent(deletePi)
                .addAction(R.drawable.ic_tick_double_blue, "Mark Read", markReadPi)
                .setNumber(badgeCount);
            if (allowInlineReply) {
                builder.addAction(replyAction);
            }

            NotificationManagerCompat.from(ctx).notify(notifId, builder.build());
        } catch (Exception ignored) {}
    }
}
