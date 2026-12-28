package com.lynkco.carlink.config

import android.content.Context
import android.content.SharedPreferences

enum class ClusterMapMode(val label: String) {
    /** 模式 A：切到地图或一键上仪表时，将视频流直投到仪表副屏（全屏实时地图） */
    VIDEO_MAP("地图画面直投仪表"),

    /** 模式 B：中控保留完整 CarLink 画面，仪表副屏渲染导航卡片 + TBT 同步 */
    NAVI_CARD("双屏协同（仪表导航卡）");

    companion object {
        fun fromName(name: String?): ClusterMapMode =
            values().firstOrNull { it.name == name } ?: VIDEO_MAP
    }
}

enum class ClusterTheme(val label: String, val accentColor: Int) {
    FIGHTER_HUD("战斗机 HUD", 0xFF4ADE80.toInt()),
    NORDIC_ZEN("北欧极简", 0xFF38BDF8.toInt()),
    CYBER_MECHA("赛博霓虹", 0xFF00F0FF.toInt()),
    GT_TWIN_DIAL("经典 GT 双表", 0xFFDAB45C.toInt()),
    WTCR_RACING("领克赛道 WTCR", 0xFFFF661A.toInt()),
    SYNTHWAVE_VINYL("复古合成波", 0xFFF43FB4.toInt()),
    EVA_MECHA("机甲战术舱", 0xFFF59E0B.toInt()),
    ORIENTAL_INK("青绿夜山水", 0xFF2DD4BF.toInt()),
    LIQUID_NEBULA("流体星云玻璃", 0xFFA855F7.toInt());

    companion object {
        fun fromName(name: String?): ClusterTheme =
            values().firstOrNull { it.name == name } ?: FIGHTER_HUD
    }
}

enum class WirelessMode(val label: String) {
    SOFTAP_ONLY("仅车机热点"),
    SOFTAP_AND_P2P("车机热点 + P2P 兜底（推荐）"),
    P2P_ONLY("仅 Wi-Fi P2P（253 IP）");

    companion object {
        fun fromName(name: String?): WirelessMode =
            values().firstOrNull { it.name == name } ?: SOFTAP_AND_P2P
    }
}

enum class VivoDesktopMode(val label: String) {
    /** 方案 2：中控跑完整横屏 vivo 智能车载桌面 (ch=7246)，仪表显示领克导航卡（锁屏/切微信常显） */
    CAR_LAUNCHER_NAVI_CARD("智能车载桌面 + 仪表导航卡"),

    /** 方案 3：中控提供真图标融合应用面板 (ch=7236)，仪表独占真虚拟屏高德地图 (ch=7246) */
    FUSION_APPS_CLUSTER_MAP("融合应用桌面 + 仪表独立高德");

    companion object {
        fun fromName(name: String?): VivoDesktopMode =
            values().firstOrNull { it.name == name } ?: CAR_LAUNCHER_NAVI_CARD
    }
}

class CarLinkPrefs(context: Context) {

    private val appContext: Context = context.applicationContext ?: context
    private val sp: SharedPreferences =
        appContext.getSharedPreferences("lynkco_carlink_prefs", Context.MODE_PRIVATE)

    var carName: String
        get() = sp.getString(KEY_CAR_NAME, "Lynk&Co 820A").orEmpty().ifBlank { "Lynk&Co 820A" }
        set(value) {
            val v = value.trim().ifEmpty { "Lynk&Co 820A" }
            sp.edit().putString(KEY_CAR_NAME, v).apply()
        }

    var wirelessMode: WirelessMode
        get() = WirelessMode.fromName(sp.getString(KEY_WIRELESS_MODE, WirelessMode.SOFTAP_AND_P2P.name))
        set(value) = sp.edit().putString(KEY_WIRELESS_MODE, value.name).apply()

    /** 优先 5GHz 信道 149（5745 MHz，零蓝牙同频干扰、无花屏）；如需 2.4GHz 可选 1 / 6 / 11 */
    var wifi24gChannel: Int
        get() = sp.getInt(KEY_WIFI_24G_CHANNEL, 149)
        set(value) = sp.edit().putInt(KEY_WIFI_24G_CHANNEL, value).apply()

    var fps: Int
        get() = sp.getInt(KEY_FPS, 60)
        set(value) = sp.edit().putInt(KEY_FPS, value.coerceIn(30, 60)).apply()

    var dpi: Int
        get() = sp.getInt(KEY_DPI, 240)
        set(value) = sp.edit().putInt(KEY_DPI, value.coerceIn(120, 480)).apply()

    var clusterEnabled: Boolean
        get() = sp.getBoolean(KEY_CLUSTER_ENABLED, true)
        set(value) = sp.edit().putBoolean(KEY_CLUSTER_ENABLED, value).apply()

