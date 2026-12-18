package com.instinct.remote

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.view.WindowManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * Manages MediaProjection for:
 *  1) On-demand screenshots (capture / captureBitmap)
 *  2) Non-blocking screen streaming (drop-frame model)
 *  3) MP4 screen recording via MediaRecorder into external files dir
 */
class ScreenCaptureService(private val context: Context) {

    data class ScreenshotPayload(
        val formatKey: String, // "png" or "jpeg"
        val base64: String,
        val width: Int,
        val height: Int
    )

    data class CapturedBitmap(
        val bitmap: Bitmap,
        val width: Int,
        val height: Int,
        val screenWidth: Int,
        val screenHeight: Int
    )

    data class RecordingResult(
        val path: String,
        val size: Long
    )

    private val lock = Any()
    private val streamScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    private var currentWidth = 0
    private var currentHeight = 0
    private var rawScreenWidth = 0
    private var rawScreenHeight = 0

    // Screen streaming state
    private var streamJob: Job? = null
    private val streamInFlight = AtomicBoolean(false)
    private val streamSeq = AtomicInteger(0)

    // Screen recording state
    private var mediaRecorder: MediaRecorder? = null
    private var recordVirtualDisplay: VirtualDisplay? = null
    private var recordingFile: File? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stop()
        }
    }

    fun start(projection: MediaProjection) {
        synchronized(lock) {
            stopLocked()
            mediaProjection = projection
            val thread = HandlerThread("ScreenCaptureThread").apply { start() }
            handlerThread = thread
            handler = Handler(thread.looper)

            // Required on Android 14 before calling createVirtualDisplay.
            projection.registerCallback(projectionCallback, handler)
            ensureDisplayLocked()
        }
    }

    fun isReady(): Boolean = synchronized(lock) { mediaProjection != null }

    fun captureBitmap(maxWidth: Int = MAX_WIDTH_PX): CapturedBitmap {
        val reader: ImageReader
        val targetW: Int
        val targetH: Int
        val screenW: Int
        val screenH: Int

        synchronized(lock) {
            if (mediaProjection == null) {
                throw IllegalStateException("MediaProjection permission not granted")
            }
            ensureDisplayLocked()
            reader = imageReader ?: throw IllegalStateException("ImageReader not initialized")
            targetW = currentWidth
            targetH = currentHeight
            screenW = rawScreenWidth
            screenH = rawScreenHeight
        }

        var image = reader.acquireLatestImage()
        var attempts = 0
        while (image == null && attempts < 25) {
            Thread.sleep(60)
            image = reader.acquireLatestImage()
            attempts++
        }

        if (image == null) {
            throw IllegalStateException("Timed out waiting for screen frame")
        }

        val fullBitmap: Bitmap = try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * targetW

            val rawBitmap = Bitmap.createBitmap(
                targetW + rowPadding / pixelStride,
                targetH,
                Bitmap.Config.ARGB_8888
            )
            rawBitmap.copyPixelsFromBuffer(buffer)
            if (rowPadding == 0) {
                rawBitmap
            } else {
                Bitmap.createBitmap(rawBitmap, 0, 0, targetW, targetH).also {
                    rawBitmap.recycle()
                }
            }
        } finally {
            image.close()
        }

        val clampedMax = maxWidth.coerceIn(160, MAX_WIDTH_PX)
        return if (fullBitmap.width > clampedMax) {
            val scale = clampedMax.toDouble() / fullBitmap.width.toDouble()
            val outW = clampedMax
            val outH = (fullBitmap.height * scale).roundToInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(fullBitmap, outW, outH, true)
            fullBitmap.recycle()
            CapturedBitmap(scaled, outW, outH, screenW, screenH)
        } else {
            CapturedBitmap(fullBitmap, fullBitmap.width, fullBitmap.height, screenW, screenH)
        }
    }

    fun capture(): ScreenshotPayload {
        val cap = captureBitmap(MAX_WIDTH_PX)
        val bitmap = cap.bitmap
        return try {
            val pngOut = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, pngOut)
            val pngBase64 = Base64.encodeToString(pngOut.toByteArray(), Base64.NO_WRAP)

            if (pngBase64.length <= MAX_BASE64_BYTES) {
                ScreenshotPayload("png", pngBase64, cap.width, cap.height)
            } else {
                val jpgOut = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, 70, jpgOut)
                val jpgBase64 = Base64.encodeToString(jpgOut.toByteArray(), Base64.NO_WRAP)
                ScreenshotPayload("jpeg", jpgBase64, cap.width, cap.height)
            }
        } finally {
            bitmap.recycle()
        }
    }

    // -------------------------------------------------------------------------
    // Screen Streaming (drop-frame model, never blocks commands)
    // -------------------------------------------------------------------------

    fun startStream(
        fps: Double,
        maxWidth: Int,
        quality: Int,
        onFrame: (seq: Int, jpegBase64: String, w: Int, h: Int) -> Unit
    ) {
        if (!isReady()) {
            throw IllegalStateException("MediaProjection permission not granted")
        }
        stopStream()

        val clampedFps = fps.coerceIn(0.2, 10.0)
        val intervalMs = (1000.0 / clampedFps).toLong().coerceAtLeast(100L)
        val clampedWidth = maxWidth.coerceIn(160, 1080)
        val clampedQuality = quality.coerceIn(10, 95)

        streamSeq.set(0)
        streamInFlight.set(false)
        AppState.setStreamingActive(true)

        streamJob = streamScope.launch {
            while (isActive && isReady()) {
                val tickStart = System.currentTimeMillis()
                // Drop frame if the previous encode/publish is still in progress.
                if (streamInFlight.compareAndSet(false, true)) {
                    launch {
                        try {
                            val cap = tryCaptureLatestBitmapFast(clampedWidth)
                            if (cap != null) {
                                try {
                                    val out = ByteArrayOutputStream()
                                    cap.bitmap.compress(Bitmap.CompressFormat.JPEG, clampedQuality, out)
                                    val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                                    val seq = streamSeq.incrementAndGet()
                                    onFrame(seq, b64, cap.width, cap.height)
                                } finally {
                                    cap.bitmap.recycle()
                                }
                            }
                        } catch (_: Throwable) {
                            // Drop failed frame silently to keep stream resilient.
                        } finally {
                            streamInFlight.set(false)
                        }
                    }
                }
                val elapsed = System.currentTimeMillis() - tickStart
                val sleepMs = (intervalMs - elapsed).coerceAtLeast(10L)
                delay(sleepMs)
            }
            AppState.setStreamingActive(false)
        }
    }

    private fun tryCaptureLatestBitmapFast(maxWidth: Int): CapturedBitmap? {
        val reader: ImageReader
        val targetW: Int
        val targetH: Int
        val screenW: Int
        val screenH: Int

        synchronized(lock) {
            if (mediaProjection == null) return null
            ensureDisplayLocked()
            reader = imageReader ?: return null
            targetW = currentWidth
            targetH = currentHeight
            screenW = rawScreenWidth
            screenH = rawScreenHeight
        }

        val image = reader.acquireLatestImage() ?: return null
        val fullBitmap: Bitmap = try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * targetW

            val rawBitmap = Bitmap.createBitmap(
                targetW + rowPadding / pixelStride,
                targetH,
                Bitmap.Config.ARGB_8888
            )
            rawBitmap.copyPixelsFromBuffer(buffer)
            if (rowPadding == 0) {
                rawBitmap
            } else {
                Bitmap.createBitmap(rawBitmap, 0, 0, targetW, targetH).also {
                    rawBitmap.recycle()
                }
            }
        } finally {
            image.close()
        }

        return if (fullBitmap.width > maxWidth) {
            val scale = maxWidth.toDouble() / fullBitmap.width.toDouble()
            val outW = maxWidth
            val outH = (fullBitmap.height * scale).roundToInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(fullBitmap, outW, outH, true)
            fullBitmap.recycle()
            CapturedBitmap(scaled, outW, outH, screenW, screenH)
        } else {
            CapturedBitmap(fullBitmap, fullBitmap.width, fullBitmap.height, screenW, screenH)
        }
    }

    fun stopStream() {
        streamJob?.cancel()
        streamJob = null
        streamInFlight.set(false)
        AppState.setStreamingActive(false)
    }

    // -------------------------------------------------------------------------
    // Screen Recording (MediaRecorder -> external files dir MP4)
    // -------------------------------------------------------------------------

    fun startRecording(): String {
        synchronized(lock) {
            val projection = mediaProjection
                ?: throw IllegalStateException("MediaProjection permission not granted")
            if (mediaRecorder != null) {
                throw IllegalStateException("Screen recording is already in progress")
            }

            val dir = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
                ?: context.getExternalFilesDir(null)
                ?: throw IllegalStateException("External files directory unavailable")
            if (!dir.exists()) dir.mkdirs()

            val outFile = File(dir, "recording_${System.currentTimeMillis()}.mp4")
            ensureDisplayLocked()
            // Ensure even dimensions for H.264 encoder compatibility
            val recW = (currentWidth / 2) * 2
            val recH = (currentHeight / 2) * 2
            val dpi = context.resources.displayMetrics.densityDpi

            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }

            try {
                recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
                recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                recorder.setVideoSize(recW, recH)
                recorder.setVideoFrameRate(24)
                recorder.setVideoEncodingBitRate(3_000_000)
                recorder.setOutputFile(outFile.absolutePath)
                recorder.prepare()

                recordVirtualDisplay = projection.createVirtualDisplay(
                    "InstinctScreenRecord",
                    recW,
                    recH,
                    dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    recorder.surface,
                    null,
                    handler
                )
                recorder.start()
                mediaRecorder = recorder
                recordingFile = outFile
                AppState.setRecordingActive(true)
                return outFile.absolutePath
            } catch (t: Throwable) {
                try {
                    recorder.release()
                } catch (_: Throwable) {
                }
                recordVirtualDisplay?.release()
                recordVirtualDisplay = null
                throw t
            }
        }
    }

    fun stopRecording(): RecordingResult {
        synchronized(lock) {
            val recorder = mediaRecorder
                ?: throw IllegalStateException("No active screen recording")
            val file = recordingFile
            mediaRecorder = null
            recordingFile = null
            AppState.setRecordingActive(false)

            try {
                recorder.stop()
            } catch (_: Throwable) {
            }
            try {
                recorder.reset()
                recorder.release()
            } catch (_: Throwable) {
            }
            try {
                recordVirtualDisplay?.release()
            } catch (_: Throwable) {
            }
            recordVirtualDisplay = null

            val path = file?.absolutePath ?: ""
            val size = file?.length() ?: 0L
            return RecordingResult(path, size)
        }
    }

    fun stopRecordingQuietly() {
        synchronized(lock) {
            if (mediaRecorder != null) {
                try {
                    stopRecording()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun ensureDisplayLocked() {
        val projection = mediaProjection ?: return
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val bounds = wm.currentWindowMetrics.bounds
        val rawW = bounds.width().coerceAtLeast(1)
        val rawH = bounds.height().coerceAtLeast(1)
        rawScreenWidth = rawW
        rawScreenHeight = rawH
        val dpi = context.resources.displayMetrics.densityDpi

        val (targetW, targetH) = if (rawW > MAX_WIDTH_PX) {
            val scale = MAX_WIDTH_PX.toDouble() / rawW.toDouble()
            MAX_WIDTH_PX to (rawH * scale).roundToInt().coerceAtLeast(1)
        } else {
            rawW to rawH
        }

        if (virtualDisplay != null && targetW == currentWidth && targetH == currentHeight) {
            return
        }

        val oldReader = imageReader
        val newReader = ImageReader.newInstance(targetW, targetH, PixelFormat.RGBA_8888, 2)
        imageReader = newReader
        currentWidth = targetW
        currentHeight = targetH

        val vd = virtualDisplay
        if (vd == null) {
            virtualDisplay = projection.createVirtualDisplay(
                "InstinctScreenCapture",
                targetW,
                targetH,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                newReader.surface,
                null,
                handler
            )
        } else {
            vd.resize(targetW, targetH, dpi)
            vd.setSurface(newReader.surface)
        }
        oldReader?.close()
    }

    fun stop() {
        stopStream()
        synchronized(lock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        if (mediaRecorder != null) {
            try {
                mediaRecorder?.stop()
            } catch (_: Throwable) {
            }
            try {
                mediaRecorder?.release()
            } catch (_: Throwable) {
            }
            mediaRecorder = null
            recordingFile = null
            AppState.setRecordingActive(false)
        }
        try {
            recordVirtualDisplay?.release()
        } catch (_: Throwable) {
        }
        recordVirtualDisplay = null

        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Throwable) {
        }
        imageReader = null

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (_: Throwable) {
        }
        mediaProjection = null

        handlerThread?.quitSafely()
        handlerThread = null
        handler = null
        currentWidth = 0
        currentHeight = 0
    }

    companion object {
        private const val MAX_WIDTH_PX = 1080
        private const val MAX_BASE64_BYTES = 900 * 1024
    }
}
