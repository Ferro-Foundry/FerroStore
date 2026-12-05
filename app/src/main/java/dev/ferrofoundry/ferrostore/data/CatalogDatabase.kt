package dev.ferrofoundry.ferrostore.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.ferrofoundry.ferrostore.model.CatalogSource
import dev.ferrofoundry.ferrostore.model.FDroidRepoConfig
import dev.ferrofoundry.ferrostore.model.StoreApp
import dev.ferrofoundry.ferrostore.model.TrackedGitHubRepo
import dev.ferrofoundry.ferrostore.model.TvCompatTier
import org.json.JSONArray

class CatalogDatabase(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE apps (
                package_name TEXT NOT NULL,
                source TEXT NOT NULL,
                repo_name TEXT NOT NULL,
                name TEXT NOT NULL,
                summary TEXT NOT NULL,
                description TEXT NOT NULL,
                category TEXT NOT NULL,
                version_name TEXT NOT NULL,
                version_code INTEGER NOT NULL,
                download_url TEXT NOT NULL,
                sha256 TEXT NOT NULL,
                size_bytes INTEGER NOT NULL,
                icon_url TEXT NOT NULL,
                compat_tier TEXT NOT NULL,
                abis TEXT NOT NULL,
                min_sdk INTEGER NOT NULL,
                updated_ms INTEGER NOT NULL,
                PRIMARY KEY (package_name, source)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_apps_category ON apps(category)")
        db.execSQL("CREATE INDEX idx_apps_compat ON apps(compat_tier)")

        db.execSQL(
            """
            CREATE TABLE github_repos (
                id TEXT PRIMARY KEY,
                owner_repo TEXT NOT NULL,
                package_name TEXT NOT NULL,
                display_name TEXT NOT NULL,
                category TEXT NOT NULL,
                compat_tier TEXT NOT NULL,
                asset_filter TEXT NOT NULL DEFAULT '',
                enabled INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE fdroid_repos (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                base_url TEXT NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent()
        )

        seedDefaults(db)
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (!db.isReadOnly) {
            seedDefaults(db)
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 3) {
            db.execSQL("DROP TABLE IF EXISTS apps")
            db.execSQL("DROP TABLE IF EXISTS github_repos")
            db.execSQL("DROP TABLE IF EXISTS fdroid_repos")
            onCreate(db)
        } else {
            if (oldVersion < 5) {
                db.delete(
                    "github_repos",
                    "id = ? OR owner_repo = ?",
                    arrayOf("aerial-views", "theothernt/AerialViews")
                )
                db.delete(
                    "apps",
                    "package_name = ? OR repo_name = ?",
                    arrayOf("com.neilturner.aerialviews", "theothernt/AerialViews")
                )
            }
            seedDefaults(db)
        }
    }

    private fun seedDefaults(db: SQLiteDatabase) {
        val defaultFdroid = listOf(
            FDroidRepoConfig("fdroid-official", "F-Droid Official", "https://f-droid.org/repo", true),
            FDroidRepoConfig("izzyondroid", "IzzyOnDroid", "https://apt.izzysoft.de/fdroid/repo", true)
        )
        for (repo in defaultFdroid) {
            db.insertWithOnConflict(
                "fdroid_repos",
                null,
                ContentValues().apply {
                    put("id", repo.id)
                    put("name", repo.name)
                    put("base_url", repo.baseUrl)
                    put("enabled", if (repo.enabled) 1 else 0)
                },
                SQLiteDatabase.CONFLICT_IGNORE
            )
        }

        val defaultObtainium = listOf(
            TrackedGitHubRepo("nuvio-tv", "NuvioMedia/NuvioTV", "com.nuvio.app.tv", "Nuvio TV", "Media & Streaming", TvCompatTier.TV_NATIVE),
            TrackedGitHubRepo("smarttube", "yuliskov/SmartTube", "com.teamsmart.videomanager.tv", "SmartTube", "Media & Streaming", TvCompatTier.TV_NATIVE),
            TrackedGitHubRepo("jellyfin-tv", "jellyfin/jellyfin-androidtv", "org.jellyfin.androidtv", "Jellyfin for Android TV", "Media & Streaming", TvCompatTier.TV_NATIVE),
            TrackedGitHubRepo("nova-player", "nova-video-player/aos-AVP", "org.courville.nova", "Nova Video Player", "Media & Streaming", TvCompatTier.TV_NATIVE),
            TrackedGitHubRepo("tv-bro", "truefedex/tv-bro", "com.phlox.tvwebbrowser", "TV Bro Browser", "Internet & TV", TvCompatTier.TV_NATIVE),
            TrackedGitHubRepo("tvos-launcher", "techgenius1/tvOS-Launcher", "com.techgenius.tvoslauncher", "tvOS Launcher", "TV Utilities", TvCompatTier.TV_NATIVE),
            TrackedGitHubRepo("localsend", "localsend/localsend", "org.localsend.localsend_app", "LocalSend", "Tools & Transfer", TvCompatTier.TV_COMPATIBLE),
            TrackedGitHubRepo("obtainium", "ImranR98/Obtainium", "dev.imranr.obtainium", "Obtainium", "App Stores & Ecosystem", TvCompatTier.TV_COMPATIBLE),
            TrackedGitHubRepo("aurora-store", "whyorean/AuroraStore", "com.aurora.store", "Aurora Store", "App Stores & Ecosystem", TvCompatTier.TV_COMPATIBLE),
            // Exact asset filters so GmsCore installs the ~35MB core and Companion installs the 4MB vending helper
            TrackedGitHubRepo("microg-gmscore", "microg/GmsCore", "com.google.android.gms", "microG Services Core", "App Stores & Ecosystem", TvCompatTier.TV_COMPATIBLE, "com.google.android.gms"),
            TrackedGitHubRepo("microg-companion", "microg/GmsCore", "com.android.vending", "microG Companion (FakeStore)", "App Stores & Ecosystem", TvCompatTier.TV_COMPATIBLE, "com.android.vending")
        )
        for (gh in defaultObtainium) {
            db.insertWithOnConflict(
                "github_repos",
                null,
                ContentValues().apply {
                    put("id", gh.id)
                    put("owner_repo", gh.ownerRepo)
                    put("package_name", gh.packageName)
                    put("display_name", gh.displayName)
                    put("category", gh.category)
                    put("compat_tier", gh.compatTier.name)
                    put("asset_filter", gh.assetFilter)
                    put("enabled", 1)
                },
                SQLiteDatabase.CONFLICT_IGNORE
            )
        }
    }

    fun replaceAppsForSource(source: CatalogSource, repoName: String, apps: List<StoreApp>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("apps", "source = ? AND repo_name = ?", arrayOf(source.name, repoName))
            insertAppsInternal(db, apps)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun upsertApps(apps: List<StoreApp>) {
        if (apps.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            insertAppsInternal(db, apps)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun insertAppsInternal(db: SQLiteDatabase, apps: List<StoreApp>) {
        val stmt = db.compileStatement(
            """
            INSERT OR REPLACE INTO apps (
                package_name, source, repo_name, name, summary, description, category,
                version_name, version_code, download_url, sha256, size_bytes,
                icon_url, compat_tier, abis, min_sdk, updated_ms
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
        )
        for (app in apps) {
            stmt.clearBindings()
            stmt.bindString(1, app.packageName)
            stmt.bindString(2, app.source.name)
            stmt.bindString(3, app.repoName)
            stmt.bindString(4, app.name)
            stmt.bindString(5, app.summary)
            stmt.bindString(6, app.description)
            stmt.bindString(7, app.category)
            stmt.bindString(8, app.versionName)
            stmt.bindLong(9, app.versionCode)
            stmt.bindString(10, app.downloadUrl)
            stmt.bindString(11, app.sha256)
            stmt.bindLong(12, app.sizeBytes)
            stmt.bindString(13, app.iconUrl)
            stmt.bindString(14, app.compatTier.name)
            stmt.bindString(15, app.abis)
            stmt.bindLong(16, app.minSdk.toLong())
            stmt.bindLong(17, app.updatedEpochMs)
            stmt.executeInsert()
        }
    }

    fun countApps(strictTvOnly: Boolean = false): Int {
        val db = readableDatabase
        val sql = if (strictTvOnly) {
            "SELECT COUNT(*) FROM apps WHERE compat_tier IN (?, ?)"
        } else {
            "SELECT COUNT(*) FROM apps"
        }
        val args = if (strictTvOnly) {
            arrayOf(TvCompatTier.TV_NATIVE.name, TvCompatTier.TV_COMPATIBLE.name)
        } else {
            emptyArray()
        }
        db.rawQuery(sql, args).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun queryApps(
        query: String = "",
        sourceFilter: CatalogSource? = null,
        strictTvOnly: Boolean = false,
        limit: Int = 500
    ): List<StoreApp> {
        val db = readableDatabase
        val where = mutableListOf<String>()
        val args = mutableListOf<String>()

        if (query.isNotBlank()) {
            val like = "%${query.trim()}%"
            where += "(name LIKE ? OR summary LIKE ? OR package_name LIKE ? OR category LIKE ?)"
            args += listOf(like, like, like, like)
        }
        if (sourceFilter != null) {
            where += "source = ?"
            args += sourceFilter.name
        }
        if (strictTvOnly) {
            where += "compat_tier IN (?, ?)"
            args += listOf(TvCompatTier.TV_NATIVE.name, TvCompatTier.TV_COMPATIBLE.name)
        }

        val whereSql = if (where.isEmpty()) null else where.joinToString(" AND ")
        val limitSql = if (limit > 0) limit.toString() else null
        val cursor = db.query(
            "apps",
            null,
            whereSql,
            args.toTypedArray(),
            null,
            null,
            "CASE WHEN source = 'OBTAINIUM' THEN 0 WHEN compat_tier = 'TV_NATIVE' THEN 1 WHEN compat_tier = 'TV_COMPATIBLE' THEN 2 ELSE 3 END, updated_ms DESC",
            limitSql
        )
        val result = ArrayList<StoreApp>()
        cursor.use { c ->
            while (c.moveToNext()) {
                val srcName = c.getString(1)
                val src = when (srcName) {
                    "GITHUB", "OBTAINIUM" -> CatalogSource.OBTAINIUM
                    "PLAY", "AURORA" -> CatalogSource.PLAY
                    "APTOIDE" -> CatalogSource.APTOIDE
                    "DIRECT" -> CatalogSource.DIRECT
                    else -> CatalogSource.FDROID
                }
                result += StoreApp(
                    packageName = c.getString(0),
                    source = src,
                    repoName = c.getString(2),
                    name = c.getString(3),
                    summary = c.getString(4),
                    description = c.getString(5),
                    category = c.getString(6),
                    versionName = c.getString(7),
                    versionCode = c.getLong(8),
                    downloadUrl = c.getString(9),
                    sha256 = c.getString(10),
                    sizeBytes = c.getLong(11),
                    iconUrl = c.getString(12),
                    compatTier = runCatching { TvCompatTier.valueOf(c.getString(13)) }.getOrDefault(TvCompatTier.TV_COMPATIBLE),
                    abis = c.getString(14),
                    minSdk = c.getInt(15),
                    updatedEpochMs = c.getLong(16)
                )
            }
        }
        return result
    }

    fun getGitHubRepos(): List<TrackedGitHubRepo> {
        val result = ArrayList<TrackedGitHubRepo>()
        readableDatabase.query("github_repos", null, null, null, null, null, "display_name ASC").use { c ->
            while (c.moveToNext()) {
                result += TrackedGitHubRepo(
                    id = c.getString(0),
                    ownerRepo = c.getString(1),
                    packageName = c.getString(2),
                    displayName = c.getString(3),
                    category = c.getString(4),
                    compatTier = runCatching { TvCompatTier.valueOf(c.getString(5)) }.getOrDefault(TvCompatTier.TV_COMPATIBLE),
                    assetFilter = c.getString(6),
                    enabled = c.getInt(7) == 1
                )
            }
        }
        return result
    }

    fun addGitHubRepo(
        ownerRepo: String,
        displayName: String = "",
        packageName: String = "",
        category: String = "Obtainium",
        assetFilter: String = ""
    ): String {
        val clean = normalizeRepoSpec(ownerRepo)
        if (clean.isEmpty()) return ""
        val pkg = packageName.ifBlank { "obt.${clean.replace('/', '.').replace(':', '.').lowercase()}" }
        val label = displayName.ifBlank { clean.substringAfterLast('/') }
        val id = "${clean}_${assetFilter}".lowercase()
        writableDatabase.insertWithOnConflict(
            "github_repos",
            null,
            ContentValues().apply {
                put("id", id)
                put("owner_repo", clean)
                put("package_name", pkg)
                put("display_name", label)
                put("category", category)
                put("compat_tier", TvCompatTier.TV_COMPATIBLE.name)
                put("asset_filter", assetFilter)
                put("enabled", 1)
            },
            SQLiteDatabase.CONFLICT_REPLACE
        )
        return clean
    }

    fun importObtainiumJsonArray(parsedJsonArray: String): Int {
        val arr = JSONArray(parsedJsonArray)
        var count = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val ownerRepo = o.optString("ownerRepo")
            if (ownerRepo.isBlank()) continue
            addGitHubRepo(
                ownerRepo = ownerRepo,
                displayName = o.optString("displayName"),
                packageName = o.optString("packageName"),
                category = o.optString("category", "Obtainium"),
                assetFilter = o.optString("assetFilter", "")
            )
            count++
        }
        return count
    }

    fun updateGitHubRepoPackage(ownerRepo: String, realPkgName: String) {
        if (ownerRepo.isBlank() || realPkgName.isBlank() || realPkgName.startsWith("obt.")) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.update(
                "github_repos",
                ContentValues().apply { put("package_name", realPkgName) },
                "owner_repo = ?",
                arrayOf(ownerRepo)
            )
            db.update(
                "apps",
                ContentValues().apply { put("package_name", realPkgName) },
                "source = ? AND repo_name = ?",
                arrayOf(CatalogSource.OBTAINIUM.name, ownerRepo)
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun removeGitHubRepo(id: String) {
        writableDatabase.delete("github_repos", "id = ?", arrayOf(id))
    }

    fun purgeRemoteSearchCaches() {
        writableDatabase.delete(
            "apps",
            "source IN (?, ?)",
            arrayOf(CatalogSource.PLAY.name, CatalogSource.APTOIDE.name)
        )
    }

    fun getFDroidRepos(): List<FDroidRepoConfig> {
        val result = ArrayList<FDroidRepoConfig>()
        readableDatabase.query("fdroid_repos", null, null, null, null, null, "name ASC").use { c ->
            while (c.moveToNext()) {
                result += FDroidRepoConfig(
                    id = c.getString(0),
                    name = c.getString(1),
                    baseUrl = c.getString(2),
                    enabled = c.getInt(3) == 1
                )
            }
        }
        return result
    }

    fun addFDroidRepo(name: String, baseUrl: String): Boolean {
        val cleanUrl = baseUrl.trim().trimEnd('/')
        if (!cleanUrl.startsWith("http")) return false
        val id = "custom_${cleanUrl.hashCode().toUInt()}"
        writableDatabase.insertWithOnConflict(
            "fdroid_repos",
            null,
            ContentValues().apply {
                put("id", id)
                put("name", name.ifBlank { cleanUrl.substringAfter("://").substringBefore('/') })
                put("base_url", cleanUrl)
                put("enabled", 1)
            },
            SQLiteDatabase.CONFLICT_REPLACE
        )
        return true
    }

    fun toggleFDroidRepo(id: String, enabled: Boolean) {
        writableDatabase.update(
            "fdroid_repos",
            ContentValues().apply { put("enabled", if (enabled) 1 else 0) },
            "id = ?",
            arrayOf(id)
        )
    }

    private fun normalizeRepoSpec(raw: String): String {
        val t = raw.trim().trimEnd('/').removeSuffix(".git")
        val ghPrefix = listOf("https://github.com/", "http://github.com/").firstOrNull { t.startsWith(it, ignoreCase = true) }
        if (ghPrefix != null) {
            val parts = t.substring(ghPrefix.length).split('/').filter { it.isNotBlank() }.take(2)
            return if (parts.size == 2) "${parts[0]}/${parts[1].removeSuffix(".git")}" else ""
        }
        val glPrefix = listOf("https://gitlab.com/", "http://gitlab.com/").firstOrNull { t.startsWith(it, ignoreCase = true) }
        if (glPrefix != null) {
            val rest = t.substring(glPrefix.length).trim('/').removeSuffix(".git")
            return if (rest.contains('/')) "gitlab:$rest" else ""
        }
        val cbPrefix = listOf("https://codeberg.org/", "http://codeberg.org/").firstOrNull { t.startsWith(it, ignoreCase = true) }
        if (cbPrefix != null) {
            val parts = t.substring(cbPrefix.length).split('/').filter { it.isNotBlank() }.take(2)
            return if (parts.size == 2) "codeberg:${parts[0]}/${parts[1].removeSuffix(".git")}" else ""
        }
        return if (t.contains('/') && !t.startsWith("http", ignoreCase = true)) t else ""
    }

    companion object {
        private const val DB_NAME = "ferrostore_catalog.db"
        private const val DB_VERSION = 5
    }
}
