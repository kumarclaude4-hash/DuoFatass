package com.duoshield.app.call;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.duoshield.app.crypto.signal.DuoShieldSignalStore;
import com.duoshield.app.util.LogRedact;
import com.google.firebase.firestore.FirebaseFirestore;

import org.signal.libsignal.protocol.IdentityKey;
import org.signal.libsignal.protocol.IdentityKeyPair;
import org.signal.libsignal.protocol.SignalProtocolAddress;
import org.signal.libsignal.protocol.ecc.Curve;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * End-to-end encryption for WebRTC SDP signaling ({@code offer}, {@code answer}, and
 * {@code restartOffer} in {@code calls/{callId}}).
 *
 * <p>WebRTC encrypts media using DTLS-SRTP, whose security hinges on the authenticity of the
 * {@code a=fingerprint} DTLS certificate hashes exchanged in the SDP. Encrypting and
 * authenticating every SDP with a bilateral per-call AES-256-GCM key derived from both
 * participants' Signal Identity Keys (X25519 ECDH + HKDF-SHA256, domain-separated from
 * {@link InCallChatCrypto}) prevents Firestore or any signaling intermediary from reading or
 * substituting DTLS fingerprints to MITM the call.
 *
 * <p>Each SDP is encrypted with a fresh 12-byte random IV and authenticated with AAD
 * {@code callId|callerId|calleeId|role} so offers cannot be reflected as answers, replayed
 * across calls, or transplanted between participants.
 */
public final class CallSignalingCrypto {

    private static final String TAG = "CallSignalingCrypto";

    public static final String PREFIX = "__DS_SDP_V1__:";
    public static final String ROLE_OFFER = "offer";
    public static final String ROLE_ANSWER = "answer";
    public static final String ROLE_RESTART_OFFER = "restart_offer";
    public static final String ROLE_CALLER_ICE = "caller_ice";
    public static final String ROLE_CALLEE_ICE = "callee_ice";

    public static final int MAX_WIRE_LENGTH = 64 * 1024;
    private static final int IV_LEN_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final int GCM_TAG_BYTES = GCM_TAG_BITS / 8;
    private static final byte[] HKDF_INFO =
            "DuoShield-CallSdp-v1".getBytes(StandardCharsets.UTF_8);
    private static final SecureRandom RNG = new SecureRandom();

    private CallSignalingCrypto() { }

    public interface KeyCallback {
        void onKeyReady(byte[] key);
        void onKeyUnavailable();
    }

    public static boolean isEncrypted(String sdp) {
        return sdp != null && sdp.startsWith(PREFIX);
    }

    public static byte[] deriveSignalingKey(
            IdentityKeyPair myIdentity,
            IdentityKey partnerIdentity,
            String callId) throws Exception {
        byte[] sharedSecret = Curve.calculateAgreement(
                partnerIdentity.getPublicKey(), myIdentity.getPrivateKey());
        try {
            return deriveSignalingKeyFromSharedSecret(sharedSecret, callId);
        } finally {
            java.util.Arrays.fill(sharedSecret, (byte) 0);
        }
    }

    /** Deterministic HKDF-SHA256 derivation (exposed for plain-JVM unit tests). */
    public static byte[] deriveSignalingKeyFromSharedSecret(
            byte[] sharedSecret, String callId) throws Exception {
        byte[] salt = (callId != null ? callId : "").getBytes(StandardCharsets.UTF_8);
        Mac extract = Mac.getInstance("HmacSHA256");
        extract.init(new SecretKeySpec(salt.length > 0 ? salt : new byte[32], "HmacSHA256"));
        byte[] prk = extract.doFinal(sharedSecret);
        try {
            Mac expand = Mac.getInstance("HmacSHA256");
            expand.init(new SecretKeySpec(prk, "HmacSHA256"));
            expand.update(HKDF_INFO);
            expand.update((byte) 0x01);
            return expand.doFinal();
        } finally {
            java.util.Arrays.fill(prk, (byte) 0);
        }
    }

