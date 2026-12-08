package io.github.ernstkl.multitabletpdfviewer.core

/** A PDF as the folder lists it. [lastModified] is 0 if the provider does not know it. */
data class FolderFile(val name: String, val documentId: String, val size: Long, val lastModified: Long)

/** A folder file already copied into the cache. [pageCount] 0 means it is no readable PDF. */
data class StoredFile(val file: FolderFile, val fileId: String, val pageCount: Int)

/** A song of a set as its record keeps it: the hash of its PDF when it was last read, and the ID of its notes. */
data class SongEntry(val fileId: String, val notesId: String)

/**
 * A song whose file left the folder, or whose content changed ([name] is then also a song with
 * the new content), seen first at [since]. It stays hidden for [SongReconcile.KEEP_MS] with its
 * notes, place and tick, in case the file comes back: a folder still being copied or synced
 * can lack files for a while.
 */
data class MissingSong(val name: String, val entry: SongEntry, val since: Long)

/**
 * What the controller last wrote of a set into its folder ([SetFolder]): the [counter] of that
 * write and the SHA-256 of each file's content, by file name, so that unchanged files are not
 * written again.
 */
data class FolderCopy(val counter: Long, val hashes: Map<String, String>)

/**
 * What the app remembers about a folder of PDFs (or a single PDF): the song order and the songs
 * left out of the stream (both by file name), the files it copied last time, so that unchanged
 * files need not be read and hashed again, and the songs with their notes. [id] is random and
 * stays when the record moves to another folder (see [SetAdoption]); the songs' notes hang off it.
 * [path] holds the folder names from the library folder down to this one, null if not known.
 * [order] and [excluded] also hold the names of [missing] songs, so they get their place back.
 */
data class SetRecord(
    val id: String,
    val folder: String,
    val name: String,
    val order: List<String>,
    val files: List<StoredFile>,
    val excluded: Set<String> = emptySet(),
    val songs: Map<String, SongEntry> = emptyMap(),
    val path: List<String>? = null,
    val missing: List<MissingSong> = emptyList(),
    val folderCopy: FolderCopy? = null,
) {
    /** The stored copy of [f], if the folder still has the same file: same document, size and date. */
    fun unchanged(f: FolderFile): StoredFile? =
        files.firstOrNull { it.file == f && f.lastModified > 0 }

    /** Key of the notes of song [name], see [NotesKey]. */
    fun notesKey(name: String): String? = songs[name]?.let { NotesKey.of(id, it.notesId) }
}

/** What reading a folder again did to its songs, see [SongReconcile]. */
data class SongChanges(
    val songs: Map<String, SongEntry>,
    /** Old name to new name of each renamed song. */
    val renamed: Map<String, String>,
    /** Notes IDs of the songs dropped for good: missing for longer than [SongReconcile.KEEP_MS]. */
    val removed: List<String>,
    /** Names of the new songs; [songs] has them with new notes IDs. */
    val added: List<String>,
    /** The songs missing now, kept for a while. */
    val missing: List<MissingSong> = emptyList(),
)

/**
 * A song is a file name in a set. Its notes go with it while the file keeps its name and content,
 * and with a rename. When the file leaves the folder or its content changes, the song goes
 * missing: it is kept hidden, and a file with its content (the same name preferred) gets it back.
 * After [KEEP_MS] missing, it is dropped with its notes.
 */
object SongReconcile {
    const val KEEP_MS = 30L * 24 * 60 * 60 * 1000

    /**
     * [present] holds each PDF the folder lists now with its hash, null if it could not be read
     * this time (the song then stays as it is). Renames are a name gone and a new one with the
     * same hash; if several files qualify, document IDs ([oldDocs] by old name, [newDocs] by name)
     * pair them, and the rest count as missing and new. [missing] are the songs missing so far;
     * [now] dates the songs that go missing now and drops those missing for too long.
     */
    fun reconcile(
        old: Map<String, SongEntry>,
        oldDocs: Map<String, String>,
        present: Map<String, String?>,
        newDocs: Map<String, String>,
        newId: () -> String,
        missing: List<MissingSong> = emptyList(),
        now: Long = 0,
    ): SongChanges {
        val songs = LinkedHashMap<String, SongEntry>()
        val gone = mutableListOf<MissingSong>()
        val fresh = mutableListOf<String>()
        for ((name, hash) in present) {
            val o = old[name]
            when {
                o == null -> if (hash != null) fresh += name
                hash == null || hash == o.fileId -> songs[name] = o
                else -> {
                    gone += MissingSong(name, o, now)
                    fresh += name
                }
            }
        }
        val left = old.keys.filter { it !in present }
        val renamed = LinkedHashMap<String, String>()
        val freshByHash = fresh.groupBy { present.getValue(it) }
        for ((hash, from) in left.groupBy { old.getValue(it).fileId }) {
            val to = freshByHash[hash] ?: continue
            if (from.size == 1 && to.size == 1) {
                renamed[from[0]] = to[0]
            } else {
                for (g in from) {
                    val doc = oldDocs[g] ?: continue
                    to.firstOrNull { newDocs[it] == doc && it !in renamed.values }?.let { renamed[g] = it }
                }
            }
        }
        renamed.forEach { (from, to) -> songs[to] = old.getValue(from) }
        gone += left.filter { it !in renamed }.map { MissingSong(it, old.getValue(it), now) }
        // A file whose content belonged to a missing song gets it back, the same name first.
        val pool = (missing + gone).toMutableList()
        val added = mutableListOf<String>()
        for (name in fresh.filter { it !in renamed.values }) {
            val hash = present.getValue(name)
            val back = pool.filter { it.entry.fileId == hash }
                .let { c -> c.firstOrNull { it.name == name } ?: c.maxByOrNull { it.since } }
            if (back == null) {
                added += name
                songs[name] = SongEntry(hash!!, newId())
            } else {
                pool -= back
                songs[name] = back.entry
                if (back.name != name && back.name !in present) renamed[back.name] = name
            }
        }
        val (expired, kept) = pool.partition { now - it.since > KEEP_MS }
        return SongChanges(songs, renamed, expired.map { it.entry.notesId }, added, kept)
    }
}

/**
 * Moving the library gives each folder a new document ID, so its record is not found by key any
 * more. A folder without a record takes over the one with the same path below the library folder,
 * if most of that record's songs are still there. Needed for sets whose folder holds no set data
 * of its own ([SetFolder]: a cloud folder, say); newer data in the folder still wins.
 */
object SetAdoption {
    fun pick(records: List<SetRecord>, path: List<String>, present: Collection<String>): SetRecord? {
        val names = present.toSet()
        return records
            .filter { it.path == path }
            .map { it to it.songs.keys.count { n -> n in names } }
            .filter { (r, kept) -> 2 * kept >= r.songs.size }
            .maxByOrNull { it.second }?.first
    }
}

/** A song whose notes another song with the same PDF can copy: song [name] of set [set]. */
data class NotesSource(val set: String, val name: String, val notesKey: String)

/**
 * A new set starts without notes; a song gets those of another song only when asked to, from any
 * set, the same one included, whose PDF has exactly the same content.
 */
object NotesSources {
    /** The songs in [records] whose PDF is [fileId], except the one with notes [except]. */
    fun of(records: List<SetRecord>, fileId: String, except: String): List<NotesSource> =
        records.flatMap { r ->
            r.songs.filter { (_, e) -> e.fileId == fileId }.keys
                .map { NotesSource(r.name, it, r.notesKey(it)!!) }
                .filter { it.notesKey != except }
        }
}
