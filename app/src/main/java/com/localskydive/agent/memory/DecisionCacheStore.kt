package com.localskydive.agent.memory

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class DecisionCacheKey(
    val packageName: String,
    val screenFingerprint: String,
    val normalizedGoalKey: String
) {
    fun storageKey(): String = "$packageName|$screenFingerprint|$normalizedGoalKey"
}

data class CachedDecision(
    val actionKind: String,
    val targetLabel: String,
    val targetViewId: String,
    val targetIndexHint: Int,
    val hitCount: Int = 0,
    val failCount: Int = 0,
    val lastUsedMs: Long = 0L
)

/**
 * Strict safety exclusions for fingerprint-keyed decision caching.
 * Only deterministic, low-risk structural navigation actions on safe goals are eligible.
 */
object DecisionCachePolicy {
    val ALLOWED_ACTIONS: Set<String> = setOf("tap_element", "open_app", "scroll_to_text")

    private val unsafeGoalSubstringsEn = listOf(
        // Destructive / removal / moderation
        "remove", "delete", "erase", "wipe", "uninstall", "factory reset",
        "clear data", "clear all", "block", "report", "deactivate", "disable account",
        "format", "destroy", "ban ",
        // Payment / banking / commerce
        "pay ", "payment", "banking", "bank ", "transfer", "wire ", "buy ", "purchase",
        "checkout", "place order", "order now", "wallet", "stc pay", "stcpay", "urpay",
        "paypal", "card ", "credit", "debit", "withdraw", "deposit", "crypto", "binance",
        // Messaging / posting / submitting
        "send message", "send email", "send sms", "send to", "reply to", "post ",
        "comment ", "submit", "publish", "tweet", "call ", "dial ", "voice call", "video call",
        // Auth / secrets / verification
        "password", "passcode", "otp", "pin ", "2fa", "two-factor", "verification code",
        "captcha", "login", "log in", "sign in", "sign up", "auth"
    )

    private val unsafeGoalRegexEn = Regex(
        """\b(?:pay|buy|send|post|ban|otp|pin|sms|call|dial|rm|wipe|bank)\b""",
        RegexOption.IGNORE_CASE
    )

    private val unsafeGoalSubstringsAr = listOf(
        // Destructive / removal / moderation
        "حذف", "احذف", "مسح", "امسح", "ازاله", "ازيل", "شيل", "نشيل",
        "حظر", "احظر", "ابلاغ", "بلاغ", "الغاء تثبيت",
        "ضبط المصنع", "فرمته",
        // Payment / banking
        "دفع", "ادفع", "تحويل", "حول", "مالي", "شراء", "اشتري", "سداد", "رصيد",
        "بنك", "مصرف", "محفظه", "فاتوره", "طلب شراء", "بطاقه ائتمان", "ايداع", "سحب",
        // Messaging / posting / submitting
        "ارسل", "ارسال", "رساله", "انشر", "نشر", "تعليق", "علق", "تغريده", "اتصل",
        "اتصال", "مكالمه", "ايميل", "بريد",
        // Auth / secrets
        "كلمه المرور", "كلمه السر", "الرقم السري", "رمز التحقق", "كود التحقق",
        "رمز التاكيد", "رمز الدخول", "المصادقه", "كابتشا", "تسجيل الدخول"
    ).map { SkillMemoryStore.normalizeArabicLite(it) }

    private val unsafeActionLabelTokensEn = listOf(
        "remove", "delete", "erase", "wipe", "uninstall", "block", "report",
        "pay", "buy", "purchase", "checkout", "transfer", "order", "withdraw", "deposit",
        "send", "post", "comment", "submit", "publish", "reply", "forward",
        "confirm", "yes", "ok", "allow", "accept", "approve", "grant", "agree",
        "call", "dial", "login", "signin", "sign in", "logout", "deactivate", "reset", "clear"
    )

    private val unsafeActionLabelSubstringsAr = listOf(
        "حذف", "احذف", "ازاله", "مسح", "امسح", "شيل", "حظر", "ابلاغ", "بلاغ",
        "دفع", "ادفع", "شراء", "اشتري", "تحويل", "سداد", "تأكيد", "تاكيد",
        "ارسال", "ارسل", "نشر", "انشر", "تعليق", "تقديم",
        "نعم", "موافق", "سماح", "اسمح", "قبول", "اقبل", "اتصال", "اتصل", "مكالمه",
        "خروج", "تعطيل", "مصنع", "الغاء التثبيت", "تسجيل الدخول"
    ).map { SkillMemoryStore.normalizeArabicLite(it) }

    private val unsafeViewIdFragments = listOf(
        "delete", "remove", "block", "report", "pay", "buy", "checkout",
        "transfer", "send", "submit", "post", "confirm", "accept", "allow", "grant",
        "call", "dial", "logout", "reset", "wipe", "uninstall"
    )

