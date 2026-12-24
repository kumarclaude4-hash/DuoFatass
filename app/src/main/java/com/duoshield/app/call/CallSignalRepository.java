package com.duoshield.app.call;

import android.content.Context;
import android.util.Log;

import com.duoshield.app.util.FirebaseCostGuard;

import com.google.firebase.firestore.DocumentReference;
import com.google.firebase.firestore.EventListener;
import com.google.firebase.firestore.FieldValue;
import com.google.firebase.firestore.FirebaseFirestore;
import com.google.firebase.firestore.ListenerRegistration;

import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Thin Firestore wrapper for all {@code calls/{callId}} reads and writes.
 * Isolates signaling plumbing from call logic.
 */
public class CallSignalRepository {

    private static final String TAG = "CallSignalRepo";
    private static final String COLLECTION = "calls";

    private final FirebaseFirestore db;
    private final FirebaseCostGuard quota;

    public CallSignalRepository(Context context) {
        this.db = FirebaseFirestore.getInstance();
        this.quota = FirebaseCostGuard.getInstance(context.getApplicationContext());
    }

    private boolean reserveWrite() {
        if (quota.reserveWrite(1)) return true;
        Log.w(TAG, "Call signaling write deferred by this device's local Firebase budget");
        return false;
    }

    public DocumentReference callRef(String callId) {
        return db.collection(COLLECTION).document(callId);
    }

    public DocumentReference callerCandidatesRef(String callId) {
        return db.collection(COLLECTION).document(callId)
                .collection("callerCandidates").document();
    }

    public DocumentReference calleeCandidatesRef(String callId) {
        return db.collection(COLLECTION).document(callId)
                .collection("calleeCandidates").document();
    }

    public void createCallDoc(String callId, String callerId, String calleeId,
                              String type, String offerSdp, String chatId, OnCompleteCallback cb) {
        Map<String, Object> data = new HashMap<>();
        data.put("callerId", callerId);
        data.put("calleeId", calleeId);
        data.put("type", type);
        data.put("status", "ringing");
        data.put("chatId", chatId != null ? chatId : "");   // F6: bilateral contact gate
        data.put("createdAt", FieldValue.serverTimestamp());
        data.put("endedAt", null);
        data.put("endReason", null);

        Map<String, Object> offer = new HashMap<>();
        offer.put("sdp", offerSdp);
        offer.put("type", "offer");
        data.put("offer", offer);

        if (!reserveWrite()) {
            if (cb != null) cb.onFailure(new IllegalStateException("Local Firestore write budget exhausted"));
            return;
        }
        callRef(callId).set(data)
                .addOnSuccessListener(v -> { if (cb != null) cb.onSuccess(); })
                .addOnFailureListener(e -> {
                    Log.e(TAG, "createCallDoc failed" + " (" + com.duoshield.app.util.LogRedact.error(e) + ")");
                    if (cb != null) cb.onFailure(e);
                });
    }

    public void writeAnswer(String callId, String answerSdp, OnCompleteCallback cb) {
        Map<String, Object> update = new HashMap<>();
        Map<String, Object> answer = new HashMap<>();
        answer.put("sdp", answerSdp);
        answer.put("type", "answer");
        update.put("answer", answer);
        update.put("status", "accepted");

        if (!reserveWrite()) {
            if (cb != null) cb.onFailure(new IllegalStateException("Local Firestore write budget exhausted"));
            return;
        }
        callRef(callId).update(update)
                .addOnSuccessListener(v -> { if (cb != null) cb.onSuccess(); })
                .addOnFailureListener(e -> {
                    Log.e(TAG, "writeAnswer failed" + " (" + com.duoshield.app.util.LogRedact.error(e) + ")");
                    if (cb != null) cb.onFailure(e);
                });
    }

    public void writeStatus(String callId, String status, String endReason) {
        if (callId == null || callId.isEmpty()) return;
        Map<String, Object> update = new HashMap<>();
        update.put("status", status);
        if (endReason != null) {
            update.put("endReason", endReason);
            update.put("endedAt", FieldValue.serverTimestamp());
        }
        if (!reserveWrite()) return;
        callRef(callId).update(update)
                .addOnFailureListener(e -> Log.w(TAG, "writeStatus failed (non-fatal): " + com.duoshield.app.util.LogRedact.error(e)));
    }

    /**
     * Writes the terminal call status first, then deletes subcollections and finally the
     * parent call doc so the peer receives the exact reason and subcollection deletes
     * satisfy Firestore rules that resolve the parent doc.
     */
    public void writeStatusAndDelete(String callId, String status, String endReason) {
        if (callId == null || callId.isEmpty()) return;
        Map<String, Object> update = new HashMap<>();
        update.put("status", status);
        if (endReason != null) {
            update.put("endReason", endReason);
            update.put("endedAt", FieldValue.serverTimestamp());
        }
        if (!reserveWrite()) {
            deleteCallDoc(callId);
            return;
        }
        callRef(callId).update(update)
                .addOnFailureListener(e -> Log.w(TAG, "writeStatus failed (non-fatal): " + com.duoshield.app.util.LogRedact.error(e)))
                .addOnCompleteListener(t -> deleteCallDoc(callId));
    }

