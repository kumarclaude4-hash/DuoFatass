package com.duoshield.app.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.res.ColorStateList;
import android.view.ContextThemeWrapper;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;

import androidx.annotation.Nullable;
import androidx.recyclerview.widget.RecyclerView;
import androidx.room.Room;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.duoshield.app.R;
import com.duoshield.app.db.AppDatabase;
import com.duoshield.app.db.MessageDao;
import com.duoshield.app.models.Message;
import com.duoshield.app.util.MessageStatusHelper;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * On-emulator instrumented regression suite for delivery & read ticks:
 * <ol>
 *   <li>Real SQLite / Room {@link MessageDao#advanceStatus(String, String)} monotonic progression
 *       and non-downgrade guarantees.</li>
 *   <li>Real Android {@link ImageView} rendering via {@link MessageStatusHelper#bind} across all
 *       tick states ({@code pending}, {@code uploading}, {@code sent}, {@code delivered},
 *       {@code read}, {@code failed}, and incoming messages).</li>
 *   <li>Real {@link MessageAdapter} + inflated {@code item_message} {@link MessageAdapter.MsgViewHolder}
 *       partial {@code PAYLOAD_STATUS} rebind proving tick/seen updates never trigger a full bubble
 *       rebind and never regress status.</li>
 * </ol>
 */
@RunWith(AndroidJUnit4.class)
public class DeliveryTicksInstrumentedTest {

    private static final String MY_UID = "user_me";
    private static final String PARTNER_UID = "user_partner";
    private static final String CONV_ID = "conv_ticks_test";

    private static final int COLOR_READ      = 0xFF9A81FF;
    private static final int COLOR_DELIVERED = 0xFFC8C2D8;
    private static final int COLOR_SENT      = 0xFF9A8FB0;
    private static final int COLOR_FAILED    = 0xFFD96A7C;

    private Context targetContext;
    private AppDatabase db;
    private MessageDao dao;

    @Before
    public void setUp() {
        targetContext = InstrumentationRegistry.getInstrumentation().getTargetContext();
        db = Room.inMemoryDatabaseBuilder(targetContext, AppDatabase.class)
                .allowMainThreadQueries()
                .build();
        dao = db.messageDao();
    }

    @After
    public void tearDown() {
        if (db != null) {
            db.close();
        }
    }

    private static Message makeMsg(String id, String sender, String status, long ts) {
        Message m = new Message();
        m.setId(id);
        m.setConversationId(CONV_ID);
        m.setSender(sender);
        m.setText("hello " + id);
        m.setTimestamp(ts);
        m.setStatus(status);
        return m;
    }

    // ── 1. Real Room / SQLite MessageDao.advanceStatus() ────────────────────

    @Test
    public void roomAdvanceStatus_progressesMonotonically_andBlocksDowngrades() {
        dao.insert(makeMsg("m1", MY_UID, "pending", 1_000L));

        // pending -> sent
        dao.advanceStatus("m1", "sent");
        Message row = dao.getMessageById("m1");
        assertEquals("sent", row.getStatus());
        assertFalse(row.isDelivered());
        assertFalse(row.isSeen());

        // sent -> delivered (sets delivered=1, seen=0)
        dao.advanceStatus("m1", "delivered");
        row = dao.getMessageById("m1");
        assertEquals("delivered", row.getStatus());
        assertTrue(row.isDelivered());
        assertFalse(row.isSeen());

        // Downgrade attempt: delivered -> sent must be ignored
        dao.advanceStatus("m1", "sent");
        row = dao.getMessageById("m1");
        assertEquals("delivered", row.getStatus());
        assertTrue(row.isDelivered());

        // delivered -> read (sets delivered=1, seen=1)
        dao.advanceStatus("m1", "read");
        row = dao.getMessageById("m1");
        assertEquals("read", row.getStatus());
        assertTrue(row.isDelivered());
        assertTrue(row.isSeen());

        // Downgrade attempts: read -> delivered and read -> sent must be ignored
        dao.advanceStatus("m1", "delivered");
        dao.advanceStatus("m1", "sent");
        row = dao.getMessageById("m1");
        assertEquals("read", row.getStatus());
        assertTrue(row.isDelivered());
        assertTrue(row.isSeen());
    }

    @Test
    public void roomAdvanceStatus_blocksFalseReadOnPendingUploadingFailed_andProtectsDecryptFailed() {
        dao.insert(makeMsg("m_pending", MY_UID, "pending", 2_000L));
        dao.insert(makeMsg("m_uploading", MY_UID, "uploading", 2_001L));
        dao.insert(makeMsg("m_failed", MY_UID, "failed", 2_002L));
        dao.insert(makeMsg("m_decrypt", PARTNER_UID, "decrypt_failed", 2_003L));

        // Conversation read cutoff must never mark pending/uploading/failed as read
        dao.advanceStatus("m_pending", "read");
        dao.advanceStatus("m_uploading", "read");
        dao.advanceStatus("m_failed", "read");
        assertEquals("pending", dao.getMessageById("m_pending").getStatus());
        assertEquals("uploading", dao.getMessageById("m_uploading").getStatus());
        assertEquals("failed", dao.getMessageById("m_failed").getStatus());

        // Failed cannot jump straight to delivered either, but CAN retry to sent
        dao.advanceStatus("m_failed", "delivered");
        assertEquals("failed", dao.getMessageById("m_failed").getStatus());
        dao.advanceStatus("m_failed", "sent");
        assertEquals("sent", dao.getMessageById("m_failed").getStatus());

        // decrypt_failed must never be overwritten by any receipt status
        dao.advanceStatus("m_decrypt", "sent");
        dao.advanceStatus("m_decrypt", "delivered");
        dao.advanceStatus("m_decrypt", "read");
        assertEquals("decrypt_failed", dao.getMessageById("m_decrypt").getStatus());
    }

    // ── 2. Real Android ImageView rendering via MessageStatusHelper ─────────

    @Test
    public void statusHelper_bindsExactVisibilityAlphaAndTintForAllStates() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            ImageView tick = new ImageView(targetContext);

            // Incoming message -> GONE
            MessageStatusHelper.bind(tick, makeMsg("in1", PARTNER_UID, "read", 10L), MY_UID);
            assertEquals(View.GONE, tick.getVisibility());

            // Outgoing uploading -> GONE
            MessageStatusHelper.bind(tick, makeMsg("up1", MY_UID, "uploading", 11L), MY_UID);
            assertEquals(View.GONE, tick.getVisibility());

            // Outgoing pending -> VISIBLE, 0.75 alpha, COLOR_SENT tint, clock drawable
            MessageStatusHelper.bind(tick, makeMsg("p1", MY_UID, "pending", 12L), MY_UID);
            assertEquals(View.VISIBLE, tick.getVisibility());
            assertEquals(0.75f, tick.getAlpha(), 0.01f);
            assertNotNull(tick.getDrawable());
            assertTintEquals(COLOR_SENT, tick.getImageTintList());

            // Outgoing sent -> VISIBLE, 1.0 alpha, COLOR_SENT tint
            MessageStatusHelper.bind(tick, makeMsg("s1", MY_UID, "sent", 13L), MY_UID);
            assertEquals(View.VISIBLE, tick.getVisibility());
            assertEquals(1.0f, tick.getAlpha(), 0.01f);
            assertTintEquals(COLOR_SENT, tick.getImageTintList());

            // Outgoing delivered -> VISIBLE, 1.0 alpha, COLOR_DELIVERED tint
            MessageStatusHelper.bind(tick, makeMsg("d1", MY_UID, "delivered", 14L), MY_UID);
            assertEquals(View.VISIBLE, tick.getVisibility());
            assertEquals(1.0f, tick.getAlpha(), 0.01f);
            assertTintEquals(COLOR_DELIVERED, tick.getImageTintList());

            // Outgoing read -> VISIBLE, 1.0 alpha, COLOR_READ lavender tint
            MessageStatusHelper.bind(tick, makeMsg("r1", MY_UID, "read", 15L), MY_UID);
            assertEquals(View.VISIBLE, tick.getVisibility());
            assertEquals(1.0f, tick.getAlpha(), 0.01f);
            assertTintEquals(COLOR_READ, tick.getImageTintList());

            // Outgoing failed -> VISIBLE, 1.0 alpha, COLOR_FAILED red tint
            MessageStatusHelper.bind(tick, makeMsg("f1", MY_UID, "failed", 16L), MY_UID);
            assertEquals(View.VISIBLE, tick.getVisibility());
            assertEquals(1.0f, tick.getAlpha(), 0.01f);
            assertTintEquals(COLOR_FAILED, tick.getImageTintList());
        });
    }

    // ── 3. Real MessageAdapter PAYLOAD_STATUS partial rebind on emulator ────

    @Test
    public void messageAdapter_batchUpdateStatus_usesPartialPayloadRebind_andNeverDowngrades() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            Context themed = new ContextThemeWrapper(targetContext, R.style.Theme_DuoShield);
            FrameLayout parent = new FrameLayout(themed);

            Message outgoing = makeMsg("msg_live", MY_UID, "pending", 1_700_000_000_000L);
            List<Message> initial = new ArrayList<>();
            initial.add(outgoing);

            MessageAdapter adapter = new MessageAdapter(initial, MY_UID, null, null, null);

            // Locate the message row position (skipping any prepended date header)
            int msgPos = -1;
            for (int i = 0; i < adapter.getItemCount(); i++) {
                if (adapter.getItemViewType(i) != 0) { // TYPE_DATE == 0
                    msgPos = i;
                    break;
                }
            }
            assertTrue("Expected message item in adapter", msgPos >= 0);

            MessageAdapter.MsgViewHolder holder = (MessageAdapter.MsgViewHolder)
                    adapter.onCreateViewHolder(parent, adapter.getItemViewType(msgPos));
            adapter.onBindViewHolder(holder, msgPos);

            // Initial state: pending -> 0.75 alpha clock icon
            assertEquals(View.VISIBLE, holder.tickIcon.getVisibility());
            assertEquals(0.75f, holder.tickIcon.getAlpha(), 0.01f);

            // Observe partial payload notifications
            AtomicInteger changeCount = new AtomicInteger(0);
            AtomicReference<Object> lastPayload = new AtomicReference<>();
            adapter.registerAdapterDataObserver(new RecyclerView.AdapterDataObserver() {
                @Override
                public void onItemRangeChanged(int positionStart, int itemCount,
                                               @Nullable Object payload) {
                    changeCount.incrementAndGet();
                    lastPayload.set(payload);
                }
            });

            // Plant a sentinel on textView to prove PAYLOAD_STATUS does NOT run full bindMessage()
            holder.textView.setText("SENTINEL_UNTOUCHED");

            // Advance pending -> delivered via batchUpdateStatus
            adapter.batchUpdateStatus(Collections.singletonList("msg_live"), "delivered");
            assertEquals(1, changeCount.get());
            assertEquals(MessageAdapter.PAYLOAD_STATUS, lastPayload.get());
            assertEquals("delivered", outgoing.getStatus());
            assertTrue(outgoing.isDelivered());

            // Simulate RecyclerView partial rebind dispatch
            adapter.onBindViewHolder(holder, msgPos,
                    Collections.singletonList(MessageAdapter.PAYLOAD_STATUS));
            assertEquals(1.0f, holder.tickIcon.getAlpha(), 0.01f);
            assertTintEquals(COLOR_DELIVERED, holder.tickIcon.getImageTintList());
            assertEquals("Full bindMessage should NOT have run on PAYLOAD_STATUS",
                    "SENTINEL_UNTOUCHED", holder.textView.getText().toString());

            // Advance delivered -> read with readAt timestamp
            outgoing.setReadAt(1_700_000_060_000L);
            adapter.batchUpdateStatus(Collections.singletonList("msg_live"), "read");
            assertEquals(2, changeCount.get());
            assertEquals(MessageAdapter.PAYLOAD_STATUS, lastPayload.get());
            assertEquals("read", outgoing.getStatus());
            assertTrue(outgoing.isSeen());

            adapter.onBindViewHolder(holder, msgPos,
                    Collections.singletonList(MessageAdapter.PAYLOAD_STATUS));
            assertTintEquals(COLOR_READ, holder.tickIcon.getImageTintList());
            assertEquals("SENTINEL_UNTOUCHED", holder.textView.getText().toString());
            if (holder.tvSeenAt != null) {
                assertEquals(View.VISIBLE, holder.tvSeenAt.getVisibility());
                assertTrue(holder.tvSeenAt.getText().toString().startsWith("Seen "));
            }

            // Downgrade attempts must be completely ignored (zero notifications, status stays read)
            adapter.batchUpdateStatus(Collections.singletonList("msg_live"), "delivered");
            adapter.batchUpdateStatus(Collections.singletonList("msg_live"), "sent");
            assertEquals(2, changeCount.get());
            assertEquals("read", outgoing.getStatus());
        });
    }

    private static void assertTintEquals(int expectedColor, ColorStateList tintList) {
        assertNotNull("Expected non-null tick tint", tintList);
        assertEquals(expectedColor, tintList.getDefaultColor());
    }
}
