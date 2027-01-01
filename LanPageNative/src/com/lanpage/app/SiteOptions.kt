package com.lanpage.app

import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale

data class HeaderPair(val name: String, val value: String)

/**
 * Advanced per-site settings (2.3.0). Stored in filesDir/siteopts.conf so the
 * site list format in sites.conf stays backwards compatible.
 */
data class SiteOptions(
    val enabled: Boolean = true,
    val order: Int = 0,
    val badge: String = "",
    val description: String = "",
    val portalHidden: Boolean = false,
    val passwordHash: String = "",
    val allowDownload: Boolean = true,
    val maintenance: Boolean = false,
    val maintenanceMessage: String = "",
    val redirectUrl: String = "",
    val cacheSeconds: Int = 0,
    val customHeaders: List<HeaderPair> = emptyList(),
    val custom404: String = "",
    val allowlistOnly: Boolean = false,
    val hourlyLimit: Int = 0,
    // ---- 2.4.0 practical site policies ----
    val expiresAt: Long = 0L,
    val openFrom: String = "",
    val openTo: String = "",
    val dailyBytesLimit: Long = 0L,
    val aliases: List<String> = emptyList(),
    val blockedExts: List<String> = emptyList(),
    val hidePatterns: List<String> = emptyList(),
    val hotlinkProtect: Boolean = false,
    val allowedReferers: List<String> = emptyList(),
    val forceDownloadAll: Boolean = false,
    /** 3.7.0: 始终显示文件列表，即使目录里存在 index.html。 */
    val forceListing: Boolean = false,
    val noListing: Boolean = false,
    val maxFileMb: Int = 0,
    val totalLimit: Long = 0L,
    // ---- 2.5.0 content & access additions ----
    val category: String = "",
    val markdownRender: Boolean = false,
    val mimeOverrides: List<String> = emptyList(),
    val injectHtml: String = "",
    val portalBackButton: Boolean = false,
    val noindex: Boolean = false,
    val autoRobots: Boolean = false,
    val apiIndex: Boolean = false,
    val maxListing: Int = 500,
    val ipAllow: List<String> = emptyList(),
    val ipBlock: List<String> = emptyList(),
    val changeNote: String = "",
    val searchEnabled: Boolean = true,
    // ---- 2.9.0 per-site domain & bind IP ----
    val domains: List<String> = emptyList(),
    val bindIps: List<String> = emptyList(),
    /** 3.8.0: 独立入口 IP；通过该本机 IP 访问时根路径直接进入本站（可省略 /站点路径/ 后缀）。 */
    val entryIps: List<String> = emptyList(),
    // ---- 3.9.0 网盘式提取码 ----
    val extractEnabled: Boolean = false,
    val extractTitle: String = "",
    val extractHeading: String = "",
    val extractMessage: String = "",
    val extractPlaceholder: String = "",
    val extractButton: String = "",
    val extractCodes: List<ExtractCode> = emptyList()
) {
    val passwordSet: Boolean get() = passwordHash.isNotEmpty()
    /** 开启提取码访问且至少有一条启用的提取码时生效。 */
    val extractActive: Boolean get() = extractEnabled && extractCodes.any { it.enabled && it.code.isNotEmpty() }
}

object SitePasswords {
    private val rng = SecureRandom()
    private val HEX = "0123456789abcdef"

    fun hash(raw: String): String {
        val saltBytes = ByteArray(8)
        rng.nextBytes(saltBytes)
        val sb = StringBuilder()
        for (b in saltBytes) {
            sb.append(HEX[(b.toInt() shr 4) and 0xF]).append(HEX[b.toInt() and 0xF])
        }
        val salt = sb.toString()
        return "$salt:${digest(salt, raw)}"
    }

    fun verify(raw: String, stored: String): Boolean {
        val idx = stored.indexOf(':')
        if (idx <= 0) return false
        val salt = stored.substring(0, idx)
        val expected = stored.substring(idx + 1)
        val actual = digest(salt, raw)
        return MessageDigest.isEqual(actual.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
    }

    private fun digest(salt: String, raw: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest(("lanpage-site|$salt|$raw").toByteArray(Charsets.UTF_8))
        val sb = StringBuilder()
        for (b in bytes) sb.append(HEX[(b.toInt() shr 4) and 0xF]).append(HEX[b.toInt() and 0xF])
        return sb.toString()
    }
}

object SiteOptionsRules {
    val ALLOWED_CACHE = listOf(0, 300, 3600, 86400)
    private val HEADER_NAME = Regex("^[A-Za-z0-9-]{1,32}$")
    private val BLOCKED_HEADERS = setOf(
        "content-length", "transfer-encoding", "connection", "content-type", "content-disposition",
        "set-cookie", "location", "date", "server", "x-content-type-options", "strict-transport-security",
        "cache-control", "allow"
    )
    private val BADGE_CTRL = Regex("[\\u0000-\\u001F\\u007F]")

    fun cleanBadge(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return ""
        if (BADGE_CTRL.containsMatchIn(text)) return null
        val cp = text.codePointCount(0, text.length)
        if (cp > 4) return null
        return text
    }

    fun cleanDescription(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return ""
        if (text.length > 80) return null
        if (text.any { it.code < 0x20 || it.code == 0x7F }) return null
        return text
    }

