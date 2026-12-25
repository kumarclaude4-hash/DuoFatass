package com.duoshield.app.security;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Source-wiring regression tests for security helpers whose pure policy tests
 * cannot prove the Android call site actually invokes them.
 *
 * <p>These are JVM tests, not a substitute for later device acceptance. They
 * protect the fail-closed call ordering and shared validator/cache-clear wiring
 * from accidental removal while the app is still under active development.
 */
public class SecurityFindingWiringTest {

    @Test
    public void groupKeyFetchRejectsUntrustedCreatorBeforeDecrypting() throws IOException {
        String source = readProjectFile(
                "app/src/main/java/com/duoshield/app/GroupChatActivity.java");
        String guard = "if (!GroupKeyAuthorizationPolicy.isAuthorizedCreator(creatorUid, sender))";
        int guardAt = source.indexOf(guard);
        int decryptAt = source.indexOf("SignalCipherHelper.decrypt(", guardAt);

        assertTrue("group-key fetch must use the fail-closed creator policy", guardAt >= 0);
        assertTrue("the creator policy must run before encrypted group key decryption",
                decryptAt > guardAt);
    }

    @Test
    public void everyLocalWipePathClearsTheInProcessIdentityDerivationCache() throws IOException {
        String source = readProjectFile(
                "app/src/main/java/com/duoshield/app/util/WipeHelper.java");
        int eraseAt = source.indexOf("public static void eraseLocalData(");
        int clearAt = source.indexOf("SeedPhraseHelper.clearDerivationCache();", eraseAt);
        int nextPublicOperation = source.indexOf("public static void wipeAll(", eraseAt);

        assertTrue("eraseLocalData must exist", eraseAt >= 0);
        assertTrue("the derivation cache must be cleared inside eraseLocalData",
                clearAt > eraseAt && (nextPublicOperation < 0 || clearAt < nextPublicOperation));
    }

    @Test
    public void accountIdIsValidatedAtDeepLinkClipboardAndFirestoreUseBoundaries()
            throws IOException {
        String activity = readProjectFile(
                "app/src/main/java/com/duoshield/app/ui/AddContactActivity.java");
        String contacts = readProjectFile(
                "app/src/main/java/com/duoshield/app/contacts/ContactManager.java");

        assertTrue("deep-link path must pass through the canonical validator",
                activity.contains("AccountIdValidator.canonicalizeOrNull(rawUserId)"));
        assertTrue("clipboard input must pass through the same canonical validator",
                activity.contains("AccountIdValidator.canonicalizeOrNull(text.toString())"));
        assertTrue("the public compatibility pattern must delegate to the shared validator",
                contacts.contains("AccountIdValidator.pattern()"));
        assertTrue("manual/direct callers must be canonicalized before identity lookup",
                contacts.contains("String id = canonicalizeAccountId(partnerId);")
                        && contacts.contains("resolveIdentityWithRetry(myUid, id, callback"));
        assertTrue("the canonicalization method must delegate to AccountIdValidator",
                contacts.contains("return AccountIdValidator.canonicalizeOrNull(raw);"));
    }

    @Test
    public void pinLengthWritersRemoveLegacyMetadataInsteadOfPersistingIt() throws IOException {
        String source = readProjectFile(
                "app/src/main/java/com/duoshield/app/util/PinManager.java");

        int accountSetAt = source.indexOf("public static boolean setPin(Context ctx, String pin)");
        int accountSetEnd = source.indexOf("// ── Wrong-PIN lockout", accountSetAt);
        String accountSetBody = source.substring(accountSetAt, accountSetEnd);
        assertTrue("account PIN writes must pass the UID-scoped plaintext length key to durable cleanup",
                accountSetBody.contains("KEY_LEN_PREFIX + user.getUid()")
                        && accountSetBody.contains("PinHashPersistence.persistSingle(")
                        && accountSetBody.contains("PinHashPersistence.persistPair("));

        int deviceSetAt = source.indexOf("public static boolean setDevicePin(Context ctx, String pin)");
        int deviceSetEnd = source.indexOf("public static int getDevicePinLength", deviceSetAt);
        String deviceSetBody = source.substring(deviceSetAt, deviceSetEnd);
        assertTrue("device PIN writes must pass their dedicated length key to durable cleanup",
                deviceSetBody.contains("KEY_DEVICE_PIN_LEN")
                        && deviceSetBody.contains("PinHashPersistence.persistSingle("));

        String persistence = readProjectFile(
                "app/src/main/java/com/duoshield/app/util/PinHashPersistence.java");
        assertTrue("durable PIN writes must remove legacy keys in the same commit and verify cleanup",
                persistence.contains("for (String key : removalKeys)")
                        && persistence.contains("editor.remove(key)")
                        && persistence.contains("if (!isBlank(key) && preferences.contains(key)) return false;"));
        assertTrue("account PIN length getter must be present",
                source.contains("public static int getPinLength(Context ctx)"));
        assertTrue("device PIN length getter must be present",
                source.contains("public static int getDevicePinLength(Context ctx)"));
        assertTrue("the fixed upper bound is the shared non-disclosing length",
                source.contains("return MAX_PIN_LEN;"));
    }

