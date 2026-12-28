package com.lynkco.carlink.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import com.lynkco.carlink.carlink.NaviSnapshot
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextClock
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.lynkco.carlink.LynkcoCarLinkApp
import com.lynkco.carlink.carlink.CarLinkManager
import com.lynkco.carlink.carlink.CarLinkState
import com.lynkco.carlink.carlink.VideoTarget
import com.lynkco.carlink.config.ClusterMapMode
import com.lynkco.carlink.config.VivoDesktopMode
import com.lynkco.carlink.ipc.FusionAppsProvider
import com.lynkco.carlink.protocol.IccoaProto
import com.lynkco.carlink.service.CarLinkForegroundService

/**
 * Full-screen center-display projection Activity with UIBC touch forwarding,
 * one-tap cluster map toggle, and a live floating cluster viewport tuner (zoom / pan X / pan Y / vignette).
 */
class ProjectionActivity : AppCompatActivity(), CarLinkManager.Listener {

    private lateinit var rootContainer: FrameLayout
    private lateinit var splitContainer: LinearLayout
    private lateinit var videoStage: FrameLayout
    private lateinit var phoneFrame: FrameLayout
    private lateinit var textureView: TextureView
    private var activeCenterSurface: Surface? = null
    private lateinit var vivoSideHome: LinearLayout
    private lateinit var sideHomeGrid: GridLayout
    private lateinit var tvSideAppsCount: TextView
    private lateinit var tvSideNaviTitle: TextView
    private lateinit var tvSideNaviSub: TextView
    private lateinit var btnSideCluster: Button
    private lateinit var btnSideOpenMap: Button
    private lateinit var btnSideMirrorToggle: Button
    private lateinit var btnPhoneMirrorToggle: Button

    private var appliedPortraitSplit: Boolean? = null
    private var appliedMirrorExpanded: Boolean = false
    private var phoneMirrorExpanded: Boolean = false // Default: pure fusion apps desktop, mirror hidden
    private var appliedVideoRotation: Int = 0
    private var appliedVideoW: Int = 0
    private var appliedVideoH: Int = 0
    private var mirrorRotationOffsetDeg: Int = 0 // 0 (upright), -90, +90, 180 user fine-tune

    private lateinit var tvOverlayHint: TextView
    private lateinit var btnVivoModeSwitch: Button
    private lateinit var btnFusionDrawer: Button
    private lateinit var btnClusterToggle: Button

    private val dimHandler = Handler(Looper.getMainLooper())
    private var dimRunnable: Runnable? = null
    private lateinit var floatingBubble: View
    private lateinit var floatingMenuCard: View
    private lateinit var floatingMenuBackdrop: View

    private fun scheduleDim() {
        cancelDim()
        dimRunnable = Runnable {
            if (::floatingMenuCard.isInitialized && floatingMenuCard.visibility != View.VISIBLE && ::floatingBubble.isInitialized) {
                floatingBubble.animate().alpha(0.35f).setDuration(400).start()
            }
        }
        dimHandler.postDelayed(dimRunnable!!, 4000L)
    }

    private fun cancelDim() {
        dimRunnable?.let { dimHandler.removeCallbacks(it) }
        dimRunnable = null
        if (::floatingBubble.isInitialized) {
            floatingBubble.animate().alpha(1.0f).setDuration(150).start()
        }
    }

    private fun openFloatingMenu() {
        cancelDim()
        floatingMenuBackdrop.visibility = View.VISIBLE
        floatingMenuCard.apply {
            visibility = View.VISIBLE
            alpha = 0f
            scaleX = 0.85f
            scaleY = 0.85f
            animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(180)
                .start()
        }
    }

    private fun closeFloatingMenu() {
        if (::floatingMenuCard.isInitialized && floatingMenuCard.visibility == View.VISIBLE) {
            floatingMenuCard.animate()
                .alpha(0f)
                .scaleX(0.85f)
                .scaleY(0.85f)
                .setDuration(150)
                .withEndAction {
                    floatingMenuCard.visibility = View.GONE
                    floatingMenuBackdrop.visibility = View.GONE
                }
                .start()
        } else {
            if (::floatingMenuCard.isInitialized) floatingMenuCard.visibility = View.GONE
            if (::floatingMenuBackdrop.isInitialized) floatingMenuBackdrop.visibility = View.GONE
        }
        scheduleDim()
    }

    private fun toggleFloatingMenu() {
        if (::floatingMenuCard.isInitialized && floatingMenuCard.visibility == View.VISIBLE) {
            closeFloatingMenu()
        } else {
            openFloatingMenu()
        }
    }
    private lateinit var tunePanel: LinearLayout
    private lateinit var fusionDrawer: LinearLayout
    private lateinit var fusionGrid: GridLayout
    private var autoOpenedFusionForMode = false

    private val app by lazy { LynkcoCarLinkApp.app }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        CarLinkForegroundService.start(this)
        app.carLinkManager.ensureStarted()

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        rootContainer = root

        splitContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#0A0F1A"))
        }

        videoStage = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        phoneFrame = FrameLayout(this)

        textureView = TextureView(this).apply {
            isOpaque = true
            addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
                if ((r - l) != (or - ol) || (b - t) != (ob - ot)) {
                    applyVideoTransform()
                }
            }
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                    app.carLinkManager.appendLog("Projection textureAvailable ${width}x${height}")
                    activeCenterSurface?.release()
                    val surface = Surface(surfaceTexture)
                    activeCenterSurface = surface
                    app.carLinkManager.attachCenterSurface(
                        surface,
                        width.coerceAtLeast(360),
                        height.coerceAtLeast(360),
                    )
                    applyVideoTransform()
                }

                override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                    app.carLinkManager.appendLog("Projection textureSizeChanged ${width}x${height}")
                    val surface = activeCenterSurface
                    if (surface != null && surface.isValid && width > 0 && height > 0) {
                        app.carLinkManager.rebindCenterSurfaceSize(
                            surface,
                            width.coerceAtLeast(360),
                            height.coerceAtLeast(360),
                        )
                    }
                    applyVideoTransform()
                }

                override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                    app.carLinkManager.appendLog("Projection textureDestroyed")
                    app.carLinkManager.attachCenterSurface(null, 0, 0)
                    activeCenterSurface?.release()
                    activeCenterSurface = null
                    return true
                }

                override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {}
            }
            setOnTouchListener { v, event ->
                app.carLinkManager.sendTouchEvent(event, v.width, v.height)
                true
            }
        }
        phoneFrame.addView(
            textureView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        videoStage.addView(
            phoneFrame,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            ),
        )
        splitContainer.addView(
            videoStage,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        vivoSideHome = buildVivoSideHome()
        vivoSideHome.visibility = View.GONE
        splitContainer.addView(
            vivoSideHome,
            LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.MATCH_PARENT,
                1f,
            ),
        )

        root.addView(
            splitContainer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        root.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val sizeChanged = (right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop)
            val split = appliedPortraitSplit
            if (sizeChanged && split != null) {
                root.post {
                    val cur = appliedPortraitSplit ?: return@post
                    updatePortraitSplitLayout(
                        isPortraitSplit = cur,
                        rotation = appliedVideoRotation,
                        rawW = appliedVideoW,
                        rawH = appliedVideoH,
                    )
                }
            }
        }

        tvOverlayHint = TextView(this).apply {
            text = "等待手机投屏画面…"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 20f
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#990A0F18"))
            setPadding(36, 18, 36, 18)
        }
        root.addView(
            tvOverlayHint,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )

        // Floating live cluster viewport tuning panel (zoom + X/Y pan + vignette)
        tunePanel = buildClusterTunePanel()
        tunePanel.visibility = View.GONE
        root.addView(
            tunePanel,
            FrameLayout.LayoutParams(
                520,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END,
            ).apply {
                bottomMargin = 112
                rightMargin = 24
            },
        )

        // Scheme 3 Fusion App Drawer (real phone app PNG icons, hidden in Scheme 2 and Xiaomi)
        fusionDrawer = buildFusionDrawer()
        fusionDrawer.visibility = View.GONE
        root.addView(
            fusionDrawer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ).apply {
                leftMargin = 80
                rightMargin = 80
                topMargin = 56
                bottomMargin = 116
            },
        )

        // Option 3: Draggable edge-snapping floating bubble + collapsible floating menu card
        fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

        val menuBackdrop = View(this).apply {
            visibility = View.GONE
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { closeFloatingMenu() }
        }
        floatingMenuBackdrop = menuBackdrop
        root.addView(
            menuBackdrop,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        val menuCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = androidx.core.content.ContextCompat.getDrawable(this@ProjectionActivity, com.lynkco.carlink.R.drawable.bg_oem_dock)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            visibility = View.GONE
            elevation = dp(10).toFloat()
        }
        floatingMenuCard = menuCard

        fun stylePillButton(btn: Button, isPrimary: Boolean = false) {
            btn.background = androidx.core.content.ContextCompat.getDrawable(
                this@ProjectionActivity,
                if (isPrimary) com.lynkco.carlink.R.drawable.bg_oem_btn_primary else com.lynkco.carlink.R.drawable.bg_oem_btn_secondary,
            )
            btn.setTextColor(
                androidx.core.content.ContextCompat.getColor(
                    this@ProjectionActivity,
                    if (isPrimary) com.lynkco.carlink.R.color.oem_accent_on else com.lynkco.carlink.R.color.oem_text_main,
                ),
            )
            btn.textSize = 12f
            btn.isAllCaps = false
            btn.setPadding(dp(12), 0, dp(12), 0)
        }

        val btnParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            dp(38),
        ).apply {
            marginEnd = dp(6)
        }

        val isScheme3 = app.prefs.vivoDesktopMode == VivoDesktopMode.FUSION_APPS_CLUSTER_MAP
        val isDualStream = app.carLinkManager.isDualStreamSession()
        val canUseFusionApps = isDualStream || app.carLinkManager.supportsCenterFusionApps()
        val showFusionUi = (isDualStream && isScheme3) || (!isDualStream && canUseFusionApps)

        btnVivoModeSwitch = Button(this).apply {
            text = if (isScheme3) "切方案2" else "切方案3"
            visibility = if (isDualStream) View.VISIBLE else View.GONE
            stylePillButton(this)
            layoutParams = btnParams
            setOnClickListener {
                val next = if (app.prefs.vivoDesktopMode == VivoDesktopMode.CAR_LAUNCHER_NAVI_CARD) {
                    VivoDesktopMode.FUSION_APPS_CLUSTER_MAP
                } else {
                    VivoDesktopMode.CAR_LAUNCHER_NAVI_CARD
                }
                if (next == VivoDesktopMode.CAR_LAUNCHER_NAVI_CARD) {
                    fusionDrawer.visibility = View.GONE
                    autoOpenedFusionForMode = false
                } else {
                    tunePanel.visibility = View.GONE
                    fusionDrawer.visibility = View.VISIBLE
                    autoOpenedFusionForMode = true
                }
                app.carLinkManager.setVivoDesktopMode(next)
                btnVivoModeSwitch.text = if (next == VivoDesktopMode.FUSION_APPS_CLUSTER_MAP) "切方案2" else "切方案3"
                btnFusionDrawer.visibility = if (next == VivoDesktopMode.FUSION_APPS_CLUSTER_MAP) View.VISIBLE else View.GONE
                closeFloatingMenu()
            }
        }
        btnFusionDrawer = Button(this).apply {
            text = "融合应用"
            visibility = if (showFusionUi) View.VISIBLE else View.GONE
            stylePillButton(this)
            layoutParams = btnParams
            setOnClickListener {
                tunePanel.visibility = View.GONE
                fusionDrawer.visibility = if (fusionDrawer.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                closeFloatingMenu()
            }
        }
        btnClusterToggle = Button(this).apply {
            text = "地图投仪表"
            stylePillButton(this)
            layoutParams = btnParams
            setOnClickListener {
                if (app.clusterController.isProjectionActive()) {
                    app.clusterController.disableClusterProjection()
                } else {
                    val mode = if (app.prefs.vivoDesktopMode == VivoDesktopMode.CAR_LAUNCHER_NAVI_CARD) {
                        ClusterMapMode.NAVI_CARD
                    } else {
                        ClusterMapMode.VIDEO_MAP
                    }
                    app.clusterController.setMode(mode)
                    app.clusterController.enableClusterProjection("投屏页一键切仪表")
                }
                closeFloatingMenu()
            }
        }
        btnPhoneMirrorToggle = Button(this).apply {
            text = "手机镜像"
            stylePillButton(this)
            layoutParams = btnParams
            setOnClickListener {
                togglePhoneMirror()
                closeFloatingMenu()
            }
        }
        val btnTune = Button(this).apply {
            text = "调副屏"
            stylePillButton(this)
            layoutParams = btnParams
            setOnClickListener {
                fusionDrawer.visibility = View.GONE
                tunePanel.visibility = if (tunePanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                closeFloatingMenu()
            }
        }
        val btnJoviHome = Button(this).apply {
            text = "车载桌面"
            stylePillButton(this)
            layoutParams = btnParams
            setOnClickListener {
                fusionDrawer.visibility = View.GONE
                tunePanel.visibility = View.GONE
                app.carLinkManager.setVivoDesktopMode(VivoDesktopMode.CAR_LAUNCHER_NAVI_CARD)
                btnVivoModeSwitch.text = "切方案3"
                btnFusionDrawer.visibility = View.GONE
                closeFloatingMenu()
            }
        }
        val btnDestination = Button(this).apply {
            text = "发送目的地"
            stylePillButton(this)
            layoutParams = btnParams
            setOnClickListener {
                closeFloatingMenu()
                showDestinationDialog()
            }
        }
        val btnExit = Button(this).apply {
            text = "退出"
            stylePillButton(this)
            layoutParams = btnParams
            setOnClickListener { finish() }
        }
        val btnCloseMenu = Button(this).apply {
            text = "✕"
            stylePillButton(this)
            layoutParams = LinearLayout.LayoutParams(
                dp(38),
                dp(38),
            )
            setOnClickListener { closeFloatingMenu() }
        }

        menuCard.addView(btnVivoModeSwitch)
        menuCard.addView(btnJoviHome)
        menuCard.addView(btnFusionDrawer)
        menuCard.addView(btnPhoneMirrorToggle)
        menuCard.addView(btnClusterToggle)
        menuCard.addView(btnTune)
        menuCard.addView(btnDestination)
        menuCard.addView(btnExit)
        menuCard.addView(btnCloseMenu)

        root.addView(
            menuCard,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END,
            ).apply {
                bottomMargin = dp(20)
                rightMargin = dp(20)
            },
        )

        // Draggable floating capsule/bubble
        val bubble = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#E6131A24"))
                setStroke(dp(2), Color.parseColor("#00E5FF"))
            }
            elevation = dp(12).toFloat()
            alpha = 0f
        }
        val tvBubble = TextView(this).apply {
            text = "CL"
            setTextColor(Color.parseColor("#00E5FF"))
            textSize = 14f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        bubble.addView(
            tvBubble,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            ),
        )
        floatingBubble = bubble

        var touchDownX = 0f
        var touchDownY = 0f
        var initialX = 0f
        var initialY = 0f
        var isDragging = false
        val touchSlop = dp(6)

        bubble.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    touchDownX = event.rawX
                    touchDownY = event.rawY
                    initialX = v.x
                    initialY = v.y
                    isDragging = false
                    cancelDim()
                    v.animate().alpha(1.0f).scaleX(1.08f).scaleY(1.08f).setDuration(100).start()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchDownX
                    val dy = event.rawY - touchDownY
                    if (!isDragging && Math.hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                        isDragging = true
                        closeFloatingMenu()
                    }
                    if (isDragging) {
                        val newX = (initialX + dx).coerceIn(dp(8).toFloat(), (root.width - v.width - dp(8)).toFloat())
                        val newY = (initialY + dy).coerceIn(dp(20).toFloat(), (root.height - v.height - dp(20)).toFloat())
                        v.x = newX
                        v.y = newY
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1.0f).scaleY(1.0f).setDuration(120).start()
                    if (!isDragging && event.action == MotionEvent.ACTION_UP) {
                        toggleFloatingMenu()
                    } else if (isDragging) {
                        val snapLeft = dp(12).toFloat()
                        val snapRight = (root.width - v.width - dp(12)).toFloat()
                        val targetX = if (v.x + v.width / 2 < root.width / 2) snapLeft else snapRight
                        v.animate().x(targetX).setDuration(220).start()
                    }
                    scheduleDim()
                    true
                }
                else -> false
            }
        }

        root.addView(
            bubble,
            FrameLayout.LayoutParams(
                dp(46),
                dp(46),
            ),
        )

        root.post {
            bubble.x = (root.width - dp(46) - dp(12)).toFloat().coerceAtLeast(0f)
            bubble.y = (root.height * 0.60f).coerceAtLeast(0f)
            bubble.animate().alpha(1.0f).setDuration(200).start()
            scheduleDim()
        }

        setContentView(root)
        ImmersiveHelper.apply(this, app.prefs.immersiveFullscreen)
        handleExternalLaunchIntent(intent)
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (event.repeatCount == 0 && app.carLinkManager.handlePhoneKey(keyCode)) return true
        return super.onKeyDown(keyCode, event)
    }

    private fun showDestinationDialog() {
        val margin = (24 * resources.displayMetrics.density).toInt()
        val fields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(margin, 0, margin, 0)
        }
        val name = android.widget.EditText(this).apply { hint = "目的地名称" }
        val coordinates = android.widget.EditText(this).apply {
            hint = "纬度, 经度"
            setSingleLine(true)
        }
        fields.addView(name)
        fields.addView(coordinates)
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("发送导航目的地")
            .setView(fields)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("发送", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val parts = coordinates.text.toString().trim().split(',', '，')
                val latitude = parts.getOrNull(0)?.trim()?.toDoubleOrNull()
                val longitude = parts.getOrNull(1)?.trim()?.toDoubleOrNull()
                if (parts.size != 2 || latitude == null || longitude == null ||
                    latitude !in -90.0..90.0 || longitude !in -180.0..180.0
                ) {
                    coordinates.error = "请输入有效的纬度和经度"
                    return@setOnClickListener
                }
                if (app.carLinkManager.sendNavigationDestination(name.text.toString().trim(), "", latitude, longitude)) {
                    dialog.dismiss()
                } else {
                    android.widget.Toast.makeText(this, "手机连接未就绪", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
        dialog.show()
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
        handleExternalLaunchIntent(intent)
    }

    private fun handleExternalLaunchIntent(launchIntent: Intent?) {
        if (launchIntent?.action != FusionAppsProvider.ACTION_LAUNCH_FUSION_APP) return
        val appId = launchIntent.getIntExtra(FusionAppsProvider.EXTRA_APP_ID, -1)
        val pkg = launchIntent.getStringExtra(FusionAppsProvider.EXTRA_PACKAGE_NAME).orEmpty()
        val label = launchIntent.getStringExtra(FusionAppsProvider.EXTRA_LABEL).orEmpty()
        if (appId <= 0 && pkg.isBlank()) return
        // Suppress auto-opening the internal drawer because the user already picked an app on the OEM desktop
        autoOpenedFusionForMode = true
        fusionDrawer.visibility = View.GONE
        val ok = app.carLinkManager.launchExternalFusionApp(appId, pkg, label)
        if (!ok) {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
        }
    }

    private fun buildClusterTunePanel(): LinearLayout {
        val prefs = app.prefs
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 20, 24, 20)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 24f
                setColor(Color.parseColor("#E60B121E"))
                setStroke(2, Color.parseColor("#6638BDF8"))
            }
        }

        val title = TextView(this).apply {
            text = "仪表副屏显示区域调节（实时生效）"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 15f
        }
        panel.addView(title)

        // 1. Zoom: 80% .. 220% (progress 0..140 -> +80)
        val tvZoom = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            text = "缩放倍率：${prefs.clusterZoomPercent}%"
        }
        val sbZoom = SeekBar(this).apply {
            max = 140
            progress = (prefs.clusterZoomPercent - 80).coerceIn(0, 140)
        }
        panel.addView(tvZoom, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = 12 })
        panel.addView(sbZoom)

        // 2. Offset X: -450 .. +450 (progress 0..900 -> -450)
        val tvX = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            text = "水平位置 X：${prefs.clusterOffsetX} px"
        }
        val sbX = SeekBar(this).apply {
            max = 900
            progress = (prefs.clusterOffsetX + 450).coerceIn(0, 900)
        }
        panel.addView(tvX, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = 8 })
        panel.addView(sbX)

        // 3. Offset Y: -300 .. +300 (progress 0..600 -> -300)
        val tvY = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            text = "垂直位置 Y：${prefs.clusterOffsetY} px"
        }
        val sbY = SeekBar(this).apply {
            max = 600
            progress = (prefs.clusterOffsetY + 300).coerceIn(0, 600)
        }
        panel.addView(tvY, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = 8 })
        panel.addView(sbY)

        // 4. Vignette toggle + Reset + Close row
        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val swVignette = Switch(this).apply {
            text = "左右暗角 "
            setTextColor(Color.parseColor("#CBD5E1"))
            isChecked = prefs.clusterVignetteEnabled
        }
        val btnReset = Button(this).apply {
            text = "重置"
        }
        val btnHide = Button(this).apply {
            text = "收起"
            setOnClickListener { panel.visibility = View.GONE }
        }
        bottomRow.addView(swVignette)
        bottomRow.addView(btnReset)
        bottomRow.addView(btnHide)
        panel.addView(bottomRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = 10 })

        fun pushViewport() {
            val z = sbZoom.progress + 80
            val x = sbX.progress - 450
            val y = sbY.progress - 300
            val vig = swVignette.isChecked
            tvZoom.text = "缩放倍率：$z%"
            tvX.text = "水平位置 X：$x px"
            tvY.text = "垂直位置 Y：$y px"
            app.clusterController.updateClusterViewport(z, x, y, vig)
        }

        val listener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) pushViewport()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        }
        sbZoom.setOnSeekBarChangeListener(listener)
        sbX.setOnSeekBarChangeListener(listener)
        sbY.setOnSeekBarChangeListener(listener)
        swVignette.setOnCheckedChangeListener { _, _ -> pushViewport() }
        btnReset.setOnClickListener {
            app.clusterController.resetClusterViewport()
            sbZoom.progress = (prefs.clusterZoomPercent - 80).coerceIn(0, 140)
            sbX.progress = (prefs.clusterOffsetX + 450).coerceIn(0, 900)
            sbY.progress = (prefs.clusterOffsetY + 300).coerceIn(0, 600)
            swVignette.isChecked = prefs.clusterVignetteEnabled
            tvZoom.text = "缩放倍率：${prefs.clusterZoomPercent}%"
            tvX.text = "水平位置 X：${prefs.clusterOffsetX} px"
            tvY.text = "垂直位置 Y：${prefs.clusterOffsetY} px"
        }

        return panel
    }

    private fun dpInt(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildVivoSideHome(): LinearLayout {
        val side = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpInt(24), dpInt(22), dpInt(28), dpInt(22))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(
                    Color.parseColor("#0D1524"),
                    Color.parseColor("#0A101D"),
                    Color.parseColor("#111B2E"),
                ),
            )
        }

        // Top hero bar: live clock + date + vivo badge + quick actions
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val clockCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val clockTime = TextClock(this).apply {
            format24Hour = "HH:mm"
            format12Hour = "HH:mm"
            setTextColor(Color.WHITE)
            textSize = 46f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            includeFontPadding = false
        }
        val dateRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val clockDate = TextClock(this).apply {
            format24Hour = "M月d日 EEEE"
            format12Hour = "M月d日 EEEE"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 15f
        }
        val tvBadge = TextView(this).apply {
            text = "vivo 融合小屏主页"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 12f
            setPadding(dpInt(10), dpInt(3), dpInt(10), dpInt(3))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpInt(10).toFloat()
                setColor(Color.parseColor("#1A38BDF8"))
                setStroke(1, Color.parseColor("#5538BDF8"))
            }
        }
        dateRow.addView(clockDate)
        dateRow.addView(
            tvBadge,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dpInt(12) },
        )
        clockCol.addView(clockTime)
        clockCol.addView(
            dateRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dpInt(4) },
        )
        topRow.addView(clockCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        fun styleSideBtn(btn: Button, primary: Boolean = false) {
            btn.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpInt(18).toFloat()
                setColor(Color.parseColor(if (primary) "#0EA5E9" else "#1E293B"))
                if (!primary) setStroke(1, Color.parseColor("#334155"))
            }
            btn.setTextColor(Color.WHITE)
            btn.textSize = 13f
            btn.isAllCaps = false
            btn.setPadding(dpInt(16), 0, dpInt(16), 0)
        }

        val btnRotateMirror = Button(this).apply {
            text = "旋转90°"
            styleSideBtn(this)
            setOnClickListener {
                mirrorRotationOffsetDeg = when (mirrorRotationOffsetDeg) {
                    0 -> -90
                    -90 -> 90
                    90 -> 180
                    else -> 0
                }
                applyVideoTransform()
            }
        }
        val btnToScheme2 = Button(this).apply {
            text = "Jovi全屏桌面"
            styleSideBtn(this)
            setOnClickListener {
                fusionDrawer.visibility = View.GONE
                tunePanel.visibility = View.GONE
                app.carLinkManager.setVivoDesktopMode(VivoDesktopMode.CAR_LAUNCHER_NAVI_CARD)
                btnVivoModeSwitch.text = "切方案3"
                btnFusionDrawer.visibility = View.GONE
            }
        }
        btnSideCluster = Button(this).apply {
            text = "仪表高德"
            styleSideBtn(this)
            setOnClickListener {
                if (app.clusterController.isProjectionActive()) {
                    app.clusterController.disableClusterProjection()
                } else {
                    app.clusterController.setMode(ClusterMapMode.VIDEO_MAP)
                    app.clusterController.enableClusterProjection("小屏主页一键投仪表")
                }
            }
        }
        topRow.addView(
            btnRotateMirror,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dpInt(40)).apply {
                marginEnd = dpInt(10)
            },
        )
        topRow.addView(
            btnToScheme2,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dpInt(40)).apply {
                marginEnd = dpInt(10)
            },
        )
        topRow.addView(
            btnSideCluster,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dpInt(40)),
        )
        side.addView(topRow)

        // Navigation / Live status card
        val naviCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpInt(20), dpInt(14), dpInt(20), dpInt(14))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpInt(18).toFloat()
                setColor(Color.parseColor("#162033"))
                setStroke(1, Color.parseColor("#3338BDF8"))
            }
        }
        val naviTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        tvSideNaviTitle = TextView(this).apply {
            text = "手机镜像已连接"
            setTextColor(Color.WHITE)
            textSize = 16f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        tvSideNaviSub = TextView(this).apply {
            text = "左侧竖屏可直触操作手机，点击下方图标切换融合应用"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 13f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        naviTextCol.addView(tvSideNaviTitle)
        naviTextCol.addView(
            tvSideNaviSub,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dpInt(4) },
        )
        btnSideOpenMap = Button(this).apply {
            text = "打开高德"
            styleSideBtn(this, primary = true)
            setOnClickListener {
                val mapApp = app.carLinkManager.fusionApps.firstOrNull {
                    it.label.contains("高德") || it.packageName == "com.autonavi.minimap" || it.category == 0
                }
                if (mapApp != null) {
                    phoneMirrorExpanded = false
                    updateMirrorToggleLabels()
                    app.carLinkManager.invokeFusionApp(mapApp)
                }
            }
        }
        naviCard.addView(naviTextCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        naviCard.addView(
            btnSideOpenMap,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dpInt(38)).apply {
                marginStart = dpInt(12)
            },
        )
        side.addView(
            naviCard,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dpInt(16) },
        )

        // Fusion apps card
        val appsCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpInt(18), dpInt(14), dpInt(18), dpInt(12))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpInt(20).toFloat()
                setColor(Color.parseColor("#111928"))
                setStroke(1, Color.parseColor("#22FFFFFF"))
            }
        }
        val appsHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tvAppsTitle = TextView(this).apply {
            text = "融合应用"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 15f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        tvSideAppsCount = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#64748B"))
            textSize = 13f
        }
        btnSideMirrorToggle = Button(this).apply {
            text = "手机镜像"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 13f
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpInt(12).toFloat()
                setColor(Color.parseColor("#1E293B"))
                setStroke(1, Color.parseColor("#334155"))
            }
            setPadding(dpInt(14), 0, dpInt(14), 0)
            setOnClickListener { togglePhoneMirror() }
        }
        appsHeader.addView(tvAppsTitle, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        appsHeader.addView(
            tvSideAppsCount,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dpInt(12)
            },
        )
        appsHeader.addView(
            btnSideMirrorToggle,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dpInt(34)),
        )
        appsCard.addView(appsHeader)

        sideHomeGrid = GridLayout(this).apply {
            columnCount = 5
            setPadding(0, dpInt(10), 0, dpInt(6))
        }
        val sideScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(sideHomeGrid)
        }
        appsCard.addView(
            sideScroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dpInt(4)
            },
        )
        side.addView(
            appsCard,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dpInt(14)
            },
        )
        return side
    }

    private fun togglePhoneMirror() {
        phoneMirrorExpanded = !phoneMirrorExpanded
        updateMirrorToggleLabels()
        val curSplit = appliedPortraitSplit ?: true
        updatePortraitSplitLayout(
            isPortraitSplit = curSplit,
            rotation = appliedVideoRotation,
            rawW = appliedVideoW,
            rawH = appliedVideoH,
        )
    }

    private fun updateMirrorToggleLabels() {
        val label = if (phoneMirrorExpanded) "隐藏镜像" else "手机镜像"
        if (::btnSideMirrorToggle.isInitialized) btnSideMirrorToggle.text = label
        if (::btnPhoneMirrorToggle.isInitialized) btnPhoneMirrorToggle.text = label
    }

    private fun updatePortraitSplitLayout(isPortraitSplit: Boolean, rotation: Int, rawW: Int, rawH: Int) {
        appliedPortraitSplit = isPortraitSplit
        appliedMirrorExpanded = phoneMirrorExpanded
        appliedVideoRotation = rotation
        appliedVideoW = rawW
        appliedVideoH = rawH

        val rootW = rootContainer.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val rootH = rootContainer.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels

        if (!isPortraitSplit) {
            videoStage.visibility = View.VISIBLE
            vivoSideHome.visibility = View.GONE
            videoStage.setBackgroundColor(Color.BLACK)
            videoStage.setPadding(0, 0, 0, 0)
            videoStage.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT,
            )
            phoneFrame.background = null
            phoneFrame.setPadding(0, 0, 0, 0)

            // Preserve exact 1:1 aspect ratio so 1920x1080 is never squished vertically into 1920x904.
            // Ignore stale portrait-mirror dimensions (e.g. 1080x476) while transitioning back to landscape.
            val useRaw = rawW >= 1280 && rawH >= 640
            val srcW = if (useRaw) rawW else 1920
            val srcH = if (useRaw) rawH else 1080
            val videoAspect = srcW.toFloat() / srcH.toFloat()
            val containerAspect = rootW.toFloat() / rootH.toFloat().coerceAtLeast(1f)
            val fitW: Int
            val fitH: Int
            if (containerAspect > videoAspect) {
                fitH = rootH
                fitW = (rootH * videoAspect).toInt().coerceIn(1, rootW)
            } else {
                fitW = rootW
                fitH = (rootW / videoAspect).toInt().coerceIn(1, rootH)
            }

            phoneFrame.layoutParams = FrameLayout.LayoutParams(
                fitW,
                fitH,
                Gravity.CENTER,
            )
            textureView.clipToOutline = false
            textureView.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        } else if (!phoneMirrorExpanded) {
            // Pure Fusion Apps desktop: hide phone mirror by default until user taps "手机镜像"
            videoStage.visibility = View.GONE
            vivoSideHome.visibility = View.VISIBLE
            vivoSideHome.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT,
            )
            if (::sideHomeGrid.isInitialized) {
                sideHomeGrid.columnCount = 7
            }
            updateMirrorToggleLabels()
        } else {
            videoStage.visibility = View.VISIBLE
            if (::sideHomeGrid.isInitialized) {
                sideHomeGrid.columnCount = 5
            }
            updateMirrorToggleLabels()
            val portraitAspect = if (rawW > 0 && rawH > 0) {
                minOf(rawW, rawH).toFloat() / maxOf(rawW, rawH).toFloat()
            } else {
                476f / 1080f
            }
            val stagePadV = dpInt(18)
            val stagePadH = dpInt(22)
            val bezelPad = dpInt(6)
            val availH = (rootH - stagePadV * 2 - bezelPad * 2).coerceAtLeast(dpInt(360))
            val phoneW = (availH * portraitAspect).toInt()
                .coerceIn(dpInt(260), (rootW * 0.42f).toInt().coerceAtLeast(dpInt(320)))

            videoStage.setBackgroundColor(Color.parseColor("#0A0F1A"))
            videoStage.setPadding(stagePadH, stagePadV, dpInt(8), stagePadV)
            videoStage.layoutParams = LinearLayout.LayoutParams(
                phoneW + bezelPad * 2 + stagePadH + dpInt(8),
                LinearLayout.LayoutParams.MATCH_PARENT,
            )

            phoneFrame.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpInt(22).toFloat()
                setColor(Color.parseColor("#141C2B"))
                setStroke(dpInt(2), Color.parseColor("#334155"))
            }
            phoneFrame.setPadding(bezelPad, bezelPad, bezelPad, bezelPad)
            phoneFrame.layoutParams = FrameLayout.LayoutParams(
                phoneW + bezelPad * 2,
                availH + bezelPad * 2,
                Gravity.CENTER,
            )

            val cornerPx = dpInt(16).toFloat()
            textureView.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerPx)
                }
            }
            textureView.clipToOutline = true
            textureView.layoutParams = FrameLayout.LayoutParams(phoneW, availH)
            vivoSideHome.visibility = View.VISIBLE
        }
        textureView.post { applyVideoTransform() }
    }

    private fun applyVideoTransform() {
        val vw = textureView.width
        val vh = textureView.height
        if (vw <= 0 || vh <= 0) return
        // Real-car screenshot confirmed: phone top bar is on LEFT edge of raw buffer (rot=3)
        // -> rotating +90° CW puts top bar at TOP edge, 100% upright.
        val baseDegrees = when (appliedVideoRotation) {
            3 -> 90f
            1 -> -90f
            2 -> 180f
            else -> 0f
        }
        val degrees = ((baseDegrees + mirrorRotationOffsetDeg) % 360f + 360f) % 360f
        val m = Matrix()
        if (degrees != 0f) {
            m.setTranslate(-vw / 2f, -vh / 2f)
            m.postScale(1f / vw, 1f / vh)
            m.postRotate(degrees)
            m.postScale(vw.toFloat(), vh.toFloat())
            m.postTranslate(vw / 2f, vh / 2f)
        }
        textureView.setTransform(m)
    }

    private fun buildFusionDrawer(): LinearLayout {
        val drawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 22, 28, 22)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 28f
                setColor(Color.parseColor("#F70A101C"))
                setStroke(2, Color.parseColor("#6638BDF8"))
            }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "方案 3 · 融合应用桌面（点击直投中控，不影响仪表独立高德）"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 16f
        }
        val btnClose = Button(this).apply {
            text = "收起"
            setOnClickListener { drawer.visibility = View.GONE }
        }
        header.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(btnClose)
        drawer.addView(header)

        fusionGrid = GridLayout(this).apply {
            columnCount = 6
            setPadding(0, 14, 0, 8)
        }
        val scroll = ScrollView(this).apply {
            addView(fusionGrid)
        }
        drawer.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        return drawer
    }

    private fun populateFusionGrid(apps: List<IccoaProto.PhoneAppInfo>) {
        val isScheme3 = app.prefs.vivoDesktopMode == VivoDesktopMode.FUSION_APPS_CLUSTER_MAP
        val isDualStream = app.carLinkManager.isDualStreamSession()
        val canUseFusionApps = isDualStream || app.carLinkManager.supportsCenterFusionApps()
        val showFusionUi = (isDualStream && isScheme3) || (!isDualStream && canUseFusionApps)
        btnVivoModeSwitch.visibility = if (isDualStream) View.VISIBLE else View.GONE
        btnVivoModeSwitch.text = if (isScheme3) "切方案2" else "切方案3"
        btnFusionDrawer.visibility = if (showFusionUi) View.VISIBLE else View.GONE
        btnFusionDrawer.text = if (apps.isNotEmpty()) "融合应用(${apps.size})" else "融合应用"
        if (!showFusionUi) {
            fusionDrawer.visibility = View.GONE
            autoOpenedFusionForMode = false
        }

        if (::tvSideAppsCount.isInitialized) {
            tvSideAppsCount.text = if (apps.isNotEmpty()) "${apps.size} 个应用" else "正在同步手机应用…"
        }
        populateAppGrid(fusionGrid, apps, iconSizePx = 76, labelWidthPx = 120) { item ->
            fusionDrawer.visibility = View.GONE
            phoneMirrorExpanded = false
            updateMirrorToggleLabels()
            app.carLinkManager.invokeFusionApp(item)
        }
        if (::sideHomeGrid.isInitialized) {
            populateAppGrid(sideHomeGrid, apps, iconSizePx = 68, labelWidthPx = 112) { item ->
                phoneMirrorExpanded = false
                updateMirrorToggleLabels()
                app.carLinkManager.invokeFusionApp(item)
            }
        }
    }

    private fun populateAppGrid(
        grid: GridLayout,
        apps: List<IccoaProto.PhoneAppInfo>,
        iconSizePx: Int,
        labelWidthPx: Int,
        onClick: (IccoaProto.PhoneAppInfo) -> Unit,
    ) {
        grid.removeAllViews()
        val colors = intArrayOf(
            Color.parseColor("#1D4ED8"), Color.parseColor("#0F766E"),
            Color.parseColor("#7E22CE"), Color.parseColor("#B45309"),
            Color.parseColor("#BE123C"), Color.parseColor("#0369A1"),
        )
        for ((idx, item) in apps.withIndex()) {
            val labelText = item.label.ifBlank { "App ${item.appId}" }
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(10, 10, 10, 10)
                isClickable = true
                setOnClickListener { onClick(item) }
            }
            val bmp = item.iconBytes?.let {
                try { BitmapFactory.decodeByteArray(it, 0, it.size) } catch (_: Throwable) { null }
            }
            if (bmp != null) {
                val iv = ImageView(this).apply {
                    setImageBitmap(bmp)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                cell.addView(iv, LinearLayout.LayoutParams(iconSizePx, iconSizePx))
            } else {
                val badge = TextView(this).apply {
                    text = labelText.take(1)
                    setTextColor(Color.WHITE)
                    textSize = 22f
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = 18f
                        setColor(colors[idx % colors.size])
                    }
                }
                cell.addView(badge, LinearLayout.LayoutParams(iconSizePx, iconSizePx))
            }
            val tvName = TextView(this).apply {
                text = labelText
                setTextColor(Color.parseColor("#E2E8F0"))
                textSize = 12f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
            }
            cell.addView(
                tvName,
                LinearLayout.LayoutParams(labelWidthPx, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = 6 },
            )
            grid.addView(
                cell,
                GridLayout.LayoutParams().apply {
                    width = 0
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                },
            )
        }
    }

    private val testNaviReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val nav = intent?.getBooleanExtra("navigating", true) ?: true
            if (nav) {
                app.carLinkManager.injectDemoNavigationForTest()
            } else {
                app.carLinkManager.stopDemoNavigationForTest()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        app.carLinkManager.appendLog("ProjectionActivity onStart")
        if (com.lynkco.carlink.BuildConfig.DEBUG) {
            val filter = android.content.IntentFilter("com.lynkco.carlink.TEST_NAVI")
            registerReceiver(testNaviReceiver, filter)
        }
        app.clusterController.bindHostActivity(this)
        app.carLinkManager.addListener(this)
        app.carLinkManager.ensureStarted()
        app.carLinkManager.onCenterProjectionForegrounded()
        populateFusionGrid(app.carLinkManager.fusionApps)
    }

    override fun onResume() {
        super.onResume()
        ImmersiveHelper.apply(this, app.prefs.immersiveFullscreen)
        app.carLinkManager.appendLog("ProjectionActivity onResume")
        app.carLinkManager.ensureStarted()
    }

    override fun onStop() {
        app.carLinkManager.appendLog("ProjectionActivity onStop")
        if (!isChangingConfigurations) {
            app.carLinkManager.onCenterProjectionBackgrounded()
        }
        if (com.lynkco.carlink.BuildConfig.DEBUG) {
            try {
                unregisterReceiver(testNaviReceiver)
            } catch (_: Throwable) {}
        }
        app.carLinkManager.removeListener(this)
        super.onStop()
    }

    override fun onFusionAppsUpdated(apps: List<IccoaProto.PhoneAppInfo>) {
        populateFusionGrid(apps)
    }

    override fun onStateChanged(state: CarLinkState) {
        val clusterActive = app.clusterController.isProjectionActive()
        btnClusterToggle.text = if (clusterActive) "关闭仪表地图" else "地图投仪表"
        btnClusterToggle.background = androidx.core.content.ContextCompat.getDrawable(
            this,
            if (clusterActive) com.lynkco.carlink.R.drawable.bg_oem_btn_primary else com.lynkco.carlink.R.drawable.bg_oem_btn_secondary,
        )
        btnClusterToggle.setTextColor(
            androidx.core.content.ContextCompat.getColor(
                this,
                if (clusterActive) com.lynkco.carlink.R.color.oem_accent_on else com.lynkco.carlink.R.color.oem_text_main,
            ),
        )
        if (::btnSideCluster.isInitialized) {
            btnSideCluster.text = if (clusterActive) "关闭仪表" else "仪表高德"
        }

        val isDualStream = app.carLinkManager.isDualStreamSession()
        val isScheme3Mode = isDualStream && (
            state.scheme3Active ||
                app.prefs.vivoDesktopMode == VivoDesktopMode.FUSION_APPS_CLUSTER_MAP
            )
        val isRotatedByMeta = state.centerVideoRotation == 1 || state.centerVideoRotation == 3
        val isNativePortraitBuffer = state.centerVideoW in 1 until state.centerVideoH
        val isRotatedPortraitBuffer = state.centerVideoW in 720..1440 &&
            state.centerVideoH in 320..680 &&
            (state.centerVideoW.toFloat() / state.centerVideoH.toFloat()) >= 1.95f
        val isLandscapeAppActive = state.centerAppPkg.isNotBlank() &&
            !state.centerAppPkg.contains("mirror", ignoreCase = true) &&
            !isRotatedByMeta && !isNativePortraitBuffer && !isRotatedPortraitBuffer
        // Default Scheme 3 home screen: pure Fusion Apps desktop (phone mirror hidden unless toggled)
        val isPortraitSplit = isScheme3Mode && !isLandscapeAppActive
        if (::btnPhoneMirrorToggle.isInitialized) {
            btnPhoneMirrorToggle.visibility = if (isScheme3Mode) View.VISIBLE else View.GONE
        }
        val effectiveRotation = when {
            isRotatedByMeta -> state.centerVideoRotation
            isRotatedPortraitBuffer -> 3
            isNativePortraitBuffer -> 0
            else -> state.centerVideoRotation
        }
        if (appliedPortraitSplit != isPortraitSplit ||
            appliedMirrorExpanded != phoneMirrorExpanded ||
            appliedVideoRotation != effectiveRotation ||
            appliedVideoW != state.centerVideoW ||
            appliedVideoH != state.centerVideoH
        ) {
            updatePortraitSplitLayout(
                isPortraitSplit = isPortraitSplit,
                rotation = effectiveRotation,
                rawW = state.centerVideoW,
                rawH = state.centerVideoH,
            )
        }

        if (::tvSideNaviTitle.isInitialized) {
            val navi = state.navi
            if (navi.navigating) {
                val turnDist = "${navi.distance}${navi.distanceUnit}".trim()
                val headline = listOf(turnDist, navi.operation, navi.where)
                    .filter { it.isNotBlank() }
                    .joinToString(" ")
                tvSideNaviTitle.text = headline.ifBlank { navi.title1.ifBlank { "导航进行中" } }
                val sub = listOf(navi.title1, navi.title2)
                    .filter { it.isNotBlank() }
                    .joinToString(" · ")
                tvSideNaviSub.text = sub.ifBlank { "高德导航已同步至仪表" }
            } else if (phoneMirrorExpanded) {
                tvSideNaviTitle.text = "手机镜像已开启"
                tvSideNaviSub.text = "左侧竖屏可直触操作手机，点击「隐藏镜像」切回纯融合桌面"
            } else {
                tvSideNaviTitle.text = "融合应用桌面已就绪"
                tvSideNaviSub.text = "点击下方图标打开车载融合应用，或点击「手机镜像」查看手机屏幕"
            }
        }

        val isCasting = state.phase == com.lynkco.carlink.carlink.LinkPhase.CASTING
        val showOverlayHint = !isCasting && !(isPortraitSplit && !phoneMirrorExpanded)
        when (state.videoTarget) {
            VideoTarget.CLUSTER -> {
                tvOverlayHint.visibility = if (showOverlayHint) View.VISIBLE else View.GONE
                tvOverlayHint.text = "双路流投屏中：中控(7236) + 仪表地图(7246)"
            }
            VideoTarget.CENTER -> {
                tvOverlayHint.visibility = if (showOverlayHint) View.VISIBLE else View.GONE
                tvOverlayHint.text = "${state.phase.label}\n${state.statusDetail}"
            }
        }
    }

    override fun onDestroy() {
        app.carLinkManager.appendLog("ProjectionActivity onDestroy")
        cancelDim()
        activeCenterSurface?.release()
        activeCenterSurface = null
        super.onDestroy()
    }

    override fun onLogAppended(line: String) {}
    override fun onSessionReadyForProjection() {}
}
