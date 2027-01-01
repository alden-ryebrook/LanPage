package com.lanpage.app

import java.io.File
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale

internal fun b64e(text: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))

internal fun b64d(text: String): String? = try {
    String(Base64.getUrlDecoder().decode(text), Charsets.UTF_8)
} catch (_: Throwable) {
    null
}

// =========================================================================
// Activity log & visitor statistics (stored locally on the phone)
// =========================================================================

data class LogEntry(
    val ts: Long,
    val ip: String,
    val name: String,
    val site: String,
    val method: String,
    val path: String,
    val status: Int,
    val bytes: Long,
    val kind: String,
    val ua: String
)

data class SiteStat(var requests: Long = 0L, var bytes: Long = 0L, var lastAt: Long = 0L)

data class DayStat(var requests: Long = 0L, var bytes: Long = 0L, var blocked: Long = 0L)

data class VisitorStat(
    var firstSeen: Long = 0L,
    var lastSeen: Long = 0L,
    var requests: Long = 0L,
    var bytes: Long = 0L,
    var blocked: Long = 0L,
    var lastAt: Long = 0L,
    var name: String = "",
    var lastPath: String = "",
    var lastSite: String = "",
    var lastUa: String = ""
)

data class AnalyticsSnapshot(
    val totalRequests: Long,
    val totalBlocked: Long,
    val totalBytes: Long,
    val days: List<Pair<String, DayStat>>,
    val sites: Map<String, SiteStat>,
    val visitors: Map<String, VisitorStat>,
    val recent: List<LogEntry>,
    val dirty: Boolean,
    // ---- 2.5.0 ----
    val hourly: List<Long> = List(24) { 0L },
    val fileHits: Map<String, Long> = emptyMap()
)

/**
 * Append-only style local "database" of visitor behaviour. Keeps a bounded
 * list of recent requests plus all-time counters, 30 days of daily counters
 * and per-IP rollups. Persisted as a tab-separated text file (URL-safe base64
 * for free-text fields) so it needs no external dependencies on JVM/Android.
 */
class AnalyticsStore(private val file: File) {
    private val lock = Any()
    private val dayFormat = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
    private var totalRequests = 0L
    private var totalBlocked = 0L
    private var totalBytes = 0L
    private val daily = LinkedHashMap<String, DayStat>()
    private val siteStats = LinkedHashMap<String, SiteStat>()
    private val visitors = LinkedHashMap<String, VisitorStat>()
    private val recent = ArrayDeque<LogEntry>()
    private val hourly = LongArray(24)
    private val fileHits = LinkedHashMap<String, Long>()
    private var dirty = false

    init {
        load()
    }

