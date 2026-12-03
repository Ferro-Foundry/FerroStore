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
                owner_repo TEXT PRIMARY KEY,
                package_name TEXT NOT NULL,
                display_name TEXT NOT NULL,
                category TEXT NOT NULL,
                compat_tier TEXT NOT NULL,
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

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS apps")
        db.execSQL("DROP TABLE IF EXISTS github_repos")
        db.execSQL("DROP TABLE IF EXISTS fdroid_repos")
        onCreate(db)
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

        val defaultGitHub = listOf(
            TrackedGitHubRepo("yuliskov/SmartTube", "com.teamsmart.videomanager.tv", "SmartTube", "Media & Streaming", TvCompatTier.TV_NATIVE),
            TrackedGitHubRepo("jellyfin/jellyfin-androidtv", "org.jellyfin.androidtv", "Jellyfin for Android TV", "Media & Streaming", TvCompatTier.TV_NATIVE),
            TrackedGitHubRepo("nova-video-player/aos-AVP", "org.courville.nova", "Nova Video Player", "Media & Streaming", TvCompatTier.TV_NATIVE),
            TrackedGitHubRepo("truefedex/tv-bro", "com.phlox.tvwebbrowser", "TV Bro Browser", "Internet & TV", TvCompatTier.TV_NATIVE),
            TrackedGitHubRepo("theothernt/AerialViews", "com.neilturner.aerialviews", "Aerial Views", "TV Utilities", TvCompatTier.TV_NATIVE),
            TrackedGitHubRepo("localsend/localsend", "org.localsend.localsend_app", "LocalSend", "Tools & Transfer", TvCompatTier.TV_COMPATIBLE),
            TrackedGitHubRepo("ImranR98/Obtainium", "dev.imranr.obtainium", "Obtainium", "Tools & Transfer", TvCompatTier.TV_COMPATIBLE)
        )
        for (gh in defaultGitHub) {
            db.insertWithOnConflict(
                "github_repos",
                null,
                ContentValues().apply {
                    put("owner_repo", gh.ownerRepo)
                    put("package_name", gh.packageName)
                    put("display_name", gh.displayName)
                    put("category", gh.category)
                    put("compat_tier", gh.compatTier.name)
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
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun queryApps(
        query: String = "",
        sourceFilter: CatalogSource? = null,
        strictTvOnly: Boolean = false,
        limit: Int = 250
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
        val cursor = db.query(
            "apps",
            null,
            whereSql,
            args.toTypedArray(),
            null,
            null,
            "CASE compat_tier WHEN 'TV_NATIVE' THEN 0 WHEN 'TV_COMPATIBLE' THEN 1 ELSE 2 END, updated_ms DESC",
            limit.toString()
        )
        val result = ArrayList<StoreApp>()
        cursor.use { c ->
            while (c.moveToNext()) {
                result += StoreApp(
                    packageName = c.getString(0),
                    source = runCatching { CatalogSource.valueOf(c.getString(1)) }.getOrDefault(CatalogSource.FDROID),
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
                    ownerRepo = c.getString(0),
                    packageName = c.getString(1),
                    displayName = c.getString(2),
                    category = c.getString(3),
                    compatTier = runCatching { TvCompatTier.valueOf(c.getString(4)) }.getOrDefault(TvCompatTier.TV_COMPATIBLE),
                    enabled = c.getInt(5) == 1
                )
            }
        }
        return result
    }

    fun addGitHubRepo(ownerRepo: String, displayName: String = "", category: String = "Custom GitHub") {
        val clean = ownerRepo.trim().removePrefix("https://github.com/").trim('/')
        if (!clean.contains('/')) return
        writableDatabase.insertWithOnConflict(
            "github_repos",
            null,
            ContentValues().apply {
                put("owner_repo", clean)
                put("package_name", "gh.${clean.replace('/', '.').lowercase()}")
                put("display_name", displayName.ifBlank { clean.substringAfter('/') })
                put("category", category)
                put("compat_tier", TvCompatTier.TV_COMPATIBLE.name)
                put("enabled", 1)
            },
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    fun removeGitHubRepo(ownerRepo: String) {
        writableDatabase.delete("github_repos", "owner_repo = ?", arrayOf(ownerRepo))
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

    fun addFDroidRepo(name: String, baseUrl: String) {
        val cleanUrl = baseUrl.trim().trimEnd('/')
        if (!cleanUrl.startsWith("http")) return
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
    }

    fun toggleFDroidRepo(id: String, enabled: Boolean) {
        writableDatabase.update(
            "fdroid_repos",
            ContentValues().apply { put("enabled", if (enabled) 1 else 0) },
            "id = ?",
            arrayOf(id)
        )
    }

    companion object {
        private const val DB_NAME = "ferrostore_catalog.db"
        private const val DB_VERSION = 1
    }
}
