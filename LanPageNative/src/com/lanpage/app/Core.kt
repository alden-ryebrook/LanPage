package com.lanpage.app

import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

data class WebFile(val rel: String, val size: Long, val isHtml: Boolean)

data class LanIface(val name: String, val ip: String)

fun isHtmlPath(rel: String): Boolean {
    val lower = rel.lowercase(Locale.ROOT)
    return lower.endsWith(".html") || lower.endsWith(".htm") || lower.endsWith(".xhtml")
}

private val TEXT_EXTENSIONS = setOf(
    "txt", "text", "log", "md", "markdown", "rst", "csv", "tsv", "json", "jsonl", "xml", "yaml", "yml",
    "ini", "cfg", "conf", "toml", "properties", "env", "js", "mjs", "cjs", "ts", "tsx", "jsx", "css",
    "scss", "less", "c", "h", "cc", "cpp", "hpp", "java", "kt", "kts", "gradle", "py", "rb", "go", "rs",
    "php", "sh", "bash", "zsh", "bat", "cmd", "ps1", "sql", "srt", "vtt", "lrc", "gitignore", "editorconfig"
)

/** Text-like files that a browser can show directly as plain text. */
fun isTextPath(rel: String): Boolean {
    val name = rel.substringAfterLast('/')
    val dot = name.lastIndexOf('.')
    if (dot <= 0 || dot == name.length - 1) return false
    return name.substring(dot + 1).lowercase(Locale.ROOT) in TEXT_EXTENSIONS
}

/** Whether a non-HTML, non-text file is something browsers display inline (images, PDF, audio, video). */
fun isPreviewableMime(mime: String): Boolean {
    val m = mime.lowercase(Locale.ROOT)
    return m.startsWith("image/") || m.startsWith("audio/") || m.startsWith("video/") || m == "application/pdf"
}

/** Short human label for a file kind shown in directory listings. */
fun fileKindLabel(rel: String): String {
    val mime = NativeCore.mimeType(rel).lowercase(Locale.ROOT)
    return when {
        isHtmlPath(rel) -> "网页"
        isTextPath(rel) -> "文本"
        mime.startsWith("image/") -> "图片"
        mime == "application/pdf" -> "PDF"
        mime.startsWith("audio/") -> "音频"
        mime.startsWith("video/") -> "视频"
        else -> "文件"
    }
}

fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.ROOT, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.ROOT, "%.1f MB", mb)
    return String.format(Locale.ROOT, "%.2f GB", mb / 1024.0)
}

fun scanFiles(root: File): List<WebFile> {
    val out = ArrayList<WebFile>()
    val rootPath = root.absoluteFile
    if (!rootPath.exists() || !rootPath.isDirectory) return out
    walkFiles(rootPath, rootPath, 0, out)
    out.sortWith(compareBy<WebFile> { !it.isHtml }.thenBy { it.rel.lowercase(Locale.ROOT) })
    return out
}

private fun walkFiles(root: File, dir: File, depth: Int, out: MutableList<WebFile>) {
    if (depth > 16 || out.size > 5000) return
    val entries = dir.listFiles() ?: return
    for (entry in entries) {
        val name = entry.name
        if (name.startsWith(".") || name.contains('/') || name.contains('\\')) continue
        if (entry.isDirectory) {
            walkFiles(root, entry, depth + 1, out)
        } else if (entry.isFile) {
            val rel = entry.relativeTo(root).path.replace(File.separatorChar, '/')
            if (!NativeCore.isSafeRelativePath(rel)) continue
            out.add(WebFile(rel, entry.length(), isHtmlPath(rel)))
        }
    }
}

fun chooseHome(current: String?, files: List<WebFile>): String? {
    if (current != null && files.any { it.rel == current && it.isHtml }) return current
    files.firstOrNull { it.rel == "index.html" }?.let { return it.rel }
    files.firstOrNull { it.isHtml && it.rel.equals("index.html", ignoreCase = true) }?.let { return it.rel }
    return files.firstOrNull { it.isHtml }?.rel
}

fun totalSize(files: List<WebFile>): Long = files.sumOf { it.size }

/** Makes a document display name safe for one path component. */
fun sanitizeName(input: String?): String? {
    if (input == null) return null
    val trimmed = input.trim()
    if (trimmed.isEmpty() || trimmed == "." || trimmed == "..") return null
    val limit = minOf(trimmed.length, 140)
    val builder = StringBuilder(limit)
    for (i in 0 until limit) {
        val ch = trimmed[i]
        if (ch.code < 32 || ch.code == 127 || "/\\:*?\"<>|".contains(ch)) builder.append('_') else builder.append(ch)
    }
    var result = builder.toString().trim()
    while (result.startsWith(".")) result = "_" + result.substring(1)
    while (result.endsWith(".")) result = result.dropLast(1)
    result = result.trim()
    return result.ifEmpty { null }
}

