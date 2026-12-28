package com.lynkco.carlink.protocol

import com.lynkco.carlink.carlink.MusicSnapshot
import com.lynkco.carlink.carlink.NaviSnapshot
import com.lynkco.carlink.carlink.PhoneStateSnapshot

/**
 * ICCOA 2.0 / 3.0 Proto3 message codecs derived directly from app/src/main/proto/ucar.proto.
 */
object IccoaProto {

    // ControlIndex field numbers (from ucar.proto)
    object ControlMethod {
        const val DELETE_NOTIFICATION = 38
        const val CLICK_NOTIFICATION = 37
        const val ADD_NOTIFICATION = 36
        const val NOTIFY_CAR_VR_STATE = 40
        const val PICK_UP_CALL = 35
        const val CALL_INFO = 34
        const val AUDIO_PLAYER_CONTROL = 17
        const val AWAKEN_VOICE_ASSISTANT = 16
        const val NOTIFY_CALL_HUNG_UP = 14
        const val VR_CMD_TO_PHONE = 13
        const val NOTIFY_MICROPHONE_STATE = 6
        const val HEARTBEAT = 1
        const val GET_PORT_REQUEST = 2
        const val GET_PORT_RESPONSE = 3
        const val NOTIFY_CAR_TO_FOREGROUND = 4
        const val NOTIFY_CAR_TO_BACKGROUND = 5
        const val NOTIFY_MIRROR_STATE = 7
        const val NOTIFY_AUDIO_PLAYER_STATE = 8
        const val NOTIFY_PHONE_STATE = 9
        const val NOTIFY_MUSIC_INFO = 10
        const val NOTIFY_NAVIGATION_INFO = 11
        const val CUSTOM_KEY_EVENT = 12
        const val NOTIFY_SWITCH_DAY_OR_NIGHT = 15
        const val BLUETOOTH_MAC = 22
        const val DISCONNECT = 23
        const val GET_UCAR_CONFIG_REQUEST = 24
        const val GET_UCAR_CONFIG_RESPONSE = 25
        const val GET_APP_LIST_REQUEST = 26
        const val GET_APP_LIST_RESPONSE = 27
        const val GET_APP_DETAIL_INFO_REQUEST = 28
        const val GET_APP_DETAIL_INFO_RESPONSE = 29
        const val INVOKE_APP = 30
        const val APP_STATE_CHANGED = 31
        const val APP_LIST_CHANGED = 32
        const val POI_ADDRESS = 33
        const val PAUSE_CAST = 41
        const val EXTRA_CHANNEL_START_REQUEST = 44
        const val EXTRA_CHANNEL_START_RESPONSE = 45
        const val START_NEW_CAST_CHANNEL_REQUEST = 55
        const val START_NEW_CAST_CHANNEL_RESPONSE = 56
    }

    object AuthMethod {
        const val AUTH_REQUEST = 1
        const val AUTH_RESPONSE = 2
        const val AUTH_CONFIRM = 3
        const val GET_ATTRIBUTES_REQUEST = 4
        const val GET_ATTRIBUTES_RESPONSE = 5
    }

    object CertMethod {
        const val CAR_CERTIFICATE = 1
    }

    // SensorIndex field numbers (from ucar.proto)
    object SensorMethod {
        const val GPS = 1
        const val LIGHTS = 2
        const val GYRO_SCOPE = 3
        const val ACCELERATION = 4
        const val OIL = 5
        const val GEAR_INFO = 6
        const val LIGHT_SENSOR_INFO = 7
        const val BATTERY = 8
    }

    // GearInfo.GearState enum (from ucar.proto)
    object GearState {
        const val UNKNOWN = 0
        const val PARK = 1
        const val DRIVE = 2
        const val REVERSE = 3
        const val NEUTRAL = 4
    }

    // NotifyMirrorState.MirrorState (verified from 1.6.4 UCarProto)
    object MirrorState {
        const val STOP_MIRROR = 0
        const val DISCONNECT_LINK = 1
        const val GO_TO_DESKTOP = 2
        const val BACK_TO_FOREGROUND = 3
    }

    // NotifySwitchDayOrNight.Mode (verified from 1.6.4 UCarProto)
    object DayOrNightMode {
        const val UNKNOWN = 0
        const val DAY = 1
        const val NIGHT = 2
    }

    // GetPortRequest.ServerType (verified from 1.6.4 UCarProto)
    object PortServerType {
        const val UNKNOWN = 0
        const val SENSOR = 1
        const val AUDIO = 2
        const val UIBC = 3
    }

    // AppListChanged.AppListState (verified from 1.6.4 UCarProto)
    object AppListState {
        const val INSTALLED = 0
        const val REMOVED = 1
        const val UPDATED = 2
        const val REORDERED = 3
    }

