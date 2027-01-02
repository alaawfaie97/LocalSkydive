package com.localskydive.agent.accessibility

import android.graphics.Rect
import com.localskydive.agent.safety.PromptInjectionSanitizer
import com.localskydive.agent.safety.SafetyGuard
import org.json.JSONObject
import kotlin.math.abs

/**
 * Secondary UI reading channel via Shizuku (`UiAutomation` with
 * `FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES = 1`).
 *
 * Performs a pure, JVM-testable merge of a secondary JSON UI hierarchy into the primary
 * accessibility [ScreenSnapshot] when the primary snapshot is sparse or comes from a lazy WebView.
 *
 * Safety guarantees:
 *  - Never runs on blocked packages ([SafetyGuard.isBlockedPackage]).
 *  - Password fields are always masked (`isPassword = true`, `text = ""`, `contentDescription = ""`).
 *  - Every text/description passes through [PromptInjectionSanitizer] before merging.
 *  - Deduplicates against existing primary elements (bounds proximity + viewId/text/description).
 */
object SecondaryUiTreeMerger {

    const val SPARSE_TOTAL_THRESHOLD = 4
    const val SPARSE_MEANINGFUL_THRESHOLD = 3
    private const val DUPLICATE_BOUNDS_TOLERANCE_PX = 14
    private const val MAX_MERGED_NEW_NODES = 120

    data class MergeResult(
        val snapshot: ScreenSnapshot,
        val addedCount: Int,
        val used: Boolean
    )

    /**
     * Returns whether this snapshot warrants querying the Shizuku secondary UI channel.
     * Restricted to sparse screens or incomplete WebViews to avoid latency on normal screens.
     */
    fun shouldQuerySecondary(
        snapshot: ScreenSnapshot,
        deepReadEnabled: Boolean,
        shizukuReady: Boolean,
        safetyEnabled: Boolean = true,
        virtualDisplayActive: Boolean = false
    ): Boolean {
        if (!deepReadEnabled || !shizukuReady || virtualDisplayActive) return false
        if (SafetyGuard.isBlockedPackage(snapshot.packageName, safetyEnabled)) return false
        if (snapshot.elements.size < SPARSE_TOTAL_THRESHOLD) return true
        if (snapshot.webViewNeedsRetry) return true
        val meaningful = snapshot.elements.count { el ->
            el.displayLabel.isNotBlank() || el.clickable || el.editable || el.longClickable
        }
        return meaningful < SPARSE_MEANINGFUL_THRESHOLD
    }

