package com.lynkco.carlink.protocol

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.SystemClock
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure Kotlin ICCOA Audio receiver & multi-stream player.
 * Connects to phone's MEDIA TCP server (port 57229), decrypts AES-128-GCM audio frames,
 * manages AAOS / Lynk&Co 820A AudioFocus per stream (required to unmute BUS01_NAV_GUIDANCE
 * and BUS00_MEDIA on the hardware DSP amp), and routes each audioType independently:
 *  - STREAM_CAST_MUSIC (16): ADTS AAC ("audio/mp4a-latm") via MediaCodec -> AudioTrack
 *  - STREAM_TTS (6, AMap nav voice) & others: raw PCM ("audio/pcm") -> AudioTrack
 */
class IccoaAudioPlayer(
    private val audioManager: AudioManager? = null,
    private val vendorProvider: () -> PhoneVendor = { PhoneVendor.GENERIC },
    private val onAudioFocusChanged: ((audioType: Int, focusChange: Int) -> Unit)? = null,
    private val onLog: (String) -> Unit,
) {

    companion object {
        const val MIME_PCM = "audio/pcm"
        const val MIME_AAC = "audio/mp4a-latm"
        const val STREAM_VOICE_CALL = 2
        const val STREAM_PHONE = 3
        const val STREAM_VR = 4
        const val STREAM_RING = 5
        const val STREAM_TTS = 6
        const val STREAM_MICROPHONE = 9
        const val STREAM_CAST_MUSIC = 16
        private const val TRANSIENT_FOCUS_IDLE_MS = 2500L
        private const val FOCUS_RETRY_COOLDOWN_MS = 1500L

        internal fun isAdtsFrame(data: ByteArray): Boolean {
            if (data.size < 7) return false
            val b0 = data[0].toInt() and 0xFF
            val b1 = data[1].toInt() and 0xFF
            // ADTS syncword = 0xFFF, layer (bits 2..1 of b1) MUST be 00
            if (b0 != 0xFF || (b1 and 0xF6) != 0xF0) return false
            val frameLen = ((data[3].toInt() and 0x03) shl 11) or
                ((data[4].toInt() and 0xFF) shl 3) or
                ((data[5].toInt() and 0xE0) ushr 5)
            return frameLen in 7..data.size
        }

        private fun buildAacCsd0(sampleRate: Int, channels: Int): ByteArray {
            val srIdx = when (sampleRate) {
                96000 -> 0
                88200 -> 1
                64000 -> 2
                48000 -> 3
                44100 -> 4
                32000 -> 5
                24000 -> 6
                22050 -> 7
                16000 -> 8
                12000 -> 9
                11025 -> 10
                8000 -> 11
                else -> 3 // 48000
            }
            val profile = 2 // AAC-LC
            val ch = channels.coerceIn(1, 2)
            val b0 = ((profile shl 3) or (srIdx shr 1)) and 0xFF
            val b1 = (((srIdx and 1) shl 7) or (ch shl 3)) and 0xFF
            return byteArrayOf(b0.toByte(), b1.toByte())
        }
    }

    private val focusIdleExec = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "CarLinkAudioFocusIdle").apply { isDaemon = true }
    }

    private inner class StreamPlayer(
        val audioType: Int,
        var sampleRate: Int,
        var channels: Int,
        var mimeType: String,
        var explicitMime: Boolean = false
    ) {
        private val lock = Any()
        private var audioTrack: AudioTrack? = null
        private var codec: MediaCodec? = null
        private val bufferInfo = MediaCodec.BufferInfo()
        private var decodedFrames = 0L
        private var focusRequest: AudioFocusRequest? = null
        @Volatile
        private var hasFocus: Boolean = false
        @Volatile
        private var focusLostPermanently: Boolean = false
        @Volatile
        private var lastFocusAttemptMs: Long = 0L
        @Volatile
        private var lastFocusLossMs: Long = 0L
        @Volatile
        private var lastFrameAtMs: Long = 0L
        private var idleAbandonFuture: ScheduledFuture<*>? = null

        private fun isTransientStream(): Boolean {
            return audioType == STREAM_TTS ||
                audioType == STREAM_VR ||
                audioType == STREAM_RING ||
                audioType == STREAM_VOICE_CALL ||
                audioType == STREAM_PHONE
        }

        private fun buildAudioAttributes(): AudioAttributes {
            val (usage, contentType) = when (audioType) {
                STREAM_TTS -> AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE to AudioAttributes.CONTENT_TYPE_SPEECH
                STREAM_VOICE_CALL, STREAM_PHONE -> AudioAttributes.USAGE_VOICE_COMMUNICATION to AudioAttributes.CONTENT_TYPE_SPEECH
                STREAM_VR -> AudioAttributes.USAGE_ASSISTANT to AudioAttributes.CONTENT_TYPE_SPEECH
                STREAM_RING -> AudioAttributes.USAGE_NOTIFICATION_RINGTONE to AudioAttributes.CONTENT_TYPE_SONIFICATION
                else -> AudioAttributes.USAGE_MEDIA to AudioAttributes.CONTENT_TYPE_MUSIC
            }
            // Do NOT call setLegacyStreamType(STREAM_MUSIC) on API 28: AOSP 9's
            // setInternalLegacyStreamType unconditionally overwrites mUsage -> USAGE_MEDIA
            // and mContentType -> CONTENT_TYPE_MUSIC, breaking BUS01_NAV_GUIDANCE routing.
            return AudioAttributes.Builder()
                .setUsage(usage)
                .setContentType(contentType)
                .build()
        }

        private fun focusGainType(): Int {
            return when (audioType) {
                STREAM_TTS, STREAM_RING -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                STREAM_VR -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
                STREAM_VOICE_CALL, STREAM_PHONE -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                else -> AudioManager.AUDIOFOCUS_GAIN
            }
        }

        private fun ensureAudioFocusLocked(explicitStart: Boolean = false) {
            val am = audioManager ?: return
            if (explicitStart) {
                focusLostPermanently = false
                lastFocusLossMs = 0L
            }
            if (hasFocus) return
            if (!explicitStart && focusLostPermanently) return
            val now = SystemClock.elapsedRealtime()
            val lossCooldownMs = VendorCompatPolicy.audioFocusLossIgnoreMs(vendorProvider())
            if (!explicitStart && lastFocusLossMs > 0L && now - lastFocusLossMs < lossCooldownMs) {
                return
            }
            if (!explicitStart && lastFocusAttemptMs > 0L && now - lastFocusAttemptMs < FOCUS_RETRY_COOLDOWN_MS) return
            lastFocusAttemptMs = now
            val attrs = buildAudioAttributes()
            val gain = focusGainType()
            val req = focusRequest ?: AudioFocusRequest.Builder(gain)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener { change ->
                    when (change) {
                        AudioManager.AUDIOFOCUS_GAIN -> {
                            hasFocus = true
                            focusLostPermanently = false
                            lastFocusLossMs = 0L
                            onAudioFocusChanged?.invoke(audioType, change)
                        }
                        AudioManager.AUDIOFOCUS_LOSS -> {
                            hasFocus = false
                            focusLostPermanently = true
                            lastFocusLossMs = SystemClock.elapsedRealtime()
                            onLog("AUDIO[type=$audioType] AudioFocus lost permanently (change=$change)")
                            onAudioFocusChanged?.invoke(audioType, change)
                        }
                        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                            hasFocus = false
                            val ts = SystemClock.elapsedRealtime()
                            lastFocusAttemptMs = ts
                            lastFocusLossMs = ts
                            onLog("AUDIO[type=$audioType] AudioFocus lost transiently (change=$change)")
                            onAudioFocusChanged?.invoke(audioType, change)
                        }
                    }
                }
                .build()
                .also { focusRequest = it }
            try {
                val res = am.requestAudioFocus(req)
                hasFocus = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
                if (hasFocus) {
                    lastFocusLossMs = 0L
                }
                onLog("AUDIO[type=$audioType] requestAudioFocus(gain=$gain, usage=${attrs.usage}) -> $res")
            } catch (t: Throwable) {
                onLog("AUDIO[type=$audioType] requestAudioFocus err: ${t.message}")
            }
        }

        private fun abandonAudioFocusLocked() {
            idleAbandonFuture?.cancel(false)
            idleAbandonFuture = null
            lastFocusLossMs = 0L
            val req = focusRequest ?: return
            val am = audioManager ?: return
            try {
                val res = am.abandonAudioFocusRequest(req)
                onLog("AUDIO[type=$audioType] abandonAudioFocus -> $res")
            } catch (t: Throwable) {
                onLog("AUDIO[type=$audioType] abandonAudioFocus err: ${t.message}")
            } finally {
                hasFocus = false
                focusRequest = null
            }
        }

        private fun scheduleTransientIdleAbandonLocked() {
            if (!isTransientStream() || audioManager == null) return
            lastFrameAtMs = System.currentTimeMillis()
            idleAbandonFuture?.cancel(false)
            idleAbandonFuture = focusIdleExec.schedule({
                synchronized(lock) {
                    if (hasFocus && System.currentTimeMillis() - lastFrameAtMs >= TRANSIENT_FOCUS_IDLE_MS - 100L) {
                        abandonAudioFocusLocked()
                    }
                }
            }, TRANSIENT_FOCUS_IDLE_MS, TimeUnit.MILLISECONDS)
        }

        fun updateConfig(sr: Int, ch: Int, mime: String, isExplicit: Boolean) {
            synchronized(lock) {
                val changed = sampleRate != sr || channels != ch || mimeType != mime
                sampleRate = sr
                channels = ch
                mimeType = mime
                if (isExplicit) explicitMime = true
                if (changed) {
                    releaseLocked()
                }
                ensureAudioFocusLocked(explicitStart = true)
                ensureReadyLocked()
                scheduleTransientIdleAbandonLocked()
            }
        }

        fun pauseAndFlush(releaseTransientFocus: Boolean = true) {
            synchronized(lock) {
                try {
                    audioTrack?.pause()
                    audioTrack?.flush()
                } catch (_: Throwable) {
                }
                if (releaseTransientFocus && isTransientStream()) {
                    abandonAudioFocusLocked()
                }
            }
        }

        fun resume() {
            synchronized(lock) {
                ensureAudioFocusLocked(explicitStart = true)
                ensureReadyLocked()
                try {
                    audioTrack?.play()
                } catch (_: Throwable) {
                }
                scheduleTransientIdleAbandonLocked()
            }
        }

        fun writeFrame(data: ByteArray) {
            if (data.isEmpty()) return
            synchronized(lock) {
                // Auto-detect ADTS AAC only for STREAM_CAST_MUSIC or when explicit mimeType was not yet set
                if (!explicitMime && mimeType != MIME_AAC && isAdtsFrame(data)) {
                    onLog("AUDIO[type=$audioType] auto-detected ADTS AAC (${data.size}B) -> switching to MediaCodec")
                    mimeType = MIME_AAC
                    releaseLocked()
                }
                ensureAudioFocusLocked()
                // Match official AudioPlayerMgr: drop audio frames while head-unit focus is lost
                // (e.g. during OPPO's 4000ms focus-loss cooldown or permanent focus loss).
                if (audioManager != null && !hasFocus) {
                    return
                }
                ensureReadyLocked()
                if (mimeType == MIME_AAC) {
                    decodeAacAndPlayLocked(data)
                } else {
                    writePcmLocked(data, 0, data.size)
                }
                scheduleTransientIdleAbandonLocked()
            }
        }

        fun release() {
            synchronized(lock) {
                releaseLocked()
            }
        }

        private fun ensureReadyLocked() {
            if (mimeType == MIME_AAC && codec == null) {
                initAacCodecLocked()
            }
            if (audioTrack == null) {
                initTrackLocked(sampleRate, channels)
            }
        }

        private fun initAacCodecLocked() {
            try {
                val format = MediaFormat.createAudioFormat(MIME_AAC, sampleRate, channels)
                format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                format.setInteger(MediaFormat.KEY_IS_ADTS, 1)
                format.setByteBuffer("csd-0", ByteBuffer.wrap(buildAacCsd0(sampleRate, channels)))
                val dec = MediaCodec.createDecoderByType(MIME_AAC)
                dec.configure(format, null, null, 0)
                dec.start()
                codec = dec
                onLog("AUDIO[type=$audioType] AAC MediaCodec ready (${sampleRate}Hz, ${channels}ch)")
            } catch (t: Throwable) {
                onLog("AUDIO[type=$audioType] AAC MediaCodec init err: ${t.message}")
                codec = null
            }
        }

        private fun decodeAacAndPlayLocked(adtsData: ByteArray) {
            val dec = codec ?: return
            try {
                // Split concatenated ADTS frames if a single TCP payload packs multiple frames
                var pos = 0
                val total = adtsData.size
                while (pos < total) {
                    var chunkLen = total - pos
                    if (pos + 7 <= total &&
                        (adtsData[pos].toInt() and 0xFF) == 0xFF &&
                        (adtsData[pos + 1].toInt() and 0xF0) == 0xF0
                    ) {
                        val frameLen = ((adtsData[pos + 3].toInt() and 0x03) shl 11) or
                            ((adtsData[pos + 4].toInt() and 0xFF) shl 3) or
                            ((adtsData[pos + 5].toInt() and 0xE0) ushr 5)
                        if (frameLen in 7..(total - pos)) {
                            chunkLen = frameLen
                        }
                    }

                    val inIdx = dec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = dec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            inBuf.put(adtsData, pos, chunkLen)
                            dec.queueInputBuffer(inIdx, 0, chunkLen, System.nanoTime() / 1000L, 0)
                        }
                    }
                    pos += chunkLen

                    // Drain all decoded PCM output buffers
                    var drainRounds = 0
                    while (drainRounds++ < 16) {
                        val outIdx = dec.dequeueOutputBuffer(bufferInfo, if (drainRounds == 1) 2_000L else 0L)
                        when {
                            outIdx >= 0 -> {
                                val outBuf = dec.getOutputBuffer(outIdx)
                                if (outBuf != null && bufferInfo.size > 0) {
                                    outBuf.position(bufferInfo.offset)
                                    outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                    val pcm = ByteArray(bufferInfo.size)
                                    outBuf.get(pcm)
                                    writePcmLocked(pcm, 0, pcm.size)
                                    val c = ++decodedFrames
                                    if (c == 1L || c % 500L == 0L) {
                                        onLog("AUDIO[type=$audioType] AAC decoded #$c -> ${pcm.size}B PCM (${sampleRate}Hz, ${channels}ch)")
                                    }
                                }
                                dec.releaseOutputBuffer(outIdx, false)
                            }
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                val outFmt = dec.outputFormat
                                val newSr = if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                    outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                                } else sampleRate
                                val newCh = if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                    outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                                } else channels
                                onLog("AUDIO[type=$audioType] AAC output format: ${newSr}Hz, ${newCh}ch")
                                if (newSr != sampleRate || newCh != channels || audioTrack == null) {
                                    sampleRate = newSr
                                    channels = newCh
                                    releaseTrackOnlyLocked()
                                    initTrackLocked(newSr, newCh)
                                }
                            }
                            else -> break
                        }
                    }
                }
            } catch (t: Throwable) {
                onLog("AUDIO[type=$audioType] AAC decode err: ${t.message} -> resetting codec")
                releaseCodecOnlyLocked()
                initAacCodecLocked()
            }
        }

        private fun writePcmLocked(pcm: ByteArray, offset: Int, length: Int) {
            if (audioTrack == null) {
                initTrackLocked(sampleRate, channels)
            }
            val track = audioTrack ?: return
            try {
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    track.play()
                }
                track.write(pcm, offset, length)
            } catch (_: Throwable) {
            }
        }

        private fun initTrackLocked(sr: Int, ch: Int) {
            try {
                val chOut = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
                val minBuf = AudioTrack.getMinBufferSize(sr, chOut, AudioFormat.ENCODING_PCM_16BIT)
                    .coerceAtLeast(8192)
                val attrs = buildAudioAttributes()
                val track = AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sr)
                            .setChannelMask(chOut)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                track.play()
                audioTrack = track
                onLog("AudioTrack[type=$audioType] ready (${sr}Hz, ${ch}ch, usage=${attrs.usage}, mime=$mimeType, buf=${minBuf * 2}B)")
            } catch (t: Throwable) {
                onLog("AudioTrack[type=$audioType] init err: ${t.message}")
            }
        }

        private fun releaseCodecOnlyLocked() {
            try {
                codec?.stop()
            } catch (_: Throwable) {
            }
            try {
                codec?.release()
            } catch (_: Throwable) {
            }
            codec = null
        }

        private fun releaseTrackOnlyLocked() {
            try {
                audioTrack?.pause()
                audioTrack?.flush()
                audioTrack?.release()
            } catch (_: Throwable) {
            }
            audioTrack = null
        }

        private fun releaseLocked() {
            releaseCodecOnlyLocked()
            releaseTrackOnlyLocked()
            abandonAudioFocusLocked()
        }
    }

    private val running = AtomicBoolean(false)
    private val streams = ConcurrentHashMap<Int, StreamPlayer>()
    private var socket: Socket? = null
    @Volatile
    private var mediaOut: DataOutputStream? = null
    private val mediaWriteLock = Any()
    @Volatile
    private var activeSessionKeyProvider: (() -> ByteArray?)? = null
    private val micRunning = AtomicBoolean(false)
    private var micThread: Thread? = null
    private val micLock = Any()
    private val rxFrames = AtomicLong(0)
    @Volatile
    var lastAudioRxMs: Long = 0L
        private set

    fun configure(
        audioType: Int,
        state: Int,
        sampleRate: Int,
        channelMask: Int,
        encodingFormat: Int = 2,
        mimeType: String = ""
    ) {
        val sr = if (sampleRate in 8000..192000) sampleRate else 48000
        val ch = if (channelMask == 1 || channelMask == AudioFormat.CHANNEL_OUT_MONO) 1 else 2
        val effectiveMime = when {
            mimeType.isNotBlank() -> mimeType
            audioType == STREAM_CAST_MUSIC -> MIME_AAC
            else -> MIME_PCM
        }
        onLog("AUDIO state=$state type=$audioType sr=$sr ch=$ch enc=$encodingFormat mime=$effectiveMime")

        val player = streams.computeIfAbsent(audioType) {
            StreamPlayer(audioType, sr, ch, effectiveMime, explicitMime = mimeType.isNotBlank())
        }
        when (state) {
            1, 2 -> player.pauseAndFlush() // STOP_PLAYER / PAUSE_PLAYER
            3 -> player.resume()           // RESUME_PLAYER
            else -> player.updateConfig(sr, ch, effectiveMime, isExplicit = mimeType.isNotBlank()) // START_PLAYER (0)
        }
    }

    fun connect(phoneIp: String, sessionKeyProvider: () -> ByteArray?) {
        disconnect()
        running.set(true)
        activeSessionKeyProvider = sessionKeyProvider
        rxFrames.set(0)
        Thread({
            for (attempt in 1..8) {
                if (!running.get()) return@Thread
                try {
                    val s = Socket()
                    s.connect(InetSocketAddress(phoneIp, IccoaProto.Ports.MEDIA), 2500)
                    s.tcpNoDelay = true
                    socket = s
                    mediaOut = DataOutputStream(s.getOutputStream())
                    onLog("MEDIA audio client connected -> $phoneIp:${IccoaProto.Ports.MEDIA} (try #$attempt)")
                    readLoop(s, sessionKeyProvider)
                    return@Thread
                } catch (t: Throwable) {
                    if (attempt == 8) {
                        onLog("MEDIA audio connect skipped: ${t.message}")
                    } else {
                        try { Thread.sleep(350L) } catch (_: InterruptedException) { return@Thread }
                    }
                }
            }
        }, "IccoaAudioRx").start()
    }

    /**
     * Starts or stops head-unit microphone PCM capture and streams frames to the phone over
     * the full-duplex MEDIA channel (`STREAM_MICROPHONE = 9`), matching OEM UCarAdapter.sendMicRecordData.
     */
    fun setMicrophoneState(mic: IccoaProto.MicrophoneStateMsg) {
        if (mic.active) {
            startMicrophone(mic.sampleRate, mic.channelMask, mic.encodingFormat)
        } else {
            stopMicrophone()
        }
    }

    @SuppressLint("MissingPermission")
    fun startMicrophone(sampleRate: Int = 16000, channelMask: Int = 16, encodingFormat: Int = 2) {
        stopMicrophone()
        if (!running.get()) {
            onLog("MIC uplink skipped: MEDIA channel not connected")
            return
        }
        val sr = if (sampleRate in 8000..48000) sampleRate else 16000
        val chConfig = if (channelMask == AudioFormat.CHANNEL_IN_STEREO || channelMask == 2) {
            AudioFormat.CHANNEL_IN_STEREO
        } else {
            AudioFormat.CHANNEL_IN_MONO
        }
        val enc = if (encodingFormat == AudioFormat.ENCODING_PCM_8BIT) {
            AudioFormat.ENCODING_PCM_8BIT
        } else {
            AudioFormat.ENCODING_PCM_16BIT
        }
        val minBuf = AudioRecord.getMinBufferSize(sr, chConfig, enc)
        if (minBuf <= 0) {
            onLog("MIC uplink unsupported AudioRecord params (sr=$sr ch=$chConfig enc=$enc)")
            return
        }
        val bytesPerSample = if (enc == AudioFormat.ENCODING_PCM_8BIT) 1 else 2
        val channels = if (chConfig == AudioFormat.CHANNEL_IN_STEREO) 2 else 1
        // 20ms PCM chunk matching OEM UCar mic packet cadence
        val chunkBytes = ((sr / 50) * channels * bytesPerSample).coerceAtLeast(640)
        val recordBufBytes = maxOf(minBuf * 2, chunkBytes * 4)
        synchronized(micLock) {
            micRunning.set(true)
            micThread = Thread({
                var recorder: AudioRecord? = null
                try {
                    val rec = AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        sr,
                        chConfig,
                        enc,
                        recordBufBytes,
                    )
                    if (rec.state != AudioRecord.STATE_INITIALIZED) {
                        rec.release()
                        onLog("MIC uplink AudioRecord init failed (sr=$sr ch=$channels)")
                        return@Thread
                    }
                    recorder = rec
                    rec.startRecording()
                    onLog("MIC uplink started (sr=$sr ch=$channels chunk=${chunkBytes}B)")
                    val buf = ByteArray(chunkBytes)
                    var sentFrames = 0L
                    while (micRunning.get() && running.get()) {
                        val read = rec.read(buf, 0, buf.size)
                        if (read <= 0) {
                            if (read < 0) break
                            continue
                        }
                        val pcm = if (read == buf.size) buf.copyOf() else buf.copyOfRange(0, read)
                        if (!sendMicPcmFrame(pcm)) break
                        sentFrames++
                        if (sentFrames == 1L || sentFrames % 250L == 0L) {
                            onLog("MIC uplink TX #$sentFrames (${pcm.size}B)")
                        }
                    }
                } catch (se: SecurityException) {
                    onLog("MIC uplink permission denied (RECORD_AUDIO): ${se.message}")
                } catch (t: Throwable) {
                    if (micRunning.get()) onLog("MIC uplink error: ${t.message}")
                } finally {
                    micRunning.set(false)
                    try { recorder?.stop() } catch (_: Throwable) {}
                    try { recorder?.release() } catch (_: Throwable) {}
                    onLog("MIC uplink stopped")
                }
            }, "IccoaMicTx").apply {
                isDaemon = true
                start()
            }
        }
    }

    fun stopMicrophone() {
        synchronized(micLock) {
            micRunning.set(false)
            micThread?.interrupt()
            micThread = null
        }
    }

    fun sendMicPcmFrame(pcmBytes: ByteArray): Boolean {
        val out = mediaOut ?: return false
        if (pcmBytes.isEmpty()) return true
        val key = activeSessionKeyProvider?.invoke()
        val payload = if (key != null) {
            IccoaCrypto.encryptUCarPayload(key, pcmBytes)
        } else {
            pcmBytes
        }
        val frame = IccoaFrame(
            seqId = IccoaFrame.nextSeqId(),
            timestampSec = (System.currentTimeMillis() / 1000L).toInt(),
            source = SourceDevice.CAR,
            format = DataFormat.RAW,
            messageType = MessageType.SEND,
            category = CmdCategory.AUDIO,
            methodIndex = STREAM_MICROPHONE,
            payload = payload,
        )
        val encoded = frame.encode()
        return try {
            synchronized(mediaWriteLock) {
                out.write(encoded)
                out.flush()
            }
            true
        } catch (t: Throwable) {
            if (running.get()) onLog("MIC uplink TX failed: ${t.message}")
            false
        }
    }

    private fun readLoop(s: Socket, sessionKeyProvider: () -> ByteArray?) {
        try {
            val input = DataInputStream(s.getInputStream())
            while (running.get() && !s.isClosed) {
                val frame = IccoaFrame.readFromStream(input)
                val key = sessionKeyProvider()
                val audioBytes = if (key != null && frame.payload.size > 24) {
                    try {
                        IccoaCrypto.decryptUCarPayload(key, frame.payload)
                    } catch (_: Throwable) {
                        frame.payload
                    }
                } else {
                    frame.payload
                }
                if (audioBytes.isEmpty()) continue
                lastAudioRxMs = System.currentTimeMillis()
                val audioType = frame.methodIndex
                val n = rxFrames.incrementAndGet()
                if (n == 1L || n % 250L == 0L) {
                    val headHex = audioBytes.take(4).joinToString(" ") { "%02X".format(it) }
                    onLog("MEDIA audio RX #$n (type=$audioType, len=${audioBytes.size}B, head=[$headHex])")
                }
                val player = streams.computeIfAbsent(audioType) {
                    val defaultMime = if (audioType == STREAM_CAST_MUSIC || isAdtsFrame(audioBytes)) {
                        MIME_AAC
                    } else {
                        MIME_PCM
                    }
                    StreamPlayer(audioType, 48000, 2, defaultMime)
                }
                player.writeFrame(audioBytes)
            }
        } catch (t: Throwable) {
            if (running.get()) onLog("MEDIA audio closed: ${t.message}")
        } finally {
            try { s.close() } catch (_: Throwable) {}
        }
    }

    fun feedExternalAudio(audioType: Int, audioBytes: ByteArray) {
        if (audioBytes.isEmpty()) return
        val detectedMime = if (isAdtsFrame(audioBytes)) MIME_AAC else MIME_PCM
        val player = streams.computeIfAbsent(audioType) {
            StreamPlayer(audioType, 48000, 2, detectedMime, explicitMime = (detectedMime == MIME_PCM))
        }
        if (detectedMime == MIME_PCM && player.mimeType == MIME_AAC) {
            onLog("AUDIO[type=$audioType] external WFD frame is raw PCM (${audioBytes.size}B) -> switching to PCM AudioTrack")
            player.updateConfig(player.sampleRate, player.channels, MIME_PCM, isExplicit = true)
        }
        player.writeFrame(audioBytes)
    }

    internal fun getStreamMime(audioType: Int): String? {
        return streams[audioType]?.mimeType
    }

    fun disconnect() {
        stopMicrophone()
        running.set(false)
        mediaOut = null
        activeSessionKeyProvider = null
        try { socket?.close() } catch (_: Throwable) {}
        socket = null
        streams.values.forEach { it.release() }
        streams.clear()
    }
}
