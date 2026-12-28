package com.lynkco.carlink.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.lynkco.carlink.LynkcoCarLinkApp
import com.lynkco.carlink.R
import com.lynkco.carlink.carlink.CarLinkManager
import com.lynkco.carlink.carlink.CarLinkState
import com.lynkco.carlink.carlink.LinkPhase
import com.lynkco.carlink.config.ClusterMapMode
import com.lynkco.carlink.config.ClusterTheme
import com.lynkco.carlink.config.VivoDesktopMode
import com.lynkco.carlink.config.WirelessMode
import com.lynkco.carlink.diagnostics.DiagnosticExporter
import com.lynkco.carlink.service.CarLinkForegroundService

class MainActivity : AppCompatActivity(), CarLinkManager.Listener {

    // Top-level layers (Consumer Home vs Hidden Settings/Diagnostics)
    private lateinit var homeContainer: View
    private lateinit var settingsContainer: View
    private lateinit var btnOpenSettings: Button
    private lateinit var btnCloseSettings: Button
    private lateinit var modeSummaryCard: View

    // Settings sidebar tabs
    private lateinit var tabBtnConnect: Button
    private lateinit var tabBtnCluster: Button
    private lateinit var tabBtnDiag: Button
    private lateinit var btnToggleDayNight: Button

    // Settings tab pages
    private lateinit var pageConnect: View
    private lateinit var pageCluster: View
    private lateinit var pageDiag: View

    // Home hero & status
    private lateinit var tvCarName: TextView
    private lateinit var tvHeroTitle: TextView
    private lateinit var pinDigitViews: List<TextView>
    private lateinit var tvPhaseBadge: TextView
    private lateinit var tvStatusDetail: TextView
    private lateinit var tvVideoTarget: TextView
    private lateinit var tvWirelessBandBadge: TextView
    private lateinit var tvModeSummary: TextView

    // Home actions
    private lateinit var btnRefreshPin: Button
    private lateinit var btnOpenProjection: Button
    private lateinit var btnDisconnect: Button

    // Settings Tab 0: Connect & Layout
    private lateinit var btnSaveName: Button
    private lateinit var etCarName: EditText
    private lateinit var rgWirelessMode: RadioGroup
    private lateinit var rgChannel24g: RadioGroup
    private lateinit var rgPrimaryFps: RadioGroup
    private lateinit var rgVivoDesktopMode: RadioGroup
    private lateinit var swImmersiveFullscreen: Switch
    private lateinit var swCompat10: Switch
    private lateinit var swParallelCarWith: Switch
    private lateinit var swAutoStartOnBoot: Switch

    // Settings Tab 1: Cluster
    private lateinit var tvClusterDisplay: TextView
    private lateinit var rgClusterMode: RadioGroup
    private lateinit var clusterThemeGrid: LinearLayout
    private val themeChipViews = linkedMapOf<ClusterTheme, LinearLayout>()
    private lateinit var swAutoMapCluster: Switch
    private lateinit var swAmapCompat: Switch
    private lateinit var sbClusterZoom: SeekBar
    private lateinit var tvClusterZoomVal: TextView
    private lateinit var sbClusterOffsetX: SeekBar
    private lateinit var tvClusterOffsetXVal: TextView
    private lateinit var sbClusterOffsetY: SeekBar
    private lateinit var tvClusterOffsetYVal: TextView
    private lateinit var swClusterVignette: Switch
    private lateinit var btnResetClusterViewport: Button
    private lateinit var btnToggleCluster: Button
    private lateinit var btnResetDim: Button

    // Settings Tab 2: Diagnostics
    private lateinit var tvDiagSummary: TextView
    private lateinit var tvLogs: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var btnExportDiag: Button
    private lateinit var btnClearLogs: Button
    private lateinit var btnTestNavi: Button

    private val app by lazy { LynkcoCarLinkApp.app }
    private val uiLogs = ArrayDeque<String>(120)
    private var nightModeObserver: ContentObserver? = null