    fun cleanMaintenanceMessage(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return ""
        if (text.length > 200) return null
        val sb = StringBuilder()
        for (ch in text) {
            if (ch.code < 0x20 && ch != '\n') sb.append(' ') else sb.append(ch)
        }
        return sb.toString().trim()
    }

    fun cleanRedirectUrl(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return ""
        if (text.length > 300) return null
        if (text.any { it.code <= 0x20 || it.code == 0x7F }) return null
        val lower = text.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null
        if (lower.substringAfter("://").isEmpty()) return null
        return text
    }

    fun cleanCategory(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return ""
        if (text.length > 8) return null
        if (text.any { it.code < 0x20 || it.code == 0x7F }) return null
        return text
    }

    private val MIME_RULE_RE = Regex("^([a-z0-9]{1,10})=([a-z0-9.+-]{1,40}/[a-z0-9.+-]{1,60})$")

    /** Cleans "ext=mime" rules (e.g. "md=text/markdown"); max 20 rules. */
    fun cleanMimeOverrides(raw: String?): Pair<List<String>?, String?> {
        val out = LinkedHashSet<String>()
        for (line in raw.orEmpty().split(',', '，', ';', '；', '\n', '\r')) {
            val t = line.trim().lowercase(Locale.ROOT).removePrefix(".").replace(" ", "")
            if (t.isEmpty()) continue
            val norm = if (t.contains('=')) t else return Pair(null, "MIME 映射格式应为 扩展名=类型，例如 md=text/markdown：$t")
            val m = MIME_RULE_RE.matchEntire(norm) ?: return Pair(null, "MIME 映射格式应为 扩展名=类型，例如 md=text/markdown：$t")
            out.add(m.groupValues[1] + "=" + m.groupValues[2])
        }
        if (out.size > 20) return Pair(null, "自定义 MIME 映射最多 20 条")
        return Pair(out.toList(), null)
    }

    private val SCRIPT_RE = Regex("(?is)<script[^>]*>.*?</script\\s*>|<script[^>]*/?>")
    private val EMBED_RE = Regex("(?is)</?(iframe|object|embed|base|meta|link|form)[^>]*>")
    private val EVENT_ATTR_RE = Regex("(?i)\\son[a-z]+\\s*=\\s*(\"[^\"]*\"|'[^']*'|[^\\s>]+)")
    private val JS_URL_RE = Regex("(?i)javascript\\s*:|vbscript\\s*:|data\\s*:\\s*text/html")

    /**
     * Sanitizes custom footer/banner HTML for [SiteOptions.injectHtml] (2.5.0):
     * keeps simple layout/presentation markup, strips scripts, event handlers,
     * dangerous URLs and embedding tags. Returns null when over [max] chars.
     */
    fun sanitizeInjectHtml(raw: String?, max: Int = 4096): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return ""
        if (text.length > max) return null
        if (text.any { it.code < 0x20 && it != '\n' && it != '\t' && it != '\r' }) return null
        var out = SCRIPT_RE.replace(text, "")
        out = EMBED_RE.replace(out, "")
        out = EVENT_ATTR_RE.replace(out, "")
        out = JS_URL_RE.replace(out, "")
        return out.trim()
    }

