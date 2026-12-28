package com.lynkco.carlink.protocol

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import org.json.JSONObject
import java.security.SecureRandom
import java.util.UUID

/**
 * Pure Kotlin ICCOA BLE Discovery & GATT Server:
 * - Advertises ICCOA service UUID 0000FCFB with car info payload on 00000001
 * - Exposes UnionShare GATT service 2abcc850-9935-4f8a-ba84-123456789100
 *   - Client Info char:            2abcc850-9935-4f8a-ba84-123456789101 (Write)
 *   - Server Connection Info char: 2abcc850-9935-4f8a-ba84-123456789102 (Read / Notify)
 * - Ported from MiAuto: 30-second stop+start advertise watchdog (new serialByte so dismissed
 *   phone popups return & stalled CONNECTING recovers), 1500ms self-stop error suppression,
 *   non-placeholder persisted carId, and deferred ServerConnectionInfo push for dynamic
 *   P2P/SoftAP negotiation based on phone ClientInfo `expectConnectType`.
 */
class BleDiscoveryServer(
    private val context: Context,
    private val onLog: (String) -> Unit,
    private val onPinGenerated: (String) -> Unit,
    private val onPhoneBleConnected: (String, BleClientInfo) -> Boolean,
    private val wifiInfoProvider: (BleClientInfo) -> JSONObject,
    private val carNameProvider: () -> String = { "Lynk&Co 820A" },
    private val parallelCarWithProvider: () -> Boolean = { false },
    private val protocolCompat10Provider: () -> Boolean = { false },
    private val onWatchdogRefresh: () -> Unit = {},
    private val bleLinkKeyProvider: (phoneId: String) -> ByteArray? = { null },
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val random = SecureRandom()

    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var serialByte: Int = 1

    @Volatile
    var currentPin: String = generatePin()
        private set

    @Volatile
    var lastClientInfo: BleClientInfo = BleClientInfo()
        private set

    @Volatile
    var lastReconnectZeroPin: Boolean = false
        private set

    @Volatile
    var lastPhoneManufacturer: String = ""
        private set

    @Volatile
    var lastPhoneModel: String = ""
        private set

    val effectiveAuthPin: String
        get() = if (lastReconnectZeroPin) "000000" else currentPin

    @Volatile
    private var active = false

    @Volatile
    private var pausedForSession = false
    @Volatile
    private var isAdvertising = false
    @Volatile
    private var lastAdvertiseError = -1
    @Volatile
    private var lastStopAdvAtMs = 0L
    @Volatile
    private var lastGattError = ""
    private val pendingPushLock = Any()
    private var pendingServerInfoDevice: BluetoothDevice? = null
    private var pendingServerInfoFallback: Runnable? = null
    private var pendingPushGen: Int = 0
    private val cccdEnabled = java.util.Collections.synchronizedSet(HashSet<String>())
    private val activeEnvelopeSessions = java.util.concurrent.ConcurrentHashMap<String, BleBootstrapCrypto.BleEnvelopeSession>()

    private val watchdog = Runnable {
        if (!active || pausedForSession) return@Runnable
        onLog("BLE Watchdog: 30s stop+start refresh (new serial=${(serialByte + 1) and 0xFF}, keeping PIN)")
        // Keep currentPin stable during background refresh so user typing PIN on phone isn't invalidated
        onWatchdogRefresh()
        restartAdvertise(regeneratePin = false)
    }

    private var btReceiverRegistered = false
    private val btStateReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: android.content.Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val st = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            if (st == BluetoothAdapter.STATE_TURNING_OFF || st == BluetoothAdapter.STATE_OFF) {
                onLog("Bluetooth state=$st -> stopping BLE advertising & closing GATT server")
                stopAdvertiseInternal()
                closeGattServer("bluetooth off")
                return
            }
            if (st == BluetoothAdapter.STATE_ON && active && !pausedForSession) {
                onLog("Bluetooth turned ON -> recovering BLE GATT server & advertising")
                // The old BluetoothGattServer handle belongs to the previous Bluetooth process.
                // Always drop it and open a fresh GATT server against the new stack instance.
                closeGattServer("bluetooth on recovery")
                setupGattServer()
                restartAdvertise(regeneratePin = false)
            }
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            isAdvertising = true
            lastAdvertiseError = -1
            onLog("BLE Advertise started (UUID=0000FCFB, pin=$currentPin)")
        }

        override fun onStartFailure(errorCode: Int) {
            isAdvertising = false
            lastAdvertiseError = errorCode
            val sinceStop = android.os.SystemClock.elapsedRealtime() - lastStopAdvAtMs
            if (sinceStop in 0..SELF_STOP_ERROR_WINDOW_MS) {
                onLog("BLE Advertise benign callback code=$errorCode within ${sinceStop}ms of stopAdvertising (suppressed)")
                return
            }
            onLog("BLE Advertise failed code=$errorCode (expected on AVD without BLE hardware)")
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        active = true
        pausedForSession = false
        currentPin = generatePin()
        onLog("BLE start: active=true pin=$currentPin")
        onPinGenerated(currentPin)
        if (!btReceiverRegistered) {
            try {
                context.applicationContext.registerReceiver(
                    btStateReceiver,
                    android.content.IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                )
                btReceiverRegistered = true
            } catch (_: Throwable) {
            }
        }
        setupGattServer()
        startAdvertiseInternal()
        scheduleWatchdog()
        mainHandler.postDelayed({
            if (active && !pausedForSession && !isAdvertising) {
                onLog("BLE not advertising after start -> retry (adapter=${safeAdapterDesc()})")
                setupGattServer()
                startAdvertiseInternal()
            }
        }, 1200L)
    }

    fun pauseForActiveSession() {
        pausedForSession = true
        clearPendingServerInfoPush()
        mainHandler.removeCallbacks(watchdog)
        stopAdvertiseInternal()
        onLog("BLE paused for active session (advertising stopped, GATT server kept)")
    }

    fun resumeAfterSession() {
        pausedForSession = false
        onLog("BLE resume after session: active=$active")
        if (active) {
            restartAdvertise(regeneratePin = true)
        }
    }

    /**
     * Pushes a deferred ServerConnectionInfo GATT notification once dynamic transport
     * preparation (e.g. switching SoftAP <-> P2P for `expectConnectType`) completes.
     * Thread-safe against Binder/Main races via [pendingPushLock].
     */
    fun notifyPendingTransportReady() {
        val dev = synchronized(pendingPushLock) {
            val d = pendingServerInfoDevice ?: return
            pendingPushGen++
            pendingServerInfoFallback?.let { mainHandler.removeCallbacks(it) }
            pendingServerInfoFallback = null
            pendingServerInfoDevice = null
            d
        }
        mainHandler.post {
            pushServerConnectionInfo(dev, "deferred-transport-ready")
        }
    }

    private fun clearPendingServerInfoPush() {
        synchronized(pendingPushLock) {
            pendingPushGen++
            pendingServerInfoFallback?.let { mainHandler.removeCallbacks(it) }
            pendingServerInfoFallback = null
            pendingServerInfoDevice = null
        }
    }

    fun restartAdvertise(regeneratePin: Boolean = true) {
        if (regeneratePin) {
            currentPin = generatePin()
            onPinGenerated(currentPin)
        }
        onLog("BLE restartAdvertise: regeneratePin=$regeneratePin pin=$currentPin active=$active paused=$pausedForSession")
        serialByte = (serialByte + 1) and 0xFF
        stopAdvertiseInternal()
        mainHandler.postDelayed({
            if (active && !pausedForSession) {
                setupGattServer()
                startAdvertiseInternal()
                scheduleWatchdog()
            }
        }, 250L)
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        active = false
        onLog("BLE stop")
        clearPendingServerInfoPush()
        mainHandler.removeCallbacks(watchdog)
        stopAdvertiseInternal()
        if (btReceiverRegistered) {
            try {
                context.applicationContext.unregisterReceiver(btStateReceiver)
            } catch (_: Throwable) {
            }
            btReceiverRegistered = false
        }
        closeGattServer("stop")
    }

    @SuppressLint("MissingPermission")
    private fun setupGattServer() {
        if (gattServer != null) {
            onLog("BLE GATT already registered (server=${gattServer != null})")
            return
        }
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        if (bm == null) {
            lastGattError = "BluetoothManager unavailable"
            onLog("BLE GATT init failed: BluetoothManager unavailable")
            return
        }
        val adapter = try {
            bm.adapter
        } catch (t: Throwable) {
            lastGattError = "adapter access ${t.javaClass.simpleName}: ${t.message}"
            onLog("BLE GATT init failed: adapter access ${t.javaClass.simpleName}: ${t.message}")
            return
        }
        if (adapter == null) {
            lastGattError = "BluetoothAdapter null"
            onLog("BLE GATT init failed: BluetoothAdapter null")
            return
        }
        val enabled = try {
            adapter.isEnabled
        } catch (t: Throwable) {
            lastGattError = "isEnabled ${t.javaClass.simpleName}: ${t.message}"
            onLog("BLE GATT init failed: adapter.isEnabled ${t.javaClass.simpleName}: ${t.message}")
            return
        }
        if (!enabled) {
            lastGattError = "BluetoothAdapter disabled"
            onLog("BluetoothAdapter disabled (state=${try { adapter.state } catch (t: Throwable) { -1 }}); BLE GATT server in standby")
            return
        }
        try {
            val server = bm.openGattServer(context, gattCallback)
            if (server == null) {
                lastGattError = "openGattServer returned null"
                onLog("BLE GATT init failed: openGattServer returned null")
                return
            }
            val service = BluetoothGattService(SHARE_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)

            val clientInfoChar = BluetoothGattCharacteristic(
                CLIENT_INFO_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE,
            )
            val serverConnChar = BluetoothGattCharacteristic(
                SERVER_CONN_INFO_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ or
                    BluetoothGattCharacteristic.PROPERTY_NOTIFY or
                    BluetoothGattCharacteristic.PROPERTY_INDICATE,
                BluetoothGattCharacteristic.PERMISSION_READ,
            )
            serverConnChar.addDescriptor(
                BluetoothGattDescriptor(
                    CCCD_UUID,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
                )
            )
            // Keep exact characteristic order (9101 -> 9102) without inserting unused characteristics
            // in between: previously paired phones (e.g. vivo Jovi InCar) cache GATT attribute handles
            // and silently drop ServerConnectionInfo notifications if 9102's handle shifts.
            service.addCharacteristic(clientInfoChar)
            service.addCharacteristic(serverConnChar)
            val added = server.addService(service)
            gattServer = server
            lastGattError = if (added) "" else "addService returned false"
            onLog("BLE GATT UnionShare service registered (addService=$added)")
        } catch (t: Throwable) {
            lastGattError = "${t.javaClass.simpleName}: ${t.message}"
            onLog("BLE GATT init skipped: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun closeGattServer(reason: String) {
        val old = gattServer ?: return
        gattServer = null
        synchronized(writeCache) { writeCache.clear() }
        cccdEnabled.clear()
        activeEnvelopeSessions.clear()
        try {
            old.close()
            onLog("BLE GATT server closed ($reason)")
        } catch (t: Throwable) {
            onLog("BLE GATT close failed ($reason): ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private val carWithAdvertiseCallback = object : AdvertiseCallback() {
        override fun onStartFailure(errorCode: Int) {
            onLog("Parallel CarWith advertisement failed: $errorCode")
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAdvertiseInternal() {
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter? = try { bm?.adapter } catch (t: Throwable) {
            onLog("BLE advertiser adapter access failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        if (adapter == null) {
            onLog("BLE advertiser unavailable: adapter null")
            return
        }
        val adv = try {
            adapter.bluetoothLeAdvertiser
        } catch (t: Throwable) {
            onLog("BLE advertiser access failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        if (adv == null) {
            onLog("BluetoothLeAdvertiser unavailable (enabled=${try { adapter.isEnabled } catch (t: Throwable) { false }}, state=${try { adapter.state } catch (t: Throwable) { -1 }}, pin=$currentPin)")
            return
        }
        advertiser = adv
        startAdvertisement(adv, carWith = false, callback = advertiseCallback)
        if (parallelCarWithProvider() && !protocolCompat10Provider()) {
            startAdvertisement(adv, carWith = true, callback = carWithAdvertiseCallback)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAdvertisement(adv: BluetoothLeAdvertiser, carWith: Boolean, callback: AdvertiseCallback) {
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()

        // Exact ICCOA 16-byte 00000001 Service Data layout:
        // - Default (compat=false): ver=2.0 [0x02,0x00] (vivo ICCOA 2.0/3.0 dual-stream, untouched)
        // - Xiaomi/OPPO compat (compat=true): ver=1.5 [0x01,0x05] (ICCOA 1.5 with SoftAP support)
        val compat15 = protocolCompat10Provider()
        val verMajor: Byte = if (compat15 || carWith) 0x01 else 0x02
        val verMinor: Byte = when {
            carWith -> 0x06
            compat15 -> 0x05
            else -> 0x00
        }
        val macBytes = readRealBtMacBytes()
        val servicePayload = byteArrayOf(
            verMajor, verMinor,                 // 2.0 (vivo dual-stream default) or 1.5 (Xiaomi/OPPO compat)
            serialByte.toByte(),                // serial number (1B)
            macBytes[0], macBytes[1], macBytes[2], macBytes[3], macBytes[4], macBytes[5], // carId (6B)
            0x00, 0x01, 0x00, 0x01,             // modelId: vendor_id 0001 + product_id 0001 (4B)
            0x00, 0x00,                         // vendorData (2B)
            (-75).toByte(),                     // rssiThreshold (1B)
        )
        onLog("BLE Advertise ver=${if (carWith) "1.6" else if (compat15) "1.5" else "2.0"} carId=${macBytes.joinToString(":") { "%02X".format(it) }}")
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(ADV_SERVICE_UUID))
            .addServiceData(ParcelUuid(ADV_CAR_INFO_1_UUID), servicePayload)
            .build()

        // 00000002 ScanResponse: 16B for vivo 2.0 (untouched), 17B (16B + 0x00) for ICCOA 1.5 compat
        val carName = carNameProvider()
        val scanNameBytes = if (carWith) {
            val name = carName.toByteArray(Charsets.UTF_8)
            var end = minOf(name.size, 16)
            while (end < name.size && end > 0 && (name[end].toInt() and 0xC0) == 0x80) end--
            name.copyOfRange(0, end).copyOf(16)
        } else {
            carName.toByteArray(Charsets.UTF_8).copyOf(16).copyOf(if (compat15) 17 else 16)
        }
        val scanResponse = AdvertiseData.Builder()
            .addServiceData(ParcelUuid(ADV_CAR_INFO_2_UUID), scanNameBytes)
            .build()
        try {
            adv.startAdvertising(settings, data, scanResponse, callback)
        } catch (t: Throwable) {
            onLog("startAdvertising exception: ${t.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopAdvertiseInternal() {
        lastStopAdvAtMs = android.os.SystemClock.elapsedRealtime()
        try {
            advertiser?.stopAdvertising(advertiseCallback)
        } catch (t: Throwable) {
            onLog("BLE stopAdvertising exception: ${t.message}")
        }
        try {
            advertiser?.stopAdvertising(carWithAdvertiseCallback)
        } catch (error: RuntimeException) {
            onLog("BLE stop CarWith advertisement failed: ${error.message}")
        }
        isAdvertising = false
    }

    private fun scheduleWatchdog() {
        mainHandler.removeCallbacks(watchdog)
        mainHandler.postDelayed(watchdog, WATCHDOG_MS)
    }

    private val writeCache = HashMap<String, java.io.ByteArrayOutputStream>()

    private val gattCallback = object : BluetoothGattServerCallback() {
        @SuppressLint("MissingPermission")
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            onLog("BLE GATT onServiceAdded status=$status uuid=${service.uuid}")
        }

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            onLog("BLE GATT state change: dev=${device.address} status=$status newState=$newState")
            if (newState == android.bluetooth.BluetoothProfile.STATE_CONNECTED && active && !pausedForSession) {
                // Defer 60s BLE advertise refresh while a phone is actively handshaking/typing PIN
                // so the controller does not rotate its BLE RPA address mid-pairing.
                scheduleWatchdog()
            } else if (newState == android.bluetooth.BluetoothProfile.STATE_DISCONNECTED) {
                synchronized(writeCache) { writeCache.remove(device.address) }
                cccdEnabled.remove(device.address)
                activeEnvelopeSessions.remove(device.address)
                synchronized(pendingPushLock) {
                    if (pendingServerInfoDevice?.address == device.address) {
                        pendingPushGen++
                        pendingServerInfoFallback?.let { mainHandler.removeCallbacks(it) }
                        pendingServerInfoFallback = null
                        pendingServerInfoDevice = null
                    }
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            val enable = value != null && value.isNotEmpty() && (value[0].toInt() and 1) != 0
            if (enable) cccdEnabled.add(device.address) else cccdEnabled.remove(device.address)
            onLog("BLE GATT CCCD write from ${device.address}: uuid=${descriptor.uuid} enable=$enable value=${value?.joinToString("") { "%02x".format(it) }}")
            if (responseNeeded) {
                val ok = gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                onLog("BLE CCCD sendResponse ok=$ok")
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            onLog("BLE GATT MTU changed: dev=${device.address} mtu=$mtu")
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic,
        ) {
            onLog("BLE GATT read: dev=${device.address} uuid=${characteristic.uuid} offset=$offset")
            if (characteristic.uuid == SERVER_CONN_INFO_CHAR_UUID) {
                val switching = synchronized(pendingPushLock) { pendingServerInfoDevice?.address == device.address }
                if (switching) {
                    onLog("BLE GATT read ServerConnectionInfo while transport switch is in flight (will also push indication when ready)")
                }
                val payload = buildServerConnectionPayload(device.address)
                val slice = if (offset < payload.size) payload.copyOfRange(offset, payload.size) else ByteArray(0)
                val ok = gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
                onLog("BLE read ServerConnectionInfo offset=$offset slice=${slice.size}B/${payload.size}B sendResponse=$ok")
            } else {
                val ok = gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, ByteArray(0))
                onLog("BLE read unknown char sendResponse=$ok")
            }
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            onLog("BLE GATT write: dev=${device.address} uuid=${characteristic.uuid} prepared=$preparedWrite responseNeeded=$responseNeeded offset=$offset len=${value?.size ?: 0}")
            if (responseNeeded) {
                val ok = gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                onLog("BLE write sendResponse ok=$ok")
            }
            if (characteristic.uuid == CLIENT_INFO_CHAR_UUID && value != null) {
                if (preparedWrite) {
                    val total = synchronized(writeCache) {
                        val buf = writeCache.getOrPut(device.address) { java.io.ByteArrayOutputStream() }
                        if (offset == 0) buf.reset()
                        buf.write(value)
                        buf.size()
                    }
                    onLog("BLE ClientInfo chunk (+${value.size}B, offset=$offset, total=${total}B) from ${device.address}")
                } else {
                    handleCompleteClientInfo(device, value)
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            val full = synchronized(writeCache) { writeCache.remove(device.address)?.toByteArray() }
            if (execute && full != null) {
                handleCompleteClientInfo(device, full)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleCompleteClientInfo(device: BluetoothDevice, data: ByteArray) {
        val rawText = data.toString(Charsets.UTF_8)
        val text = if (BleBootstrapCrypto.isEncryptedEnvelope(rawText)) {
            val carIdLowerHex = BleBootstrapCrypto.formatCarIdLowerHex(readRealBtMacBytes())
            val peekedPhoneId = BleBootstrapCrypto.peekPhoneId(rawText)
            val storedKey = if (peekedPhoneId.isNotEmpty()) bleLinkKeyProvider(peekedPhoneId) else null
            when (
                val res = BleBootstrapCrypto.decryptClientInfo(
                    envelopeJson = rawText,
                    carIdLowerHex = carIdLowerHex,
                    pin = currentPin,
                    bleLinkKey = storedKey,
                )
            ) {
                is BleBootstrapCrypto.DecryptResult.Success -> {
                    activeEnvelopeSessions[device.address] = res.session
                    onLog("BLE ble-wrap-v1 decrypted ClientInfo (mode=${res.session.mode}, phoneId=${res.session.phoneId}, plainLen=${res.plainJson.length}B) from ${device.address}")
                    res.plainJson
                }
                is BleBootstrapCrypto.DecryptResult.NeedPin -> {
                    activeEnvelopeSessions.remove(device.address)
                    onLog("BLE ble-wrap-v1 history decrypt unavailable (${res.reason}) -> sending 'need pin' error envelope to ${device.address}")
                    pushRawServerInfoPayload(
                        device,
                        BleBootstrapCrypto.buildErrorEnvelope(1001, BleBootstrapCrypto.ERR_MSG_NEED_PIN).toByteArray(Charsets.UTF_8),
                        "ble-wrap-need-pin",
                    )
                    return
                }
                is BleBootstrapCrypto.DecryptResult.PinMismatch -> {
                    activeEnvelopeSessions.remove(device.address)
                    onLog("BLE ble-wrap-v1 pin decrypt mismatch (${res.reason}) -> sending 'pin mismatch' error envelope to ${device.address}")
                    pushRawServerInfoPayload(
                        device,
                        BleBootstrapCrypto.buildErrorEnvelope(1002, BleBootstrapCrypto.ERR_MSG_PIN_MISMATCH).toByteArray(Charsets.UTF_8),
                        "ble-wrap-pin-mismatch",
                    )
                    return
                }
                is BleBootstrapCrypto.DecryptResult.Invalid -> {
                    activeEnvelopeSessions.remove(device.address)
                    onLog("BLE ble-wrap-v1 invalid envelope (${res.reason}) -> ignoring ClientInfo from ${device.address}")
                    return
                }
            }
        } else {
            activeEnvelopeSessions.remove(device.address)
            rawText
        }
        val info = VendorCompatPolicy.parseBleClientInfo(text)
        lastClientInfo = info
        lastReconnectZeroPin = info.isReconnectZeroPin
        lastPhoneManufacturer = info.manufacturer
        lastPhoneModel = info.model
        onLog(
            "BLE ClientInfo complete (${data.size}B, vendor=${info.vendor.displayName}, mfg=${info.manufacturer}, " +
                "model=${info.model}, band=${info.band}, ch=${info.channel}, expectType=${info.expectConnectType}, " +
                "oppoPrefix=${info.requiresDirectIccoaSsidPrefix}, reconnectZero=$lastReconnectZeroPin, " +
                "effectivePin=$effectiveAuthPin) from ${device.address}: ${text.take(512)}",
        )
        if (active && !pausedForSession) {
            scheduleWatchdog()
        }
        // Arm pendingServerInfoDevice BEFORE calling onPhoneBleConnected so a synchronous or
        // fast-path onTransportReady -> notifyPendingTransportReady() callback can never miss it.
        val myGen = synchronized(pendingPushLock) {
            pendingServerInfoFallback?.let { mainHandler.removeCallbacks(it) }
            pendingServerInfoFallback = null
            pendingServerInfoDevice = device
            ++pendingPushGen
        }
        val transportReadyNow = onPhoneBleConnected(device.address, info)
        if (transportReadyNow) {
            val shouldPushImmediate = synchronized(pendingPushLock) {
                if (pendingPushGen == myGen && pendingServerInfoDevice === device) {
                    pendingPushGen++
                    pendingServerInfoFallback?.let { mainHandler.removeCallbacks(it) }
                    pendingServerInfoFallback = null
                    pendingServerInfoDevice = null
                    true
                } else {
                    false // already pushed by notifyPendingTransportReady()
                }
            }
            if (shouldPushImmediate) {
                pushServerConnectionInfo(device, "immediate")
            }
        } else {
            val fallback = Runnable {
                val dev = synchronized(pendingPushLock) {
                    if (pendingPushGen != myGen || pendingServerInfoDevice !== device) return@Runnable
                    pendingPushGen++
                    pendingServerInfoFallback = null
                    pendingServerInfoDevice = null
                    device
                }
                onLog("BLE deferred ServerConnectionInfo wait timeout (4.5s) -> pushing best available transport info")
                pushServerConnectionInfo(dev, "fallback-timeout")
            }
            val stillPending = synchronized(pendingPushLock) {
                if (pendingPushGen == myGen && pendingServerInfoDevice === device) {
                    pendingServerInfoFallback = fallback
                    true
                } else {
                    false // notifyPendingTransportReady() already fired while prepareForClientRequest ran
                }
            }
            if (stillPending) {
                onLog("BLE holding ServerConnectionInfo until negotiated transport (expectType=${info.expectConnectType}) is ready")
                mainHandler.postDelayed(fallback, DEFERRED_SERVER_INFO_TIMEOUT_MS)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun pushServerConnectionInfo(device: BluetoothDevice, reason: String) {
        val payload = buildServerConnectionPayload(device.address)
        pushRawServerInfoPayload(device, payload, reason)
    }

    @SuppressLint("MissingPermission")
    private fun pushRawServerInfoPayload(device: BluetoothDevice, payload: ByteArray, reason: String) {
        val server = gattServer
        if (server == null) {
            onLog("BLE notify skipped ($reason): gattServer is null")
            return
        }
        val char = server.getService(SHARE_SERVICE_UUID)?.getCharacteristic(SERVER_CONN_INFO_CHAR_UUID)
        if (char == null) {
            onLog("BLE notify skipped ($reason): ServerConnectionInfo characteristic missing")
            return
        }
        char.value = payload
        val ok = server.notifyCharacteristicChanged(device, char, true)
        val cccd = device.address in cccdEnabled
        onLog("BLE pushed ServerConnectionInfo [$reason] (${payload.size}B, ok=$ok, cccdEnabled=$cccd, props=0x${Integer.toHexString(char.properties)}) -> ${device.address}")
    }

    fun diagnosticSnapshot(): String = buildString {
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        appendLine("active=$active pausedForSession=$pausedForSession isAdvertising=$isAdvertising")
        appendLine("gattRegistered=${gattServer != null} lastGattError='$lastGattError'")
        appendLine("adapter=${if (adapter == null) "null" else "enabled=${adapter.isEnabled} state=${adapter.state} name=${adapter.name}"}")
        appendLine("advertiserAvailable=${try { adapter?.bluetoothLeAdvertiser != null } catch (_: Throwable) { false }} lastAdvertiseError=$lastAdvertiseError")
        appendLine("serialByte=$serialByte currentPin=$currentPin effectivePin=$effectiveAuthPin reconnectZeroPin=$lastReconnectZeroPin")
        appendLine("lastPhoneManufacturer=$lastPhoneManufacturer lastPhoneModel=$lastPhoneModel")
        appendLine("cccdEnabled=$cccdEnabled pendingWriteChunks=${synchronized(writeCache) { writeCache.keys.toList() }}")
    }

    private fun safeAdapterDesc(): String {
        return try {
            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val a = bm?.adapter
            if (a == null) "null" else "enabled=${a.isEnabled} state=${a.state} name=${a.name}"
        } catch (t: Throwable) {
            "err:${t.javaClass.simpleName}:${t.message}"
        }
    }

    private fun buildServerConnectionPayload(deviceAddress: String? = null): ByteArray {
        val json = wifiInfoProvider(lastClientInfo)
        val plain = json.toString()
        val session = deviceAddress?.let { activeEnvelopeSessions[it] }
        if (session != null) {
            val carIdLowerHex = BleBootstrapCrypto.formatCarIdLowerHex(readRealBtMacBytes())
            val wrapped = BleBootstrapCrypto.encryptServerInfo(plain, carIdLowerHex, session)
            onLog("ServerConnectionInfo JSON (ble-wrap-v1 mode=${session.mode}): $plain")
            return wrapped.toByteArray(Charsets.UTF_8)
        }
        onLog("ServerConnectionInfo JSON: $plain")
        return plain.toByteArray(Charsets.UTF_8)
    }

    private fun readRealBtMacBytes(): ByteArray = CarIdentityPolicy.resolveCarIdBytes(context)

    private fun generatePin(): String = "%06d".format(random.nextInt(1_000_000))

    companion object {
        private const val WATCHDOG_MS = 180_000L
        private const val SELF_STOP_ERROR_WINDOW_MS = 1_500L
        private const val DEFERRED_SERVER_INFO_TIMEOUT_MS = 4_500L
        val ADV_SERVICE_UUID: UUID = UUID.fromString("0000FCFB-0000-1000-8000-00805F9B34FB")
        val ADV_CAR_INFO_1_UUID: UUID = UUID.fromString("00000001-0000-1000-8000-00805F9B34FB")
        val ADV_CAR_INFO_2_UUID: UUID = UUID.fromString("00000002-0000-1000-8000-00805F9B34FB")
        val SHARE_SERVICE_UUID: UUID = UUID.fromString("2abcc850-9935-4f8a-ba84-123456789100")
        val CLIENT_INFO_CHAR_UUID: UUID = UUID.fromString("2abcc850-9935-4f8a-ba84-123456789101")
        val SERVER_CONN_INFO_CHAR_UUID: UUID = UUID.fromString("2abcc850-9935-4f8a-ba84-123456789102")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")
    }
}