    var clusterMapMode: ClusterMapMode
        get() = ClusterMapMode.fromName(sp.getString(KEY_CLUSTER_MODE, ClusterMapMode.VIDEO_MAP.name))
        set(value) = sp.edit().putString(KEY_CLUSTER_MODE, value.name).apply()

    /** 仪表副屏视觉主题：极简全景 / 战斗机 HUD / 赛博霓虹机甲 / 超跑双翼圆表 */
    var clusterTheme: ClusterTheme
        get() = ClusterTheme.fromName(sp.getString(KEY_CLUSTER_THEME, ClusterTheme.FIGHTER_HUD.name))
        set(value) = sp.edit().putString(KEY_CLUSTER_THEME, value.name).apply()

    var autoRouteMapToCluster: Boolean
        get() = sp.getBoolean(KEY_AUTO_MAP_CLUSTER, true)
        set(value) = sp.edit().putBoolean(KEY_AUTO_MAP_CLUSTER, value).apply()

    var sendAmapFirstFrameCompat: Boolean
        get() = sp.getBoolean(KEY_AMAP_COMPAT, true)
        set(value) = sp.edit().putBoolean(KEY_AMAP_COMPAT, value).apply()

    /** 副屏地图缩放百分比：80..220（默认 116%） */
    var clusterZoomPercent: Int
        get() = sp.getInt(KEY_CLUSTER_ZOOM, DEFAULT_CLUSTER_ZOOM).coerceIn(80, 220)
        set(value) = sp.edit().putInt(KEY_CLUSTER_ZOOM, value.coerceIn(80, 220)).apply()

    /** 副屏地图水平偏移 X（px）：-450..450（默认 +40，让地图车标落在 D/E/F 右侧中央黄金区） */
    var clusterOffsetX: Int
        get() = sp.getInt(KEY_CLUSTER_OFFSET_X, DEFAULT_CLUSTER_OFFSET_X).coerceIn(-450, 450)
        set(value) = sp.edit().putInt(KEY_CLUSTER_OFFSET_X, value.coerceIn(-450, 450)).apply()

    /** 副屏地图垂直偏移 Y（px）：-300..300（默认 +20） */
    var clusterOffsetY: Int
        get() = sp.getInt(KEY_CLUSTER_OFFSET_Y, DEFAULT_CLUSTER_OFFSET_Y).coerceIn(-300, 300)
        set(value) = sp.edit().putInt(KEY_CLUSTER_OFFSET_Y, value.coerceIn(-300, 300)).apply()

    /** 副屏左右领克暗角渐变遮罩开关 */
    var clusterVignetteEnabled: Boolean
        get() = sp.getBoolean(KEY_CLUSTER_VIGNETTE, true)
        set(value) = sp.edit().putBoolean(KEY_CLUSTER_VIGNETTE, value).apply()

    var parallelCarWith: Boolean
        get() = sp.getBoolean("parallel_carwith", false)
        set(value) = sp.edit().putBoolean("parallel_carwith", value).apply()

    /** 低版本手机兼容模式：开启后 BLE 广播 1.0 且不声明 2.0 融合双流位（默认关闭，走 ICCOA 2.0/3.0） */
    var protocolCompat10: Boolean
        get() = sp.getBoolean(KEY_PROTOCOL_COMPAT_10, false)
        set(value) = sp.edit().putBoolean(KEY_PROTOCOL_COMPAT_10, value).apply()

    /** 开机自启：车机上电/启动完成自动拉起服务与界面（双写 DE 设备保护存储，兼容 FBE 加密车机） */
    var autoStartOnBoot: Boolean
        get() = sp.getBoolean(KEY_AUTO_START_ON_BOOT, false)
        set(value) {
            sp.edit().putBoolean(KEY_AUTO_START_ON_BOOT, value).commit()
            try {
                appContext.createDeviceProtectedStorageContext()
                    .getSharedPreferences(DE_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_AUTO_START_ON_BOOT, value)
                    .commit()
            } catch (_: Throwable) {
            }
        }

    /** vivo 2.0/3.0 双流布局模式（支持运行时即时切换） */
    var vivoDesktopMode: VivoDesktopMode
        get() = VivoDesktopMode.fromName(sp.getString(KEY_VIVO_DESKTOP_MODE, VivoDesktopMode.CAR_LAUNCHER_NAVI_CARD.name))
        set(value) = sp.edit().putString(KEY_VIVO_DESKTOP_MODE, value.name).apply()

