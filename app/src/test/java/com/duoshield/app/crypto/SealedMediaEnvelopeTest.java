package com.duoshield.app.crypto;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Unit tests for {@link SealedMediaEnvelope} E2EE media-key/caption sealing. */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 33)
public class SealedMediaEnvelopeTest {

    @Test
    public void roundTripsSingleMediaKeyAndCaption() {
        String encoded = SealedMediaEnvelope.encode("base64AesKey==", "Sunset photo", null);
        assertTrue(encoded.startsWith(SealedMediaEnvelope.PREFIX));

        SealedMediaEnvelope.Payload parsed = SealedMediaEnvelope.parse(encoded);
        assertNotNull(parsed);
        assertEquals("base64AesKey==", parsed.mediaKey);
        assertEquals("Sunset photo", parsed.caption);
        assertNull(parsed.mediaItems);
    }

    @Test
    public void roundTripsAlbumItemsAndCaption() {
        String items = "[{\"url\":\"b2://a\",\"key\":\"k1\",\"type\":\"image\"}]";
        String encoded = SealedMediaEnvelope.encode(null, "Trip", items);

        SealedMediaEnvelope.Payload parsed = SealedMediaEnvelope.parse(encoded);
        assertNotNull(parsed);
        assertNull(parsed.mediaKey);
        assertEquals("Trip", parsed.caption);
        assertEquals(items, parsed.mediaItems);
    }

    @Test
    public void normalTextReturnsNull() {
        assertNull(SealedMediaEnvelope.parse("Hello world"));
        assertNull(SealedMediaEnvelope.parse(""));
        assertNull(SealedMediaEnvelope.parse(null));
    }

    @Test
    public void malformedEnvelopeReturnsNull() {
        assertNull(SealedMediaEnvelope.parse(SealedMediaEnvelope.PREFIX + "{not-json"));
    }
}
