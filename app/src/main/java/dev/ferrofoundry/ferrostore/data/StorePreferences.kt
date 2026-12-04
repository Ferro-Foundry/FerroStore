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
        get() = prefs.getBoolean("strict_tv_filter", false)
        set(value) = prefs.edit().putBoolean("strict_tv_filter", value).apply()

    var aspectSafeMode: Boolean
        get() = prefs.getBoolean("force_landscape_mobile", true)
        set(value) = prefs.edit().putBoolean("force_landscape_mobile", value).apply()

    var auroraDispenserUrl: String
        get() = prefs.getString("aurora_dispenser_url", "https://auroraoss.com/api/auth")
            ?: "https://auroraoss.com/api/auth"
        set(value) = prefs.edit().putString("aurora_dispenser_url", value.trim()).apply()

    var playAuthEmail: String
        get() = prefs.getString("play_auth_email", "") ?: ""
        set(value) = prefs.edit().putString("play_auth_email", value).apply()

    var playAuthToken: String
        get() = prefs.getString("play_auth_token", "") ?: ""
        set(value) = prefs.edit().putString("play_auth_token", value).apply()

    var playGsfId: String
        get() = prefs.getString("play_gsf_id", "") ?: ""
        set(value) = prefs.edit().putString("play_gsf_id", value).apply()

    var playAuthMode: String
        get() = prefs.getString("play_auth_mode", "AURORA_ANON") ?: "AURORA_ANON"
        set(value) = prefs.edit().putString("play_auth_mode", value).apply()

    var lastFullSyncMs: Long
        get() = prefs.getLong("last_full_sync_ms", 0L)
        set(value) = prefs.edit().putLong("last_full_sync_ms", value).apply()

    var playProfileVersion: Int
        get() = prefs.getInt("play_profile_version", 1)
        set(value) = prefs.edit().putInt("play_profile_version", value).apply()

    var playCheckinToken: String
        get() = prefs.getString("play_checkin_token", "") ?: ""
        set(value) = prefs.edit().putString("play_checkin_token", value).apply()

    var playConfigToken: String
        get() = prefs.getString("play_config_token", "") ?: ""
        set(value) = prefs.edit().putString("play_config_token", value).apply()

    var playDfeCookie: String
        get() = prefs.getString("play_dfe_cookie", "") ?: ""
        set(value) = prefs.edit().putString("play_dfe_cookie", value).apply()

    var playPromptDone: Boolean
        get() = prefs.getBoolean("play_prompt_done", false)
        set(value) = prefs.edit().putBoolean("play_prompt_done", value).apply()

    fun playSessionJson(): String {
        val tok = playAuthToken.trim()
        if (tok.isEmpty()) return ""
        return org.json.JSONObject().apply {
            put("authToken", tok)
            put("gsfId", playGsfId.trim())
            put("deviceCheckinToken", playCheckinToken.trim())
            put("deviceConfigToken", playConfigToken.trim())
            put("dfeCookie", playDfeCookie.trim())
        }.toString()
    }
}
