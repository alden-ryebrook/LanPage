package com.lanpage.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/** 3.0.0: audio tags / cover extracted from MP3 (ID3v2 / ID3v1) and FLAC, read server-side. */
data class AudioMeta(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val cover: String = "",
    val format: String = ""
)

data class ArchiveItem(
    val name: String,
    val size: Long,
    val compressed: Long,
    val dir: Boolean,
    val mtime: Long
)

/** One archive entry opened for streaming; always close after use. */
class ArchiveHandle(
    val stream: InputStream,
    val size: Long,
    private val extra: List<Closeable> = emptyList()
) : Closeable {
    override fun close() {
        try { stream.close() } catch (_: Throwable) {}
        for (c in extra) try { c.close() } catch (_: Throwable) {}
    }
}

object FileTools {
    val ARCHIVE_EXTS = setOf("zip", "jar", "apk", "epub", "docx", "xlsx", "pptx", "war", "aar")
    val AUDIO_EXTS = setOf("mp3", "m4a", "aac", "wav", "ogg", "oga", "flac", "opus", "weba", "mid", "midi", "mka")
    val VIDEO_EXTS = setOf("mp4", "webm", "m4v", "mov", "mkv", "ogv", "mpg", "mpeg", "3gp")
    val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "svg", "avif", "ico", "jfif")
    val TEXT_EXTS = setOf(
        "txt", "log", "json", "xml", "csv", "tsv", "md", "markdown", "html", "htm", "css", "js", "mjs",
        "ts", "jsx", "tsx", "kt", "java", "py", "c", "h", "cpp", "hpp", "go", "rs", "sh", "bat", "ps1",
        "yml", "yaml", "ini", "conf", "properties", "srt", "vtt", "sql", "toml", "gradle", "vue"
    )

    fun ext(name: String): String = name.substringAfterLast('/').substringAfterLast('.', "").lowercase(Locale.ROOT)

    /** preview kind used by directory rows / viewer.js */
    fun previewKind(name: String): String {
        val e = ext(name)
        return when {
            ARCHIVE_EXTS.contains(e) -> "archive"
            AUDIO_EXTS.contains(e) -> "audio"
            VIDEO_EXTS.contains(e) -> "video"
            IMAGE_EXTS.contains(e) -> "image"
            e == "pdf" -> "pdf"
            TEXT_EXTS.contains(e) -> "text"
            else -> "file"
        }
    }

    fun mimeOf(name: String): String {
        val e = ext(name)
        return when (e) {
            "jpg", "jpeg", "jfif" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            "svg" -> "image/svg+xml"
            "avif" -> "image/avif"
            "ico" -> "image/x-icon"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "aac" -> "audio/aac"
            "wav" -> "audio/wav"
            "ogg", "oga" -> "audio/ogg"
            "flac" -> "audio/flac"
            "opus", "weba" -> "audio/webm"
            "mid", "midi" -> "audio/midi"
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "ogv" -> "video/ogg"
            "3gp" -> "video/3gpp"
            "pdf" -> "application/pdf"
            "zip" -> "application/zip"
            "html", "htm" -> "text/html; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "js", "mjs", "json", "xml", "csv", "txt", "log", "md", "markdown", "yml", "yaml", "ini", "conf", "properties", "srt", "vtt", "sql" ->
                "text/plain; charset=utf-8"
            else -> if (TEXT_EXTS.contains(e)) "text/plain; charset=utf-8" else "application/octet-stream"
        }
    }

    fun hash(file: File?, opener: (() -> InputStream?)?, alg: String): String? {
        val javaAlg = when (alg.trim().lowercase(Locale.ROOT)) {
            "md5" -> "MD5"
            "sha1", "sha-1" -> "SHA-1"
            else -> "SHA-256"
        }
        val md = MessageDigest.getInstance(javaAlg)
        try {
            val ins: InputStream? = if (file != null && file.isFile) file.inputStream() else opener?.invoke()
            if (ins == null) return null
            ins.use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
        } catch (_: Throwable) {
            return null
        }
        return md.digest().joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xFF) }
    }

    // ------------------------------------------------------------------ archive helpers

    fun listArchive(file: File?, opener: (() -> InputStream?)?, limit: Int = 2000): List<ArchiveItem>? {
        val out = ArrayList<ArchiveItem>()
        try {
            if (file != null && file.isFile) {
                ZipFile(file).use { zf ->
                    val en = zf.entries()
                    while (en.hasMoreElements() && out.size < limit) {
                        val e = en.nextElement()
                        val nm = e.name.replace('\\', '/')
                        if (nm.isEmpty() || nm.startsWith("__MACOSX/")) continue
                        val dir = e.isDirectory || nm.endsWith("/")
                        out.add(ArchiveItem(nm.trimEnd('/'), if (dir) 0L else e.size.coerceAtLeast(0L), e.compressedSize.coerceAtLeast(0L), dir, e.time))
                    }
                }
            } else if (opener != null) {
                val ins = opener() ?: return null
                ZipInputStream(ins).use { zis ->
                    while (out.size < limit) {
                        val e = zis.nextEntry ?: break
                        val nm = e.name.replace('\\', '/')
                        if (nm.isEmpty() || nm.startsWith("__MACOSX/")) continue
                        val dir = e.isDirectory || nm.endsWith("/")
                        out.add(ArchiveItem(nm.trimEnd('/'), if (dir) 0L else e.size.coerceAtLeast(0L), e.compressedSize.coerceAtLeast(0L), dir, e.time))
                    }
                }
            } else return null
        } catch (_: Throwable) {
            return null
        }
        return out
    }

    fun openArchiveEntry(file: File?, opener: (() -> InputStream?)?, entryName: String): ArchiveHandle? {
        val wanted = entryName.replace('\\', '/').trimStart('/')
        if (wanted.isEmpty() || wanted.contains("..")) return null
        try {
            if (file != null && file.isFile) {
                val zf = ZipFile(file)
                val e = zf.getEntry(wanted) ?: zf.getEntry("$wanted/")?.let { zf.getEntry(wanted) }
                if (e == null || e.isDirectory) {
                    zf.close()
                    return null
                }
                val stream = zf.getInputStream(e)
                return ArchiveHandle(stream, e.size.coerceAtLeast(0L), listOf(zf))
            }
            if (opener != null) {
                val ins = opener() ?: return null
                ZipInputStream(ins).use { zis ->
                    while (true) {
                        val e = zis.nextEntry ?: break
                        val nm = e.name.replace('\\', '/').trimStart('/')
                        if (nm == wanted && !e.isDirectory) {
                            val bos = ByteArrayOutputStream()
                            val buf = ByteArray(64 * 1024)
                            var total = 0L
                            while (true) {
                                val n = zis.read(buf)
                                if (n <= 0) break
                                total += n
                                if (total > 512L * 1024L * 1024L) return null
                                bos.write(buf, 0, n)
                            }
                            val bytes = bos.toByteArray()
                            return ArchiveHandle(ByteArrayInputStream(bytes), bytes.size.toLong())
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return null
    }

    // ------------------------------------------------------------------ audio metadata

    fun audioMeta(file: File?, opener: (() -> InputStream?)?): AudioMeta {
        val head = readUpTo(file, opener, 4 * 1024 * 1024) ?: return AudioMeta()
        if (head.size >= 10 && head[0] == 'I'.code.toByte() && head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte()) {
            val meta = parseId3v2(head)
            if (meta.title.isNotBlank() || meta.artist.isNotBlank() || meta.album.isNotBlank() || meta.cover.isNotBlank()) return meta
        }
        if (head.size >= 4 && head[0] == 'f'.code.toByte() && head[1] == 'L'.code.toByte() && head[2] == 'a'.code.toByte() && head[3] == 'C'.code.toByte()) {
            val meta = parseFlac(head)
            if (meta.title.isNotBlank() || meta.artist.isNotBlank() || meta.album.isNotBlank() || meta.cover.isNotBlank()) return meta
        }
        // ID3v1 fallback: last 128 bytes
        try {
            if (file != null && file.isFile && file.length() >= 128L) {
                RandomAccessFileReader(file)?.use { raf ->
                    raf.seek(file.length() - 128L)
                    val tag = ByteArray(128)
                    raf.readFully(tag)
                    if (tag[0] == 'T'.code.toByte() && tag[1] == 'A'.code.toByte() && tag[2] == 'G'.code.toByte()) {
                        val title = decodeText(tag.copyOfRange(3, 33), 0).trim()
                        val artist = decodeText(tag.copyOfRange(33, 63), 0).trim()
                        val album = decodeText(tag.copyOfRange(63, 93), 0).trim()
                        return AudioMeta(title, artist, album, "", "id3v1")
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return AudioMeta()
    }

    private fun readUpTo(file: File?, opener: (() -> InputStream?)?, max: Int): ByteArray? {
        try {
            val ins: InputStream = if (file != null && file.isFile) file.inputStream() else opener?.invoke() ?: return null
            ins.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                var left = max
                while (left > 0) {
                    val n = input.read(buf, 0, minOf(buf.size, left))
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    left -= n
                }
                return out.toByteArray()
            }
        } catch (_: Throwable) {
            return null
        }
    }

    private fun syncSafe(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0x7F) shl 21) or ((b[off + 1].toInt() and 0x7F) shl 14) or
            ((b[off + 2].toInt() and 0x7F) shl 7) or (b[off + 3].toInt() and 0x7F)

    private fun be32(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)

    private fun be24(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 16) or ((b[off + 1].toInt() and 0xFF) shl 8) or (b[off + 2].toInt() and 0xFF)

    private fun parseId3v2(b: ByteArray): AudioMeta {
        if (b.size < 10) return AudioMeta()
        val major = b[3].toInt() and 0xFF
        val flags = b[5].toInt() and 0xFF
        val tagEnd = minOf(b.size, 10 + syncSafe(b, 6))
        var p = 10
        if ((flags and 0x40) != 0) {
            if (major == 4 && p + 4 <= tagEnd) p += syncSafe(b, p)
            else if (p + 4 <= tagEnd) p += 4 + be32(b, p).coerceAtLeast(0)
        }
        var title = ""
        var artist = ""
        var album = ""
        var cover = ""
        while (p + 6 <= tagEnd) {
            val frameId: String
            val frameSize: Int
            var headerLen = 10
            if (major == 2) {
                if (b[p] == 0.toByte()) break
                frameId = String(b, p, 3, Charsets.ISO_8859_1)
                frameSize = be24(b, p + 3)
                headerLen = 6
            } else {
                if (b[p] == 0.toByte()) break
                frameId = String(b, p, 4, Charsets.ISO_8859_1)
                frameSize = if (major == 4) syncSafe(b, p + 4) else be32(b, p + 4)
            }
            val dataStart = p + headerLen
            if (frameSize <= 0 || frameSize > 4 * 1024 * 1024 || dataStart + frameSize > tagEnd) break
            val data = b.copyOfRange(dataStart, dataStart + frameSize)
            val id = frameId.uppercase(Locale.ROOT)
            when (id) {
                "TIT2", "TT2" -> if (title.isEmpty()) title = decodeFrameText(data)
                "TPE1", "TP1" -> if (artist.isEmpty()) artist = decodeFrameText(data)
                "TALB", "TAL" -> if (album.isEmpty()) album = decodeFrameText(data)
                "APIC", "PIC" -> if (cover.isEmpty()) cover = parseApic(data, major == 2)
            }
            p = dataStart + frameSize
        }
        return AudioMeta(title, artist, album, cover, "id3v2.$major")
    }

    private fun decodeFrameText(data: ByteArray): String {
        if (data.isEmpty()) return ""
        return decodeText(data.copyOfRange(1, data.size), data[0].toInt() and 0xFF)
    }

    private fun decodeText(data: ByteArray, enc: Int): String {
        if (data.isEmpty()) return ""
        return try {
            when (enc) {
                0 -> String(data, Charsets.ISO_8859_1)
                1 -> {
                    if (data.size >= 2 && ((data[0].toInt() and 0xFF) == 0xFF || (data[0].toInt() and 0xFF) == 0xFE || data[0] == 0.toByte())) {
                        String(data, Charsets.UTF_16)
                    } else String(data, Charsets.UTF_16BE)
                }
                2 -> String(data, Charsets.UTF_16BE)
                else -> String(data, Charsets.UTF_8)
            }
        } catch (_: Throwable) {
            ""
        }.trimEnd('\u0000', ' ', '\t', '\r', '\n')
    }

    private fun parseApic(data: ByteArray, v22: Boolean): String {
        if (data.size < 6) return ""
        val enc = data[0].toInt() and 0xFF
        var p = 1
        val mime: String
        if (v22) {
            // 3-byte image format ("JPG"/"PNG")
            if (p + 3 >= data.size) return ""
            val fmt = String(data, p, 3, Charsets.ISO_8859_1).uppercase(Locale.ROOT)
            mime = if (fmt.contains("PNG")) "image/png" else "image/jpeg"
            p += 3
            if (p >= data.size) return ""
            p += 1 // picture type
        } else {
            var zero = p
            while (zero < data.size && data[zero] != 0.toByte()) zero++
            if (zero + 2 >= data.size) return ""
            mime = String(data, p, zero - p, Charsets.ISO_8859_1).ifEmpty { "image/jpeg" }
            p = zero + 1
            if (p >= data.size) return ""
            p += 1 // picture type
        }
        // description terminated by 1 or 2 zero bytes depending on encoding
        if (enc == 1 || enc == 2) {
            while (p + 1 < data.size && !(data[p] == 0.toByte() && data[p + 1] == 0.toByte())) p += 2
            p += 2
        } else {
            while (p < data.size && data[p] != 0.toByte()) p++
            p += 1
        }
        if (p >= data.size) return ""
        val img = data.copyOfRange(p, data.size)
        if (img.size < 16 || img.size > 2 * 1024 * 1024) return ""
        var m = mime
        if (m.equals("image/jpg", ignoreCase = true)) m = "image/jpeg"
        if (!m.startsWith("image/")) m = "image/jpeg"
        return "data:$m;base64," + Base64.getEncoder().encodeToString(img)
    }

    private fun parseFlac(b: ByteArray): AudioMeta {
        var p = 4
        var title = ""
        var artist = ""
        var album = ""
        var cover = ""
        try {
            while (p + 4 <= b.size) {
                val hdr = b[p].toInt() and 0xFF
                val last = (hdr and 0x80) != 0
                val type = hdr and 0x7F
                val len = be24(b, p + 1)
                val start = p + 4
                if (len < 0 || start + len > b.size) break
                if (type == 4) {
                    // Vorbis comment (little-endian lengths)
                    var q = start
                    fun le32(): Int {
                        if (q + 4 > start + len) return -1
                        val v = (b[q].toInt() and 0xFF) or ((b[q + 1].toInt() and 0xFF) shl 8) or
                            ((b[q + 2].toInt() and 0xFF) shl 16) or ((b[q + 3].toInt() and 0xFF) shl 24)
                        q += 4
                        return v
                    }
                    val vlen = le32()
                    if (vlen < 0 || q + vlen > start + len) return AudioMeta(title, artist, album, cover, "flac")
                    q += vlen
                    val cnt = le32()
                    if (cnt < 0) return AudioMeta(title, artist, album, cover, "flac")
                    repeat(cnt.coerceAtMost(256)) {
                        val clen = le32()
                        if (clen < 0 || q + clen > start + len) return@repeat
                        val line = String(b, q, clen, Charsets.UTF_8)
                        q += clen
                        val eq = line.indexOf('=')
                        if (eq > 0) {
                            val k = line.substring(0, eq).uppercase(Locale.ROOT)
                            val v = line.substring(eq + 1).trim()
                            when (k) {
                                "TITLE" -> if (title.isEmpty()) title = v
                                "ARTIST" -> if (artist.isEmpty()) artist = v
                                "ALBUM" -> if (album.isEmpty()) album = v
                            }
                        }
                    }
                } else if (type == 6) {
                    var q = start
                    if (q + 8 > start + len) return AudioMeta(title, artist, album, cover, "flac")
                    q += 4 // picture type
                    val mlen = be32(b, q); q += 4
                    if (mlen < 0 || q + mlen > start + len) return AudioMeta(title, artist, album, cover, "flac")
                    val mime = String(b, q, mlen, Charsets.ISO_8859_1).ifEmpty { "image/jpeg" }; q += mlen
                    val dlen = be32(b, q); q += 4
                    if (dlen < 0 || q + dlen > start + len) return AudioMeta(title, artist, album, cover, "flac")
                    q += dlen // description
                    q += 16 // width/height/depth/colors
                    val ilen = be32(b, q); q += 4
                    if (ilen > 0 && ilen <= 2 * 1024 * 1024 && q + ilen <= start + len && cover.isEmpty()) {
                        val m = if (mime.equals("image/jpg", true)) "image/jpeg" else if (mime.startsWith("image/")) mime else "image/jpeg"
                        cover = "data:$m;base64," + Base64.getEncoder().encodeToString(b.copyOfRange(q, q + ilen))
                    }
                }
                p = start + len
                if (last) break
            }
        } catch (_: Throwable) {
        }
        return AudioMeta(title, artist, album, cover, "flac")
    }

    private class RandomAccessFileReader(file: File) : Closeable {
        private val raf = java.io.RandomAccessFile(file, "r")
        fun seek(pos: Long) = raf.seek(pos)
        fun readFully(b: ByteArray) = raf.readFully(b)
        override fun close() {
            try { raf.close() } catch (_: Throwable) {}
        }
    }
}