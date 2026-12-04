package dev.ferrofoundry.ferrostore.model

import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

enum class CatalogSource(val label: String) {
    FDROID("F-Droid"),
    OBTAINIUM("Obtainium"),
    PLAY("Play Store"),
    APTOIDE("Verified APK"),
    DIRECT("Direct URL")
}

enum class TvCompatTier(val badge: String, val sortRank: Int) {
    TV_NATIVE("TV Native", 0),
    TV_COMPATIBLE("TV Ready", 1),
    TOUCH_MOUSE("Phone / Tablet", 2)
}

data class StoreApp(
    val packageName: String,
    val name: String,
    val summary: String,
    val description: String,
    val category: String,
    val source: CatalogSource,
    val repoName: String,
    val versionName: String,
    val versionCode: Long,
    val downloadUrl: String,
    val sha256: String,
    val sizeBytes: Long,
    val iconUrl: String,
    val compatTier: TvCompatTier,
    val abis: String,
    val minSdk: Int,
    val updatedEpochMs: Long
) {
    companion object {
        fun parseJsonArray(rawJson: String): List<StoreApp> {
            val arr = JSONArray(rawJson)
            val list = ArrayList<StoreApp>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val srcStr = o.optString("source")
                val src = when (srcStr) {
                    "GITHUB", "OBTAINIUM" -> CatalogSource.OBTAINIUM
                    "PLAY", "AURORA" -> CatalogSource.PLAY
                    "APTOIDE" -> CatalogSource.APTOIDE
                    "DIRECT" -> CatalogSource.DIRECT
                    else -> CatalogSource.FDROID
                }
                list += StoreApp(
                    packageName = o.optString("packageName"),
                    name = o.optString("name"),
                    summary = o.optString("summary"),
                    description = o.optString("description"),
                    category = o.optString("category", "Open Source"),
                    source = src,
                    repoName = o.optString("repoName"),
                    versionName = o.optString("versionName"),
                    versionCode = o.optLong("versionCode"),
                    downloadUrl = o.optString("downloadUrl"),
                    sha256 = o.optString("sha256"),
                    sizeBytes = o.optLong("sizeBytes"),
                    iconUrl = o.optString("iconUrl"),
                    compatTier = runCatching { TvCompatTier.valueOf(o.optString("compatTier")) }.getOrDefault(TvCompatTier.TV_COMPATIBLE),
                    abis = o.optString("abis", "universal"),
                    minSdk = o.optInt("minSdk", 21),
                    updatedEpochMs = o.optLong("updatedEpochMs")
                )
            }
            return list
        }
    }
}

data class InstalledAppInfo(
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
    val isSystemApp: Boolean,
    val isTvNative: Boolean
)

data class TrackedGitHubRepo(
    val id: String,
    val ownerRepo: String,
    val packageName: String,
    val displayName: String,
    val category: String,
    val compatTier: TvCompatTier,
    val assetFilter: String = "",
    val enabled: Boolean = true
) {
    fun toJsonObject(): JSONObject = JSONObject().apply {
        put("ownerRepo", ownerRepo)
        put("packageName", packageName)
        put("displayName", displayName)
        put("category", category)
        put("compatTier", compatTier.name)
        put("assetFilter", assetFilter)
    }
}

data class FDroidRepoConfig(
    val id: String,
    val name: String,
    val baseUrl: String,
    val enabled: Boolean = true
)

data class DeviceProfile(
    val model: String,
    val sdkInt: Int,
    val supportedAbis: List<String>,
    val primaryAbi: String
) {
    val abisCsv: String get() = supportedAbis.joinToString(",")

    companion object {
        fun detect(): DeviceProfile {
            val abis = Build.SUPPORTED_ABIS?.toList().orEmpty().ifEmpty { listOf("armeabi-v7a") }
            return DeviceProfile(
                model = Build.MODEL ?: "Android TV",
                sdkInt = Build.VERSION.SDK_INT,
                supportedAbis = abis,
                primaryAbi = abis.first()
            )
        }
    }
}
