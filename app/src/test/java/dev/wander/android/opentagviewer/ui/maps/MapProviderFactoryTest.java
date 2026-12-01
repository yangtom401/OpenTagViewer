package dev.wander.android.opentagviewer.ui.maps;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class MapProviderFactoryTest {

    private static final String A_REAL_KEY = "AIzaSyExampleExampleExampleExample123";

    @Test
    public void googleDefaultsToKeylessAmapProvider() {
        assertEquals(MapProviderFactory.PROVIDER_AMAP,
                MapProviderFactory.providerFor(MapProviderFactory.PROVIDER_GOOGLE, A_REAL_KEY));
    }

    @Test
    public void googleWithoutAUsableKeyUsesKeylessAmapProvider() {
        for (final String key : new String[]{null, "", "  ", "DEFAULT_API_KEY", "maps_key_default_value"}) {
            assertEquals("key: " + key, MapProviderFactory.PROVIDER_AMAP,
                    MapProviderFactory.providerFor(MapProviderFactory.PROVIDER_GOOGLE, key));
        }
    }

    @Test
    public void anUnsetOrUnknownProviderUsesKeylessAmapProvider() {
        assertEquals(MapProviderFactory.PROVIDER_AMAP,
                MapProviderFactory.providerFor(null, "DEFAULT_API_KEY"));
        assertEquals(MapProviderFactory.PROVIDER_AMAP,
                MapProviderFactory.providerFor("bing", null));
        assertEquals(MapProviderFactory.PROVIDER_AMAP,
                MapProviderFactory.providerFor("bing", A_REAL_KEY));
    }

    @Test
    public void amapAndOsmArePreservedWithoutGoogleKey() {
        assertEquals(MapProviderFactory.PROVIDER_AMAP,
                MapProviderFactory.providerFor(MapProviderFactory.PROVIDER_AMAP, null));
        assertEquals(MapProviderFactory.PROVIDER_OSM,
                MapProviderFactory.providerFor(MapProviderFactory.PROVIDER_OSM, null));
    }
}