    private val blockedAppPackages = listOf(
        "bank", "wallet", "pay", "paypal", "binance", "coinbase", "metamask",
        "authenticator", "alrajhi", "stcpay", "urpay", "vending"
    )

    fun normalizeGoalKey(goal: String): String {
        val base = SkillMemoryStore.normalize(goal)
        return SkillMemoryStore.normalizeArabicLite(base).take(120)
    }

    fun isCacheableGoal(goal: String): Boolean {
        val trimmed = goal.trim()
        if (trimmed.isBlank()) return false
        val lower = trimmed.lowercase()
        val arLite = SkillMemoryStore.normalizeArabicLite(lower)

        if (unsafeGoalSubstringsEn.any { lower.contains(it) }) return false
        if (unsafeGoalRegexEn.containsMatchIn(lower)) return false
        if (unsafeGoalSubstringsAr.any { arLite.contains(it) }) return false
        return true
    }

    fun isCacheableAction(
        actionKind: String,
        targetLabel: String,
        targetViewId: String
    ): Boolean {
        val kind = actionKind.trim().lowercase()
        if (kind !in ALLOWED_ACTIONS) return false

        val label = targetLabel.trim()
        val viewId = targetViewId.trim()
        val labelLower = label.lowercase()
        val labelArLite = SkillMemoryStore.normalizeArabicLite(labelLower)
        val idLower = viewId.lowercase()

        return when (kind) {
            "tap_element" -> {
                if (viewId.isBlank() && label.isBlank()) return false
                if (hasUnsafeActionLabel(labelLower, labelArLite)) return false
                if (idLower.isNotBlank() && unsafeViewIdFragments.any { idLower.contains(it) }) return false
                true
            }
            "open_app" -> {
                if (label.isBlank()) return false
                if (blockedAppPackages.any { labelLower.contains(it) }) return false
                if (hasUnsafeActionLabel(labelLower, labelArLite)) return false
                true
            }
            "scroll_to_text" -> {
                if (label.isBlank()) return false
                if (hasUnsafeActionLabel(labelLower, labelArLite)) return false
                true
            }
            else -> false
        }
    }

    private fun hasUnsafeActionLabel(labelLower: String, labelArLite: String): Boolean {
        if (labelLower.isBlank() && labelArLite.isBlank()) return false
        if (unsafeActionLabelSubstringsAr.any { labelArLite.contains(it) }) return true
        val tokens = labelLower.split(Regex("""[^a-z0-9]+""")).filter { it.isNotEmpty() }
        if (tokens.any { it in unsafeActionLabelTokensEn }) return true
        // Multi-word phrase check
        if (labelLower.contains("sign in") || labelLower.contains("log in") ||
            labelLower.contains("log out") || labelLower.contains("clear all")
        ) return true
        return false
    }
}

/**
 * Pure JVM-testable LRU decision cache engine with immediate eviction on failure (`failCount >= 1`).
 */
class DecisionCacheEngine(private val maxEntries: Int = DEFAULT_MAX_ENTRIES) {

    private data class Entry(val key: DecisionCacheKey, val decision: CachedDecision)

    private val entries = LinkedHashMap<String, Entry>()

    @Synchronized
    fun lookup(key: DecisionCacheKey, nowMs: Long = System.currentTimeMillis()): CachedDecision? {
        val storageKey = key.storageKey()
        val existing = entries[storageKey] ?: return null
        if (existing.decision.failCount >= 1) {
            entries.remove(storageKey)
            return null
        }
        val updated = existing.decision.copy(
            hitCount = existing.decision.hitCount + 1,
            lastUsedMs = nowMs
        )
        entries[storageKey] = existing.copy(decision = updated)
        return updated
    }

    @Synchronized
    fun recordSuccess(
        key: DecisionCacheKey,
        decision: CachedDecision,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!DecisionCachePolicy.isCacheableAction(
                decision.actionKind,
                decision.targetLabel,
                decision.targetViewId
            )
        ) {
            return false
        }
        if (key.packageName.isBlank() || key.screenFingerprint.isBlank() || key.normalizedGoalKey.isBlank()) {
            return false
        }