    fun parseHeaders(raw: String?): Pair<List<HeaderPair>?, String?> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return Pair(emptyList(), null)
        val out = ArrayList<HeaderPair>()
        for (lineRaw in text.split('\n')) {
            val line = lineRaw.trim()
            if (line.isEmpty()) continue
            val colon = line.indexOf(':')
            if (colon <= 0) return Pair(null, "自定义响应头格式应为“名称: 值”，每行一条")
            val name = line.substring(0, colon).trim()
            val value = line.substring(colon + 1).trim()
            if (!HEADER_NAME.matches(name)) return Pair(null, "响应头名称不合法：$name（仅限字母、数字和短横线）")
            if (name.lowercase(Locale.ROOT) in BLOCKED_HEADERS) return Pair(null, "响应头 ${name} 由系统管理，不能自定义")
            if (value.length > 200 || value.any { it.code < 0x20 || it.code == 0x7F }) {
                return Pair(null, "响应头 $name 的值不合法或超过 200 个字符")
            }
            if (out.size >= 5) return Pair(null, "自定义响应头最多 5 条")
            if (out.any { it.name.equals(name, ignoreCase = true) }) return Pair(null, "响应头 $name 重复")
            out.add(HeaderPair(name, value))
        }
        return Pair(out, null)
    }

    fun headersToText(list: List<HeaderPair>): String = list.joinToString("\n") { "${it.name}: ${it.value}" }

    private val TIME_RE = Regex("^([01]\\d|2[0-3]):[0-5][0-9]$")
    private val SLUG_RE = Regex("^[a-z0-9][a-z0-9_-]{0,31}$")
    private val RESERVED_ALIASES = setOf("admin", "api", "assets", "favicon.ico", "robots.txt", "dl", "trust", "ca.crt", "speedtest", "healthz")
    private val EXT_RE = Regex("^[a-z0-9]{1,10}$")
    private val REFERER_RE = Regex("^[a-z0-9.*-]{1,100}$")

    /** Splits a comma / whitespace / newline separated list into lowercase tokens. */
    fun splitList(raw: String?): List<String> =
        raw.orEmpty().split(',', '，', ';', '；', ' ', '\n', '\t', '\r').map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }

    fun cleanAliases(raw: String?): Pair<List<String>?, String?> {
        val tokens = splitList(raw).map { it.removePrefix("/").removeSuffix("/") }.filter { it.isNotEmpty() }
        val out = LinkedHashSet<String>()
        for (a in tokens) {
            if (!SLUG_RE.matches(a)) return Pair(null, "站点别名只能包含小写字母、数字、- 和 _，长度 1–32：$a")
            if (a in RESERVED_ALIASES) return Pair(null, "站点别名不能使用系统保留名：$a")
            out.add(a)
        }
        if (out.size > 3) return Pair(null, "每个站点最多设置 3 个别名")
        return Pair(out.toList(), null)
    }

    fun cleanBlockedExts(raw: String?): Pair<List<String>?, String?> {
        val out = LinkedHashSet<String>()
        for (t in raw.orEmpty().split(',', '，', ';', '；', ' ', '\n', '\t', '\r').map { it.trim().removePrefix(".").lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }) {
            if (!EXT_RE.matches(t)) return Pair(null, "禁止访问的扩展名不合法：$t（仅限字母数字，不带点）")
            out.add(t)
        }
        if (out.size > 30) return Pair(null, "禁止扩展名最多 30 个")
        return Pair(out.toList(), null)
    }

    fun cleanHidePatterns(raw: String?): Pair<List<String>?, String?> {
        val out = LinkedHashSet<String>()
        for (line in raw.orEmpty().split(',', '，', ';', '；', '\n', '\r')) {
            val t = line.trim()
            if (t.isEmpty()) continue
            if (t.length > 48 || t.contains('/') || t.contains('\\') || t.any { it.code < 0x20 || it.code == 0x7F }) {
                return Pair(null, "隐藏文件规则不合法（不含 / \\ 与控制字符，最长 48 字）：$t")
            }
            out.add(t)
        }
        if (out.size > 20) return Pair(null, "隐藏文件规则最多 20 条")
        return Pair(out.toList(), null)
    }

    fun cleanReferers(raw: String?): Pair<List<String>?, String?> {
        val out = LinkedHashSet<String>()
        for (t in splitList(raw)) {
            val host = t.removePrefix("http://").removePrefix("https://").substringBefore('/')
            if (!REFERER_RE.matches(host)) return Pair(null, "允许的引用来源不合法：$t（填域名或 *.example.com）")
            out.add(host)
        }
        if (out.size > 10) return Pair(null, "允许的引用来源最多 10 个")
        return Pair(out.toList(), null)
    }

    /** Parses "YYYY-MM-DDTHH:mm", "YYYY-MM-DD HH:mm" or "YYYY-MM-DD" (end of day) to epoch millis; ""/0 → 0. */
    fun parseExpiresAt(raw: String?): Pair<Long?, String?> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text == "0") return Pair(0L, null)
        text.toLongOrNull()?.let { ms ->
            if (ms < 0L) return Pair(null, "到期时间不合法")
            if (ms == 0L) return Pair(0L, null)
            if (ms in 1..4102444800000L) return Pair(ms, null)
        }
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm" to false,
            "yyyy-MM-dd HH:mm" to false,
            "yyyy-MM-dd'T'HH:mm:ss" to false,
            "yyyy-MM-dd" to true
        )
        for ((pat, endOfDay) in patterns) {
            try {
                val sdf = java.text.SimpleDateFormat(pat, Locale.ROOT)
                sdf.isLenient = false
                val date = sdf.parse(text) ?: continue
                var ms = date.time
                if (endOfDay) ms += 86_400_000L - 1000L
                if (ms <= 0L) return Pair(null, "到期时间不合法")
                return Pair(ms, null)
            } catch (_: Throwable) {
            }
        }
        return Pair(null, "到期时间格式应为 2026-12-31 或 2026-12-31 23:59")
    }

    fun formatExpiresAt(ms: Long): String {
        if (ms <= 0L) return ""
        return java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.ROOT).format(java.util.Date(ms))
    }

    /** Glob match for hidden-file rules (* and ?), case-insensitive. */
    fun globMatch(pattern: String, name: String): Boolean {
        val p = pattern.lowercase(Locale.ROOT)
        val n = name.lowercase(Locale.ROOT)
        var pi = 0
        var ni = 0
        var star = -1
        var mark = 0
        while (ni < n.length) {
            if (pi < p.length && (p[pi] == '?' || p[pi] == n[ni])) {
                pi++; ni++
            } else if (pi < p.length && p[pi] == '*') {
                star = pi; mark = ni; pi++
            } else if (star >= 0) {
                pi = star + 1; mark++; ni = mark
            } else return false
        }
        while (pi < p.length && p[pi] == '*') pi++
        return pi == p.length
    }

    private val DOMAIN_RE = Regex("^(\\*\\.)?([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)*[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$")

    /** Custom host names for a site, e.g. nas.home or *.lan.example.com (no scheme/port/path). */
    fun cleanDomains(raw: String?): Pair<List<String>?, String?> {
        val tokens = splitList(raw).map { it.removeSuffix(".") }.filter { it.isNotEmpty() }
        val out = LinkedHashSet<String>()
        for (d in tokens) {
            val host = d
            if (host.length > 253 || !DOMAIN_RE.matches(host)) {
                return Pair(null, "自定义域名格式不正确：$d（只填域名，如 nas.home，不要带 http:// 或端口）")
            }
            out.add(host)
        }
        if (out.size > 10) return Pair(null, "每个站点最多设置 10 个自定义域名")
        return Pair(out.toList(), null)
    }

    fun cleanBindIps(raw: String?): Pair<List<String>?, String?> =
        cleanIpPatternList(raw, 10, "站点绑定的本机 IP")

    fun cleanEntryIps(raw: String?): Pair<List<String>?, String?> {
        val (list, err) = cleanIpPatternList(raw, 10, "另一个访问地址")
        if (err != null) {
            return Pair(null, err
                .replace("另一个访问地址 地址不合法：", "另一个访问地址格式不正确：")
                .replace("（填 192.168.1.5 或 192.168.1.*）", "（只填 IP，例如 192.168.1.50，不要带 http:// 或 /路径/）"))
        }
        return Pair(list, null)
    }

    /** Does Host header [host] belong to domain rule [rule] (supports *.example.com)? */
    fun hostMatchesDomain(host: String, rule: String): Boolean {
        val h = host.trim().lowercase(Locale.ROOT).trimEnd('.')
        val r = rule.trim().lowercase(Locale.ROOT).trimEnd('.')
        if (h.isEmpty() || r.isEmpty()) return false
        if (r.startsWith("*.")) {
            val suffix = r.substring(1)
            return h.length > suffix.length && h.endsWith(suffix)
        }
        return h == r
    }

    /**
     * Applies raw admin form fields on top of [current]. [params] uses the
     * admin API field names; missing keys keep the current value.
     */
    fun applyForm(current: SiteOptions, params: Map<String, String>): Pair<SiteOptions?, String?> {
        var opts = current
        fun bool(key: String, old: Boolean): Boolean {
            if (!params.containsKey(key)) return old
            return params[key]?.trim()?.lowercase(Locale.ROOT) in setOf("1", "true", "on", "yes")
        }
        opts = opts.copy(
            enabled = bool("enabled", current.enabled),
            portalHidden = bool("portalHidden", current.portalHidden),
            allowDownload = bool("allowDownload", current.allowDownload),
            maintenance = bool("maintenance", current.maintenance),
            allowlistOnly = bool("allowlistOnly", current.allowlistOnly)
        )
        if (params.containsKey("badge")) {
            val badge = cleanBadge(params["badge"]) ?: return Pair(null, "站点徽标最多 4 个字符，且不能包含控制字符")
            opts = opts.copy(badge = badge)
        }
        if (params.containsKey("description")) {
            val desc = cleanDescription(params["description"]) ?: return Pair(null, "站点简介不能超过 80 个字符，且不能包含换行或控制字符")
            opts = opts.copy(description = desc)
        }
        if (params.containsKey("maintenanceMessage")) {
            val msg = cleanMaintenanceMessage(params["maintenanceMessage"]) ?: return Pair(null, "维护提示不能超过 200 个字符")
            opts = opts.copy(maintenanceMessage = msg)
        }
        if (params.containsKey("redirectUrl")) {
            val url = cleanRedirectUrl(params["redirectUrl"]) ?: return Pair(null, "外部跳转地址需以 http:// 或 https:// 开头，不超过 300 个字符且不能有空格")
            opts = opts.copy(redirectUrl = url)
        }
        if (params.containsKey("cacheSeconds")) {
            val secs = params["cacheSeconds"]?.trim()?.toIntOrNull() ?: return Pair(null, "缓存时长不合法")
            if (secs !in ALLOWED_CACHE) return Pair(null, "缓存时长仅支持 0（不缓存）、300、3600、86400 秒")
            opts = opts.copy(cacheSeconds = secs)
        }
        if (params.containsKey("headers")) {
            val (headers, err) = parseHeaders(params["headers"])
            if (headers == null) return Pair(null, err)
            opts = opts.copy(customHeaders = headers)
        }
        if (params.containsKey("custom404")) {
            val rel = params["custom404"]?.trim().orEmpty().removePrefix("/")
            if (rel.isNotEmpty() && !NativeCore.isSafeRelativePath(rel)) {
                return Pair(null, "自定义 404 页面路径不合法")
            }
            opts = opts.copy(custom404 = rel)
        }
        if (params.containsKey("hourlyLimit")) {
            val limit = params["hourlyLimit"]?.trim()?.toIntOrNull() ?: return Pair(null, "每小时请求上限需为 0–100000 的整数")
            if (limit !in 0..100000) return Pair(null, "每小时请求上限需为 0–100000 的整数")
            opts = opts.copy(hourlyLimit = limit)
        }
        if (params.containsKey("expiresAt")) {
            val (ms, err) = parseExpiresAt(params["expiresAt"])
            if (ms == null) return Pair(null, err)
            opts = opts.copy(expiresAt = ms)
        }
        if (params.containsKey("openFrom") || params.containsKey("openTo")) {
            val from = params["openFrom"]?.trim().orEmpty()
            val to = params["openTo"]?.trim().orEmpty()
            if (from.isEmpty() && to.isEmpty()) {
                opts = opts.copy(openFrom = "", openTo = "")
            } else {
                if (!TIME_RE.matches(from) || !TIME_RE.matches(to)) return Pair(null, "开放时段需同时填写开始和结束时间，格式 HH:mm（如 08:00 与 23:00）")
                if (from == to) return Pair(null, "开放时段的开始和结束时间不能相同（全天开放请都留空）")
                opts = opts.copy(openFrom = from, openTo = to)
            }
        }
        if (params.containsKey("dailyLimitMb")) {
            val mb = params["dailyLimitMb"]?.trim()?.toLongOrNull() ?: return Pair(null, "每日流量上限需为 0–1048576 的整数（单位 MB）")
            if (mb !in 0L..1048576L) return Pair(null, "每日流量上限需为 0–1048576 的整数（单位 MB）")
            opts = opts.copy(dailyBytesLimit = mb * 1024L * 1024L)
        }
        if (params.containsKey("aliases")) {
            val (list, err) = cleanAliases(params["aliases"])
            if (list == null) return Pair(null, err)
            opts = opts.copy(aliases = list)
        }
        if (params.containsKey("blockedExts")) {
            val (list, err) = cleanBlockedExts(params["blockedExts"])
            if (list == null) return Pair(null, err)
            opts = opts.copy(blockedExts = list)
        }
        if (params.containsKey("hidePatterns")) {
            val (list, err) = cleanHidePatterns(params["hidePatterns"])
            if (list == null) return Pair(null, err)
            opts = opts.copy(hidePatterns = list)
        }
        if (params.containsKey("hotlinkProtect")) {
            opts = opts.copy(hotlinkProtect = bool("hotlinkProtect", current.hotlinkProtect))
        }
        if (params.containsKey("allowedReferers")) {
            val (list, err) = cleanReferers(params["allowedReferers"])
            if (list == null) return Pair(null, err)
            opts = opts.copy(allowedReferers = list)
        }
        if (params.containsKey("forceDownloadAll")) {
            opts = opts.copy(forceDownloadAll = bool("forceDownloadAll", current.forceDownloadAll))
        }
        if (params.containsKey("noListing")) {
            opts = opts.copy(noListing = bool("noListing", current.noListing))
        }
        if (params.containsKey("forceListing")) {
            opts = opts.copy(forceListing = bool("forceListing", current.forceListing))
        }
        if (params.containsKey("maxFileMb")) {
            val mb = params["maxFileMb"]?.trim()?.toIntOrNull() ?: return Pair(null, "单文件下载上限需为 0–1048576 的整数（单位 MB，0 表示不限）")
            if (mb !in 0..1048576) return Pair(null, "单文件下载上限需为 0–1048576 的整数（单位 MB，0 表示不限）")
            opts = opts.copy(maxFileMb = mb)
        }
        if (params.containsKey("totalHitsLimit")) {
            val limit = params["totalHitsLimit"]?.trim()?.toLongOrNull() ?: return Pair(null, "总访问次数上限需为 0–1000000000 的整数（0 表示不限）")
            if (limit !in 0L..1_000_000_000L) return Pair(null, "总访问次数上限需为 0–1000000000 的整数（0 表示不限）")
            opts = opts.copy(totalLimit = limit)
        }
        // ---- 2.5.0 site options ----
        for (k in listOf("markdownRender", "portalBackButton", "noindex", "autoRobots", "apiIndex", "searchEnabled")) {
            if (params.containsKey(k)) {
                val v = bool(k, when (k) {
                    "markdownRender" -> current.markdownRender
                    "portalBackButton" -> current.portalBackButton
                    "noindex" -> current.noindex
                    "autoRobots" -> current.autoRobots
                    "apiIndex" -> current.apiIndex
                    else -> current.searchEnabled
                })
                opts = when (k) {
                    "markdownRender" -> opts.copy(markdownRender = v)
                    "portalBackButton" -> opts.copy(portalBackButton = v)
                    "noindex" -> opts.copy(noindex = v)
                    "autoRobots" -> opts.copy(autoRobots = v)
                    "apiIndex" -> opts.copy(apiIndex = v)
                    else -> opts.copy(searchEnabled = v)
                }
            }
        }
        if (params.containsKey("category")) {
            val c = cleanCategory(params["category"]) ?: return Pair(null, "站点分类最多 8 个字，且不能包含控制字符")
            opts = opts.copy(category = c)
        }
        if (params.containsKey("mimeMap")) {
            val (list, err) = cleanMimeOverrides(params["mimeMap"])
            if (list == null) return Pair(null, err)
            opts = opts.copy(mimeOverrides = list)
        }
        if (params.containsKey("injectHtml")) {
            val html = sanitizeInjectHtml(params["injectHtml"], 4096) ?: return Pair(null, "页脚/横幅 HTML 不能超过 4096 个字符（脚本与事件属性会被移除）")
            opts = opts.copy(injectHtml = html)
        }
        if (params.containsKey("maxListing")) {
            val n = params["maxListing"]?.trim()?.toIntOrNull() ?: return Pair(null, "目录最多显示条数需为 50–5000 的整数")
            if (n !in 50..5000) return Pair(null, "目录最多显示条数需为 50–5000 的整数")
            opts = opts.copy(maxListing = n)
        }
        if (params.containsKey("ipAllow")) {
            val (list, err) = cleanIpPatternList(params["ipAllow"], 20, "允许访问的 IP")
            if (list == null) return Pair(null, err)
            opts = opts.copy(ipAllow = list)
        }
        if (params.containsKey("ipBlock")) {
            val (list, err) = cleanIpPatternList(params["ipBlock"], 20, "禁止访问的 IP")
            if (list == null) return Pair(null, err)
            opts = opts.copy(ipBlock = list)
        }
        if (params.containsKey("domains")) {
            val (list, err) = cleanDomains(params["domains"])
            if (list == null) return Pair(null, err)
            opts = opts.copy(domains = list)
        }
        if (params.containsKey("bindIps")) {
            val (list, err) = cleanBindIps(params["bindIps"])
            if (list == null) return Pair(null, err)
            opts = opts.copy(bindIps = list)
        }
        if (params.containsKey("entryIps")) {
            val (list, err) = cleanEntryIps(params["entryIps"])
            if (list == null) return Pair(null, err)
            opts = opts.copy(entryIps = list)
        }
        // ---- 3.9.0 网盘式提取码 ----
        if (params.containsKey("extractEnabled")) {
            opts = opts.copy(extractEnabled = bool("extractEnabled", current.extractEnabled))
        }
        if (params.containsKey("extractTitle")) {
            val v = ExtractCodesRules.cleanPageTitle(params["extractTitle"]) ?: return Pair(null, "提取页浏览器标题最多 ${ExtractCodesRules.MAX_TITLE_LEN} 个字符，且不能换行")
            opts = opts.copy(extractTitle = v)
        }
        if (params.containsKey("extractHeading")) {
            val v = ExtractCodesRules.cleanHeading(params["extractHeading"]) ?: return Pair(null, "提取页主标题最多 ${ExtractCodesRules.MAX_HEADING_LEN} 个字符，且不能换行")
            opts = opts.copy(extractHeading = v)
        }
        if (params.containsKey("extractMessage")) {
            val v = ExtractCodesRules.cleanMessage(params["extractMessage"]) ?: return Pair(null, "提取页说明最多 ${ExtractCodesRules.MAX_MESSAGE_LEN} 个字符")
            opts = opts.copy(extractMessage = v)
        }
        if (params.containsKey("extractPlaceholder")) {
            val v = ExtractCodesRules.cleanPlaceholder(params["extractPlaceholder"]) ?: return Pair(null, "输入框提示最多 ${ExtractCodesRules.MAX_PLACEHOLDER_LEN} 个字符，且不能换行")
            opts = opts.copy(extractPlaceholder = v)
        }
        if (params.containsKey("extractButton")) {
            val v = ExtractCodesRules.cleanButton(params["extractButton"]) ?: return Pair(null, "按钮文字最多 ${ExtractCodesRules.MAX_BUTTON_LEN} 个字符，且不能换行")
            opts = opts.copy(extractButton = v)
        }
        if (params.containsKey("extractCodes")) {
            val (list, err) = ExtractCodesRules.parseTable(params["extractCodes"])
            if (list == null) return Pair(null, err)
            opts = opts.copy(extractCodes = list)
        }
        if (opts.extractEnabled && opts.extractCodes.none { it.enabled && it.code.isNotEmpty() }) {
            return Pair(null, "开启提取码访问前，请至少添加一条启用的提取码")
        }
        if (params.containsKey("passwordMode")) {
            when (params["passwordMode"]?.trim()?.lowercase(Locale.ROOT)) {
                "keep", "" -> {}
                "clear" -> opts = opts.copy(passwordHash = "")
                "set" -> {
                    val raw = params["password"].orEmpty()
                    if (raw.length !in 4..32 || raw.any { it.code < 0x21 || it.code > 0x7E }) {
                        return Pair(null, "站点访问口令需为 4–32 位可见字符，且不能包含空格")
                    }
                    opts = opts.copy(passwordHash = SitePasswords.hash(raw))
                }
                else -> return Pair(null, "口令操作不合法")
            }
        }
        return Pair(opts, null)
    }
}

