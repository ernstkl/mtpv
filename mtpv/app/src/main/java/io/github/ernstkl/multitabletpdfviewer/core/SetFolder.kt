package io.github.ernstkl.multitabletpdfviewer.core

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * A folder set keeps its data in its folder, so that it is backed up wherever the folder is kept
 * and moves with it: MTPV-metadata/<controller ID>/ ([subfolderName]) holds set.json (song order, songs left out,
 * the songs) and one notes file per song with notes. Each controller installation writes only its
 * own subfolder. Songs are named by file name and PDF hash; the folder holds no internal IDs.
 * App storage stays the working copy; the folder is written when MTPV leaves the screen.
 */
object SetFolder {
    const val DIR = "MTPV-metadata"
    const val SET_FILE = "set.json"
    const val README = "README.txt"
    const val FORMAT = 1

    val README_TEXT = """
        Written by MTPV (Multi-Tablet PDF Viewer): the song order, the songs left out and the notes
        of the set in this folder, in one subfolder per MTPV installation. Do not edit or delete
        these files. Copy or move this folder together with the PDFs, and the set keeps its notes.
    """.trimIndent() + "\n"

    /**
     * A song as the folder keeps it: [name] and [hash] of its PDF; [missingSince] if its file is
     * gone or its content changed (see [MissingSong]); [notes] the content of its notes file, null
     * if it has no notes.
     */
    class Song(val name: String, val hash: String, val missingSince: Long?, val notes: String?)

    /** What a set folder should hold: notes files by name, and set.json without its counter and time. */
    class Contents(val notes: Map<String, String>, val setData: String)

    /**
     * Files to write, in order ([SET_FILE] last, so it never names a notes file not yet there),
     * files to delete after that, and what is then in the folder.
     */
    class WritePlan(val write: List<Pair<String, String>>, val delete: List<String>, val copy: FolderCopy) {
        val isEmpty get() = write.isEmpty() && delete.isEmpty()
    }

    fun contents(
        controller: String,
        controllerName: String,
        order: List<String>,
        excluded: Set<String>,
        songs: List<Song>,
    ): Contents {
        val withNotes = songs.filter { it.notes != null }
        val files = withNotes.zip(fileNames(withNotes)).toMap()
        val list = JSONArray()
        songs.forEach { s ->
            val o = JSONObject().put("name", s.name).put("hash", s.hash)
            files[s]?.let { o.put("notes", it) }
            s.missingSince?.let { o.put("missingSince", it) }
            list.put(o)
        }
        val data = JSONObject()
            .put("format", FORMAT)
            .put("controller", controller)
            .put("controllerName", controllerName)
            .put("order", JSONArray(order))
            .put("excluded", JSONArray(excluded.sortedWith(NaturalOrder)))
            .put("songs", list)
        return Contents(files.entries.associate { (s, f) -> f to s.notes!! }, data.toString())
    }

    /** set.json: [setData] with the [counter] of this write and when it was [written]. */
    fun setJson(setData: String, counter: Long, written: Long): String =
        JSONObject(setData).put("counter", counter).put("written", written).toString()

    /** The notes file of song [name] with PDF [hash], or null if [pages] holds nothing. */
    fun notesJson(name: String, hash: String, pages: Map<Int, NotesStore.Page>): String? {
        if (pages.isEmpty()) return null
        val p = JSONObject()
        pages.toSortedMap().forEach { (n, page) ->
            val o = JSONObject().put("strokes", NotesJson.toJson(page.strokes))
            if (page.erased.isNotEmpty()) o.put("erased", NotesJson.idsToJson(page.erased))
            p.put(n.toString(), o)
        }
        return JSONObject().put("format", FORMAT).put("song", name).put("hash", hash).put("pages", p).toString()
    }

    /**
     * What to write so that a folder holding [existing] (file names) holds [c], given what was
     * written last ([last]): files that are missing or changed, set.json if anything changed, with
     * the next counter. Every other file in the subfolder goes.
     */
    fun plan(c: Contents, existing: Set<String>, last: FolderCopy?, written: Long): WritePlan {
        val hashes = c.notes.mapValues { sha256(it.value) } + (SET_FILE to sha256(c.setData))
        val notes = c.notes.filter { (n, _) -> n !in existing || last?.hashes?.get(n) != hashes[n] }
        val setChanged = notes.isNotEmpty() || SET_FILE !in existing || last?.hashes?.get(SET_FILE) != hashes[SET_FILE]
        val counter = if (setChanged) (last?.counter ?: 0) + 1 else last?.counter ?: 0
        val write = notes.toList() + listOfNotNull(if (setChanged) SET_FILE to setJson(c.setData, counter, written) else null)
        val delete = existing.filter { it != SET_FILE && it !in c.notes }.sorted()
        return WritePlan(write, delete, FolderCopy(counter, hashes))
    }

    /**
     * A file name for each song's notes, unique in the folder even where case does not count:
     * the song's name made safe for any storage, plus part of the PDF hash for a missing song (it
     * may share its name with the song that has the new content).
     */
    fun fileNames(songs: List<Song>): List<String> {
        val taken = hashSetOf(SET_FILE.lowercase())
        return songs.map { s ->
            val base = safe(s.name) + if (s.missingSince != null) "." + s.hash.take(12) else ""
            var name = "$base.json"
            var i = 2
            while (!taken.add(name.lowercase())) name = "$base~${i++}.json"
            name
        }
    }

