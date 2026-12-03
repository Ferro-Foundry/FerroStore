package dev.ferrofoundry.ferrostore

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.ferrofoundry.ferrostore.core.FerroNative
import dev.ferrofoundry.ferrostore.core.ProgressCallback
import dev.ferrofoundry.ferrostore.data.CatalogDatabase
import dev.ferrofoundry.ferrostore.data.InstalledAppsTracker
import dev.ferrofoundry.ferrostore.data.StorePreferences
import dev.ferrofoundry.ferrostore.model.CatalogSource
import dev.ferrofoundry.ferrostore.model.DeviceProfile
import dev.ferrofoundry.ferrostore.model.InstalledAppInfo
import dev.ferrofoundry.ferrostore.model.StoreApp
import dev.ferrofoundry.ferrostore.ui.AppCardAdapter
import dev.ferrofoundry.ferrostore.ui.FerroPalette
import dev.ferrofoundry.ferrostore.ui.IconLoader
import dev.ferrofoundry.ferrostore.ui.attachTvFocusAnimation
import dev.ferrofoundry.ferrostore.ui.compatColor
import dev.ferrofoundry.ferrostore.ui.dp
import dev.ferrofoundry.ferrostore.ui.formatBytes
import dev.ferrofoundry.ferrostore.ui.makeBadgeView
import dev.ferrofoundry.ferrostore.ui.makeFocusStateDrawable
import dev.ferrofoundry.ferrostore.ui.makeRoundedBg
import dev.ferrofoundry.ferrostore.ui.makeTvButton
import dev.ferrofoundry.ferrostore.ui.makeTvEditText
import org.json.JSONArray
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private enum class Tab(val label: String) {
        HOME("Home"),
        SEARCH("Search"),
        UPDATES("Updates"),
        INSTALLED("Installed"),
        SOURCES("Sources"),
        ADB("ADB & Setup")
    }

    private lateinit var profile: DeviceProfile
    private lateinit var prefs: StorePreferences
    private lateinit var db: CatalogDatabase
    private lateinit var tracker: InstalledAppsTracker
    private lateinit var iconLoader: IconLoader

    private val mainHandler = Handler(Looper.getMainLooper())
    private val syncWorker = Executors.newSingleThreadExecutor()
    private val installWorker = Executors.newSingleThreadExecutor()

    private lateinit var navButtons: MutableMap<Tab, TextView>
    private lateinit var railStatusView: TextView
    private lateinit var statusBanner: TextView
    private lateinit var contentHost: FrameLayout

    private var activeTab = Tab.HOME
    private var selectedApp: StoreApp? = null
    private var catalogApps: List<StoreApp> = emptyList()
    private var installedMap: Map<String, InstalledAppInfo> = emptyMap()
    private var syncBusy = false
    private var syncStatus = "Rust core ready"
    private val diagLogs = ArrayList<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        profile = DeviceProfile.detect()
        prefs = StorePreferences(applicationContext)
        db = CatalogDatabase(applicationContext)
        tracker = InstalledAppsTracker(applicationContext)
        iconLoader = IconLoader(applicationContext)
        diagLogs += "FerroStore v0.3.0-rust • ${profile.model} (API ${profile.sdkInt}, ${profile.primaryAbi})"

        setContentView(buildRootLayout())
        reloadLocalState(autoSyncIfEmpty = true)
    }

    override fun onDestroy() {
        super.onDestroy()
        syncWorker.shutdownNow()
        installWorker.shutdownNow()
        iconLoader.shutdown()
        db.close()
    }

    @Deprecated("Handled for native TV Back remote key without AndroidX Fragment overhead")
    override fun onBackPressed() {
        if (selectedApp != null) {
            selectedApp = null
            renderActiveView()
        } else {
            super.onBackPressed()
        }
    }

    private fun buildRootLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(FerroPalette.BG)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Left D-Pad Navigation Rail
        val rail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(FerroPalette.RAIL)
            setPadding(dp(16), dp(22), dp(16), dp(18))
            layoutParams = LinearLayout.LayoutParams(dp(208), ViewGroup.LayoutParams.MATCH_PARENT)
        }

        rail.addView(TextView(this).apply {
            text = "FERROSTORE"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
            setTextColor(FerroPalette.ACCENT)
        })
        rail.addView(TextView(this).apply {
            text = "Rust Core • ${profile.primaryAbi}"
            textSize = 11f
            setTextColor(FerroPalette.MUTED)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(18) }
        })

        navButtons = LinkedHashMap()
        for (tab in Tab.entries) {
            val btn = TextView(this).apply {
                text = tab.label
                textSize = 13.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(FerroPalette.MUTED)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
                background = makeFocusStateDrawable(
                    context = this@MainActivity,
                    idleFill = Color.TRANSPARENT,
                    focusFill = FerroPalette.ACCENT,
                    idleBorder = Color.TRANSPARENT,
                    focusBorder = FerroPalette.ACCENT,
                    radiusDp = 8
                )
                attachTvFocusAnimation(1.03f) { focused ->
                    setTextColor(
                        when {
                            focused -> Color.BLACK
                            activeTab == tab -> FerroPalette.TEXT
                            else -> FerroPalette.MUTED
                        }
                    )
                }
                setOnClickListener {
                    selectedApp = null
                    activeTab = tab
                    updateNavHighlight()
                    renderActiveView()
                }
            }
            navButtons[tab] = btn
            rail.addView(btn)
        }

        rail.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(1, 0, 1f)
        })

        railStatusView = TextView(this).apply {
            text = "ADB ${prefs.adbHost}:${prefs.adbPort}"
            textSize = 11f
            setTextColor(FerroPalette.MUTED)
        }
        rail.addView(railStatusView)

        // Main Workspace
        val rightCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            setPadding(dp(26), dp(18), dp(26), dp(18))
        }

        statusBanner = TextView(this).apply {
            visibility = View.GONE
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(FerroPalette.TEXT)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        rightCol.addView(statusBanner)

        contentHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        rightCol.addView(contentHost)

        root.addView(rail)
        root.addView(rightCol)
        updateNavHighlight()
        return root
    }

    private fun updateNavHighlight() {
        val updateCount = computeUpdatableApps().size
        for ((tab, view) in navButtons) {
            view.text = if (tab == Tab.UPDATES && updateCount > 0) {
                "${tab.label} ($updateCount)"
            } else {
                tab.label
            }
            val selected = tab == activeTab && selectedApp == null
            if (!view.isFocused) {
                view.setTextColor(if (selected) FerroPalette.TEXT else FerroPalette.MUTED)
            }
        }
    }

    private fun showBanner(message: String, bgColor: Int) {
        mainHandler.post {
            statusBanner.text = message
            statusBanner.background = makeRoundedBg(bgColor, 0, 0, dp(9).toFloat())
            statusBanner.visibility = View.VISIBLE
            railStatusView.text = if (syncBusy) syncStatus else "ADB ${prefs.adbHost}:${prefs.adbPort}"
        }
    }

    private fun reloadLocalState(autoSyncIfEmpty: Boolean = false) {
        syncWorker.execute {
            val apps = db.queryApps(strictTvOnly = prefs.strictTvFilter, limit = 400)
            val inst = tracker.scanInstalledApps()
            mainHandler.post {
                catalogApps = apps
                installedMap = inst
                updateNavHighlight()
                renderActiveView()
                if (autoSyncIfEmpty && apps.isEmpty()) {
                    syncGitHubOnly()
                }
            }
        }
    }

    private fun computeUpdatableApps(): List<StoreApp> {
        return catalogApps.filter { app ->
            val inst = installedMap[app.packageName]
            inst != null && app.versionCode > inst.versionCode
        }
    }

    private fun renderActiveView() {
        contentHost.removeAllViews()
        val app = selectedApp
        val view = if (app != null) {
            buildAppDetailView(app)
        } else {
            when (activeTab) {
                Tab.HOME -> buildHomeView()
                Tab.SEARCH -> buildSearchView()
                Tab.UPDATES -> buildUpdatesView()
                Tab.INSTALLED -> buildInstalledView()
                Tab.SOURCES -> buildSourcesView()
                Tab.ADB -> buildAdbView()
            }
        }
        contentHost.addView(view)
    }

    private fun buildHomeView(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(24))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(18) }
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "Discover TV Apps"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(FerroPalette.TEXT)
        })
        titleCol.addView(TextView(this).apply {
            text = "${catalogApps.size} cached • $syncStatus"
            textSize = 12.5f
            setTextColor(FerroPalette.MUTED)
        })
        header.addView(titleCol)

        val btnGh = makeTvButton(this, "Refresh TV Essentials") { syncGitHubOnly() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(10) }
        }
        val btnAll = makeTvButton(this, if (syncBusy) "Syncing..." else "Sync All Catalogs", primary = true) {
            syncAllSources()
        }
        header.addView(btnGh)
        header.addView(btnAll)
        col.addView(header)

        if (catalogApps.isEmpty()) {
            col.addView(TextView(this).apply {
                text = "Catalog is empty. Press 'Refresh TV Essentials' for fast GitHub TV apps or 'Sync All Catalogs' to stream F-Droid via Rust."
                textSize = 14f
                setTextColor(FerroPalette.MUTED)
                setPadding(dp(18), dp(18), dp(18), dp(18))
                background = makeRoundedBg(FerroPalette.SURFACE, FerroPalette.BORDER, dp(1), dp(12).toFloat())
            })
        } else {
            val grouped = catalogApps.groupBy { it.category }.entries.sortedByDescending { it.value.size }
            for ((category, list) in grouped) {
                col.addView(TextView(this).apply {
                    text = "$category (${list.size})"
                    textSize = 16f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(FerroPalette.TEXT)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = dp(12)
                        bottomMargin = dp(6)
                    }
                })
                val rv = RecyclerView(this).apply {
                    layoutManager = LinearLayoutManager(this@MainActivity, LinearLayoutManager.HORIZONTAL, false)
                    clipChildren = false
                    clipToPadding = false
                    itemAnimator = null
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(156)
                    )
                    adapter = AppCardAdapter(this@MainActivity, iconLoader) { app ->
                        selectedApp = app
                        renderActiveView()
                    }.apply { submit(list.take(25), installedMap) }
                }
                col.addView(rv)
            }
        }

        scroll.addView(col)
        return scroll
    }

    private fun buildSearchView(): View {
        var sourceFilter: CatalogSource? = null
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        col.addView(TextView(this).apply {
            text = "Search Catalog"
            textSize = 23f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(FerroPalette.TEXT)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        })

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        val searchBox = makeTvEditText(this, "Search name, category, or package ID...").apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }
        val gridAdapter = AppCardAdapter(this, iconLoader) { app ->
            selectedApp = app
            renderActiveView()
        }

        fun runQuery() {
            val q = searchBox.text.toString()
            val sf = sourceFilter
            syncWorker.execute {
                val res = db.queryApps(q, sf, prefs.strictTvFilter, 120)
                mainHandler.post { gridAdapter.submit(res, installedMap) }
            }
        }

        bar.addView(searchBox)
        bar.addView(makeTvButton(this, "All") { sourceFilter = null; runQuery() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
        })
        bar.addView(makeTvButton(this, "GitHub") { sourceFilter = CatalogSource.GITHUB; runQuery() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
        })
        bar.addView(makeTvButton(this, "F-Droid") { sourceFilter = CatalogSource.FDROID; runQuery() })
        col.addView(bar)

        val grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@MainActivity, 3)
            clipChildren = false
            itemAnimator = null
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            adapter = gridAdapter
        }
        col.addView(grid)

        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { runQuery() }
            override fun afterTextChanged(s: Editable?) {}
        })
        runQuery()
        return col
    }

    private fun buildUpdatesView(): View {
        val updatable = computeUpdatableApps()
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        header.addView(TextView(this).apply {
            text = "Available Updates (${updatable.size})"
            textSize = 23f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(FerroPalette.TEXT)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (updatable.isNotEmpty()) {
            header.addView(makeTvButton(this, "Update All Silently", primary = true) {
                updatable.forEach { enqueueRustInstall(it) }
            })
        }
        col.addView(header)

        if (updatable.isEmpty()) {
            col.addView(TextView(this).apply {
                text = "All tracked apps are up to date."
                textSize = 14f
                setTextColor(FerroPalette.MUTED)
            })
        } else {
            for (app in updatable) {
                val curVer = installedMap[app.packageName]?.versionName ?: "?"
                col.addView(buildActionRow(
                    title = app.name,
                    subtitle = "${app.packageName} • v$curVer -> v${app.versionName} (${app.source.label})",
                    actions = listOf(
                        "Details" to { selectedApp = app; renderActiveView() },
                        "Update" to { enqueueRustInstall(app) }
                    )
                ))
            }
        }
        scroll.addView(col)
        return scroll
    }

    private fun buildInstalledView(): View {
        val list = installedMap.values.sortedBy { it.label.lowercase() }
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        col.addView(TextView(this).apply {
            text = "Installed User Apps (${list.size})"
            textSize = 23f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(FerroPalette.TEXT)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        })

        for (app in list) {
            col.addView(buildActionRow(
                title = app.label,
                subtitle = "${app.packageName} • v${app.versionName} (${app.versionCode})",
                actions = listOf(
                    "Open" to { tracker.launchApp(app.packageName) },
                    "Stop" to { runRustForceStop(app.packageName) },
                    "Uninstall" to { runRustUninstall(app.packageName) }
                )
            ))
        }
        scroll.addView(col)
        return scroll
    }

    private fun buildSourcesView(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(24))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        header.addView(TextView(this).apply {
            text = "Sources & Direct Sideload"
            textSize = 23f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(FerroPalette.TEXT)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(makeTvButton(this, if (syncBusy) "Syncing..." else "Sync All Now", primary = true) {
            syncAllSources()
        })
        col.addView(header)

        // Direct APK / Split bundle (.apks/.xapk/.apkm)
        val directUrl = makeTvEditText(this, "http://192.168.1.10:8000/app.apk or https://.../bundle.apks")
        col.addView(buildSectionCard("Direct URL / LAN Silent Sideload (.apk, .apks, .xapk)", directUrl, "Silent Install") {
            val u = directUrl.text.toString().trim()
            if (u.startsWith("http")) {
                enqueueDirectUrl(u)
                directUrl.setText("")
            }
        })

        // F-Droid Repos
        val fdBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = makeRoundedBg(FerroPalette.SURFACE, FerroPalette.BORDER, dp(1), dp(12).toFloat())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        fdBox.addView(TextView(this).apply {
            text = "F-Droid Repositories (Rust Streaming Parser)"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(FerroPalette.TEXT)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
        })
        for (repo in db.getFDroidRepos()) {
            fdBox.addView(buildActionRow(
                title = repo.name,
                subtitle = repo.baseUrl,
                actions = listOf(
                    (if (repo.enabled) "Enabled" else "Disabled") to {
                        db.toggleFDroidRepo(repo.id, !repo.enabled)
                        renderActiveView()
                    }
                )
            ))
        }
        val fdInput = makeTvEditText(this, "https://custom.fdroid.repo/repo")
        fdBox.addView(buildInputActionRow(fdInput, "Add Repo") {
            val u = fdInput.text.toString().trim()
            if (u.startsWith("http")) {
                db.addFDroidRepo("", u)
                fdInput.setText("")
                renderActiveView()
            }
        })
        col.addView(fdBox)

        // GitHub Repos
        val ghBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = makeRoundedBg(FerroPalette.SURFACE, FerroPalette.BORDER, dp(1), dp(12).toFloat())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        val ghRepos = db.getGitHubRepos()
        ghBox.addView(TextView(this).apply {
            text = "Tracked GitHub Repositories (${ghRepos.size})"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(FerroPalette.TEXT)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
        })
        val ghInput = makeTvEditText(this, "owner/repo (e.g. yuliskov/SmartTube)")
        ghBox.addView(buildInputActionRow(ghInput, "Track Repo") {
            val r = ghInput.text.toString().trim()
            if (r.contains('/')) {
                db.addGitHubRepo(r)
                ghInput.setText("")
                renderActiveView()
            }
        })
        for (repo in ghRepos) {
            ghBox.addView(buildActionRow(
                title = repo.displayName,
                subtitle = repo.ownerRepo,
                actions = listOf("Remove" to {
                    db.removeGitHubRepo(repo.ownerRepo)
                    renderActiveView()
                })
            ))
        }
        col.addView(ghBox)

        // Aurora Dispenser Bridge
        val auroraInput = makeTvEditText(this, "https://auroraoss.com/api/auth", prefs.auroraDispenserUrl)
        col.addView(buildSectionCard("Aurora / Play Anonymous Dispenser Bridge (Rust TLS)", auroraInput, "Test Dispenser") {
            val u = auroraInput.text.toString().trim()
            prefs.auroraDispenserUrl = u
            showBanner("Testing Aurora dispenser via Rust...", 0xFF1F3A5F.toInt())
            syncWorker.execute {
                val out = FerroNative.nativeTestAuroraDispenser(u, profile.model, profile.sdkInt, profile.abisCsv)
                appendLog(out)
                showBanner(out, if (out.startsWith("OK:")) 0xFF163A24.toInt() else 0xFF4D1A1A.toInt())
            }
        })

        scroll.addView(col)
        return scroll
    }

    private fun buildAdbView(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        col.addView(TextView(this).apply {
            text = "Rust Loopback ADB & Diagnostics"
            textSize = 23f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(FerroPalette.TEXT)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        })

        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val hostIn = makeTvEditText(this, "127.0.0.1", prefs.adbHost).apply {
            layoutParams = LinearLayout.LayoutParams(dp(160), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
        }
        val portIn = makeTvEditText(this, "5555", prefs.adbPort.toString()).apply {
            layoutParams = LinearLayout.LayoutParams(dp(90), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
        }
        row1.addView(hostIn)
        row1.addView(portIn)
        row1.addView(makeTvButton(this, "Save Target") {
            prefs.adbHost = hostIn.text.toString()
            prefs.adbPort = portIn.text.toString().toIntOrNull() ?: 5555
            appendLog("ADB target -> ${prefs.adbHost}:${prefs.adbPort}")
            railStatusView.text = "ADB ${prefs.adbHost}:${prefs.adbPort}"
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
        })
        row1.addView(makeTvButton(this, if (prefs.strictTvFilter) "TV Filter: STRICT" else "TV Filter: ALL") {
            prefs.strictTvFilter = !prefs.strictTvFilter
            reloadLocalState()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
        })
        row1.addView(makeTvButton(this, "Clear Icon Cache") {
            iconLoader.clear()
            appendLog("Cleared RGB_565 icon cache")
        })
        col.addView(row1)

        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        row2.addView(makeTvButton(this, "1. Test Rust ADB Handshake", primary = true) {
            appendLog("Rust ADB probing ${prefs.adbHost}:${prefs.adbPort}...")
            installWorker.execute {
                val res = FerroNative.nativeProbeAdb(
                    filesDir.absolutePath,
                    prefs.adbHost,
                    prefs.adbPort,
                    object : ProgressCallback {
                        override fun onProgress(message: String, current: Long, total: Long) {
                            appendLog(message)
                            showBanner(message, 0xFF4A2C16.toInt())
                        }
                    }
                )
                appendLog(res)
                showBanner(res, if (res.startsWith("OK:")) 0xFF163A24.toInt() else 0xFF4D1A1A.toInt())
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(10) }
        })
        row2.addView(makeTvButton(this, "2. Test Silent Self-Reinstall") {
            appendLog("Rust streaming self-APK via pm install-write...")
            installWorker.execute {
                val res = FerroNative.nativeInstallLocalApk(
                    filesDir.absolutePath,
                    prefs.adbHost,
                    prefs.adbPort,
                    applicationInfo.sourceDir
                )
                appendLog(res)
                showBanner(res, if (res.startsWith("OK:")) 0xFF163A24.toInt() else 0xFF4D1A1A.toInt())
            }
        })
        col.addView(row2)

        val logScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            background = makeRoundedBg(FerroPalette.SURFACE, FerroPalette.BORDER, dp(1), dp(12).toFloat())
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        logScroll.addView(TextView(this).apply {
            text = diagLogs.joinToString("\n")
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTextColor(FerroPalette.TEXT)
        })
        col.addView(logScroll)
        return col
    }

    private fun buildAppDetailView(app: StoreApp): View {
        val inst = installedMap[app.packageName]
        val hasUpdate = inst != null && app.versionCode > inst.versionCode

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = makeRoundedBg(FerroPalette.SURFACE, FerroPalette.BORDER, dp(1), dp(14).toFloat())
            setPadding(dp(22), dp(22), dp(22), dp(22))
        }

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) }
        }
        val icon = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64)).apply { marginEnd = dp(16) }
            background = makeRoundedBg(FerroPalette.RAIL, 0, 0, dp(12).toFloat())
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        iconLoader.load(app.iconUrl, icon)
        top.addView(icon)

        val meta = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        meta.addView(TextView(this).apply {
            text = app.name
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(FerroPalette.TEXT)
        })
        meta.addView(TextView(this).apply {
            text = "${app.packageName} • v${app.versionName} (${app.source.label}: ${app.repoName})"
            textSize = 12.5f
            setTextColor(FerroPalette.MUTED)
        })
        val badges = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        fun addChip(v: View) {
            v.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            badges.addView(v)
        }
        addChip(makeBadgeView(this, app.compatTier.badge, compatColor(app.compatTier)))
        addChip(makeBadgeView(this, "ABI: ${app.abis}", FerroPalette.MUTED))
        addChip(makeBadgeView(this, "minSDK ${app.minSdk}", FerroPalette.MUTED))
        if (app.sizeBytes > 0) addChip(makeBadgeView(this, formatBytes(app.sizeBytes), FerroPalette.MUTED))
        meta.addView(badges)
        top.addView(meta)
        card.addView(top)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) }
        }
        val installLabel = when {
            hasUpdate -> "Update Silently to v${app.versionName}"
            inst != null -> "Reinstall Silently"
            else -> "Install Silently (Rust ADB)"
        }
        actions.addView(makeTvButton(this, installLabel, primary = true) { enqueueRustInstall(app) }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(10) }
        })
        if (inst != null) {
            actions.addView(makeTvButton(this, "Launch") { tracker.launchApp(app.packageName) }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(10) }
            })
            actions.addView(makeTvButton(this, "Uninstall") { runRustUninstall(app.packageName) }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(10) }
            })
        }
        actions.addView(makeTvButton(this, "Back") {
            selectedApp = null
            renderActiveView()
        })
        card.addView(actions)

        val descScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        descScroll.addView(TextView(this).apply {
            text = app.description.ifBlank { app.summary }
            textSize = 14f
            setTextColor(FerroPalette.TEXT)
            setLineSpacing(dp(4).toFloat(), 1.0f)
        })
        card.addView(descScroll)
        return card
    }

    private fun buildSectionCard(title: String, input: View, btnLabel: String, onClick: () -> Unit): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = makeRoundedBg(FerroPalette.SURFACE, FerroPalette.BORDER, dp(1), dp(12).toFloat())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
            addView(TextView(this@MainActivity).apply {
                text = title
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(FerroPalette.TEXT)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
            })
            addView(buildInputActionRow(input, btnLabel, onClick))
        }
    }

    private fun buildInputActionRow(input: View, btnLabel: String, onClick: () -> Unit): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
            input.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
            addView(input)
            addView(makeTvButton(this@MainActivity, btnLabel, primary = true, onClick = onClick))
        }
    }

    private fun buildActionRow(title: String, subtitle: String, actions: List<Pair<String, () -> Unit>>): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = makeRoundedBg(FerroPalette.RAIL, FerroPalette.BORDER, dp(1), dp(9).toFloat())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(this).apply {
            text = title
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(FerroPalette.TEXT)
        })
        textCol.addView(TextView(this).apply {
            text = subtitle
            textSize = 11.5f
            setTextColor(FerroPalette.MUTED)
        })
        row.addView(textCol)
        for ((label, handler) in actions) {
            row.addView(makeTvButton(this, label, onClick = handler).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) }
            })
        }
        return row
    }

    // -------------------------------------------------------------------------
    // Rust Engine Bridges (Off-Main-Thread)
    // -------------------------------------------------------------------------

    private fun syncGitHubOnly() {
        if (syncBusy) return
        syncBusy = true
        showBanner("Syncing GitHub TV essentials in Rust...", 0xFF1F3A5F.toInt())
        syncWorker.execute {
            val repos = db.getGitHubRepos().filter { it.enabled }
            val jsonArr = JSONArray().apply { repos.forEach { put(it.toJsonObject()) } }
            val raw = FerroNative.nativeSyncGitHubRepos(
                jsonArr.toString(),
                profile.abisCsv,
                object : ProgressCallback {
                    override fun onProgress(message: String, current: Long, total: Long) {
                        syncStatus = message
                        showBanner(message, 0xFF1F3A5F.toInt())
                    }
                }
            )
            if (!raw.startsWith("ERR:")) {
                val apps = StoreApp.parseJsonArray(raw)
                apps.groupBy { it.repoName }.forEach { (repoName, list) ->
                    db.replaceAppsForSource(CatalogSource.GITHUB, repoName, list)
                }
                syncStatus = "GitHub TV essentials synced (${apps.size})"
                showBanner(syncStatus, 0xFF163A24.toInt())
            } else {
                syncStatus = raw
                showBanner(raw, 0xFF4D1A1A.toInt())
            }
            syncBusy = false
            reloadLocalState()
        }
    }

    private fun syncAllSources() {
        if (syncBusy) return
        syncBusy = true
        showBanner("Syncing GitHub + F-Droid via Rust streaming core...", 0xFF1F3A5F.toInt())
        syncWorker.execute {
            val warnings = ArrayList<String>()

            // 1. GitHub
            val ghRepos = db.getGitHubRepos().filter { it.enabled }
            val ghJson = JSONArray().apply { ghRepos.forEach { put(it.toJsonObject()) } }
            val ghRaw = FerroNative.nativeSyncGitHubRepos(
                ghJson.toString(),
                profile.abisCsv,
                object : ProgressCallback {
                    override fun onProgress(message: String, current: Long, total: Long) {
                        syncStatus = message
                        showBanner(message, 0xFF1F3A5F.toInt())
                    }
                }
            )
            if (!ghRaw.startsWith("ERR:")) {
                StoreApp.parseJsonArray(ghRaw).groupBy { it.repoName }.forEach { (rn, list) ->
                    db.replaceAppsForSource(CatalogSource.GITHUB, rn, list)
                }
            } else {
                warnings += ghRaw
            }

            // 2. Enabled F-Droid repos (constant-RAM Rust streaming parser)
            for (repo in db.getFDroidRepos().filter { it.enabled }) {
                val fdRaw = FerroNative.nativeSyncFDroidRepo(
                    repo.name,
                    repo.baseUrl,
                    profile.sdkInt,
                    profile.abisCsv,
                    object : ProgressCallback {
                        override fun onProgress(message: String, current: Long, total: Long) {
                            syncStatus = message
                            showBanner(message, 0xFF1F3A5F.toInt())
                        }
                    }
                )
                if (!fdRaw.startsWith("ERR:")) {
                    val apps = StoreApp.parseJsonArray(fdRaw)
                    db.replaceAppsForSource(CatalogSource.FDROID, repo.name, apps)
                } else {
                    warnings += "${repo.name}: $fdRaw"
                }
            }

            syncBusy = false
            syncStatus = if (warnings.isEmpty()) "All catalogs synced (Rust core)" else warnings.joinToString("; ")
            showBanner(syncStatus, if (warnings.isEmpty()) 0xFF163A24.toInt() else 0xFF4A2C16.toInt())
            reloadLocalState()
        }
    }

    private fun enqueueRustInstall(app: StoreApp) {
        showBanner("Queued ${app.name}...", 0xFF1F3A5F.toInt())
        installWorker.execute {
            val res = FerroNative.nativeDownloadAndInstall(
                filesDir.absolutePath,
                prefs.adbHost,
                prefs.adbPort,
                app.downloadUrl,
                app.sha256,
                app.sizeBytes,
                cacheDir.absolutePath,
                object : ProgressCallback {
                    override fun onProgress(message: String, current: Long, total: Long) {
                        val pct = if (total > 0L) " (${current * 100 / total}%)" else ""
                        showBanner("${app.name}: $message$pct", 0xFF4A2C16.toInt())
                    }
                }
            )
            appendLog("${app.name} -> $res")
            showBanner("${app.name}: $res", if (res.startsWith("OK:")) 0xFF163A24.toInt() else 0xFF4D1A1A.toInt())
            reloadLocalState()
        }
    }

    private fun enqueueDirectUrl(url: String) {
        val label = url.substringAfterLast('/').ifBlank { "Direct Package" }
        showBanner("Queued $label...", 0xFF1F3A5F.toInt())
        installWorker.execute {
            val res = FerroNative.nativeDownloadAndInstall(
                filesDir.absolutePath,
                prefs.adbHost,
                prefs.adbPort,
                url,
                "",
                -1L,
                cacheDir.absolutePath,
                object : ProgressCallback {
                    override fun onProgress(message: String, current: Long, total: Long) {
                        val pct = if (total > 0L) " (${current * 100 / total}%)" else ""
                        showBanner("$label: $message$pct", 0xFF4A2C16.toInt())
                    }
                }
            )
            appendLog("$label -> $res")
            showBanner("$label: $res", if (res.startsWith("OK:")) 0xFF163A24.toInt() else 0xFF4D1A1A.toInt())
            reloadLocalState()
        }
    }

    private fun runRustUninstall(packageName: String) {
        showBanner("Uninstalling $packageName via Rust ADB...", 0xFF4A2C16.toInt())
        installWorker.execute {
            val res = FerroNative.nativeUninstallPackage(filesDir.absolutePath, prefs.adbHost, prefs.adbPort, packageName)
            appendLog("Uninstall $packageName -> $res")
            showBanner(res, if (res.startsWith("OK:")) 0xFF163A24.toInt() else 0xFF4D1A1A.toInt())
            reloadLocalState()
        }
    }

    private fun runRustForceStop(packageName: String) {
        installWorker.execute {
            val res = FerroNative.nativeForceStopPackage(filesDir.absolutePath, prefs.adbHost, prefs.adbPort, packageName)
            appendLog("Force-stop $packageName -> $res")
            showBanner("Force-stopped $packageName", 0xFF163A24.toInt())
        }
    }

    private fun appendLog(line: String) {
        mainHandler.post {
            diagLogs += line
            if (diagLogs.size > 120) diagLogs.removeAt(0)
            if (activeTab == Tab.ADB && selectedApp == null) {
                renderActiveView()
            }
        }
    }
}
