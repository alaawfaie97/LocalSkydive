package com.localskydive.agent

import com.localskydive.agent.engine.SpeculativePlanner
import com.localskydive.agent.engine.VlmAction
import com.localskydive.agent.engine.VlmTimings
import com.localskydive.agent.voice.ContinuousVoiceCoordinator
import com.localskydive.agent.voice.ContinuousVoiceSession
import com.localskydive.agent.voice.ContinuousVoiceStage
import com.localskydive.agent.voice.ContinuousVoiceStop
import com.localskydive.agent.voice.continuousVoiceStopLabel
import com.localskydive.agent.voice.isStopListeningPhrase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Freedive Phase 4 — اختبارات:
 *  1) جلسة الاستماع المستمر [ContinuousVoiceSession]:
 *     - المايك مغلق أثناء التنفيذ/انتظار الموافقة/نطق الرد (RUNNING / WAITING_TTS) ومفتوح فقط أثناء LISTENING.
 *     - إعادة فتح الاستماع بعد انتهاء نطق الرد + تجديد ميزانية الصمت.
 *     - الإيقاف التلقائي: «توقف عن الاستماع»/«stop listening» · زر Stop · دقيقتان صمت · خطأ ·
 *       تسليم OTP · قفل الشاشة · تبديل التطبيق · تعطيل الخيار.
 *  2) التخطيط أثناء الكلام [SpeculativePlanner]:
 *     - debounce الـ 240ms (لا إرسال قبلها · مرة واحدة لكل نص · يُصفَّر عند تغيّر النص).
 *     - إلغاء/رمي التنبؤ عند تعديل النص الجزئي أو عند نص نهائي مختلف.
 *     - استهلاك الرد المُحضَّر عند تطابق النص النهائي + انتهاء صلاحيته (30 ثانية).
 *     - رفض إجراءات الخطأ أو المعتمدة على الشاشة (tap/scroll/type/...).
 */
class ContinuousVoiceAndSpeculativeTest {

    private class FakeClock(var t: Long = 1_000L) {
        fun read(): Long = t
        fun advance(ms: Long) {
            t += ms
        }
    }

    private fun timings(ms: Long = 50L) = VlmTimings(totalMs = ms, promptTokens = 20, predictedTokens = 8)

    private fun openWhatsApp() = VlmAction.OpenApp("whatsapp", "فتح واتساب")

    // ===== (1) ContinuousVoiceSession — المراحل والمايك =====

    @Test
    fun continuousSession_micClosedWhileRunningAndWaitingTts() {
        val clock = FakeClock()
        val session = ContinuousVoiceSession { clock.t }
        assertEquals(ContinuousVoiceStage.IDLE, session.stage)
        assertFalse(session.isLive)
        assertFalse(session.micAllowed)
        assertEquals(ContinuousVoiceStop.NONE, session.stopReason)

        assertTrue(session.start())
        assertTrue(session.isLive)
        assertTrue(session.isListening)
        assertTrue(session.micAllowed)
        assertEquals(ContinuousVoiceSession.SILENCE_LIMIT_MS, session.remainingSilenceMs())
        assertFalse("لا بدء مكرر أثناء جلسة حيّة", session.start())

        // النص النهائي أُرسل للوكيل → المايك مغلق تماماً أثناء التنفيذ/انتظار الموافقة.
        assertTrue(session.onSpeechSubmitted())
        assertEquals(ContinuousVoiceStage.RUNNING, session.stage)
        assertTrue(session.isLive)
        assertFalse(session.micAllowed)
        assertEquals(0L, session.remainingSilenceMs())

        // النتيجة المتحققة وصلت → ما زال المايك مغلقاً حتى ينتهي نطق الرد (منع الصدى).
        assertTrue(session.onAnswerReady())
        assertEquals(ContinuousVoiceStage.WAITING_TTS, session.stage)
        assertFalse(session.micAllowed)

        // انتهى النطق → عودة للاستماع مع مهلة صمت جديدة.
        clock.advance(20_000L)
        assertTrue(session.onTtsFinished())
        assertEquals(ContinuousVoiceStage.LISTENING, session.stage)
        assertTrue(session.micAllowed)
        assertEquals(ContinuousVoiceSession.SILENCE_LIMIT_MS, session.remainingSilenceMs())
    }

