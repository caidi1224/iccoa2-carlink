package com.lynkco.carlink.protocol

import android.media.AudioManager
import com.lynkco.carlink.carlink.MusicSnapshot
import com.lynkco.carlink.carlink.NaviSnapshot
import com.lynkco.carlink.carlink.PhoneStateSnapshot
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure Kotlin ICCOA 2.0 / 3.0 Server handling:
 * - CERT    TCP 57249: serves clean Lynk&Co 820A certificate
 * - AUTH    TCP 57209: ECDH(secp256r1) + ECDSA + PIN-bound HMAC + HKDF AES-128-GCM session key
 * - CONTROL TCP 57219: GetUCarConfigResponse (workModes |= 2048), Heartbeat, GetAppList,
 *                      StartNewCastChannelRequest(7246), InvokeApp(castChannelId=2), NavigationInfo
 */
class IccoaSessionServer(
    private val carCertBytesProvider: () -> ByteArray,
    private val carConfigProvider: () -> IccoaProto.CarConfigSpec,
    private val pinProvider: (peerIp: String) -> String,
    private val protocolCompat10Provider: () -> Boolean = { false },
    private val hasPairedPhoneProvider: (peerIp: String) -> Boolean = { true },
    private val authKeyPair: java.security.KeyPair = IccoaCrypto.generateEcKeyPair(),
    private val onLog: (String) -> Unit,
    private val onAuthenticated: (phoneIp: String) -> Unit,
    private val onAppListReceived: (List<IccoaProto.PhoneAppInfo>) -> Unit,
    private val onAppDetailInfoReceived: (List<IccoaProto.PhoneAppInfo>) -> Unit = {},
    private val onSecondaryChannelReady: (port: Int) -> Unit,
    private val onNavigationReceived: (NaviSnapshot) -> Unit,
    private val onMusicReceived: (MusicSnapshot) -> Unit = {},
    private val onPhoneStateReceived: (PhoneStateSnapshot) -> Unit = {},
    private val onMirrorStateChanged: (Int) -> Unit = {},
    private val onAudioStateChanged: (audioType: Int, state: Int) -> Unit = { _, _ -> },
    private val onAppStateChanged: (appId: Int, pkg: String, state: Int, castChannelId: Int, rotation: Int) -> Unit = { _, _, _, _, _ -> },
    private val onDisconnected: (String) -> Unit,
    private val onPortConflict: ((port: Int, name: String) -> Unit)? = null,
    private val vendorProvider: () -> PhoneVendor = { PhoneVendor.GENERIC },
    private val externalActivityMsProvider: () -> Long = { 0L },
    private val dayOrNightModeProvider: () -> Int = { IccoaProto.DayOrNightMode.DAY },
    private val authWorkModeOverrideProvider: () -> Int = { 0 },
    private val onEcdhSharedSecretVerified: (phoneId: String, sharedSecret: ByteArray) -> Unit = { _, _ -> },
    private val canRecordMicrophone: () -> Boolean = { false },
    private val onCallInfoReceived: (IccoaProto.CallInfoMsg) -> Unit = {},
    private val onNotificationAdded: (IccoaProto.PhoneNotificationMsg) -> Unit = {},
    private val onNotificationsDeleted: (List<Int>) -> Unit = {},
    audioManager: AudioManager? = null,
) {
    private val running = AtomicBoolean(false)
    private val sessionGen = AtomicLong(0L)
    private val getUCarConfigSeenInGen = AtomicLong(0L)
    private val sendExec = Executors.newSingleThreadExecutor()
    private val sensorSendExec = Executors.newSingleThreadExecutor()

    private val audioPlayer = IccoaAudioPlayer(
        audioManager = audioManager,
        vendorProvider = vendorProvider,
        onLog = onLog,
        onAudioFocusChanged = { audioType, focusChange ->
            val policyMode = when (focusChange) {
                AudioManager.AUDIOFOCUS_LOSS,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> IccoaProto.AudioPolicyMode.PAUSE_ON_FOCUS_LOSS
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> IccoaProto.AudioPolicyMode.DUCK
                else -> IccoaProto.AudioPolicyMode.NORMAL
            }
            sendAudioPlayerControl(audioType, policyMode)
        },
    )

    private var certServer: ServerSocket? = null
    private var authServer: ServerSocket? = null
    private var controlServer: ServerSocket? = null

    @Volatile
    private var activeControlSocket: Socket? = null

    @Volatile
    private var activeSensorSocket: Socket? = null

    @Volatile
    private var activeSensorSessionGen: Long = 0L

    @Volatile
    private var sensorOut: DataOutputStream? = null

    @Volatile
    private var controlOut: DataOutputStream? = null

    @Volatile
    private var sessionKey: ByteArray? = null

    @Volatile
    var lastPhoneWorkModes: Int = 0
        private set

    @Volatile
    var sessionCompat1x: Boolean = protocolCompat10Provider()
        private set

    @Volatile
    var lastAuthProductName: String = ""
        private set

    @Volatile
    var lastPhoneProtoVersion: Int = 0
        private set

    @Volatile
    var lastAuthPhoneId: String = ""
        private set

    @Volatile
    private var lastAuthPeerIp: String = ""
    @Volatile
    private var lastAuthPin: String = ""
    @Volatile
    private var lastAuthResult: String = "none"
    @Volatile
    private var forceNormalPairingOnNextQuickReconnect: Boolean = false
    @Volatile
    private var lastControlPeerIp: String = ""
    @Volatile
    private var lastCertServedTo: String = ""

    fun start() {
        if (!running.compareAndSet(false, true)) return
        Thread({ acceptLoop(IccoaProto.Ports.CERT, "Cert") { handleCertSocket(it) } }, "IccoaCert").start()
        Thread({ acceptLoop(IccoaProto.Ports.AUTH, "Auth") { handleAuthSocket(it) } }, "IccoaAuth").start()
        Thread({ acceptLoop(IccoaProto.Ports.CONTROL, "Control") { handleControlSocket(it) } }, "IccoaCtrl").start()
        onLog(
            "ICCOA 2.0 Server listening CERT:${IccoaProto.Ports.CERT} / " +
                "AUTH:${IccoaProto.Ports.AUTH} / CTRL:${IccoaProto.Ports.CONTROL}",
        )
    }

    fun feedExternalAudio(audioType: Int, audioBytes: ByteArray) {
        audioPlayer.feedExternalAudio(audioType, audioBytes)
    }

    /**
     * Releases the Car-side CONTROL ServerSocket (57219) when USB AOA announces that the phone
     * hosts 57219, so AOA's local proxy can bind 127.0.0.1:57219 without EADDRINUSE or loopback.
     */
    fun releaseControlServerForAoa() {
        val srv = controlServer ?: return
        controlServer = null
        try { srv.close() } catch (_: Throwable) {}
        onLog("Released Car CONTROL ServerSocket(57219) for USB AOA phone-hosted proxy")
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try { certServer?.close() } catch (_: Throwable) {}
        try { authServer?.close() } catch (_: Throwable) {}
        try { controlServer?.close() } catch (_: Throwable) {}
        try { activeControlSocket?.close() } catch (_: Throwable) {}
        try { activeSensorSocket?.close() } catch (_: Throwable) {}
        activeControlSocket = null
        activeSensorSocket = null
        activeSensorSessionGen = 0L
        sensorOut = null
        sessionCompat1x = protocolCompat10Provider()
        audioPlayer.disconnect()
        controlOut = null
        sessionKey = null
    }

    fun sendRequestNewClusterChannel(port: Int = IccoaProto.Ports.RTSP_SECONDARY_CLUSTER) {
        val frame = IccoaFrame.createCarPb3(
            category = CmdCategory.CONTROL,
            methodIndex = IccoaProto.ControlMethod.START_NEW_CAST_CHANNEL_REQUEST,
            messageType = MessageType.REQ,
            payload = IccoaProto.encodeStartNewCastChannelRequest(port),
        )
        sendControlFrame(frame, "StartNewCastChannelRequest(port=$port)")
    }

    fun sendInvokeMapOnCluster(
        appId: Int,
        packageName: String,
        width: Int,
        height: Int,
        castChannelId: Int = IccoaProto.Ports.RTSP_SECONDARY_CLUSTER,
        invokeState: Int = IccoaProto.AppInvokeCategory.START,
        displayMode: Int = 3,
        rotation: Int = 1,
        windowType: Int = 1,
    ) {
        val alignedW = if (castChannelId == IccoaProto.Ports.RTSP_PRIMARY) {
            1920
        } else {
            if (width > 0) ((width / 16) * 16).coerceAtLeast(16) else 1280
        }
        val alignedH = if (castChannelId == IccoaProto.Ports.RTSP_PRIMARY) {
            1080
        } else {
            if (height > 0) ((height / 16) * 16).coerceAtLeast(16) else 720
        }
        val frame = IccoaFrame.createCarPb3(
            category = CmdCategory.CONTROL,
            methodIndex = IccoaProto.ControlMethod.INVOKE_APP,
            messageType = MessageType.SEND_SYNC,
            payload = IccoaProto.encodeInvokeApp(
                appId = appId,
                packageName = packageName,
                invokeState = invokeState,
                displayMode = displayMode,
                displayWidth = alignedW,
                displayHeight = alignedH,
                rotation = rotation,
                windowType = windowType,
                castChannelId = castChannelId,
            ),
        )
        val action = when (invokeState) {
            IccoaProto.AppInvokeCategory.START -> "START"
            IccoaProto.AppInvokeCategory.STOP -> "STOP"
            IccoaProto.AppInvokeCategory.PAUSE -> "PAUSE"
            IccoaProto.AppInvokeCategory.RESUME -> "RESUME"
            IccoaProto.AppInvokeCategory.UPDATE -> "UPDATE"
            else -> "state=$invokeState"
        }
        sendControlFrame(frame, "InvokeApp($action id=$appId, $packageName -> ch=$castChannelId, ${alignedW}x${alignedH}, mode=$displayMode rot=$rotation win=$windowType)")
    }

    fun sendNotifyCarToForeground(castChannelId: Int = IccoaProto.Ports.RTSP_PRIMARY) {
        val compat10 = sessionCompat1x
        val payload = ProtoWire.Writer().apply {
            writeVarintField(1, System.currentTimeMillis())
            if (!compat10) {
                writeInt32Force(2, castChannelId)
            }
        }.toByteArray()
        val frame = IccoaFrame.createCarPb3(
            category = CmdCategory.CONTROL,
            methodIndex = IccoaProto.ControlMethod.NOTIFY_CAR_TO_FOREGROUND,
            messageType = MessageType.SEND,
            payload = payload,
        )
        sendControlFrame(frame, "NotifyCarToForeground(ch=$castChannelId, compat1x=$compat10)")
    }

    fun sendNotifyCarToBackground(castChannelId: Int = IccoaProto.Ports.RTSP_PRIMARY) {
        val compat10 = sessionCompat1x
        val payload = IccoaProto.encodeNotifyCarToBackground(castChannelId, compat10)
        val frame = IccoaFrame.createCarPb3(
            category = CmdCategory.CONTROL,
            methodIndex = IccoaProto.ControlMethod.NOTIFY_CAR_TO_BACKGROUND,
            messageType = MessageType.SEND,
            payload = payload,
        )
        sendControlFrame(frame, "NotifyCarToBackground(ch=$castChannelId, compat1x=$compat10)")
    }

    fun sendPauseCast(castChannelId: Int = IccoaProto.Ports.RTSP_PRIMARY) {
        val compat10 = sessionCompat1x
        if (!supportsPauseCast(compat10, lastPhoneProtoVersion)) {
            onLog("PauseCast skipped in legacy ICCOA 1.x session (protoVer=$lastPhoneProtoVersion < $ICCOA_PROTOCOL_VERSION_CODE_1_7)")
            return
        }
        val payload = IccoaProto.encodePauseCast(castChannelId, compat10 = compat10)
        val frame = IccoaFrame.createCarPb3(
            category = CmdCategory.CONTROL,
            methodIndex = IccoaProto.ControlMethod.PAUSE_CAST,
            messageType = MessageType.SEND,
            payload = payload,
        )
        sendControlFrame(frame, "PauseCast(ch=$castChannelId, compat1x=$compat10)")
    }

    fun sendNotifySwitchDayOrNight(isNight: Boolean) {
        val frame = IccoaFrame.createCarPb3(
            category = CmdCategory.CONTROL,
            methodIndex = IccoaProto.ControlMethod.NOTIFY_SWITCH_DAY_OR_NIGHT,
            messageType = MessageType.SEND,
            payload = IccoaProto.encodeNotifySwitchDayOrNight(isNight),
        )
        sendControlFrame(frame, "NotifySwitchDayOrNight(isNight=$isNight)")
    }

    fun isSensorConnected(): Boolean = activeSensorSocket != null && sensorOut != null

    fun sendSensorGps(
        altitude: Double,
        latitude: Double,
        longitude: Double,
        speedKmh: Int,
        headingDeg: Int,
        timestampMs: Long = System.currentTimeMillis(),
    ) {
        val payload = IccoaProto.encodeSensorGps(
            altitude = altitude,
            latitude = latitude,
            longitude = longitude,
            speedKmh = speedKmh,
            headingDeg = headingDeg,
            timestampMs = timestampMs,
        )
        sendSensorFrame(IccoaProto.SensorMethod.GPS, payload, null)
    }

    fun sendSensorGear(gearState: Int, speedKmh: Int) {
        val payload = IccoaProto.encodeSensorGearInfo(gearState = gearState, speedKmh = speedKmh)
        sendSensorFrame(IccoaProto.SensorMethod.GEAR_INFO, payload, null)
    }

    fun sendSensorDayNight(isNight: Boolean, backupLampOn: Boolean = false) {
        val lightsPayload = IccoaProto.encodeSensorLights(
            lowBeamOn = isNight,
            clearanceLampOn = isNight,
            backupLampOn = backupLampOn,
        )
        sendSensorFrame(IccoaProto.SensorMethod.LIGHTS, lightsPayload, null)
        val luxPayload = IccoaProto.encodeSensorLightInfo(
            currentLux = if (isNight) 15.0 else 5000.0,
        )
        sendSensorFrame(IccoaProto.SensorMethod.LIGHT_SENSOR_INFO, luxPayload, null)
    }

    fun sendSensorBattery(
        currentPower: Int,
        maxPower: Int = 100,
        isLowPower: Boolean = currentPower in 1..20,
    ) {
        val payload = IccoaProto.encodeSensorBattery(currentPower, maxPower, isLowPower)
        sendSensorFrame(IccoaProto.SensorMethod.BATTERY, payload, null)
    }

    fun sendSensorOil(
        currentFuel: Int,
        maxFuel: Int = 100,
        isLowFuel: Boolean = currentFuel in 1..15,
    ) {
        val payload = IccoaProto.encodeSensorOil(currentFuel, maxFuel, isLowFuel)
        sendSensorFrame(IccoaProto.SensorMethod.OIL, payload, null)
    }

    fun sendSensorGyroScope(
        x: Double,
        y: Double,
        z: Double,
        timestampMs: Long = System.currentTimeMillis(),
    ) {
        val payload = IccoaProto.encodeSensorGyroScope(x, y, z, timestampMs)
        sendSensorFrame(IccoaProto.SensorMethod.GYRO_SCOPE, payload, null)
    }

    fun sendSensorAcceleration(
        x: Double,
        y: Double,
        z: Double,
        timestampMs: Long = System.currentTimeMillis(),
    ) {
        val payload = IccoaProto.encodeSensorAcceleration(x, y, z, timestampMs)
        sendSensorFrame(IccoaProto.SensorMethod.ACCELERATION, payload, null)
    }

    private fun sendSensorFrame(methodIndex: Int, rawPayload: ByteArray, logLabel: String?) {
        val out = sensorOut ?: return
        val key = sessionKey
        val finalPayload = if (key != null && rawPayload.isNotEmpty()) {
            IccoaCrypto.encryptUCarPayload(key, rawPayload)
        } else {
            rawPayload
        }
        val frame = IccoaFrame.createCarPb3(
            category = CmdCategory.SENSOR,
            methodIndex = methodIndex,
            messageType = MessageType.SEND,
            payload = finalPayload,
        )
        val bytes = frame.encode()
        sensorSendExec.execute {
            if (sensorOut !== out) return@execute
            try {
                out.write(bytes)
                out.flush()
                if (logLabel != null) onLog("SENSOR TX -> $logLabel (len=${bytes.size}B)")
            } catch (t: Throwable) {
                onLog("SENSOR TX failed (m=$methodIndex): ${t.message}")
            }
        }
    }

    fun sendGetAppList() {
        val frame = IccoaFrame.createCarPb3(
            category = CmdCategory.CONTROL,
            methodIndex = IccoaProto.ControlMethod.GET_APP_LIST_REQUEST,
            messageType = MessageType.REQ,
            payload = ByteArray(0),
        )
        sendControlFrame(frame, "GetAppListRequest")
    }

    fun sendGetAppDetailInfo(appIds: List<Int>) {
        val validIds = appIds.filter { it > 0 }
        if (validIds.isEmpty()) return
        val frame = IccoaFrame.createCarPb3(
            category = CmdCategory.CONTROL,
            methodIndex = IccoaProto.ControlMethod.GET_APP_DETAIL_INFO_REQUEST,
            messageType = MessageType.REQ,
            payload = IccoaProto.encodeGetAppDetailInfoRequest(validIds),
        )
        sendControlFrame(frame, "GetAppDetailInfoRequest(${validIds.size} apps: ${validIds.joinToString(",")})")
    }

    fun sendCustomKey(action: Int, keyCode: Int, channelId: Int = 1) {
        val frame = IccoaFrame.createCarPb3(
            category = CmdCategory.CONTROL,
            methodIndex = IccoaProto.ControlMethod.CUSTOM_KEY_EVENT,
            messageType = MessageType.SEND,
            payload = IccoaProto.encodeCustomKeyEvent(action, keyCode, channelId),
        )
        sendControlFrame(frame, "CustomKeyEvent($keyCode)")
    }

    fun sendAwakenVoiceAssistant(
        pcmData: ByteArray = ByteArray(0),
        sampleRate: Int = 16000,
        channelMask: Int = 16,
        encodingFormat: Int = 2,
        source: String = "",
    ): Boolean {
        if (controlOut == null) return false
        val frame = IccoaFrame.createCarPb3(
            category = CmdCategory.CONTROL,
            methodIndex = IccoaProto.ControlMethod.AWAKEN_VOICE_ASSISTANT,
            messageType = MessageType.SEND,
            payload = IccoaProto.encodeAwakenVoiceAssistant(
                pcmData = pcmData,
                sampleRate = sampleRate,
                channelMask = channelMask,
                encodingFormat = encodingFormat,
                source = source,
            ),
        )
        sendControlFrame(frame, "AwakenVoiceAssistant(sr=$sampleRate, pcm=${pcmData.size}B)")
        return true
    }

    fun sendVrCmd(cmd: Int, source: String = ""): Boolean {
        if (controlOut == null) return false
        val frame = IccoaFrame.createCarPb3(
            category = CmdCategory.CONTROL,
            methodIndex = IccoaProto.ControlMethod.VR_CMD_TO_PHONE,
            messageType = MessageType.SEND,
            payload = IccoaProto.encodeVrCmdToPhone(cmd, source),
        )
        sendControlFrame(frame, "VRCmdToPhone(cmd=$cmd)")
        return true
    }

    fun sendCarVrState(isVrActive: Boolean): Boolean {
        if (controlOut == null) return false
        val frame = IccoaFrame.createCarPb3(
            category = CmdCategory.CONTROL,
            methodIndex = IccoaProto.ControlMethod.NOTIFY_CAR_VR_STATE,
            messageType = MessageType.SEND,
            payload = IccoaProto.encodeNotifyCarVrState(isVrActive),
        )
        sendControlFrame(frame, "NotifyCarVrState(active=$isVrActive)")
        return true
    }

    fun sendAudioPlayerControl(
        audioType: Int,
        policyMode: Int,
        bufferingCount: Int = 0,
        speedAdjustStep: Int = 0,
    ): Boolean {
        if (controlOut == null) return false
        val frame = IccoaFrame.createCarPb3(
            category = CmdCategory.CONTROL,
            methodIndex = IccoaProto.ControlMethod.AUDIO_PLAYER_CONTROL,
            messageType = MessageType.SEND,
            payload = IccoaProto.encodeAudioPlayerControl(
                audioType = audioType,
                policyMode = policyMode,
                bufferingCount = bufferingCount,
                speedAdjustStep = speedAdjustStep,
            ),
        )
        sendControlFrame(frame, "AudioPlayerControl(type=$audioType, policy=$policyMode)")
        return true
    }

    fun sendPickUpCall(): Boolean {
        if (controlOut == null) return false
        val frame = IccoaFrame.createCarPb3(
            category = CmdCategory.CONTROL,
            methodIndex = IccoaProto.ControlMethod.PICK_UP_CALL,
            messageType = MessageType.SEND,
            payload = IccoaProto.encodePickUpCall(),
        )
        sendControlFrame(frame, "PickUpCall")
        return true
    }

    fun sendHangUpCall(): Boolean {
        if (controlOut == null) return false
        val frame = IccoaFrame.createCarPb3(
            category = CmdCategory.CONTROL,
            methodIndex = IccoaProto.ControlMethod.NOTIFY_CALL_HUNG_UP,
            messageType = MessageType.SEND,
            payload = IccoaProto.encodeNotifyCallHungUp(),
        )
        sendControlFrame(frame, "NotifyCallHungUp")
        return true
    }

    fun sendPoiAddress(
        name: String,
        address: String,
        latitude: Double,
        longitude: Double,
        altitude: Double = 0.0,
        coordType: Int = 1,
    ): Boolean {
        if (controlOut == null) return false
        val frame = IccoaFrame.createCarPb3(
            category = CmdCategory.CONTROL,
            methodIndex = IccoaProto.ControlMethod.POI_ADDRESS,
            messageType = MessageType.SEND,
            payload = IccoaProto.encodePoiAddress(name, address, latitude, longitude, altitude, coordType),
        )
        sendControlFrame(frame, "POIAddress")
        return true
    }

    fun sendClickNotification(id: Int, actionPendingIntentId: Int = 0): Boolean {
        if (controlOut == null) return false
        val frame = IccoaFrame.createCarPb3(
            category = CmdCategory.CONTROL,
            methodIndex = IccoaProto.ControlMethod.CLICK_NOTIFICATION,
            messageType = MessageType.SEND,
            payload = IccoaProto.encodeClickNotification(id, actionPendingIntentId),
        )
        sendControlFrame(frame, "ClickNotification(id=$id)")
        return true
    }

    fun sendDeleteNotifications(ids: List<Int>): Boolean {
        if (controlOut == null || ids.isEmpty()) return false
        val frame = IccoaFrame.createCarPb3(
            category = CmdCategory.CONTROL,
            methodIndex = IccoaProto.ControlMethod.DELETE_NOTIFICATION,
            messageType = MessageType.SEND,
            payload = IccoaProto.encodeDeleteNotification(ids),
        )
        sendControlFrame(frame, "DeleteNotification(ids=${ids.joinToString(",")})")
        return true
    }

    fun sendChangeAppRotation(
        appId: Int,
        packageName: String,
        rotation: Int,
        displayWidth: Int,
        displayHeight: Int,
        displayMode: Int = 0,
    ): Boolean {
        if (controlOut == null || (appId <= 0 && packageName.isBlank())) return false
        val frame = IccoaFrame.createCarPb3(
            category = CmdCategory.CONTROL,
            methodIndex = IccoaProto.ControlMethod.INVOKE_APP,
            messageType = MessageType.SEND_SYNC,
            payload = IccoaProto.encodeInvokeApp(
                appId = appId,
                packageName = packageName,
                invokeState = IccoaProto.AppInvokeCategory.UPDATE,
                displayMode = displayMode,
                displayWidth = displayWidth,
                displayHeight = displayHeight,
                rotation = rotation,
                castChannelId = IccoaProto.Ports.RTSP_PRIMARY,
            ),
        )
        sendControlFrame(frame, "ChangeAppRotation(id=$appId, rot=$rotation)")
        return true
    }

    fun sendDisconnect() {
        val out = controlOut
        val sock = activeControlSocket
        // Clear activeControlSocket BEFORE closing so handleControlSocket's finally block
        // does not fire a duplicate onDisconnected("控制通道已断开") after a clean local disconnect.
        activeControlSocket = null
        controlOut = null
        sessionKey = null
        audioPlayer.disconnect()
        if (out != null) {
            val frame = IccoaFrame.createCarPb3(
                category = CmdCategory.CONTROL,
                methodIndex = IccoaProto.ControlMethod.DISCONNECT,
                messageType = MessageType.SEND,
                payload = ByteArray(0),
            )
            val bytes = frame.encode()
            sendExec.execute {
                try {
                    out.write(bytes)
                    out.flush()
                    onLog("TX -> Disconnect (seq=${frame.seqId}, len=${bytes.size}B)")
                } catch (_: Throwable) {
                } finally {
                    try { sock?.close() } catch (_: Throwable) {}
                }
            }
        } else {
            try { sock?.close() } catch (_: Throwable) {}
        }
    }

    private fun acceptLoop(port: Int, name: String, handler: (Socket) -> Unit) {
        try {
            val server = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
            }
            when (port) {
                IccoaProto.Ports.CERT -> certServer = server
                IccoaProto.Ports.AUTH -> authServer = server
                IccoaProto.Ports.CONTROL -> controlServer = server
            }
            onLog("ICCOA $name server listening on port $port")
            while (running.get()) {
                val sock = server.accept()
                onLog("ICCOA $name accepted connection from ${sock.inetAddress.hostAddress}:${sock.port}")
                Thread({ handler(sock) }, "Iccoa$name-Client").start()
            }
        } catch (e: java.net.BindException) {
            if (running.get()) {
                onLog("ICCOA $name port $port ALREADY IN USE (likely UCarHu or another ICCOA head-unit app running in background): ${e.message}")
                onPortConflict?.invoke(port, name)
            }
        } catch (t: Throwable) {
            if (running.get()) onLog("ICCOA $name accept error: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun handleCertSocket(socket: Socket) {
        try {
            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())
            val req = IccoaFrame.readFromStream(input)
            val certBytes = carCertBytesProvider()
            val resp = IccoaFrame.createCarPb3(
                category = CmdCategory.CERT,
                methodIndex = IccoaProto.CertMethod.CAR_CERTIFICATE,
                messageType = MessageType.RES,
                payload = IccoaProto.encodeCarCertificate(certBytes),
                seqId = req.seqId,
            )
            output.write(resp.encode())
            output.flush()
            lastCertServedTo = socket.inetAddress.hostAddress ?: "unknown"
            onLog("CERT served (${certBytes.size} B) to ${socket.inetAddress.hostAddress}")
        } catch (t: Throwable) {
            onLog("CERT socket err: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            try { socket.close() } catch (_: Throwable) {}
        }
    }

    private fun handleAuthSocket(socket: Socket) {
        val peerIp = socket.inetAddress.hostAddress ?: "unknown"
        onLog("AUTH socket connected from $peerIp:${socket.port}")
        try {
            socket.soTimeout = 15000
            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())

            val sessionAgreementKeyPair = IccoaCrypto.generateEcKeyPair()
            var pendingSessionKey: ByteArray? = null
            var pendingSharedSecret: ByteArray? = null
            var pendingPhoneId = ""

            while (running.get() && !socket.isClosed) {
                val frame = IccoaFrame.readFromStream(input)
                when (frame.methodIndex) {
                    IccoaProto.AuthMethod.AUTH_REQUEST -> {
                        val authReq = IccoaProto.decodeAuthRequest(frame.payload)
                        lastPhoneWorkModes = authReq.workModes
                        lastAuthProductName = authReq.productName
                        lastPhoneProtoVersion = authReq.version
                        lastAuthPhoneId = authReq.phoneId
                        pendingPhoneId = authReq.phoneId
                        onLog("AUTH request from $peerIp (${authReq.productName}, id=${authReq.phoneId}, protoVer=${authReq.version}, phoneModes=0x${Integer.toHexString(authReq.workModes)}, Na=${authReq.randomNa.size}B, confirmed=${authReq.userConfirmed})")

                        val nb = IccoaCrypto.randomBytes(32)
                        val isQuickReconnect = authReq.authPk.isEmpty()
                        val hasPairedPhone = hasPairedPhoneProvider(peerIp) && !forceNormalPairingOnNextQuickReconnect
                        val authResultCode = selectAuthResultCode(isQuickReconnect, hasPairedPhone)
                        if (authResultCode == AUTH_RESULT_RESTART_NORMAL_PAIRING) {
                            forceNormalPairingOnNextQuickReconnect = false
                        }
                        val pin = pinProvider(peerIp)
                        val pinSource = if (pin == "000000") "reconnect-zero-PIN" else "current-PIN"
                        lastAuthPeerIp = peerIp
                        lastAuthPin = pin
                        lastAuthResult = "request-received(quickReconnect=$isQuickReconnect,resultCode=$authResultCode)"
                        onLog("AUTH pairing params: pin=$pin source=$pinSource quickReconnect=$isQuickReconnect hasPairedPhone=$hasPairedPhone resultCode=$authResultCode authPkLen=${authReq.authPk.size} agreementPkLen=${authReq.agreementPk.size}")
                        val restartNormal = authResultCode == AUTH_RESULT_RESTART_NORMAL_PAIRING
                        val myAuthPk = if (isQuickReconnect || restartNormal) ByteArray(0) else IccoaCrypto.encodeRawPublicKey(authKeyPair.public)
                        val myAgPk = if (restartNormal) ByteArray(0) else IccoaCrypto.encodeRawPublicKey(sessionAgreementKeyPair.public)
                        val pinBytes = pin.toByteArray(Charsets.UTF_8)

                        val myHmac = if (isQuickReconnect || restartNormal) {
                            ByteArray(0)
                        } else {
                            IccoaCrypto.pinBoundHmac(
                                message = IccoaCrypto.encodeRawPublicKey(authKeyPair.public) + authReq.authPk,
                                salt = nb + authReq.randomNa,
                                pinBytes = pinBytes,
                            )
                        }
                        val mySig = if (restartNormal) {
                            ByteArray(0)
                        } else {
                            IccoaCrypto.signEcdsa(
                                authKeyPair.private,
                                myAgPk + authReq.agreementPk + nb + authReq.randomNa,
                            )
                        }

                        if (!restartNormal && authReq.agreementPk.size >= 64) {
                            val peerAgPk = IccoaCrypto.decodeRawPublicKey(authReq.agreementPk)
                            val shared = IccoaCrypto.ecdhSharedSecret(sessionAgreementKeyPair.private, peerAgPk)
                            pendingSharedSecret = shared
                            pendingSessionKey = IccoaCrypto.deriveSessionKey(shared, authReq.randomNa + nb)
                        }

                        val isWiredAoa = peerIp == "127.0.0.1"
                        val compat10 = if (isWiredAoa) {
                            true
                        } else {
                            resolveSessionCompat1x(
                                phoneWorkModes = authReq.workModes,
                                protocolCompat10Override = protocolCompat10Provider(),
                            )
                        }
                        sessionCompat1x = compat10
                        val cfg = carConfigProvider()
                        val screenInfo = formatAuthScreenInfo(cfg)
                        val negotiatedVer = selectAuthProtocolVersion(
                            phoneVersion = authReq.version,
                            protocolCompat10 = compat10,
                        )
                        val authWorkModes = selectAuthWorkMode(
                            phoneWorkModes = authReq.workModes,
                            carWorkModes = cfg.workModes,
                            protocolCompat10 = compat10,
                            vendor = vendorProvider(),
                            overrideWorkMode = authWorkModeOverrideProvider(),
                        )
                        val authDayNight = dayOrNightModeProvider().let {
                            if (it == IccoaProto.DayOrNightMode.NIGHT) IccoaProto.DayOrNightMode.NIGHT
                            else IccoaProto.DayOrNightMode.DAY
                        }
                        val respPayload = IccoaProto.encodeAuthResponse(
                            version = negotiatedVer,
                            authPk = myAuthPk,
                            authPkHmac = myHmac,
                            agreementPk = myAgPk,
                            agreementPkSig = mySig,
                            randomNb = if (restartNormal) ByteArray(0) else nb,
                            resultCode = authResultCode,
                            workModes = authWorkModes,
                            dayOrNightMode = authDayNight,
                            screenInfo = screenInfo,
                        )
                        val respFrame = IccoaFrame.createCarPb3(
                            category = CmdCategory.AUTH,
                            methodIndex = IccoaProto.AuthMethod.AUTH_RESPONSE,
                            messageType = MessageType.RES,
                            payload = respPayload,
                            seqId = frame.seqId,
                        )
                        output.write(respFrame.encode())
                        output.flush()
                        onLog("AUTH response sent (quickReconnect=$isQuickReconnect, autoCompat1x=$compat10, ver=$negotiatedVer, workModes=0x${Integer.toHexString(authWorkModes)}, cfgModes=0x${Integer.toHexString(cfg.workModes)}, screenInfo=$screenInfo)")
                    }
                    IccoaProto.AuthMethod.GET_ATTRIBUTES_REQUEST -> {
                        val reqJson = IccoaProto.decodeGetAttributesRequest(frame.payload)
                        onLog("AUTH GetAttributesRequest: ${reqJson.take(180)}")
                        val resp = IccoaFrame.createCarPb3(
                            category = CmdCategory.AUTH,
                            methodIndex = IccoaProto.AuthMethod.GET_ATTRIBUTES_RESPONSE,
                            messageType = MessageType.RES,
                            payload = IccoaProto.encodeGetAttributesResponse("{}"),
                            seqId = frame.seqId,
                        )
                        output.write(resp.encode())
                        output.flush()
                        onLog("AUTH GetAttributesResponse sent")
                    }
                    IccoaProto.AuthMethod.AUTH_CONFIRM -> {
                        val cipher = IccoaProto.decodeAuthConfirmCipher(frame.payload)
                        val key = pendingSessionKey
                        if (key == null || cipher.size <= 24) {
                            lastAuthResult = "confirm-rejected(missingKey=${key == null}, cipherSize=${cipher.size})"
                            onLog("AUTH confirm rejected: missing sessionKey or invalid cipher (${cipher.size}B)")
                            break
                        }
                        val decryptedIp = try {
                            IccoaCrypto.decryptUCarPayload(key, cipher).toString(Charsets.UTF_8)
                        } catch (e: Throwable) {
                            lastAuthResult = "confirm-GCM-FAILED(${e.message})"
                            onLog("AUTH confirm GCM verification FAILED (${e.message}) -> rejecting session")
                            break
                        }
                        sessionKey = key
                        lastAuthResult = "confirm-verified(ip=$decryptedIp)"
                        onLog("AUTH confirm verified! cipher=${cipher.size}B decrypted='$decryptedIp' -> PIN & ECDH VERIFIED")
                        pendingSharedSecret?.let { shared ->
                            try {
                                onEcdhSharedSecretVerified(pendingPhoneId, shared.copyOf())
                            } catch (t: Throwable) {
                                onLog("ECDH bleLinkKey export skipped: ${t.message}")
                            } finally {
                                shared.fill(0)
                                pendingSharedSecret = null
                            }
                        }
                        val myGen = sessionGen.incrementAndGet()
                        // Match UCarAdapter.startUCarChannel order: open CONTROL/SENSOR/CERT/MEDIA before WFD/RTSP
                        connectControlAsClient(peerIp, myGen)
                        connectSensorAsClient(peerIp, myGen)
                        if (peerIp != "127.0.0.1") {
                            connectCertAsClient(peerIp)
                        }
                        audioPlayer.connect(peerIp) { sessionKey }
                        onAuthenticated(peerIp)
                        break
                    }
                    else -> {
                        onLog("AUTH unhandled method=${frame.methodIndex} len=${frame.payload.size}")
                    }
                }
            }
        } catch (t: Throwable) {
            if (lastAuthResult.startsWith("request-received(quickReconnect=true,resultCode=0)")) {
                forceNormalPairingOnNextQuickReconnect = true
                onLog("AUTH quickReconnect timed out without confirm -> will request normal pairing (resultCode=1) next")
            }
            if (lastAuthResult == "none") lastAuthResult = "socket-error(${t.javaClass.simpleName}: ${t.message})"
            onLog("AUTH socket closed: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            try { socket.close() } catch (_: Throwable) {}
        }
    }

    private fun connectSensorAsClient(phoneIp: String, myGen: Long) {
        Thread({
            for (attempt in 1..6) {
                if (!running.get() || sessionGen.get() != myGen) return@Thread
                var sock: Socket? = null
                try {
                    sock = Socket()
                    sock.connect(InetSocketAddress(phoneIp, IccoaProto.Ports.SENSOR), 2000)
                    if (!running.get() || sessionGen.get() != myGen) {
                        try { sock.close() } catch (_: Throwable) {}
                        return@Thread
                    }
                    sock.keepAlive = true
                    sock.tcpNoDelay = true
                    val prev = activeSensorSocket
                    val newOut = DataOutputStream(sock.getOutputStream())
                    sensorOut = newOut
                    activeSensorSocket = sock
                    activeSensorSessionGen = myGen
                    if (prev != null && prev !== sock) {
                        try { prev.close() } catch (_: Throwable) {}
                    }
                    onLog("SENSOR channel connected -> $phoneIp:${IccoaProto.Ports.SENSOR} (try #$attempt)")
                    try {
                        val input = sock.getInputStream()
                        val buf = ByteArray(1024)
                        while (running.get() && !sock.isClosed && activeSensorSocket === sock && sessionGen.get() == myGen) {
                            val n = input.read(buf)
                            if (n < 0) break
                        }
                    } catch (t: Throwable) {
                        if (running.get() && activeSensorSocket === sock) {
                            onLog("SENSOR channel closed: ${t.message}")
                        }
                    } finally {
                        try { sock.close() } catch (_: Throwable) {}
                        if (activeSensorSocket === sock) {
                            activeSensorSocket = null
                            activeSensorSessionGen = 0L
                            sensorOut = null
                        }
                    }
                    return@Thread
                } catch (t: Throwable) {
                    try { sock?.close() } catch (_: Throwable) {}
                    if (attempt == 6) {
                        onLog("SENSOR client connect skipped: ${t.javaClass.simpleName}: ${t.message}")
                    } else {
                        try { Thread.sleep(300) } catch (_: InterruptedException) { return@Thread }
                    }
                }
            }
        }, "IccoaSensorClient").start()
    }

    private fun connectCertAsClient(phoneIp: String) {
        Thread({
            for (attempt in 1..6) {
                try {
                    val sock = Socket()
                    sock.connect(InetSocketAddress(phoneIp, IccoaProto.Ports.CERT), 2000)
                    val out = DataOutputStream(sock.getOutputStream())
                    val certBytes = carCertBytesProvider()
                    val rawPayload = IccoaProto.encodeCarCertificate(certBytes)
                    val key = sessionKey
                    val finalPayload = if (key != null) IccoaCrypto.encryptUCarPayload(key, rawPayload) else rawPayload
                    val frame = IccoaFrame.createCarPb3(
                        category = CmdCategory.CERT,
                        methodIndex = IccoaProto.CertMethod.CAR_CERTIFICATE,
                        messageType = MessageType.SEND,
                        payload = finalPayload,
                    )
                    out.write(frame.encode())
                    out.flush()
                    onLog("CERT pushed (${certBytes.size}B, try #$attempt) -> $phoneIp:${IccoaProto.Ports.CERT}")
                    try { sock.shutdownOutput() } catch (_: Throwable) {}
                    try { Thread.sleep(250L) } catch (_: InterruptedException) {}
                    try { sock.close() } catch (_: Throwable) {}
                    return@Thread
                } catch (t: Throwable) {
                    onLog("CERT client push try #$attempt failed: ${t.javaClass.simpleName}: ${t.message}")
                    if (attempt == 6) {
                        onLog("CERT client push skipped: ${t.message}")
                    } else {
                        try { Thread.sleep(300) } catch (_: InterruptedException) { return@Thread }
                    }
                }
            }
        }, "IccoaCertClient").start()
    }

    private fun connectControlAsClient(phoneIp: String, myGen: Long) {
        Thread({
            for (attempt in 1..8) {
                if (!running.get() || sessionGen.get() != myGen) return@Thread
                var sock: Socket? = null
                try {
                    onLog("Connecting CONTROL client -> $phoneIp:${IccoaProto.Ports.CONTROL} (try #$attempt)")
                    sock = Socket()
                    sock.connect(InetSocketAddress(phoneIp, IccoaProto.Ports.CONTROL), 2500)
                    if (!running.get() || sessionGen.get() != myGen) {
                        try { sock.close() } catch (_: Throwable) {}
                        return@Thread
                    }
                    sock.tcpNoDelay = true
                    handleControlSocket(sock, myGen)
                    return@Thread
                } catch (t: Throwable) {
                    try { sock?.close() } catch (_: Throwable) {}
                    if (attempt == 8) {
                        onLog("CONTROL client connect err: ${t.javaClass.simpleName}: ${t.message}")
                    } else {
                        try { Thread.sleep(300) } catch (_: InterruptedException) { return@Thread }
                    }
                }
            }
        }, "IccoaCtrlClient").start()
    }

    private fun handleControlSocket(socket: Socket, myGen: Long = sessionGen.get()) {
        val peerIp = socket.inetAddress.hostAddress ?: "unknown"
        lastControlPeerIp = peerIp
        val prev = activeControlSocket
        activeControlSocket = socket
        if (prev != null && prev !== socket) {
            try { prev.close() } catch (_: Throwable) {}
        }
        onLog("CONTROL channel connected from $peerIp")
        try {
            socket.keepAlive = true
            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())
            controlOut = output
            lastControlRxMs = System.currentTimeMillis()
            onLog("CONTROL channel output stream ready -> waiting for GetUCarConfigRequest")
            // Car -> phone heartbeat (SEND every 2s). The phone SDK treats only SEND/received
            // heartbeat as proof of connection (RES frames are consumed by its request manager),
            // so without this the phone UI stays "未连接" even though control/media are alive.
            startHeartbeatLoop(socket, peerIp)
            if (!sessionCompat1x) {
                sendNotifyCarToForeground(IccoaProto.Ports.RTSP_PRIMARY)
            }
            // Xiaomi CarWith 4.0.25 does not initiate GetUCarConfigRequest(24) on wireless cast,
            // yet handles GetAppListRequest(26) when phoneWorkModes advertises APP_FULLSCREEN_CAST(0x4).
            if (supportsCenterFusionApps(lastPhoneWorkModes)) {
                val expectedGen = myGen
                Thread({
                    try { Thread.sleep(1_200L) } catch (_: InterruptedException) { return@Thread }
                    if (running.get() && sessionGen.get() == expectedGen &&
                        activeControlSocket === socket && getUCarConfigSeenInGen.get() != expectedGen
                    ) {
                        onLog("CONTROL proactive GetAppList fallback (phone skipped GetUCarConfigRequest, phoneModes=0x${Integer.toHexString(lastPhoneWorkModes)})")
                        sendGetAppList()
                    }
                }, "IccoaAppListFallback").start()
            }
            var firstHeartbeatLogged = false
            while (running.get() && !socket.isClosed) {
                val rawFrame = IccoaFrame.readFromStream(input)
                lastControlRxMs = System.currentTimeMillis()
                val key = sessionKey
                val plainPayload = if (key != null && rawFrame.payload.size > 24) {
                    try {
                        IccoaCrypto.decryptUCarPayload(key, rawFrame.payload)
                    } catch (e: Throwable) {
                        onLog("CONTROL decrypt failed (cat=${rawFrame.category}, type=${rawFrame.messageType}, method=${rawFrame.methodIndex}, len=${rawFrame.payload.size}): ${e.message} -> dropping frame")
                        continue
                    }
                } else {
                    rawFrame.payload
                }
                if (rawFrame.methodIndex != IccoaProto.ControlMethod.HEARTBEAT) {
                    onLog("CONTROL RX cat=${rawFrame.category} type=${rawFrame.messageType} method=${rawFrame.methodIndex} seq=${rawFrame.seqId} rawLen=${rawFrame.payload.size} plainLen=${plainPayload.size}")
                } else if (!firstHeartbeatLogged) {
                    firstHeartbeatLogged = true
                    onLog("CONTROL RX first HEARTBEAT from $peerIp (seq=${rawFrame.seqId})")
                }
                dispatchControlFrame(rawFrame.copy(payload = plainPayload))
            }
        } catch (t: Throwable) {
            if (running.get() && activeControlSocket === socket) onLog("CONTROL closed: ${t.message}")
        } finally {
            val isCurrent = (activeControlSocket === socket)
            if (isCurrent) {
                activeControlSocket = null
                controlOut = null
                sessionKey = null
                if (activeSensorSessionGen == myGen) {
                    try { activeSensorSocket?.close() } catch (_: Throwable) {}
                    activeSensorSocket = null
                    activeSensorSessionGen = 0L
                    sensorOut = null
                }
                sessionCompat1x = protocolCompat10Provider()
                audioPlayer.disconnect()
                onLog("CONTROL channel released for peer $peerIp")
            }
            try { socket.close() } catch (_: Throwable) {}
            if (isCurrent) {
                onDisconnected("控制通道已断开")
            }
        }
    }

    @Volatile
    private var lastControlRxMs: Long = 0L

    private fun startHeartbeatLoop(socket: Socket, peerIp: String) {
        Thread({
            var hbSeq = 0
            var unreachableStrikes = 0
            while (running.get() && !socket.isClosed && activeControlSocket === socket) {
                val frame = IccoaFrame.createCarPb3(
                    category = CmdCategory.CONTROL,
                    methodIndex = IccoaProto.ControlMethod.HEARTBEAT,
                    messageType = MessageType.SEND,
                    payload = IccoaProto.encodeHeartbeat(System.currentTimeMillis()),
                )
                hbSeq++
                sendControlFrame(frame, if (hbSeq == 1) "HEARTBEAT #1" else null)
                val now = System.currentTimeMillis()
                // Cross-channel activity check: Xiaomi CarWith does not send CONTROL heartbeats
                // while streaming video/audio over RTP/MEDIA. Never run ICMP isReachable() or
                // tear down a session while any channel (CONTROL, RTP/RTSP, MEDIA) is active.
                val lastAnyActivity = maxOf(
                    lastControlRxMs,
                    audioPlayer.lastAudioRxMs,
                    externalActivityMsProvider(),
                )
                val idleMs = now - lastAnyActivity
                if (idleMs >= 12_000L && peerIp != "unknown") {
                    val reachable = try {
                        java.net.InetAddress.getByName(peerIp).isReachable(1500)
                    } catch (_: Throwable) {
                        false
                    }
                    if (!reachable) {
                        unreachableStrikes++
                        onLog("CONTROL peer $peerIp silent across all channels (${idleMs}ms) & unreachable (strike=$unreachableStrikes/3)")
                        if (unreachableStrikes >= 3) {
                            onLog("CONTROL peer $peerIp unreachable after 3 strikes -> closing stale session")
                            try { socket.close() } catch (_: Throwable) {}
                            break
                        }
                    } else {
                        unreachableStrikes = 0
                    }
                } else {
                    unreachableStrikes = 0
                }
                try {
                    Thread.sleep(2000L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "IccoaHeartbeat").start()
    }

    fun diagnosticSnapshot(): String = buildString {
        appendLine("running=${running.get()} lastPhoneWorkModes=0x${Integer.toHexString(lastPhoneWorkModes)}")
        appendLine("lastAuthPeer=$lastAuthPeerIp lastAuthPin=$lastAuthPin lastAuthResult=$lastAuthResult")
        appendLine("sessionKeyPresent=${sessionKey != null} lastCertServedTo=$lastCertServedTo")
        appendLine("activeControlPeer=$lastControlPeerIp controlOutPresent=${controlOut != null} activeControlSocket=${activeControlSocket != null} sensorConnected=${activeSensorSocket != null}")
        appendLine("servers: cert=${certServer != null} auth=${authServer != null} control=${controlServer != null}")
    }

    private fun dispatchControlFrame(frame: IccoaFrame) {
        // Per ICCOA spec (UCarMessage.obtainAckMessage), every SEND_SYNC frame MUST receive a 20-byte ACK
        if (frame.messageType == MessageType.SEND_SYNC) {
            val ack = IccoaFrame(
                seqId = frame.seqId,
                timestampSec = (System.currentTimeMillis() / 1000L).toInt(),
                source = SourceDevice.CAR,
                format = DataFormat.RAW,
                messageType = MessageType.RES,
                category = CmdCategory.ACK,
                methodIndex = 0,
                payload = ByteArray(0),
            )
            sendControlFrame(ack, "ACK(method=${frame.methodIndex})")
        }
        when (frame.methodIndex) {
            IccoaProto.ControlMethod.HEARTBEAT -> {
                // Phone heartbeat received; car keeps connection alive with its own periodic SEND heartbeat.
            }
            IccoaProto.ControlMethod.GET_UCAR_CONFIG_REQUEST -> {
                getUCarConfigSeenInGen.set(sessionGen.get())
                val cfg = carConfigProvider()
                val resp = IccoaFrame.createCarPb3(
                    category = CmdCategory.CONTROL,
                    methodIndex = IccoaProto.ControlMethod.GET_UCAR_CONFIG_RESPONSE,
                    messageType = MessageType.RES,
                    payload = IccoaProto.encodeGetUCarConfigResponse(cfg),
                    seqId = frame.seqId,
                )
                sendControlFrame(resp, "GetUCarConfigResponse(workModes=0x${Integer.toHexString(cfg.workModes)})")
                sendNotifyCarToForeground(IccoaProto.Ports.RTSP_PRIMARY)
                sendGetAppList()
            }
            IccoaProto.ControlMethod.GET_APP_LIST_RESPONSE -> {
                val apps = IccoaProto.decodeAppListResponse(frame.payload)
                onLog("Phone AppList received: ${apps.size} apps")
                onAppListReceived(apps)
            }
            IccoaProto.ControlMethod.GET_APP_DETAIL_INFO_RESPONSE -> {
                val details = IccoaProto.decodeAppDetailInfoResponse(frame.payload)
                val withIcons = details.count { it.iconBytes != null && it.iconBytes.isNotEmpty() }
                onLog("Phone AppDetailInfo received: ${details.size} apps ($withIcons icons)")
                onAppDetailInfoReceived(details)
            }
            IccoaProto.ControlMethod.START_NEW_CAST_CHANNEL_RESPONSE -> {
                val secPort = IccoaProto.decodeStartNewCastChannelResponse(frame.payload)
                onLog("ICCOA 2.0 StartNewCastChannelResponse -> SECRTSP port=$secPort")
                if (secPort > 0) {
                    onSecondaryChannelReady(secPort)
                }
            }
            IccoaProto.ControlMethod.NOTIFY_MICROPHONE_STATE -> {
                val microphone = IccoaProto.decodeNotifyMicrophoneState(frame.payload)
                if (!microphone.active || canRecordMicrophone()) {
                    audioPlayer.setMicrophoneState(microphone)
                }
            }
            IccoaProto.ControlMethod.CALL_INFO -> {
                onCallInfoReceived(IccoaProto.decodeCallInfo(frame.payload))
            }
            IccoaProto.ControlMethod.NOTIFY_AUDIO_PLAYER_STATE -> {
                var audioType = 0
                var st = 0
                var sr = 48000
                var chMask = 2
                var encoding = 2
                var mimeType = ""
                for (f in ProtoWire.readFields(frame.payload)) {
                    when (f.number) {
                        1 -> audioType = f.varint.toInt()
                        2 -> st = f.varint.toInt()
                        3 -> sr = f.varint.toInt()
                        4 -> chMask = f.varint.toInt()
                        5 -> encoding = f.varint.toInt()
                        6 -> mimeType = f.bytes.toString(Charsets.UTF_8)
                    }
                }
                audioPlayer.configure(audioType, st, sr, chMask, encoding, mimeType)
                onAudioStateChanged(audioType, st)
            }
            IccoaProto.ControlMethod.APP_STATE_CHANGED -> {
                var appId = 0
                var needShow = false
                var st = 0
                var ch = 0
                var pkg = ""
                var rotation = 0
                var ts = 0L
                var allowedSwitch = false
                var allowedPin = false
                var allowedResize = false
                for (f in ProtoWire.readFields(frame.payload)) {
                    when (f.number) {
                        1 -> appId = f.varint.toInt()
                        2 -> needShow = f.varint != 0L
                        3 -> rotation = f.varint.toInt()
                        4 -> st = f.varint.toInt()
                        5 -> ts = f.varint
                        7 -> allowedSwitch = f.varint != 0L
                        8 -> ch = f.varint.toInt()
                        9 -> allowedPin = f.varint != 0L
                        10 -> pkg = f.bytes.toString(Charsets.UTF_8)
                        11 -> allowedResize = f.varint != 0L
                    }
                }
                onLog("APP_STATE_CHANGED: id=$appId pkg=$pkg state=$st needShow=$needShow ch=$ch rot=$rotation ts=$ts sw=$allowedSwitch pin=$allowedPin resize=$allowedResize")
                val targetCh = if (ch > 0) ch else IccoaProto.Ports.RTSP_PRIMARY
                onAppStateChanged(appId, pkg, st, targetCh, rotation)
            }
            IccoaProto.ControlMethod.GET_PORT_REQUEST -> {
                val serverType = IccoaProto.decodeGetPortRequest(frame.payload)
                val port = resolveServerPort(serverType)
                val resp = IccoaFrame.createCarPb3(
                    category = CmdCategory.CONTROL,
                    methodIndex = IccoaProto.ControlMethod.GET_PORT_RESPONSE,
                    messageType = MessageType.RES,
                    payload = IccoaProto.encodeGetPortResponse(success = port > 0, port = port),
                    seqId = frame.seqId,
                )
                sendControlFrame(resp, "GetPortResponse(type=$serverType -> port=$port)")
            }
            IccoaProto.ControlMethod.NOTIFY_MIRROR_STATE -> {
                val mirrorState = IccoaProto.decodeNotifyMirrorState(frame.payload)
                onLog("MIRROR_STATE RX: state=$mirrorState")
                onMirrorStateChanged(mirrorState)
            }
            IccoaProto.ControlMethod.NOTIFY_PHONE_STATE -> {
                val ps = IccoaProto.decodeNotifyPhoneState(frame.payload)
                onLog("PHONE_STATE RX: cs=${ps.callState} locked=${ps.isScreenLocked} voip=${ps.isWechatQqCall} vr=${ps.isVoiceAssistantActive} lowPwr=${ps.isLowPower} overheat=${ps.isOverheat}")
                onPhoneStateReceived(ps)
            }
            IccoaProto.ControlMethod.ADD_NOTIFICATION -> {
                onNotificationAdded(IccoaProto.decodeAddNotification(frame.payload))
            }
            IccoaProto.ControlMethod.DELETE_NOTIFICATION -> {
                onNotificationsDeleted(IccoaProto.decodeDeleteNotification(frame.payload))
            }
            IccoaProto.ControlMethod.BLUETOOTH_MAC -> {
                val bt = IccoaProto.decodeBluetoothMacInfo(frame.payload)
                onLog("BLUETOOTH_MAC RX: op=${bt.opType} mac=${bt.btMac} orig=${bt.origBtMac}")
            }
            IccoaProto.ControlMethod.APP_LIST_CHANGED -> {
                val changed = IccoaProto.decodeAppListChanged(frame.payload)
                onLog("APP_LIST_CHANGED RX: state=${changed.state} ids=${changed.appIds.joinToString(",")}")
                if (changed.state == IccoaProto.AppListState.UPDATED && changed.appIds.isNotEmpty()) {
                    sendGetAppDetailInfo(changed.appIds)
                } else {
                    sendGetAppList()
                }
            }
            IccoaProto.ControlMethod.NOTIFY_MUSIC_INFO -> {
                val music = IccoaProto.decodeMusicInfo(frame.payload)
                onLog("MUSIC RX: playing=${music.isPlaying} title='${music.title}' artist='${music.artist}' album='${music.album}' pos=${music.currentTimeMs}/${music.durationMs}ms id=${music.appId}")
                onMusicReceived(music)
            }
            IccoaProto.ControlMethod.NOTIFY_NAVIGATION_INFO -> {
                val navi = IccoaProto.decodeNavigationInfo(frame.payload)
                onLog("NAVI RX: nav=${navi.navigating} dist='${navi.distance}${navi.distanceUnit}' op='${navi.operation}' road='${navi.where}' t1='${navi.title1}' t2='${navi.title2}' icon=${navi.directionIcon?.size ?: 0}B")
                onNavigationReceived(navi)
            }
            IccoaProto.ControlMethod.DISCONNECT -> {
                val sock = activeControlSocket
                // Prevent handleControlSocket's finally block from emitting a duplicate onDisconnected
                activeControlSocket = null
                controlOut = null
                sessionKey = null
                audioPlayer.disconnect()
                try { sock?.close() } catch (_: Throwable) {}
                onDisconnected("手机端主动断开连接")
            }
            else -> {
                onLog("CONTROL msg method=${frame.methodIndex} len=${frame.payload.size}")
            }
        }
    }

    private fun sendControlFrame(frame: IccoaFrame, logLabel: String?, delayMs: Long = 0L) {
        val out = controlOut ?: return
        val sock = activeControlSocket
        val key = sessionKey
        val wireFrame = if (key != null && frame.payload.isNotEmpty()) {
            frame.copy(payload = IccoaCrypto.encryptUCarPayload(key, frame.payload))
        } else {
            frame
        }
        val bytes = wireFrame.encode()
        sendExec.execute {
            try {
                if (delayMs > 0L) Thread.sleep(delayMs)
                out.write(bytes)
                out.flush()
                if (logLabel != null) onLog("TX -> $logLabel (seq=${wireFrame.seqId}, len=${bytes.size}B)")
            } catch (t: Throwable) {
                onLog("TX failed: ${t.message}")
                if (t is java.io.IOException && sock != null && activeControlSocket === sock) {
                    onLog("CONTROL TX fatal IOException -> closing broken socket")
                    try { sock.close() } catch (_: Throwable) {}
                }
            }
        }
    }

    companion object {
        const val ICCOA_PROTOCOL_VERSION_CODE_1_5 = 1281
        const val ICCOA_PROTOCOL_VERSION_CODE_1_7 = 1793
        const val AUTH_RESULT_OK = 0
        const val AUTH_RESULT_RESTART_NORMAL_PAIRING = 1

        /**
         * CarWith 4.0.25 (`protoVer = 1793`, ICCOA 1.7) implements `PAUSE_CAST (method=41)` in
         * `ControlChannel.java:850`, whereas legacy ICCOA 1.5/1.6.4 stops at field 40.
         */
        internal fun supportsPauseCast(
            sessionCompat1x: Boolean,
            phoneProtoVersion: Int,
        ): Boolean = !sessionCompat1x || phoneProtoVersion >= ICCOA_PROTOCOL_VERSION_CODE_1_7

        /** Standard ICCOA AuthResponse.screenInfo format (`videoW_videoH_realDpi`, 3 segments, verified from UCarAdapter). */
        internal fun formatAuthScreenInfo(cfg: IccoaProto.CarConfigSpec): String =
            "${cfg.videoWidth}_${cfg.videoHeight}_${cfg.realDpi}"

        internal fun resolveSessionCompat1x(
            phoneWorkModes: Int,
            protocolCompat10Override: Boolean,
        ): Boolean = if (protocolCompat10Override) {
            true
        } else {
            (phoneWorkModes and IccoaProto.WorkModes.MULTI_SCREEN_FUSION_2_0) == 0
        }

        internal fun resolveEffectiveDesktopMode(
            sessionCompat1x: Boolean,
            preferred: com.lynkco.carlink.config.VivoDesktopMode,
        ): com.lynkco.carlink.config.VivoDesktopMode = if (sessionCompat1x) {
            com.lynkco.carlink.config.VivoDesktopMode.CAR_LAUNCHER_NAVI_CARD
        } else {
            preferred
        }

        /** Center single-screen fusion app drawer is unlocked whenever the phone advertises `APP_FULLSCREEN_CAST (0x4)`. */
        internal fun supportsCenterFusionApps(phoneWorkModes: Int): Boolean =
            (phoneWorkModes and IccoaProto.WorkModes.APP_FULLSCREEN_CAST) != 0

        internal fun resolveServerPort(serverType: Int): Int = when (serverType) {
            IccoaProto.PortServerType.SENSOR -> IccoaProto.Ports.SENSOR
            IccoaProto.PortServerType.AUDIO -> IccoaProto.Ports.MEDIA
            IccoaProto.PortServerType.UIBC -> IccoaProto.Ports.UIBC
            else -> 0
        }

        /**
         * If a phone attempts key-based quick reconnect (`authPk` omitted) against a head unit
         * that has never completed a pairing (e.g. fresh install / cleared app data), reply with
         * `resultCode = 1` so the phone immediately purges its stale car key and restarts normal
         * PIN pairing instead of failing ECDSA verification.
         */
        internal fun selectAuthResultCode(
            isQuickReconnect: Boolean,
            hasPairedPhone: Boolean,
        ): Int = if (isQuickReconnect && !hasPairedPhone) {
            AUTH_RESULT_RESTART_NORMAL_PAIRING
        } else {
            AUTH_RESULT_OK
        }

        /**
         * ICCOA 1.5 SDK (`KeyNegotiator.getProtocolVersion()`) always replies with `1281` (1.5)
         * even when newer phones (e.g. Xiaomi 17 Pro CarWith) advertise `1793` (1.7), preventing
         * the phone from entering unsupported 1.7-only flows. Vivo 2.0 default echoes the phone version.
         */
        internal fun selectAuthProtocolVersion(
            phoneVersion: Int,
            protocolCompat10: Boolean,
        ): Int {
            if (protocolCompat10) return ICCOA_PROTOCOL_VERSION_CODE_1_5
            return if (phoneVersion > 0) phoneVersion else ICCOA_PROTOCOL_VERSION_CODE_1_5
        }

        /**
         * ICCOA 1.x (Xiaomi CarWith / OPPO Car+) requires `AuthResponse.workModes` to be a
         * single negotiated WorkMode value (`UCarCommon.WorkMode.isValidSelect`, e.g. `1 = NORMAL_CAST`),
         * whereas Vivo ICCOA 2.0 expects the full capability bitmask (`0xB0D`).
         */
        internal fun selectAuthWorkMode(
            phoneWorkModes: Int,
            carWorkModes: Int,
            protocolCompat10: Boolean,
            vendor: PhoneVendor = PhoneVendor.GENERIC,
            overrideWorkMode: Int = 0,
        ): Int {
            if (overrideWorkMode > 0) return overrideWorkMode
            if (!protocolCompat10 && vendor != PhoneVendor.OPPO) return carWorkModes
            val phoneBits = if (phoneWorkModes != 0) phoneWorkModes else IccoaProto.WorkModes.NORMAL_CAST
            val overlap = phoneBits and carWorkModes
            return when {
                (overlap and IccoaProto.WorkModes.NORMAL_CAST) != 0 -> IccoaProto.WorkModes.NORMAL_CAST
                (overlap and IccoaProto.WorkModes.APP_FULLSCREEN_CAST) != 0 -> IccoaProto.WorkModes.APP_FULLSCREEN_CAST
                (overlap and IccoaProto.WorkModes.APP_WINDOW_CAST) != 0 -> IccoaProto.WorkModes.APP_WINDOW_CAST
                else -> IccoaProto.WorkModes.NORMAL_CAST
            }
        }
    }
}