    // ChannelType ports (verified from vivo Jovi InCar 7.0.0.9 ChannelType.java)
    object Ports {
        const val UIBC = 4321
        const val RTSP_PRIMARY = 7236
        const val RTSP_SECONDARY_CLUSTER = 7246
        const val RTP_PRIMARY = 15550
        const val RTP_SECONDARY_CLUSTER = 15560
        const val AUTH = 57209
        const val CONTROL = 57219
        const val MEDIA = 57229
        const val SENSOR = 57239
        const val CERT = 57249
    }

    // InvokeApp.invokeState (ucar.proto AppInvokeCategory)
    object AppInvokeCategory {
        const val START = 0
        const val STOP = 1
        const val PAUSE = 2
        const val RESUME = 3
        const val UPDATE = 4
    }

    // AppStateChanged.state (ucar.proto AppStateCategory)
    object AppStateCategory {
        const val STARTED = 0
        const val STOPPED = 1
        const val PAUSED = 2
        const val RESUMED = 3
        const val DESTROYED = 4
    }

    // WorkMode capability bitmask (verified from vivo ModeUtil.java)
    object WorkModes {
        const val NORMAL_CAST = 1
        const val APP_FULLSCREEN_CAST = 4
        const val APP_WINDOW_CAST = 8
        const val FUSION_DESKTOP_2_0_A = 256     // 0x100: ICCOA 2.0 Fusion Desktop / Mirror Window
        const val FUSION_DESKTOP_2_0_B = 512     // 0x200: ICCOA 2.0 Fusion Desktop / Simple Launcher Window
        const val SHARE_NETWORK = 1024           // 0x400: ShareNetwork (verified in CarWith 4.0.25 CarAuthClient)
        const val MULTI_SCREEN_FUSION_2_0 = 2048 // 0x800: unlocks StartNewCastChannel (7246/15560)
        // 0xB0D = NORMAL_CAST | APP_FULLSCREEN_CAST | APP_WINDOW_CAST | FUSION_DESKTOP_2_0 | MULTI_SCREEN_FUSION_2_0
        const val LYNKCO_DUAL_STREAM_DEFAULT =
            NORMAL_CAST or APP_FULLSCREEN_CAST or APP_WINDOW_CAST or
                FUSION_DESKTOP_2_0_A or FUSION_DESKTOP_2_0_B or MULTI_SCREEN_FUSION_2_0
    }

    // VRCmdToPhone.VRCmd enum (verified from OEM UCarProto)
    object VrCmd {
        const val UNDEFINED = 0
        const val MUSIC_PRE = 1
        const val MUSIC_NEXT = 2
        const val MUSIC_PAUSE = 3
        const val MUSIC_PLAY = 4
        const val CALL = 5
        const val ENDCALL = 6
        const val TEL = 7
        const val MAP = 8
        const val MUSIC = 9
        const val VR_START = 10
        const val VR_STOP = 11
        const val NAVI_QUIT = 12
        const val NAVI_HOME = 13
        const val NAVI_COMPANY = 14
    }

    // CallInfo.CALL_STATE enum (verified from OEM UCarProto)
    object CallState {
        const val UNKNOWN = 0
        const val IDLE = 1
        const val RINGING = 2
        const val OFFHOOK = 3
        const val INCOMING = 4
        const val DIALING = 5
        const val ALERTING = 6
        const val ACTIVE = 7
        const val HOLDING = 8
    }

    // AudioPlayerControl.policyMode (0 = normal/allow, 1 = pause/duck on focus loss)
    object AudioPolicyMode {
        const val NORMAL = 0
        const val PAUSE_ON_FOCUS_LOSS = 1
        const val DUCK = 2
    }

    data class CallInfoMsg(
        val callState: Int = CallState.UNKNOWN,
        val number: String = "",
        val name: String = "",
        val isIpCall: Boolean = false,
        val showFloatingWindow: Boolean = false,
        val connectedTimeSec: Int = 0,
        val inCallAppId: Int = 0,
    )

    data class MicrophoneStateMsg(
        val active: Boolean,
        val sampleRate: Int = 16000,
        val channelMask: Int = 16, // AudioFormat.CHANNEL_IN_MONO
        val encodingFormat: Int = 2, // AudioFormat.ENCODING_PCM_16BIT
    )

    data class PhoneNotificationMsg(
        val id: Int = 0,
        val isOngoing: Boolean = false,
        val title: String = "",
        val text: String = "",
        val contentIntentId: Int = 0,
        val packageName: String = "",
        val iconBytes: ByteArray? = null,
    )

