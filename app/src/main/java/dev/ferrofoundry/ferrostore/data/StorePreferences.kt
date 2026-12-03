package dev.ferrofoundry.ferrostore.data

import android.content.Context

class StorePreferences(context: Context) {

    private val prefs = context.getSharedPreferences("ferrostore_prefs", Context.MODE_PRIVATE)

    var adbHost: String
        get() = prefs.getString("adb_host", "127.0.0.1") ?: "127.0.0.1"
        set(value) = prefs.edit().putString("adb_host", value.trim().ifEmpty { "127.0.0.1" }).apply()

    var adbPort: Int
        get() = prefs.getInt("adb_port", 5555)
        set(value) = prefs.edit().putInt("adb_port", value.coerceIn(1, 65535)).apply()

    var strictTvFilter: Boolean
        get() = prefs.getBoolean("strict_tv_filter", true)
        set(value) = prefs.edit().putBoolean("strict_tv_filter", value).apply()

    var auroraDispenserUrl: String
        get() = prefs.getString("aurora_dispenser_url", "https://auroraoss.com/api/auth")
            ?: "https://auroraoss.com/api/auth"
        set(value) = prefs.edit().putString("aurora_dispenser_url", value.trim()).apply()
}
