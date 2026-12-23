package com.duoshield.app.util;

import org.junit.Test;

import java.util.List;

import okhttp3.CertificatePinner;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/** Unit tests for {@link CertificatePinnerHelper}. */
public class CertificatePinnerHelperTest {

    private static final String VALID_PIN_1 =
            "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";
    private static final String VALID_PIN_2 =
            "sha256/BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=";

    @Test
    public void returnsNullWhenNoPinsConfigured() {
        assertNull(CertificatePinnerHelper.buildFromConfig(
                "https://duofat.onrender.com", "", "", ""));
    }

    @Test
    public void buildsPinnerWithPrimaryAndBackupPins() {
        CertificatePinner pinner = CertificatePinnerHelper.buildFromConfig(
                "https://duofat.onrender.com",
                VALID_PIN_1 + ", " + VALID_PIN_2,
                "https://media.example.workers.dev",
                VALID_PIN_1);
        assertNotNull(pinner);
        assertEquals(2, pinner.findMatchingPins("duofat.onrender.com").size());
        assertEquals(1, pinner.findMatchingPins("media.example.workers.dev").size());
    }

    @Test
    public void rejectsMalformedPins() {
        List<String> pins = CertificatePinnerHelper.parseValidPins(
                "sha1/abc, sha256/tooshort, " + VALID_PIN_1 + ", notapin");
        assertEquals(1, pins.size());
        assertEquals(VALID_PIN_1, pins.get(0));
    }

    @Test
    public void extractsHostFromHttpsUrl() {
        assertEquals("duofat.onrender.com",
                CertificatePinnerHelper.extractHost("https://duofat.onrender.com/path"));
        assertNull(CertificatePinnerHelper.extractHost(""));
        assertNull(CertificatePinnerHelper.extractHost(null));
    }
}