    data class CarConfigSpec(
        val carBrMac: ByteArray,
        val screenWidth: Int,
        val screenHeight: Int,
        val dpi: Int,
        val videoWidth: Int,
        val videoHeight: Int,
        val fps: Int,
        val supportP2p: Boolean,
        val supportSoftAp: Boolean,
        val defaultChannel: Int,
        val sdkVersion: String = "2.0.0-lynkco-820a",
        val workModes: Int = WorkModes.LYNKCO_DUAL_STREAM_DEFAULT,
        val supportLowLatencyDecodingMode: Boolean = true,
        val realDpi: Int = dpi,
    )

    fun encodeGetUCarConfigResponse(cfg: CarConfigSpec): ByteArray {
        return ProtoWire.Writer().apply {
            writeBytes(1, cfg.carBrMac)
            writeInt32(2, cfg.screenWidth)
            writeInt32(3, cfg.screenHeight)
            writeInt32(4, cfg.dpi)
            writeInt32(5, cfg.videoWidth)
            writeInt32(6, cfg.videoHeight)
            writeInt32(7, cfg.fps)
            writeBool(8, cfg.supportP2p)
            writeBool(9, cfg.supportSoftAp)
            writeInt32(11, cfg.defaultChannel)
            writeBool(13, true) // isSupportMic
            writeBool(14, cfg.supportLowLatencyDecodingMode)
            writeString(17, cfg.sdkVersion)
            writeInt32Force(18, cfg.workModes)
            writeBool(19, true) // isSupportPOINav
            writeBool(21, true) // isSupportHomeKey
            writeBool(22, true) // isSupportBackKey
            writeInt32(24, cfg.realDpi)
        }.toByteArray()
    }

    /** ICCOA 2.0/3.0: request phone to open second independent VirtualDisplay + WFD/RTSP channel. */
    fun encodeStartNewCastChannelRequest(port: Int = Ports.RTSP_SECONDARY_CLUSTER): ByteArray {
        return ProtoWire.Writer().apply {
            writeInt32Force(1, port)
        }.toByteArray()
    }

    fun decodeStartNewCastChannelResponse(bytes: ByteArray): Int {
        return ProtoWire.readFields(bytes).firstOrNull { it.number == 1 }?.varint?.toInt() ?: 0
    }

    /** ICCOA 2.0/3.0: invoke a specific phone app (e.g. AMap/BaiduMap) onto castChannelId (7236 or 7246). */
    fun encodeInvokeApp(
        appId: Int,
        packageName: String,
        invokeState: Int = 0, // AppInvokeCategory.START = 0
        displayMode: Int = 3, // LANDSCAPE_FULLSCREEN
        displayWidth: Int = 1920,
        displayHeight: Int = 720,
        rotation: Int = 1,    // 1 = LANDSCAPE (verified from Jovi InCar SpecialAppHandler.java:77)
        windowType: Int = 1,  // 1 = FULLSCREEN (verified from Jovi InCar SpecialAppHandler.java:78)
        castChannelId: Int = Ports.RTSP_SECONDARY_CLUSTER,
    ): ByteArray {
        val displayInfo = ProtoWire.Writer().apply {
            writeInt32(1, rotation)
            writeInt32(2, displayWidth)
            writeInt32(3, displayHeight)
            writeInt32(4, windowType)
        }.toByteArray()
        return ProtoWire.Writer().apply {
            writeInt32Force(1, appId)
            writeString(2, packageName)
            writeInt32Force(3, invokeState)
            writeInt32Force(4, displayMode)
            writeMessage(5, displayInfo)
            writeInt32Force(6, castChannelId)
        }.toByteArray()
    }

    fun encodeHeartbeat(timestampMs: Long = System.currentTimeMillis()): ByteArray {
        return ProtoWire.Writer().apply {
            writeVarintField(1, timestampMs)
        }.toByteArray()
    }

    fun encodeCarCertificate(certBytes: ByteArray): ByteArray {
        return ProtoWire.Writer().apply {
            writeBytes(1, certBytes)
        }.toByteArray()
    }

    data class AuthRequestMsg(
        val version: Int = 0,
        val authPk: ByteArray = ByteArray(0),
        val authPkHmac: ByteArray = ByteArray(0),
        val agreementPk: ByteArray = ByteArray(0),
        val agreementPkSig: ByteArray = ByteArray(0),
        val randomNa: ByteArray = ByteArray(0),
        val userConfirmed: Boolean = false,
        val productName: String = "",
        val workModes: Int = 0,
        val phoneId: String = "",
    )

