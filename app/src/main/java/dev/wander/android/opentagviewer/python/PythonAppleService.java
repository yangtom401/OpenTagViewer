package dev.wander.android.opentagviewer.python;

import android.util.Log;

import com.chaquo.python.Kwarg;
import com.chaquo.python.PyObject;
import com.chaquo.python.Python;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;

import dev.wander.android.opentagviewer.data.model.BeaconLocationReport;
import dev.wander.android.opentagviewer.source.ExternalAccessory;
import dev.wander.android.opentagviewer.source.nativefindmy.NativeFindMyFetcher;
import io.reactivex.rxjava3.core.Observable;
import io.reactivex.rxjava3.schedulers.Schedulers;
import java.util.HashSet;
import java.util.Set;

public class PythonAppleService {
    private static final String TAG = PythonAppleService.class.getSimpleName();

    private static final String MODULE_MAIN = "main";

    private final PythonAppleAccount account;

    public static PythonAppleService INSTANCE = null;

    /**
     * Take this account as the signed-in one, closing whatever was here before.
     *
     * <p><b>Replacing used to leak the old one.</b> An {@code AppleAccount} owns an aiohttp
     * session, a connector and an event loop, and dropping the reference releases none of it -
     * Python's collector tries and fails, leaving two sockets open per discarded account. This
     * screen is rebuilt on any theme, language or map-provider change, so somebody toggling dark
     * mode a few times accumulates them. See issue #133.
     */
    public static PythonAppleService setup(PythonAppleAccount account) {
        final PythonAppleService previous = INSTANCE;

        INSTANCE = new PythonAppleService(account);
        NativeFindMyFetcher.invalidateSessionCache();

        if (previous != null && previous.account != account) {
            closeQuietly(previous.account);
        }

        return INSTANCE;
    }

    /**
     * Let go of the signed-in account, closing it.
     *
     * <p>For signing out, which is the clearest case of an account nobody will use again. Safe
     * to call when there is none.
     */
    public static void forget() {
        final PythonAppleService previous = INSTANCE;
        INSTANCE = null;
        NativeFindMyFetcher.invalidateSessionCache();

        if (previous != null) {
            closeQuietly(previous.account);
        }
    }

    /**
     * Close an account's session, and never fail for it.
     *
     * <p>Every caller is discarding the account regardless, so there is nothing useful to do
     * about a failure except say so - and this runs on paths that are already recovering from
     * something else, where a new exception would replace the original problem with this one.
     */
    private static void closeQuietly(final PythonAppleAccount account) {
        if (account == null) {
            return;
        }

        try {
            PythonLock.holding(() -> {
                final var module = Python.getInstance().getModule(MODULE_MAIN);
                module.callAttr("closeAccount", new Kwarg("account", account.getAccountObj()));
                return null;
            });
        } catch (final Exception e) {
            Log.w(TAG, "Could not close a discarded Apple account", e);
        }
    }

    public static PythonAppleService getInstance() {
        return INSTANCE;
    }

    /**
     * Whether a fetch or an account change is currently in progress.
     *
     * <p>Delegates to {@link PythonLock}. Kept here because the periodic refresh asks this
     * service, and where the lock lives is not its business.
     */
    public static boolean isBusy() {
        return PythonLock.isBusy();
    }

    private PythonAppleService(PythonAppleAccount account) {
        this.account = account;
    }

    /**
     * The signed-in account, for the iCloud flow.
     *
     * <p><b>This one, not a second one restored from the same stored JSON.</b> One install is
     * one device to Apple (rule 11), and a parallel account would be a second HTTP session on a
     * second event loop presenting the same identity.
     */
    public PythonAppleAccount getAccount() {
        return this.account;
    }

    /**
     * The account to fetch with, read once the caller holds {@link PythonLock}.
     *
     * <p><b>Not necessarily this service's own.</b> A theme or language change rebuilds
     * {@code MapsActivity}, which restores a fresh account and closes this one in {@link #setup},
     * under the lock. A fetch queued on the lock behind that swap then ran against the closed
     * account and failed. The fetch is still worth making, so it goes to whichever account is
     * signed in now. Null after a sign-out.
     */
    private PythonAppleAccount accountToFetchWith() {
        final PythonAppleService now = INSTANCE;
        if (now == this) {
            return this.account;
        }
        if (now == null) {
            Log.i(TAG, "Signed out while this fetch was waiting; skipping it");
            return null;
        }
        Log.i(TAG, "The account was replaced while this fetch was waiting; using the new one");
        return now.account;
    }