/** Persists SiteOptions in filesDir/siteopts.conf (key/value lines per site). */
class SiteOptionsStore(private val file: File) {
    private val lock = Any()
    private val map = HashMap<String, SiteOptions>()

    init {
        load()
    }

    private fun load() {
        if (!file.isFile) return
        try {
            var headerOk = false
            val raw = HashMap<String, HashMap<String, String>>()
            file.forEachLine { lineRaw ->
                val line = lineRaw.trimEnd('\r')
                if (!headerOk) {
                    headerOk = true
                    return@forEachLine
                }
                if (line.isEmpty()) return@forEachLine
                val p = line.split('\t')
                if (p.size < 4 || p[0] != "O") return@forEachLine
                val siteId = p[1]
                val key = p[2]
                val value = b64d(p[3]) ?: return@forEachLine
                raw.getOrPut(siteId) { HashMap() }[key] = value
            }
            for ((siteId, kv) in raw) {
                map[siteId] = fromMap(kv)
            }
        } catch (_: Throwable) {
        }
    }

    private fun fromMap(kv: Map<String, String>): SiteOptions {
        val d = SiteOptions()
        val headersRaw = kv["headers"]?.takeIf { it.isNotEmpty() }
        val headers = ArrayList<HeaderPair>()
        if (headersRaw != null) {
            for (line in headersRaw.split('\n')) {
                val c = line.indexOf('=')
                if (c > 0) headers.add(HeaderPair(line.substring(0, c), line.substring(c + 1)))
            }
        }
        return SiteOptions(
            enabled = kv["enabled"]?.let { it != "0" } ?: d.enabled,
            order = kv["order"]?.toIntOrNull() ?: d.order,
            badge = kv["badge"] ?: d.badge,
            description = kv["description"] ?: d.description,
            portalHidden = kv["portalHidden"]?.let { it == "1" } ?: d.portalHidden,
            passwordHash = kv["pass"] ?: d.passwordHash,
            allowDownload = kv["allowDownload"]?.let { it != "0" } ?: d.allowDownload,
            maintenance = kv["maintenance"]?.let { it == "1" } ?: d.maintenance,
            maintenanceMessage = kv["maintenanceMessage"] ?: d.maintenanceMessage,
            redirectUrl = kv["redirectUrl"] ?: d.redirectUrl,
            cacheSeconds = kv["cacheSeconds"]?.toIntOrNull() ?: d.cacheSeconds,
            customHeaders = headers,
            custom404 = kv["custom404"] ?: d.custom404,
            allowlistOnly = kv["allowlistOnly"]?.let { it == "1" } ?: d.allowlistOnly,
            hourlyLimit = kv["hourlyLimit"]?.toIntOrNull() ?: d.hourlyLimit,
            expiresAt = kv["expiresAt"]?.toLongOrNull() ?: d.expiresAt,
            openFrom = kv["openFrom"] ?: d.openFrom,
            openTo = kv["openTo"] ?: d.openTo,
            dailyBytesLimit = kv["dailyBytesLimit"]?.toLongOrNull() ?: d.dailyBytesLimit,
            aliases = kv["aliases"]?.split(',')?.filter { it.isNotEmpty() } ?: d.aliases,
            blockedExts = kv["blockedExts"]?.split(',')?.filter { it.isNotEmpty() } ?: d.blockedExts,
            hidePatterns = kv["hidePatterns"]?.split('\n')?.filter { it.isNotEmpty() } ?: d.hidePatterns,
            hotlinkProtect = kv["hotlinkProtect"]?.let { it == "1" } ?: d.hotlinkProtect,
            allowedReferers = kv["allowedReferers"]?.split(',')?.filter { it.isNotEmpty() } ?: d.allowedReferers,
            forceDownloadAll = kv["forceDownloadAll"]?.let { it == "1" } ?: d.forceDownloadAll,
            forceListing = kv["forceListing"]?.let { it == "1" } ?: d.forceListing,
            noListing = kv["noListing"]?.let { it == "1" } ?: d.noListing,
            maxFileMb = kv["maxFileMb"]?.toIntOrNull() ?: d.maxFileMb,
            totalLimit = kv["totalLimit"]?.toLongOrNull() ?: d.totalLimit,
            category = kv["category"] ?: d.category,
            markdownRender = kv["markdownRender"]?.let { it == "1" } ?: d.markdownRender,
            mimeOverrides = kv["mimeOverrides"]?.split(',')?.filter { it.isNotEmpty() } ?: d.mimeOverrides,
            injectHtml = kv["injectHtml"] ?: d.injectHtml,
            portalBackButton = kv["portalBackButton"]?.let { it == "1" } ?: d.portalBackButton,
            noindex = kv["noindex"]?.let { it == "1" } ?: d.noindex,
            autoRobots = kv["autoRobots"]?.let { it == "1" } ?: d.autoRobots,
            apiIndex = kv["apiIndex"]?.let { it == "1" } ?: d.apiIndex,
            maxListing = kv["maxListing"]?.toIntOrNull() ?: d.maxListing,
            ipAllow = kv["ipAllow"]?.split(',')?.filter { it.isNotEmpty() } ?: d.ipAllow,
            ipBlock = kv["ipBlock"]?.split(',')?.filter { it.isNotEmpty() } ?: d.ipBlock,
            changeNote = kv["changeNote"] ?: d.changeNote,
            searchEnabled = kv["searchEnabled"]?.let { it == "1" } ?: d.searchEnabled,
            domains = kv["domains"]?.split(',')?.filter { it.isNotEmpty() } ?: d.domains,
            bindIps = kv["bindIps"]?.split(',')?.filter { it.isNotEmpty() } ?: d.bindIps,
            entryIps = kv["entryIps"]?.split(',')?.filter { it.isNotEmpty() } ?: d.entryIps,
            extractEnabled = kv["extractEnabled"]?.let { it == "1" } ?: d.extractEnabled,
            extractTitle = kv["extractTitle"] ?: d.extractTitle,
            extractHeading = kv["extractHeading"] ?: d.extractHeading,
            extractMessage = kv["extractMessage"] ?: d.extractMessage,
            extractPlaceholder = kv["extractPlaceholder"] ?: d.extractPlaceholder,
            extractButton = kv["extractButton"] ?: d.extractButton,
            extractCodes = kv["extractCodes"]?.let { raw -> ExtractCodesRules.parseTable(raw).first } ?: d.extractCodes
        )
    }

