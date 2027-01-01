package com.lanpage.app

import java.io.File
import java.util.Base64

/**
 * 2.7.0: record of visitors passing (or failing) a site's password gate.
 *
 * Each entry: when, which site, visitor IP, result (view / ok / fail / locked),
 * reason, user-agent, requested path and the length of the attempted password
 * (never the password itself). Stored in filesDir/sitegate.dat, capped at
 * [MAX_ENTRIES].
 */
data class SiteGateEntry(
    val ts: Long,
    val siteId: String,
    val slug: String,
    val title: String,
    val ip: String,
    val result: String,
    val reason: String,
    val ua: String,
    val path: String,
    val passLen: Int = 0,
    // ---- 3.9.0 提取码记录（旧记录为空） ----
    val extract: Boolean = false,
    val code: String = "",
    val recipient: String = "",
    val identityId: String = "",
    val target: String = ""
)

class SiteGateStore(private val file: File) {
    private val lock = Any()
    private val entries = ArrayDeque<SiteGateEntry>()

    init {
        load()
    }

    private fun load() {
        if (!file.isFile) return
        try {
            var headerOk = false
            file.forEachLine { raw ->
                val line = raw.trimEnd('\r')
                if (!headerOk) {
                    headerOk = true
                    return@forEachLine
                }
                if (line.isBlank()) return@forEachLine
                val p = line.split('\t')
                if (p.size < 11 || p[0] != "G") return@forEachLine
                val ts = p[1].toLongOrNull() ?: return@forEachLine
                entries.addLast(
                    SiteGateEntry(
                        ts = ts,
                        siteId = p[2],
                        slug = p[3],
                        title = b64d(p[4]),
                        ip = p[5],
                        result = p[6],
                        reason = b64d(p[7]),
                        ua = b64d(p[8]),
                        path = b64d(p[9]),
                        passLen = p[10].toIntOrNull() ?: 0,
                        extract = p.getOrNull(15) == "1",
                        code = p.getOrNull(11)?.let { b64d(it) } ?: "",
                        recipient = p.getOrNull(12)?.let { b64d(it) } ?: "",
                        identityId = p.getOrNull(13)?.let { b64d(it) } ?: "",
                        target = p.getOrNull(14)?.let { b64d(it) } ?: ""
                    )
                )
                while (entries.size > MAX_ENTRIES) entries.removeFirst()
            }
        } catch (_: Throwable) {
        }
    }

    private fun persistLocked() {
        try {
            val sb = StringBuilder("LANPAGE_SITEGATE_V1\n")
            for (e in entries) {
                sb.append("G\t").append(e.ts).append('\t').append(e.siteId).append('\t').append(e.slug).append('\t')
                    .append(b64e(e.title)).append('\t').append(e.ip).append('\t').append(e.result).append('\t')
                    .append(b64e(e.reason)).append('\t').append(b64e(e.ua)).append('\t').append(b64e(e.path)).append('\t')
                    .append(e.passLen).append('\t')
                    .append(if (e.extract) "1" else "0").append('\t')
                    .append(b64e(e.code)).append('\t').append(b64e(e.recipient)).append('\t')
                    .append(b64e(e.identityId)).append('\t').append(b64e(e.target)).append('\n')
            }
            val parent = file.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val tmp = File(parent, file.name + ".tmp")
            tmp.writeText(sb.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(sb.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    fun add(
        siteId: String,
        slug: String,
        title: String,
        ip: String,
        result: String,
        reason: String,
        ua: String,
        path: String,
        passLen: Int = 0,
        extract: Boolean = false,
        code: String = "",
        recipient: String = "",
        identityId: String = "",
        target: String = "",
        now: Long = System.currentTimeMillis()
    ) {
        val res = when (result) {
            "ok", "fail", "locked", "view" -> result
            else -> "view"
        }
        val entry = SiteGateEntry(
            ts = now,
            siteId = siteId.take(64),
            slug = slug.take(64),
            title = title.take(80),
            ip = ip.take(64),
            result = res,
            reason = reason.take(140),
            ua = ua.replace(Regex("[\\u0000-\\u001F\\u007F]+"), " ").take(220),
            path = path.take(160),
            passLen = passLen.coerceIn(0, 999),
            extract = extract,
            code = code.take(64),
            recipient = recipient.take(40),
            identityId = identityId.take(64),
            target = target.take(200)
        )
        synchronized(lock) {
            entries.addLast(entry)
            while (entries.size > MAX_ENTRIES) entries.removeFirst()
            persistLocked()
        }
    }

    /** Newest first. */
    fun snapshot(): List<SiteGateEntry> = synchronized(lock) {
        val out = ArrayList<SiteGateEntry>(entries.size)
        for (i in entries.indices.reversed()) out.add(entries[i])
        out
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            persistLocked()
        }
    }

    companion object {
        const val MAX_ENTRIES = 800

        private fun b64e(text: String): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))

        private fun b64d(text: String): String = try {
            String(Base64.getUrlDecoder().decode(text), Charsets.UTF_8)
        } catch (_: Throwable) {
            ""
        }
    }
}