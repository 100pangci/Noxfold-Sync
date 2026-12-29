package com.nutomic.syncthingandroid.service

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartPreferencesTest {
    @Test
    fun backupRoundTripKeepsSettingsAndDropsCoreIdentityAndTimingState() {
        val settings = mapOf(
            Constants.PREF_RUN_AS_ROOT to true,
            Constants.PREF_RUN_ON_TIME_SCHEDULE to true,
            Constants.PREF_SLEEP_INTERVAL_MINUTES to "180",
            SmartPreferences.ENABLED to true,
            SmartParameter.INTERVAL.key to 45,
        )
        val runtime = mapOf(
            Constants.PREF_LAST_CORE_RUN_AS_ROOT to true,
            Constants.PREF_LAST_RUN_TIME to 20_000L,
            Constants.PREF_BTNSTATE_FORCE_START_STOP to Constants.BTNSTATE_FORCE_START,
        )
        val bytes = ByteArrayOutputStream()
        ObjectOutputStream(bytes).use { it.writeObject(ConfigBackupManager.userPreferences(settings + runtime)) }
        val restored = ObjectInputStream(ByteArrayInputStream(bytes.toByteArray())).use { it.readObject() }
        assertEquals(settings, restored)
    }

    @Test
    fun oldPreferencesKeepScheduleAndDoNotEnableSmartSync() {
        val old = mutableMapOf<String, Any>(
            Constants.PREF_RUN_ON_TIME_SCHEDULE to true,
            Constants.PREF_SYNC_DURATION_MINUTES to "10",
            Constants.PREF_SLEEP_INTERVAL_MINUTES to "120",
        )
        val before = old.toMap()
        SmartPreferences.sanitizeImport(old)
        assertEquals(before, old)
        val defaults = SmartPreferences.from(old)
        assertFalse(defaults.enabled)
        assertTrue(defaults.onWifi && defaults.allowCharging)
        assertEquals(15_000L, defaults.debounceMs)
        assertEquals(60_000L, defaults.idleMs)
        assertEquals(1_800_000L, defaults.intervalMs)
        assertEquals(120_000L, defaults.offlineMs)
        assertEquals(20, defaults.minBattery)
    }

    @Test
    fun invalidInputAndDamagedBackupFallBackToSameDefaults() {
        for (parameter in SmartParameter.entries) {
            val low = parameter.range.first
            val high = parameter.range.last
            assertEquals(low, parameter.parse("  $low "))
            assertEquals(high, parameter.parse(high.toString()))
            val invalid = listOf("", "-1", " ", "1.5", "60s", "2147483648", "${low - 1}", "${high + 1}")
            invalid.forEach { assertNull(parameter.parse(it)) }
            for (bad in invalid + listOf<Any>(true, 2.3f, Long.MAX_VALUE, Int.MAX_VALUE, setOf("1"))) {
                val values = mutableMapOf(parameter.key to bad, SmartPreferences.ENABLED to "true")
                assertEquals(SmartPreferences(), SmartPreferences.from(values))
                SmartPreferences.sanitizeImport(values)
                assertEquals(mapOf(parameter.key to parameter.default), values)
            }
        }
    }

    @Test
    fun importedUnitsAreConvertedOnlyAfterValidation() {
        val values = mutableMapOf<String, Any>(
            SmartPreferences.ENABLED to true,
            SmartPreferences.ALLOW_CHARGING to false,
            SmartPreferences.ON_WIFI to false,
            SmartParameter.DEBOUNCE.key to "3",
            SmartParameter.IDLE.key to 45,
            SmartParameter.INTERVAL.key to 1440,
            SmartParameter.OFFLINE.key to "30",
            SmartParameter.BATTERY.key to 100,
        )
        assertEquals(SmartPreferences.KEYS, values.keys)
        SmartPreferences.sanitizeImport(values)
        assertEquals(3, values[SmartParameter.DEBOUNCE.key])
        assertEquals(30, values[SmartParameter.OFFLINE.key])
        assertEquals(
            SmartPreferences(true, false, false, 3000, 45_000, 86_400_000, 1_800_000, 100),
            SmartPreferences.from(values),
        )
    }
}
