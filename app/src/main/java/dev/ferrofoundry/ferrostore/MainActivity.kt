package dev.ferrofoundry.ferrostore

import android.view.KeyEvent

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.ferrofoundry.ferrostore.core.FerroNative
import dev.ferrofoundry.ferrostore.core.MicroGAuthBridge
import dev.ferrofoundry.ferrostore.core.MicroGTokenOutcome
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
import dev.ferrofoundry.ferrostore.ui.FerroType
import dev.ferrofoundry.ferrostore.ui.IconLoader
import dev.ferrofoundry.ferrostore.ui.NavIconKind
import dev.ferrofoundry.ferrostore.ui.NavVectorDrawable
import dev.ferrofoundry.ferrostore.ui.attachTvFocusAnimation
import dev.ferrofoundry.ferrostore.ui.compatColor
import dev.ferrofoundry.ferrostore.ui.computeThreeColumnCardWidth
import dev.ferrofoundry.ferrostore.ui.dp
import dev.ferrofoundry.ferrostore.ui.formatBytes
import dev.ferrofoundry.ferrostore.ui.makeBadgeView
import dev.ferrofoundry.ferrostore.ui.makeGlassSurface
import dev.ferrofoundry.ferrostore.ui.makeLiquidGlassDrawable
import dev.ferrofoundry.ferrostore.ui.makeTvButton
import dev.ferrofoundry.ferrostore.ui.makeTvEditText
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private enum class Tab(val label: String, val icon: NavIconKind) {
        HOME("Home", NavIconKind.HOME),
        SEARCH("Search & Play", NavIconKind.SEARCH),
        UPDATES("Updates", NavIconKind.UPDATES),
        INSTALLED("Installed", NavIconKind.INSTALLED),
        SOURCES("Sources", NavIconKind.SOURCES),
        ADB("ADB Setup", NavIconKind.SETUP)
    }

    private lateinit var profile: DeviceProfile
    private lateinit var prefs: StorePreferences
    private lateinit var db: CatalogDatabase
    private lateinit var tracker: InstalledAppsTracker
    private lateinit var microGBridge: MicroGAuthBridge
    private lateinit var iconLoader: IconLoader

    private val mainHandler = Handler(Looper.getMainLooper())
    private val syncWorker = Executors.newSingleThreadExecutor()
    private val installWorker = Executors.newSingleThreadExecutor()

    private data class NavRowViews(
        val container: LinearLayout,
        val iconDrawable: NavVectorDrawable,
        val labelView: TextView,
        val badgeView: TextView
    )

    private lateinit var navButtons: MutableMap<Tab, NavRowViews>
    private lateinit var railStatusView: TextView
    private lateinit var statusBanner: TextView
    private lateinit var contentHost: FrameLayout
    private lateinit var authModalOverlay: FrameLayout
    private var pendingPostAuthAction: (() -> Unit)? = null

    private var activeTab = Tab.HOME
    private var selectedApp: StoreApp? = null
    private var catalogApps: List<StoreApp> = emptyList()
    private var installedMap: Map<String, InstalledAppInfo> = emptyMap()
    private var syncBusy = false
    private var syncStatus = "Rust core ready"
    private var cardWidthPx = 0
    private val diagLogs = ArrayList<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        profile = DeviceProfile.detect()
        prefs = StorePreferences(applicationContext)
        db = CatalogDatabase(applicationContext)
        tracker = InstalledAppsTracker(applicationContext)
        microGBridge = MicroGAuthBridge(applicationContext)
        iconLoader = IconLoader(applicationContext)
        cardWidthPx = computeThreeColumnCardWidth()
        diagLogs += "FerroStore v0.7.3-rust • ${profile.model} (API ${profile.sdkInt}, ${profile.primaryAbi})"

        setContentView(buildRootLayout())
        reloadLocalState(autoSyncOnStartup = true)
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
        if (::authModalOverlay.isInitialized && authModalOverlay.visibility == View.VISIBLE) {
            dismissPlayAuthModal()
        } else if (selectedApp != null) {
            selectedApp = null
            renderActiveView()
        } else {
            super.onBackPressed()
        }
    }

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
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

        // Clean Obsidian-Glass Navigation Rail
        val rail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = makeGlassSurface(FerroPalette.RAIL, FerroPalette.RAIL, 0x1AFFFFFF, dp(1), 0f)
            setPadding(dp(16), dp(24), dp(16), dp(18))
            layoutParams = LinearLayout.LayoutParams(dp(216), ViewGroup.LayoutParams.MATCH_PARENT)
        }

        val brandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(8)
                bottomMargin = dp(24)
            }
        }
        brandRow.addView(TextView(this).apply {
            text = "FERRO"
            textSize = 19f
            typeface = FerroType.BRAND
            letterSpacing = 0.04f
            setTextColor(FerroPalette.TEXT)
        })
        brandRow.addView(TextView(this).apply {
            text = "STORE"
            textSize = 19f
            typeface = FerroType.DISPLAY
            letterSpacing = 0.04f
            setTextColor(FerroPalette.TEXT_SUB)
        })
        rail.addView(brandRow)

        navButtons = LinkedHashMap()
        for (tab in Tab.entries) {
            val iconDrawable = NavVectorDrawable(tab.icon, FerroPalette.MUTED, dp(18))
            val iconView = ImageView(this).apply {
                setImageDrawable(iconDrawable)
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                    marginEnd = dp(12)
                }
            }
            val labelView = TextView(this).apply {
                text = tab.label
                textSize = 13.5f
                typeface = FerroType.LABEL
                setTextColor(FerroPalette.MUTED)
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val badgeView = TextView(this).apply {
                visibility = View.GONE
                textSize = 10.5f
                typeface = FerroType.LABEL
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                minWidth = dp(20)
                setPadding(dp(6), dp(1), dp(6), dp(1))
                background = makeGlassSurface(FerroPalette.ACCENT, FerroPalette.ACCENT, 0, 0, dp(999).toFloat())
            }
            val rowContainer = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
                addView(iconView)
                addView(labelView)
                addView(badgeView)
                attachTvFocusAnimation(1.02f) { focused ->
                    val active = activeTab == tab && selectedApp == null
                    val fg = when {
                        focused -> Color.WHITE
                        active -> FerroPalette.TEXT
                        else -> FerroPalette.MUTED
                    }
                    labelView.setTextColor(fg)
                    iconDrawable.setTintColor(fg)
                }
                setOnClickListener {
                    selectedApp = null
                    activeTab = tab
                    statusBanner.visibility = View.GONE
                    updateNavHighlight()
                    renderActiveView()
                }
            }
            navButtons[tab] = NavRowViews(rowContainer, iconDrawable, labelView, badgeView)
            rail.addView(rowContainer)
        }

        rail.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(1, 0, 1f)
        })

        val bottomStatusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(4))
        }
        bottomStatusRow.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(8) }
            background = makeGlassSurface(FerroPalette.GREEN, FerroPalette.GREEN, 0, 0, dp(999).toFloat())
        })
        railStatusView = TextView(this).apply {
            text = "ADB Ready • ${catalogApps.size} Apps"
            textSize = 11f
            typeface = FerroType.BODY
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(FerroPalette.MUTED)
        }
        bottomStatusRow.addView(railStatusView)
        rail.addView(bottomStatusRow)

        val rightCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            setPadding(dp(26), dp(22), dp(26), dp(18))
        }

        statusBanner = TextView(this).apply {
            visibility = View.GONE
            textSize = 12.5f
            typeface = FerroType.LABEL
            setTextColor(FerroPalette.TEXT)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
            setOnClickListener { visibility = View.GONE }
        }
        rightCol.addView(statusBanner)

        contentHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        rightCol.addView(contentHost)

        root.addView(rail)
        root.addView(rightCol)

        authModalOverlay = FrameLayout(this).apply {
            visibility = View.GONE
            setBackgroundColor(0xCC04060A.toInt())
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnClickListener { dismissPlayAuthModal() }
        }

        val outerStack = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(root)
            addView(authModalOverlay)
        }

        updateNavHighlight()
        return outerStack
    }

    private fun dismissPlayAuthModal() {
        pendingPostAuthAction = null
        authModalOverlay.removeAllViews()
        authModalOverlay.visibility = View.GONE
    }

    private fun showPlayAuthModal(subtitleReason: String, onAuthenticated: () -> Unit) {
        pendingPostAuthAction = onAuthenticated
        val mg = microGBridge.inspect()

        authModalOverlay.removeAllViews()

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setPadding(dp(26), dp(22), dp(26), dp(22))
            background = makeGlassSurface(
                0xFA1B2436.toInt(),
                0xFA101622.toInt(),
                0x66FFFFFF,
                dp(1),
                dp(24).toFloat()
            )
            layoutParams = FrameLayout.LayoutParams(dp(580), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER
            }
        }

        card.addView(TextView(this).apply {
            text = "GOOGLE PLAY SIGN-IN REQUIRED"
            textSize = 10.5f
            typeface = FerroType.LABEL
            letterSpacing = 0.10f
            setTextColor(FerroPalette.ACCENT)
        })

        card.addView(TextView(this).apply {
            text = "Choose Play Store Session"
            textSize = 21f
            typeface = FerroType.DISPLAY
            setTextColor(FerroPalette.TEXT)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2); bottomMargin = dp(6) }
        })

        card.addView(TextView(this).apply {
            text = subtitleReason
            textSize = 12.5f
            typeface = FerroType.BODY
            setTextColor(FerroPalette.TEXT_SUB)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        })

        val modalStatus = TextView(this).apply {
            visibility = View.GONE
            textSize = 12f
            typeface = FerroType.LABEL
            setTextColor(FerroPalette.TEXT)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        card.addView(modalStatus)

        fun setModalStatus(msg: String, bgTop: Int) {
            mainHandler.post {
                modalStatus.text = msg
                modalStatus.background = makeGlassSurface(bgTop, bgTop, 0x44FFFFFF, dp(1), dp(999).toFloat())
                modalStatus.visibility = View.VISIBLE
            }
        }

        fun completeAuthAndResume() {
            val next = pendingPostAuthAction
            mainHandler.post {
                dismissPlayAuthModal()
                renderActiveView()
                next?.invoke()
            }
        }

        // Option 1: Anonymous Aurora Session (1-Click)
        val anonBtn = makeTvButton(this, "Continue Anonymously (No Login)", primary = true) {
            setModalStatus("Acquiring anonymous Android TV Play session...", 0xFF1F3A5F.toInt())
            syncWorker.execute {
                val raw = FerroNative.nativeAcquireAuroraSession(
                    prefs.auroraDispenserUrl,
                    profile.model,
                    profile.sdkInt,
                    profile.abisCsv
                )
                if (raw.startsWith("ERR:")) {
                    appendLog("Anonymous dispenser error: $raw")
                    setModalStatus(raw, 0xFF4D1A1A.toInt())
                } else {
                    val obj = JSONObject(raw)
                    val email = obj.optString("email", "anonymous@aurora")
                    prefs.playAuthEmail = email
                    prefs.playAuthToken = obj.optString("authToken")
                    prefs.playGsfId = obj.optString("gsfId").ifBlank { microGBridge.readGsfIdHex() }
                    prefs.playAuthMode = "ANONYMOUS"
                    appendLog("Anonymous Play session active: $email")
                    showBanner("Anonymous Play session active: $email", 0xFF163A24.toInt())
                    completeAuthAndResume()
                }
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        card.addView(anonBtn)

        // Option 2: Google Account via microG (Auto-connect if signed in, or open microG login)
        val mgLabel = when {
            !mg.microGInstalled -> "Install microG Services Core First"
            mg.googleAccounts.isNotEmpty() -> "Continue as ${mg.googleAccounts.first()} (microG)"
            else -> "Sign in with Google Account (microG)"
        }
        val googleBtn = makeTvButton(this, mgLabel) {
            if (!mg.microGInstalled) {
                dismissPlayAuthModal()
                syncObtainiumOnly()
                showBanner("Syncing microG Services Core + Companion—install both from Home!", 0xFF1F3A5F.toInt())
                return@makeTvButton
            }
            val currentMg = microGBridge.inspect()
            if (currentMg.googleAccounts.isEmpty()) {
                setModalStatus("Opening microG Google sign-in — sign in, then click this button again to continue", 0xFF1F3A5F.toInt())
                microGBridge.launchAddGoogleAccount(this@MainActivity) { msg ->
                    setModalStatus(msg, 0xFF1F3A5F.toInt())
                }
                return@makeTvButton
            }

            setModalStatus("Activating Google Account Play session...", 0xFF1F3A5F.toInt())
            syncWorker.execute {
                when (val outcome = microGBridge.fetchMicroGPlayToken(this@MainActivity)) {
                    is MicroGTokenOutcome.Success -> {
                        val gsf = microGBridge.readGsfIdHex()
                        val finalTok = if (outcome.token.startsWith("aas_et/")) {
                            val ex = FerroNative.nativeExchangeGoogleToken(outcome.email, outcome.token, gsf, profile.sdkInt)
                            if (!ex.startsWith("ERR:")) JSONObject(ex).optString("authToken", outcome.token) else outcome.token
                        } else {
                            outcome.token
                        }
                        prefs.playAuthEmail = outcome.email
                        prefs.playAuthToken = finalTok
                        prefs.playGsfId = gsf
                        prefs.playAuthMode = "GOOGLE_ACCOUNT"
                        appendLog("Google Account Play session active: ${outcome.email}")
                        showBanner("Google Account Play session active: ${outcome.email}", 0xFF163A24.toInt())
                        completeAuthAndResume()
                    }
                    is MicroGTokenOutcome.NeedsConsent -> {
                        mainHandler.post {
                            outcome.intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            runCatching { startActivity(outcome.intent) }
                            setModalStatus("Approve microG Play permission on screen, then click again", 0xFF1F3A5F.toInt())
                        }
                    }
                    is MicroGTokenOutcome.Failure -> {
                        appendLog("microG auth error: ${outcome.reason}")
                        setModalStatus(outcome.reason, 0xFF4D1A1A.toInt())
                    }
                }
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        card.addView(googleBtn)

        // Option 3: Direct Google AAS Token paste right inside the popup
        val aasRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val aasBox = makeTvEditText(this, "Or paste Google AAS token (aas_et/...)").apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        aasRow.addView(aasBox)
        aasRow.addView(makeTvButton(this, "Use Token") {
            hideKeyboard(aasBox)
            val tok = aasBox.text.toString().trim()
            if (tok.isEmpty()) return@makeTvButton
            setModalStatus("Exchanging Google AAS token...", 0xFF1F3A5F.toInt())
            syncWorker.execute {
                val gsf = microGBridge.readGsfIdHex()
                val raw = FerroNative.nativeExchangeGoogleToken("", tok, gsf, profile.sdkInt)
                if (raw.startsWith("ERR:")) {
                    setModalStatus(raw, 0xFF4D1A1A.toInt())
                } else {
                    val obj = JSONObject(raw)
                    val email = obj.optString("email", "google-account")
                    prefs.playAuthEmail = email
                    prefs.playAuthToken = obj.optString("authToken")
                    prefs.playGsfId = gsf
                    prefs.playAuthMode = "GOOGLE_ACCOUNT"
                    showBanner("Google Account Play session active: $email", 0xFF163A24.toInt())
                    completeAuthAndResume()
                }
            }
        })
        card.addView(aasRow)

        // Footer row: microG Settings shortcut (if installed) + Cancel
        val footerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        if (mg.microGInstalled) {
            footerRow.addView(makeTvButton(this, "microG Settings") {
                microGBridge.openMicroGSettings(this@MainActivity)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(8)
                }
            })
        }
        footerRow.addView(makeTvButton(this, "Cancel") { dismissPlayAuthModal() })
        card.addView(footerRow)

        authModalOverlay.addView(card)
        authModalOverlay.visibility = View.VISIBLE
        anonBtn.requestFocus()
    }

    private fun updateNavHighlight() {
        val updateCount = computeUpdatableApps().size
        for ((tab, row) in navButtons) {
            if (tab == Tab.UPDATES && updateCount > 0) {
                row.badgeView.text = updateCount.toString()
                row.badgeView.visibility = View.VISIBLE
            } else {
                row.badgeView.visibility = View.GONE
            }
            val selected = tab == activeTab && selectedApp == null
            if (!row.container.isFocused) {
                val fg = if (selected) FerroPalette.TEXT else FerroPalette.MUTED
                row.labelView.setTextColor(fg)
                row.iconDrawable.setTintColor(fg)
                row.container.background = makeLiquidGlassDrawable(
                    context = this,
                    idleTop = if (selected) FerroPalette.PILL_IDLE else Color.TRANSPARENT,
                    idleBottom = if (selected) FerroPalette.PILL_IDLE else Color.TRANSPARENT,
                    focusTop = FerroPalette.PILL_FOCUS,
                    focusBottom = FerroPalette.PILL_FOCUS,
                    idleBorder = if (selected) FerroPalette.STROKE_SUBTLE else Color.TRANSPARENT,
                    focusBorder = FerroPalette.ACCENT,
                    radiusDp = 14
                )
            }
        }
        if (::railStatusView.isInitialized) {
            railStatusView.text = if (syncBusy) "Syncing sources..." else "ADB Ready • ${catalogApps.size} Apps"
        }
    }

    private fun showBanner(message: String, topColor: Int, bottomColor: Int = topColor) {
        mainHandler.post {
            statusBanner.text = message
            statusBanner.maxLines = 2
            statusBanner.ellipsize = android.text.TextUtils.TruncateAt.END
            statusBanner.background = makeGlassSurface(
                topColor,
                bottomColor,
                0x38FFFFFF,
                dp(1),
                dp(14).toFloat()
            )
            statusBanner.visibility = View.VISIBLE
            railStatusView.text = if (syncBusy) "Syncing sources..." else "ADB Ready • ${catalogApps.size} Apps"
        }
    }

    private fun reloadLocalState(autoSyncOnStartup: Boolean = false) {
        syncWorker.execute {
            val apps = db.queryApps(strictTvOnly = prefs.strictTvFilter, limit = 500)
            val inst = tracker.scanInstalledApps()
            val hasObtainium = apps.any { it.source == CatalogSource.OBTAINIUM }
            val hasFdroid = apps.any { it.source == CatalogSource.FDROID }
            val isStale = (System.currentTimeMillis() - prefs.lastFullSyncMs) > 6L * 60L * 60L * 1000L
            mainHandler.post {
                catalogApps = apps
                installedMap = inst
                updateNavHighlight()
                renderActiveView()
                if (autoSyncOnStartup) {
                    prewarmPlaySessionSilently()
                    if (!hasObtainium || !hasFdroid || isStale) {
                        syncAllSources(silentBackground = apps.isNotEmpty())
                    }
                }
            }
        }
    }

    private fun prewarmPlaySessionSilently() {
        if (prefs.playAuthToken.isNotBlank()) return
        syncWorker.execute {
            if (prefs.playAuthToken.isNotBlank()) return@execute
            when (val outcome = microGBridge.fetchMicroGPlayToken(this@MainActivity)) {
                is MicroGTokenOutcome.Success -> {
                    val gsf = microGBridge.readGsfIdHex()
                    val finalTok = if (outcome.token.startsWith("aas_et/")) {
                        val ex = FerroNative.nativeExchangeGoogleToken(outcome.email, outcome.token, gsf, profile.sdkInt)
                        if (!ex.startsWith("ERR:")) JSONObject(ex).optString("authToken", outcome.token) else outcome.token
                    } else {
                        outcome.token
                    }
                    prefs.playAuthEmail = outcome.email
                    prefs.playAuthToken = finalTok
                    prefs.playGsfId = gsf
                    prefs.playAuthMode = "GOOGLE_ACCOUNT"
                    appendLog("Auto-connected Google Play via microG: ${outcome.email}")
                }
                else -> {
                    val sessRaw = FerroNative.nativeAcquireAuroraSession(
                        prefs.auroraDispenserUrl,
                        profile.model,
                        profile.sdkInt,
                        profile.abisCsv
                    )
                    if (!sessRaw.startsWith("ERR:")) {
                        val obj = JSONObject(sessRaw)
                        val email = obj.optString("email", "anonymous@aurora")
                        prefs.playAuthEmail = email
                        prefs.playAuthToken = obj.optString("authToken")
                        prefs.playGsfId = obj.optString("gsfId").ifBlank { microGBridge.readGsfIdHex() }
                        prefs.playAuthMode = "ANONYMOUS"
                        appendLog("Auto-connected anonymous Play session: $email")
                    }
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
            ).apply { bottomMargin = dp(16) }
        }
        header.addView(TextView(this).apply {
            text = "Discover TV Apps"
            textSize = 25f
            typeface = FerroType.DISPLAY
            setTextColor(FerroPalette.TEXT)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(makeTvButton(this, if (prefs.strictTvFilter) "Catalog: TV Only" else "Catalog: TV + Phone/Tablet", primary = false) {
            prefs.strictTvFilter = !prefs.strictTvFilter
            reloadLocalState()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(10) }
        })
        header.addView(makeTvButton(this, if (syncBusy) "Syncing..." else "Sync Sources", primary = false) {
            syncAllSources()
        })
        col.addView(header)

        if (catalogApps.isEmpty()) {
            col.addView(TextView(this).apply {
                text = "Catalog is empty. Press 'Sync Sources' to fetch Obtainium, F-Droid, and IzzyOnDroid TV apps."
                textSize = 14f
                typeface = FerroType.BODY
                setTextColor(FerroPalette.TEXT_SUB)
                setPadding(dp(20), dp(18), dp(20), dp(18))
                background = makeGlassSurface(FerroPalette.CARD_IDLE, FerroPalette.CARD_IDLE, FerroPalette.STROKE_CARD, dp(1), dp(18).toFloat())
            })
        } else {
            val featured = catalogApps.firstOrNull { it.packageName == "com.neilturner.aerialviews" }
                ?: catalogApps.firstOrNull { it.compatTier.name == "TV_NATIVE" }
                ?: catalogApps.first()
            val featInst = installedMap[featured.packageName]

            val heroCard = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(20), dp(16), dp(20), dp(16))
                background = makeGlassSurface(FerroPalette.HERO_TOP, FerroPalette.HERO_BOTTOM, FerroPalette.STROKE_SUBTLE, dp(1), dp(18).toFloat())
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(18) }
            }
            val heroIcon = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(64), dp(64)).apply { marginEnd = dp(18) }
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
                background = makeGlassSurface(0xFF232938.toInt(), 0xFF171C27.toInt(), FerroPalette.STROKE_SUBTLE, dp(1), dp(14).toFloat())
            }
            iconLoader.load(featured.iconUrl, featured.name, featured.packageName, featured.repoName, heroIcon)
            heroCard.addView(heroIcon)

            val heroMeta = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(16)
                }
            }
            heroMeta.addView(TextView(this).apply {
                text = "FEATURED FOR TV"
                textSize = 10f
                typeface = FerroType.LABEL
                letterSpacing = 0.08f
                setTextColor(FerroPalette.ACCENT)
            })
            heroMeta.addView(TextView(this).apply {
                text = "${featured.name} v${featured.versionName}"
                textSize = 19f
                typeface = FerroType.DISPLAY
                setTextColor(FerroPalette.TEXT)
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2) }
            })
            heroMeta.addView(TextView(this).apply {
                text = featured.summary
                textSize = 12.5f
                typeface = FerroType.BODY
                setTextColor(FerroPalette.TEXT_SUB)
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(3) }
            })
            heroCard.addView(heroMeta)

            val heroBtnStack = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            val heroBtnText = if (featInst != null && featured.versionCode > featInst.versionCode) {
                "Update"
            } else if (featInst != null) {
                "Open"
            } else {
                "Install"
            }
            heroBtnStack.addView(makeTvButton(this, heroBtnText, primary = true) {
                if (featInst != null && featured.versionCode <= featInst.versionCode) {
                    tracker.launchApp(featured.packageName)
                } else {
                    enqueueAppInstall(featured)
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(dp(116), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            })
            heroBtnStack.addView(makeTvButton(this, "Details") {
                selectedApp = featured
                renderActiveView()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(dp(116), ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            heroCard.addView(heroBtnStack)
            col.addView(heroCard)

            val grouped = catalogApps.groupBy { it.category }.entries.sortedByDescending { it.value.size }
            for ((category, list) in grouped) {
                col.addView(TextView(this).apply {
                    text = category
                    textSize = 16.5f
                    typeface = FerroType.DISPLAY
                    setTextColor(FerroPalette.TEXT)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = dp(8)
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
                        dp(172)
                    )
                    adapter = AppCardAdapter(
                        context = this@MainActivity,
                        iconLoader = iconLoader,
                        cardWidthPx = cardWidthPx,
                        onSelect = { app ->
                            selectedApp = app
                            renderActiveView()
                        },
                        onQuickInstall = { app -> enqueueAppInstall(app) }
                    ).apply { submit(list.take(25), installedMap) }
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

        val searchSubView = TextView(this).apply {
            text = if (prefs.playAuthToken.isNotBlank()) {
                "Live Search Active • Play Session: ${prefs.playAuthEmail} (${prefs.playAuthMode})"
            } else {
                "Live Search Active • Results appear automatically as you type"
            }
            textSize = 12f
            typeface = FerroType.BODY
            setTextColor(FerroPalette.MUTED)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        col.addView(TextView(this).apply {
            text = "Search All Sources & Google Play"
            textSize = 23f
            typeface = FerroType.DISPLAY
            setTextColor(FerroPalette.TEXT)
        })
        col.addView(searchSubView)

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        val searchBox = makeTvEditText(this, "Type app name (e.g. Nuvio, JioCinema, VLC, Kodi)...").apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }
        val gridAdapter = AppCardAdapter(
            context = this,
            iconLoader = iconLoader,
            cardWidthPx = cardWidthPx,
            onSelect = { app ->
                selectedApp = app
                renderActiveView()
            },
            onQuickInstall = { app -> enqueueAppInstall(app) }
        )

        val grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@MainActivity, 3)
            clipChildren = false
            itemAnimator = null
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            adapter = gridAdapter
        }

        var lastLivePlayQuery = ""
        var pendingPlayRunnable: Runnable? = null

        fun executePlayQuery(q: String, explicitTrigger: Boolean) {
            if (q.isEmpty()) return
            if (explicitTrigger) {
                showBanner("Searching Play Store for '$q'...", 0xFF1F3A5F.toInt())
            }
            syncWorker.execute {
                var token = prefs.playAuthToken
                var gsf = prefs.playGsfId

                // Silently acquire anonymous / microG session if not yet active
                if (token.isBlank()) {
                    when (val outcome = microGBridge.fetchMicroGPlayToken(this@MainActivity)) {
                        is MicroGTokenOutcome.Success -> {
                            gsf = microGBridge.readGsfIdHex()
                            val finalTok = if (outcome.token.startsWith("aas_et/")) {
                                val ex = FerroNative.nativeExchangeGoogleToken(outcome.email, outcome.token, gsf, profile.sdkInt)
                                if (!ex.startsWith("ERR:")) JSONObject(ex).optString("authToken", outcome.token) else outcome.token
                            } else {
                                outcome.token
                            }
                            token = finalTok
                            prefs.playAuthEmail = outcome.email
                            prefs.playAuthToken = token
                            prefs.playGsfId = gsf
                            prefs.playAuthMode = "GOOGLE_ACCOUNT"
                        }
                        else -> {
                            val sessRaw = FerroNative.nativeAcquireAuroraSession(
                                prefs.auroraDispenserUrl,
                                profile.model,
                                profile.sdkInt,
                                profile.abisCsv
                            )
                            if (!sessRaw.startsWith("ERR:")) {
                                val obj = JSONObject(sessRaw)
                                token = obj.optString("authToken")
                                gsf = obj.optString("gsfId").ifBlank { microGBridge.readGsfIdHex() }
                                prefs.playAuthEmail = obj.optString("email", "anonymous@aurora")
                                prefs.playAuthToken = token
                                prefs.playGsfId = gsf
                                prefs.playAuthMode = "ANONYMOUS"
                            } else if (explicitTrigger) {
                                mainHandler.post {
                                    showPlayAuthModal("Could not auto-connect Play Store ($sessRaw). Choose a sign-in method:") {
                                        executePlayQuery(q, true)
                                    }
                                }
                                return@execute
                            } else {
                                return@execute
                            }
                        }
                    }
                    mainHandler.post {
                        searchSubView.text = "Live Search Active • Play Session: ${prefs.playAuthEmail} (${prefs.playAuthMode})"
                    }
                }

                val raw = FerroNative.nativePlaySearch(token, gsf, q, profile.sdkInt, profile.abisCsv)
                if (raw.startsWith("ERR:")) {
                    prefs.playAuthToken = ""
                    appendLog("Play search error: $raw")
                    if (explicitTrigger) {
                        mainHandler.post {
                            showPlayAuthModal("Play session expired ($raw). Choose a sign-in method:") {
                                executePlayQuery(q, true)
                            }
                        }
                    }
                    return@execute
                }

                val playApps = StoreApp.parseJsonArray(raw)
                db.upsertApps(playApps)
                lastLivePlayQuery = q.lowercase()

                // Merge live Play results with all matching local Obtainium/F-Droid/IzzyOnDroid apps
                val currentText = searchBox.text.toString().trim()
                if (currentText.equals(q, ignoreCase = true) || explicitTrigger) {
                    val sf = sourceFilter
                    val localMatches = db.queryApps(q, sf, false, 80)
                    val combined = if (sf == null) {
                        val localFirst = localMatches.filter { it.source != CatalogSource.PLAY }
                        (localFirst + playApps + localMatches).distinctBy { "${it.source.name}:${it.packageName}" }
                    } else if (sf == CatalogSource.PLAY) {
                        (playApps + localMatches).distinctBy { "${it.source.name}:${it.packageName}" }
                    } else {
                        localMatches
                    }
                    mainHandler.post {
                        gridAdapter.submit(combined, installedMap)
                        if (explicitTrigger) {
                            grid.post { grid.getChildAt(0)?.requestFocus() }
                        }
                    }
                    if (explicitTrigger) {
                        showBanner("Found ${combined.size} apps for '$q' — select a card to install", 0xFF163A24.toInt())
                    }
                }
            }
        }

        fun runLiveQuery(triggerPlayDebounce: Boolean = true) {
            val q = searchBox.text.toString().trim()
            val sf = sourceFilter

            // 1. Immediate 0ms local SQLite search across Obtainium + F-Droid + IzzyOnDroid + cached Play
            syncWorker.execute {
                var res = db.queryApps(q, sf, false, 120)
                if (res.isEmpty() && sf == CatalogSource.PLAY && q.isNotBlank()) {
                    res = db.queryApps("", CatalogSource.PLAY, false, 80)
                }
                mainHandler.post { gridAdapter.submit(res, installedMap) }
            }

            // 2. Debounced 350ms live Play Store search while typing (no Enter key required)
            pendingPlayRunnable?.let { mainHandler.removeCallbacks(it) }
            if (triggerPlayDebounce && q.length >= 2 && (sf == null || sf == CatalogSource.PLAY)) {
                if (!q.equals(lastLivePlayQuery, ignoreCase = true)) {
                    val task = Runnable { executePlayQuery(q, explicitTrigger = false) }
                    pendingPlayRunnable = task
                    mainHandler.postDelayed(task, 350L)
                }
            }
        }

        fun runExplicitPlaySearch() {
            hideKeyboard(searchBox)
            pendingPlayRunnable?.let { mainHandler.removeCallbacks(it) }
            val q = searchBox.text.toString().trim()
            if (q.isEmpty()) {
                showBanner("Enter an app name first to search Play Store", 0xFF4A2C16.toInt())
                return
            }
            executePlayQuery(q, explicitTrigger = true)
        }

        searchBox.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                runExplicitPlaySearch()
                true
            } else {
                false
            }
        }
        searchBox.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_UP && keyCode == KeyEvent.KEYCODE_ENTER) {
                runExplicitPlaySearch()
                true
            } else {
                false
            }
        }

        bar.addView(searchBox)
        bar.addView(makeTvButton(this, "Search Play", primary = true) { runExplicitPlaySearch() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
        })
        bar.addView(makeTvButton(this, "All") { hideKeyboard(searchBox); sourceFilter = null; runLiveQuery(false) }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) }
        })
        bar.addView(makeTvButton(this, "Play") { hideKeyboard(searchBox); sourceFilter = CatalogSource.PLAY; runLiveQuery(false) }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) }
        })
        bar.addView(makeTvButton(this, "Obtainium") { hideKeyboard(searchBox); sourceFilter = CatalogSource.OBTAINIUM; runLiveQuery(false) }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) }
        })
        bar.addView(makeTvButton(this, "F-Droid") { hideKeyboard(searchBox); sourceFilter = CatalogSource.FDROID; runLiveQuery(false) })
        col.addView(bar)

        col.addView(grid)

        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { runLiveQuery(true) }
            override fun afterTextChanged(s: Editable?) {}
        })
        runLiveQuery(false)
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
            typeface = FerroType.DISPLAY
            setTextColor(FerroPalette.TEXT)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (updatable.isNotEmpty()) {
            header.addView(makeTvButton(this, "Update All Silently", primary = true) {
                updatable.forEach { enqueueAppInstall(it) }
            })
        }
        col.addView(header)

        if (updatable.isEmpty()) {
            col.addView(TextView(this).apply {
                text = "All tracked apps are up to date."
                textSize = 14f
                typeface = FerroType.BODY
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
                        "Update" to { enqueueAppInstall(app) }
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
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(24))
        }

        col.addView(TextView(this).apply {
            text = "Installed User Apps (${list.size})"
            textSize = 23f
            typeface = FerroType.DISPLAY
            setTextColor(FerroPalette.TEXT)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        })

        for (app in list) {
            col.addView(buildInstalledAppCard(app))
        }
        scroll.addView(col)
        return scroll
    }

    private fun buildInstalledAppCard(app: InstalledAppInfo): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(11), dp(14), dp(11))
            background = makeGlassSurface(0xAA131926.toInt(), 0xAA0E131D.toInt(), FerroPalette.STROKE_SUBTLE, dp(1), dp(14).toFloat())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(this).apply {
            text = app.label
            textSize = 14f
            typeface = FerroType.DISPLAY
            setTextColor(FerroPalette.TEXT)
        })
        val kindLabel = if (app.isTvNative) "TV Native" else "Phone / Tablet"
        textCol.addView(TextView(this).apply {
            text = "${app.packageName} • v${app.versionName} (${app.versionCode}) • $kindLabel"
            textSize = 11.5f
            typeface = FerroType.BODY
            setTextColor(FerroPalette.MUTED)
        })
        topRow.addView(textCol)
        for ((label, handler) in listOf<Pair<String, () -> Unit>>(
            "Open" to { tracker.launchApp(app.packageName) },
            "Stop" to { runRustForceStop(app.packageName) },
            "Uninstall" to { runRustUninstall(app.packageName) }
        )) {
            topRow.addView(makeTvButton(this, label, onClick = handler).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) }
            })
        }
        card.addView(topRow)

        val compatRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        compatRow.addView(TextView(this).apply {
            text = "Display:"
            textSize = 11.5f
            typeface = FerroType.LABEL
            setTextColor(FerroPalette.TEXT_SUB)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
        })
        for ((label, mode) in listOf(
            "Keep Ratio" to "keep_ratio",
            "Portrait Box (9:16)" to "portrait_box",
            "Auto-Fit" to "auto_fit"
        )) {
            compatRow.addView(makeTvButton(this, label) {
                launchAppWithCompatMode(app.packageName, mode)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
            })
        }
        card.addView(compatRow)
        return card
    }

    private fun buildSourcesView(): View {
        val mg = microGBridge.inspect()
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
            text = "Catalog Sources"
            textSize = 23f
            typeface = FerroType.DISPLAY
            setTextColor(FerroPalette.TEXT)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(makeTvButton(this, if (syncBusy) "Syncing..." else "Sync All Now", primary = true) {
            syncAllSources()
        })
        col.addView(header)

        // 1. Dual Play Store Bridge: Anonymous Session + Google Account (microG / Direct AAS)
        val playBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = makeGlassSurface(0xCC18202E.toInt(), 0xCC111722.toInt(), FerroPalette.STROKE_SUBTLE, dp(1), dp(20).toFloat())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        playBox.addView(TextView(this).apply {
            text = "Google Play Store Bridge (Anonymous + Google Account)"
            textSize = 15.5f
            typeface = FerroType.DISPLAY
            setTextColor(FerroPalette.TEXT)
        })
        val mgSummary = buildString {
            append("microG Services: ").append(if (mg.microGInstalled) "Installed" else "Missing")
            append("  •  Companion: ").append(if (mg.companionInstalled) "Installed" else "Missing")
            append("  •  GSF ID: ").append(mg.gsfIdHex.ifBlank { "none" })
            append("  •  Account: ").append(mg.googleAccounts.joinToString().ifBlank { "none" })
            if (prefs.playAuthEmail.isNotBlank()) {
                append("\nActive Play Session: ${prefs.playAuthEmail}  [${prefs.playAuthMode}]")
            }
        }
        playBox.addView(TextView(this).apply {
            text = mgSummary
            textSize = 12f
            typeface = FerroType.BODY
            setTextColor(FerroPalette.TEXT_SUB)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6); bottomMargin = dp(12) }
        })

        // Mode A: Google Account (microG)
        val playBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        if (mg.microGInstalled) {
            playBtnRow.addView(makeTvButton(this, "1. microG Settings") {
                if (!microGBridge.openMicroGSettings(this@MainActivity)) {
                    showBanner("Could not launch microG Settings", 0xFF4D1A1A.toInt())
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
            })
            playBtnRow.addView(makeTvButton(this, "2. Sign in Google") {
                microGBridge.launchAddGoogleAccount(this@MainActivity) { msg ->
                    showBanner(msg, 0xFF1F3A5F.toInt())
                    mainHandler.post { renderActiveView() }
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
            })
            playBtnRow.addView(makeTvButton(this, "3. Use Google Account", primary = true) {
                showBanner("Activating Google Account Play session...", 0xFF1F3A5F.toInt())
                syncWorker.execute {
                    when (val outcome = microGBridge.fetchMicroGPlayToken(this@MainActivity)) {
                        is MicroGTokenOutcome.Success -> {
                            val gsf = microGBridge.readGsfIdHex()
                            val finalTok = if (outcome.token.startsWith("aas_et/")) {
                                val ex = FerroNative.nativeExchangeGoogleToken(outcome.email, outcome.token, gsf, profile.sdkInt)
                                if (!ex.startsWith("ERR:")) JSONObject(ex).optString("authToken", outcome.token) else outcome.token
                            } else {
                                outcome.token
                            }
                            prefs.playAuthEmail = outcome.email
                            prefs.playAuthToken = finalTok
                            prefs.playGsfId = gsf
                            prefs.playAuthMode = "GOOGLE_ACCOUNT"
                            appendLog("Google Account Play session active: ${outcome.email}")
                            showBanner("Google Account Play session active: ${outcome.email}", 0xFF163A24.toInt())
                            mainHandler.post { renderActiveView() }
                        }
                        is MicroGTokenOutcome.NeedsConsent -> {
                            mainHandler.post {
                                outcome.intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                runCatching { startActivity(outcome.intent) }
                                showBanner("Approve microG Play permission on screen, then press '3. Use Google Account' again", 0xFF1F3A5F.toInt())
                            }
                        }
                        is MicroGTokenOutcome.Failure -> {
                            appendLog("microG auth error: ${outcome.reason}")
                            showBanner("microG auth error: ${outcome.reason}", 0xFF4D1A1A.toInt())
                        }
                    }
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
            })
        } else {
            playBtnRow.addView(makeTvButton(this, "Sync microG GmsCore (~35 MB)", primary = true) {
                syncObtainiumOnly()
                showBanner("Syncing microG Services Core + Companion—install both from Home!", 0xFF1F3A5F.toInt())
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
            })
        }
        if (prefs.playAuthToken.isNotBlank()) {
            playBtnRow.addView(makeTvButton(this, "Sign Out") {
                prefs.playAuthEmail = ""
                prefs.playAuthToken = ""
                prefs.playAuthMode = "NONE"
                showBanner("Cleared Play session", 0xFF1F3A5F.toInt())
                renderActiveView()
            })
        }
        playBox.addView(playBtnRow)

        // Mode B: Anonymous Aurora Dispenser
        val auroraInput = makeTvEditText(this, "https://auroraoss.com/api/auth", prefs.auroraDispenserUrl)
        playBox.addView(buildInputActionRow(auroraInput, "Anonymous Login") {
            hideKeyboard(auroraInput)
            val u = auroraInput.text.toString().trim()
            prefs.auroraDispenserUrl = u
            showBanner("Requesting anonymous Android TV Play session...", 0xFF1F3A5F.toInt())
            syncWorker.execute {
                val raw = FerroNative.nativeAcquireAuroraSession(u, profile.model, profile.sdkInt, profile.abisCsv)
                if (raw.startsWith("ERR:")) {
                    appendLog("Anonymous dispenser error: $raw")
                    showBanner(raw, 0xFF4D1A1A.toInt())
                } else {
                    val obj = JSONObject(raw)
                    val email = obj.optString("email", "anonymous@aurora")
                    prefs.playAuthEmail = email
                    prefs.playAuthToken = obj.optString("authToken")
                    prefs.playGsfId = obj.optString("gsfId").ifBlank { microGBridge.readGsfIdHex() }
                    prefs.playAuthMode = "ANONYMOUS"
                    appendLog("Anonymous Play session active: $email")
                    showBanner("Anonymous Play session active: $email", 0xFF163A24.toInt())
                    mainHandler.post { renderActiveView() }
                }
            }
        })

        // Mode C: Direct Google AAS / OAuth Token Paste (for headless Google login without microG UI)
        val aasInput = makeTvEditText(this, "Optional: paste Google AAS token (aas_et/...) for direct Google Play login")
        playBox.addView(buildInputActionRow(aasInput, "Login with AAS Token") {
            hideKeyboard(aasInput)
            val tok = aasInput.text.toString().trim()
            if (tok.isNotEmpty()) {
                showBanner("Exchanging Google AAS token for Play session...", 0xFF1F3A5F.toInt())
                syncWorker.execute {
                    val gsf = microGBridge.readGsfIdHex()
                    val raw = FerroNative.nativeExchangeGoogleToken("", tok, gsf, profile.sdkInt)
                    if (raw.startsWith("ERR:")) {
                        showBanner(raw, 0xFF4D1A1A.toInt())
                    } else {
                        val obj = JSONObject(raw)
                        val email = obj.optString("email", "google-account")
                        prefs.playAuthEmail = email
                        prefs.playAuthToken = obj.optString("authToken")
                        prefs.playGsfId = gsf
                        prefs.playAuthMode = "GOOGLE_ACCOUNT"
                        mainHandler.post {
                            aasInput.setText("")
                            renderActiveView()
                        }
                        showBanner("Google Account Play session active: $email", 0xFF163A24.toInt())
                    }
                }
            }
        })
        col.addView(playBox)

        // 2. Obtainium Multi-Forge Tracker & JSON Importer
        val obtBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = makeGlassSurface(0xCC18202E.toInt(), 0xCC111722.toInt(), FerroPalette.STROKE_SUBTLE, dp(1), dp(20).toFloat())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        val tracked = db.getGitHubRepos()
        obtBox.addView(TextView(this).apply {
            text = "Obtainium Multi-Forge Tracker (${tracked.size} repos — GitHub, GitLab, Codeberg)"
            textSize = 15.5f
            typeface = FerroType.DISPLAY
            setTextColor(FerroPalette.TEXT)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) }
        })
        val repoInput = makeTvEditText(this, "owner/repo OR https://gitlab.com/group/proj OR https://codeberg.org/user/repo")
        obtBox.addView(buildInputActionRow(repoInput, "Track Repo") {
            hideKeyboard(repoInput)
            val r = repoInput.text.toString().trim()
            if (r.contains('/')) {
                db.addGitHubRepo(r)
                repoInput.setText("")
                renderActiveView()
            }
        })
        val obtJsonInput = makeTvEditText(this, "Paste Obtainium export JSON ({apps: [...]}) to bulk import")
        obtBox.addView(buildInputActionRow(obtJsonInput, "Import Obtainium JSON") {
            hideKeyboard(obtJsonInput)
            val raw = obtJsonInput.text.toString().trim()
            if (raw.startsWith("{") || raw.startsWith("[")) {
                syncWorker.execute {
                    val parsed = FerroNative.nativeParseObtainiumJson(raw)
                    if (parsed.startsWith("ERR:")) {
                        showBanner(parsed, 0xFF4D1A1A.toInt())
                    } else {
                        val added = db.importObtainiumJsonArray(parsed)
                        mainHandler.post {
                            obtJsonInput.setText("")
                            renderActiveView()
                        }
                        showBanner("Imported $added Obtainium apps—syncing releases...", 0xFF163A24.toInt())
                        syncObtainiumOnly()
                    }
                }
            }
        })
        for (repo in tracked) {
            val filterNote = if (repo.assetFilter.isNotBlank()) " [filter: ${repo.assetFilter}]" else ""
            obtBox.addView(buildActionRow(
                title = repo.displayName,
                subtitle = "${repo.ownerRepo} (${repo.packageName})$filterNote",
                actions = listOf("Remove" to {
                    db.removeGitHubRepo(repo.id)
                    renderActiveView()
                })
            ))
        }
        col.addView(obtBox)

        // 3. F-Droid & IzzyOnDroid Repositories
        val fdBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = makeGlassSurface(0xCC18202E.toInt(), 0xCC111722.toInt(), FerroPalette.STROKE_SUBTLE, dp(1), dp(20).toFloat())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        fdBox.addView(TextView(this).apply {
            text = "F-Droid & IzzyOnDroid Repositories (Null-Safe v2 + v1.jar Fallback)"
            textSize = 15.5f
            typeface = FerroType.DISPLAY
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
            hideKeyboard(fdInput)
            val u = fdInput.text.toString().trim()
            if (u.startsWith("http")) {
                db.addFDroidRepo("", u)
                fdInput.setText("")
                renderActiveView()
            }
        })
        col.addView(fdBox)

        // 4. Direct APK / Split-Bundle Sideload
        val directUrl = makeTvEditText(this, "http://192.168.1.10:8000/app.apk or https://.../bundle.apks")
        col.addView(buildSectionCard("Direct URL / LAN Silent Sideload (.apk, .apks, .xapk, .apkm)", directUrl, "Silent Install") {
            hideKeyboard(directUrl)
            val u = directUrl.text.toString().trim()
            if (u.startsWith("http")) {
                enqueueDirectUrl(u)
                directUrl.setText("")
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
            typeface = FerroType.DISPLAY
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
            hideKeyboard(hostIn)
            prefs.adbHost = hostIn.text.toString()
            prefs.adbPort = portIn.text.toString().toIntOrNull() ?: 5555
            appendLog("ADB target -> ${prefs.adbHost}:${prefs.adbPort}")
            railStatusView.text = "ADB Ready • ${catalogApps.size} Apps"
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
        })
        row1.addView(makeTvButton(this, "Clear Icon Cache") {
            iconLoader.clear()
            appendLog("Cleared icon cache")
        })
        col.addView(row1)

        val rowCompat = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        rowCompat.addView(makeTvButton(this, if (prefs.aspectSafeMode) "Aspect Safe Mode: ON" else "Aspect Safe Mode: OFF") {
            prefs.aspectSafeMode = !prefs.aspectSafeMode
            if (prefs.aspectSafeMode) {
                applyAspectSafeMode(allowResize = false)
            } else {
                resetDisplayCompat()
            }
            renderActiveView()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
        })
        rowCompat.addView(makeTvButton(this, "Keep Ratio") {
            applyAspectSafeMode(allowResize = false)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
        })
        rowCompat.addView(makeTvButton(this, "Auto-Fit") {
            applyAspectSafeMode(allowResize = true)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
        })
        rowCompat.addView(makeTvButton(this, "Reset Display") {
            resetDisplayCompat()
        })
        col.addView(rowCompat)

        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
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
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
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
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
        })
        row2.addView(makeTvButton(this, if (prefs.strictTvFilter) "Catalog: TV Only" else "Catalog: TV + Phone/Tablet") {
            prefs.strictTvFilter = !prefs.strictTvFilter
            reloadLocalState()
        })
        col.addView(row2)

        val logScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            background = makeGlassSurface(0xCC18202E.toInt(), 0xCC111722.toInt(), FerroPalette.STROKE_SUBTLE, dp(1), dp(18).toFloat())
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        logScroll.addView(TextView(this).apply {
            text = diagLogs.joinToString("\n")
            textSize = 12f
            typeface = FerroType.MONO
            setTextColor(FerroPalette.TEXT_SUB)
        })
        col.addView(logScroll)
        return col
    }

    private fun buildAppDetailView(app: StoreApp): View {
        val inst = installedMap[app.packageName]
        val hasUpdate = inst != null && app.versionCode > inst.versionCode

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = makeGlassSurface(0xCC18202E.toInt(), 0xCC111722.toInt(), FerroPalette.STROKE_SUBTLE, dp(1), dp(22).toFloat())
            setPadding(dp(24), dp(22), dp(24), dp(22))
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
            background = makeGlassSurface(0xFF1D2636.toInt(), 0xFF121824.toInt(), FerroPalette.STROKE_SUBTLE, dp(1), dp(16).toFloat())
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        iconLoader.load(app.iconUrl, app.name, app.packageName, app.repoName, icon)
        top.addView(icon)

        val meta = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        meta.addView(TextView(this).apply {
            text = app.name
            textSize = 23f
            typeface = FerroType.DISPLAY
            setTextColor(FerroPalette.TEXT)
        })
        meta.addView(TextView(this).apply {
            text = "${app.packageName} • v${app.versionName} (${app.source.label}: ${app.repoName})"
            textSize = 12.5f
            typeface = FerroType.BODY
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
        addChip(makeBadgeView(this, "ABI: ${app.abis}", FerroPalette.TEXT_SUB))
        addChip(makeBadgeView(this, "minSDK ${app.minSdk}", FerroPalette.TEXT_SUB))
        if (app.sizeBytes > 0) addChip(makeBadgeView(this, formatBytes(app.sizeBytes), FerroPalette.TEXT_SUB))
        meta.addView(badges)
        top.addView(meta)
        card.addView(top)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val installLabel = when {
            hasUpdate -> "Update Silently to v${app.versionName}"
            inst != null -> "Reinstall Silently"
            else -> "Install Silently (${app.source.label})"
        }
        actions.addView(makeTvButton(this, installLabel, primary = true) { enqueueAppInstall(app) }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(10) }
        })
        if (inst != null) {
            actions.addView(makeTvButton(this, "Open") { tracker.launchApp(app.packageName) }.apply {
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

        if (inst != null) {
            val compatActions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
            }
            compatActions.addView(makeTvButton(this, "Launch (Keep Ratio)") {
                launchAppWithCompatMode(app.packageName, "keep_ratio")
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(10) }
            })
            compatActions.addView(makeTvButton(this, "Portrait Box (9:16)") {
                launchAppWithCompatMode(app.packageName, "portrait_box")
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(10) }
            })
            compatActions.addView(makeTvButton(this, "Auto-Fit Landscape") {
                launchAppWithCompatMode(app.packageName, "auto_fit")
            })
            card.addView(compatActions)
        }

        if (app.compatTier.name == "TOUCH_MOUSE") {
            card.addView(TextView(this).apply {
                text = "Phone/Tablet app: use 'Launch (Keep Ratio)' or 'Portrait Box (9:16)' if it has no landscape view so UI & text never stretch."
                textSize = 11.5f
                typeface = FerroType.BODY
                setTextColor(FerroPalette.AMBER)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            })
        }

        val descScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        descScroll.addView(TextView(this).apply {
            text = app.description.ifBlank { app.summary }
            textSize = 13.5f
            typeface = FerroType.BODY
            setTextColor(FerroPalette.TEXT_SUB)
            setLineSpacing(dp(4).toFloat(), 1.0f)
        })
        card.addView(descScroll)
        return card
    }

    private fun buildSectionCard(title: String, input: View, btnLabel: String, onClick: () -> Unit): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = makeGlassSurface(0xCC18202E.toInt(), 0xCC111722.toInt(), FerroPalette.STROKE_SUBTLE, dp(1), dp(20).toFloat())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
            addView(TextView(this@MainActivity).apply {
                text = title
                textSize = 15.5f
                typeface = FerroType.DISPLAY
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
            setPadding(dp(14), dp(11), dp(14), dp(11))
            background = makeGlassSurface(0xAA131926.toInt(), 0xAA0E131D.toInt(), FerroPalette.STROKE_SUBTLE, dp(1), dp(14).toFloat())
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
            typeface = FerroType.DISPLAY
            setTextColor(FerroPalette.TEXT)
        })
        textCol.addView(TextView(this).apply {
            text = subtitle
            textSize = 11.5f
            typeface = FerroType.BODY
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

    private fun syncObtainiumOnly() {
        if (syncBusy) return
        syncBusy = true
        showBanner("Syncing Obtainium multi-forge repos in Rust...", 0xFF1F3A5F.toInt())
        syncWorker.execute {
            val repos = db.getGitHubRepos().filter { it.enabled }
            val jsonArr = JSONArray().apply { repos.forEach { put(it.toJsonObject()) } }
            val raw = FerroNative.nativeSyncMultiForgeRepos(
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
                    db.replaceAppsForSource(CatalogSource.OBTAINIUM, repoName, list)
                }
                syncStatus = "Obtainium synced (${apps.size})"
                showBanner(syncStatus, 0xFF163A24.toInt())
            } else {
                syncStatus = raw
                showBanner(raw, 0xFF4D1A1A.toInt())
            }
            syncBusy = false
            reloadLocalState()
        }
    }

    private fun syncAllSources(silentBackground: Boolean = false) {
        if (syncBusy) return
        syncBusy = true
        if (!silentBackground) {
            showBanner("Syncing Obtainium + F-Droid + IzzyOnDroid in Rust...", 0xFF1F3A5F.toInt())
        }
        syncWorker.execute {
            val warnings = ArrayList<String>()

            val ghRepos = db.getGitHubRepos().filter { it.enabled }
            val ghJson = JSONArray().apply { ghRepos.forEach { put(it.toJsonObject()) } }
            val ghRaw = FerroNative.nativeSyncMultiForgeRepos(
                ghJson.toString(),
                profile.abisCsv,
                object : ProgressCallback {
                    override fun onProgress(message: String, current: Long, total: Long) {
                        syncStatus = message
                        if (!silentBackground) showBanner(message, 0xFF1F3A5F.toInt())
                    }
                }
            )
            if (!ghRaw.startsWith("ERR:")) {
                StoreApp.parseJsonArray(ghRaw).groupBy { it.repoName }.forEach { (rn, list) ->
                    db.replaceAppsForSource(CatalogSource.OBTAINIUM, rn, list)
                }
                val refreshed = db.queryApps(strictTvOnly = prefs.strictTvFilter, limit = 500)
                mainHandler.post {
                    catalogApps = refreshed
                    updateNavHighlight()
                    if (selectedApp == null && (activeTab == Tab.HOME || activeTab == Tab.SEARCH)) {
                        renderActiveView()
                    }
                }
            } else {
                warnings += ghRaw
            }

            for (repo in db.getFDroidRepos().filter { it.enabled }) {
                val fdRaw = FerroNative.nativeSyncFDroidRepo(
                    repo.name,
                    repo.baseUrl,
                    profile.sdkInt,
                    profile.abisCsv,
                    object : ProgressCallback {
                        override fun onProgress(message: String, current: Long, total: Long) {
                            syncStatus = message
                            if (!silentBackground) showBanner(message, 0xFF1F3A5F.toInt())
                        }
                    }
                )
                if (!fdRaw.startsWith("ERR:")) {
                    val apps = StoreApp.parseJsonArray(fdRaw)
                    db.replaceAppsForSource(CatalogSource.FDROID, repo.name, apps)
                    val refreshed = db.queryApps(strictTvOnly = prefs.strictTvFilter, limit = 500)
                    mainHandler.post {
                        catalogApps = refreshed
                        updateNavHighlight()
                        if (selectedApp == null && activeTab == Tab.HOME) {
                            renderActiveView()
                        }
                    }
                } else {
                    appendLog("${repo.name} sync error: $fdRaw")
                    warnings += "${repo.name}: $fdRaw"
                }
            }

            prefs.lastFullSyncMs = System.currentTimeMillis()
            syncBusy = false
            syncStatus = if (warnings.isEmpty()) "All catalogs synced (Rust core)" else warnings.joinToString("; ")
            if (!silentBackground || warnings.isNotEmpty()) {
                showBanner(syncStatus, if (warnings.isEmpty()) 0xFF163A24.toInt() else 0xFF4A2C16.toInt())
            } else {
                mainHandler.post {
                    railStatusView.text = "ADB Ready • ${catalogApps.size} Apps"
                }
            }
            reloadLocalState()
        }
    }

    private fun enqueueAppInstall(app: StoreApp) {
        val isPlayApp = app.source == CatalogSource.PLAY || app.downloadUrl.startsWith("play://")
        if (isPlayApp && prefs.playAuthToken.isBlank()) {
            showPlayAuthModal("Sign in with an Anonymous session or Google Account to install ${app.name} from Play Store.") {
                enqueueAppInstall(app)
            }
            return
        }
        showBanner("Queued ${app.name}...", 0xFF1F3A5F.toInt())
        installWorker.execute {
            val res = if (isPlayApp) {
                val token = prefs.playAuthToken
                val gsf = prefs.playGsfId
                FerroNative.nativePlayInstall(
                    filesDir.absolutePath,
                    prefs.adbHost,
                    prefs.adbPort,
                    token,
                    gsf,
                    app.packageName,
                    app.versionCode,
                    profile.sdkInt,
                    profile.abisCsv,
                    cacheDir.absolutePath,
                    object : ProgressCallback {
                        override fun onProgress(message: String, current: Long, total: Long) {
                            val pct = if (total > 0L) " (${current * 100 / total}%)" else ""
                            showBanner("${app.name}: $message$pct", 0xFF4A2C16.toInt())
                        }
                    }
                )
            } else {
                FerroNative.nativeDownloadAndInstall(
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
            }
            if (res.startsWith("OK:") && prefs.aspectSafeMode && app.compatTier.name == "TOUCH_MOUSE") {
                val lsRes = FerroNative.nativeSetAspectSafeMode(filesDir.absolutePath, prefs.adbHost, prefs.adbPort, false)
                appendLog("Phone/Tablet aspect-safe compat -> $lsRes")
            }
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

    private fun launchAppWithCompatMode(packageName: String, mode: String) {
        val modeLabel = when (mode) {
            "portrait_box" -> "9:16 Portrait Box"
            "auto_fit" -> "Auto-Fit Landscape"
            else -> "Aspect-Safe Keep Ratio"
        }
        showBanner("Launching $packageName ($modeLabel)...", 0xFF1F3A5F.toInt())
        installWorker.execute {
            val res = FerroNative.nativeLaunchWithCompatMode(
                filesDir.absolutePath,
                prefs.adbHost,
                prefs.adbPort,
                packageName,
                mode
            )
            appendLog("$modeLabel launch $packageName -> $res")
            if (res.startsWith("OK:")) {
                showBanner(res, 0xFF163A24.toInt())
            } else {
                showBanner("ADB unavailable ($res); opening normally...", 0xFF4A2C16.toInt())
                mainHandler.post { tracker.launchApp(packageName) }
            }
        }
    }

    private fun applyAspectSafeMode(allowResize: Boolean) {
        val label = if (allowResize) "Auto-Fit Landscape" else "Aspect-Safe Mode (Keep Ratio)"
        showBanner("Applying $label via Rust ADB...", 0xFF1F3A5F.toInt())
        installWorker.execute {
            val res = FerroNative.nativeSetAspectSafeMode(
                filesDir.absolutePath,
                prefs.adbHost,
                prefs.adbPort,
                allowResize
            )
            appendLog("$label -> $res")
            showBanner(res, if (res.startsWith("OK:")) 0xFF163A24.toInt() else 0xFF4D1A1A.toInt())
        }
    }

    private fun resetDisplayCompat() {
        showBanner("Resetting TV orientation & window mode...", 0xFF1F3A5F.toInt())
        installWorker.execute {
            val res = FerroNative.nativeResetDisplayCompat(
                filesDir.absolutePath,
                prefs.adbHost,
                prefs.adbPort
            )
            appendLog("Reset display compat -> $res")
            showBanner(res, if (res.startsWith("OK:")) 0xFF163A24.toInt() else 0xFF4D1A1A.toInt())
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
