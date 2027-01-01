package com.lanpage.app

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * [SiteContent] backed directly by Android's Storage Access Framework:
 *  - kind = "tree": one folder the user granted with ACTION_OPEN_DOCUMENT_TREE,
 *  - kind = "docs": several files picked with ACTION_OPEN_DOCUMENT.
 *
 * Nothing is copied into the app: files are streamed from the original place
 * through ContentResolver, so multi-GB files and 30 GB folders cost no extra
 * storage. Requires a persisted read grant (takePersistableUriPermission).
 */
class SafSiteContent(
    context: Context,
    private val source: DirectSource
) : SiteContent {
    private val resolver = context.applicationContext.contentResolver
    private val treeUri: Uri? = if (source.kind == "tree" && source.treeUri.isNotEmpty()) {
        try {
            Uri.parse(source.treeUri)
        } catch (_: Throwable) {
            null
        }
    } else null
    private val rootDocId: String? = treeUri?.let {
        try {
            DocumentsContract.getTreeDocumentId(it)
        } catch (_: Throwable) {
            null
        }
    }
    private val docIdByRel = ConcurrentHashMap<String, String>()

    override val origin: String get() = "direct"

    override val available: Boolean
        get() {
            return try {
                if (source.kind == "tree") {
                    val tu = treeUri ?: return false
                    val root = rootDocId ?: return false
                    val granted = resolver.persistedUriPermissions.any { it.uri == tu && it.isReadPermission }
                    if (!granted) return false
                    // Probe: can we actually list the root?
                    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tu, root)
                    resolver.query(
                        childrenUri,
                        arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null
                    )?.use { true } ?: false
                } else {
                    if (source.docs.isEmpty()) return false
                    source.docs.all { doc ->
                        val u = Uri.parse(doc.uri)
                        resolver.persistedUriPermissions.any { it.uri == u && it.isReadPermission }
                    }
                }
            } catch (_: Throwable) {
                false
            }
        }

    private class RawChild(
        val docId: String,
        val name: String,
        val size: Long,
        val isDir: Boolean,
        val lastModified: Long
    )

    private fun safeName(raw: String?): String? {
        val name = raw?.trim().orEmpty()
        if (name.isEmpty() || name == "." || name == "..") return null
        if (name.contains('/') || name.contains('\\') || name.contains('\u0000')) return null
        return name
    }

    private fun queryChildren(parentDocId: String): List<RawChild> {
        val tu = treeUri ?: return emptyList()
        val out = ArrayList<RawChild>()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tu, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        try {
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val timeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                while (cursor.moveToNext()) {
                    val docId = if (idIdx >= 0) cursor.getString(idIdx) else null
                    val name = if (nameIdx >= 0) safeName(cursor.getString(nameIdx)) else null
                    if (docId.isNullOrEmpty() || name == null) continue
                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else ""
                    val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                    val size = if (!isDir && sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else if (isDir) 0L else -1L
                    val mtime = if (timeIdx >= 0 && !cursor.isNull(timeIdx)) cursor.getLong(timeIdx) else 0L
                    out.add(RawChild(docId, name, size, isDir, mtime))
                }
            }
        } catch (_: Throwable) {
        }
        return out
    }

    private fun resolveDocId(rel: String): String? {
        if (rel.isEmpty()) return rootDocId
        if (!NativeCore.isSafeRelativePath(rel)) return null
        val tu = treeUri ?: return null
        var currentDoc = rootDocId ?: return null
        docIdByRel[rel]?.let { return it }
        val segments = rel.split('/')
        var currentPath = ""
        for ((index, seg) in segments.withIndex()) {
            if (seg.isEmpty()) return null
            val children = queryChildren(currentDoc)
            val child = children.firstOrNull { it.name == seg } ?: return null
            if (index < segments.size - 1 && !child.isDir) return null
            currentDoc = child.docId
            currentPath = if (currentPath.isEmpty()) seg else "$currentPath/$seg"
            docIdByRel[currentPath] = currentDoc
        }
        return currentDoc
    }

    private fun queryDocMeta(docId: String): RawChild? {
        val tu = treeUri ?: return null
        val docUri = DocumentsContract.buildDocumentUriUsingTree(tu, docId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        return try {
            resolver.query(docUri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val timeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else ""
                val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                val name = if (nameIdx >= 0) safeName(cursor.getString(nameIdx)) ?: "" else ""
                val size = if (!isDir && sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else if (isDir) 0L else -1L
                val mtime = if (timeIdx >= 0 && !cursor.isNull(timeIdx)) cursor.getLong(timeIdx) else 0L
                RawChild(docId, name, size, isDir, mtime)
            }
        } catch (_: Throwable) {
            null
        }
    }

    override fun stat(rel: String): ContentEntry? {
        return try {
            if (rel.isEmpty()) {
                return if (source.kind == "tree") {
                    if (treeUri == null) null else ContentEntry("", "", 0L, true, 0L)
                } else {
                    ContentEntry("", "", 0L, true, 0L)
                }
            }
            if (!NativeCore.isSafeRelativePath(rel)) return null
            if (source.kind == "docs") {
                val doc = source.docs.firstOrNull { it.name == rel } ?: return null
                return ContentEntry(rel, doc.name, docSize(doc.uri), false, 0L)
            }
            val docId = resolveDocId(rel) ?: return null
            val meta = queryDocMeta(docId) ?: return null
            val name = meta.name.ifEmpty { rel.substringAfterLast('/') }
            ContentEntry(rel, name, meta.size, meta.isDir, meta.lastModified)
        } catch (_: Throwable) {
            null
        }
    }

    override fun children(dirRel: String): List<ContentEntry>? {
        return try {
            if (source.kind == "docs") {
                if (dirRel.isNotEmpty()) return null
                return source.docs.map { doc -> ContentEntry(doc.name, doc.name, docSize(doc.uri), false, 0L) }
                    .sortedBy { it.name.lowercase(Locale.ROOT) }
            }
            val docId = if (dirRel.isEmpty()) rootDocId else resolveDocId(dirRel)
            if (docId == null) return null
            val raw = queryChildren(docId)
            if (dirRel.isEmpty() && rootDocId != null) docIdByRel[""] = rootDocId
            val list = raw.map { child ->
                val childRel = if (dirRel.isEmpty()) child.name else "$dirRel/${child.name}"
                if (child.isDir) docIdByRel[childRel] = child.docId
                ContentEntry(childRel, child.name, child.size, child.isDir, child.lastModified)
            }.filter { NativeCore.isSafeRelativePath(it.rel) }
                .sortedWith(compareBy<ContentEntry> { !it.isDirectory }.thenBy { it.name.lowercase(Locale.ROOT) })
            list
        } catch (_: Throwable) {
            null
        }
    }

    override fun listFiles(): List<ContentEntry> {
        return try {
            if (source.kind == "docs") {
                return source.docs.map { doc -> ContentEntry(doc.name, doc.name, docSize(doc.uri), false, 0L) }
            }
            val root = rootDocId ?: return emptyList()
            val out = ArrayList<ContentEntry>()
            walk(root, "", 0, out)
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun walk(parentDocId: String, prefix: String, depth: Int, out: MutableList<ContentEntry>) {
        if (depth > 24 || out.size >= 20000) return
        val children = try {
            queryChildren(parentDocId)
        } catch (_: Throwable) {
            return
        }
        for (child in children) {
            if (out.size >= 20000) return
            val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
            if (!NativeCore.isSafeRelativePath(rel)) continue
            if (child.isDir) docIdByRel[rel] = child.docId
            out.add(ContentEntry(rel, child.name, child.size, child.isDir, child.lastModified))
            if (child.isDir) walk(child.docId, rel, depth + 1, out)
        }
    }

    private fun docSize(uriString: String): Long {
        return try {
            val uri = Uri.parse(uriString)
            resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0 && !c.isNull(idx)) c.getLong(idx) else -1L
                } else -1L
            } ?: -1L
        } catch (_: Throwable) {
            -1L
        }
    }

    /** Resolves the content URI for [rel]; when [fresh] the cached docId chain is dropped and rebuilt. */
    private fun uriFor(rel: String, fresh: Boolean): Uri? {
        return try {
            if (source.kind == "docs") {
                val doc = source.docs.firstOrNull { it.name == rel } ?: return null
                Uri.parse(doc.uri)
            } else {
                val tu = treeUri ?: return null
                if (fresh) docIdByRel.clear()
                val docId = resolveDocId(rel) ?: return null
                DocumentsContract.buildDocumentUriUsingTree(tu, docId)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun skipFully(ins: InputStream, offset: Long) {
        if (offset <= 0L) return
        try {
            var skipped = 0L
            while (skipped < offset) {
                val n = ins.skip(offset - skipped)
                if (n > 0L) {
                    skipped += n
                } else {
                    // Some providers return 0 from skip(); fall back to reading one byte.
                    if (ins.read() < 0) break
                    skipped++
                }
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * 2.4.0: more tolerant SAF reader.
     *  1. openFileDescriptor (fast, supports seek) — retried once with a fresh docId chain if it fails;
     *  2. falls back to ContentResolver.openInputStream and skips to [offset] for providers that
     *     do not implement file descriptors (some network / archive / third-party providers throw
     *     IllegalArgumentException or FileNotFoundException here).
     */
    override fun open(rel: String, offset: Long): InputStream? {
        for (attempt in 0..1) {
            val uri = uriFor(rel, attempt == 1) ?: continue
            try {
                val pfd = resolver.openFileDescriptor(uri, "r")
                if (pfd != null) {
                    val ins = ParcelFileDescriptor.AutoCloseInputStream(pfd)
                    if (offset > 0L) {
                        var positioned = false
                        try {
                            ins.channel.position(offset)
                            positioned = true
                        } catch (_: Throwable) {
                        }
                        if (!positioned) skipFully(ins, offset)
                    }
                    return ins
                }
            } catch (_: Throwable) {
                // try next attempt
            }
            try {
                val uri2 = if (attempt == 0) uri else (uriFor(rel, true) ?: uri)
                val stream = resolver.openInputStream(uri2)
                if (stream != null) {
                    skipFully(stream, offset)
                    return stream
                }
            } catch (_: Throwable) {
                // try next attempt
            }
        }
        return null
    }

    override fun refresh() {
        docIdByRel.clear()
    }
}