    @Test
    fun continuousSession_rejectsOutOfOrderTransitions() {
        val session = ContinuousVoiceSession { 1_000L }
        assertFalse("لا إرسال قبل بدء الجلسة", session.onSpeechSubmitted())
        assertFalse(session.onAnswerReady())
        assertFalse(session.onTtsFinished())
        assertFalse(session.onPartial("مرحبا"))
        assertFalse(session.tick())

        assertTrue(session.start())
        assertFalse("لا اكتمال قبل الإرسال", session.onAnswerReady())
        assertFalse("لا انتهاء نطق قبل النتيجة", session.onTtsFinished())
        assertTrue(session.onSpeechSubmitted())
        assertFalse("لا إرسال ثانٍ أثناء RUNNING", session.onSpeechSubmitted())

        // بعد الإيقاف يمكن بدء جلسة جديدة مع تصفير السبب.
        session.stop(ContinuousVoiceStop.STOP_BUTTON)
        assertEquals(ContinuousVoiceStop.STOP_BUTTON, session.stopReason)
        assertTrue(session.start())
        assertEquals(ContinuousVoiceStage.LISTENING, session.stage)
        assertEquals(ContinuousVoiceStop.NONE, session.stopReason)
    }

    @Test
    fun continuousSession_silenceTimeoutAfterTwoMinutes() {
        val clock = FakeClock(10_000L)
        val session = ContinuousVoiceSession { clock.t }
        assertTrue(session.start())

        clock.t = 10_000L + 119_999L
        assertFalse(session.tick())
        assertTrue(session.onRecognizerNoSpeech()) // ما زال داخل ميزانية الدقيقتين → إعادة تشغيل
        assertTrue(session.isListening)

        clock.t = 10_000L + 120_000L
        assertTrue("بعد دقيقتين صمت تُوقف الجلسة", session.tick())
        assertEquals(ContinuousVoiceStage.STOPPED, session.stage)
        assertEquals(ContinuousVoiceStop.SILENCE_TIMEOUT, session.stopReason)
        assertFalse(session.isLive)
        assertFalse(session.micAllowed)
        assertFalse(session.tick())
    }

    @Test
    fun continuousSession_partialRefreshesSilenceBudget() {
        val clock = FakeClock(0L)
        val session = ContinuousVoiceSession { clock.t }
        assertTrue(session.start())
        assertFalse(session.onPartial("   "))
        assertEquals(ContinuousVoiceSession.SILENCE_LIMIT_MS, session.remainingSilenceMs())

        clock.t = 60_000L
        assertTrue(session.onPartial("افتح واتساب"))
        assertEquals(ContinuousVoiceSession.SILENCE_LIMIT_MS, session.remainingSilenceMs())

        clock.t = 150_000L // 90 ثانية بعد آخر كلام → ما زال مسموحاً
        assertFalse(session.tick())
        assertTrue(session.onRecognizerNoSpeech())

        clock.t = 180_000L // 120 ثانية بالضبط بعد آخر كلام
        assertTrue(session.tick())
        assertEquals(ContinuousVoiceStop.SILENCE_TIMEOUT, session.stopReason)
    }

    @Test
    fun continuousSession_noSpeechPastDeadlineStopsImmediately() {
        val clock = FakeClock(0L)
        val session = ContinuousVoiceSession { clock.t }
        assertTrue(session.start())
        clock.t = 120_001L
        assertFalse(session.onRecognizerNoSpeech())
        assertEquals(ContinuousVoiceStage.STOPPED, session.stage)
        assertEquals(ContinuousVoiceStop.SILENCE_TIMEOUT, session.stopReason)
        // بعد الإيقاف لا اقتراحات كلام ولا إعادة فتح.
        assertFalse(session.onPartial("متأخر"))
        assertFalse(session.onRecognizerNoSpeech())
    }

