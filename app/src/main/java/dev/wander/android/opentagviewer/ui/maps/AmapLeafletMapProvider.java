package dev.wander.android.opentagviewer.ui.maps;

import static android.Manifest.permission.ACCESS_COARSE_LOCATION;
import static android.Manifest.permission.ACCESS_FINE_LOCATION;
import static android.content.pm.PackageManager.PERMISSION_GRANTED;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.location.Location;
import android.location.LocationManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Keyless Leaflet map provider using AMap, Esri, and OSM German mirror tiles.
 *
 * <p>Accepts WGS-84 coordinates throughout {@link IMapProvider} and performs GCJ-02 offset
 * inside {@code assets/map/leaflet_provider.html} whenever Chinese AMap tiles are active.
 */
public class AmapLeafletMapProvider implements IMapProvider {
    private static final String TAG = AmapLeafletMapProvider.class.getSimpleName();
    private static final String ASSET_URL = "file:///android_asset/map/leaflet_provider.html";

    private Activity activity;
    private WebView webView;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<String> pendingScripts = new ArrayList<>();

    private boolean pageReady = false;
    private boolean destroyed = false;
    private OnMapReadyCallback readyCallback;
    private OnMapClickListener onMapClickListener;
    private OnMarkerClickListener onMarkerClickListener;
    private MapStyle currentStyle = MapStyle.FOLLOW_SYSTEM;
    private CameraPosition cameraPosition = new CameraPosition(35.0, 105.0, 4.0f);

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    public void initialize(
            final Activity activity,
            final int containerViewId,
            final OnMapReadyCallback callback) {
        this.activity = activity;
        this.readyCallback = callback;
        this.destroyed = false;
        this.pageReady = false;
        this.pendingScripts.clear();

        final ViewGroup container = activity.findViewById(containerViewId);
        this.webView = new WebView(activity);
        final WebSettings settings = this.webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        this.webView.setBackgroundColor(Color.TRANSPARENT);
        this.webView.addJavascriptInterface(new Bridge(), "AndroidMapBridge");
        this.webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(final WebView view, final String url) {
                super.onPageFinished(view, url);
                applyDarkMode();
            }
        });

        if (container != null) {
            container.removeAllViews();
            container.addView(this.webView, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
        }
        this.webView.loadUrl(ASSET_URL);
    }

    @Override
    public void setMapStyle(final MapStyle mapStyle) {
        this.currentStyle = mapStyle != null ? mapStyle : MapStyle.FOLLOW_SYSTEM;
        this.applyDarkMode();
    }

    private void applyDarkMode() {
        if (this.activity == null) {
            return;
        }
        final boolean dark;
        if (this.currentStyle == MapStyle.DARK) {
            dark = true;
        } else if (this.currentStyle == MapStyle.LIGHT) {
            dark = false;
        } else {
            final int mask = this.activity.getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK;
            dark = mask == Configuration.UI_MODE_NIGHT_YES;
        }
        this.evalJs("if(window.MapBridgeApi)window.MapBridgeApi.setDark(" + dark + ");");
    }

    @Override
    public String addMarker(final MapMarker marker) {
        if (marker == null) {
            return null;
        }
        final String id = marker.getId() != null ? marker.getId() : UUID.randomUUID().toString();
        try {
            final JSONObject payload = new JSONObject();
            payload.put("id", id);
            payload.put("lat", marker.getLatitude());
            payload.put("lng", marker.getLongitude());
            if (marker.getTitle() != null) {
                payload.put("title", marker.getTitle());
            }
            if (marker.getSnippet() != null) {
                payload.put("snippet", marker.getSnippet());
            }
            payload.put("visible", marker.isVisible());
            payload.put("alpha", marker.getAlpha());
            payload.put("zIndex", marker.getZIndex());
            payload.put("color", colorHex(marker.getMarkerColor() != 0 ? marker.getMarkerColor() : 0xFF2563EB));

            Bitmap bmp = marker.getIconBitmap();
            if (bmp == null && marker.getIconResourceId() != 0 && this.activity != null) {
                bmp = drawableToBitmap(ContextCompat.getDrawable(this.activity, marker.getIconResourceId()));
            }
            if (bmp != null) {
                final float density = this.activity != null
                        ? Math.max(1.0f, this.activity.getResources().getDisplayMetrics().density)
                        : 2.5f;
                payload.put("iconBase64", encodePngBase64(bmp));
                payload.put("iconW", Math.max(20, Math.round(bmp.getWidth() / density)));
                payload.put("iconH", Math.max(20, Math.round(bmp.getHeight() / density)));
            }

            this.evalJs("if(window.MapBridgeApi)window.MapBridgeApi.addMarker(" + payload + ");");
        } catch (Exception e) {
            Log.e(TAG, "Failed to serialize marker", e);
        }
        return id;
    }

    @Override
    public void removeMarker(final String markerId) {
        if (markerId == null) {
            return;
        }
        this.evalJs("if(window.MapBridgeApi)window.MapBridgeApi.removeMarker("
                + JSONObject.quote(markerId) + ");");
    }

    @Override
    public void setMarkerZIndex(final String markerId, final float zIndex) {
        if (markerId == null) {
            return;
        }
        this.evalJs(String.format(
                Locale.US,
                "if(window.MapBridgeApi)window.MapBridgeApi.setMarkerZIndex(%s,%.3f);",
                JSONObject.quote(markerId),
                zIndex));
    }

    @Override
    public void clearMarkers() {
        this.evalJs("if(window.MapBridgeApi)window.MapBridgeApi.clearMarkers();");
    }

    @Override
    public String addPolyline(final MapPolyline polyline) {
        if (polyline == null || polyline.getPoints() == null || polyline.getPoints().isEmpty()) {
            return null;
        }
        final String id = polyline.getId() != null ? polyline.getId() : UUID.randomUUID().toString();
        try {
            final JSONArray pts = new JSONArray();
            for (MapPolyline.LatLng pt : polyline.getPoints()) {
                final JSONArray pair = new JSONArray();
                pair.put(pt.getLatitude());
                pair.put(pt.getLongitude());
                pts.put(pair);
            }
            final JSONObject payload = new JSONObject();
            payload.put("id", id);
            payload.put("points", pts);
            payload.put("color", colorHex(polyline.getColor()));
            final float density = this.activity != null
                    ? Math.max(1.0f, this.activity.getResources().getDisplayMetrics().density)
                    : 2.5f;
            payload.put("width", Math.max(2.0f, polyline.getWidth() / density));
            payload.put("alpha", polyline.getAlpha());
            payload.put("visible", polyline.isVisible());
            payload.put("dotted", polyline.isDotted());
            this.evalJs("if(window.MapBridgeApi)window.MapBridgeApi.addPolyline(" + payload + ");");
        } catch (Exception e) {
            Log.e(TAG, "Failed to serialize polyline", e);
        }
        return id;
    }

    @Override
    public void removePolyline(final String polylineId) {
        if (polylineId == null) {
            return;
        }
        this.evalJs("if(window.MapBridgeApi)window.MapBridgeApi.removePolyline("
                + JSONObject.quote(polylineId) + ");");
    }

    @Override
    public void clearPolylines() {
        this.evalJs("if(window.MapBridgeApi)window.MapBridgeApi.clearPolylines();");
    }

    @Override
    public void moveCamera(final double latitude, final double longitude, final float zoom) {
        this.cameraPosition = new CameraPosition(latitude, longitude, zoom);
        this.evalJs(String.format(
                Locale.US,
                "if(window.MapBridgeApi)window.MapBridgeApi.moveCamera(%.7f,%.7f,%.2f,false);",
                latitude,
                longitude,
                zoom));
    }

    @Override
    public void animateCamera(
            final double latitude,
            final double longitude,
            final float zoom,
            final Runnable callback) {
        this.cameraPosition = new CameraPosition(latitude, longitude, zoom);
        this.evalJs(String.format(
                Locale.US,
                "if(window.MapBridgeApi)window.MapBridgeApi.moveCamera(%.7f,%.7f,%.2f,true);",
                latitude,
                longitude,
                zoom));
        if (callback != null) {
            this.mainHandler.postDelayed(callback, 260L);
        }
    }

    @Override
    public void setOnMapClickListener(final OnMapClickListener listener) {
        this.onMapClickListener = listener;
    }

    @Override
    public void setOnMarkerClickListener(final OnMarkerClickListener listener) {
        this.onMarkerClickListener = listener;
    }

    @Override
    public void setPadding(final int left, final int top, final int right, final int bottom) {
        this.evalJs(String.format(
                Locale.US,
                "if(window.MapBridgeApi)window.MapBridgeApi.setPadding(%d,%d);",
                top,
                bottom));
    }

    @Override
    public CameraPosition getCameraPosition() {
        return this.cameraPosition;
    }

    @Override
    public void setMyLocationButtonEnabled(final boolean enabled) {
        // Handled natively in host UI when needed.
    }

    @Override
    public void setMyLocationEnabled(final boolean enabled) {
        if (this.activity == null) {
            return;
        }
        if (!enabled) {
            this.evalJs("if(window.MapBridgeApi)window.MapBridgeApi.setMyLocation(false,0,0);");
            return;
        }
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
                        "if(window.MapBridgeApi)window.MapBridgeApi.setMyLocation(true,%.7f,%.7f);",
                        best.getLatitude(),
                        best.getLongitude()));
            }
        } catch (SecurityException ignored) {
            // Permission may have been revoked between check and read.
        }
    }

    @Override
    public void setRotateGesturesEnabled(final boolean enabled) {
        // Leaflet mobile pinch-zoom handles gestures natively.
    }

    @Override
    public void setCompassEnabled(final boolean enabled) {
        // Not shown in Leaflet view.
    }

    @Override
    public void setMapToolbarEnabled(final boolean enabled) {
        // Layer switcher replaces third-party toolbar.
    }

    @Override
    public void clear() {
        this.evalJs("if(window.MapBridgeApi)window.MapBridgeApi.clear();");
    }

    @Override
    public View getMapView() {
        return this.webView;
    }

    @Override
    public void onResume() {
        if (this.webView != null && !this.destroyed) {
            this.webView.onResume();
        }
    }

    @Override
    public void onPause() {
        if (this.webView != null && !this.destroyed) {
            this.webView.onPause();
        }
    }

    @Override
    public void onDestroy() {
        this.destroyed = true;
        this.pageReady = false;
        this.pendingScripts.clear();
        if (this.webView != null) {
            final ViewGroup parent = (ViewGroup) this.webView.getParent();
            if (parent != null) {
                parent.removeView(this.webView);
            }
            this.webView.removeJavascriptInterface("AndroidMapBridge");
            this.webView.destroy();
            this.webView = null;
        }
    }

    private void evalJs(final String script) {
        this.mainHandler.post(() -> {
            if (this.destroyed || this.webView == null) {
                return;
            }
            if (!this.pageReady) {
                this.pendingScripts.add(script);
                return;
            }
            this.webView.evaluateJavascript(script, null);
        });
    }

    private static String colorHex(final int colorInt) {
        return String.format(Locale.US, "#%06X", 0xFFFFFF & colorInt);
    }

    private static String encodePngBase64(final Bitmap bitmap) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
    }

    private static Bitmap drawableToBitmap(final Drawable drawable) {
        if (drawable == null) {
            return null;
        }
        final int w = Math.max(drawable.getIntrinsicWidth(), 48);
        final int h = Math.max(drawable.getIntrinsicHeight(), 48);
        final Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        final Canvas canvas = new Canvas(bmp);
        drawable.setBounds(0, 0, canvas.getWidth(), canvas.getHeight());
        drawable.draw(canvas);
        return bmp;
    }

    private final class Bridge {
        @JavascriptInterface
        public void onReady() {
            mainHandler.post(() -> {
                if (destroyed || webView == null) {
                    return;
                }
                pageReady = true;
                applyDarkMode();
                for (String pending : new ArrayList<>(pendingScripts)) {
                    webView.evaluateJavascript(pending, null);
                }
                pendingScripts.clear();
                if (readyCallback != null) {
                    readyCallback.onMapReady(AmapLeafletMapProvider.this);
                }
            });
        }

        @JavascriptInterface
        public void onMapClick(final double lat, final double lng) {
            mainHandler.post(() -> {
                if (onMapClickListener != null) {
                    onMapClickListener.onMapClick(lat, lng);
                }
            });
        }

        @JavascriptInterface
        public void onMarkerClick(final String markerId) {
            mainHandler.post(() -> {
                if (onMarkerClickListener != null) {
                    onMarkerClickListener.onMarkerClick(markerId);
                }
            });
        }

        @JavascriptInterface
        public void onCameraChanged(final double lat, final double lng, final float zoom) {
            cameraPosition = new CameraPosition(lat, lng, zoom);
        }
    }
}
