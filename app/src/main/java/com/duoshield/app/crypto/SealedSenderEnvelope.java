package com.duoshield.app.crypto;

import org.json.JSONObject;
import org.signal.libsignal.protocol.IdentityKey;
import org.signal.libsignal.protocol.IdentityKeyPair;
import org.signal.libsignal.protocol.ecc.Curve;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Signal-inspired Sealed Sender envelope ({@code __DS_SEALED_V1__:...}).
 *
 * <p>Wraps an already-Signal-encrypted payload together with the sender's UID
 * inside an outer AES-256-GCM envelope keyed via HKDF-SHA256 over the bilateral
 * X25519 ECDH agreement between the two participants' Signal Identity Keys.
 * The blind-relay server and Firestore see only {@code sender: "sealed"} and
 * {@code sealedSender: true}, never which participant originated the message.
 */
public final class SealedSenderEnvelope {

    public static final String PREFIX = "__DS_SEALED_V1__:";
    public static final String SEALED_SENDER_SENTINEL = "sealed";

    public static final int MAX_WIRE_LENGTH = 256 * 1024;
    private static final int IV_LEN_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final int GCM_TAG_BYTES = GCM_TAG_BITS / 8;
    private static final byte[] HKDF_INFO =
            "DuoShield-SealedSender-v1".getBytes(StandardCharsets.UTF_8);
    private static final SecureRandom RNG = new SecureRandom();

    private SealedSenderEnvelope() {}

    public static final class UnsealedPayload {
        public final String senderUid;
        public final String innerCiphertextB64;
        public final int sigType;

        public UnsealedPayload(String senderUid, String innerCiphertextB64, int sigType) {
            this.senderUid = senderUid;
            this.innerCiphertextB64 = innerCiphertextB64;
            this.sigType = sigType;
        }
    }

    public static boolean isSealedEnvelope(String text) {
        return text != null && text.startsWith(PREFIX);
    }

    /**
     * Derives the 32-byte bilateral sealed-sender envelope key from the two
     * participants' Signal Identity Keys via X25519 ECDH + HKDF-SHA256.
     */
    public static byte[] deriveEnvelopeKey(
            IdentityKeyPair myIdentity,
            IdentityKey partnerIdentity,
            String conversationId) throws Exception {
        byte[] sharedSecret = Curve.calculateAgreement(
                partnerIdentity.getPublicKey(), myIdentity.getPrivateKey());
        try {
            return deriveEnvelopeKeyFromSharedSecret(sharedSecret, conversationId);
        } finally {
            java.util.Arrays.fill(sharedSecret, (byte) 0);
        }
    }

    /** Deterministic HKDF-SHA256 derivation (exposed for plain-JVM unit tests). */
    public static byte[] deriveEnvelopeKeyFromSharedSecret(
            byte[] sharedSecret, String conversationId) throws Exception {
        byte[] salt = (conversationId != null ? conversationId : "")
                .getBytes(StandardCharsets.UTF_8);
        // HKDF-Extract
        Mac extract = Mac.getInstance("HmacSHA256");
        extract.init(new SecretKeySpec(salt.length > 0 ? salt : new byte[32], "HmacSHA256"));
        byte[] prk = extract.doFinal(sharedSecret);
        try {
            // HKDF-Expand (single 32-byte block: T(1) = HMAC(PRK, info || 0x01))
            Mac expand = Mac.getInstance("HmacSHA256");
            expand.init(new SecretKeySpec(prk, "HmacSHA256"));
            expand.update(HKDF_INFO);
            expand.update((byte) 0x01);
            return expand.doFinal();
        } finally {
            java.util.Arrays.fill(prk, (byte) 0);
        }
    }

    /**
     * Seals {@code (senderUid, innerCiphertextB64, sigType)} with AES-256-GCM
     * bound to AAD {@code conversationId|msgId}.
     */
    public static String seal(
            byte[] envelopeKey,
            String conversationId,
            String msgId,
            String senderUid,
            String innerCiphertextB64,
            int sigType) throws Exception {
        if (envelopeKey == null || envelopeKey.length != 32) {
            throw new IllegalArgumentException("Envelope key must be 32 bytes");
        }
        JSONObject inner = new JSONObject();
        inner.put("s", senderUid);
        inner.put("c", innerCiphertextB64);
        inner.put("t", sigType);
        byte[] plainBytes = inner.toString().getBytes(StandardCharsets.UTF_8);
        try {
            byte[] iv = new byte[IV_LEN_BYTES];
            RNG.nextBytes(iv);

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,
                    new SecretKeySpec(envelopeKey, "AES"),
                    new GCMParameterSpec(GCM_TAG_BITS, iv));
            cipher.updateAAD(buildAad(conversationId, msgId));
            byte[] ct = cipher.doFinal(plainBytes);

            byte[] combined = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(ct, 0, combined, iv.length, ct.length);
            return PREFIX + Base64.getEncoder().encodeToString(combined);
        } finally {
            java.util.Arrays.fill(plainBytes, (byte) 0);
        }
    }

    /**
     * Unseals a {@code __DS_SEALED_V1__} envelope and verifies its GCM tag
     * against {@code conversationId|msgId}.
     */
    public static UnsealedPayload unseal(
            byte[] envelopeKey,
            String conversationId,
            String msgId,
            String sealedText) throws Exception {
        if (envelopeKey == null || envelopeKey.length != 32) {
            throw new IllegalArgumentException("Envelope key must be 32 bytes");
        }
        if (!isSealedEnvelope(sealedText)) {
            throw new IllegalArgumentException("Not a sealed sender envelope");
        }
        if (sealedText.length() > MAX_WIRE_LENGTH) {
            throw new IllegalArgumentException("Sealed sender envelope is too large");
        }
        byte[] combined = Base64.getDecoder().decode(sealedText.substring(PREFIX.length()));
        if (combined.length < IV_LEN_BYTES + GCM_TAG_BYTES) {
            throw new IllegalArgumentException("Truncated sealed sender envelope");
        }
        byte[] iv = new byte[IV_LEN_BYTES];
        byte[] ct = new byte[combined.length - IV_LEN_BYTES];
        System.arraycopy(combined, 0, iv, 0, IV_LEN_BYTES);
        System.arraycopy(combined, IV_LEN_BYTES, ct, 0, ct.length);

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE,
                new SecretKeySpec(envelopeKey, "AES"),
                new GCMParameterSpec(GCM_TAG_BITS, iv));
        cipher.updateAAD(buildAad(conversationId, msgId));
        byte[] plainBytes = cipher.doFinal(ct);
        JSONObject inner;
        try {
            inner = new JSONObject(new String(plainBytes, StandardCharsets.UTF_8));
        } finally {
            java.util.Arrays.fill(plainBytes, (byte) 0);
        }
        String senderUid = inner.getString("s");
        String innerCt = inner.getString("c");
        int sigType = inner.getInt("t");
        if (senderUid.isEmpty() || innerCt.isEmpty()) {
            throw new IllegalArgumentException("Incomplete sealed sender payload");
        }
        return new UnsealedPayload(senderUid, innerCt, sigType);
    }

    private static byte[] buildAad(String conversationId, String msgId) {
        return ((conversationId != null ? conversationId : "")
                + "|" + (msgId != null ? msgId : ""))
                .getBytes(StandardCharsets.UTF_8);
    }
}
