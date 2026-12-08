package io.github.ernstkl.multitabletpdfviewer.controller

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import io.github.ernstkl.multitabletpdfviewer.core.FolderCopy
import io.github.ernstkl.multitabletpdfviewer.core.FolderFile
import io.github.ernstkl.multitabletpdfviewer.core.Library
import io.github.ernstkl.multitabletpdfviewer.core.LibraryEntry
import io.github.ernstkl.multitabletpdfviewer.core.LibraryLevel
import io.github.ernstkl.multitabletpdfviewer.core.MissingSong
import io.github.ernstkl.multitabletpdfviewer.core.NotesKey
import io.github.ernstkl.multitabletpdfviewer.core.SetFolder
import io.github.ernstkl.multitabletpdfviewer.core.SetRecord
import io.github.ernstkl.multitabletpdfviewer.core.SongEntry
import io.github.ernstkl.multitabletpdfviewer.core.StoredFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/**
 * Folders of PDFs, reached through the Storage Access Framework, and what the app remembers about
 * each of them in filesDir/sets/<key>.json. A folder is a document URI below a granted tree: the
 * picked folder itself, or one below the library folder. The key is the hash of the folder's
 * document ID, not of the URI, so the same folder is recognised however it was reached. A single
 * PDF opened without a folder has a record of its own, keyed by its document.
 */
class Folders(private val context: Context) {
    private val dir = File(context.filesDir, "sets").apply { mkdirs() }
    private val resolver get() = context.contentResolver

