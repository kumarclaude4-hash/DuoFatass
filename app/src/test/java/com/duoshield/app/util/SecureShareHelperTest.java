package com.duoshield.app.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Unit tests for {@link SecureShareHelper}'s executable/installer blocklist and
 * filename sanitization (Leap #23).
 */
public class SecureShareHelperTest {

    @Test
    public void blocksAndroidInstallersAndExecutablesByExtension() {
        assertTrue(SecureShareHelper.isBlockedDocument("update.apk", "application/octet-stream"));
        assertTrue(SecureShareHelper.isBlockedDocument("bundle.APKS", null));
        assertTrue(SecureShareHelper.isBlockedDocument("payload.xapk", "application/zip"));
        assertTrue(SecureShareHelper.isBlockedDocument("script.sh", "text/plain"));
        assertTrue(SecureShareHelper.isBlockedDocument("dropper.exe", "application/octet-stream"));
        assertTrue(SecureShareHelper.isBlockedDocument("phish.html", "text/plain"));
        assertTrue(SecureShareHelper.isBlockedDocument("vector.svg", "image/png"));
    }

    @Test
    public void blocksDangerousMimeTypesEvenWhenExtensionLooksBenign() {
        assertTrue(SecureShareHelper.isBlockedDocument(
                "invoice.pdf", "application/vnd.android.package-archive"));
        assertTrue(SecureShareHelper.isBlockedDocument(
                "notes.txt", "TEXT/HTML; charset=utf-8"));
        assertTrue(SecureShareHelper.isBlockedDocument(
                "photo.jpg", "image/svg+xml"));
        assertTrue(SecureShareHelper.isBlockedDocument(
                "archive.bin", "application/java-archive"));
    }

    @Test
    public void allowsBenignDocumentsAndMedia() {
        assertFalse(SecureShareHelper.isBlockedDocument("report.pdf", "application/pdf"));
        assertFalse(SecureShareHelper.isBlockedDocument("sheet.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
        assertFalse(SecureShareHelper.isBlockedDocument("notes.txt", "text/plain; charset=utf-8"));
        assertFalse(SecureShareHelper.isBlockedDocument("photo.jpg", "image/jpeg"));
        assertFalse(SecureShareHelper.isBlockedDocument("archive.zip", "application/zip"));
    }

    @Test
    public void sanitizeDocumentNameStripsTraversalAndLeadingDots() {
        assertEquals("etc_passwd", SecureShareHelper.sanitizeDocumentName("../../etc/passwd"));
        assertEquals("document.bin", SecureShareHelper.sanitizeDocumentName("...."));
        assertEquals("document.bin", SecureShareHelper.sanitizeDocumentName("   "));
    }
}
