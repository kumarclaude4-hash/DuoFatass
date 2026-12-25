package com.duoshield.app.call;

import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.PictureInPictureParams;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.util.TypedValue;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;

import com.duoshield.app.BaseActivity;
import com.duoshield.app.LockScreenActivity;
import com.duoshield.app.util.AppLockManager;
import com.duoshield.app.R;
import com.google.android.material.bottomsheet.BottomSheetDialog;


import org.webrtc.EglBase;
import org.webrtc.SurfaceViewRenderer;
import org.webrtc.VideoTrack;

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.PowerManager;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.widget.ImageViewCompat;

import com.google.firebase.firestore.DocumentChange;
import com.google.firebase.firestore.FirebaseFirestore;
import com.google.firebase.firestore.ListenerRegistration;
import org.webrtc.RendererCommon;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Full-screen call UI — voice or video.
 *
 * <p>Started by either:
 * <ul>
 *   <li>The caller (via {@link ChatMediaActivity}) with {@code is_caller=true}</li>
 *   <li>The callee (via {@link IncomingCallActivity}) with {@code is_caller=false}</li>
 * </ul>
 *
 * <h3>Layout overview</h3>
 * <ul>
 *   <li>Full-screen remote video / voice-only background fills the screen.</li>
 *   <li>A gradient header bar (top) shows the partner name, call duration, and audio-output
 *       picker trigger.</li>
 *   <li>The local video PiP (lower-right) carries the "You" label and flip-camera button.</li>
 *   <li>A gradient controls bar (bottom) holds Camera, Mute, Chat, and End-call buttons.</li>
 * </ul>
 */
public class CallActivity extends AppCompatActivity implements CallSession.UiHooks {

    private static final String TAG = "CallActivity";

    public static final String EXTRA_CALL_ID      = "call_id";
    public static final String EXTRA_CALLEE_ID    = "callee_id";
    public static final String EXTRA_CALLER_ID    = "caller_id";
    public static final String EXTRA_IS_VIDEO     = "is_video";
    public static final String EXTRA_IS_CALLER    = "is_caller";
    public static final String EXTRA_PARTNER_NAME = "partner_name";
    public static final String EXTRA_MY_UID       = "my_uid";
    /** F6: deterministic chatId for bilateral contact gate in Firestore rules. */
    public static final String EXTRA_CHAT_ID      = "chat_id";
    /**
     * "Return to the live call" rather than "start a call" — set by the notification, the
     * return-to-call bar and the post-unlock redirect. The screen adopts the live
     * {@link CallSession} instead of creating a new call.
     */
    public static final String EXTRA_RESUME       = "resume_session";

    private CallManager callManager;

    /**
     * Owns the call; this screen is just one UI attached to it. See {@link CallSession} for why:
     * the call must outlive this activity (PiP closed with the X, system reclaim, recreation).
     */
    private CallSession session;

    /** The user pressed End: the one case where destroying this screen must hang up. */
    private boolean endedByUser = false;
    /** This instance picked up an already-running call (as opposed to starting one). */
    private boolean adopted = false;
    /** onStop has run at least once — the next onStart is a return, not a first start. */
    private boolean hasBeenStopped = false;
    /** This screen is counted by AppLockManager (see onStart). */
    private boolean countsForLock = false;

    // ── Views ─────────────────────────────────────────────────────────────────
    private SurfaceViewRenderer remoteVideoView;
    private SurfaceViewRenderer localVideoView;
    private View                localVideoPip;
    private View                voiceOnlyBg;
    private TextView            tvCallPartnerName;
    private TextView            tvCallStatus;
    private TextView            tvCallSafetyWarning;
    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener
            safetyNumberPrefListener = this::onSafetyNumberPrefChanged;
    private TextView            tvCallDuration;
    private TextView            tvCallStatusOverlay;
    private TextView            tvCallAvatarInitial;
    private ImageView           btnMute;
    private ImageView           btnCamera;
    private View                btnCameraLayout;
    private ImageView           btnEndCall;
    private ImageView           btnSpeaker;
    private ImageView           btnFlipCamera;     // inside PiP
    private View                btnFlipLayout;
    private View                btnBack;
    private View                callHeader;
    private View                avatarFrame;
    private TextView            tvPipPartnerName;
    private View                callControlsBar;
    private ImageView           btnChat;
    private View                callTopStack;
    private View                avatarPulseOuter;
    private View                avatarPulseInner;
    private TextView            tvCallE2eeLabel;
    private View                pillReconnecting;
    private View                pillAudioMuted;
    private ImageView           ivSelfPipMuteBadge;
    private TextView            tvPipLabel;
    private TextView            tvChatUnreadBadge;
    // System PiP 1:1 split-tile views
    private View                callPipSplitContainer;
    private SurfaceViewRenderer callPipLocalView;
    private SurfaceViewRenderer callPipRemoteView;
    private TextView            tvCallPipLocalInitial;
    private TextView            tvCallPipRemoteInitial;
    private TextView            tvCallPipRemoteLabel;
    private ImageView           ivCallPipLocalMuteBadge;
    private boolean             pipSplitInitialised = false;
    private VideoTrack          pipSplitLocalTrack;
    private VideoTrack          pipSplitRemoteTrack;

    // TURN quota warning banner
    private View     bannerTurnWarning;
    private TextView tvTurnWarningText;

    // New-message banner (Google Meet-style pill)
    private View     bannerNewMessage;
    private TextView tvNewMsgPreview;
    private View     btnChatLayout;
    private final Handler         bannerDismissHandler = new Handler(Looper.getMainLooper());
    private ListenerRegistration  chatMessageListener;
    private final Set<String>     seenChatMsgIds = new HashSet<>();

    /**
     * Re-attach support for the in-call chat listener.
     *
     * <p>The caller attaches its listener immediately after {@code startCall()}, but the
     * {@code calls/{callId}} document is only written a moment later (inside the
     * createOffer → setLocalDescription callback, plus a network round-trip). The security
     * rule for {@code calls/{callId}/chat} resolves the parent call document to check
     * {@code callerId}/{@code calleeId}; while that parent does not exist yet the rule
     * evaluation fails and the query is rejected with PERMISSION_DENIED. Firestore treats
     * a rejected snapshot listener as permanently dead — it never retries — so the caller
     * ended up with no chat listener for the whole call while the callee (which attaches
     * after the document already exists) worked fine. That is the real
     * "pop-up only shows on one side" asymmetry.
     */
    private final Handler chatRetryHandler = new Handler(Looper.getMainLooper());
    private int           chatListenAttempts = 0;
    private static final int  CHAT_LISTEN_MAX_ATTEMPTS = 8;
    private static final long CHAT_LISTEN_RETRY_CAP_MS = 4_000L;

    /** Banner delivery state — a banner shown while the screen is not visible is invisible. */
    private boolean isActivityVisible = false;

    // ── Picture-in-Picture (Meet-style: video calls shrink to a floating window) ──
    /** True while a sub-screen (in-call chat, permission dialog) is launching: must not trigger PiP. */
    private boolean suppressAutoPip   = false;
    /** Visibility of the self-view tile / TURN banner to restore when leaving PiP. */
    private int     pipSavedLocalVis  = View.GONE;
    private int     pipSavedTurnVis   = View.GONE;
    private boolean chatScreenOpen    = false;
    private String  pendingBannerPreview;

    // ── Proximity screen-off (voice calls only) ───────────────────────────────
    /** Turns the screen off when the phone is held to the user's ear during voice calls. */
    private PowerManager.WakeLock proximityWakeLock;

    // ── Audio output picker ───────────────────────────────────────────────────
    /** Runtime request for BLUETOOTH_CONNECT, needed only to read Bluetooth device names. */
    private static final int REQ_BLUETOOTH_CONNECT = 4711;
    /** The open output sheet, kept so it can be rebuilt after a permission grant. */
    private BottomSheetDialog audioOutputSheet;

    // ── State ─────────────────────────────────────────────────────────────────
    private boolean isMuted         = false;
    private boolean isCameraOff     = false;
    private boolean remoteCameraOff = false;
    private boolean isSpeakerOn     = false;
    private boolean chromeVisible   = true;
    private boolean isReconnecting  = false;
    private boolean feedsSwapped    = false;
    private int     unreadChatCount = 0;
    private AnimatorSet avatarPulseAnimator;
    private final Handler chromeHideHandler = new Handler(Looper.getMainLooper());
    private static final long CHROME_AUTO_HIDE_MS = 5_000L;
    private final Runnable chromeAutoHideRunnable = () -> {
        if (canAutoHideChrome()) setChromeVisible(false, true);
    };
    private boolean isCaller;
    private boolean isVideo;
    private String  partnerName;
    private String  myUid;
    private String  callId;
    private String  partnerId;
    private volatile byte[] callChatKey;

    /** Cancels the TURN-credential wait if the activity is destroyed before it fires. */
    private Handler turnTimeoutHandler;

    // ── No-answer ring timeout (caller-side) ──────────────────────────────────
    /**
     * Fires after 45 seconds if the callee never picks up or declines.
     *
     * <p>Without this guard, a caller whose partner is offline would be stuck on the
     * "Ringing…" screen until CallManager's ICE 60-second timeout fires — which shows
     * "Call failed — check your network" (wrong message) and saves a FAILED record
     * (wrong outcome). The 45-second ring window matches Signal's behaviour and stays
     * well inside the 60-second ICE timeout so the two can never race.
     */
    private final Handler  noAnswerHandler  = new Handler(Looper.getMainLooper());
    private final Runnable noAnswerRunnable = () -> {
        if (callManager == null) return;
        if (callManager.getCurrentState() != CallManager.CallState.OUTGOING_RINGING) return;
        Log.w(TAG, "No answer after 45 s — timing out the outgoing call");
        Toast.makeText(CallActivity.this, "No answer", Toast.LENGTH_SHORT).show();
        // timeoutCall writes status:"timeout" to Firestore, deletes the call doc,
        // and calls setState(ENDED) → onCallStateChanged(ENDED) →
        // updateStatusUi(ENDED) → finish(); CallSession writes the MISSED history row.
        callManager.timeoutCall(callId);
    };

    private final Handler  durationHandler = new Handler(Looper.getMainLooper());
    /**
     * Absolute local-clock instant the call connected, derived from the shared Firestore
     * {@code connectedAt} anchor (see {@link CallManager#onCallTimerAnchor}) so both devices
     * display the same elapsed time. Zero until the anchor resolves.
     */
    private long           callStartMs     = 0;
    /**
     * Guards {@link #durationTick} so it is posted exactly once per call. The CONNECTED state
     * is re-entered on every ICE restart; without this the runnable would stack and the timer
     * would visibly tick several times per second.
     */
    private boolean        durationTickScheduled = false;
    private final Runnable durationTick    = new Runnable() {
        @Override
        public void run() {
            if (callStartMs > 0) {
                String text = CallSessionPolicy.formatDuration(System.currentTimeMillis() - callStartMs);
                if (tvCallDuration != null) {
                    tvCallDuration.setText(text);
                    tvCallDuration.setVisibility(View.VISIBLE);
                }
                if (tvCallE2eeLabel != null) {
                    tvCallE2eeLabel.setText(" · Encrypted");
                }
            }
            durationHandler.postDelayed(this, 1000);
        }
    };

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED |
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
        setContentView(R.layout.activity_call);

        isCaller    = getIntent().getBooleanExtra(EXTRA_IS_CALLER, true);
        isVideo     = getIntent().getBooleanExtra(EXTRA_IS_VIDEO, false);
        partnerName = getIntent().getStringExtra(EXTRA_PARTNER_NAME);
        myUid       = getIntent().getStringExtra(EXTRA_MY_UID);
        callId      = getIntent().getStringExtra(EXTRA_CALL_ID);
        partnerId   = isCaller
                ? getIntent().getStringExtra(EXTRA_CALLEE_ID)
                : getIntent().getStringExtra(EXTRA_CALLER_ID);

        if (partnerName == null || partnerName.trim().isEmpty()) {
            partnerName = "Unknown";
        } else {
            partnerName = partnerName.trim();
        }
        // Always clear any lingering incoming-call notification so it cannot sit over the live call.
        com.duoshield.app.notifications.NotificationStyler.cancelIncomingCall(this, callId);

        // Only one call can exist. If one is already live, this launch is either a request to
        // return to it (notification, return-to-call bar, PiP, recreation) or an attempt to
        // start a second call — in both cases show the live call, never a second one.
        CallSession live = CallSession.current();
        if (live != null && live.isActive()) {
            String calleeExtra = getIntent().getStringExtra(EXTRA_CALLEE_ID);
            boolean samePartner = isCaller && calleeExtra != null && calleeExtra.equals(live.partnerId);
            boolean resume = CallSessionPolicy.isResumeRequest(
                    getIntent().getBooleanExtra(EXTRA_RESUME, false),
                    savedInstanceState != null, callId, live.callId(), samePartner);
            if (!resume) {
                Toast.makeText(this, "You're already in a call", Toast.LENGTH_SHORT).show();
            }
            adoptSession(live);
            return;
        }

