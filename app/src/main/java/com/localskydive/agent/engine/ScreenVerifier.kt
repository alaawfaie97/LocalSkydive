package com.localskydive.agent.engine

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure Kotlin (zero Android dependencies) screen intelligence engine:
 * - Screen fingerprinting & structural diffing (ignores ticking status bar clock/battery noise)
 * - Smart Arabic/English fuzzy element matching with clickable-ancestor promotion
 * - Action stagnation, oscillation & loop detection with strategy escalation
 * - Crowded/unlabeled UI region detector for adaptive zoom-crop inspection
 * - Coordinate sanitizer & safe-bounds validator (status bar, nav bar, overlay exclusion)
 * - Adaptive screenshot quality planner (fast 540px local NPU vs sharp 768-900px cloud VLM)
 */
object ScreenVerifier {

    data class BoundsBox(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    ) {
        val width: Int get() = max(0, right - left)
        val height: Int get() = max(0, bottom - top)
        val centerX: Int get() = left + width / 2
        val centerY: Int get() = top + height / 2
        val area: Long get() = width.toLong() * height.toLong()
        val isEmpty: Boolean get() = width <= 0 || height <= 0

        fun contains(x: Int, y: Int, margin: Int = 0): Boolean =
            !isEmpty &&
                x >= left - margin && x <= right + margin &&
                y >= top - margin && y <= bottom + margin

        fun containsBox(other: BoundsBox, slack: Int = 4): Boolean =
            !isEmpty && !other.isEmpty &&
                other.left >= left - slack && other.top >= top - slack &&
                other.right <= right + slack && other.bottom <= bottom + slack

        fun intersects(other: BoundsBox): Boolean =
            !isEmpty && !other.isEmpty &&
                left < other.right && right > other.left &&
                top < other.bottom && bottom > other.top
    }

    data class ElementView(
        val index: Int,
        val label: String,
        val text: String = "",
        val contentDescription: String = "",
        val viewId: String = "",
        val className: String = "",
        val bounds: BoundsBox,
        val clickable: Boolean = false,
        val editable: Boolean = false,
        val scrollable: Boolean = false,
        val isPassword: Boolean = false,
        val clickableAncestorIndex: Int = -1
    ) {
        val isActionable: Boolean get() = clickable || editable
        val effectiveLabel: String
            get() = when {
                isPassword -> ""
                label.isNotBlank() -> label
                text.isNotBlank() && contentDescription.isNotBlank() && text != contentDescription ->
                    "$text ($contentDescription)"
                text.isNotBlank() -> text
                contentDescription.isNotBlank() -> contentDescription
                else -> ""
            }
        val viewIdTail: String
            get() = viewId.substringAfterLast('/').trim().lowercase()
        val hasMeaningfulViewId: Boolean
            get() = viewIdTail.isNotBlank() &&
                !viewIdTail.contains("0_resource_name_obfuscated") &&
                !viewIdTail.contains("obfuscated")
    }

    data class SnapshotView(
        val packageName: String,
        val screenWidth: Int,
        val screenHeight: Int,
        val elements: List<ElementView>,
        val displayId: Int = 0,
        val generation: Long = 0L,
        val windowCount: Int = 1
    )

    data class DiffResult(
        val score: Double,
        val changed: Boolean,
        val packageChanged: Boolean,
        val windowCountChanged: Boolean,
        val labelDelta: Double,
        val layoutDelta: Double,
        val addedLabels: List<String>,
        val removedLabels: List<String>,
        val summary: String
    )

    enum class MatchSource {
        EXACT_INDEX,
        INDEX_PROMOTED_ANCESTOR,
        EXACT_LABEL,
        FUZZY_LABEL,
        VIEW_ID,
        COORDINATE_HIT,
        COORDINATE_NEAREST
    }

    data class ResolvedTarget(
        val element: ElementView,
        val matchSource: MatchSource,
        val confidence: Double,
        val tapX: Int,
        val tapY: Int,
        val usedAncestorFallback: Boolean,
        val note: String
    )

    data class ActionRecord(
        val screenFingerprint: String,
        val actionKind: String,
        val targetKey: String,
        val x: Int = -1,
        val y: Int = -1,
        val producedChange: Boolean = true,
        val timestampMs: Long = 0L
    )

    enum class LoopEscalation {
        NONE,
        TRY_ANCESTOR_OR_COORD,
        TRY_LONG_PRESS_OR_ZOOM,
        TRY_SCROLL_OR_BACK,
        FORCE_RETHINK,
        STOP_STAGNANT
    }

    data class LoopStatus(
        val isLooping: Boolean,
        val repeatCount: Int,
        val unchangedStreak: Int,
        val escalation: LoopEscalation,
        val warningMessage: String
    )

    data class CrowdedRegion(
        val leftNorm: Float,
        val topNorm: Float,
        val rightNorm: Float,
        val bottomNorm: Float,
        val elementCount: Int,
        val unlabeledCount: Int,
        val densityScore: Double,
        val reason: String
    )

