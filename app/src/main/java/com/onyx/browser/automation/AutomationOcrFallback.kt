package com.onyx.browser.automation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.InputDevice
import android.view.MotionEvent
import android.webkit.WebView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Optional OCR fallback for visible text controls that have no usable DOM semantics. */
object AutomationOcrFallback {
    data class Hit(val text: String, val centerX: Float, val centerY: Float, val confidence: Float)
    private val recognizer: TextRecognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    suspend fun findText(webView: WebView, query: String): Hit? {
        if (query.isBlank()) return null
        val bitmap = withContext(Dispatchers.Main) {
            if (webView.width <= 0 || webView.height <= 0) return@withContext null
            Bitmap.createBitmap(webView.width, webView.height, Bitmap.Config.ARGB_8888).also { bmp ->
                webView.draw(Canvas(bmp))
            }
        } ?: return null
        try {
            val result = suspendCancellableCoroutine { cont ->
                recognizer.process(InputImage.fromBitmap(bitmap, 0))
                    .addOnSuccessListener { if (cont.isActive) cont.resume(it) }
                    .addOnFailureListener { if (cont.isActive) cont.resumeWithException(it) }
            }
            val wanted = normalize(query)
            val candidates = result.textBlocks.flatMap { block -> block.lines }.mapNotNull { line ->
                val box = line.boundingBox ?: return@mapNotNull null
                val found = normalize(line.text)
                if (found.contains(wanted) || wanted.contains(found)) {
                    Hit(line.text, (box.left + box.right) / 2f, (box.top + box.bottom) / 2f,
                        line.confidence.coerceIn(0f, 1f))
                } else null
            }
            return candidates.maxByOrNull { it.confidence }
        } finally { bitmap.recycle() }
    }

    suspend fun tap(webView: WebView, hit: Hit): Boolean = withContext(Dispatchers.Main) {
        val x = hit.centerX.coerceIn(1f, (webView.width - 1).coerceAtLeast(1).toFloat())
        val y = hit.centerY.coerceIn(1f, (webView.height - 1).coerceAtLeast(1).toFloat())
        val downTime = android.os.SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
        val up = MotionEvent.obtain(downTime, downTime + 80, MotionEvent.ACTION_UP, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
        val accepted = webView.dispatchTouchEvent(down)
        webView.dispatchTouchEvent(up)
        down.recycle(); up.recycle()
        accepted
    }

    private fun normalize(value: String): String = value.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), "").trim()
}
