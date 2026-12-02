package dev.wander.android.opentagviewer.util.android;

import android.content.Context;
import android.location.Address;
import android.location.Geocoder;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import dev.wander.android.opentagviewer.util.geo.GeoCoordUtil;

/**
 * Keyless reverse geocoding backed by AMap web regeo ({@code ditu.amap.com/service/regeo})
 * for mainland China coordinates (with WGS-84 to GCJ-02 offset) and Photon (OSM) for
 * overseas coordinates or fallback, falling back to Android's platform {@link Geocoder}.
 */
public final class AmapFreeAddressLookup implements AddressLookup {
    private static final String TAG = AmapFreeAddressLookup.class.getSimpleName();
    private static final double AMAP_ROAD_MAX_METERS = 160.0;
    private static final int TIMEOUT_MS = 4500;
    private static final int SLOW_TIMEOUT_MS = 7000;
    private static final int MAX_CACHE_ENTRIES = 1500;
    private static final String USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36";

    private static final ConcurrentHashMap<String, String> SHARED_CACHE = new ConcurrentHashMap<>();
    private static final ExecutorService GEO_POOL = Executors.newFixedThreadPool(8);

    private final Locale locale;
    private final AddressLookup fallback;

    private AmapFreeAddressLookup(final Locale locale, final AddressLookup fallback) {
        this.locale = locale != null ? locale : Locale.getDefault();
        this.fallback = fallback;
    }

    public static AddressLookup withFallback(final Context context, final Locale locale) {
        final AddressLookup systemLookup = Geocoder.isPresent()
                ? AddressLookup.through(new Geocoder(context, locale))
                : null;
        return new AmapFreeAddressLookup(locale, systemLookup);
    }

    @Override
    public List<Address> getFromLocation(
            final double latitude,
            final double longitude,
            final int maxResults) throws IOException {
        final String resolved = resolveAddressText(latitude, longitude);
        if (resolved != null && !resolved.isBlank()) {
            final Address address = new Address(this.locale);
            address.setLatitude(latitude);
            address.setLongitude(longitude);
            address.setAddressLine(0, resolved);
            return Collections.singletonList(address);
        }

        if (this.fallback != null) {
            try {
                final List<Address> sys = this.fallback.getFromLocation(latitude, longitude, maxResults);
                if (sys != null && !sys.isEmpty()) {
                    return sys;
                }
            } catch (Exception e) {
                Log.w(TAG, "System geocoder fallback failed", e);
            }
        }
        return Collections.emptyList();
    }

    public static String getCachedAddressText(final double wgsLat, final double wgsLng) {
        final String key = String.format(Locale.US, "%.4f,%.4f", wgsLat, wgsLng);
        return SHARED_CACHE.get(key);
    }

