package com.lanpage.app

import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * 3.1.0 实时请求监视：
 * 记录「正在获取 / 最近完成」的 HTTP 请求，供后台实时轮询（250ms–1.5s 自适应刷新）。
 * 只保存在内存中，不落盘；最多保留 maxRecent 条已完成请求，避免占用空间。
 */
class LiveMonitor(private val maxRecent: Int = 180) {
    class Request internal constructor(
        val id: Long,
        val startAt: Long,
        val startNs: Long,
        val ip: String,
        val method: String,
        val path: String,
        val host: String,
        val ua: String,
        val guessSite: String,
        val guessKind: String
    ) {
        @Volatile var bytes: Long = 0L
        @Volatile var status: Int = 0
        @Volatile var lastAt: Long = startAt

        fun onWrite(totalBytes: Long, statusCode: Int) {
            bytes = totalBytes
            if (statusCode > 0) status = statusCode
            lastAt = System.currentTimeMillis()
        }
    }

    data class Done(
        val id: Long,
        val startAt: Long,
        val endAt: Long,
        val ip: String,
        val method: String,
        val path: String,
        val host: String,
        val ua: String,
        val site: String,
        val kind: String,
        val status: Int,
        val bytes: Long
    )

    data class Snapshot(
        val active: List<Request>,
        val recent: List<Done>,
        val totalTracked: Long
    )

    private val seq = AtomicLong(0L)
    private val lock = Any()
    private val active = LinkedHashMap<Long, Request>()
    private val recent = ArrayDeque<Done>()
    private var totalTracked = 0L

    fun begin(ip: String, method: String, path: String, host: String, ua: String): Request {
        val now = System.currentTimeMillis()
        val id = seq.incrementAndGet()
        val req = Request(
            id = id,
            startAt = now,
            startNs = System.nanoTime(),
            ip = ip,
            method = method,
            path = path.take(300),
            host = host.take(160),
            ua = ua.take(200),
            guessSite = guessSite(path),
            guessKind = guessKind(path)
        )
        synchronized(lock) {
            // 清理异常残留（超过 10 分钟仍未结束）
            if (active.size > 64) {
                val cut = now - 600_000L
                val it = active.entries.iterator()
                while (it.hasNext()) {
                    val e = it.next()
                    if (e.value.startAt < cut) it.remove()
                }
            }
            active[id] = req
        }
        return req
    }

    fun end(req: Request?, status: Int, bytes: Long, site: String, kind: String) {
        if (req == null) return
        val now = System.currentTimeMillis()
        val finalBytes = maxOf(bytes, req.bytes)
        val finalStatus = if (status > 0) status else req.status
        synchronized(lock) {
            active.remove(req.id)
            recent.addLast(
                Done(
                    id = req.id,
                    startAt = req.startAt,
                    endAt = now,
                    ip = req.ip,
                    method = req.method,
                    path = req.path,
                    host = req.host,
                    ua = req.ua,
                    site = if (site.isNotEmpty()) site else req.guessSite,
                    kind = if (kind.isNotEmpty()) kind else req.guessKind,
                    status = finalStatus,
                    bytes = finalBytes
                )
            )
            while (recent.size > maxRecent) recent.removeFirst()
            totalTracked += 1L
        }
    }

    fun snapshot(now: Long = System.currentTimeMillis()): Snapshot {
        synchronized(lock) {
            val act = active.values.sortedByDescending { it.startAt }
            val rec = recent.toList().asReversed()
            return Snapshot(act, rec, totalTracked)
        }
    }

    fun clearRecent() {
        synchronized(lock) {
            recent.clear()
            totalTracked = 0L
        }
    }