    data class CoordCheck(
        val rawX: Float,
        val rawY: Float,
        val clampedX: Float,
        val clampedY: Float,
        val wasClamped: Boolean,
        val inStatusBar: Boolean,
        val inNavBar: Boolean,
        val inOverlayExclusion: Boolean,
        val isSafe: Boolean,
        val warning: String
    )

    data class ElementSearchHit(
        val element: ElementView,
        val score: Double,
        val reason: String
    )

    data class ScreenshotSpec(
        val maxWidth: Int,
        val jpegQuality: Int,
        val reason: String
    )

    private val zeroWidthAndBidiRegex = Regex("""[\u200B-\u200F\u202A-\u202E\u2066-\u2069\uFEFF]""")
    private val arabicDiacriticsRegex = Regex("""[\u064B-\u065F\u0670\u0640]""")
    private val nonWordRegex = Regex("""[^\p{L}\p{N}\s]+""")
    private val multiSpaceRegex = Regex("""\s+""")
    private val transientClockOrPctRegex = Regex("""^(?:\d{1,2}:\d{2}(?:\s*[ap]m)?|\d{1,3}%|[45]g|lte|wi-?fi)$""", RegexOption.IGNORE_CASE)

    /**
     * Normalizes Arabic & English labels for robust fuzzy comparison:
     * strips diacritics, tatweel, bidi/zero-width marks, unifies hamza/alef/ta-marbuta/yaa,
     * removes punctuation, and lowercases.
     */
    fun normalizeText(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val stripped = raw
            .replace(zeroWidthAndBidiRegex, "")
            .replace(arabicDiacriticsRegex, "")
            .lowercase()
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
            .replace('ٱ', 'ا')
            .replace('ة', 'ه')
            .replace('ى', 'ي')
            .replace('ؤ', 'و')
            .replace('ئ', 'ي')
        return stripped
            .replace(nonWordRegex, " ")
            .replace(multiSpaceRegex, " ")
            .trim()
    }

    /** True when an element is purely transient system status-bar chrome (clock, battery %). */
    private fun isStatusBarNoise(el: ElementView, screenH: Int): Boolean {
        if (screenH <= 0 || el.bounds.isEmpty) return false
        if (el.bounds.bottom > (screenH * 0.055f).toInt()) return false
        val lbl = el.effectiveLabel.trim()
        return lbl.isBlank() || transientClockOrPctRegex.matches(lbl)
    }

    /**
     * Stable structural fingerprint of the screen that ignores ticking status-bar clocks
     * and battery percentages while capturing dialogs, scroll shifts, and interactive content.
     */
    fun fingerprint(snapshot: SnapshotView): String {
        val h = snapshot.screenHeight.coerceAtLeast(1)
        val w = snapshot.screenWidth.coerceAtLeast(1)
        val tokens = ArrayList<String>(snapshot.elements.size)
        for (el in snapshot.elements) {
            if (isStatusBarNoise(el, h)) continue
            val normLabel = normalizeText(el.effectiveLabel).take(28)
            val id = if (el.hasMeaningfulViewId) el.viewIdTail.take(24) else ""
            if (normLabel.isBlank() && id.isBlank() && !el.isActionable) continue
            val bx = if (!el.bounds.isEmpty) (el.bounds.centerX * 20) / w else -1
            val by = if (!el.bounds.isEmpty) (el.bounds.centerY * 20) / h else -1
            tokens.add("${if (el.isActionable) "A" else "T"}:$normLabel#$id@$bx,$by")
        }
        val contentHash = tokens.sorted().joinToString("|").hashCode()
        val countBucket = (tokens.size + 1) / 2
        return "${snapshot.packageName}|d${snapshot.displayId}|w${snapshot.windowCount}|n$countBucket|h${Integer.toHexString(contentHash)}"
    }

