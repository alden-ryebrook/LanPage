package com.lanpage.app

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException

/** Result of copying selected documents into the staging folder. */
data class CopyStats(
    val files: Int,
    val htmlFiles: Int,
    val bytes: Long,
    val problems: List<String>
)

/** Result returned to the UI after one import attempt (copy + create site). */
data class ImportResult(
    val ok: Boolean,
    val title: String,
    val detail: String,
    val siteSlug: String? = null,
    val siteTitle: String? = null,
    val files: Int = 0,
    val htmlFiles: Int = 0,
    val bytes: Long = 0L
)

/**
 * Copies documents chosen through Android's Storage Access Framework into a
 * private staging folder. The staging folder is then turned into a new site
 * by [Sites.createFromStaging].
 */
object ImportManager {
    private const val MAX_TOTAL_BYTES = 1024L * 1024L * 1024L
    private const val MAX_SINGLE_FILE = 512L * 1024L * 1024L
    private const val MAX_FILES = 2000
    private const val MAX_DEPTH = 20

    private class Counter {
        var files = 0
        var bytes = 0L
        var limitNoted = false
    }

    fun copySelection(context: Context, uris: List<String>, tree: Boolean, staging: File): CopyStats {
        if (uris.isEmpty()) return CopyStats(0, 0, 0L, listOf("没有收到所选内容"))
        // Guard against filling the device: copying needs free space; in-place references do not.
        val freeBytes = try {
            staging.parentFile?.usableSpace?.takeIf { it > 0 } ?: 0L
        } catch (_: Throwable) {
            0L
        }
        val reserveBytes = 32L * 1024L * 1024L
        if (freeBytes > 0 && freeBytes < reserveBytes) {
            return CopyStats(0, 0, 0L, listOf("手机可用存储空间不足（剩余约 ${freeBytes / (1024 * 1024)} MB）。复制导入需要额外空间，建议改用“引用文件夹/文件”，不会复制文件、不占空间。"))
        }
        try {
            staging.deleteRecursively()
            if (!staging.mkdirs() && !staging.isDirectory) {
                return CopyStats(0, 0, 0L, listOf("无法创建临时目录"))
            }
        } catch (t: Throwable) {
            return CopyStats(0, 0, 0L, listOf("无法创建临时目录：${cleanMessage(t)}"))
        }

        val output = StringBuilder()
        val problems = ArrayList<String>()
        val counter = Counter()
        if (tree) {
            try {
                val treeUri = Uri.parse(uris[0])
                val rootId = DocumentsContract.getTreeDocumentId(treeUri)
                val rootDocument = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId)
                copyDirectory(context, treeUri, rootDocument, staging, "", 0, output, counter, problems)
            } catch (t: Throwable) {
                problems.add(cleanMessage(t, "读取文件夹失败"))
            }
        } else {
            val usedNames = HashSet<String>()
            for ((index, raw) in uris.withIndex()) {
                val fallback = "file-${index + 1}"
                try {
                    val uri = Uri.parse(raw)
                    val display = displayName(context, uri, fallback)
                    var safe = sanitizeName(display) ?: fallback
                    safe = uniqueName(safe, usedNames)
                    val destination = File(staging, safe)
                    copyFile(context, uri, destination, safe, output, counter, problems)
                } catch (t: Throwable) {
                    problems.add(cleanMessage(t, "读取文件失败"))
                }
            }
        }