    @Test
    fun continuousSession_ttsFinishedRenewsSilenceBudget() {
        val clock = FakeClock(0L)
        val session = ContinuousVoiceSession { clock.t }
        assertTrue(session.start())
        clock.t = 1_000L
        assertTrue(session.onSpeechSubmitted())
        clock.t = 10_000L
        assertTrue(session.onAnswerReady())

        // أثناء WAITING_TTS لا تعمل ميزانية الصمت (المهمة/النطق قد يطولان).
        clock.t = 130_000L
        assertFalse(session.tick())
        assertTrue(session.isWaitingTts)

        assertTrue(session.onTtsFinished())
        clock.t = 130_000L + 119_999L
        assertFalse(session.tick())
        clock.t = 130_000L + 120_000L
        assertTrue(session.tick())
        assertEquals(ContinuousVoiceStop.SILENCE_TIMEOUT, session.stopReason)
    }

    // ===== (2) ContinuousVoiceSession — شروط الإيقاف التلقائي =====

    @Test
    fun continuousSession_stopConditionsEachReason() {
        val reasons = listOf(
            ContinuousVoiceStop.STOP_PHRASE,
            ContinuousVoiceStop.STOP_BUTTON,
            ContinuousVoiceStop.SILENCE_TIMEOUT,
            ContinuousVoiceStop.ERROR,
            ContinuousVoiceStop.OTP_HANDOFF,
            ContinuousVoiceStop.SCREEN_LOCKED,
            ContinuousVoiceStop.APP_SWITCHED,
            ContinuousVoiceStop.DISABLED
        )
        for (reason in reasons) {
            val session = ContinuousVoiceSession { 5_000L }
            assertTrue(session.start())
            session.stop(reason)
            assertEquals("سبب الإيقاف $reason", ContinuousVoiceStage.STOPPED, session.stage)
            assertEquals(reason, session.stopReason)
            assertFalse(session.isLive)
            assertFalse(session.micAllowed)
            // أول سبب إيقاف يُحفظ ولا يُستبدل بإيقاف لاحق.
            session.stop(ContinuousVoiceStop.STOP_BUTTON)
            assertEquals(reason, session.stopReason)
        }
    }

    @Test
    fun continuousSession_errorStopAndReset() {
        val session = ContinuousVoiceSession { 5_000L }
        assertTrue(session.start())
        assertEquals(ContinuousVoiceStop.ERROR, session.onError())
        assertEquals(ContinuousVoiceStage.STOPPED, session.stage)
        assertEquals(ContinuousVoiceStop.ERROR, session.stopReason)
        session.reset()
        assertEquals(ContinuousVoiceStage.IDLE, session.stage)
        assertEquals(ContinuousVoiceStop.NONE, session.stopReason)
        assertFalse(session.isLive)
    }

    @Test
    fun stopListeningPhrases_arabicAndEnglish() {
        // نواهي الاستماع المستمر (عربي/إنجليزي)
        for (phrase in listOf(
            "توقف عن الاستماع",
            "توقّف عن الاستماع",
            "أوقف الاستماع",
            "اوقف الاستماع",
            "إيقاف الاستماع",
            "قف عن الاستماع",
            "توقف",
            "توقّف!",
            "stop listening",
            "Stop Listening.",
            "STOP LISTENING!",
            "stop hands-free",
            "stop hands free",
            "stop",
            "cancel"
        )) {
            assertTrue("يجب اعتبارها نهياً: $phrase", isStopListeningPhrase(phrase))
        }
        // أوامر عادية لا تُعدّ نهياً لجلسة الاستماع
        for (phrase in listOf(
            "",
            "   ",
            "افتح واتساب",
            "توقف عن الكلام",
            "stop timer",
            "stop the music",
            "شوف الشاشة وشو مكتوب فيها",
            "أوقف المؤقت"
        )) {
            assertFalse("ليست نهياً: $phrase", isStopListeningPhrase(phrase))
        }
        assertFalse(isStopListeningPhrase(null))
    }

    @Test
    fun continuousStopLabels_areArabicAndNonBlank() {
        for (reason in ContinuousVoiceStop.values()) {
            val label = continuousVoiceStopLabel(reason)
            if (reason == ContinuousVoiceStop.NONE) {
                assertEquals("", label)
            } else {
                assertTrue("التسمية العربية فارغة للسبب $reason", label.isNotBlank())
                assertTrue(label.contains("الاستماع المستمر"))
            }
        }
    }