    /**
     * Computes a structural diff score in [0.0, 1.0] between two snapshots.
     * Detects package switches, dialogs/sheets opening (window count delta), label changes,
     * viewId changes, and spatial scrolling of identical/unlabeled lists.
     */
    fun computeChangeScore(
        before: SnapshotView,
        after: SnapshotView,
        changeThreshold: Double = 0.08
    ): DiffResult {
        val packageChanged = before.packageName != after.packageName
        val windowCountChanged = before.windowCount != after.windowCount

        val beforeLabels = linkedMapOf<String, String>()
        val afterLabels = linkedMapOf<String, String>()
        val beforeIds = HashSet<String>()
        val afterIds = HashSet<String>()
        val beforeLayout = HashSet<String>()
        val afterLayout = HashSet<String>()

        fun collect(
            snap: SnapshotView,
            labelsOut: MutableMap<String, String>,
            idsOut: MutableSet<String>,
            layoutOut: MutableSet<String>
        ) {
            val w = snap.screenWidth.coerceAtLeast(1)
            val h = snap.screenHeight.coerceAtLeast(1)
            for (el in snap.elements) {
                if (isStatusBarNoise(el, h)) continue
                val rawLbl = el.effectiveLabel.trim()
                val normLbl = normalizeText(rawLbl)
                if (normLbl.isNotBlank() && !labelsOut.containsKey(normLbl)) {
                    labelsOut[normLbl] = rawLbl.take(48)
                }
                if (el.hasMeaningfulViewId) {
                    idsOut.add(el.viewIdTail)
                }
                if (el.isActionable && !el.bounds.isEmpty) {
                    val nx = (el.bounds.centerX * 25) / w
                    val ny = (el.bounds.centerY * 25) / h
                    layoutOut.add("${normLbl.take(16)}@$nx,$ny")
                }
            }
        }

        collect(before, beforeLabels, beforeIds, beforeLayout)
        collect(after, afterLabels, afterIds, afterLayout)

        val addedKeys = afterLabels.keys - beforeLabels.keys
        val removedKeys = beforeLabels.keys - afterLabels.keys
        val addedDisplay = addedKeys.take(6).mapNotNull { afterLabels[it] }
        val removedDisplay = removedKeys.take(6).mapNotNull { beforeLabels[it] }

        val labelDelta = jaccardDistance(beforeLabels.keys, afterLabels.keys)
        val idDelta = jaccardDistance(beforeIds, afterIds)
        val layoutDelta = jaccardDistance(beforeLayout, afterLayout)
        val maxCount = max(before.elements.size, after.elements.size).coerceAtLeast(1)
        val countDelta = abs(before.elements.size - after.elements.size).toDouble() / maxCount.toDouble()

        val rawScore = when {
            packageChanged -> 1.0
            else -> {
                val weighted = (0.48 * labelDelta) + (0.27 * layoutDelta) + (0.15 * idDelta) + (0.10 * countDelta)
                val winBoost = if (windowCountChanged) 0.35 else 0.0
                (weighted + winBoost).coerceIn(0.0, 1.0)
            }
        }

        val changed = packageChanged || windowCountChanged || rawScore >= changeThreshold
        val pct = (rawScore * 100.0).toInt()
        val summary = when {
            packageChanged ->
                "App switched: ${before.packageName} -> ${after.packageName} (change=$pct%)"
            !changed ->
                "Screen UNCHANGED (change=$pct%, 0 meaningful diff)"
            addedDisplay.isNotEmpty() ->
                "Screen changed ($pct%) — appeared: [${addedDisplay.take(4).joinToString(", ")}]"
            windowCountChanged ->
                "Dialog/overlay changed (windows ${before.windowCount} -> ${after.windowCount}, change=$pct%)"
            else ->
                "Screen layout changed ($pct%)"
        }

        return DiffResult(
            score = rawScore,
            changed = changed,
            packageChanged = packageChanged,
            windowCountChanged = windowCountChanged,
            labelDelta = labelDelta,
            layoutDelta = layoutDelta,
            addedLabels = addedDisplay,
            removedLabels = removedDisplay,
            summary = summary
        )
    }

