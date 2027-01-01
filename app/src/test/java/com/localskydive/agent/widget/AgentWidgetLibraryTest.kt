package com.localskydive.agent.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AgentWidgetLibraryTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun spec(title: String) = (AgentWidgetSchema.parse("""{"v":1,"title":"$title"}""") as WidgetSpecResult.Ok).spec
    private fun WidgetLibrary.titleAt(widget: Int) = (load(designOf(widget)) as? WidgetStored.Spec)?.spec?.title?.value

    @Test
    fun newDesignDoesNotReplaceExistingWidgets() {
        WidgetSpecStoreCore(File(temp.root, WidgetSpecStore.FILE_NAME)).saveSpec(spec("Prayer"))
        val lib = WidgetLibrary(temp.root)
        lib.adopt(intArrayOf(7))
        val birthday = lib.add(spec("Birthday"), 100L)!!
        lib.adopt(intArrayOf(7, 8))
        assertEquals("Prayer", lib.titleAt(7))
        assertEquals("Birthday", lib.titleAt(8))
        assertEquals(listOf("Birthday", "Prayer"), lib.list().map { it.spec.title.value })
        val again = WidgetLibrary(temp.root)
        assertEquals("Prayer", again.titleAt(7))
        again.bind(7, birthday)
        assertEquals("Birthday", again.titleAt(7))
    }

    @Test
    fun deleteStopsOnlyItsWidgets_andSameMillisecondIsSafe() {
        val lib = WidgetLibrary(temp.root)
        lib.adopt(intArrayOf(1))
        assertNull(lib.designOf(1))
        assertEquals(WidgetStored.Missing, lib.load(null))
        val a = lib.add(spec("A"), 5L)!!
        val b = lib.add(spec("B"), 5L)!!
        lib.bind(1, a)
        lib.bind(2, b)
        assertTrue(lib.delete(a))
        assertEquals(WidgetStored.Error(WidgetLibrary.MSG_DELETED), lib.load(lib.designOf(1)))
        assertEquals("B", lib.titleAt(2))
        lib.unbind(intArrayOf(1))
        assertNull(lib.designOf(1))
        assertTrue(!lib.delete("../bindings"))
    }
}
