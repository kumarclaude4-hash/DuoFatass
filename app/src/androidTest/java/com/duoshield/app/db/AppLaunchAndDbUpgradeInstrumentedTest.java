package com.duoshield.app.db;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import android.content.Context;

import androidx.room.Room;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.duoshield.app.SplashActivity;
import com.duoshield.app.models.Message;

import net.sqlcipher.database.SQLiteDatabase;
import net.sqlcipher.database.SupportFactory;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.Arrays;

/**
 * On-emulator regression tests for:
 * <ol>
 *   <li>Upgrading an existing v1.6 SQLCipher database (encrypted with the legacy all-zero
 *       passphrase due to pre-v1.7 zeroing before open) into v1.7+ without crashing or
 *       losing messages.</li>
 *   <li>Cold-launching {@link SplashActivity} through {@code DuoShieldApp.onCreate()} on
 *       a real Android runtime without uncaught exceptions.</li>
 * </ol>
 */
@RunWith(AndroidJUnit4.class)
public class AppLaunchAndDbUpgradeInstrumentedTest {

    private Context appContext;

    @Before
    public void setUp() {
        appContext = InstrumentationRegistry.getInstrumentation()
                .getTargetContext().getApplicationContext();
        AppDatabase.clearInstance();
        appContext.deleteDatabase("duoshield_db");
    }

    @After
    public void tearDown() {
        AppDatabase.clearInstance();
        appContext.deleteDatabase("duoshield_db");
    }

    @Test
    public void legacyV16ZeroKeyDatabase_rekeysInPlace_withoutCrashOrDataLoss() {
        SQLiteDatabase.loadLibs(appContext);

        // Mint/read the real Keystore passphrase so DatabaseKeyProvider has a real key on disk.
        byte[] realKey = DatabaseKeyProvider.getOrCreate(appContext);
        assertNotNull(realKey);
        int keyLen = realKey.length;
        Arrays.fill(realKey, (byte) 0);

        // Simulate a v1.6 database: SupportFactory opened SQLCipher with an all-zero key.
        AppDatabase legacyDb = Room.databaseBuilder(appContext, AppDatabase.class, "duoshield_db")
                .openHelperFactory(new SupportFactory(new byte[keyLen]))
                .allowMainThreadQueries()
                .build();
        Message seeded = new Message();
        seeded.setId("legacy_v16_msg");
        seeded.setConversationId("conv_upgrade");
        seeded.setSender("uid_me");
        seeded.setText("Survived v1.6 to v1.7 rekey");
        seeded.setTimestamp(1_700_000_000_000L);
        seeded.setStatus("read");
        legacyDb.messageDao().insert(seeded);
        legacyDb.close();

        // First open with v1.7+ AppDatabase.getInstance(): must detect zero-key DB,
        // rekey in-place to the real Keystore passphrase, and preserve all messages.
        AppDatabase upgraded = AppDatabase.getInstance(appContext);
        Message loaded = upgraded.messageDao().getMessageById("legacy_v16_msg");
        assertNotNull("Message must survive v1.6 zero-key rekey", loaded);
        assertEquals("Survived v1.6 to v1.7 rekey", loaded.getText());
        assertEquals("read", loaded.getStatus());

        // Second open after closing singleton: must open directly with the real Keystore key.
        AppDatabase.clearInstance();
        AppDatabase reopened = AppDatabase.getInstance(appContext);
        Message reloaded = reopened.messageDao().getMessageById("legacy_v16_msg");
        assertNotNull("Message must remain readable after reopen with real key", reloaded);
        assertEquals("Survived v1.6 to v1.7 rekey", reloaded.getText());
    }

    @Test
    public void splashActivity_coldLaunchesCleanly() {
        try (ActivityScenario<SplashActivity> scenario =
                     ActivityScenario.launch(SplashActivity.class)) {
            scenario.onActivity(activity -> assertNotNull(activity.getWindow()));
        }
    }
}