    /** Keeps access to the picked [tree] across restarts: read and write, or read only if that is all there is. */
    fun keepAccess(tree: Uri) {
        try {
            resolver.takePersistableUriPermission(tree, READ_WRITE)
        } catch (e: SecurityException) {
            resolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /** Releases every kept tree except those that [keep] (trees, or folders below them) are reached through. */
    fun releaseAllBut(keep: List<Uri>) {
        val needed = keep.mapNotNull { treeKey(it) }.toSet()
        resolver.persistedUriPermissions.filter { treeKey(it.uri) !in needed }.forEach {
            val flags = (if (it.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
                (if (it.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
            resolver.releasePersistableUriPermission(it.uri, flags)
        }
    }

    enum class WriteAccess { YES, NOT_GRANTED, NOT_SUPPORTED, NOT_LOCAL }

    /**
     * Whether MTPV can keep the set's data in [folder] ([SetFolder]): a folder stored on the tablet,
     * write access kept for the tree it is reached through, and a provider that can create files
     * there. See [SetFolder.mayWrite] for which folders count as on the tablet.
     */
    fun writeAccess(folder: Uri): WriteAccess {
        val key = treeKey(folder) ?: return WriteAccess.NOT_SUPPORTED
        if (!isLocal(folder)) return WriteAccess.NOT_LOCAL
        val kept = resolver.persistedUriPermissions.filter { treeKey(it.uri) == key }
        if (kept.none { it.isWritePermission }) {
            // Picked before MTPV asked for write access: the picker granted it anyway, it may still be taken.
            val taken = kept.any { runCatching { resolver.takePersistableUriPermission(it.uri, READ_WRITE) }.isSuccess }
            if (!taken) return WriteAccess.NOT_GRANTED
        }
        val flags = runCatching {
            resolver.query(folder, arrayOf(Document.COLUMN_FLAGS), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
        }.getOrNull() ?: 0
        return if (flags and Document.FLAG_DIR_SUPPORTS_CREATE != 0) WriteAccess.YES else WriteAccess.NOT_SUPPORTED
    }

    /** Whether [folder] is stored on the tablet, so MTPV keeps set data there ([SetFolder.mayWrite]). */
    fun isLocal(folder: Uri): Boolean {
        val id = runCatching { DocumentsContract.getDocumentId(folder) }.getOrNull()
            ?: treeKey(folder)?.second ?: return false
        return SetFolder.mayWrite(folder.authority, id)
    }

    /**
     * Each subfolder of [folder]'s MTPV-metadata, by name, with the counter in its set.json (null if
     * it has none or cannot be read). Empty if there is no MTPV-metadata.
     */
    fun subfolderCounters(folder: Uri): Map<String, Pair<Uri, Long?>> {
        val meta = list(folder)?.firstOrNull { it.isDir && it.name == SetFolder.DIR } ?: return emptyMap()
        val metaUri = DocumentsContract.buildDocumentUriUsingTree(folder, meta.id)
        return list(metaUri).orEmpty().filter { it.isDir }.associate { d ->
            val dir = DocumentsContract.buildDocumentUriUsingTree(folder, d.id)
            val set = list(dir)?.firstOrNull { !it.isDir && it.name == SetFolder.SET_FILE }?.let { readText(dir, it.id) }
            d.name to (dir to set?.let(SetFolder::counter))
        }
    }

    /** Deletes the folder [dir] with all it holds. */
    fun deleteFolder(dir: Uri) {
        if (!DocumentsContract.deleteDocument(resolver, dir)) throw IOException("cannot delete the folder")
    }

    enum class Presence { THERE, GONE, UNKNOWN }

    /**
     * Whether [folder] is still there. Gone only if the top of the folder it is reached through can
     * be read but [folder] cannot: without access, or with the storage removed, it is unknown.
     */
    fun presence(folder: Uri): Presence {
        fun readable(uri: Uri) = runCatching {
            resolver.query(uri, arrayOf(Document.COLUMN_DOCUMENT_ID), null, null, null)?.use { it.moveToFirst() } == true
        }.getOrDefault(false)
        if (!DocumentsContract.isTreeUri(folder)) return Presence.UNKNOWN
        if (readable(folder)) return Presence.THERE
        return if (readable(folderOf(folder))) Presence.GONE else Presence.UNKNOWN
    }

    /**
     * The set data in [folder]'s MTPV-metadata, newest first: of each controller's subfolder that
     * reads back whole ([SetFolder.read]), only the newest is read in full. Null if there is none.
     */
    fun readSetData(folder: Uri): SetFolder.Data? {
        val meta = list(folder)?.firstOrNull { it.isDir && it.name == SetFolder.DIR } ?: return null
        val metaUri = DocumentsContract.buildDocumentUriUsingTree(folder, meta.id)
        val candidates = list(metaUri).orEmpty().filter { it.isDir }.mapNotNull { d ->
            val dir = DocumentsContract.buildDocumentUriUsingTree(folder, d.id)
            val files = list(dir)?.filter { !it.isDir }?.associate { it.name to it.id } ?: return@mapNotNull null
            val set = files[SetFolder.SET_FILE]?.let { readText(dir, it) } ?: return@mapNotNull null
            val counter = SetFolder.counter(set) ?: return@mapNotNull null
            Triple(counter, set) { name: String -> files[name]?.let { readText(dir, it) } }
        }
        return candidates.sortedByDescending { it.first }.firstNotNullOfOrNull { (_, set, file) -> SetFolder.read(set, file) }
    }

    private fun readText(dir: Uri, id: String): String? = runCatching {
        resolver.openInputStream(DocumentsContract.buildDocumentUriUsingTree(dir, id))?.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > SetFolder.MAX_FILE) return@use null
            }
            out.toString(Charsets.UTF_8.name())
        }
    }.getOrNull()

    /**
     * MTPV's own subfolder for controller [controller] in [folder], MTPV-metadata/<controller>/,
     * created if needed, with a README in MTPV-metadata.
     */
    fun metadataDir(folder: Uri, controller: String): Uri {
        val meta = subfolder(folder, SetFolder.DIR)
        val metaFiles = files(meta)
        if (SetFolder.README !in metaFiles) {
            writeFile(meta, metaFiles, SetFolder.README, SetFolder.README_TEXT.toByteArray(), "text/plain")
        }
        return subfolder(meta, controller)
    }

    private fun subfolder(parent: Uri, name: String): Uri {
        list(parent)?.firstOrNull { it.isDir && it.name == name }?.let {
            return DocumentsContract.buildDocumentUriUsingTree(parent, it.id)
        }
        val uri = DocumentsContract.createDocument(resolver, parent, Document.MIME_TYPE_DIR, name)
            ?: throw IOException("cannot create $name")
        if (this.name(uri) != name) {
            runCatching { DocumentsContract.deleteDocument(resolver, uri) }
            throw IOException("the storage does not keep the name $name")
        }
        return uri
    }

    /** The files in [dir], by name to document ID. */
    fun files(dir: Uri): MutableMap<String, String> =
        list(dir)?.filter { !it.isDir }?.associate { it.name to it.id }?.toMutableMap()
            ?: throw IOException("cannot read the folder")

    /**
     * Writes [content] as file [name] in [dir], whose [files] (name to document ID) are kept up to
     * date. An existing file is overwritten in place; only a provider that cannot truncate a file
     * gets it deleted and created anew. A write cut short leaves a broken file; app storage still
     * has everything, and the next write repairs it.
     */
    fun writeFile(dir: Uri, files: MutableMap<String, String>, name: String, content: ByteArray, mime: String = OCTET) {
        files[name]?.let { id ->
            val uri = DocumentsContract.buildDocumentUriUsingTree(dir, id)
            val stream = try {
                resolver.openOutputStream(uri, "wt")
            } catch (e: Exception) {
                null
            }
            if (stream != null) {
                stream.use { it.write(content) }
                return
            }
            deleteFile(dir, files, name)
        }
        create(dir, files, name, content, mime)
    }

    fun deleteFile(dir: Uri, files: MutableMap<String, String>, name: String) {
        val id = files[name] ?: return
        DocumentsContract.deleteDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(dir, id))
        files -= name
    }

    /** "application/octet-stream" keeps the name as it is: with another type, a provider may add an extension. */
    private fun create(dir: Uri, files: MutableMap<String, String>, name: String, content: ByteArray, mime: String) {
        val uri = DocumentsContract.createDocument(resolver, dir, mime, name) ?: throw IOException("cannot create $name")
        if (this.name(uri) != name) {
            runCatching { DocumentsContract.deleteDocument(resolver, uri) }
            throw IOException("the storage does not keep the name $name")
        }
        files[name] = DocumentsContract.getDocumentId(uri)
        resolver.openOutputStream(uri, "w")?.use { it.write(content) } ?: throw IOException("cannot write $name")
    }

    /** Authority and tree document ID: the same for a tree URI and every document URI built on it. */
    private fun treeKey(uri: Uri): Pair<String?, String>? =
        runCatching { uri.authority to DocumentsContract.getTreeDocumentId(uri) }.getOrNull()

    fun name(folder: Uri): String =
        resolver.query(folder, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: DocumentsContract.getDocumentId(folder).substringAfterLast('/')

    /** PDFs directly in the folder; subfolders are not looked into. */
    fun pdfs(folder: Uri): List<FolderFile> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, DocumentsContract.getDocumentId(folder))
        val columns = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED,
        )
        val files = mutableListOf<FolderFile>()
        resolver.query(children, columns, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(1) ?: continue
                val mime = c.getString(2)
                if (mime == Document.MIME_TYPE_DIR) continue
                if (!Library.isPdf(name, mime)) continue
                files += FolderFile(
                    name, c.getString(0),
                    size = if (c.isNull(3)) -1 else c.getLong(3),
                    lastModified = if (c.isNull(4)) 0 else c.getLong(4),
                )
            }
        } ?: throw IOException("cannot read the folder")
        return files
    }