    @Test
    fun coordinator_isManualAppSwitchRules() {
        assertFalse(ContinuousVoiceCoordinator.isManualAppSwitch("", "com.whatsapp"))
        assertFalse(ContinuousVoiceCoordinator.isManualAppSwitch("com.whatsapp", ""))
        assertFalse(ContinuousVoiceCoordinator.isManualAppSwitch(null, null))
        assertFalse(ContinuousVoiceCoordinator.isManualAppSwitch("com.whatsapp", "com.whatsapp"))
        assertFalse("SystemUI لا يُعدّ تبديل تطبيق", ContinuousVoiceCoordinator.isManualAppSwitch("com.whatsapp", "com.android.systemui"))
        assertTrue(ContinuousVoiceCoordinator.isManualAppSwitch("com.whatsapp", "com.instagram.android"))
    }

    // ===== (3) SpeculativePlanner — debounce 240ms =====

    @Test
    fun speculativePlanner_firesOnlyAfter240msStable() {
        val planner = SpeculativePlanner(now = { 0L })
        assertEquals(-1L, planner.dueInMs(1_000L))
        assertNull(planner.dueText(1_000L))

        assertTrue(planner.onPartial("افتح واتساب", atMs = 1_000L))
        assertEquals(240L, planner.dueInMs(1_000L))
        assertEquals(140L, planner.dueInMs(1_100L))
        assertNull("قبل 240ms لا إرسال", planner.dueText(1_239L))
        assertEquals("افتح واتساب", planner.dueText(1_240L))
        assertNull("يُرسل مرة واحدة فقط لنفس النص", planner.dueText(1_241L))
        assertEquals(-1L, planner.dueInMs(1_300L))

        // تكرار نفس النص الجزئي لا يصفّر الثبات ولا يعيد الإرسال.
        assertFalse(planner.onPartial("افتح واتساب", atMs = 1_300L))
        assertNull(planner.dueText(1_600L))
        assertEquals(-1L, planner.dueInMs(1_600L))

        // نص جديد → ثبات من جديد ثم إرسال واحد بعد 240ms (بعد التطبيع: «الآن» → «الان»).
        assertTrue(planner.onPartial("افتح واتساب الآن", atMs = 2_000L))
        assertNull(planner.dueText(2_239L))
        assertEquals("افتح واتساب الان", planner.dueText(2_240L))
        assertNull(planner.dueText(2_300L))
    }

    @Test
    fun speculativePlanner_finalBeforeDebounceResetsState() {
        val planner = SpeculativePlanner(now = { 0L })
        assertTrue(planner.onPartial("افتح", atMs = 1_000L))
        // النص النهائي جاء مختلفاً قبل انقضاء الـ240ms → لا شيء ويُصفَّر الانتظار.
        assertNull(planner.consumeFinal("افتح الإنستقرام", atMs = 1_100L))
        assertNull("لا إرسال بعد النص النهائي", planner.dueText(1_500L))
        assertEquals("", planner.currentPartial)
    }

    @Test
    fun speculativePlanner_normalizesTextForMatching() {
        val planner = SpeculativePlanner(now = { 0L })
        assertTrue(planner.onPartial("  افتح   وَاتساب  ", atMs = 0L))
        assertEquals("افتح واتساب", planner.currentPartial)
        planner.dueText(240L)
        assertTrue(planner.onPrepared("افتح واتساب", "sig", openWhatsApp(), timings(), atMs = 300L))
        // النص النهائي بمسافات/تشكيل مختلف يُطابق بعد التطبيع.
        val prepared = planner.consumeFinal("افتح واتساب ", atMs = 400L)
        assertNotNull(prepared)
        assertEquals("افتح واتساب", prepared!!.text)
        assertEquals("sig", prepared.signature)
    }

    // ===== (4) SpeculativePlanner — الإلغاء والاستهلاك =====