    public Observable<FetchResult> getLastReports(final List<AccessoryRequest> requests, final int hoursToGoBack) {
        return Observable.fromCallable(() -> {
            if (requests.isEmpty()) {
                return emptyResult();
            }

            final List<AccessoryRequest> nativeReqs = new ArrayList<>();
            final List<AccessoryRequest> pythonReqs = new ArrayList<>();
            for (final AccessoryRequest req : requests) {
                if (ExternalAccessory.isOpenHaystack(req.getAccessoryJson())) {
                    nativeReqs.add(req);
                } else {
                    pythonReqs.add(req);
                }
            }

            FetchResult merged = emptyResult();
            if (!nativeReqs.isEmpty()) {
                try {
                    final long endMs = System.currentTimeMillis();
                    final long clampedHours = Math.max(1, Math.min(hoursToGoBack, 7 * 24));
                    final long startMs = endMs - clampedHours * 3_600_000L;
                    merged = mergeResults(merged, NativeFindMyFetcher.fetchOpenHaystackRequests(
                            nativeReqs, this::fetchNativeSessionSnapshot, startMs, endMs));
                } catch (final Exception nativeErr) {
                    Log.w(TAG, "Native OpenHaystack fetch fell back to Python: " + nativeErr.getMessage());
                    pythonReqs.addAll(nativeReqs);
                }
            }

            if (!pythonReqs.isEmpty()) {
                final FetchResult pyRes = fetchLastReportsPython(pythonReqs, hoursToGoBack);
                merged = mergeResults(merged, pyRes);
            }
            return merged;
        }).subscribeOn(Schedulers.io());
    }

    public Observable<FetchResult> getReportsBetween(final List<AccessoryRequest> requests, final long startTimeUnixMS, final long endTimeUnixMS) {
        return Observable.fromCallable(() -> {
            if (requests.isEmpty()) {
                return emptyResult();
            }

            final List<AccessoryRequest> nativeReqs = new ArrayList<>();
            final List<AccessoryRequest> pythonReqs = new ArrayList<>();
            for (final AccessoryRequest req : requests) {
                if (ExternalAccessory.isOpenHaystack(req.getAccessoryJson())) {
                    nativeReqs.add(req);
                } else {
                    pythonReqs.add(req);
                }
            }

            FetchResult merged = emptyResult();
            if (!nativeReqs.isEmpty()) {
                try {
                    merged = mergeResults(merged, NativeFindMyFetcher.fetchOpenHaystackRequests(
                            nativeReqs, this::fetchNativeSessionSnapshot, startTimeUnixMS, endTimeUnixMS));
                } catch (final Exception nativeErr) {
                    Log.w(TAG, "Native ranged OpenHaystack fetch fell back to Python: " + nativeErr.getMessage());
                    pythonReqs.addAll(nativeReqs);
                }
            }

            if (!pythonReqs.isEmpty()) {
                final FetchResult pyRes = fetchReportsBetweenPython(pythonReqs, startTimeUnixMS, endTimeUnixMS);
                merged = mergeResults(merged, pyRes);
            }
            return merged;
        }).subscribeOn(Schedulers.io());
    }

    private NativeFindMyFetcher.SessionSnapshot fetchNativeSessionSnapshot() {
        try {
            return PythonLock.holding(() -> {
                final PythonAppleAccount fetchWith = this.accountToFetchWith();
                if (fetchWith == null) {
                    return null;
                }
                final var module = Python.getInstance().getModule(MODULE_MAIN);
                final var snapObj = module.callAttr(
                        "getNativeSessionSnapshot",
                        new Kwarg("account", fetchWith.getAccountObj()));
                return snapObj == null ? null : NativeFindMyFetcher.parseSessionJson(snapObj.toString());
            });
        } catch (final Exception e) {
            Log.w(TAG, "Failed to read native session snapshot", e);
            return null;
        }
    }

    private FetchResult fetchLastReportsPython(
            final List<AccessoryRequest> requests,
            final int hoursToGoBack) throws Exception {
        return PythonLock.holding(() -> {
            final PythonAppleAccount fetchWith = this.accountToFetchWith();
            if (fetchWith == null) {
                return emptyResult();
            }

            var py = Python.getInstance();
            var module = py.getModule(MODULE_MAIN);

            var returned = module.callAttr(
                    "getLastReports",
                    new Kwarg("account", fetchWith.getAccountObj()),
                    new Kwarg("idToAccessoryData", requests),
                    new Kwarg("hoursBack", hoursToGoBack)
            );

            if (returned == null) {
                Log.e(TAG, "python call to getLastReports resulted in error (check python logs for details)");
                throw new PythonAppleFindMyException("Error while retrieving last reports for account via python!");
            }

            return mapResults(returned);
        });
    }