    public static String encrypt(
            byte[] key,
            String callId,
            String callerId,
            String calleeId,
            String role,
            String sdpPlaintext) throws Exception {
        if (key == null || key.length != 32) {
            throw new IllegalArgumentException("Call signaling key must be 32 bytes");
        }
        if (sdpPlaintext == null || sdpPlaintext.isEmpty()) {
            throw new IllegalArgumentException("SDP plaintext must not be empty");
        }
        byte[] plainBytes = sdpPlaintext.getBytes(StandardCharsets.UTF_8);
        byte[] iv = new byte[IV_LEN_BYTES];
        RNG.nextBytes(iv);

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE,
                new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(GCM_TAG_BITS, iv));
        cipher.updateAAD(buildAad(callId, callerId, calleeId, role));
        byte[] ct = cipher.doFinal(plainBytes);

        byte[] combined = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, combined, 0, iv.length);
        System.arraycopy(ct, 0, combined, iv.length, ct.length);
        return PREFIX + Base64.getEncoder().encodeToString(combined);
    }

    public static String decrypt(
            byte[] key,
            String callId,
            String callerId,
            String calleeId,
            String role,
            String wireSdp) throws Exception {
        if (key == null || key.length != 32) {
            throw new IllegalArgumentException("Call signaling key must be 32 bytes");
        }
        if (!isEncrypted(wireSdp)) {
            throw new IllegalArgumentException("Refusing unencrypted SDP payload");
        }
        if (wireSdp.length() > MAX_WIRE_LENGTH) {
            throw new IllegalArgumentException("Encrypted SDP payload is too large");
        }
        byte[] combined = Base64.getDecoder().decode(wireSdp.substring(PREFIX.length()));
        if (combined.length < IV_LEN_BYTES + GCM_TAG_BYTES) {
            throw new IllegalArgumentException("Truncated encrypted SDP payload");
        }
        byte[] iv = new byte[IV_LEN_BYTES];
        byte[] ct = new byte[combined.length - IV_LEN_BYTES];
        System.arraycopy(combined, 0, iv, 0, IV_LEN_BYTES);
        System.arraycopy(combined, IV_LEN_BYTES, ct, 0, ct.length);

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE,
                new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(GCM_TAG_BITS, iv));
        cipher.updateAAD(buildAad(callId, callerId, calleeId, role));
        byte[] plainBytes = cipher.doFinal(ct);
        return new String(plainBytes, StandardCharsets.UTF_8);
    }

    /**
     * Resolves the per-call SDP signaling key using local Signal identity keys first, falling
     * back to fetching the partner's public identity key bundle from Firestore if no prior
     * chat session exists yet. Callback is always invoked on the main thread.
     */
    public static void resolveKeyAsync(
            Context ctx,
            String partnerId,
            String callId,
            KeyCallback callback) {
        Handler main = new Handler(Looper.getMainLooper());
        if (ctx == null || partnerId == null || partnerId.isEmpty()
                || callId == null || callId.isEmpty()) {
            main.post(callback::onKeyUnavailable);
            return;
        }
        Context appCtx = ctx.getApplicationContext();
        new Thread(() -> {
            try {
                DuoShieldSignalStore store = DuoShieldSignalStore.getInstance(appCtx);
                IdentityKeyPair myId = store.getIdentityKeyPair();
                if (myId == null) {
                    main.post(callback::onKeyUnavailable);
                    return;
                }
                IdentityKey partnerIdKey = store.getIdentity(
                        new SignalProtocolAddress(partnerId, 1));
                if (partnerIdKey != null) {
                    byte[] key = deriveSignalingKey(myId, partnerIdKey, callId);
                    main.post(() -> callback.onKeyReady(key));
                    return;
                }
                FirebaseFirestore.getInstance()
                        .collection("users").document(partnerId)
                        .collection("public_keys").document("bundle")
                        .get()
                        .addOnSuccessListener(snap -> new Thread(() -> {
                            try {
                                String b64 = snap != null ? snap.getString("identityKey") : null;
                                if (b64 == null || b64.isEmpty()) {
                                    main.post(callback::onKeyUnavailable);
                                    return;
                                }
                                byte[] raw = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
                                IdentityKey fetched = new IdentityKey(raw, 0);
                                SignalProtocolAddress address = new SignalProtocolAddress(partnerId, 1);
                                IdentityKey pinned;
                                synchronized (store) {
                                    pinned = store.getIdentity(address);
                                    if (pinned == null) {
                                        // Match Signal's existing trust-on-first-use policy, but
                                        // persist the key so later Firestore substitution is rejected.
                                        store.saveIdentity(address, fetched);
                                        pinned = store.getIdentity(address);
                                    }
                                }
                                if (pinned == null || !pinned.equals(fetched)) {
                                    main.post(callback::onKeyUnavailable);
                                    return;
                                }
                                byte[] key = deriveSignalingKey(myId, pinned, callId);
                                main.post(() -> callback.onKeyReady(key));
                            } catch (Exception e) {
                                Log.w(TAG, "Failed deriving call signaling key from bundle ("
                                        + LogRedact.error(e) + ")");
                                main.post(callback::onKeyUnavailable);
                            }
                        }, "call-sdp-key-derive").start())
                        .addOnFailureListener(e -> {
                            Log.w(TAG, "Failed fetching partner bundle for call signaling ("
                                    + LogRedact.error(e) + ")");
                            main.post(callback::onKeyUnavailable);
                        });
            } catch (Exception e) {
                Log.w(TAG, "resolveKeyAsync failed (" + LogRedact.error(e) + ")");
                main.post(callback::onKeyUnavailable);
            }
        }, "call-sdp-key-resolve").start();
    }

    /**
     * Encrypts a WebRTC ICE candidate string so local LAN IPs, reflexive public IPs, and TURN
     * relay endpoints are never stored in plaintext in Firestore. Binds direction
     * ({@code caller_ice} vs {@code callee_ice}), {@code sdpMid}, and {@code sdpMLineIndex}
     * into the GCM AAD so candidates cannot be reflected or spliced across media lines.
     */
    public static String encryptIceCandidate(
            byte[] key,
            String callId,
            String callerId,
            String calleeId,
            boolean fromCaller,
            String candidateSdp,
            String sdpMid,
            int sdpMLineIndex) throws Exception {
        String role = (fromCaller ? ROLE_CALLER_ICE : ROLE_CALLEE_ICE)
                + "|" + (sdpMid != null ? sdpMid : "")
                + "|" + sdpMLineIndex;
        return encrypt(key, callId, callerId, calleeId, role, candidateSdp);
    }

    /**
     * Decrypts and authenticates an E2EE WebRTC ICE candidate (fail-closed on plaintext or
     * mismatched direction, callId, participants, sdpMid, or sdpMLineIndex).
     */
    public static String decryptIceCandidate(
            byte[] key,
            String callId,
            String callerId,
            String calleeId,
            boolean fromCaller,
            String wireCandidate,
            String sdpMid,
            int sdpMLineIndex) throws Exception {
        String role = (fromCaller ? ROLE_CALLER_ICE : ROLE_CALLEE_ICE)
                + "|" + (sdpMid != null ? sdpMid : "")
                + "|" + sdpMLineIndex;
        return decrypt(key, callId, callerId, calleeId, role, wireCandidate);
    }

    private static byte[] buildAad(String callId, String callerId, String calleeId, String role) {
        return ((callId != null ? callId : "")
                + "|" + (callerId != null ? callerId : "")
                + "|" + (calleeId != null ? calleeId : "")
                + "|" + (role != null ? role : "")).getBytes(StandardCharsets.UTF_8);
    }
}