    fun dateKey(ts: Long): String = synchronized(lock) { dayFormat.format(Date(ts)) }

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
                if (line.isEmpty()) return@forEachLine
                val p = line.split('\t')
                try {
                    when (p[0]) {
                        "T" -> if (p.size >= 4) {
                            totalRequests = p[1].toLongOrNull() ?: 0L
                            totalBlocked = p[2].toLongOrNull() ?: 0L
                            totalBytes = p[3].toLongOrNull() ?: 0L
                        }
                        "S" -> if (p.size >= 5) {
                            val slug = b64d(p[1]) ?: return@forEachLine
                            siteStats[slug] = SiteStat(
                                p[2].toLongOrNull() ?: 0L, p[3].toLongOrNull() ?: 0L, p[4].toLongOrNull() ?: 0L
                            )
                        }
                        "D" -> if (p.size >= 5) {
                            daily[p[1]] = DayStat(
                                p[2].toLongOrNull() ?: 0L, p[3].toLongOrNull() ?: 0L, p[4].toLongOrNull() ?: 0L
                            )
                        }
                        "V" -> if (p.size >= 12) {
                            visitors[p[1]] = VisitorStat(
                                p[2].toLongOrNull() ?: 0L, p[3].toLongOrNull() ?: 0L,
                                p[4].toLongOrNull() ?: 0L, p[5].toLongOrNull() ?: 0L,
                                p[6].toLongOrNull() ?: 0L, p[7].toLongOrNull() ?: 0L,
                                b64d(p[8]) ?: "", b64d(p[9]) ?: "", b64d(p[10]) ?: "", b64d(p[11]) ?: ""
                            )
                        }
                        "H" -> if (p.size >= 3) {
                            val h = p[1].toIntOrNull() ?: return@forEachLine
                            if (h in 0..23) hourly[h] = p[2].toLongOrNull() ?: 0L
                        }
                        "F" -> if (p.size >= 3) {
                            val key = b64d(p[1]) ?: return@forEachLine
                            if (fileHits.size < 600) fileHits[key] = p[2].toLongOrNull() ?: 0L
                        }
                        "L" -> if (p.size >= 11) {
                            recent.add(
                                LogEntry(
                                    ts = p[1].toLongOrNull() ?: return@forEachLine,
                                    ip = p[2],
                                    status = p[3].toIntOrNull() ?: 0,
                                    bytes = p[4].toLongOrNull() ?: 0L,
                                    method = p[5],
                                    kind = b64d(p[6]) ?: "",
                                    site = b64d(p[7]) ?: "",
                                    path = b64d(p[8]) ?: "",
                                    name = b64d(p[9]) ?: "",
                                    ua = b64d(p[10]) ?: ""
                                )
                            )
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun record(entry: LogEntry, recentLimit: Int) {
        val limit = recentLimit.coerceIn(50, 5000)
        synchronized(lock) {
            totalRequests += 1
            totalBytes += entry.bytes
            val blocked = entry.kind == "blocked"
            if (blocked) totalBlocked += 1

            val dayKey = dayFormat.format(Date(entry.ts))
            val day = daily.getOrPut(dayKey) { DayStat() }
            day.requests += 1
            day.bytes += entry.bytes
            if (blocked) day.blocked += 1
            while (daily.size > 30) {
                val oldest = daily.keys.firstOrNull() ?: break
                daily.remove(oldest)
            }

            if (entry.site.isNotEmpty() && !blocked) {
                val stat = siteStats.getOrPut(entry.site) { SiteStat() }
                stat.requests += 1
                stat.bytes += entry.bytes
                if (entry.ts > stat.lastAt) stat.lastAt = entry.ts
            }

            val v = visitors.getOrPut(entry.ip) { VisitorStat(firstSeen = entry.ts) }
            if (v.firstSeen == 0L) v.firstSeen = entry.ts
            v.lastSeen = maxOf(v.lastSeen, entry.ts)
            v.requests += 1
            v.bytes += entry.bytes
            if (blocked) v.blocked += 1
            v.lastAt = entry.ts
            v.lastPath = entry.path
            v.lastSite = entry.site
            v.lastUa = entry.ua
            if (entry.name.isNotEmpty()) v.name = entry.name
            if (visitors.size > 1000) {
                val oldestIp = visitors.entries.minByOrNull { it.value.lastSeen }?.key
                if (oldestIp != null && oldestIp != entry.ip) visitors.remove(oldestIp)
            }

            if (!blocked && entry.status in 200..299) {
                try {
                    val cal = java.util.Calendar.getInstance()
                    cal.timeInMillis = entry.ts
                    hourly[cal.get(java.util.Calendar.HOUR_OF_DAY)] += 1
                } catch (_: Throwable) {
                }
                if (entry.site.isNotEmpty() && (entry.kind == "site" || entry.kind == "file" || entry.kind == "download" || entry.kind == "listing")) {
                    val key = entry.site + "|" + entry.path
                    fileHits[key] = (fileHits[key] ?: 0L) + 1L
                    if (fileHits.size > 500) {
                        val least = fileHits.entries.minByOrNull { it.value }?.key
                        if (least != null) fileHits.remove(least)
                    }
                }
            }
            recent.addLast(entry)
            while (recent.size > limit) recent.removeFirst()
            dirty = true
        }
    }

    /** 2.5.0: clears counters, logs, hourly heat and popular-file stats but keeps settings/stores. */
    fun resetStats() {
        synchronized(lock) {
            totalRequests = 0L
            totalBlocked = 0L
            totalBytes = 0L
            daily.clear()
            siteStats.clear()
            hourly.fill(0L)
            fileHits.clear()
            dirty = true
        }
    }

    fun clear() {
        synchronized(lock) { hourly.fill(0L); fileHits.clear() }
        synchronized(lock) {
            totalRequests = 0L
            totalBlocked = 0L
            totalBytes = 0L
            daily.clear()
            siteStats.clear()
            visitors.clear()
            recent.clear()
            dirty = true
        }
    }

    fun snapshot(): AnalyticsSnapshot = synchronized(lock) {
        val daysCopy = ArrayList<Pair<String, DayStat>>()
        for ((k, v) in daily) daysCopy.add(Pair(k, v.copy()))
        daysCopy.sortBy { it.first }
        val siteCopy = LinkedHashMap<String, SiteStat>()
        for ((k, v) in siteStats) siteCopy[k] = v.copy()
        val visitorCopy = LinkedHashMap<String, VisitorStat>()
        for ((k, v) in visitors) visitorCopy[k] = v.copy()
        AnalyticsSnapshot(
            totalRequests, totalBlocked, totalBytes, daysCopy, siteCopy, visitorCopy,
            ArrayList(recent), dirty, hourly.toList(), LinkedHashMap(fileHits)
        )
    }

    /** Trim the retained log list when the configured retention shrinks. */
    fun trimRecent(limit: Int) {
        val n = limit.coerceIn(50, 5000)
        synchronized(lock) {
            var changed = false
            while (recent.size > n) {
                recent.removeFirst()
                changed = true
            }
            if (changed) dirty = true
        }
    }

    /** 2.4.0: drop daily buckets and recent log entries older than [cutoffMs]. Returns removed entries. */
    fun trimOlderThan(cutoffMs: Long): Int {
        synchronized(lock) {
            val cutoffKey = dayFormat.format(Date(cutoffMs))
            var removed = 0
            val dayIt = daily.keys.iterator()
            while (dayIt.hasNext()) {
                val k = dayIt.next()
                if (k < cutoffKey) {
                    dayIt.remove()
                    removed++
                }
            }
            val recIt = recent.iterator()
            while (recIt.hasNext()) {
                if (recIt.next().ts < cutoffMs) {
                    recIt.remove()
                    removed++
                }
            }
            if (removed > 0) dirty = true
            return removed
        }
    }

    fun flushIfDirty() {
        synchronized(lock) {
            if (!dirty) return
            val sb = StringBuilder()
            sb.append("LANPAGE_ANALYTICS_V1\n")
            sb.append("T\t").append(totalRequests).append('\t').append(totalBlocked).append('\t').append(totalBytes).append('\n')
            for ((slug, v) in siteStats) {
                sb.append("S\t").append(b64e(slug)).append('\t').append(v.requests).append('\t')
                    .append(v.bytes).append('\t').append(v.lastAt).append('\n')
            }
            for ((day, v) in daily) {
                sb.append("D\t").append(day).append('\t').append(v.requests).append('\t')
                    .append(v.bytes).append('\t').append(v.blocked).append('\n')
            }
            for ((ip, v) in visitors) {
                sb.append("V\t").append(ip).append('\t').append(v.firstSeen).append('\t').append(v.lastSeen).append('\t')
                    .append(v.requests).append('\t').append(v.bytes).append('\t').append(v.blocked).append('\t')
                    .append(v.lastAt).append('\t').append(b64e(v.name)).append('\t').append(b64e(v.lastPath)).append('\t')
                    .append(b64e(v.lastSite)).append('\t').append(b64e(v.lastUa)).append('\n')
            }
            for (h in 0..23) {
                if (hourly[h] > 0L) sb.append("H\t").append(h).append('\t').append(hourly[h]).append('\n')
            }
            for ((key, n) in fileHits) {
                if (n > 0L) sb.append("F\t").append(b64e(key)).append('\t').append(n).append('\n')
            }
            for (e in recent) {
                sb.append("L\t").append(e.ts).append('\t').append(e.ip).append('\t').append(e.status).append('\t')
                    .append(e.bytes).append('\t').append(e.method).append('\t').append(b64e(e.kind)).append('\t')
                    .append(b64e(e.site)).append('\t').append(b64e(e.path)).append('\t').append(b64e(e.name)).append('\t')
                    .append(b64e(e.ua)).append('\n')
            }
            try {
                val parent = file.parentFile
                if (parent != null && !parent.exists()) parent.mkdirs()
                val tmp = File(parent, file.name + ".tmp")
                tmp.writeText(sb.toString(), Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(sb.toString(), Charsets.UTF_8)
                    tmp.delete()
                }
                dirty = false
            } catch (_: Throwable) {
                try {
                    File(file.parentFile, file.name + ".tmp").delete()
                } catch (_: Throwable) {
                }
            }
        }
    }
}

// =========================================================================
// Visitor allow-list (IP / wildcard patterns)
// =========================================================================

data class VisitorRule(
    val id: String,
    val name: String,
    val pattern: String,
    val note: String,
    val createdAt: Long,
    /** 2.5.0: optional expiry (epoch millis); 0 = permanent. */
    val expiresAt: Long = 0L
) {
    fun expired(now: Long): Boolean = expiresAt > 0L && expiresAt <= now
}

object Visitors {
    private const val MAX_RULES = 200
    private val rng = SecureRandom()
    private const val ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"

    fun newId(existing: Set<String>): String {
        while (true) {
            val sb = StringBuilder("v")
            repeat(7) { sb.append(ALPHABET[rng.nextInt(ALPHABET.length)]) }
            val id = sb.toString()
            if (id !in existing) return id
        }
    }

    /** Accepts IPv4 and wildcard octets, e.g. 192.168.1.23 or 192.168.1.* (also 192.168.*.*). */
    fun normalizePattern(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text.length > 15) return null
        val parts = text.split('.')
        if (parts.size != 4) return null
        for (part in parts) {
            if (part == "*") continue
            if (part.isEmpty() || part.length > 3) return null
            if (!part.all { it in '0'..'9' }) return null
            if (part.length > 1 && part[0] == '0') return null
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255) return null
        }
        return parts.joinToString(".")
    }

    fun matches(pattern: String, ip: String): Boolean {
        val p = pattern.split('.')
        val a = ip.split('.')
        if (p.size != 4 || a.size != 4) return false
        for (i in 0 until 4) {
            if (p[i] == "*") continue
            val pa = p[i].toIntOrNull() ?: return false
            val aa = a[i].toIntOrNull() ?: return false
            if (pa != aa) return false
        }
        return true
    }

    fun cleanName(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val sb = StringBuilder()
        for (ch in text) {
            if (ch.code < 0x20 || ch.code == 0x7F) {
                if (sb.isNotEmpty() && sb.last() != ' ') sb.append(' ')
            } else sb.append(ch)
        }
        val cleaned = sb.toString().trim().replace(Regex("\\s+"), " ")
        if (cleaned.isEmpty()) return null
        return cleaned.take(24).trim().ifEmpty { null }
    }

    fun cleanNote(raw: String?): String {
        val text = raw?.trim().orEmpty()
        val sb = StringBuilder()
        for (ch in text) {
            if (ch.code < 0x20 || ch.code == 0x7F) {
                if (sb.isNotEmpty() && sb.last() != ' ') sb.append(' ')
            } else sb.append(ch)
        }
        return sb.toString().trim().replace(Regex("\\s+"), " ").take(40)
    }

    fun count(): Int = MAX_RULES
}

/** Persists the allow-list in filesDir/visitors.conf. */
class VisitorStore(private val file: File) {
    private val lock = Any()
    private val rules = ArrayList<VisitorRule>()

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
                if (p.size < 5) return@forEachLine
                val name = b64d(p[1])?.let { Visitors.cleanName(it) } ?: return@forEachLine
                val pattern = Visitors.normalizePattern(p[2]) ?: return@forEachLine
                val note = b64d(p[3])?.let { Visitors.cleanNote(it) } ?: ""
                val created = p[4].toLongOrNull() ?: 0L
                val expires = if (p.size >= 6) (p[5].toLongOrNull() ?: 0L) else 0L
                if (rules.any { it.id == p[0] || it.pattern == pattern }) return@forEachLine
                rules.add(VisitorRule(p[0], name, pattern, note, created, expires))
            }
        } catch (_: Throwable) {
        }
    }

    private fun saveLocked() {
        try {
            val parent = file.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val sb = StringBuilder("LANPAGE_VISITORS_V1\n")
            for (r in rules) {
                sb.append(r.id).append('\t').append(b64e(r.name)).append('\t').append(r.pattern).append('\t')
                    .append(b64e(r.note)).append('\t').append(r.createdAt).append('\t').append(r.expiresAt).append('\n')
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

    fun snapshot(): List<VisitorRule> = synchronized(lock) { ArrayList(rules) }

    fun add(rawName: String?, rawPattern: String?, rawNote: String?, now: Long = System.currentTimeMillis(), expiresAt: Long = 0L): Pair<VisitorRule?, String?> {
        val name = Visitors.cleanName(rawName) ?: return Pair(null, "请填写访客名称（1–24 个字）")
        val pattern = Visitors.normalizePattern(rawPattern)
            ?: return Pair(null, "IP 格式不正确，请填写如 192.168.1.23 或 192.168.1.* 的地址")
        val note = Visitors.cleanNote(rawNote)
        if (expiresAt < 0L) return Pair(null, "有效期不合法")
        if (expiresAt > 0L && expiresAt <= now) return Pair(null, "有效期必须晚于现在")
        synchronized(lock) {
            if (rules.size >= Visitors.count()) return Pair(null, "访客名单最多保存 ${Visitors.count()} 条")
            rules.removeAll { it.expired(now) }
            if (rules.any { it.pattern == pattern }) return Pair(null, "这个 IP / 网段已经在名单里了")
            val rule = VisitorRule(Visitors.newId(rules.map { it.id }.toSet()), name, pattern, note, now, expiresAt)
            rules.add(rule)
            saveLocked()
            return Pair(rule, null)
        }
    }

    fun update(id: String, rawName: String?, rawPattern: String?, rawNote: String?, newExpiresAt: Long? = null): String? {
        val name = Visitors.cleanName(rawName) ?: return "请填写访客名称（1–24 个字）"
        val pattern = Visitors.normalizePattern(rawPattern)
            ?: return "IP 格式不正确，请填写如 192.168.1.23 或 192.168.1.* 的地址"
        val note = Visitors.cleanNote(rawNote)
        if (newExpiresAt != null && newExpiresAt < 0L) return "有效期不合法"
        synchronized(lock) {
            val index = rules.indexOfFirst { it.id == id }
            if (index < 0) return "访客不存在或已被删除"
            if (rules.any { it.id != id && it.pattern == pattern }) return "这个 IP / 网段已经在名单里了"
            val old = rules[index]
            rules[index] = old.copy(name = name, pattern = pattern, note = note, expiresAt = newExpiresAt ?: old.expiresAt)
            saveLocked()
            return null
        }
    }

    fun delete(id: String): Boolean = synchronized(lock) {
        val removed = rules.removeAll { it.id == id }
        if (removed) saveLocked()
        removed
    }

    fun matchName(ip: String): String? = synchronized(lock) {
        val now = System.currentTimeMillis()
        rules.firstOrNull { Visitors.matches(it.pattern, ip) && !it.expired(now) }?.name
    }
}

// =========================================================================
// Per-site JSON record store (for HTML pages: /api/store/<slug>/<collection>)
// =========================================================================

data class DataRecord(val id: Long, val createdAt: Long, val value: String)

data class CollectionSummary(val name: String, val count: Int, val bytes: Long)

object SiteData {
    const val MAX_VALUE_BYTES = 8192
    const val MAX_RECORDS_PER_COLLECTION = 200
    const val MAX_RECORDS_PER_SITE = 1000
    private val COLLECTION = Regex("^[a-z0-9][a-z0-9_-]{0,23}$")

    fun validCollection(raw: String?): String? {
        val text = raw?.trim()?.lowercase(Locale.ROOT) ?: return null
        if (!COLLECTION.matches(text)) return null
        return text
    }

    // ---- minimal strict JSON validator ----
    fun isValidJson(text: String): Boolean {
        val s = text.trim()
        if (s.isEmpty() || s.length > 200000) return false
        val parser = JsonParser(s)
        if (!parser.parseValue(0)) return false
        parser.skipWs()
        return parser.pos == s.length
    }

    private class JsonParser(private val s: String) {
        var pos = 0

        fun skipWs() {
            while (pos < s.length && (s[pos] == ' ' || s[pos] == '\t' || s[pos] == '\n' || s[pos] == '\r')) pos++
        }

        fun parseValue(depth: Int): Boolean {
            if (depth > 32) return false
            skipWs()
            if (pos >= s.length) return false
            return when (s[pos]) {
                '{' -> parseObject(depth + 1)
                '[' -> parseArray(depth + 1)
                '"' -> parseString()
                't' -> literal("true")
                'f' -> literal("false")
                'n' -> literal("null")
                '-', in '0'..'9' -> parseNumber()
                else -> false
            }
        }

        private fun literal(word: String): Boolean {
            if (!s.startsWith(word, pos)) return false
            pos += word.length
            return true
        }

        private fun parseObject(depth: Int): Boolean {
            pos++ // {
            skipWs()
            if (pos < s.length && s[pos] == '}') { pos++; return true }
            while (true) {
                skipWs()
                if (pos >= s.length || s[pos] != '"' || !parseString()) return false
                skipWs()
                if (pos >= s.length || s[pos] != ':') return false
                pos++
                if (!parseValue(depth)) return false
                skipWs()
                if (pos >= s.length) return false
                if (s[pos] == ',') { pos++; continue }
                if (s[pos] == '}') { pos++; return true }
                return false
            }
        }

        private fun parseArray(depth: Int): Boolean {
            pos++ // [
            skipWs()
            if (pos < s.length && s[pos] == ']') { pos++; return true }
            while (true) {
                if (!parseValue(depth)) return false
                skipWs()
                if (pos >= s.length) return false
                if (s[pos] == ',') { pos++; continue }
                if (s[pos] == ']') { pos++; return true }
                return false
            }
        }

        private fun parseString(): Boolean {
            if (pos >= s.length || s[pos] != '"') return false
            pos++
            while (pos < s.length) {
                val c = s[pos++]
                if (c == '"') return true
                if (c.code < 0x20) return false
                if (c == '\\') {
                    if (pos >= s.length) return false
                    when (s[pos++]) {
                        '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> {}
                        'u' -> {
                            if (pos + 4 > s.length) return false
                            for (i in 0 until 4) {
                                val h = s[pos + i]
                                if (!(h in '0'..'9' || h in 'a'..'f' || h in 'A'..'F')) return false
                            }
                            pos += 4
                        }
                        else -> return false
                    }
                }
            }
            return false
        }

        private fun parseNumber(): Boolean {
            if (pos < s.length && s[pos] == '-') pos++
            if (pos >= s.length) return false
            if (s[pos] == '0') {
                pos++
            } else if (s[pos] in '1'..'9') {
                while (pos < s.length && s[pos] in '0'..'9') pos++
            } else return false
            if (pos < s.length && s[pos] == '.') {
                pos++
                if (pos >= s.length || s[pos] !in '0'..'9') return false
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                if (pos >= s.length || s[pos] !in '0'..'9') return false
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            return true
        }
    }
}

/**
 * Records handed in by pages, grouped by site and collection. Each site is
 * stored in filesDir/data/<siteId>.tsv.
 */
class SiteDataStore(private val dir: File) {
    private val lock = Any()
    private val cache = HashMap<String, SiteFile>()

    private class SiteFile {
        val collections = LinkedHashMap<String, MutableList<DataRecord>>()
        var nextId = 1L
        var loaded = false
    }

    private fun siteLocked(siteId: String): SiteFile {
        val existing = cache[siteId]
        if (existing != null && existing.loaded) return existing
        val sf = existing ?: SiteFile()
        loadSite(siteId, sf)
        sf.loaded = true
        cache[siteId] = sf
        return sf
    }

    private fun fileFor(siteId: String): File = File(dir, "$siteId.tsv")

    private fun loadSite(siteId: String, sf: SiteFile) {
        val f = fileFor(siteId)
        if (!f.isFile) return
        try {
            var headerOk = false
            var current: MutableList<DataRecord>? = null
            f.forEachLine { raw ->
                val line = raw.trimEnd('\r')
                if (!headerOk) {
                    headerOk = true
                    return@forEachLine
                }
                if (line.isEmpty()) return@forEachLine
                val p = line.split('\t')
                when (p[0]) {
                    "C" -> if (p.size >= 2) {
                        val name = SiteData.validCollection(p[1])
                        if (name != null) {
                            current = sf.collections.getOrPut(name) { ArrayList() }
                        } else current = null
                    }
                    "R" -> if (p.size >= 4 && current != null) {
                        val id = p[1].toLongOrNull() ?: return@forEachLine
                        val created = p[2].toLongOrNull() ?: 0L
                        val value = b64d(p[3]) ?: return@forEachLine
                        current!!.add(DataRecord(id, created, value))
                        if (id >= sf.nextId) sf.nextId = id + 1
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun persistLocked(siteId: String, sf: SiteFile) {
        try {
            if (!dir.exists()) dir.mkdirs()
            val target = fileFor(siteId)
            val nonEmpty = sf.collections.filterValues { it.isNotEmpty() }
            if (nonEmpty.isEmpty()) {
                if (target.exists()) target.delete()
                return
            }
            val sb = StringBuilder("LANPAGE_DATA_V1\n")
            for ((name, list) in nonEmpty) {
                sb.append("C\t").append(name).append('\n')
                for (record in list) {
                    sb.append("R\t").append(record.id).append('\t').append(record.createdAt).append('\t')
                        .append(b64e(record.value)).append('\n')
                }
            }
            val tmp = File(dir, "${siteId}.tsv.tmp")
            tmp.writeText(sb.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(sb.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    fun collections(siteId: String): List<CollectionSummary> = synchronized(lock) {
        val sf = siteLocked(siteId)
        val out = ArrayList<CollectionSummary>()
        for ((name, list) in sf.collections) {
            if (list.isEmpty()) continue
            out.add(CollectionSummary(name, list.size, list.sumOf { it.value.toByteArray(Charsets.UTF_8).size.toLong() }))
        }
        out
    }

    fun totalRecords(siteId: String): Int = synchronized(lock) {
        siteLocked(siteId).collections.values.sumOf { it.size }
    }

    fun records(siteId: String, collection: String): List<DataRecord> = synchronized(lock) {
        val sf = siteLocked(siteId)
        val list = sf.collections[collection] ?: return ArrayList()
        ArrayList(list)
    }

    fun add(siteId: String, rawCollection: String, valueJson: String): Pair<DataRecord?, String?> {
        val collection = SiteData.validCollection(rawCollection)
            ?: return Pair(null, "集合名称不合法：请使用 1–24 位小写字母、数字、_ 或 -")
        val value = valueJson.trim()
        if (value.toByteArray(Charsets.UTF_8).size > SiteData.MAX_VALUE_BYTES) {
            return Pair(null, "内容超过 ${SiteData.MAX_VALUE_BYTES / 1024} KB 上限")
        }
        if (!SiteData.isValidJson(value)) return Pair(null, "内容不是合法的 JSON")
        synchronized(lock) {
            val sf = siteLocked(siteId)
            val total = sf.collections.values.sumOf { it.size }
            if (total >= SiteData.MAX_RECORDS_PER_SITE) {
                return Pair(null, "这个站点保存的数据已达上限（${SiteData.MAX_RECORDS_PER_SITE} 条），请先在后台清理")
            }
            val list = sf.collections.getOrPut(collection) { ArrayList() }
            if (list.size >= SiteData.MAX_RECORDS_PER_COLLECTION) {
                return Pair(null, "集合 $collection 已达上限（${SiteData.MAX_RECORDS_PER_COLLECTION} 条），请先在后台清理")
            }
            val record = DataRecord(sf.nextId, System.currentTimeMillis(), value)
            sf.nextId += 1
            list.add(record)
            persistLocked(siteId, sf)
            return Pair(record, null)
        }
    }

    fun delete(siteId: String, collection: String, id: Long): Boolean = synchronized(lock) {
        val sf = siteLocked(siteId)
        val list = sf.collections[collection] ?: return false
        val removed = list.removeAll { it.id == id }
        if (removed) persistLocked(siteId, sf)
        removed
    }

    /** Clears one collection, or every collection of the site when [collection] is null. */
    fun clear(siteId: String, collection: String?): Int = synchronized(lock) {
        val sf = siteLocked(siteId)
        var removed = 0
        if (collection == null) {
            for (list in sf.collections.values) removed += list.size
            sf.collections.clear()
        } else {
            val list = sf.collections[collection] ?: return 0
            removed = list.size
            sf.collections.remove(collection)
        }
        if (removed > 0) persistLocked(siteId, sf)
        removed
    }

    fun deleteSite(siteId: String) {
        synchronized(lock) {
            cache.remove(siteId)
            try {
                val f = fileFor(siteId)
                if (f.exists()) f.delete()
            } catch (_: Throwable) {
            }
        }
    }

    /** 2.4.0: wipe every site's local behaviour data. Returns number of removed records. */
    fun clearAll(): Int {
        var removed = 0
        synchronized(lock) {
            for (id in cache.keys.toList()) removed += totalRecords(id)
            cache.clear()
            try {
                val files = dir.listFiles()
                if (files != null) for (f in files) if (f.isFile && f.name.endsWith(".tsv")) f.delete()
            } catch (_: Throwable) {
            }
        }
        return removed
    }

    fun exportSite(siteId: String): Map<String, List<DataRecord>> = synchronized(lock) {
        val sf = siteLocked(siteId)
        val out = LinkedHashMap<String, List<DataRecord>>()
        for ((name, list) in sf.collections) {
            if (list.isNotEmpty()) out[name] = ArrayList(list)
        }
        out
    }
}

/**
 * Bundle of all local persistent stores. Lives in filesDir:
 *  - analytics.dat    visitor behaviour log + rollups
 *  - visitors.conf    allow-list rules
 *  - data/<siteId>.tsv JSON records submitted by pages
 */
class LocalStore(filesDir: File) {
    /** 2.5.0: exposed so scheduled local backups can copy analytics/visitors/config files. */
    val rootDir: File = filesDir
    val analytics = AnalyticsStore(File(filesDir, "analytics.dat"))
    val visitors = VisitorStore(File(filesDir, "visitors.conf"))
    val data = SiteDataStore(File(filesDir, "data"))
    val blocks = BlockStore(File(filesDir, "blocks.conf"))
    val tickets = TicketStore(File(filesDir, "tickets.conf"))
    val audit = AuditStore(File(filesDir, "audit.dat"))
    val siteOptions = SiteOptionsStore(File(filesDir, "siteopts.conf"))
    /** 2.7.0: site password gate attempts (success / failure / locked / view, with IP + UA). */
    val gateLog = SiteGateStore(File(filesDir, "sitegate.dat"))
    val formLinks = FormLinkStore(File(filesDir, "formlinks.dat"))

    fun flush() {
        try {
            analytics.flushIfDirty()
        } catch (_: Throwable) {
        }
        try {
            audit.flushIfDirty()
        } catch (_: Throwable) {
        }
    }

    fun onSiteDeleted(siteId: String) {
        try {
            data.deleteSite(siteId)
        } catch (_: Throwable) {
        }
        try {
            siteOptions.delete(siteId)
        } catch (_: Throwable) {
        }
    }
}