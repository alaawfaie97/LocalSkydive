package com.localskydive.agent.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasScreenPolicyTest {

    private fun el(
        index: Int, cls: String, l: Int, t: Int, r: Int, b: Int,
        label: String = "", id: String = "", clickable: Boolean = false
    ) = ScreenVerifier.ElementView(
        index = index, label = label, className = cls, viewId = id,
        bounds = ScreenVerifier.BoundsBox(l, t, r, b), clickable = clickable
    )

    private fun view(vararg els: ScreenVerifier.ElementView) =
        ScreenVerifier.SnapshotView("com.boundless.jawaker", 1440, 3120, els.toList(), windowCount = 2)

    /** Typical Jawaker Unity screen layout. */
    private val jawaker = view(
        el(0, "SurfaceView", 0, 0, 1440, 3120, label = "Game view", id = "unitySurfaceView"),
        el(1, "ImageView", 0, 235, 91, 438, id = "iv_shortcut_bar", clickable = true)
    )

    @Test
    fun jawakerIsACanvasScreen() {
        assertTrue(CanvasScreenPolicy.isCanvasScreen(jawaker))
    }

    @Test
    fun ordinaryScreensAreNot() {
        assertFalse(CanvasScreenPolicy.isCanvasScreen(view(el(0, "TextView", 0, 0, 1440, 3120, label = "text"))))
        // Small video preview inside a page
        assertFalse(CanvasScreenPolicy.isCanvasScreen(view(el(0, "SurfaceView", 0, 200, 1440, 1010))))
        // Camera/player with enough labeled controls: the UI tree suffices
        val controls = (1..4).map { el(it, "Button", 0, it * 100, 200, it * 100 + 90, label = "btn $it", clickable = true) }
        assertFalse(CanvasScreenPolicy.isCanvasScreen(view(el(0, "TextureView", 0, 0, 1440, 3120), *controls.toTypedArray())))
        assertFalse(CanvasScreenPolicy.isCanvasScreen(ScreenVerifier.SnapshotView("x", 0, 0, emptyList())))
    }

    private fun thumb(changed: Int) =
        PixelVerifier.thumbFromArgb(IntArray(64 * 64) { if (it >= 64 * 64 - changed) -1 else 0xFF000000.toInt() }, 64, 64)

    @Test
    fun oneMovedCardCountsAsAChangeButNoiseDoesNot() {
        // A ~90x240px card on a 1440x3120 screen maps to ~20 pixels in the thumbnail:
        // below the general drawing threshold (2%) and above the game threshold.
        val card = PixelVerifier.compare(thumb(0), thumb(20))!!
        assertFalse(card.changed)
        assertTrue(CanvasScreenPolicy.visiblyChanged(card))
        assertFalse(CanvasScreenPolicy.visiblyChanged(PixelVerifier.compare(thumb(0), thumb(3))))
        assertFalse(CanvasScreenPolicy.visiblyChanged(PixelVerifier.compare(thumb(0), thumb(0))))
        assertFalse(CanvasScreenPolicy.visiblyChanged(null))
    }

    @Test
    fun aNewPictureIsANewScreenForLoopGuards() {
        val base = ScreenVerifier.fingerprint(jawaker)
        assertEquals(CanvasScreenPolicy.fingerprint(base, 3), CanvasScreenPolicy.fingerprint(base, 3))
        assertNotEquals(CanvasScreenPolicy.fingerprint(base, 3), CanvasScreenPolicy.fingerprint(base, 4))
    }

    @Test
    fun noticesTellTheModelWhatItCanSee() {
        val blind = CanvasScreenPolicy.noImageNotice("rate limited")
        assertTrue(blind.contains("NO IMAGE") && blind.contains("rate limited"))
        assertEquals(blind, CanvasScreenPolicy.promptLine(blind))
        assertEquals("ZOOM IMAGE NOTICE: Tip: x", CanvasScreenPolicy.promptLine("Tip: x"))
        val joined = CanvasScreenPolicy.joinNotices(CanvasScreenPolicy.canvasNotice(), "crop")
        assertTrue(joined.startsWith("SCREEN NOTICE:") && joined.endsWith("ZOOM IMAGE NOTICE: crop"))
        assertTrue(CanvasScreenPolicy.canvasNotice().contains("\"action\":\"wait\""))
        val stopAnswer = CanvasScreenPolicy.blindStopAnswer("rate limited")
        assertTrue(stopAnswer.contains("rate limited"))
    }
}
