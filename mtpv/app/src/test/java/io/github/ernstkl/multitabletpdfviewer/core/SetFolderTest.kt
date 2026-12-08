package io.github.ernstkl.multitabletpdfviewer.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    private val h1 = "1".repeat(64)
    private val h2 = "2".repeat(64)
    private val stroke = Stroke(42, Tool.PEN, -16777216, 0.003f, floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f))

    /** A subfolder as written: set.json and the notes files, by name. */
    private fun written(): Map<String, String> {
        val pages = mapOf(2 to NotesStore.Page(5, listOf(stroke), setOf(7L)))
        val songs = listOf(
            SetFolder.Song("A.pdf", h1, null, SetFolder.notesJson("A.pdf", h1, pages)),
            SetFolder.Song("B.pdf", h2, null, null),
            SetFolder.Song("A.pdf", h2, 99, SetFolder.notesJson("A.pdf", h2, pages)),
        )
        val c = SetFolder.contents("ctrl", "Tablet", listOf("B.pdf", "A.pdf", "Gone.pdf"), setOf("B.pdf", "Gone.pdf"), songs)
        return SetFolder.plan(c, emptySet(), FolderCopy(4, emptyMap()), written = 1).write.toMap()
    }

    private fun read(files: Map<String, String>) = SetFolder.read(files.getValue(SetFolder.SET_FILE)) { files[it] }

    @Test
    fun readsBackWhatWasWritten() {
        val files = written()
        assertEquals(5L, SetFolder.counter(files.getValue(SetFolder.SET_FILE)))
        val d = read(files)!!
        assertEquals("ctrl", d.controller)
        assertEquals("Tablet", d.controllerName)
        assertEquals(5L, d.counter)
        assertEquals(listOf("B.pdf", "A.pdf"), d.order)
        assertEquals(setOf("B.pdf"), d.excluded)
        assertEquals(listOf("A.pdf", "B.pdf", "A.pdf"), d.songs.map { it.name })
        assertEquals(listOf(null, null, 99L), d.songs.map { it.missingSince })
        val page = d.songs[0].pages.getValue(2)
        assertEquals(listOf(42L), page.strokes.map { it.id })
        assertEquals(0.3f, page.strokes[0].points[2], 1e-6f)
        assertEquals(setOf(7L), page.erased)
        assertTrue(d.songs[1].pages.isEmpty())
        assertEquals(h2, d.songs[2].hash)
        assertEquals(setOf(2), d.songs[2].pages.keys)
    }

    @Test
    fun aBrokenOrMissingFileMakesTheSubfolderCountAsMissing() {
        val files = written()
        val notesFile = files.keys.first { it != SetFolder.SET_FILE }
        assertNull(read(files - notesFile))
        assertNull(read(files + (notesFile to files.getValue(notesFile).take(20))))
        assertNull(read(files + (SetFolder.SET_FILE to files.getValue(SetFolder.SET_FILE).dropLast(1))))
    }

    @Test
    fun badInputIsRejected() {
        val files = written()
        fun withSet(f: (JSONObject) -> Unit) = files + (SetFolder.SET_FILE to JSONObject(files.getValue(SetFolder.SET_FILE)).also(f).toString())
        fun firstSong(f: (JSONObject) -> Unit) = withSet { f(it.getJSONArray("songs").getJSONObject(0)) }
        assertNull(read(withSet { it.put("format", SetFolder.FORMAT + 1) }))
        assertNull(read(withSet { it.put("counter", 0) }))
        assertNull(read(firstSong { it.put("hash", "xyz") }))
        assertNull(read(firstSong { it.put("name", "a/b.pdf") }))
        assertNull(read(firstSong { it.put("notes", "../x.json") }))
        assertNull(read(firstSong { it.put("name", "B.pdf") })) // a song twice
        val notesFile = files.keys.first { it.startsWith("A.pdf.json") }
        fun withNotes(f: (JSONObject) -> Unit) = files + (notesFile to JSONObject(files.getValue(notesFile)).also(f).toString())
        assertNull(read(withNotes { it.put("hash", h2) }))
        assertNull(read(withNotes { it.getJSONObject("pages").put("0", JSONObject()) }))
        assertNull(read(withNotes {
            it.getJSONObject("pages").getJSONObject("2").getJSONArray("strokes").getJSONObject(0).getJSONArray("points").put(0.5)
        }))
    }

    @Test
    fun subfolderNameIsTheStartOfTheUuid() {
        assertEquals("0d255007", SetFolder.subfolderName("0D255007-cad0-4aa1-b3aa-f4ce482ae1ab"))
    }

    @Test
    fun onlyOlderSubfoldersOfOthersGo() {
        assertEquals(listOf("a", "c"), SetFolder.oldSubfolders("me", mapOf("me" to 5L, "a" to 4L, "b" to 6L, "c" to 1L, "d" to null, "e" to 5L)))
        assertEquals(emptyList<String>(), SetFolder.oldSubfolders("me", mapOf("a" to 1L)))
        assertEquals(emptyList<String>(), SetFolder.oldSubfolders("me", mapOf("me" to null, "a" to 1L)))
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
}

class NotesErasureTest {
    private fun s(id: Long) = Stroke(id, Tool.PEN, 0, 0.01f, floatArrayOf(0f, 0f))

    @Test
    fun strokesThatGoAwayAreErased() {
        assertEquals(setOf(1L, 2L), NotesErasure.erased(setOf(1L), listOf(s(2), s(3)), listOf(s(3))))
    }

    @Test
    fun strokesThatComeBackAreNotErased() {
        assertEquals(emptySet<Long>(), NotesErasure.erased(setOf(2L), listOf(s(1)), listOf(s(1), s(2))))
    }
}
