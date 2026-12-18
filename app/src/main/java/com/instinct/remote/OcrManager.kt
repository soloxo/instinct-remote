package com.instinct.remote

import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Bundled offline on-device OCR using ML Kit Text Recognition (Latin script).
 * Enforces a 500-block / 200 KB cap and provides exact/prefix tap_ocr_text
 * with 3-closest-matches reporting on failure.
 */
class OcrManager(private val screenCapture: ScreenCaptureService) {

    data class OcrBlock(
        val text: String,
        val l: Int,
        val t: Int,
        val r: Int,
        val b: Int
    )

    data class OcrScan(
        val fullText: String,
        val blocks: List<OcrBlock>,
        val imageWidth: Int,
        val imageHeight: Int,
        val screenWidth: Int,
        val screenHeight: Int
    )

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    suspend fun runOcr(maxWidth: Int = 1080): JSONObject {
        val scan = scanScreen(maxWidth)
        val blocksArr = JSONArray()
        var approxBytes = scan.fullText.length + 128

        for (blk in scan.blocks) {
            if (blocksArr.length() >= MAX_BLOCKS) break
            val entryBytes = 64 + blk.text.length
            if (approxBytes + entryBytes > MAX_JSON_BYTES) break
            approxBytes += entryBytes
            blocksArr.put(JSONObject().apply {
                put("text", blk.text)
                put("bounds", JSONObject().apply {
                    put("l", blk.l)
                    put("t", blk.t)
                    put("r", blk.r)
                    put("b", blk.b)
                })
            })
        }

        val safeText = if (scan.fullText.length > MAX_JSON_BYTES / 2) {
            scan.fullText.take(MAX_JSON_BYTES / 2)
        } else {
            scan.fullText
        }

        return JSONObject().apply {
            put("text", safeText)
            put("blocks", blocksArr)
            put("width", scan.imageWidth)
            put("height", scan.imageHeight)
        }
    }

    suspend fun tapOcrText(query: String, accessibility: InputAccessibilityService): JSONObject {
        val q = query.trim()
        if (q.isEmpty()) throw IllegalArgumentException("Empty OCR query text")

        val scan = scanScreen(1080)
        // Priority: exact match (case-insensitive), then prefix match.
        val match = scan.blocks.firstOrNull { it.text.trim().equals(q, ignoreCase = true) }
            ?: scan.blocks.firstOrNull { it.text.trim().startsWith(q, ignoreCase = true) }

        if (match == null) {
            val closest = scan.blocks
                .map { it.text.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .sortedBy { levenshtein(it.lowercase(), q.lowercase()) }
                .take(3)
            throw IllegalStateException(
                "OCR text '$q' not found. Closest matches: ${closest.joinToString(", ").ifEmpty { "(none)" }}"
            )
        }

        val scaleX = scan.screenWidth.toDouble() / scan.imageWidth.toDouble()
        val scaleY = scan.screenHeight.toDouble() / scan.imageHeight.toDouble()
        val cx = (((match.l + match.r) / 2.0) * scaleX).roundToInt()
        val cy = (((match.t + match.b) / 2.0) * scaleY).roundToInt()

        accessibility.performTap(cx, cy).getOrThrow()

        return JSONObject().apply {
            put("matchedText", match.text)
            put("x", cx)
            put("y", cy)
        }
    }

    private suspend fun scanScreen(maxWidth: Int): OcrScan {
        val cap = screenCapture.captureBitmap(maxWidth)
        return try {
            val inputImage = InputImage.fromBitmap(cap.bitmap, 0)
            val result = processImage(inputImage)
            val blocks = mutableListOf<OcrBlock>()
            for (block in result.textBlocks) {
                for (line in block.lines) {
                    val box = line.boundingBox ?: continue
                    blocks.add(OcrBlock(line.text, box.left, box.top, box.right, box.bottom))
                    if (blocks.size >= MAX_BLOCKS) break
                }
                if (blocks.size >= MAX_BLOCKS) break
            }
            OcrScan(
                fullText = result.text,
                blocks = blocks,
                imageWidth = cap.width,
                imageHeight = cap.height,
                screenWidth = cap.screenWidth,
                screenHeight = cap.screenHeight
            )
        } finally {
            cap.bitmap.recycle()
        }
    }

    private suspend fun processImage(image: InputImage): Text =
        suspendCancellableCoroutine { cont ->
            recognizer.process(image)
                .addOnSuccessListener { text ->
                    if (cont.isActive) cont.resume(text)
                }
                .addOnFailureListener { exc ->
                    if (cont.isActive) cont.resumeWithException(exc)
                }
        }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[b.length]
    }

    companion object {
        private const val MAX_BLOCKS = 500
        private const val MAX_JSON_BYTES = 200 * 1024
    }
}
