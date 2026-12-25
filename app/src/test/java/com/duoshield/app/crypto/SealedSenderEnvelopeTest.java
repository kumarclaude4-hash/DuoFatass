package com.duoshield.app.crypto;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Unit tests for {@link SealedSenderEnvelope}. */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 33)
public class SealedSenderEnvelopeTest {

    private static final byte[] SHARED_SECRET =
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);

    @Test
    public void sealAndUnsealRoundTripsSenderAndCiphertext() throws Exception {
        byte[] key = SealedSenderEnvelope.deriveEnvelopeKeyFromSharedSecret(
                SHARED_SECRET, "chat-123");
        String sealed = SealedSenderEnvelope.seal(
                key, "chat-123", "msg-456", "alice-uid", "c2lnbmFsLWNpcGhlcnRleHQ=", 3);

        assertTrue(SealedSenderEnvelope.isSealedEnvelope(sealed));
        assertFalse(sealed.contains("alice-uid"));

        SealedSenderEnvelope.UnsealedPayload out =
                SealedSenderEnvelope.unseal(key, "chat-123", "msg-456", sealed);
        assertEquals("alice-uid", out.senderUid);
        assertEquals("c2lnbmFsLWNpcGhlcnRleHQ=", out.innerCiphertextB64);
        assertEquals(3, out.sigType);
    }

    @Test
    public void rejectsTamperedConversationOrMessageAad() throws Exception {
        byte[] key = SealedSenderEnvelope.deriveEnvelopeKeyFromSharedSecret(
                SHARED_SECRET, "chat-123");
        String sealed = SealedSenderEnvelope.seal(
                key, "chat-123", "msg-456", "alice-uid", "Y2lwaGVy", 2);

        try {
            SealedSenderEnvelope.unseal(key, "chat-123", "msg-OTHER", sealed);
            fail("Expected GCM tag failure on mismatched msgId AAD");
        } catch (Exception expected) {
            // Expected AEADBadTagException
        }
    }

    @Test
    public void rejectsWrongEnvelopeKey() throws Exception {
        byte[] keyA = SealedSenderEnvelope.deriveEnvelopeKeyFromSharedSecret(
                SHARED_SECRET, "chat-123");
        byte[] keyB = SealedSenderEnvelope.deriveEnvelopeKeyFromSharedSecret(
                "fedcba9876543210fedcba9876543210".getBytes(StandardCharsets.UTF_8), "chat-123");
        String sealed = SealedSenderEnvelope.seal(
                keyA, "chat-123", "msg-1", "alice-uid", "Y2lwaGVy", 2);

        try {
            SealedSenderEnvelope.unseal(keyB, "chat-123", "msg-1", sealed);
            fail("Expected GCM tag failure with wrong key");
        } catch (Exception expected) {
            // Expected
        }
    }

    @Test
    public void rejectsOversizedTruncatedAndInvalidKeyLength() throws Exception {
        byte[] key = SealedSenderEnvelope.deriveEnvelopeKeyFromSharedSecret(
                SHARED_SECRET, "chat-123");
        char[] oversized = new char[SealedSenderEnvelope.MAX_WIRE_LENGTH + 1];
        java.util.Arrays.fill(oversized, 'A');
        try {
            SealedSenderEnvelope.unseal(key, "chat-123", "msg-1",
                    SealedSenderEnvelope.PREFIX + new String(oversized));
            fail("Expected oversized sealed envelope to be rejected");
        } catch (IllegalArgumentException expected) {}

        String truncated = SealedSenderEnvelope.PREFIX
                + java.util.Base64.getEncoder().encodeToString(new byte[16]);
        try {
            SealedSenderEnvelope.unseal(key, "chat-123", "msg-1", truncated);
            fail("Expected truncated tagless sealed envelope to be rejected");
        } catch (IllegalArgumentException expected) {}

        try {
            SealedSenderEnvelope.seal(new byte[16], "chat-123", "msg-1", "alice", "Y2lwaGVy", 2);
            fail("Expected non-32-byte envelope key to be rejected");
        } catch (IllegalArgumentException expected) {}
    }
}
