package com.localskydive.agent.ocr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import com.localskydive.agent.accessibility.OcrBackend
import com.localskydive.agent.accessibility.OcrTextBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure Kotlin (JVM-testable) preprocessing & postprocessing codec for
 * PaddlePaddle PP-OCRv5 Mobile Detection + Arabic PP-OCRv5 Mobile Recognition ONNX models.
 */
object PpOcrV5Codec {
    private val ARABIC_REGEX = Regex("""[\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF\uFB50-\uFDFF\uFE70-\uFEFF]""")
    private val LTR_RUN_REGEX = Regex("""[A-Za-z0-9]+(?:[._:/-][A-Za-z0-9]+)*""")

    /**
     * Parses `character_dict:` list from PaddlePaddle's `inference.yml`.
     * Returns 1-indexed character list (index 0 is CTC blank; trailing space appended if missing).
     */
    fun parseCharacterDictFromYaml(yamlText: String): List<String> {
        val chars = ArrayList<String>(512)
        var inDict = false
        for (rawLine in yamlText.lineSequence()) {
            val trimmed = rawLine.trim()
            if (!inDict) {
                if (trimmed.startsWith("character_dict:")) {
                    inDict = true
                }
                continue
            }
            if (trimmed.isEmpty()) continue
            if (!trimmed.startsWith("-")) {
                // Next top-level YAML key ends character_dict
                break
            }
            val itemRaw = trimmed.removePrefix("-").trimStart()
            val decoded = decodeYamlScalar(itemRaw)
            if (decoded != null) {
                chars.add(decoded)
            }
        }
        // PaddleOCR CTCLabelDecode appends space at the end when use_space_char=true
        if (chars.isNotEmpty() && chars.last() != " ") {
            chars.add(" ")
        }
        return chars
    }

    internal fun decodeYamlScalar(raw: String): String? {
        if (raw.isEmpty()) return null
        if (raw == "''" || raw == "\"\"") return ""
        if (raw.startsWith("'") && raw.endsWith("'") && raw.length >= 2) {
            return raw.substring(1, raw.length - 1).replace("''", "'")
        }
        if (raw.startsWith("\"") && raw.endsWith("\"") && raw.length >= 2) {
            val inner = raw.substring(1, raw.length - 1)
            return inner
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
                .replace("\\n", "\n")
                .replace("\\t", "\t")
        }
        return raw
    }

    /**
     * Greedy CTC decoding over flat logits `[timeSteps * vocabSize]`.
     * Index 0 is blank; indices `1..dict.size` map to `dict[idx - 1]`.
     */
    fun decodeCtc(
        logits: FloatArray,
        timeSteps: Int,
        vocabSize: Int,
        dict: List<String>
    ): Pair<String, Float> {
        if (timeSteps <= 0 || vocabSize <= 1 || dict.isEmpty()) return "" to 0f
        val sb = StringBuilder()
        var prevIdx = -1
        var confSum = 0f
        var confCount = 0
        for (t in 0 until timeSteps) {
            val base = t * vocabSize
            if (base + vocabSize > logits.size) break
            var bestIdx = 0
            var bestVal = logits[base]
            for (v in 1 until vocabSize) {
                val score = logits[base + v]
                if (score > bestVal) {
                    bestVal = score
                    bestIdx = v
                }
            }
            if (bestIdx != 0 && bestIdx != prevIdx) {
                val charIdx = bestIdx - 1
                if (charIdx in dict.indices) {
                    sb.append(dict[charIdx])
                    confSum += bestVal.coerceIn(0f, 1f)
                    confCount++
                }
            }
            prevIdx = bestIdx
        }
        val raw = sb.toString().trim()
        val fixed = fixArabicVisualOrder(raw)
        val avgConf = if (confCount > 0) confSum / confCount else 0f
        return fixed to avgConf
    }

    /**
     * PaddleOCR's Arabic CTC model emits visual left-to-right sequences for RTL Arabic text.
     * When Arabic characters are present, reverse the visual string while keeping embedded
     * Latin/numeric tokens (e.g. "2026", "PDF", "324.1") in left-to-right reading order.
     */
    fun fixArabicVisualOrder(text: String): String {
        if (text.isBlank() || !ARABIC_REGEX.containsMatchIn(text)) return text
        val reversed = text.reversed()
        // Restore any embedded Latin/digit runs that got reversed by whole-line reversal
        return LTR_RUN_REGEX.replace(reversed) { m -> m.value.reversed() }.trim()
    }

    data class RawBox(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val score: Float
    )

