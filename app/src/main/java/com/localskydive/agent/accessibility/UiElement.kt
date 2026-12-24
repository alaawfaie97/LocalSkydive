package com.localskydive.agent.accessibility

import android.graphics.Rect
import com.localskydive.agent.memory.SkillMemoryStore
import com.localskydive.agent.safety.PromptInjectionSanitizer
import com.localskydive.agent.safety.SanitizationReport
import kotlin.math.abs

data class UiElement(
    val index: Int,
    val text: String,
    val contentDescription: String,
    val className: String,
    val viewId: String,
    val bounds: Rect,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val isPassword: Boolean = false,
    val windowId: Int = -1,
    val windowType: Int = 0,
    val isFocused: Boolean = false,
    val isEnabled: Boolean = true,
    val isChecked: Boolean = false,
    val isSelected: Boolean = false,
    val longClickable: Boolean = false,
    val clickableAncestorIndex: Int = -1,
    val actionableBounds: Rect? = null,
    val childCombinedLabel: String = "",
    val depth: Int = 0,
    /** v2.1.0 Node Dump v2 — الحقول الإضافية (hint/state/role/collection/actions/extras). */
    val node: NodeExtras = NodeExtras()
) {
    val displayLabel: String
        get() = when {
            isPassword -> "••••"
            text.isNotBlank() && contentDescription.isNotBlank() && text != contentDescription ->
                "$text ($contentDescription)"
            text.isNotBlank() -> text
            contentDescription.isNotBlank() -> contentDescription
            childCombinedLabel.isNotBlank() -> childCombinedLabel
            else -> ""
        }

    val bestLogLabel: String
        get() = when {
            isPassword -> "••••"
            displayLabel.isNotBlank() -> displayLabel
            viewId.isNotBlank() -> "#$viewId"
            className.isNotBlank() -> className
            else -> "icon"
        }

    val effectiveBounds: Rect
        get() = actionableBounds ?: bounds

    val width: Int
        get() = (bounds.right - bounds.left).coerceAtLeast(0)

    val height: Int
        get() = (bounds.bottom - bounds.top).coerceAtLeast(0)

    val areaPx: Long
        get() = width.toLong() * height.toLong()

    val centerX: Int
        get() = (bounds.left + bounds.right) shr 1

    val centerY: Int
        get() = (bounds.top + bounds.bottom) shr 1

    val tapCenterX: Int
        get() = (effectiveBounds.left + effectiveBounds.right) shr 1

    val tapCenterY: Int
        get() = (effectiveBounds.top + effectiveBounds.bottom) shr 1

    val isActionable: Boolean
        get() = clickable || editable || longClickable || clickableAncestorIndex >= 0

    val effectiveTapIndex: Int
        get() = if (clickable || editable || longClickable) {
            index
        } else if (clickableAncestorIndex >= 0) {
            clickableAncestorIndex
        } else {
            index
        }
}