fun uniqueName(name: String, used: MutableSet<String>): String {
    if (used.add(name)) return name
    val dot = name.lastIndexOf('.')
    val base = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot) else ""
    for (index in 2 until 10000) {
        val candidate = "$base ($index)$ext"
        if (used.add(candidate)) return candidate
    }
    val fallback = "$base-${System.nanoTime()}$ext"
    used.add(fallback)
    return fallback
}

fun isValidPort(text: String): Boolean {
    val port = text.trim().toIntOrNull() ?: return false
    return port in 1024..65535
}

fun lanInterfaces(): List<LanIface> {
    val out = ArrayList<LanIface>()
    try {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return out
        for (iface in interfaces) {
            if (!iface.isUp || iface.isLoopback) continue
            var chosen: String? = null
            val addresses = iface.inetAddresses
            while (addresses.hasMoreElements()) {
                val addr = addresses.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                    chosen = addr.hostAddress
                    break
                }
            }
            if (chosen != null) out.add(LanIface(iface.name, chosen))
        }
    } catch (_: Throwable) {
    }
    out.sortWith(compareBy<LanIface> { if (it.name.startsWith("wlan")) 0 else 1 }.thenBy { it.name }.thenBy { it.ip })
    return out
}

fun preferredLan(ifaces: List<LanIface>): LanIface? =
    ifaces.firstOrNull { it.name.startsWith("wlan") } ?: ifaces.firstOrNull()

fun isValidIpv4(text: String): Boolean {
    val trimmed = text.trim()
    val parts = trimmed.split('.')
    if (parts.size != 4) return false
    for (part in parts) {
        if (part.isEmpty() || part.length > 3) return false
        if (!part.all { it in '0'..'9' }) return false
        if (part.length > 1 && part[0] == '0') return false
        val value = part.toIntOrNull() ?: return false
        if (value !in 0..255) return false
    }
    return true
}

/** Moves files from staging into webroot, replacing same-named files. */
fun applyStaging(staging: File, webroot: File): Pair<Int, Int> {
    webroot.mkdirs()
    var moved = 0
    var replaced = 0
    val stagingRoot = staging.absoluteFile
    val stack = ArrayDeque<File>()
    stack.add(stagingRoot)
    while (stack.isNotEmpty()) {
        val dir = stack.removeLast()
        val entries = dir.listFiles() ?: continue
        for (entry in entries) {
            if (entry.isDirectory) {
                stack.add(entry)
                continue
            }
            if (!entry.isFile) continue
            val rel = entry.relativeTo(stagingRoot).path.replace(File.separatorChar, '/')
            if (!NativeCore.isSafeRelativePath(rel)) continue
            val dst = File(webroot, rel)
            val parent = dst.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            if (dst.exists()) {
                if (dst.isDirectory) continue
                if (!dst.delete()) continue
                replaced++
            }
            val ok = if (entry.renameTo(dst)) {
                true
            } else {
                try {
                    entry.copyTo(dst, overwrite = true)
                    entry.delete()
                    true
                } catch (_: Throwable) {
                    false
                }
            }
            if (ok) moved++
        }
    }
    return Pair(moved, replaced)
}

fun removeWebFile(webroot: File, rel: String): Boolean {
    if (!NativeCore.isSafeRelativePath(rel)) return false
    return try {
        val root = webroot.canonicalFile
        val target = File(webroot, rel).canonicalFile
        if (!target.path.startsWith(root.path + File.separator) || !target.isFile) return false
        if (!target.delete()) return false
        var parent = target.parentFile
        while (parent != null) {
            if (parent.canonicalPath == root.path) break
            if (!parent.path.startsWith(root.path + File.separator)) break
            if (!parent.delete()) break // only deletes empty dirs
            parent = parent.parentFile
        }
        true
    } catch (_: Throwable) {
        false
    }
}

fun clearWebroot(webroot: File) {
    webroot.listFiles()?.forEach { it.deleteRecursively() }
}

fun mimeShortLabel(rel: String): String {
    val name = rel.substringAfterLast('/')
    val dot = name.lastIndexOf('.')
    if (dot < 0) return "FILE"
    return when (name.substring(dot + 1).lowercase(Locale.ROOT)) {
        "html", "htm", "xhtml" -> "HTML"
        "css" -> "CSS"
        "js", "mjs" -> "JS"
        "json" -> "JSON"
        "svg" -> "SVG"
        "png", "jpg", "jpeg", "gif", "webp", "avif", "bmp", "ico" -> "IMG"
        "woff", "woff2", "ttf", "otf" -> "FONT"
        "mp3", "wav", "ogg", "m4a" -> "AUDIO"
        "mp4", "webm", "mov" -> "VIDEO"
        else -> "FILE"
    }
}