    @Test
    public void duressCodeSaveReportsSuccessOnlyAfterSecureWrite() throws IOException {
        String source = readProjectFile(
                "app/src/main/java/com/duoshield/app/ui/ManageUnlockCodesActivity.java");
        int saveAt = source.indexOf("boolean saved = DuressManager.setDuressPin(this, codeToSave)");
        int failureAt = source.indexOf("if (!saved)", saveAt);
        int failureMessageAt = source.indexOf("Could not save. Try again.", failureAt);
        int failureReturnAt = source.indexOf("return;", failureMessageAt);
        int successMessageAt = source.indexOf("Toast.makeText(this, \"Code saved.\"", failureReturnAt);
        int finishAt = source.indexOf("finish();", successMessageAt);

        String manager = readProjectFile(
                "app/src/main/java/com/duoshield/app/security/DuressManager.java");
        assertTrue("secondary-code arming must reject an in-memory-only SecurePrefs tier",
                manager.contains("if (!SecurePrefs.getTier().isDurable()) return false;"));
        assertTrue("secondary-code arming must use the synchronous read-back persistence helper",
                manager.contains("DuressPinPersistence.persist("));
        assertTrue("the PBKDF2 salt and hash copies must be cleared after persistence",
                manager.contains("Arrays.fill(salt, (byte) 0)")
                        && manager.contains("Arrays.fill(hash, (byte) 0)"));

        assertTrue("the secure write result must be captured", saveAt >= 0);
        assertTrue("failed writes must take the explicit failure branch", failureAt > saveAt);
        assertTrue("the failure branch must show its generic retry message",
                failureMessageAt > failureAt);
        assertTrue("the failure branch must return before the success path",
                failureReturnAt > failureMessageAt && failureReturnAt < successMessageAt);
        assertTrue("success must be reported only after the failure branch returns",
                successMessageAt > failureReturnAt);
        assertTrue("the screen exits only after a successful save", finishAt > successMessageAt);
        assertTrue("the failure branch must not contain a finish call",
                !source.substring(failureAt, successMessageAt).contains("finish();"));
    }

    @Test
    public void settingsPinChangeUsesAThrottleAndOneGenericFailureOutcome() throws IOException {
        String source = readProjectFile(
                "app/src/main/java/com/duoshield/app/ui/SecurityPrivacySettingsActivity.java");
        int saveAt = source.indexOf("private void doSavePin(String pin)");
        int throttleAt = source.indexOf("PinManager.tryRecordPinChangeAttempt(this)", saveAt);
        int duressAt = source.indexOf("DuressManager.isDuressPinOrPrefixOfIt(this, pin)", saveAt);
        int genericFailureAt = source.indexOf("Couldn't update your PIN. Try again later.", saveAt);
        int successAt = source.indexOf("R.string.settings_pin_set", saveAt);
        int nextMethodAt = source.indexOf("private void promptCurrentPin(", saveAt);

        assertTrue("Settings PIN change must record the attempt first", throttleAt > saveAt);
        assertTrue("the throttle must run before the secondary-code candidate check",
                duressAt > throttleAt);
        assertTrue("all rejected change paths must use one generic message",
                genericFailureAt > duressAt);
        assertTrue("the ordinary success path must remain available", successAt > genericFailureAt);
        assertTrue("the checked method body must be well bounded",
                nextMethodAt > successAt);
        String body = source.substring(saveAt, nextMethodAt);
        assertTrue("the old collision-specific response must be removed",
                !body.contains("That PIN can't be used"));
        assertTrue("the old collision-specific branch must be removed",
                !body.contains("else if (clashWithDuress)"));
    }

    @Test
    public void pinManagerUsesUidScopedDurablePinChangeThrottle() throws IOException {
        String source = readProjectFile(
                "app/src/main/java/com/duoshield/app/util/PinManager.java");
        assertTrue("Settings changes must use the dedicated durable throttle",
                source.contains("PinChangeThrottle.tryRecord("));
        int attemptAt = source.indexOf("public static boolean tryRecordPinChangeAttempt(Context ctx)");
        int prefsAt = source.indexOf("SharedPreferences preferences = SecurePrefs.get(ctx)", attemptAt);
        int throttleAt = source.indexOf("PinChangeThrottle.tryRecord(", prefsAt);
        assertTrue("the PIN throttle must resolve the account preference store first",
                prefsAt > attemptAt);
        assertTrue("the resolved durable storage tier must be supplied to the throttle",
                throttleAt > prefsAt
                        && source.substring(throttleAt, source.indexOf("} catch", throttleAt))
                                .contains("SecurePrefs.getTier()"));
        assertTrue("attempt state must be scoped to the current account",
                source.contains("scopedKey(KEY_PIN_CHANGE_PREFIX)"));
        assertTrue("a throttle storage error must fail closed",
                source.contains("return false;"));
        assertTrue("PIN-change cooldown must use the stable OS boot counter",
                source.contains("Settings.Global.BOOT_COUNT"));
        int legacyBootAt = source.indexOf("private static long bootId()");
        int pinChangeBootAt = source.indexOf("private static long pinChangeBootId(Context ctx)");
        int pinChangeAttemptAt = source.indexOf("public static boolean tryRecordPinChangeAttempt(Context ctx)");
        assertTrue("the legacy wrong-PIN boot-id helper must remain available", legacyBootAt >= 0);
        assertTrue("the stable boot-count helper must follow the legacy helper",
                pinChangeBootAt > legacyBootAt);
        assertTrue("the PIN-change attempt must follow and use its stable boot-count helper",
                pinChangeAttemptAt > pinChangeBootAt
                        && source.substring(pinChangeAttemptAt).contains("pinChangeBootId(ctx)"));

    }

