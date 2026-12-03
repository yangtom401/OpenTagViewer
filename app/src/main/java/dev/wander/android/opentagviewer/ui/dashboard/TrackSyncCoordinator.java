package dev.wander.android.opentagviewer.ui.dashboard;

import android.content.Context;
import android.content.SharedPreferences;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import dev.wander.android.opentagviewer.source.ExternalAccessory;

/**
 * Decides silently whether a footprint view needs a background network fetch or if local SQLite
 * already holds everything up-to-date.
 *
 * <p>Avoids redundant Apple requests when switching time ranges or re-opening tracks within the
 * freshness window, backfills 7-day history at most once per key-set signature, and otherwise
 * fetches only the incremental tail since the newest stored report.
 */
public final class TrackSyncCoordinator {
    static final long FRESHNESS_TTL_MS = TimeUnit.MINUTES.toMillis(3);
    static final long MAX_WINDOW_MS = TimeUnit.DAYS.toMillis(7);
    static final long OVERLAP_MS = TimeUnit.HOURS.toMillis(2);
    static final int MAX_TRACK_HOURS = 7 * 24;

    private static final String PREFS_NAME = "track_sync_state_v2";

    public enum Action {
        NONE,
        INCREMENTAL,
        BACKFILL_WINDOW
    }

    public static final class Plan {
        public final Action action;
        public final long startMs;
        public final long endMs;
        public final int targetCoveredHours;

        Plan(final Action action, final long startMs, final long endMs, final int targetCoveredHours) {
            this.action = action;
            this.startMs = startMs;
            this.endMs = endMs;
            this.targetCoveredHours = targetCoveredHours;
        }
    }

    public static final class SyncState {
        public final String keySignature;
        public final long lastSyncAtMs;
        public final int coveredHours;

        public SyncState(final String keySignature, final long lastSyncAtMs, final int coveredHours) {
            this.keySignature = keySignature == null ? "" : keySignature;
            this.lastSyncAtMs = lastSyncAtMs;
            this.coveredHours = coveredHours;
        }
    }

    private TrackSyncCoordinator() {
    }

    public static int neededHoursForRange(final String rangeKey) {
        if ("6h".equals(rangeKey)) {
            return 6;
        }
        if ("12h".equals(rangeKey)) {
            return 12;
        }
        if ("today".equals(rangeKey)) {
            return 24;
        }
        if ("3d".equals(rangeKey)) {
            return 72;
        }
        return MAX_TRACK_HOURS;
    }

    public static String computeKeySignature(final String accessoryJson) {
        if (accessoryJson == null || accessoryJson.isEmpty()) {
            return "default";
        }
        try {
            final int count = ExternalAccessory.keyCount(accessoryJson);
            final byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(accessoryJson.getBytes(StandardCharsets.UTF_8));
            final StringBuilder hex = new StringBuilder(16);
            for (int i = 0; i < 8 && i < digest.length; i++) {
                hex.append(String.format(Locale.US, "%02x", digest[i]));
            }
            return count + ":" + hex;
        } catch (final Exception ignored) {
            return String.valueOf(accessoryJson.hashCode());
        }
    }

    public static Plan planSync(
            final SyncState prev,
            final String currentKeySig,
            final String rangeKey,
            final Long newestReportTsMs,
            final long nowMs,
            final boolean forceCheck) {
        final int neededHours = neededHoursForRange(rangeKey);
        final long sevenDaysAgo = Math.max(0L, nowMs - MAX_WINDOW_MS);
        final boolean sigMatches = prev != null && currentKeySig.equals(prev.keySignature);
        final int effectiveCovered = sigMatches ? prev.coveredHours : 0;
        final long effectiveLastSync = sigMatches ? prev.lastSyncAtMs : 0L;

        // If local store has never been filled for the requested time span (or keys changed),
        // silently backfill that window once.
        if (effectiveCovered < neededHours || newestReportTsMs == null) {
            final long windowStart = Math.max(sevenDaysAgo, nowMs - TimeUnit.HOURS.toMillis(neededHours));
            return new Plan(
                    Action.BACKFILL_WINDOW,
                    Math.min(windowStart, Math.max(0L, nowMs - TimeUnit.MINUTES.toMillis(1))),
                    nowMs,
                    Math.max(effectiveCovered, neededHours));
        }

        // Everything for this range is already synced recently and user did not force refresh.
        if (!forceCheck && effectiveLastSync > 0L && (nowMs - effectiveLastSync) < FRESHNESS_TTL_MS) {
            return new Plan(Action.NONE, 0L, 0L, effectiveCovered);
        }

        // Otherwise only query the incremental tail from the newest stored report (minus 2h overlap).
        final long anchor = newestReportTsMs;
        final long incStart = Math.max(sevenDaysAgo, anchor - OVERLAP_MS);
        return new Plan(
                Action.INCREMENTAL,
                Math.min(incStart, Math.max(0L, nowMs - TimeUnit.MINUTES.toMillis(1))),
                nowMs,
                effectiveCovered);
    }

    public static SyncState loadState(final Context context, final String beaconId) {
        if (context == null || beaconId == null) {
            return new SyncState("", 0L, 0);
        }
        final SharedPreferences sp = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        final String sig = sp.getString(beaconId + "_sig", "");
        final long lastSync = sp.getLong(beaconId + "_ts", 0L);
        final int covered = sp.getInt(beaconId + "_cov", 0);
        return new SyncState(sig, lastSync, covered);
    }

    public static void recordFetch(
            final Context context,
            final String beaconId,
            final String accessoryJson,
            final int coveredHours,
            final long syncTimeMs) {
        if (context == null || beaconId == null) {
            return;
        }
        final String sig = computeKeySignature(accessoryJson);
        final SyncState prev = loadState(context, beaconId);
        final int mergedCovered = sig.equals(prev.keySignature)
                ? Math.max(prev.coveredHours, coveredHours)
                : coveredHours;
        final SharedPreferences sp = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        sp.edit()
                .putString(beaconId + "_sig", sig)
                .putLong(beaconId + "_ts", syncTimeMs)
                .putInt(beaconId + "_cov", Math.min(MAX_TRACK_HOURS, mergedCovered))
                .apply();
    }
}
