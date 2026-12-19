package com.localskydive.agent.engine

import com.localskydive.agent.memory.SkillMemoryStore
import java.util.Locale

/**
 * v2.1.0 — TurnVerifier + Post-Action StepSummary (مستوحى من VerifyLoop في Coati arXiv:2611.02644
 * و Post-Action Summary في MobiBench arXiv:2512.12634v4).
 *
 * - TurnVerifier: يحكم على كل إجراء بدليل المضيف (فرق الشاشة الفعلي):
 *   VERIFIED / NO_EFFECT / UNVERIFIED، ويكتب سطراً في اللوج. يمنع الإبلاغ عن «تم» بلا أي دليل
 *   عبر جولة تحقق واحدة (إعادة قراءة الشاشة) قبل قبول done.
 * - StepSummary: يبني سطراً حتمياً لكل خطوة سابقة يُحقن في التاريخ بدل قصّ التاريخ الخام
 *   («step3: tap … → ΔS=0.42 (+3/-1) verified | …»)، بلا أي استدعاء LLM.
 * Kotlin نقي — قابل للاختبار بوحدة JVM.
 */
object TurnVerifier {

    enum class Verdict { VERIFIED, NO_EFFECT, UNVERIFIED }

    data class Result(
        val verdict: Verdict,
        val score: Double,
        val evidence: String,
        val logLine: String
    )

    fun fmtScore(score: Double): String = String.format(Locale.US, "%.2f", score)

    /**
     * حكم المضيف على إجراء بعد إعادة قراءة الشاشة فعلياً.
     * [diff] نتيجة ScreenVerifier.computeChangeScore (أو null إن تعذّرت إعادة القراءة).
     */
    fun judge(
        actionKind: String,
        actionDesc: String,
        targetKey: String,
        diff: ScreenVerifier.DiffResult?,
        producedChange: Boolean
    ): Result {
        val score = diff?.score ?: 0.0
        val verdict = when {
            producedChange && diff != null && diff.changed -> Verdict.VERIFIED
            producedChange -> Verdict.VERIFIED
            diff == null -> Verdict.UNVERIFIED
            else -> Verdict.NO_EFFECT
        }
        val evidence = when (verdict) {
            Verdict.VERIFIED ->
                if (diff != null) {
                    "ΔS=${fmtScore(diff.score)} +${diff.addedLabels.size}/-${diff.removedLabels.size} (${diff.summary.replace('\n', ' ').take(72)})"
                } else "host change confirmed"
            Verdict.NO_EFFECT ->
                "ΔS=${fmtScore(score)} — 0 host change after ${actionDesc.replace('\n', ' ').take(56)}"
            Verdict.UNVERIFIED ->
                "no host re-read possible after ${actionDesc.replace('\n', ' ').take(56)}"
        }
        val tag = targetKey.replace('\n', ' ').take(28)
        val verdictText = verdict.name.lowercase(Locale.US).replace('_', '-')
        return Result(
            verdict = verdict,
            score = score,
            evidence = evidence,
            logLine = "🛡️ TurnVerifier: $actionKind[$tag] → $verdictText (ΔS=${fmtScore(score)})"
        )
    }

    private val completionPhrases = listOf(
        "تم ", "تمت", "اكتمل", "اكتملت", "انتهى", "انتهت", "خلصت", "نجح", "بنجاح", "✅",
        "done", "completed", "finished", "success", "succeeded", "removed", "deleted"
    )

    private val negationMarkers = listOf(
        "لم ", "لم يتم", "ما تم", "ما قدرت", "ما خلص", "غير مكتمل", "فشل", "تعذر",
        "not ", "not yet", "didn't", "did not", "hasn't", "haven't", "failed", "fail",
        "couldn't", "cannot", "can't"
    )

    /** هل نص الإنهاء يدّعي إنجاز المهمة؟ (عربي/إنجليزي) — النفي («لم يكتمل»، «not done») ليس ادعاءً. */
    fun claimsCompletion(text: String): Boolean {
        if (text.isBlank()) return false
        val lower = text.lowercase(Locale.US)
        val lite = SkillMemoryStore.normalizeArabicLite(lower)
        if (negationMarkers.any { lower.contains(it) || lite.contains(SkillMemoryStore.normalizeArabicLite(it)) }) {
            return false
        }
        if (lower.contains("✅")) return true
        val liteTrim = lite.trim().trimEnd('.', '!', '،', '؛')
        if (liteTrim == "تم" || lower.trim().trimEnd('.', '!') == "done") return true
        return completionPhrases.any { p ->
            val norm = SkillMemoryStore.normalizeArabicLite(p)
            lite.contains(norm)
        }
    }

    /**
     * هل يجب طلب جولة تحقق قبل قبول done؟ نعم فقط إن وُجد إجراء واجهة واحد على الأقل
     * ولم يتحقق أي إجراء منه، والنص يدّعي الإنجاز، ولا توجد جولة طلب سابقة (المُنفّذ يتتبع العلم).
     */
    fun requiresVerificationClaim(
        claimText: String,
        totalGuiActions: Int,
        verifiedCount: Int
    ): Boolean {
        if (totalGuiActions <= 0) return false
        if (verifiedCount > 0) return false
        return claimsCompletion(claimText)
    }
}

/**
 * ملخص حتمي لخطوة سابقة (Post-Action Summary) — يوفّر توكنز التاريخ ويرفع دقة الموديلات الصغيرة.
 */
object StepSummary {
    fun format(
        step: Int,
        actionDesc: String,
        diff: ScreenVerifier.DiffResult?,
        verified: Boolean,
        stateLine: String = ""
    ): String {
        val score = diff?.score ?: 0.0
        val delta = if (diff != null) "+${diff.addedLabels.size}/-${diff.removedLabels.size}" else "n/a"
        val fate = when {
            verified -> "verified"
            diff == null -> "unverified"
            else -> "no-effect"
        }
        val desc = actionDesc.replace('\n', ' ').take(68)
        val state = stateLine.replace('\n', ' ').removePrefix("PhoneState: ").take(110)
        return "step$step: $desc → ΔS=${TurnVerifier.fmtScore(score)} ($delta) $fate" +
            if (state.isNotBlank()) " | $state" else ""
    }
}