    @Test
    public void firstTimeSetupPinCandidateCheckUsesThrottleAndGenericFailure() throws IOException {
        String source = readProjectFile(
                "app/src/main/java/com/duoshield/app/ui/SetupPinActivity.java");
        int clickAt = source.indexOf("btnContinue.setOnClickListener");
        int workerAt = source.indexOf("bgExecutor.execute(() -> {", clickAt);
        int throttleAt = source.indexOf("PinManager.tryRecordPinChangeAttempt(this)", workerAt);
        int duressAt = source.indexOf("DuressManager.isDuressPinOrPrefixOfIt(this, pin)", throttleAt);
        int setPinAt = source.indexOf("PinManager.setPin(this, pin)", duressAt);
        int failureAt = source.indexOf("Couldn't save your PIN. Try again later.", setPinAt);
        int successAt = source.indexOf("boolean unpaired = getIntent()", failureAt);

        assertTrue("setup must record a candidate attempt inside the worker", throttleAt > workerAt);
        assertTrue("setup must throttle before inspecting the preserved secondary code",
                duressAt > throttleAt);
        assertTrue("setup may write only after an allowed non-colliding candidate", setPinAt > duressAt);
        assertTrue("setup must use a generic failure before routing onward",
                failureAt > setPinAt && successAt > failureAt);
        String body = source.substring(workerAt, successAt);
        assertTrue("setup must not branch on the hidden-code collision result",
                !body.contains("if (clashWithSecondary)"));
        assertTrue("setup must not expose a collision-specific message",
                !body.contains("That PIN can't be used"));
    }

    @Test
    public void forcedPrimaryRotationUsesThrottleAndGenericFailure() throws IOException {
        String source = readProjectFile(
                "app/src/main/java/com/duoshield/app/ui/ForcedPrimaryPinRotationActivity.java");
        int clickAt = source.indexOf("btnContinue.setOnClickListener");
        int workerAt = source.indexOf("bgExecutor.execute(() -> {", clickAt);
        int throttleAt = source.indexOf("PinManager.tryRecordPinChangeAttempt(this)", workerAt);
        int duressAt = source.indexOf("DuressManager.isDuressPinOrPrefixOfIt(this, pin)", throttleAt);
        int setPinAt = source.indexOf("PinManager.setPin(this, pin)", duressAt);
        int failureAt = source.indexOf("Couldn't save your PIN. Try again later.", setPinAt);
        int successAt = source.indexOf("PendingLockStore.setRotationPrimaryDone(this, true)", failureAt);

        assertTrue("forced rotation must record the candidate attempt first", throttleAt > workerAt);
        assertTrue("forced rotation must throttle before inspecting the preserved secondary code",
                duressAt > throttleAt);
        assertTrue("forced rotation may write only after an allowed non-colliding candidate",
                setPinAt > duressAt);
        assertTrue("forced rotation must return through a generic failure before advancing",
                failureAt > setPinAt && successAt > failureAt);
        String body = source.substring(workerAt, successAt);
        assertTrue("forced rotation must not branch on the hidden-code collision result",
                !body.contains("if (clashWithSecondary)"));
        assertTrue("forced rotation must not expose a collision-specific message",
                !body.contains("That PIN can't be used"));
    }

    @Test
    public void primaryAndDevicePinWritesRequireDurableVerifiedPersistence() throws IOException {
        String manager = readProjectFile(
                "app/src/main/java/com/duoshield/app/util/PinManager.java");
        int setAt = manager.indexOf("public static boolean setPin(Context ctx, String pin)");
        int setEnd = manager.indexOf("// ── Wrong-PIN lockout", setAt);
        String setBody = manager.substring(setAt, setEnd);
        assertTrue("primary PIN setup must use a durable single-store or recoverable paired write",
                setBody.contains("PinHashPersistence.persistSingle(")
                        && setBody.contains("PinHashPersistence.persistPair("));
        assertTrue("primary PIN setup must not use an asynchronous apply() write",
                !setBody.contains(".apply()"));
        assertTrue("primary PIN setup must recover a prior split-store transaction first",
                setBody.contains("PinHashPersistence.recoverPair("));

        int deviceSetAt = manager.indexOf("public static boolean setDevicePin(Context ctx, String pin)");
        int deviceSetEnd = manager.indexOf("public static int getDevicePinLength", deviceSetAt);
        String deviceSetBody = manager.substring(deviceSetAt, deviceSetEnd);
        assertTrue("device PIN setup must use the durable read-back helper",
                deviceSetBody.contains("PinHashPersistence.persistSingle("));
        assertTrue("device PIN setup must not report success from apply()",
                !deviceSetBody.contains(".apply()"));

        int promoteAt = manager.indexOf("public static boolean promoteDevicePinToCurrentUser(Context ctx)");
        int promoteEnd = manager.indexOf("public static boolean looksLikePreExistingDevice", promoteAt);
        String promoteBody = manager.substring(promoteAt, promoteEnd);
        assertTrue("device PIN promotion must require verified durable account persistence",
                promoteBody.contains("PinHashPersistence.persistSingle("));

        String persistence = readProjectFile(
                "app/src/main/java/com/duoshield/app/util/PinHashPersistence.java");
        assertTrue("paired writes must stage an account transaction record",
                persistence.contains("ACCOUNT_PENDING_HASH_PREFIX"));
        assertTrue("paired writes must retain a device-side recovery journal",
                persistence.contains("DEVICE_PENDING_TX"));
        assertTrue("paired writes must only activate after durable staging",
                persistence.contains("if (!accountStaged") && persistence.contains("if (!deviceStaged"));
        assertTrue("all reads must be able to recover an interrupted pair",
                manager.contains("private static boolean recoverPinSync(Context ctx)")
                        && manager.contains("PinHashPersistence.recoverPair("));

        String gate = readProjectFile(
                "app/src/main/java/com/duoshield/app/ui/DevicePinGateActivity.java");
        int saveAt = gate.indexOf("boolean saved = PinManager.setDevicePin(getApplicationContext(), pin)");
        int failureAt = gate.indexOf("if (!saved)", saveAt);
        int proceedAt = gate.indexOf("proceedToWelcome();", failureAt);
        assertTrue("device-gate setup must persist off the main thread",
                saveAt >= 0 && gate.contains("bgExecutor.execute(() -> {"));
        assertTrue("device-gate setup must stop instead of advancing after persistence failure",
                failureAt > saveAt && proceedAt > failureAt
                        && gate.substring(failureAt, proceedAt).contains("Couldn't securely save")
                        && gate.contains("btnContinue.setEnabled(false)"));
    }

