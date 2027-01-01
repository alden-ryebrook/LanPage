package com.lanpage.app

import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.Locale

/**
 * One entry inside a site, addressed by its path relative to the site root.
 * Directories are only used for directory listings; files are used for
 * routing, entry resolution and admin state.
 */
data class ContentEntry(
    val rel: String,
    val name: String,
    val size: Long,
    val isDirectory: Boolean,
    val lastModified: Long = 0L
)

/**
 * Read-only view over a site's files. Two implementations exist:
 *  - [FileContent] for copies imported into filesDir/sites/<id>/,
 *  - SafSiteContent (Android) which reads a persisted SAF folder / documents
 *    in place without copying anything into the app.
 *
 * HttpServer only talks to this interface so both kinds behave identically.
 */
interface SiteContent {
    /** "imported" (copy in app storage) or "direct" (SAF, served in place). */
    val origin: String

    /** False when the underlying folder / grant disappeared or is unreadable. */
    val available: Boolean

    /** Every file below the root (recursive). Used for stats and entry auto-detection. */
    fun listFiles(): List<ContentEntry>

    /** Entry for [rel] (a file or a directory); empty rel means the root directory. */
    fun stat(rel: String): ContentEntry?

    /** Immediate children of directory [dirRel] ("" = root), sorted dirs-first then by name. */
    fun children(dirRel: String): List<ContentEntry>?

    /** Opens the file at [rel] positioned at [offset] bytes (0 = beginning). */
    fun open(rel: String, offset: Long): InputStream?

    /** Drops any cached listing (used by the "refresh files" action). */
    fun refresh()

    /** Real file on disk when the content is a normal directory (enables zero-copy sendfile). */
    fun fileFor(rel: String): File? = null
}

/** A normal directory inside the app's private storage. */
class FileContent(val rootDir: File) : SiteContent {
    override val origin: String get() = "imported"

    override val available: Boolean
        get() = try {
            rootDir.isDirectory
        } catch (_: Throwable) {
            false
        }

    private fun resolve(rel: String): File? = Sites.safeFileUnder(rootDir, rel)

    override fun listFiles(): List<ContentEntry> =
        scanFiles(rootDir).map { ContentEntry(it.rel, it.rel.substringAfterLast('/'), it.size, false) }

    override fun stat(rel: String): ContentEntry? {
        return try {
            if (rel.isEmpty()) {
                if (!rootDir.isDirectory) return null
                return ContentEntry("", "", 0L, true, rootDir.lastModified())
            }
            if (!NativeCore.isSafeRelativePath(rel)) return null
            val target = resolve(rel) ?: return null
            if (!target.exists()) return null
            val name = target.name
            if (target.isDirectory) ContentEntry(rel, name, 0L, true, target.lastModified())
            else ContentEntry(rel, name, target.length(), false, target.lastModified())
        } catch (_: Throwable) {
            null
        }
    }

    override fun children(dirRel: String): List<ContentEntry>? {
        return try {
            val dir = if (dirRel.isEmpty()) rootDir else resolve(dirRel) ?: return null
            if (!dir.isDirectory) return null
            val list = dir.listFiles()?.toList() ?: emptyList()
            val out = ArrayList<ContentEntry>()
            for (entry in list) {
                val name = entry.name
                if (name.startsWith(".") || name.contains('/') || name.contains('\\')) continue
                val rel = if (dirRel.isEmpty()) name else "$dirRel/$name"
                if (!NativeCore.isSafeRelativePath(rel)) continue
                if (entry.isDirectory) out.add(ContentEntry(rel, name, 0L, true, entry.lastModified()))
                else if (entry.isFile) out.add(ContentEntry(rel, name, entry.length(), false, entry.lastModified()))
            }
            out.sortedWith(compareBy<ContentEntry> { !it.isDirectory }.thenBy { it.name.lowercase(Locale.ROOT) })
        } catch (_: Throwable) {
            null
        }
    }

    override fun open(rel: String, offset: Long): InputStream? {
        return try {
            val file = resolve(rel) ?: return null
            if (!file.isFile) return null
            val fis = FileInputStream(file)
            if (offset > 0L) {
                try {
                    fis.channel.position(offset)
                } catch (_: Throwable) {
                    var skipped = 0L
                    while (skipped < offset) {
                        val n = fis.skip(offset - skipped)
                        if (n <= 0L) break
                        skipped += n
                    }
                }
            }
            fis
        } catch (_: Throwable) {
            null
        }
    }

    override fun refresh() {}

    override fun fileFor(rel: String): File? {
        return try {
            val f = if (rel.isEmpty()) rootDir else resolve(rel) ?: return null
            if (f.isFile) f else null
        } catch (_: Throwable) {
            null
        }
    }
}
/** A real folder outside the app storage, served in place (desktop junction / symlink / local path). */
class DirectFolderContent(val rootDir: File) : SiteContent {
    private val delegate = FileContent(rootDir)
    override val origin: String get() = "direct"
    override val available: Boolean
        get() = try { rootDir.isDirectory } catch (_: Throwable) { false }
    override fun listFiles(): List<ContentEntry> = if (available) delegate.listFiles() else emptyList()
    override fun stat(rel: String): ContentEntry? = if (available) delegate.stat(rel) else null
    override fun children(dirRel: String): List<ContentEntry>? = if (available) delegate.children(dirRel) else null
    override fun open(rel: String, offset: Long): InputStream? = if (available) delegate.open(rel, offset) else null
    override fun refresh() { delegate.refresh() }
    override fun fileFor(rel: String): File? = if (available) delegate.fileFor(rel) else null
}

/** A single file outside the app storage, served in place as a one-file site. */
class SingleFileContent(val file: File) : SiteContent {
    override val origin: String get() = "direct"
    override val available: Boolean
        get() = try { file.isFile } catch (_: Throwable) { false }
    private val fileName: String get() = file.name
    private fun entry(): ContentEntry = ContentEntry(fileName, fileName, try { file.length() } catch (_: Throwable) { 0L }, false, try { file.lastModified() } catch (_: Throwable) { 0L })

    override fun listFiles(): List<ContentEntry> = if (available) listOf(entry()) else emptyList()
    override fun stat(rel: String): ContentEntry? {
        if (rel.isEmpty()) return if (available) ContentEntry("", "", 0L, true, file.lastModified()) else null
        return if (rel == fileName && available) entry() else null
    }
    override fun children(dirRel: String): List<ContentEntry>? = if (dirRel.isEmpty() && available) listOf(entry()) else null
    override fun open(rel: String, offset: Long): InputStream? {
        if (rel != fileName || !available) return null
        return try {
            val fis = FileInputStream(file)
            if (offset > 0L) {
                try { fis.channel.position(offset) } catch (_: Throwable) {
                    var skipped = 0L
                    while (skipped < offset) {
                        val n = fis.skip(offset - skipped)
                        if (n <= 0L) break
                        skipped += n
                    }
                }
            }
            fis
        } catch (_: Throwable) { null }
    }
    override fun refresh() {}
    override fun fileFor(rel: String): File? = if (rel == fileName && available) file else null
}