    public static Map<String, String> resolveAddressesConcurrent(final List<double[]> wgsCoords) {
        final Map<String, String> out = new HashMap<>();
        final Map<String, double[]> uncached = new HashMap<>();
        for (final double[] pt : wgsCoords) {
            final String key = String.format(Locale.US, "%.4f,%.4f", pt[0], pt[1]);
            final String hit = SHARED_CACHE.get(key);
            if (hit != null) {
                out.put(key, hit);
            } else if (!uncached.containsKey(key)) {
                uncached.put(key, pt);
            }
        }
        if (uncached.isEmpty()) {
            return out;
        }
        final List<Callable<Map.Entry<String, String>>> tasks = new ArrayList<>(uncached.size());
        for (final Map.Entry<String, double[]> entry : uncached.entrySet()) {
            tasks.add(() -> Map.entry(
                    entry.getKey(),
                    Optional.ofNullable(resolveAddressText(entry.getValue()[0], entry.getValue()[1])).orElse("")));
        }
        try {
            final List<Future<Map.Entry<String, String>>> futures = GEO_POOL.invokeAll(tasks);
            for (final Future<Map.Entry<String, String>> f : futures) {
                try {
                    final Map.Entry<String, String> res = f.get();
                    out.put(res.getKey(), res.getValue());
                } catch (final Exception ignored) {
                    // Leave empty string on individual coordinate failure.
                }
            }
        } catch (final InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        return out;
    }

    public static String resolveAddressText(final double wgsLat, final double wgsLng) {
        final String key = String.format(Locale.US, "%.4f,%.4f", wgsLat, wgsLng);
        final String cached = SHARED_CACHE.get(key);
        if (cached != null) {
            return cached;
        }

        String addr = null;
        if (GeoCoordUtil.isInChina(wgsLat, wgsLng)) {
            addr = queryAmapFree(wgsLat, wgsLng);
        }
        if (addr == null || addr.isBlank()) {
            addr = queryPhoton(wgsLat, wgsLng);
        }

        if (addr != null && !addr.isBlank()) {
            if (SHARED_CACHE.size() >= MAX_CACHE_ENTRIES) {
                SHARED_CACHE.clear();
            }
            SHARED_CACHE.put(key, addr);
        }
        return addr;
    }

    private static String queryAmapFree(final double wgsLat, final double wgsLng) {
        try {
            final double[] gcj = GeoCoordUtil.wgs84ToGcj02(wgsLat, wgsLng);
            final String url = String.format(
                    Locale.US,
                    "https://ditu.amap.com/service/regeo?longitude=%.6f&latitude=%.6f",
                    gcj[1],
                    gcj[0]);
            final JSONObject json = fetchJson(url, "https://www.amap.com/", TIMEOUT_MS);
            if (json == null || !"1".equals(json.optString("status"))) {
                return null;
            }
            final JSONObject data = json.optJSONObject("data");
            if (data == null) {
                return null;
            }

            final String province = cleanStr(data.optString("province", ""));
            String city = cleanStr(data.optString("city", ""));
            if (city.isEmpty()) {
                city = province;
            }
            final String district = cleanStr(data.optString("district", ""));
            final String township = cleanStr(data.optString("township", ""));

            String street = "";
            String number = "";
            final JSONArray roads = data.optJSONArray("road_list");
            if (roads != null && roads.length() > 0) {
                final JSONObject r0 = roads.optJSONObject(0);
                if (r0 != null) {
                    final double dist = r0.optDouble("distance", 9999.0);
                    if (dist <= AMAP_ROAD_MAX_METERS) {
                        street = cleanStr(r0.optString("name", ""));
                    }
                }
            }
            if (!street.isEmpty()) {
                number = cleanStr(data.optString("hn", ""));
            }

            String poiSuffix = "";
            if (street.isEmpty()) {
                final String desc = cleanStr(data.optString("desc", ""));
                final String pos = cleanStr(data.optString("pos", ""));
                poiSuffix = !pos.isEmpty() ? pos : desc;
            }

            final String full = dedupeJoin(new String[]{
                    province,
                    city,
                    district,
                    township,
                    street + number,
                    poiSuffix
            });
            return full.isEmpty() ? null : full;
        } catch (Exception e) {
            Log.d(TAG, "AMap free regeo failed: " + e.getMessage());
            return null;
        }
    }

    private static String queryPhoton(final double wgsLat, final double wgsLng) {
        try {
            final String url = String.format(
                    Locale.US,
                    "https://photon.komoot.io/reverse?lat=%.6f&lon=%.6f&limit=1",
                    wgsLat,
                    wgsLng);
            final JSONObject json = fetchJson(url, "https://photon.komoot.io/", SLOW_TIMEOUT_MS);
            if (json == null) {
                return null;
            }
            final JSONArray features = json.optJSONArray("features");
            if (features == null || features.length() == 0) {
                return null;
            }
            final JSONObject props = features.getJSONObject(0).optJSONObject("properties");
            if (props == null) {
                return null;
            }

            final String state = cleanStr(props.optString("state", ""));
            String city = cleanStr(props.optString("city", ""));
            if (city.isEmpty()) {
                city = cleanStr(props.optString("county", ""));
            }
            final String district = cleanStr(props.optString("district", ""));
            String street = cleanStr(props.optString("street", ""));
            final String type = cleanStr(props.optString("type", ""));
            if (street.isEmpty() && ("street".equals(type) || "house".equals(type)
                    || "locality".equals(type) || "suburb".equals(type) || "district".equals(type))) {
                street = cleanStr(props.optString("name", ""));
            }
            final String number = cleanStr(props.optString("housenumber", ""));
            final String full = dedupeJoin(new String[]{state, city, district, street, number});
            return full.isEmpty() ? null : full;
        } catch (Exception e) {
            Log.d(TAG, "Photon regeo failed: " + e.getMessage());
            return null;
        }
    }

    private static JSONObject fetchJson(
            final String urlStr,
            final String referer,
            final int timeoutMs) throws IOException {
        HttpURLConnection conn = null;
        try {
            final URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setRequestProperty("Accept", "application/json");
            if (referer != null) {
                conn.setRequestProperty("Referer", referer);
            }
            final int status = conn.getResponseCode();
            if (status < 200 || status >= 300) {
                return null;
            }
            try (InputStream in = conn.getInputStream();
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                final byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                final String body = new String(out.toByteArray(), StandardCharsets.UTF_8);
                return new JSONObject(body);
            }
        } catch (Exception e) {
            if (e instanceof IOException) {
                throw (IOException) e;
            }
            throw new IOException(e);
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    static String dedupeJoin(final String[] parts) {
        final StringBuilder sb = new StringBuilder();
        for (String raw : parts) {
            final String p = raw == null ? "" : raw.trim();
            if (p.isEmpty()) {
                continue;
            }
            final String current = sb.toString();
            if (!current.isEmpty()) {
                if (current.contains(p)) {
                    continue;
                }
                if (p.contains(current)) {
                    sb.setLength(0);
                    sb.append(p);
                    continue;
                }
                final char last = current.charAt(current.length() - 1);
                final char first = p.charAt(0);
                if (!isCjk(last) || !isCjk(first)) {
                    sb.append(' ');
                }
            }
            sb.append(p);
        }
        return sb.toString();
    }

    private static String cleanStr(final String s) {
        if (s == null || "[]".equals(s.trim()) || "null".equals(s.trim())) {
            return "";
        }
        return s.trim();
    }

    private static boolean isCjk(final char ch) {
        return ch >= '\u4e00' && ch <= '\u9fff';
    }
}