    @Test
    public void duressTeardownAbortsBeforeSideEffectsWhenDeviceGatePromotionFails()
            throws IOException {
        String duress = readProjectFile(
                "app/src/main/java/com/duoshield/app/security/DuressManager.java");
        int methodAt = duress.indexOf(
                "public static boolean performLogout(Context context, String enteredPin)");
        int promotionGuardAt = duress.indexOf(
                "if (enteredPin == null || enteredPin.isEmpty()", methodAt);
        int promotionAt = duress.indexOf(
                "PinManager.setDevicePin(context, enteredPin)", promotionGuardAt);
        int failedReturnAt = duress.indexOf("return false;", promotionGuardAt);
        int clearAttemptsAt = duress.indexOf(
                "PinManager.clearFailedAttempts(context)", promotionAt);
        int unregisterAt = duress.indexOf("FcmUnregisterWorker.enqueue(appCtx)", methodAt);
        int lockIntentAt = duress.indexOf("PendingLockStore.recordLockIntent", unregisterAt);
        int disarmAt = duress.indexOf("clearDuressPin(context);", clearAttemptsAt);

        assertTrue("the boolean teardown operation must reject a missing recovery PIN",
                methodAt >= 0 && promotionGuardAt > methodAt);
        assertTrue("the device gate must be durably written before teardown side effects",
                promotionAt > promotionGuardAt && failedReturnAt > promotionAt
                        && failedReturnAt < unregisterAt);
        assertTrue("failed-attempt state must clear only after a confirmed device-gate write",
                clearAttemptsAt > promotionAt && clearAttemptsAt < unregisterAt);
        assertTrue("the secondary slot is disarmed only after successful promotion and before lock-intent recording",
                disarmAt > clearAttemptsAt && disarmAt < lockIntentAt);
        assertTrue("the compatibility overload cannot bypass the recovery-PIN requirement",
                duress.contains("public static boolean performLogout(Context context)"));
    }

    private static String readProjectFile(String relativePath) throws IOException {
        File dir = new File(".").getAbsoluteFile();
        for (int i = 0; i < 8 && dir != null; i++) {
            File candidate = new File(dir, relativePath);
            if (candidate.isFile()) {
                return new String(Files.readAllBytes(candidate.toPath()), StandardCharsets.UTF_8);
            }
            dir = dir.getParentFile();
        }
        throw new IOException("Could not locate " + relativePath
                + " from " + new File(".").getAbsolutePath());
    }

    @Test
    public void duressRecoveryPinIsPersistedOffMainThreadBeforeAnyWipeSideEffect()
            throws IOException {
        String lockScreen = readProjectFile(
                "app/src/main/java/com/duoshield/app/LockScreenActivity.java");
        int workerAt = lockScreen.indexOf("new Thread(() -> {");
        int wipeAt = lockScreen.indexOf("boolean wipe = duress && !real", workerAt);
        int logoutAt = lockScreen.indexOf("DuressManager.performLogout(this, entered)", wipeAt);
        int uiAt = lockScreen.indexOf("runOnUiThread(() -> {", wipeAt);

        assertTrue("duress classification must remain inside the PIN verification worker",
                workerAt >= 0 && wipeAt > workerAt);
        assertTrue("duress teardown must run before returning to the UI thread",
                logoutAt > wipeAt && uiAt > logoutAt);
        assertTrue("a failed durable promotion must leave the lock screen usable",
                lockScreen.contains("if (!teardownAccepted &&")
                        && lockScreen.contains("setInputEnabled(true)")
                        && lockScreen.contains("Unable to continue. Try again."));

        String manager = readProjectFile(
                "app/src/main/java/com/duoshield/app/security/DuressManager.java");
        int methodAt = manager.indexOf(
                "public static boolean performLogout(Context context, String enteredPin)");
        int promotionGuardAt = manager.indexOf("if (enteredPin == null || enteredPin.isEmpty()", methodAt);
        int promotionAt = manager.indexOf("PinManager.setDevicePin(context, enteredPin)", promotionGuardAt);
        int failedReturnAt = manager.indexOf("return false;", promotionGuardAt);
        int clearAttemptsAt = manager.indexOf("PinManager.clearFailedAttempts(context)", promotionAt);
        int unregisterAt = manager.indexOf("FcmUnregisterWorker.enqueue(appCtx)", methodAt);
        int lockIntentAt = manager.indexOf("PendingLockStore.recordLockIntent", unregisterAt);
        assertTrue("duress teardown must reject a missing plaintext recovery PIN", promotionGuardAt > methodAt);
        assertTrue("the device gate must be durably promoted before teardown proceeds",
                promotionAt > promotionGuardAt && failedReturnAt > promotionAt
                        && failedReturnAt < unregisterAt);
        assertTrue("failed-attempt state must clear only after successful promotion",
                clearAttemptsAt > promotionAt && clearAttemptsAt < unregisterAt);
        assertTrue("worker/lock-intent side effects must follow confirmed promotion",
                unregisterAt > clearAttemptsAt && lockIntentAt > unregisterAt);
        assertTrue("the compatibility overload must not bypass the promotion requirement",
                manager.contains("public static boolean performLogout(Context context)"));
    }