    @Test
    fun speculativePlanner_preparedConsumedOnMatchingFinal() {
        val planner = SpeculativePlanner(now = { 0L })
        assertTrue(planner.onPartial("افتح واتساب", atMs = 1_000L))
        assertEquals("افتح واتساب", planner.dueText(1_240L))
        assertTrue(planner.onPrepared("افتح واتساب", "sig", openWhatsApp(), timings(120L), atMs = 1_500L))
        assertTrue(planner.hasPrepared)
        assertTrue(planner.isFresh(1_600L))

        val prepared = planner.consumeFinal("افتح واتساب", atMs = 1_700L)
        assertNotNull(prepared)
        assertEquals("whatsapp", (prepared!!.action as VlmAction.OpenApp).appName)
        assertEquals("sig", prepared.signature)
        assertEquals(120L, prepared.timings.totalMs)
        assertFalse("الرد استُهلك", planner.hasPrepared)
        assertNull("لا استهلاك مكرر", planner.consumeFinal("افتح واتساب", atMs = 1_800L))
    }

    @Test
    fun speculativePlanner_modifiedTextCancelsAndDiscardsPrediction() {
        val planner = SpeculativePlanner(now = { 0L })
        assertTrue(planner.onPartial("افتح", atMs = 1_000L))
        assertEquals("افتح", planner.dueText(1_240L))
        assertTrue(planner.onPrepared("افتح", "sig", openWhatsApp(), timings(), atMs = 1_400L))
        assertTrue(planner.hasPrepared)

        // المستخدم عدّل كلامه → يُلغى التنبؤ المحضَّر فوراً ويُرمى.
        assertTrue(planner.onPartial("افتح الإنستقرام", atMs = 1_500L))
        assertFalse(planner.hasPrepared)
        assertNull(planner.preparedText)
        // رد متأخر للنص القديم (وصل بعد التعديل) يُرفض ولا يُخزَّن.
        assertFalse(planner.onPrepared("افتح", "sig", openWhatsApp(), timings(), atMs = 1_600L))
        assertFalse(planner.hasPrepared)
        // النص الجديد يحتاج ثباته الكامل 240ms ثم يُقبل ردّه (بعد التطبيع: «الإنستقرام» → «الانستقرام»).
        assertNull(planner.dueText(1_739L))
        assertEquals("افتح الانستقرام", planner.dueText(1_740L))
        assertTrue(planner.onPrepared("افتح الإنستقرام", "sig", VlmAction.OpenApp("instagram", "r"), timings(), atMs = 1_900L))
        val prepared = planner.consumeFinal("افتح الإنستقرام", atMs = 2_000L)
        assertNotNull(prepared)
        assertEquals("instagram", (prepared!!.action as VlmAction.OpenApp).appName)
    }

    @Test
    fun speculativePlanner_finalMismatchDiscardsPreparedResult() {
        val planner = SpeculativePlanner(now = { 0L })
        assertTrue(planner.onPartial("افتح واتساب", atMs = 1_000L))
        planner.dueText(1_240L)
        assertTrue(planner.onPrepared("افتح واتساب", "sig", openWhatsApp(), timings(), atMs = 1_400L))

        // النص النهائي مختلف عمّا حُضِّر له → يُرمى التنبؤ ويعود null.
        assertNull(planner.consumeFinal("افتح الإنستقرام", atMs = 1_600L))
        assertFalse(planner.hasPrepared)
        assertNull(planner.dueText(2_000L))
    }

    @Test
    fun speculativePlanner_expiredPreparedResultIsDiscarded() {
        val planner = SpeculativePlanner(now = { 0L })
        assertTrue(planner.onPartial("شو الوقت", atMs = 1_000L))
        planner.dueText(1_240L)
        assertTrue(planner.onPrepared("شو الوقت", "sig", VlmAction.Answer("الساعة الآن 10:00"), timings(), atMs = 1_300L))
        assertTrue(planner.isFresh(1_300L + SpeculativePlanner.PREPARED_TTL_MS))
        assertFalse(planner.isFresh(1_300L + SpeculativePlanner.PREPARED_TTL_MS + 1L))

        // بعد انتهاء الصلاحية (30 ثانية) لا يُستهلك الرد المُحضَّر.
        assertNull(
            planner.consumeFinal(
                "شو الوقت",
                atMs = 1_300L + SpeculativePlanner.PREPARED_TTL_MS + 1L
            )
        )
        assertFalse(planner.hasPrepared)
    }