    /**
     * Resolves the best actionable target element using index, viewId, fuzzy Arabic/English label,
     * and/or normalized (0..1000 or 0..1) or pixel coordinates. Automatically promotes non-clickable
     * text labels to their clickable ancestor/container so taps don't land on dead labels.
     */
    fun resolveTarget(
        snapshot: SnapshotView,
        index: Int? = null,
        label: String? = null,
        viewId: String? = null,
        xNorm: Float? = null,
        yNorm: Float? = null
    ): ResolvedTarget? {
        val byIndex = snapshot.elements.associateBy { it.index }
        val normQueryLabel = normalizeText(label)
        val normQueryId = viewId?.substringAfterLast('/')?.trim()?.lowercase().orEmpty()
            .takeIf { it.isNotBlank() && !it.contains("obfuscated") }.orEmpty()

        // 1) Explicit index (verified against optional label/viewId to catch stale indices!)
        if (index != null) {
            val el = byIndex[index]
            if (el != null) {
                val labelConsistent = normQueryLabel.isBlank() ||
                    similarityScore(normQueryLabel, normalizeText(el.effectiveLabel)) >= 0.45
                val idConsistent = normQueryId.isBlank() ||
                    el.viewIdTail.contains(normQueryId)
                if (labelConsistent && idConsistent) {
                    val promoted = promoteToActionable(snapshot, el, byIndex)
                    val usedAncestor = promoted.index != el.index
                    return ResolvedTarget(
                        element = promoted,
                        matchSource = if (usedAncestor) MatchSource.INDEX_PROMOTED_ANCESTOR else MatchSource.EXACT_INDEX,
                        confidence = if (usedAncestor) 0.94 else 1.0,
                        tapX = resolveCenterX(promoted, el),
                        tapY = resolveCenterY(promoted, el),
                        usedAncestorFallback = usedAncestor,
                        note = if (usedAncestor) {
                            "Promoted non-clickable [${el.index}] to clickable parent [${promoted.index}]"
                        } else {
                            "Matched exact badge [${el.index}]"
                        }
                    )
                }
            }
        }

        // 2) Partial viewId match (for non-obfuscated resource ids)
        if (normQueryId.isNotBlank()) {
            val idMatch = snapshot.elements
                .filter { it.hasMeaningfulViewId && it.viewIdTail.contains(normQueryId) }
                .sortedWith(
                    compareByDescending<ElementView> { it.isActionable }
                        .thenByDescending { it.viewIdTail == normQueryId }
                        .thenBy { it.bounds.area }
                )
                .firstOrNull()
            if (idMatch != null) {
                val promoted = promoteToActionable(snapshot, idMatch, byIndex)
                val usedAncestor = promoted.index != idMatch.index
                return ResolvedTarget(
                    element = promoted,
                    matchSource = MatchSource.VIEW_ID,
                    confidence = if (idMatch.viewIdTail == normQueryId) 0.95 else 0.84,
                    tapX = resolveCenterX(promoted, idMatch),
                    tapY = resolveCenterY(promoted, idMatch),
                    usedAncestorFallback = usedAncestor,
                    note = "Matched viewId '#${idMatch.viewIdTail}'" +
                        if (usedAncestor) " -> parent [${promoted.index}]" else ""
                )
            }
        }

        // 3) Exact then fuzzy Arabic/English label match
        if (normQueryLabel.isNotBlank()) {
            val hits = findElements(snapshot, label!!, maxResults = 5)
            val best = hits.firstOrNull()
            if (best != null && best.score >= 0.60) {
                val promoted = promoteToActionable(snapshot, best.element, byIndex)
                val usedAncestor = promoted.index != best.element.index
                val isExact = normalizeText(best.element.effectiveLabel) == normQueryLabel
                return ResolvedTarget(
                    element = promoted,
                    matchSource = if (isExact) MatchSource.EXACT_LABEL else MatchSource.FUZZY_LABEL,
                    confidence = best.score.coerceIn(0.0, 1.0),
                    tapX = resolveCenterX(promoted, best.element),
                    tapY = resolveCenterY(promoted, best.element),
                    usedAncestorFallback = usedAncestor,
                    note = if (usedAncestor) {
                        "${best.reason} -> clickable parent [${promoted.index}]"
                    } else {
                        best.reason
                    }
                )
            }
        }

        // 4) Coordinate match (supports 0..1, 0..1000 normalized, or pixel coords)
        if (xNorm != null && yNorm != null && xNorm >= 0f && yNorm >= 0f) {
            val (pxF, pyF) = normalizeToPixels(xNorm, yNorm, snapshot.screenWidth, snapshot.screenHeight)
            val px = pxF.toInt()
            val py = pyF.toInt()
            val containing = snapshot.elements.filter { el ->
                !el.bounds.isEmpty && el.bounds.contains(px, py) &&
                    (el.isActionable || el.effectiveLabel.isNotBlank() || el.hasMeaningfulViewId)
            }
            if (containing.isNotEmpty()) {
                val chosen = containing
                    .filter { it.isActionable || it.effectiveLabel.isNotBlank() }
                    .ifEmpty { containing }
                    .sortedWith(
                        compareByDescending<ElementView> { it.isActionable }
                            .thenBy { it.bounds.area }
                    )
                    .first()
                val promoted = promoteToActionable(snapshot, chosen, byIndex)
                val usedAncestor = promoted.index != chosen.index
                return ResolvedTarget(
                    element = promoted,
                    matchSource = MatchSource.COORDINATE_HIT,
                    confidence = if (promoted.isActionable) 0.85 else 0.65,
                    tapX = px,
                    tapY = py,
                    usedAncestorFallback = usedAncestor,
                    note = "Hit [${chosen.index}] at ($px,$py)" +
                        if (usedAncestor) " -> clickable parent [${promoted.index}]" else ""
                )
            }
            val maxDist = max(80, (snapshot.screenWidth * 0.08f).toInt()).toLong()
            val maxDistSq = maxDist * maxDist
            val nearest = snapshot.elements
                .filter { it.isActionable && !it.bounds.isEmpty }
                .map { el ->
                    val dx = (el.bounds.centerX - px).toLong()
                    val dy = (el.bounds.centerY - py).toLong()
                    el to (dx * dx + dy * dy)
                }
                .filter { it.second <= maxDistSq }
                .minByOrNull { it.second }
                ?.first
            if (nearest != null) {
                return ResolvedTarget(
                    element = nearest,
                    matchSource = MatchSource.COORDINATE_NEAREST,
                    confidence = 0.62,
                    tapX = nearest.bounds.centerX,
                    tapY = nearest.bounds.centerY,
                    usedAncestorFallback = false,
                    note = "Snapped near ($px,$py) to actionable [${nearest.index}]"
                )
            }
        }

        return null
    }