    /**
     * What the Sets dialog shows of [folder]: its PDFs and, for each subfolder, how many PDFs and
     * subfolders that holds. One query per subfolder, nothing deeper.
     */
    fun children(folder: Uri): LibraryLevel {
        val kids = list(folder) ?: throw IOException("cannot read the folder")
        val entries = kids.filter { it.isDir && !Library.isHidden(it.name) }.map { d ->
            val inner = list(DocumentsContract.buildDocumentUriUsingTree(folder, d.id)).orEmpty()
            LibraryEntry(d.name, d.id, inner.count { it.isPdf }, inner.count { it.isDir && !Library.isHidden(it.name) })
        }
        return LibraryLevel(kids.count { it.isPdf }, Library.visible(entries))
    }

    /** Document IDs from the top of [tree] down to [documentId], or null if the provider cannot tell. */
    fun pathTo(tree: Uri, documentId: String): List<String>? = runCatching {
        DocumentsContract.findDocumentPath(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, documentId))?.path
    }.getOrNull()

    /** The folder at [path], folder names from the top of [tree] down; null if there is none. */
    fun find(tree: Uri, path: List<String>): Uri? {
        var folder = folderOf(tree)
        for (name in path) {
            val child = list(folder)?.firstOrNull { it.isDir && it.name == name } ?: return null
            folder = DocumentsContract.buildDocumentUriUsingTree(folder, child.id)
        }
        return folder
    }

    private class Child(val id: String, val name: String, val mime: String?) {
        val isDir get() = mime == Document.MIME_TYPE_DIR
        val isPdf get() = !isDir && Library.isPdf(name, mime)
    }

    private fun list(folder: Uri): List<Child>? {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, DocumentsContract.getDocumentId(folder))
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
        return resolver.query(children, columns, null, null, null)?.use { c ->
            val kids = mutableListOf<Child>()
            while (c.moveToNext()) {
                val name = c.getString(1) ?: continue
                kids += Child(c.getString(0), name, c.getString(2))
            }
            kids
        }
    }

    fun open(folder: Uri, f: FolderFile): InputStream =
        resolver.openInputStream(DocumentsContract.buildDocumentUriUsingTree(folder, f.documentId))
            ?: throw IOException("cannot read ${f.name}")

    fun load(folder: Uri): SetRecord? = read(file(folder))

    /** Changes the record of [folder], if it has one, without losing a change saved meanwhile. */
    @Synchronized
    fun update(folder: Uri, f: (SetRecord) -> SetRecord): SetRecord? = load(folder)?.let(f)?.also { save(folder, it) }

    /** The records of all sets, to find a moved set or other copies of a song. */
    fun all(): List<SetRecord> =
        dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty().mapNotNull(::read)

    /** Forgets the record [r], whose folder is gone. */
    @Synchronized
    fun forget(r: SetRecord) {
        file(Uri.parse(r.folder)).delete()
    }

    /**
     * Forgets the record [r] after it moved to [folder]. Nothing happens if [folder] is the same
     * folder reached another way (another tree, or the tree URI itself): its record is the same file.
     */
    @Synchronized
    fun remove(r: SetRecord, folder: Uri) {
        val old = file(Uri.parse(r.folder))
        if (old != file(folder)) old.delete()
    }

    private fun read(f: File): SetRecord? {
        if (!f.isFile) return null
        return runCatching {
            val o = JSONObject(f.readText())
            val order = o.getJSONArray("order").let { a -> List(a.length()) { a.getString(it) } }
            val files = o.getJSONArray("files").let { a ->
                List(a.length()) { a.getJSONObject(it) }.map {
                    StoredFile(
                        FolderFile(it.getString("name"), it.getString("documentId"), it.getLong("size"), it.getLong("lastModified")),
                        it.getString("fileId"), it.getInt("pageCount"),
                    )
                }
            }
            val excluded = o.optJSONArray("excluded")?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty().toSet()
            val songs = o.optJSONObject("songs")?.let { j ->
                j.keys().asSequence().associateWith { n -> j.getJSONObject(n).let { SongEntry(it.getString("fileId"), it.getString("notesId")) } }
            }.orEmpty()
            val path = o.optJSONArray("path")?.let { a -> List(a.length()) { a.getString(it) } }
            val missing = o.optJSONArray("missing")?.let { a ->
                List(a.length()) { a.getJSONObject(it) }.map {
                    MissingSong(it.getString("name"), SongEntry(it.getString("fileId"), it.getString("notesId")), it.getLong("since"))
                }
            }.orEmpty()
            val copy = o.optJSONObject("folderCopy")?.let { c ->
                val h = c.getJSONObject("hashes")
                FolderCopy(c.getLong("counter"), h.keys().asSequence().associateWith { h.getString(it) })
            }
            SetRecord(
                o.optString("id").ifEmpty { NotesKey.newId() }, o.getString("folder"), o.getString("name"), order, files,
                excluded, songs, path, missing, copy,
            )
        }.getOrNull()
    }

    @Synchronized
    fun save(folder: Uri, r: SetRecord) {
        val files = JSONArray()
        r.files.forEach {
            files.put(
                JSONObject().put("name", it.file.name).put("documentId", it.file.documentId).put("size", it.file.size)
                    .put("lastModified", it.file.lastModified).put("fileId", it.fileId).put("pageCount", it.pageCount)
            )
        }
        val songs = JSONObject()
        r.songs.forEach { (n, e) -> songs.put(n, JSONObject().put("fileId", e.fileId).put("notesId", e.notesId)) }
        val o = JSONObject().put("id", r.id).put("folder", r.folder).put("name", r.name).put("order", JSONArray(r.order))
            .put("files", files).put("excluded", JSONArray(r.excluded.toList())).put("songs", songs)
            .put("lastOpened", System.currentTimeMillis())
        r.path?.let { o.put("path", JSONArray(it)) }
        if (r.missing.isNotEmpty()) {
            val missing = JSONArray()
            r.missing.forEach {
                missing.put(
                    JSONObject().put("name", it.name).put("fileId", it.entry.fileId).put("notesId", it.entry.notesId)
                        .put("since", it.since)
                )
            }
            o.put("missing", missing)
        }
        r.folderCopy?.let { c -> o.put("folderCopy", JSONObject().put("counter", c.counter).put("hashes", JSONObject(c.hashes))) }
        val f = file(folder)
        val tmp = File(dir, f.name + ".tmp")
        tmp.writeText(o.toString())
        tmp.renameTo(f)
    }

    /** Keyed by the document ID; a single PDF from a provider without document IDs by its URI. */
    private fun file(folder: Uri): File {
        val doc = runCatching { DocumentsContract.getDocumentId(folder) }.getOrDefault(folder.toString())
        val id = "${folder.authority}\n$doc"
        val key = MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir, "$key.json")
    }

    companion object {
        private const val READ_WRITE = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        private const val OCTET = "application/octet-stream"

        /** The top folder of a picked [tree], as a document URI. */
        fun folderOf(tree: Uri): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
    }
}
