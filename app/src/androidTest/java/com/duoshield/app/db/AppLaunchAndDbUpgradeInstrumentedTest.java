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

import java.io.File;
import java.util.Arrays;

/**
 * On-emulator regression tests for:
 * <ol>
 *   <li>Upgrading a real v1.6 (schema version 30, nullable {@code messages.caption},
 *       no {@code pending_media_uploads} table, encrypted with the legacy all-zero key)
 *       SQLCipher database into v1.7.2+ (schema version 35, real Keystore passphrase)
 *       without crashing Room {@code validateMigration()} or losing messages.</li>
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
    public void legacyV16Version30ZeroKeyDatabase_rekeysAndMigratesToV35_withoutCrashOrDataLoss() {
        SQLiteDatabase.loadLibs(appContext);

        // Mint/read the real Keystore passphrase so DatabaseKeyProvider has a real key on disk.
        byte[] realKey = DatabaseKeyProvider.getOrCreate(appContext);
        assertNotNull(realKey);
        int keyLen = realKey.length;
        Arrays.fill(realKey, (byte) 0);

        // Step 1: Create a zero-key SQLCipher database, then downgrade it to the exact
        // v1.6 (version 30) schema: no pending_media_uploads table, nullable messages.caption.
        AppDatabase seed = Room.databaseBuilder(appContext, AppDatabase.class, "duoshield_db")
                .openHelperFactory(new SupportFactory(new byte[keyLen]))
                .allowMainThreadQueries()
                .build();
        seed.getOpenHelper().getWritableDatabase();
        seed.close();

        File dbFile = appContext.getDatabasePath("duoshield_db");
        SQLiteDatabase rawV30 = SQLiteDatabase.openOrCreateDatabase(
                dbFile.getAbsolutePath(), new byte[keyLen], null);
        try {
            rawV30.execSQL("DROP TABLE IF EXISTS pending_media_uploads");
            rawV30.execSQL("DROP TABLE IF EXISTS messages");
            rawV30.execSQL("CREATE TABLE messages ("
                    + "id TEXT NOT NULL PRIMARY KEY, "
                    + "conversationId TEXT, "
                    + "sender TEXT, "
                    + "text TEXT, "
                    + "timestamp INTEGER NOT NULL, "
                    + "isEncrypted INTEGER NOT NULL, "
                    + "mediaUrl TEXT, "
                    + "mediaType TEXT, "
                    + "delivered INTEGER NOT NULL, "
                    + "seen INTEGER NOT NULL, "
                    + "replyToId TEXT, "
                    + "replyPreview TEXT, "
                    + "expiresAt INTEGER NOT NULL, "
                    + "reaction TEXT, "
                    + "edited INTEGER NOT NULL, "
                    + "starred INTEGER NOT NULL, "
                    + "status TEXT, "
                    + "sigType INTEGER NOT NULL DEFAULT 0, "
                    + "mediaKey TEXT, "
                    + "isDeleted INTEGER NOT NULL DEFAULT 0, "
                    + "forwarded INTEGER NOT NULL DEFAULT 0, "
                    + "caption TEXT DEFAULT '', "
                    + "media_items TEXT, "
                    + "thumb TEXT, "
                    + "chunked INTEGER NOT NULL DEFAULT 0, "
                    + "durationMs INTEGER NOT NULL DEFAULT 0, "
                    + "amplitudes TEXT, "
                    + "reactions TEXT)");
            rawV30.execSQL("INSERT INTO messages ("
                    + "id, conversationId, sender, text, timestamp, isEncrypted, delivered, seen, "
                    + "expiresAt, edited, starred, status, caption) "
                    + "VALUES ('legacy_v16_msg', 'conv_upgrade', 'uid_me', "
                    + "'Survived v1.6 v30->v35 migration', 1700000000000, 0, 1, 1, 0, 0, 0, 'read', NULL)");
            rawV30.execSQL("PRAGMA user_version = 30");
        } finally {
            rawV30.close();
        }

        // Step 2: Open with v1.7.2 AppDatabase.getInstance(): must detect zero-key DB,
        // rekey in-place to the real Keystore passphrase, run MIGRATION_30_31..34_35,
        // pass Room validateMigration(), and preserve the seeded message with caption "".
        AppDatabase upgraded = AppDatabase.getInstance(appContext);
        Message loaded = upgraded.messageDao().getMessageById("legacy_v16_msg");
        assertNotNull("Message must survive v1.6 v30->v35 upgrade", loaded);
        assertEquals("Survived v1.6 v30->v35 migration", loaded.getText());
        assertEquals("read", loaded.getStatus());
        assertEquals("", loaded.getCaption());

        // Step 3: Verify pending_media_uploads DAO works post-migration.
        assertEquals(0, upgraded.pendingMediaUploadDao().count());

        // Step 4: Reopen after closing singleton: must open directly with the real Keystore key.
        AppDatabase.clearInstance();
        AppDatabase reopened = AppDatabase.getInstance(appContext);
        Message reloaded = reopened.messageDao().getMessageById("legacy_v16_msg");
        assertNotNull("Message must remain readable after reopen with real key", reloaded);
        assertEquals("Survived v1.6 v30->v35 migration", reloaded.getText());
    }

    @Test
    public void splashActivity_coldLaunchesCleanly() {
        try (ActivityScenario<SplashActivity> scenario =
                     ActivityScenario.launch(SplashActivity.class)) {
            scenario.onActivity(activity -> assertNotNull(activity.getWindow()));
        }
    }
}
