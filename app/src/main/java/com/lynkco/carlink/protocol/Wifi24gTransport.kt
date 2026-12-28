package com.lynkco.carlink.protocol

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Looper
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom

/**
 * Dual-band (5GHz / 2.4GHz) wireless transport for Lynk&Co 820A and Android test hosts:
 * - On platform-signed Lynk&Co 820A: reads and reuses the already-running SoftAP (type=2)
 *   without ever modifying or restarting it (preserves ADB & car network).
 * - On non-platform hosts (e.g. Samsung test phone) or P2P mode: creates a standard
 *   Wi-Fi Direct GO group (type=1) via WifiP2pManager and shares its real SSID/passphrase.
 */
class Wifi24gTransport(
    private val context: Context,
    private val onLog: (String) -> Unit,
    private val onTransportReady: ((connectType: Int, ssid: String, channel: Int) -> Unit)? = null,
) {
    private val random = SecureRandom()

    @Volatile
    var ssid: String = "DIRECT-ICCOA-LynkCo"
        private set

    @Volatile
    var passphrase: String = loadOrCreateSoftApPassphrase()
        private set

    @Volatile
    var channel: Int = 149 // Default 5GHz CH 149 (5745 MHz)
        private set

    @Volatile
    var connectType: Int = 2 // 1 = Wi-Fi P2P, 2 = SoftAP
        private set

    @Volatile
    var p2pOwnerMac: String? = null
        private set

    @Volatile
    var transportReady: Boolean = false
        private set

    private val mainHandler = android.os.Handler(Looper.getMainLooper())
    private var p2pManager: WifiP2pManager? = null
    private var p2pChannel: WifiP2pManager.Channel? = null
    @Volatile
    private var localOnlyHotspotBssid: String? = null
    private var localOnlyHotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var localOnlyHotspotCallback: WifiManager.LocalOnlyHotspotCallback? = null
    @Volatile
    private var localOnlyHotspotStarting: Boolean = false
    @Volatile
    private var tetheringStarting: Boolean = false
    @Volatile
    private var p2pStarting: Boolean = false
    @Volatile
    private var p2pGen: Int = 0
    @Volatile
    private var softApGen: Int = 0
    @Volatile
    private var legacyP2pChannelRestricted: Boolean = false
    @Volatile
    var dhcpFailoverActive: Boolean = false
        private set
    @Volatile
    private var lastKnownP2pBssid: String? = null
    @Volatile
    private var lastClientStaChannel: Int = 0
    @Volatile
    private var lastClientBand: Int = 1
    @Volatile
    private var lastClientNeedsDirectPrefix: Boolean = false

    fun ensureTransportReady(
        carName: String,
        mode: com.lynkco.carlink.config.WirelessMode,
        preferredChannel: Int,
    ) {
        if (!transportReady) {
            setupTransport(carName, mode, preferredChannel)
        } else {
            if (connectType == 2) {
                refreshRunningSoftApConfig(preferredChannel)
            }
            onLog("ensureTransportReady: transport already ready (ssid=$ssid type=$connectType ch=$channel)")
        }
    }

    /**
     * Dynamic transport negotiation matching ShareLinkService.createWifiConnection(expectConnectType):
     * - Returns `true` when the currently active transport already matches what this phone needs
     *   (so BLE can push ServerConnectionInfo immediately with zero delay).
     * - Returns `false` when we need to switch SoftAP <-> P2P first (BLE will hold ServerConnectionInfo
     *   and push once `onTransportReady` fires).
     */
    @Synchronized
    fun prepareForClientRequest(
        clientInfo: BleClientInfo,
        carName: String,
        mode: com.lynkco.carlink.config.WirelessMode,
        preferredChannel: Int,
    ): Boolean {
        lastClientStaChannel = clientInfo.channel
        lastClientBand = clientInfo.band
        lastClientNeedsDirectPrefix = clientInfo.requiresDirectIccoaSsidPrefix

        val targetWireType = VendorCompatPolicy.negotiateConnectType(
            wirelessMode = mode,
            expectConnectType = clientInfo.expectConnectType,
            currentConnectType = connectType,
            dhcpFailoverActive = dhcpFailoverActive,
        )
        val safeChannel = VendorCompatPolicy.selectSafeOperatingChannel(
            preferredChannel = preferredChannel,
            phoneStaChannel = clientInfo.channel,
            phoneBand = clientInfo.band,
        )
        onLog(
            "prepareForClientRequest: vendor=${clientInfo.vendor.displayName} expectType=${clientInfo.expectConnectType} " +
                "mode=$mode currentType=$connectType ready=$transportReady -> targetWireType=$targetWireType safeCh=$safeChannel",
        )
        if (targetWireType == WIRE_TYPE_P2P) {
            if (connectType == 1 && transportReady) {
                // A revalidation callback would restart BLE during the existing DHCP failover.
                if (dhcpFailoverActive) return true
                verifyP2pGroup(safeChannel)
            } else {
                switchToP2pGroup(preferredChannel = safeChannel, dueToDhcpExhaustion = dhcpFailoverActive)
            }
            return false
        }
        // Target is SoftAP (1002)
        if (connectType == 2 && transportReady) {
            refreshRunningSoftApConfig(preferredChannel)
            return true
        }
        if (connectType == 1 && transportReady && mode == com.lynkco.carlink.config.WirelessMode.SOFTAP_AND_P2P && dhcpFailoverActive) {
            // Stay on P2P when DHCP 13-IP failover is active
            return true
        }
        // Switching P2P (connectType == 1) -> SoftAP (1002): must tear down P2P group and
        // clear transportReady BEFORE attachExistingSoftAp(), matching ShareLinkService.createWifiConnection.
        if (connectType == 1) {
            transportReady = false
            p2pStarting = false
            p2pGen++
            val apGen = ++softApGen
            tetheringStarting = false
            clearP2pOperatingChannelIfRestricted()
            removeP2pGroupThenStartSoftAp(
                carName = carName,
                preferredChannel = safeChannel,
                allowP2pFallback = (mode == com.lynkco.carlink.config.WirelessMode.SOFTAP_AND_P2P),
                apGen = apGen,
            )
            return false
        }
        val ok = attachExistingSoftAp(carName, safeChannel, allowP2pFallback = (mode == com.lynkco.carlink.config.WirelessMode.SOFTAP_AND_P2P))
        return ok && transportReady
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    private fun verifyP2pGroup(preferredChannel: Int) {
        if (p2pStarting) return
        transportReady = false
        val manager = p2pManager
        val groupChannel = p2pChannel
        if (manager == null || groupChannel == null) {
            startWifiP2pGroup(preferredChannel)
            return
        }
        p2pStarting = true
        val generation = ++p2pGen
        try {
            manager.requestGroupInfo(groupChannel) { group ->
                synchronized(this) {
                    if (generation != p2pGen) return@requestGroupInfo
                    if (group != null && group.isGroupOwner && !group.networkName.isNullOrEmpty()) {
                        applyP2pGroup(group, requestedChannel = preferredChannel,
                            unrestrictedFallback = !legacyP2pChannelRestricted)
                    } else {
                        onLog("Wi-Fi P2P cached group is gone -> recreating before sending credentials")
                        p2pStarting = false
                        startWifiP2pGroup(preferredChannel)
                    }
                }
            }
        } catch (error: RuntimeException) {
            onLog("Wi-Fi P2P cached group verification failed: ${error.javaClass.simpleName}")
            p2pStarting = false
            startWifiP2pGroup(preferredChannel)
        }
    }

    @SuppressLint("MissingPermission")
    private fun removeP2pGroupThenStartSoftAp(
        carName: String,
        preferredChannel: Int,
        allowP2pFallback: Boolean,
        apGen: Int,
    ) {
        val mgr = p2pManager
        val ch = p2pChannel
        val startSoftAp = {
            if (apGen == softApGen) {
                attachExistingSoftAp(carName, preferredChannel, allowP2pFallback = allowP2pFallback)
            }
        }
        if (mgr == null || ch == null) {
            startSoftAp()
            return
        }
        onLog("Switching P2P -> SoftAP: removing active P2P group before starting SoftAP")
        try {
            mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    onLog("P2P removeGroup ok -> starting SoftAP")
                    mainHandler.postDelayed({ startSoftAp() }, 250L)
                }

                override fun onFailure(reason: Int) {
                    onLog("P2P removeGroup reason=$reason -> starting SoftAP anyway")
                    mainHandler.postDelayed({ startSoftAp() }, 250L)
                }
            })
        } catch (_: Throwable) {
            startSoftAp()
        }
    }

    @Synchronized
    fun reconfigure(
        carName: String,
        mode: com.lynkco.carlink.config.WirelessMode,
        preferredChannel: Int,
    ): Boolean {
        onLog("reconfigure(mode=$mode, name=$carName, preferredChannel=$preferredChannel)")
        val wasP2p = (connectType == 1)
        transportReady = false
        p2pStarting = false
        tetheringStarting = false
        p2pGen++
        val apGen = ++softApGen
        dhcpFailoverActive = false
        if (mode != com.lynkco.carlink.config.WirelessMode.P2P_ONLY) {
            clearP2pOperatingChannelIfRestricted()
            if (wasP2p) {
                removeP2pGroupThenStartSoftAp(
                    carName = carName,
                    preferredChannel = preferredChannel,
                    allowP2pFallback = (mode == com.lynkco.carlink.config.WirelessMode.SOFTAP_AND_P2P),
                    apGen = apGen,
                )
                return false
            }
        }
        return setupTransport(carName, mode, preferredChannel)
    }

    /**
     * Configures wireless transport according to user-selected [mode] (SOFTAP_AND_P2P / SOFTAP_ONLY / P2P_ONLY).
     */
    fun setupTransport(
        carName: String,
        mode: com.lynkco.carlink.config.WirelessMode,
        preferredChannel: Int,
    ): Boolean {
        onLog("setupTransport(mode=$mode, name=$carName, preferredChannel=$preferredChannel)")
        return when (mode) {
            com.lynkco.carlink.config.WirelessMode.P2P_ONLY -> {
                onLog("WirelessMode=P2P_ONLY -> starting Wi-Fi Direct P2P GO (192.168.49.x / 253 IP)")
                startWifiP2pGroup(preferredChannel = preferredChannel)
                false
            }
            com.lynkco.carlink.config.WirelessMode.SOFTAP_ONLY -> {
                dhcpFailoverActive = false
                val ok = attachExistingSoftAp(carName, preferredChannel, allowP2pFallback = false)
                if (!ok) {
                    onLog("WirelessMode=SOFTAP_ONLY -> existing SoftAP unavailable (P2P fallback disabled)")
                }
                ok
            }
            com.lynkco.carlink.config.WirelessMode.SOFTAP_AND_P2P -> {
                dhcpFailoverActive = false
                attachExistingSoftAp(carName, preferredChannel, allowP2pFallback = true)
            }
        }
    }

    /**
     * Reads and reuses the head-unit's already-running SoftAP without ever modifying or restarting it.
     * Falls back to standard Wi-Fi Direct (P2P GO) when [allowP2pFallback] is true.
     */
    @Synchronized
    fun attachExistingSoftAp(
        carName: String,
        preferredChannel: Int,
        allowP2pFallback: Boolean = true,
    ): Boolean {
        if (transportReady) {
            onLog("attachExistingSoftAp: transport already ready (ssid=$ssid type=$connectType ch=$channel) -> skip")
            return true
        }
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifiManager == null) {
            onLog("attachExistingSoftAp: WifiManager unavailable")
        }
        if (wifiManager != null) {
            try {
                val apState = (WifiManager::class.java.getMethod("getWifiApState").invoke(wifiManager) as? Int) ?: -1
                val existingCfg = try {
                    @Suppress("DEPRECATION")
                    WifiManager::class.java.getMethod("getWifiApConfiguration")
                        .invoke(wifiManager) as? WifiConfiguration
                } catch (t: Throwable) {
                    val c = t.cause ?: t
                    onLog("Legacy getWifiApConfiguration unavailable (${c.javaClass.simpleName}: ${c.message})")
                    null
                }
                var modernOk = false
                var modernSsid: String? = null
                var modernPsk: String? = null
                var modernChannel = 0
                var modernBand = 0
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    try {
                        val softApCfg = WifiManager::class.java.getMethod("getSoftApConfiguration")
                            .invoke(wifiManager)
                        if (softApCfg != null) {
                            modernSsid = softApCfg.javaClass.getMethod("getSsid").invoke(softApCfg) as? String
                            modernPsk = softApCfg.javaClass.getMethod("getPassphrase").invoke(softApCfg) as? String
                            modernChannel = (softApCfg.javaClass.getMethod("getChannel").invoke(softApCfg) as? Int) ?: 0
                            modernBand = (softApCfg.javaClass.getMethod("getBand").invoke(softApCfg) as? Int) ?: 0
                            modernOk = !modernSsid.isNullOrEmpty()
                            onLog("attachExistingSoftAp: SoftApConfiguration ssid=$modernSsid psk=${if (modernPsk.isNullOrEmpty()) "-" else "***"} ch=$modernChannel band=$modernBand")
                        }
                    } catch (t: Throwable) {
                        val c = t.cause ?: t
                        onLog("SoftApConfiguration read failed (${c.javaClass.simpleName}: ${c.message})")
                    }
                }
                onLog("attachExistingSoftAp: apState=$apState existingCfg=${existingCfg != null} modernCfg=$modernOk")

                if (apState == 13 && (existingCfg != null || modernOk)) {
                    if (modernOk) {
                        val validPsk = !modernPsk.isNullOrEmpty() && modernPsk.trim().removeSurrounding("\"").length >= 8
                        if (validPsk) {
                            clearLocalOnlyHotspotState()
                            applyModernSoftApConfig(modernSsid!!, modernPsk, modernChannel, modernBand, preferredChannel)
                            connectType = 2
                            transportReady = true
                            val ip = getLocalIpv4() ?: "192.168.5.1"
                            onLog("Reusing existing SoftAP (modern API): SSID=$ssid band=${bandLabelForChannel(channel)} ch=$channel freq=${channelToFreq(channel)} IP=$ip")
                            onTransportReady?.invoke(connectType, ssid, channel)
                            return true
                        }
                        onLog("Existing SoftAP (modern API) has empty/invalid WPA2 PSK -> recreating with WPA2-PSK")
                    } else if (existingCfg != null) {
                        @Suppress("DEPRECATION")
                        val legacyPsk = existingCfg.preSharedKey?.trim()?.removeSurrounding("\"").orEmpty()
                        if (legacyPsk.length >= 8) {
                            clearLocalOnlyHotspotState()
                            applyLegacySoftApConfig(existingCfg, preferredChannel)
                            connectType = 2
                            transportReady = true
                            val ip = getLocalIpv4() ?: "192.168.5.1"
                            onLog("Reusing existing SoftAP (no restart): SSID=$ssid band=${bandLabelForChannel(channel)} ch=$channel freq=${channelToFreq(channel)} IP=$ip")
                            onTransportReady?.invoke(connectType, ssid, channel)
                            return true
                        }
                        onLog("Existing SoftAP is OPEN (no WPA2-PSK password, rejected by ICCOA phones) -> recreating SoftAP with WPA2-PSK")
                        if (recreateSystemSoftAp(carName, preferredChannel, allowP2pFallback)) {
                            return true
                        }
                    }
                }
            } catch (t: Throwable) {
                onLog("SoftAP read unavailable (${t.javaClass.simpleName}: ${t.message})")
            }
        }

        // Borrowed from UCarHu WifiApService.oldStartSoftAp(): start system tethered SoftAP via
        // WifiManager.setWifiApConfiguration + IConnectivityManager.startTethering on platform-signed head units.
        if (startSystemSoftAp(carName, preferredChannel, allowP2pFallback)) {
            return true
        }

        // Fallback to LocalOnlyHotspot when platform tethering API is unavailable.
        if (startLocalOnlyHotspot(preferredChannel, allowP2pFallback)) {
            return true
        }
        if (allowP2pFallback) {
            onLog("SoftAP not active -> falling back to Wi-Fi P2P GO")
            startWifiP2pGroup(preferredChannel = preferredChannel)
        }
        return false
    }

    @Synchronized
    private fun refreshRunningSoftApConfig(preferredChannel: Int) {
        // Never overwrite an active LocalOnlyHotspot's dynamic SSID/PSK/channel with system SoftAP config
        if (localOnlyHotspotReservation != null) return
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return
        try {
            val apState = (WifiManager::class.java.getMethod("getWifiApState").invoke(wifiManager) as? Int) ?: -1
            if (apState != 13) return
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val softApCfg = try {
                    WifiManager::class.java.getMethod("getSoftApConfiguration").invoke(wifiManager)
                } catch (_: Throwable) {
                    null
                }
                if (softApCfg != null) {
                    val mSsid = softApCfg.javaClass.getMethod("getSsid").invoke(softApCfg) as? String
                    val mPsk = softApCfg.javaClass.getMethod("getPassphrase").invoke(softApCfg) as? String
                    val mCh = (softApCfg.javaClass.getMethod("getChannel").invoke(softApCfg) as? Int) ?: 0
                    val mBand = (softApCfg.javaClass.getMethod("getBand").invoke(softApCfg) as? Int) ?: 0
                    if (!mSsid.isNullOrEmpty()) {
                        applyModernSoftApConfig(mSsid, mPsk, mCh, mBand, preferredChannel)
                        return
                    }
                }
            }
            @Suppress("DEPRECATION")
            val legacyCfg = WifiManager::class.java.getMethod("getWifiApConfiguration")
                .invoke(wifiManager) as? WifiConfiguration
            if (legacyCfg != null) {
                applyLegacySoftApConfig(legacyCfg, preferredChannel)
            }
        } catch (_: Throwable) {
        }
    }

    private fun applyModernSoftApConfig(
        modernSsid: String,
        modernPsk: String?,
        modernChannel: Int,
        modernBand: Int,
        preferredChannel: Int,
    ) {
        ssid = modernSsid.trim().removeSurrounding("\"")
        passphrase = modernPsk?.trim()?.removeSurrounding("\"").orEmpty()
        channel = resolveModernSoftApChannel(modernBand, modernChannel, preferredChannel)
    }

    @Suppress("DEPRECATION")
    private fun applyLegacySoftApConfig(legacyCfg: WifiConfiguration, preferredChannel: Int) {
        val existingSsid = legacyCfg.SSID?.trim()?.removeSurrounding("\"")
        val existingPsk = legacyCfg.preSharedKey?.trim()?.removeSurrounding("\"")
        val isOpen = legacyCfg.allowedKeyManagement != null &&
            legacyCfg.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.NONE) &&
            !legacyCfg.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA_PSK) &&
            !legacyCfg.allowedKeyManagement.get(4)
        if (!existingSsid.isNullOrEmpty()) ssid = existingSsid
        if (!existingPsk.isNullOrEmpty()) {
            passphrase = existingPsk
        } else if (isOpen) {
            passphrase = ""
        }
        var apBand = 0
        var apChannel = 0
        try {
            apBand = WifiConfiguration::class.java.getDeclaredField("apBand").getInt(legacyCfg)
            apChannel = WifiConfiguration::class.java.getDeclaredField("apChannel").getInt(legacyCfg)
        } catch (_: Throwable) {
        }
        channel = resolveLegacySoftApChannel(apBand, apChannel, preferredChannel)
    }

    private fun clearLocalOnlyHotspotState() {
        try {
            localOnlyHotspotReservation?.close()
        } catch (_: Throwable) {
        }
        localOnlyHotspotReservation = null
        localOnlyHotspotBssid = null
        localOnlyHotspotCallback = null
        localOnlyHotspotStarting = false
    }

    @Synchronized
    private fun recreateSystemSoftAp(
        carName: String,
        preferredChannel: Int,
        allowP2pFallback: Boolean,
    ): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= 30) return false
        if (tetheringStarting) {
            onLog("recreateSystemSoftAp already in progress -> skip duplicate request")
            return true
        }
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return false
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            ?: return false
        return try {
            val serviceField = android.net.ConnectivityManager::class.java.getDeclaredField("mService")
            serviceField.isAccessible = true
            val service = serviceField.get(cm) ?: return false
            val iCmClass = Class.forName("android.net.IConnectivityManager")
            val stopTethering = iCmClass.getDeclaredMethod(
                "stopTethering",
                Int::class.javaPrimitiveType,
                String::class.java,
            )
            tetheringStarting = true
            val apGen = softApGen
            onLog("recreateSystemSoftAp: stopping open SoftAP via stopTethering")
            stopTethering.invoke(service, 0, context.packageName)
            pollSoftApStoppedThenStart(wifiManager, carName, preferredChannel, allowP2pFallback, attempt = 0, apGen = apGen)
            true
        } catch (t: Throwable) {
            tetheringStarting = false
            val c = t.cause ?: t
            onLog("recreateSystemSoftAp failed (${c.javaClass.simpleName}: ${c.message})")
            false
        }
    }

    private fun pollSoftApStoppedThenStart(
        wifiManager: WifiManager,
        carName: String,
        preferredChannel: Int,
        allowP2pFallback: Boolean,
        attempt: Int,
        apGen: Int,
    ) {
        if (apGen != softApGen) return
        val apState = try {
            (WifiManager::class.java.getMethod("getWifiApState").invoke(wifiManager) as? Int) ?: -1
        } catch (_: Throwable) {
            -1
        }
        if (apState == 11 || attempt >= 8) {
            onLog("recreateSystemSoftAp: stop phase done (apState=$apState attempt=$attempt) -> starting WPA2-PSK SoftAP")
            tetheringStarting = false
            startSystemSoftAp(carName, preferredChannel, allowP2pFallback)
            return
        }
        mainHandler.postDelayed({
            pollSoftApStoppedThenStart(wifiManager, carName, preferredChannel, allowP2pFallback, attempt + 1, apGen)
        }, 350L)
    }

    @Suppress("DEPRECATION")
    @Synchronized
    private fun startSystemSoftAp(
        carName: String,
        preferredChannel: Int,
        allowP2pFallback: Boolean,
    ): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= 30) return false
        if (tetheringStarting) {
            onLog("startSystemSoftAp already in progress -> skip duplicate request")
            return true
        }
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return false
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            ?: return false
        return try {
            // Ensure country code is set (matches UCarHu WifiApService.oldStartSoftAp)
            try {
                val getCc = WifiManager::class.java.getMethod("getCountryCode")
                val cc = getCc.invoke(wifiManager) as? String
                if (cc.isNullOrEmpty()) {
                    WifiManager::class.java.getMethod("setCountryCode", String::class.java)
                        .invoke(wifiManager, "CN")
                    onLog("startSystemSoftAp: countryCode was null -> set to CN")
                }
            } catch (_: Throwable) {
            }

            // Preserve existing valid SSID/PSK if configured on the head unit; otherwise create DIRECT-ICCOA-*
            val existingCfg = try {
                WifiManager::class.java.getMethod("getWifiApConfiguration")
                    .invoke(wifiManager) as? WifiConfiguration
            } catch (_: Throwable) {
                null
            }
            val cfgSsid = existingCfg?.SSID?.trim()?.removeSurrounding("\"").orEmpty()
            val cfgPsk = existingCfg?.preSharedKey?.trim()?.removeSurrounding("\"").orEmpty()
            val canReuseCfgSsid = cfgSsid.toByteArray(Charsets.UTF_8).size in 9..32 &&
                (!lastClientNeedsDirectPrefix || cfgSsid.startsWith("DIRECT-ICCOA-"))
            val targetSsid = if (canReuseCfgSsid) {
                cfgSsid
            } else {
                val suffix = carName.replace(Regex("[^A-Za-z0-9]"), "").take(10).ifEmpty { "LynkCo" }
                "DIRECT-ICCOA-$suffix"
            }
            val targetPsk = if (cfgPsk.length >= 8) cfgPsk else passphrase
            val safeChannel = VendorCompatPolicy.selectSafeOperatingChannel(
                preferredChannel = preferredChannel,
                phoneStaChannel = lastClientStaChannel,
                phoneBand = lastClientBand,
            )
            val targetBand = if (safeChannel > 14) 1 else 0
            val targetChannel = safeChannel

            val apCfg = WifiConfiguration().apply {
                SSID = targetSsid
                preSharedKey = targetPsk
                allowedKeyManagement.set(4) // WifiConfiguration.KeyMgmt.WPA2_PSK
            }
            try {
                WifiConfiguration::class.java.getDeclaredField("apBand").setInt(apCfg, targetBand)
                WifiConfiguration::class.java.getDeclaredField("apChannel").setInt(apCfg, targetChannel)
            } catch (_: Throwable) {
            }
            WifiManager::class.java.getMethod("setWifiApConfiguration", WifiConfiguration::class.java)
                .invoke(wifiManager, apCfg)

            // Disable Wi-Fi STA before enabling SoftAP when not AP+STA coexist (matches UCarHu)
            if (wifiManager.isWifiEnabled) {
                try {
                    wifiManager.isWifiEnabled = false
                } catch (_: Throwable) {
                }
            }

            val serviceField = android.net.ConnectivityManager::class.java.getDeclaredField("mService")
            serviceField.isAccessible = true
            val service = serviceField.get(cm) ?: return false
            val iCmClass = Class.forName("android.net.IConnectivityManager")
            val startTethering = iCmClass.getDeclaredMethod(
                "startTethering",
                Int::class.javaPrimitiveType,
                android.os.ResultReceiver::class.java,
                Boolean::class.javaPrimitiveType,
                String::class.java,
            )
            tetheringStarting = true
            val apGen = softApGen
            onLog("Starting system SoftAP via startTethering: SSID=$targetSsid band=${if (targetBand == 1) "5G" else "2.4G"} ch=$targetChannel")
            val receiver = object : android.os.ResultReceiver(mainHandler) {
                override fun onReceiveResult(resultCode: Int, resultData: android.os.Bundle?) {
                    onLog("startTethering resultCode=$resultCode")
                }
            }
            startTethering.invoke(service, 0, receiver, true, context.packageName)
            pollSystemSoftApReady(wifiManager, targetSsid, targetPsk, targetChannel, allowP2pFallback, attempt = 0, apGen = apGen)
            true
        } catch (t: Throwable) {
            tetheringStarting = false
            val c = t.cause ?: t
            onLog("startSystemSoftAp unavailable (${c.javaClass.simpleName}: ${c.message})")
            false
        }
    }

    private fun pollSystemSoftApReady(
        wifiManager: WifiManager,
        fallbackSsid: String,
        fallbackPsk: String,
        preferredChannel: Int,
        allowP2pFallback: Boolean,
        attempt: Int,
        apGen: Int,
    ) {
        if (apGen != softApGen) return
        val apState = try {
            (WifiManager::class.java.getMethod("getWifiApState").invoke(wifiManager) as? Int) ?: -1
        } catch (_: Throwable) {
            -1
        }
        if (apState == 13) {
            tetheringStarting = false
            clearLocalOnlyHotspotState()
            ssid = fallbackSsid
            passphrase = fallbackPsk
            channel = preferredChannel
            refreshRunningSoftApConfig(preferredChannel)
            connectType = 2
            transportReady = true
            val ip = getLocalIpv4() ?: "192.168.5.1"
            onLog("System SoftAP ready (attempt=$attempt): SSID=$ssid ch=$channel freq=${channelToFreq(channel)} IP=$ip")
            onTransportReady?.invoke(connectType, ssid, channel)
            return
        }
        if (attempt < 10) {
            mainHandler.postDelayed({
                pollSystemSoftApReady(wifiManager, fallbackSsid, fallbackPsk, preferredChannel, allowP2pFallback, attempt + 1, apGen)
            }, 400L)
        } else {
            tetheringStarting = false
            onLog("System SoftAP start timeout (apState=$apState)")
            if (!startLocalOnlyHotspot(preferredChannel, allowP2pFallback) && allowP2pFallback && !transportReady) {
                startWifiP2pGroup(preferredChannel = preferredChannel)
            }
        }
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    private fun startLocalOnlyHotspot(preferredChannel: Int, allowP2pFallback: Boolean): Boolean {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return false
        if (localOnlyHotspotReservation != null || localOnlyHotspotStarting) {
            onLog("LocalOnlyHotspot already active/starting -> skip duplicate request")
            return true
        }
        localOnlyHotspotStarting = true
        val apGen = softApGen
        return try {
            onLog("Existing SoftAP unavailable -> starting LocalOnlyHotspot")
            val callback = object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                    localOnlyHotspotStarting = false
                    if (apGen != softApGen) {
                        onLog("LocalOnlyHotspot started after mode switch -> closing stale reservation")
                        try { reservation.close() } catch (_: Throwable) {}
                        return
                    }
                    localOnlyHotspotReservation = reservation
                    var cfgSsid: String? = null
                    var cfgPsk: String? = null
                    var cfgBssid: String? = null
                    var cfgChannel = 0
                    var cfgBand = 0
                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                        try {
                            val softApCfg = reservation.javaClass.getMethod("getSoftApConfiguration").invoke(reservation)
                            if (softApCfg != null) {
                                cfgSsid = softApCfg.javaClass.getMethod("getSsid").invoke(softApCfg) as? String
                                cfgPsk = softApCfg.javaClass.getMethod("getPassphrase").invoke(softApCfg) as? String
                                cfgBssid = softApCfg.javaClass.getMethod("getBssid").invoke(softApCfg)?.toString()
                                cfgChannel = (softApCfg.javaClass.getMethod("getChannel").invoke(softApCfg) as? Int) ?: 0
                                cfgBand = (softApCfg.javaClass.getMethod("getBand").invoke(softApCfg) as? Int) ?: 0
                            }
                        } catch (_: Throwable) {
                        }
                    }
                    if (cfgSsid.isNullOrEmpty() || cfgPsk.isNullOrEmpty()) {
                        @Suppress("DEPRECATION")
                        val cfg = reservation.wifiConfiguration
                        @Suppress("DEPRECATION")
                        if (cfgSsid.isNullOrEmpty()) cfgSsid = cfg?.SSID
                        @Suppress("DEPRECATION")
                        if (cfgPsk.isNullOrEmpty()) cfgPsk = cfg?.preSharedKey
                    }
                    cfgSsid = cfgSsid?.trim()?.removeSurrounding("\"")
                    cfgPsk = cfgPsk?.trim()?.removeSurrounding("\"")
                    if (!cfgSsid.isNullOrEmpty()) ssid = cfgSsid
                    if (!cfgPsk.isNullOrEmpty()) passphrase = cfgPsk
                    localOnlyHotspotBssid = cfgBssid
                        ?.trim()
                        ?.lowercase()
                        ?.takeIf { it.isNotEmpty() && it != "00:00:00:00:00:00" && it != "02:00:00:00:00:00" }
                    channel = when {
                        cfgChannel > 0 -> cfgChannel
                        cfgBand == 2 -> 149
                        preferredChannel in 1..14 -> preferredChannel
                        else -> 6
                    }
                    connectType = 2
                    transportReady = true
                    onLog("LocalOnlyHotspot started: SSID=$ssid psk=${passphrase.take(2)}*** bssid=${localOnlyHotspotBssid ?: "wildcard"} ch=$channel freq=${channelToFreq(channel)}")
                    onTransportReady?.invoke(connectType, ssid, channel)
                }

                override fun onStopped() {
                    onLog("LocalOnlyHotspot stopped")
                    localOnlyHotspotStarting = false
                    localOnlyHotspotReservation = null
                    localOnlyHotspotBssid = null
                    if (connectType == 2) transportReady = false
                }

                override fun onFailed(reason: Int) {
                    onLog("LocalOnlyHotspot failed reason=$reason")
                    localOnlyHotspotStarting = false
                    localOnlyHotspotReservation = null
                    if (apGen == softApGen && allowP2pFallback && !transportReady) {
                        onLog("LocalOnlyHotspot failed -> falling back to Wi-Fi P2P GO")
                        startWifiP2pGroup(preferredChannel = preferredChannel)
                    }
                }
            }
            localOnlyHotspotCallback = callback
            wifiManager.startLocalOnlyHotspot(callback, mainHandler)
            true
        } catch (t: Throwable) {
            localOnlyHotspotStarting = false
            onLog("LocalOnlyHotspot unavailable (${t.javaClass.simpleName}: ${t.message})")
            false
        }
    }

    @Synchronized
    fun release() {
        clearLocalOnlyHotspotState()
        clearP2pOperatingChannelIfRestricted()
        p2pStarting = false
        tetheringStarting = false
        p2pGen++
        softApGen++
        dhcpFailoverActive = false
        transportReady = false
    }

    /**
     * Emergency or user-requested switch to Wi-Fi Direct P2P GO (`192.168.49.1/24`, 253-IP pool).
     * Used automatically when Lynk&Co 820A's OEM SoftAP (`192.168.5.1/28`, 13-IP / 3d lease) hits
     * `dnsmasq: no address available` due to randomized-MAC phones (e.g. Xiaomi HyperOS 4).
     */
    @Synchronized
    fun switchToP2pGroup(preferredChannel: Int = 149, dueToDhcpExhaustion: Boolean = false) {
        if (p2pStarting) {
            onLog("switchToP2pGroup already in progress -> skip duplicate")
            return
        }
        if (connectType == 1 && transportReady) {
            onLog("switchToP2pGroup: already running on P2P GO (ssid=$ssid ch=$channel)")
            return
        }
        softApGen++
        tetheringStarting = false
        dhcpFailoverActive = dueToDhcpExhaustion
        transportReady = false
        startWifiP2pGroup(preferredChannel = preferredChannel, retryCount = 0)
    }

    /**
     * Prepares Wi-Fi hardware for P2P GO on Android 9 / 820A (matching UCarHu WifiP2pService):
     * 1) Stop running SoftAP / LocalOnlyHotspot (cannot coexist with P2P on 820A QCA6174)
     * 2) Enable Wi-Fi STA and wait for WIFI_STATE_ENABLED
     * 3) Pin 5GHz operating channel via WifiP2pManager.setWifiP2pChannels (API < 29)
     * 4) Create P2P GO group (subnet 192.168.49.1/24, 253 DHCP addresses)
     */
    @SuppressLint("MissingPermission")
    @Synchronized
    fun startWifiP2pGroup(preferredChannel: Int = 149, retryCount: Int = 0) {
        if (p2pStarting) {
            onLog("Wi-Fi P2P start already in progress -> skip duplicate")
            return
        }
        p2pStarting = true
        val gen = ++p2pGen
        clearLocalOnlyHotspotState()
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifiManager == null) {
            p2pStarting = false
            onLog("Wi-Fi P2P aborted: WifiManager unavailable")
            return
        }
        val apState = try {
            (WifiManager::class.java.getMethod("getWifiApState").invoke(wifiManager) as? Int) ?: 11
        } catch (_: Throwable) {
            11
        }
        if (apState == 12 || apState == 13 || apState == 14) {
            onLog("Wi-Fi P2P prep: SoftAP active (apState=$apState) -> stopping SoftAP before P2P createGroup")
            stopSystemSoftApOnly()
            pollSoftApStoppedForP2p(wifiManager, preferredChannel, retryCount, attempt = 0, gen = gen)
            return
        }
        ensureWifiEnabledThenCreateP2p(wifiManager, preferredChannel, retryCount, gen)
    }

    private fun stopSystemSoftApOnly() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val tm = context.applicationContext.getSystemService("tethering")
                if (tm != null) {
                    Class.forName("android.net.TetheringManager")
                        .getMethod("stopTethering", Int::class.javaPrimitiveType)
                        .invoke(tm, 0)
                    return
                }
            }
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? android.net.ConnectivityManager ?: return
            val serviceField = android.net.ConnectivityManager::class.java.getDeclaredField("mService")
            serviceField.isAccessible = true
            val service = serviceField.get(cm) ?: return
            Class.forName("android.net.IConnectivityManager")
                .getDeclaredMethod("stopTethering", Int::class.javaPrimitiveType, String::class.java)
                .invoke(service, 0, context.packageName)
        } catch (t: Throwable) {
            val c = t.cause ?: t
            onLog("stopSystemSoftApOnly warning (${c.javaClass.simpleName}: ${c.message})")
        }
    }

    private fun pollSoftApStoppedForP2p(
        wifiManager: WifiManager,
        preferredChannel: Int,
        retryCount: Int,
        attempt: Int,
        gen: Int,
    ) {
        if (gen != p2pGen) return
        val apState = try {
            (WifiManager::class.java.getMethod("getWifiApState").invoke(wifiManager) as? Int) ?: 11
        } catch (_: Throwable) {
            11
        }
        if (apState == 11 || attempt >= 10) {
            onLog("Wi-Fi P2P prep: SoftAP stop done (apState=$apState attempt=$attempt)")
            ensureWifiEnabledThenCreateP2p(wifiManager, preferredChannel, retryCount, gen)
            return
        }
        mainHandler.postDelayed({
            pollSoftApStoppedForP2p(wifiManager, preferredChannel, retryCount, attempt + 1, gen)
        }, 300L)
    }

    @Suppress("DEPRECATION")
    private fun ensureWifiEnabledThenCreateP2p(
        wifiManager: WifiManager,
        preferredChannel: Int,
        retryCount: Int,
        gen: Int,
    ) {
        if (gen != p2pGen) return
        if (wifiManager.isWifiEnabled) {
            createP2pGroupInternal(preferredChannel, retryCount, gen)
            return
        }
        onLog("Wi-Fi P2P prep: enabling Wi-Fi STA before P2P createGroup")
        try {
            wifiManager.isWifiEnabled = true
        } catch (t: Throwable) {
            onLog("Wi-Fi P2P prep: setWifiEnabled(true) failed (${t.javaClass.simpleName}: ${t.message})")
        }
        pollWifiEnabledForP2p(wifiManager, preferredChannel, retryCount, attempt = 0, gen = gen)
    }

    private fun pollWifiEnabledForP2p(
        wifiManager: WifiManager,
        preferredChannel: Int,
        retryCount: Int,
        attempt: Int,
        gen: Int,
    ) {
        if (gen != p2pGen) return
        val state = try {
            wifiManager.wifiState
        } catch (_: Throwable) {
            WifiManager.WIFI_STATE_UNKNOWN
        }
        if (state == WifiManager.WIFI_STATE_ENABLED || attempt >= 14) {
            onLog("Wi-Fi P2P prep: Wi-Fi STA state=$state (attempt=$attempt)")
            createP2pGroupInternal(preferredChannel, retryCount, gen)
            return
        }
        mainHandler.postDelayed({
            pollWifiEnabledForP2p(wifiManager, preferredChannel, retryCount, attempt + 1, gen)
        }, 300L)
    }

    @SuppressLint("MissingPermission")
    private fun createP2pGroupInternal(preferredChannel: Int, retryCount: Int, gen: Int) {
        if (gen != p2pGen) return
        try {
            val mgr = p2pManager ?: (context.applicationContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager)
            if (mgr == null) {
                p2pStarting = false
                onLog("WifiP2pManager unavailable")
                return
            }
            p2pManager = mgr
            val ch = p2pChannel ?: mgr.initialize(context.applicationContext, Looper.getMainLooper(), null).also { p2pChannel = it }
            onLog("Wi-Fi P2P requestGroupInfo (preferredCh=$preferredChannel retry=$retryCount)")
            mgr.requestGroupInfo(ch) { existing ->
                if (gen != p2pGen) return@requestGroupInfo
                val targetCh = VendorCompatPolicy.selectSafeOperatingChannel(
                    preferredChannel = preferredChannel,
                    phoneStaChannel = lastClientStaChannel,
                    phoneBand = lastClientBand,
                )
                if (existing != null && existing.isGroupOwner && !existing.networkName.isNullOrEmpty()) {
                    onLog("Wi-Fi P2P existing group found: ssid=${existing.networkName} owner=true")
                    applyP2pGroup(existing, requestedChannel = targetCh, unrestrictedFallback = !legacyP2pChannelRestricted)
                } else {
                    onLog("Wi-Fi P2P no existing owned group (existing=${existing != null}) -> createGroup")
                    val isUnrestrictedAttempt = (retryCount > 0)
                    val createListener = object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            if (gen != p2pGen) return
                            onLog("Wi-Fi P2P createGroup() success, querying group info…")
                            pollGroupInfo(
                                mgr = mgr,
                                ch = ch,
                                attempt = 0,
                                gen = gen,
                                requestedChannel = targetCh,
                                unrestrictedFallback = isUnrestrictedAttempt,
                            )
                        }

                        override fun onFailure(reason: Int) {
                            if (gen != p2pGen) return
                            onLog("Wi-Fi P2P createGroup() failed reason=$reason (retry=$retryCount)")
                            mgr.requestGroupInfo(ch) { grp ->
                                if (gen == p2pGen) {
                                    onLog("Wi-Fi P2P onFailure group check: grp=${grp != null} owner=${grp?.isGroupOwner} ssid=${grp?.networkName}")
                                    if (grp != null && grp.isGroupOwner && !grp.networkName.isNullOrEmpty()) {
                                        applyP2pGroup(grp, requestedChannel = targetCh, unrestrictedFallback = isUnrestrictedAttempt)
                                    } else if (retryCount < 4) {
                                        if (reason == WifiP2pManager.BUSY) {
                                            try {
                                                mgr.removeGroup(ch, null)
                                            } catch (_: Throwable) {}
                                        }
                                        mainHandler.postDelayed({ createP2pGroupInternal(preferredChannel, retryCount + 1, gen) }, 1200L)
                                    } else {
                                        p2pStarting = false
                                    }
                                }
                            }
                        }
                    }
                    if (android.os.Build.VERSION.SDK_INT < 29) {
                        if (retryCount == 0) {
                            if (trySetP2pChannel(mgr, ch, targetCh, createListener)) {
                                return@requestGroupInfo
                            }
                        } else if (legacyP2pChannelRestricted) {
                            // Ported from MiAuto WifiDirectManager (legacyChannelFallbackUsed):
                            // If createGroup failed with a forced 5GHz channel on pre-Q, clear the
                            // supplicant channel restriction (0, 0) and chain createGroup inside its callback.
                            onLog("Wi-Fi P2P retry #$retryCount: clearing forced channel restriction (0, 0) and retrying createGroup unrestricted")
                            clearP2pOperatingChannelIfRestricted {
                                if (gen == p2pGen) {
                                    mgr.createGroup(ch, createListener)
                                }
                            }
                            return@requestGroupInfo
                        }
                    }
                    mgr.createGroup(ch, createListener)
                }
            }
        } catch (t: Throwable) {
            p2pStarting = false
            onLog("Wi-Fi P2P init error: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun trySetP2pChannel(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        operatingChannel: Int,
        createListener: WifiP2pManager.ActionListener,
    ): Boolean {
        return try {
            val setCh = WifiP2pManager::class.java.getDeclaredMethod(
                "setWifiP2pChannels",
                WifiP2pManager.Channel::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                WifiP2pManager.ActionListener::class.java,
            )
            val chanListener = object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    legacyP2pChannelRestricted = true
                    onLog("Wi-Fi P2P setWifiP2pChannels(0, $operatingChannel) ok -> createGroup")
                    mgr.createGroup(ch, createListener)
                }

                override fun onFailure(reason: Int) {
                    onLog("Wi-Fi P2P setWifiP2pChannels($operatingChannel) failed reason=$reason -> createGroup anyway")
                    mgr.createGroup(ch, createListener)
                }
            }
            setCh.invoke(mgr, ch, 0, operatingChannel, chanListener)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Ported from MiAuto `WifiP2pChannelCompat.clearOperatingChannel()`:
     * `setWifiP2pChannels` state lives in wpa_supplicant and outlives our process; clear it on
     * teardown/mode switch so the radio is never left pinned to a single frequency.
     */
    private fun clearP2pOperatingChannelIfRestricted(onDone: (() -> Unit)? = null) {
        if (!legacyP2pChannelRestricted) {
            onDone?.invoke()
            return
        }
        legacyP2pChannelRestricted = false
        val mgr = p2pManager
        val ch = p2pChannel
        if (mgr == null || ch == null) {
            onDone?.invoke()
            return
        }
        try {
            val setCh = WifiP2pManager::class.java.getDeclaredMethod(
                "setWifiP2pChannels",
                WifiP2pManager.Channel::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                WifiP2pManager.ActionListener::class.java,
            )
            var answered = false
            val listener = if (onDone != null) {
                object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        if (answered) return
                        answered = true
                        onLog("Wi-Fi P2P cleared supplicant operating-channel restriction (0, 0)")
                        onDone()
                    }

                    override fun onFailure(reason: Int) {
                        if (answered) return
                        answered = true
                        onLog("Wi-Fi P2P clear channel (0, 0) reason=$reason -> continuing")
                        onDone()
                    }
                }
            } else {
                null
            }
            setCh.invoke(mgr, ch, 0, 0, listener)
            if (listener == null) {
                onLog("Wi-Fi P2P cleared supplicant operating-channel restriction (0, 0)")
            }
        } catch (_: Throwable) {
            onDone?.invoke()
        }
    }

    /**
     * Reads recent dnsmasq logcat lines (requires platform READ_LOGS on 820A) and returns the latest
     * DHCP pool exhaustion line (e.g. `DHCPDISCOVER(wlan0) ... no address available`), or null.
     * Call from a background thread only.
     */
    fun latestDhcpExhaustionLine(): String? {
        return try {
            val proc = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-t", "120", "-s", "dnsmasq:I"))
            val text = proc.inputStream.bufferedReader().use { it.readText() }
            try {
                proc.waitFor()
            } catch (_: Throwable) {
            }
            extractLatestDhcpExhaustionLine(text)
        } catch (_: Throwable) {
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun pollGroupInfo(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        attempt: Int,
        gen: Int,
        requestedChannel: Int,
        unrestrictedFallback: Boolean,
    ) {
        if (gen != p2pGen) return
        mgr.requestGroupInfo(ch) { grp ->
            if (gen != p2pGen) return@requestGroupInfo
            if (grp != null && !grp.networkName.isNullOrEmpty()) {
                onLog("Wi-Fi P2P group info ready on attempt=$attempt ssid=${grp.networkName} owner=${grp.isGroupOwner}")
                applyP2pGroup(grp, requestedChannel = requestedChannel, unrestrictedFallback = unrestrictedFallback)
            } else if (attempt < 4) {
                onLog("Wi-Fi P2P group info null on attempt=$attempt -> retry")
                mainHandler.postDelayed({
                    pollGroupInfo(mgr, ch, attempt + 1, gen, requestedChannel, unrestrictedFallback)
                }, 500L)
            } else {
                p2pStarting = false
                onLog("Wi-Fi P2P group info timeout after ${attempt + 1} attempts")
            }
        }
    }

    private fun applyP2pGroup(
        group: WifiP2pGroup,
        requestedChannel: Int = 149,
        unrestrictedFallback: Boolean = false,
    ) {
        val gen = p2pGen
        ssid = group.networkName.orEmpty().ifEmpty { ssid }
        passphrase = group.passphrase.orEmpty().ifEmpty { passphrase }
        val freq = readP2pGroupFrequency(group)
        channel = when {
            freq >= 5000 -> (freq - 5000) / 5
            freq in 2412..2484 -> (freq - 2407) / 5
            // On pre-API 29, if we fell back to unrestricted (0, 0), do NOT fabricate 5745 MHz
            // or inherit a stale SoftAP channel: keep 0 until probed from the active p2p interface;
            // VendorCompatPolicy.resolveReportedFrequencyMhz guarantees non-zero for Xiaomi CarWith.
            unrestrictedFallback -> 0
            else -> requestedChannel
        }
        if (P2pChannelPolicy.isClientUnfriendly(freq)) {
            onLog("WARN: P2P GO came up on ${P2pChannelPolicy.describe(freq)} ($freq MHz) — FCC-domain phones cannot scan channels 12/13!")
        }
        logStationCoexistence(ssid, freq)

        val ownerAddr = group.owner?.deviceAddress?.trim()
        val initialIface = group.`interface`?.takeIf { it.isNotBlank() } ?: findInterfaceByIpv4("192.168.49.1")
        val initialMac = resolveP2pGroupMac(initialIface, ownerAddr)
        if (initialMac != null && channel > 0) {
            finishP2pGroupReady(initialIface, initialMac)
            return
        }

        // Ported from MiAuto P2pCredentialWaitPolicy + P2pInterfaceBssid:
        // Wait up to 3s for p2p interface IPv4/IPv6 EUI-64 link-local address (and pre-API 29
        // active operating frequency) to settle off the main thread.
        Thread({
            val startedAt = android.os.SystemClock.elapsedRealtime()
            var resolvedIface = initialIface
            var resolvedMac: String? = initialMac
            var probedChannel = channel
            while (gen == p2pGen) {
                if (resolvedIface.isNullOrBlank()) {
                    resolvedIface = findInterfaceByIpv4("192.168.49.1")
                }
                if (probedChannel <= 0 && !resolvedIface.isNullOrBlank()) {
                    val probedFreq = probeInterfaceFreqMhz(resolvedIface)
                    if (probedFreq > 0) {
                        probedChannel = freqMhzToChannel(probedFreq)
                        onLog("Wi-Fi P2P probed active frequency on $resolvedIface: ${probedFreq}MHz (ch=$probedChannel)")
                    }
                }
                if (resolvedMac == null) {
                    resolvedMac = resolveP2pGroupMac(resolvedIface, ownerAddr)
                }
                val ipReady = resolvedIface != null || getLocalIpv4()?.startsWith("192.168.49.") == true
                val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
                if (P2pCredentialWaitPolicy.ready(
                        ipReady = ipReady,
                        owner = group.isGroupOwner,
                        fromCurrentInterface = resolvedMac != null && resolvedIface != null,
                        maskedBssid = resolvedMac == null,
                        elapsedMillis = elapsed,
                    )
                ) {
                    break
                }
                try { Thread.sleep(250L) } catch (_: InterruptedException) { break }
            }
            if (gen != p2pGen) return@Thread
            if (resolvedMac == null) {
                onLog("Wi-Fi P2P BSSID unresolved after wait (${P2pInterfaceBssid.describe(resolvedIface)}); falling back to cached/wildcard")
                resolvedMac = lastKnownP2pBssid
            }
            val finalChannel = probedChannel
            mainHandler.post {
                if (gen == p2pGen) {
                    if (finalChannel > 0) channel = finalChannel
                    finishP2pGroupReady(resolvedIface, resolvedMac)
                }
            }
        }, "P2pBssidWait").start()
    }

    private fun finishP2pGroupReady(ifaceName: String?, resolvedMac: String?) {
        connectType = 1 // 1 = Wi-Fi P2P
        transportReady = true
        p2pStarting = false
        p2pOwnerMac = resolvedMac?.takeIf { SoftApBssidPolicy.isUsable(it) }
        if (p2pOwnerMac != null) {
            lastKnownP2pBssid = p2pOwnerMac
        }
        val ip = getLocalIpv4() ?: "192.168.49.1"
        onLog(
            "Wi-Fi P2P GO ready: SSID=$ssid psk=${passphrase.take(2)}*** freq=${channelToFreq(channel)} " +
                "IP=$ip iface=${ifaceName ?: "-"} ownerMac=${p2pOwnerMac ?: "wildcard"} type=1(P2P)",
        )
        onTransportReady?.invoke(connectType, ssid, channel)
    }

    private fun resolveP2pGroupMac(ifaceName: String?, ownerAddr: String?): String? {
        val hwMac = ifaceName?.let { readHardwareAddress(it) }
        val shellMac = InterfaceMacReader.read(ifaceName)
        val ipv6Mac = P2pInterfaceBssid.read(ifaceName)
        val secureMac = try {
            android.provider.Settings.Secure.getString(context.contentResolver, "wifi_p2p_device_address")
        } catch (_: Throwable) {
            null
        }
        return SoftApBssidPolicy.choose(
            staticOverride = ownerAddr,
            shellMac = shellMac,
            hardwareAddress = hwMac,
            ipv6DerivedMac = ipv6Mac,
        ) ?: SoftApBssidPolicy.choose(staticOverride = secureMac)
    }

    private fun readHardwareAddress(ifaceName: String): String? = try {
        NetworkInterface.getByName(ifaceName)?.hardwareAddress
            ?.takeIf { it.size == 6 }
            ?.joinToString(":") { "%02x".format(it) }
    } catch (_: Throwable) {
        null
    }

    private fun findInterfaceByIpv4(targetIp: String): String? = try {
        val ifaces = NetworkInterface.getNetworkInterfaces()
        var found: String? = null
        while (ifaces != null && ifaces.hasMoreElements()) {
            val nif = ifaces.nextElement()
            if (!nif.isUp || nif.isLoopback) continue
            val addrs = nif.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr is Inet4Address && addr.hostAddress == targetIp) {
                    found = nif.name
                    break
                }
            }
            if (found != null) break
        }
        found
    } catch (_: Throwable) {
        null
    }

    @Suppress("DEPRECATION")
    private fun logStationCoexistence(groupSsid: String, groupFreq: Int) {
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val info = wm.connectionInfo ?: return
            if (info.supplicantState == android.net.wifi.SupplicantState.COMPLETED) {
                val staFreq = info.frequency
                if (staFreq > 0) {
                    onLog("Wi-Fi P2P STA-coexistence notice: car STA connected on ${staFreq}MHz while hosting GO '$groupSsid' (goFreq=${groupFreq}MHz); single-radio retuning can cause video stutter")
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun diagnosticSnapshot(): String = buildString {
        appendLine("transportReady=$transportReady ssid=$ssid passphrase=$passphrase")
        appendLine("channel=$channel freq=${channelToFreq(channel)} connectType=$connectType p2pOwnerMac=${p2pOwnerMac ?: "-"}")
        appendLine("p2pManager=${p2pManager != null} p2pChannel=${p2pChannel != null} localIpv4=${getLocalIpv4() ?: "-"}")
        appendLine("wifiMac=${getWifiMacAddress() ?: "-"}")
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val apState = try {
            wifiManager?.let { WifiManager::class.java.getMethod("getWifiApState").invoke(it) as? Int }
        } catch (t: Throwable) {
            null
        }
        appendLine("wifiEnabled=${wifiManager?.isWifiEnabled} apState=${apState ?: -1} p2pSupported=${context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_WIFI_DIRECT)}")
    }

    fun buildBleConnectionJson(
        carName: String,
        clientInfo: BleClientInfo = BleClientInfo(),
    ): JSONObject {
        if (connectType == 2) {
            refreshRunningSoftApConfig(channel)
        }
        val reportedMac = sanitizeMac(
            if (connectType == 1) {
                p2pOwnerMac ?: "02:00:00:00:00:00"
            } else {
                getWifiMacAddress(preferSoftAp = true) ?: "02:00:00:00:00:00"
            }
        )
        // ICCOA ServerConnectionInfo "type" (verified against UCarHu ShareLinkService):
        // 1001 = Wi-Fi P2P GO, 1002 = SoftAP (all brands including vivo/OPPO/Xiaomi).
        val wireType = resolveWireConnectType(connectType)
        val reportedFreq = VendorCompatPolicy.resolveReportedFrequencyMhz(
            reportedChannel = channel,
            vendor = clientInfo.vendor,
            preferredChannel = if (clientInfo.channel > 0) clientInfo.channel else VendorCompatPolicy.DEFAULT_SAFE_5G_CHANNEL,
            phoneBand = clientInfo.band,
        )
        return JSONObject().apply {
            put("name", carName)
            put("ssid", ssid)
            put("psk", passphrase)
            put("mac", reportedMac)
            put("freq", reportedFreq)
            put("port", 0)
            put("type", wireType)
        }
    }

    fun channelToFreq(ch: Int): Int = VendorCompatPolicy.channelToFreqMhz(ch)

    private fun freqMhzToChannel(freqMhz: Int): Int = when {
        freqMhz == 2484 -> 14
        freqMhz >= 5000 -> (freqMhz - 5000) / 5
        freqMhz in 2412..2472 -> (freqMhz - 2407) / 5
        else -> 0
    }

    private fun readP2pGroupFrequency(group: WifiP2pGroup): Int {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            return group.frequency
        }
        return try {
            val m = WifiP2pGroup::class.java.getMethod("getFrequency")
            (m.invoke(group) as? Int)?.takeIf { it > 0 } ?: 0
        } catch (_: Throwable) {
            0
        }
    }

    /**
     * Best-effort off-main-thread read of the live operating frequency on a pre-API 29 `p2p-*`
     * interface via `iw dev <iface> info` (read-only). Returns 0 if unavailable.
     */
    private fun probeInterfaceFreqMhz(ifaceName: String): Int {
        if (!ifaceName.matches(Regex("[a-zA-Z0-9_.-]+"))) return 0
        return try {
            val proc = ProcessBuilder("iw", "dev", ifaceName, "info")
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().use { it.readText() }
            proc.waitFor(400L, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (proc.isAlive) proc.destroyForcibly()
            val m = Regex("channel\\s+\\d+\\s+\\((\\d{4})\\s*MHz\\)").find(out)
            m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        } catch (_: Throwable) {
            0
        }
    }

    private fun getWifiMacAddress(preferSoftAp: Boolean = true): String? {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            val entries = ArrayList<NetIfaceMac>()
            val apCandidates = ArrayList<ApInterfaceCandidate>()
            var hasDedicatedSoftApUp = false
            while (ifaces != null && ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                val name = iface.name.orEmpty()
                val isUp = try { iface.isUp } catch (_: Throwable) { false }
                val isLoopback = try { iface.isLoopback } catch (_: Throwable) { false }
                if (isUp && isDedicatedSoftApInterface(name)) {
                    hasDedicatedSoftApUp = true
                }
                val hw = try { iface.hardwareAddress } catch (_: Throwable) { null }
                val hwMac = if (hw != null && hw.size == 6) {
                    hw.joinToString(":") { "%02x".format(it) }
                } else {
                    null
                }
                // Non-blocking MAC recovery only (sysfs + EUI-64 IPv6; never spawn `ip link` on Binder/Main thread)
                val resolvedMac = SoftApBssidPolicy.choose(
                    hardwareAddress = hwMac,
                    shellMac = if (isUp && !isLoopback && (isDedicatedSoftApInterface(name) || name.startsWith("p2p", true))) {
                        InterfaceMacReader.fromSysfs(name)
                    } else null,
                    ipv6DerivedMac = if (isUp && !isLoopback && (isDedicatedSoftApInterface(name) || name.startsWith("p2p", true))) {
                        P2pInterfaceBssid.read(name)
                    } else null,
                )
                entries += NetIfaceMac(
                    name = name,
                    isUp = isUp,
                    mac = resolvedMac,
                )
                val siteIpv4 = try {
                    iface.inetAddresses.toList()
                        .filterIsInstance<Inet4Address>()
                        .firstOrNull { it.isSiteLocalAddress }
                        ?.hostAddress
                } catch (_: Throwable) {
                    null
                }
                apCandidates += ApInterfaceCandidate(name, isLoopback, isUp, siteIpv4)
            }
            val selected = selectInterfaceMac(
                ifaces = entries,
                preferSoftAp = preferSoftAp,
                localOnlyHotspotBssid = localOnlyHotspotBssid,
                localOnlyHotspotActive = localOnlyHotspotReservation != null,
            )
            if (selected != null) return selected
            // Preserve the wlan0 STA MAC leak guard: if a dedicated SoftAP interface or
            // LocalOnlyHotspot is active and its real BSSID is masked, return null (wildcard)
            // instead of falling through to SoftApNetworkPolicy and risking wlan0 STA MAC leakage.
            if (preferSoftAp && !hasDedicatedSoftApUp && localOnlyHotspotReservation == null) {
                val pickedAp = SoftApNetworkPolicy.pickApInterface(apCandidates, stationIpv4 = readStationIpv4())
                if (pickedAp != null) {
                    return SoftApBssidPolicy.choose(
                        shellMac = InterfaceMacReader.fromSysfs(pickedAp.name),
                        hardwareAddress = readHardwareAddress(pickedAp.name),
                        ipv6DerivedMac = P2pInterfaceBssid.read(pickedAp.name),
                    )
                }
            }
            null
        } catch (_: Throwable) {
            if (preferSoftAp) localOnlyHotspotBssid else null
        }
    }

    @Suppress("DEPRECATION")
    private fun readStationIpv4(): String? = try {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val ipInt = wm?.connectionInfo?.ipAddress ?: 0
        if (ipInt == 0) null
        else "${ipInt and 0xFF}.${(ipInt ushr 8) and 0xFF}.${(ipInt ushr 16) and 0xFF}.${(ipInt ushr 24) and 0xFF}"
    } catch (_: Throwable) {
        null
    }

    fun getLocalIpv4(): String? {
        return try {
            val candidates = ArrayList<String>()
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        addr.hostAddress?.let { candidates += it }
                    }
                }
            }
            candidates.firstOrNull { it.startsWith("192.168.") }
                ?: candidates.firstOrNull { it.startsWith("10.") || it.startsWith("172.") }
                ?: candidates.firstOrNull()
        } catch (_: Throwable) {
            null
        }
    }

    private fun loadOrCreateSoftApPassphrase(): String {
        return try {
            val sp = context.getSharedPreferences("lynkco_carlink_prefs", Context.MODE_PRIVATE)
            val saved = sp.getString("softap_psk", null)?.trim().orEmpty()
            if (saved.length >= 8) {
                saved
            } else {
                val defaultPsk = DEFAULT_SOFTAP_PSK
                sp.edit().putString("softap_psk", defaultPsk).apply()
                defaultPsk
            }
        } catch (_: Throwable) {
            DEFAULT_SOFTAP_PSK
        }
    }

    private fun generatePassphrase(): String {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        return (1..8).map { chars[random.nextInt(chars.length)] }.joinToString("")
    }

    internal data class NetIfaceMac(
        val name: String,
        val isUp: Boolean,
        val mac: String?,
    )

    companion object {
        const val WIRE_TYPE_P2P = 1001
        const val WIRE_TYPE_SOFTAP = 1002
        const val DEFAULT_SOFTAP_PSK = "Lynk820A"

        fun resolveWireConnectType(connectType: Int): Int =
            if (connectType == 1) WIRE_TYPE_P2P else WIRE_TYPE_SOFTAP

        fun sanitizeMac(mac: String): String =
            mac.replace(Regex("(?i)ffffff(?=[0-9a-f]{2})"), "")

        internal fun isDedicatedSoftApInterface(name: String): Boolean =
            name.equals("ap0", ignoreCase = true) ||
                name.equals("softap0", ignoreCase = true) ||
                name.startsWith("swlan", ignoreCase = true) ||
                name.equals("wlan1", ignoreCase = true) ||
                name.equals("wlan2", ignoreCase = true) ||
                name.startsWith("ap_br_", ignoreCase = true)

        internal fun selectInterfaceMac(
            ifaces: List<NetIfaceMac>,
            preferSoftAp: Boolean,
            localOnlyHotspotBssid: String?,
            localOnlyHotspotActive: Boolean,
        ): String? {
            if (preferSoftAp) {
                val bssid = localOnlyHotspotBssid?.trim()?.lowercase()
                if (!bssid.isNullOrEmpty() && bssid != "00:00:00:00:00:00" && bssid != "02:00:00:00:00:00") {
                    return bssid
                }
            }
            var softApMac: String? = null
            var hasDedicatedSoftApIface = false
            var wlanMac: String? = null
            var p2pMac: String? = null
            for (iface in ifaces) {
                val isDedicatedSoftAp = isDedicatedSoftApInterface(iface.name)
                if (isDedicatedSoftAp && iface.isUp) {
                    hasDedicatedSoftApIface = true
                }
                val formatted = iface.mac?.trim()?.lowercase() ?: continue
                if (formatted.isEmpty() || formatted == "00:00:00:00:00:00" || formatted == "02:00:00:00:00:00") {
                    continue
                }
                when {
                    isDedicatedSoftAp -> if (softApMac == null) softApMac = formatted
                    iface.name.equals("wlan0", ignoreCase = true) -> if (wlanMac == null) wlanMac = formatted
                    iface.name.startsWith("p2p", ignoreCase = true) -> if (p2pMac == null) p2pMac = formatted
                }
            }
            return if (preferSoftAp) {
                if (softApMac != null) {
                    softApMac
                } else if (hasDedicatedSoftApIface || localOnlyHotspotActive) {
                    // Dedicated SoftAP interface (e.g. swlan0) or LocalOnlyHotspot is active,
                    // but its real BSSID is hidden by Android privacy rules. Return null so BLE
                    // reports wildcard 02:00:00:00:00:00 instead of leaking wlan0's STA MAC,
                    // which causes Xiaomi CarWith to drop the SoftAP group and time out after 10s.
                    null
                } else {
                    wlanMac ?: p2pMac
                }
            } else {
                p2pMac ?: wlanMac ?: softApMac
            }
        }

        fun bandLabelForChannel(ch: Int): String = if (ch > 14) "5G" else "2.4G"

        /**
         * Resolves actual SoftAP channel from legacy WifiConfiguration (Android 9 / 820A):
         * NEVER report a 5GHz channel (e.g. 149 / 5745 MHz) when apBand == 0 (2.4GHz).
         */
        fun resolveLegacySoftApChannel(apBand: Int, apChannel: Int, preferredChannel: Int): Int = when {
            apChannel > 0 -> apChannel
            apBand == 1 -> if (preferredChannel >= 36) preferredChannel else 149
            else -> if (preferredChannel in 1..14) preferredChannel else 6
        }

        fun resolveModernSoftApChannel(modernBand: Int, modernChannel: Int, preferredChannel: Int): Int = when {
            modernChannel > 0 -> modernChannel
            modernBand == 2 -> if (preferredChannel >= 36) preferredChannel else 149
            modernBand == 1 -> if (preferredChannel in 1..14) preferredChannel else 6
            else -> preferredChannel
        }

        /**
         * Detects Lynk&Co 820A SoftAP DHCP pool exhaustion (192.168.5.2..14, 13-IP / 3d lease)
         * from dnsmasq logcat lines.
         */
        fun extractLatestDhcpExhaustionLine(logText: String): String? {
            if (logText.isBlank()) return null
            var latest: String? = null
            for (raw in logText.lineSequence()) {
                val line = raw.trim()
                if (line.contains("no address available", ignoreCase = true) &&
                    (line.contains("DHCPDISCOVER", ignoreCase = true) || line.contains("192.168.5."))
                ) {
                    latest = line
                }
            }
            return latest
        }

        fun isDhcpExhaustionLog(logText: String): Boolean =
            extractLatestDhcpExhaustionLine(logText) != null
    }
}
