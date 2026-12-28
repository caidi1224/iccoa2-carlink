package com.lynkco.carlink.protocol

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure Kotlin WFD / RTSP + RTP H.264/MPEG-TS + Android MediaCodec hardware sink.
 *
 * Two independent instances can run simultaneously:
 * - Primary channel   (channelId=1): RTSP 7236 / RTP 15550 -> Center display SurfaceView
 * - Secondary channel (channelId=2): RTSP 7246 / RTP 15560 -> Lynk&Co 820A Cluster map SurfaceView
 */
class WfdStreamSink(
    val channelId: Int,
    val rtspPort: Int,
    val rtpPort: Int,
    private val displayDpi: Int = 240,
    private val displayDpiProvider: () -> Int = { displayDpi },
    private val fusionSupportedProvider: () -> Boolean = { true },
    private val useTcpRtpProvider: () -> Boolean = { false },
    private val lowBandwidthClusterProvider: () -> Boolean = { false },
    private val primaryFpsProvider: () -> Int = { 60 },
    private val onLog: (String) -> Unit,
    private val onStreamState: (Boolean) -> Unit,
    private val onVideoSizeChanged: (Int, Int) -> Unit = { _, _ -> },
    private val onAudioFrame: (ByteArray) -> Unit = {},
    private val onFirstFrameRendered: () -> Unit = {},
) {
    private data class QueuedVideoFrame(
        val data: ByteArray,
        val isIdr: Boolean,
        val isConfigOnly: Boolean = false,
    )

    private val running = AtomicBoolean(false)
    private val rtspConnecting = AtomicBoolean(false)
    @Volatile
    private var activeRtspSocket: Socket? = null
    private var rtpSocket: DatagramSocket? = null
    private var tcpRtpServerSocket: ServerSocket? = null
    private var tcpRtpSocket: Socket? = null
    private var rtpThread: Thread? = null
    private var tcpRtpThread: Thread? = null
    private var decoderThread: Thread? = null

    private val decodeQueue = LinkedBlockingQueue<QueuedVideoFrame>(
        VideoFeedQueuePolicy.capacityFor(primaryFpsProvider()),
    )

    @Volatile
    private var surface: Surface? = null

    @Volatile
    private var width: Int = 1920

    @Volatile
    private var height: Int = 1080

    private var codec: MediaCodec? = null
    private val codecLock = Any()
    private val surfaceEpoch = AtomicInteger(0)
    private val outputBufferInfo = MediaCodec.BufferInfo()
    private val frameReleasePacer = FrameReleasePacer(60f)
    private val keyframeRepairTracker = KeyframeRepairTracker()
    @Volatile
    private var lastIdrFedMs: Long = 0L
    @Volatile
    private var outputDroppedCount: Long = 0L

    private val rtspWriteLock = Any()
    @Volatile
    private var rtspWriter: BufferedWriter? = null
    @Volatile
    private var rtspSessionId: String = ""
    @Volatile
    private var rtspPresentationUrl: String = "rtsp://localhost/wfd1.0"
    private val rtspClientCseq = AtomicInteger(1)

    private var videoPid: Int = 0x1011
    private var videoPidLocked: Boolean = false
    private var audioPid: Int = 0x1100
    private var audioPidLocked: Boolean = false
    private var audioStreamId: Int = 0
    @Volatile
    private var videoMimeType: String = MediaFormat.MIMETYPE_VIDEO_AVC
    @Volatile
    private var cachedSps: ByteArray? = null
    @Volatile
    private var cachedPps: ByteArray? = null
    @Volatile
    private var cachedSpsPps: ByteArray? = null

    private var lastRtpSeq: Int = -1
    private var lastVideoCc: Int = -1
    private var lastAudioCc: Int = -1
    private var streamStarted: Boolean = false
    private var pesHeaderRemaining: Int = 0
    private var audioPesHeaderRemaining: Int = 0
    @Volatile
    var lastMediaActivityMs: Long = 0L
        private set
    private var lastVideoPacketMs: Long = 0L
    @Volatile
    private var waitingForIdr: Boolean = true
    @Volatile
    private var waitingForIdrSinceMs: Long = 0L
    @Volatile
    private var lastIdrRequestTime: Long = 0L
    private var lastCodecInitAttemptTime: Long = 0L
    private var lastCcLossLogTime: Long = 0L
    private var pFramesSkippedWaitingForIdr: Int = 0
    private var framesRendered: Long = 0L

    private val pesFrameBuf = ByteArrayOutputStream(256 * 1024)
    private val audioPesBuf = ByteArrayOutputStream(32 * 1024)
    private var framesDecoded = 0L
    private var audioFramesDemuxed = 0L

    fun start() {
        if (!running.compareAndSet(false, true)) return
        decoderThread = Thread({ runDecoderLoop() }, "WfdDec-$channelId").apply { start() }
        rtpThread = Thread({ runRtpReceiver() }, "WfdRtp-$channelId-$rtpPort").apply { start() }
        tcpRtpThread = Thread({ runTcpRtpServer() }, "WfdTcpRtpSrv-$channelId-$rtpPort").apply { start() }
        onLog("WFD Sink[ch=$channelId] RTP(UDP+TCP):$rtpPort ready (waiting for phone RTSP:$rtspPort)")
    }

    fun isRtspConnected(): Boolean =
        rtspWriter != null && rtspSessionId.isNotEmpty() && activeRtspSocket?.isClosed == false

    /** Gracefully sends RTSP TEARDOWN (when connected) and closes the RTSP/TCP-RTP peer. */
    fun teardownAndReset() {
        val session = rtspSessionId
        val url = rtspPresentationUrl
        val writer = rtspWriter
        if (writer != null && session.isNotEmpty()) {
            val req = buildString {
                append("TEARDOWN $url RTSP/1.0\r\n")
                append("CSeq: ${rtspClientCseq.getAndIncrement()}\r\n")
                append("Session: $session\r\n\r\n")
            }
            Thread({
                try {
                    writeRtspLocked(writer, req)
                    onLog("RTSP[ch=$channelId] TX TEARDOWN -> $url (Session=$session)")
                } catch (_: Throwable) {
                } finally {
                    resetSession()
                }
            }, "WfdTeardown-$channelId").start()
        } else {
            resetSession()
        }
    }

    /** Force-closes any stale RTSP / TCP-RTP peer socket from a previous session while keeping listeners alive. */
    fun resetSession() {
        onLog("WFD Sink[ch=$channelId] resetSession (closing previous RTSP/TCP-RTP peer, clearing decoder queue)")
        try { activeRtspSocket?.close() } catch (_: Throwable) {}
        activeRtspSocket = null
        try { tcpRtpSocket?.close() } catch (_: Throwable) {}
        tcpRtpSocket = null
        synchronized(rtspWriteLock) {
            rtspWriter = null
            rtspSessionId = ""
            rtspPresentationUrl = "rtsp://localhost/wfd1.0"
            rtspClientCseq.set(1)
        }
        cachedSps = null
        cachedPps = null
        cachedSpsPps = null
        decodeQueue.clear()
        synchronized(codecLock) {
            frameReleasePacer.reset()
            keyframeRepairTracker.reset()
            lastIdrFedMs = 0L
            outputDroppedCount = 0L
        }
        synchronized(pesFrameBuf) {
            videoPidLocked = false
            audioPidLocked = false
            audioStreamId = 0
            lastRtpSeq = -1
            lastVideoCc = -1
            lastAudioCc = -1
            streamStarted = false
            pesHeaderRemaining = 0
            audioPesHeaderRemaining = 0
            lastVideoPacketMs = 0L
            lastMediaActivityMs = 0L
            waitingForIdr = true
            waitingForIdrSinceMs = 0L
            pFramesSkippedWaitingForIdr = 0
            pesFrameBuf.reset()
            audioPesBuf.reset()
        }
    }

    /** Connects as WFD Sink RTSP client to phone's NATIVE_LISTEN port (7236, 7237, or 7246). */
    fun connectToPhoneRtsp(phoneIp: String, forceReconnect: Boolean = false, portOverride: Int = rtspPort) {
        val targetPort = if (portOverride > 0) portOverride else rtspPort
        if (!running.get()) start()
        if (forceReconnect) {
            resetSession()
            rtspConnecting.set(false)
        } else if (isRtspConnected()) {
            onLog("WFD Sink[ch=$channelId] RTSP already connected -> requesting IDR")
            requestIdrFrame()
            return
        }
        if (!rtspConnecting.compareAndSet(false, true)) {
            onLog("WFD Sink[ch=$channelId] RTSP connect already in progress -> skipping duplicate")
            return
        }
        Thread({
            try {
                var attempts = 0
                while (running.get() && attempts < 10) {
                    attempts++
                    try {
                        onLog("WFD Sink[ch=$channelId] connecting RTSP -> $phoneIp:$targetPort (try #$attempts)")
                        val sock = Socket()
                        sock.connect(InetSocketAddress(phoneIp, targetPort), 3000)
                        sock.tcpNoDelay = true
                        rtspConnecting.set(false)
                        handleRtspClient(sock)
                        return@Thread
                    } catch (t: Throwable) {
                        if (attempts == 1 || attempts == 10) {
                            onLog("WFD Sink[ch=$channelId] RTSP connect #$attempts ($phoneIp:$targetPort): ${t.message}")
                        }
                        try { Thread.sleep(600L) } catch (_: InterruptedException) { return@Thread }
                    }
                }
            } finally {
                rtspConnecting.set(false)
            }
        }, "WfdRtspClient-$channelId-$targetPort").start()
    }

    fun attachSurface(newSurface: Surface?, w: Int, h: Int) {
        surfaceEpoch.incrementAndGet()
        var shouldRequestIdr = false
        synchronized(codecLock) {
            val isSameValidSurface = (surface == newSurface && newSurface != null && newSurface.isValid && codec != null)
            onLog(
                "WFD Sink[ch=$channelId] attachSurface: newValid=${newSurface?.isValid} ${w}x$h " +
                    "sameValid=$isSameValidSurface old=${surface != null} codec=${codec != null} running=${running.get()}",
            )
            surface = newSurface
            if (w > 0 && h > 0) {
                width = w
                height = h
            }
            if (isSameValidSurface) {
                return
            }
            decodeQueue.clear()
            releaseCodecLocked()
            // Never replay a stale cached IDR into a newly created codec (referencing an old GOP
            // causes severe garbled frames until the next live IDR arrives). Always wait for a fresh IDR.
            waitingForIdr = true
            waitingForIdrSinceMs = System.currentTimeMillis()
            pFramesSkippedWaitingForIdr = 0
            if (newSurface != null && newSurface.isValid && running.get()) {
                initCodecLocked(newSurface, width, height)
                shouldRequestIdr = true
            }
        }
        if (shouldRequestIdr) {
            requestIdrFrame()
        }
    }

    fun requestIdrFrameThrottled() {
        val now = System.currentTimeMillis()
        if (now - lastIdrRequestTime > 300L) {
            lastIdrRequestTime = now
            requestIdrFrame()
        }
    }

    fun requestIdrFrame() {
        val w = rtspWriter ?: return
        val sid = rtspSessionId
        if (sid.isEmpty()) return
        val url = rtspPresentationUrl.ifEmpty { "rtsp://localhost/wfd1.0" }
        Thread({
            try {
                val body = "wfd_idr_request\r\n"
                val cseq = rtspClientCseq.getAndIncrement()
                val req = buildString {
                    append("SET_PARAMETER $url RTSP/1.0\r\n")
                    append("CSeq: $cseq\r\n")
                    append("Session: $sid\r\n")
                    append("Content-Type: text/parameters\r\n")
                    append("Content-Length: ${body.length}\r\n\r\n")
                    append(body)
                }
                writeRtspLocked(w, req)
                onLog("RTSP[ch=$channelId] TX wfd_idr_request -> $url (CSeq=$cseq, Session=$sid)")
            } catch (_: Throwable) {
            }
        }, "WfdIdr-$channelId").start()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        surfaceEpoch.incrementAndGet()
        try { activeRtspSocket?.close() } catch (_: Throwable) {}
        activeRtspSocket = null
        synchronized(rtspWriteLock) {
            rtspWriter = null
            rtspSessionId = ""
        }
        try { rtpSocket?.close() } catch (_: Throwable) {}
        try { tcpRtpSocket?.close() } catch (_: Throwable) {}
        try { tcpRtpServerSocket?.close() } catch (_: Throwable) {}
        decoderThread?.interrupt()
        decodeQueue.clear()
        synchronized(codecLock) {
            releaseCodecLocked()
        }
        onStreamState(false)
        onLog("WFD Sink[ch=$channelId] stopped")
    }

    private fun writeRtspLocked(writer: BufferedWriter, message: String) {
        synchronized(rtspWriteLock) {
            writer.write(message)
            writer.flush()
        }
    }

    private fun handleRtspClient(socket: Socket) {
        activeRtspSocket = socket
        val peerIp = socket.inetAddress.hostAddress ?: "192.168.49.200"
        onLog("WFD Sink[ch=$channelId] RTSP peer connected: $peerIp")
        var presentationUrl = "rtsp://$peerIp/wfd1.0/streamid=0"
        rtspPresentationUrl = presentationUrl
        var sessionId = ""
        rtspClientCseq.set(1)
        var m2Sent = false
        var playSent = false
        try {
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream()))
            synchronized(rtspWriteLock) {
                rtspWriter = writer
            }
            while (running.get() && !socket.isClosed) {
                val reqLine = reader.readLine() ?: break
                lastMediaActivityMs = System.currentTimeMillis()
                if (reqLine.isBlank()) continue
                val headers = HashMap<String, String>()
                var line = reader.readLine()
                while (!line.isNullOrEmpty()) {
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                    }
                    line = reader.readLine()
                }
                val contentLen = headers["content-length"]?.toIntOrNull() ?: 0
                val bodyChars = CharArray(contentLen.coerceAtLeast(0))
                if (contentLen > 0) {
                    var read = 0
                    while (read < contentLen) {
                        val n = reader.read(bodyChars, read, contentLen - read)
                        if (n <= 0) break
                        read += n
                    }
                }
                val body = String(bodyChars)
                onLog("RTSP[ch=$channelId] RX: $reqLine | body=${body.replace("\r\n", "; ").take(512)}")

                // Response from phone to our M2/M6/M7/IDR requests
                if (reqLine.startsWith("RTSP/1.0")) {
                    if (!playSent) {
                        headers["session"]?.substringBefore(';')?.trim()?.takeIf { it.isNotEmpty() }?.let {
                            sessionId = it
                            rtspSessionId = it
                            playSent = true
                            val transport = headers["transport"].orEmpty()
                            if (transport.isNotEmpty()) {
                                onLog("RTSP[ch=$channelId] M6 Transport=$transport")
                            }
                            val playReq = buildString {
                                append("PLAY $presentationUrl RTSP/1.0\r\n")
                                append("CSeq: ${rtspClientCseq.getAndIncrement()}\r\n")
                                append("Session: $sessionId\r\n\r\n")
                            }
                            writeRtspLocked(writer, playReq)
                            onLog("RTSP[ch=$channelId] TX M7 PLAY (Session=$sessionId)")
                            onStreamState(true)
                        }
                    }
                    continue
                }

                // Extract wfd_presentation_URL from M4 SET_PARAMETER
                for (bLine in body.split("\r\n", "\n")) {
                    if (bLine.startsWith("wfd_presentation_URL:")) {
                        val url = bLine.substringAfter(':').trim().substringBefore(' ').trim()
                        if (url.startsWith("rtsp://")) {
                            presentationUrl = url
                            rtspPresentationUrl = url
                        }
                    }
                }

                val cseq = headers["cseq"] ?: "1"
                val resp = buildRtspResponse(reqLine, cseq, body)
                writeRtspLocked(writer, resp)

                // M2: after replying to M1 OPTIONS, send our OPTIONS to phone
                if (reqLine.startsWith("OPTIONS") && !m2Sent) {
                    m2Sent = true
                    val m2 = buildString {
                        append("OPTIONS * RTSP/1.0\r\n")
                        append("CSeq: ${rtspClientCseq.getAndIncrement()}\r\n")
                        append("Require: org.wfa.wfd1.0\r\n\r\n")
                    }
                    writeRtspLocked(writer, m2)
                    onLog("RTSP[ch=$channelId] TX M2 OPTIONS")
                }

                // M5 -> M6: phone sent wfd_trigger_method: SETUP -> we send SETUP!
                if (reqLine.startsWith("SET_PARAMETER") && body.contains("wfd_trigger_method") && body.contains("SETUP")) {
                    val proto = if (useTcpRtpProvider()) "TCP" else "UDP"
                    val m6 = buildString {
                        append("SETUP $presentationUrl RTSP/1.0\r\n")
                        append("CSeq: ${rtspClientCseq.getAndIncrement()}\r\n")
                        append("Transport: RTP/AVP/$proto;unicast;client_port=$rtpPort\r\n\r\n")
                    }
                    writeRtspLocked(writer, m6)
                    onLog("RTSP[ch=$channelId] TX M6 SETUP -> $presentationUrl (proto=$proto, rtpPort=$rtpPort)")
                }

                if (reqLine.startsWith("TEARDOWN")) {
                    onStreamState(false)
                    break
                }
            }
        } catch (t: Throwable) {
            onLog("RTSP[ch=$channelId] loop ended: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            val isCurrent = (activeRtspSocket === socket)
            if (isCurrent) {
                activeRtspSocket = null
                synchronized(rtspWriteLock) {
                    rtspWriter = null
                    rtspSessionId = ""
                }
                try { tcpRtpSocket?.close() } catch (_: Throwable) {}
                tcpRtpSocket = null
            }
            try { socket.close() } catch (_: Throwable) {}
            if (isCurrent) {
                onStreamState(false)
            }
        }
    }

    /** Standard WFD M1..M7 RTSP responder advertising our RTP port and H.264 capability. */
    fun buildRtspResponse(requestLine: String, cseq: String, body: String): String {
        val method = requestLine.substringBefore(' ').trim().uppercase()
        return when (method) {
            "OPTIONS" -> buildString {
                append("RTSP/1.0 200 OK\r\n")
                append("CSeq: $cseq\r\n")
                append("Public: org.wfa.wfd1.0, GET_PARAMETER, SET_PARAMETER, SETUP, PLAY, PAUSE, TEARDOWN\r\n\r\n")
            }
            "GET_PARAMETER" -> {
                val respBody = buildString {
                    if (body.contains("wfd_video_formats")) {
                        // Native=07, H.264 High/Main; CEA mask includes 1080p60 (bit 8 = 0x100) when 60fps enabled
                        // alongside 1080p30 (0x80) and 720p30 (0x20) — compatible with both CarWith 4.0.25 & vivo
                        val ceaMask = if (primaryFpsProvider() >= 60) "000001A0" else "000000A0"
                        append("wfd_video_formats: 07 00 02 04 $ceaMask 00000000 00000000 00 0000 0000 00 none none\r\n")
                    }
                    if (body.contains("wfd2_video_formats")) {
                        append(buildWfd2VideoFormatsLine(primaryFpsProvider(), isHevcHardwareSupported()))
                        append("\r\n")
                    }
                    if (body.contains("wfd_audio_codecs")) {
                        append("wfd_audio_codecs: LPCM 00000003 00\r\n")
                    }
                    if (body.contains("wfd_client_rtp_ports")) {
                        val proto = if (useTcpRtpProvider()) "TCP" else "UDP"
                        append("wfd_client_rtp_ports: RTP/AVP/$proto;unicast $rtpPort 0 mode=play\r\n")
                    }
                    if (body.contains("wfd_uibc_capability")) {
                        append("wfd_uibc_capability: input_category_list=GENERIC;generic_cap_list=Keyboard, Mouse, SingleTouch, MultiTouch;hidc_cap_list=none;port=${IccoaProto.Ports.UIBC}\r\n")
                    }
                    if (body.contains("wfd_standby_resume_capability")) {
                        append("wfd_standby_resume_capability: supported\r\n")
                    }
                    val includeFusion = fusionSupportedProvider() ||
                        body.contains("wfd_car_display_mode") ||
                        body.contains("iccoa_support_fusion")
                    if (includeFusion || channelId == 1) {
                        val isClusterLowBw = channelId == 2 && lowBandwidthClusterProvider()
                        val dispW = if (isClusterLowBw) 1280 else width.coerceIn(640, 2560)
                        val dispH = if (isClusterLowBw) 480 else height.coerceIn(480, 1600)
                        // Cluster uses lightweight 1280x480 (~30% of 1080p pixels), so honor user's 60/30 FPS
                        // setting on ch=2 as well to keep high-speed 3D navigation smooth.
                        val dispFps = primaryFpsProvider().coerceIn(30, 60)
                        append("wfd_car_display_mode: mode=0;display=$dispW:$dispH;dpi=${displayDpiProvider()};fps=$dispFps\r\n")
                    }
                    if (includeFusion) {
                        append("iccoa_support_fusion: supported\r\n")
                    }
                }
                buildString {
                    append("RTSP/1.0 200 OK\r\n")
                    append("CSeq: $cseq\r\n")
                    append("Content-Type: text/parameters\r\n")
                    append("Content-Length: ${respBody.toByteArray(Charsets.UTF_8).size}\r\n\r\n")
                    append(respBody)
                }
            }
            "SETUP" -> buildString {
                append("RTSP/1.0 200 OK\r\n")
                append("CSeq: $cseq\r\n")
                append("Session: LYNKCO$channelId;timeout=60\r\n")
                append("Transport: RTP/AVP/UDP;unicast;client_port=$rtpPort;server_port=$rtpPort\r\n\r\n")
            }
            else -> buildString {
                append("RTSP/1.0 200 OK\r\n")
                append("CSeq: $cseq\r\n\r\n")
            }
        }
    }

    private fun runRtpReceiver() {
        try {
            val sock = DatagramSocket(null).apply {
                reuseAddress = true
                receiveBufferSize = 4 * 1024 * 1024
                soTimeout = 45
                bind(InetSocketAddress(rtpPort))
            }
            rtpSocket = sock
            val buf = ByteArray(65535)
            val pkt = DatagramPacket(buf, buf.size)
            var pktCount = 0L
            while (running.get()) {
                try {
                    pkt.length = buf.size
                    sock.receive(pkt)
                } catch (_: java.net.SocketTimeoutException) {
                    checkAndFlushIdlePesFrame()
                    continue
                }
                val len = pkt.length
                if (len <= 12) continue
                pktCount++
                processRtpPacket(buf, len, pktCount, "UDP")
            }
        } catch (t: Throwable) {
            if (running.get()) onLog("WFD Sink[ch=$channelId] RTP err: ${t.message}")
        }
    }

    private fun runTcpRtpServer() {
        try {
            val srv = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(rtpPort))
            }
            tcpRtpServerSocket = srv
            while (running.get() && !srv.isClosed) {
                val sock = try {
                    srv.accept()
                } catch (_: Throwable) {
                    if (!running.get()) break
                    continue
                }
                try { tcpRtpSocket?.close() } catch (_: Throwable) {}
                tcpRtpSocket = sock
                sock.receiveBufferSize = 2 * 1024 * 1024
                sock.tcpNoDelay = true
                sock.soTimeout = 45
                onLog("WFD Sink[ch=$channelId] TCP-RTP peer accepted: ${sock.inetAddress.hostAddress}:${sock.port}")
                try {
                    val bis = java.io.BufferedInputStream(sock.getInputStream(), 65536)
                    val lenHdr = ByteArray(2)
                    val buf = ByteArray(65535)
                    var pktCount = 0L
                    while (running.get() && !sock.isClosed) {
                        val len = readTcpRtpFrame(
                            input = bis,
                            lenHdr = lenHdr,
                            buf = buf,
                            isRunning = { running.get() && !sock.isClosed },
                            onIdleTimeout = { checkAndFlushIdlePesFrame() },
                        )
                        if (len == 0) break
                        if (len < 0) {
                            onLog("WFD Sink[ch=$channelId] TCP-RTP invalid frame header (${"%02X %02X".format(lenHdr[0], lenHdr[1])})")
                            break
                        }
                        if (len <= 12) continue
                        pktCount++
                        processRtpPacket(buf, len, pktCount, "TCP")
                    }
                } catch (t: Throwable) {
                    if (running.get()) onLog("WFD Sink[ch=$channelId] TCP-RTP peer closed: ${t.javaClass.simpleName}: ${t.message}")
                } finally {
                    try { sock.close() } catch (_: Throwable) {}
                    if (tcpRtpSocket === sock) tcpRtpSocket = null
                }
            }
        } catch (t: Throwable) {
            if (running.get()) onLog("WFD Sink[ch=$channelId] TCP-RTP server err: ${t.message}")
        } finally {
            try { tcpRtpServerSocket?.close() } catch (_: Throwable) {}
            tcpRtpServerSocket = null
        }
    }

    internal data class RtpHeaderInfo(
        val payloadType: Int,
        val marker: Boolean,
        val sequenceNumber: Int,
        val payloadOffset: Int,
        val payloadLength: Int,
    )

    internal fun parseRtpHeader(buf: ByteArray, len: Int): RtpHeaderInfo? {
        if (len <= 12) return null
        val b0 = buf[0].toInt() and 0xFF
        val version = (b0 ushr 6) and 0x03
        if (version != 2) return null
        val hasPadding = (b0 and 0x20) != 0
        val hasExtension = (b0 and 0x10) != 0
        val csrcCount = b0 and 0x0F
        val b1 = buf[1].toInt() and 0xFF
        val marker = (b1 and 0x80) != 0
        val payloadType = b1 and 0x7F
        val seq = ((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)

        var headerLen = 12 + csrcCount * 4
        if (headerLen > len) return null
        if (hasExtension) {
            if (headerLen + 4 > len) return null
            val extWords = ((buf[headerLen + 2].toInt() and 0xFF) shl 8) or (buf[headerLen + 3].toInt() and 0xFF)
            headerLen += 4 + extWords * 4
            if (headerLen > len) return null
        }
        var payloadEnd = len
        if (hasPadding) {
            val padLen = buf[len - 1].toInt() and 0xFF
            if (padLen in 1..(payloadEnd - headerLen)) {
                payloadEnd -= padLen
            } else {
                return null
            }
        }
        val payloadLen = payloadEnd - headerLen
        if (payloadLen <= 0) return null
        return RtpHeaderInfo(payloadType, marker, seq, headerLen, payloadLen)
    }

    internal fun isWaitingForIdr(): Boolean = waitingForIdr

    internal fun processRtpPacket(buf: ByteArray, len: Int, pktCount: Long, mode: String) {
        val rtp = parseRtpHeader(buf, len)
        if (rtp == null) {
            if (pktCount == 1L) {
                val head = buf.take(minOf(16, len)).joinToString(" ") { "%02X".format(it) }
                onLog("WFD Sink[ch=$channelId] RTP($mode) non-RTP pkt #1 (len=$len, head=[$head])")
            }
            return
        }
        lastMediaActivityMs = System.currentTimeMillis()
        if (pktCount == 1L || pktCount % 300L == 0L) {
            onLog("WFD Sink[ch=$channelId] RTP($mode) rx #$pktCount (len=$len, pt=${rtp.payloadType}, seq=${rtp.sequenceNumber})")
        }

        // Detect UDP out-of-order / duplicate packets. For MPEG-TS (pt=33), video loss is
        // tracked accurately by videoPid's TS Continuity Counter (avoids false positives when
        // the phone shares RTP seq across channels or non-video packets).
        if (mode == "UDP") {
            synchronized(pesFrameBuf) {
                if (lastRtpSeq >= 0) {
                    val delta = (rtp.sequenceNumber - lastRtpSeq).toShort().toInt()
                    if (delta <= 0 && delta > -1000) {
                        // Duplicate or late out-of-order UDP packet: drop to avoid corrupting PES assembly
                        return
                    }
                    if (rtp.payloadType != 33 && delta > 1 && delta < 1000) {
                        handleVideoDiscontinuityLocked("RTP seq gap (${lastRtpSeq} -> ${rtp.sequenceNumber})")
                    }
                }
                lastRtpSeq = rtp.sequenceNumber
            }
        }

        if (rtp.payloadType == 33) {
            extractMpegTsVideo(buf, rtp.payloadOffset, rtp.payloadLength)
        } else {
            val payload = buf.copyOfRange(rtp.payloadOffset, rtp.payloadOffset + rtp.payloadLength)
            dispatchReadyVideoFrame(payload)
        }
    }

    private fun handleVideoDiscontinuityLocked(reason: String) {
        val now = System.currentTimeMillis()
        if (now - lastCcLossLogTime > 2000L) {
            lastCcLossLogTime = now
            onLog("WFD Sink[ch=$channelId] Stream discontinuity ($reason) -> discarding partial frame & requesting IDR")
        }
        pesFrameBuf.reset()
        pesHeaderRemaining = 0
        streamStarted = false
        if (!waitingForIdr || waitingForIdrSinceMs == 0L) {
            waitingForIdrSinceMs = now
        }
        waitingForIdr = true
        pFramesSkippedWaitingForIdr = 0
        requestIdrFrameThrottled()
    }

    private fun emitWfdAudioFrame(rawPesPayload: ByteArray, streamId: Int) {
        if (rawPesPayload.isEmpty()) return
        val n = ++audioFramesDemuxed
        if (n == 1L || n % 250L == 0L) {
            val headHex = rawPesPayload.take(6).joinToString(" ") { "%02X".format(it) }
            onLog("WFD Sink[ch=$channelId] TS Audio #$n (sid=0x${Integer.toHexString(streamId)}, len=${rawPesPayload.size}B, head=[$headHex])")
        }
        // WFD LPCM Private Stream 1 (0xBD): 4-byte subheader (0xA0 ...) + big-endian 16-bit PCM
        if (streamId == 0xBD && rawPesPayload.size > 4 && (rawPesPayload[0].toInt() and 0xFF) == 0xA0) {
            val pcmLen = (rawPesPayload.size - 4) and 0xFFFFFFFE.toInt()
            if (pcmLen <= 0) return
            val lePcm = ByteArray(pcmLen)
            var i = 0
            while (i < pcmLen) {
                lePcm[i] = rawPesPayload[4 + i + 1]
                lePcm[i + 1] = rawPesPayload[4 + i]
                i += 2
            }
            onAudioFrame(lePcm)
        } else {
            onAudioFrame(rawPesPayload)
        }
    }

    data class NalSummary(
        val hasSps: Boolean,
        val hasPps: Boolean,
        val hasIdr: Boolean,
        val hasSlice: Boolean,
        val spsPpsBytes: ByteArray? = null,
        val spsBytes: ByteArray? = null,
        val ppsBytes: ByteArray? = null,
        val firstStartCodeOffset: Int = -1,
        val isHevc: Boolean = false,
    )

    private data class NalSpan(
        val scStart: Int,
        val nalType: Int,
        var nalEnd: Int = -1,
    )

    internal fun parseNalSummary(au: ByteArray, assumeHevc: Boolean = (videoMimeType == MediaFormat.MIMETYPE_VIDEO_HEVC)): NalSummary {
        val len = au.size
        val startOffsets = ArrayList<Pair<Int, Int>>(8) // (scStart, headerIdx)
        var i = 0
        while (i < len - 3) {
            val is3 = au[i] == 0x00.toByte() && au[i + 1] == 0x00.toByte() && au[i + 2] == 0x01.toByte()
            val is4 = i < len - 4 && au[i] == 0x00.toByte() && au[i + 1] == 0x00.toByte() && au[i + 2] == 0x00.toByte() && au[i + 3] == 0x01.toByte()
            if (is3 || is4) {
                val scLen = if (is4) 4 else 3
                val headerIdx = i + scLen
                if (headerIdx < len) {
                    startOffsets.add(i to headerIdx)
                }
                i += scLen
            } else {
                i++
            }
        }
        val detectedHevc = detectHevcBitstream(au, startOffsets, assumeHevc)
        val nals = ArrayList<NalSpan>(startOffsets.size)
        for (idx in startOffsets.indices) {
            val (scStart, headerIdx) = startOffsets[idx]
            val b0 = au[headerIdx].toInt() and 0xFF
            val nalType = if (detectedHevc) (b0 and 0x7E) ushr 1 else (b0 and 0x1F)
            val nalEnd = if (idx + 1 < startOffsets.size) startOffsets[idx + 1].first else len
            nals.add(NalSpan(scStart, nalType, nalEnd))
        }

        var hasSps = false
        var hasPps = false
        var hasIdr = false
        var hasSlice = false
        var spsBytes: ByteArray? = null
        var ppsBytes: ByteArray? = null
        var spsPpsStart = -1
        var spsPpsEnd = -1

        for (nal in nals) {
            if (detectedHevc) {
                when (nal.nalType) {
                    32 -> { // HEVC VPS
                        if (spsPpsStart == -1) spsPpsStart = nal.scStart
                    }
                    33 -> { // HEVC SPS
                        hasSps = true
                        if (spsBytes == null && nal.nalEnd > nal.scStart) {
                            spsBytes = au.copyOfRange(nal.scStart, nal.nalEnd)
                        }
                        if (spsPpsStart == -1) spsPpsStart = nal.scStart
                    }
                    34 -> { // HEVC PPS
                        hasPps = true
                        if (ppsBytes == null && nal.nalEnd > nal.scStart) {
                            ppsBytes = au.copyOfRange(nal.scStart, nal.nalEnd)
                        }
                        if (spsPpsStart == -1) spsPpsStart = nal.scStart
                    }
                    19, 20, 21 -> { // HEVC IDR_W_RADL / IDR_N_LP / CRA_NUT
                        hasIdr = true
                        hasSlice = true
                        if (spsPpsStart != -1 && spsPpsEnd == -1) spsPpsEnd = nal.scStart
                    }
                    in 0..9, in 16..18 -> {
                        hasSlice = true
                        if (spsPpsStart != -1 && spsPpsEnd == -1) spsPpsEnd = nal.scStart
                    }
                }
            } else {
                when (nal.nalType) {
                    7 -> {
                        hasSps = true
                        if (spsBytes == null && nal.nalEnd > nal.scStart) {
                            spsBytes = au.copyOfRange(nal.scStart, nal.nalEnd)
                        }
                        if (spsPpsStart == -1) spsPpsStart = nal.scStart
                    }
                    8 -> {
                        hasPps = true
                        if (ppsBytes == null && nal.nalEnd > nal.scStart) {
                            ppsBytes = au.copyOfRange(nal.scStart, nal.nalEnd)
                        }
                        if (spsPpsStart == -1) spsPpsStart = nal.scStart
                    }
                    5 -> {
                        hasIdr = true
                        hasSlice = true
                        if (spsPpsStart != -1 && spsPpsEnd == -1) spsPpsEnd = nal.scStart
                    }
                    1, 2, 3, 4 -> {
                        hasSlice = true
                        if (spsPpsStart != -1 && spsPpsEnd == -1) spsPpsEnd = nal.scStart
                    }
                }
            }
        }

        val spsPps = if (hasSps && hasPps && spsPpsStart != -1) {
            val end = if (spsPpsEnd > spsPpsStart) spsPpsEnd else len
            au.copyOfRange(spsPpsStart, end)
        } else null

        val firstScOffset = nals.firstOrNull()?.scStart ?: -1
        return NalSummary(hasSps, hasPps, hasIdr, hasSlice, spsPps, spsBytes, ppsBytes, firstScOffset, detectedHevc)
    }

    private fun detectHevcBitstream(
        au: ByteArray,
        startOffsets: List<Pair<Int, Int>>,
        assumeHevc: Boolean,
    ): Boolean {
        var sawHevcVps = false
        var sawHevcSps = false
        var sawAvcSps = false
        for ((_, headerIdx) in startOffsets) {
            val b0 = au[headerIdx].toInt() and 0xFF
            if ((b0 and 0x80) != 0) continue
            val hevcType = (b0 and 0x7E) ushr 1
            val avcType = b0 and 0x1F
            if (hevcType == 32 && headerIdx + 1 < au.size && (au[headerIdx + 1].toInt() and 0x07) != 0) {
                sawHevcVps = true
            } else if (hevcType == 33 && headerIdx + 1 < au.size && (au[headerIdx + 1].toInt() and 0x07) != 0) {
                sawHevcSps = true
            }
            if (avcType == 7) {
                sawAvcSps = true
            }
        }
        return when {
            sawHevcVps && sawHevcSps -> true
            sawAvcSps -> false
            else -> assumeHevc
        }
    }

    internal fun extractMpegTsVideo(data: ByteArray, offset: Int, length: Int) {
        val readyFrames = ArrayList<ByteArray>(2)
        val readyAudio = ArrayList<Pair<ByteArray, Int>>(2)
        val nowMs = System.currentTimeMillis()
        synchronized(pesFrameBuf) {
            var pos = offset
            val end = offset + length
            while (pos + 188 <= end) {
                if (data[pos] != 0x47.toByte()) {
                    pos++
                    continue
                }
                val pusi = (data[pos + 1].toInt() and 0x40) != 0
                val pid = ((data[pos + 1].toInt() and 0x1F) shl 8) or (data[pos + 2].toInt() and 0xFF)
                val afc = (data[pos + 3].toInt() ushr 4) and 0x03
                val cc = data[pos + 3].toInt() and 0x0F

                if (afc == 1 || afc == 3) {
                    var p = pos + 4
                    var hasDiscontinuityIndicator = false
                    if (afc == 3) {
                        val adaptLen = data[p].toInt() and 0xFF
                        if (adaptLen >= 1 && p + 1 < pos + 188) {
                            hasDiscontinuityIndicator = (data[p + 1].toInt() and 0x80) != 0
                        }
                        p += 1 + adaptLen
                    }
                    if (p >= pos + 188) {
                        // Adaptation-only / zero-payload stuffing packet: per ISO 13818-1, CC does not increment
                        pos += 188
                        continue
                    }

                    // Auto-detect video PID (PES stream_id 0xE0..0xEF) & audio PID (0xC0..0xDF or 0xBD LPCM)
                    if (pusi && p + 4 <= pos + 188 &&
                        data[p] == 0x00.toByte() && data[p + 1] == 0x00.toByte() && data[p + 2] == 0x01.toByte()
                    ) {
                        val sid = data[p + 3].toInt() and 0xFF
                        if (!videoPidLocked && (sid and 0xF0) == 0xE0) {
                            videoPid = pid
                            videoPidLocked = true
                            onLog("WFD Sink[ch=$channelId] auto-locked video PID=0x${Integer.toHexString(pid)}")
                        } else if (!audioPidLocked && pid != videoPid && ((sid and 0xE0) == 0xC0 || sid == 0xBD)) {
                            audioPid = pid
                            audioStreamId = sid
                            audioPidLocked = true
                            onLog("WFD Sink[ch=$channelId] auto-locked audio PID=0x${Integer.toHexString(pid)} (streamId=0x${Integer.toHexString(sid)})")
                        }
                    }

                    if (pid == videoPid) {
                        lastVideoPacketMs = nowMs
                        if (lastVideoCc >= 0 && !hasDiscontinuityIndicator) {
                            val expectedCc = (lastVideoCc + 1) and 0x0F
                            if (cc == lastVideoCc) {
                                // Duplicate TS packet, skip
                                pos += 188
                                continue
                            }
                            if (cc != expectedCc) {
                                // Any video TS packet loss (even between PES frames or while waitingForIdr)
                                // breaks the H.264 reference chain or tears an IDR frame -> ALWAYS discard
                                // partial PES, gate on the next intact IDR, and request a fresh keyframe.
                                handleVideoDiscontinuityLocked("TS CC exp=$expectedCc, got=$cc, rtpSeq=$lastRtpSeq, pusi=$pusi, buf=${pesFrameBuf.size()}B")
                                lastVideoCc = cc
                                if (!pusi) {
                                    // Tail of a corrupted PES packet — discard until next PUSI
                                    pos += 188
                                    continue
                                }
                            }
                        }
                        lastVideoCc = cc

                        if (pusi) {
                            if (streamStarted && pesFrameBuf.size() > 0) {
                                val currentBytes = pesFrameBuf.toByteArray()
                                val summary = parseNalSummary(currentBytes)
                                if (summary.hasSlice) {
                                    readyFrames.add(currentBytes)
                                    pesFrameBuf.reset()
                                }
                            }
                            streamStarted = true
                            pesHeaderRemaining = 0

                            if (p + 9 <= pos + 188 &&
                                data[p] == 0x00.toByte() && data[p + 1] == 0x00.toByte() && data[p + 2] == 0x01.toByte()
                            ) {
                                val pesHeaderDataLen = data[p + 8].toInt() and 0xFF
                                val totalHeader = 9 + pesHeaderDataLen
                                val avail = pos + 188 - p
                                if (totalHeader <= avail) {
                                    p += totalHeader
                                    // Strip vivo ICCOA private 9-byte PES subheader ("1b1c1d1ef") before H.264 start code
                                    if (p + 9 <= pos + 188 &&
                                        data[p] == 0x31.toByte() && data[p + 1] == 0x62.toByte() &&
                                        data[p + 2] == 0x31.toByte() && data[p + 3] == 0x63.toByte() &&
                                        data[p + 4] == 0x31.toByte() && data[p + 5] == 0x64.toByte() &&
                                        data[p + 6] == 0x31.toByte() && data[p + 7] == 0x65.toByte() &&
                                        data[p + 8] == 0x66.toByte()
                                    ) {
                                        p += 9
                                    }
                                } else {
                                    pesHeaderRemaining = totalHeader - avail
                                    p = pos + 188
                                }
                            }
                        } else if (pesHeaderRemaining > 0) {
                            val skip = minOf(pesHeaderRemaining, pos + 188 - p)
                            pesHeaderRemaining -= skip
                            p += skip
                        }

                        if (streamStarted && p < pos + 188) {
                            pesFrameBuf.write(data, p, pos + 188 - p)
                            if (pesFrameBuf.size() > 4 * 1024 * 1024) {
                                handleVideoDiscontinuityLocked("PES buffer overflow > 4MB")
                            }
                        }
                    } else if (audioPidLocked && pid == audioPid) {
                        if (lastAudioCc >= 0) {
                            val expectedAudioCc = (lastAudioCc + 1) and 0x0F
                            if (cc == lastAudioCc) {
                                pos += 188
                                continue
                            }
                            if (cc != expectedAudioCc) {
                                audioPesBuf.reset()
                                audioPesHeaderRemaining = 0
                                lastAudioCc = cc
                                if (!pusi) {
                                    pos += 188
                                    continue
                                }
                            }
                        }
                        lastAudioCc = cc

                        if (pusi) {
                            if (audioPesBuf.size() > 0) {
                                readyAudio.add(audioPesBuf.toByteArray() to audioStreamId)
                                audioPesBuf.reset()
                            }
                            audioPesHeaderRemaining = 0
                            if (p + 9 <= pos + 188 &&
                                data[p] == 0x00.toByte() && data[p + 1] == 0x00.toByte() && data[p + 2] == 0x01.toByte()
                            ) {
                                audioStreamId = data[p + 3].toInt() and 0xFF
                                val pesHeaderDataLen = data[p + 8].toInt() and 0xFF
                                val totalHeader = 9 + pesHeaderDataLen
                                val avail = pos + 188 - p
                                if (totalHeader <= avail) {
                                    p += totalHeader
                                } else {
                                    audioPesHeaderRemaining = totalHeader - avail
                                    p = pos + 188
                                }
                            }
                        } else if (audioPesHeaderRemaining > 0) {
                            val skip = minOf(audioPesHeaderRemaining, pos + 188 - p)
                            audioPesHeaderRemaining -= skip
                            p += skip
                        }

                        if (p < pos + 188) {
                            audioPesBuf.write(data, p, pos + 188 - p)
                            if (audioPesBuf.size() > MAX_AUDIO_PES_BYTES) {
                                audioPesBuf.reset()
                                audioPesHeaderRemaining = 0
                            }
                        }
                    }
                }
                pos += 188
            }
        }
        for (frameBytes in readyFrames) {
            dispatchReadyVideoFrame(frameBytes)
        }
        for ((audioBytes, sid) in readyAudio) {
            emitWfdAudioFrame(audioBytes, sid)
        }
    }

    internal fun checkAndFlushIdlePesFrameForTest(now: Long = System.currentTimeMillis()): ByteArray? {
        synchronized(pesFrameBuf) {
            val idleMs = if (lastVideoPacketMs > 0L) now - lastVideoPacketMs else 0L
            if (streamStarted && pesFrameBuf.size() > 0 && idleMs >= STATIC_FRAME_FLUSH_IDLE_MS) {
                val currentBytes = pesFrameBuf.toByteArray()
                val summary = parseNalSummary(currentBytes)
                if (summary.hasSlice) {
                    pesFrameBuf.reset()
                    return currentBytes
                }
            }
            return null
        }
    }

    internal fun feedPartialPesBytesForTest(bytes: ByteArray, timestampMs: Long) {
        synchronized(pesFrameBuf) {
            pesFrameBuf.write(bytes)
            streamStarted = true
            lastVideoPacketMs = timestampMs
        }
    }

    /**
     * Only flushes a pending PES frame when the video stream has been genuinely idle (>= 180ms)
     * on a static UI screen, avoiding mid-IDR truncation during normal 45ms Wi-Fi jitter.
     */
    private fun checkAndFlushIdlePesFrame() {
        val frameToDispatch: ByteArray?
        val now = System.currentTimeMillis()
        synchronized(pesFrameBuf) {
            val idleMs = if (lastVideoPacketMs > 0L) now - lastVideoPacketMs else 0L
            if (streamStarted && pesFrameBuf.size() > 0 && idleMs >= STATIC_FRAME_FLUSH_IDLE_MS) {
                val currentBytes = pesFrameBuf.toByteArray()
                val summary = parseNalSummary(currentBytes)
                if (summary.hasSlice) {
                    pesFrameBuf.reset()
                    frameToDispatch = currentBytes
                } else {
                    frameToDispatch = null
                }
            } else {
                frameToDispatch = null
            }
        }
        frameToDispatch?.let { frameBytes ->
            dispatchReadyVideoFrame(frameBytes)
        }
    }

    internal fun dispatchReadyVideoFrame(rawFrameBytes: ByteArray): Boolean {
        val rawSummary = parseNalSummary(rawFrameBytes)
        val scOff = rawSummary.firstStartCodeOffset
        if (scOff < 0) {
            return false
        }
        val frameBytes = if (scOff > 0) {
            rawFrameBytes.copyOfRange(scOff, rawFrameBytes.size)
        } else {
            rawFrameBytes
        }
        val summary = if (scOff > 0) parseNalSummary(frameBytes) else rawSummary
        val targetMime = if (summary.isHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        if (targetMime != videoMimeType) {
            onLog("WFD Sink[ch=$channelId] Bitstream codec switched $videoMimeType -> $targetMime, reconfiguring decoder")
            videoMimeType = targetMime
            cachedSps = null
            cachedPps = null
            cachedSpsPps = null
            synchronized(codecLock) {
                decodeQueue.clear()
                releaseCodecLocked()
                waitingForIdr = true
                waitingForIdrSinceMs = System.currentTimeMillis()
                pFramesSkippedWaitingForIdr = 0
                val s = surface
                if (s != null && s.isValid && running.get()) {
                    initCodecLocked(s, width, height)
                }
            }
        }
        if (summary.spsBytes != null) cachedSps = summary.spsBytes
        if (summary.ppsBytes != null) cachedPps = summary.ppsBytes
        if (summary.spsPpsBytes != null) cachedSpsPps = summary.spsPpsBytes

        if (waitingForIdr) {
            if (waitingForIdrSinceMs == 0L) {
                waitingForIdrSinceMs = System.currentTimeMillis()
            }
            if (!summary.hasIdr) {
                // Strictly drop non-IDR frames until a genuine IDR keyframe arrives — never feed
                // unreferenced P-frames into a fresh/reset hardware decoder.
                pFramesSkippedWaitingForIdr++
                if (pFramesSkippedWaitingForIdr == 1 || pFramesSkippedWaitingForIdr % 30 == 0) {
                    val headHex = frameBytes.take(12).joinToString(" ") { "%02X".format(it) }
                    onLog("WFD Sink[ch=$channelId] Waiting for IDR (skipped $pFramesSkippedWaitingForIdr P-frames, len=${frameBytes.size}B, sps=${summary.hasSps}, head=[$headHex]) -> requesting IDR")
                }
                requestIdrFrameThrottled()
                return false
            }
            val skipped = pFramesSkippedWaitingForIdr
            waitingForIdr = false
            waitingForIdrSinceMs = 0L
            pFramesSkippedWaitingForIdr = 0
            onLog("WFD Sink[ch=$channelId] IDR Keyframe acquired after $skipped skipped frames (${frameBytes.size}B, sps=${summary.hasSps}) -> enqueueing")
        } else {
            pFramesSkippedWaitingForIdr = 0
        }

        framesDecoded++
        if (summary.hasIdr || framesDecoded <= 5L || framesDecoded % 60L == 0L) {
            val headHex = frameBytes.take(16).joinToString(" ") { "%02X".format(it) }
            onLog("WFD Sink[ch=$channelId] AU #$framesDecoded (${frameBytes.size}B, idr=${summary.hasIdr}, sps=${summary.hasSps}, rendered=$framesRendered) head=[$headHex]")
        }
        val toFeed = if (summary.hasIdr && !summary.hasSps && cachedSpsPps != null) {
            val spsPps = cachedSpsPps!!
            val combined = ByteArray(spsPps.size + frameBytes.size)
            System.arraycopy(spsPps, 0, combined, 0, spsPps.size)
            System.arraycopy(frameBytes, 0, combined, spsPps.size, frameBytes.size)
            combined
        } else {
            frameBytes
        }

        val item = QueuedVideoFrame(data = toFeed, isIdr = summary.hasIdr)
        if (!decodeQueue.offer(item)) {
            // Decoder fell behind: drop queued stale frames and recover cleanly on next IDR
            decodeQueue.clear()
            if (summary.hasIdr) {
                decodeQueue.offer(item)
            } else {
                waitingForIdr = true
                requestIdrFrameThrottled()
                return false
            }
        }
        return true
    }

    private fun runDecoderLoop() {
        while (running.get()) {
            val frame = try {
                // Keep idle poll tight (4ms instead of 30ms) so newly decoded Venus frames
                // are drained to the Surface immediately without 30ms frame-pacing jitter.
                decodeQueue.poll(4L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                if (!running.get()) break
                continue
            }
            if (frame != null) {
                feedDecoder(frame)
            } else {
                drainPendingOutputs()
            }
        }
    }

    private fun drainPendingOutputs() {
        var newSize: Pair<Int, Int>? = null
        var needRepairIdr = false
        synchronized(codecLock) {
            val mc = codec ?: return
            try {
                newSize = drainDecoderOutputsLocked(mc)
                if (keyframeRepairTracker.awaitingOutput &&
                    lastIdrFedMs > 0L &&
                    System.currentTimeMillis() - lastIdrFedMs >= IDR_REPAIR_STALL_MS
                ) {
                    lastIdrFedMs = System.currentTimeMillis()
                    needRepairIdr = true
                }
            } catch (_: Throwable) {
            }
        }
        newSize?.let { (vw, vh) -> onVideoSizeChanged(vw, vh) }
        if (needRepairIdr) {
            onLog("WFD Sink[ch=$channelId] IDR fed but no repair output after ${IDR_REPAIR_STALL_MS}ms -> requesting fresh IDR")
            requestIdrFrameThrottled()
        }
    }

    private fun buildDecoderFormat(
        mime: String,
        codecW: Int,
        codecH: Int,
        targetFps: Int,
        maxInputSize: Int,
        operatingRate: Int,
        lowLatencyHints: Boolean,
    ): MediaFormat {
        return MediaFormat.createVideoFormat(mime, codecW, codecH).apply {
            setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInputSize)
            if (lowLatencyHints) {
                setInteger(MediaFormat.KEY_OPERATING_RATE, operatingRate)
                setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
            }
            if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                cachedSpsPps?.let { setByteBuffer("csd-0", ByteBuffer.wrap(it)) }
            } else {
                cachedSps?.let { setByteBuffer("csd-0", ByteBuffer.wrap(it)) }
                cachedPps?.let { setByteBuffer("csd-1", ByteBuffer.wrap(it)) }
            }
        }
    }

    private fun initCodecLocked(targetSurface: Surface, w: Int, h: Int) {
        val mime = videoMimeType
        val isHevc = (mime == MediaFormat.MIMETYPE_VIDEO_HEVC)
        val isClusterLowBw = channelId == 2 && lowBandwidthClusterProvider()
        val codecW = if (isClusterLowBw) 1280 else w.coerceIn(640, 2560)
        val codecH = if (isClusterLowBw) 480 else h.coerceIn(480, 1600)
        val maxInputSize = if (isClusterLowBw) 512 * 1024 else 2 * 1024 * 1024
        val targetFps = primaryFpsProvider().coerceIn(30, 60)
        // Avoid Short.MAX_VALUE (32767) which exhausts MSM8996 Venus VDEC concurrent budget and
        // causes ch=2 to fail with 0xfffffff4 (ENOMEM) while ch=1 is active.
        val operatingRate = if (isClusterLowBw) targetFps else (targetFps * 2).coerceAtMost(120)
        val swCodecName = if (isHevc) "OMX.google.hevc.decoder" else "OMX.google.h264.decoder"
        val attempts = listOf(
            Triple("hw-lowlat", null as String?, true),
            Triple("hw-std", null as String?, false),
            Triple("sw-fallback", swCodecName, false),
        )
        for ((tier, codecName, useLowLatencyHints) in attempts) {
            var mc: MediaCodec? = null
            try {
                val format = buildDecoderFormat(mime, codecW, codecH, targetFps, maxInputSize, operatingRate, useLowLatencyHints)
                mc = if (codecName != null) {
                    MediaCodec.createByCodecName(codecName)
                } else {
                    MediaCodec.createDecoderByType(mime)
                }
                mc.configure(format, targetSurface, null, 0)
                mc.start()
                codec = mc
                framesRendered = 0L
                waitingForIdr = true
                waitingForIdrSinceMs = System.currentTimeMillis()
                frameReleasePacer.reset()
                keyframeRepairTracker.reset()
                lastIdrFedMs = 0L
                val codecLabel = if (isHevc) "H.265/HEVC" else "H.264"
                onLog(
                    "WFD Sink[ch=$channelId] MediaCodec $codecLabel ready (tier=$tier, ${codecW}x${codecH}, " +
                        "fps=$targetFps, opRate=$operatingRate, lowLat=$useLowLatencyHints, csd=${cachedSps != null && cachedPps != null}, surface=$targetSurface)",
                )
                return
            } catch (t: Throwable) {
                try {
                    mc?.release()
                } catch (_: Throwable) {
                }
                if (tier != "sw-fallback") {
                    onLog("WFD Sink[ch=$channelId] MediaCodec $tier init failed (${t.message}) -> trying next tier")
                } else {
                    onLog("WFD Sink[ch=$channelId] MediaCodec init failed (all tiers): ${t.message}")
                    releaseCodecLocked()
                }
            }
        }
    }

    /** Returns updated (width, height) if output format changed, so callback runs outside codecLock. */
    private fun drainDecoderOutputsLocked(mc: MediaCodec): Pair<Int, Int>? {
        var reportedSize: Pair<Int, Int>? = null
        val info = outputBufferInfo
        val timeoutUs = when {
            framesRendered < 3L -> 5_000L
            decodeQueue.isEmpty() -> 2_000L
            else -> 0L
        }
        var outIdx = mc.dequeueOutputBuffer(info, timeoutUs)
        while (outIdx >= 0 || outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
            when (outIdx) {
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    try {
                        val fmt = mc.outputFormat
                        val vw = if (fmt.containsKey("crop-right") && fmt.containsKey("crop-left")) {
                            fmt.getInteger("crop-right") - fmt.getInteger("crop-left") + 1
                        } else if (fmt.containsKey(MediaFormat.KEY_WIDTH)) {
                            fmt.getInteger(MediaFormat.KEY_WIDTH)
                        } else 1920
                        val vh = if (fmt.containsKey("crop-bottom") && fmt.containsKey("crop-top")) {
                            fmt.getInteger("crop-bottom") - fmt.getInteger("crop-top") + 1
                        } else if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                            fmt.getInteger(MediaFormat.KEY_HEIGHT)
                        } else 1080
                        onLog("WFD Sink[ch=$channelId] MediaCodec output format: ${vw}x${vh}")
                        reportedSize = vw to vh
                    } catch (t: Throwable) {
                        onLog("WFD Sink[ch=$channelId] MediaCodec output format error: ${t.message}")
                    }
                }
                MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> {
                    onLog("WFD Sink[ch=$channelId] MediaCodec output buffers changed")
                }
                else -> {
                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (isConfig) {
                        mc.releaseOutputBuffer(outIdx, false)
                    } else {
                        val mustShow = framesRendered == 0L || keyframeRepairTracker.awaitingOutput
                        val backlogCatchup = !mustShow && decodeQueue.size >= OUTPUT_CATCHUP_QUEUE_THRESHOLD
                        if (backlogCatchup) {
                            // Drop already-decoded frame to catch up without breaking H.264 reference chain
                            mc.releaseOutputBuffer(outIdx, false)
                            outputDroppedCount++
                        } else {
                            val renderTsNs = frameReleasePacer.schedule(System.nanoTime())
                            if (renderTsNs != null) {
                                mc.releaseOutputBuffer(outIdx, renderTsNs)
                                onFrameReleasedForDisplay(info)
                            } else if (mustShow) {
                                mc.releaseOutputBuffer(outIdx, true)
                                onFrameReleasedForDisplay(info)
                            } else {
                                // Surface already has >2 VSync intervals scheduled: shed decoded frame cleanly
                                mc.releaseOutputBuffer(outIdx, false)
                                outputDroppedCount++
                            }
                        }
                    }
                }
            }
            outIdx = mc.dequeueOutputBuffer(info, 0L)
        }
        return reportedSize
    }

    private fun onFrameReleasedForDisplay(info: MediaCodec.BufferInfo) {
        framesRendered++
        if (framesRendered == 1L) onFirstFrameRendered()
        val repaired = keyframeRepairTracker.onFrameRendered(info.presentationTimeUs)
        if (repaired) {
            lastIdrFedMs = 0L
            onLog("WFD Sink[ch=$channelId] IDR repair confirmed at output (frame #$framesRendered, pts=${info.presentationTimeUs})")
        }
        if (framesRendered <= 10L || framesRendered % 60L == 0L) {
            onLog(
                "WFD Sink[ch=$channelId] rendered frame #$framesRendered to surface " +
                    "(size=${info.size}, pts=${info.presentationTimeUs}, shedOut=$outputDroppedCount)",
            )
        }
    }

    private fun feedDecoder(frame: QueuedVideoFrame) {
        val data = frame.data
        if (data.isEmpty()) return
        var needIdr = false
        var newSize: Pair<Int, Int>? = null
        synchronized(codecLock) {
            var mc = codec
            if (mc == null) {
                val s = surface
                val now = System.currentTimeMillis()
                if (s != null && s.isValid && running.get() && width > 0 && height > 0 && (now - lastCodecInitAttemptTime > 1000L)) {
                    lastCodecInitAttemptTime = now
                    onLog("WFD Sink[ch=$channelId] Codec uninitialized, auto-recovering with surface=$s (${width}x${height})")
                    initCodecLocked(s, width, height)
                    mc = codec
                    if (mc != null && !frame.isIdr) {
                        waitingForIdr = true
                        needIdr = true
                    }
                }
            }
            val activeCodec = mc ?: return
            if (needIdr) {
                // Newly initialized codec must start from an IDR keyframe
                return@synchronized
            }
            try {
                drainDecoderOutputsLocked(activeCodec)?.let { newSize = it }
                val myEpoch = surfaceEpoch.get()
                var inIdx = -1
                for (attempt in 0 until VideoFeedQueuePolicy.INPUT_DEQUEUE_RETRY_COUNT) {
                    if (!running.get() || surfaceEpoch.get() != myEpoch) break
                    inIdx = activeCodec.dequeueInputBuffer(VideoFeedQueuePolicy.INPUT_DEQUEUE_STEP_US)
                    if (inIdx >= 0) break
                    drainDecoderOutputsLocked(activeCodec)?.let { newSize = it }
                }
                if (surfaceEpoch.get() != myEpoch) {
                    return@synchronized
                }
                if (inIdx >= 0) {
                    val inBuf: ByteBuffer? = activeCodec.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        if (data.size > inBuf.remaining()) {
                            onLog("WFD Sink[ch=$channelId] AU size ${data.size} > input buffer capacity ${inBuf.remaining()}! Waiting for next IDR.")
                            waitingForIdr = true
                            needIdr = true
                        } else {
                            inBuf.put(data, 0, data.size)
                            val flags = when {
                                frame.isConfigOnly -> MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                                frame.isIdr -> MediaCodec.BUFFER_FLAG_KEY_FRAME
                                else -> 0
                            }
                            val ptsUs = System.nanoTime() / 1000L
                            if (frame.isIdr) {
                                keyframeRepairTracker.onKeyframeFed(ptsUs)
                                lastIdrFedMs = System.currentTimeMillis()
                            }
                            activeCodec.queueInputBuffer(inIdx, 0, data.size, ptsUs, flags)
                        }
                    }
                } else {
                    onLog("WFD Sink[ch=$channelId] dequeueInputBuffer timed out (<0: $inIdx) -> requesting IDR")
                    waitingForIdr = true
                    needIdr = true
                }
                drainDecoderOutputsLocked(activeCodec)?.let { newSize = it }
                if (!needIdr && keyframeRepairTracker.awaitingOutput &&
                    lastIdrFedMs > 0L &&
                    System.currentTimeMillis() - lastIdrFedMs >= IDR_REPAIR_STALL_MS
                ) {
                    lastIdrFedMs = System.currentTimeMillis()
                    onLog("WFD Sink[ch=$channelId] IDR fed but no repair output after ${IDR_REPAIR_STALL_MS}ms -> requesting fresh IDR")
                    needIdr = true
                }
            } catch (t: Throwable) {
                onLog("WFD Sink[ch=$channelId] MediaCodec feed error: ${t.message} -> resetting codec")
                releaseCodecLocked()
                waitingForIdr = true
                needIdr = true
            }
        }
        newSize?.let { (vw, vh) -> onVideoSizeChanged(vw, vh) }
        if (needIdr) {
            requestIdrFrameThrottled()
        }
    }

    private fun releaseCodecLocked() {
        try {
            codec?.stop()
            codec?.release()
        } catch (_: Throwable) {
        } finally {
            codec = null
            framesRendered = 0L
            frameReleasePacer.reset()
            keyframeRepairTracker.reset()
            lastIdrFedMs = 0L
        }
    }

    companion object {
        private const val OUTPUT_CATCHUP_QUEUE_THRESHOLD = 4
        private const val IDR_REPAIR_STALL_MS = 1200L
        private const val STATIC_FRAME_FLUSH_IDLE_MS = 180L
        private const val MAX_AUDIO_PES_BYTES = 256 * 1024

        /** Returns true when the device exposes a hardware-accelerated HEVC (H.265) decoder. */
        fun isHevcHardwareSupported(): Boolean = try {
            android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                if (info.isEncoder) return@any false
                if (!info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }) {
                    return@any false
                }
                val name = info.name.lowercase()
                !name.startsWith("omx.google.") && !name.startsWith("c2.android.")
            }
        } catch (_: Throwable) {
            false
        }

        /**
         * Builds the Wi-Fi Display R2 `wfd2_video_formats` line for RTSP M3 `GET_PARAMETER`.
         * Advertises HEVC Main Profile (codec=01, profile=01, level=04) when hardware HEVC is available.
         */
        internal fun buildWfd2VideoFormatsLine(fps: Int, hevcSupported: Boolean): String {
            if (!hevcSupported) return "wfd2_video_formats: none"
            val ceaMask = if (fps >= 60) "000001A0" else "000000A0"
            return "wfd2_video_formats: 07 00 01 01 04 $ceaMask 00000000 00000000 00 0000 0000 00 none none"
        }

        /**
         * Timeout-safe RFC 4571 TCP-RTP frame reader (2-byte big-endian length prefix + payload).
         * Preserves partial header/payload reads across `SocketTimeoutException` so the stream
         * never loses framing synchronization.
         *
         * @return payload length (`> 0`), `0` on clean EOF/stop, or `-1` on invalid frame length.
         */
        internal fun readTcpRtpFrame(
            input: java.io.InputStream,
            lenHdr: ByteArray,
            buf: ByteArray,
            isRunning: () -> Boolean,
            onIdleTimeout: () -> Unit,
        ): Int {
            var hdrRead = 0
            while (hdrRead < 2 && isRunning()) {
                try {
                    val n = input.read(lenHdr, hdrRead, 2 - hdrRead)
                    if (n < 0) return 0
                    hdrRead += n
                } catch (_: java.net.SocketTimeoutException) {
                    if (hdrRead == 0) onIdleTimeout()
                }
            }
            if (hdrRead != 2) return 0
            val len = ((lenHdr[0].toInt() and 0xFF) shl 8) or (lenHdr[1].toInt() and 0xFF)
            if (len <= 0 || len > buf.size) return -1
            var read = 0
            while (read < len && isRunning()) {
                try {
                    val n = input.read(buf, read, len - read)
                    if (n < 0) return 0
                    read += n
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                }
            }
            return if (read == len) len else 0
        }
    }
}