    /**
     * Searches the UI tree using Arabic/English fuzzy normalization, returning top matches
     * ordered by relevance (and preferring clickable/editable items on ties).
     */
    fun findElements(
        snapshot: SnapshotView,
        query: String,
        maxResults: Int = 8
    ): List<ElementSearchHit> {
        val normQ = normalizeText(query)
        if (normQ.isBlank()) return emptyList()
        val hits = ArrayList<ElementSearchHit>()
        for (el in snapshot.elements) {
            if (el.isPassword) continue
            val normLabel = normalizeText(el.effectiveLabel)
            val normId = if (el.hasMeaningfulViewId) normalizeText(el.viewIdTail.replace('_', ' ')) else ""
            val labelScore = if (normLabel.isNotBlank()) similarityScore(normQ, normLabel) else 0.0
            val idScore = if (normId.isNotBlank()) similarityScore(normQ, normId) * 0.85 else 0.0
            var score = max(labelScore, idScore)
            if (score < 0.48) continue
            if (el.isActionable) score = (score + 0.06).coerceAtMost(1.0)
            val reason = when {
                normLabel == normQ -> "Exact match \"${el.effectiveLabel.take(40)}\""
                labelScore >= 0.82 -> "Strong match \"${el.effectiveLabel.take(40)}\""
                idScore >= labelScore -> "ViewId match \"#${el.viewIdTail}\""
                else -> "Fuzzy match \"${el.effectiveLabel.take(40)}\""
            }
            hits.add(ElementSearchHit(el, score, reason))
        }
        return hits
            .sortedWith(
                compareByDescending<ElementSearchHit> { it.score }
                    .thenByDescending { it.element.isActionable }
                    .thenBy { it.element.bounds.area }
            )
            .take(maxResults)
    }

    /**
     * Promotes a non-clickable text element to its clickable ancestor (explicit index first,
     * else smallest enclosing actionable box that isn't a full-screen container).
     */
    fun promoteToActionable(
        snapshot: SnapshotView,
        target: ElementView,
        byIndex: Map<Int, ElementView> = snapshot.elements.associateBy { it.index }
    ): ElementView {
        if (target.isActionable) return target
        if (target.clickableAncestorIndex >= 0) {
            byIndex[target.clickableAncestorIndex]?.let { anc ->
                if (anc.isActionable && !isGiantContainer(anc, snapshot.screenWidth, snapshot.screenHeight)) {
                    return anc
                }
            }
        }
        if (target.bounds.isEmpty) return target
        return snapshot.elements
            .filter {
                it.index != target.index &&
                    it.isActionable &&
                    !isGiantContainer(it, snapshot.screenWidth, snapshot.screenHeight) &&
                    it.bounds.containsBox(target.bounds)
            }
            .minByOrNull { it.bounds.area }
            ?: target
    }

    /**
     * Finds a clickable ancestor strictly larger than the failed element (for self-healing tap recovery).
     */
    fun findFallbackClickableParent(snapshot: SnapshotView, element: ElementView): ElementView? {
        val byIndex = snapshot.elements.associateBy { it.index }
        if (element.clickableAncestorIndex >= 0 && element.clickableAncestorIndex != element.index) {
            byIndex[element.clickableAncestorIndex]?.let { anc ->
                if (anc.isActionable && !isGiantContainer(anc, snapshot.screenWidth, snapshot.screenHeight)) {
                    return anc
                }
            }
        }
        if (element.bounds.isEmpty) return null
        return snapshot.elements
            .filter {
                it.index != element.index &&
                    it.isActionable &&
                    !isGiantContainer(it, snapshot.screenWidth, snapshot.screenHeight) &&
                    it.bounds.area > element.bounds.area &&
                    it.bounds.containsBox(element.bounds, slack = 8)
            }
            .minByOrNull { it.bounds.area }
    }