    /**
     * Pure-Kotlin DBNet connected-component box extractor (no OpenCV needed!).
     * Finds connected regions above [thresh], filters by mean score >= [boxThresh] and min size,
     * applies unclip expansion around each box, and maps coordinates back to original image pixels.
     */
    fun extractBoxes(
        probMap: FloatArray,
        mapW: Int,
        mapH: Int,
        origW: Int,
        origH: Int,
        thresh: Float = 0.3f,
        boxThresh: Float = 0.52f,
        unclipRatio: Float = 1.45f,
        maxCandidates: Int = 200
    ): List<RawBox> {
        if (mapW <= 0 || mapH <= 0 || probMap.size < mapW * mapH || origW <= 0 || origH <= 0) {
            return emptyList()
        }
        val visited = BooleanArray(mapW * mapH)
        val queue = IntArray(mapW * mapH)
        val out = ArrayList<RawBox>()
        val scaleX = origW.toFloat() / mapW.toFloat()
        val scaleY = origH.toFloat() / mapH.toFloat()

        for (y in 0 until mapH) {
            val rowOff = y * mapW
            for (x in 0 until mapW) {
                val startIdx = rowOff + x
                if (visited[startIdx] || probMap[startIdx] < thresh) continue

                var qHead = 0
                var qTail = 0
                queue[qTail++] = startIdx
                visited[startIdx] = true

                var minX = x
                var maxX = x
                var minY = y
                var maxY = y
                var scoreSum = 0f
                var pixelCount = 0

                while (qHead < qTail) {
                    val cur = queue[qHead++]
                    val cx = cur % mapW
                    val cy = cur / mapW
                    scoreSum += probMap[cur]
                    pixelCount++
                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy

                    // 4-connected neighbors
                    if (cx > 0) {
                        val n = cur - 1
                        if (!visited[n] && probMap[n] >= thresh) {
                            visited[n] = true
                            queue[qTail++] = n
                        }
                    }
                    if (cx + 1 < mapW) {
                        val n = cur + 1
                        if (!visited[n] && probMap[n] >= thresh) {
                            visited[n] = true
                            queue[qTail++] = n
                        }
                    }
                    if (cy > 0) {
                        val n = cur - mapW
                        if (!visited[n] && probMap[n] >= thresh) {
                            visited[n] = true
                            queue[qTail++] = n
                        }
                    }
                    if (cy + 1 < mapH) {
                        val n = cur + mapW
                        if (!visited[n] && probMap[n] >= thresh) {
                            visited[n] = true
                            queue[qTail++] = n
                        }
                    }
                }

                val bw = maxX - minX + 1
                val bh = maxY - minY + 1
                if (bw < 3 || bh < 3 || pixelCount < 9) continue
                val meanScore = scoreSum / pixelCount
                if (meanScore < boxThresh) continue

                // DBNet unclip approximation: expand box outward proportionally to area/perimeter
                val area = (bw * bh).toFloat()
                val perimeter = 2f * (bw + bh).toFloat()
                val expand = (area * (unclipRatio - 1f) / perimeter).coerceIn(1f, min(bw, bh) * 0.8f)
                val padX = (expand * 1.15f)
                val padY = (expand * 1.15f)

                val l = ((minX - padX) * scaleX).roundToInt().coerceIn(0, origW - 1)
                val t = ((minY - padY) * scaleY).roundToInt().coerceIn(0, origH - 1)
                val r = ((maxX + 1 + padX) * scaleX).roundToInt().coerceIn(l + 1, origW)
                val b = ((maxY + 1 + padY) * scaleY).roundToInt().coerceIn(t + 1, origH)
                out.add(RawBox(l, t, r, b, meanScore))
                if (out.size >= maxCandidates) break
            }
            if (out.size >= maxCandidates) break
        }

        // Reading order: top-to-bottom bands (~18px tolerance), then left-to-right within band
        return out.sortedWith(compareBy<RawBox>({ it.top / 18 }, { it.left }))
    }

    /** Formats recognized OCR text boxes into clean reading-order text (with optional pixel coords). */
    fun formatBoxesAsText(boxes: List<OcrTextBox>, includeCoords: Boolean = false): String {
        if (boxes.isEmpty()) return ""
        val sorted = boxes.sortedWith(compareBy<OcrTextBox>({ it.top / 20 }, { it.left }))
        // Group boxes sharing nearly the same vertical band into single lines
        val lines = mutableListOf<MutableList<OcrTextBox>>()
        for (box in sorted) {
            val midY = (box.top + box.bottom) / 2
            val prevLine = lines.lastOrNull()
            if (prevLine != null) {
                val ref = prevLine.first()
                val refMidY = (ref.top + ref.bottom) / 2
                val refH = (ref.bottom - ref.top).coerceAtLeast(16)
                if (kotlin.math.abs(midY - refMidY) <= refH * 0.6f) {
                    prevLine.add(box)
                    continue
                }
            }
            lines.add(mutableListOf(box))
        }
        return lines.joinToString("\n") { line ->
            val hasArabic = line.any { ARABIC_REGEX.containsMatchIn(it.text) }
            val ordered = if (hasArabic) line.sortedByDescending { it.left } else line.sortedBy { it.left }
            if (includeCoords) {
                ordered.joinToString(" | ") { b ->
                    val cx = (b.left + b.right) / 2
                    val cy = (b.top + b.bottom) / 2
                    "\"${b.text}\" @($cx,$cy)"
                }
            } else {
                ordered.joinToString(" ") { it.text }
            }
        }
    }
}

