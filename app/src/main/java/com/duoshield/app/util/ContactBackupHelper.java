package com.duoshield.app.util;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import com.duoshield.app.crypto.BackupCryptoHelper;
import com.duoshield.app.db.AppDatabase;
import com.duoshield.app.models.Contact;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * Backs up and restores the contacts table to a SEPARATE SharedPreferences file
 * ({@code "duoshield_contacts_bak"}) that is NOT cleared during a voluntary Wipe &amp; Exit.
 *
 * <p>All new backups are AES-256-GCM encrypted (with owner-UID-bound AAD) using the
 * deterministic per-user backup key from {@link BackupCryptoHelper} so the local social
 * graph is never written to unencrypted preferences on disk. If no backup key is available,
 * {@link #backup} fails closed instead of writing plaintext.
 *
 * <p>Usage contract:
 * <ul>
 *   <li>{@link #backup} — called by {@link WipeHelper} BEFORE wiping Room DB and SecurePrefs.
 *       Must run on a background thread (Room reads).</li>
 *   <li>{@link #restoreIfNeeded} — called by ConversationListActivity after sign-in.
 *       Decrypts and inserts contacts back into Room if the stored owner UID matches the
 *       current Firebase UID. Must run on a background thread.</li>
 *   <li>{@link #clearBackup} — called by {@link com.duoshield.app.security.DuressManager}
 *       during duress logout to prevent recovery after a security wipe.</li>
 * </ul>
 */
public class ContactBackupHelper {

    private static final String TAG          = "ContactBackupHelper";
    private static final String PREFS_NAME   = "duoshield_contacts_bak";
    private static final String KEY_OWNER    = "owner_uid";
    private static final String KEY_DATA     = "contacts_json"; // legacy plaintext (read-once migration only)
    private static final String KEY_DATA_ENC = "contacts_enc";

    private ContactBackupHelper() {}

    private static byte[] buildContactsAad(String ownerUid) {
        return ("contacts_bak:" + (ownerUid == null ? "" : ownerUid))
                .getBytes(StandardCharsets.UTF_8);
    }

    /** Encrypts contact backup JSON bound to {@code ownerUid}. Public/package-accessible for unit testing. */
    public static String encryptContactsPayload(byte[] key, String ownerUid, String json) throws Exception {
        return BackupCryptoHelper.encryptCompressed(key, json, buildContactsAad(ownerUid));
    }

    /** Decrypts contact backup payload bound to {@code ownerUid}. Public/package-accessible for unit testing. */
    public static String decryptContactsPayload(byte[] key, String ownerUid, String blob) throws Exception {
        return BackupCryptoHelper.decryptCompressed(key, blob, buildContactsAad(ownerUid));
    }

    /**
     * Encrypts all contacts with the deterministic per-user backup key and writes the
     * ciphertext to the backup prefs file. Fails closed (writes nothing) if no backup key
     * is available so plaintext contacts are never persisted to unencrypted preferences.
     * Must be called on a background thread.
     */
    public static void backup(Context ctx, String ownerUid, List<Contact> contacts) {
        if (ctx == null || ownerUid == null || contacts == null || contacts.isEmpty()) return;
        byte[] key = BackupCryptoHelper.getStoredKey(ctx);
        if (key == null) {
            Log.w(TAG, "backup(): no backup key available — skipping local contact backup to avoid plaintext");
            return;
        }
        try {
            JSONArray arr = new JSONArray();
            for (Contact c : contacts) {
                JSONObject o = new JSONObject();
                o.put("uid",            c.uid);
                o.put("displayName",    c.displayName    != null ? c.displayName    : "");
                o.put("conversationId", c.conversationId != null ? c.conversationId : "");
                o.put("avatarUrl",      c.avatarUrl      != null ? c.avatarUrl      : "");
                arr.put(o);
            }
            String enc = encryptContactsPayload(key, ownerUid, arr.toString());
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
               .edit()
               .putString(KEY_OWNER, ownerUid)
               .putString(KEY_DATA_ENC, enc)
               .remove(KEY_DATA)
               .commit();
            Log.d(TAG, "Backed up " + contacts.size() + " contacts (encrypted).");
        } catch (Exception e) {
            Log.e(TAG, "backup() failed" + " (" + com.duoshield.app.util.LogRedact.error(e) + ")");
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    /**
     * If a backup exists for {@code myUid}, decrypts and inserts all backed-up contacts
     * into the Room DB and clears the backup file. No-op if backup is absent or belongs
     * to a different user.
     * Must be called on a background thread.
     */
    public static void restoreIfNeeded(Context ctx, String myUid) {
        if (ctx == null || myUid == null) return;
        SharedPreferences bak = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String ownerUid = bak.getString(KEY_OWNER, null);
        if (ownerUid == null || !ownerUid.equals(myUid)) return;

        String encBlob    = bak.getString(KEY_DATA_ENC, null);
        String legacyJson = bak.getString(KEY_DATA, null);
        if (encBlob == null && legacyJson == null) return;

        String json;
        if (encBlob != null) {
            byte[] key = BackupCryptoHelper.getStoredKey(ctx);
            if (key == null) return; // keep encrypted backup until seed-phrase restore derives key
            try {
                json = decryptContactsPayload(key, myUid, encBlob);
            } catch (Exception e) {
                Log.e(TAG, "restoreIfNeeded(): decrypt failed" + " (" + com.duoshield.app.util.LogRedact.error(e) + ")");
                return;
            } finally {
                Arrays.fill(key, (byte) 0);
            }
        } else {
            json = legacyJson;
        }

        try {
            JSONArray arr = new JSONArray(json);
            AppDatabase db = AppDatabase.getInstance(ctx);
            int restored = 0;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                Contact c = new Contact(
                        o.getString("uid"),
                        o.optString("displayName", ""),
                        o.optString("conversationId", ""));
                String av = o.optString("avatarUrl", "");
                if (!av.isEmpty()) c.avatarUrl = av;
                db.contactDao().insert(c);
                restored++;
            }
            bak.edit().clear().commit();
            Log.d(TAG, "Restored " + restored + " contacts from backup.");
        } catch (Exception e) {
            Log.e(TAG, "restoreIfNeeded() failed" + " (" + com.duoshield.app.util.LogRedact.error(e) + ")");
        }
    }

    /**
     * Wipes the backup file. Called by {@link com.duoshield.app.security.DuressManager}
     * so that a duress-triggered wipe cannot be recovered by a subsequent sign-in.
     */
    public static void clearBackup(Context ctx) {
        if (ctx == null) return;
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
           .edit().clear().commit();
    }
}
