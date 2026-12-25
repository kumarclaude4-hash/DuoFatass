package com.duoshield.app.crypto.signal;

import org.junit.Test;
import org.signal.libsignal.protocol.message.CiphertextMessage;

import java.util.Arrays;

import static org.junit.Assert.fail;

/**
 * Unit tests verifying fail-fast bounds and sigType validation in {@link SignalCipherHelper}
 * before Base64 decoding or touching {@link DuoShieldSignalStore}.
 */
public class SignalCipherHelperBoundsTest {

    @Test
    public void decrypt_rejectsNullAndEmptyCiphertext() throws Exception {
        try {
            SignalCipherHelper.decrypt(null, "sender-1", null, CiphertextMessage.WHISPER_TYPE);
            fail("Expected null ciphertext to be rejected");
        } catch (IllegalArgumentException expected) {}

        try {
            SignalCipherHelper.decrypt(null, "sender-1", "", CiphertextMessage.WHISPER_TYPE);
            fail("Expected empty ciphertext to be rejected");
        } catch (IllegalArgumentException expected) {}
    }

    @Test
    public void decrypt_rejectsOversizedCiphertextBeforeBase64Decode() throws Exception {
        char[] oversized = new char[SignalCipherHelper.MAX_WIRE_LENGTH + 1];
        Arrays.fill(oversized, 'A');
        try {
            SignalCipherHelper.decrypt(
                    null, "sender-1", new String(oversized), CiphertextMessage.WHISPER_TYPE);
            fail("Expected oversized Signal ciphertext to be rejected");
        } catch (IllegalArgumentException expected) {}
    }

    @Test
    public void decrypt_rejectsUnsupportedSigTypeBeforeStoreAccess() throws Exception {
        try {
            SignalCipherHelper.decrypt(null, "sender-1", "Y2lwaGVy", 99);
            fail("Expected unsupported sigType to be rejected");
        } catch (IllegalArgumentException expected) {}
    }
}