        val copied = ArrayList<Pair<String, Long>>()
        for (line in output.toString().split('\n')) {
            val parts = line.split('\t', limit = 3)
            if (parts.size == 3 && parts[0] == "OK") {
                val rel = parts[1].replace('\\', '/')
                if (NativeCore.isSafeRelativePath(rel)) {
                    val size = parts[2].trim().toLongOrNull() ?: 0L
                    copied.add(Pair(rel, size))
                }
            }
        }
        val htmlCount = copied.count { isHtmlPath(it.first) }
        return CopyStats(copied.size, htmlCount, copied.sumOf { it.second }, problems.take(40))
    }

    /** Display/base name for the new site when importing a folder tree. */
    fun treeName(context: Context, treeUriString: String): String {
        try {
            val treeUri = Uri.parse(treeUriString)
            val rootId = DocumentsContract.getTreeDocumentId(treeUri)
            val rootDocument = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId)
            val queried = displayName(context, rootDocument, "")
            if (queried.isNotBlank()) return queried.trim()
            val tail = Uri.decode(rootId.substringAfter(':')).substringAfterLast('/').trim()
            if (tail.isNotEmpty()) return tail
        } catch (_: Throwable) {
        }
        return "我的站点"
    }

    /** Base name for the new site when importing one or more files. */
    fun filesBaseName(context: Context, uris: List<String>): String {
        if (uris.isEmpty()) return "我的站点"
        val first = try {
            displayName(context, Uri.parse(uris[0]), "")
        } catch (_: Throwable) {
            ""
        }
        val trimmed = first.trim()
        if (trimmed.isEmpty()) return "我的站点"
        val dot = trimmed.lastIndexOf('.')
        val base = if (dot > 0) trimmed.substring(0, dot) else trimmed
        return base.trim().ifEmpty { "我的站点" }
    }

    private fun copyDirectory(
        context: Context,
        treeUri: Uri,
        documentUri: Uri,
        destinationDir: File,
        prefix: String,
        depth: Int,
        output: StringBuilder,
        counter: Counter,
        problems: MutableList<String>
    ) {
        if (depth > MAX_DEPTH) {
            problems.add("文件夹层级过深，已跳过：$prefix")
            return
        }
        val resolver = context.contentResolver
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        try {
            val documentId = DocumentsContract.getDocumentId(documentUri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)
            val cursor = resolver.query(childrenUri, projection, null, null, null)
            if (cursor == null) {
                problems.add("无法读取文件夹，请换一个文件管理器重试")
                return
            }
            cursor.use { c ->
                while (c.moveToNext()) {
                    if (counter.files >= MAX_FILES) {
                        if (!counter.limitNoted) {
                            counter.limitNoted = true
                            problems.add("文件数量超过 $MAX_FILES 个，其余未导入")
                        }
                        break
                    }
                    val childId = c.getString(0) ?: continue
                    val childDisplay = c.getString(1)
                    val mimeType = c.getString(2)
                    val safe = sanitizeName(childDisplay) ?: continue
                    val relative = if (prefix.isEmpty()) safe else "$prefix/$safe"
                    if (!NativeCore.isSafeRelativePath(relative)) continue
                    val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                    if (DocumentsContract.Document.MIME_TYPE_DIR == mimeType) {
                        val subDir = File(destinationDir, safe)
                        if (subDir.exists() || subDir.mkdirs()) {
                            copyDirectory(context, treeUri, childUri, subDir, relative, depth + 1, output, counter, problems)
                        } else {
                            problems.add("无法创建子目录：$relative")
                        }
                    } else {
                        val destination = File(destinationDir, safe)
                        copyFile(context, childUri, destination, relative, output, counter, problems)
                    }
                }
            }
        } catch (t: Throwable) {
            if (problems.size < 40) problems.add(cleanMessage(t, "读取文件夹失败"))
        }
    }

    private fun copyFile(
        context: Context,
        uri: Uri,
        destination: File,
        relativePath: String,
        output: StringBuilder,
        counter: Counter,
        problems: MutableList<String>
    ) {
        if (counter.files >= MAX_FILES) {
            if (!counter.limitNoted) {
                counter.limitNoted = true
                if (problems.size < 40) problems.add("文件数量超过 $MAX_FILES 个，其余未导入")
            }
            return
        }
        var copied = 0L
        try {
            val parent = destination.parentFile
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw IOException("无法创建目录")
            }
            val input = context.contentResolver.openInputStream(uri) ?: throw IOException("无法打开文件")
            input.use { ins ->
                destination.outputStream().use { outs ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = ins.read(buffer)
                        if (read < 0) break
                        copied += read
                        if (copied > MAX_SINGLE_FILE) throw IOException("单个文件超过 512 MB 上限，请改用“引用文件夹/文件”原地引用")
                        if (counter.bytes + copied > MAX_TOTAL_BYTES) throw IOException("复制导入内容超过 1 GB 上限，请改用“引用文件夹/文件”原地引用")
                        outs.write(buffer, 0, read)
                    }
                    outs.flush()
                }
            }
            counter.files += 1
            counter.bytes += copied
            output.append("OK\t").append(relativePath).append('\t').append(copied).append('\n')
        } catch (t: Throwable) {
            try {
                if (destination.exists()) destination.delete()
            } catch (_: Throwable) {
            }
            if (problems.size < 40) {
                problems.add("${cleanMessage(t, "读取文件失败")}（$relativePath）")
            }
        }
    }

    private fun displayName(context: Context, uri: Uri, fallback: String): String {
        try {
            val cursor = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            if (cursor != null) {
                cursor.use { c ->
                    if (c.moveToFirst()) {
                        val value = c.getString(0)
                        if (!value.isNullOrBlank()) return value.trim()
                    }
                }
            }
        } catch (_: Throwable) {
        }
        val last = uri.lastPathSegment
        if (!last.isNullOrEmpty()) {
            val slash = last.lastIndexOf('/')
            val tail = if (slash >= 0) last.substring(slash + 1) else last
            if (tail.isNotBlank()) return Uri.decode(tail)
        }
        return fallback
    }

    private fun cleanMessage(t: Throwable, fallback: String = "操作失败"): String {
        val raw = t.message?.trim().takeUnless { it.isNullOrEmpty() } ?: fallback
        return raw.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
    }
}