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
 * End-to-end encryption for ephemeral in-call chat messages ({@code calls/{callId}/chat}).
 *
 * <p>Derives a unique 32-byte AES-256-GCM key per call via bilateral X25519 ECDH over the two
 * participants' Signal Identity Keys followed by HKDF-SHA256 salted with {@code callId}.
 * Each message is encrypted with a fresh 12-byte random IV and authenticated with AAD
 * {@code callId|senderId|ts} so ciphertext cannot be replayed across calls, spoofed to another
 * sender, or have its timestamp altered.
 */
public final class InCallChatCrypto {

    private static final String TAG = "InCallChatCrypto";
    public static final String PREFIX = "__DS_CALL_CHAT_V1__:";
    public static final int MAX_WIRE_LENGTH = 4000;

    private static final int IV_LEN_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final int GCM_TAG_BYTES = GCM_TAG_BITS / 8;
    private static final int MAX_PLAINTEXT_BYTES = 2800;
    private static final byte[] HKDF_INFO =
            "DuoShield-InCallChat-v1".getBytes(StandardCharsets.UTF_8);
    private static final SecureRandom RNG = new SecureRandom();

    private InCallChatCrypto() {}

    public interface KeyCallback {
        void onKeyReady(byte[] key);
        void onKeyUnavailable();
    }

    public static boolean isEncrypted(String text) {
        return text != null && text.startsWith(PREFIX);
    }

    public static byte[] deriveCallChatKey(
            IdentityKeyPair myIdentity,
            IdentityKey partnerIdentity,
            String callId) throws Exception {
        byte[] sharedSecret = Curve.calculateAgreement(
                partnerIdentity.getPublicKey(), myIdentity.getPrivateKey());
        try {
            return deriveCallChatKeyFromSharedSecret(sharedSecret, callId);
        } finally {
            java.util.Arrays.fill(sharedSecret, (byte) 0);
        }
    }

    /** Deterministic HKDF-SHA256 derivation (exposed for plain-JVM unit tests). */
    public static byte[] deriveCallChatKeyFromSharedSecret(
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
            String senderId,
            long ts,
            String plaintext) throws Exception {
        if (key == null || key.length != 32) {
            throw new IllegalArgumentException("Call chat key must be 32 bytes");
        }
        byte[] plainBytes = plaintext.getBytes(StandardCharsets.UTF_8);
        if (plainBytes.length > MAX_PLAINTEXT_BYTES) {
            throw new IllegalArgumentException("In-call chat message is too long");
        }
        byte[] iv = new byte[IV_LEN_BYTES];
        RNG.nextBytes(iv);

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE,
                new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(GCM_TAG_BITS, iv));
        cipher.updateAAD(buildAad(callId, senderId, ts));
        byte[] ct = cipher.doFinal(plainBytes);

        byte[] combined = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, combined, 0, iv.length);
        System.arraycopy(ct, 0, combined, iv.length, ct.length);
        return PREFIX + Base64.getEncoder().encodeToString(combined);
    }

    public static String decrypt(
            byte[] key,
            String callId,
            String senderId,
            long ts,
            String wireText) throws Exception {
        if (key == null || key.length != 32) {
            throw new IllegalArgumentException("Call chat key must be 32 bytes");
        }
        if (!isEncrypted(wireText)) {
            throw new IllegalArgumentException("Not an encrypted in-call chat payload");
        }
        if (wireText.length() > MAX_WIRE_LENGTH) {
            throw new IllegalArgumentException("In-call chat payload is too large");
        }
        byte[] combined = Base64.getDecoder().decode(wireText.substring(PREFIX.length()));
        if (combined.length < IV_LEN_BYTES + GCM_TAG_BYTES) {
            throw new IllegalArgumentException("Truncated in-call chat payload");
        }
        byte[] iv = new byte[IV_LEN_BYTES];
        byte[] ct = new byte[combined.length - IV_LEN_BYTES];
        System.arraycopy(combined, 0, iv, 0, IV_LEN_BYTES);
        System.arraycopy(combined, IV_LEN_BYTES, ct, 0, ct.length);

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE,
                new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(GCM_TAG_BITS, iv));
        cipher.updateAAD(buildAad(callId, senderId, ts));
        byte[] plainBytes = cipher.doFinal(ct);
        return new String(plainBytes, StandardCharsets.UTF_8);
    }

    /**
     * Resolves the per-call E2EE key using local Signal identity keys first, falling back to
     * fetching the partner's public identity key bundle from Firestore if no chat session exists yet.
     * Callback is always invoked on the main thread.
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
                    byte[] key = deriveCallChatKey(myId, partnerIdKey, callId);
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
                                byte[] key = deriveCallChatKey(myId, pinned, callId);
                                main.post(() -> callback.onKeyReady(key));
                            } catch (Exception e) {
                                Log.w(TAG, "Failed deriving call chat key from bundle ("
                                        + LogRedact.error(e) + ")");
                                main.post(callback::onKeyUnavailable);
                            }
                        }, "incall-chat-key-derive").start())
                        .addOnFailureListener(e -> {
                            Log.w(TAG, "Failed fetching partner bundle for call chat ("
                                    + LogRedact.error(e) + ")");
                            main.post(callback::onKeyUnavailable);
                        });
            } catch (Exception e) {
                Log.w(TAG, "resolveKeyAsync failed (" + LogRedact.error(e) + ")");
                main.post(callback::onKeyUnavailable);
            }
        }, "incall-chat-key-resolve").start();
    }

    private static byte[] buildAad(String callId, String senderId, long ts) {
        return ((callId != null ? callId : "")
                + "|" + (senderId != null ? senderId : "")
                + "|" + ts).getBytes(StandardCharsets.UTF_8);
    }
}
