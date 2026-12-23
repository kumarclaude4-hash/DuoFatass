package com.duoshield.app.util;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for {@link VerificationStore} covering UX-1 (durable verification state)
 * and UX-2 (persistent mismatch warning on failed QR scan).
 */
public class VerificationStoreTest {

    private FakeSharedPreferences prefs;

    @Before
    public void setUp() {
        prefs = new FakeSharedPreferences();
        VerificationStore.setPrefsOverrideForUnitTests(prefs);
    }

    @After
    public void tearDown() {
        VerificationStore.clearPrefsOverrideForUnitTests();
    }

    @Test
    public void markVerified_persistsTimestampAndLowercaseFingerprint_andClearsWarnings() {
        String uid = "ABCDE-12345-XYZ";
        VerificationStore.markMismatch(null, uid);
        assertTrue(VerificationStore.isMismatch(null, uid));
        assertTrue(VerificationStore.isSafetyNumberChanged(null, uid));

        VerificationStore.markVerified(null, uid, "AABBCCDD00112233");

        assertTrue(VerificationStore.isVerified(null, uid));
        assertFalse(VerificationStore.isMismatch(null, uid));
        assertFalse(VerificationStore.isSafetyNumberChanged(null, uid));
        assertEquals("aabbccdd00112233", VerificationStore.getVerifiedFingerprint(null, uid));
        assertFalse(VerificationStore.isStale(null, uid, "AABBCCDD00112233"));
        assertTrue(VerificationStore.isStale(null, uid, "0000000011111111"));
        assertNotNull(VerificationStore.formatVerifiedOn(null, uid));
    }

    @Test
    public void markMismatch_voidsPriorVerification_andSetsPersistentFlags() {
        String uid = "ABCDE-12345-XYZ";
        VerificationStore.markVerified(null, uid, "deadbeef");
        assertTrue(VerificationStore.isVerified(null, uid));

        VerificationStore.markMismatch(null, uid);

        assertFalse(VerificationStore.isVerified(null, uid));
        assertNull(VerificationStore.getVerifiedFingerprint(null, uid));
        assertTrue(VerificationStore.isMismatch(null, uid));
        assertTrue(VerificationStore.isSafetyNumberChanged(null, uid));
    }

    @Test
    public void clearVerification_dropsVerifiedRecord_withoutClearingChangedFlag() {
        String uid = "PEER-99999-AAA";
        VerificationStore.markVerified(null, uid, "11223344");
        prefs.edit().putBoolean("safety_num_changed_" + uid, true).apply();

        VerificationStore.clearVerification(null, uid);

        assertFalse(VerificationStore.isVerified(null, uid));
        assertNull(VerificationStore.getVerifiedFingerprint(null, uid));
        assertTrue(VerificationStore.isSafetyNumberChanged(null, uid));
        assertFalse(VerificationStore.isMismatch(null, uid));
    }

    @Test
    public void nullUid_isSafeNoOp() {
        VerificationStore.markVerified(null, null, "abcd");
        VerificationStore.markMismatch(null, null);
        VerificationStore.clearVerification(null, null);

        assertFalse(VerificationStore.isVerified(null, null));
        assertFalse(VerificationStore.isMismatch(null, null));
        assertFalse(VerificationStore.isSafetyNumberChanged(null, null));
        assertEquals(0L, VerificationStore.getVerifiedAt(null, null));
        assertNull(VerificationStore.formatVerifiedOn(null, null));
    }
}
