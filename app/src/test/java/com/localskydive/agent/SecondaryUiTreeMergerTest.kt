package com.localskydive.agent

import android.graphics.Rect
import com.localskydive.agent.accessibility.ScreenSnapshot
import com.localskydive.agent.accessibility.SecondaryUiTreeMerger
import com.localskydive.agent.accessibility.UiElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondaryUiTreeMergerTest {

    private fun rectOf(l: Int, t: Int, r: Int, b: Int): Rect = Rect().apply {
        left = l
        top = t
        right = r
        bottom = b
    }

    private fun uiEl(
        index: Int,
        text: String = "",
        desc: String = "",
        viewId: String = "",
        l: Int = 10,
        t: Int = 10,
        r: Int = 200,
        b: Int = 80,
        clickable: Boolean = true
    ) = UiElement(
        index = index,
        text = text,
        contentDescription = desc,
        className = "android.widget.Button",
        viewId = viewId,
        bounds = rectOf(l, t, r, b),
        clickable = clickable,
        editable = false,
        scrollable = false
    )

    private fun snap(
        pkg: String = "com.example.app",
        elements: List<UiElement> = emptyList(),
        webViewNeedsRetry: Boolean = false
    ) = ScreenSnapshot(
        packageName = pkg,
        screenWidth = 1080,
        screenHeight = 2400,
        elements = elements,
        webViewNeedsRetry = webViewNeedsRetry
    )

    @Test
    fun shouldQuerySecondary_triggersOnSparseOrWebView_andSkipsRichOrBlocked() {
        assertTrue(
            SecondaryUiTreeMerger.shouldQuerySecondary(
                snapshot = snap(elements = listOf(uiEl(0, text = "Back"))),
                deepReadEnabled = true,
                shizukuReady = true
            )
        )
        assertTrue(
            SecondaryUiTreeMerger.shouldQuerySecondary(
                snapshot = snap(
                    elements = (0..5).map { uiEl(it, text = "Item $it") },
                    webViewNeedsRetry = true
                ),
                deepReadEnabled = true,
                shizukuReady = true
            )
        )
        assertFalse(
            SecondaryUiTreeMerger.shouldQuerySecondary(
                snapshot = snap(elements = (0..5).map { uiEl(it, text = "Item $it") }),
                deepReadEnabled = true,
                shizukuReady = true
            )
        )
        assertFalse(
            SecondaryUiTreeMerger.shouldQuerySecondary(
                snapshot = snap(elements = emptyList()),
                deepReadEnabled = false,
                shizukuReady = true
            )
        )
        assertFalse(
            SecondaryUiTreeMerger.shouldQuerySecondary(
                snapshot = snap(elements = emptyList()),
                deepReadEnabled = true,
                shizukuReady = false
            )
        )
        assertFalse(
            SecondaryUiTreeMerger.shouldQuerySecondary(
                snapshot = snap(pkg = "com.alrajhibank.retail", elements = emptyList()),
                deepReadEnabled = true,
                shizukuReady = true,
                safetyEnabled = true
            )
        )
        assertFalse(
            SecondaryUiTreeMerger.shouldQuerySecondary(
                snapshot = snap(elements = emptyList()),
                deepReadEnabled = true,
                shizukuReady = true,
                virtualDisplayActive = true
            )
        )
    }

    @Test
    fun parseAndMerge_addsNewNodes_deduplicatesExisting_masksPasswords_andSkipsEmptyContainers() {
        val primary = snap(
            elements = listOf(
                uiEl(0, text = "Save", viewId = "com.example.app:id/save", l = 100, t = 200, r = 300, b = 280)
            ),
            webViewNeedsRetry = true
        )
        val secondaryJson = """
            {
              "ok": true,
              "packageName": "com.example.app",
              "nodeCount": 5,
              "nodes": [
                {
                  "text": "Save",
                  "contentDesc": "",
                  "viewId": "com.example.app:id/save",
                  "className": "android.widget.Button",
                  "bounds": {"left": 102, "top": 201, "right": 298, "bottom": 279},
                  "clickable": true,
                  "editable": false
                },
                {
                  "text": "Continue Order",
                  "contentDesc": "",
                  "viewId": "com.example.app:id/continue_btn",
                  "className": "android.widget.Button",
                  "bounds": {"left": 100, "top": 400, "right": 500, "bottom": 500},
                  "clickable": true,
                  "editable": false
                },
                {
                  "text": "SuperSecret123",
                  "contentDesc": "SecretDesc",
                  "viewId": "com.example.app:id/pw",
                  "className": "android.widget.EditText",
                  "bounds": {"left": 100, "top": 600, "right": 900, "bottom": 700},
                  "clickable": true,
                  "editable": true,
                  "isPassword": true
                },
                {
                  "text": "",
                  "contentDesc": "",
                  "viewId": "",
                  "className": "android.widget.FrameLayout",
                  "bounds": {"left": 0, "top": 0, "right": 1080, "bottom": 2400},
                  "clickable": false,
                  "editable": false
                },
                {
                  "text": "Offscreen",
                  "contentDesc": "",
                  "viewId": "",
                  "className": "android.widget.TextView",
                  "bounds": {"left": 1200, "top": 100, "right": 1400, "bottom": 200},
                  "clickable": true,
                  "editable": false
                }
              ]
            }
        """.trimIndent()

        val result = SecondaryUiTreeMerger.parseAndMerge(primary, secondaryJson)
        assertTrue(result.used)
        assertEquals(2, result.addedCount)
        assertEquals(3, result.snapshot.elements.size)
        assertFalse(result.snapshot.webViewNeedsRetry)

        val addedContinue = result.snapshot.elements[1]
        assertEquals(1, addedContinue.index)
        assertEquals("Continue Order", addedContinue.text)
        assertEquals("com.example.app:id/continue_btn", addedContinue.viewId)

        val addedPw = result.snapshot.elements[2]
        assertTrue(addedPw.isPassword)
        assertEquals("", addedPw.text)
        assertEquals("", addedPw.contentDescription)
    }

    @Test
    fun parseAndMerge_rejectsBlockedSecondaryPackage_andMalformedJson() {
        val primary = snap(pkg = "", elements = emptyList())
        val blockedJson = """
            {
              "ok": true,
              "packageName": "com.alrajhibank.retail",
              "nodes": [
                {"text": "Balance", "contentDesc": "", "viewId": "", "className": "android.widget.TextView",
                 "bounds": {"left": 10, "top": 10, "right": 200, "bottom": 80}, "clickable": false, "editable": false}
              ]
            }
        """.trimIndent()
        val blocked = SecondaryUiTreeMerger.parseAndMerge(primary, blockedJson, safetyEnabled = true)
        assertFalse(blocked.used)
        assertEquals(0, blocked.addedCount)

        val malformed = SecondaryUiTreeMerger.parseAndMerge(primary, "{not json")
        assertFalse(malformed.used)
        assertEquals(0, malformed.addedCount)

        val errJson = SecondaryUiTreeMerger.parseAndMerge(primary, """{"ok":false,"error":"denied"}""")
        assertFalse(errJson.used)
    }
}
