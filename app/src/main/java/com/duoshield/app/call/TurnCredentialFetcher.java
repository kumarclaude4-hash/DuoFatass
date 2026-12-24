package com.duoshield.app.call;

import android.util.Log;

import com.duoshield.app.BuildConfig;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Fetches fresh Cloudflare TURN credentials from the push server's
 * {@code POST /turnCredentials} endpoint and stores them in
 * {@link TurnCredentialCache}.
 *
 * <p>Designed for SIM / CGNAT users: since all calls are forced through TURN
 * relay ({@code IceTransportsType.RELAY}), having valid credentials before ICE
 * starts is mandatory — not optional.  This class therefore retries failed
 * network attempts before giving up.
 *
 * <p>Call {@link #prefetch} early (e.g., in {@code CallActivity.onCreate}) so
 * credentials are ready before {@link CallManager#startCall} /
 * {@link CallManager#acceptCall} fires.  Subsequent calls within the 1-hour
 * TTL are no-ops.
 */
public class TurnCredentialFetcher {

    private static final String TAG  = "TurnCredFetcher";
    private static final MediaType JSON_TYPE =
            MediaType.get("application/json; charset=utf-8");

    /**
     * How many times to attempt the credential fetch before giving up.
     * SIM networks can have transient 2-3 s connectivity blips; 3 attempts
     * with a 2-second gap between each covers the majority of those cases.
     */
    private static final int  MAX_RETRIES       = 3;
    private static final long RETRY_DELAY_MS    = 2_000L;

    private static final OkHttpClient CLIENT = com.duoshield.app.util.CertificatePinnerHelper.applyIfConfigured(
            new OkHttpClient.Builder()
            .connectionSpecs(java.util.Collections.singletonList(okhttp3.ConnectionSpec.MODERN_TLS)))
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build();

    public interface Callback {
        void onResult(boolean success);
    }

    /** Fire-and-forget prefetch; no callback. */
    public static void prefetch() {
        prefetch(null);
    }

    /**
     * Fetches TURN credentials if the cache is empty or expired.
     * Retries up to {@link #MAX_RETRIES} times on failure.
     * Calls {@code callback.onResult(true/false)} on a background thread.
     */
    public static void prefetch(Callback callback) {
        if (TurnCredentialCache.get().isValid()) {
            if (callback != null) callback.onResult(true);
            return;
        }

        FirebaseUser user = FirebaseAuth.getInstance().getCurrentUser();
        if (user == null) {
            Log.w(TAG, "No signed-in user — skipping TURN credential fetch");
            if (callback != null) callback.onResult(false);
            return;
        }

        // getIdToken runs on the main thread; the retry loop moves to a bg thread.
        user.getIdToken(/* forceRefresh= */ false)
            .addOnSuccessListener(result -> {
                String idToken = result.getToken();
                if (idToken == null) {
                    Log.w(TAG, "getIdToken returned null");
                    if (callback != null) callback.onResult(false);
                    return;
                }
                new Thread(() -> doFetchWithRetry(user, idToken, MAX_RETRIES, false, callback),
                        "turn-cred-fetch").start();
            })
            .addOnFailureListener(e -> {
                Log.w(TAG, "getIdToken failed: " + com.duoshield.app.util.LogRedact.error(e));
                if (callback != null) callback.onResult(false);
            });
    }

    // ── Network call with retry (runs on background thread) ──────────────────

    /**
     * Attempts the credential fetch; if it fails and {@code retriesLeft > 0},
     * sleeps {@link #RETRY_DELAY_MS} then recurses.  Critical for SIM users
     * whose data radio may take 1-2 s to wake from sleep (3GPP RRC idle→active).
     */
    private static final int FETCH_OK = 1;
    private static final int FETCH_AUTH_ERROR = 2;
    private static final int FETCH_FAILED = 0;

    private static void doFetchWithRetry(FirebaseUser user, String idToken, int retriesLeft,
                                         boolean tokenRefreshed, Callback callback) {
        int status = doFetch(idToken);
        if (status == FETCH_OK) {
            if (callback != null) callback.onResult(true);
            return;
        }
        if (status == FETCH_AUTH_ERROR && !tokenRefreshed && user != null) {
            try {
                com.google.firebase.auth.GetTokenResult fresh =
                        com.google.android.gms.tasks.Tasks.await(
                                user.getIdToken(/* forceRefresh= */ true), 8, TimeUnit.SECONDS);
                String freshToken = fresh != null ? fresh.getToken() : null;
                if (freshToken != null && !freshToken.isEmpty()) {
                    doFetchWithRetry(user, freshToken, retriesLeft, true, callback);
                    return;
                }
            } catch (Exception e) {
                Log.w(TAG, "Forced ID token refresh for TURN failed: "
                        + com.duoshield.app.util.LogRedact.error(e));
            }
        }
        if (retriesLeft > 0) {
            Log.w(TAG, "TURN fetch failed — retrying in " + RETRY_DELAY_MS
                    + " ms (" + retriesLeft + " attempt(s) left)");
            try {
                Thread.sleep(RETRY_DELAY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (callback != null) callback.onResult(false);
                return;
            }
            doFetchWithRetry(user, idToken, retriesLeft - 1, tokenRefreshed, callback);
        } else {
            Log.e(TAG, "TURN credential fetch failed after " + MAX_RETRIES + " attempts");
            if (callback != null) callback.onResult(false);
        }
    }

    /**
     * Executes one HTTP attempt. Returns {@link #FETCH_OK} on success (credentials
     * stored in cache), {@link #FETCH_AUTH_ERROR} on 401/403, or {@link #FETCH_FAILED}.
     */
    private static int doFetch(String idToken) {
        String baseUrl = BuildConfig.PUSH_SERVER_URL;
        if (baseUrl == null || baseUrl.isEmpty()) {
            Log.w(TAG, "PUSH_SERVER_URL not configured — cannot fetch TURN credentials");
            return FETCH_FAILED;
        }

        Request request = new Request.Builder()
                .url(baseUrl + "/turnCredentials")
                .addHeader("Authorization", "Bearer " + idToken)
                .post(RequestBody.create("{}", JSON_TYPE))
                .build();

        try (Response httpResult = CLIENT.newCall(request).execute()) {
            if (!httpResult.isSuccessful()) {
                int code = httpResult.code();
                Log.w(TAG, "TURN credential fetch failed with HTTP status " + code);
                return (code == 401 || code == 403) ? FETCH_AUTH_ERROR : FETCH_FAILED;
            }

            String body = httpResult.body() != null ? httpResult.body().string() : "{}";
            JSONObject json = new JSONObject(body);

            JSONArray urlsArr = json.getJSONArray("urls");
            if (urlsArr.length() == 0) {
                Log.w(TAG, "TURN credential response contained empty urls list");
                return FETCH_FAILED;
            }
            String[] urls = new String[urlsArr.length()];
            for (int i = 0; i < urlsArr.length(); i++) urls[i] = urlsArr.getString(i);

            String username   = json.getString("username");
            String credential = json.getString("credential");

            TurnCredentialCache.get().set(urls, username, credential);
            Log.d(TAG, "TURN credentials cached — " + urls.length + " URL(s)");
            return FETCH_OK;

        } catch (Exception e) {
            Log.w(TAG, "TURN credential fetch attempt failed: " + com.duoshield.app.util.LogRedact.error(e));
            return FETCH_FAILED;
        }
    }
}
