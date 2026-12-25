package com.duoshield.app.call;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Unit tests for {@link CallSignalingCrypto} E2EE WebRTC SDP signaling. */
public class CallSignalingCryptoTest {

    private static final byte[] SHARED_SECRET =
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);

    private static final String SAMPLE_SDP =
            "v=0\r\n"
            + "o=- 4611731400430051336 2 IN IP4 127.0.0.1\r\n"
            + "s=-\r\n"
            + "a=fingerprint:sha-256 AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99\r\n";

    @Test
    public void encryptAndDecryptRoundTripsSdpAndHidesFingerprint() throws Exception {
        byte[] key = CallSignalingCrypto.deriveSignalingKeyFromSharedSecret(SHARED_SECRET, "call-99");
        String wire = CallSignalingCrypto.encrypt(
                key, "call-99", "alice", "bob", CallSignalingCrypto.ROLE_OFFER, SAMPLE_SDP);

        assertTrue(CallSignalingCrypto.isEncrypted(wire));
        assertFalse("DTLS fingerprint must not appear in ciphertext", wire.contains("AA:BB:CC"));
        assertFalse("SDP lines must not appear in ciphertext", wire.contains("a=fingerprint"));

        String plain = CallSignalingCrypto.decrypt(
                key, "call-99", "alice", "bob", CallSignalingCrypto.ROLE_OFFER, wire);
        assertEquals(SAMPLE_SDP, plain);
    }

    @Test
    public void rejectsOfferReflectedAsAnswerOrRestartOffer() throws Exception {
        byte[] key = CallSignalingCrypto.deriveSignalingKeyFromSharedSecret(SHARED_SECRET, "call-99");
        String offerWire = CallSignalingCrypto.encrypt(
                key, "call-99", "alice", "bob", CallSignalingCrypto.ROLE_OFFER, SAMPLE_SDP);

        try {
            CallSignalingCrypto.decrypt(
                    key, "call-99", "alice", "bob", CallSignalingCrypto.ROLE_ANSWER, offerWire);
            fail("Expected GCM authentication failure when offer is reflected as answer");
        } catch (Exception expected) {}

        try {
            CallSignalingCrypto.decrypt(
                    key, "call-99", "alice", "bob", CallSignalingCrypto.ROLE_RESTART_OFFER, offerWire);
            fail("Expected GCM authentication failure when offer is replayed as restart_offer");
        } catch (Exception expected) {}
    }

    @Test
    public void rejectsMismatchedCallIdOrParticipants() throws Exception {
        byte[] key = CallSignalingCrypto.deriveSignalingKeyFromSharedSecret(SHARED_SECRET, "call-99");
        String wire = CallSignalingCrypto.encrypt(
                key, "call-99", "alice", "bob", CallSignalingCrypto.ROLE_ANSWER, SAMPLE_SDP);

        try {
            CallSignalingCrypto.decrypt(
                    key, "call-OTHER", "alice", "bob", CallSignalingCrypto.ROLE_ANSWER, wire);
            fail("Expected GCM failure for mismatched callId");
        } catch (Exception expected) {}

        try {
            CallSignalingCrypto.decrypt(
                    key, "call-99", "mallory", "bob", CallSignalingCrypto.ROLE_ANSWER, wire);
            fail("Expected GCM failure for mismatched callerId");
        } catch (Exception expected) {}

        try {
            CallSignalingCrypto.decrypt(
                    key, "call-99", "alice", "mallory", CallSignalingCrypto.ROLE_ANSWER, wire);
            fail("Expected GCM failure for mismatched calleeId");
        } catch (Exception expected) {}
    }

    @Test
    public void rejectsPlaintextSdpFailClosed() throws Exception {
        byte[] key = CallSignalingCrypto.deriveSignalingKeyFromSharedSecret(SHARED_SECRET, "call-99");
        assertFalse(CallSignalingCrypto.isEncrypted(SAMPLE_SDP));
        try {
            CallSignalingCrypto.decrypt(
                    key, "call-99", "alice", "bob", CallSignalingCrypto.ROLE_OFFER, SAMPLE_SDP);
            fail("Expected fail-closed rejection of plaintext SDP");
        } catch (IllegalArgumentException expected) {}
    }

    @Test
    public void signalingKeyIsDomainSeparatedFromInCallChatKey() throws Exception {
        byte[] sdpKey = CallSignalingCrypto.deriveSignalingKeyFromSharedSecret(SHARED_SECRET, "call-99");
        byte[] chatKey = InCallChatCrypto.deriveCallChatKeyFromSharedSecret(SHARED_SECRET, "call-99");
        assertFalse("SDP signaling key must be domain-separated from in-call chat key",
                Arrays.equals(sdpKey, chatKey));
    }

    @Test
    public void encryptAndDecryptIceCandidateHidesIpAndBindsDirectionAndMediaLine() throws Exception {
        byte[] key = CallSignalingCrypto.deriveSignalingKeyFromSharedSecret(SHARED_SECRET, "call-99");
        String candidate = "candidate:842163049 1 udp 1677729535 203.0.113.42 54321 typ srflx raddr 192.168.1.5 rport 54321";

        String wire = CallSignalingCrypto.encryptIceCandidate(
                key, "call-99", "alice", "bob", true, candidate, "0", 0);

        assertTrue(CallSignalingCrypto.isEncrypted(wire));
        assertFalse("Public IP must not appear in ciphertext", wire.contains("203.0.113.42"));
        assertFalse("LAN IP must not appear in ciphertext", wire.contains("192.168.1.5"));

        String plain = CallSignalingCrypto.decryptIceCandidate(
                key, "call-99", "alice", "bob", true, wire, "0", 0);
        assertEquals(candidate, plain);

        // Direction reflection (caller candidate replayed as callee candidate) must fail.
        try {
            CallSignalingCrypto.decryptIceCandidate(
                    key, "call-99", "alice", "bob", false, wire, "0", 0);
            fail("Expected GCM failure when caller ICE candidate is replayed as callee candidate");
        } catch (Exception expected) {}

        // Tampering with sdpMid or sdpMLineIndex must fail.
        try {
            CallSignalingCrypto.decryptIceCandidate(
                    key, "call-99", "alice", "bob", true, wire, "1", 0);
            fail("Expected GCM failure for tampered sdpMid");
        } catch (Exception expected) {}

        try {
            CallSignalingCrypto.decryptIceCandidate(
                    key, "call-99", "alice", "bob", true, wire, "0", 1);
            fail("Expected GCM failure for tampered sdpMLineIndex");
        } catch (Exception expected) {}

        // Plaintext candidate must be rejected fail-closed.
        try {
            CallSignalingCrypto.decryptIceCandidate(
                    key, "call-99", "alice", "bob", true, candidate, "0", 0);
            fail("Expected fail-closed rejection of plaintext ICE candidate");
        } catch (IllegalArgumentException expected) {}
    }

    @Test
    public void rejectsOversizedWireSdpBeforeBase64Decode() throws Exception {
        byte[] key = CallSignalingCrypto.deriveSignalingKeyFromSharedSecret(SHARED_SECRET, "call-99");
        char[] oversized = new char[CallSignalingCrypto.MAX_WIRE_LENGTH + 1];
        java.util.Arrays.fill(oversized, 'A');
        String wire = CallSignalingCrypto.PREFIX + new String(oversized);
        try {
            CallSignalingCrypto.decrypt(key, "call-99", "alice", "bob", CallSignalingCrypto.ROLE_OFFER, wire);
            fail("Expected oversized wire SDP payload to be rejected");
        } catch (IllegalArgumentException expected) {}
    }

    @Test
    public void rejectsTruncatedTaglessCiphertext() throws Exception {
        byte[] key = CallSignalingCrypto.deriveSignalingKeyFromSharedSecret(SHARED_SECRET, "call-99");
        String wire = CallSignalingCrypto.PREFIX + java.util.Base64.getEncoder().encodeToString(new byte[16]);
        try {
            CallSignalingCrypto.decrypt(key, "call-99", "alice", "bob", CallSignalingCrypto.ROLE_OFFER, wire);
            fail("Expected truncated tagless ciphertext to be rejected before Cipher init");
        } catch (IllegalArgumentException expected) {}
    }
}
