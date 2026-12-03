package dev.wander.android.opentagviewer.ui.dashboard;

import static android.Manifest.permission.ACCESS_COARSE_LOCATION;
import static android.Manifest.permission.ACCESS_FINE_LOCATION;
import static android.content.pm.PackageManager.PERMISSION_GRANTED;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.location.Location;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import dev.wander.android.opentagviewer.ble.FindMyAdvertisement;
import dev.wander.android.opentagviewer.data.model.BeaconInformation;
import dev.wander.android.opentagviewer.data.model.BeaconLocationReport;
import dev.wander.android.opentagviewer.db.repo.BeaconRepository;
import dev.wander.android.opentagviewer.db.util.BeaconCombinerUtil;
import dev.wander.android.opentagviewer.python.PythonAppleService;
import dev.wander.android.opentagviewer.source.ReportSources;
import dev.wander.android.opentagviewer.ui.maps.MarkerPalette;
import dev.wander.android.opentagviewer.util.android.AmapFreeAddressLookup;
import dev.wander.android.opentagviewer.util.geo.GeoCoordUtil;
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers;
import io.reactivex.rxjava3.core.Observable;
import io.reactivex.rxjava3.disposables.CompositeDisposable;
import io.reactivex.rxjava3.schedulers.Schedulers;

/**
 * Hosts the mobile-first Leaflet dashboard inspired by {@code kim-jong-eun/tag},
 * syncing device state, decoded battery status, Chinese/global addresses, and
 * multi-day footprint analytics with {@link dev.wander.android.opentagviewer.MapsActivity}.
 */
public final class DashboardController {
    private static final String TAG = DashboardController.class.getSimpleName();
    private static final String ASSET_URL = "file:///android_asset/dashboard/index.html";

    public interface Host {
        void onDashboardRefreshAll();
        void onDashboardToggleRing(String beaconId);
        void onDashboardOpenHistory(String beaconId, double lat, double lng);
        void onDashboardOpenDeviceInfo(String beaconId);
        void onDashboardOpenImport(String mode);
        void onDashboardOpenMyDevices();
        void onDashboardOpenSettings();
        void onDashboardExportLogs();
        BeaconInformation getBeaconInfo(String beaconId);
        PythonAppleService getAppleService();
    }

    public static final class TagItem {
        public final String id;
        public final String name;
        public final String emoji;
        public final boolean hasLocation;
        public final double lat;
        public final double lng;
        public final double accuracy;
        public final long timestamp;
        public final String address;
        public final String source;
        public final FindMyAdvertisement.BatteryLevel batteryLevel;
        public final boolean nearby;
        public final int keyCount;

        public TagItem(
                final String id,
                final String name,
                final String emoji,
                final boolean hasLocation,
                final double lat,
                final double lng,
                final double accuracy,
                final long timestamp,
                final String address,
                final String source,
                final FindMyAdvertisement.BatteryLevel batteryLevel,
                final boolean nearby,
                final int keyCount) {
            this.id = id;
            this.name = name;
            this.emoji = emoji;
            this.hasLocation = hasLocation;
            this.lat = lat;
            this.lng = lng;
            this.accuracy = accuracy;
            this.timestamp = timestamp;
            this.address = address;
            this.source = source;
            this.batteryLevel = batteryLevel;
            this.nearby = nearby;
            this.keyCount = keyCount;
        }
    }

    private final Activity activity;
    private final Host host;
    private final BeaconRepository beaconRepo;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final CompositeDisposable disposables = new CompositeDisposable();

    private WebView webView;
    private boolean pageReady = false;
    private boolean destroyed = false;
    private String lastStateJson = null;
    private Boolean darkThemeOverride = null;

    public DashboardController(
            final Activity activity,
            final Host host,
            final BeaconRepository beaconRepo) {
        this.activity = activity;
        this.host = host;
        this.beaconRepo = beaconRepo;
    }