/**
 * On-device PP-OCRv5 Mobile Arabic+English ONNX backend running on bundled `libonnxruntime.so`.
 * Implements [OcrBackend] so it plugs straight into [com.localskydive.agent.accessibility.OnDeviceOcrRegistry]
 * for unlabeled screen controls AND full-screen fast OCR (`ocr_screen`).
 */
class PpOcrV5OnnxBackend(private val appContext: Context) : OcrBackend {
    override val id: String = OcrEngineCatalog.PP_OCRV5_ARABIC_ONNX.id

    private val lock = Any()
    private var detSession: OrtSession? = null
    private var recSession: OrtSession? = null
    private var dict: List<String> = emptyList()

    override fun isAvailable(context: Context): Boolean =
        OcrModelDownloadManager.isPackDownloaded(context, OcrEngineCatalog.PP_OCRV5_ARABIC_ONNX)

    private fun ensureLoaded(): Boolean = synchronized(lock) {
        if (detSession != null && recSession != null && dict.isNotEmpty()) return true
        if (!isAvailable(appContext)) return false
        return try {
            val detFile = OcrModelDownloadManager.getFile(appContext, OcrEngineCatalog.PPOCR_DET_FILE)
            val recFile = OcrModelDownloadManager.getFile(appContext, OcrEngineCatalog.PPOCR_REC_FILE)
            val ymlFile = OcrModelDownloadManager.getFile(appContext, OcrEngineCatalog.PPOCR_DICT_YML_FILE)
            val parsedDict = PpOcrV5Codec.parseCharacterDictFromYaml(ymlFile.readText(Charsets.UTF_8))
            if (parsedDict.isEmpty()) return false
            val env = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(4)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
            }
            detSession = env.createSession(detFile.absolutePath, opts)
            recSession = env.createSession(recFile.absolutePath, opts)
            dict = parsedDict
            true
        } catch (_: Throwable) {
            closeSessions()
            false
        }
    }

    fun closeSessions() = synchronized(lock) {
        runCatching { detSession?.close() }
        runCatching { recSession?.close() }
        detSession = null
        recSession = null
        dict = emptyList()
    }

    override suspend fun recognize(bitmap: Bitmap): List<OcrTextBox> = withContext(Dispatchers.Default) {
        if (!ensureLoaded()) return@withContext emptyList()
        val env = OrtEnvironment.getEnvironment()
        val det = detSession ?: return@withContext emptyList()
        val rec = recSession ?: return@withContext emptyList()
        val charDict = dict

        // Small single-node crops (e.g. UnlabeledNodeOcr icons) skip detection and go straight to recognition
        if (bitmap.height <= 96 && bitmap.width <= 640) {
            val (txt, conf) = recognizeCrop(env, rec, bitmap, charDict)
            return@withContext if (txt.isNotBlank() && conf >= 0.35f) {
                listOf(OcrTextBox(txt, conf, 0, 0, bitmap.width, bitmap.height))
            } else emptyList()
        }

        val boxes = detectTextBoxes(env, det, bitmap)
        if (boxes.isEmpty()) return@withContext emptyList()

        val results = ArrayList<OcrTextBox>(boxes.size)
        for (b in boxes) {
            val cw = (b.right - b.left).coerceAtLeast(1)
            val ch = (b.bottom - b.top).coerceAtLeast(1)
            if (cw < 4 || ch < 4) continue
            val crop = try {
                Bitmap.createBitmap(bitmap, b.left, b.top, cw, ch)
            } catch (_: Throwable) {
                continue
            }
            try {
                val (text, conf) = recognizeCrop(env, rec, crop, charDict)
                if (text.isNotBlank() && conf >= 0.35f) {
                    results.add(OcrTextBox(text, conf, b.left, b.top, b.right, b.bottom))
                }
            } finally {
                if (crop !== bitmap) crop.recycle()
            }
        }
        results
    }

    private fun detectTextBoxes(env: OrtEnvironment, det: OrtSession, bitmap: Bitmap): List<PpOcrV5Codec.RawBox> {
        val origW = bitmap.width
        val origH = bitmap.height
        val maxSide = 960f
        val ratio = if (max(origW, origH) > maxSide) maxSide / max(origW, origH) else 1f
        val targetW = max(32, ((origW * ratio / 32f).roundToInt()) * 32)
        val targetH = max(32, ((origH * ratio / 32f).roundToInt()) * 32)

        val resized = if (targetW == origW && targetH == origH) bitmap
        else Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)

        try {
            val pixels = IntArray(targetW * targetH)
            resized.getPixels(pixels, 0, targetW, 0, 0, targetW, targetH)
            val hw = targetW * targetH
            val inputData = FloatArray(3 * hw)
            // PaddlePaddle Det: BGR channel order with ImageNet mean/std
            val meanB = 0.485f; val meanG = 0.456f; val meanR = 0.406f
            val stdB = 0.229f; val stdG = 0.224f; val stdR = 0.225f
            for (i in 0 until hw) {
                val p = pixels[i]
                val r = ((p shr 16) and 0xFF) / 255f
                val g = ((p shr 8) and 0xFF) / 255f
                val b = (p and 0xFF) / 255f
                inputData[i] = (b - meanB) / stdB
                inputData[hw + i] = (g - meanG) / stdG
                inputData[2 * hw + i] = (r - meanR) / stdR
            }

            val inputName = det.inputNames.first()
            OnnxTensor.createTensor(env, FloatBuffer.wrap(inputData), longArrayOf(1, 3, targetH.toLong(), targetW.toLong())).use { tensor ->
                det.run(mapOf(inputName to tensor)).use { result ->
                    val outTensor = result[0] as OnnxTensor
                    val fb = outTensor.floatBuffer
                    val probMap = FloatArray(fb.remaining())
                    fb.get(probMap)
                    val shape = outTensor.info.shape
                    val outH = if (shape.size >= 4) shape[2].toInt() else targetH
                    val outW = if (shape.size >= 4) shape[3].toInt() else targetW
                    return PpOcrV5Codec.extractBoxes(probMap, outW, outH, origW, origH)
                }
            }
        } finally {
            if (resized !== bitmap) resized.recycle()
        }
    }

    private fun recognizeCrop(
        env: OrtEnvironment,
        rec: OrtSession,
        crop: Bitmap,
        charDict: List<String>
    ): Pair<String, Float> {
        val targetH = 48
        val aspect = crop.width.toFloat() / max(1, crop.height).toFloat()
        val resizedW = max(16, ceil(targetH * aspect).toInt()).coerceAtMost(1280)
        val paddedW = max(320, ((resizedW + 31) / 32) * 32).coerceAtMost(1280)
        val scaled = Bitmap.createScaledBitmap(crop, resizedW, targetH, true)
        try {
            val pixels = IntArray(resizedW * targetH)
            scaled.getPixels(pixels, 0, resizedW, 0, 0, resizedW, targetH)
            val hw = paddedW * targetH
            val inputData = FloatArray(3 * hw) // zero-padded on the right (matches PaddleOCR RecResizeImg)
            for (y in 0 until targetH) {
                val srcRow = y * resizedW
                val dstRow = y * paddedW
                for (x in 0 until resizedW) {
                    val p = pixels[srcRow + x]
                    val r = (((p shr 16) and 0xFF) / 255f - 0.5f) / 0.5f
                    val g = (((p shr 8) and 0xFF) / 255f - 0.5f) / 0.5f
                    val b = ((p and 0xFF) / 255f - 0.5f) / 0.5f
                    val di = dstRow + x
                    inputData[di] = b
                    inputData[hw + di] = g
                    inputData[2 * hw + di] = r
                }
            }
            val inputName = rec.inputNames.first()
            OnnxTensor.createTensor(env, FloatBuffer.wrap(inputData), longArrayOf(1, 3, targetH.toLong(), paddedW.toLong())).use { tensor ->
                rec.run(mapOf(inputName to tensor)).use { result ->
                    val outTensor = result[0] as OnnxTensor
                    val shape = outTensor.info.shape // [1, T, V]
                    if (shape.size < 3) return "" to 0f
                    val timeSteps = shape[1].toInt()
                    val vocabSize = shape[2].toInt()
                    val fb = outTensor.floatBuffer
                    val logits = FloatArray(fb.remaining())
                    fb.get(logits)
                    return PpOcrV5Codec.decodeCtc(logits, timeSteps, vocabSize, charDict)
                }
            }
        } finally {
            if (scaled !== crop) scaled.recycle()
        }
    }
}
