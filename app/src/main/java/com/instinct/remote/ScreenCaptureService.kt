package com.instinct.remote

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * Manages MediaProjection + VirtualDisplay + ImageReader to capture screenshots on demand.
 * Reuses a single VirtualDisplay across captures for Android 14 compatibility.
 */
class ScreenCaptureService(private val context: Context) {

    data class ScreenshotPayload(
        val formatKey: String, // "png" or "jpeg"
        val base64: String,
        val width: Int,
        val height: Int
    )

    private val lock = Any()
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    private var currentWidth = 0
    private var currentHeight = 0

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

    fun capture(): ScreenshotPayload {
        val reader: ImageReader
        val targetW: Int
        val targetH: Int

        synchronized(lock) {
            if (mediaProjection == null) {
                throw IllegalStateException("MediaProjection permission not granted")
            }
            ensureDisplayLocked()
            reader = imageReader ?: throw IllegalStateException("ImageReader not initialized")
            targetW = currentWidth
            targetH = currentHeight
        }

        // Poll briefly for the latest frame if VirtualDisplay just initialized or screen hasn't redrawn.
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

        val bitmap: Bitmap = try {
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

        return try {
            val pngOut = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, pngOut)
            val pngBase64 = Base64.encodeToString(pngOut.toByteArray(), Base64.NO_WRAP)

            if (pngBase64.length <= MAX_BASE64_BYTES) {
                ScreenshotPayload("png", pngBase64, targetW, targetH)
            } else {
                val jpgOut = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, 70, jpgOut)
                val jpgBase64 = Base64.encodeToString(jpgOut.toByteArray(), Base64.NO_WRAP)
                ScreenshotPayload("jpeg", jpgBase64, targetW, targetH)
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun ensureDisplayLocked() {
        val projection = mediaProjection ?: return
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val bounds = wm.currentWindowMetrics.bounds
        val rawW = bounds.width().coerceAtLeast(1)
        val rawH = bounds.height().coerceAtLeast(1)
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
        synchronized(lock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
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