    /**
     * Detects repeated ineffective actions, scroll/tap oscillations, and unchanged streaks,
     * returning the recommended escalation step.
     */
    fun detectLoop(
        history: List<ActionRecord>,
        currentFingerprint: String,
        proposedTargetKey: String? = null
    ): LoopStatus {
        val unchangedStreak = history.takeLastWhile { !it.producedChange }.size

        // Count repeats of the proposed action on the exact same unchanged screen
        val repeatOnSameScreen = if (!proposedTargetKey.isNullOrBlank()) {
            history.takeLast(6).count {
                it.screenFingerprint == currentFingerprint &&
                    it.targetKey == proposedTargetKey &&
                    !it.producedChange
            }
        } else {
            val last = history.lastOrNull()
            if (last != null && !last.producedChange) {
                history.takeLast(6).count {
                    it.screenFingerprint == last.screenFingerprint &&
                        it.targetKey == last.targetKey &&
                        !it.producedChange
                }
            } else 0
        }

        // Detect A <-> B oscillation (e.g. scroll(down) -> scroll(up) -> scroll(down))
        val oscillation = if (history.size >= 3) {
            val tail = history.takeLast(4)
            val a = tail[tail.size - 1]
            val b = tail[tail.size - 2]
            val c = tail[tail.size - 3]
            val oppositeScroll =
                (a.actionKind == "scroll" && b.actionKind == "scroll" &&
                    ((a.targetKey == "down" && b.targetKey == "up") ||
                        (a.targetKey == "up" && b.targetKey == "down")))
            val repeatedPair = tail.size >= 4 &&
                a.targetKey == c.targetKey &&
                b.targetKey == tail[tail.size - 4].targetKey &&
                a.targetKey != b.targetKey &&
                !a.producedChange
            oppositeScroll || repeatedPair
        } else false

        val escalation = when {
            unchangedStreak >= 6 -> LoopEscalation.STOP_STAGNANT
            repeatOnSameScreen >= 3 || unchangedStreak >= 4 -> LoopEscalation.FORCE_RETHINK
            oscillation -> LoopEscalation.TRY_SCROLL_OR_BACK
            repeatOnSameScreen == 2 || unchangedStreak == 3 -> LoopEscalation.TRY_LONG_PRESS_OR_ZOOM
            repeatOnSameScreen == 1 || unchangedStreak == 2 -> LoopEscalation.TRY_ANCESTOR_OR_COORD
            else -> LoopEscalation.NONE
        }

        val isLooping = escalation != LoopEscalation.NONE
        val warning = when (escalation) {
            LoopEscalation.NONE -> ""
            LoopEscalation.TRY_ANCESTOR_OR_COORD ->
                "Action produced no screen change — try clickable parent/bounds, exact label, or a different control."
            LoopEscalation.TRY_LONG_PRESS_OR_ZOOM ->
                "Repeated action did not change the screen — try zoom_inspect on this region, long_press, or scroll."
            LoopEscalation.TRY_SCROLL_OR_BACK ->
                "Oscillation/back-and-forth detected — stop reversing direction; try a different element, zoom_inspect, or back."
            LoopEscalation.FORCE_RETHINK ->
                "Stagnant for $unchangedStreak steps — rethink completely! Do NOT repeat the same tap; try find_element, scroll_to_text, press_key, or report blocker."
            LoopEscalation.STOP_STAGNANT ->
                "Screen remained completely unchanged for $unchangedStreak consecutive actions."
        }

        return LoopStatus(
            isLooping = isLooping,
            repeatCount = repeatOnSameScreen,
            unchangedStreak = unchangedStreak,
            escalation = escalation,
            warningMessage = warning
        )
    }

    /** Delay before allowing a single retry on the same tap after an Anti-Loop block. */
    const val ANTI_LOOP_RETRY_AFTER_MS = 1000L
    /** Consecutive Anti-Loop blocks on the same tap before stopping the run cleanly. */
    const val ANTI_LOOP_MAX_BLOCKS = 3

    /** Decision returned by [evaluateRepeatTap] (pure and JVM-testable). */
    data class RepeatTapDecision(
        val block: Boolean,
        val grantRetry: Boolean,
        val streakAfter: Int,
        val stopRun: Boolean,
        val historyHint: String,
        val logLine: String,
        val blockReason: String
    )

    /**
     * Anti-Loop guard for repeating the same tap on an unchanged screen:
     *  - First block: denies the tap and suggests trying another element or raw tap with reason.
     *  - After ~1s: grants one retry in case the prior no-effect verdict was a delayed tree update.
     *  - After [maxBlocks] consecutive blocks: sets [RepeatTapDecision.stopRun] to stop cleanly.
     */
    fun evaluateRepeatTap(
        tapKey: String,
        recentContains: Boolean,
        repeatOnUnchangedScreen: Int,
        actionVerificationEnabled: Boolean,
        targetDesc: String = "",
        blockedKey: String = "",
        blockedAtMs: Long = 0L,
        blockStreak: Int = 0,
        retryGrantedForSameKey: Boolean = false,
        nowMs: Long = 0L,
        retryAfterMs: Long = ANTI_LOOP_RETRY_AFTER_MS,
        maxBlocks: Int = ANTI_LOOP_MAX_BLOCKS
    ): RepeatTapDecision {
        val candidate = recentContains && (!actionVerificationEnabled || repeatOnUnchangedScreen >= 1)
        if (!candidate) {
            return RepeatTapDecision(false, false, 0, false, "", "", "")
        }
        val desc = targetDesc.ifBlank { tapKey }
        val sameKey = blockedKey == tapKey
        if (sameKey && !retryGrantedForSameKey && nowMs - blockedAtMs >= retryAfterMs) {
            return RepeatTapDecision(
                block = false,
                grantRetry = true,
                streakAfter = 0,
                stopRun = false,
                historyHint = "🔁 [Anti-Loop] Allowing one retry after ~${retryAfterMs / 1000}s for ($desc).",
                logLine = "🔁 [Anti-Loop] Retry granted after ${retryAfterMs}ms for ($desc)",
                blockReason = ""
            )
        }
        val streak = (if (sameKey) blockStreak else 0) + 1
        val stop = streak >= maxBlocks
        val reason = "anti_loop: repeat tap on unchanged screen ($desc) — blocked $streak/$maxBlocks"
        val hint = "BLOCKED repeat tap on $desc ($streak/$maxBlocks): choose a DIFFERENT element, tap(raw) naming the visible control in reason, or back/scroll."
        val log = if (stop) {
            "🔄 [Anti-Loop] Blocked repeat tap on $desc ($streak/$maxBlocks) — stopping cleanly"
        } else {
            "🔄 [Anti-Loop] Blocked repeat tap on $desc ($streak/$maxBlocks)"
        }
        return RepeatTapDecision(true, false, streak, stop, hint, log, reason)
    }

