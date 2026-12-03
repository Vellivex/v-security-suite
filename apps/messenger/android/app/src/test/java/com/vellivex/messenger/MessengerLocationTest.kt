package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerLocationTest {
    @Test fun approximateAndPreciseGrantsUseDifferentPrecision() {
        val precise = locationFix(52.577884, -0.241238, 8.3f, true, 100)!!
        assertEquals("geo:52.57788,-0.24124;u=9", precise.point.geoUri)
        val coarse = locationFix(52.577884, -0.241238, 8.3f, false, 100)!!
        assertEquals("geo:52.58,-0.24;u=1500", coarse.point.geoUri)
        assertFalse(coarse.preciseGrant)
        assertTrue(precise.preciseGrant)
        assertEquals(coarse.point, MessengerLocation.parse(coarse.point.geoUri))
        assertEquals(coarse.point.geoUri, coarse.point.content().getString("geo_uri"))
        assertEquals("m.location", coarse.point.content().getString("msgtype"))
    }

    @Test fun rejectsStaleFutureAndMalformedLocations() {
        val fix = locationFix(-90.0, 180.0, null, true, 100)!!
        assertTrue(fix.fresh(100 + LOCATION_MAX_AGE_MS))
        assertFalse(fix.fresh(101 + LOCATION_MAX_AGE_MS))
        assertFalse(fix.fresh(99))
        assertFalse(fix.copy(elapsedMillis = 0).fresh(1))
        for (invalid in listOf("geo:91,0", "geo:0,-181", "geo:NaN,0", "geo:0,0?url=https://example.test",
            "https://example.test/1,2", "geo:3,4;u=-1", "geo:1,3\n", "geo:0,0;u=99999999")) {
            assertNull(invalid, MessengerLocation.parse(invalid))
        }
        assertNull(locationFix(Double.NaN, 0.0, null, true, 1))
        assertNull(locationFix(1.0, 1.0, Float.NaN, true, 1))
        assertEquals(MessengerLocation(0.0, -180.0, 5), MessengerLocation.parse("geo:0,-180;u=4.4"))
    }
}
