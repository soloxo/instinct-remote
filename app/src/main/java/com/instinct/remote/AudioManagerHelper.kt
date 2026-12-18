package com.instinct.remote

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.PowerManager
import android.util.Base64
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * Handles one-shot WAV recording (audio_record), speaker playback (audio_play),
 * and continuous 2-second chunked live listening with real hardware mute and
 * 10-minute continuous safety auto-stop.
 */
class AudioManagerHelper(private val context: Context) {

    data class AudioClip(
        val base64: String,
        val seconds: Double,
        val bytes: Int
    )

    private val liveLock = Any()
    private val liveRunning = AtomicBoolean(false)
    private val liveMuted = AtomicBoolean(false)
    private var liveThread: Thread? = null
    @Volatile
    private var activeRecorder: AudioRecord? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var liveChunksSent = 0
    private var liveStartMs = 0L
    private var liveOnEnd: ((chunks: Int, seconds: Double) -> Unit)? = null

    fun hasRecordPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun recordClip(requestedSeconds: Double): AudioClip {
        if (!hasRecordPermission()) {
            throw SecurityException("RECORD_AUDIO permission not granted")
        }
        val seconds = requestedSeconds.coerceIn(0.5, MAX_CLIP_SECONDS.toDouble())
        val maxPcmBytes = min(
            (SAMPLE_RATE * 2 * seconds).toInt(),
            MAX_CLIP_BYTES - WAV_HEADER_SIZE
        )

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            throw IllegalStateException("Failed to initialize AudioRecord")
        }

        val pcmOut = ByteArrayOutputStream(maxPcmBytes)
        val buf = ByteArray(minBuf)
        try {
            recorder.startRecording()
            while (pcmOut.size() < maxPcmBytes) {
                val remaining = maxPcmBytes - pcmOut.size()
                val read = recorder.read(buf, 0, min(buf.size, remaining))
                if (read <= 0) break
                pcmOut.write(buf, 0, read)
            }
        } finally {
            try {
                recorder.stop()
            } catch (_: Throwable) {
            }
            recorder.release()
        }

