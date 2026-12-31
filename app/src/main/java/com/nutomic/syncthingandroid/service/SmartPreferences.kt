package com.nutomic.syncthingandroid.service

import android.content.SharedPreferences

/** Values are stored in the units shown in Settings and converted once at the scheduler boundary. */
internal enum class SmartParameter(val key: String, val default: Int, val range: IntRange) {
    DEBOUNCE("smart_debounce_seconds", 15, 1..60),
    IDLE("smart_idle_seconds", 60, 15..900),
    INTERVAL("smart_interval_minutes", 30, 15..1440),
    OFFLINE("smart_offline_minutes", 2, 1..30),
    BATTERY("smart_min_battery", 20, 1..100);

    fun parse(text: String): Int? = text.trim().toIntOrNull()?.takeIf { it in range }

    fun value(raw: Any?): Int = when (raw) {
        is Int -> raw.takeIf { it in range }
        is String -> parse(raw)
        else -> null
    } ?: default
}

data class SmartPreferences(
    val enabled: Boolean = false,
    val onWifi: Boolean = true,
    val allowCharging: Boolean = true,
    val debounceMs: Long = SmartParameter.DEBOUNCE.default * 1000L,
    val idleMs: Long = SmartParameter.IDLE.default * 1000L,
    val intervalMs: Long = SmartParameter.INTERVAL.default * 60_000L,
    val offlineMs: Long = SmartParameter.OFFLINE.default * 60_000L,
    val minBattery: Int = SmartParameter.BATTERY.default,
) {
    companion object {
        const val ENABLED = "smart_enabled"
        const val ON_WIFI = "smart_on_wifi"
        const val ALLOW_CHARGING = "smart_allow_charging"
        private val switches = setOf(ENABLED, ON_WIFI, ALLOW_CHARGING)
        val KEYS = switches + SmartParameter.entries.map { it.key }

        fun read(prefs: SharedPreferences): SmartPreferences = from(prefs.all)

        internal fun from(values: Map<String, *>): SmartPreferences {
            fun SmartParameter.read() = value(values[key])
            return SmartPreferences(
                enabled = values[ENABLED] as? Boolean ?: false,
                onWifi = values[ON_WIFI] as? Boolean ?: true,
                allowCharging = values[ALLOW_CHARGING] as? Boolean ?: true,
                debounceMs = SmartParameter.DEBOUNCE.read() * 1000L,
                idleMs = SmartParameter.IDLE.read() * 1000L,
                intervalMs = SmartParameter.INTERVAL.read() * 60_000L,
                offlineMs = SmartParameter.OFFLINE.read() * 60_000L,
                minBattery = SmartParameter.BATTERY.read(),
            )
        }

        /** Normalize before committing so typed Compose preferences can always read the result. */
        internal fun sanitizeImport(values: MutableMap<String, Any>) {
            for (key in switches) {
                if (values[key] !is Boolean) values.remove(key)
            }
            for (parameter in SmartParameter.entries) {
                val raw = values[parameter.key] ?: continue
                values[parameter.key] = parameter.value(raw)
            }
        }
    }
}