    private fun resolveEffectiveNightMode(savedMode: Int): Int {
        if (savedMode == AppCompatDelegate.MODE_NIGHT_YES || savedMode == AppCompatDelegate.MODE_NIGHT_NO) {
            return savedMode
        }
        // Auto-follow head-unit system day/night (supports Lynk&Co 820A Settings.Secure "ui_night_mode"
        // where 1=day, 2=night, falling back to Android UiModeManager / FOLLOW_SYSTEM).
        val sec = try {
            Settings.Secure.getInt(contentResolver, "ui_night_mode", -1)
        } catch (_: Throwable) {
            -1
        }
        return when (sec) {
            1 -> AppCompatDelegate.MODE_NIGHT_NO
            2 -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val effectiveNight = resolveEffectiveNightMode(app.prefs.nightMode)
        AppCompatDelegate.setDefaultNightMode(effectiveNight)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        ImmersiveHelper.apply(this, app.prefs.immersiveFullscreen)
        bindViews()
        initControlValues()
        bindActions()
        if (savedInstanceState?.getBoolean(KEY_SETTINGS_OPEN, false) == true) {
            showSettings(true, savedInstanceState.getInt(KEY_SETTINGS_TAB, 0))
        }
        registerSystemNightModeObserver()
        requestNeededPermissions()
        CarLinkForegroundService.start(this)
        handleSpecialIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::settingsContainer.isInitialized) {
            outState.putBoolean(KEY_SETTINGS_OPEN, settingsContainer.visibility == View.VISIBLE)
            val tab = when {
                pageCluster.visibility == View.VISIBLE -> 1
                pageDiag.visibility == View.VISIBLE -> 2
                else -> 0
            }
            outState.putInt(KEY_SETTINGS_TAB, tab)
        }
    }

    override fun onDestroy() {
        nightModeObserver?.let {
            try { contentResolver.unregisterContentObserver(it) } catch (_: Throwable) {}
        }
        nightModeObserver = null
        super.onDestroy()
    }