    /**
     * Scans the screen for a crowded zone containing many tiny/unlabeled interactive icons
     * where an adaptive zoom-crop helps the VLM read tiny icons accurately.
     */
    fun findCrowdedRegion(snapshot: SnapshotView): CrowdedRegion? {
        val w = snapshot.screenWidth.coerceAtLeast(1)
        val h = snapshot.screenHeight.coerceAtLeast(1)
        val smallActionable = snapshot.elements.filter { el ->
            el.isActionable && !el.bounds.isEmpty &&
                !isGiantContainer(el, w, h) &&
                el.bounds.area <= (w.toLong() * h.toLong() * 0.06).toLong()
        }
        if (smallActionable.size < 5) return null

        // Candidate overlapping windows (normalized 0..1)
        val windows = listOf(
            "top bar" to floatArrayOf(0f, 0f, 1f, 0.28f),
            "bottom bar" to floatArrayOf(0f, 0.72f, 1f, 1f),
            "upper-left" to floatArrayOf(0f, 0f, 0.58f, 0.45f),
            "upper-right" to floatArrayOf(0.42f, 0f, 1f, 0.45f),
            "center strip" to floatArrayOf(0f, 0.28f, 1f, 0.72f),
            "lower-left" to floatArrayOf(0f, 0.55f, 0.58f, 1f),
            "lower-right" to floatArrayOf(0.42f, 0.55f, 1f, 1f)
        )

        var best: CrowdedRegion? = null
        for ((name, rect) in windows) {
            val leftPx = (rect[0] * w).toInt()
            val topPx = (rect[1] * h).toInt()
            val rightPx = (rect[2] * w).toInt()
            val bottomPx = (rect[3] * h).toInt()
            val areaNorm = ((rect[2] - rect[0]) * (rect[3] - rect[1])).toDouble().coerceAtLeast(0.05)

            var count = 0
            var unlabeled = 0
            for (el in smallActionable) {
                if (el.bounds.centerX in leftPx..rightPx && el.bounds.centerY in topPx..bottomPx) {
                    count++
                    if (el.effectiveLabel.isBlank() || el.viewIdTail.contains("obfuscated")) {
                        unlabeled++
                    }
                }
            }
            if (count < 4) continue
            val density = (count + unlabeled * 1.4) / areaNorm
            if (density >= 18.0 && (best == null || density > best.densityScore)) {
                best = CrowdedRegion(
                    leftNorm = rect[0],
                    topNorm = rect[1],
                    rightNorm = rect[2],
                    bottomNorm = rect[3],
                    elementCount = count,
                    unlabeledCount = unlabeled,
                    densityScore = density,
                    reason = "Crowded $name ($count icons, $unlabeled unlabeled)"
                )
            }
        }
        return best
    }

    /**
     * Converts 0..1 normalized, 0..1000 normalized, or pixel coordinates into pixel space.
     */
    fun normalizeToPixels(rawX: Float, rawY: Float, screenW: Int, screenH: Int): Pair<Float, Float> {
        val w = screenW.coerceAtLeast(1).toFloat()
        val h = screenH.coerceAtLeast(1).toFloat()
        return when {
            rawX in 0f..1f && rawY in 0f..1f -> (rawX * w) to (rawY * h)
            rawX in 0f..1000f && rawY in 0f..1000f -> ((rawX / 1000f) * w) to ((rawY / 1000f) * h)
            else -> rawX.coerceIn(0f, w) to rawY.coerceIn(0f, h)
        }
    }

    /**
     * Clamps coordinates away from screen edges and flags accidental taps inside system
     * status bar, navigation bar, or the agent's own floating overlay bounds.
     */
    fun sanitizeCoordinates(
        xPx: Float,
        yPx: Float,
        screenW: Int,
        screenH: Int,
        statusBarPx: Int = (screenH * 0.032f).toInt().coerceAtLeast(24),
        navBarPx: Int = (screenH * 0.042f).toInt().coerceAtLeast(36),
        overlayExclusions: List<BoundsBox> = emptyList()
    ): CoordCheck {
        val w = screenW.coerceAtLeast(1)
        val h = screenH.coerceAtLeast(1)
        val edgePad = 4f
        val clampedX = xPx.coerceIn(edgePad, (w - 1).toFloat() - edgePad)
        val clampedY = yPx.coerceIn(edgePad, (h - 1).toFloat() - edgePad)
        val wasClamped = abs(clampedX - xPx) > 0.5f || abs(clampedY - yPx) > 0.5f
        val inStatus = clampedY < statusBarPx
        val inNav = clampedY > (h - navBarPx)
        val inOverlay = overlayExclusions.any { it.contains(clampedX.toInt(), clampedY.toInt(), margin = 4) }

        val warning = when {
            inOverlay -> "Coordinates hit LocalSkydive's own overlay — blocked to prevent self-tap."
            inNav -> "Coordinates land inside the bottom system navigation bar (y=${clampedY.toInt()}). Scroll down or use back/home/recents."
            inStatus -> "Coordinates land inside the top system status bar (y=${clampedY.toInt()}). Use press_key('notifications') instead."
            wasClamped -> "Coordinates clamped inside screen bounds (${clampedX.toInt()},${clampedY.toInt()})."
            else -> ""
        }

        return CoordCheck(
            rawX = xPx,
            rawY = yPx,
            clampedX = clampedX,
            clampedY = clampedY,
            wasClamped = wasClamped,
            inStatusBar = inStatus,
            inNavBar = inNav,
            inOverlayExclusion = inOverlay,
            isSafe = !inOverlay,
            warning = warning
        )
    }

