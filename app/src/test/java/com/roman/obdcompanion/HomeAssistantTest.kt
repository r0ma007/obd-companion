package com.roman.obdcompanion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Home Assistant payload / threshold / URL validation (v1.3). */
class HomeAssistantTest {

    @Test fun payloadIncludesAllValidFields() {
        val json = HaLogic.payload(29.5, 62.8, 41135.0, 0L)
        assertNotNull(json)
        assertTrue(json!!.contains("\"fuel_liters\":29.5"))
        assertTrue(json.contains("\"fuel_pct\":62.8"))
        assertTrue(json.contains("\"odometer_km\":41135"))
        assertTrue(json.contains("\"updated_at\":\"1970-01-01T00:00:00Z\""))
    }

    @Test fun payloadOmitsInvalidOptionalFields() {
        val json = HaLogic.payload(10.0, null, -5.0, 1000L)!!
        assertTrue(json.contains("\"fuel_liters\":10"))
        assertFalse(json.contains("fuel_pct"))
        assertFalse(json.contains("odometer_km"))
        val json2 = HaLogic.payload(10.0, 150.0, 3_000_000.0, 1000L)!!
        assertFalse(json2.contains("fuel_pct"))
        assertFalse(json2.contains("odometer_km"))
    }

    @Test fun payloadNullWithoutValidFuel() {
        assertNull(HaLogic.payload(null, 50.0, 1000.0, 0L))
        assertNull(HaLogic.payload(-1.0, 50.0, 1000.0, 0L))
        assertNull(HaLogic.payload(Double.NaN, 50.0, 1000.0, 0L))
        assertNull(HaLogic.payload(500.0, 50.0, 1000.0, 0L))
    }

    @Test fun urlValidation() {
        assertNull(HaLogic.validateUrl("https://hooks.nabu.casa/abc123"))
        assertNull(HaLogic.validateUrl("  https://example.duckdns.org:8123/api/webhook/xyz  "))
        assertNotNull(HaLogic.validateUrl(""))
        assertNotNull(HaLogic.validateUrl("http://hooks.nabu.casa/abc")) // HTTPS only
        assertNotNull(HaLogic.validateUrl("hooks.nabu.casa/abc"))
        assertNotNull(HaLogic.validateUrl("https://"))
        assertNotNull(HaLogic.validateUrl("https://exa mple.com/hook"))
        assertNotNull(HaLogic.validateUrl("https://user:pass@example.com/hook"))
        assertNotNull(HaLogic.validateUrl("ftp://example.com/hook"))
    }

    @Test fun finalSendOnAnyChange() {
        // v1.4: trip-end snapshot goes out on ANY fuel/odometer change,
        // however small — a short trip must not leave HA stale.
        val t = 1_000_000L
        fun final(lastL: Double?, lastOdo: Double?, newL: Double?, newOdo: Double?) =
            HaLogic.decideSend(HaLogic.Reason.FINAL, lastL, lastOdo, t, newL, newOdo, t + 60_000)
        assertTrue(final(27.5, 41156.0, 27.4, 41156.0))   // 0.1 L drop
        assertTrue(final(27.5, 41156.0, 27.5, 41156.4))   // odometer only, 0.4 km
        assertTrue(final(27.5, 41156.0, 27.6, 41157.0))   // refuel + drive
        assertTrue(final(null, null, 27.5, 41156.0))       // nothing sent yet
        assertFalse(final(27.5, 41156.0, 27.5, 41156.0))  // identical: no duplicate
        assertFalse(final(27.5, 41156.0, null, 41157.0))   // no valid fuel
    }

    @Test fun periodicPolicySimpleNotExcessive() {
        // v1.5.1: at most every 5 min, only on change; first send always.
        val t = 1_000_000L
        fun periodic(lastL: Double?, lastOdo: Double?, lastAt: Long, newL: Double?, newOdo: Double?, now: Long) =
            HaLogic.decideSend(HaLogic.Reason.PERIODIC, lastL, lastOdo, lastAt, newL, newOdo, now)
        assertTrue(periodic(null, null, 0, 27.5, 41156.0, t))                    // first
        assertFalse(periodic(27.5, 41156.0, t, 27.4, 41157.0, t + 60_000))       // changed but <5 min
        assertTrue(periodic(27.5, 41156.0, t, 27.4, 41156.0, t + 5 * 60_000))    // 5 min + fuel change
        assertTrue(periodic(27.5, 41156.0, t, 27.5, 41158.0, t + 6 * 60_000))    // odo-only change
        assertFalse(periodic(27.5, 41156.0, t, 27.5, 41156.0, t + 60 * 60_000))  // parked, no change: nothing
        assertFalse(periodic(27.5, 41156.0, t, null, 41160.0, t + 6 * 60_000))   // no valid fuel
    }

    @Test fun iso8601Format() {
        assertEquals("1970-01-01T00:00:00Z", HaLogic.iso8601(0L))
        assertTrue(HaLogic.iso8601(1_700_000_000_000L).startsWith("2023-11-14T"))
    }
}