    @SuppressLint("SetJavaScriptEnabled")
    public void attach(final ViewGroup container) {
        if (container == null || this.webView != null) {
            return;
        }
        container.setVisibility(View.VISIBLE);
        this.webView = new WebView(this.activity);
        final WebSettings settings = this.webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        this.webView.setBackgroundColor(Color.TRANSPARENT);
        this.webView.addJavascriptInterface(new Bridge(), "AndroidDashboard");
        this.webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(final WebView view, final String url) {
                super.onPageFinished(view, url);
                pushTheme();
            }
        });

        ViewCompat.setOnApplyWindowInsetsListener(container, (v, insets) -> {
            final Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            final float density = Math.max(1.0f, this.activity.getResources().getDisplayMetrics().density);
            final int topDp = Math.round(bars.top / density);
            final int bottomDp = Math.round(bars.bottom / density);
            this.evalJs(String.format(
                    Locale.US,
                    "if(window.AppDashboard)window.AppDashboard.setInsets(%d,%d);",
                    topDp,
                    bottomDp));
            return insets;
        });

        container.removeAllViews();
        container.addView(this.webView, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        this.webView.loadUrl(ASSET_URL);
    }

    public void setDarkThemePreference(final Boolean useDarkTheme) {
        this.darkThemeOverride = useDarkTheme;
        this.pushTheme();
    }

    public void pushState(
            final List<TagItem> items,
            final boolean refreshing,
            final String ringingBeaconId,
            final boolean canRing,
            final boolean showExportLogs) {
        try {
            final JSONArray arr = new JSONArray();
            final String markerColor = String.format(Locale.US, "#%06X", 0xFFFFFF & MarkerPalette.fill(this.activity));
            for (TagItem t : items) {
                final JSONObject obj = new JSONObject();
                obj.put("id", t.id);
                obj.put("name", t.name != null ? t.name : t.id);
                obj.put("emoji", t.emoji != null ? t.emoji : "");
                obj.put("hasLocation", t.hasLocation);
                obj.put("lat", t.lat);
                obj.put("lng", t.lng);
                obj.put("accuracy", t.accuracy);
                obj.put("timestamp", t.timestamp);
                obj.put("address", t.address != null ? t.address : "");
                obj.put("source", t.source != null ? t.source : "Apple");
                obj.put("batteryLevel", t.batteryLevel != null ? t.batteryLevel.name() : "UNKNOWN");
                obj.put("nearby", t.nearby);
                obj.put("keyCount", t.keyCount);
                obj.put("color", markerColor);
                arr.put(obj);
            }
            final JSONObject payload = new JSONObject();
            payload.put("beacons", arr);
            payload.put("refreshing", refreshing);
            payload.put("ringingId", ringingBeaconId != null ? ringingBeaconId : JSONObject.NULL);
            payload.put("canRing", canRing);
            payload.put("showExportLogs", showExportLogs);

            this.lastStateJson = payload.toString();
            this.evalJs("if(window.AppDashboard)window.AppDashboard.setState(" + this.lastStateJson + ");");
        } catch (Exception e) {
            Log.e(TAG, "Failed to push dashboard state", e);
        }
    }

    public void onResume() {
        if (this.webView != null && !this.destroyed) {
            this.webView.onResume();
        }
    }

    public void onPause() {
        if (this.webView != null && !this.destroyed) {
            this.webView.onPause();
        }
    }

    public void onDestroy() {
        this.destroyed = true;
        this.pageReady = false;
        this.disposables.clear();
        if (this.webView != null) {
            final ViewGroup parent = (ViewGroup) this.webView.getParent();
            if (parent != null) {
                parent.removeView(this.webView);
            }
            this.webView.removeJavascriptInterface("AndroidDashboard");
            this.webView.destroy();
            this.webView = null;
        }
    }

    private void pushTheme() {
        final boolean dark;
        if (this.darkThemeOverride != null) {
            dark = this.darkThemeOverride;
        } else {
            final int mask = this.activity.getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK;
            dark = mask == Configuration.UI_MODE_NIGHT_YES;
        }
        this.evalJs("if(window.AppDashboard)window.AppDashboard.setTheme(" + dark + ");");
    }

    private void pushPhoneLocation() {
        final boolean hasFine = ContextCompat.checkSelfPermission(this.activity, ACCESS_FINE_LOCATION) == PERMISSION_GRANTED;
        final boolean hasCoarse = ContextCompat.checkSelfPermission(this.activity, ACCESS_COARSE_LOCATION) == PERMISSION_GRANTED;
        if (!hasFine && !hasCoarse) {
            return;
        }
        try {
            final LocationManager lm = (LocationManager) this.activity.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) {
                return;
            }
            Location best = null;
            for (String provider : lm.getProviders(true)) {
                final Location loc = lm.getLastKnownLocation(provider);
                if (loc != null && (best == null || loc.getAccuracy() < best.getAccuracy())) {
                    best = loc;
                }
            }
            if (best != null) {
                this.evalJs(String.format(
                        Locale.US,
                        "if(window.AppDashboard)window.AppDashboard.setPhoneLocation(%.7f,%.7f);",
                        best.getLatitude(),
                        best.getLongitude()));
            }
        } catch (SecurityException ignored) {
            // Permission may be revoked concurrently.
        }
    }

    private static final long TRACK_MAX_REMOTE_MS = TimeUnit.DAYS.toMillis(7);
    private static final long INCREMENTAL_OVERLAP_MS = TimeUnit.HOURS.toMillis(2);

    private void loadTracksAsync(
            final String beaconId,
            final String rangeKey,
            final boolean fetchRemote,
            final boolean fullBackfill) {
        final long now = System.currentTimeMillis();
        final long startMs = computeStartMs(now, rangeKey);

        final Observable<List<BeaconLocationReport>> localObs =
                this.beaconRepo.getLocationsFor(beaconId, startMs, now)
                        .cache();

        // Phase 1: push cached SQLite points immediately (<15ms) with zero network wait.
        this.disposables.add(
                localObs
                        .map(list -> serializeReports(list, Collections.emptyMap()))
                        .subscribeOn(Schedulers.io())
                        .observeOn(AndroidSchedulers.mainThread())
                        .subscribe(jsonArr -> {
                            if (jsonArr.length() > 0 || !fetchRemote) {
                                pushTracksToWeb(beaconId, rangeKey, jsonArr, !fetchRemote);
                            }
                        }, err -> Log.w(TAG, "Local track cache read failed", err)));

        // Phase 2: fetch remote updates incrementally from latest stored timestamp (-2h overlap).
        final Observable<List<BeaconLocationReport>> fullObs;
        if (fetchRemote) {
            final long sevenDaysAgo = Math.max(0L, now - TRACK_MAX_REMOTE_MS);
            final Observable<long[]> windowObs = fullBackfill
                    ? Observable.just(new long[]{sevenDaysAgo, now})
                    : this.beaconRepo.newestReportTimeFor(beaconId)
                            .map(newestOpt -> {
                                if (newestOpt.isEmpty()) {
                                    return new long[]{sevenDaysAgo, now};
                                }
                                final long incStart = Math.max(
                                        sevenDaysAgo, newestOpt.get() - INCREMENTAL_OVERLAP_MS);
                                return new long[]{
                                        Math.min(incStart, Math.max(0L, now - TimeUnit.MINUTES.toMillis(1))),
                                        now
                                };
                            });

            final BeaconInformation info = this.host.getBeaconInfo(beaconId);
            final PythonAppleService liveApple = this.host.getAppleService();
            final Map<String, String> reqMap = BeaconRepository.plistFallback(
                    beaconId, info != null ? info.getOwnedBeaconPlistRaw() : null);

            final Observable<List<BeaconLocationReport>> remoteObs = Observable.zip(
                            this.beaconRepo.toAccessoryRequests(reqMap),
                            windowObs,
                            (reqs, win) -> new Object[]{reqs, win})
                    .flatMap(pair -> {
                        @SuppressWarnings("unchecked")
                        final List<AccessoryRequest> reqs = (List<AccessoryRequest>) pair[0];
                        final long[] win = (long[]) pair[1];
                        final long fetchStartMs = win[0];
                        final long fetchEndMs = win[1];
                        return Observable.fromIterable(reqs)
                                .concatMap(req -> ReportSources.create(this.activity).fetch(
                                        req,
                                        fetchStartMs,
                                        fetchEndMs,
                                        false,
                                        liveApple == null
                                                ? null
                                                : liveApple.getReportsBetween(List.of(req), fetchStartMs, fetchEndMs)));
                    })
                    .flatMap(this.beaconRepo::storeFetchResult)
                    .map(map -> Optional.ofNullable(map.get(beaconId)).orElseGet(Collections::emptyList))
                    .defaultIfEmpty(Collections.emptyList())
                    .onErrorReturn(err -> {
                        Log.w(TAG, "Remote track fetch failed; keeping local DB", err);
                        return Collections.emptyList();
                    });

            fullObs = Observable.zip(remoteObs, localObs, (remote, local) -> {
                final List<BeaconLocationReport> inRange = new ArrayList<>();
                for (BeaconLocationReport r : remote) {
                    if (r.getTimestamp() >= startMs && r.getTimestamp() <= now) {
                        inRange.add(r);
                    }
                }
                return BeaconCombinerUtil.combineAndSort(beaconId, inRange, local);
            });
        } else {
            fullObs = localObs;
        }

        this.disposables.add(
                fullObs
                        .map(DashboardController::enrichAddresses)
                        .subscribeOn(Schedulers.io())
                        .observeOn(AndroidSchedulers.mainThread())
                        .subscribe(
                                jsonArr -> pushTracksToWeb(beaconId, rangeKey, jsonArr, true),
                                err -> {
                                    Log.e(TAG, "Failed to load tracks", err);
                                    pushTracksToWeb(beaconId, rangeKey, new JSONArray(), true);
                                }));
    }

    private void pushTracksToWeb(
            final String beaconId,
            final String rangeKey,
            final JSONArray jsonArr,
            final boolean isFinal) {
        this.evalJs("if(window.AppDashboard)window.AppDashboard.setTracks("
                + JSONObject.quote(beaconId) + ","
                + JSONObject.quote(rangeKey) + ","
                + jsonArr + ","
                + isFinal + ");");
    }

    private static JSONArray enrichAddresses(final List<BeaconLocationReport> reports) {
        final List<double[]> toResolve = new ArrayList<>();
        final Set<String> seenKeys = new HashSet<>();
        for (int i = reports.size() - 1; i >= 0 && toResolve.size() < 48; i--) {
            final BeaconLocationReport r = reports.get(i);
            final String key = String.format(Locale.US, "%.4f,%.4f", r.getLatitude(), r.getLongitude());
            if (seenKeys.add(key)) {
                toResolve.add(new double[]{r.getLatitude(), r.getLongitude()});
            }
        }
        final Map<String, String> pointAddr = AmapFreeAddressLookup.resolveAddressesConcurrent(toResolve);
        return serializeReports(reports, pointAddr);
    }

    private static JSONArray serializeReports(
            final List<BeaconLocationReport> reports,
            final Map<String, String> resolvedMap) {
        final JSONArray arr = new JSONArray();
        for (BeaconLocationReport r : reports) {
            try {
                final String key = String.format(Locale.US, "%.4f,%.4f", r.getLatitude(), r.getLongitude());
                String addr = resolvedMap.get(key);
                if (addr == null) {
                    addr = Optional.ofNullable(
                            AmapFreeAddressLookup.getCachedAddressText(r.getLatitude(), r.getLongitude()))
                            .orElse("");
                }
                final JSONObject obj = new JSONObject();
                obj.put("lat", r.getLatitude());
                obj.put("lng", r.getLongitude());
                obj.put("ts", r.getTimestamp());
                obj.put("acc", r.getHorizontalAccuracy());
                obj.put("addr", addr);
                arr.put(obj);
            } catch (Exception ignored) {
                // Skip malformed point entry.
            }
        }
        return arr;
    }

    private static long computeStartMs(final long now, final String rangeKey) {
        if ("all".equals(rangeKey)) {
            return 0L;
        }
        if ("6h".equals(rangeKey)) {
            return now - TimeUnit.HOURS.toMillis(6);
        }
        if ("12h".equals(rangeKey)) {
            return now - TimeUnit.HOURS.toMillis(12);
        }
        if ("3d".equals(rangeKey)) {
            return now - TimeUnit.DAYS.toMillis(3);
        }
        if ("7d".equals(rangeKey)) {
            return now - TimeUnit.DAYS.toMillis(7);
        }
        // "today": past 24h window covers local day reliably across midnight too.
        return now - TimeUnit.HOURS.toMillis(24);
    }

    private void evalJs(final String script) {
        this.mainHandler.post(() -> {
            if (this.destroyed || this.webView == null || !this.pageReady) {
                return;
            }
            this.webView.evaluateJavascript(script, null);
        });
    }

    private void openExternalMapApp(final String name, final double wgsLat, final double wgsLng, final String app) {
        final double[] gcj = GeoCoordUtil.wgs84ToGcj02(wgsLat, wgsLng);
        final String encodedName = Uri.encode(name == null ? "AirTag" : name);
        Intent primary = null;
        Intent fallback = null;

        if ("amap".equals(app)) {
            primary = new Intent(Intent.ACTION_VIEW, Uri.parse(String.format(
                    Locale.US,
                    "androidamap://viewMap?sourceApplication=OpenTagViewer&poiname=%s&lat=%.6f&lon=%.6f&dev=0",
                    encodedName, gcj[0], gcj[1])));
            fallback = new Intent(Intent.ACTION_VIEW, Uri.parse(String.format(
                    Locale.US,
                    "https://uri.amap.com/marker?position=%.6f,%.6f&name=%s&coordinate=gaode&callnative=1",
                    gcj[1], gcj[0], encodedName)));
        } else if ("baidu".equals(app)) {
            primary = new Intent(Intent.ACTION_VIEW, Uri.parse(String.format(
                    Locale.US,
                    "baidumap://map/marker?location=%.6f,%.6f&title=%s&coord_type=gcj02&src=OpenTagViewer",
                    gcj[0], gcj[1], encodedName)));
            fallback = new Intent(Intent.ACTION_VIEW, Uri.parse(String.format(
                    Locale.US,
                    "https://api.map.baidu.com/marker?location=%.6f,%.6f&title=%s&output=html&coord_type=gcj02",
                    gcj[0], gcj[1], encodedName)));
        } else {
            primary = new Intent(Intent.ACTION_VIEW, Uri.parse(String.format(
                    Locale.US,
                    "geo:%.6f,%.6f?q=%.6f,%.6f(%s)",
                    wgsLat, wgsLng, wgsLat, wgsLng, encodedName)));
        }

        try {
            this.activity.startActivity(primary);
        } catch (Exception e) {
            if (fallback != null) {
                try {
                    this.activity.startActivity(fallback);
                    return;
                } catch (Exception ignored) {
                    // Fall through to generic geo chooser.
                }
            }
            try {
                final Intent generic = new Intent(Intent.ACTION_VIEW, Uri.parse(String.format(
                        Locale.US,
                        "geo:%.6f,%.6f?q=%.6f,%.6f(%s)",
                        wgsLat, wgsLng, wgsLat, wgsLng, encodedName)));
                this.activity.startActivity(Intent.createChooser(generic, name));
            } catch (Exception ex) {
                Log.w(TAG, "No external map handler available", ex);
            }
        }
    }

    private final class Bridge {
        @JavascriptInterface
        public void onReady() {
            mainHandler.post(() -> {
                if (destroyed || webView == null) {
                    return;
                }
                pageReady = true;
                pushTheme();
                pushPhoneLocation();
                if (lastStateJson != null) {
                    webView.evaluateJavascript(
                            "if(window.AppDashboard)window.AppDashboard.setState(" + lastStateJson + ");",
                            null);
                }
            });
        }

        @JavascriptInterface
        public void refreshAll() {
            mainHandler.post(host::onDashboardRefreshAll);
        }

        @JavascriptInterface
        public void loadTracks(final String beaconId, final String rangeKey, final boolean fetchRemote) {
            loadTracksAsync(beaconId, rangeKey, fetchRemote, false);
        }

        @JavascriptInterface
        public void loadTracksMode(
                final String beaconId,
                final String rangeKey,
                final boolean fetchRemote,
                final boolean fullBackfill) {
            loadTracksAsync(beaconId, rangeKey, fetchRemote, fullBackfill);
        }

        @JavascriptInterface
        public void toggleRing(final String beaconId) {
            mainHandler.post(() -> host.onDashboardToggleRing(beaconId));
        }

        @JavascriptInterface
        public void openExternalMap(final String name, final double lat, final double lng, final String app) {
            mainHandler.post(() -> openExternalMapApp(name, lat, lng, app));
        }

        @JavascriptInterface
        public void openHistory(final String beaconId, final double lat, final double lng) {
            mainHandler.post(() -> host.onDashboardOpenHistory(beaconId, lat, lng));
        }

        @JavascriptInterface
        public void openDeviceInfo(final String beaconId) {
            mainHandler.post(() -> host.onDashboardOpenDeviceInfo(beaconId));
        }

        @JavascriptInterface
        public void openImport(final String mode) {
            mainHandler.post(() -> host.onDashboardOpenImport(mode));
        }

        @JavascriptInterface
        public void openMyDevices() {
            mainHandler.post(host::onDashboardOpenMyDevices);
        }

        @JavascriptInterface
        public void openSettings() {
            mainHandler.post(host::onDashboardOpenSettings);
        }

        @JavascriptInterface
        public void exportLogs() {
            mainHandler.post(host::onDashboardExportLogs);
        }

        @JavascriptInterface
        public void recenterPhone() {
            mainHandler.post(DashboardController.this::pushPhoneLocation);
        }
    }
}