    fun decodeAuthRequest(bytes: ByteArray): AuthRequestMsg {
        var ver = 0
        var authPk = ByteArray(0)
        var hmac = ByteArray(0)
        var agPk = ByteArray(0)
        var agSig = ByteArray(0)
        var na = ByteArray(0)
        var phoneId = ""
        var confirmed = false
        var name = ""
        var modes = 0
        for (f in ProtoWire.readFields(bytes)) {
            when (f.number) {
                1 -> ver = f.varint.toInt()
                2 -> authPk = f.bytes
                3 -> hmac = f.bytes
                4 -> agPk = f.bytes
                5 -> agSig = f.bytes
                6 -> na = f.bytes
                7 -> phoneId = f.bytes.toString(Charsets.UTF_8).trim()
                9 -> confirmed = f.varint != 0L
                10 -> modes = f.varint.toInt()
                8, 11 -> if (name.isEmpty()) name = f.bytes.toString(Charsets.UTF_8)
            }
        }
        return AuthRequestMsg(ver, authPk, hmac, agPk, agSig, na, confirmed, name, modes, phoneId)
    }

    fun encodeAuthResponse(
        version: Int,
        authPk: ByteArray,
        authPkHmac: ByteArray,
        agreementPk: ByteArray,
        agreementPkSig: ByteArray,
        randomNb: ByteArray,
        resultCode: Int = 0,
        workModes: Int = WorkModes.LYNKCO_DUAL_STREAM_DEFAULT,
        dayOrNightMode: Int = DayOrNightMode.DAY,
        screenInfo: String = "1920_1080_240",
    ): ByteArray {
        return ProtoWire.Writer().apply {
            writeInt32Force(1, version)
            writeBytes(2, authPk)
            writeBytes(3, authPkHmac)
            writeBytes(4, agreementPk)
            writeBytes(5, agreementPkSig)
            writeBytes(6, randomNb)
            writeInt32Force(7, resultCode)
            writeInt32Force(8, workModes)
            writeInt32Force(9, dayOrNightMode)
            writeString(10, screenInfo)
        }.toByteArray()
    }

    fun decodeAuthConfirmCipher(bytes: ByteArray): ByteArray {
        return ProtoWire.readFields(bytes).firstOrNull { it.number == 1 }?.bytes ?: ByteArray(0)
    }

    fun decodeGetAttributesRequest(bytes: ByteArray): String {
        return ProtoWire.readFields(bytes).firstOrNull { it.number == 1 }?.bytes?.toString(Charsets.UTF_8).orEmpty()
    }

    fun encodeGetAttributesResponse(jsonValues: String = "{}"): ByteArray {
        return ProtoWire.Writer().apply {
            writeString(1, jsonValues)
        }.toByteArray()
    }

    fun decodeNavigationInfo(bytes: ByteArray): NaviSnapshot {
        var navigating = false
        var icon: ByteArray? = null
        var dist = ""
        var unit = ""
        var op = ""
        var where = ""
        var t1 = ""
        var t2 = ""
        for (f in ProtoWire.readFields(bytes)) {
            when (f.number) {
                1 -> navigating = f.varint != 0L
                2 -> icon = f.bytes
                3 -> dist = f.bytes.toString(Charsets.UTF_8)
                4 -> unit = f.bytes.toString(Charsets.UTF_8)
                5 -> op = f.bytes.toString(Charsets.UTF_8)
                6 -> where = f.bytes.toString(Charsets.UTF_8)
                7 -> t1 = f.bytes.toString(Charsets.UTF_8)
                8 -> t2 = f.bytes.toString(Charsets.UTF_8)
            }
        }
        return NaviSnapshot(navigating, icon, dist, unit, op, where, t1, t2, System.currentTimeMillis())
    }

    data class PhoneAppInfo(
        val appId: Int,
        val category: Int,
        val label: String,
        val packageName: String = "",
        val iconBytes: ByteArray? = null,
    )

    fun decodeAppListResponse(bytes: ByteArray): List<PhoneAppInfo> {
        val result = ArrayList<PhoneAppInfo>()
        for (f in ProtoWire.readFields(bytes)) {
            if (f.number == 2) {
                var id = 0
                var label = ""
                var cat = 17
                for (sub in ProtoWire.readFields(f.bytes)) {
                    when (sub.number) {
                        1 -> id = sub.varint.toInt()
                        2 -> label = sub.bytes.toString(Charsets.UTF_8)
                        3 -> cat = sub.varint.toInt()
                    }
                }
                result += PhoneAppInfo(id, cat, label)
            }
        }
        return result
    }

    fun encodeGetAppDetailInfoRequest(appIds: List<Int>): ByteArray {
        return ProtoWire.Writer().apply {
            writeInt32Force(1, appIds.size)
            for (id in appIds) {
                writeInt32Force(2, id)
            }
        }.toByteArray()
    }

