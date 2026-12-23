package com.duoshield.app.util;

import com.duoshield.app.BuildConfig;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import okhttp3.CertificatePinner;
import okhttp3.OkHttpClient;

/**
 * Builds an optional OkHttp {@link CertificatePinner} from build-time SPKI
 * SHA-256 pins ({@code BuildConfig.PUSH_SERVER_PINS}, {@code BuildConfig.WORKER_PINS}).
 *
 * <p>Configure primary + backup pins in {@code local.properties} or CI env vars:
 * <pre>
 *   push.server.pins=sha256/PRIMARY_PIN_B64=,sha256/BACKUP_PIN_B64=
 *   worker.pins=sha256/PRIMARY_PIN_B64=,sha256/BACKUP_PIN_B64=
 * </pre>
 * When no valid pins are configured, pinning is skipped so unpinned/dev builds
 * continue to rely on standard system-CA + {@code ConnectionSpec.MODERN_TLS}.
 */
public final class CertificatePinnerHelper {

    private static final Pattern VALID_SHA256_PIN =
            Pattern.compile("^sha256/[A-Za-z0-9+/]{43}=$");

    private CertificatePinnerHelper() {}

    /**
     * Attaches SPKI pinning to {@code builder} when at least one valid pin is
     * configured via {@link BuildConfig}.
     */
    public static OkHttpClient.Builder applyIfConfigured(OkHttpClient.Builder builder) {
        CertificatePinner pinner = buildFromConfig(
                BuildConfig.PUSH_SERVER_URL, BuildConfig.PUSH_SERVER_PINS,
                BuildConfig.WORKER_URL, BuildConfig.WORKER_PINS);
        if (pinner != null) {
            builder.certificatePinner(pinner);
        }
        return builder;
    }

    /**
     * Pure helper for unit testing and runtime construction.
     * Returns {@code null} when no valid host+pin pairs are supplied.
     */
    public static CertificatePinner buildFromConfig(
            String pushServerUrl, String pushServerPinsCsv,
            String workerUrl, String workerPinsCsv) {
        CertificatePinner.Builder b = new CertificatePinner.Builder();
        int added = 0;
        added += addPinsForUrl(b, pushServerUrl, pushServerPinsCsv);
        added += addPinsForUrl(b, workerUrl, workerPinsCsv);
        return added > 0 ? b.build() : null;
    }

    static int addPinsForUrl(CertificatePinner.Builder builder, String url, String pinsCsv) {
        String host = extractHost(url);
        if (host == null) return 0;
        List<String> validPins = parseValidPins(pinsCsv);
        if (validPins.isEmpty()) return 0;
        for (String pin : validPins) {
            builder.add(host, pin);
        }
        return validPins.size();
    }

    static String extractHost(String url) {
        if (url == null || url.trim().isEmpty()) return null;
        try {
            URI uri = URI.create(url.trim());
            String host = uri.getHost();
            return (host != null && !host.isEmpty()) ? host : null;
        } catch (Exception e) {
            return null;
        }
    }

    static List<String> parseValidPins(String pinsCsv) {
        List<String> out = new ArrayList<>();
        if (pinsCsv == null || pinsCsv.trim().isEmpty()) return out;
        for (String raw : pinsCsv.split(",")) {
            String pin = raw.trim();
            if (VALID_SHA256_PIN.matcher(pin).matches()) {
                out.add(pin);
            }
        }
        return out;
    }
}