    @Test
    fun speculativePlanner_rejectsErrorAndScreenDependentActions() {
        val planner = SpeculativePlanner(now = { 0L })
        assertTrue(planner.onPartial("اضغط بحث", atMs = 0L))
        planner.dueText(240L)
        // إجراء خطأ → مرفوض
        assertFalse(planner.onPrepared("اضغط بحث", "sig", VlmAction.Error("noop"), timings(), atMs = 300L))
        // إجراء يعتمد على الشاشة → مرفوض
        assertFalse(planner.onPrepared("اضغط بحث", "sig", VlmAction.TapElement(3, "r", "بحث"), timings(), atMs = 300L))
        assertFalse(planner.onPrepared("اضغط بحث", "sig", VlmAction.Tap(500f, 500f, "500,500", "r"), timings(), atMs = 300L))
        assertFalse(planner.onPrepared("اضغط بحث", "sig", VlmAction.Type("x", "r"), timings(), atMs = 300L))
        assertFalse(planner.hasPrepared)

        // الإجراءات المستقلة عن الشاشة مقبولة
        assertTrue(planner.onPrepared("اضغط بحث", "sig", VlmAction.OpenApp("whatsapp", "r"), timings(), atMs = 400L))
        assertTrue(planner.hasPrepared)

        assertTrue(SpeculativePlanner.isScreenIndependentAction(VlmAction.Answer("نص")))
        assertTrue(SpeculativePlanner.isScreenIndependentAction(VlmAction.OpenApp("x", "r")))
        assertTrue(SpeculativePlanner.isScreenIndependentAction(VlmAction.OpenSettings("wifi", "r")))
        assertTrue(SpeculativePlanner.isScreenIndependentAction(VlmAction.GetDeviceInfo("r")))
        assertTrue(SpeculativePlanner.isScreenIndependentAction(VlmAction.SetTimer(60, "r", "r")))
        assertFalse(SpeculativePlanner.isScreenIndependentAction(VlmAction.Error("x")))
        assertFalse(SpeculativePlanner.isScreenIndependentAction(VlmAction.TapElement(1, "r")))
        assertFalse(SpeculativePlanner.isScreenIndependentAction(VlmAction.Tap(1f, 2f, "1,2", "r")))
        assertFalse(SpeculativePlanner.isScreenIndependentAction(VlmAction.LongPress(index = 2)))
        assertFalse(SpeculativePlanner.isScreenIndependentAction(VlmAction.Drag(1f, 2f, 3f, 4f)))
        assertFalse(SpeculativePlanner.isScreenIndependentAction(VlmAction.Type("x", "r")))
        assertFalse(SpeculativePlanner.isScreenIndependentAction(VlmAction.PressKey("enter")))
        assertFalse(SpeculativePlanner.isScreenIndependentAction(VlmAction.Scroll("down", "r")))
        assertFalse(SpeculativePlanner.isScreenIndependentAction(VlmAction.ScrollToText("x")))
        assertFalse(SpeculativePlanner.isScreenIndependentAction(VlmAction.Back("r")))
        assertFalse(SpeculativePlanner.isScreenIndependentAction(VlmAction.Home("r")))
        assertFalse(SpeculativePlanner.isScreenIndependentAction(VlmAction.PickItems("t", "f.txt", emptyList(), true, "c", "r")))
        assertFalse(SpeculativePlanner.isScreenIndependentAction(VlmAction.CollectList()))
        assertFalse(SpeculativePlanner.isScreenIndependentAction(VlmAction.PointToElement(2)))
        assertFalse(SpeculativePlanner.isScreenIndependentAction(VlmAction.Done("تم")))
        assertFalse(SpeculativePlanner.isScreenIndependentAction(VlmAction.RequestHandoff("r")))
        assertFalse(SpeculativePlanner.isScreenIndependentAction(VlmAction.ShizukuShell("ls", "r")))
    }

    @Test
    fun speculativePlanner_cancelPendingClearsEverything() {
        val planner = SpeculativePlanner(now = { 0L })
        assertTrue(planner.onPartial("افتح واتساب", atMs = 0L))
        planner.dueText(240L)
        assertTrue(planner.onPrepared("افتح واتساب", "sig", openWhatsApp(), timings(), atMs = 300L))
        planner.cancelPending()
        assertFalse(planner.hasPrepared)
        assertEquals("", planner.currentPartial)
        assertNull(planner.dueText(500L))
        assertNull(planner.consumeFinal("افتح واتساب", atMs = 600L))
    }
}
