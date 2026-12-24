package com.localskydive.agent.engine

import com.localskydive.agent.safety.SafetyGuard
import com.localskydive.agent.tools.ShizukuBridge

/**
 * v2.1.6 — تنفيذ ضربات الرسم **بالقلم (stylus)** عبر Shizuku (UID 2000 · `Shizuku.newProcess` → `sh -c`).
 *
 * لكل ضربة: [CanvasStylusInjector.planForPath] يبني أمر شل واحداً (أو أكثر للضربات الطويلة المقطّعة):
 *   `input stylus motionevent DOWN x y; input stylus motionevent MOVE …; …; input stylus motionevent UP x y`
 * (أو `input stylus swipe` للخط المستقيم القصير) — ويُنفَّذ عبر [ShizukuBridge.runSafeShell].
 *
 * - **زمن التنفيذ يُقاس ويُطبع باللوج** لكل ضربة: عدد نقاط MOVE + الزمن الفعلي ms + ms/move
 *   (سطر `🖊️ [Stylus] …` — يكفي لقياس كلفة 60 move ميدانياً من أول تشغيل).
 * - **بلا استثناءات إن غاب Shizuku:** `runSafeShell` يعيد رسالة «Error: …» و[CanvasStylusInjector.parseShellExit]
 *   يعيد null → ok=false مع سبب واضح باللوج (المسار الافتراضي draw_ink لا يتأثر).
 * - يُستدعى فقط بعد تحقق [DrawingMacro.isDrawingAppPackage] و[DrawingMacro.isDrawingIntent]/أمر كانفس
 *   (المسؤولية على المنادي في AgentOrchestrator — لا يُستدعى أبداً لبقية التطبيقات).
 */
object CanvasStylusRunner {

    const val MAX_SHELL_OUTPUT_CHARS = 160

    /** نتيجة تنفيذ ضربة واحدة (أو قطع الضربة). */
    data class StrokeResult(
        val ok: Boolean,
        val moves: Int,
        val chunks: Int,
        val failedChunks: Int,
        val elapsedMs: Long,
        val reason: String = ""
    )

    /**
     * ينفّذ ضربة قلم واحدة [points] (بكسل الشاشة) عبر Shizuku.
     * @param label وصف قصير للضربة في اللوج (مثل «رسم 1/13» أو «draw_ink(canvas) 2/6»).
     * @param log دالة إخراج سطر اللوج (AgentOrchestrator.pushState).
     */
    suspend fun injectPath(
        points: List<Pair<Float, Float>>,
        screenW: Int,
        screenH: Int,
        label: String,
        log: (String) -> Unit
    ): StrokeResult {
        val plan = CanvasStylusInjector.planForPath(points, screenW, screenH)
        if (plan.isEmpty) {
            val msg = "لا نقاط كافية لضربة (يلزم ≥2 نقطة)"
            log("🖊️ [Stylus] $label: ❌ $msg")
            return StrokeResult(false, 0, 0, 1, 0L, msg)
        }
        val t0 = System.nanoTime()
        var okChunks = 0
        var failedChunks = 0
        var reason = ""
        for (chunk in plan.chunks) {
            if (SafetyGuard.isCancelled()) {
                failedChunks++
                if (reason.isBlank()) reason = "أُلغي قبل التنفيذ"
                break
            }
            val out = try {
                ShizukuBridge.runSafeShell(chunk.command)
            } catch (e: Throwable) {
                "Shizuku exec error: ${e.javaClass.simpleName}: ${e.message}"
            }
            val exit = CanvasStylusInjector.parseShellExit(out)
            if (exit == 0) {
                okChunks++
            } else {
                failedChunks++
                if (reason.isBlank()) reason = summarizeShellOutput(out)
            }
        }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        val ok = failedChunks == 0 && okChunks == plan.chunks.size
        val perMove = if (plan.moveCount > 0) " (${elapsedMs / plan.moveCount}ms/move)" else ""
        val chunkNote = if (plan.chunks.size > 1) " · ${plan.chunks.size} قطع" else ""
        val kind = if (plan.usesSwipe) "stylus swipe" else "stylus motionevent"
        log(
            "🖊️ [Stylus] $label: $kind$chunkNote · ${plan.moveCount} move · ${elapsedMs}ms$perMove · " +
                if (ok) "✅ exit=0" else "❌ ${reason.ifBlank { "فشل التنفيذ" }}"
        )
        return StrokeResult(ok, plan.moveCount, plan.chunks.size, failedChunks, elapsedMs, reason)
    }

    private fun summarizeShellOutput(raw: String): String {
        val clean = raw.trim().replace('\n', ' ').replace('\r', ' ').replace(Regex("\\s+"), " ").trim()
        if (clean.isEmpty()) return "بلا إخراج"
        return if (clean.length <= MAX_SHELL_OUTPUT_CHARS) clean
        else clean.take(MAX_SHELL_OUTPUT_CHARS) + "…"
    }
}