        val storageKey = key.storageKey()
        val prev = entries[storageKey]?.decision
        val next = decision.copy(
            hitCount = prev?.hitCount ?: decision.hitCount,
            failCount = 0,
            lastUsedMs = nowMs
        )
        entries[storageKey] = Entry(key, next)
        evictIfNeeded()
        return true
    }

    @Synchronized
    fun recordFailure(key: DecisionCacheKey): Boolean {
        val storageKey = key.storageKey()
        val existing = entries[storageKey] ?: return false
        val nextFail = existing.decision.failCount + 1
        if (nextFail >= 1) {
            entries.remove(storageKey)
        } else {
            entries[storageKey] = existing.copy(decision = existing.decision.copy(failCount = nextFail))
        }
        return true
    }

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun clear() {
        entries.clear()
    }

    @Synchronized
    fun toJsonString(): String {
        val arr = JSONArray()
        for (entry in entries.values) {
            if (entry.decision.failCount >= 1) continue
            arr.put(
                JSONObject()
                    .put("pkg", entry.key.packageName)
                    .put("fp", entry.key.screenFingerprint)
                    .put("goal", entry.key.normalizedGoalKey)
                    .put("action", entry.decision.actionKind)
                    .put("label", entry.decision.targetLabel)
                    .put("view_id", entry.decision.targetViewId)
                    .put("idx", entry.decision.targetIndexHint)
                    .put("hits", entry.decision.hitCount)
                    .put("fails", entry.decision.failCount)
                    .put("last_used_ms", entry.decision.lastUsedMs)
            )
        }
        return arr.toString()
    }

    @Synchronized
    fun loadFromJsonString(json: String) {
        entries.clear()
        if (json.isBlank()) return
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val fails = obj.optInt("fails", 0)
                if (fails >= 1) continue
                val key = DecisionCacheKey(
                    packageName = obj.optString("pkg", ""),
                    screenFingerprint = obj.optString("fp", ""),
                    normalizedGoalKey = obj.optString("goal", "")
                )
                val decision = CachedDecision(
                    actionKind = obj.optString("action", ""),
                    targetLabel = obj.optString("label", ""),
                    targetViewId = obj.optString("view_id", ""),
                    targetIndexHint = obj.optInt("idx", -1),
                    hitCount = obj.optInt("hits", 0).coerceAtLeast(0),
                    failCount = fails,
                    lastUsedMs = obj.optLong("last_used_ms", 0L)
                )
                if (key.packageName.isBlank() || key.screenFingerprint.isBlank() || key.normalizedGoalKey.isBlank()) {
                    continue
                }
                if (!DecisionCachePolicy.isCacheableAction(
                        decision.actionKind,
                        decision.targetLabel,
                        decision.targetViewId
                    )
                ) {
                    continue
                }
                entries[key.storageKey()] = Entry(key, decision)
            }
            evictIfNeeded()
        } catch (_: Throwable) {
            entries.clear()
        }
    }

    private fun evictIfNeeded() {
        val cap = maxEntries.coerceAtLeast(1)
        if (entries.size <= cap) return
        val toRemove = entries.entries
            .sortedBy { it.value.decision.lastUsedMs }
            .take(entries.size - cap)
            .map { it.key }
        for (k in toRemove) entries.remove(k)
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 200
    }
}

/**
 * Android-persisted wrapper around [DecisionCacheEngine] backed by `decision_cache.json`
 * with atomic writes (temp file + rename/fallback).
 */
object DecisionCacheStore {
    private const val FILE_NAME = "decision_cache.json"
    private val engine = DecisionCacheEngine(maxEntries = DecisionCacheEngine.DEFAULT_MAX_ENTRIES)
    private var loaded = false

    private fun cacheFile(context: Context): File = File(context.filesDir, FILE_NAME)

    @Synchronized
    private fun ensureLoaded(context: Context) {
        if (loaded) return
        loaded = true
        val f = cacheFile(context)
        if (!f.exists()) return
        try {
            engine.loadFromJsonString(f.readText())
        } catch (_: Throwable) {
            engine.clear()
        }
    }

    @Synchronized
    private fun persistAtomic(context: Context) {
        val target = cacheFile(context)
        val tmp = File(target.parentFile ?: context.filesDir, "$FILE_NAME.tmp")
        try {
            tmp.writeText(engine.toJsonString())
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (_: Throwable) {
            try {
                if (tmp.exists()) tmp.delete()
            } catch (_: Throwable) {
            }
        }
    }

    @Synchronized
    fun lookup(context: Context, key: DecisionCacheKey): CachedDecision? {
        ensureLoaded(context)
        return engine.lookup(key)
    }

    @Synchronized
    fun recordSuccess(context: Context, key: DecisionCacheKey, decision: CachedDecision): Boolean {
        ensureLoaded(context)
        val saved = engine.recordSuccess(key, decision)
        if (saved) persistAtomic(context)
        return saved
    }

    @Synchronized
    fun recordFailure(context: Context, key: DecisionCacheKey): Boolean {
        ensureLoaded(context)
        val evicted = engine.recordFailure(key)
        if (evicted) persistAtomic(context)
        return evicted
    }

    @Synchronized
    fun size(context: Context): Int {
        ensureLoaded(context)
        return engine.size()
    }

    @Synchronized
    fun clear(context: Context) {
        engine.clear()
        loaded = true
        try {
            val f = cacheFile(context)
            if (f.exists()) f.delete()
        } catch (_: Throwable) {
        }
    }
}