    companion object {
        private val EXT_KINDS = setOf(
            "zip", "jar", "apk", "epub", "docx", "xlsx", "pptx", "war", "aar",
            "mp3", "m4a", "aac", "wav", "ogg", "oga", "flac", "opus", "weba", "mka",
            "mp4", "webm", "m4v", "mov", "mkv", "ogv", "mpg", "mpeg", "3gp",
            "jpg", "jpeg", "jfif", "png", "gif", "webp", "bmp", "svg", "avif", "ico",
            "pdf", "txt", "log", "json", "xml", "csv", "md", "markdown", "html", "htm",
            "css", "js", "mjs", "ts", "kt", "java", "py", "c", "h", "cpp", "go", "rs",
            "sh", "bat", "ps1", "yml", "yaml", "ini", "conf", "properties", "srt", "vtt", "sql", "toml"
        )

        fun guessSite(path: String): String {
            val p = path.trimStart('/')
            if (p.isEmpty()) return ""
            val first = p.substringBefore('/').take(32)
            if (first == "admin" || first == "nas" || first == "speedtest" || first == "healthz" || first == "_lanpage") return ""
            return first
        }

        fun guessKind(path: String): String {
            val lower = path.lowercase(Locale.ROOT)
            if (lower.startsWith("/admin")) return "admin"
            if (lower.startsWith("/nas")) return "nas"
            if (lower.startsWith("/speedtest")) return "speedtest"
            if (lower == "/healthz") return "health"
            if (lower.endsWith("/")) return "listing"
            val name = lower.substringAfterLast('/')
            val ext = if (name.contains('.')) name.substringAfterLast('.') else ""
            if (ext == "html" || ext == "htm") return "page"
            // 任意带扩展名的具体文件（含 .bin/.exe 等未列举类型）都算「文件」，避免在只看文件时漏掉正在下载的文件
            if (EXT_KINDS.contains(ext) || (ext.length in 1..12 && ext.all { it in 'a'..'z' || it in '0'..'9' })) return "file"
            return "other"
        }

        fun networkLabel(ip: String): String {
            val ip0 = ip.trim().removePrefix("::ffff:").lowercase(Locale.ROOT)
            if (ip0 == "::1" || ip0 == "127.0.0.1" || ip0.startsWith("127.")) return "本机"
            if (ip0.startsWith("10.") || ip0.startsWith("192.168.") ||
                ip0.startsWith("169.254.") ||
                (ip0.startsWith("172.") && ip0.split('.').getOrNull(1)?.toIntOrNull() in 16..31) ||
                ip0.startsWith("fc") || ip0.startsWith("fd") || ip0.startsWith("fe80:")
            ) return "局域网"
            return "公网"
        }

        fun deviceLabel(ua: String): String {
            val s = ua ?: ""
            if (s.isEmpty()) return "未知设备"
            val low = s.lowercase(Locale.ROOT)
            val os = when {
                low.contains("iphone") -> "iPhone"
                low.contains("ipad") -> "iPad"
                low.contains("android") -> {
                    val m = Regex("Android\\s+[0-9.]+;\\s*([^;)]+?)\\s*(?:Build|;|\\))", RegexOption.IGNORE_CASE).find(s)
                    val model = m?.groupValues?.getOrNull(1)?.trim().orEmpty()
                    if (model.isNotEmpty() && model.length <= 22) "Android · $model" else "Android"
                }
                low.contains("windows") -> "Windows"
                low.contains("macintosh") || low.contains("mac os x") -> "macOS"
                low.contains("linux") -> "Linux"
                low.contains("curl/") -> "curl"
                low.contains("okhttp") -> "okhttp"
                else -> "其它系统"
            }
            val browser = when {
                low.contains("micromessenger") -> "微信"
                low.contains("mqqbrowser") -> "QQ浏览器"
                low.contains("edg/") -> "Edge"
                low.contains("opr/") || low.contains("opera") -> "Opera"
                low.contains("firefox/") -> "Firefox"
                low.contains("chrome/") || low.contains("crios") -> "Chrome"
                low.contains("safari/") -> "Safari"
                low.contains("curl/") -> "curl"
                low.contains("okhttp") -> "okhttp"
                low.contains("dalvik") -> "Android WebView"
                else -> ""
            }
            val out = if (browser.isEmpty() || os == browser) os else "$os · $browser"
            return out.take(48)
        }
    }
}