        val pcm = pcmOut.toByteArray()
        val wav = wrapWav(pcm, SAMPLE_RATE, 1, 16)
        val actualSec = pcm.size.toDouble() / (SAMPLE_RATE * 2).toDouble()
        val b64 = Base64.encodeToString(wav, Base64.NO_WRAP)
        return AudioClip(b64, actualSec, wav.size)
    }

    fun playWav(base64Wav: String) {
        val bytes = Base64.decode(base64Wav, Base64.DEFAULT)
        val tempFile = File(context.cacheDir, "play_${System.currentTimeMillis()}.wav")
        tempFile.writeBytes(bytes)
        val player = MediaPlayer()
        try {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            player.setDataSource(tempFile.absolutePath)
            player.prepare()
            player.start()
            while (player.isPlaying) {
                Thread.sleep(50)
            }
        } finally {
            try {
                player.release()
            } catch (_: Throwable) {
            }
            tempFile.delete()
        }
    }

    // -------------------------------------------------------------------------
    // Live Listening (2-second chunks, immediate publish, real hardware mute)
    // -------------------------------------------------------------------------

    fun startLive(
        onChunk: (seq: Int, wavBase64: String, seconds: Double, bytes: Int) -> Unit,
        onEnd: (chunks: Int, seconds: Double) -> Unit,
        onStateChanged: () -> Unit
    ) {
        if (!hasRecordPermission()) {
            throw SecurityException("RECORD_AUDIO permission not granted")
        }
        synchronized(liveLock) {
            if (liveRunning.get()) return
            liveRunning.set(true)
            liveMuted.set(false)
            liveChunksSent = 0
            liveStartMs = System.currentTimeMillis()
            liveOnEnd = onEnd
            AppState.setWasLiveBeforeReboot(context, true)
            AppState.setLiveState(LiveState.LISTENING, liveStartMs)
            acquireWakeLock()
            onStateChanged()

            liveThread = Thread({
                runLiveLoop(onChunk, onStateChanged)
            }, "InstinctLiveAudio").apply {
                isDaemon = true
                start()
            }
        }
    }

    fun setLiveMuted(muted: Boolean, onStateChanged: () -> Unit) {
        synchronized(liveLock) {
            if (!liveRunning.get()) return
            liveMuted.set(muted)
            if (muted) {
                // Mute MUST actually stop and release AudioRecord + wake lock.
                releaseActiveRecorder()
                releaseWakeLock()
                AppState.setLiveState(LiveState.MUTED, liveStartMs)
                AppState.logCommand("Live listening muted (microphone released)")
            } else {
                acquireWakeLock()
                AppState.setLiveState(LiveState.LISTENING, liveStartMs)
                AppState.logCommand("Live listening unmuted")
            }
            onStateChanged()
        }
    }

    fun toggleMute(onStateChanged: () -> Unit): Boolean {
        val next = !liveMuted.get()
        setLiveMuted(next, onStateChanged)
        return next
    }

    fun stopLive(reason: String, onStateChanged: () -> Unit) {
        val endCb: ((Int, Double) -> Unit)?
        val chunks: Int
        val elapsedSec: Double

        synchronized(liveLock) {
            if (!liveRunning.compareAndSet(true, false)) {
                releaseActiveRecorder()
                releaseWakeLock()
                AppState.setLiveState(LiveState.IDLE)
                return
            }
            liveMuted.set(false)
            releaseActiveRecorder()
            releaseWakeLock()
            AppState.setWasLiveBeforeReboot(context, false)
            AppState.setLiveState(LiveState.IDLE)
            chunks = liveChunksSent
            elapsedSec = ((System.currentTimeMillis() - liveStartMs).coerceAtLeast(0L)) / 1000.0
            endCb = liveOnEnd
            liveOnEnd = null
            liveThread?.interrupt()
            liveThread = null
            AppState.logCommand("Live listening stopped ($reason): $chunks chunks")
            onStateChanged()
        }

        try {
            endCb?.invoke(chunks, elapsedSec)
        } catch (_: Throwable) {
        }
    }

    private fun runLiveLoop(
        onChunk: (seq: Int, wavBase64: String, seconds: Double, bytes: Int) -> Unit,
        onStateChanged: () -> Unit
    ) {
        val chunkPcmBytes = SAMPLE_RATE * 2 * LIVE_CHUNK_SECONDS // 64,000 bytes = 2.0 s
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)
        val readBuf = ByteArray(minBuf)
        var seq = 0

        try {
            while (liveRunning.get()) {
                // Hard safety cap: auto-stop after 10 continuous minutes.
                if (System.currentTimeMillis() - liveStartMs >= MAX_LIVE_DURATION_MS) {
                    stopLive("10-minute continuous safety limit reached", onStateChanged)
                    return
                }

                if (liveMuted.get()) {
                    releaseActiveRecorder()
                    try {
                        Thread.sleep(100)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }

                val recorder = ensureActiveRecorder(minBuf) ?: run {
                    stopLive("AudioRecord init failed", onStateChanged)
                    return
                }

                val pcmOut = ByteArrayOutputStream(chunkPcmBytes)
                while (liveRunning.get() && !liveMuted.get() && pcmOut.size() < chunkPcmBytes) {
                    if (System.currentTimeMillis() - liveStartMs >= MAX_LIVE_DURATION_MS) {
                        break
                    }
                    val remaining = chunkPcmBytes - pcmOut.size()
                    val n = try {
                        recorder.read(readBuf, 0, min(readBuf.size, remaining))
                    } catch (_: Throwable) {
                        -1
                    }
                    if (n <= 0) break
                    pcmOut.write(readBuf, 0, n)
                }

                val pcm = pcmOut.toByteArray()
                if (pcm.isNotEmpty()) {
                    val wav = wrapWav(pcm, SAMPLE_RATE, 1, 16)
                    val sec = pcm.size.toDouble() / (SAMPLE_RATE * 2).toDouble()
                    val b64 = Base64.encodeToString(wav, Base64.NO_WRAP)
                    seq++
                    liveChunksSent = seq
                    // Immediately publish this chunk without batching.
                    try {
                        onChunk(seq, b64, sec, wav.size)
                    } catch (_: Throwable) {
                    }
                }
            }
        } finally {
            releaseActiveRecorder()
            releaseWakeLock()
        }
    }

    private fun ensureActiveRecorder(minBuf: Int): AudioRecord? {
        synchronized(liveLock) {
            if (!liveRunning.get() || liveMuted.get()) return null
            val existing = activeRecorder
            if (existing != null && existing.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                return existing
            }
            releaseActiveRecorder()
            val rec = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                return null
            }
            rec.startRecording()
            activeRecorder = rec
            return rec
        }
    }

    private fun releaseActiveRecorder() {
        val rec = activeRecorder
        activeRecorder = null
        if (rec != null) {
            try {
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
            } catch (_: Throwable) {
            }
            try {
                rec.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "InstinctRemote:LiveAudio").apply {
            setReferenceCounted(false)
            acquire(MAX_LIVE_DURATION_MS + 5_000L)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Throwable) {
        }
        wakeLock = null
    }

    private fun wrapWav(pcm: ByteArray, sampleRate: Int, channels: Int, bitsPerSample: Int): ByteArray {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = (channels * bitsPerSample / 8).toShort()
        val dataSize = pcm.size
        val chunkSize = 36 + dataSize

        val header = ByteBuffer.allocate(WAV_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(chunkSize)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM subchunk1 size
            putShort(1) // PCM format
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign)
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataSize)
        }.array()

        return ByteArray(header.size + pcm.size).also { out ->
            System.arraycopy(header, 0, out, 0, header.size)
            System.arraycopy(pcm, 0, out, header.size, pcm.size)
        }
    }

    companion object {
        private const val SAMPLE_RATE = 16_000
        private const val WAV_HEADER_SIZE = 44
        private const val MAX_CLIP_SECONDS = 60
        private const val MAX_CLIP_BYTES = 8 * 1024 * 1024
        private const val LIVE_CHUNK_SECONDS = 2
        private const val MAX_LIVE_DURATION_MS = 10 * 60 * 1000L // 10 minutes
    }
}