    @Test
    public void restoreTimeDevicePinPromotionRunsOffMainThreadAndRequiresSuccess()
            throws IOException {
        String source = readProjectFile(
                "app/src/main/java/com/duoshield/app/ui/SeedPhraseDisplayActivity.java");
        int keyGenerationAt = source.indexOf("SignalKeyManager.generateFromSeedDerivedKey(");
        int workerAt = source.indexOf("new Thread(() -> {", keyGenerationAt);
        int hasDeviceAt = source.indexOf("PinManager.hasDevicePinSet(appContext)", workerAt);
        int promoteAt = source.indexOf("PinManager.promoteDevicePinToCurrentUser(appContext)", hasDeviceAt);
        int uiAt = source.indexOf("runOnUiThread(() -> {", promoteAt);
        int successfulRouteAt = source.indexOf("if (pinPromotionConfirmed)", uiAt);
        int setupRouteAt = source.indexOf("new Intent(this, SetupPinActivity.class)", successfulRouteAt);

        assertTrue("restore-time device PIN inspection must run off the main thread",
                keyGenerationAt >= 0 && workerAt > keyGenerationAt
                        && hasDeviceAt > workerAt && promoteAt > hasDeviceAt);
        assertTrue("account routing must return to the main thread after persistence completes",
                uiAt > promoteAt && successfulRouteAt > uiAt);
        assertTrue("the existing device PIN may skip setup only after confirmed promotion",
                successfulRouteAt > uiAt && setupRouteAt > successfulRouteAt);
        assertTrue("restore must not invoke synchronous promotion on the UI thread",
                !source.contains("PinManager.promoteDevicePinToCurrentUser(this)"));
    }

    @Test
    public void auditRegressionInvariantsHoldAcrossDatabaseCallTurnStorageAndPinLockout()
            throws IOException {
        String db = readProjectFile("app/src/main/java/com/duoshield/app/db/AppDatabase.java");
        assertTrue("AppDatabase must check SQLite plaintext header before deleting an unopenable DB",
                db.contains("SQLite format 3"));
        assertTrue("AppDatabase must create secondary indices on fresh install",
                db.contains("createSecondaryIndices(db)"));
        int factoryAt = db.indexOf("new SupportFactory(passphrase)");
        int openAt = db.indexOf("getWritableDatabase()", factoryAt);
        int fillAt = db.indexOf("Arrays.fill(passphrase, (byte) 0)", factoryAt);
        assertTrue("AppDatabase must not zero SQLCipher passphrase before getWritableDatabase()",
                factoryAt >= 0 && openAt > factoryAt && (fillAt < 0 || fillAt > openAt));

        String msg = readProjectFile("app/src/main/java/com/duoshield/app/models/Message.java");
        assertTrue("Message.caption must be @NonNull to match MIGRATION_21_22",
                msg.contains("@androidx.annotation.NonNull") || msg.contains("@NonNull"));

        String callSession = readProjectFile("app/src/main/java/com/duoshield/app/call/CallSession.java");
        assertTrue("CallSession must track focusMuted separately from user muted",
                callSession.contains("private volatile boolean focusMuted;")
                        && callSession.contains("return muted || focusMuted;")
                        && callSession.contains("setMuted(!isMuted());"));

        String turn = readProjectFile("app/src/main/java/com/duoshield/app/call/TurnCredentialFetcher.java");
        assertTrue("TurnCredentialFetcher must reject empty urls arrays",
                turn.contains("if (urlsArr.length() == 0)"));
        assertTrue("TurnCredentialFetcher must force-refresh Firebase ID token on 401/403",
                turn.contains("user.getIdToken(/* forceRefresh= */ true)"));

        String b2 = readProjectFile("app/src/main/java/com/duoshield/app/util/B2StorageHelper.java");
        int loadMediaAt = b2.indexOf("public static void loadMedia(Context ctx");
        int dlAt = b2.indexOf("byte[] raw = downloadFile(b2Path);", loadMediaAt);
        int removeAt = b2.indexOf("IN_FLIGHT.remove(b2Path);", loadMediaAt);
        assertTrue("B2StorageHelper.loadMedia must remove IN_FLIGHT entry after download completes",
                loadMediaAt >= 0 && dlAt > loadMediaAt && removeAt > dlAt);
        assertTrue("B2StorageHelper must bound CAP_TOKEN_CACHE and expose clearMemoryCaches()",
                b2.contains("CAP_TOKEN_CACHE_MAX") && b2.contains("public static void clearMemoryCaches()"));

        String wipe = readProjectFile("app/src/main/java/com/duoshield/app/util/WipeHelper.java");
        assertTrue("WipeHelper must clear in-memory B2 and link-preview caches on wipe",
                wipe.contains("B2StorageHelper.clearMemoryCaches()")
                        && wipe.contains("LinkPreviewFetcher.clearCache()"));

        for (String pinActivity : new String[] {
                "app/src/main/java/com/duoshield/app/ui/ForcedDuressRotationActivity.java",
                "app/src/main/java/com/duoshield/app/ui/ManageUnlockCodesActivity.java"
        }) {
            String act = readProjectFile(pinActivity);
            assertTrue(pinActivity + " must enforce PinManager lockout",
                    act.contains("PinManager.getLockoutRemainingMs(this)")
                            && act.contains("PinManager.recordFailedAttempt(this)")
                            && act.contains("PinManager.clearFailedAttempts(this)"));
        }
    }

