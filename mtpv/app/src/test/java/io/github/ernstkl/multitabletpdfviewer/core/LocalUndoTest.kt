package io.github.ernstkl.multitabletpdfviewer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalUndoTest {
    private fun s(id: Long) = Stroke(id, Tool.PEN, 0, 0.01f, floatArrayOf(0f, 0f))

    @Test
    fun onlyStrokesDrawnHereCount() {
        // 1 and 2 were there before (other screens, earlier); 3 and 4 are drawn here.
        var mine = LocalUndo.drawn(emptyList(), listOf(s(1), s(2)), listOf(s(1), s(2), s(3)))
        mine = LocalUndo.drawn(mine, listOf(s(1), s(2), s(3)), listOf(s(1), s(2), s(3), s(4)))
        assertEquals(listOf(3L, 4L), mine)
        assertTrue(LocalUndo.canUndo(mine, listOf(s(1), s(2), s(3), s(4))))
        val (page, left) = LocalUndo.undo(mine, listOf(s(1), s(2), s(3), s(4)))!!
        assertEquals(listOf(1L, 2L, 3L), page.map { it.id })
        assertEquals(listOf(3L), left)
        val (page2, left2) = LocalUndo.undo(left, page)!!
        assertEquals(listOf(1L, 2L), page2.map { it.id })
        assertFalse(LocalUndo.canUndo(left2, page2))
        assertNull(LocalUndo.undo(left2, page2))
    }

    @Test
    fun aStrokeErasedMeanwhileIsSkipped() {
        val mine = listOf(3L, 4L)
        // 4 was erased; 5 came from another screen.
        val (page, left) = LocalUndo.undo(mine, listOf(s(1), s(3), s(5)))!!
        assertEquals(listOf(1L, 5L), page.map { it.id })
        assertEquals(emptyList<Long>(), left)
    }

    @Test
    fun erasingAddsNothing() {
        assertEquals(listOf(3L), LocalUndo.drawn(listOf(3L), listOf(s(1), s(3)), listOf(s(3))))
    }
}
