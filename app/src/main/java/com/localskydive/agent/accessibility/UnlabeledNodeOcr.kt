package com.localskydive.agent.accessibility

import android.content.Context
import android.graphics.Bitmap
import com.localskydive.agent.safety.PromptInjectionSanitizer
import java.io.File

/**
 * Recognized OCR text region returned by an optional on-device [OcrBackend].
 */
data class OcrTextBox(
    val text: String,
    val confidence: Float,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
)

/**
 * Pluggable OCR backend interface (zero bundled native `.so` or Maven deps in the APK).
 */
interface OcrBackend {
    val id: String
    fun isAvailable(context: Context): Boolean
    suspend fun recognize(bitmap: Bitmap): List<OcrTextBox>
}

/**
 * Selects visible, actionable, unlabeled nodes (Coati strategy) so OCR only inspects
 * icon-only / unlabeled controls instead of wasting compute on the whole screenshot.
 */
object UnlabeledNodeSelector {
    const val DEFAULT_MAX_CANDIDATES = 8
    const val DEFAULT_MIN_DIMENSION_PX = 24

    fun selectCandidates(
        snapshot: ScreenSnapshot,
        maxCandidates: Int = DEFAULT_MAX_CANDIDATES,
        minDimensionPx: Int = DEFAULT_MIN_DIMENSION_PX
    ): List<UiElement> {
        val cap = maxCandidates.coerceAtLeast(0)
        if (cap == 0) return emptyList()
        val minDim = minDimensionPx.coerceAtLeast(1)
        val screenW = snapshot.screenWidth
        val screenH = snapshot.screenHeight

        return snapshot.elements
            .asSequence()
            .filter { el ->
                if (el.isPassword || el.editable) return@filter false
                if (!el.clickable && !el.longClickable) return@filter false
                if (el.text.isNotBlank() || el.contentDescription.isNotBlank()) return@filter false
                // Use pure-Kotlin width/height properties so JVM tests work without Robolectric Rect stubs.
                if (el.width < minDim || el.height < minDim) return@filter false
                if (screenW > 0 && screenH > 0) {
                    if (el.bounds.right <= 0 || el.bounds.bottom <= 0 ||
                        el.bounds.left >= screenW || el.bounds.top >= screenH
                    ) {
                        return@filter false
                    }
                }
                true
            }
            .take(cap)
            .toList()
    }
}

/**
 * Merges OCR-recognized text back into unlabeled [UiElement]s ONLY after sanitizing through
 * [PromptInjectionSanitizer], preserving element order, bounds, and existing labels.
 */
object OcrResultMerger {
    fun mergeIntoSnapshot(
        snapshot: ScreenSnapshot,
        recognizedByIndex: Map<Int, String>
    ): ScreenSnapshot {
        if (recognizedByIndex.isEmpty() || snapshot.elements.isEmpty()) return snapshot

        var changed = false
        val updated = snapshot.elements.map { el ->
            if (el.isPassword || el.editable) return@map el
            if (el.text.isNotBlank() || el.contentDescription.isNotBlank()) return@map el
            val raw = recognizedByIndex[el.index]?.trim().orEmpty()
            if (raw.isBlank()) return@map el

            val sanitized = PromptInjectionSanitizer.sanitizeScreenText(raw, enabled = true)
            val safeText = sanitized.text.trim()
            if (safeText.isBlank()) return@map el

            changed = true
            el.copy(contentDescription = safeText)
        }
        return if (changed) snapshot.copy(elements = updated) else snapshot
    }
}

/**
 * Registry for optional on-device OCR backends (e.g., user-downloaded PaddleOCR Arabic ONNX).
 * Ships with no bundled native library so the APK stays lean and 16KB-aligned on Android 17.
 */
object OnDeviceOcrRegistry {
    const val OCR_MODEL_DIR = "ocr"
    const val PADDLE_ARABIC_MODEL_FILENAME = "arabic_PP-OCRv5_mobile_rec.onnx"

    private val backends = LinkedHashMap<String, OcrBackend>()

    fun modelFile(context: Context): File =
        File(File(context.filesDir, OCR_MODEL_DIR), PADDLE_ARABIC_MODEL_FILENAME)

    fun hasModelFile(context: Context): Boolean = try {
        val f = modelFile(context)
        f.exists() && f.isFile && f.length() > 0L
    } catch (_: Throwable) {
        false
    }

    @Synchronized
    fun registerBackend(backend: OcrBackend) {
        backends[backend.id] = backend
    }

    @Synchronized
    fun unregisterBackend(id: String) {
        backends.remove(id)
    }

    @Synchronized
    fun clearBackends() {
        backends.clear()
    }

    @Synchronized
    fun activeBackend(context: Context): OcrBackend? {
        for (backend in backends.values) {
            val available = try {
                backend.isAvailable(context)
            } catch (_: Throwable) {
                false
            }
            if (available) return backend
        }
        return null
    }
}