data class ScreenSnapshot(
    val packageName: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val elements: List<UiElement>,
    val displayId: Int = 0,
    val generation: Long = 0L,
    val windowGeneration: Long = 0L,
    val capturedAtMs: Long = 0L,
    val focusedWindowId: Int = -1,
    val imeVisible: Boolean = false,
    val imeTopPx: Int = -1,
    val activeWindowCount: Int = 1,
    val windowsSummary: String = "",
    /** v2.1.0: WebView ظهر بلا أبناء (Chromium lazy) — يُستحق إعادة قراءة واحدة مؤجلة. */
    val webViewNeedsRetry: Boolean = false,
    /**
     * t_ccadccfb: أُزيلت من هذه اللقطة عناصر قائمة More options **الوهمية** (موجودة في شجرة a11y
     * بينما الشاشة بروفايل بلا قائمة مفتوحة). تُستخدم في حارس النقر
     * حتى لا ينقر الوكيل Done/Block/Report… نقرة عمياء بعد الإزالة.
     */
    val phantomMenuStripped: Boolean = false
) {
    val elementCount: Int
        get() = elements.size

    fun findByIndex(idx: Int): UiElement? = elements.firstOrNull { it.index == idx }

    /**
     * Resolves the true clickable/editable node for an element — if [el] is non-clickable text
     * inside a clickable row/container, returns that clickable ancestor.
     */
    fun findClickableTarget(el: UiElement): UiElement {
        if (el.clickable || el.editable || el.longClickable) return el
        if (el.clickableAncestorIndex >= 0) {
            findByIndex(el.clickableAncestorIndex)?.let { return it }
        }
        return el
    }

    /**
     * Fuzzy Arabic/English matcher over labels, promoted child labels, and viewIds.
     * Passwords are never matched against their contents.
     */
    fun findBestMatch(query: String, requireActionable: Boolean = false): UiElement? {
        val normQuery = normalizeForMatch(query)
        if (normQuery.isEmpty()) return null
        val queryTokens = normQuery.split(' ').filter { it.length >= 2 }

        var bestEl: UiElement? = null
        var bestScore = 0.0

        for (el in elements) {
            if (requireActionable && !el.isActionable) continue
            val normText = if (el.isPassword) "" else normalizeForMatch(el.text)
            val normDesc = if (el.isPassword) "" else normalizeForMatch(el.contentDescription)
            val normChild = if (el.isPassword) "" else normalizeForMatch(el.childCombinedLabel)
            val normLabel = if (el.isPassword) "" else normalizeForMatch(el.displayLabel)
            val normId = normalizeForMatch(el.viewId.replace('_', ' ').replace('-', ' '))
            val rawIdLower = el.viewId.lowercase()

            var score = 0.0
            when {
                normText == normQuery || normDesc == normQuery || normLabel == normQuery -> score = 100.0
                normChild == normQuery && normChild.isNotEmpty() -> score = 96.0
                rawIdLower == normQuery || normId == normQuery -> score = 94.0
                normLabel.startsWith(normQuery) && normLabel.isNotEmpty() -> {
                    score = 72.0 + 14.0 * (normQuery.length.toDouble() / normLabel.length.coerceAtLeast(1))
                }
                normText.contains(normQuery) || normDesc.contains(normQuery) || normLabel.contains(normQuery) -> {
                    val denom = maxOf(normLabel.length, normQuery.length, 1)
                    score = 52.0 + 22.0 * (normQuery.length.toDouble() / denom)
                }
                normId.contains(normQuery) && normId.isNotEmpty() -> score = 48.0
                queryTokens.isNotEmpty() && normLabel.isNotEmpty() -> {
                    val hits = queryTokens.count { normLabel.contains(it) || normId.contains(it) }
                    if (hits > 0) {
                        score = 42.0 * (hits.toDouble() / queryTokens.size)
                    }
                }
            }
            if (score <= 0.0) continue

            if (el.clickable || el.editable) score += 18.0
            else if (el.longClickable) score += 10.0
            else if (el.clickableAncestorIndex >= 0) score += 8.0

            if (!el.isEnabled) score -= 15.0
            if (el.isFocused) score += 4.0

            if (score > bestScore) {
                bestScore = score
                bestEl = el
            }
        }
        return if (bestScore >= 35.0) bestEl else null
    }

    /**
     * Deterministic pure-Kotlin FNV-1a 64-bit structural fingerprint of this screen.
     * Masks password contents and buckets bounds to 16px to resist minor animation jitter.
     */
    fun computeFingerprint(): String {
        var hash = -0x340d631b7bdddcdbL // 14695981039346656037UL offset basis
        fun mixByte(b: Int) {
            hash = (hash xor (b.toLong() and 0xffL)) * 0x100000001b3L
        }
        fun mixString(s: String) {
            for (ch in s) {
                mixByte(ch.code)
                mixByte(ch.code ushr 8)
            }
            mixByte(0x1f)
        }
        fun mixInt(v: Int) {
            mixByte(v)
            mixByte(v ushr 8)
            mixByte(v ushr 16)
            mixByte(v ushr 24)
        }

        mixString(packageName)
        mixInt(displayId)
        mixByte(if (imeVisible) 1 else 0)
        val cap = minOf(elements.size, 160)
        mixInt(cap)
        for (i in 0 until cap) {
            val el = elements[i]
            mixString(el.className)
            mixString(el.viewId)
            mixString(if (el.isPassword) "*" else el.displayLabel.take(64))
            mixInt(el.bounds.left / 16)
            mixInt(el.bounds.top / 16)
            mixInt(el.bounds.right / 16)
            mixInt(el.bounds.bottom / 16)
            var flags = 0
            if (el.clickable) flags = flags or 1
            if (el.editable) flags = flags or 2
            if (el.scrollable) flags = flags or 4
            if (el.isChecked) flags = flags or 8
            if (el.isSelected) flags = flags or 16
            if (el.isEnabled) flags = flags or 32
            if (el.isFocused) flags = flags or 64
            if (el.node.isHeading || el.node.itemIsHeading) flags = flags or 128
            mixByte(flags)
            // Node Dump v2: فقط الحقول الهيكلية الثابتة (موضع الصف/العمود) تدخل البصمة —
            // الحالات المتغيرة (stateDescription/العدادات) لا تولّد بصمات وهمية.
            if (el.node.itemRow >= 0 || el.node.itemCol >= 0) {
                mixInt(el.node.itemRow)
                mixInt(el.node.itemCol)
            }
        }
        return hash.toULong().toString(16).padStart(16, '0')
    }

    /**
     * Returns prioritized, non-overlapping interactive elements that receive numbered Set-of-Mark
     * [index] badges on screenshots. Prefers editable fields, labeled controls, and tight inner
     * targets over huge wrapper containers or duplicate overlapping bounds.
     */
    fun interactiveElementsForSom(maxCount: Int = DEFAULT_SOM_MAX_COUNT): List<UiElement> {
        val screenW = screenWidth.coerceAtLeast(1)
        val screenH = screenHeight.coerceAtLeast(1)
        val screenArea = (screenW.toLong() * screenH.toLong()).toDouble()
        val centerThreshold = maxOf(22, minOf(screenW, screenH) / 40)

        val candidates = elements.filter { el ->
            if (!el.clickable && !el.editable && !el.longClickable) return@filter false
            // Exclude zero-area or giant full-screen containers.
            val area = el.areaPx
            if (area <= 0L) return@filter false
            if (el.width < 6 || el.height < 6) return@filter false
            if (area.toDouble() / screenArea > 0.72) return@filter false
            // Exclude elements strictly outside screen bounds.
            if (el.bounds.right <= 0 || el.bounds.bottom <= 0 ||
                el.bounds.left >= screenW || el.bounds.top >= screenH
            ) {
                return@filter false
            }
            true
        }

        val prioritized = candidates.sortedWith(
            compareByDescending<UiElement> { el ->
                var priority = 0
                if (el.editable) priority += 100
                if (el.isFocused) priority += 20
                if (el.isEnabled) priority += 18
                if (el.displayLabel.isNotBlank()) priority += 40
                if (el.viewId.isNotBlank() && el.viewId != "0_resource_name_obfuscated") priority += 14
                if (el.clickable) priority += 12
                if (el.isChecked || el.isSelected) priority += 6
                priority
            }.thenBy { it.areaPx } // Prefer tight button bounds over oversized parent wrappers
        )

        val chosen = mutableListOf<UiElement>()
        val chosenNormLabels = mutableListOf<String>()

        for (el in prioritized) {
            if (chosen.size >= maxCount) break
            val elNorm = if (el.isPassword) "" else normalizeForMatch(el.displayLabel)
            var duplicate = false
            for (i in chosen.indices) {
                val prev = chosen[i]
                if (prev.windowId != -1 && el.windowId != -1 && prev.windowId != el.windowId) {
                    // Only collapse cross-window if nearly identical box and label
                    if (boundsIoU(prev.bounds, el.bounds) > 0.85 && elNorm == chosenNormLabels[i]) {
                        duplicate = true
                        break
                    }
                    continue
                }
                val dx = abs(prev.centerX - el.centerX)
                val dy = abs(prev.centerY - el.centerY)
                val iou = boundsIoU(prev.bounds, el.bounds)
                if (dx <= centerThreshold && dy <= centerThreshold) {
                    // Same visual center: keep the higher-priority one we already picked.
                    duplicate = true
                    break
                }
                if (iou >= 0.72) {
                    duplicate = true
                    break
                }
                if (iou >= 0.45 && elNorm.isNotEmpty() && elNorm == chosenNormLabels[i]) {
                    duplicate = true
                    break
                }
            }
            if (!duplicate) {
                chosen.add(el)
                chosenNormLabels.add(elNorm)
            }
        }
        return chosen.sortedBy { it.index }
    }

    /**
     * Scans all UI element text/contentDescription fields for indirect prompt injection attempts.
     */
    fun scanPromptInjections(enabled: Boolean = true): SanitizationReport {
        if (!enabled) return SanitizationReport(0, emptyList())
        val samples = mutableListOf<String>()
        var count = 0
        for (el in elements) {
            if (el.isPassword) continue
            val raw = listOf(el.text, el.contentDescription, el.childCombinedLabel, el.node.scannableText())
                .filter { it.isNotBlank() }
                .joinToString(" ")
            if (raw.isBlank()) continue
            val res = PromptInjectionSanitizer.sanitizeScreenText(raw, enabled = true)
            if (res.flagged) {
                count++
                if (samples.size < 4) {
                    samples.add("${res.reason}: ${raw.take(48)}")
                }
            }
        }
        return SanitizationReport(count, samples)
    }

    /**
     * Compact UI tree with normalized 0..1000 coordinates matching Sico-GUI / Qwen-VL / Gemini scale.
     * Includes icon-only clickable buttons (which receive matching [index] badges on the screenshot),
     * promoted container labels, window context, IME state, and ancestor click links.
     * Masks password fields and optionally sanitizes untrusted UI text against prompt injection.
     */
    fun toCompactPromptText(
        maxElements: Int = DEFAULT_PROMPT_MAX_ELEMENTS,
        sanitizePromptInjection: Boolean = true,
        includeDeepFields: Boolean = true,
        readingOrderSort: Boolean = true
    ): String {
        val sb = StringBuilder()
        val headerExtras = buildString {
            if (displayId != 0) append(" (VirtualDisplay #$displayId)")
            if (imeVisible) append(" [IME_OPEN]")
            if (windowsSummary.isNotBlank()) append(" | Windows: $windowsSummary")
            if (webViewNeedsRetry) append(" | WebView=empty (retry suggested)")
        }
        sb.appendLine("App: $packageName$headerExtras")
        val w = screenWidth.coerceAtLeast(1)
        val h = screenHeight.coerceAtLeast(1)
        val somIds = interactiveElementsForSom(DEFAULT_SOM_MAX_COUNT).map { it.index }.toHashSet()
        val extrasSanitizer: (String) -> String = if (sanitizePromptInjection) {
            { raw -> PromptInjectionSanitizer.sanitizeScreenText(raw, enabled = true).text }
        } else {
            { raw -> raw }
        }

        class Rendered(val el: UiElement, val line: String)

        val rendered = ArrayList<Rendered>()
        var count = 0
        for (el in elements) {
            if (count >= maxElements) break
            val rawSource = if (el.isPassword) {
                "••••"
            } else {
                val cleanRaw = el.displayLabel.replace("\n", " ").trim().take(76)
                if (sanitizePromptInjection && cleanRaw.isNotBlank()) {
                    PromptInjectionSanitizer.sanitizeScreenText(cleanRaw, enabled = true).text.take(58)
                } else {
                    cleanRaw.take(58)
                }
            }
            val idHint = if (el.viewId.isNotBlank() && el.viewId != "0_resource_name_obfuscated") {
                "#${el.viewId}"
            } else {
                ""
            }
            val isMarkedIcon = el.index in somIds
            val label = when {
                rawSource.isNotBlank() && idHint.isNotBlank() && (el.clickable || el.editable) -> "$rawSource $idHint"
                rawSource.isNotBlank() -> rawSource
                idHint.isNotBlank() && (el.clickable || el.editable) -> idHint
                isMarkedIcon -> "icon"
                else -> ""
            }
            if (label.isBlank() && !el.editable) continue
            val deep = includeDeepFields
            val flags = buildString {
                if (el.clickable) append('C')
                if (el.longClickable && !el.clickable) append('L')
                if (el.editable) append('E')
                if (el.isPassword) append('P')
                if (el.isFocused && el.editable) append('F')
                if (el.isChecked) append('X')
                if (!el.isEnabled) append('D')
                if (deep && (el.node.isHeading || el.node.itemIsHeading)) append('H')
                if (!el.clickable && !el.editable && el.clickableAncestorIndex >= 0) {
                    append("^${el.clickableAncestorIndex}")
                }
            }
            val nx = (el.centerX * 1000) / w
            val ny = (el.centerY * 1000) / h
            val extras = if (deep && !el.isPassword) {
                DeepReading.promptExtras(el, sanitize = extrasSanitizer)
            } else {
                ""
            }
            rendered.add(Rendered(el, "[${el.index}]($flags)\"$label\"@$nx,$ny$extras"))
            count++
        }

        // v2.1.0: ترتيب القراءة (RTL/LTR) لإخراج البرومبت فقط — الفهارس [n] تبقى كما هي للـSoM/النقر.
        val ordered = if (readingOrderSort && rendered.size > 1) {
            val byIndex = rendered.associateBy { it.el.index }
            val rtl = ReadingOrder.detectRtl(
                rendered.asSequence().map { it.el.displayLabel }.filter { it.isNotBlank() }.take(8)
            )
            val items = rendered.map {
                ReadingItem(
                    index = it.el.index,
                    left = it.el.bounds.left,
                    top = it.el.bounds.top,
                    right = it.el.bounds.right,
                    bottom = it.el.bounds.bottom,
                    label = it.el.displayLabel
                )
            }
            ReadingOrder.sort(items, rtl).mapNotNull { byIndex[it.index] }
        } else {
            rendered
        }
        for (r in ordered) sb.appendLine(r.line)
        return sb.toString()
    }

    companion object {
        const val DEFAULT_SOM_MAX_COUNT = 55
        const val DEFAULT_PROMPT_MAX_ELEMENTS = 90

        internal fun normalizeForMatch(raw: String): String {
            if (raw.isBlank()) return ""
            return SkillMemoryStore.normalizeArabicLite(raw)
                .replace(Regex("""\s+"""), " ")
                .trim()
        }

        internal fun boundsIoU(a: Rect, b: Rect): Double {
            val interLeft = maxOf(a.left, b.left)
            val interTop = maxOf(a.top, b.top)
            val interRight = minOf(a.right, b.right)
            val interBottom = minOf(a.bottom, b.bottom)
            val interW = (interRight - interLeft).coerceAtLeast(0).toLong()
            val interH = (interBottom - interTop).coerceAtLeast(0).toLong()
            val interArea = interW * interH
            if (interArea <= 0L) return 0.0
            val areaA = (a.right - a.left).coerceAtLeast(0).toLong() * (a.bottom - a.top).coerceAtLeast(0).toLong()
            val areaB = (b.right - b.left).coerceAtLeast(0).toLong() * (b.bottom - b.top).coerceAtLeast(0).toLong()
            val unionArea = areaA + areaB - interArea
            if (unionArea <= 0L) return 0.0
            return interArea.toDouble() / unionArea.toDouble()
        }
    }
}
