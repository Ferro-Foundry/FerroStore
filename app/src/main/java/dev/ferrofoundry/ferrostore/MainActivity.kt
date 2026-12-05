package dev.ferrofoundry.ferrostore

import android.view.KeyEvent

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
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
import dev.ferrofoundry.ferrostore.compat.LandscapeOverlayService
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
        SEARCH("Search", NavIconKind.SEARCH),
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
    private val localSearchExecutor = Executors.newSingleThreadExecutor()
    private val searchWorker = Executors.newFixedThreadPool(4)
    private val installWorker = Executors.newSingleThreadExecutor()
    private val searchGeneration = java.util.concurrent.atomic.AtomicInteger(0)

    private data class ActiveInstallJob(
        val jobId: Long,
        val keys: Set<String>,
        val label: String,
        val cancelled: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false)
    )

    private val nextInstallJobId = java.util.concurrent.atomic.AtomicLong(1L)
    private val activeJobsLock = Any()
    private val activeInstallJobs = LinkedHashMap<Long, ActiveInstallJob>()
    private var detailPrimaryBtn: TextView? = null
    private var detailPrimaryApp: StoreApp? = null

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
    private var totalCatalogCount: Int = 0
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
        if (prefs.playProfileVersion < 4) {
            db.purgeRemoteSearchCaches()
            prefs.playAuthEmail = ""
            prefs.playAuthToken = ""
            prefs.playGsfId = ""
            prefs.playCheckinToken = ""
            prefs.playConfigToken = ""
            prefs.playDfeCookie = ""
            prefs.playAuthMode = "NONE"
            prefs.playPromptDone = false
            prefs.playProfileVersion = 6
        } else if (prefs.playProfileVersion < 6) {
            db.purgeRemoteSearchCaches()
            prefs.playProfileVersion = 6
        }
        tracker = InstalledAppsTracker(applicationContext)
        microGBridge = MicroGAuthBridge(applicationContext)
        iconLoader = IconLoader(applicationContext)
        cardWidthPx = computeThreeColumnCardWidth()
        diagLogs += "FerroStore v0.8.1-rust • ${profile.model} (API ${profile.sdkInt}, ${profile.primaryAbi})"

        setContentView(buildRootLayout())
        reloadLocalState(autoSyncOnStartup = true)
    }

    override fun onDestroy() {
        super.onDestroy()
        syncWorker.shutdownNow()
        localSearchExecutor.shutdownNow()
        searchWorker.shutdownNow()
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
        } else if (::contentHost.isInitialized && contentHost.hasFocus()) {
            navButtons[activeTab]?.container?.requestFocus()
        } else if (activeTab != Tab.HOME) {
            activeTab = Tab.HOME
            updateNavHighlight()
            renderActiveView()
            navButtons[Tab.HOME]?.container?.requestFocus()
        } else {
            super.onBackPressed()
        }
    }

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    private fun formatCount(n: Int): String =
        java.text.NumberFormat.getIntegerInstance(java.util.Locale.US).format(n)

    private fun statusFooterText(): String =
        if (syncBusy) "Syncing sources..." else "ADB Ready • ${formatCount(totalCatalogCount)} Apps"

    private fun cleanDisplayText(raw: String): String {
        if (raw.isBlank()) return ""
        var s = raw.replace("\r\n", "\n").replace('\r', '\n')
        val replacements = listOf(
            "<br>" to "\n", "<br/>" to "\n", "<br />" to "\n",
            "</p>" to "\n\n", "</div>" to "\n",
            "</h1>" to "\n\n", "</h2>" to "\n\n", "</h3>" to "\n\n", "</h4>" to "\n",
            "</li>" to "\n", "<li>" to "• "
        )
        for ((pat, rep) in replacements) {
            s = s.replace(pat, rep, ignoreCase = true)
        }
        s = s.replace(Regex("<[^>]+>"), "")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
            .replace("&ndash;", "–")
            .replace("&mdash;", "—")
            .replace("&hellip;", "...")
            .replace(Regex("\\$\\{[A-Za-z0-9_.-]+\\}"), "")
            .replace(Regex("\\[([^\\]]+)\\]\\([^)]+\\)"), "$1")

        val out = ArrayList<String>()
        var blankRun = 0
        for (rawLine in s.lines()) {
            var line = rawLine.trim()
            if (line.isEmpty()) {
                blankRun++
                if (blankRun == 1 && out.isNotEmpty()) out += ""
                continue
            }
            blankRun = 0
            if (line.startsWith("#")) {
                val heading = line.trimStart('#').trim()
                if (heading.isNotEmpty()) {
                    if (out.isNotEmpty() && out.last().isNotEmpty()) out += ""
                    line = heading
                }
            }
            if (line.startsWith("* ") || line.startsWith("- ")) {
                line = "• " + line.drop(2).trim()
            }
            line = line.replace("**", "").replace("__", "").replace("`", "")
                .replace(Regex("\\s+"), " ").trim()
            if (line.isNotEmpty()) out += line
        }
        while (out.isNotEmpty() && out.last().isEmpty()) out.removeAt(out.lastIndex)
        return out.joinToString("\n")
    }

    private fun buildRootLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = true
            clipToPadding = true
            setBackgroundColor(FerroPalette.BG)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Clean Obsidian-Glass Navigation Rail
        val rail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = true
            clipToPadding = true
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
                id = View.generateViewId()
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
                attachTvFocusAnimation(1.0f) { focused ->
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
            text = statusFooterText()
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
            clipChildren = true
            clipToPadding = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            setPadding(dp(26), dp(22), dp(26), dp(18))
        }

        statusBanner = TextView(this).apply {
            visibility = View.GONE
            isFocusable = false
            focusable = View.NOT_FOCUSABLE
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
            clipChildren = true
            clipToPadding = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        rightCol.addView(contentHost)

        root.addView(rail)
        root.addView(rightCol)

        authModalOverlay = FrameLayout(this).apply {
            visibility = View.GONE
            isFocusable = false
            focusable = View.NOT_FOCUSABLE
            setBackgroundColor(0xCC04060A.toInt())
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnClickListener { dismissPlayAuthModal() }
        }

        val outerStack = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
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

    private fun applyPlaySessionJson(
        rawJson: String,
        mode: String,
        fallbackGsf: String = microGBridge.readGsfIdHex()
    ): String {
        val obj = JSONObject(rawJson)
        val email = obj.optString("email", if (mode == "ANONYMOUS") "anonymous@aurora" else "google-account")
        prefs.playAuthEmail = email
        prefs.playAuthToken = obj.optString("authToken")
        prefs.playGsfId = obj.optString("gsfId").ifBlank { fallbackGsf }
        prefs.playCheckinToken = obj.optString("deviceCheckinToken")
        prefs.playConfigToken = obj.optString("deviceConfigToken")
        prefs.playDfeCookie = obj.optString("dfeCookie")
        prefs.playAuthMode = mode
        prefs.playPromptDone = true
        return email
    }

    private fun clearPlaySession() {
        prefs.playAuthEmail = ""
        prefs.playAuthToken = ""
        prefs.playGsfId = ""
        prefs.playCheckinToken = ""
        prefs.playConfigToken = ""
        prefs.playDfeCookie = ""
        prefs.playAuthMode = "NONE"
    }

    private fun dismissPlayAuthModal() {
        pendingPostAuthAction = null
        authModalOverlay.removeAllViews()
        authModalOverlay.visibility = View.GONE
        if (::contentHost.isInitialized) {
            contentHost.requestFocus()
        }
    }

    private fun showPlayAuthModal(subtitleReason: String, onAuthenticated: () -> Unit) {
        prefs.playPromptDone = true
        pendingPostAuthAction = onAuthenticated
        val mg = microGBridge.inspect()

        authModalOverlay.removeAllViews()

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = false
            focusable = View.NOT_FOCUSABLE
            clipChildren = false
            clipToPadding = false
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
        val anonBtn = makeTvButton(this, "Connect Anonymously (Recommended)", primary = true) {
            setModalStatus("Acquiring anonymous Play Store session (like Aurora Store)...", 0xFF1F3A5F.toInt())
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
                    val email = applyPlaySessionJson(raw, "ANONYMOUS")
                    appendLog("Anonymous Play session active: $email")
                    showBanner("Connected to Play Store anonymously: $email", 0xFF163A24.toInt())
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
                        if (outcome.token.startsWith("aas_et/")) {
                            val ex = FerroNative.nativeExchangeGoogleToken(outcome.email, outcome.token, gsf, profile.sdkInt)
                            if (!ex.startsWith("ERR:")) {
                                applyPlaySessionJson(ex, "GOOGLE_ACCOUNT", gsf)
                            } else {
                                clearPlaySession()
                                prefs.playAuthEmail = outcome.email
                                prefs.playAuthToken = outcome.token
                                prefs.playGsfId = gsf
                                prefs.playAuthMode = "GOOGLE_ACCOUNT"
                                prefs.playPromptDone = true
                            }
                        } else {
                            clearPlaySession()
                            prefs.playAuthEmail = outcome.email
                            prefs.playAuthToken = outcome.token
                            prefs.playGsfId = gsf
                            prefs.playAuthMode = "GOOGLE_ACCOUNT"
                            prefs.playPromptDone = true
                        }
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
                    val email = applyPlaySessionJson(raw, "GOOGLE_ACCOUNT", gsf)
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
        footerRow.addView(makeTvButton(this, "Skip for Now") {
            prefs.playPromptDone = true
            dismissPlayAuthModal()
        })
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
            railStatusView.text = statusFooterText()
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
            railStatusView.text = statusFooterText()
        }
    }

    private fun reloadLocalState(autoSyncOnStartup: Boolean = false, reRenderIfIdle: Boolean = true) {
        syncWorker.execute {
            val apps = db.queryApps(strictTvOnly = prefs.strictTvFilter, limit = 800)
            val totalCount = db.countApps(strictTvOnly = prefs.strictTvFilter)
            val inst = tracker.scanInstalledApps()
            val hasObtainium = apps.any { it.source == CatalogSource.OBTAINIUM }
            val hasFdroid = apps.any { it.source == CatalogSource.FDROID }
            val isStale = (System.currentTimeMillis() - prefs.lastFullSyncMs) > 6L * 60L * 60L * 1000L
            mainHandler.post {
                val wasEmpty = catalogApps.isEmpty()
                catalogApps = apps
                totalCatalogCount = totalCount
                installedMap = inst
                updateNavHighlight()
                if (reRenderIfIdle && (wasEmpty || !contentHost.hasFocus() || selectedApp != null || activeTab == Tab.UPDATES)) {
                    renderActiveView()
                }
                if (autoSyncOnStartup) {
                    prewarmPlaySessionSilently()
                    if (!hasObtainium || !hasFdroid || isStale) {
                        syncAllSources(silentBackground = apps.isNotEmpty())
                    }
                }
            }
        }
    }

    private fun ensurePlaySessionBlocking(): Boolean {
        if (prefs.playAuthToken.isNotBlank()) return true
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
                return true
            }
            else -> {
                val sessRaw = FerroNative.nativeAcquireAuroraSession(
                    prefs.auroraDispenserUrl,
                    profile.model,
                    profile.sdkInt,
                    profile.abisCsv
                )
                if (!sessRaw.startsWith("ERR:")) {
                    applyPlaySessionJson(sessRaw, "ANONYMOUS")
                    return prefs.playAuthToken.isNotBlank()
                }
                return false
            }
        }
    }

    private fun prewarmPlaySessionSilently() {
        if (prefs.playAuthToken.isNotBlank() || !prefs.playPromptDone) return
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
                    clearPlaySession()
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
                        val email = applyPlaySessionJson(sessRaw, "ANONYMOUS")
                        appendLog("Auto-connected anonymous Play session: $email")
                    }
                }
            }
        }
    }

    private fun normalizeNameKey(raw: String): String =
        raw.lowercase().filter { it.isLetterOrDigit() }

    private fun resolveInstalledApp(app: StoreApp): InstalledAppInfo? {
        installedMap[app.packageName]?.let { return it }
        if (app.packageName.startsWith("obt.")) {
            val appKey = normalizeNameKey(app.name)
            val repoShortKey = if (app.repoName.contains('/')) {
                normalizeNameKey(app.repoName.substringAfterLast('/'))
            } else {
                ""
            }
            return installedMap.values.firstOrNull { inst ->
                val instLabelKey = normalizeNameKey(inst.label)
                val instPkgKey = normalizeNameKey(inst.packageName)
                (appKey.isNotEmpty() && (instLabelKey == appKey || instPkgKey.contains(appKey))) ||
                    (repoShortKey.isNotEmpty() && (instLabelKey == repoShortKey || instPkgKey.contains(repoShortKey)))
            }
        }
        return null
    }

    private fun compareSemVer(remoteVer: String, localVer: String): Int {
        val rNums = Regex("\\d+").findAll(remoteVer).mapNotNull { it.value.toLongOrNull() }.toList()
        val lNums = Regex("\\d+").findAll(localVer).mapNotNull { it.value.toLongOrNull() }.toList()
        if (rNums.isEmpty() || lNums.isEmpty()) return 0
        val len = maxOf(rNums.size, lNums.size)
        for (i in 0 until len) {
            val rv = rNums.getOrElse(i) { 0L }
            val lv = lNums.getOrElse(i) { 0L }
            if (rv != lv) return rv.compareTo(lv)
        }
        return 0
    }

    private fun isUpdateAvailable(app: StoreApp, inst: InstalledAppInfo?): Boolean {
        if (inst == null) return false
        return if (app.source == CatalogSource.OBTAINIUM) {
            val cmp = compareSemVer(app.versionName, inst.versionName)
            if (cmp != 0) {
                cmp > 0
            } else {
                val rDigits = app.versionName.any { it.isDigit() }
                val lDigits = inst.versionName.any { it.isDigit() }
                if (rDigits && lDigits) false else app.versionCode > inst.versionCode
            }
        } else {
            app.versionCode > inst.versionCode
        }
    }

    private fun computeUpdatableApps(): List<StoreApp> {
        return catalogApps.filter { app ->
            val inst = resolveInstalledApp(app)
            isUpdateAvailable(app, inst)
        }
    }

    private fun renderActiveView() {
        detailPrimaryBtn = null
        detailPrimaryApp = null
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
        if (app == null && activeTab == Tab.SEARCH && !prefs.playPromptDone && prefs.playAuthToken.isBlank() && authModalOverlay.visibility != View.VISIBLE) {
            mainHandler.post {
                if (activeTab == Tab.SEARCH && selectedApp == null && !prefs.playPromptDone && prefs.playAuthToken.isBlank() && authModalOverlay.visibility != View.VISIBLE) {
                    showPlayAuthModal("Connect anonymously to Google Play (just like Aurora Store) or use your Google Account to search Play Store apps, read full descriptions, and install split APKs.") {
                        if (activeTab == Tab.SEARCH && selectedApp == null) {
                            renderActiveView()
                        }
                    }
                }
            }
        }
    }

    private fun buildHomeView(): View {
        val scroll = ScrollView(this).apply {
            clipChildren = true
            clipToPadding = true
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(8), dp(6), dp(8), dp(24))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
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
            val featured = catalogApps.firstOrNull { it.packageName == "com.techgenius.tvoslauncher" }
                ?: catalogApps.firstOrNull { it.compatTier.name == "TV_NATIVE" }
                ?: catalogApps.first()
            val featInst = resolveInstalledApp(featured)
            val featUpdatable = isUpdateAvailable(featured, featInst)

            val heroCard = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                clipChildren = false
                clipToPadding = false
                setPadding(dp(20), dp(16), dp(20), dp(16))
                background = makeGlassSurface(FerroPalette.HERO_TOP, FerroPalette.HERO_BOTTOM, FerroPalette.STROKE_SUBTLE, dp(1), dp(18).toFloat())
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(18) }
            }
            val heroIcon = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(64), dp(64)).apply { marginEnd = dp(18) }
                scaleType = ImageView.ScaleType.FIT_CENTER
                clipToOutline = true
                background = makeGlassSurface(Color.TRANSPARENT, Color.TRANSPARENT, 0, 0, dp(14).toFloat())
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
                text = cleanDisplayText(featured.summary)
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
                clipChildren = false
                clipToPadding = false
            }
            val heroBtnText = if (featUpdatable) {
                "Update"
            } else if (featInst != null) {
                "Open"
            } else {
                "Install"
            }
            heroBtnStack.addView(makeTvButton(this, heroBtnText, primary = true) {
                if (featInst != null && !featUpdatable) {
                    tracker.launchApp(featInst.packageName)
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

            val pinnedOrder = mapOf(
                "Obtainium" to 0,
                "Media & Streaming" to 1,
                "TV Utilities" to 2,
                "App Stores & Ecosystem" to 3
            )
            val grouped = catalogApps.groupBy { it.category }.entries.sortedWith(
                compareBy<Map.Entry<String, List<StoreApp>>> { pinnedOrder[it.key] ?: 100 }
                    .thenByDescending { it.value.size }
            )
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
                    setPadding(dp(4), dp(6), dp(4), dp(6))
                    itemAnimator = null
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(182)
                    )
                    adapter = AppCardAdapter(
                        context = this@MainActivity,
                        iconLoader = iconLoader,
                        cardWidthPx = cardWidthPx,
                        onSelect = { app ->
                            selectedApp = app
                            renderActiveView()
                        },
                        onQuickInstall = { app -> enqueueAppInstall(app) },
                        installedResolver = ::resolveInstalledApp,
                        updateChecker = ::isUpdateAvailable
                    ).apply { submit(list.take(25), installedMap) }
                }
                col.addView(rv)
            }
        }

        scroll.addView(col)
        return scroll
    }

    private fun rankSearchMatch(app: StoreApp, rawQuery: String): Int {
        val q = rawQuery.trim().lowercase()
        if (q.isEmpty()) return app.compatTier.sortRank * 10
        val nameLower = app.name.lowercase()
        val pkgLower = app.packageName.lowercase()
        val matchTier = when {
            nameLower == q -> 0
            nameLower.startsWith(q) -> 10
            nameLower.contains(" $q") || pkgLower.contains(".$q") -> 20
            nameLower.contains(q) -> 30
            pkgLower.contains(q) -> 40
            else -> 70
        }
        val sourceBonus = when (app.source) {
            CatalogSource.OBTAINIUM -> 0
            CatalogSource.PLAY -> 1
            CatalogSource.APTOIDE -> 2
            CatalogSource.FDROID -> 3
            CatalogSource.DIRECT -> 4
        }
        return matchTier + sourceBonus + app.compatTier.sortRank
    }

    private fun buildSearchView(): View {
        val activeRailId = navButtons[activeTab]?.container?.id ?: View.NO_ID
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = true
            clipToPadding = false
        }

        fun searchIdleSubtitle(): String {
            return if (prefs.playAuthToken.isNotBlank()) {
                val acct = prefs.playAuthEmail.ifBlank { prefs.playAuthMode }
                "Play Store: $acct • Searching F-Droid, Obtainium, Verified APK & Play as you type"
            } else {
                "Play Store: Not connected (open Sources to connect) • Searching local & Verified APK"
            }
        }

        val searchSubView = TextView(this).apply {
            text = searchIdleSubtitle()
            textSize = 12f
            typeface = FerroType.BODY
            setTextColor(FerroPalette.MUTED)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        col.addView(TextView(this).apply {
            text = "Search Apps"
            textSize = 23f
            typeface = FerroType.DISPLAY
            setTextColor(FerroPalette.TEXT)
        })
        col.addView(searchSubView)

        val gridAdapter = AppCardAdapter(
            context = this,
            iconLoader = iconLoader,
            cardWidthPx = cardWidthPx,
            onSelect = { app ->
                selectedApp = app
                renderActiveView()
            },
            onQuickInstall = { app -> enqueueAppInstall(app) },
            installedResolver = ::resolveInstalledApp,
            updateChecker = ::isUpdateAvailable
        )

        val grid = RecyclerView(this).apply {
            id = View.generateViewId()
            layoutManager = GridLayoutManager(this@MainActivity, 3)
            clipChildren = true
            clipToPadding = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            setPadding(dp(8), dp(8), dp(8), dp(16))
            itemAnimator = null
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            adapter = gridAdapter
        }

        val searchBox = makeTvEditText(this, "Type app name (e.g. YouTube, Netflix, Instagram, MX Player)...").apply {
            id = View.generateViewId()
            nextFocusDownId = grid.id
            if (activeRailId != View.NO_ID) nextFocusLeftId = activeRailId
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        var lastLiveRemoteQuery = ""
        var pendingRemoteRunnable: Runnable? = null

        fun combineAndSort(q: String, remoteApps: List<StoreApp>, remoteDone: Boolean = false): List<StoreApp> {
            val localMatches = db.queryApps(q, null, false, 160).let { list ->
                if (!remoteDone || remoteApps.isEmpty()) {
                    list
                } else {
                    list.filter { it.source != CatalogSource.APTOIDE && it.source != CatalogSource.PLAY }
                }
            }
            val iconByPkg = HashMap<String, String>()
            for (item in localMatches + remoteApps) {
                if (item.iconUrl.isNotBlank() && iconByPkg[item.packageName].isNullOrBlank()) {
                    iconByPkg[item.packageName] = item.iconUrl
                }
            }
            val deduped = (localMatches + remoteApps)
                .sortedWith(
                    compareBy<StoreApp> { rankSearchMatch(it, q) }
                        .thenBy {
                            when (it.source) {
                                CatalogSource.OBTAINIUM -> 0
                                CatalogSource.PLAY -> 1
                                CatalogSource.FDROID -> 2
                                CatalogSource.APTOIDE -> 3
                                CatalogSource.DIRECT -> 4
                            }
                        }
                )
                .distinctBy { it.packageName }
                .map { app ->
                    if (app.iconUrl.isBlank()) {
                        val fallbackIcon = iconByPkg[app.packageName]
                        if (!fallbackIcon.isNullOrBlank()) app.copy(iconUrl = fallbackIcon) else app
                    } else {
                        app
                    }
                }
            return if (q.isBlank()) deduped else deduped.sortedBy { rankSearchMatch(it, q) }
        }

        fun submitSearchGrid(list: List<StoreApp>, subtitle: String, moveFocus: Boolean = false) {
            gridAdapter.submit(list, installedMap)
            searchSubView.text = subtitle
            if (moveFocus) {
                grid.scrollToPosition(0)
                grid.post { grid.getChildAt(0)?.requestFocus() ?: grid.requestFocus() }
            } else if (!grid.hasFocus()) {
                grid.scrollToPosition(0)
            }
        }

        fun executeRemoteQuery(q: String, gen: Int, moveFocus: Boolean) {
            if (q.isEmpty()) return
            val stateLock = Any()
            var verifiedList: List<StoreApp>? = null
            var playList: List<StoreApp>? = null

            fun publishPartial() {
                if (searchGeneration.get() != gen && !moveFocus) return
                val mergedRemote = synchronized(stateLock) {
                    val p = playList.orEmpty()
                    val v = verifiedList.orEmpty()
                    (p + v).distinctBy { it.packageName }
                }
                val bothDone = synchronized(stateLock) { verifiedList != null && playList != null }
                val combined = combineAndSort(q, mergedRemote, remoteDone = bothDone && mergedRemote.isNotEmpty())
                val pCount = synchronized(stateLock) { playList?.size ?: 0 }
                val vCount = synchronized(stateLock) { verifiedList?.size ?: 0 }

                val statusMsg = if (!bothDone) {
                    "Showing ${combined.size} matches • loading remaining store results..."
                } else if (prefs.playAuthToken.isNotBlank()) {
                    "Showing ${combined.size} results ($pCount Play, $vCount Verified) • Press Down to browse"
                } else {
                    "Showing ${combined.size} results across sources • Press Down to browse"
                }

                mainHandler.post {
                    if (bothDone && searchGeneration.get() == gen) {
                        lastLiveRemoteQuery = q.lowercase()
                    }
                    if (searchGeneration.get() == gen || moveFocus) {
                        submitSearchGrid(combined, statusMsg, moveFocus = moveFocus && bothDone)
                    }
                }
            }

            // Concurrent Verified APK fetch
            searchWorker.execute {
                if (searchGeneration.get() != gen && !moveFocus) return@execute
                val verifiedRaw = FerroNative.nativeSearchVerifiedApks(q, profile.abisCsv)
                val vApps = if (!verifiedRaw.startsWith("ERR:")) {
                    runCatching { StoreApp.parseJsonArray(verifiedRaw) }.getOrDefault(emptyList())
                } else {
                    appendLog("Verified APK search warning: $verifiedRaw")
                    emptyList()
                }
                if (vApps.isNotEmpty()) db.upsertApps(vApps)
                synchronized(stateLock) { verifiedList = vApps }
                publishPartial()
            }

            // Concurrent Google Play Store fetch
            searchWorker.execute {
                if (searchGeneration.get() != gen && !moveFocus) return@execute
                var pApps = emptyList<StoreApp>()
                val playSession = prefs.playSessionJson()
                if (playSession.isNotBlank() || (prefs.playAuthMode != "NONE" && ensurePlaySessionBlocking())) {
                    var raw = FerroNative.nativePlaySearch(
                        prefs.playSessionJson(),
                        prefs.playGsfId,
                        q,
                        profile.sdkInt,
                        profile.abisCsv
                    )
                    if (raw.startsWith("ERR:") && (raw.contains("401") || raw.contains("403") || raw.contains("expired", ignoreCase = true))) {
                        clearPlaySession()
                        if (ensurePlaySessionBlocking()) {
                            raw = FerroNative.nativePlaySearch(
                                prefs.playSessionJson(),
                                prefs.playGsfId,
                                q,
                                profile.sdkInt,
                                profile.abisCsv
                            )
                        }
                    }
                    if (!raw.startsWith("ERR:")) {
                        pApps = runCatching { StoreApp.parseJsonArray(raw) }.getOrDefault(emptyList())
                        if (pApps.isNotEmpty()) db.upsertApps(pApps)
                    } else {
                        appendLog("Play search error: $raw")
                    }
                }
                synchronized(stateLock) { playList = pApps }
                publishPartial()
            }
        }

        fun runLiveQuery(triggerRemoteDebounce: Boolean = true) {
            val q = searchBox.text.toString().trim()
            val gen = searchGeneration.incrementAndGet()

            localSearchExecutor.execute {
                val res = combineAndSort(q, emptyList())
                mainHandler.post {
                    if (searchGeneration.get() == gen) {
                        val sub = if (q.isEmpty()) {
                            searchIdleSubtitle()
                        } else if (q.length >= 2) {
                            "Showing ${res.size} local matches • fetching Play & Verified APKs..."
                        } else {
                            "Showing ${res.size} results"
                        }
                        submitSearchGrid(res, sub, moveFocus = false)
                    }
                }
            }

            pendingRemoteRunnable?.let { mainHandler.removeCallbacks(it) }
            if (triggerRemoteDebounce && q.length >= 2) {
                if (!q.equals(lastLiveRemoteQuery, ignoreCase = true)) {
                    val task = Runnable { executeRemoteQuery(q, gen, moveFocus = false) }
                    pendingRemoteRunnable = task
                    mainHandler.postDelayed(task, 260L)
                }
            }
        }

        fun triggerSubmitSearch() {
            hideKeyboard(searchBox)
            pendingRemoteRunnable?.let { mainHandler.removeCallbacks(it) }
            val q = searchBox.text.toString().trim()
            if (q.isNotEmpty()) {
                executeRemoteQuery(q, searchGeneration.incrementAndGet(), moveFocus = true)
            }
        }

        searchBox.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                triggerSubmitSearch()
                true
            } else {
                false
            }
        }
        searchBox.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                hideKeyboard(searchBox)
                grid.post { grid.getChildAt(0)?.requestFocus() ?: grid.requestFocus() }
                true
            } else if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_LEFT && searchBox.selectionStart == 0) {
                hideKeyboard(searchBox)
                navButtons[activeTab]?.container?.requestFocus()
                true
            } else if (event.action == KeyEvent.ACTION_UP && keyCode == KeyEvent.KEYCODE_ENTER) {
                triggerSubmitSearch()
                true
            } else {
                false
            }
        }

        col.addView(searchBox)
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
        val scroll = ScrollView(this).apply {
            clipChildren = true
            clipToPadding = true
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(8), dp(6), dp(8), dp(24))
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
            text = "Available Updates (${updatable.size})"
            textSize = 23f
            typeface = FerroType.DISPLAY
            setTextColor(FerroPalette.TEXT)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (updatable.isNotEmpty()) {
            header.addView(makeTvButton(this, "Update All", primary = true) {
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
                val curVer = resolveInstalledApp(app)?.versionName ?: "?"
                val inFlight = findActiveJobFor(app) != null
                col.addView(buildActionRow(
                    title = app.name,
                    subtitle = "${app.packageName} • v$curVer -> v${app.versionName} (${app.source.label})",
                    actions = listOf(
                        "Details" to { selectedApp = app; renderActiveView() },
                        if (inFlight) {
                            "Cancel" to { cancelActiveInstall(app) }
                        } else {
                            "Update" to { enqueueAppInstall(app) }
                        }
                    )
                ))
            }
        }
        scroll.addView(col)
        return scroll
    }

    private fun buildInstalledView(): View {
        val list = installedMap.values.sortedBy { it.label.lowercase() }
        val scroll = ScrollView(this).apply {
            clipChildren = true
            clipToPadding = true
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(8), dp(6), dp(8), dp(24))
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
            "Landscape" to "auto_fit"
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
        val scroll = ScrollView(this).apply {
            clipChildren = true
            clipToPadding = true
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(8), dp(6), dp(8), dp(24))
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
                clearPlaySession()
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
            showBanner("Requesting anonymous Play Store session...", 0xFF1F3A5F.toInt())
            syncWorker.execute {
                val raw = FerroNative.nativeAcquireAuroraSession(u, profile.model, profile.sdkInt, profile.abisCsv)
                if (raw.startsWith("ERR:")) {
                    appendLog("Anonymous dispenser error: $raw")
                    showBanner(raw, 0xFF4D1A1A.toInt())
                } else {
                    val email = applyPlaySessionJson(raw, "ANONYMOUS")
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
                        val email = applyPlaySessionJson(raw, "GOOGLE_ACCOUNT", gsf)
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
        val repoInput = makeTvEditText(this, "owner/repo OR https://github.com/owner/repo OR gitlab/codeberg URL")
        obtBox.addView(buildInputActionRow(repoInput, "Track Repo") {
            hideKeyboard(repoInput)
            val r = repoInput.text.toString().trim()
            val added = db.addGitHubRepo(r)
            if (added.isNotEmpty()) {
                repoInput.setText("")
                renderActiveView()
                syncObtainiumOnly(targetRepo = added)
            } else {
                showBanner("Enter owner/repo or a full GitHub / GitLab / Codeberg URL", 0xFF4D1A1A.toInt())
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
            if (db.addFDroidRepo("", u)) {
                fdInput.setText("")
                renderActiveView()
                syncAllSources(silentBackground = false)
            } else {
                showBanner("Enter a valid http(s) F-Droid repository URL", 0xFF4D1A1A.toInt())
            }
        })
        col.addView(fdBox)

        // 4. Direct APK / Split-Bundle Sideload
        val directUrl = makeTvEditText(this, "http://192.168.1.10:8000/app.apk or https://.../bundle.apks")
        col.addView(buildSectionCard("Direct URL / LAN Sideload (.apk, .apks, .xapk, .apkm)", directUrl, "Install") {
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
            railStatusView.text = statusFooterText()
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
        rowCompat.addView(makeTvButton(this, "Landscape Mode") {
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
        row2.addView(makeTvButton(this, "2. Test Self-Reinstall") {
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
        val inst = resolveInstalledApp(app)
        val hasUpdate = isUpdateAvailable(app, inst)
        val targetPkg = inst?.packageName ?: app.packageName
        val activeRailId = navButtons[activeTab]?.container?.id ?: View.NO_ID

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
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
            background = makeGlassSurface(Color.TRANSPARENT, Color.TRANSPARENT, 0, 0, dp(14).toFloat())
            clipToOutline = true
            scaleType = ImageView.ScaleType.FIT_CENTER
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
        val verSubView = TextView(this).apply {
            text = "${app.packageName} • v${app.versionName} (${app.source.label}: ${app.repoName})"
            textSize = 12.5f
            typeface = FerroType.BODY
            setTextColor(FerroPalette.MUTED)
        }
        meta.addView(verSubView)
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
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val installBtn = makeTvButton(this, "Install", primary = true) { }.apply {
            id = View.generateViewId()
            nextFocusUpId = id
            if (activeRailId != View.NO_ID) nextFocusLeftId = activeRailId
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(10) }
        }
        detailPrimaryBtn = installBtn
        detailPrimaryApp = app
        refreshDetailPrimaryButton()
        actions.addView(installBtn)
        if (inst != null) {
            actions.addView(makeTvButton(this, "Open") { tracker.launchApp(targetPkg) }.apply {
                id = View.generateViewId()
                nextFocusUpId = id
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(10) }
            })
            actions.addView(makeTvButton(this, "Uninstall") { runRustUninstall(targetPkg) }.apply {
                id = View.generateViewId()
                nextFocusUpId = id
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(10) }
            })
        }
        actions.addView(makeTvButton(this, "Back") {
            selectedApp = null
            renderActiveView()
        }.apply {
            id = View.generateViewId()
            nextFocusUpId = id
        })
        card.addView(actions)

        if (inst != null) {
            val compatActions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                clipChildren = false
                clipToPadding = false
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
            }
            compatActions.addView(makeTvButton(this, "Launch (Keep Ratio)") {
                launchAppWithCompatMode(targetPkg, "keep_ratio")
            }.apply {
                id = View.generateViewId()
                nextFocusUpId = installBtn.id
                if (activeRailId != View.NO_ID) nextFocusLeftId = activeRailId
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(10) }
            })
            compatActions.addView(makeTvButton(this, "Portrait Box (9:16)") {
                launchAppWithCompatMode(targetPkg, "portrait_box")
            }.apply {
                id = View.generateViewId()
                nextFocusUpId = installBtn.id
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(10) }
            })
            compatActions.addView(makeTvButton(this, "Launch (Landscape)") {
                launchAppWithCompatMode(targetPkg, "auto_fit")
            }.apply {
                id = View.generateViewId()
                nextFocusUpId = installBtn.id
            })
            card.addView(compatActions)
        }

        if (app.compatTier.name == "TOUCH_MOUSE") {
            card.addView(TextView(this).apply {
                text = "Phone/Tablet app: use 'Launch (Landscape)' to fill screen, or 'Launch (Keep Ratio)' / 'Portrait Box (9:16)' for 9:16 layout."
                textSize = 11.5f
                typeface = FerroType.BODY
                setTextColor(FerroPalette.AMBER)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            })
        }

        val initialDesc = cleanDisplayText(app.description).ifBlank { cleanDisplayText(app.summary) }
        val needsRemoteDetails = (app.source == CatalogSource.PLAY || app.source == CatalogSource.APTOIDE) &&
            (initialDesc.startsWith("By ") || initialDesc == "Google Play Store" || initialDesc == "Verified APK Store" || initialDesc == "Fetched via Play Store FDFE" || initialDesc.length < 90)
        val descTextView = TextView(this).apply {
            text = if (needsRemoteDetails) {
                "Loading full description..."
            } else {
                initialDesc
            }
            textSize = 13.5f
            typeface = FerroType.BODY
            setTextColor(FerroPalette.TEXT_SUB)
            setLineSpacing(dp(4).toFloat(), 1.0f)
        }
        val descScroll = ScrollView(this).apply {
            isFocusable = false
            focusable = View.NOT_FOCUSABLE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(descTextView)
        }
        card.addView(descScroll)

        if (app.source == CatalogSource.PLAY || app.source == CatalogSource.APTOIDE) {
            searchWorker.execute {
                val raw = if (app.source == CatalogSource.PLAY) {
                    if (prefs.playAuthToken.isBlank()) ensurePlaySessionBlocking()
                    if (prefs.playAuthToken.isBlank()) {
                        mainHandler.post {
                            if (selectedApp?.packageName == app.packageName && descTextView.text.startsWith("Loading ")) {
                                descTextView.text = initialDesc
                            }
                        }
                        return@execute
                    }
                    var r = FerroNative.nativePlayDetails(
                        prefs.playSessionJson(),
                        prefs.playGsfId,
                        app.packageName,
                        profile.sdkInt,
                        profile.abisCsv
                    )
                    if (r.startsWith("ERR:") && (r.contains("401") || r.contains("403"))) {
                        clearPlaySession()
                        if (ensurePlaySessionBlocking()) {
                            r = FerroNative.nativePlayDetails(
                                prefs.playSessionJson(),
                                prefs.playGsfId,
                                app.packageName,
                                profile.sdkInt,
                                profile.abisCsv
                            )
                        }
                    }
                    r
                } else {
                    FerroNative.nativeFetchVerifiedDetails(app.packageName, profile.abisCsv)
                }

                val parsed = if (!raw.startsWith("ERR:")) {
                    runCatching { StoreApp.parseJsonArray("[$raw]").firstOrNull() }.getOrNull()
                } else null
                if (parsed != null) {
                    db.upsertApps(listOf(parsed))
                    mainHandler.post {
                        if (selectedApp?.packageName == app.packageName) {
                            selectedApp = parsed
                            val sizeNote = if (parsed.sizeBytes > 0) " • ${formatBytes(parsed.sizeBytes)}" else ""
                            verSubView.text = "${parsed.packageName} • v${parsed.versionName}$sizeNote (${parsed.source.label}: ${parsed.repoName})"
                            val cleaned = cleanDisplayText(parsed.description).ifBlank { cleanDisplayText(parsed.summary) }
                            descTextView.text = cleaned
                            if (parsed.iconUrl.isNotBlank()) {
                                iconLoader.load(parsed.iconUrl, parsed.name, parsed.packageName, parsed.repoName, icon)
                            }
                        }
                    }
                } else {
                    mainHandler.post {
                        if (selectedApp?.packageName == app.packageName && descTextView.text.startsWith("Loading ")) {
                            descTextView.text = initialDesc
                        }
                    }
                }
            }
        }

        installBtn.post {
            if (selectedApp?.packageName == app.packageName) {
                installBtn.requestFocus()
            }
        }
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

    private fun syncObtainiumOnly(targetRepo: String = "") {
        if (syncBusy) return
        syncBusy = true
        showBanner(
            if (targetRepo.isNotEmpty()) "Syncing $targetRepo..." else "Syncing Obtainium multi-forge repos in Rust...",
            0xFF1F3A5F.toInt()
        )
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
                if (targetRepo.isNotEmpty()) {
                    val matched = apps.firstOrNull { it.repoName.equals(targetRepo, ignoreCase = true) }
                    if (matched != null) {
                        syncStatus = "Added ${matched.name} v${matched.versionName} — visible in Home & Search"
                        showBanner(syncStatus, 0xFF163A24.toInt())
                    } else {
                        syncStatus = "Tracked $targetRepo, but no compatible APK release was found"
                        showBanner(syncStatus, 0xFF4A2C16.toInt())
                    }
                } else {
                    syncStatus = "Obtainium synced (${apps.size})"
                    showBanner(syncStatus, 0xFF163A24.toInt())
                }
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
                val refreshed = db.queryApps(strictTvOnly = prefs.strictTvFilter, limit = 800)
                val count = db.countApps(strictTvOnly = prefs.strictTvFilter)
                mainHandler.post {
                    val wasEmpty = catalogApps.isEmpty()
                    catalogApps = refreshed
                    totalCatalogCount = count
                    updateNavHighlight()
                    if (selectedApp == null && activeTab == Tab.HOME && (wasEmpty || !contentHost.hasFocus())) {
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
                    val refreshed = db.queryApps(strictTvOnly = prefs.strictTvFilter, limit = 800)
                    val count = db.countApps(strictTvOnly = prefs.strictTvFilter)
                    mainHandler.post {
                        val wasEmpty = catalogApps.isEmpty()
                        catalogApps = refreshed
                        totalCatalogCount = count
                        updateNavHighlight()
                        if (selectedApp == null && activeTab == Tab.HOME && (wasEmpty || !contentHost.hasFocus())) {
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
                    railStatusView.text = statusFooterText()
                }
            }
            reloadLocalState(reRenderIfIdle = true)
        }
    }

    private fun installKeysFor(app: StoreApp): Set<String> {
        val keys = LinkedHashSet<String>()
        if (app.packageName.isNotBlank()) keys += app.packageName
        resolveInstalledApp(app)?.packageName?.takeIf { it.isNotBlank() }?.let { keys += it }
        if (app.repoName.isNotBlank()) keys += "repo:${app.source.name}:${app.repoName}"
        return keys
    }

    private fun findActiveJobFor(app: StoreApp): ActiveInstallJob? {
        val keys = installKeysFor(app)
        return synchronized(activeJobsLock) {
            activeInstallJobs.values.firstOrNull { job ->
                !job.cancelled.get() && job.keys.any { it in keys }
            }
        }
    }

    private fun cancelActiveInstall(app: StoreApp) {
        val job = findActiveJobFor(app) ?: return
        job.cancelled.set(true)
        FerroNative.nativeCancelInstall(job.jobId)
        showBanner("${app.name}: Cancelling...", 0xFF4A2C16.toInt())
        mainHandler.post {
            refreshDetailPrimaryButton()
            if (activeTab == Tab.UPDATES && selectedApp == null) {
                renderActiveView()
            }
        }
    }

    private fun applyButtonPalette(btn: TextView, label: String, danger: Boolean = false, primary: Boolean = true) {
        btn.text = label
        val idleBg = when {
            danger -> 0xFF7A2222.toInt()
            primary -> FerroPalette.ACCENT
            else -> FerroPalette.PILL_IDLE
        }
        val focusBg = when {
            danger -> 0xFFB53333.toInt()
            primary -> FerroPalette.ACCENT_GLOW
            else -> FerroPalette.ACCENT
        }
        btn.setTextColor(Color.WHITE)
        btn.background = makeLiquidGlassDrawable(
            context = this,
            idleTop = idleBg,
            idleBottom = idleBg,
            focusTop = focusBg,
            focusBottom = focusBg,
            idleBorder = if (danger) 0x55FFFFFF else Color.TRANSPARENT,
            focusBorder = 0xAAFFFFFF.toInt(),
            radiusDp = 999
        )
    }

    private fun refreshDetailPrimaryButton() {
        val btn = detailPrimaryBtn ?: return
        val app = detailPrimaryApp ?: return
        if (selectedApp?.packageName != app.packageName || selectedApp?.source != app.source) return
        val inst = resolveInstalledApp(app)
        val hasUpdate = isUpdateAvailable(app, inst)
        val keys = installKeysFor(app)
        val matchingJob = synchronized(activeJobsLock) {
            activeInstallJobs.values.firstOrNull { it.keys.any { k -> k in keys } }
        }
        when {
            matchingJob != null && matchingJob.cancelled.get() -> {
                applyButtonPalette(btn, "Cancelling...", danger = true, primary = false)
                btn.setOnClickListener { }
            }
            matchingJob != null -> {
                applyButtonPalette(btn, "Cancel", danger = true, primary = false)
                btn.setOnClickListener { cancelActiveInstall(app) }
            }
            else -> {
                val idleLabel = when {
                    hasUpdate -> "Update to v${app.versionName}"
                    inst != null -> "Reinstall"
                    else -> "Install"
                }
                applyButtonPalette(btn, idleLabel, danger = false, primary = true)
                btn.setOnClickListener { enqueueAppInstall(app) }
            }
        }
    }

    private fun enqueueAppInstall(app: StoreApp) {
        if (findActiveJobFor(app) != null) return
        val isPlayApp = app.source == CatalogSource.PLAY || app.downloadUrl.startsWith("play://")
        if (isPlayApp && prefs.playAuthToken.isBlank()) {
            showPlayAuthModal("Sign in with an Anonymous session or Google Account to install ${app.name} from Play Store.") {
                enqueueAppInstall(app)
            }
            return
        }
        val beforePkgs = if (app.packageName.startsWith("obt.")) installedMap.keys.toSet() else emptySet()
        val job = ActiveInstallJob(
            jobId = nextInstallJobId.getAndIncrement(),
            keys = installKeysFor(app),
            label = app.name
        )
        synchronized(activeJobsLock) {
            activeInstallJobs[job.jobId] = job
        }
        mainHandler.post {
            refreshDetailPrimaryButton()
            if (activeTab == Tab.UPDATES && selectedApp == null) {
                renderActiveView()
            }
        }
        showBanner("Queued ${app.name}...", 0xFF1F3A5F.toInt())
        installWorker.execute {
            val res = try {
                if (job.cancelled.get()) {
                    "CANCELLED: Cancelled by user"
                } else if (isPlayApp) {
                    var playRes = FerroNative.nativePlayInstall(
                        job.jobId,
                        filesDir.absolutePath,
                        prefs.adbHost,
                        prefs.adbPort,
                        prefs.playSessionJson(),
                        prefs.playGsfId,
                        app.packageName,
                        app.versionCode,
                        profile.sdkInt,
                        profile.abisCsv,
                        cacheDir.absolutePath,
                        object : ProgressCallback {
                            override fun onProgress(message: String, current: Long, total: Long) {
                                if (job.cancelled.get()) return
                                val pct = if (total > 0L) " (${current * 100 / total}%)" else ""
                                showBanner("${app.name}: $message$pct", 0xFF4A2C16.toInt())
                            }
                        }
                    )
                    if (!job.cancelled.get() && !playRes.startsWith("CANCELLED:") &&
                        playRes.startsWith("ERR:") && (playRes.contains("401") || playRes.contains("403") || playRes.contains("expired", ignoreCase = true))
                    ) {
                        clearPlaySession()
                        if (ensurePlaySessionBlocking() && !job.cancelled.get()) {
                            playRes = FerroNative.nativePlayInstall(
                                job.jobId,
                                filesDir.absolutePath,
                                prefs.adbHost,
                                prefs.adbPort,
                                prefs.playSessionJson(),
                                prefs.playGsfId,
                                app.packageName,
                                app.versionCode,
                                profile.sdkInt,
                                profile.abisCsv,
                                cacheDir.absolutePath,
                                object : ProgressCallback {
                                    override fun onProgress(message: String, current: Long, total: Long) {
                                        if (job.cancelled.get()) return
                                        val pct = if (total > 0L) " (${current * 100 / total}%)" else ""
                                        showBanner("${app.name}: $message$pct", 0xFF4A2C16.toInt())
                                    }
                                }
                            )
                        }
                    }
                    if (!job.cancelled.get() && !playRes.startsWith("CANCELLED:") && playRes.startsWith("ERR:")) {
                        val origPlayErr = playRes
                        appendLog("Play install fallback for ${app.packageName}: $origPlayErr")
                        showBanner("${app.name}: Play unavailable — trying Verified APK mirror...", 0xFF1F3A5F.toInt())
                        val fallbackJson = FerroNative.nativeSearchVerifiedApks(app.packageName, profile.abisCsv)
                        val fallbackApp = if (!fallbackJson.startsWith("ERR:")) {
                            runCatching { StoreApp.parseJsonArray(fallbackJson) }
                                .getOrDefault(emptyList())
                                .firstOrNull { it.packageName == app.packageName && it.downloadUrl.startsWith("http") }
                        } else null
                        if (fallbackApp != null && !job.cancelled.get()) {
                            val mirrorRes = FerroNative.nativeInstallVerifiedApp(
                                job.jobId,
                                filesDir.absolutePath,
                                prefs.adbHost,
                                prefs.adbPort,
                                fallbackApp.packageName,
                                fallbackApp.downloadUrl,
                                fallbackApp.sha256,
                                fallbackApp.sizeBytes,
                                profile.abisCsv,
                                cacheDir.absolutePath,
                                object : ProgressCallback {
                                    override fun onProgress(message: String, current: Long, total: Long) {
                                        if (job.cancelled.get()) return
                                        val pct = if (total > 0L) " (${current * 100 / total}%)" else ""
                                        showBanner("${app.name}: $message$pct", 0xFF4A2C16.toInt())
                                    }
                                }
                            )
                            playRes = when {
                                mirrorRes.startsWith("CANCELLED:") -> mirrorRes
                                mirrorRes.startsWith("OK:") -> "OK (Verified mirror fallback): ${mirrorRes.removePrefix("OK:").trim()}"
                                else -> "$origPlayErr | Mirror fallback: ${mirrorRes.removePrefix("ERR:").trim()}"
                            }
                        }
                    }
                    playRes
                } else if (app.source == CatalogSource.APTOIDE) {
                    FerroNative.nativeInstallVerifiedApp(
                        job.jobId,
                        filesDir.absolutePath,
                        prefs.adbHost,
                        prefs.adbPort,
                        app.packageName,
                        app.downloadUrl,
                        app.sha256,
                        app.sizeBytes,
                        profile.abisCsv,
                        cacheDir.absolutePath,
                        object : ProgressCallback {
                            override fun onProgress(message: String, current: Long, total: Long) {
                                if (job.cancelled.get()) return
                                val pct = if (total > 0L) " (${current * 100 / total}%)" else ""
                                showBanner("${app.name}: $message$pct", 0xFF4A2C16.toInt())
                            }
                        }
                    )
                } else {
                    FerroNative.nativeDownloadAndInstall(
                        job.jobId,
                        filesDir.absolutePath,
                        prefs.adbHost,
                        prefs.adbPort,
                        app.downloadUrl,
                        app.sha256,
                        app.sizeBytes,
                        cacheDir.absolutePath,
                        object : ProgressCallback {
                            override fun onProgress(message: String, current: Long, total: Long) {
                                if (job.cancelled.get()) return
                                val pct = if (total > 0L) " (${current * 100 / total}%)" else ""
                                showBanner("${app.name}: $message$pct", 0xFF4A2C16.toInt())
                            }
                        }
                    )
                }
            } finally {
                synchronized(activeJobsLock) {
                    activeInstallJobs.remove(job.jobId)
                }
                mainHandler.post {
                    refreshDetailPrimaryButton()
                }
            }

            if (res.startsWith("CANCELLED:") || job.cancelled.get()) {
                appendLog("${app.name} -> Cancelled")
                showBanner("${app.name}: Download cancelled", 0xFF4A2C16.toInt())
                reloadLocalState(reRenderIfIdle = true)
                return@execute
            }

            if (res.startsWith("OK:") && app.packageName.startsWith("obt.")) {
                val after = tracker.scanInstalledApps()
                val newPkg = after.keys.firstOrNull { !beforePkgs.contains(it) }
                    ?: after.values.firstOrNull {
                        val k = normalizeNameKey(app.name)
                        k.isNotEmpty() && (normalizeNameKey(it.label) == k || normalizeNameKey(it.packageName).contains(k))
                    }?.packageName
                if (!newPkg.isNullOrBlank()) {
                    db.updateGitHubRepoPackage(app.repoName, newPkg)
                    mainHandler.post {
                        if (selectedApp?.repoName == app.repoName) {
                            selectedApp = app.copy(packageName = newPkg)
                        }
                    }
                }
            }
            if (res.startsWith("OK:") && prefs.aspectSafeMode && app.compatTier.name == "TOUCH_MOUSE") {
                val lsRes = FerroNative.nativeSetAspectSafeMode(filesDir.absolutePath, prefs.adbHost, prefs.adbPort, false)
                appendLog("Phone/Tablet aspect-safe compat -> $lsRes")
            }
            appendLog("${app.name} -> $res")
            showBanner("${app.name}: $res", if (res.startsWith("OK:")) 0xFF163A24.toInt() else 0xFF4D1A1A.toInt())
            reloadLocalState(reRenderIfIdle = true)
        }
    }

    private fun enqueueDirectUrl(url: String) {
        val label = url.substringAfterLast('/').ifBlank { "Direct Package" }
        val jobId = nextInstallJobId.getAndIncrement()
        showBanner("Queued $label...", 0xFF1F3A5F.toInt())
        installWorker.execute {
            val res = FerroNative.nativeDownloadAndInstall(
                jobId,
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
            "auto_fit" -> "Landscape"
            else -> "Aspect-Safe Keep Ratio"
        }
        showBanner("Launching $packageName ($modeLabel)...", 0xFF1F3A5F.toInt())
        installWorker.execute {
            if (mode == "auto_fit") {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    FerroNative.nativeEnsureOverlayPermission(filesDir.absolutePath, prefs.adbHost, prefs.adbPort)
                }
                mainHandler.post { LandscapeOverlayService.start(this@MainActivity) }
                Thread.sleep(150L)
            } else {
                mainHandler.post { LandscapeOverlayService.stop(this@MainActivity) }
            }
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
        val label = if (allowResize) "Landscape Mode" else "Aspect-Safe Mode (Keep Ratio)"
        showBanner("Applying $label via Rust ADB...", 0xFF1F3A5F.toInt())
        installWorker.execute {
            if (allowResize) {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    FerroNative.nativeEnsureOverlayPermission(filesDir.absolutePath, prefs.adbHost, prefs.adbPort)
                }
                mainHandler.post { LandscapeOverlayService.start(this@MainActivity) }
            } else {
                mainHandler.post { LandscapeOverlayService.stop(this@MainActivity) }
            }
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
        mainHandler.post { LandscapeOverlayService.stop(this@MainActivity) }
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