    private FetchResult fetchReportsBetweenPython(
            final List<AccessoryRequest> requests,
            final long startTimeUnixMS,
            final long endTimeUnixMS) throws Exception {
        return PythonLock.holding(() -> {
            final PythonAppleAccount fetchWith = this.accountToFetchWith();
            if (fetchWith == null) {
                return emptyResult();
            }

            var py = Python.getInstance();
            var module = py.getModule(MODULE_MAIN);

            var returned = module.callAttr(
                    "getReports",
                    new Kwarg("account", fetchWith.getAccountObj()),
                    new Kwarg("idToAccessoryData", requests),
                    new Kwarg("unixStartMs", startTimeUnixMS),
                    new Kwarg("unixEndMs", endTimeUnixMS)
            );

            if (returned == null) {
                Log.e(TAG, "python call to getReports resulted in error (check python logs for details)");
                throw new PythonAppleFindMyException("Error while retrieving time ranged reports for account via python!");
            }

            return mapResults(returned);
        });
    }

    private static FetchResult mergeResults(final FetchResult a, final FetchResult b) {
        if (a.getReports().isEmpty() && a.getUpdatedAccessoryJson().isEmpty()) {
            return b;
        }
        if (b.getReports().isEmpty() && b.getUpdatedAccessoryJson().isEmpty()) {
            return a;
        }
        final Map<String, List<BeaconLocationReport>> reports = new HashMap<>(a.getReports());
        reports.putAll(b.getReports());
        final Map<String, String> updatedJson = new HashMap<>(a.getUpdatedAccessoryJson());
        updatedJson.putAll(b.getUpdatedAccessoryJson());
        final Set<String> exhausted = new HashSet<>(a.getExhaustedWideSearch());
        exhausted.addAll(b.getExhaustedWideSearch());
        final Set<String> wide = new HashSet<>(a.getWideSearch());
        wide.addAll(b.getWideSearch());
        return new FetchResult(reports, updatedJson, exhausted, wide);
    }

    private static FetchResult emptyResult() {
        return new FetchResult(Collections.emptyMap(), Collections.emptyMap(),
                Set.of(), Set.of());
    }

    /**
     * Python returns a dict shaped:
     *   { beaconId: { "reports": [reportDict, ...], "updatedAccessoryJson": "<json>" } }
     *
     * We split it back into two parallel maps so callers can persist the updated
     * accessory JSON via the OwnedBeaconDao (Phase 3) while consuming reports as before.
     */
    private static FetchResult mapResults(final PyObject locationReportsResult) {
        Map<String, List<BeaconLocationReport>> results = new HashMap<>();
        Map<String, String> updatedAccessoryJson = new HashMap<>();
        Set<String> exhaustedWideSearch = new HashSet<>();
        Set<String> wideSearch = new HashSet<>();

        var mapBeaconIdToResult = locationReportsResult.asMap();
        for (var key : mapBeaconIdToResult.keySet()) {
            var perBeacon = mapBeaconIdToResult.get(key).asMap();

            var locationReportList = perBeacon.get("reports").asList();
            var updatedAccessory = perBeacon.get("updatedAccessoryJson");

            // Absent on any answer from an older bridge, which reads as "not exhausted" - the
            // cautious way round, since the consequence of a wrong true is the app quietly
            // giving up on somebody's tag.
            final var exhausted = perBeacon.get("exhaustedWideSearch");
            if (exhausted != null && exhausted.toBoolean()) {
                exhaustedWideSearch.add(key.toString());
            }

            // Absent on an older bridge, which reads as "not expensive" - so nothing is counted
            // against a tag on the strength of a field that was not there.
            final var wide = perBeacon.get("wideSearch");
            if (wide != null && wide.toBoolean()) {
                wideSearch.add(key.toString());
            }

            List<BeaconLocationReport> reports = new LinkedList<>();
            final int numReports = locationReportList.size();
            for (int i = 0; i < numReports; ++i) {
                var locationReportMap = locationReportList.get(i).asMap();

                final long publishedAt = locationReportMap.get("publishedAt").toLong();
                final String description = locationReportMap.get("description").toString();
                final long timestamp = locationReportMap.get("timestamp").toLong();
                final long confidence = locationReportMap.get("confidence").toLong();
                final double latitude = locationReportMap.get("latitude").toDouble();
                final double longitude = locationReportMap.get("longitude").toDouble();
                final long horizontalAccuracy = locationReportMap.get("horizontalAccuracy").toLong();
                final long status = locationReportMap.get("status").toLong();

                var locationReport = BeaconLocationReport.builder()
                        .publishedAt(publishedAt)
                        .description(description)
                        .timestamp(timestamp)
                        .confidence(confidence)
                        .latitude(latitude)
                        .longitude(longitude)
                        .horizontalAccuracy(horizontalAccuracy)
                        .status(status)
                        .build();

                reports.add(locationReport);
            }
            reports.sort(Comparator.comparingLong(BeaconLocationReport::getTimestamp));

            String beaconIdStr = key.toString();
            results.put(beaconIdStr, reports);
            if (updatedAccessory != null) {
                updatedAccessoryJson.put(beaconIdStr, updatedAccessory.toString());
            }
        }

        return new FetchResult(results, updatedAccessoryJson, exhaustedWideSearch, wideSearch);
    }
}
