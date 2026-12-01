package dev.wander.android.opentagviewer.util.geo;

/**
 * WGS-84 and GCJ-02 coordinate transforms plus great-circle distance helpers.
 *
 * <p>All stored FindMy coordinates remain WGS-84; GCJ-02 offset is applied only
 * at the Chinese basemap and AMap geocoding boundaries.
 */
public final class GeoCoordUtil {
    private static final double EARTH_RADIUS_METERS = 6378137.0;
    private static final double EE = 0.00669342162296594323;

    private GeoCoordUtil() {
    }

    public static boolean isInChina(final double lat, final double lng) {
        return lng >= 72.004 && lng <= 137.8347 && lat >= 0.8293 && lat <= 55.8271;
    }

    public static double[] wgs84ToGcj02(final double lat, final double lng) {
        if (!isInChina(lat, lng)) {
            return new double[]{lat, lng};
        }
        double dLat = transformLat(lng - 105.0, lat - 35.0);
        double dLng = transformLng(lng - 105.0, lat - 35.0);
        final double radLat = lat / 180.0 * Math.PI;
        double magic = Math.sin(radLat);
        magic = 1.0 - EE * magic * magic;
        final double sqrtMagic = Math.sqrt(magic);
        dLat = (dLat * 180.0) / ((EARTH_RADIUS_METERS * (1.0 - EE)) / (magic * sqrtMagic) * Math.PI);
        dLng = (dLng * 180.0) / (EARTH_RADIUS_METERS / sqrtMagic * Math.cos(radLat) * Math.PI);
        return new double[]{lat + dLat, lng + dLng};
    }

    public static double[] gcj02ToWgs84(final double gcjLat, final double gcjLng) {
        if (!isInChina(gcjLat, gcjLng)) {
            return new double[]{gcjLat, gcjLng};
        }
        final double[] approx = wgs84ToGcj02(gcjLat, gcjLng);
        final double dLat = approx[0] - gcjLat;
        final double dLng = approx[1] - gcjLng;
        return new double[]{gcjLat - dLat, gcjLng - dLng};
    }

    public static double haversineMeters(
            final double lat1,
            final double lng1,
            final double lat2,
            final double lng2) {
        final double r = 6371000.0;
        final double phi1 = Math.toRadians(lat1);
        final double phi2 = Math.toRadians(lat2);
        final double dPhi = Math.toRadians(lat2 - lat1);
        final double dLambda = Math.toRadians(lng2 - lng1);
        final double a = Math.sin(dPhi / 2.0) * Math.sin(dPhi / 2.0)
                + Math.cos(phi1) * Math.cos(phi2)
                * Math.sin(dLambda / 2.0) * Math.sin(dLambda / 2.0);
        final double c = 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(1.0 - a));
        return r * c;
    }

    private static double transformLat(final double x, final double y) {
        double ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * Math.sqrt(Math.abs(x));
        ret += (20.0 * Math.sin(6.0 * x * Math.PI) + 20.0 * Math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0;
        ret += (20.0 * Math.sin(y * Math.PI) + 40.0 * Math.sin(y / 3.0 * Math.PI)) * 2.0 / 3.0;
        ret += (160.0 * Math.sin(y / 12.0 * Math.PI) + 320.0 * Math.sin(y * Math.PI / 30.0)) * 2.0 / 3.0;
        return ret;
    }

    private static double transformLng(final double x, final double y) {
        double ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * Math.sqrt(Math.abs(x));
        ret += (20.0 * Math.sin(6.0 * x * Math.PI) + 20.0 * Math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0;
        ret += (20.0 * Math.sin(x * Math.PI) + 40.0 * Math.sin(x / 3.0 * Math.PI)) * 2.0 / 3.0;
        ret += (150.0 * Math.sin(x / 12.0 * Math.PI) + 300.0 * Math.sin(x / 30.0 * Math.PI)) * 2.0 / 3.0;
        return ret;
    }
}
