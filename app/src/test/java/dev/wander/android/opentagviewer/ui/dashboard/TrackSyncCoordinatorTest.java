package dev.wander.android.opentagviewer.ui.dashboard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

import dev.wander.android.opentagviewer.source.ExternalAccessory;

public class TrackSyncCoordinatorTest {

    @Test
    public void skipsNetworkWhenWindowAlreadyCoveredAndFresh() {
        final String acc = ExternalAccessory.newOpenHaystack(
                "b1", "Tag", Collections.singletonList("00".repeat(28)));
        final String sig = TrackSyncCoordinator.computeKeySignature(acc);
        final long now = 1_700_000_000_000L;
        final TrackSyncCoordinator.SyncState prev =
                new TrackSyncCoordinator.SyncState(sig, now - TimeUnit.SECONDS.toMillis(45), 168);

        final TrackSyncCoordinator.Plan plan = TrackSyncCoordinator.planSync(
                prev, sig, "7d", now - TimeUnit.MINUTES.toMillis(5), now, false);

        assertEquals(TrackSyncCoordinator.Action.NONE, plan.action);
    }

    @Test
    public void queriesOnlyIncrementalTailAfterFreshnessWindowExpires() {
        final String acc = ExternalAccessory.newOpenHaystack(
                "b1", "Tag", Collections.singletonList("00".repeat(28)));
        final String sig = TrackSyncCoordinator.computeKeySignature(acc);
        final long now = 1_700_000_000_000L;
        final long newestReport = now - TimeUnit.MINUTES.toMillis(20);
        final TrackSyncCoordinator.SyncState prev =
                new TrackSyncCoordinator.SyncState(sig, now - TimeUnit.MINUTES.toMillis(10), 168);

        final TrackSyncCoordinator.Plan plan = TrackSyncCoordinator.planSync(
                prev, sig, "all", newestReport, now, false);

        assertEquals(TrackSyncCoordinator.Action.INCREMENTAL, plan.action);
        assertEquals(newestReport - TrackSyncCoordinator.OVERLAP_MS, plan.startMs);
        assertEquals(now, plan.endMs);
    }

    @Test
    public void backfillsMissingWiderWindowOnceAndInvalidatesOnKeyChange() {
        final String oldAcc = ExternalAccessory.newOpenHaystack(
                "b1", "Tag", Collections.singletonList("00".repeat(28)));
        final String oldSig = TrackSyncCoordinator.computeKeySignature(oldAcc);
        final long now = 1_700_000_000_000L;
        final TrackSyncCoordinator.SyncState only24h =
                new TrackSyncCoordinator.SyncState(oldSig, now - 10_000L, 24);

        final TrackSyncCoordinator.Plan expand7d = TrackSyncCoordinator.planSync(
                only24h, oldSig, "7d", now - 60_000L, now, false);
        assertEquals(TrackSyncCoordinator.Action.BACKFILL_WINDOW, expand7d.action);
        assertEquals(168, expand7d.targetCoveredHours);

        final String newAcc = ExternalAccessory.newOpenHaystack(
                "b1", "Tag", Arrays.asList("00".repeat(28), "11".repeat(28)));
        final String newSig = TrackSyncCoordinator.computeKeySignature(newAcc);
        final TrackSyncCoordinator.SyncState fullOld =
                new TrackSyncCoordinator.SyncState(oldSig, now - 10_000L, 168);

        final TrackSyncCoordinator.Plan afterReimport = TrackSyncCoordinator.planSync(
                fullOld, newSig, "today", now - 60_000L, now, false);
        assertTrue(afterReimport.action == TrackSyncCoordinator.Action.BACKFILL_WINDOW);
    }
}