    private fun saveLocked() {
        try {
            val parent = file.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val sb = StringBuilder("LANPAGE_SITEOPTS_V1\n")
            for ((siteId, o) in map) {
                fun put(key: String, value: String) {
                    sb.append("O\t").append(siteId).append('\t').append(key).append('\t')
                        .append(b64e(value)).append('\n')
                }
                val d = SiteOptions()
                if (o.enabled != d.enabled) put("enabled", if (o.enabled) "1" else "0")
                if (o.order != d.order) put("order", o.order.toString())
                if (o.badge != d.badge) put("badge", o.badge)
                if (o.description != d.description) put("description", o.description)
                if (o.portalHidden != d.portalHidden) put("portalHidden", if (o.portalHidden) "1" else "0")
                if (o.passwordHash != d.passwordHash) put("pass", o.passwordHash)
                if (o.allowDownload != d.allowDownload) put("allowDownload", if (o.allowDownload) "1" else "0")
                if (o.maintenance != d.maintenance) put("maintenance", if (o.maintenance) "1" else "0")
                if (o.maintenanceMessage != d.maintenanceMessage) put("maintenanceMessage", o.maintenanceMessage)
                if (o.redirectUrl != d.redirectUrl) put("redirectUrl", o.redirectUrl)
                if (o.cacheSeconds != d.cacheSeconds) put("cacheSeconds", o.cacheSeconds.toString())
                if (o.customHeaders.isNotEmpty()) {
                    put("headers", o.customHeaders.joinToString("\n") { "${it.name}=${it.value}" })
                }
                if (o.custom404 != d.custom404) put("custom404", o.custom404)
                if (o.allowlistOnly != d.allowlistOnly) put("allowlistOnly", if (o.allowlistOnly) "1" else "0")
                if (o.hourlyLimit != d.hourlyLimit) put("hourlyLimit", o.hourlyLimit.toString())
                if (o.expiresAt != d.expiresAt) put("expiresAt", o.expiresAt.toString())
                if (o.openFrom != d.openFrom) put("openFrom", o.openFrom)
                if (o.openTo != d.openTo) put("openTo", o.openTo)
                if (o.dailyBytesLimit != d.dailyBytesLimit) put("dailyBytesLimit", o.dailyBytesLimit.toString())
                if (o.aliases.isNotEmpty()) put("aliases", o.aliases.joinToString(","))
                if (o.blockedExts.isNotEmpty()) put("blockedExts", o.blockedExts.joinToString(","))
                if (o.hidePatterns.isNotEmpty()) put("hidePatterns", o.hidePatterns.joinToString("\n"))
                if (o.hotlinkProtect != d.hotlinkProtect) put("hotlinkProtect", if (o.hotlinkProtect) "1" else "0")
                if (o.allowedReferers.isNotEmpty()) put("allowedReferers", o.allowedReferers.joinToString(","))
                if (o.forceDownloadAll != d.forceDownloadAll) put("forceDownloadAll", if (o.forceDownloadAll) "1" else "0")
                if (o.forceListing != d.forceListing) put("forceListing", if (o.forceListing) "1" else "0")
                if (o.noListing != d.noListing) put("noListing", if (o.noListing) "1" else "0")
                if (o.maxFileMb != d.maxFileMb) put("maxFileMb", o.maxFileMb.toString())
                if (o.totalLimit != d.totalLimit) put("totalLimit", o.totalLimit.toString())
                if (o.category != d.category) put("category", o.category)
                if (o.markdownRender != d.markdownRender) put("markdownRender", if (o.markdownRender) "1" else "0")
                if (o.mimeOverrides.isNotEmpty()) put("mimeOverrides", o.mimeOverrides.joinToString(","))
                if (o.injectHtml != d.injectHtml) put("injectHtml", o.injectHtml)
                if (o.portalBackButton != d.portalBackButton) put("portalBackButton", if (o.portalBackButton) "1" else "0")
                if (o.noindex != d.noindex) put("noindex", if (o.noindex) "1" else "0")
                if (o.autoRobots != d.autoRobots) put("autoRobots", if (o.autoRobots) "1" else "0")
                if (o.apiIndex != d.apiIndex) put("apiIndex", if (o.apiIndex) "1" else "0")
                if (o.maxListing != d.maxListing) put("maxListing", o.maxListing.toString())
                if (o.ipAllow.isNotEmpty()) put("ipAllow", o.ipAllow.joinToString(","))
                if (o.ipBlock.isNotEmpty()) put("ipBlock", o.ipBlock.joinToString(","))
                if (o.changeNote != d.changeNote) put("changeNote", o.changeNote)
                if (o.searchEnabled != d.searchEnabled) put("searchEnabled", if (o.searchEnabled) "1" else "0")
                if (o.domains.isNotEmpty()) put("domains", o.domains.joinToString(","))
                if (o.bindIps.isNotEmpty()) put("bindIps", o.bindIps.joinToString(","))
                if (o.entryIps.isNotEmpty()) put("entryIps", o.entryIps.joinToString(","))
                if (o.extractEnabled != d.extractEnabled) put("extractEnabled", if (o.extractEnabled) "1" else "0")
                if (o.extractTitle != d.extractTitle) put("extractTitle", o.extractTitle)
                if (o.extractHeading != d.extractHeading) put("extractHeading", o.extractHeading)
                if (o.extractMessage != d.extractMessage) put("extractMessage", o.extractMessage)
                if (o.extractPlaceholder != d.extractPlaceholder) put("extractPlaceholder", o.extractPlaceholder)
                if (o.extractButton != d.extractButton) put("extractButton", o.extractButton)
                if (o.extractCodes.isNotEmpty()) put("extractCodes", ExtractCodesRules.encodeTable(o.extractCodes))
            }
            val tmp = File(parent, file.name + ".tmp")
            tmp.writeText(sb.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(sb.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    fun get(siteId: String): SiteOptions = synchronized(lock) { map[siteId] ?: SiteOptions() }

    fun set(siteId: String, opts: SiteOptions) {
        synchronized(lock) {
            if (opts == SiteOptions()) map.remove(siteId) else map[siteId] = opts
            saveLocked()
        }
    }

    fun delete(siteId: String) {
        synchronized(lock) {
            if (map.remove(siteId) != null) saveLocked()
        }
    }

    fun all(): Map<String, SiteOptions> = synchronized(lock) { HashMap(map) }
}