    /**
     * Picks screenshot resolution & JPEG quality:
     * keeps Local NPU fast at 540px while giving Cloud VLMs sharp 768-900px imagery so small
     * Arabic labels and tiny icons are actually readable!
     */
    fun recommendedScreenshotSpec(
        isExternal: Boolean,
        snapshot: SnapshotView,
        isZoomCrop: Boolean = false
    ): ScreenshotSpec {
        if (isZoomCrop) {
            return ScreenshotSpec(maxWidth = 960, jpegQuality = 85, reason = "zoom-crop")
        }
        if (!isExternal) {
            return ScreenshotSpec(maxWidth = 540, jpegQuality = 68, reason = "local-npu-fast")
        }
        val count = snapshot.elements.size
        val unlabeledCount = snapshot.elements.count { it.isActionable && it.effectiveLabel.isBlank() }
        val actionableCount = snapshot.elements.count { it.isActionable }.coerceAtLeast(1)
        val unlabeledRatio = unlabeledCount.toDouble() / actionableCount.toDouble()
        val crowded = findCrowdedRegion(snapshot)
        return if (crowded != null || count >= 40 || unlabeledRatio >= 0.30) {
            ScreenshotSpec(maxWidth = 900, jpegQuality = 82, reason = "cloud-dense-sharp")
        } else {
            ScreenshotSpec(maxWidth = 768, jpegQuality = 76, reason = "cloud-sharp")
        }
    }

    /**
     * Computes similarity in [0.0, 1.0] between two already-normalized strings.
     */
    fun similarityScore(normQuery: String, normCandidate: String): Double {
        if (normQuery.isBlank() || normCandidate.isBlank()) return 0.0
        if (normQuery == normCandidate) return 1.0
        if (normCandidate.contains(normQuery)) {
            val ratio = normQuery.length.toDouble() / normCandidate.length.toDouble()
            return (0.78 + 0.18 * ratio).coerceAtMost(0.96)
        }
        if (normQuery.contains(normCandidate) && normCandidate.length >= 3) {
            val ratio = normCandidate.length.toDouble() / normQuery.length.toDouble()
            return (0.70 + 0.16 * ratio).coerceAtMost(0.86)
        }
        val qTokens = normQuery.split(' ').filter { it.length >= 2 }.toSet()
        val cTokens = normCandidate.split(' ').filter { it.length >= 2 }.toSet()
        val tokenScore = if (qTokens.isNotEmpty() && cTokens.isNotEmpty()) {
            val overlap = qTokens.intersect(cTokens).size.toDouble()
            overlap / max(qTokens.size, cTokens.size).toDouble()
        } else 0.0

        val levScore = if (normQuery.length <= 48 && normCandidate.length <= 48) {
            val dist = levenshtein(normQuery, normCandidate)
            val maxLen = max(normQuery.length, normCandidate.length).toDouble()
            (1.0 - dist / maxLen).coerceAtLeast(0.0)
        } else 0.0

        return max(tokenScore * 0.90, levScore)
    }

    private fun isGiantContainer(el: ElementView, screenW: Int, screenH: Int): Boolean {
        val screenArea = screenW.coerceAtLeast(1).toLong() * screenH.coerceAtLeast(1).toLong()
        return el.bounds.area > (screenArea * 0.72).toLong()
    }

    private fun resolveCenterX(promoted: ElementView, original: ElementView): Int =
        if (!original.bounds.isEmpty && promoted.bounds.contains(original.bounds.centerX, original.bounds.centerY)) {
            original.bounds.centerX
        } else {
            promoted.bounds.centerX
        }

    private fun resolveCenterY(promoted: ElementView, original: ElementView): Int =
        if (!original.bounds.isEmpty && promoted.bounds.contains(original.bounds.centerX, original.bounds.centerY)) {
            original.bounds.centerY
        } else {
            promoted.bounds.centerY
        }

    private fun jaccardDistance(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() && b.isEmpty()) return 0.0
        val union = a.size + b.size - a.count { it in b }
        if (union == 0) return 0.0
        val intersection = a.count { it in b }
        return 1.0 - (intersection.toDouble() / union.toDouble())
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = min(min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            val tmp = prev
            prev = cur
            cur = tmp
        }
        return prev[b.length]
    }
}
