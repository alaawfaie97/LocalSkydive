package com.localskydive.agent

import com.localskydive.agent.memory.CachedDecision
import com.localskydive.agent.memory.DecisionCacheEngine
import com.localskydive.agent.memory.DecisionCacheKey
import com.localskydive.agent.memory.DecisionCachePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DecisionCacheStoreTest {

    private fun key(
        pkg: String = "com.android.settings",
        fp: String = "abc123def4567890",
        goal: String = "open wifi settings"
    ) = DecisionCacheKey(pkg, fp, DecisionCachePolicy.normalizeGoalKey(goal))

    @Test
    fun hitMissAndJsonRoundTrip() {
        val engine = DecisionCacheEngine(maxEntries = 10)
        val k = key()
        assertNull(engine.lookup(k))

        val saved = engine.recordSuccess(
            k,
            CachedDecision(
                actionKind = "tap_element",
                targetLabel = "Wi-Fi",
                targetViewId = "com.android.settings:id/wifi_row",
                targetIndexHint = 4
            ),
            nowMs = 1_000L
        )
        assertTrue(saved)
        assertEquals(1, engine.size())

        val hit = engine.lookup(k, nowMs = 2_000L)
        assertNotNull(hit)
        assertEquals("Wi-Fi", hit!!.targetLabel)
        assertEquals(1, hit.hitCount)
        assertEquals(0, hit.failCount)

        val json = engine.toJsonString()
        val restored = DecisionCacheEngine(maxEntries = 10)
        restored.loadFromJsonString(json)
        assertEquals(1, restored.size())

        val hitAfterReload = restored.lookup(k, nowMs = 3_000L)
        assertNotNull(hitAfterReload)
        assertEquals("com.android.settings:id/wifi_row", hitAfterReload!!.targetViewId)
        assertEquals(2, hitAfterReload.hitCount)
    }

    @Test
    fun immediateEvictionOnFirstFailure() {
        val engine = DecisionCacheEngine(maxEntries = 10)
        val k = key()
        assertTrue(
            engine.recordSuccess(
                k,
                CachedDecision("tap_element", "Display", "com.android.settings:id/display", 7)
            )
        )
        assertNotNull(engine.lookup(k))

        assertTrue(engine.recordFailure(k))
        assertEquals(0, engine.size())
        assertNull(engine.lookup(k))
    }

    @Test
    fun policyRejectsUnsafeGoalsAndActions() {
        val unsafeGoals = listOf(
            "",
            "remove contact ali from phone",
            "remove friend from list",
            "حذف أصدقاء سناب شات",
            "delete my account",
            "pay invoice now",
            "تحويل مبلغ للبنك",
            "send message to sara",
            "أرسل رسالة لأحمد",
            "enter otp verification code",
            "login with password"
        )
        for (g in unsafeGoals) {
            assertFalse("Expected goal rejected: $g", DecisionCachePolicy.isCacheableGoal(g))
        }

        val safeGoals = listOf(
            "open wifi settings",
            "افتح إعدادات الشاشة",
            "check battery percentage"
        )
        for (g in safeGoals) {
            assertTrue("Expected goal allowed: $g", DecisionCachePolicy.isCacheableGoal(g))
        }

        // Unsafe action kinds
        assertFalse(DecisionCachePolicy.isCacheableAction("tap", "Wi-Fi", ""))
        assertFalse(DecisionCachePolicy.isCacheableAction("type_text", "hello", "input"))
        assertFalse(DecisionCachePolicy.isCacheableAction("shell", "dumpsys", ""))
        assertFalse(DecisionCachePolicy.isCacheableAction("shizuku_shell", "ls", ""))
        assertFalse(DecisionCachePolicy.isCacheableAction("write_file", "out.txt", ""))

        // tap_element requires label or viewId
        assertFalse(DecisionCachePolicy.isCacheableAction("tap_element", "", ""))

        // Unsafe labels/viewIds on tap_element
        assertFalse(DecisionCachePolicy.isCacheableAction("tap_element", "Delete", ""))
        assertFalse(DecisionCachePolicy.isCacheableAction("tap_element", "Remove Friend", ""))
        assertFalse(DecisionCachePolicy.isCacheableAction("tap_element", "Send", ""))
        assertFalse(DecisionCachePolicy.isCacheableAction("tap_element", "Pay Now", ""))
        assertFalse(DecisionCachePolicy.isCacheableAction("tap_element", "Confirm", ""))
        assertFalse(DecisionCachePolicy.isCacheableAction("tap_element", "Yes", ""))
        assertFalse(DecisionCachePolicy.isCacheableAction("tap_element", "Allow", ""))
        assertFalse(DecisionCachePolicy.isCacheableAction("tap_element", "حذف", ""))
        assertFalse(DecisionCachePolicy.isCacheableAction("tap_element", "دفع الآن", ""))
        assertFalse(DecisionCachePolicy.isCacheableAction("tap_element", "إرسال", ""))
        assertFalse(DecisionCachePolicy.isCacheableAction("tap_element", "Settings", "com.app:id/btn_delete"))

        // Safe structural navigation actions allowed
        assertTrue(DecisionCachePolicy.isCacheableAction("tap_element", "Display", "com.android.settings:id/display"))
        assertTrue(DecisionCachePolicy.isCacheableAction("tap_element", "السطوع", ""))
        assertTrue(DecisionCachePolicy.isCacheableAction("open_app", "Settings", ""))
        assertTrue(DecisionCachePolicy.isCacheableAction("scroll_to_text", "About phone", ""))
    }
}
