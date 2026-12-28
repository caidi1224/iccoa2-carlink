package com.lynkco.carlink.carlink

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.DisplayMetrics
import android.util.Log
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager
import com.lynkco.carlink.cluster.ClusterMapController
import com.lynkco.carlink.config.CarLinkPrefs
import com.lynkco.carlink.config.ClusterMapMode
import com.lynkco.carlink.config.VivoDesktopMode
import com.lynkco.carlink.config.WirelessMode
import com.lynkco.carlink.diagnostics.DiagnosticLogger
import com.lynkco.carlink.ipc.FusionAppsProvider
import com.lynkco.carlink.protocol.BleBootstrapCrypto
import com.lynkco.carlink.protocol.BleClientInfo
import com.lynkco.carlink.protocol.BleDiscoveryServer
import com.lynkco.carlink.protocol.CarIdentityPolicy
import com.lynkco.carlink.protocol.IccoaAoaTransport
import com.lynkco.carlink.protocol.IccoaAudioPlayer
import com.lynkco.carlink.protocol.IccoaCrypto
import com.lynkco.carlink.protocol.IccoaProto
import com.lynkco.carlink.protocol.IccoaSessionServer
import com.lynkco.carlink.protocol.PhoneVendor
import com.lynkco.carlink.protocol.ReconnectBackoff
import com.lynkco.carlink.protocol.ScreenSizePolicy
import com.lynkco.carlink.protocol.UibcInputClient
import com.lynkco.carlink.protocol.VendorCompatPolicy
import com.lynkco.carlink.protocol.VideoStarvationPolicy
import com.lynkco.carlink.protocol.WfdStreamSink
import com.lynkco.carlink.protocol.Wifi24gTransport
import java.security.KeyPair
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 100% pure Kotlin ICCOA 2.0 / 3.0 CarLink manager (zero closed-source dex/.so).
 *
 * Dual-stream architecture for Lynk&Co 820A:
 * - Primary stream   (RTSP 7236 / RTP 15550) -> Center display SurfaceView (always active)
 * - Secondary stream (RTSP 7246 / RTP 15560) -> Cluster map Presentation SurfaceView (dedicated map app)
 */