    /** 日夜模式持久化（AppCompatDelegate.MODE_NIGHT_*） */
    var nightMode: Int
        get() = sp.getInt(KEY_NIGHT_MODE, -1) // -1 = MODE_NIGHT_FOLLOW_SYSTEM
        set(value) = sp.edit().putInt(KEY_NIGHT_MODE, value).apply()

    /** 真全屏沉浸模式（隐藏顶部状态栏与底部 Dock 栏，默认开启） */
    var immersiveFullscreen: Boolean
        get() = sp.getBoolean(KEY_IMMERSIVE_FULLSCREEN, true)
        set(value) = sp.edit().putBoolean(KEY_IMMERSIVE_FULLSCREEN, value).apply()

    fun resetClusterViewport() {
        clusterZoomPercent = DEFAULT_CLUSTER_ZOOM
        clusterOffsetX = DEFAULT_CLUSTER_OFFSET_X
        clusterOffsetY = DEFAULT_CLUSTER_OFFSET_Y
        clusterVignetteEnabled = true
    }

    fun diagnosticDump(): String = buildString {
        appendLine("carName=$carName")
        appendLine("wirelessMode=$wirelessMode")
        appendLine("wifi24gChannel=$wifi24gChannel")
        appendLine("fps=$fps")
        appendLine("dpi=$dpi")
        appendLine("clusterEnabled=$clusterEnabled")
        appendLine("clusterMapMode=$clusterMapMode")
        appendLine("clusterTheme=$clusterTheme")
        appendLine("autoRouteMapToCluster=$autoRouteMapToCluster")
        appendLine("sendAmapFirstFrameCompat=$sendAmapFirstFrameCompat")
        appendLine("vivoDesktopMode=$vivoDesktopMode")
        appendLine("clusterZoomPercent=$clusterZoomPercent")
        appendLine("clusterOffsetX=$clusterOffsetX")
        appendLine("clusterOffsetY=$clusterOffsetY")
        appendLine("clusterVignetteEnabled=$clusterVignetteEnabled")
        appendLine("protocolCompat10=$protocolCompat10")
        appendLine("autoStartOnBoot=$autoStartOnBoot")
        appendLine("nightMode=$nightMode")
    }

    companion object {
        const val DEFAULT_CLUSTER_ZOOM = 116
        const val DEFAULT_CLUSTER_OFFSET_X = 40
        const val DEFAULT_CLUSTER_OFFSET_Y = 20

        private const val KEY_CAR_NAME = "car_name"
        private const val KEY_WIRELESS_MODE = "wireless_mode"
        private const val KEY_WIFI_24G_CHANNEL = "wifi_24g_channel"
        private const val KEY_FPS = "fps"
        private const val KEY_DPI = "dpi"
        private const val KEY_CLUSTER_ENABLED = "cluster_enabled"
        private const val KEY_CLUSTER_MODE = "cluster_mode"
        private const val KEY_CLUSTER_THEME = "cluster_theme"
        private const val KEY_AUTO_MAP_CLUSTER = "auto_map_cluster"
        private const val KEY_AMAP_COMPAT = "amap_compat"
        private const val KEY_VIVO_DESKTOP_MODE = "vivo_desktop_mode"
        private const val KEY_CLUSTER_ZOOM = "cluster_zoom_pct"
        private const val KEY_CLUSTER_OFFSET_X = "cluster_offset_x"
        private const val KEY_CLUSTER_OFFSET_Y = "cluster_offset_y"
        private const val KEY_CLUSTER_VIGNETTE = "cluster_vignette"
        private const val KEY_PROTOCOL_COMPAT_10 = "protocol_compat_10"
        private const val KEY_AUTO_START_ON_BOOT = "auto_start_on_boot"
        private const val KEY_NIGHT_MODE = "night_mode"
        private const val KEY_IMMERSIVE_FULLSCREEN = "immersive_fullscreen"
        private const val DE_PREFS_NAME = "lynkco_carlink_boot_de"

        /**
         * Read auto-start flag safely from Device Protected Storage (available during LOCKED_BOOT_COMPLETED)
         * or fall back to Credential Encrypted SharedPreferences once unlocked.
         */
        fun readAutoStartSafely(context: Context): Boolean {
            try {
                val deSp = context.createDeviceProtectedStorageContext()
                    .getSharedPreferences(DE_PREFS_NAME, Context.MODE_PRIVATE)
                if (deSp.contains(KEY_AUTO_START_ON_BOOT)) {
                    return deSp.getBoolean(KEY_AUTO_START_ON_BOOT, false)
                }
            } catch (_: Throwable) {
            }
            return try {
                context.getSharedPreferences("lynkco_carlink_prefs", Context.MODE_PRIVATE)
                    .getBoolean(KEY_AUTO_START_ON_BOOT, false)
            } catch (_: Throwable) {
                false
            }
        }
    }
}
