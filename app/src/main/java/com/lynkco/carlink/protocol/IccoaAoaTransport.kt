/*
 * Pure-Kotlin ICCOA USB AOA (Android Open Accessory) transport layer (CC BY-NC-SA 4.0).
 *
 * Implements the standard ICCOA AOA handshake (GET_PROTOCOL 51 / SEND_STRING 52 / START_ACCESSORY 53)
 * and the multiplexed 127.0.0.1 TCP-over-AOA tunnel so IccoaSessionServer (57249/57209/57219),
 * WfdStreamSink (7236/15550), and UibcInputClient (4321) work transparently over a USB cable.
 */
package com.lynkco.carlink.protocol

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Base64
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class IccoaAoaTransport(
    private val context: Context,
    private val carName: String,
    private val protocolCompat10Provider: () -> Boolean,
    private val onLog: (String) -> Unit,
    private val onBeforeLocalProxyBind: (port: Int) -> Unit = {},
    private val onUsbPlugged: (productName: String, vendor: PhoneVendor) -> Unit,
    private val onAccessoryOpened: (productName: String, vendor: PhoneVendor) -> Unit = { _, _ -> },
    private val onNetworkReady: () -> Unit,
    private val onDisconnected: (reason: String) -> Unit,
) {
    private val appContext = context.applicationContext ?: context
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as? UsbManager
    private val running = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)
    private val networkReadyNotified = AtomicBoolean(false)
    private val secondaryRtpAnnounced = AtomicBoolean(false)
    private val writeLock = Any()
    private val scanLock = Any()
    private val dynamicChannelSeq = AtomicInteger(16)
    private val usbRxBuf = ByteArray(BULK_CHUNK_BYTES)
    private var usbRxPos = 0
    private var usbRxLen = 0
    private var rxLogCount = 0

    @Volatile private var currentDevice: UsbDevice? = null
    @Volatile private var usbInterface: UsbInterface? = null
    @Volatile private var connection: UsbDeviceConnection? = null
    @Volatile private var epIn: UsbEndpoint? = null
    @Volatile private var epOut: UsbEndpoint? = null
    @Volatile private var detectedVendor: PhoneVendor = PhoneVendor.GENERIC
    @Volatile private var detectedProduct: String = ""
    @Volatile private var permissionPendingDeviceKey: String? = null
    @Volatile private var recentlySwitchedAccessoryName: String? = null
    @Volatile private var receiverRegistered = false
    @Volatile private var scanThread: Thread? = null
    @Volatile private var readThread: Thread? = null
    @Volatile private var pausedForWireless = false

    private val tunnelsByPort = ConcurrentHashMap<Int, LocalTunnel>()
    private val tunnelsByChannel = ConcurrentHashMap<Int, LocalTunnel>()
    private val requiredReadyPorts = setOf(IccoaProto.Ports.RTSP_PRIMARY, IccoaProto.Ports.UIBC)

    val isConnected: Boolean
        get() = connected.get()

    val phoneVendor: PhoneVendor
        get() = detectedVendor

    val productName: String
        get() = detectedProduct

    /** ICCOA USB AOA uses Base64(carId[0..5]) (serial field #4) as the zero-interaction pairing PIN. */
    val aoaPinCode: String
        get() {
            val carIdBytes = CarIdentityPolicy.resolveCarIdBytes(appContext)
            return Base64.encodeToString(carIdBytes.copyOf(6), Base64.NO_WRAP).take(12)
        }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val action = intent.action ?: return
            @Suppress("DEPRECATION")
            val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            when (action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    onLog("AOA USB attached: ${device?.deviceName} vid=0x${device?.vendorId?.toString(16)} pid=0x${device?.productId?.toString(16)}")
                    if (running.get() && !pausedForWireless && !connected.get()) {
                        startScanThread()
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    onLog("AOA USB detached: ${device?.deviceName}")
                    val cur = currentDevice
                    if (cur != null && (device == null || (cur.vendorId == device.vendorId && cur.deviceId == device.deviceId))) {
                        teardownSession("USB 数据线已拔出")
                    }
                }
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    onLog("AOA USB permission result: granted=$granted device=${device?.deviceName}")
                    permissionPendingDeviceKey = null
                    if (granted && running.get() && !pausedForWireless && !connected.get()) {
                        startScanThread()
                    }
                }
            }
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        pausedForWireless = false
        registerReceiverIfNeeded()
        onLog("AOA transport started (waiting for USB phone)")
        startScanThread()
    }

    fun pauseForWirelessSession() {
        pausedForWireless = true
    }

    fun resumeAfterWirelessSession() {
        pausedForWireless = false
        if (running.get() && !connected.get()) {
            startScanThread()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        pausedForWireless = false
        unregisterReceiverIfNeeded()
        teardownSession(null)
    }

    /** Announces a local Car-side TCP ServerSocket to the phone over AOA control channel 1. */
    fun registerServerPort(port: Int, isUcarFramed: Boolean) {
        if (!connected.get()) return
        sendCreateSocketMsg(
            port = port,
            channelId = -1,
            socketType = SOCKET_TYPE_SERVER,
            msgType = if (isUcarFramed) MSG_TYPE_UCAR else MSG_TYPE_RAW,
        )
    }

    fun announceSecondaryRtp(): Boolean {
        if (!connected.get() || !networkReadyNotified.get()) return false
        if (secondaryRtpAnnounced.get()) return true
        val announced = sendCreateSocketMsg(
            port = IccoaProto.Ports.RTP_SECONDARY_CLUSTER,
            channelId = -1,
            socketType = SOCKET_TYPE_SERVER,
            msgType = MSG_TYPE_RAW,
        )
        secondaryRtpAnnounced.set(announced)
        return announced
    }

    private fun startScanThread() {
        synchronized(scanLock) {
            val existing = scanThread
            if (existing != null && existing.isAlive) return
            val thread = Thread({ scanLoop() }, "IccoaAoaScan").apply { isDaemon = true }
            scanThread = thread
            thread.start()
        }
    }

    private fun scanLoop() {
        while (running.get() && !pausedForWireless && !connected.get()) {
            try {
                if (tryAttachOneDevice()) {
                    return
                }
            } catch (t: Throwable) {
                onLog("AOA scan error: ${t.javaClass.simpleName}: ${t.message}")
            }
            try {
                Thread.sleep(SCAN_INTERVAL_MS)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun tryAttachOneDevice(): Boolean {
        val mgr = usbManager ?: return false
        val devices = mgr.deviceList.values.toList()
        if (devices.isEmpty()) return false

        // Prefer devices already in AOA mode, then known Android phone VIDs, then Android interfaces.
        val candidates = devices
            .filter { isAccessoryMode(it) || isCandidateAndroidPhone(it) }
            .sortedByDescending {
                when {
                    isAccessoryMode(it) -> 3
                    KNOWN_PHONE_VIDS.containsKey(it.vendorId) -> 2
                    else -> 1
                }
            }

        for (device in candidates) {
            if (!running.get() || pausedForWireless) return false
            if (!mgr.hasPermission(device)) {
                requestPermissionIfNeeded(mgr, device)
                continue
            }
            if (isAccessoryMode(device)) {
                val freshlySwitched = device.deviceName == recentlySwitchedAccessoryName
                if (!freshlySwitched && tryResetStaleAccessory(mgr, device)) {
                    // Phone will detach 18d1:2d01 and re-attach as normal phone VID in ~300ms,
                    // then switchToAccessoryMode() will bring up a fresh AOA session without unplugging.
                    return false
                }
                if (openAccessoryDevice(mgr, device)) return true
            } else {
                if (switchToAccessoryMode(mgr, device)) {
                    val reconnected = waitForAccessoryReenumeration(mgr, device)
                    if (reconnected != null) {
                        recentlySwitchedAccessoryName = reconnected.deviceName
                        if (!mgr.hasPermission(reconnected)) {
                            requestPermissionIfNeeded(mgr, reconnected)
                            return false
                        }
                        if (openAccessoryDevice(mgr, reconnected)) return true
                    }
                }
            }
        }
        return false
    }

    private fun requestPermissionIfNeeded(mgr: UsbManager, device: UsbDevice) {
        val key = "${device.vendorId}:${device.productId}:${device.deviceName}"
        if (permissionPendingDeviceKey == key) return
        permissionPendingDeviceKey = key
        onLog("AOA requesting USB permission for ${device.productName ?: device.deviceName} (vid=0x${device.vendorId.toString(16)})")
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getBroadcast(
            appContext,
            0,
            Intent(ACTION_USB_PERMISSION).setPackage(appContext.packageName),
            flags,
        )
        runCatching { mgr.requestPermission(device, pi) }
            .onFailure {
                permissionPendingDeviceKey = null
                onLog("AOA requestPermission failed: ${it.message}")
            }
    }

    private fun switchToAccessoryMode(mgr: UsbManager, device: UsbDevice): Boolean {
        val conn = mgr.openDevice(device) ?: return false
        try {
            val protoBuf = ByteArray(2)
            val protoRet = conn.controlTransfer(
                USB_DIR_IN_VENDOR,
                AOA_GET_PROTOCOL,
                0,
                0,
                protoBuf,
                protoBuf.size,
                CONTROL_TIMEOUT_MS,
            )
            if (protoRet < 2) {
                onLog("AOA GET_PROTOCOL failed (ret=$protoRet) on ${device.deviceName}")
                return false
            }
            val version = (protoBuf[0].toInt() and 0xFF) or ((protoBuf[1].toInt() and 0xFF) shl 8)
            if (version < 1 || version > 2) {
                onLog("AOA unsupported protocol version=$version")
                return false
            }
            val serial = buildAoaSerialString()
            val strings = arrayOf(
                AOA_MANUFACTURER,
                AOA_MODEL,
                AOA_DESCRIPTION,
                AOA_VERSION,
                AOA_URI,
                serial,
            )
            for (idx in strings.indices) {
                val payload = strings[idx].toByteArray(StandardCharsets.UTF_8)
                val r = conn.controlTransfer(
                    USB_DIR_OUT_VENDOR,
                    AOA_SEND_STRING,
                    0,
                    idx,
                    payload,
                    payload.size,
                    CONTROL_TIMEOUT_MS,
                )
                if (r < 0) {
                    onLog("AOA SEND_STRING[$idx] failed (ret=$r)")
                    return false
                }
            }
            val startRet = conn.controlTransfer(
                USB_DIR_OUT_VENDOR,
                AOA_START_ACCESSORY,
                0,
                0,
                null,
                0,
                CONTROL_TIMEOUT_MS,
            )
            if (startRet < 0) {
                onLog("AOA START_ACCESSORY failed (ret=$startRet)")
                return false
            }
            detectedVendor = resolveUsbVendor(device)
            detectedProduct = device.productName.orEmpty().ifBlank { "USB 手机" }
            onLog("AOA switched ${detectedProduct} (${detectedVendor.displayName}) to Accessory Mode (AOA v$version, serial=$serial)")
            onUsbPlugged(detectedProduct, detectedVendor)
            return true
        } finally {
            runCatching { conn.close() }
        }
    }

    private fun waitForAccessoryReenumeration(mgr: UsbManager, oldDevice: UsbDevice): UsbDevice? {
        val oldSerial = runCatching { oldDevice.serialNumber }.getOrNull()
        val oldName = oldDevice.deviceName
        for (attempt in 1..40) {
            if (!running.get() || pausedForWireless) return null
            try {
                Thread.sleep(100L)
            } catch (_: InterruptedException) {
                return null
            }
            val found = mgr.deviceList.values.firstOrNull { dev ->
                isAccessoryMode(dev) && (
                    dev.deviceName != oldName ||
                        (oldSerial != null && runCatching { dev.serialNumber }.getOrNull() == oldSerial)
                    )
            }
            if (found != null) {
                onLog("AOA accessory re-enumerated: ${found.deviceName} pid=0x${found.productId.toString(16)} (attempt #$attempt)")
                return found
            }
        }
        onLog("AOA accessory re-enumeration timed out")
        return null
    }

    private fun tryResetStaleAccessory(mgr: UsbManager, device: UsbDevice): Boolean {
        val conn = mgr.openDevice(device) ?: return false
        return try {
            val m = UsbDeviceConnection::class.java.getDeclaredMethod("resetDevice")
            m.isAccessible = true
            m.invoke(conn)
            onLog("AOA reset stale accessory ${device.deviceName} -> awaiting re-attach for fresh session")
            true
        } catch (t: Throwable) {
            onLog("AOA reset stale accessory unavailable: ${t.javaClass.simpleName}")
            false
        } finally {
            runCatching { conn.close() }
        }
    }

    private fun openAccessoryDevice(mgr: UsbManager, device: UsbDevice): Boolean {
        val intf = findBulkInterface(device) ?: run {
            onLog("AOA no bulk IN/OUT interface on ${device.deviceName}")
            return false
        }
        var inEndpoint: UsbEndpoint? = null
        var outEndpoint: UsbEndpoint? = null
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN) inEndpoint = ep
                else if (ep.direction == UsbConstants.USB_DIR_OUT) outEndpoint = ep
            }
        }
        if (inEndpoint == null || outEndpoint == null) {
            onLog("AOA bulk endpoints missing on ${device.deviceName}")
            return false
        }
        val conn = mgr.openDevice(device) ?: run {
            onLog("AOA openDevice returned null")
            return false
        }
        if (!conn.claimInterface(intf, true)) {
            runCatching { conn.close() }
            onLog("AOA claimInterface failed")
            return false
        }

        currentDevice = device
        usbInterface = intf
        connection = conn
        epIn = inEndpoint
        epOut = outEndpoint
        usbRxPos = 0
        usbRxLen = 0
        rxLogCount = 0
        if (detectedProduct.isEmpty()) {
            detectedProduct = device.productName.orEmpty().ifBlank { "USB 手机" }
        }
        if (detectedVendor == PhoneVendor.GENERIC) {
            detectedVendor = resolveUsbVendor(device)
        }
        networkReadyNotified.set(false)
        connected.set(true)

        onLog("AOA bulk transport opened (${detectedProduct}, in=0x${inEndpoint.address.toString(16)} mps=${inEndpoint.maxPacketSize}, out=0x${outEndpoint.address.toString(16)} mps=${outEndpoint.maxPacketSize})")
        onAccessoryOpened(detectedProduct, detectedVendor)
        val reader = Thread({ aoaReadLoop() }, "IccoaAoaRead").apply { isDaemon = true }
        readThread = reader
        reader.start()
        return true
    }

    private fun aoaReadLoop() {
        val header = ByteArray(8)
        var body = ByteArray(4096)
        try {
            while (running.get() && connected.get()) {
                val headRead = bulkReadExact(header, 8)
                if (headRead < 0) {
                    teardownSession("USB AOA 读取中断")
                    return
                }
                if (headRead == 0) continue

                val channelId = readIntBE(header, 0)
                val msgLen = readIntBE(header, 4)
                if (channelId < 1 || channelId > 240 || msgLen < 0 || msgLen > MAX_FRAME_BYTES) {
                    onLog("AOA invalid header: channelId=$channelId msgLen=$msgLen")
                    teardownSession("USB AOA 帧头异常")
                    return
                }
                val wireLen = maxOf(msgLen, 8)
                if (body.size < wireLen) {
                    body = ByteArray(wireLen)
                }
                if (bulkReadExact(body, wireLen) < 0) {
                    teardownSession("USB AOA 载荷读取中断")
                    return
                }
                if (channelId == CONTROL_CHANNEL_ID) {
                    handleControlMessage(body, msgLen)
                } else {
                    val tunnel = tunnelsByChannel[channelId]
                    if (tunnel != null) {
                        if (channelId != 4) {
                            onLog("AOA data RX: ch=$channelId len=$msgLen")
                        }
                        tunnel.writeToLocalSocket(body, 0, msgLen)
                    } else {
                        onLog("AOA dropped ${msgLen}B for unknown channelId=$channelId")
                    }
                }
            }
        } catch (t: Throwable) {
            if (connected.get()) {
                onLog("AOA read loop exception: ${t.javaClass.simpleName}: ${t.message}")
                teardownSession("USB AOA 连接断开")
            }
        }
    }

    private fun handleControlMessage(body: ByteArray, msgLen: Int) {
        if (msgLen != 10) {
            onLog("AOA ignoring control msg len=$msgLen")
            return
        }
        val port = readIntBE(body, 0)
        val channelId = readIntBE(body, 4)
        val socketType = body[8].toInt() and 0xFF
        val msgType = body[9].toInt() and 0xFF
        onLog("AOA ctrl RX: port=$port ch=$channelId socketType=$socketType msgType=$msgType")

        when (socketType) {
            SOCKET_TYPE_SERVER -> {
                // Phone offers a server on `port` (e.g., RTSP 7236, UIBC 4321).
                // Open a local ServerSocket on 127.0.0.1:port so our WfdStreamSink / UibcInputClient
                // can connect to 127.0.0.1:port transparently.
                if (!tunnelsByPort.containsKey(port)) {
                    onBeforeLocalProxyBind(port)
                    val tunnel = LocalServerTunnel(port = port, msgType = msgType)
                    tunnelsByPort[port] = tunnel
                    tunnel.start()
                }
                checkAllRequiredReady()
            }
            SOCKET_TYPE_CLIENT -> {
                // Phone wants to connect to our local server on `port` (e.g., CERT 57249, AUTH 57209,
                // CONTROL 57219, RTP 15550) using `channelId`.
                if (channelId > 1) {
                    val tunnel = LocalClientTunnel(port = port, chId = channelId, msgType = msgType)
                    tunnelsByChannel[channelId] = tunnel
                    tunnel.start()
                }
            }
        }
    }

    private fun checkAllRequiredReady() {
        if (networkReadyNotified.get()) return
        if (requiredReadyPorts.all { tunnelsByPort.containsKey(it) }) {
            if (networkReadyNotified.compareAndSet(false, true)) {
                onLog("AOA required phone ports ready (7236 + 4321) -> announcing Car RTP:15550 + AUTH:57209")
                // Match UCar SDK: Car hosts RTP (15550, raw) + AUTH (57209, ucar).
                // Phone hosts RTSP (7236), UIBC (4321), CONTROL (57219), SENSOR (57239), MEDIA (57229).
                registerServerPort(IccoaProto.Ports.RTP_PRIMARY, isUcarFramed = false)
                registerServerPort(IccoaProto.Ports.AUTH, isUcarFramed = true)
                onNetworkReady()
            }
        }
    }

    private fun sendCreateSocketMsg(port: Int, channelId: Int, socketType: Int, msgType: Int): Boolean {
        val header = ByteArray(8)
        val body = ByteArray(10)
        writeIntBE(CONTROL_CHANNEL_ID, header, 0)
        writeIntBE(10, header, 4)
        writeIntBE(port, body, 0)
        writeIntBE(channelId, body, 4)
        body[8] = (socketType and 0xFF).toByte()
        body[9] = (msgType and 0xFF).toByte()
        val ok = sendFrame(header, body, 10)
        onLog("AOA ctrl TX: port=$port ch=$channelId socketType=$socketType msgType=$msgType ok=$ok")
        return ok
    }

    private fun sendFrame(header8: ByteArray, body: ByteArray, bodyWireLen: Int): Boolean {
        synchronized(writeLock) {
            if (!connected.get()) return false
            if (!bulkWriteAll(header8, 8)) return false
            if (!bulkWriteAll(body, bodyWireLen)) return false
            return true
        }
    }

    private fun bulkReadExact(buf: ByteArray, length: Int): Int {
        val conn = connection ?: return -1
        val ep = epIn ?: return -1
        var offset = 0
        while (offset < length) {
            if (!running.get() || !connected.get()) return -1
            if (usbRxPos >= usbRxLen) {
                // Always transfer full BULK_CHUNK_BYTES (>= maxPacketSize 512) so USB host never hits EOVERFLOW.
                val n = conn.bulkTransfer(ep, usbRxBuf, 0, BULK_CHUNK_BYTES, BULK_READ_TIMEOUT_MS)
                if (n < 0) {
                    if (offset == 0 && running.get() && connected.get()) {
                        return 0
                    }
                    onLog("AOA bulkRead mid-frame err: ret=$n offset=$offset/$length")
                    return -1
                }
                if (n == 0) {
                    if (offset == 0) return 0
                    continue
                }
                usbRxPos = 0
                usbRxLen = n
                if (rxLogCount < 8) {
                    rxLogCount++
                    val preview = usbRxBuf.copyOfRange(0, minOf(n, 20))
                        .joinToString(" ") { "%02x".format(Locale.US, it.toInt() and 0xFF) }
                    onLog("AOA RX chunk #$rxLogCount: ${n}B [$preview]")
                }
            }
            val copyLen = minOf(length - offset, usbRxLen - usbRxPos)
            System.arraycopy(usbRxBuf, usbRxPos, buf, offset, copyLen)
            usbRxPos += copyLen
            offset += copyLen
        }
        return offset
    }

    private fun bulkWriteAll(buf: ByteArray, length: Int): Boolean {
        val conn = connection ?: return false
        val ep = epOut ?: return false
        var offset = 0
        while (offset < length) {
            val chunk = minOf(length - offset, BULK_CHUNK_BYTES)
            val n = conn.bulkTransfer(ep, buf, offset, chunk, BULK_WRITE_TIMEOUT_MS)
            if (n <= 0) {
                onLog("AOA bulkWrite failed: ret=$n offset=$offset/$length")
                return false
            }
            offset += n
        }
        return true
    }

    private fun teardownSession(reason: String?) {
        val wasConnected = connected.getAndSet(false)
        networkReadyNotified.set(false)
        secondaryRtpAnnounced.set(false)
        tunnelsByPort.values.forEach { it.close() }
        tunnelsByPort.clear()
        tunnelsByChannel.values.forEach { it.close() }
        tunnelsByChannel.clear()

        val conn = connection
        val intf = usbInterface
        connection = null
        usbInterface = null
        epIn = null
        epOut = null
        currentDevice = null
        detectedVendor = PhoneVendor.GENERIC
        detectedProduct = ""

        if (conn != null) {
            if (intf != null) runCatching { conn.releaseInterface(intf) }
            runCatching { conn.close() }
        }
        if (wasConnected && reason != null) {
            onDisconnected(reason)
        }
        if (running.get() && !pausedForWireless && reason != null) {
            startScanThread()
        }
    }

    private fun buildAoaSerialString(): String {
        val carIdBytes = CarIdentityPolicy.resolveCarIdBytes(appContext)
        val carIdHex = carIdBytes.joinToString("") { "%02x".format(Locale.US, it.toInt() and 0xFF) }.take(12)
        // Must match vendor_id + product_id inside assets/iccoa2/ccd.data ("0001" + "0001").
        val modelId = "00010001"
        val shortName = truncateUtf8(carName, 16)
        val carIdB64 = Base64.encodeToString(carIdBytes.copyOf(6), Base64.NO_WRAP).take(12)
        // USB AOA launcher on OPPO/vivo/Xiaomi expects "1.5" in the AOA serial string
        // (matching AuthResponse ver=1281 so AUTH_CONFIRM succeeds immediately without toggling compat mode).
        val protoVer = "1.5"
        // Must be non-empty ("0000") so Java String.split(";") on the phone yields 6 fields.
        val vendorData = "0000"
        return "$carIdHex;$modelId;$shortName;$carIdB64;$protoVer;$vendorData"
    }

    private fun allocateChannelId(port: Int): Int = when (port) {
        IccoaProto.Ports.CONTROL -> 2
        IccoaProto.Ports.RTSP_PRIMARY -> 3
        IccoaProto.Ports.RTP_PRIMARY -> 4
        IccoaProto.Ports.UIBC -> 5
        IccoaProto.Ports.MEDIA -> 6
        IccoaProto.Ports.AUTH -> 7
        IccoaProto.Ports.SENSOR -> 8
        IccoaProto.Ports.CERT -> 9
        else -> dynamicChannelSeq.getAndIncrement()
    }

    private fun registerReceiverIfNeeded() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_USB_PERMISSION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            appContext.registerReceiver(usbReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun unregisterReceiverIfNeeded() {
        if (!receiverRegistered) return
        runCatching { appContext.unregisterReceiver(usbReceiver) }
        receiverRegistered = false
    }

    private abstract inner class LocalTunnel(
        protected val port: Int,
        protected val msgType: Int,
    ) {
        @Volatile protected var active = true
        @Volatile protected var socket: Socket? = null
        @Volatile protected var sockIn: BufferedInputStream? = null
        @Volatile protected var sockOut: BufferedOutputStream? = null
        @Volatile protected var readyLatch = CountDownLatch(1)
        @Volatile var channelId: Int = -1
            protected set

        fun writeToLocalSocket(data: ByteArray, offset: Int, length: Int) {
            var out = sockOut
            if (out == null) {
                runCatching { readyLatch.await(1500L, TimeUnit.MILLISECONDS) }
                out = sockOut ?: return
            }
            try {
                out.write(data, offset, length)
                out.flush()
            } catch (t: Throwable) {
                onLog("AOA tunnel[$port/ch=$channelId] local write err: ${t.message}")
                closeSocketOnly()
            }
        }

        protected fun pumpSocketToAoa(chId: Int, input: BufferedInputStream) {
            val header = ByteArray(8)
            writeIntBE(chId, header, 0)
            if (msgType == MSG_TYPE_UCAR) {
                var frameBuf = ByteArray(4096)
                while (active && connected.get()) {
                    if (!readExact(input, frameBuf, 0, 20)) return
                    val totalLen = readIntBE(frameBuf, 0)
                    if (totalLen < 20 || totalLen > MAX_FRAME_BYTES) return
                    if (frameBuf.size < totalLen) {
                        val grown = ByteArray(totalLen)
                        System.arraycopy(frameBuf, 0, grown, 0, 20)
                        frameBuf = grown
                    }
                    if (totalLen > 20 && !readExact(input, frameBuf, 20, totalLen - 20)) return
                    writeIntBE(totalLen, header, 4)
                    val ok = sendFrame(header, frameBuf, totalLen)
                    if (port != IccoaProto.Ports.RTP_PRIMARY) {
                        onLog("AOA data TX(ucar): port=$port ch=$chId len=$totalLen ok=$ok")
                    }
                    if (!ok) return
                }
            } else {
                val rawBuf = ByteArray(RAW_READ_CHUNK_BYTES)
                while (active && connected.get()) {
                    val n = input.read(rawBuf, 0, rawBuf.size)
                    if (n <= 0) return
                    writeIntBE(n, header, 4)
                    val wireLen = maxOf(n, 8)
                    if (n < 8) {
                        for (i in n until 8) rawBuf[i] = 0
                    }
                    val ok = sendFrame(header, rawBuf, wireLen)
                    if (port != IccoaProto.Ports.RTP_PRIMARY) {
                        onLog("AOA data TX(raw): port=$port ch=$chId len=$n ok=$ok")
                    }
                    if (!ok) return
                }
            }
        }

        protected fun closeSocketOnly() {
            runCatching { sockIn?.close() }
            runCatching { sockOut?.close() }
            runCatching { socket?.close() }
            sockIn = null
            sockOut = null
            socket = null
        }

        open fun close() {
            active = false
            closeSocketOnly()
        }

        abstract fun start()
    }

    /** Localhost ServerSocket proxy for Phone-hosted services (RTSP 7236, UIBC 4321). */
    private inner class LocalServerTunnel(
        port: Int,
        msgType: Int,
    ) : LocalTunnel(port, msgType) {
        @Volatile private var serverSocket: ServerSocket? = null

        override fun start() {
            Thread({
                try {
                    val srv = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress("127.0.0.1", port))
                    }
                    serverSocket = srv
                    onLog("AOA local proxy listening 127.0.0.1:$port")
                    while (active && connected.get()) {
                        val client = srv.accept() ?: break
                        client.tcpNoDelay = true
                        client.sendBufferSize = SOCKET_BUF_BYTES
                        client.receiveBufferSize = SOCKET_BUF_BYTES
                        closeSocketOnly()
                        val chId = allocateChannelId(port)
                        channelId = chId
                        socket = client
                        val input = BufferedInputStream(client.getInputStream())
                        val output = BufferedOutputStream(client.getOutputStream())
                        sockIn = input
                        sockOut = output
                        readyLatch.countDown()
                        tunnelsByChannel[chId] = this
                        sendCreateSocketMsg(port, chId, SOCKET_TYPE_CLIENT, msgType)
                        pumpSocketToAoa(chId, input)
                        tunnelsByChannel.remove(chId, this)
                        closeSocketOnly()
                        readyLatch = CountDownLatch(1)
                    }
                } catch (t: Throwable) {
                    if (active && connected.get()) {
                        onLog("AOA local server[$port] stopped: ${t.message}")
                    }
                }
            }, "IccoaAoaSrv-$port").apply { isDaemon = true }.start()
        }

        override fun close() {
            super.close()
            runCatching { serverSocket?.close() }
            serverSocket = null
        }
    }

    /** Localhost ClientSocket proxy connecting to Car-hosted services (57249/57209/57219/15550). */
    private inner class LocalClientTunnel(
        port: Int,
        chId: Int,
        msgType: Int,
    ) : LocalTunnel(port, msgType) {
        init {
            channelId = chId
        }

        override fun start() {
            Thread({
                var s: Socket? = null
                for (attempt in 1..20) {
                    if (!active || !connected.get()) return@Thread
                    try {
                        val candidate = Socket()
                        candidate.connect(InetSocketAddress("127.0.0.1", port), 150)
                        candidate.tcpNoDelay = true
                        candidate.sendBufferSize = SOCKET_BUF_BYTES
                        candidate.receiveBufferSize = SOCKET_BUF_BYTES
                        s = candidate
                        break
                    } catch (_: IOException) {
                        try { Thread.sleep(100L) } catch (_: InterruptedException) { return@Thread }
                    }
                }
                val connectedSock = s ?: run {
                    onLog("AOA client tunnel failed to connect 127.0.0.1:$port (ch=$channelId)")
                    readyLatch.countDown()
                    tunnelsByChannel.remove(channelId, this)
                    return@Thread
                }
                try {
                    socket = connectedSock
                    val input = BufferedInputStream(connectedSock.getInputStream())
                    val output = BufferedOutputStream(connectedSock.getOutputStream())
                    sockIn = input
                    sockOut = output
                    readyLatch.countDown()
                    pumpSocketToAoa(channelId, input)
                } catch (t: Throwable) {
                    if (active && connected.get()) {
                        onLog("AOA client[$port/ch=$channelId] ended: ${t.message}")
                    }
                } finally {
                    readyLatch.countDown()
                    tunnelsByChannel.remove(channelId, this)
                    closeSocketOnly()
                }
            }, "IccoaAoaCli-$port-$channelId").apply { isDaemon = true }.start()
        }
    }

    companion object {
        private const val ACTION_USB_PERMISSION = "com.lynkco.carlink.ICCOA_AOA_USB_PERMISSION"
        private const val GOOGLE_VID = 0x18D1
        private val AOA_PIDS = setOf(0x2D00, 0x2D01, 0x2D04, 0x2D05)
        private const val USB_DIR_IN_VENDOR = 0xC0
        private const val USB_DIR_OUT_VENDOR = 0x40
        private const val AOA_GET_PROTOCOL = 51
        private const val AOA_SEND_STRING = 52
        private const val AOA_START_ACCESSORY = 53
        private const val AOA_MANUFACTURER = "ICCOA"
        private const val AOA_MODEL = "CarLink"
        private const val AOA_DESCRIPTION = "ICCOA CarLink"
        private const val AOA_VERSION = "1.0.0"
        private const val AOA_URI = "http://www.iccoa.cn/"

        private const val CONTROL_CHANNEL_ID = 1
        private const val SOCKET_TYPE_SERVER = 1
        private const val SOCKET_TYPE_CLIENT = 2
        private const val MSG_TYPE_UCAR = 1
        private const val MSG_TYPE_RAW = 2

        private const val SCAN_INTERVAL_MS = 600L
        private const val CONTROL_TIMEOUT_MS = 1000
        // Infinite bulk IN timeout (0) matches UCar SDK UsbNative (0L) and avoids QTI xHCI
        // cancelling/stalling the IN endpoint while waiting for the user to tap Connect on phone.
        private const val BULK_READ_TIMEOUT_MS = 0
        private const val BULK_WRITE_TIMEOUT_MS = 2000
        private const val BULK_CHUNK_BYTES = 16384
        private const val RAW_READ_CHUNK_BYTES = 32768
        private const val SOCKET_BUF_BYTES = 327680
        private const val MAX_FRAME_BYTES = 64 * 1024 * 1024

        private val KNOWN_PHONE_VIDS = mapOf(
            0x22D9 to PhoneVendor.OPPO,    // OPPO / OnePlus / Realme
            0x2A70 to PhoneVendor.OPPO,    // OnePlus
            0x2D95 to PhoneVendor.VIVO,    // vivo / iQOO
            0x2717 to PhoneVendor.XIAOMI,  // Xiaomi / Redmi
            0x18D1 to PhoneVendor.GENERIC, // Google / AOA
            0x2A45 to PhoneVendor.GENERIC, // Meizu
        )

        private fun isAccessoryMode(device: UsbDevice): Boolean =
            device.vendorId == GOOGLE_VID && device.productId in AOA_PIDS

        private fun isCandidateAndroidPhone(device: UsbDevice): Boolean {
            if (KNOWN_PHONE_VIDS.containsKey(device.vendorId)) return true
            if (device.interfaceCount == 1) {
                val i0 = device.getInterface(0)
                if (i0.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE &&
                    i0.interfaceSubclass == 6 &&
                    i0.interfaceProtocol == 80
                ) {
                    return false
                }
            }
            for (i in 0 until device.configurationCount) {
                val name = device.getConfiguration(i).name?.lowercase(Locale.US) ?: continue
                if (name.contains("adb") || name.contains("mtp") || name.contains("ptp") ||
                    name.contains("accessory") || name.contains("midi")
                ) {
                    return true
                }
            }
            return false
        }

        private fun findBulkInterface(device: UsbDevice): UsbInterface? {
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                var hasIn = false
                var hasOut = false
                for (j in 0 until intf.endpointCount) {
                    val ep = intf.getEndpoint(j)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        if (ep.direction == UsbConstants.USB_DIR_IN) hasIn = true
                        else if (ep.direction == UsbConstants.USB_DIR_OUT) hasOut = true
                    }
                }
                if (hasIn && hasOut) return intf
            }
            return null
        }

        private fun resolveUsbVendor(device: UsbDevice): PhoneVendor {
            KNOWN_PHONE_VIDS[device.vendorId]?.takeIf { it != PhoneVendor.GENERIC }?.let { return it }
            val text = "${device.manufacturerName.orEmpty()} ${device.productName.orEmpty()}".lowercase(Locale.US)
            return when {
                text.contains("oppo") || text.contains("oneplus") || text.contains("realme") -> PhoneVendor.OPPO
                text.contains("vivo") || text.contains("iqoo") -> PhoneVendor.VIVO
                text.contains("xiaomi") || text.contains("redmi") || text.contains("poco") -> PhoneVendor.XIAOMI
                else -> PhoneVendor.GENERIC
            }
        }

        private fun readExact(input: BufferedInputStream, dst: ByteArray, offset: Int, len: Int): Boolean {
            var pos = 0
            while (pos < len) {
                val n = input.read(dst, offset + pos, len - pos)
                if (n <= 0) return false
                pos += n
            }
            return true
        }

        private fun readIntBE(b: ByteArray, off: Int): Int =
            ((b[off].toInt() and 0xFF) shl 24) or
                ((b[off + 1].toInt() and 0xFF) shl 16) or
                ((b[off + 2].toInt() and 0xFF) shl 8) or
                (b[off + 3].toInt() and 0xFF)

        private fun writeIntBE(value: Int, dst: ByteArray, off: Int) {
            dst[off] = ((value ushr 24) and 0xFF).toByte()
            dst[off + 1] = ((value ushr 16) and 0xFF).toByte()
            dst[off + 2] = ((value ushr 8) and 0xFF).toByte()
            dst[off + 3] = (value and 0xFF).toByte()
        }

        private fun truncateUtf8(text: String, maxBytes: Int): String {
            var s = text
            while (s.toByteArray(StandardCharsets.UTF_8).size > maxBytes && s.isNotEmpty()) {
                s = s.dropLast(1)
            }
            return s
        }
    }
}