    private val UNSAFE = Regex("[\\u0000-\\u001f\"*/:<>?\\\\|]")

    private fun safe(name: String): String =
        name.replace(UNSAFE, "_").trim().take(150).replace(Regex("^\\.+"), "_").ifEmpty { "song" }

    /** A song as read back from a set folder, with its notes by page (revisions 0). */
    class ReadSong(val name: String, val hash: String, val missingSince: Long?, val pages: Map<Int, NotesStore.Page>)

    /** A set as a controller's subfolder holds it, read back and checked; [order] and [excluded] name only its songs. */
    class Data(
        val controller: String,
        val controllerName: String,
        val counter: Long,
        val order: List<String>,
        val excluded: Set<String>,
        val songs: List<ReadSong>,
    )

    const val MAX_FILE = 16L * 1024 * 1024
    private const val MAX_SONGS = 10_000
    private const val MAX_PAGE = 100_000
    private val HASH = Regex("[0-9a-f]{64}")

    /** The counter in [setJson], to try the newest subfolder first; null if it has none. */
    fun counter(setJson: String): Long? = runCatching { JSONObject(setJson).getLong("counter") }.getOrNull()

    /**
     * Reads a subfolder back: [setJson] and the notes files it names, whose content [notesFile]
     * gives by file name (null if missing or unreadable). The folder is input from outside, so
     * everything is checked; null if anything is wrong or of a newer format. A write cut short
     * leaves a broken file, so a broken subfolder counts as missing.
     */
    fun read(setJson: String, notesFile: (String) -> String?): Data? = runCatching {
        val o = JSONObject(setJson)
        require(o.getInt("format") in 1..FORMAT)
        val counter = o.getLong("counter").also { require(it >= 1) }
        val list = o.getJSONArray("songs")
        require(list.length() <= MAX_SONGS)
        val present = HashSet<String>()
        val songs = List(list.length()) { i ->
            val s = list.getJSONObject(i)
            val name = s.getString("name")
            require(name.isNotBlank() && name.length <= 1000 && '/' !in name)
            val hash = s.getString("hash")
            require(HASH.matches(hash))
            val since = if (s.has("missingSince")) s.getLong("missingSince").also { require(it >= 0) } else null
            if (since == null) require(present.add(name)) { "song twice" }
            val pages = if (s.has("notes")) {
                val file = s.getString("notes")
                require(file.endsWith(".json") && file != SET_FILE && '/' !in file)
                notesPages(notesFile(file)!!, name, hash)
            } else {
                emptyMap()
            }
            ReadSong(name, hash, since, pages)
        }
        val names = songs.mapTo(HashSet()) { it.name }
        fun strings(a: JSONArray?) = if (a == null) emptyList() else List(a.length()) { a.getString(it) }
        Data(
            controller = o.getString("controller"),
            controllerName = o.optString("controllerName"),
            counter = counter,
            order = strings(o.optJSONArray("order")).filter { it in names }.distinct(),
            excluded = strings(o.optJSONArray("excluded")).filterTo(HashSet()) { it in names },
            songs = songs,
        )
    }.getOrNull()

    private fun notesPages(text: String, name: String, hash: String): Map<Int, NotesStore.Page> {
        val o = JSONObject(text)
        require(o.getInt("format") in 1..FORMAT && o.getString("song") == name && o.getString("hash") == hash)
        val pages = o.getJSONObject("pages")
        val result = sortedMapOf<Int, NotesStore.Page>()
        for (key in pages.keys()) {
            val n = key.toInt()
            require(n in 1..MAX_PAGE && key == n.toString())
            val p = pages.getJSONObject(key)
            val strokes = NotesJson.fromJson(p.optJSONArray("strokes"))
            strokes.forEach { st ->
                require(st.points.size % 2 == 0 && st.points.all { it.isFinite() } && st.width.isFinite() && st.width > 0)
            }
            result[n] = NotesStore.Page(0, strokes, NotesJson.idsFromJson(p.optJSONArray("erased")))
        }
        return result
    }

    /**
     * The subfolders of other installations that may go: those older than this installation's own
     * ([own]), by the counters of their set.json ([counters] by subfolder name, null if unreadable).
     * Without an own subfolder, or one whose counter is unknown, none: they may be the only copy.
     * One that cannot be read stays too: it may be a newer format.
     */
    fun oldSubfolders(own: String, counters: Map<String, Long?>): List<String> {
        val mine = counters[own] ?: return emptyList()
        return counters.filter { (name, c) -> name != own && c != null && c < mine }.keys.sorted()
    }

    /** The provider of the tablet's own storage: internal storage, SD card, USB drive. */
    const val LOCAL_STORAGE = "com.android.externalstorage.documents"

    /**
     * Whether MTPV may write to the folder with [documentId] of provider [authority]: only to the
     * tablet's own storage, never to a cloud provider (each write would need the network at that
     * moment) and never below Download, where files come and go.
     */
    fun mayWrite(authority: String?, documentId: String): Boolean {
        if (authority != LOCAL_STORAGE) return false
        val top = documentId.substringAfter(':').trim('/').substringBefore('/')
        return !top.equals("Download", ignoreCase = true)
    }

    /**
     * The name of the subfolder of installation [uuid]: the first 8 hex digits of its UUID, short to
     * read in a file manager and still unique among one user's installations. set.json keeps the
     * whole UUID.
     */
    fun subfolderName(uuid: String): String = uuid.replace("-", "").take(8).lowercase()

    fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}
