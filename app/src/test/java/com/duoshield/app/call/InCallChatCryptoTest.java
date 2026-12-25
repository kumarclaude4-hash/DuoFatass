package com.duoshield.app.call;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Unit tests for {@link InCallChatCrypto} per-call AES-256-GCM encryption. */
public class InCallChatCryptoTest {

    private static final byte[] SHARED_SECRET =
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);

    @Test
    public void encryptAndDecryptRoundTripsUnicodeText() throws Exception {
        byte[] key = InCallChatCrypto.deriveCallChatKeyFromSharedSecret(SHARED_SECRET, "call-42");
        long ts = 1_700_000_000_123L;
        String wire = InCallChatCrypto.encrypt(key, "call-42", "alice", ts, "Hello 🔒 namaste!");

        assertTrue(InCallChatCrypto.isEncrypted(wire));
        assertFalse(wire.contains("namaste"));

        String plain = InCallChatCrypto.decrypt(key, "call-42", "alice", ts, wire);
        assertEquals("Hello 🔒 namaste!", plain);
    }

    @Test
    public void rejectsTamperedCallIdSenderOrTimestampAad() throws Exception {
        byte[] key = InCallChatCrypto.deriveCallChatKeyFromSharedSecret(SHARED_SECRET, "call-42");
        long ts = 1_700_000_000_123L;
        String wire = InCallChatCrypto.encrypt(key, "call-42", "alice", ts, "Secret");

        try {
            InCallChatCrypto.decrypt(key, "call-OTHER", "alice", ts, wire);
            fail("Expected GCM tag failure for mismatched callId");
        } catch (Exception expected) {}

        try {
            InCallChatCrypto.decrypt(key, "call-42", "mallory", ts, wire);
            fail("Expected GCM tag failure for mismatched senderId");
        } catch (Exception expected) {}

        try {
            InCallChatCrypto.decrypt(key, "call-42", "alice", ts + 1L, wire);
            fail("Expected GCM tag failure for mismatched timestamp");
        } catch (Exception expected) {}
    }

    @Test
    public void rejectsWrongKey() throws Exception {
        byte[] keyA = InCallChatCrypto.deriveCallChatKeyFromSharedSecret(SHARED_SECRET, "call-42");
        byte[] keyB = InCallChatCrypto.deriveCallChatKeyFromSharedSecret(
                "fedcba9876543210fedcba9876543210".getBytes(StandardCharsets.UTF_8), "call-42");
        long ts = 1_700_000_000_123L;
        String wire = InCallChatCrypto.encrypt(keyA, "call-42", "alice", ts, "Private");

        try {
            InCallChatCrypto.decrypt(keyB, "call-42", "alice", ts, wire);
            fail("Expected GCM tag failure for wrong key");
        } catch (Exception expected) {}
    }

    @Test
    public void rejectsOversizedWirePayloadBeforeBase64Decode() throws Exception {
        byte[] key = InCallChatCrypto.deriveCallChatKeyFromSharedSecret(SHARED_SECRET, "call-42");
        char[] oversized = new char[InCallChatCrypto.MAX_WIRE_LENGTH + 1];
        java.util.Arrays.fill(oversized, 'A');
        String wire = InCallChatCrypto.PREFIX + new String(oversized);

        try {
            InCallChatCrypto.decrypt(key, "call-42", "alice", 1L, wire);
            fail("Expected oversized wire payload to be rejected");
        } catch (IllegalArgumentException expected) {}
    }

    @Test
    public void rejectsTruncatedTaglessCiphertext() throws Exception {
        byte[] key = InCallChatCrypto.deriveCallChatKeyFromSharedSecret(SHARED_SECRET, "call-42");
        String wire = InCallChatCrypto.PREFIX + java.util.Base64.getEncoder().encodeToString(new byte[16]);
        try {
            InCallChatCrypto.decrypt(key, "call-42", "alice", 1L, wire);
            fail("Expected truncated tagless in-call chat payload to be rejected");
        } catch (IllegalArgumentException expected) {}
    }
}