    @Test
    public void backgroundMediaUploadUsesCiphertextStagingRoomV31AndOutboxHandoff() throws IOException {
        String db = readProjectFile("app/src/main/java/com/duoshield/app/db/AppDatabase.java");
        assertTrue("AppDatabase must register PendingMediaUpload at version 35 with MIGRATION_30_31..34_35",
                db.contains("PendingMediaUpload.class")
                        && db.contains("version = 35")
                        && db.contains("MIGRATION_30_31")
                        && db.contains("MIGRATION_31_32")
                        && db.contains("MIGRATION_32_33")
                        && db.contains("MIGRATION_33_34")
                        && db.contains("MIGRATION_34_35")
                        && db.contains("index_pending_media_uploads_nextAttemptAt"));

        String worker = readProjectFile("app/src/main/java/com/duoshield/app/util/MediaUploadWorker.java");
        int outboxInsertAt = worker.indexOf("database.outboxDao().insert(queued);");
        int pendingDeleteAt = worker.indexOf("database.pendingMediaUploadDao().delete(job.id);", outboxInsertAt);
        assertTrue("MediaUploadWorker must enforce active account ownership and staged file validation",
                worker.contains("!activeUid.equals(job.senderUid)")
                        && worker.contains("MediaUploadPolicy.isValidStagedEncFile(stagingDir, encFile)")
                        && worker.contains("SealedMediaEnvelope.encode(job.mediaKey, job.caption, null)")
                        && worker.contains("SignalCipherHelper.encrypt(appCtx, job.partnerUid, envelope)"));
        assertTrue("MediaUploadWorker must insert OutboxMessage before deleting PendingMediaUpload row",
                outboxInsertAt >= 0 && pendingDeleteAt > outboxInsertAt);

        String chat = readProjectFile("app/src/main/java/com/duoshield/app/ChatMediaActivity.java");
        assertTrue("ChatMediaActivity must stage ciphertext and enqueue MediaUploadWorker",
                chat.contains("PendingMediaUpload pending = new PendingMediaUpload(")
                        && chat.contains("MediaUploadWorker.enqueueNow(appCtx)")
                        && chat.contains("observeMediaUploads();"));

        String wipe = readProjectFile("app/src/main/java/com/duoshield/app/util/WipeHelper.java");
        assertTrue("WipeHelper must cancel MediaUploadWorker on wipe",
                wipe.contains("wm.cancelUniqueWork(MediaUploadWorker.UNIQUE_WORK)"));

        String cleaner = readProjectFile("app/src/main/java/com/duoshield/app/util/TempFileCleaner.java");
        assertTrue("TempFileCleaner must sweep orphaned staged ciphertext files",
                cleaner.contains("MediaUploadWorker.STAGING_DIR_NAME"));

        assertTrue("MediaUploadWorker must propagate voice waveform and duration metadata",
                worker.contains("queued.setVoiceMetadata(job.waveformJson, job.durationMs)")
                        && worker.contains("doc.put(\"amplitudes\", amplitudes)"));
        assertTrue("ChatMediaActivity voice and document uploads must use MediaUploadWorker",
                chat.contains("queued.setVoiceMetadata(waveformJson, durationMs)")
                        && chat.contains("\"file\", \"application/octet-stream\", objectKey, stagedEnc.getAbsolutePath()"));

        String app = readProjectFile("app/src/main/java/com/duoshield/app/DuoShieldApp.java");
        assertTrue("DuoShieldApp startup must resume pending media uploads and outbox messages",
                app.contains("MediaUploadWorker.enqueueIfPending(getApplicationContext())")
                        && app.contains("MessageOutboxWorker.enqueue(getApplicationContext())"));

        assertTrue("MediaUploadWorker must seal group media uploads via GroupCipherHelper",
                worker.contains("if (job.isGroup)")
                        && worker.contains("GroupCipherHelper.encrypt(envelope, g.groupKey, aad)"));
        assertTrue("MediaUploadWorker must checkpoint resumable multipart uploads in Room",
                worker.contains("B2StorageHelper.uploadFileFromDiskResumable(")
                        && worker.contains(".updateMultipartCheckpoint(job.id, uploadId, partsJson)"));

        String groupChat = readProjectFile("app/src/main/java/com/duoshield/app/GroupChatActivity.java");
        assertTrue("GroupChatActivity must stage ciphertext and enqueue MediaUploadWorker",
                groupChat.contains("pending.isGroup = true;")
                        && groupChat.contains("MediaUploadWorker.enqueueNow(appCtx)")
                        && groupChat.contains("observeGroupMediaUploads();"));
    }