    /** Marks an incoming call as rejected because the callee is already in another call. */
    public void writeBusy(String callId) {
        if (callId == null || callId.isEmpty()) return;
        writeStatus(callId, "busy", "busy");
    }

    /**
     * Broadcasts whether this peer's camera is muted so the remote UI can swap cleanly
     * between the video surface and an avatar + "Camera off" state instead of freezing
     * on the last decoded frame.
     */
    public void writeVideoMuted(String callId, boolean isCaller, boolean muted) {
        if (callId == null || callId.isEmpty()) return;
        if (!reserveWrite()) return;
        String field = CallSessionPolicy.localVideoMutedField(isCaller);
        callRef(callId).update(field, muted)
                .addOnFailureListener(e -> Log.w(TAG, "writeVideoMuted failed (non-fatal): " + com.duoshield.app.util.LogRedact.error(e)));
    }

    public void addCallerCandidate(String callId, String candidateJson,
                                   String sdpMid, int sdpMLineIndex) {
        Map<String, Object> data = new HashMap<>();
        data.put("candidate", candidateJson);
        data.put("sdpMid", sdpMid);
        data.put("sdpMLineIndex", sdpMLineIndex);
        if (!reserveWrite()) return;
        callerCandidatesRef(callId).set(data)
                .addOnFailureListener(e -> Log.w(TAG, "addCallerCandidate failed: " + com.duoshield.app.util.LogRedact.error(e)));
    }

    public void addCalleeCandidate(String callId, String candidateJson,
                                   String sdpMid, int sdpMLineIndex) {
        Map<String, Object> data = new HashMap<>();
        data.put("candidate", candidateJson);
        data.put("sdpMid", sdpMid);
        data.put("sdpMLineIndex", sdpMLineIndex);
        if (!reserveWrite()) return;
        calleeCandidatesRef(callId).set(data)
                .addOnFailureListener(e -> Log.w(TAG, "addCalleeCandidate failed: " + com.duoshield.app.util.LogRedact.error(e)));
    }

    public ListenerRegistration listenToCall(String callId, EventListener<com.google.firebase.firestore.DocumentSnapshot> listener) {
        return callRef(callId).addSnapshotListener(listener);
    }

    public ListenerRegistration listenToCallerCandidates(String callId,
            EventListener<com.google.firebase.firestore.QuerySnapshot> listener) {
        return db.collection(COLLECTION).document(callId)
                .collection("callerCandidates").addSnapshotListener(listener);
    }

    public ListenerRegistration listenToCalleeCandidates(String callId,
            EventListener<com.google.firebase.firestore.QuerySnapshot> listener) {
        return db.collection(COLLECTION).document(callId)
                .collection("calleeCandidates").addSnapshotListener(listener);
    }

    // ── Shared call-start anchor (synced duration timer) ──────────────────────

    /**
     * Stamps {@code connectedAt} with the Firestore <em>server</em> time the first time either
     * peer reaches ICE-connected, so both devices can anchor their duration timer to one
     * agreed instant instead of each counting from its own local connect moment.
     *
     * <p>The write runs in a transaction and is a no-op when {@code connectedAt} already
     * exists. That matters for two reasons: whichever peer connects first wins the race, and
     * an ICE restart (which re-enters the CONNECTED state) cannot rewind an established
     * timer back to zero.
     */
    public void markConnected(String callId) {
        if (!quota.reserveRead(1) || !reserveWrite()) return;
        final DocumentReference ref = callRef(callId);
        db.runTransaction(tx -> {
            com.google.firebase.firestore.DocumentSnapshot snap = tx.get(ref);
            if (!snap.exists() || snap.get("connectedAt") != null) return null;  // already anchored
            tx.update(ref, "connectedAt", FieldValue.serverTimestamp());
            return null;
        }).addOnFailureListener(e -> Log.w(TAG, "markConnected failed (non-fatal): " + com.duoshield.app.util.LogRedact.error(e)));
    }

    /**
     * Writes {@code clock.<uid>} as a server timestamp so this device can measure its offset
     * from the Firestore server clock.
     *
     * <p>Without this, translating the shared {@code connectedAt} into local time would
     * silently inherit any skew between the two devices' wall clocks — the exact drift the
     * shared anchor exists to eliminate. {@code cb} fires once the write is acknowledged, and
     * the caller brackets that ack to estimate when the server evaluated the stamp.
     */
    public void writeClockProbe(String callId, String uid, OnCompleteCallback cb) {
        if (!reserveWrite()) {
            if (cb != null) cb.onFailure(new IllegalStateException("Local Firestore write budget exhausted"));
            return;
        }
        callRef(callId).update("clock." + uid, FieldValue.serverTimestamp())
                .addOnSuccessListener(v -> { if (cb != null) cb.onSuccess(); })
                .addOnFailureListener(e -> {
                    Log.w(TAG, "writeClockProbe failed (non-fatal): " + com.duoshield.app.util.LogRedact.error(e));
                    if (cb != null) cb.onFailure(e);
                });
    }