class CarLinkManager(
    private val context: Context,
    private val prefs: CarLinkPrefs,
) {
    interface Listener {
        fun onStateChanged(state: CarLinkState)
        fun onLogAppended(line: String)
        fun onSessionReadyForProjection()
        fun onFusionAppsUpdated(apps: List<IccoaProto.PhoneAppInfo>) {}
        fun onPhoneNotificationAdded(notification: IccoaProto.PhoneNotificationMsg) {}
        fun onPhoneNotificationsDeleted(ids: List<Int>) {}
    }

    @Volatile
    var fusionApps: List<IccoaProto.PhoneAppInfo> = emptyList()
        private set

    fun launchFusionAppOnMain(app: IccoaProto.PhoneAppInfo) {
        invokeFusionApp(app)
    }

    var clusterController: ClusterMapController? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateLock = Any()
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val logBuffer = ArrayDeque<String>(MAX_LOG_LINES)
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val emptyMedia = EmptyMediaHelper(context)
    private val wifi24g = Wifi24gTransport(
        context = context,
        onLog = { appendLog(it) },
        onTransportReady = { type, readySsid, readyCh ->
            onWirelessTransportReady(type, readySsid, readyCh)
        },
    )
    private val uibcClient = UibcInputClient { appendLog(it) }
    private val aoaTransport: IccoaAoaTransport = IccoaAoaTransport(
        context = context,
        carName = prefs.carName,
        protocolCompat10Provider = { prefs.protocolCompat10 },
        onLog = { appendLog(it) },
        onBeforeLocalProxyBind = { port ->
            if (port == IccoaProto.Ports.CONTROL && ::sessionServer.isInitialized) {
                sessionServer.releaseControlServerForAoa()
            }
        },
        onUsbPlugged = { product, vendor ->
            appendLog("AOA USB plugged: $product (${vendor.displayName})")
            if (!sessionActive) {
                updateState {
                    copy(
                        phase = LinkPhase.CONNECTING,
                        statusDetail = "检测到 USB 手机（$product），正在切换 AOA 有线通道…",
                    )
                }
            }
        },
        onAccessoryOpened = { product, vendor ->
            appendLog("AOA accessory opened: $product (${vendor.displayName}), awaiting phone confirmation")
            if (!sessionActive) {
                updateState {
                    copy(
                        phase = LinkPhase.CONNECTING,
                        statusDetail = "USB AOA 已连接（$product），请在手机上确认车联弹窗…",
                    )
                }
            }
        },
        onNetworkReady = {
            appendLog("AOA network ready on 127.0.0.1 -> pausing BLE and awaiting phone AUTH")
            bleServer.pauseForActiveSession()
            if (!sessionActive) {
                updateState {
                    copy(
                        phase = LinkPhase.CONNECTING,
                        statusDetail = "USB AOA 通道已就绪，等待手机认证…",
                    )
                }
            }
        },
        onDisconnected = { reason ->
            appendLog("AOA disconnected: $reason")
            if (sessionActive && state.peerDeviceId == "127.0.0.1") {
                onSessionEnded("USB AOA 断开: $reason")
            } else if (!sessionActive && started) {
                bleServer.resumeAfterSession()
                updateState {
                    copy(
                        phase = LinkPhase.ADVERTISING,
                        statusDetail = "等待手机连接，配对码 ${bleServer.currentPin}",
                    )
                }
            }
        },
    )
    private var dhcpWatchdogRunnable: Runnable? = null
    @Volatile
    private var dhcpBaselineLine: String? = null
    private var delayedResumeBleRunnable: Runnable? = null
    @Volatile
    private var reconnectFailureStreak: Int = 0
    @Volatile
    private var starvedSessionStreak: Int = 0
    @Volatile
    private var sessionReachedAuth: Boolean = false
    @Volatile
    private var renderedAnyFrameInSession: Boolean = false

    // Dual independent WFD/RTSP + MediaCodec sinks
    private val primarySink: WfdStreamSink = WfdStreamSink(
        channelId = 1,
        rtspPort = IccoaProto.Ports.RTSP_PRIMARY,
        rtpPort = IccoaProto.Ports.RTP_PRIMARY,
        displayDpi = 240,
        fusionSupportedProvider = {
            !sessionServer.sessionCompat1x &&
                (sessionServer.lastPhoneWorkModes and IccoaProto.WorkModes.MULTI_SCREEN_FUSION_2_0) != 0
        },
        useTcpRtpProvider = {
            (aoaTransport.isConnected && (state.peerDeviceId.isEmpty() || state.peerDeviceId == "127.0.0.1")) ||
                shouldUseTcpRtp(
                    manufacturer = bleServer.lastPhoneManufacturer,
                    model = bleServer.lastPhoneModel,
                    productName = sessionServer.lastAuthProductName,
                )
        },
        primaryFpsProvider = { prefs.fps },
        onLog = { appendLog(it) },
        onStreamState = { active ->
            if (active) {
                emptyMedia.startSilentHold()
                // Connect UIBC AFTER WFD M7 PLAY so we bind to the active session's fresh UibcServer(4321)
                val phoneIp = state.peerDeviceId
                if (phoneIp.isNotEmpty()) {
                    uibcClient.connect(phoneIp)
                }
                // Match UCarAdapter.startCast() -> sendGotoForeground(true) so phones that skip
                // GetUCarConfigRequest (e.g. Xiaomi 17 Pro CarWith) wake their virtual display encoder
                sessionServer.sendNotifyCarToForeground(IccoaProto.Ports.RTSP_PRIMARY)
                updateState { copy(phase = LinkPhase.CASTING, statusDetail = "主屏 7236/15550 投屏中") }
            }
        },
        onVideoSizeChanged = { vw, vh ->
            if (vw > 0 && vh > 0) {
                renderedAnyFrameInSession = true
                reconnectFailureStreak = ReconnectBackoff.resetStreak()
                starvedSessionStreak = 0
                decodedVideoW = vw
                decodedVideoH = vh
                if (!vivoDualSwapActive) {
                    updateState { copy(centerVideoW = vw, centerVideoH = vh) }
                }
            }
        },
        onAudioFrame = { audioBytes ->
            sessionServer.feedExternalAudio(IccoaAudioPlayer.STREAM_CAST_MUSIC, audioBytes)
        },
    )

    private val clusterSink: WfdStreamSink = WfdStreamSink(
        channelId = 2,
        rtspPort = IccoaProto.Ports.RTSP_SECONDARY_CLUSTER,
        rtpPort = IccoaProto.Ports.RTP_SECONDARY_CLUSTER,
        displayDpi = 160, // Lower DPI -> wider landscape map FOV on cluster; 240 when swapped to Center Jovi desktop
        displayDpiProvider = { if (vivoDualSwapActive) 240 else 160 },
        lowBandwidthClusterProvider = { !vivoDualSwapActive },
        useTcpRtpProvider = { state.peerDeviceId == "127.0.0.1" && aoaTransport.isConnected },
        primaryFpsProvider = { prefs.fps },
        onLog = { appendLog(it) },
        onStreamState = { active ->
            if (active) {
                if (vivoDualSwapActive) {
                    updateState { copy(phase = LinkPhase.CASTING, videoTarget = VideoTarget.CENTER, statusDetail = "方案 2：中控 Jovi 车载桌面(7246) + 仪表导航卡") }
                    // Invoke vivo智能车载 (id=12) onto ch=7246 AFTER RTSP M7 PLAY completes
                    mainHandler.postDelayed({
                        if (!sessionActive || !vivoDualSwapActive) return@postDelayed
                        launchCarLauncherOnSecondary("scheme 2 stream ready")
                    }, 350L)
                } else {
                    val clusterActive = clusterController?.isProjectionActive() == true || state.navi.navigating
                    if (clusterActive) {
                        updateState { copy(videoTarget = VideoTarget.CLUSTER, statusDetail = "方案 3：融合应用桌面(7236) + 仪表独立高德(7246)") }
                        // Invoke AMap onto ch=7246 AFTER RTSP M7 PLAY completes so vivo's 2nd VirtualDisplay is ready
                        mainHandler.postDelayed({
                            if (!sessionActive || vivoDualSwapActive) return@postDelayed
                            if (clusterController?.isProjectionActive() != true && !state.navi.navigating) {
                                return@postDelayed
                            }
                            launchMapOnChannel(
                                app = discoveredMapApp,
                                width = 1280,
                                height = 480,
                                targetCh = activeSecondaryPort,
                                reason = "cluster sink ready",
                                guard = {
                                    !vivoDualSwapActive &&
                                        (clusterController?.isProjectionActive() == true || state.navi.navigating)
                                },
                            )
                        }, 400L)
                    } else {
                        updateState { copy(videoTarget = VideoTarget.CENTER, statusDetail = "方案 3：融合应用桌面(7236)") }
                    }
                }
            }
        },
        onVideoSizeChanged = { vw, vh ->
            if (vw > 0 && vh > 0) {
                renderedAnyFrameInSession = true
                reconnectFailureStreak = ReconnectBackoff.resetStreak()
                starvedSessionStreak = 0
                if (vivoDualSwapActive) {
                    decodedVideoW = vw
                    decodedVideoH = vh
                    updateState { copy(centerVideoW = vw, centerVideoH = vh, centerVideoRotation = 0) }
                } else {
                    decodedSecondaryW = vw
                    decodedSecondaryH = vh
                    clusterController?.onClusterVideoRendering(vw, vh)
                }
            }
        },
        onAudioFrame = { audioBytes ->
            sessionServer.feedExternalAudio(IccoaAudioPlayer.STREAM_CAST_MUSIC, audioBytes)
        },
    )

    @Volatile
    private var portConflictHint: String? = null

    private val bleServer: BleDiscoveryServer = BleDiscoveryServer(
        context = context,
        onLog = { appendLog(it) },
        onPinGenerated = { pin ->
            val conflict = portConflictHint
            updateState {
                copy(
                    phase = if (sessionActive) phase else LinkPhase.ADVERTISING,
                    pinCode = pin,
                    deviceName = prefs.carName,
                    statusDetail = conflict ?: "ICCOA 2.0 广播就绪，手机确认配对码 $pin",
                )
            }
            FusionAppsProvider.notifyUpdated(context, connected = sessionActive, appCount = fusionApps.size)
        },
        onPhoneBleConnected = { mac, info ->
            cancelDelayedBleResume()
            val readyNow = wifi24g.prepareForClientRequest(
                clientInfo = info,
                carName = prefs.carName,
                mode = prefs.wirelessMode,
                preferredChannel = prefs.wifi24gChannel,
            )
            updateState {
                copy(
                    phase = LinkPhase.CONNECTING,
                    statusDetail = if (readyNow) {
                        "BLE 握手成功 (${info.vendor.displayName} / $mac)，等待 ${currentBandLabel()} 接入"
                    } else {
                        "BLE 握手成功 (${info.vendor.displayName})，正在切换匹配通道…"
                    },
                )
            }
            scheduleSoftApDhcpWatchdog(mac)
            readyNow
        },
        wifiInfoProvider = { clientInfo -> wifi24g.buildBleConnectionJson(prefs.carName, clientInfo) },
        carNameProvider = { prefs.carName },
        // Advertise ver=2.0 by default (when protocolCompat10=false):
        // - vivo Jovi InCar requires BLE ver=2.0 to report full 0x1f2d (0x800 dual-stream); ver=1.5
        //   causes vivo to self-downgrade its AuthRequest.workModes to 0x5.
        // - Xiaomi CarWith 4.0.25+ discovers ver=2.0 and uses ble-wrap-v1 GATT encryption (handled by
        //   BleBootstrapCrypto), then auto-negotiates 1.x single-stream in AUTH_REQUEST (no 0x800).
        // - Legacy 1.x-only phones can toggle protocolCompat10=true in Settings to advertise ver=1.5.
        parallelCarWithProvider = { prefs.parallelCarWith },
        protocolCompat10Provider = { prefs.protocolCompat10 },
        bleLinkKeyProvider = { phoneId -> loadBleLinkKey(phoneId) },
        onWatchdogRefresh = {
            if (!sessionActive && state.phase == LinkPhase.CONNECTING) {
                appendLog("BLE 30s watchdog: pairing stalled in CONNECTING -> recovering to ADVERTISING")
                cancelSoftApDhcpWatchdog()
                updateState {
                    copy(
                        phase = LinkPhase.ADVERTISING,
                        statusDetail = "等待手机连接，配对码 $pinCode",
                    )
                }
            }
        },
    )

    private lateinit var sessionServer: IccoaSessionServer

    init {
        sessionServer = IccoaSessionServer(
        carCertBytesProvider = { readCcdBytes() },
        carConfigProvider = { buildCarConfigSpec() },
        pinProvider = { peerIp ->
            when {
                peerIp == "127.0.0.1" && aoaTransport.isConnected -> aoaTransport.aoaPinCode
                bleServer.lastReconnectZeroPin -> loadLastPairedPin() ?: "000000"
                else -> bleServer.currentPin
            }
        },
        protocolCompat10Provider = { prefs.protocolCompat10 },
        hasPairedPhoneProvider = { peerIp ->
            if (peerIp == "127.0.0.1" && aoaTransport.isConnected) {
                context.getSharedPreferences("lynkco_carlink_keys", Context.MODE_PRIVATE)
                    .getBoolean("aoa_paired_ok", false)
            } else {
                loadLastPairedPin() != null
            }
        },
        authKeyPair = loadOrCreateAuthKeyPair(),
        vendorProvider = { currentPhoneVendor() },
        externalActivityMsProvider = { maxOf(primarySink.lastMediaActivityMs, clusterSink.lastMediaActivityMs) },
        dayOrNightModeProvider = {
            if (isNightModeActive()) IccoaProto.DayOrNightMode.NIGHT
            else IccoaProto.DayOrNightMode.DAY
        },
        onEcdhSharedSecretVerified = { authPhoneId, sharedSecret ->
            val effectivePhoneId = authPhoneId.ifBlank { bleServer.lastClientInfo.phoneId }
            if (effectivePhoneId.isNotBlank()) {
                val carIdLowerHex = BleBootstrapCrypto.formatCarIdLowerHex(CarIdentityPolicy.resolveCarIdBytes(context))
                val linkKey = BleBootstrapCrypto.deriveBleLinkKey(sharedSecret, effectivePhoneId, carIdLowerHex)
                saveBleLinkKey(effectivePhoneId, linkKey)
                appendLog("Exported ble-link-key-v1 for phoneId=$effectivePhoneId (carId=$carIdLowerHex)")
            }
        },
        audioManager = context.getSystemService(android.media.AudioManager::class.java),
        onLog = { appendLog(it) },
        onPortConflict = { port, name ->
            val hint = "端口 $port($name) 被占用，疑似 UCarHu 等同类互联正在后台运行，请先强停后重试"
            portConflictHint = hint
            appendLog("PORT CONFLICT: $hint")
            updateState { copy(statusDetail = hint) }
        },
        onAuthenticated = { phoneIp ->
            portConflictHint = null
            cancelSoftApDhcpWatchdog()
            cancelDelayedBleResume()
            sessionActive = true
            sessionReachedAuth = true
            renderedAnyFrameInSession = false
            naviInfoSeenInSession = false
            appendLog("Session authenticated: vendor=${currentPhoneVendor().displayName} tcpRtp=${(phoneIp == "127.0.0.1" && aoaTransport.isConnected) || VendorCompatPolicy.useTcpRtp(currentPhoneVendor())} ip=$phoneIp")
            if (phoneIp == "127.0.0.1" && aoaTransport.isConnected) {
                context.getSharedPreferences("lynkco_carlink_keys", Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean("aoa_paired_ok", true)
                    .apply()
            } else {
                aoaTransport.pauseForWirelessSession()
                if (!bleServer.lastReconnectZeroPin) {
                    saveLastPairedPin(bleServer.currentPin)
                }
            }
            bleServer.pauseForActiveSession()
            primarySink.connectToPhoneRtsp(phoneIp, forceReconnect = true)
            val fusionActive = !sessionServer.sessionCompat1x &&
                (sessionServer.lastPhoneWorkModes and IccoaProto.WorkModes.MULTI_SCREEN_FUSION_2_0) != 0
            if (fusionActive && prefs.vivoDesktopMode == VivoDesktopMode.CAR_LAUNCHER_NAVI_CARD) {
                vivoDualSwapActive = true
                applySinkSurfaces()
                appendLog("Vivo 方案 2 (CAR_LAUNCHER_NAVI_CARD) 认证生效: 待配置握手完成后请求副屏通道 ch=7246")
                clusterController?.setMode(ClusterMapMode.NAVI_CARD)
            } else {
                vivoDualSwapActive = false
                applySinkSurfaces()
                if (fusionActive) {
                    appendLog("Vivo 方案 3 (FUSION_APPS_CLUSTER_MAP) 认证生效: 中控(7236) + 导航时仪表(7246)")
                    clusterController?.setMode(ClusterMapMode.VIDEO_MAP)
                } else {
                    appendLog("ICCOA 1.x 会话 -> 默认锁定方案 2（单流 + 仪表导航卡），禁止切换到方案 3")
                    clusterController?.setMode(ClusterMapMode.NAVI_CARD)
                }
            }
            updateState {
                copy(
                    phase = LinkPhase.CONNECTED,
                    peerDeviceId = phoneIp,
                    progress = 100,
                    scheme3Active = fusionActive && !vivoDualSwapActive,
                    statusDetail = if (fusionActive) {
                        "已通过 ICCOA 2.0 认证 ($phoneIp)"
                    } else {
                        "已通过 ICCOA 1.x 兼容认证 ($phoneIp)"
                    },
                )
            }
            if (!fusionActive) {
                appendLog("Legacy ICCOA 1.x mode (phoneModes=0x${Integer.toHexString(sessionServer.lastPhoneWorkModes)}) -> single-stream + Cluster Card fallback")
            }
            startSensorReporter()
            FusionAppsProvider.notifyUpdated(context, connected = true, appCount = fusionApps.size)
            mainHandler.post { listeners.forEach { it.onSessionReadyForProjection() } }
        },
        onAppListReceived = { apps ->
            if (apps.isEmpty()) {
                appendLog("Phone apps (0): ignoring empty pre-config AppList")
                return@IccoaSessionServer
            }
            val preview = apps.take(14).joinToString(", ") { "${it.appId}:${it.label}(c=${it.category})" }
            appendLog("Phone apps (${apps.size}): $preview")
            val existingById = fusionApps.associateBy { it.appId }
            val mergedList = apps.map { incoming ->
                val prev = existingById[incoming.appId]
                if (prev != null) {
                    incoming.copy(
                        label = incoming.label.ifBlank { prev.label },
                        packageName = incoming.packageName.ifBlank { prev.packageName },
                        iconBytes = incoming.iconBytes ?: prev.iconBytes,
                    )
                } else incoming
            }
            val sorted = mergedList.sortedWith(
                compareBy<IccoaProto.PhoneAppInfo>(
                    { if (it.appId == 12 || it.label.contains("智能车载")) 0 else if (it.appId == 10 || it.label.contains("手机镜像")) 1 else if (it.category in 0..3) 2 + it.category else 20 + it.category },
                    { it.label }
                )
            )
            fusionApps = sorted
            FusionAppsProvider.cacheIcons(context, sorted)
            FusionAppsProvider.notifyUpdated(context, connected = true, appCount = sorted.size)
            mainHandler.post { listeners.forEach { it.onFusionAppsUpdated(sorted) } }
            // Fetch real PNG icons sequentially (4 apps per batch, waiting for each response)
            // AFTER secondary channel setup so vivo's single-threaded CONTROL worker never stalls
            enqueueMissingAppIcons(sorted)
            val rawMap = apps.firstOrNull { it.label.contains("高德") }
                ?: apps.firstOrNull { it.category == 0 || it.label.contains("地图") || it.label.contains("百度") }
                ?: apps.firstOrNull()
            if (rawMap != null) {
                val pkg = if (rawMap.packageName.isNotBlank()) {
                    rawMap.packageName
                } else if (rawMap.label.contains("百度")) {
                    "com.baidu.BaiduMap"
                } else {
                    "com.autonavi.minimap"
                }
                discoveredMapApp = rawMap.copy(packageName = pkg)
                appendLog("Selected MAP app for cluster: ${discoveredMapApp?.label} (id=${discoveredMapApp?.appId}, pkg=$pkg, cat=${discoveredMapApp?.category})")
            }
            // In ICCOA 2.0/3.0 vivo dual-stream (phoneModes & 2048):
            // - 方案 2 (CAR_LAUNCHER_NAVI_CARD): ch=7246 -> Center Jovi车载桌面, Cluster -> Lynk&Co Navi Card
            // - 方案 3 (FUSION_APPS_CLUSTER_MAP): ch=7236 -> Center Fusion Apps, ch=7246 -> Cluster independent AMap
            if (!sessionServer.sessionCompat1x &&
                (sessionServer.lastPhoneWorkModes and IccoaProto.WorkModes.MULTI_SCREEN_FUSION_2_0) != 0
            ) {
                val carLauncherApp = apps.firstOrNull { it.appId == 12 || it.label.contains("智能车载") || it.packageName == "com.vivo.carlauncher" }
                if (prefs.vivoDesktopMode == VivoDesktopMode.CAR_LAUNCHER_NAVI_CARD) {
                    if (!vivoDualSwapActive) {
                        vivoDualSwapActive = true
                        applySinkSurfaces()
                    }
                    updateState { copy(scheme3Active = false, centerVideoRotation = 0) }
                    val launcherAppId = carLauncherApp?.appId ?: 12
                    val launcherPkg = carLauncherApp?.packageName?.ifBlank { "com.vivo.carlauncher" } ?: "com.vivo.carlauncher"
                    appendLog("Vivo 方案 2 active: ch=7246(vivo_car_screen) -> Center Jovi车载桌面, Cluster -> 导航卡")
                    if (clusterSink.isRtspConnected()) {
                        val now = System.currentTimeMillis()
                        if (now - lastScheme2InvokeMs > 3000L) {
                            lastScheme2InvokeMs = now
                            launchCarLauncherOnSecondary("scheme 2 app list")
                        }
                    } else if (!secondaryChannelGranted && !secondaryChannelRequested) {
                        secondaryChannelRequested = true
                        requestClusterChannel()
                    } else {
                        val phoneIp = state.peerDeviceId
                        if (phoneIp.isNotEmpty() && !clusterSink.isRtspConnected()) {
                            clusterSink.connectToPhoneRtsp(phoneIp, portOverride = activeSecondaryPort)
                        }
                    }
                    clusterController?.setMode(ClusterMapMode.NAVI_CARD)
                    if (prefs.clusterEnabled && prefs.autoRouteMapToCluster && state.navi.navigating) {
                        if (clusterController?.isProjectionActive() != true) {
                            clusterController?.enableClusterProjection("方案 2：导航中自动开启仪表导航卡")
                        }
                    } else {
                        clusterController?.disableClusterProjection()
                    }
                } else {
                    if (vivoDualSwapActive) {
                        vivoDualSwapActive = false
                        applySinkSurfaces()
                    }
                    updateState { copy(scheme3Active = true) }
                    appendLog("Vivo 方案 3 active: 默认进入左侧手机镜像 + 右侧融合主页 (ch=7236)，导航时仪表高德 (ch=7246)")
                    // Auto-launch 手机镜像 (id=10) as Scheme 3 default center screen when no app is active
                    if (state.centerAppPkg.isBlank()) {
                        val mirrorApp = sorted.firstOrNull { it.appId == 10 || it.label.contains("手机镜像") || it.packageName.contains("mirror") }
                        if (mirrorApp != null) {
                            mainHandler.postDelayed({
                                if (sessionActive && !vivoDualSwapActive && state.centerAppPkg.isBlank()) {
                                    invokeFusionApp(mirrorApp)
                                }
                            }, 350L)
                        }
                    }
                    if (prefs.clusterEnabled && prefs.autoRouteMapToCluster) {
                        mainHandler.postDelayed({
                            if (sessionActive && !vivoDualSwapActive) {
                                clusterController?.setMode(ClusterMapMode.VIDEO_MAP)
                                if (state.navi.navigating) {
                                    if (clusterController?.isProjectionActive() != true) {
                                        clusterController?.enableClusterProjection("方案 3：导航中自动开启仪表高德")
                                    }
                                } else {
                                    clusterController?.disableClusterProjection()
                                    appendLog("方案 3 仪表已待命（未导航时副屏保持关闭，发起导航自动投高德）")
                                }
                            }
                        }, 500L)
                    }
                }
            }
        },
        onAppDetailInfoReceived = { details ->
            if (details.isNotEmpty()) {
                val byId = details.associateBy { it.appId }
                val merged = fusionApps.map { existing ->
                    val d = byId[existing.appId]
                    if (d != null) {
                        existing.copy(
                            label = d.label.ifBlank { existing.label },
                            packageName = d.packageName.ifBlank { existing.packageName },
                            iconBytes = d.iconBytes ?: existing.iconBytes,
                        )
                    } else existing
                }
                fusionApps = merged
                discoveredMapApp?.let { currMap ->
                    val updated = merged.firstOrNull { it.appId == currMap.appId }
                    if (updated != null && updated.packageName.isNotBlank()) {
                        discoveredMapApp = updated
                        appendLog("Updated MAP app package from detail: ${updated.label} (pkg=${updated.packageName})")
                    }
                }
                FusionAppsProvider.cacheIcons(context, merged)
                FusionAppsProvider.notifyUpdated(context, connected = sessionActive, appCount = merged.size)
                mainHandler.post { listeners.forEach { it.onFusionAppsUpdated(merged) } }
            }
            onAppDetailBatchCompleted()
        },
        onSecondaryChannelReady = { secPort ->
            secondaryChannelGranted = true
            activeSecondaryPort = secPort
            appendLog("Phone opened SECRTSP:$secPort -> connecting cluster Sink ch=2 (will invoke MAP after M7 PLAY)")
            val phoneIp = state.peerDeviceId
            if (phoneIp.isNotEmpty()) {
                clusterSink.connectToPhoneRtsp(phoneIp, portOverride = activeSecondaryPort)
            }
        },
        onNotificationAdded = { notification ->
            mainHandler.post { if (sessionActive) listeners.forEach { it.onPhoneNotificationAdded(notification) } }
        },
        onNotificationsDeleted = { ids ->
            mainHandler.post { if (sessionActive) listeners.forEach { it.onPhoneNotificationsDeleted(ids) } }
        },
        onNavigationReceived = { navi ->
            naviInfoSeenInSession = true
            val merged = state.navi.mergeWith(navi)
            updateState { copy(navi = merged) }
            clusterController?.onNavigationUpdated(merged)
        },
        onMusicReceived = { music ->
            val merged = state.music.mergeWith(music)
            updateState { copy(music = merged) }
            clusterController?.onMusicUpdated(merged)
        },
        canRecordMicrophone = {
            context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        },
        onCallInfoReceived = { callState = it.callState },
        onPhoneStateReceived = { ps ->
            updateState { copy(phoneState = ps) }
        },
        onMirrorStateChanged = { mirrorState ->
            updateState { copy(mirrorState = mirrorState) }
        },
        onAudioStateChanged = { audioType, st ->
            // Jovi InCar does not emit NOTIFY_NAVIGATION_INFO when AMap is started on the phone screen
            // or ch=7236; tapping "开始导航" immediately starts STREAM_TTS (audioType=6, state=0).
            // Media/Douyin/Music use type=16 and calls use type=2/3, so type=6 is safe without recentMap gate.
            // 手机若在本次会话发送过 NOTIFY_NAVIGATION_INFO，以导航状态为准；否则才把 TTS
            // 当兜底触发（避免导航结束播报“导航结束”时把副屏重新拉起来）。
            val ttsMayStartNavigation = !naviInfoSeenInSession || state.navi.navigating
            if (audioType == 6 && st == 0 && sessionActive && discoveredMapApp != null && ttsMayStartNavigation) {
                if (prefs.clusterEnabled && prefs.autoRouteMapToCluster &&
                    (clusterController?.isProjectionActive() != true || clusterMapNeedsRecovery)
                ) {
                    appendLog("Detected navigation TTS (type=6, state=0) -> auto-enabling cluster projection")
                    clusterController?.onNavigationStartedByTts()
                }
            }
        },
        onAppStateChanged = { appId, pkg, st, castChannelId, rotation ->
            if (!vivoDualSwapActive && castChannelId == IccoaProto.Ports.RTSP_PRIMARY && (st == 0 || st == 3)) {
                updateState {
                    copy(
                        centerVideoRotation = rotation,
                        centerAppPkg = pkg,
                        scheme3Active = true,
                    )
                }
            } else if (!vivoDualSwapActive && castChannelId == IccoaProto.Ports.RTSP_PRIMARY &&
                st == IccoaProto.AppStateCategory.DESTROYED && state.centerAppPkg == pkg
            ) {
                updateState { copy(centerAppPkg = "") }
            }
            synchronized(channelAppLock) {
                // Only track apps that the car itself launched via InvokeApp(START).
                // Phone-side APP_STATE_CHANGED also reports the mirrored phone app /
                // launcher on the same channel; those must not be mistaken for an app
                // we need to stop before launching another one.
                if (st == IccoaProto.AppStateCategory.DESTROYED &&
                    channelActiveAppId[castChannelId] == appId
                ) {
                    channelActiveAppId.remove(castChannelId)
                    channelActiveAppPkg.remove(castChannelId)
                }
            }
            if (isMapPackageName(pkg)) {
                synchronized(mapStateLock) {
                    mapChannelState[castChannelId] = st
                    mapChannelAppId[castChannelId] = appId
                    mapChannelPkg[castChannelId] = pkg
                }
                if (st == 1 || st == 2 || st == 4) {
                    appendLog("Map app ($pkg, id=$appId) state=$st on ch=$castChannelId")
                }
            }
            if ((st == 0 || st == 3) &&
                (pkg.contains("autonavi") || pkg.contains("BaiduMap") || pkg.contains("tencent.map"))
            ) {
                lastMapAppSeenMs = System.currentTimeMillis()
            }
            val mapChannelPort = activeSecondaryPort
            if (vivoDualSwapActive) {
                // In Scheme 2, ch=7246 (clusterSink) drives center Jovi CarLauncher; ch=7236 is detached
                if (castChannelId == mapChannelPort && (st == 0 || st == 3)) {
                    clusterSink.requestIdrFrame()
                }
                return@IccoaSessionServer
            }
            if (castChannelId == mapChannelPort) {
                if (st == 0 || st == 3) {
                    clusterMapNeedsRecovery = false
                    clusterSink.requestIdrFrame()
                } else if (st == 1 || st == 4) {
                    clusterMapNeedsRecovery = true
                    appendLog("Cluster MAP ($pkg) left ch=$mapChannelPort (state=$st) -> armed auto-recovery")
                }
            } else {
                primarySink.requestIdrFrame()
                if (clusterMapNeedsRecovery &&
                    (st == 0 || st == 3) &&
                    !pkg.contains("autonavi") &&
                    !pkg.contains("BaiduMap") &&
                    clusterController?.isProjectionActive() == true
                ) {
                    clusterMapNeedsRecovery = false
                    appendLog("Phone left MAP ($pkg active on ch=7236) -> auto-restoring MAP onto ch=7246")
                    mainHandler.postDelayed({
                        if (sessionActive && !vivoDualSwapActive && clusterController?.isProjectionActive() == true) {
                            requestNativeDualStreamMap(clusterW, clusterH)
                        }
                    }, 500L)
                }
            }
        },
        onDisconnected = { reason ->
            onSessionEnded(reason)
        },
        )
    }

    @Volatile
    var state: CarLinkState = CarLinkState(deviceName = prefs.carName)
        private set

    @Volatile
    private var started = false

    @Volatile
    private var sessionActive = false

    private var discoveredMapApp: IccoaProto.PhoneAppInfo? = null
    private var clusterW = 1280
    private var clusterH = 480
    private var lastVideoW = 1920
    private var lastVideoH = 1080
    @Volatile
    private var decodedVideoW = 0
    @Volatile
    private var decodedVideoH = 0
    @Volatile
    private var decodedSecondaryW = 0
    @Volatile
    private var decodedSecondaryH = 0
    @Volatile
    private var secondaryChannelGranted = false
    @Volatile
    private var secondaryChannelRequested = false
    @Volatile
    private var activeSecondaryPort = IccoaProto.Ports.RTSP_SECONDARY_CLUSTER
    @Volatile
    private var clusterMapNeedsRecovery = false
    // Once the phone sends NOTIFY_NAVIGATION_INFO in this session, navi state becomes the
    // authoritative navigation on/off signal; TTS must not reopen the cluster afterwards.
    @Volatile
    private var naviInfoSeenInSession = false
    @Volatile
    private var lastMapAppSeenMs = 0L
    @Volatile
    private var vivoDualSwapActive = false
    @Volatile
    private var lastScheme2InvokeMs = 0L
    @Volatile
    private var carLauncherTeardownUntilMs = 0L
    @Volatile
    private var centerProjectionBackgrounded = false
    @Volatile
    private var lastReportedNightMode: Boolean? = null
    @Volatile
    private var lastReportedGear: Int = -1
    @Volatile
    private var lastReportedSpeedKmh: Int = -1
    @Volatile
    private var lastReportedGpsTimeMs: Long = 0L
    private val sensorReportTask = object : Runnable {
        override fun run() {
            if (!sessionActive) return
            reportVehicleSensorsOnce()
            mainHandler.postDelayed(this, SENSOR_REPORT_INTERVAL_MS)
        }
    }
    private val mapStateLock = Any()
    private val mapChannelState = ConcurrentHashMap<Int, Int>()
    private val mapChannelAppId = ConcurrentHashMap<Int, Int>()
    private val mapChannelPkg = ConcurrentHashMap<Int, String>()
    private val channelAppLock = Any()
    private val channelActiveAppId = HashMap<Int, Int>()
    private val channelActiveAppPkg = HashMap<Int, String>()
    private var mapLaunchGeneration = 0
    private var pendingMapLaunchChannel = 0
    private var pendingMapLaunchUntil = 0L
    private val iconFetchLock = Any()
    private val pendingIconAppIds = ArrayDeque<Int>()
    private val requestedIconAppIds = HashSet<Int>()
    private var iconBatchInFlight = false
    private var iconBatchTimeoutRunnable: Runnable? = null
    @Volatile
    private var centerSurface: Surface? = null
    @Volatile
    private var centerW = 1920
    @Volatile
    private var centerH = 1080
    @Volatile
    private var clusterSurface: Surface? = null

    fun addListener(l: Listener) {
        listeners.addIfAbsent(l)
        mainHandler.post { l.onStateChanged(state) }
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    fun snapshotLogs(): List<String> = synchronized(logBuffer) { logBuffer.toList() }

    fun buildDiagnosticReport(): String = buildString {
        appendLine("===== Lynk&Co CarLink diagnostic snapshot =====")
        appendLine("time=${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
        appendLine("appVersion=${com.lynkco.carlink.BuildConfig.VERSION_NAME}(${com.lynkco.carlink.BuildConfig.VERSION_CODE})")
        appendLine("device=${android.os.Build.MANUFACTURER}/${android.os.Build.MODEL} android=${android.os.Build.VERSION.RELEASE} sdk=${android.os.Build.VERSION.SDK_INT}")
        appendLine()
        appendLine("===== Runtime state =====")
        appendLine("phase=${state.phase} pin=${state.pinCode} deviceName=${state.deviceName}")
        appendLine("peerDeviceId=${state.peerDeviceId} statusDetail=${state.statusDetail}")
        appendLine("videoTarget=${state.videoTarget} activeMapApp=${state.activeMapApp} activeAppName=${state.activeAppName}")
        appendLine("clusterDisplayLabel=${state.clusterDisplayLabel} clusterDimActive=${state.clusterDimActive}")
        appendLine("navi: navigating=${state.navi.navigating} dist=${state.navi.distance}${state.navi.distanceUnit} op=${state.navi.operation} where=${state.navi.where}")
        appendLine("started=$started sessionActive=$sessionActive vivoDualSwapActive=$vivoDualSwapActive naviInfoSeenInSession=$naviInfoSeenInSession")
        appendLine("detectedVendor=${currentPhoneVendor().displayName} tcpRtp=${VendorCompatPolicy.useTcpRtp(currentPhoneVendor())} reconnectStreak=$reconnectFailureStreak starvedStreak=$starvedSessionStreak")
        appendLine("primarySink: rtspConnected=${primarySink.isRtspConnected()} rtsp=${IccoaProto.Ports.RTSP_PRIMARY} rtp=${IccoaProto.Ports.RTP_PRIMARY} decoded=${decodedVideoW}x${decodedVideoH}")
        appendLine("clusterSink: rtspConnected=${clusterSink.isRtspConnected()} rtspPort=${activeSecondaryPort} decoded=${decodedSecondaryW}x${decodedSecondaryH}")
        appendLine("secondaryChannelRequested=$secondaryChannelRequested granted=$secondaryChannelGranted mapNeedsRecovery=$clusterMapNeedsRecovery")
        appendLine("surfaces: centerAttached=${centerSurface != null} center=${centerW}x$centerH clusterAttached=${clusterSurface != null} cluster=${clusterW}x$clusterH")
        appendLine("clusterProjectionActive=${clusterController?.isProjectionActive() == true}")
        synchronized(mapStateLock) {
            appendLine("mapChannelState=${mapChannelState.entries.joinToString { "${it.key}:${it.value}" }}")
            appendLine("mapChannelAppId=${mapChannelAppId.entries.joinToString { "${it.key}:${it.value}" }}")
        }
        synchronized(channelAppLock) {
            appendLine("activeApps=${channelActiveAppPkg.entries.joinToString { "${it.key}:${channelActiveAppId[it.key]}:${it.value}" }}")
        }
        appendLine()
        appendLine("===== Prefs =====")
        appendLine(prefs.diagnosticDump())
        appendLine("===== BLE =====")
        appendLine(bleServer.diagnosticSnapshot())
        appendLine("===== Wi-Fi / ${currentBandLabel()} transport =====")
        appendLine(wifi24g.diagnosticSnapshot())
        appendLine("===== ICCOA session server =====")
        appendLine(sessionServer.diagnosticSnapshot())
        appendLine()
        appendLine("===== Recent app log =====")
        appendLine(snapshotLogs().takeLast(120).joinToString("\n"))
    }

    fun isSessionActive(): Boolean = sessionActive

    fun isDualStreamSession(): Boolean = !sessionServer.sessionCompat1x

    fun supportsCenterFusionApps(): Boolean =
        sessionActive && IccoaSessionServer.supportsCenterFusionApps(sessionServer.lastPhoneWorkModes)

    fun effectiveVivoDesktopMode(): VivoDesktopMode = if (sessionActive) {
        IccoaSessionServer.resolveEffectiveDesktopMode(
            sessionCompat1x = sessionServer.sessionCompat1x,
            preferred = prefs.vivoDesktopMode,
        )
    } else {
        prefs.vivoDesktopMode
    }

    fun currentBandLabel(): String {
        val ch = wifi24g.channel
        if (wifi24g.connectType == 1 && ch <= 0) {
            return "自动 P2P"
        }
        val effectiveCh = if (ch > 0) ch else prefs.wifi24gChannel
        val band = Wifi24gTransport.bandLabelForChannel(effectiveCh)
        return if (wifi24g.connectType == 1) "$band P2P" else band
    }

    private fun cancelSoftApDhcpWatchdog() {
        dhcpWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        dhcpWatchdogRunnable = null
    }

    private fun scheduleSoftApDhcpWatchdog(phoneBleMac: String) {
        cancelSoftApDhcpWatchdog()
        if (wifi24g.connectType != 2) return
        // Snapshot existing dnsmasq exhaustion marker before this connection attempt
        Thread({
            dhcpBaselineLine = wifi24g.latestDhcpExhaustionLine()
        }, "DhcpBaseline").start()
        val task = Runnable {
            dhcpWatchdogRunnable = null
            if (sessionActive || state.phase != LinkPhase.CONNECTING || wifi24g.connectType != 2) {
                return@Runnable
            }
            Thread({
                val latest = wifi24g.latestDhcpExhaustionLine()
                val baseline = dhcpBaselineLine
                if (latest != null && latest != baseline) {
                    appendLog("CRITICAL: 检测到 820A 热点 DHCP 地址池耗尽 (192.168.5.2-14 仅 13 IP/3天租期) [$latest]")
                    appendLog("Auto-recovery: 正在自动从 SoftAP 切至 Wi-Fi Direct P2P (192.168.49.x / 253 IP) 通道…")
                    mainHandler.post {
                        if (sessionActive) return@post
                        updateState {
                            copy(
                                phase = LinkPhase.CONNECTING,
                                statusDetail = "车机热点 13 IP 已耗尽，正在自动切换 P2P 通道…",
                            )
                        }
                        wifi24g.switchToP2pGroup(
                            preferredChannel = prefs.wifi24gChannel,
                            dueToDhcpExhaustion = true,
                        )
                    }
                } else {
                    appendLog("SoftAP wait check (5s after BLE $phoneBleMac): no new dnsmasq exhaustion detected")
                }
            }, "DhcpWatchdog").start()
        }
        dhcpWatchdogRunnable = task
        mainHandler.postDelayed(task, 5000L)
    }

    private fun currentPhoneVendor(): PhoneVendor {
        if (aoaTransport.isConnected && aoaTransport.phoneVendor != PhoneVendor.GENERIC) {
            return aoaTransport.phoneVendor
        }
        return VendorCompatPolicy.detectVendor(
            manufacturer = bleServer.lastPhoneManufacturer,
            model = bleServer.lastPhoneModel,
            productName = if (::sessionServer.isInitialized) sessionServer.lastAuthProductName else "",
        )
    }

    private fun cancelDelayedBleResume() {
        delayedResumeBleRunnable?.let { mainHandler.removeCallbacks(it) }
        delayedResumeBleRunnable = null
    }

    private fun onWirelessTransportReady(type: Int, readySsid: String, readyCh: Int) {
        if (!started || sessionActive) return
        bleServer.notifyPendingTransportReady()
        if (type == 1 && wifi24g.dhcpFailoverActive) {
            appendLog("DHCP failover complete -> P2P GO ready (SSID=$readySsid ch=$readyCh), restarting BLE advertise")
            updateState {
                copy(
                    phase = LinkPhase.ADVERTISING,
                    statusDetail = "已自动切换至 ${currentBandLabel()}（避开热点 13 IP 上限），请手机重连（配对码 ${bleServer.currentPin}）",
                )
            }
            bleServer.restartAdvertise(regeneratePin = false)
        } else {
            // Refresh Home badge (e.g. 2.4G / 5G / 5G P2P) once transport settles
            updateState { copy(deviceName = prefs.carName) }
        }
    }

    @Volatile
    private var callState = IccoaProto.CallState.UNKNOWN

    fun handlePhoneKey(keyCode: Int): Boolean {
        if (!sessionActive) return false
        return when (keyCode) {
            android.view.KeyEvent.KEYCODE_VOICE_ASSIST -> sessionServer.sendAwakenVoiceAssistant()
            android.view.KeyEvent.KEYCODE_CALL -> {
                if (callState != IccoaProto.CallState.INCOMING && callState != IccoaProto.CallState.RINGING) return false
                sessionServer.sendPickUpCall()
            }
            android.view.KeyEvent.KEYCODE_ENDCALL -> sessionServer.sendHangUpCall()
            else -> false
        }
    }

    fun clickPhoneNotification(id: Int, actionId: Int = 0): Boolean =
        sessionActive && sessionServer.sendClickNotification(id, actionId)

    fun dismissPhoneNotifications(ids: List<Int>): Boolean =
        sessionActive && sessionServer.sendDeleteNotifications(ids)

    fun rotateProjectedApp(appId: Int, packageName: String, rotation: Int, width: Int, height: Int): Boolean =
        sessionActive && width > 0 && height > 0 &&
            sessionServer.sendChangeAppRotation(appId, packageName, rotation, width, height)

    fun sendVehicleBattery(percent: Int) {
        if (sessionActive && percent in 0..100) sessionServer.sendSensorBattery(percent)
    }

    fun sendVehicleFuel(percent: Int) {
        if (sessionActive && percent in 0..100) sessionServer.sendSensorOil(percent)
    }

    fun sendNavigationDestination(name: String, address: String, latitude: Double, longitude: Double): Boolean {
        if (!sessionActive || latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return false
        return sessionServer.sendPoiAddress(name, address, latitude, longitude)
    }

    fun ensureStarted() {
        if (started) return
        started = true
        updateState {
            copy(
                phase = LinkPhase.INITIALIZING,
                deviceName = prefs.carName,
                statusDetail = "正在启动纯自研 ICCOA 2.0 双路流引擎…",
            )
        }
        appendLog("Starting pure Kotlin ICCOA 2.0 stack (${currentBandLabel()} mode=${prefs.wirelessMode.name}, ch=${prefs.wifi24gChannel})")
        portConflictHint = null
        wifi24g.setupTransport(prefs.carName, prefs.wirelessMode, prefs.wifi24gChannel)
        sessionServer.start()
        primarySink.start()
        clusterSink.start()
        bleServer.start()
        aoaTransport.start()
    }

    fun ensureWirelessReady() {
        if (!started) return
        wifi24g.ensureTransportReady(prefs.carName, prefs.wirelessMode, prefs.wifi24gChannel)
    }

    fun updateWirelessConfig(mode: WirelessMode = prefs.wirelessMode, channel: Int = prefs.wifi24gChannel) {
        prefs.wirelessMode = mode
        prefs.wifi24gChannel = channel
        if (started && !sessionActive) {
            appendLog("Wireless config updated -> mode=${mode.label}, ch=$channel (reconfiguring transport)")
            wifi24g.reconfigure(prefs.carName, mode, channel)
        } else {
            appendLog("Wireless config saved -> mode=${mode.label}, ch=$channel (下次连接生效)")
        }
    }

    fun stop() {
        if (!started) return
        cancelSoftApDhcpWatchdog()
        cancelDelayedBleResume()
        started = false
        sessionActive = false
        stopSensorReporter()
        centerProjectionBackgrounded = false
        bleServer.stop()
        aoaTransport.stop()
        sessionServer.stop()
        primarySink.stop()
        clusterSink.stop()
        uibcClient.disconnect()
        emptyMedia.stopSilentHold()
        wifi24g.release()
        appendLog("CarLinkManager stopped")
    }

    fun setParallelCarWith(enabled: Boolean) {
        if (prefs.parallelCarWith == enabled) return
        prefs.parallelCarWith = enabled
        if (started && !sessionActive) bleServer.restartAdvertise(regeneratePin = false)
    }

    fun setProtocolCompat10(enabled: Boolean) {
        prefs.protocolCompat10 = enabled
        appendLog("Protocol mode -> ${if (enabled) "ICCOA 1.0 兼容模式" else "ICCOA 2.0/3.0 双流模式"}")
        if (started && !sessionActive) {
            bleServer.restartAdvertise(regeneratePin = false)
        }
    }

    /**
     * Runtime live switch between Scheme 2 (vivo智能车载桌面 + 仪表导航卡)
     * and Scheme 3 (融合应用桌面 + 仪表独立高德地图) without disconnecting.
     */
    fun setVivoDesktopMode(mode: VivoDesktopMode): Boolean {
        if (sessionActive && sessionServer.sessionCompat1x && mode == VivoDesktopMode.FUSION_APPS_CLUSTER_MAP) {
            appendLog("ICCOA 1.x 协议不支持方案 3（双流融合应用），保持方案 2")
            clusterController?.setMode(ClusterMapMode.NAVI_CARD)
            updateState { copy(scheme3Active = false) }
            mainHandler.post { listeners.forEach { it.onFusionAppsUpdated(fusionApps) } }
            return false
        }
        prefs.vivoDesktopMode = mode
        appendLog("Vivo dual-stream mode -> ${mode.label}")
        if (!sessionActive) {
            mainHandler.post { listeners.forEach { it.onFusionAppsUpdated(fusionApps) } }
            return true
        }
        val isVivoDual = !sessionServer.sessionCompat1x &&
            (sessionServer.lastPhoneWorkModes == 0 ||
                (sessionServer.lastPhoneWorkModes and IccoaProto.WorkModes.MULTI_SCREEN_FUSION_2_0) != 0)
        if (!isVivoDual) {
            mainHandler.post { listeners.forEach { it.onFusionAppsUpdated(fusionApps) } }
            return false
        }
        val isNavigating = prefs.clusterEnabled && state.navi.navigating
        if (mode == VivoDesktopMode.CAR_LAUNCHER_NAVI_CARD) {
            vivoDualSwapActive = true
            applySinkSurfaces()
            updateState {
                copy(
                    videoTarget = VideoTarget.CENTER,
                    statusDetail = "方案 2：中控 Jovi 车载桌面(7246) + 仪表导航卡",
                    scheme3Active = false,
                    centerVideoRotation = 0,
                )
            }
            val carLauncherApp = fusionApps.firstOrNull { it.appId == 12 || it.label.contains("智能车载") || it.packageName == "com.vivo.carlauncher" }
            val launcherAppId = carLauncherApp?.appId ?: 12
            val launcherPkg = carLauncherApp?.packageName?.ifBlank { "com.vivo.carlauncher" } ?: "com.vivo.carlauncher"
            stopMapOnChannel(IccoaProto.Ports.RTSP_PRIMARY, "switch to scheme 2")
            val stoppedSecMap = stopMapOnChannel(activeSecondaryPort, "switch to scheme 2")
            val stoppedSecOther = stopNonMapAppOnChannel(activeSecondaryPort, "switch to scheme 2")
            val launchLauncher: () -> Unit = {
                if (sessionActive && vivoDualSwapActive) {
                    if (clusterSink.isRtspConnected()) {
                        val secPort = activeSecondaryPort
                        sessionServer.sendNotifyCarToForeground(secPort)
                        sessionServer.sendInvokeMapOnCluster(
                            appId = launcherAppId,
                            packageName = launcherPkg,
                            width = 1920,
                            height = 1080,
                            castChannelId = secPort,
                        )
                        synchronized(channelAppLock) {
                            channelActiveAppId[secPort] = launcherAppId
                            channelActiveAppPkg[secPort] = launcherPkg
                        }
                        appendLog("CARLAUNCHER START -> ch=$secPort $launcherPkg (id=$launcherAppId) [scheme 2 switch]")
                        clusterSink.requestIdrFrame()
                    } else if (!secondaryChannelGranted) {
                        requestClusterChannel()
                    } else {
                        val phoneIp = state.peerDeviceId
                        if (phoneIp.isNotEmpty()) {
                            clusterSink.connectToPhoneRtsp(phoneIp, portOverride = activeSecondaryPort)
                        }
                    }
                }
            }
            if ((stoppedSecMap || stoppedSecOther) && clusterSink.isRtspConnected()) {
                mainHandler.postDelayed({ launchLauncher() }, 350L)
            } else {
                launchLauncher()
            }
            clusterController?.setMode(ClusterMapMode.NAVI_CARD)
            if (isNavigating) {
                if (clusterController?.isProjectionActive() == true) {
                    appendLog("方案 2 导航中切换：保持现有仪表 Presentation，仅切换导航卡模式")
                } else {
                    clusterController?.enableClusterProjection("运行时切至方案 2：导航中开启仪表导航卡")
                }
            } else {
                clusterController?.disableClusterProjection()
                appendLog("已切至方案 2（未导航时副屏关闭，开始导航才显示）")
            }
        } else {
            vivoDualSwapActive = false
            applySinkSurfaces()
            // Tear down com.vivo.carlauncher AND close secondary RTSP ch=7246 so vivo destroys
            // Display vivo_car_screen (90003) and its child vivo_car_screen_3 (90001) that otherwise
            // keeps respawning UcarMapActivity and stealing com.autonavi.minimap away from ch=7236.
            val hadCarLauncher = stopNonMapAppOnChannel(activeSecondaryPort, "switch to scheme 3")
            if (hadCarLauncher || clusterSink.isRtspConnected()) {
                secondaryChannelGranted = false
                secondaryChannelRequested = false
                carLauncherTeardownUntilMs = System.currentTimeMillis() + 650L
                clusterSink.teardownAndReset()
                appendLog("方案 3 切换：已发送 RTSP TEARDOWN 关闭副屏通道 ch=$activeSecondaryPort 以释放车载桌面高德占位")
            }
            updateState {
                copy(
                    videoTarget = if (isNavigating) VideoTarget.CLUSTER else VideoTarget.CENTER,
                    statusDetail = "方案 3：手机镜像 + 融合主页(7236) + 导航时仪表高德(7246)",
                    scheme3Active = true,
                    centerAppPkg = "",
                )
            }
            val mirrorApp = fusionApps.firstOrNull { it.appId == 10 || it.label.contains("手机镜像") || it.packageName.contains("mirror") }
            if (mirrorApp != null) {
                mainHandler.postDelayed({
                    if (sessionActive && !vivoDualSwapActive && state.centerAppPkg.isBlank()) {
                        invokeFusionApp(mirrorApp)
                    }
                }, 700L)
            }
            clusterController?.setMode(ClusterMapMode.VIDEO_MAP)
            if (isNavigating) {
                if (clusterController?.isProjectionActive() == true) {
                    appendLog("方案 3 导航中切换：保持现有仪表 Presentation，切换为仪表地图流")
                } else {
                    clusterController?.enableClusterProjection("运行时切至方案 3：导航中开启仪表高德")
                }
            } else {
                clusterController?.disableClusterProjection()
                appendLog("已切至方案 3（未导航时副屏关闭，开始导航才在副屏显示高德）")
            }
        }
        FusionAppsProvider.notifyUpdated(context, connected = sessionActive, appCount = fusionApps.size)
        mainHandler.post { listeners.forEach { it.onFusionAppsUpdated(fusionApps) } }
        return true
    }

    private fun isMapPackageName(pkg: String): Boolean =
        pkg.contains("autonavi") || pkg.contains("BaiduMap") ||
            pkg.contains("com.baidu") || pkg.contains("tencent.map")

    fun debugInvoke(
        appId: Int,
        pkg: String,
        state: Int,
        ch: Int,
        width: Int,
        height: Int,
        displayMode: Int,
        rotation: Int,
        windowType: Int,
    ) {
        appendLog("DEBUG INVOKE state=$state id=$appId $pkg ch=$ch ${width}x$height mode=$displayMode rot=$rotation win=$windowType")
        if (ch == IccoaProto.Ports.RTSP_PRIMARY) {
            sessionServer.sendNotifyCarToForeground(ch)
        } else {
            sessionServer.sendNotifyCarToForeground(ch)
        }
        sessionServer.sendInvokeMapOnCluster(
            appId = appId,
            packageName = pkg,
            width = width,
            height = height,
            castChannelId = ch,
            invokeState = state,
            displayMode = displayMode,
            rotation = rotation,
            windowType = windowType,
        )
        if (state == IccoaProto.AppInvokeCategory.START) {
            synchronized(channelAppLock) {
                channelActiveAppId[ch] = appId
                channelActiveAppPkg[ch] = pkg
            }
        }
    }

    private fun isMapApp(app: IccoaProto.PhoneAppInfo): Boolean {
        if (app.appId == 12 || app.packageName == "com.vivo.carlauncher" || app.label.contains("智能车载")) return false
        return app.label.contains("高德") || app.label.contains("地图") || isMapPackageName(app.packageName)
    }

    private fun resolveMapIdentity(app: IccoaProto.PhoneAppInfo? = null): Pair<Int, String> {
        val src = app ?: discoveredMapApp
        val fallbackPkg = when {
            src != null && src.label.contains("百度") -> "com.baidu.BaiduMap"
            src != null && src.label.contains("腾讯") -> "com.tencent.map"
            else -> "com.autonavi.minimap"
        }
        val id = src?.appId?.takeIf { it > 0 } ?: 1178
        val pkg = src?.packageName?.takeIf { it.isNotBlank() } ?: fallbackPkg
        return id to pkg
    }

    fun isMapActiveOnCenter(): Boolean {
        if (vivoDualSwapActive) return false
        synchronized(mapStateLock) {
            val st = mapChannelState[IccoaProto.Ports.RTSP_PRIMARY]
            if (st == IccoaProto.AppStateCategory.STARTED || st == IccoaProto.AppStateCategory.RESUMED) {
                return true
            }
        }
        return isMapPackageName(state.centerAppPkg)
    }

    /** Send InvokeApp(STOP) for the map app currently tracked on channel, if any. */
    private fun stopMapOnChannel(channel: Int, reason: String): Boolean {
        if (channel <= 0) return false
        var shouldStop = false
        var id = 0
        var pkg = ""
        var w = 0
        var h = 0
        synchronized(mapStateLock) {
            val st = mapChannelState[channel]
            if (st != null && st != IccoaProto.AppStateCategory.DESTROYED) {
                val fallback = resolveMapIdentity()
                id = mapChannelAppId[channel] ?: fallback.first
                pkg = mapChannelPkg[channel] ?: fallback.second
                w = if (channel == IccoaProto.Ports.RTSP_PRIMARY) centerW else clusterW
                h = if (channel == IccoaProto.Ports.RTSP_PRIMARY) centerH else clusterH
                shouldStop = true
            }
            mapChannelState.remove(channel)
            mapChannelAppId.remove(channel)
            mapChannelPkg.remove(channel)
        }
        if (!shouldStop) return false
        synchronized(channelAppLock) {
            if (channelActiveAppPkg[channel] == pkg) {
                channelActiveAppId.remove(channel)
                channelActiveAppPkg.remove(channel)
            }
        }
        sessionServer.sendInvokeMapOnCluster(
            appId = id,
            packageName = pkg,
            width = w,
            height = h,
            castChannelId = channel,
            invokeState = IccoaProto.AppInvokeCategory.STOP,
        )
        appendLog("MAP STOP -> ch=$channel $pkg (id=$id) [$reason]")
        return true
    }

    /** Send InvokeApp(STOP) for a non-map foreground app tracked on channel. */
    private fun stopNonMapAppOnChannel(channel: Int, reason: String): Boolean {
        if (channel <= 0) return false
        var id = 0
        var pkg = ""
        synchronized(channelAppLock) {
            val curPkg = channelActiveAppPkg[channel] ?: return false
            if (isMapPackageName(curPkg)) return false
            id = channelActiveAppId[channel] ?: 0
            pkg = curPkg
            channelActiveAppId.remove(channel)
            channelActiveAppPkg.remove(channel)
        }
        val w = if (channel == IccoaProto.Ports.RTSP_PRIMARY) centerW else clusterW
        val h = if (channel == IccoaProto.Ports.RTSP_PRIMARY) centerH else clusterH
        sessionServer.sendInvokeMapOnCluster(
            appId = id,
            packageName = pkg,
            width = w,
            height = h,
            castChannelId = channel,
            invokeState = IccoaProto.AppInvokeCategory.STOP,
        )
        appendLog("APP STOP -> ch=$channel $pkg (id=$id) [$reason]")
        return true
    }

    /**
     * Start the map app on targetCh, guaranteeing no stale map instance remains on the other
     * channel (or on targetCh itself in STOPPED/PAUSED state).  vivo's fusion virtual display
     * rejects a duplicate START when an old instance is still around (state=0 then state=1),
     * which previously produced a frozen splash / black screen.
     */
    private fun launchMapOnChannel(
        app: IccoaProto.PhoneAppInfo?,
        width: Int,
        height: Int,
        targetCh: Int,
        reason: String,
        guard: () -> Boolean = { true },
    ) {
        if (!sessionActive) return
        val (appId, pkg) = resolveMapIdentity(app)
        var alreadyActive = false
        var generation = 0
        val needStopChannels = ArrayList<Int>()
        var stopTargetOther = false
        var otherAppId = 0
        var otherAppPkg = ""
        var stopCarLauncherCh = 0
        var carLauncherId = 0
        var carLauncherPkg = ""
        val forceFreshStart = reason == "fusion launch"
        val keepNavigatingMapAlive = state.navi.navigating || clusterController?.isProjectionActive() == true
        synchronized(mapStateLock) {
            val targetState = mapChannelState[targetCh]
            if (!forceFreshStart &&
                (targetState == IccoaProto.AppStateCategory.STARTED ||
                    targetState == IccoaProto.AppStateCategory.RESUMED)
            ) {
                alreadyActive = true
            } else {
                val now = System.currentTimeMillis()
                if (!forceFreshStart && pendingMapLaunchChannel == targetCh && pendingMapLaunchUntil > now) {
                    appendLog("MAP launch already pending on ch=$targetCh -> skip duplicate [$reason]")
                    return
                }
                mapLaunchGeneration++
                generation = mapLaunchGeneration
                for ((ch, st) in mapChannelState) {
                    if (ch > 0 && st != IccoaProto.AppStateCategory.DESTROYED && (ch != targetCh || forceFreshStart)) {
                        // NEVER send InvokeApp(STOP) to AMap while actively navigating (whether detected via
                        // NOTIFY_NAVIGATION_INFO or navigation TTS / active cluster projection):
                        // vivo's STOP kills com.autonavi.minimap and terminates navigation.
                        if (!keepNavigatingMapAlive) {
                            needStopChannels.add(ch)
                        }
                    }
                }
                if (keepNavigatingMapAlive) {
                    // Clear stale channel tracking locally without sending STOP so START reparents the live task
                    val otherChs = mapChannelState.keys.filter { it != targetCh }
                    for (och in otherChs) {
                        mapChannelState.remove(och)
                        mapChannelAppId.remove(och)
                        mapChannelPkg.remove(och)
                    }
                }
                synchronized(channelAppLock) {
                    val targetPkg = channelActiveAppPkg[targetCh]
                    if (targetPkg != null && !isMapPackageName(targetPkg)) {
                        otherAppId = channelActiveAppId[targetCh] ?: 0
                        otherAppPkg = targetPkg
                        stopTargetOther = true
                        channelActiveAppId.remove(targetCh)
                        channelActiveAppPkg.remove(targetCh)
                    }
                    // If com.vivo.carlauncher is still running on another channel (e.g. ch=7246),
                    // its embedded vivo_car_screen_3 virtual display holds com.autonavi.minimap and
                    // blocks AMap from launching onto targetCh. Stop it first.
                    val launcherEntry = channelActiveAppPkg.entries.firstOrNull { (ch, p) ->
                        ch != targetCh && (p == "com.vivo.carlauncher" || channelActiveAppId[ch] == 12)
                    }
                    if (launcherEntry != null) {
                        stopCarLauncherCh = launcherEntry.key
                        carLauncherId = channelActiveAppId[stopCarLauncherCh] ?: 12
                        carLauncherPkg = launcherEntry.value
                        channelActiveAppId.remove(stopCarLauncherCh)
                        channelActiveAppPkg.remove(stopCarLauncherCh)
                    }
                }
                for (ch in needStopChannels) {
                    val fallback = resolveMapIdentity()
                    val sid = mapChannelAppId[ch] ?: fallback.first
                    val spkg = mapChannelPkg[ch] ?: fallback.second
                    val sw = if (ch == IccoaProto.Ports.RTSP_PRIMARY) centerW else clusterW
                    val sh = if (ch == IccoaProto.Ports.RTSP_PRIMARY) centerH else clusterH
                    mapChannelState.remove(ch)
                    mapChannelAppId.remove(ch)
                    mapChannelPkg.remove(ch)
                    sessionServer.sendInvokeMapOnCluster(
                        appId = sid,
                        packageName = spkg,
                        width = sw,
                        height = sh,
                        castChannelId = ch,
                        invokeState = IccoaProto.AppInvokeCategory.STOP,
                    )
                    appendLog("MAP STOP -> ch=$ch $spkg (id=$sid) before launch on ch=$targetCh [$reason]")
                }
                if (needStopChannels.isNotEmpty() || stopTargetOther || stopCarLauncherCh > 0) {
                    pendingMapLaunchChannel = targetCh
                    pendingMapLaunchUntil = now + 950L
                } else {
                    pendingMapLaunchChannel = 0
                    pendingMapLaunchUntil = 0L
                }
            }
        }
        if (stopCarLauncherCh > 0) {
            sessionServer.sendInvokeMapOnCluster(
                appId = carLauncherId,
                packageName = carLauncherPkg,
                width = 1920,
                height = 1080,
                castChannelId = stopCarLauncherCh,
                invokeState = IccoaProto.AppInvokeCategory.STOP,
            )
            appendLog("CARLAUNCHER STOP -> ch=$stopCarLauncherCh $carLauncherPkg (id=$carLauncherId) before MAP launch on ch=$targetCh [$reason]")
        }
        if (stopTargetOther) {
            val sw = if (targetCh == IccoaProto.Ports.RTSP_PRIMARY) centerW else clusterW
            val sh = if (targetCh == IccoaProto.Ports.RTSP_PRIMARY) centerH else clusterH
            sessionServer.sendInvokeMapOnCluster(
                appId = otherAppId,
                packageName = otherAppPkg,
                width = sw,
                height = sh,
                castChannelId = targetCh,
                invokeState = IccoaProto.AppInvokeCategory.STOP,
            )
            appendLog("APP STOP -> ch=$targetCh $otherAppPkg (id=$otherAppId) before launch on ch=$targetCh [$reason]")
        }
        if (alreadyActive) {
            appendLog("MAP already active on ch=$targetCh -> foreground + IDR [$reason]")
            sessionServer.sendNotifyCarToForeground(targetCh)
            if (targetCh == IccoaProto.Ports.RTSP_PRIMARY) primarySink.requestIdrFrame() else clusterSink.requestIdrFrame()
            return
        }
        val startAction = Runnable {
            if (!sessionActive || !guard()) {
                synchronized(mapStateLock) {
                    if (generation == mapLaunchGeneration && pendingMapLaunchChannel == targetCh) {
                        pendingMapLaunchChannel = 0
                        pendingMapLaunchUntil = 0L
                    }
                }
            } else {
                var proceed = false
                synchronized(mapStateLock) {
                    if (generation == mapLaunchGeneration) {
                        mapChannelState[targetCh] = IccoaProto.AppStateCategory.STARTED
                        mapChannelAppId[targetCh] = appId
                        mapChannelPkg[targetCh] = pkg
                        if (pendingMapLaunchChannel == targetCh) {
                            pendingMapLaunchChannel = 0
                            pendingMapLaunchUntil = 0L
                        }
                        proceed = true
                    }
                }
                if (proceed) {
                    synchronized(channelAppLock) {
                        channelActiveAppId[targetCh] = appId
                        channelActiveAppPkg[targetCh] = pkg
                    }
                    sessionServer.sendNotifyCarToForeground(targetCh)
                    sessionServer.sendInvokeMapOnCluster(
                        appId = appId,
                        packageName = pkg,
                        width = width,
                        height = height,
                        castChannelId = targetCh,
                        invokeState = IccoaProto.AppInvokeCategory.START,
                    )
                    appendLog("MAP START -> ch=$targetCh $pkg (id=$appId, ${width}x${height}) [$reason]")
                    if (targetCh == IccoaProto.Ports.RTSP_PRIMARY) primarySink.requestIdrFrame() else clusterSink.requestIdrFrame()
                    mainHandler.postDelayed({
                        if (sessionActive && guard()) {
                            if (targetCh == IccoaProto.Ports.RTSP_PRIMARY) primarySink.requestIdrFrame() else clusterSink.requestIdrFrame()
                        }
                    }, 400L)
                    mainHandler.postDelayed({
                        if (sessionActive && guard()) {
                            if (targetCh == IccoaProto.Ports.RTSP_PRIMARY) primarySink.requestIdrFrame() else clusterSink.requestIdrFrame()
                        }
                    }, 1100L)
                }
            }
        }
        val teardownRemainMs = (carLauncherTeardownUntilMs - System.currentTimeMillis()).coerceAtLeast(0L)
        if (needStopChannels.isEmpty() && !stopTargetOther && stopCarLauncherCh == 0 && teardownRemainMs == 0L) {
            startAction.run()
        } else {
            val baseDelay = if (stopCarLauncherCh > 0) 450L else if (needStopChannels.isNotEmpty() || stopTargetOther) 350L else 0L
            val delayMs = maxOf(baseDelay, teardownRemainMs)
            mainHandler.postDelayed(startAction, delayMs)
        }
    }

    private fun requestClusterChannel() {
        val wired = state.peerDeviceId == "127.0.0.1" && aoaTransport.isConnected
        if (wired && !aoaTransport.announceSecondaryRtp()) {
            secondaryChannelRequested = false
            appendLog("AOA secondary RTP tunnel is not ready")
            return
        }
        val port = if (wired && currentPhoneVendor() == PhoneVendor.OPPO) {
            IccoaProto.Ports.RTSP_PRIMARY + 1
        } else {
            IccoaProto.Ports.RTSP_SECONDARY_CLUSTER
        }
        sessionServer.sendRequestNewClusterChannel(port)
    }

    private fun launchCarLauncherOnSecondary(reason: String) {
        if (!sessionActive || !vivoDualSwapActive) return
        val secPort = activeSecondaryPort
        val launcherApp = fusionApps.firstOrNull { it.appId == 12 || it.label.contains("智能车载") || it.packageName == "com.vivo.carlauncher" }
        val appId = launcherApp?.appId ?: 12
        val pkg = launcherApp?.packageName?.ifBlank { "com.vivo.carlauncher" } ?: "com.vivo.carlauncher"
        val stoppedMap = stopMapOnChannel(secPort, reason)
        val stoppedOther = stopNonMapAppOnChannel(secPort, reason)
        val doInvoke: () -> Unit = {
            if (sessionActive && vivoDualSwapActive && clusterSink.isRtspConnected()) {
                val port = activeSecondaryPort
                sessionServer.sendNotifyCarToForeground(port)
                sessionServer.sendInvokeMapOnCluster(
                    appId = appId,
                    packageName = pkg,
                    width = 1920,
                    height = 1080,
                    castChannelId = port,
                )
                synchronized(channelAppLock) {
                    channelActiveAppId[port] = appId
                    channelActiveAppPkg[port] = pkg
                }
                appendLog("CARLAUNCHER START -> ch=$port $pkg (id=$appId) [$reason]")
                clusterSink.requestIdrFrame()
            }
        }
        if (stoppedMap || stoppedOther) {
            mainHandler.postDelayed({ doInvoke() }, 350L)
        } else {
            doInvoke()
        }
    }

    /** Launch a phone app from the Fusion App Drawer onto center ch=7236 without disturbing cluster ch=7246. */
    fun invokeFusionApp(app: IccoaProto.PhoneAppInfo) {
        if (!sessionActive) return
        if (app.appId == 12 || app.packageName == "com.vivo.carlauncher" || app.label.contains("智能车载")) {
            appendLog("Fusion Desktop launch: returning to vivo智能车载 -> switching to 方案 2 (ch=7246 on center)")
            setVivoDesktopMode(VivoDesktopMode.CAR_LAUNCHER_NAVI_CARD)
            return
        }
        val mapApp = isMapApp(app)
        if (mapApp) {
            lastMapAppSeenMs = System.currentTimeMillis()
        }
        if (vivoDualSwapActive) {
            vivoDualSwapActive = false
            applySinkSurfaces()
        }
        // Always request full stream resolution (1920x1080) for ch=7236; never pass the portrait-split
        // or fit-center TextureView size (e.g. 377x856 or 1607x904) into InvokeApp.
        val w = lastVideoW.coerceAtLeast(1920)
        val h = lastVideoH.coerceAtLeast(1080)
        val pkg = app.packageName.ifBlank {
            if (app.label.contains("高德")) "com.autonavi.minimap"
            else if (app.label.contains("百度")) "com.baidu.BaiduMap"
            else if (app.label.contains("腾讯")) "com.tencent.map"
            else ""
        }
        appendLog("Fusion Desktop launch: ${app.label} (id=${app.appId}, pkg=$pkg) -> ch=7236 (${w}x${h})")
        if (mapApp) {
            clusterMapNeedsRecovery = false
            updateState {
                copy(
                    centerVideoRotation = 0,
                    centerAppPkg = pkg,
                    scheme3Active = true,
                )
            }
            // User explicitly opened AMap on center screen: switch cluster to NAVI_CARD so ch=7246
            // never steals the singleTask AMap instance away from center ch=7236.
            if (prefs.clusterMapMode == ClusterMapMode.VIDEO_MAP && clusterController?.isProjectionActive() == true) {
                clusterController?.setMode(ClusterMapMode.NAVI_CARD)
            }
            launchMapOnChannel(
                app = app,
                width = w,
                height = h,
                targetCh = IccoaProto.Ports.RTSP_PRIMARY,
                reason = "fusion launch",
                guard = { !vivoDualSwapActive },
            )
            return
        }
        val keepNavigatingMapAlive = state.navi.navigating ||
            (prefs.vivoDesktopMode == VivoDesktopMode.FUSION_APPS_CLUSTER_MAP && clusterController?.isProjectionActive() == true)
        val stoppedMap = if (keepNavigatingMapAlive) {
            // Do NOT send InvokeApp(STOP) to AMap while navigating — that kills AMap and ends navigation.
            // Clear only the local primary-channel tracking so AMap can be seamlessly migrated to ch=7246.
            synchronized(mapStateLock) {
                mapChannelState.remove(IccoaProto.Ports.RTSP_PRIMARY)
                mapChannelAppId.remove(IccoaProto.Ports.RTSP_PRIMARY)
                mapChannelPkg.remove(IccoaProto.Ports.RTSP_PRIMARY)
            }
            synchronized(channelAppLock) {
                if (isMapPackageName(channelActiveAppPkg[IccoaProto.Ports.RTSP_PRIMARY].orEmpty())) {
                    channelActiveAppId.remove(IccoaProto.Ports.RTSP_PRIMARY)
                    channelActiveAppPkg.remove(IccoaProto.Ports.RTSP_PRIMARY)
                }
            }
            appendLog("Preserving live navigating AMap (skipping MAP STOP on ch=7236) for seamless cluster migration")
            false
        } else {
            stopMapOnChannel(IccoaProto.Ports.RTSP_PRIMARY, "non-map fusion launch")
        }
        val stoppedOther = stopNonMapAppOnChannel(IccoaProto.Ports.RTSP_PRIMARY, "non-map fusion launch")
        updateState { copy(centerAppPkg = pkg, scheme3Active = true) }
        val doStart: () -> Unit = {
            if (sessionActive && !vivoDualSwapActive) {
                sessionServer.sendNotifyCarToForeground(IccoaProto.Ports.RTSP_PRIMARY)
                sessionServer.sendInvokeMapOnCluster(
                    appId = app.appId,
                    packageName = pkg,
                    width = w,
                    height = h,
                    castChannelId = IccoaProto.Ports.RTSP_PRIMARY,
                )
                synchronized(channelAppLock) {
                    channelActiveAppId[IccoaProto.Ports.RTSP_PRIMARY] = app.appId
                    channelActiveAppPkg[IccoaProto.Ports.RTSP_PRIMARY] = pkg
                }
                primarySink.requestIdrFrame()
                mainHandler.postDelayed({
                    if (sessionActive && !vivoDualSwapActive) {
                        primarySink.requestIdrFrame()
                    }
                }, 350L)
                mainHandler.postDelayed({
                    if (sessionActive && !vivoDualSwapActive) {
                        primarySink.requestIdrFrame()
                    }
                }, 1000L)
                // Scheme 3 seamless handoff: when leaving AMap on center for a non-map app during active navigation,
                // automatically upgrade the cluster from NAVI_CARD to independent 3D VIDEO_MAP on ch=7246.
                if (prefs.vivoDesktopMode == VivoDesktopMode.FUSION_APPS_CLUSTER_MAP &&
                    prefs.clusterEnabled &&
                    (clusterController?.isProjectionActive() == true || state.navi.navigating)
                ) {
                    mainHandler.postDelayed({
                        if (sessionActive && !vivoDualSwapActive && !isMapActiveOnCenter() &&
                            (clusterController?.isProjectionActive() == true || state.navi.navigating)
                        ) {
                            appendLog("Scheme 3 handoff: center switched to non-map ($pkg) while navigating -> migrating live AMap to cluster VIDEO_MAP (ch=7246)")
                            clusterController?.setMode(ClusterMapMode.VIDEO_MAP)
                            if (clusterController?.isProjectionActive() != true) {
                                clusterController?.enableClusterProjection("方案 3：中控切离高德，自动切副屏独立地图")
                            }
                        }
                    }, 450L)
                }
            }
        }
        if (stoppedMap || stoppedOther) {
            mainHandler.postDelayed({ doStart() }, 300L)
        } else {
            doStart()
        }
    }

    /**
     * Called when ProjectionActivity moves to the background (e.g. user pressed Home or switched
     * to a native head-unit app). In Scheme 3, if AMap is actively navigating on center ch=7236,
     * seamlessly migrate the live AMap instance onto the instrument cluster ch=7246 (VIDEO_MAP)
     * without killing navigation.
     */
    fun onCenterProjectionForegrounded() {
        if (!centerProjectionBackgrounded) return
        centerProjectionBackgrounded = false
        if (!sessionActive) return
        val ch = if (vivoDualSwapActive) activeSecondaryPort else IccoaProto.Ports.RTSP_PRIMARY
        appendLog("ProjectionActivity foregrounded -> NotifyCarToForeground(ch=$ch)")
        sessionServer.sendNotifyCarToForeground(ch)
    }

    fun onCenterProjectionBackgrounded() {
        if (!sessionActive) return
        if (!vivoDualSwapActive &&
            prefs.vivoDesktopMode == VivoDesktopMode.FUSION_APPS_CLUSTER_MAP &&
            prefs.clusterEnabled
        ) {
            val navigating = state.navi.navigating || clusterController?.isProjectionActive() == true
            if (navigating && isMapActiveOnCenter()) {
                synchronized(mapStateLock) {
                    mapChannelState.remove(IccoaProto.Ports.RTSP_PRIMARY)
                    mapChannelAppId.remove(IccoaProto.Ports.RTSP_PRIMARY)
                    mapChannelPkg.remove(IccoaProto.Ports.RTSP_PRIMARY)
                }
                synchronized(channelAppLock) {
                    if (isMapPackageName(channelActiveAppPkg[IccoaProto.Ports.RTSP_PRIMARY].orEmpty())) {
                        channelActiveAppId.remove(IccoaProto.Ports.RTSP_PRIMARY)
                        channelActiveAppPkg.remove(IccoaProto.Ports.RTSP_PRIMARY)
                    }
                }
                updateState { copy(centerAppPkg = "") }
                appendLog("ProjectionActivity backgrounded while navigating -> migrating live AMap to cluster VIDEO_MAP (ch=7246)")
                clusterController?.setMode(ClusterMapMode.VIDEO_MAP)
                if (clusterController?.isProjectionActive() != true) {
                    clusterController?.enableClusterProjection("CarLink 退后台：高德自动切至仪表副屏")
                }
                return
            }
            if (clusterController?.isProjectionActive() == true && prefs.clusterMapMode == ClusterMapMode.VIDEO_MAP) {
                centerProjectionBackgrounded = true
                sessionServer.sendNotifyCarToBackground(IccoaProto.Ports.RTSP_PRIMARY)
                return
            }
        }
        centerProjectionBackgrounded = true
        val ch = if (vivoDualSwapActive) activeSecondaryPort else IccoaProto.Ports.RTSP_PRIMARY
        appendLog("ProjectionActivity backgrounded -> NotifyCarToBackground + PauseCast (ch=$ch)")
        sessionServer.sendNotifyCarToBackground(ch)
        sessionServer.sendPauseCast(ch)
    }

    private val inertialSensorManager by lazy { context.getSystemService(android.hardware.SensorManager::class.java) }
    private val inertialSensorListener = object : android.hardware.SensorEventListener {
        override fun onAccuracyChanged(sensor: android.hardware.Sensor, accuracy: Int) = Unit

        override fun onSensorChanged(event: android.hardware.SensorEvent) {
            if (!sessionActive || !sessionServer.isSensorConnected() || event.values.size < 3) return
            val (x, y, z) = event.values
            when (event.sensor.type) {
                android.hardware.Sensor.TYPE_GYROSCOPE ->
                    sessionServer.sendSensorGyroScope(x.toDouble(), y.toDouble(), z.toDouble())
                android.hardware.Sensor.TYPE_ACCELEROMETER ->
                    sessionServer.sendSensorAcceleration(x.toDouble(), y.toDouble(), z.toDouble())
            }
        }
    }

    private fun startSensorReporter() {
        stopSensorReporter()
        lastReportedNightMode = null
        lastReportedGear = -1
        lastReportedSpeedKmh = -1
        lastReportedGpsTimeMs = 0L
        inertialSensorManager?.let { manager ->
            for (type in listOf(android.hardware.Sensor.TYPE_GYROSCOPE, android.hardware.Sensor.TYPE_ACCELEROMETER)) {
                manager.getDefaultSensor(type)?.let { sensor ->
                    manager.registerListener(inertialSensorListener, sensor, 200_000, mainHandler)
                }
            }
        }
        mainHandler.postDelayed(sensorReportTask, 800L)
    }

    private fun stopSensorReporter() {
        inertialSensorManager?.unregisterListener(inertialSensorListener)
        mainHandler.removeCallbacks(sensorReportTask)
    }

    private fun isNightModeActive(): Boolean = when (prefs.nightMode) {
        2 -> true
        1 -> false
        else -> {
            val mask = context.resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK
            mask == android.content.res.Configuration.UI_MODE_NIGHT_YES
        }
    }

    @Suppress("MissingPermission")
    private fun reportVehicleSensorsOnce() {
        if (!sessionActive || !sessionServer.isSensorConnected()) return

        val isNight = isNightModeActive()
        if (lastReportedNightMode != isNight) {
            lastReportedNightMode = isNight
            sessionServer.sendNotifySwitchDayOrNight(isNight = isNight)
            sessionServer.sendSensorDayNight(isNight = isNight, backupLampOn = false)
            appendLog("SENSOR/CTRL TX dayNight=${if (isNight) "NIGHT" else "DAY"}")
        }

        val telemetry = clusterController?.getLatestTelemetry()
        val speedKmh = telemetry?.speedKmh?.toInt()?.coerceIn(0, 260) ?: 0
        val gear = if (speedKmh > 0) IccoaProto.GearState.DRIVE else IccoaProto.GearState.UNKNOWN
        if (gear != lastReportedGear || kotlin.math.abs(speedKmh - lastReportedSpeedKmh) >= 2) {
            lastReportedGear = gear
            lastReportedSpeedKmh = speedKmh
            sessionServer.sendSensorGear(gearState = gear, speedKmh = speedKmh)
        }

        val hasFine = context.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        val hasCoarse = context.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return
        try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager ?: return
            val loc = (if (hasFine) lm.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER) else null)
                ?: lm.getLastKnownLocation(android.location.LocationManager.NETWORK_PROVIDER)
                ?: return
            if (loc.time > lastReportedGpsTimeMs || (System.currentTimeMillis() - lastReportedGpsTimeMs) >= 5000L) {
                lastReportedGpsTimeMs = if (loc.time > 0L) loc.time else System.currentTimeMillis()
                val gpsSpeedKmh = if (loc.hasSpeed()) (loc.speed * 3.6f).toInt().coerceIn(0, 260) else speedKmh
                val heading = if (loc.hasBearing()) loc.bearing.toInt().coerceIn(0, 359) else 0
                sessionServer.sendSensorGps(
                    altitude = if (loc.hasAltitude()) loc.altitude else 0.0,
                    latitude = loc.latitude,
                    longitude = loc.longitude,
                    speedKmh = gpsSpeedKmh,
                    headingDeg = heading,
                    timestampMs = lastReportedGpsTimeMs,
                )
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * External launch entry from native Lynk&Co OEM launcher (`ecarx.launcher3`).
     * Automatically ensures Scheme 3 (ch=7236 for center Fusion app, ch=7246 reserved for cluster AMap)
     * and launches the requested phone app.
     */
    fun launchExternalFusionApp(appId: Int, packageName: String, label: String): Boolean {
        if (!sessionActive) return false
        val matched = fusionApps.firstOrNull { it.appId == appId }
            ?: fusionApps.firstOrNull { packageName.isNotBlank() && it.packageName == packageName }
            ?: IccoaProto.PhoneAppInfo(appId = appId, category = 17, label = label, packageName = packageName)
        val isCarLauncher = matched.appId == 12 || matched.packageName == "com.vivo.carlauncher" || matched.label.contains("智能车载")
        if (!isCarLauncher && vivoDualSwapActive) {
            setVivoDesktopMode(VivoDesktopMode.FUSION_APPS_CLUSTER_MAP)
            // Wait for Scheme 2 com.vivo.carlauncher RTSP TEARDOWN before invoking the target app on ch=7236
            mainHandler.postDelayed({
                if (sessionActive && !vivoDualSwapActive) {
                    invokeFusionApp(matched)
                }
            }, 450L)
            return true
        }
        invokeFusionApp(matched)
        return true
    }

    fun refreshPairing() {
        if (!started) {
            ensureStarted()
            return
        }
        if (sessionActive) return
        cancelDelayedBleResume()
        reconnectFailureStreak = ReconnectBackoff.resetStreak()
        appendLog("Manual pairing refresh requested (backoff reset)")
        ensureWirelessReady()
        bleServer.restartAdvertise(regeneratePin = true)
    }

    fun disconnectSession() {
        appendLog("disconnectSession requested")
        sessionServer.sendDisconnect()
        onSessionEnded("已主动断开连接")
    }

    private fun requestPrimarySinkIdr() {
        primarySink.requestIdrFrame()
    }

    private fun requestClusterSinkIdr() {
        clusterSink.requestIdrFrame()
    }

    private fun applySinkSurfaces() {
        appendLog("applySinkSurfaces(swap=$vivoDualSwapActive): centerSurface=$centerSurface (${centerW}x$centerH), clusterSurface=$clusterSurface (${clusterW}x$clusterH)")
        if (vivoDualSwapActive) {
            // Scheme 2: detach primarySink BEFORE attaching centerSurface to clusterSink
            primarySink.attachSurface(null, centerW, centerH)
            clusterSink.attachSurface(centerSurface, centerW, centerH)
        } else {
            // Scheme 3: detach clusterSink BEFORE attaching centerSurface to primarySink
            // to avoid MediaCodec nativeWindowConnect(-22) surface ownership conflict
            clusterSink.attachSurface(clusterSurface, clusterW, clusterH)
            primarySink.attachSurface(centerSurface, centerW, centerH)
        }
    }

    fun attachCenterSurface(surface: Surface?, width: Int, height: Int) {
        centerSurface = surface
        if (width > 0 && height > 0) {
            centerW = width
            centerH = height
        }
        applySinkSurfaces()
        if (surface != null && surface.isValid && sessionActive && sessionServer.sessionCompat1x && state.phase == LinkPhase.CASTING) {
            sessionServer.sendNotifyCarToForeground(IccoaProto.Ports.RTSP_PRIMARY)
        }
    }

    /**
     * Updates center Surface pixel dimensions on layout resize without re-sending
     * NotifyCarToForeground or recreating an already-valid MediaCodec surface.
     */
    fun rebindCenterSurfaceSize(surface: Surface?, width: Int, height: Int) {
        if (surface == null || !surface.isValid || width <= 0 || height <= 0) return
        if (ScreenSizePolicy.needsRenegotiation(width, height, centerW, centerH)) {
            appendLog("Center surface resized: ${centerW}x$centerH -> ${width}x$height")
            centerW = width
            centerH = height
            if (centerSurface === surface) {
                applySinkSurfaces()
            }
        }
    }

    fun attachClusterSurface(surface: Surface?, width: Int, height: Int) {
        clusterSurface = surface
        if (width > 0 && height > 0) {
            clusterW = width
            clusterH = height
        }
        applySinkSurfaces()
    }

    /**
     * Triggers ICCOA 2.0 native dual-stream:
     * - On vivo dual-swap: ch=7246 hosts vivo智能车载 on center, ch=7236 hosts independent cluster MAP.
     * - On generic 2.0: ch=7236 on center, ch=7246 for dedicated cluster MAP.
     */
    fun requestNativeDualStreamMap(width: Int, height: Int) {
        clusterW = width.coerceAtLeast(1280)
        clusterH = height.coerceAtLeast(480)
        if (!sessionActive) {
            appendLog("ICCOA 2.0 dual-stream channel 2 (7246/15560) armed & waiting for phone")
            return
        }
        if (clusterSink.isRtspConnected()) {
            secondaryChannelGranted = true
            val secPort = activeSecondaryPort
            val map = discoveredMapApp
            val mapPkg = resolveMapIdentity(map).second
            appendLog("Reusing active SECRTSP:$secPort -> foreground + InvokeApp(${map?.label ?: "高德地图"}, pkg=$mapPkg) + IDR")
            launchMapOnChannel(
                app = map,
                width = 1280,
                height = 480,
                targetCh = secPort,
                reason = "cluster request",
                guard = {
                    !vivoDualSwapActive &&
                        (clusterController?.isProjectionActive() == true || state.navi.navigating)
                },
            )
            return
        }
        secondaryChannelGranted = false
        requestClusterChannel()
        mainHandler.postDelayed({
            if (sessionActive && !clusterSink.isRtspConnected()) {
                appendLog("SECRTSP:7246 not connected within 5s -> switching cluster to NAVI_CARD dual-screen mode")
                clusterController?.onSecondaryStreamUnavailable()
            }
        }, 5000L)
    }

    fun switchVideoTarget(target: VideoTarget) {
        updateState { copy(videoTarget = target) }
        if (target == VideoTarget.CLUSTER) {
            requestNativeDualStreamMap(clusterW, clusterH)
        } else {
            // NEVER send InvokeApp(STOP) to AMap on ch=7246 while navigating or returning map to center:
            // vivo's STOP kills com.autonavi.minimap and terminates active navigation!
            // Clear only local secondary tracking so AMap stays alive and can be reparented cleanly.
            val keepAlive = state.navi.navigating ||
                prefs.vivoDesktopMode == VivoDesktopMode.FUSION_APPS_CLUSTER_MAP
            if (keepAlive) {
                synchronized(mapStateLock) {
                    mapChannelState.remove(activeSecondaryPort)
                    mapChannelAppId.remove(activeSecondaryPort)
                    mapChannelPkg.remove(activeSecondaryPort)
                }
                synchronized(channelAppLock) {
                    if (isMapPackageName(channelActiveAppPkg[activeSecondaryPort].orEmpty())) {
                        channelActiveAppId.remove(activeSecondaryPort)
                        channelActiveAppPkg.remove(activeSecondaryPort)
                    }
                }
                appendLog("Video target -> center (preserved live MAP on ch=$activeSecondaryPort without STOP)")
            } else {
                stopMapOnChannel(activeSecondaryPort, "video target -> center")
            }
        }
    }

    fun needsClusterMapRecovery(): Boolean = clusterMapNeedsRecovery

    fun sendTouchEvent(event: MotionEvent, viewW: Int, viewH: Int) {
        val targetCh = if (vivoDualSwapActive) activeSecondaryPort else IccoaProto.Ports.RTSP_PRIMARY
        val srcW = if (decodedVideoW > 0) decodedVideoW else lastVideoW
        val srcH = if (decodedVideoH > 0) decodedVideoH else lastVideoH
        // Align UIBC touch rotation with +90° CW upright TextureView rendering (phone top on LEFT edge -> rot=3)
        val rawRot = if (vivoDualSwapActive) 0 else state.centerVideoRotation
        val isRotatedPortraitBuf = !vivoDualSwapActive &&
            srcW in 720..1440 && srcH in 320..680 && (srcW.toFloat() / srcH.toFloat()) >= 1.95f
        val rot = if (rawRot == 0 && isRotatedPortraitBuf) 3 else rawRot
        uibcClient.sendTouch(
            event = event,
            viewW = viewW,
            viewH = viewH,
            sourceW = srcW,
            sourceH = srcH,
            channelPort = targetCh,
            rotation = rot,
        )
    }

    fun sendMediaKeyCode(customKeyCode: Int) {
        if (!sessionActive) return
        val targetCh = if (vivoDualSwapActive) activeSecondaryPort else IccoaProto.Ports.RTSP_PRIMARY
        sessionServer.sendCustomKey(0, customKeyCode, targetCh)
        sessionServer.sendCustomKey(1, customKeyCode, targetCh)
    }

    fun updateClusterStatus(displayLabel: String, dimActive: Boolean) {
        updateState { copy(clusterDisplayLabel = displayLabel, clusterDimActive = dimActive) }
    }

    fun injectDemoNavigationForTest() {
        val demo = NaviSnapshot(
            navigating = true,
            distance = "350",
            distanceUnit = "米",
            operation = "前方右转",
            where = "进入 申昆路",
            title1 = "距目的地 4.2 公里",
            title2 = "预计 12 分钟到达",
            updatedAtMs = System.currentTimeMillis(),
        )
        updateState { copy(navi = demo) }
        clusterController?.onNavigationUpdated(demo)
        appendLog("Injected test navigation snapshot to cluster")
    }

    fun stopDemoNavigationForTest() {
        val endNav = NaviSnapshot(navigating = false, updatedAtMs = System.currentTimeMillis())
        updateState { copy(navi = endNav) }
        clusterController?.onNavigationUpdated(endNav)
        appendLog("Injected test navigation STOP (nav=false)")
    }

    private fun enqueueMissingAppIcons(apps: List<IccoaProto.PhoneAppInfo>) {
        var shouldKick = false
        synchronized(iconFetchLock) {
            for (app in apps.take(36)) {
                if (app.appId <= 0 || app.label.isBlank()) continue
                if (app.iconBytes != null && app.iconBytes.isNotEmpty()) continue
                if (requestedIconAppIds.add(app.appId)) {
                    pendingIconAppIds.addLast(app.appId)
                }
            }
            if (!iconBatchInFlight && pendingIconAppIds.isNotEmpty()) {
                iconBatchInFlight = true
                shouldKick = true
            }
        }
        if (shouldKick) {
            mainHandler.postDelayed({ dispatchNextIconBatch() }, 1200L)
        }
    }

    private fun dispatchNextIconBatch() {
        if (!sessionActive) {
            resetIconFetchQueue()
            return
        }
        val batch = ArrayList<Int>(4)
        synchronized(iconFetchLock) {
            while (batch.size < 4 && pendingIconAppIds.isNotEmpty()) {
                batch.add(pendingIconAppIds.removeFirst())
            }
            if (batch.isEmpty()) {
                iconBatchInFlight = false
                iconBatchTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                iconBatchTimeoutRunnable = null
                return
            }
            iconBatchInFlight = true
        }
        iconBatchTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        val timeout = Runnable {
            appendLog("AppDetail batch timeout -> advancing to next batch")
            onAppDetailBatchCompleted()
        }
        iconBatchTimeoutRunnable = timeout
        mainHandler.postDelayed(timeout, 12_000L)
        sessionServer.sendGetAppDetailInfo(batch)
    }

    private fun onAppDetailBatchCompleted() {
        val hasMore: Boolean
        synchronized(iconFetchLock) {
            iconBatchTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            iconBatchTimeoutRunnable = null
            hasMore = pendingIconAppIds.isNotEmpty() && sessionActive
            if (!hasMore) {
                iconBatchInFlight = false
            }
        }
        if (hasMore) {
            mainHandler.postDelayed({ dispatchNextIconBatch() }, 150L)
        }
    }

    private fun resetIconFetchQueue() {
        synchronized(iconFetchLock) {
            iconBatchTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            iconBatchTimeoutRunnable = null
            pendingIconAppIds.clear()
            requestedIconAppIds.clear()
            iconBatchInFlight = false
        }
    }

    private fun onSessionEnded(reason: String) {
        callState = IccoaProto.CallState.UNKNOWN
        if (!sessionActive && state.phase != LinkPhase.CONNECTED && state.phase != LinkPhase.CASTING) {
            appendLog("Session end ignored (already disconnected): $reason")
            return
        }
        appendLog("Session ended: $reason")
        sessionActive = false
        stopSensorReporter()
        centerProjectionBackgrounded = false
        decodedVideoW = 0
        decodedVideoH = 0
        decodedSecondaryW = 0
        decodedSecondaryH = 0
        secondaryChannelGranted = false
        secondaryChannelRequested = false
        clusterMapNeedsRecovery = false
        naviInfoSeenInSession = false
        lastMapAppSeenMs = 0L
        lastScheme2InvokeMs = 0L
        vivoDualSwapActive = false
        synchronized(mapStateLock) {
            mapLaunchGeneration++
            mapChannelState.clear()
            mapChannelAppId.clear()
            mapChannelPkg.clear()
            pendingMapLaunchChannel = 0
            pendingMapLaunchUntil = 0L
        }
        synchronized(channelAppLock) {
            channelActiveAppId.clear()
            channelActiveAppPkg.clear()
        }
        resetIconFetchQueue()
        // Keep cached fusionApps across disconnects so quick reconnect & drawer retain app entries
        applySinkSurfaces()
        FusionAppsProvider.notifyUpdated(context, connected = false, appCount = fusionApps.size)
        uibcClient.disconnect()
        primarySink.resetSession()
        clusterSink.resetSession()
        emptyMedia.stopSilentHold()
        aoaTransport.resumeAfterWirelessSession()
        clusterController?.onSessionDisconnected()

        // Ported from MiAuto VideoStarvationPolicy & ReconnectBackoff:
        // 1) Advise once after 3 consecutive authenticated sessions with 0 video frames
        // 2) Exponentially back off BLE re-advertising (1.2s -> 2.4s -> 4.8s -> 8.0s) after
        //    abnormal wireless drops so phone-side P2P/Wi-Fi teardown does not collide with retries
        starvedSessionStreak = VideoStarvationPolicy.nextStreak(
            current = starvedSessionStreak,
            reachedHandshake = sessionReachedAuth,
            renderedAnyFrame = renderedAnyFrameInSession,
        )
        val starvationAdvice = if (VideoStarvationPolicy.shouldAdvise(starvedSessionStreak)) {
            appendLog("WARN: 连续 $starvedSessionStreak 次握手成功但未收到视频帧，建议切换 5GHz/P2P 通道或将帧率降至 30 FPS")
            "连续多次连接后无视频流，建议在设置中切至「仅 P2P」或 30 FPS 后重试"
        } else {
            null
        }
        val wirelessFail = ReconnectBackoff.isWirelessBringupFailure(reason, renderedAnyFrameInSession)
        reconnectFailureStreak = ReconnectBackoff.streakAfterFailure(reconnectFailureStreak, wirelessFail)
        val resumeDelayMs = if (wirelessFail) {
            ReconnectBackoff.nextDelayMs(true, reconnectFailureStreak)
        } else {
            0L
        }
        sessionReachedAuth = false
        renderedAnyFrameInSession = false

        appendLog("Session cleanup done -> BLE resume in ${resumeDelayMs}ms (wirelessFail=$wirelessFail streak=$reconnectFailureStreak starved=$starvedSessionStreak)")
        val backoffDetail = if (resumeDelayMs > 0L) {
            val sec = String.format(Locale.US, "%.1f", resumeDelayMs / 1000.0)
            starvationAdvice ?: "$reason（${sec}s 后自动恢复广播）"
        } else {
            starvationAdvice ?: reason
        }
        updateState {
            copy(
                phase = if (resumeDelayMs > 0L) LinkPhase.INITIALIZING else LinkPhase.ADVERTISING,
                peerDeviceId = "",
                progress = 0,
                activeMapApp = false,
                activeAppName = "",
                videoTarget = VideoTarget.CENTER,
                music = MusicSnapshot(),
                phoneState = PhoneStateSnapshot(),
                mirrorState = -1,
                statusDetail = backoffDetail,
            )
        }
        cancelDelayedBleResume()
        if (resumeDelayMs > 0L) {
            val task = Runnable {
                delayedResumeBleRunnable = null
                if (started && !sessionActive) {
                    bleServer.resumeAfterSession()
                }
            }
            delayedResumeBleRunnable = task
            mainHandler.postDelayed(task, resumeDelayMs)
        } else {
            bleServer.resumeAfterSession()
        }
    }

    private fun buildCarConfigSpec(): IccoaProto.CarConfigSpec {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        val rawW = maxOf(dm.widthPixels, dm.heightPixels)
        val rawH = minOf(dm.widthPixels, dm.heightPixels)
        val w = if (rawW >= 1920) rawW else 1920
        val h = if (rawH >= 1080) rawH else 1080
        lastVideoW = w
        lastVideoH = h
        val realMac = CarIdentityPolicy.resolveCarIdBytes(context)
        val safeDefaultChannel = VendorCompatPolicy.selectSafeOperatingChannel(
            preferredChannel = prefs.wifi24gChannel,
            phoneStaChannel = bleServer.lastClientInfo.channel,
            phoneBand = bleServer.lastClientInfo.band,
        )
        return IccoaProto.CarConfigSpec(
            carBrMac = realMac,
            screenWidth = 1920,
            screenHeight = 1080,
            dpi = prefs.dpi,
            videoWidth = 1920,
            videoHeight = 1080,
            fps = prefs.fps,
            supportP2p = prefs.wirelessMode != WirelessMode.SOFTAP_ONLY,
            supportSoftAp = prefs.wirelessMode != WirelessMode.P2P_ONLY,
            defaultChannel = safeDefaultChannel,
            sdkVersion = if (sessionServer.sessionCompat1x) "v1.5.3-202312071948-d8ad20b" else "2.0.0-lynkco-820a",
            workModes = if (sessionServer.sessionCompat1x) {
                IccoaProto.WorkModes.NORMAL_CAST
            } else {
                IccoaProto.WorkModes.LYNKCO_DUAL_STREAM_DEFAULT
            },
            supportLowLatencyDecodingMode = !sessionServer.sessionCompat1x,
            realDpi = prefs.dpi,
        )
    }

    private fun loadLastPairedPin(): String? {
        return context.getSharedPreferences("lynkco_carlink_keys", Context.MODE_PRIVATE)
            .getString("last_paired_pin", null)
    }

    private fun saveLastPairedPin(pin: String) {
        if (pin.length == 6 && pin != "000000") {
            context.getSharedPreferences("lynkco_carlink_keys", Context.MODE_PRIVATE)
                .edit()
                .putString("last_paired_pin", pin)
                .apply()
        }
    }

    private fun loadBleLinkKey(phoneId: String): ByteArray? {
        if (phoneId.isBlank()) return null
        val b64 = context.getSharedPreferences("lynkco_carlink_keys", Context.MODE_PRIVATE)
            .getString("ble_link_key_$phoneId", null) ?: return null
        return try {
            Base64.decode(b64, Base64.NO_WRAP).takeIf { it.size == 32 }
        } catch (_: Throwable) {
            null
        }
    }

    private fun saveBleLinkKey(phoneId: String, key: ByteArray) {
        if (phoneId.isBlank() || key.size != 32) return
        context.getSharedPreferences("lynkco_carlink_keys", Context.MODE_PRIVATE)
            .edit()
            .putString("ble_link_key_$phoneId", Base64.encodeToString(key, Base64.NO_WRAP))
            .apply()
    }

    private fun loadOrCreateAuthKeyPair(): KeyPair {
        val sp = context.getSharedPreferences("lynkco_carlink_keys", Context.MODE_PRIVATE)
        val pubB64 = sp.getString("auth_pub", null)
        val privB64 = sp.getString("auth_priv", null)
        if (!pubB64.isNullOrEmpty() && !privB64.isNullOrEmpty()) {
            try {
                return IccoaCrypto.decodeEcKeyPair(
                    Base64.decode(pubB64, Base64.NO_WRAP),
                    Base64.decode(privB64, Base64.NO_WRAP),
                )
            } catch (_: Throwable) {
            }
        }
        val kp = IccoaCrypto.generateEcKeyPair()
        sp.edit()
            .putString("auth_pub", Base64.encodeToString(kp.public.encoded, Base64.NO_WRAP))
            .putString("auth_priv", Base64.encodeToString(kp.private.encoded, Base64.NO_WRAP))
            .apply()
        return kp
    }

    private fun readCcdBytes(): ByteArray = try {
        context.assets.open("ccd.data").use { it.readBytes() }
    } catch (_: Throwable) {
        ByteArray(0)
    }

    private fun updateState(transform: CarLinkState.() -> CarLinkState) {
        val prev = state
        val next = synchronized(stateLock) {
            val updated = state.transform()
            state = updated
            updated
        }
        if (prev.phase != next.phase || prev.peerDeviceId != next.peerDeviceId) {
            appendLog("State: ${prev.phase} -> ${next.phase}, peer=${next.peerDeviceId.ifEmpty { "-" }}, detail=${next.statusDetail}")
        }
        mainHandler.post { listeners.forEach { it.onStateChanged(next) } }
    }

    fun appendLog(msg: String) {
        val line = "${timeFmt.format(Date())}  $msg"
        Log.i(TAG, msg)
        DiagnosticLogger.persist("I", TAG, msg)
        synchronized(logBuffer) {
            if (logBuffer.size >= MAX_LOG_LINES) logBuffer.removeFirst()
            logBuffer.addLast(line)
        }
        mainHandler.post { listeners.forEach { it.onLogAppended(line) } }
    }

    companion object {
        private const val TAG = "LynkcoCarLink20"
        private const val MAX_LOG_LINES = 2000
        private const val SENSOR_REPORT_INTERVAL_MS = 2000L

        /**
         * Xiaomi CarWith's native `libmicastcore.so` (`RTPSender::queueTSPackets`) asserts
         * `mRTPMode != TRANSPORT_UDP` and aborts with SIGABRT if UDP-RTP is negotiated.
         * Use RFC 4571 TCP-RTP for Xiaomi/Redmi/POCO phones while keeping UDP-RTP for vivo/OPPO.
         */
        internal fun shouldUseTcpRtp(
            manufacturer: String,
            model: String,
            productName: String = "",
        ): Boolean = VendorCompatPolicy.useTcpRtp(
            VendorCompatPolicy.detectVendor(manufacturer, model, productName),
        )
    }
}