    @Test
    public void chatMediaActivityEnforcesLiveSafetyNumberListenerAndSendGuard() throws IOException {
        String chat = readProjectFile("app/src/main/java/com/duoshield/app/ChatMediaActivity.java");
        assertTrue("ChatMediaActivity must register and unregister safetyNumberPrefsListener",
                chat.contains("registerOnSharedPreferenceChangeListener(safetyNumberPrefsListener)")
                        && chat.contains("unregisterOnSharedPreferenceChangeListener(safetyNumberPrefsListener)")
                        && chat.contains("VerificationStore.isSafetyNumberKey(key, partnerUid)"));
        assertTrue("ChatMediaActivity must gate outgoing sends via SafetyNumberSendPolicy",
                chat.contains("guardSendForSafetyNumber(")
                        && chat.contains("SafetyNumberSendPolicy.evaluate("));
    }

    @Test
    public void streamingDownloadsSupportResumableHttpRangeAndCleanup() throws IOException {
        String b2 = readProjectFile("app/src/main/java/com/duoshield/app/util/B2StorageHelper.java");
        assertTrue("B2StorageHelper must evaluate streaming download responses via DownloadResumePolicy",
                b2.contains("DownloadResumePolicy.formatRangeHeader(")
                        && b2.contains("DownloadResumePolicy.evaluateResponse(")
                        && b2.contains("DownloadResumePolicy.isCompleteDownload(")
                        && b2.contains("PARTIAL_DOWNLOAD_LOCKS"));
        String cleaner = readProjectFile("app/src/main/java/com/duoshield/app/util/TempFileCleaner.java");
        assertTrue("TempFileCleaner must sweep stale resumable partial download files",
                cleaner.contains("DownloadResumePolicy.PARTIAL_PREFIX")
                        && cleaner.contains("DownloadResumePolicy.PARTIAL_SUFFIX"));
    }

    @Test
    public void conversationListSurfacesLiveSafetyNumberWarningBadges() throws IOException {
        String list = readProjectFile("app/src/main/java/com/duoshield/app/ConversationListActivity.java");
        assertTrue("ConversationListActivity must observe safety-number prefs and update adapter badges",
                list.contains("registerOnSharedPreferenceChangeListener(safetyNumberPrefsListener)")
                        && list.contains("unregisterOnSharedPreferenceChangeListener(safetyNumberPrefsListener)")
                        && list.contains("VerificationStore.isAnySafetyNumberKey(key)")
                        && list.contains("adapter.updateSafetyStates("));
        String adapter = readProjectFile("app/src/main/java/com/duoshield/app/ui/ConversationAdapter.java");
        assertTrue("ConversationAdapter must bind tv_safety_badge from SafetyNumberSendPolicy.BadgeState",
                adapter.contains("R.id.tv_safety_badge")
                        && adapter.contains("SafetyNumberSendPolicy.BadgeState.QR_MISMATCH")
                        && adapter.contains("SafetyNumberSendPolicy.BadgeState.KEY_CHANGED"));
    }

    @Test
    public void multiItemAlbumsRouteThroughResumableMediaUploadWorker() throws IOException {
        String db = readProjectFile("app/src/main/java/com/duoshield/app/db/AppDatabase.java");
        assertTrue("AppDatabase must include MIGRATION_34_35 for albumItemsJson",
                db.contains("MIGRATION_34_35")
                        && db.contains("ADD COLUMN albumItemsJson TEXT"));
        String worker = readProjectFile("app/src/main/java/com/duoshield/app/util/MediaUploadWorker.java");
        assertTrue("MediaUploadWorker must checkpoint and commit resumable album jobs",
                worker.contains("processAlbumJob(")
                        && worker.contains(".updateAlbumItemsJson(job.id, updatedJson)")
                        && worker.contains("AlbumUploadManifest.toWireMediaItemsJson(items)"));
        String outbox = readProjectFile("app/src/main/java/com/duoshield/app/util/MessageOutboxWorker.java");
        assertTrue("MessageOutboxWorker must preserve mediaType=album for outbox album commits",
                outbox.contains("else if (\"album\".equals(messageType))"));
        String chat = readProjectFile("app/src/main/java/com/duoshield/app/ChatMediaActivity.java");
        assertTrue("ChatMediaActivity albums must stage ciphertext and enqueue MediaUploadWorker",
                chat.contains("pending.albumItemsJson = com.duoshield.app.util.AlbumUploadManifest.encode(stagedItems)")
                        && chat.contains(".resetForRetry(retryId,"));
        String grp = readProjectFile("app/src/main/java/com/duoshield/app/GroupChatActivity.java");
        assertTrue("GroupChatActivity albums must stage ciphertext and enqueue MediaUploadWorker",
                grp.contains("pending.albumItemsJson = com.duoshield.app.util.AlbumUploadManifest.encode(stagedItems)"));
    }