    fun decodeAppDetailInfoResponse(bytes: ByteArray): List<PhoneAppInfo> {
        val result = ArrayList<PhoneAppInfo>()
        for (f in ProtoWire.readFields(bytes)) {
            if (f.number == 2) {
                var id = 0
                var label = ""
                var cat = 17
                var pkg = ""
                var icon: ByteArray? = null
                for (sub in ProtoWire.readFields(f.bytes)) {
                    when (sub.number) {
                        1 -> id = sub.varint.toInt()
                        2 -> label = sub.bytes.toString(Charsets.UTF_8)
                        3 -> cat = sub.varint.toInt()
                        4 -> pkg = sub.bytes.toString(Charsets.UTF_8)
                        5 -> if (sub.bytes.isNotEmpty()) icon = sub.bytes
                    }
                }
                if (id != 0) {
                    result += PhoneAppInfo(id, cat, label, pkg, icon)
                }
            }
        }
        return result
    }

    fun encodeCustomKeyEvent(action: Int, keyCode: Int, castChannelId: Int = 1): ByteArray {
        return ProtoWire.Writer().apply {
            writeInt32Force(1, action)
            writeInt32Force(2, keyCode)
            writeInt32Force(3, castChannelId)
        }.toByteArray()
    }

    /** Decode `NotifyMusicInfo` (method 10) per `ucar.proto`. */
    fun decodeMusicInfo(bytes: ByteArray): MusicSnapshot {
        var artist = ""
        var album = ""
        var lyrics = ""
        var durationMs = 0L
        var title = ""
        var currentTimeMs = 0
        var isFavorite = false
        var isPlaying = false
        var coverBitmap: ByteArray? = null
        var appId = 0
        var mediaId = ""
        for (f in ProtoWire.readFields(bytes)) {
            when (f.number) {
                1 -> artist = f.bytes.toString(Charsets.UTF_8)
                2 -> album = f.bytes.toString(Charsets.UTF_8)
                4 -> lyrics = f.bytes.toString(Charsets.UTF_8)
                5 -> durationMs = f.varint
                6 -> title = f.bytes.toString(Charsets.UTF_8)
                10 -> currentTimeMs = f.varint.toInt()
                11 -> isFavorite = f.varint != 0L
                12 -> isPlaying = f.varint != 0L
                13 -> if (f.bytes.isNotEmpty()) coverBitmap = f.bytes
                14 -> appId = f.varint.toInt()
                15 -> mediaId = f.bytes.toString(Charsets.UTF_8)
            }
        }
        return MusicSnapshot(
            title = title,
            artist = artist,
            album = album,
            lyrics = lyrics,
            durationMs = durationMs,
            currentTimeMs = currentTimeMs,
            isFavorite = isFavorite,
            isPlaying = isPlaying,
            coverArt = coverBitmap,
            appId = appId,
            mediaId = mediaId,
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    /** Encode `NotifyCarToBackground` (method 5) per `ucar.proto`. */
    fun encodeNotifyCarToBackground(
        castChannelId: Int = Ports.RTSP_PRIMARY,
        compat10: Boolean = false,
        timestampMs: Long = System.currentTimeMillis(),
    ): ByteArray = ProtoWire.Writer().apply {
        writeVarintField(1, timestampMs)
        if (!compat10) {
            writeInt32Force(2, castChannelId)
        }
    }.toByteArray()

    /** Encode `PauseCast` (method 41) per `ucar.proto`. */
    fun encodePauseCast(
        castChannelId: Int = Ports.RTSP_PRIMARY,
        compat10: Boolean = false,
        timestampMs: Long = System.currentTimeMillis(),
    ): ByteArray = ProtoWire.Writer().apply {
        writeVarintField(1, timestampMs)
        if (!compat10) {
            writeInt32Force(2, castChannelId)
        }
    }.toByteArray()

    /** Encode `Gps` (SensorIndex field 1) per `ucar.proto`. */
    fun encodeSensorGps(
        altitude: Double = 0.0,
        latitude: Double,
        longitude: Double,
        speedKmh: Int = 0,
        headingDeg: Int = 0,
        satsUsed: Int = 0,
        satsVisible: Int = 0,
        timestampMs: Long = System.currentTimeMillis(),
    ): ByteArray = ProtoWire.Writer().apply {
        writeDouble(1, altitude)
        writeDouble(2, latitude)
        writeDouble(3, longitude)
        writeInt32(6, speedKmh.coerceAtLeast(0))
        writeInt32(7, headingDeg.coerceIn(0, 359))
        writeInt32(8, satsUsed.coerceAtLeast(0))
        writeInt32(9, satsVisible.coerceAtLeast(0))
        writeVarintField(10, timestampMs)
    }.toByteArray()

    /** Encode `Lights` (SensorIndex field 2) per `ucar.proto`. */
    fun encodeSensorLights(
        lowBeamOn: Boolean,
        highBeamOn: Boolean = false,
        clearanceLampOn: Boolean = false,
        backupLampOn: Boolean = false,
        stopLampOn: Boolean = false,
    ): ByteArray = ProtoWire.Writer().apply {
        writeBool(1, lowBeamOn)
        writeBool(2, highBeamOn)
        writeBool(3, clearanceLampOn)
        writeBool(4, backupLampOn)
        writeBool(5, stopLampOn)
    }.toByteArray()

    /** Encode `GearInfo` (SensorIndex field 6) per `ucar.proto`. */
    fun encodeSensorGearInfo(
        gearState: Int,
        speedKmh: Int = 0,
    ): ByteArray = ProtoWire.Writer().apply {
        writeInt32Force(1, gearState)
        writeInt32(2, speedKmh.coerceAtLeast(0))
    }.toByteArray()

    /** Encode `LightSensorInfo` (SensorIndex field 7) per `ucar.proto`. */
    fun encodeSensorLightInfo(
        currentLux: Double,
        minLux: Double = 0.0,
        maxLux: Double = 100000.0,
    ): ByteArray = ProtoWire.Writer().apply {
        writeDoubleForce(1, maxLux)
        writeDoubleForce(2, minLux)
        writeDoubleForce(3, currentLux.coerceAtLeast(0.0))
    }.toByteArray()

    // ===================== ICCOA 1.x (1.0 / 1.5 / 1.6.4) helpers =====================

    data class BluetoothMacInfoMsg(
        val opType: Int = 0, // 0=ADD, 1=DELETE
        val btMac: String = "",
        val origBtMac: String = "",
    )

    data class AppListChangedMsg(
        val appIds: List<Int> = emptyList(),
        val state: Int = 0,
    )

    fun decodeGetPortRequest(bytes: ByteArray): Int =
        ProtoWire.readFields(bytes).firstOrNull { it.number == 1 }?.varint?.toInt() ?: 0

    fun encodeGetPortResponse(success: Boolean, port: Int): ByteArray =
        ProtoWire.Writer().apply {
            writeInt32Force(1, if (success) 1 else 2) // 1=SUCCESS, 2=FAILURE
            if (success && port > 0) {
                writeInt32Force(2, port)
            }
        }.toByteArray()

    fun decodeNotifyMirrorState(bytes: ByteArray): Int =
        ProtoWire.readFields(bytes).firstOrNull { it.number == 1 }?.varint?.toInt() ?: -1

    fun decodeNotifyPhoneState(bytes: ByteArray): PhoneStateSnapshot {
        var cs = 0
        var locked = false
        var voip = false
        var vr = false
        var lowPower = false
        var overheat = false
        for (f in ProtoWire.readFields(bytes)) {
            when (f.number) {
                1 -> cs = f.varint.toInt()
                2 -> locked = f.varint != 0L
                3 -> voip = f.varint != 0L
                4 -> vr = f.varint != 0L
                5 -> lowPower = f.varint != 0L
                6 -> overheat = f.varint != 0L
            }
        }
        return PhoneStateSnapshot(
            callState = cs,
            isScreenLocked = locked,
            isWechatQqCall = voip,
            isVoiceAssistantActive = vr,
            isLowPower = lowPower,
            isOverheat = overheat,
        )
    }

    fun decodeBluetoothMacInfo(bytes: ByteArray): BluetoothMacInfoMsg {
        var op = 0
        var mac = ""
        var origMac = ""
        for (f in ProtoWire.readFields(bytes)) {
            when (f.number) {
                1 -> op = f.varint.toInt()
                2 -> mac = f.bytes.toString(Charsets.UTF_8)
                3 -> origMac = f.bytes.toString(Charsets.UTF_8)
            }
        }
        return BluetoothMacInfoMsg(op, mac, origMac)
    }

    fun decodeAppListChanged(bytes: ByteArray): AppListChangedMsg {
        val ids = ArrayList<Int>()
        var state = 0
        for (f in ProtoWire.readFields(bytes)) {
            when (f.number) {
                1 -> if (f.wireType == ProtoWire.WIRE_VARINT) {
                    ids += f.varint.toInt()
                } else if (f.wireType == ProtoWire.WIRE_LEN) {
                    // Packed repeated int32
                    var pos = 0
                    val raw = f.bytes
                    while (pos < raw.size) {
                        var res = 0
                        var shift = 0
                        while (pos < raw.size && shift < 32) {
                            val b = raw[pos++].toInt()
                            res = res or ((b and 0x7F) shl shift)
                            if ((b and 0x80) == 0) break
                            shift += 7
                        }
                        ids += res
                    }
                }
                2 -> state = f.varint.toInt()
            }
        }
        return AppListChangedMsg(ids, state)
    }

    fun encodeNotifySwitchDayOrNight(isNight: Boolean): ByteArray =
        ProtoWire.Writer().apply {
            writeInt32Force(1, if (isNight) DayOrNightMode.NIGHT else DayOrNightMode.DAY)
        }.toByteArray()
    fun decodeNotifyMicrophoneState(bytes: ByteArray): MicrophoneStateMsg {
        var active = false
        var sampleRate = 16000
        var channelMask = 16
        var encodingFormat = 2
        for (f in ProtoWire.readFields(bytes)) {
            when (f.number) {
                1 -> active = f.varint != 0L
                2 -> sampleRate = f.varint.toInt()
                3 -> channelMask = f.varint.toInt()
                4 -> encodingFormat = f.varint.toInt()
            }
        }
        return MicrophoneStateMsg(
            active = active,
            sampleRate = if (sampleRate in 8000..48000) sampleRate else 16000,
            channelMask = if (channelMask > 0) channelMask else 16,
            encodingFormat = if (encodingFormat > 0) encodingFormat else 2,
        )
    }

    fun encodeAwakenVoiceAssistant(
        pcmData: ByteArray = ByteArray(0),
        sampleRate: Int = 16000,
        channelMask: Int = 16,
        encodingFormat: Int = 2,
        timestampMs: Long = System.currentTimeMillis(),
        source: String = "",
    ): ByteArray = ProtoWire.Writer().apply {
        if (pcmData.isNotEmpty()) writeBytes(1, pcmData)
        writeInt32(2, sampleRate)
        writeInt32(3, channelMask)
        writeInt32(4, encodingFormat)
        writeVarintField(5, timestampMs)
        if (source.isNotEmpty()) writeString(6, source)
    }.toByteArray()

    fun encodeVrCmdToPhone(cmd: Int, source: String = ""): ByteArray = ProtoWire.Writer().apply {
        writeInt32Force(1, cmd)
        if (source.isNotEmpty()) writeString(2, source)
    }.toByteArray()

    fun encodeNotifyCarVrState(isVrActive: Boolean): ByteArray = ProtoWire.Writer().apply {
        writeBoolForce(1, isVrActive)
    }.toByteArray()

    fun encodeAudioPlayerControl(
        audioType: Int,
        policyMode: Int = AudioPolicyMode.NORMAL,
        bufferingCount: Int = 0,
        speedAdjustStep: Int = 0,
    ): ByteArray = ProtoWire.Writer().apply {
        writeInt32Force(1, audioType)
        if (bufferingCount != 0) writeInt32(2, bufferingCount)
        if (speedAdjustStep != 0) writeInt32(3, speedAdjustStep)
        writeInt32Force(4, policyMode)
    }.toByteArray()

    fun decodeCallInfo(bytes: ByteArray): CallInfoMsg {
        var callState = CallState.UNKNOWN
        var number = ""
        var name = ""
        var isIpCall = false
        var showFloatingWindow = false
        var connectedTime = 0
        var inCallAppId = 0
        for (f in ProtoWire.readFields(bytes)) {
            when (f.number) {
                1 -> callState = f.varint.toInt()
                2 -> number = f.bytes.toString(Charsets.UTF_8)
                3 -> name = f.bytes.toString(Charsets.UTF_8)
                4 -> isIpCall = f.varint != 0L
                5 -> showFloatingWindow = f.varint != 0L
                6 -> connectedTime = f.varint.toInt()
                7 -> inCallAppId = f.varint.toInt()
            }
        }
        return CallInfoMsg(
            callState = callState,
            number = number,
            name = name,
            isIpCall = isIpCall,
            showFloatingWindow = showFloatingWindow,
            connectedTimeSec = connectedTime,
            inCallAppId = inCallAppId,
        )
    }

    fun encodePickUpCall(timestampMs: Long = System.currentTimeMillis()): ByteArray =
        ProtoWire.Writer().apply {
            writeVarintField(1, timestampMs)
        }.toByteArray()

    fun encodeNotifyCallHungUp(timestampMs: Long = System.currentTimeMillis()): ByteArray =
        ProtoWire.Writer().apply {
            writeVarintField(1, timestampMs)
        }.toByteArray()

    /** SensorIndex.BATTERY (8): max_power (1), current_power (2), is_low_power (3). */
    fun encodeSensorBattery(
        currentPower: Int,
        maxPower: Int = 100,
        isLowPower: Boolean = currentPower in 1..20,
    ): ByteArray = ProtoWire.Writer().apply {
        writeInt32Force(1, maxPower.coerceAtLeast(1))
        writeInt32Force(2, currentPower.coerceIn(0, maxPower.coerceAtLeast(1)))
        writeBoolForce(3, isLowPower)
    }.toByteArray()

    /** SensorIndex.OIL (5): max_fuel (1), current_fuel (2), is_low_fuel (3). */
    fun encodeSensorOil(
        currentFuel: Int,
        maxFuel: Int = 100,
        isLowFuel: Boolean = currentFuel in 1..15,
    ): ByteArray = ProtoWire.Writer().apply {
        writeInt32Force(1, maxFuel.coerceAtLeast(1))
        writeInt32Force(2, currentFuel.coerceIn(0, maxFuel.coerceAtLeast(1)))
        writeBoolForce(3, isLowFuel)
    }.toByteArray()

    /** SensorIndex.GYRO_SCOPE (3): gyro_type (1), legyro_x (2), legyro_y (3), legyro_z (4), timestamp (5). */
    fun encodeSensorGyroScope(
        x: Double,
        y: Double,
        z: Double,
        timestampMs: Long = System.currentTimeMillis(),
        gyroType: Int = 0,
    ): ByteArray = ProtoWire.Writer().apply {
        writeInt32Force(1, gyroType)
        writeDoubleForce(2, x)
        writeDoubleForce(3, y)
        writeDoubleForce(4, z)
        writeVarintField(5, timestampMs)
    }.toByteArray()

    /** SensorIndex.ACCELERATION (4): acc_x (1), acc_y (2), acc_z (3), timestamp (4). */
    fun encodeSensorAcceleration(
        x: Double,
        y: Double,
        z: Double,
        timestampMs: Long = System.currentTimeMillis(),
    ): ByteArray = ProtoWire.Writer().apply {
        writeDoubleForce(1, x)
        writeDoubleForce(2, y)
        writeDoubleForce(3, z)
        writeVarintField(4, timestampMs)
    }.toByteArray()

    /** ControlMethod.POI_ADDRESS (33): address (1), name (2), poiInfo (3 -> type, lat, lng, alt). */
    fun encodePoiAddress(
        name: String,
        address: String,
        latitude: Double,
        longitude: Double,
        altitude: Double = 0.0,
        coordType: Int = 1, // GCJ-02
    ): ByteArray {
        val detail = ProtoWire.Writer().apply {
            writeInt32Force(1, coordType)
            writeDoubleForce(2, latitude)
            writeDoubleForce(3, longitude)
            if (altitude != 0.0) writeDoubleForce(4, altitude)
        }.toByteArray()
        return ProtoWire.Writer().apply {
            if (address.isNotEmpty()) writeString(1, address)
            if (name.isNotEmpty()) writeString(2, name)
            writeMessage(3, detail)
        }.toByteArray()
    }

    fun decodeAddNotification(bytes: ByteArray): PhoneNotificationMsg {
        var id = 0
        var ongoing = false
        var title = ""
        var text = ""
        var intentId = 0
        var pkg = ""
        var icon: ByteArray? = null
        for (f in ProtoWire.readFields(bytes)) {
            when (f.number) {
                1 -> id = f.varint.toInt()
                2 -> ongoing = f.varint != 0L
                3 -> title = f.bytes.toString(Charsets.UTF_8)
                4 -> text = f.bytes.toString(Charsets.UTF_8)
                5 -> intentId = f.varint.toInt()
                6 -> if (f.bytes.isNotEmpty()) icon = f.bytes
                7 -> pkg = f.bytes.toString(Charsets.UTF_8)
            }
        }
        return PhoneNotificationMsg(
            id = id,
            isOngoing = ongoing,
            title = title,
            text = text,
            contentIntentId = intentId,
            packageName = pkg,
            iconBytes = icon,
        )
    }

    fun encodeClickNotification(id: Int, actionPendingIntentId: Int = 0): ByteArray =
        ProtoWire.Writer().apply {
            writeInt32Force(1, id)
            if (actionPendingIntentId != 0) writeInt32(2, actionPendingIntentId)
        }.toByteArray()

    fun encodeDeleteNotification(ids: List<Int>): ByteArray =
        ProtoWire.Writer().apply {
            writeInt32Force(1, ids.size)
            for (id in ids) writeInt32Force(2, id)
        }.toByteArray()

    fun decodeDeleteNotification(bytes: ByteArray): List<Int> {
        val ids = ArrayList<Int>()
        for (f in ProtoWire.readFields(bytes)) {
            if (f.number == 2) {
                if (f.wireType == ProtoWire.WIRE_VARINT) {
                    ids += f.varint.toInt()
                } else if (f.wireType == ProtoWire.WIRE_LEN) {
                    var pos = 0
                    val raw = f.bytes
                    while (pos < raw.size) {
                        var res = 0
                        var shift = 0
                        while (pos < raw.size && shift < 32) {
                            val b = raw[pos++].toInt()
                            res = res or ((b and 0x7F) shl shift)
                            if ((b and 0x80) == 0) break
                            shift += 7
                        }
                        ids += res
                    }
                }
            }
        }
        return ids
    }

}
