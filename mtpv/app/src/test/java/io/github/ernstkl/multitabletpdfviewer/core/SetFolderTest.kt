package io.github.ernstkl.multitabletpdfviewer.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SetFolderTest {
    private fun song(name: String, hash: String = "h-$name", since: Long? = null, notes: String? = "notes of $name") =
        SetFolder.Song(name, hash, since, notes)

    private fun contents(vararg songs: SetFolder.Song, order: List<String> = songs.map { it.name }) =
        SetFolder.contents("ctrl", "Tablet", order, setOf("B.pdf"), songs.toList())

    @Test
    fun setDataNamesEachSongsNotesFile() {
        val c = contents(song("A.pdf"), song("B.pdf", notes = null), song("A.pdf", hash = "0123456789abcdef", since = 5))
        val data = JSONObject(c.setData)
        assertEquals(SetFolder.FORMAT, data.getInt("format"))
        assertEquals("ctrl", data.getString("controller"))
        assertEquals("B.pdf", data.getJSONArray("excluded").getString(0))
        val songs = data.getJSONArray("songs")
        assertEquals(3, songs.length())
        assertEquals("A.pdf.json", songs.getJSONObject(0).getString("notes"))
        assertTrue(!songs.getJSONObject(1).has("notes"))
        assertEquals("A.pdf.0123456789ab.json", songs.getJSONObject(2).getString("notes"))
        assertEquals(5L, songs.getJSONObject(2).getLong("missingSince"))
        assertEquals(setOf("A.pdf.json", "A.pdf.0123456789ab.json"), c.notes.keys)
        assertEquals("notes of A.pdf", c.notes["A.pdf.json"])
    }

    @Test
    fun fileNamesAreSafeAndUniqueIgnoringCase() {
        val names = SetFolder.fileNames(listOf(song("a.pdf"), song("A.pdf"), song("x:y?.pdf"), song(".hidden.pdf"), song("set")))
        assertEquals(listOf("a.pdf.json", "A.pdf~2.json", "x_y_.pdf.json", "_hidden.pdf.json", "set~2.json"), names)
    }

    @Test
    fun firstWriteWritesEverythingWithSetFileLast() {
        val c = contents(song("A.pdf"), song("B.pdf"))
        val plan = SetFolder.plan(c, emptySet(), null, written = 7)
        assertEquals(listOf("A.pdf.json", "B.pdf.json", SetFolder.SET_FILE), plan.write.map { it.first })
        assertEquals(1L, plan.copy.counter)
        val set = JSONObject(plan.write.last().second)
        assertEquals(1L, set.getLong("counter"))
        assertEquals(7L, set.getLong("written"))
    }

    @Test
    fun nothingChangedWritesNothing() {
        val c = contents(song("A.pdf"))
        val first = SetFolder.plan(c, emptySet(), null, written = 7)
        val again = SetFolder.plan(c, setOf("A.pdf.json", SetFolder.SET_FILE), first.copy, written = 8)
        assertTrue(again.isEmpty)
        assertEquals(first.copy, again.copy)
    }

    @Test
    fun changedNotesWriteThatFileAndSetFileWithNextCounter() {
        val first = SetFolder.plan(contents(song("A.pdf"), song("B.pdf")), emptySet(), null, written = 7)
        val c = contents(song("A.pdf"), song("B.pdf", notes = "more"))
        val plan = SetFolder.plan(c, setOf("A.pdf.json", "B.pdf.json", SetFolder.SET_FILE), first.copy, written = 8)
        assertEquals(listOf("B.pdf.json", SetFolder.SET_FILE), plan.write.map { it.first })
        assertEquals(2L, plan.copy.counter)
    }

    @Test
    fun filesDeletedFromTheFolderAreWrittenAgain() {
        val c = contents(song("A.pdf"))
        val first = SetFolder.plan(c, emptySet(), null, written = 7)
        val plan = SetFolder.plan(c, emptySet(), first.copy, written = 8)
        assertEquals(listOf("A.pdf.json", SetFolder.SET_FILE), plan.write.map { it.first })
    }

    @Test
    fun staleFilesAndLeftoversGo() {
        val c = contents(song("A.pdf"))
        val first = SetFolder.plan(c, emptySet(), null, written = 7)
        val existing = setOf("A.pdf.json", SetFolder.SET_FILE, "Old.pdf.json", "A.pdf.json.new")
        val plan = SetFolder.plan(c, existing, first.copy, written = 8)
        assertEquals(emptyList<String>(), plan.write.map { it.first })
        assertEquals(listOf("A.pdf.json.new", "Old.pdf.json"), plan.delete)
    }

    @Test
    fun notesFileHoldsStrokesAndErasedIdsPerPage() {
        val stroke = Stroke(42, Tool.PEN, 0, 0.01f, floatArrayOf(0.5f, 0.25f))
        val json = SetFolder.notesJson("A.pdf", "ha", mapOf(2 to NotesStore.Page(3, listOf(stroke), setOf(7L))))!!
        val o = JSONObject(json)
        assertEquals("A.pdf", o.getString("song"))
        assertEquals("ha", o.getString("hash"))
        val page = o.getJSONObject("pages").getJSONObject("2")
        assertEquals(42L, page.getJSONArray("strokes").getJSONObject(0).getLong("id"))
        assertEquals(7L, page.getJSONArray("erased").getLong(0))
        assertEquals(null, SetFolder.notesJson("A.pdf", "ha", emptyMap()))
    }
}

class NotesErasureTest {
    private fun s(id: Long) = Stroke(id, Tool.PEN, 0, 0.01f, floatArrayOf(0f, 0f))

    @Test
    fun strokesThatGoAwayAreErased() {
        assertEquals(setOf(1L, 2L), NotesErasure.erased(setOf(1L), listOf(s(2), s(3)), listOf(s(3))))
    }

    @Test
    fun writesOnlyToLocalStorageOutsideDownload() {
        val local = SetFolder.LOCAL_STORAGE
        assertTrue(SetFolder.mayWrite(local, "primary:Music/Sets/Gig"))
        assertTrue(SetFolder.mayWrite(local, "1A2B-3C4D:Sets"))
        assertTrue(SetFolder.mayWrite(local, "primary:Downloaded songs"))
        assertFalse(SetFolder.mayWrite(local, "primary:Download"))
        assertFalse(SetFolder.mayWrite(local, "primary:Download/Gig"))
        assertFalse(SetFolder.mayWrite(local, "1A2B-3C4D:download/Gig"))
        assertFalse(SetFolder.mayWrite("com.android.providers.downloads.documents", "raw:/storage/emulated/0/Download/Gig"))
        assertFalse(SetFolder.mayWrite("org.nextcloud.documents", "primary:Music"))
    }

    @Test
    fun strokesThatComeBackAreNotErased() {
        assertEquals(emptySet<Long>(), NotesErasure.erased(setOf(2L), listOf(s(1)), listOf(s(1), s(2))))
    }
}
