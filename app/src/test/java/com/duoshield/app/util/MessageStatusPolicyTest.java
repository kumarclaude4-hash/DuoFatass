package com.duoshield.app.util;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Unit tests for {@link MessageStatusPolicy} monotonic delivery & read tick progression.
 */
public class MessageStatusPolicyTest {

    @Test
    public void allowsForwardProgression() {
        assertTrue(MessageStatusPolicy.canAdvance("pending", "sent"));
        assertTrue(MessageStatusPolicy.canAdvance("uploading", "sent"));
        assertTrue(MessageStatusPolicy.canAdvance("sent", "delivered"));
        assertTrue(MessageStatusPolicy.canAdvance("sent", "read"));
        assertTrue(MessageStatusPolicy.canAdvance("delivered", "read"));
        assertTrue(MessageStatusPolicy.canAdvance(null, "sent"));
    }

    @Test
    public void blocksDowngradesAndSameState() {
        assertFalse(MessageStatusPolicy.canAdvance("read", "delivered"));
        assertFalse(MessageStatusPolicy.canAdvance("read", "sent"));
        assertFalse(MessageStatusPolicy.canAdvance("read", "pending"));
        assertFalse(MessageStatusPolicy.canAdvance("delivered", "sent"));
        assertFalse(MessageStatusPolicy.canAdvance("delivered", "pending"));
        assertFalse(MessageStatusPolicy.canAdvance("sent", "sent"));
        assertFalse(MessageStatusPolicy.canAdvance("read", "read"));
    }

    @Test
    public void protectsFailedAndDecryptFailedStates() {
        assertTrue(MessageStatusPolicy.canAdvance("pending", "failed"));
        assertTrue(MessageStatusPolicy.canAdvance("uploading", "failed"));
        assertFalse(MessageStatusPolicy.canAdvance("sent", "failed"));
        assertFalse(MessageStatusPolicy.canAdvance("read", "failed"));

        // Retrying a failed message may move to pending/sent, never straight to delivered/read.
        assertTrue(MessageStatusPolicy.canAdvance("failed", "pending"));
        assertTrue(MessageStatusPolicy.canAdvance("failed", "sent"));
        assertFalse(MessageStatusPolicy.canAdvance("failed", "delivered"));
        assertFalse(MessageStatusPolicy.canAdvance("failed", "read"));

        // decrypt_failed is sticky against receipt updates.
        assertFalse(MessageStatusPolicy.canAdvance("decrypt_failed", "delivered"));
        assertFalse(MessageStatusPolicy.canAdvance("decrypt_failed", "read"));
    }

    @Test
    public void readCutoffOnlyAdvancesServerAcknowledgedMessages() {
        assertTrue(MessageStatusPolicy.canAdvanceByReadCutoff("sent"));
        assertTrue(MessageStatusPolicy.canAdvanceByReadCutoff("delivered"));
        assertFalse(MessageStatusPolicy.canAdvanceByReadCutoff("pending"));
        assertFalse(MessageStatusPolicy.canAdvanceByReadCutoff("uploading"));
        assertFalse(MessageStatusPolicy.canAdvanceByReadCutoff("failed"));
        assertFalse(MessageStatusPolicy.canAdvanceByReadCutoff("read"));
        assertFalse(MessageStatusPolicy.canAdvanceByReadCutoff(null));
    }
}