        bindViews();
        setupButtons();

        // The manager must exist before the session starts its audio: the route controller it
        // owns is the single source of truth for audio routing, and the session picks the
        // opening route through it.
        callManager = new CallManager(this);
        session = CallSession.begin(this, callManager, isCaller, isVideo,
                partnerId, partnerName, myUid, callId);
        session.attach(this);
        session.beginAudio();
        updateSpeakerButtonIcon();
        isSpeakerOn = audioRoutes() != null
                && audioRoutes().currentKind() == AudioRouteController.Kind.SPEAKER;

        // Attach the in-call chat banner listener as early as we possibly can.
        //
        // It used to be attached only from inside doStartCall(), which fires when the TURN
        // prefetch callback returns *or* after a 3-second hard timeout. Every message the
        // partner sent during that window was lost, and since the two devices reach that
        // point at different times (TURN disk-cache warmth differs per device), the loss
        // landed on one side only — the other half of the "pop-up shows on one side" report.
        //
        // The callee already knows its callId here (it arrives in the Intent) so it can
        // start listening immediately; the caller has no callId until startCall() mints one,
        // so it attaches from doStartCall(). listenForInCallMessages() is idempotent, so
        // whichever path applies runs once and the other is a harmless no-op.
        listenForInCallMessages();

        // Check camera permission BEFORE starting the foreground service so Android 14
        // never receives FOREGROUND_SERVICE_TYPE_CAMERA when CAMERA is not granted.
        if (isVideo && ContextCompat.checkSelfPermission(this,
                Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "Camera permission not granted at start — falling back to audio-only");
            isVideo = false;
            session.setVideo(false);
            if (btnCameraLayout != null) btnCameraLayout.setVisibility(View.GONE);
            Toast.makeText(this, "Camera unavailable — starting voice-only call",
                    Toast.LENGTH_LONG).show();
        }

        // Start the foreground service — this keeps the process alive when the user
        // presses Home, preventing the OS from killing the WebRTC PeerConnection.
        startForegroundCallService();

        // Acquire the proximity wake lock so the screen turns off when the phone is
        // held to the user's ear during a voice call (same behaviour as WhatsApp).
        acquireProximityWakeLock();

        // The headset and notification-action receivers belong to CallSession, so they keep
        // working when no call screen exists.

        // ── TURN credential warm-up ───────────────────────────────────────────
        // ROOT CAUSE OF 20-SECOND LAG (fixed here):
        //
        // The previous code called TurnCredentialFetcher.prefetch() (fire-and-forget)
        // and then IMMEDIATELY called startCall()/acceptCall().  Both of those call
        // createPeerConnection() → buildIceServers() synchronously.  Because the async
        // HTTP prefetch had not completed yet, buildIceServers() found an empty cache
        // and created the PeerConnection with STUN-only — no TURN relay servers.
        //
        // On mobile networks with CGNAT or symmetric NAT, STUN-only ICE gathers
        // candidates but they never connect (both sides are behind non-traversable NAT).
        // ICE then waits the full 60-second CONNECTION_TIMEOUT_MS before failing, which
        // manifests as the 20-second lag the user observes before audio/video starts
        // (on lucky networks ICE stumbles into a working path eventually; on strict
        // networks it never connects at all).
        //
        // FIX: use the callback form of prefetch().  The call only starts after
        // credentials are confirmed cached (success path) or after a 3-second hard
        // timeout (failure path — avoids blocking the callee's ring-accept window).
        // For callees the disk-warmed cache (TurnCredentialCache.init) handles the
        // common cold-start case; the 3 s timeout covers the rare "first ever call"
        // case where no credentials were ever persisted.
        TurnCredentialCache.init(this); // load previously persisted creds from disk

        // Show TURN quota warning before the call starts so user knows what to expect.
        checkAndShowTurnWarning();

        final String    chatId      = isCaller ? getIntent().getStringExtra(EXTRA_CHAT_ID) : null;
        final boolean[] started     = {false};
        turnTimeoutHandler = new Handler(Looper.getMainLooper());

        // doStartCall is idempotent — the timeout and the callback both reference it;
        // the boolean guard ensures the PeerConnection is created exactly once.
        final Runnable doStartCall = () -> {
            // Never launch a ghost WebRTC call if the user already hung up or the screen closed
            // while TURN prefetch was still in flight.
            if (started[0] || endedByUser || isFinishing() || isDestroyed()
                    || session == null || !session.isActive()) return;
            started[0] = true;

            // BUG FIX — local video was always blank:
            // startCall/acceptCall call createLocalTracks() which fires onLocalVideoTrack()
            // → track.addSink(localVideoView) SYNCHRONOUSLY.  If initVideoRenderers() runs
            // AFTER that call (the previous ordering), the sink is attached to an
            // uninitialised SurfaceViewRenderer and the "You" PiP stays blank for the
            // entire call.
            //
            // Fix: prepareEgl() calls initFactory() to create eglBase, then
            // initVideoRenderers() initialises both SurfaceViewRenderers.  Only THEN do
            // we start the call so addSink() always finds a ready renderer.
            callManager.prepareEgl();
            initVideoRenderers();

            // Guard: camera permission may have been revoked after the call was initiated
            // (e.g. user denied via system dialog that appeared concurrently).  Fall back to
            // audio-only rather than silently showing a permanently black local PiP.
            if (isVideo && ContextCompat.checkSelfPermission(CallActivity.this,
                    Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                Log.w(TAG, "Camera permission not granted — falling back to audio-only");
                isVideo = false;
                session.setVideo(false);
                runOnUiThread(() -> {
                    if (btnCameraLayout != null) btnCameraLayout.setVisibility(View.GONE);
                    if (localVideoPip != null) localVideoPip.setVisibility(View.GONE);
                    Toast.makeText(CallActivity.this,
                            "Camera unavailable — starting voice-only call",
                            Toast.LENGTH_LONG).show();
                });
            }

            if (isCaller) {
                callManager.startCall(myUid, partnerId, isVideo, chatId);
                // BUG FIX — in-call chat always said "call not established" for the caller:
                // callId in CallActivity was read from the Intent (null for the caller —
                // ChatMediaActivity never puts EXTRA_CALL_ID).  The real callId is generated
                // inside CallManager.startCall(), so we sync it back here immediately.
                callId = callManager.getCallId();
                session.setCallId(callId);

                // Start the no-answer watchdog.  If the callee is offline (no FCM delivery)
                // or simply doesn't respond, the call doc stays "ringing" indefinitely.
                // After 45 s we surface "No answer" and tear down cleanly.  This fires
                // well before CallManager's 60-second ICE watchdog, so the two never race.
                noAnswerHandler.removeCallbacks(noAnswerRunnable);
                noAnswerHandler.postDelayed(noAnswerRunnable, 45_000);
            } else {
                callManager.acceptCall(myUid, callId, isVideo);
            }

            // Start listening for in-call chat messages so we can show Google Meet-style
            // banners when the partner sends a message.
            //
            // This is the CALLER's attach point: the callee already attached in onCreate
            // (its callId arrives in the Intent), but the caller's callId only comes into
            // existence when CallManager.startCall() generates it a few lines above.
            //
            // Deliberately NOT gated on isVideo any more. The old `if (isVideo)` gate was
            // justified as "audio calls have no chat", but the camera-permission fallback
            // above can flip isVideo to false *after* setupButtons() has already made the
            // chat button visible — leaving that device with a reachable chat whose
            // banners never fire, while the partner's still do. The chat path is pure
            // Firestore and does not depend on the video track at all.
            listenForInCallMessages();
        };

        // Hard deadline: start the call after 3 s even if TURN fetch is still in-flight.
        //
        // With IceTransportsType.ALL, host and STUN-reflexive candidates are gathered
        // regardless of TURN availability, so the call can still connect via P2P if
        // credentials are slow.  3 s is enough for a warm disk cache hit (<100 ms) or
        // a single fast network round-trip, while staying well inside the 30 s ring window.
        final Runnable turnTimeoutRunnable = () -> {
            if (!TurnCredentialCache.get().isValid()) {
                Log.w(TAG, "TURN credentials not ready after 3 s — starting with STUN/host only");
            }
            doStartCall.run();
        };
        turnTimeoutHandler.postDelayed(turnTimeoutRunnable, 3_000);

        // Preferred path: start as soon as credentials are confirmed ready (typically <1 s
        // if the disk cache is warm, or a few seconds for a fresh network fetch).
        TurnCredentialFetcher.prefetch(success -> runOnUiThread(() -> {
            if (endedByUser || isFinishing() || isDestroyed()) return;
            Log.d(TAG, "TURN prefetch done (success=" + success + ") — starting call");
            turnTimeoutHandler.removeCallbacks(turnTimeoutRunnable);
            doStartCall.run();
        }));

        updateStatusUi(CallManager.CallState.OUTGOING_RINGING);
    }

    @Override
    protected void onResume() {
        super.onResume();
        isActivityVisible = true;
        // Coming back from a minimised call: the proximity lock was released on the way out.
        if (proximityWakeLock == null && !isFinishing() && callManager != null) {
            CallManager.CallState st = callManager.getCurrentState();
            if (st != CallManager.CallState.ENDED && st != CallManager.CallState.FAILED) {
                acquireProximityWakeLock();
            }
        }
        // Returning here means the in-call chat / permission dialog was dismissed.
        chatScreenOpen = false;
        suppressAutoPip = false;
        updateSpeakerButtonIcon();
        updatePipParams();
        // Coming back to the call from Home/Recents (the middle button) or another screen:
        // re-show the self-view PiP so it behaves like Google Meet. The SurfaceViewRenderer
        // itself recovers its frames automatically once the surface is recreated; we just have
        // to make sure the tile is visible again for a video call whose camera is still on.
        if (isVideo && !isCameraOff && localVideoPip != null && !isInPictureInPictureMode()) {
            localVideoPip.setVisibility(View.VISIBLE);
        }
        // Re-attach if a listener error killed the registration while we were away.
        listenForInCallMessages();
        // Surface anything that arrived while the call screen was not on top.
        if (pendingBannerPreview != null) {
            String preview = pendingBannerPreview;
            pendingBannerPreview = null;
            showNewMessageBanner(preview);
        }
        refreshSafetyNumberWarning();
        getSharedPreferences("duoshield_prefs", MODE_PRIVATE)
                .registerOnSharedPreferenceChangeListener(safetyNumberPrefListener);
    }

    @Override
    protected void onPause() {
        super.onPause();
        isActivityVisible = false;
        getSharedPreferences("duoshield_prefs", MODE_PRIVATE)
                .unregisterOnSharedPreferenceChangeListener(safetyNumberPrefListener);
    }

    private void onSafetyNumberPrefChanged(android.content.SharedPreferences prefs, String key) {
        if (partnerId == null || partnerId.isEmpty()) return;
        if (!com.duoshield.app.util.VerificationStore.isSafetyNumberKey(key, partnerId)) return;
        runOnUiThread(() -> {
            if (!isFinishing() && !isDestroyed()) {
                refreshSafetyNumberWarning();
            }
        });
    }

    private void refreshSafetyNumberWarning() {
        if (tvCallSafetyWarning == null) return;
        if (partnerId == null || partnerId.isEmpty()) {
            tvCallSafetyWarning.setVisibility(View.GONE);
            return;
        }
        com.duoshield.app.security.SafetyNumberSendPolicy.BadgeState trustState =
                com.duoshield.app.security.SafetyNumberSendPolicy.evaluateBadge(
                        false,
                        com.duoshield.app.util.VerificationStore.isMismatch(this, partnerId),
                        com.duoshield.app.util.VerificationStore.isSafetyNumberChanged(this, partnerId));
        if (trustState == com.duoshield.app.security.SafetyNumberSendPolicy.BadgeState.QR_MISMATCH) {
            tvCallSafetyWarning.setVisibility(View.VISIBLE);
            tvCallSafetyWarning.setText(R.string.call_safety_qr_mismatch);
            tvCallSafetyWarning.setTextColor(android.graphics.Color.WHITE);
            if (tvCallSafetyWarning.getBackground() != null) {
                tvCallSafetyWarning.getBackground().mutate().setTint(
                        ContextCompat.getColor(this, R.color.ds_danger));
            }
        } else if (trustState == com.duoshield.app.security.SafetyNumberSendPolicy.BadgeState.KEY_CHANGED) {
            tvCallSafetyWarning.setVisibility(View.VISIBLE);
            tvCallSafetyWarning.setText(R.string.call_safety_key_changed);
            tvCallSafetyWarning.setTextColor(0xFF1A1200);
            if (tvCallSafetyWarning.getBackground() != null) {
                tvCallSafetyWarning.getBackground().mutate().setTint(
                        ContextCompat.getColor(this, R.color.ds_warning));
            }
        } else {
            tvCallSafetyWarning.setVisibility(View.GONE);
        }
    }