    private fun registerSystemNightModeObserver() {
        try {
            val uri = Settings.Secure.getUriFor("ui_night_mode") ?: return
            val obs = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    if (app.prefs.nightMode == AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM ||
                        app.prefs.nightMode == -1
                    ) {
                        val next = resolveEffectiveNightMode(app.prefs.nightMode)
                        if (AppCompatDelegate.getDefaultNightMode() != next) {
                            AppCompatDelegate.setDefaultNightMode(next)
                            recreate()
                        }
                    }
                }
            }
            contentResolver.registerContentObserver(uri, false, obs)
            nightModeObserver = obs
        } catch (_: Throwable) {
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            ImmersiveHelper.apply(this, app.prefs.immersiveFullscreen)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleSpecialIntent(intent)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::settingsContainer.isInitialized && settingsContainer.visibility == View.VISIBLE) {
            showSettings(false)
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    private fun handleSpecialIntent(launchIntent: Intent?) {
        when (launchIntent?.action) {
            "com.lynkco.carlink.ACTION_RESET_DIM" -> app.clusterController.resetDimLock()
            "com.lynkco.carlink.DEBUG_CLUSTER_PREVIEW" -> if (com.lynkco.carlink.BuildConfig.DEBUG) {
                val themeName = launchIntent.getStringExtra("theme")
                if (!themeName.isNullOrBlank()) {
                    val t = ClusterTheme.fromName(themeName)
                    app.clusterController.setTheme(t)
                    refreshClusterThemeSelection(t)
                }
                val modeName = launchIntent.getStringExtra("mode")
                if (!modeName.isNullOrBlank()) {
                    app.clusterController.setMode(ClusterMapMode.fromName(modeName))
                }
                if (launchIntent.getBooleanExtra("demo_navi", false)) {
                    app.carLinkManager.injectDemoNavigationForTest()
                }
                if (!app.clusterController.isProjectionActive()) {
                    app.clusterController.enableClusterProjection("DEBUG 仪表预览")
                }
                if (launchIntent.getBooleanExtra("simulate_video_live", false)) {
                    app.clusterController.onClusterVideoRendering(1920, 720)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        app.carLinkManager.addListener(this)
        uiLogs.clear()
        app.carLinkManager.snapshotLogs().takeLast(100).forEach { uiLogs.addLast(it) }
        tvLogs.text = uiLogs.joinToString("\n")
        scrollLogsToBottom()
    }

    override fun onResume() {
        super.onResume()
        ImmersiveHelper.apply(this, app.prefs.immersiveFullscreen)
        app.clusterController.startMonitoring()
        app.carLinkManager.ensureStarted()
        app.carLinkManager.ensureWirelessReady()
        updateDayNightButtonLabel()
        updateModeSummaryText()
    }

    override fun onStop() {
        app.carLinkManager.removeListener(this)
        super.onStop()
    }

    override fun onStateChanged(state: CarLinkState) {
        tvCarName.text = "${state.deviceName} · 领克手机互联"
        renderPinDigits(state.pinCode)
        val isLinked = state.phase == LinkPhase.CONNECTED || state.phase == LinkPhase.CASTING
        tvHeroTitle.text = if (isLinked) {
            "手机已连接 · 随时进入投屏"
        } else {
            "无线连接您的手机"
        }
        tvPhaseBadge.text = state.phase.label
        tvPhaseBadge.setTextColor(
            when (state.phase) {
                LinkPhase.CASTING, LinkPhase.CONNECTED -> ContextCompat.getColor(this, R.color.oem_success)
                LinkPhase.ERROR -> ContextCompat.getColor(this, R.color.oem_error)
                LinkPhase.CONNECTING -> ContextCompat.getColor(this, R.color.oem_warning)
                else -> ContextCompat.getColor(this, R.color.oem_info)
            }
        )
        tvStatusDetail.text = if (isLinked) {
            state.statusDetail
        } else {
            "打开手机「智慧车联 / CarWith / Car+」，搜索 ${state.deviceName} 并输入下方配对码"
        }
        tvClusterDisplay.text = "副屏状态：${state.clusterDisplayLabel}"
        tvVideoTarget.text = "当前流向：${state.videoTarget.label}" +
            if (state.activeAppName.isNotEmpty()) " (${state.activeAppName})" else ""
        tvWirelessBandBadge.text = app.carLinkManager.currentBandLabel()
        tvDiagSummary.text = "状态: ${state.phase.label}  |  配对码: ${state.pinCode}  |  模式: ${app.carLinkManager.effectiveVivoDesktopMode().label}  |  副屏: ${state.clusterDisplayLabel}"
        val scheme3Allowed = !app.carLinkManager.isSessionActive() || app.carLinkManager.isDualStreamSession()
        val rbFusion = findViewById<RadioButton>(R.id.rbVivoFusionMap)
        rbFusion.isEnabled = scheme3Allowed
        rbFusion.alpha = if (scheme3Allowed) 1.0f else 0.45f
        if (!scheme3Allowed && rbFusion.isChecked) {
            findViewById<RadioButton>(R.id.rbVivoLauncherCard).isChecked = true
        }
        updateModeSummaryText()

        val active = app.clusterController.isProjectionActive()
        btnToggleCluster.text = if (active) "关闭仪表投地图" else "开启仪表投地图"
        btnDisconnect.isEnabled = isLinked
        btnDisconnect.alpha = if (isLinked) 1.0f else 0.45f
    }

    private fun renderPinDigits(pin: String) {
        val clean = pin.trim().padEnd(6, '-')
        for (i in 0 until 6) {
            pinDigitViews[i].text = clean[i].toString()
        }
    }

    private fun updateModeSummaryText() {
        val eff = app.carLinkManager.effectiveVivoDesktopMode()
        val suffix = if (app.carLinkManager.isSessionActive() && !app.carLinkManager.isDualStreamSession()) {
            "（1.x 协议已锁定方案 2）"
        } else {
            ""
        }
        tvModeSummary.text = "当前互联模式：${eff.label}$suffix"
    }

    private fun updateDayNightButtonLabel() {
        val pref = app.prefs.nightMode
        val isNightNow = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        btnToggleDayNight.text = when (pref) {
            AppCompatDelegate.MODE_NIGHT_NO -> "日间模式"
            AppCompatDelegate.MODE_NIGHT_YES -> "夜间模式"
            else -> if (isNightNow) "自动·夜间" else "自动·日间"
        }
    }

    override fun onLogAppended(line: String) {
        if (uiLogs.size >= 120) uiLogs.removeFirst()
        uiLogs.addLast(line)
        tvLogs.text = uiLogs.joinToString("\n")
        scrollLogsToBottom()
    }

    override fun onSessionReadyForProjection() {
        startActivity(Intent(this, ProjectionActivity::class.java))
    }

    private fun showSettings(show: Boolean, initialTab: Int? = null) {
        homeContainer.visibility = if (show) View.GONE else View.VISIBLE
        settingsContainer.visibility = if (show) View.VISIBLE else View.GONE
        if (show && initialTab != null) {
            selectTab(initialTab)
        }
        if (!show) {
            updateModeSummaryText()
        }
    }

    private fun bindViews() {
        homeContainer = findViewById(R.id.homeContainer)
        settingsContainer = findViewById(R.id.settingsContainer)
        btnOpenSettings = findViewById(R.id.btnOpenSettings)
        btnCloseSettings = findViewById(R.id.btnCloseSettings)
        modeSummaryCard = findViewById(R.id.modeSummaryCard)

        tabBtnConnect = findViewById(R.id.tabBtnConnect)
        tabBtnCluster = findViewById(R.id.tabBtnCluster)
        tabBtnDiag = findViewById(R.id.tabBtnDiag)
        btnToggleDayNight = findViewById(R.id.btnToggleDayNight)

        pageConnect = findViewById(R.id.pageConnect)
        pageCluster = findViewById(R.id.pageCluster)
        pageDiag = findViewById(R.id.pageDiag)

        tvCarName = findViewById(R.id.tvCarName)
        tvHeroTitle = findViewById(R.id.tvHeroTitle)
        pinDigitViews = listOf(
            findViewById(R.id.tvPin0),
            findViewById(R.id.tvPin1),
            findViewById(R.id.tvPin2),
            findViewById(R.id.tvPin3),
            findViewById(R.id.tvPin4),
            findViewById(R.id.tvPin5),
        )
        tvPhaseBadge = findViewById(R.id.tvPhaseBadge)
        tvStatusDetail = findViewById(R.id.tvStatusDetail)
        tvVideoTarget = findViewById(R.id.tvVideoTarget)
        tvWirelessBandBadge = findViewById(R.id.tvWirelessBandBadge)
        tvModeSummary = findViewById(R.id.tvModeSummary)

        btnRefreshPin = findViewById(R.id.btnRefreshPin)
        btnOpenProjection = findViewById(R.id.btnOpenProjection)
        btnDisconnect = findViewById(R.id.btnDisconnect)

        btnSaveName = findViewById(R.id.btnSaveName)
        etCarName = findViewById(R.id.etCarName)
        rgWirelessMode = findViewById(R.id.rgWirelessMode)
        rgChannel24g = findViewById(R.id.rgChannel24g)
        rgPrimaryFps = findViewById(R.id.rgPrimaryFps)
        rgVivoDesktopMode = findViewById(R.id.rgVivoDesktopMode)
        swImmersiveFullscreen = findViewById(R.id.swImmersiveFullscreen)
        swCompat10 = findViewById(R.id.swCompat10)
        swParallelCarWith = findViewById(R.id.swParallelCarWith)
        swAutoStartOnBoot = findViewById(R.id.swAutoStartOnBoot)

        tvClusterDisplay = findViewById(R.id.tvClusterDisplay)
        rgClusterMode = findViewById(R.id.rgClusterMode)
        clusterThemeGrid = findViewById(R.id.clusterThemeGrid)
        buildClusterThemeGrid()
        swAutoMapCluster = findViewById(R.id.swAutoMapCluster)
        swAmapCompat = findViewById(R.id.swAmapCompat)
        sbClusterZoom = findViewById(R.id.sbClusterZoom)
        tvClusterZoomVal = findViewById(R.id.tvClusterZoomVal)
        sbClusterOffsetX = findViewById(R.id.sbClusterOffsetX)
        tvClusterOffsetXVal = findViewById(R.id.tvClusterOffsetXVal)
        sbClusterOffsetY = findViewById(R.id.sbClusterOffsetY)
        tvClusterOffsetYVal = findViewById(R.id.tvClusterOffsetYVal)
        swClusterVignette = findViewById(R.id.swClusterVignette)
        btnResetClusterViewport = findViewById(R.id.btnResetClusterViewport)
        btnToggleCluster = findViewById(R.id.btnToggleCluster)
        btnResetDim = findViewById(R.id.btnResetDim)

        tvDiagSummary = findViewById(R.id.tvDiagSummary)
        tvLogs = findViewById(R.id.tvLogs)
        logScroll = findViewById(R.id.logScroll)
        btnExportDiag = findViewById(R.id.btnExportDiag)
        btnClearLogs = findViewById(R.id.btnClearLogs)
        btnTestNavi = findViewById(R.id.btnTestNavi)
        findViewById<TextView>(R.id.tvSettingsVersionFooter)?.text =
            "Lynk&Co 820A · v${com.lynkco.carlink.BuildConfig.VERSION_NAME}"
    }

    private fun initControlValues() {
        val p = app.prefs
        etCarName.setText(p.carName)

        when (p.wirelessMode) {
            WirelessMode.SOFTAP_AND_P2P -> findViewById<RadioButton>(R.id.rbModeBoth).isChecked = true
            WirelessMode.SOFTAP_ONLY -> findViewById<RadioButton>(R.id.rbModeSoftAp).isChecked = true
            WirelessMode.P2P_ONLY -> findViewById<RadioButton>(R.id.rbModeP2p).isChecked = true
        }

        when (p.wifi24gChannel) {
            1 -> findViewById<RadioButton>(R.id.rbCh1).isChecked = true
            6 -> findViewById<RadioButton>(R.id.rbCh6).isChecked = true
            11 -> findViewById<RadioButton>(R.id.rbCh11).isChecked = true
            else -> findViewById<RadioButton>(R.id.rbCh149).isChecked = true
        }

        if (p.fps <= 30) {
            findViewById<RadioButton>(R.id.rbFps30).isChecked = true
        } else {
            findViewById<RadioButton>(R.id.rbFps60).isChecked = true
        }

        when (p.clusterMapMode) {
            ClusterMapMode.VIDEO_MAP -> findViewById<RadioButton>(R.id.rbClusterVideo).isChecked = true
            ClusterMapMode.NAVI_CARD -> findViewById<RadioButton>(R.id.rbClusterCard).isChecked = true
        }

        refreshClusterThemeSelection(p.clusterTheme)

        when (p.vivoDesktopMode) {
            VivoDesktopMode.CAR_LAUNCHER_NAVI_CARD -> findViewById<RadioButton>(R.id.rbVivoLauncherCard).isChecked = true
            VivoDesktopMode.FUSION_APPS_CLUSTER_MAP -> findViewById<RadioButton>(R.id.rbVivoFusionMap).isChecked = true
        }

        swImmersiveFullscreen.isChecked = p.immersiveFullscreen
        swAutoMapCluster.isChecked = p.autoRouteMapToCluster
        swAmapCompat.isChecked = p.sendAmapFirstFrameCompat
        swCompat10.isChecked = p.protocolCompat10
        swParallelCarWith.isChecked = p.parallelCarWith
        swAutoStartOnBoot.isChecked = p.autoStartOnBoot

        syncClusterSlidersWithPrefs()
        updateModeSummaryText()
    }

    private fun syncClusterSlidersWithPrefs() {
        val p = app.prefs
        sbClusterZoom.progress = (p.clusterZoomPercent - 80).coerceIn(0, 140)
        tvClusterZoomVal.text = "${p.clusterZoomPercent}%"

        sbClusterOffsetX.progress = (p.clusterOffsetX + 450).coerceIn(0, 900)
        tvClusterOffsetXVal.text = "${p.clusterOffsetX} px"

        sbClusterOffsetY.progress = (p.clusterOffsetY + 300).coerceIn(0, 600)
        tvClusterOffsetYVal.text = "${p.clusterOffsetY} px"

        swClusterVignette.isChecked = p.clusterVignetteEnabled
    }

    private fun selectTab(activeTab: Int) {
        pageConnect.visibility = if (activeTab == 0) View.VISIBLE else View.GONE
        pageCluster.visibility = if (activeTab == 1) View.VISIBLE else View.GONE
        pageDiag.visibility = if (activeTab == 2) View.VISIBLE else View.GONE

        val activeBg = ContextCompat.getDrawable(this, R.drawable.bg_oem_btn_primary)
        val inactiveBg = ContextCompat.getDrawable(this, R.drawable.bg_oem_btn_secondary)
        val activeTextColor = ContextCompat.getColor(this, R.color.oem_accent_on)
        val inactiveTextColor = ContextCompat.getColor(this, R.color.oem_text_sub)

        tabBtnConnect.background = if (activeTab == 0) activeBg else inactiveBg
        tabBtnConnect.setTextColor(if (activeTab == 0) activeTextColor else inactiveTextColor)

        tabBtnCluster.background = if (activeTab == 1) activeBg else inactiveBg
        tabBtnCluster.setTextColor(if (activeTab == 1) activeTextColor else inactiveTextColor)

        tabBtnDiag.background = if (activeTab == 2) activeBg else inactiveBg
        tabBtnDiag.setTextColor(if (activeTab == 2) activeTextColor else inactiveTextColor)
    }

    private fun bindActions() {
        btnOpenSettings.setOnClickListener { showSettings(true, initialTab = 0) }
        modeSummaryCard.setOnClickListener { showSettings(true, initialTab = 0) }
        btnCloseSettings.setOnClickListener { showSettings(false) }

        tabBtnConnect.setOnClickListener { selectTab(0) }
        tabBtnCluster.setOnClickListener { selectTab(1) }
        tabBtnDiag.setOnClickListener { selectTab(2) }

        btnToggleDayNight.setOnClickListener {
            // 3-state cycle: Auto (Follow Head Unit) -> Day -> Night -> Auto
            val nextPref = when (app.prefs.nightMode) {
                AppCompatDelegate.MODE_NIGHT_NO -> AppCompatDelegate.MODE_NIGHT_YES
                AppCompatDelegate.MODE_NIGHT_YES -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                else -> AppCompatDelegate.MODE_NIGHT_NO
            }
            app.prefs.nightMode = nextPref
            val effective = resolveEffectiveNightMode(nextPref)
            AppCompatDelegate.setDefaultNightMode(effective)
            recreate()
        }

        btnRefreshPin.setOnClickListener {
            app.carLinkManager.refreshPairing()
        }
        btnOpenProjection.setOnClickListener {
            startActivity(Intent(this, ProjectionActivity::class.java))
        }
        btnDisconnect.setOnClickListener {
            app.carLinkManager.disconnectSession()
        }
        btnExportDiag.setOnClickListener { exportDiagnostics() }
        btnClearLogs.setOnClickListener {
            uiLogs.clear()
            tvLogs.text = ""
        }
        btnSaveName.setOnClickListener {
            val name = etCarName.text?.toString().orEmpty().trim()
            if (name.isNotEmpty()) {
                app.prefs.carName = name
                app.carLinkManager.refreshPairing()
                Toast.makeText(this, "车机名已更新为 $name", Toast.LENGTH_SHORT).show()
            }
        }

        swImmersiveFullscreen.setOnCheckedChangeListener { _, isChecked ->
            app.prefs.immersiveFullscreen = isChecked
            ImmersiveHelper.apply(this, isChecked)
        }

        rgWirelessMode.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                R.id.rbModeSoftAp -> WirelessMode.SOFTAP_ONLY
                R.id.rbModeP2p -> WirelessMode.P2P_ONLY
                else -> WirelessMode.SOFTAP_AND_P2P
            }
            app.carLinkManager.updateWirelessConfig(mode = mode)
        }

        rgChannel24g.setOnCheckedChangeListener { _, checkedId ->
            val ch = when (checkedId) {
                R.id.rbCh1 -> 1
                R.id.rbCh6 -> 6
                R.id.rbCh11 -> 11
                else -> 149
            }
            app.carLinkManager.updateWirelessConfig(channel = ch)
            tvWirelessBandBadge.text = app.carLinkManager.currentBandLabel()
        }

        rgPrimaryFps.setOnCheckedChangeListener { _, checkedId ->
            val nextFps = if (checkedId == R.id.rbFps30) 30 else 60
            if (app.prefs.fps != nextFps) {
                app.prefs.fps = nextFps
                app.carLinkManager.appendLog("主屏投屏帧率已切换 -> ${nextFps} FPS（重连生效）")
                Toast.makeText(this, "主屏帧率已设为 ${nextFps} FPS（下次重连生效）", Toast.LENGTH_SHORT).show()
            }
        }

        rgClusterMode.setOnCheckedChangeListener { _, checkedId ->
            val mode = if (checkedId == R.id.rbClusterCard) {
                ClusterMapMode.NAVI_CARD
            } else {
                ClusterMapMode.VIDEO_MAP
            }
            app.clusterController.setMode(mode)
        }

        rgVivoDesktopMode.setOnCheckedChangeListener { _, checkedId ->
            val mode = if (checkedId == R.id.rbVivoFusionMap) {
                VivoDesktopMode.FUSION_APPS_CLUSTER_MAP
            } else {
                VivoDesktopMode.CAR_LAUNCHER_NAVI_CARD
            }
            val applied = app.carLinkManager.setVivoDesktopMode(mode)
            if (!applied && mode == VivoDesktopMode.FUSION_APPS_CLUSTER_MAP) {
                findViewById<RadioButton>(R.id.rbVivoLauncherCard).isChecked = true
                Toast.makeText(this, "当前 1.x 协议手机仅支持方案 2，不支持切换到方案 3", Toast.LENGTH_SHORT).show()
            }
            updateModeSummaryText()
            if (mode == VivoDesktopMode.CAR_LAUNCHER_NAVI_CARD || !applied) {
                findViewById<RadioButton>(R.id.rbClusterCard).isChecked = true
            } else {
                findViewById<RadioButton>(R.id.rbClusterVideo).isChecked = true
            }
        }

        swAutoMapCluster.setOnCheckedChangeListener { _, isChecked ->
            app.prefs.autoRouteMapToCluster = isChecked
        }

        swAmapCompat.setOnCheckedChangeListener { _, isChecked ->
            app.prefs.sendAmapFirstFrameCompat = isChecked
        }

        swParallelCarWith.setOnCheckedChangeListener { _, enabled ->
            app.carLinkManager.setParallelCarWith(enabled)
        }
        swCompat10.setOnCheckedChangeListener { _, isChecked ->
            app.carLinkManager.setProtocolCompat10(isChecked)
        }

        swAutoStartOnBoot.setOnCheckedChangeListener { _, isChecked ->
            app.prefs.autoStartOnBoot = isChecked
            app.carLinkManager.appendLog("开机自启设置已更新 -> $isChecked")
        }

        sbClusterZoom.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val zoom = progress + 80
                    tvClusterZoomVal.text = "$zoom%"
                    app.clusterController.updateClusterViewport(zoomPercent = zoom)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        sbClusterOffsetX.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val x = progress - 450
                    tvClusterOffsetXVal.text = "$x px"
                    app.clusterController.updateClusterViewport(offsetX = x)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        sbClusterOffsetY.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val y = progress - 300
                    tvClusterOffsetYVal.text = "$y px"
                    app.clusterController.updateClusterViewport(offsetY = y)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        swClusterVignette.setOnCheckedChangeListener { _, isChecked ->
            app.clusterController.updateClusterViewport(vignetteEnabled = isChecked)
        }

        btnResetClusterViewport.setOnClickListener {
            app.clusterController.resetClusterViewport()
            syncClusterSlidersWithPrefs()
            Toast.makeText(this, "副屏校准已恢复默认", Toast.LENGTH_SHORT).show()
        }

        btnToggleCluster.setOnClickListener {
            if (app.clusterController.isProjectionActive()) {
                app.clusterController.disableClusterProjection()
            } else {
                app.clusterController.enableClusterProjection("设置页手动触发")
            }
        }

        btnResetDim.setOnClickListener {
            app.clusterController.resetDimLock()
            Toast.makeText(this, "已发送强制退出仪表投屏指令", Toast.LENGTH_SHORT).show()
        }

        btnTestNavi.setOnClickListener {
            app.carLinkManager.injectDemoNavigationForTest()
            if (!app.clusterController.isProjectionActive()) {
                app.clusterController.enableClusterProjection("模拟导航测试")
            }
        }
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_PHONE_STATE,
        )
        if (android.os.Build.VERSION.SDK_INT <= 28) {
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 1001)
        }
    }

    private fun buildClusterThemeGrid() {
        clusterThemeGrid.removeAllViews()
        themeChipViews.clear()
        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density + 0.5f).toInt()

        val themes = ClusterTheme.values()
        val cols = 3
        val rows = (themes.size + cols - 1) / cols
        for (r in 0 until rows) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            for (c in 0 until cols) {
                val idx = r * cols + c
                if (idx >= themes.size) {
                    row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
                    continue
                }
                val theme = themes[idx]
                val chip = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(9), dp(10), dp(9))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        app.clusterController.setTheme(theme)
                        refreshClusterThemeSelection(theme)
                    }
                }
                val dot = View(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(theme.accentColor)
                    }
                }
                val tv = TextView(this).apply {
                    text = theme.label
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.oem_text_main))
                    textSize = 12f
                    maxLines = 1
                }
                chip.addView(dot, LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(8) })
                chip.addView(tv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                themeChipViews[theme] = chip

                val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (c > 0) marginStart = dp(8)
                }
                row.addView(chip, lp)
            }
            val rowLp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                if (r > 0) topMargin = dp(8)
            }
            clusterThemeGrid.addView(row, rowLp)
        }
    }

    private fun refreshClusterThemeSelection(selected: ClusterTheme) {
        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density + 0.5f).toInt()
        val normalStroke = Color.argb(65, 148, 163, 184)
        val normalBg = Color.argb(26, 148, 163, 184)
        for ((theme, chip) in themeChipViews) {
            val active = theme == selected
            val accent = theme.accentColor
            chip.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                if (active) {
                    setColor(Color.argb(48, Color.red(accent), Color.green(accent), Color.blue(accent)))
                    setStroke(dp(2), accent)
                } else {
                    setColor(normalBg)
                    setStroke(dp(1), normalStroke)
                }
            }
            val tv = chip.getChildAt(1) as? TextView
            tv?.setTypeface(null, if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }
    }

    private fun scrollLogsToBottom() {
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun exportDiagnostics() {
        if (!btnExportDiag.isEnabled) return
        btnExportDiag.isEnabled = false
        btnExportDiag.text = "导出中…"
        Toast.makeText(this, "正在收集诊断信息…", Toast.LENGTH_SHORT).show()
        val appCtx = applicationContext
        Thread({
            val result = DiagnosticExporter.export(appCtx, app.carLinkManager, app.prefs)
            runOnUiThread {
                btnExportDiag.isEnabled = true
                btnExportDiag.text = "导出诊断包"
                if (result.path != null) {
                    app.carLinkManager.appendLog("诊断包已导出: ${result.path}")
                    Toast.makeText(this, "诊断包已导出：${result.path}", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, "导出失败：${result.error}", Toast.LENGTH_LONG).show()
                }
            }
        }, "DiagExport").start()
    }

    companion object {
        private const val KEY_SETTINGS_OPEN = "settings_open"
        private const val KEY_SETTINGS_TAB = "settings_tab"
    }
}