    // ── ICE restart signaling ────────���────────────────────────────────────────

    /**
     * Writes a new offer SDP into the call doc for an ICE restart.
     * The callee's snapshot listener picks this up and calls {@code setRemoteDescription}
     * followed by {@code createAnswer}.
     */
    public void writeRestartOffer(String callId, String offerSdp) {
        Map<String, Object> restartOffer = new HashMap<>();
        restartOffer.put("sdp",  offerSdp);
        restartOffer.put("type", "offer");
        restartOffer.put("ts",   System.currentTimeMillis());

        Map<String, Object> update = new HashMap<>();
        update.put("restartOffer", restartOffer);
        update.put("iceRestartRequested", false);

        if (!reserveWrite()) return;
        callRef(callId).update(update)
                .addOnFailureListener(e -> Log.w(TAG, "writeRestartOffer failed: " + com.duoshield.app.util.LogRedact.error(e)));
    }

    /**
     * Sets the {@code iceRestartRequested} flag so the caller knows the callee
     * is waiting for a new offer.
     */
    public void requestIceRestart(String callId) {
        if (!reserveWrite()) return;
        callRef(callId).update("iceRestartRequested", true)
                .addOnFailureListener(e -> Log.w(TAG, "requestIceRestart failed: " + com.duoshield.app.util.LogRedact.error(e)));
    }

    /** Clears the ICE restart flag after the callee has acted on it. */
    public void clearIceRestartFlag(String callId) {
        if (!reserveWrite()) return;
        callRef(callId).update("iceRestartRequested", false)
                .addOnFailureListener(e -> Log.w(TAG, "clearIceRestartFlag failed: " + com.duoshield.app.util.LogRedact.error(e)));
    }

    /**
     * Deletes the call doc AND all three known subcollections:
     * callerCandidates, calleeCandidates, chat.
     */
    public void deleteCallDoc(String callId) {
        if (callId == null || callId.isEmpty()) return;
        String[] subcollections = {"callerCandidates", "calleeCandidates", "chat"};
        List<Task<Boolean>> subTasks = new ArrayList<>();
        java.util.concurrent.atomic.AtomicBoolean allSubsCleaned =
                new java.util.concurrent.atomic.AtomicBoolean(true);
        for (String sub : subcollections) {
            if (!quota.reserveRead(1)) {
                Log.w(TAG, "Call cleanup deferred: local Firestore read budget exhausted");
                allSubsCleaned.set(false);
                continue;
            }
            Task<Boolean> t = db.collection(COLLECTION).document(callId).collection(sub).get()
                    .continueWithTask(getTask -> {
                        if (!getTask.isSuccessful() || getTask.getResult() == null) {
                            allSubsCleaned.set(false);
                            return Tasks.forResult(Boolean.FALSE);
                        }
                        com.google.firebase.firestore.QuerySnapshot snap = getTask.getResult();
                        if (snap.size() > 1) quota.recordReads(snap.size() - 1);
                        int deleteCount = snap.size();
                        if (deleteCount == 0) {
                            return Tasks.forResult(Boolean.TRUE);
                        }
                        if (!quota.reserveDelete(deleteCount)) {
                            Log.w(TAG, "Call subcollection cleanup deferred by local delete budget");
                            allSubsCleaned.set(false);
                            return Tasks.forResult(Boolean.FALSE);
                        }
                        List<Task<Void>> deletes = new ArrayList<>(deleteCount);
                        for (com.google.firebase.firestore.DocumentSnapshot doc : snap.getDocuments()) {
                            deletes.add(doc.getReference().delete());
                        }
                        return Tasks.whenAllComplete(deletes).continueWith(delAll -> {
                            boolean ok = delAll.isSuccessful() && delAll.getResult() != null;
                            if (ok) {
                                for (Task<?> dt : delAll.getResult()) {
                                    if (!dt.isSuccessful()) {
                                        ok = false;
                                        break;
                                    }
                                }
                            }
                            if (!ok) allSubsCleaned.set(false);
                            return ok;
                        });
                    });
            subTasks.add(t);
        }
        // Delete the parent call document only after ALL subcollection deletes succeed so
        // Firestore security rules can still resolve calls/{callId} on retry without orphaning.
        Tasks.whenAllComplete(subTasks).addOnCompleteListener(all -> {
            if (!allSubsCleaned.get()) {
                Log.w(TAG, "Call parent document retained because subcollection cleanup was incomplete");
                return;
            }
            if (quota.reserveDelete(1)) {
                callRef(callId).delete()
                        .addOnFailureListener(e -> Log.w(TAG, "deleteCallDoc failed (non-fatal): " + com.duoshield.app.util.LogRedact.error(e)));
            } else {
                Log.w(TAG, "Call document cleanup deferred by local delete budget");
            }
        });
    }

    public interface OnCompleteCallback {
        void onSuccess();
        void onFailure(Exception e);
    }
}