    /**
     * Fires on Home / Recents (and whenever this activity launches another one, which is why
     * {@link #suppressAutoPip} exists). Releases the proximity lock so it can't black out the
     * screen while another app is in front, and on Android 8-11 enters PiP for video calls.
     * Android 12+ does the same through {@code setAutoEnterEnabled} in {@link #buildPipParams()}.
     */
    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        releaseProximityWakeLock();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && !suppressAutoPip) {
            enterPip();
        }
    }

    /**
     * Back behaviour (Google Meet style): the call keeps running. Video calls shrink to a
     * Picture-in-Picture window; voice calls (or devices without PiP) go to the background and
     * the ongoing-call notification is the way back in. Only End hangs up. If the call has
     * already finished there is nothing to keep alive, so just close.
     */
    private void minimizeCall() {
        switch (CallBackPolicy.onBack(isCallActive(), canUsePip())) {
            case CLOSE:
                finish();
                return;
            case ENTER_PIP:
                if (enterPip()) return;
                // PiP refused (disabled in settings, not allowed right now): fall through.
            case BACKGROUND:
            default:
                releaseProximityWakeLock();
                moveTaskToBack(true);
        }
    }

    /**
     * The one "user ended the call" path: End button, notification End and PiP End all land
     * here. {@link CallManager#hangup()} is a no-op once the call is already ENDED, so this is
     * safe to reach more than once. Back / Home never call this.
     */
    private void endCall() {
        endedByUser = true;      // tells onDestroy() this is a hang-up, not a detach
        // Detach video sinks BEFORE hangup() disposes native tracks/EGL so the SurfaceView
        // GL thread never renders a disposed track and glitches after hangup.
        detachVideoSinks();
        if (session != null) session.endCall();
        else if (callManager != null) callManager.hangup();
        finish();
    }

    private boolean isCallActive() {
        if (callManager == null) return false;
        CallManager.CallState st = callManager.getCurrentState();
        return st != CallManager.CallState.ENDED && st != CallManager.CallState.FAILED;
    }

    // ── Picture-in-Picture ────────────────────────────────────────────────────

    private boolean canUsePip() {
        return isVideo && CallPip.isSupported(this);
    }

    private boolean enterPip() {
        if (!canUsePip() || !isCallActive() || isInPictureInPictureMode()) return false;
        try {
            return enterPictureInPictureMode(buildPipParams());
        } catch (IllegalStateException | IllegalArgumentException e) {
            // PiP disabled by the user in system settings, or not allowed right now.
            Log.w(TAG, "enterPictureInPictureMode failed — falling back to background" + " (" + com.duoshield.app.util.LogRedact.error(e) + ")");
            return false;
        }
    }

    private PictureInPictureParams buildPipParams() {
        return CallPip.params(this, isMuted,
                CallBackPolicy.autoEnterPip(isCallActive(), suppressAutoPip, canUsePip()),
                pipSourceRectHint());
    }

    /**
     * Where the PiP window should animate from: the video surface, cropped (centred) to the
     * PiP aspect ratio so the system doesn't have to stretch it. {@code null} until the view
     * has been laid out, and while already in PiP.
     */
    private Rect pipSourceRectHint() {
        if (isInPictureInPictureMode()) return null;
        View src = (remoteVideoView != null && remoteVideoView.getVisibility() == View.VISIBLE)
                ? remoteVideoView : voiceOnlyBg;
        if (src == null || src.getWidth() == 0 || src.getHeight() == 0) return null;
        Rect r = new Rect();
        if (!src.getGlobalVisibleRect(r) || r.isEmpty()) return null;
        int[] c = CallPip.cropToPipAspect(r.left, r.top, r.right, r.bottom);
        return c == null ? null : new Rect(c[0], c[1], c[2], c[3]);
    }

    /** Pushes fresh PiP params (mute icon, auto-enter on/off). Safe to call at any time. */
    private void updatePipParams() {
        if (!canUsePip() || isFinishing() || isDestroyed()) return;
        try {
            setPictureInPictureParams(buildPipParams());
        } catch (IllegalStateException | IllegalArgumentException e) {
            Log.w(TAG, "setPictureInPictureParams failed" + " (" + com.duoshield.app.util.LogRedact.error(e) + ")");
        }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean inPip, Configuration newConfig) {
        super.onPictureInPictureModeChanged(inPip, newConfig);
        applyPipUi(inPip);
    }

    /**
     * The voice-only background (shown while the partner's video is off or not yet arrived) is
     * sized for a full screen. In the small PiP window shrink the avatar and add the partner's
     * name, since the header that normally carries it is hidden.
     */
    private void setCompactAvatar(boolean compact) {
        if (avatarFrame != null) {
            int size = dp(compact ? 56 : 180);
            ViewGroup.LayoutParams lp = avatarFrame.getLayoutParams();
            lp.width = size; lp.height = size;
            avatarFrame.setLayoutParams(lp);
        }
        if (tvCallAvatarInitial != null) {
            int size = dp(compact ? 56 : 124);
            ViewGroup.LayoutParams lp = tvCallAvatarInitial.getLayoutParams();
            lp.width = size; lp.height = size;
            tvCallAvatarInitial.setLayoutParams(lp);
            tvCallAvatarInitial.setTextSize(TypedValue.COMPLEX_UNIT_SP, compact ? 24 : 50);
        }
        if (tvPipPartnerName != null) {
            tvPipPartnerName.setText(partnerName);
            tvPipPartnerName.setVisibility(compact ? View.VISIBLE : View.GONE);
        }
        if (tvCallStatus != null) {
            tvCallStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, compact ? 12 : 15);
            ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) tvCallStatus.getLayoutParams();
            lp.topMargin = dp(compact ? 4 : 12);
            tvCallStatus.setLayoutParams(lp);
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /** In PiP only the remote video is shown; the full UI comes back when the window expands. */
    private void applyPipUi(boolean inPip) {
        if (inPip) {
            chromeHideHandler.removeCallbacksAndMessages(null);
            stopAvatarPulse();
            if (localVideoPip != null) pipSavedLocalVis = localVideoPip.getVisibility();
            if (bannerTurnWarning != null) pipSavedTurnVis = bannerTurnWarning.getVisibility();
            bannerDismissHandler.removeCallbacksAndMessages(null);
            if (bannerNewMessage != null) {
                bannerNewMessage.animate().cancel();
                bannerNewMessage.setVisibility(View.GONE);
            }
            setCompactAvatar(true);
            if (callHeader != null) {
                callHeader.animate().cancel();
                callHeader.setVisibility(View.GONE);
            }
            if (callControlsBar != null) {
                callControlsBar.animate().cancel();
                callControlsBar.setVisibility(View.GONE);
            }
            if (pillReconnecting != null)   pillReconnecting.setVisibility(View.GONE);
            if (pillAudioMuted != null)     pillAudioMuted.setVisibility(View.GONE);
            if (localVideoPip != null)      localVideoPip.setVisibility(View.GONE);
            if (bannerTurnWarning != null)  bannerTurnWarning.setVisibility(View.GONE);
            if (callPipSplitContainer != null && isVideo) {
                if (remoteVideoView != null) remoteVideoView.setVisibility(View.GONE);
                if (voiceOnlyBg != null)     voiceOnlyBg.setVisibility(View.GONE);
                callPipSplitContainer.setVisibility(View.VISIBLE);
                syncPipSplitTile();
            }
        } else {
            detachPipSplitSinks();
            if (callPipSplitContainer != null) callPipSplitContainer.setVisibility(View.GONE);
            setCompactAvatar(false);
            chromeVisible = true;
            if (callHeader != null) {
                callHeader.setAlpha(1f);
                callHeader.setTranslationY(0f);
                callHeader.setVisibility(View.VISIBLE);
            }
            if (callControlsBar != null) {
                callControlsBar.setAlpha(1f);
                callControlsBar.setTranslationY(0f);
                callControlsBar.setVisibility(View.VISIBLE);
            }
            if (pillReconnecting != null) {
                pillReconnecting.setVisibility(isReconnecting ? View.VISIBLE : View.GONE);
            }
            if (localVideoPip != null) {
                localVideoPip.setVisibility(isCameraOff ? View.GONE : pipSavedLocalVis);
            }
            if (bannerTurnWarning != null)  bannerTurnWarning.setVisibility(pipSavedTurnVis);
            applyRemoteCameraUi();
            updateSpeakerButtonIcon();
            updateAvatarPulse();
            scheduleChromeAutoHide();
            // Surface a chat message that arrived while in PiP (onResume() also does this when
            // it fires; the null-out below makes the two paths idempotent).
            if (pendingBannerPreview != null && !chatScreenOpen) {
                String preview = pendingBannerPreview;
                pendingBannerPreview = null;
                showNewMessageBanner(preview);
            }
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();

        // Everything below is this SCREEN's own state. The call itself belongs to CallSession.

        // Release the proximity wake lock — screen can turn back on normally.
        releaseProximityWakeLock();

        durationHandler.removeCallbacksAndMessages(null);
        bannerDismissHandler.removeCallbacksAndMessages(null);
        noAnswerHandler.removeCallbacksAndMessages(null);
        chatRetryHandler.removeCallbacksAndMessages(null);
        chromeHideHandler.removeCallbacksAndMessages(null);
        stopAvatarPulse();
        if (chatMessageListener != null) { chatMessageListener.remove(); chatMessageListener = null; }
        byte[] chatKey = callChatKey;
        callChatKey = null;
        if (chatKey != null) java.util.Arrays.fill(chatKey, (byte) 0);
        // Cancel the TURN-credential wait if it hasn't fired yet.
        if (turnTimeoutHandler != null) turnTimeoutHandler.removeCallbacksAndMessages(null);

        // Drop our sinks from the (still live) tracks, THEN release the renderers — FIRST,
        // before any teardown, so tracks can be disposed without a surface still rendering
        // them (which can crash the GL thread in libwebrtc). Also required for a detached call:
        // the tracks outlive this screen and must not keep feeding a released renderer.
        detachVideoSinks();
        releaseVideoRenderers();

        if (audioOutputSheet != null) {
            if (audioOutputSheet.isShowing()) audioOutputSheet.dismiss();
            audioOutputSheet = null;
        }

        if (session == null) return;   // onCreate bailed out before a call was started

        if (CallSessionPolicy.shouldDetachOnDestroy(endedByUser, session.wasConnected(), session.isActive())) {
            // The screen is going away but nobody asked to hang up (PiP window closed with the
            // X, system reclaimed us, night-mode change recreated us): the call carries on
            // behind its notification and the next screen adopts it.
            Log.i(TAG, "Call screen destroyed with a live call — detaching, call continues");
            session.detach(this);
        } else {
            // User hung up, the call ended, or it never connected: free everything — route,
            // PeerConnection/tracks/camera/EGL, audio focus, the notification.
            session.teardown();
        }
    }

    /** Lazily initialises the two side-by-side renderers used in system PiP 1:1 mode. */
    private void initPipSplitRenderers() {
        if (pipSplitInitialised || callManager == null) return;
        if (callPipLocalView == null || callPipRemoteView == null) return;
        EglBase eglBase = callManager.getEglBase();
        if (eglBase == null) return;
        callPipLocalView.init(eglBase.getEglBaseContext(), null);
        callPipLocalView.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL);
        callPipLocalView.setEnableHardwareScaler(true);

        callPipRemoteView.init(eglBase.getEglBaseContext(), null);
        callPipRemoteView.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL);
        callPipRemoteView.setEnableHardwareScaler(true);
        pipSplitInitialised = true;
    }

    /** Binds local (left) and remote (right) tracks & overlays inside the 1:1 system PiP tile. */
    private void syncPipSplitTile() {
        if (!isInPictureInPictureMode() || callPipSplitContainer == null || callManager == null) return;
        initPipSplitRenderers();
        if (!pipSplitInitialised) return;

        VideoTrack local  = isCameraOff ? null : callManager.getLocalVideoTrack();
        VideoTrack remote = remoteCameraOff ? null : callManager.getRemoteVideoTrack();

        attachPipSplitSink(true, local);
        attachPipSplitSink(false, remote);

        if (callPipLocalView != null) {
            callPipLocalView.setMirror(callManager.isFrontCamera());
            callPipLocalView.setVisibility(local != null ? View.VISIBLE : View.INVISIBLE);
        }
        if (tvCallPipLocalInitial != null) {
            tvCallPipLocalInitial.setVisibility(local != null ? View.GONE : View.VISIBLE);
        }
        if (ivCallPipLocalMuteBadge != null) {
            ivCallPipLocalMuteBadge.setVisibility(isMuted ? View.VISIBLE : View.GONE);
        }
        if (callPipRemoteView != null) {
            callPipRemoteView.setMirror(false);
            callPipRemoteView.setVisibility(remote != null ? View.VISIBLE : View.INVISIBLE);
        }
        if (tvCallPipRemoteInitial != null) {
            tvCallPipRemoteInitial.setVisibility(remote != null ? View.GONE : View.VISIBLE);
        }
        if (tvCallPipRemoteLabel != null) {
            tvCallPipRemoteLabel.setText(partnerName);
        }
    }

    private void attachPipSplitSink(boolean localHalf, VideoTrack target) {
        SurfaceViewRenderer view = localHalf ? callPipLocalView : callPipRemoteView;
        VideoTrack current       = localHalf ? pipSplitLocalTrack : pipSplitRemoteTrack;
        if (current == target || view == null) return;
        if (current != null) {
            try { current.removeSink(view); } catch (Exception ignored) { }
        }
        if (localHalf) pipSplitLocalTrack = null; else pipSplitRemoteTrack = null;
        if (target == null) return;
        try {
            target.addSink(view);
            if (localHalf) pipSplitLocalTrack = target; else pipSplitRemoteTrack = target;
        } catch (Exception ignored) { }
    }

    private void detachPipSplitSinks() {
        attachPipSplitSink(true, null);
        attachPipSplitSink(false, null);
    }

    /** Removes this screen's renderers from the live tracks without touching the tracks. */
    private void detachVideoSinks() {
        detachPipSplitSinks();
        if (callManager == null) return;
        try {
            VideoTrack remote = callManager.getRemoteVideoTrack();
            if (remote != null) {
                if (remoteVideoView != null) remote.removeSink(remoteVideoView);
                if (localVideoView  != null) remote.removeSink(localVideoView);
            }
            VideoTrack local = callManager.getLocalVideoTrack();
            if (local != null) {
                if (localVideoView  != null) local.removeSink(localVideoView);
                if (remoteVideoView != null) local.removeSink(remoteVideoView);
            }
        } catch (IllegalStateException e) {
            // Track already disposed (call ended underneath us) — nothing left to detach from.
            Log.d(TAG, "detachVideoSinks: track already disposed");
        }
    }

    // ── Lock participation ────────────────────────────────────────────────────
    //
    // This screen is not a BaseActivity (a lock screen or offline wall over a connecting call
    // would be worse than no check), so it used to be invisible to AppLockManager: the lock
    // timer ran for the whole call, and returning to a minimised call from the notification was
    // never lock-checked. It now counts as a foreground activity — and checks the lock on a
    // *return*, never on the first start.

    @Override
    protected void onStart() {
        super.onStart();
        boolean returning = hasBeenStopped || adopted;
        adopted = false;

        if (returning) {
            boolean lock = AppLockManager.shouldLock(this);
            if (CallSessionPolicy.shouldLockOnReturn(true, lock, BaseActivity.lockScreenActive)) {
                launchLockOverCall();
            } else if (!lock) {
                AppLockManager.onAppForegrounded(this);   // within the timeout: user is here
            }
        }

        // Count this screen only when the app was foreground when it started. If a background
        // timestamp is pending (e.g. an incoming call woke a locked app), counting would let
        // this screen's stop overwrite that older timestamp and quietly extend the lock window.
        countsForLock = !AppLockManager.hasBackgroundTimestamp(this);
        if (countsForLock) AppLockManager.onActivityStarted();
    }

    @Override
    protected void onStop() {
        super.onStop();
        hasBeenStopped = true;
        if (countsForLock) {
            countsForLock = false;
            AppLockManager.onActivityStopped(this);
        }
    }

    /**
     * Shows the lock screen over a call that was minimised past the lock timeout. After
     * unlocking, {@code LockScreenActivity} sends the user straight back to the call.
     */
    private void launchLockOverCall() {
        // Launching another activity looks like "leaving the call" to the PiP logic — it isn't.
        suppressAutoPip = true;
        updatePipParams();
        BaseActivity.lockScreenActive = true;
        Intent intent = new Intent(this, LockScreenActivity.class);
        intent.putExtra(LockScreenActivity.EXTRA_RETURN_TO_CALL, true);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        startActivity(intent);
    }

    // ── Adopting a live call ──────────────────────────────────────────────────

    /**
     * Attaches this new screen to a call that is already running — started by an earlier
     * instance of this activity that has since gone away, or still alive in another task.
     * Mirrors what the callbacks would have painted, from the state the session and the
     * {@link CallManager} kept.
     */
    private void adoptSession(CallSession s) {
        adopted     = true;
        session     = s;
        callManager = s.manager;
        isCaller    = s.isCaller;
        isVideo     = s.isVideo();
        partnerName = s.partnerName != null ? s.partnerName : "Unknown";
        partnerId   = s.partnerId;
        myUid       = s.myUid;
        callId      = s.callId();
        isMuted         = s.isMuted();
        isCameraOff     = s.isCameraOff();
        remoteCameraOff = s.isRemoteCameraOff();
        callStartMs     = s.callStartMs();

        bindViews();
        setupButtons();
        initVideoRenderers();      // the EGL context exists: the call is live
        s.attach(this);

        // Re-render the live tracks into the fresh surfaces.
        VideoTrack remote = callManager.getRemoteVideoTrack();
        if (remote != null) onRemoteVideoTrack(remote);
        else applyRemoteCameraUi();
        VideoTrack local = callManager.getLocalVideoTrack();
        if (local != null) onLocalVideoTrack(local);
        if (localVideoView != null) localVideoView.setMirror(callManager.isFrontCamera());

        paintControlState();
        updateSpeakerButtonIcon();
        updateStatusUi(callManager.getCurrentState());
        if (callStartMs > 0 && !durationTickScheduled) {
            durationTickScheduled = true;
            durationHandler.post(durationTick);
        }
        listenForInCallMessages();
        acquireProximityWakeLock();
        checkAndShowTurnWarning();
        updatePipParams();
        if (isInPictureInPictureMode()) {
            applyPipUi(true);
        }
    }

    /** Applies Google Meet active/idle pill styling to a circular control button. */
    private void styleToggleButton(ImageView btn, boolean active, int activeBgRes, int activeTint) {
        if (btn == null) return;
        btn.setBackgroundResource(active ? activeBgRes : R.drawable.bg_call_btn_circle);
        ImageViewCompat.setImageTintList(btn,
                ColorStateList.valueOf(active ? activeTint : 0xFFFFFFFF));
        btn.setAlpha(1f);
    }

    /** Mute / camera button state from the fields (used when adopting a call). */
    private void paintControlState() {
        if (btnMute != null) {
            btnMute.setImageResource(isMuted ? R.drawable.ic_mic_off : R.drawable.ic_mic);
            styleToggleButton(btnMute, isMuted, R.drawable.bg_call_btn_active_white, 0xFF131314);
            btnMute.setContentDescription(isMuted ? "Unmute microphone" : "Mute microphone");
        }
        if (ivSelfPipMuteBadge != null) {
            ivSelfPipMuteBadge.setVisibility(isMuted && !feedsSwapped ? View.VISIBLE : View.GONE);
        }
        if (btnCamera != null) {
            btnCamera.setImageResource(isCameraOff ? R.drawable.ic_videocam_off : R.drawable.ic_videocam);
            styleToggleButton(btnCamera, isCameraOff, R.drawable.bg_call_btn_active_white, 0xFF131314);
            btnCamera.setContentDescription(isCameraOff ? "Turn camera on" : "Turn camera off");
        }
        if (isCameraOff && localVideoPip != null) localVideoPip.setVisibility(View.GONE);
    }

    // ── CallSession.UiHooks ───────────────────────────────────────────────────

    @Override
    public void onMuteChanged(boolean muted) {
        runOnUiThread(() -> {
            isMuted = muted;
            if (btnMute != null) {
                btnMute.setImageResource(muted ? R.drawable.ic_mic_off : R.drawable.ic_mic);
                styleToggleButton(btnMute, muted, R.drawable.bg_call_btn_active_white, 0xFF131314);
                btnMute.setContentDescription(muted ? "Unmute microphone" : "Mute microphone");
            }
            if (ivSelfPipMuteBadge != null) {
                ivSelfPipMuteBadge.setVisibility(muted && !feedsSwapped ? View.VISIBLE : View.GONE);
            }
            if (isInPictureInPictureMode()) syncPipSplitTile();
            updatePipParams();
        });
    }

    @Override
    public void onAudioRouteChanged() {
        runOnUiThread(this::updateSpeakerButtonIcon);
    }

    // ── View binding ─────────────────────────────────────────────��────────────

    private void bindViews() {
        remoteVideoView     = findViewById(R.id.remoteVideoView);
        // The very first onResume() can run before layout, when there is no rect to hint yet.
        if (remoteVideoView != null) {
            remoteVideoView.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                if (r - l != or - ol || b - t != ob - ot) updatePipParams();
            });
        }
        localVideoView      = findViewById(R.id.localVideoView);
        localVideoPip       = findViewById(R.id.localVideoPip);
        if (localVideoPip != null) {
            localVideoPip.setOutlineProvider(android.view.ViewOutlineProvider.BACKGROUND);
            localVideoPip.setClipToOutline(true);
        }
        if (localVideoView != null) {
            localVideoView.setZOrderMediaOverlay(true);
        }
        voiceOnlyBg         = findViewById(R.id.voiceOnlyBg);
        tvCallPartnerName   = findViewById(R.id.tvCallPartnerName);
        tvCallStatus        = findViewById(R.id.tvCallStatus);
        tvCallSafetyWarning = findViewById(R.id.tvCallSafetyWarning);
        if (tvCallSafetyWarning != null) {
            tvCallSafetyWarning.setOnClickListener(v -> {
                if (partnerId == null || partnerId.isEmpty()) return;
                suppressAutoPip = true;
                updatePipParams();
                startActivity(new Intent(this, com.duoshield.app.KeyFingerprintActivity.class)
                        .putExtra("partner_uid", partnerId)
                        .putExtra("clear_safety_num_on_match", true));
            });
        }
        tvCallDuration      = findViewById(R.id.tvCallDuration);
        tvCallStatusOverlay = findViewById(R.id.tvCallStatusOverlay);
        tvCallAvatarInitial = findViewById(R.id.tvCallAvatarInitial);
        btnMute             = findViewById(R.id.btnMute);
        btnCamera           = findViewById(R.id.btnCamera);
        btnCameraLayout     = findViewById(R.id.btnCameraLayout);
        btnEndCall          = findViewById(R.id.btnEndCall);
        btnSpeaker          = findViewById(R.id.btnSpeaker);
        btnFlipCamera         = findViewById(R.id.btnFlipCamera);
        btnFlipLayout         = findViewById(R.id.btnFlipLayout);
        btnBack               = findViewById(R.id.btnBack);
        callHeader            = findViewById(R.id.callHeader);
        avatarFrame           = findViewById(R.id.avatarFrame);
        tvPipPartnerName      = findViewById(R.id.tvPipPartnerName);
        callControlsBar       = findViewById(R.id.callControlsBar);
        btnChat               = findViewById(R.id.btnChat);
        callTopStack          = findViewById(R.id.callTopStack);
        avatarPulseOuter      = findViewById(R.id.avatarPulseOuter);
        avatarPulseInner      = findViewById(R.id.avatarPulseInner);
        tvCallE2eeLabel       = findViewById(R.id.tvCallE2eeLabel);
        pillReconnecting      = findViewById(R.id.pillReconnecting);
        pillAudioMuted        = findViewById(R.id.pillAudioMuted);
        ivSelfPipMuteBadge    = findViewById(R.id.ivSelfPipMuteBadge);
        tvPipLabel            = findViewById(R.id.tvPipLabel);
        tvChatUnreadBadge     = findViewById(R.id.tvChatUnreadBadge);
        callPipSplitContainer   = findViewById(R.id.callPipSplitContainer);
        callPipLocalView        = findViewById(R.id.callPipLocalView);
        callPipRemoteView       = findViewById(R.id.callPipRemoteView);
        tvCallPipLocalInitial   = findViewById(R.id.tvCallPipLocalInitial);
        tvCallPipRemoteInitial  = findViewById(R.id.tvCallPipRemoteInitial);
        tvCallPipRemoteLabel    = findViewById(R.id.tvCallPipRemoteLabel);
        ivCallPipLocalMuteBadge = findViewById(R.id.ivCallPipLocalMuteBadge);

        applySystemBarInsets();
        if (remoteVideoView != null) {
            remoteVideoView.setOnClickListener(v -> toggleChrome());
        }
        if (pillAudioMuted != null) {
            pillAudioMuted.setOnClickListener(v -> restoreMutedAudio());
        }

        // TURN banner
        bannerTurnWarning = findViewById(R.id.bannerTurnWarning);
        tvTurnWarningText = findViewById(R.id.tvTurnWarningText);
        ImageView btnDismiss = findViewById(R.id.btnTurnWarningDismiss);
        if (btnDismiss != null) {
            btnDismiss.setOnClickListener(v -> bannerTurnWarning.setVisibility(View.GONE));
        }

        // New-message banner
        bannerNewMessage = findViewById(R.id.bannerNewMessage);
        tvNewMsgPreview  = findViewById(R.id.tvNewMsgPreview);
        btnChatLayout    = findViewById(R.id.btnChatLayout);
        if (bannerNewMessage != null) {
            bannerNewMessage.setOnClickListener(v -> {
                bannerNewMessage.setVisibility(View.GONE);
                bannerDismissHandler.removeCallbacksAndMessages(null);
                openInCallChat();
            });
        }

        // Populate static text
        String partnerInitial = partnerName.substring(0, 1).toUpperCase(Locale.US);
        tvCallPartnerName.setText(partnerName);
        tvCallAvatarInitial.setText(partnerInitial);
        if (tvCallPipRemoteInitial != null) tvCallPipRemoteInitial.setText(partnerInitial);
        if (tvCallPipRemoteLabel != null)   tvCallPipRemoteLabel.setText(partnerName);

        // In-call chat works for both voice and video calls (pure Firestore).
        if (btnChatLayout != null) btnChatLayout.setVisibility(View.VISIBLE);
        if (isVideo && btnCameraLayout != null) {
            btnCameraLayout.setVisibility(View.VISIBLE);
        }
        paintControlState();
        updateChatUnreadBadge();
    }

    private void applySystemBarInsets() {
        View root = findViewById(R.id.callRoot);
        if (root == null) return;
        final int baseTopPad = callTopStack != null ? callTopStack.getPaddingTop() : 0;
        final int baseBottomPad = callControlsBar != null ? callControlsBar.getPaddingBottom() : 0;
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            if (callTopStack != null) {
                callTopStack.setPadding(callTopStack.getPaddingLeft(), baseTopPad + bars.top,
                        callTopStack.getPaddingRight(), callTopStack.getPaddingBottom());
            }
            if (callControlsBar != null) {
                callControlsBar.setPadding(callControlsBar.getPaddingLeft(), callControlsBar.getPaddingTop(),
                        callControlsBar.getPaddingRight(), baseBottomPad + bars.bottom);
            }
            return insets;
        });
    }

    // ── Button listeners ─────────────────────────────────────────────────────��

    private void setupButtons() {
        // Back arrow: minimise the call (keeps it alive). Only the End button hangs up.
        if (btnBack != null) {
            btnBack.setOnClickListener(v -> minimizeCall());
        }

        // System back (button / gesture / predictive back): same behaviour as the arrow.
        // OnBackPressedCallback is required because the manifest opts in to predictive back,
        // which bypasses Activity.onBackPressed() on Android 13+.
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                minimizeCall();
            }
        });

        // Mute microphone
        // Goes through the session so the notification, the PiP window and this button stay in
        // sync; onMuteChanged() below repaints the button.
        btnMute.setOnClickListener(v -> {
            if (session != null) session.toggleMute();
        });

        // Camera toggle (video calls only) — turns camera on/off
        btnCamera.setOnClickListener(v -> {
            if (callManager == null) return;
            isCameraOff = !isCameraOff;
            if (session != null) session.setCameraOff(isCameraOff);
            callManager.setCameraEnabled(!isCameraOff);
            if (isCameraOff && feedsSwapped) {
                feedsSwapped = false;
                rebindVideoFeeds();
            }
            paintControlState();
            if (localVideoPip != null) {
                localVideoPip.setVisibility(isCameraOff ? View.GONE : View.VISIBLE);
            }
            scheduleChromeAutoHide();
        });

        // End call
        btnEndCall.setOnClickListener(v -> endCall());

        // Audio output — opens a bottom-sheet picker instead of simple toggle
        btnSpeaker.setOnClickListener(v -> {
            scheduleChromeAutoHide();
            showAudioOutputPicker();
        });

        // Flip camera (PiP button — visible when local video is live)
        btnFlipCamera.setOnClickListener(v -> {
            if (callManager != null) callManager.flipCamera();
        });

        // In-call chat
        if (btnChat != null) {
            btnChat.setOnClickListener(v -> openInCallChat());
        }

        // Draggable PiP — WhatsApp-style free drag, snaps to edge on release.
        setupPipDrag();
    }

    // ── Draggable local-video PiP ─────────────────────────────────────────────

    /**
     * Makes the "You" PiP freely draggable anywhere on screen.  On release it
     * snaps to whichever vertical edge (left or right) the PiP's centre is
     * closest to — the same behaviour as WhatsApp, FaceTime, and Signal.
     *
     * <p><b>Tap-vs-drag:</b> a displacement of less than 8 dp from the finger-down
     * point is treated as a tap, so the flip-camera button inside the PiP is still
     * perfectly clickable.
     *
     * <p><b>Snap animation:</b> 250 ms with {@link DecelerateInterpolator}, using a
     * hardware layer ({@code withLayer()}) for a smooth GPU composite over the
     * SurfaceViewRenderer.
     */
    private void setupPipDrag() {
        if (localVideoPip == null) return;

        final float[] dX      = {0f}; // view.getX() − rawX at ACTION_DOWN
        final float[] dY      = {0f}; // view.getY() − rawY at ACTION_DOWN
        final float[] downRX  = {0f}; // raw X at ACTION_DOWN (tap-vs-drag check)
        final float[] downRY  = {0f};
        final boolean[] moved = {false};

        localVideoPip.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {

                case MotionEvent.ACTION_DOWN:
                    v.animate().cancel(); // stop any ongoing snap
                    dX[0]     = v.getX() - event.getRawX();
                    dY[0]     = v.getY() - event.getRawY();
                    downRX[0] = event.getRawX();
                    downRY[0] = event.getRawY();
                    moved[0]  = false;
                    return true;

                case MotionEvent.ACTION_MOVE: {
                    float threshold =
                            8f * getResources().getDisplayMetrics().density;
                    if (!moved[0]
                            && (Math.abs(event.getRawX() - downRX[0]) > threshold
                             || Math.abs(event.getRawY() - downRY[0]) > threshold)) {
                        moved[0] = true;
                    }
                    if (moved[0]) {
                        View parent  = (View) v.getParent();
                        float margin = dp(12);
                        float minY   = getPipSafeTop(margin);
                        float maxY   = Math.max(minY, getPipSafeBottom(parent, v, margin));
                        float maxX   = Math.max(margin, parent.getWidth() - v.getWidth() - margin);
                        float newX   = Math.max(margin, Math.min(event.getRawX() + dX[0], maxX));
                        float newY   = Math.max(minY, Math.min(event.getRawY() + dY[0], maxY));
                        v.setX(newX);
                        v.setY(newY);
                    }
                    return true;
                }

                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (!moved[0]) {
                        // Pure tap — check flip-camera button using screen coordinates
                        // (btnFlipCamera is nested inside btnFlipLayout, so getLeft/getTop
                        // are relative to btnFlipLayout, not localVideoPip).
                        if (btnFlipCamera != null && btnFlipCamera.getVisibility() == View.VISIBLE) {
                            int[] loc = new int[2];
                            btnFlipCamera.getLocationOnScreen(loc);
                            float rx = event.getRawX();
                            float ry = event.getRawY();
                            int pad = dp(10);
                            if (rx >= loc[0] - pad && rx <= loc[0] + btnFlipCamera.getWidth() + pad
                                    && ry >= loc[1] - pad && ry <= loc[1] + btnFlipCamera.getHeight() + pad) {
                                btnFlipCamera.performClick();
                                return true;
                            }
                        }
                        v.performClick();
                        swapVideoFeeds();
                        return true;
                    }
                    // Snap to nearest of the 4 safe corners (Google Meet style).
                    View parent  = (View) v.getParent();
                    float margin = dp(16);
                    float minY   = getPipSafeTop(margin);
                    float maxY   = Math.max(minY, getPipSafeBottom(parent, v, margin));
                    float pipCX  = v.getX() + v.getWidth() / 2f;
                    float pipCY  = v.getY() + v.getHeight() / 2f;
                    float snapX  = (pipCX < parent.getWidth() / 2f)
                            ? margin
                            : Math.max(margin, parent.getWidth() - v.getWidth() - margin);
                    float snapY  = (pipCY < (minY + maxY) / 2f + v.getHeight() / 2f)
                            ? minY
                            : maxY;
                    v.animate()
                            .x(snapX)
                            .y(snapY)
                            .setDuration(250)
                            .setInterpolator(new DecelerateInterpolator())
                            .withLayer() // smooth composite over SurfaceViewRenderer
                            .start();
                    return true;
            }
            return false;
        });
    }

    private float getPipSafeTop(float margin) {
        if (callTopStack != null && callTopStack.getBottom() > 0) {
            return callTopStack.getBottom() + dp(8);
        }
        return dp(76) + margin;
    }

    private float getPipSafeBottom(View parent, View pip, float margin) {
        if (callControlsBar != null && callControlsBar.getTop() > 0) {
            return callControlsBar.getTop() - pip.getHeight() - dp(8);
        }
        return parent.getHeight() - pip.getHeight() - dp(120);
    }

    /** Tap-to-swap local & remote video feeds (Google Meet style). */
    private void swapVideoFeeds() {
        if (callManager == null || !isVideo || isCameraOff || remoteCameraOff) return;
        if (callManager.getLocalVideoTrack() == null || callManager.getRemoteVideoTrack() == null) return;
        feedsSwapped = !feedsSwapped;
        rebindVideoFeeds();
    }

    private void rebindVideoFeeds() {
        if (callManager == null || remoteVideoView == null || localVideoView == null) return;
        detachVideoSinks();
        VideoTrack local = callManager.getLocalVideoTrack();
        VideoTrack remote = callManager.getRemoteVideoTrack();
        boolean frontMirror = callManager.isFrontCamera();
        try {
            if (feedsSwapped && local != null && remote != null) {
                local.addSink(remoteVideoView);
                remote.addSink(localVideoView);
                remoteVideoView.setMirror(frontMirror);
                localVideoView.setMirror(false);
            } else {
                feedsSwapped = false;
                if (remote != null) remote.addSink(remoteVideoView);
                if (local != null)  local.addSink(localVideoView);
                remoteVideoView.setMirror(false);
                localVideoView.setMirror(frontMirror);
            }
        } catch (IllegalStateException e) {
            Log.d(TAG, "rebindVideoFeeds: track already disposed");
        }
        if (tvPipLabel != null) {
            tvPipLabel.setText(feedsSwapped ? partnerName : "You");
        }
        if (ivSelfPipMuteBadge != null) {
            ivSelfPipMuteBadge.setVisibility(isMuted && !feedsSwapped ? View.VISIBLE : View.GONE);
        }
    }

    // ── Meet tap-to-hide chrome ───────────────────────────────────────────────

    private boolean canAutoHideChrome() {
        if (!isVideo || isInPictureInPictureMode() || isReconnecting) return false;
        if (callManager == null || callManager.getCurrentState() != CallManager.CallState.CONNECTED) return false;
        return remoteVideoView != null && remoteVideoView.getVisibility() == View.VISIBLE;
    }

    private void toggleChrome() {
        if (!canAutoHideChrome()) return;
        setChromeVisible(!chromeVisible, true);
    }

    private void setChromeVisible(boolean visible, boolean animate) {
        chromeVisible = visible;
        chromeHideHandler.removeCallbacks(chromeAutoHideRunnable);
        if (isInPictureInPictureMode()) return;

        float targetAlpha = visible ? 1f : 0f;
        float headerTy = visible ? 0f : -dp(24);
        float dockTy = visible ? 0f : dp(36);
        long dur = animate ? 220L : 0L;

        if (callHeader != null) {
            callHeader.animate().cancel();
            if (visible) callHeader.setVisibility(View.VISIBLE);
            callHeader.animate()
                    .alpha(targetAlpha)
                    .translationY(headerTy)
                    .setDuration(dur)
                    .setInterpolator(new DecelerateInterpolator())
                    .withEndAction(() -> {
                        if (!chromeVisible && callHeader != null) {
                            callHeader.setVisibility(View.INVISIBLE);
                        }
                    })
                    .start();
        }
        if (callControlsBar != null) {
            callControlsBar.animate().cancel();
            if (visible) callControlsBar.setVisibility(View.VISIBLE);
            callControlsBar.animate()
                    .alpha(targetAlpha)
                    .translationY(dockTy)
                    .setDuration(dur)
                    .setInterpolator(new DecelerateInterpolator())
                    .withEndAction(() -> {
                        if (!chromeVisible && callControlsBar != null) {
                            callControlsBar.setVisibility(View.INVISIBLE);
                        }
                    })
                    .start();
        }
        if (visible) {
            scheduleChromeAutoHide();
        }
    }

    private void scheduleChromeAutoHide() {
        chromeHideHandler.removeCallbacks(chromeAutoHideRunnable);
        if (chromeVisible && canAutoHideChrome()) {
            chromeHideHandler.postDelayed(chromeAutoHideRunnable, CHROME_AUTO_HIDE_MS);
        }
    }

    private void restoreMutedAudio() {
        AudioRouteController.Kind target = isVideo
                ? AudioRouteController.Kind.SPEAKER
                : AudioRouteController.Kind.EARPIECE;
        if (!applyRouteKind(target)) {
            applyRouteKind(AudioRouteController.Kind.SPEAKER);
        }
        AudioRouteController routes = audioRoutes();
        isSpeakerOn = routes != null && routes.currentKind() == AudioRouteController.Kind.SPEAKER;
        if (session != null) session.setSpeakerPreferred(isSpeakerOn);
        updateSpeakerButtonIcon();
    }

    // ── Audio setup ───────────────────────────────────────────────────────────

    private void updateSpeakerButtonIcon() {
        if (btnSpeaker == null) return;
        AudioRouteController routes = audioRoutes();
        if (routes == null) return;
        // Read the live route back from the framework rather than a local boolean, so the icon
        // cannot drift from what the device is actually playing through.
        AudioRouteController.Kind kind = routes.currentKind();
        int iconRes;
        switch (kind) {
            case BLUETOOTH: iconRes = R.drawable.ic_bluetooth_audio; break;
            case SPEAKER:   iconRes = R.drawable.ic_speaker_on;      break;
            case WIRED:     iconRes = R.drawable.ic_headset;         break;
            case MUTED:     iconRes = R.drawable.ic_volume_off;      break;
            default:        iconRes = R.drawable.ic_call_phone;      break;
        }
        btnSpeaker.setImageResource(iconRes);
        if (kind == AudioRouteController.Kind.SPEAKER || kind == AudioRouteController.Kind.BLUETOOTH) {
            styleToggleButton(btnSpeaker, true, R.drawable.bg_call_btn_active_tonal, 0xFF041E49);
        } else if (kind == AudioRouteController.Kind.MUTED) {
            styleToggleButton(btnSpeaker, true, R.drawable.bg_call_btn_red, 0xFFFFFFFF);
        } else {
            styleToggleButton(btnSpeaker, false, R.drawable.bg_call_btn_circle, 0xFFFFFFFF);
        }
        if (pillAudioMuted != null) {
            pillAudioMuted.setVisibility(kind == AudioRouteController.Kind.MUTED && !isInPictureInPictureMode()
                    ? View.VISIBLE : View.GONE);
        }
        // Only engage the ear-proximity screen-off lock during voice calls routed to the earpiece.
        if (!isVideo) {
            if (kind == AudioRouteController.Kind.EARPIECE && isCallActive() && isActivityVisible) {
                acquireProximityWakeLock();
            } else {
                releaseProximityWakeLock();
            }
        }
    }
    private AudioRouteController audioRoutes() {
        return callManager != null ? callManager.audioRoute() : null;
    }

    /**
     * Applies the first available route of {@code kind}.
     *
     * @return {@code true} when the framework accepted it. Callers surface a failure to the
     *         user instead of leaving a checkmark on a route that never took effect.
     */
    private boolean applyRouteKind(AudioRouteController.Kind kind) {
        AudioRouteController routes = audioRoutes();
        if (routes == null) return false;
        // MUTED is synthetic — it has no framework device, so it is never in availableRoutes().
        if (kind == AudioRouteController.Kind.MUTED) {
            return routes.apply(AudioRouteController.mutedRoute());
        }
        for (AudioRouteController.Route r : routes.availableRoutes()) {
            if (r.kind == kind) return routes.apply(r);
        }
        return false;
    }

    /** Row icon for a route family, matching the reference design's sheet. */
    private static int iconForRoute(AudioRouteController.Kind kind) {
        switch (kind) {
            case SPEAKER:   return R.drawable.ic_speaker_on;
            case BLUETOOTH: return R.drawable.ic_bluetooth_audio;
            case MUTED:     return R.drawable.ic_volume_off;
            case WIRED:     return R.drawable.ic_headset;
            case EARPIECE:
            default:        return R.drawable.ic_call_phone;
        }
    }

    /**
     * Asks for BLUETOOTH_CONNECT so Bluetooth rows can show the real device name.
     *
     * <p>Deliberately non-blocking: the picker is shown either way and the routes still work,
     * the labels are just generic without the grant. Re-requested each time the sheet opens
     * only while the permission is still missing.
     */
    private void requestBluetoothNamePermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED) return;
        try {
            suppressAutoPip = true;
            updatePipParams();
            requestPermissions(
                    new String[]{Manifest.permission.BLUETOOTH_CONNECT},
                    REQ_BLUETOOTH_CONNECT);
        } catch (Exception e) {
            Log.w(TAG, "BLUETOOTH_CONNECT request failed" + " (" + com.duoshield.app.util.LogRedact.error(e) + ")");
            suppressAutoPip = false;
            updatePipParams();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_BLUETOOTH_CONNECT) return;
        // A request that resolves without showing a dialog never pauses the activity, so
        // onResume() would not clear this. Always release the PiP hold here.
        suppressAutoPip = false;
        updatePipParams();
        // Reopen the sheet on grant so the user immediately sees the named device rather than
        // having to tap the button a second time.
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED
                && !isFinishing() && !isDestroyed()) {
            showAudioOutputPicker();
        }
    }


    // ── Video renderer init ───────────────────────────────────────────────────

    private void initVideoRenderers() {
        EglBase eglBase = callManager.getEglBase();
        if (eglBase == null) return;
        remoteVideoView.init(eglBase.getEglBaseContext(), null);
        remoteVideoView.setMirror(false);
        remoteVideoView.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL);

        // ── ROOT CAUSE OF "I can't see my own video" (the transparent PiP) ──
        // Both the remote feed and the local PiP are GPU SurfaceViews. By default every
        // SurfaceView punches a hole through the window and is composited BEHIND it, so two
        // overlapping SurfaceViews render in an undefined Z order — on most devices the
        // full-screen remote surface wins and the smaller PiP surface is drawn underneath it,
        // which is exactly why the "You" tile looked see-through (you saw the remote feed
        // through it) for the first seconds of every call.
        //
        // setZOrderMediaOverlay(true) lifts the local surface onto the media-overlay layer so it
        // composites ON TOP of the remote surface. It MUST be called before init() creates the
        // surface. This also makes the PiP survive returning to the call from Home/Recents (the
        // middle button): the overlay ordering is re-applied when the surface is recreated, so
        // the self-view comes back instead of going blank — matching Google Meet.
        localVideoView.setZOrderMediaOverlay(true);
        localVideoView.init(eglBase.getEglBaseContext(), null);
        // The capturer starts on the front camera, whose frames are un-mirrored (i.e. reversed
        // from the user's point of view). Mirroring the self-preview makes it behave like a
        // real mirror, matching WhatsApp. The rear camera must NOT be mirrored, so this flips
        // back and forth via onLocalMirrorChanged() whenever the camera is switched.
        localVideoView.setMirror(callManager.isFrontCamera());
        localVideoView.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL);
    }

    // ── Audio output picker ───────────────────────────────────────────────────

    /**
     * Shows a bottom-sheet audio-output picker that mirrors the design in the
     * reference screenshot: Speaker / Phone (earpiece) / Bluetooth devices /
     * Turn off sound / Cancel. The active device is indicated by a purple
     * checkmark on the right.
     */
    private void showAudioOutputPicker() {
        AudioRouteController routes = audioRoutes();
        if (routes == null) return;

        // Bluetooth device *names* need BLUETOOTH_CONNECT on API 31+. Ask here rather than
        // gating the whole picker on it: without the grant the route still works, the row is
        // just labelled generically (see AudioRouteController.labelFor).
        requestBluetoothNamePermission();

        // Replace any sheet already on screen (e.g. the one open while the BLUETOOTH_CONNECT
        // dialog was answered) so grants never stack two sheets.
        if (audioOutputSheet != null && audioOutputSheet.isShowing()) audioOutputSheet.dismiss();

        BottomSheetDialog dialog = new BottomSheetDialog(this);
        audioOutputSheet = dialog;
        View sheetView = getLayoutInflater().inflate(R.layout.bottom_sheet_audio_output, null);
        dialog.setContentView(sheetView);

        // Make the BottomSheetDialog's wrapper FrameLayout transparent so the
        // rounded-corner bg_audio_sheet drawable on our content view shows correctly.
        sheetView.post(() -> {
            View parent = (View) sheetView.getParent();
            if (parent != null) parent.setBackgroundColor(Color.TRANSPARENT);
        });

        LinearLayout container = sheetView.findViewById(R.id.audioOutputContainer);

        // Rows come from the framework's live device list, so a row can never be one the
        // framework would refuse. The checkmark is read back from the active route (device id
        // included, which distinguishes two paired headsets) instead of a local boolean.
        AudioRouteController.Kind activeKind = routes.currentKind();
        int activeDeviceId = routes.currentDeviceId();

        for (AudioRouteController.Route route : routes.availableRoutes()) {
            boolean checked = route.kind == activeKind
                    && (activeDeviceId < 0 || activeDeviceId == route.deviceId);
            addAudioOutputItem(container, iconForRoute(route.kind), route.label,
                    checked, () -> {
                        if (routes.apply(route)) {
                            isSpeakerOn = route.kind == AudioRouteController.Kind.SPEAKER;
                            if (session != null) session.setSpeakerPreferred(isSpeakerOn);
                        } else {
                            // Surfacing this beats leaving a checkmark on a route that the
                            // framework rejected — the exact failure mode this screen had.
                            Toast.makeText(CallActivity.this,
                                    "Couldn't switch to " + route.label,
                                    Toast.LENGTH_SHORT).show();
                        }
                        updateSpeakerButtonIcon();
                        dialog.dismiss();
                    });
        }

        // ── Turn off sound ──
        // Silences only what *we* hear, by disabling the remote audio track. The previous
        // version also muted the microphone, which cut our voice off for the partner — the
        // opposite of what this row promises. The mic button is left untouched.
        addAudioOutputItem(container, R.drawable.ic_volume_off, "Turn off sound",
                activeKind == AudioRouteController.Kind.MUTED, () -> {
                    if (!applyRouteKind(AudioRouteController.Kind.MUTED)) {
                        Toast.makeText(CallActivity.this,
                                "Couldn't turn off sound", Toast.LENGTH_SHORT).show();
                    }
                    isSpeakerOn = false;
                    if (session != null) session.setSpeakerPreferred(false);
                    updateSpeakerButtonIcon();
                    dialog.dismiss();
                });

        // ── Cancel ──
        addAudioOutputItem(container, R.drawable.ic_close, "Cancel",
                false, dialog::dismiss);

        dialog.show();
    }

    /** Inflates one row into the audio-output bottom sheet. */
    private void addAudioOutputItem(LinearLayout container, int iconRes,
                                    String label, boolean checked, Runnable onClick) {
        View item = getLayoutInflater().inflate(R.layout.item_audio_output, container, false);
        ImageView ivIcon  = item.findViewById(R.id.ivAudioIcon);
        TextView  tvLabel = item.findViewById(R.id.tvAudioLabel);
        ImageView ivCheck = item.findViewById(R.id.ivAudioCheck);
        ivIcon.setImageResource(iconRes);
        tvLabel.setText(label);
        ivCheck.setVisibility(checked ? View.VISIBLE : View.GONE);
        if (checked) {
            item.setBackgroundResource(R.drawable.bg_audio_row_selected);
            ImageViewCompat.setImageTintList(ivIcon, ColorStateList.valueOf(0xFFA8C7FA));
            ImageViewCompat.setImageTintList(ivCheck, ColorStateList.valueOf(0xFFA8C7FA));
            tvLabel.setTextColor(0xFFA8C7FA);
        }
        item.setOnClickListener(v -> onClick.run());
        container.addView(item);
    }

    // ── In-call message notifications ─────────────────────────────────────────

    /**
     * Listens for new in-call chat messages and shows a banner for partner messages.
     *
     * <p><b>History of this bug.</b> The first implementation filtered by
     * {@code ts > listenStartMs}. With even a few seconds of clock skew between the
     * two devices the partner's messages carried a smaller ts and the query dropped
     * them, so one side never got a banner.
     *
     * <p>The follow-up fix removed the ts filter but added an "initial load" pass
     * that marked <em>every</em> document in the first snapshot as already-seen and
     * returned early. That reintroduced the same one-sided symptom for a different
     * reason: the content of Firestore's first snapshot is not deterministic. It is
     * raised from the local cache when there is cached data and from the server
     * otherwise, so whether a freshly-sent message lands *in* the first snapshot or
     * arrives *after* it as an ADDED change depends on cache warmth and round-trip
     * timing — which differ per device. On the device where the message happened to
     * be inside that first snapshot it was silently swallowed as "history" and the
     * banner never fired, while the other device saw it as ADDED and worked. Hence
     * "the pop-up only comes on one side".
     *
     * <p><b>Current approach.</b> The {@code calls/{callId}/chat} subcollection is
     * created fresh for each call and swept when the call document is deleted, so
     * there is no historical backlog that needs suppressing — the seed pass had no
     * legitimate purpose. Every ADDED change is therefore processed, with
     * {@link #seenChatMsgIds} as the only dedupe (it also absorbs the duplicate
     * cache→server delivery of the same document). No wall-clock comparison is
     * involved, so device clock skew cannot affect it either.
     *
     * <p><b>Third and actual cause of the one-sided report.</b> Neither fix above touched
     * listener <em>survival</em>. The caller attaches here right after {@code startCall()},
     * before the {@code calls/{callId}} document has been written, so the rule guarding
     * {@code calls/{callId}/chat} cannot resolve its parent and Firestore rejects the query.
     * A rejected snapshot listener is never retried by the SDK, so the caller stayed deaf
     * for the entire call while the callee — which attaches after the document exists —
     * worked normally. Sending still worked from both devices (the chat screen attaches
     * later, once the document is there), which is why the symptom looked purely cosmetic.
     * The error branch below now re-attaches with backoff instead of returning.
     */
    private void listenForInCallMessages() {
        if (callId == null || myUid == null) return;
        // Idempotent: the callee attaches from onCreate (callId arrives in the Intent)
        // and the caller attaches as soon as CallManager has generated the callId.
        // Whichever path runs first wins; a second call is a no-op rather than a
        // duplicate listener that would double-banner every message.
        if (chatMessageListener != null) return;

        if (callChatKey == null && partnerId != null) {
            InCallChatCrypto.resolveKeyAsync(this, partnerId, callId, new InCallChatCrypto.KeyCallback() {
                @Override public void onKeyReady(byte[] key) {
                    if (isFinishing() || isDestroyed()) {
                        if (key != null) java.util.Arrays.fill(key, (byte) 0);
                        return;
                    }
                    byte[] prev = callChatKey;
                    callChatKey = key;
                    if (prev != null && prev != key) java.util.Arrays.fill(prev, (byte) 0);
                }
                @Override public void onKeyUnavailable() { }
            });
        }

        chatMessageListener = FirebaseFirestore.getInstance()
                .collection("calls").document(callId)
                .collection("chat")
                .orderBy("ts", com.google.firebase.firestore.Query.Direction.ASCENDING)
                .addSnapshotListener((snapshots, e) -> {
                    if (e != null) {
                        // Never fail silently: a PERMISSION_DENIED or transient network
                        // error here is invisible to the user and looks exactly like
                        // "the banner works for them but not for me".
                        //
                        // Firestore does NOT resurrect a rejected listener, so simply
                        // logging and returning left this device permanently deaf to the
                        // partner's messages. Drop the dead registration and re-attach with
                        // backoff: by then the parent call document exists and the rule
                        // passes. seenChatMsgIds survives the re-attach, so the replayed
                        // ADDED changes cannot double-banner, and any message sent during
                        // the dead window still surfaces on the first successful snapshot.
                        Log.w(TAG, "In-call chat listener error — re-attaching (attempt "
                                + chatListenAttempts + ")" + " (" + com.duoshield.app.util.LogRedact.error(e) + ")");
                        if (chatMessageListener != null) {
                            chatMessageListener.remove();
                            chatMessageListener = null;
                        }
                        if (isFinishing() || isDestroyed()) return;
                        if (chatListenAttempts >= CHAT_LISTEN_MAX_ATTEMPTS) {
                            Log.e(TAG, "In-call chat listener gave up after "
                                    + chatListenAttempts + " attempts — no message banners");
                            return;
                        }
                        long delay = Math.min(600L * (1L << chatListenAttempts),
                                              CHAT_LISTEN_RETRY_CAP_MS);
                        chatListenAttempts++;
                        chatRetryHandler.postDelayed(this::listenForInCallMessages, delay);
                        return;
                    }
                    if (snapshots == null) return;
                    // A snapshot arrived, so the listener is healthy: reset the backoff so a
                    // later transient network drop gets its full retry budget again.
                    chatListenAttempts = 0;
                    for (DocumentChange dc : snapshots.getDocumentChanges()) {
                        if (dc.getType() != DocumentChange.Type.ADDED) continue;
                        String senderId = dc.getDocument().getString("senderId");
                        if (myUid.equals(senderId)) continue; // skip my own messages
                        String text = dc.getDocument().getString("text");
                        if (text == null || text.isEmpty()) continue;
                        // Set.add() returns false when the id was already present, so this
                        // is both the "already bannered" check and the record, in one step.
                        if (!seenChatMsgIds.add(dc.getDocument().getId())) continue;
                        if (!InCallChatCrypto.isEncrypted(text)) {
                            text = "New encrypted message";
                        } else {
                            byte[] key = callChatKey;
                            Long tsObj = dc.getDocument().getLong("ts");
                            long ts = tsObj != null ? tsObj : 0L;
                            if (key != null) {
                                try {
                                    text = InCallChatCrypto.decrypt(key, callId, senderId, ts, text);
                                } catch (Exception ex) {
                                    text = "New encrypted message";
                                }
                            } else {
                                text = "New encrypted message";
                            }
                        }
                        String preview = text.length() > 48 ? text.substring(0, 48) + "…" : text;
                        runOnUiThread(() -> deliverNewMessageBanner(preview));
                    }
                });
    }

    /**
     * Decides where a partner message announcement goes.
     *
     * <p>The listener keeps running while this activity is in the background, so animating
     * the pill there burned the 4-second auto-dismiss window against a screen nobody could
     * see — the user came back to the call and had no idea a message had arrived. Three
     * cases:
     * <ul>
     *   <li><b>In-call chat open</b> — the message is already visible in the thread, so a
     *       banner would be noise. Skip it.</li>
     *   <li><b>Call screen hidden</b> (home button, another app) — hold the
     *       latest preview and show it from {@link #onResume()}.</li>
     *   <li><b>Call screen visible</b> — show it now.</li>
     * </ul>
     */
    private void deliverNewMessageBanner(String preview) {
        if (chatScreenOpen) return;
        unreadChatCount++;
        updateChatUnreadBadge();
        if (!isActivityVisible || isInPictureInPictureMode()) { pendingBannerPreview = preview; return; }
        showNewMessageBanner(preview);
    }

    private void updateChatUnreadBadge() {
        if (tvChatUnreadBadge == null) return;
        if (unreadChatCount <= 0) {
            tvChatUnreadBadge.setVisibility(View.GONE);
        } else {
            tvChatUnreadBadge.setText(unreadChatCount > 9 ? "9+" : String.valueOf(unreadChatCount));
            tvChatUnreadBadge.setVisibility(View.VISIBLE);
        }
    }

    /**
     * Slides in the new-message pill banner at the top of the screen.
     * Auto-dismisses after 4 seconds. Tapping it opens the in-call chat.
     */
    private void showNewMessageBanner(String preview) {
        if (bannerNewMessage == null || tvNewMsgPreview == null) return;
        float slideY = 44f * getResources().getDisplayMetrics().density;
        tvNewMsgPreview.setText(preview);
        bannerNewMessage.setVisibility(View.VISIBLE);
        bannerNewMessage.setAlpha(0f);
        bannerNewMessage.setTranslationY(-slideY);
        bannerNewMessage.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(220)
                .start();
        // Reset the auto-dismiss timer on each new message so rapid messages extend the window
        bannerDismissHandler.removeCallbacksAndMessages(null);
        bannerDismissHandler.postDelayed(() -> {
            if (bannerNewMessage != null) {
                bannerNewMessage.animate()
                        .alpha(0f)
                        .translationY(-slideY)
                        .setDuration(180)
                        .withEndAction(() -> {
                            if (bannerNewMessage != null)
                                bannerNewMessage.setVisibility(View.GONE);
                        })
                        .start();
            }
        }, 4_000);
    }

    // ── In-call chat ────────────────────────────────────────��─────────────────

    private void openInCallChat() {
        if (callId == null || myUid == null) {
            Toast.makeText(this, "Chat unavailable — call not yet established",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        // While the thread is on screen the partner's messages are already visible in it,
        // so suppress the pill instead of stacking a banner behind the chat UI. Cleared in
        // onResume() when the user comes back to the call.
        chatScreenOpen       = true;
        pendingBannerPreview = null;
        unreadChatCount      = 0;
        updateChatUnreadBadge();
        // Opening chat is not "leaving the call": keep it out of PiP.
        suppressAutoPip      = true;
        updatePipParams();

        Intent intent = new Intent(this, InCallChatActivity.class);
        intent.putExtra(InCallChatActivity.EXTRA_CALL_ID,      callId);
        intent.putExtra(InCallChatActivity.EXTRA_MY_UID,       myUid);
        intent.putExtra(InCallChatActivity.EXTRA_PARTNER_ID,   partnerId);
        intent.putExtra(InCallChatActivity.EXTRA_PARTNER_NAME, partnerName);
        // Drives whether the chat screen floats the video PiP — there is nothing to show on a
        // voice-only call.
        intent.putExtra(InCallChatActivity.EXTRA_IS_VIDEO, isVideo);
        startActivity(intent);
    }

    // ── TURN quota warning ────────────────────────────────────────��───────────

    /**
     * Shows or updates the TURN quota warning banner.
     *
     * <ul>
     *   <li><b>Near limit (≥70 GB):</b> amber banner — user can dismiss it.</li>
     *   <li><b>Local budget reached (≥80 GB):</b> red-tinted banner — TURN is disabled on this installation.</li>
     * </ul>
     */
    private void checkAndShowTurnWarning() {
        if (bannerTurnWarning == null || tvTurnWarningText == null) return;
        if (isInPictureInPictureMode()) return;
        TurnBandwidthTracker tracker = TurnBandwidthTracker.get(this);

        if (tracker.isLimitReached() || tracker.isNearLimit()) {
            android.graphics.drawable.Drawable warnIcon =
                    ContextCompat.getDrawable(this, R.drawable.ic_warning);
            if (warnIcon != null) {
                warnIcon = warnIcon.mutate();
                int sz = (int) (16 * getResources().getDisplayMetrics().density);
                warnIcon.setBounds(0, 0, sz, sz);
                warnIcon.setTint(0xFFFFD54F);
                tvTurnWarningText.setCompoundDrawablePadding(
                        (int) (8 * getResources().getDisplayMetrics().density));
                tvTurnWarningText.setCompoundDrawablesRelative(warnIcon, null, null, null);
            }
        }
        if (tracker.isLimitReached()) {
            tvTurnWarningText.setText(
                    "This device reached its 80 GB monthly TURN egress budget. "
                    + "This call uses direct connection only — it may not connect on mobile data or corporate networks.");
            bannerTurnWarning.setBackgroundColor(0xCC8B1A00);
            bannerTurnWarning.setVisibility(View.VISIBLE);
        } else if (tracker.isNearLimit()) {
            tvTurnWarningText.setText(
                    "Estimated TURN egress is above 70 GB this month ("
                    + tracker.getSummary() + "). "
                    + "Calls may stop relaying near month end.");
            bannerTurnWarning.setBackgroundColor(0xCC7B2F00);
            bannerTurnWarning.setVisibility(View.VISIBLE);
        } else {
            tvTurnWarningText.setCompoundDrawablesRelative(null, null, null, null);
            bannerTurnWarning.setVisibility(View.GONE);
        }
    }

    // ── CallManager.CallListener ──────────────────────────────────────────────

    @Override
    public void onCallStateChanged(CallManager.CallState state) {
        // Cancel the no-answer watchdog as soon as the call leaves OUTGOING_RINGING —
        // whether the callee answers, declines, or the connection otherwise progresses.
        if (state != CallManager.CallState.OUTGOING_RINGING) {
            noAnswerHandler.removeCallbacks(noAnswerRunnable);
        }
        runOnUiThread(() -> {
            updateStatusUi(state);
            updatePipParams();
            // Refresh TURN banner on CONNECTED (relay may have been skipped due to cap).
            if (state == CallManager.CallState.CONNECTED) {
                checkAndShowTurnWarning();
            }
        });
    }


    @Override
    public void onReconnectingChanged(boolean reconnecting) {
        runOnUiThread(() -> {
            isReconnecting = reconnecting;
            if (pillReconnecting != null) {
                pillReconnecting.setVisibility(reconnecting && !isInPictureInPictureMode()
                        ? View.VISIBLE : View.GONE);
            }
            if (reconnecting) {
                setChromeVisible(true, true);
            } else {
                scheduleChromeAutoHide();
            }
        });
    }

    @Override
    public void onRemoteVideoTrack(VideoTrack track) {
        runOnUiThread(() -> {
            if (feedsSwapped && localVideoView != null) {
                track.addSink(localVideoView);
            } else if (remoteVideoView != null) {
                track.addSink(remoteVideoView);
            }
            applyRemoteCameraUi();
        });
    }

    @Override
    public void onRemoteCameraChanged(boolean enabled) {
        runOnUiThread(() -> {
            remoteCameraOff = !enabled;
            applyRemoteCameraUi();
        });
    }

    @Override
    public void onCallBusy() {
        runOnUiThread(() -> {
            if (tvCallStatus != null) tvCallStatus.setText("Busy");
            Toast.makeText(this, partnerName + " is busy on another call", Toast.LENGTH_LONG).show();
        });
    }

    private void applyRemoteCameraUi() {
        boolean hasTrack = callManager != null && callManager.getRemoteVideoTrack() != null;
        boolean showVideo = CallSessionPolicy.shouldShowRemoteVideo(hasTrack, remoteCameraOff);
        if (!showVideo && feedsSwapped) {
            feedsSwapped = false;
            rebindVideoFeeds();
        }
        if (isInPictureInPictureMode() && callPipSplitContainer != null && isVideo) {
            if (remoteVideoView != null) remoteVideoView.setVisibility(View.GONE);
            if (voiceOnlyBg != null)     voiceOnlyBg.setVisibility(View.GONE);
            callPipSplitContainer.setVisibility(View.VISIBLE);
            syncPipSplitTile();
            updatePipParams();
            return;
        }
        if (remoteVideoView != null) {
            remoteVideoView.setVisibility(showVideo ? View.VISIBLE : View.GONE);
        }
        if (voiceOnlyBg != null) {
            voiceOnlyBg.setVisibility(showVideo ? View.GONE : View.VISIBLE);
        }
        if (isVideo && callManager != null
                && callManager.getCurrentState() == CallManager.CallState.CONNECTED) {
            String statusText = remoteCameraOff ? "Camera off" : "";
            if (tvCallStatus != null) tvCallStatus.setText(statusText);
            updateStatusOverlay(statusText);
        }
        if (showVideo) {
            scheduleChromeAutoHide();
        } else {
            setChromeVisible(true, false);
        }
        updateAvatarPulse();
        updatePipParams();
    }

    @Override
    public void onLocalVideoTrack(VideoTrack track) {
        runOnUiThread(() -> {
            if (isInPictureInPictureMode()) {
                pipSavedLocalVis = isCameraOff ? View.GONE : View.VISIBLE;
            } else if (!isCameraOff && localVideoPip != null) {
                localVideoPip.setVisibility(View.VISIBLE);
            }
            if (feedsSwapped && remoteVideoView != null) {
                track.addSink(remoteVideoView);
            } else if (localVideoView != null) {
                track.addSink(localVideoView);
            }
            if (isInPictureInPictureMode()) syncPipSplitTile();
        });
    }

    @Override
    public void onLocalMirrorChanged(boolean mirror) {
        runOnUiThread(() -> {
            if (feedsSwapped) {
                if (remoteVideoView != null) remoteVideoView.setMirror(mirror);
            } else {
                if (localVideoView != null) localVideoView.setMirror(mirror);
            }
            if (callPipLocalView != null && pipSplitInitialised) {
                callPipLocalView.setMirror(mirror);
            }
        });
    }

    /**
     * Receives the shared call-start instant, already translated into this device's clock, and
     * starts the duration ticker. Because the anchor is absolute rather than "time since I saw
     * CONNECTED", both parties show the same value and a reconnect resumes at the correct
     * elapsed time instead of restarting from 00:00.
     */
    @Override
    public void onCallTimerAnchor(long callStartLocalMs) {
        runOnUiThread(() -> {
            callStartMs = callStartLocalMs;
            if (!durationTickScheduled) {
                durationTickScheduled = true;
                durationHandler.post(durationTick);
            }
        });
    }

    @Override
    public void onError(String message) {
        runOnUiThread(() -> {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
            Log.e(TAG, "Call error received (message withheld)");
        });
    }

    // ── Status UI ─────────────────────────────────────────────────────────────

    private void updateStatusUi(CallManager.CallState state) {
        String statusText;
        switch (state) {
            case OUTGOING_RINGING: statusText = isCaller ? "Ringing…" : "Connecting…"; break;
            case INCOMING_RINGING: statusText = "Incoming call…"; break;
            case CONNECTING:       statusText = "Connecting…"; break;
            case CONNECTED:
                // The timer is NOT started here: it waits for the shared server anchor in
                // onCallTimerAnchor() so both devices count from the same instant.
                statusText = (isVideo && remoteCameraOff) ? "Camera off" : "";
                break;
            case ENDED:
                // The history row is written by CallSession (once, with or without a screen).
                statusText = "Call ended";
                durationHandler.removeCallbacksAndMessages(null);
                durationTickScheduled = false;
                detachVideoSinks();
                finish();
                return;
            case FAILED:
                statusText = "Call failed — network unavailable";
                durationHandler.removeCallbacksAndMessages(null);
                durationTickScheduled = false;
                Toast.makeText(this, "Call failed — check your network", Toast.LENGTH_LONG).show();
                durationHandler.postDelayed(() -> {
                    if (!isFinishing() && !isDestroyed()) finish();
                }, 2000);
                break;
            default: statusText = ""; break;
        }
        if (tvCallStatus != null) tvCallStatus.setText(statusText);
        updateStatusOverlay(statusText);
        updateAvatarPulse();
        if (state == CallManager.CallState.CONNECTED) {
            scheduleChromeAutoHide();
        } else {
            chromeHideHandler.removeCallbacks(chromeAutoHideRunnable);
        }
    }

    /** Only show the floating status chip when the full-screen voice canvas isn't already showing it. */
    private void updateStatusOverlay(String statusText) {
        if (tvCallStatusOverlay == null) return;
        boolean voiceCanvasVisible = voiceOnlyBg != null && voiceOnlyBg.getVisibility() == View.VISIBLE;
        if (statusText == null || statusText.isEmpty() || voiceCanvasVisible) {
            tvCallStatusOverlay.setVisibility(View.GONE);
        } else {
            tvCallStatusOverlay.setText(statusText);
            tvCallStatusOverlay.setVisibility(View.VISIBLE);
        }
    }

    private void updateAvatarPulse() {
        boolean shouldPulse = voiceOnlyBg != null
                && voiceOnlyBg.getVisibility() == View.VISIBLE
                && !isInPictureInPictureMode()
                && (callManager == null || isCallActive());
        if (shouldPulse) {
            startAvatarPulse();
        } else {
            stopAvatarPulse();
        }
    }

    private void startAvatarPulse() {
        if (avatarPulseOuter == null || avatarPulseInner == null) return;
        if (avatarPulseAnimator != null && avatarPulseAnimator.isRunning()) return;

        ObjectAnimator innerScaleX = ObjectAnimator.ofFloat(avatarPulseInner, View.SCALE_X, 0.88f, 1.15f);
        ObjectAnimator innerScaleY = ObjectAnimator.ofFloat(avatarPulseInner, View.SCALE_Y, 0.88f, 1.15f);
        ObjectAnimator innerAlpha  = ObjectAnimator.ofFloat(avatarPulseInner, View.ALPHA, 0.45f, 0.0f);
        for (ObjectAnimator a : new ObjectAnimator[]{innerScaleX, innerScaleY, innerAlpha}) {
            a.setDuration(1600);
            a.setRepeatCount(ValueAnimator.INFINITE);
            a.setRepeatMode(ValueAnimator.RESTART);
        }

        ObjectAnimator outerScaleX = ObjectAnimator.ofFloat(avatarPulseOuter, View.SCALE_X, 0.92f, 1.24f);
        ObjectAnimator outerScaleY = ObjectAnimator.ofFloat(avatarPulseOuter, View.SCALE_Y, 0.92f, 1.24f);
        ObjectAnimator outerAlpha  = ObjectAnimator.ofFloat(avatarPulseOuter, View.ALPHA, 0.28f, 0.0f);
        for (ObjectAnimator a : new ObjectAnimator[]{outerScaleX, outerScaleY, outerAlpha}) {
            a.setDuration(1600);
            a.setStartDelay(360);
            a.setRepeatCount(ValueAnimator.INFINITE);
            a.setRepeatMode(ValueAnimator.RESTART);
        }

        avatarPulseAnimator = new AnimatorSet();
        avatarPulseAnimator.setInterpolator(new AccelerateDecelerateInterpolator());
        avatarPulseAnimator.playTogether(
                innerScaleX, innerScaleY, innerAlpha,
                outerScaleX, outerScaleY, outerAlpha);
        avatarPulseAnimator.start();
    }

    private void stopAvatarPulse() {
        if (avatarPulseAnimator != null) {
            avatarPulseAnimator.cancel();
            avatarPulseAnimator = null;
        }
        if (avatarPulseOuter != null) avatarPulseOuter.setAlpha(0f);
        if (avatarPulseInner != null) avatarPulseInner.setAlpha(0f);
    }

    // ── Foreground service lifecycle ──────────────────────────────────────────

    /**
     * Starts {@link CallForegroundService}, which shows the ongoing call notification and
     * keeps the process alive when the user presses Home during a call.
     */
    private void startForegroundCallService() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            boolean hasMic = ContextCompat.checkSelfPermission(
                    this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
            boolean hasCam = isVideo && ContextCompat.checkSelfPermission(
                    this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
            if (!hasMic && !hasCam) {
                Log.w(TAG, "Skipping foreground call service start — mic/camera permissions missing");
                return;
            }
        }
        Intent svcIntent = new Intent(this, CallForegroundService.class);
        svcIntent.setAction(CallForegroundService.ACTION_START);
        svcIntent.putExtra(CallForegroundService.EXTRA_PARTNER_NAME, partnerName);
        svcIntent.putExtra(CallForegroundService.EXTRA_CALL_ID, callId);
        svcIntent.putExtra(CallForegroundService.EXTRA_IS_VIDEO, isVideo);
        startForegroundService(svcIntent);
    }

    // ── Proximity wake lock (screen off when held to ear) ─────────────────────

    /**
     * Acquires {@code PROXIMITY_SCREEN_OFF_WAKE_LOCK} for voice calls, which makes the OS
     * automatically turn the screen off when the proximity sensor detects a nearby object
     * (e.g. the user's cheek).  This prevents accidental touches and saves battery —
     * the same mechanism used by WhatsApp, Signal, and the stock Phone app.
     *
     * <p>Not used for video calls — the user needs to see the screen.
     */
    private void acquireProximityWakeLock() {
        if (isVideo) return;
        AudioRouteController routes = audioRoutes();
        if (routes != null && routes.currentKind() != AudioRouteController.Kind.EARPIECE) return;
        if (proximityWakeLock != null && proximityWakeLock.isHeld()) return;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm == null) return;
        if (pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
            proximityWakeLock = pm.newWakeLock(
                    PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK,
                    "duoshield:proximity_call");
            proximityWakeLock.setReferenceCounted(false);
            proximityWakeLock.acquire(4L * 60L * 60L * 1000L);
            Log.d(TAG, "Proximity wake lock acquired");
        }
    }

    /**
     * Releases the proximity wake lock.
     *
     * <p>Passes {@code PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY} (flag value 1) so
     * the screen only turns back on once the sensor reports "far" — prevents a brief
     * screen flash if the phone is still against the user's ear when the call ends.
     */
    private void releaseProximityWakeLock() {
        if (proximityWakeLock != null && proximityWakeLock.isHeld()) {
            proximityWakeLock.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY);
            proximityWakeLock = null;
            Log.d(TAG, "Proximity wake lock released");
        }
    }

    // ── Renderer release ──────────────────────────────────────────────────────

    private void releaseVideoRenderers() {
        try {
            if (remoteVideoView != null) remoteVideoView.release();
            if (localVideoView  != null) localVideoView.release();
            if (pipSplitInitialised) {
                if (callPipLocalView  != null) callPipLocalView.release();
                if (callPipRemoteView != null) callPipRemoteView.release();
                pipSplitInitialised = false;
            }
        } catch (Exception ignored) { }
    }
}
