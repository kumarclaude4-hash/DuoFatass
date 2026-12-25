package com.duoshield.app.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
public class AlbumUploadManifestTest {

    @Test
    public void encodeDecodeRoundTripsItemsAndCheckpoints() {
        AlbumUploadManifest.Item item1 = new AlbumUploadManifest.Item(
                "media/c1/a.jpg", "/cache/pending_uploads/m1_0.enc",
                "image", "image/jpeg", "keyA", "thumbA", "b2:media/c1/a.jpg");
        AlbumUploadManifest.Item item2 = new AlbumUploadManifest.Item(
                "media/c1/b.mp4", "/cache/pending_uploads/m1_1.enc",
                "video", "video/mp4", "keyB", null, null);

        String json = AlbumUploadManifest.encode(Arrays.asList(item1, item2));
        List<AlbumUploadManifest.Item> decoded = AlbumUploadManifest.decode(json);

        assertEquals(2, decoded.size());
        assertTrue(decoded.get(0).isUploaded());
        assertEquals("b2:media/c1/a.jpg", decoded.get(0).storagePath);
        assertEquals("thumbA", decoded.get(0).sealedThumb);
        assertEquals("keyA", decoded.get(0).mediaKey);

        assertFalse(decoded.get(1).isUploaded());
        assertNull(decoded.get(1).storagePath);
        assertNull(decoded.get(1).sealedThumb);
        assertEquals("video/mp4", decoded.get(1).mimeType);
        assertEquals(1, AlbumUploadManifest.countUploaded(decoded));
    }

    @Test
    public void decodeHandlesNullEmptyAndMalformedInputSafely() {
        assertTrue(AlbumUploadManifest.decode(null).isEmpty());
        assertTrue(AlbumUploadManifest.decode("").isEmpty());
        assertTrue(AlbumUploadManifest.decode("{not-an-array").isEmpty());
    }

    @Test
    public void toWireMediaItemsJsonEmitsExpectedEnvelopeSchema() throws Exception {
        AlbumUploadManifest.Item done1 = new AlbumUploadManifest.Item(
                "media/c1/a.jpg", "/cache/a.enc", "image", "image/jpeg",
                "keyA", "thumbA", "b2:media/c1/a.jpg");
        AlbumUploadManifest.Item done2 = new AlbumUploadManifest.Item(
                "media/c1/b.jpg", "/cache/b.enc", "image", "image/jpeg",
                "keyB", null, "b2:media/c1/b.jpg");
        AlbumUploadManifest.Item pending = new AlbumUploadManifest.Item(
                "media/c1/c.jpg", "/cache/c.enc", "image", "image/jpeg",
                "keyC", null, null);

        String wire = AlbumUploadManifest.toWireMediaItemsJson(Arrays.asList(done1, done2, pending));
        JSONArray arr = new JSONArray(wire);
        assertEquals(2, arr.length());

        JSONObject o0 = arr.getJSONObject(0);
        assertEquals("b2:media/c1/a.jpg", o0.getString("path"));
        assertEquals("image", o0.getString("type"));
        assertEquals("keyA", o0.getString("key"));
        assertEquals("thumbA", o0.getString("thumb"));

        JSONObject o1 = arr.getJSONObject(1);
        assertEquals("b2:media/c1/b.jpg", o1.getString("path"));
        assertFalse(o1.has("thumb"));
    }

    @Test
    public void computeAggregateProgressScalesSmoothlyAcrossItems() {
        assertEquals(0, AlbumUploadManifest.computeAggregateProgress(0, 0, 50));
        assertEquals(0, AlbumUploadManifest.computeAggregateProgress(0, 4, 0));
        assertEquals(12, AlbumUploadManifest.computeAggregateProgress(0, 4, 50));
        assertEquals(25, AlbumUploadManifest.computeAggregateProgress(1, 4, 0));
        assertEquals(62, AlbumUploadManifest.computeAggregateProgress(2, 4, 50));
        assertEquals(100, AlbumUploadManifest.computeAggregateProgress(3, 4, 100));
        assertEquals(100, AlbumUploadManifest.computeAggregateProgress(4, 4, 0));
        assertEquals(0, AlbumUploadManifest.countUploaded(Collections.emptyList()));
    }
}