    @Test
    public void wifiIncomingMediaPrefetchUsesInMemoryCacheAndPolicyGate() throws IOException {
        String b2 = readProjectFile("app/src/main/java/com/duoshield/app/util/B2StorageHelper.java");
        assertTrue("B2StorageHelper prefetch must stay in-memory and share IN_FLIGHT dedup",
                b2.contains("prefetchMediaIfEligible(")
                        && b2.contains("NET_CAPABILITY_NOT_METERED")
                        && b2.contains("cachePut(b2Path, plain)"));
        String chat = readProjectFile("app/src/main/java/com/duoshield/app/ChatMediaActivity.java");
        assertTrue("ChatMediaActivity must gate incoming prefetch via MediaPrefetchPolicy",
                chat.contains("MediaPrefetchPolicy.shouldPrefetch(")
                        && chat.contains("B2StorageHelper.prefetchMediaIfEligible("));
        String grp = readProjectFile("app/src/main/java/com/duoshield/app/GroupChatActivity.java");
        assertTrue("GroupChatActivity must gate incoming prefetch via MediaPrefetchPolicy",
                grp.contains("MediaPrefetchPolicy.shouldPrefetch(")
                        && grp.contains("B2StorageHelper.prefetchMediaIfEligible("));
        assertTrue("Legacy foreground upload paths must remain purged from chat activities",
                !chat.contains("uploadAlbumItemWithRetry(")
                        && !chat.contains("sendAlbumMessage(")
                        && !grp.contains("uploadGroupMediaWithRetry(")
                        && !grp.contains("sendGroupAlbumMessage("));
    }

    @Test
    public void backgroundSendPathsEnforceSafetyNumberAndAppLockPolicy() throws IOException {
        String reply = readProjectFile("app/src/main/java/com/duoshield/app/notifications/MessageReplyReceiver.java");
        assertTrue("MessageReplyReceiver must enforce SafetyNumberSendPolicy and AppLockManager",
                reply.contains("SafetyNumberSendPolicy.evaluateBackgroundSend(")
                        && reply.contains("AppLockManager.shouldLock(context)")
                        && reply.contains("VerificationStore.isMismatch(context, partnerUid)"));
        String fwd = readProjectFile("app/src/main/java/com/duoshield/app/util/ForwardMessageHelper.java");
        assertTrue("ForwardMessageHelper must enforce SafetyNumberSendPolicy before forwarding",
                fwd.contains("SafetyNumberSendPolicy.evaluateBackgroundSend("));
        String mb = readProjectFile("app/src/main/java/com/duoshield/app/util/MessageBuilder.java");
        assertTrue("MessageBuilder must enforce SafetyNumberSendPolicy as defense in depth",
                mb.contains("SafetyNumberSendPolicy.evaluateBackgroundSend("));
        String styler = readProjectFile("app/src/main/java/com/duoshield/app/notifications/NotificationStyler.java");
        assertTrue("NotificationStyler must suppress inline reply action when App Lock or safety-number alert is active",
                styler.contains("SafetyNumberSendPolicy.evaluateBackgroundSend(")
                        && styler.contains("if (allowInlineReply)"));
        String chat = readProjectFile("app/src/main/java/com/duoshield/app/ChatMediaActivity.java");
        String contact = readProjectFile("app/src/main/java/com/duoshield/app/ui/ContactDetailActivity.java");
        String history = readProjectFile("app/src/main/java/com/duoshield/app/call/CallHistoryActivity.java");
        assertTrue("All outgoing call entry points must enforce SafetyNumberCallGuard",
                chat.contains("SafetyNumberCallGuard.guardOutgoingCall(")
                        && contact.contains("SafetyNumberCallGuard.guardOutgoingCall(")
                        && history.contains("SafetyNumberCallGuard.guardOutgoingCall("));
        String incoming = readProjectFile("app/src/main/java/com/duoshield/app/call/IncomingCallActivity.java");
        assertTrue("IncomingCallActivity must surface safety-number warning banner on key change or QR mismatch",
                incoming.contains("R.id.tvIncomingSafetyWarning")
                        && incoming.contains("SafetyNumberSendPolicy.evaluateBadge("));
        String callAct = readProjectFile("app/src/main/java/com/duoshield/app/call/CallActivity.java");
        assertTrue("CallActivity must surface live safety-number warning banner on key change or QR mismatch",
                callAct.contains("R.id.tvCallSafetyWarning")
                        && callAct.contains("SafetyNumberSendPolicy.evaluateBadge(")
                        && callAct.contains("VerificationStore.isSafetyNumberKey("));
        String inCallChat = readProjectFile("app/src/main/java/com/duoshield/app/call/InCallChatActivity.java");
        assertTrue("InCallChatActivity must surface live safety-number banner and guard sends",
                inCallChat.contains("R.id.tvInCallSafetyWarning")
                        && inCallChat.contains("SafetyNumberSendPolicy.evaluateBadge(")
                        && inCallChat.contains("SafetyNumberSendPolicy.evaluate("));
        String contactBak = readProjectFile("app/src/main/java/com/duoshield/app/util/ContactBackupHelper.java");
        assertTrue("ContactBackupHelper must encrypt local contact backups and never write plaintext KEY_DATA",
                contactBak.contains("encryptContactsPayload(")
                        && contactBak.contains(".putString(KEY_DATA_ENC, enc)")
                        && !contactBak.contains(".putString(KEY_DATA,"));
    }
}