    /**
     * Parses a `SkydiveShizukuUserService.dumpUiHierarchyJson` response and merges non-duplicate
     * elements into [primary].
     */
    fun parseAndMerge(
        primary: ScreenSnapshot,
        secondaryJson: String?,
        antiPromptInjectionEnabled: Boolean = true,
        safetyEnabled: Boolean = true
    ): MergeResult {
        if (secondaryJson.isNullOrBlank()) return MergeResult(primary, addedCount = 0, used = false)
        if (SafetyGuard.isBlockedPackage(primary.packageName, safetyEnabled)) {
            return MergeResult(primary, addedCount = 0, used = false)
        }
        val root = try {
            JSONObject(secondaryJson)
        } catch (_: Throwable) {
            return MergeResult(primary, addedCount = 0, used = false)
        }
        if (!root.optBoolean("ok", false)) return MergeResult(primary, addedCount = 0, used = false)

        val secondaryPkg = root.optString("packageName", "").trim()
        if (secondaryPkg.isNotEmpty() && SafetyGuard.isBlockedPackage(secondaryPkg, safetyEnabled)) {
            return MergeResult(primary, addedCount = 0, used = false)
        }

        val nodes = root.optJSONArray("nodes") ?: return MergeResult(primary, addedCount = 0, used = false)
        if (nodes.length() == 0) return MergeResult(primary, addedCount = 0, used = false)

        val merged = ArrayList<UiElement>(primary.elements.size + minOf(nodes.length(), MAX_MERGED_NEW_NODES))
        merged.addAll(primary.elements)

        val screenW = primary.screenWidth
        val screenH = primary.screenHeight
        var nextIndex = primary.elements.size
        var added = 0

        for (i in 0 until nodes.length()) {
            if (added >= MAX_MERGED_NEW_NODES) break
            val obj = nodes.optJSONObject(i) ?: continue
            val bObj = obj.optJSONObject("bounds") ?: continue
            val l = bObj.optInt("left", 0)
            val t = bObj.optInt("top", 0)
            val r = bObj.optInt("right", 0)
            val b = bObj.optInt("bottom", 0)
            val w = r - l
            val h = b - t
            if (w <= 2 || h <= 2) continue
            if (screenW > 0 && screenH > 0) {
                if (r <= 0 || b <= 0 || l >= screenW || t >= screenH) continue
            }

            val isPassword = obj.optBoolean("isPassword", false)
            val rawText = if (isPassword) "" else obj.optString("text", "").trim()
            val rawDesc = if (isPassword) "" else obj.optString("contentDesc", "").trim()
            val viewId = obj.optString("viewId", "").trim()
            val className = obj.optString("className", "").trim()
            val clickable = obj.optBoolean("clickable", false)
            val editable = obj.optBoolean("editable", false)
            val scrollable = obj.optBoolean("scrollable", false)
            val longClickable = obj.optBoolean("longClickable", false)
            val enabled = obj.optBoolean("enabled", true)

            val safeText = if (rawText.isNotEmpty() && antiPromptInjectionEnabled) {
                PromptInjectionSanitizer.sanitizeScreenText(rawText, enabled = true).text.trim()
            } else {
                rawText
            }
            val safeDesc = if (rawDesc.isNotEmpty() && antiPromptInjectionEnabled) {
                PromptInjectionSanitizer.sanitizeScreenText(rawDesc, enabled = true).text.trim()
            } else {
                rawDesc
            }

            // Skip empty non-interactive containers.
            if (safeText.isEmpty() && safeDesc.isEmpty() && !clickable && !editable && !longClickable) {
                continue
            }

            if (isDuplicate(merged, l, t, r, b, safeText, safeDesc, viewId)) continue

            val rect = Rect().apply {
                left = l
                top = t
                right = r
                bottom = b
            }
            merged.add(
                UiElement(
                    index = nextIndex++,
                    text = safeText,
                    contentDescription = safeDesc,
                    className = className,
                    viewId = viewId,
                    bounds = rect,
                    clickable = clickable,
                    editable = editable,
                    scrollable = scrollable,
                    isPassword = isPassword,
                    isEnabled = enabled,
                    longClickable = longClickable
                )
            )
            added++
        }

        if (added == 0) return MergeResult(primary, addedCount = 0, used = false)
        val resolvedPkg = primary.packageName.ifBlank { secondaryPkg }
        return MergeResult(
            snapshot = primary.copy(
                packageName = resolvedPkg,
                elements = merged,
                webViewNeedsRetry = false
            ),
            addedCount = added,
            used = true
        )
    }

    private fun isDuplicate(
        existing: List<UiElement>,
        l: Int,
        t: Int,
        r: Int,
        b: Int,
        text: String,
        desc: String,
        viewId: String
    ): Boolean {
        for (el in existing) {
            val eb = el.bounds
            val nearBounds = abs(eb.left - l) <= DUPLICATE_BOUNDS_TOLERANCE_PX &&
                abs(eb.top - t) <= DUPLICATE_BOUNDS_TOLERANCE_PX &&
                abs(eb.right - r) <= DUPLICATE_BOUNDS_TOLERANCE_PX &&
                abs(eb.bottom - b) <= DUPLICATE_BOUNDS_TOLERANCE_PX
            if (!nearBounds) continue
            if (text.isEmpty() && desc.isEmpty() && viewId.isEmpty()) return true
            if (viewId.isNotEmpty() && viewId == el.viewId) return true
            if (text.isNotEmpty() && text == el.text) return true
            if (desc.isNotEmpty() && desc == el.contentDescription) return true
        }
        return false
    }
}
