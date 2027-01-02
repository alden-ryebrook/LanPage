package com.lanpage.app

import java.io.File
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale

private fun secB64e(text: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))

private fun secB64d(text: String): String? = try {
    String(Base64.getUrlDecoder().decode(text), Charsets.UTF_8)
} catch (_: Throwable) {
    null
}

private val secRng = SecureRandom()
private const val SEC_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"

private fun secId(prefix: String, len: Int, existing: Set<String>): String {
    while (true) {
        val sb = StringBuilder(prefix)
        repeat(len) { sb.append(SEC_ALPHABET[secRng.nextInt(SEC_ALPHABET.length)]) }
        val id = sb.toString()
        if (id !in existing) return id
    }
}

// =========================================================================
// IP block list (takes precedence over the allow-list)
// =========================================================================

class BlockStore(private val file: File) {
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
                val name = secB64d(p[1])?.let { Visitors.cleanName(it) } ?: return@forEachLine
                val pattern = Visitors.normalizePattern(p[2]) ?: return@forEachLine
                val note = secB64d(p[3])?.let { Visitors.cleanNote(it) } ?: ""
                val created = p[4].toLongOrNull() ?: 0L
                if (rules.any { it.id == p[0] || it.pattern == pattern }) return@forEachLine
                rules.add(VisitorRule(p[0], name, pattern, note, created))
            }
        } catch (_: Throwable) {
        }
    }

    private fun saveLocked() {
        try {
            val parent = file.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val sb = StringBuilder("LANPAGE_BLOCKS_V1\n")
            for (r in rules) {
                sb.append(r.id).append('\t').append(secB64e(r.name)).append('\t').append(r.pattern).append('\t')
                    .append(secB64e(r.note)).append('\t').append(r.createdAt).append('\n')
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

    fun add(rawName: String?, rawPattern: String?, rawNote: String?, now: Long = System.currentTimeMillis()): Pair<VisitorRule?, String?> {
        val name = Visitors.cleanName(rawName) ?: return Pair(null, "请填写名称（1–24 个字）")
        val pattern = Visitors.normalizePattern(rawPattern)
            ?: return Pair(null, "IP 格式不正确，请填写如 192.168.1.50 或 192.168.1.* 的地址")
        val note = Visitors.cleanNote(rawNote)
        synchronized(lock) {
            if (rules.size >= 200) return Pair(null, "禁止名单最多保存 200 条")
            if (rules.any { it.pattern == pattern }) return Pair(null, "这个 IP / 网段已经在禁止名单里了")
            val rule = VisitorRule(secId("b", 7, rules.map { it.id }.toSet()), name, pattern, note, now)
            rules.add(rule)
            saveLocked()
            return Pair(rule, null)
        }
    }

    fun update(id: String, rawName: String?, rawPattern: String?, rawNote: String?): String? {
        val name = Visitors.cleanName(rawName) ?: return "请填写名称（1–24 个字）"
        val pattern = Visitors.normalizePattern(rawPattern)
            ?: return "IP 格式不正确，请填写如 192.168.1.50 或 192.168.1.* 的地址"
        val note = Visitors.cleanNote(rawNote)
        synchronized(lock) {
            val index = rules.indexOfFirst { it.id == id }
            if (index < 0) return "规则不存在或已被删除"
            if (rules.any { it.id != id && it.pattern == pattern }) return "这个 IP / 网段已经在禁止名单里了"
            rules[index] = rules[index].copy(name = name, pattern = pattern, note = note)
            saveLocked()
            return null
        }
    }

    fun delete(id: String): Boolean = synchronized(lock) {
        val removed = rules.removeAll { it.id == id }
        if (removed) saveLocked()
        removed
    }

    fun match(ip: String): VisitorRule? = synchronized(lock) {
        rules.firstOrNull { Visitors.matches(it.pattern, ip) }
    }
}

// =========================================================================
// Temporary access tickets (?ticket=<token>)
// =========================================================================

data class AccessTicket(
    val id: String,
    val token: String,
    val label: String,
    val createdAt: Long,
    val expiresAt: Long,
    val maxUses: Int,
    val uses: Int,
    val revoked: Boolean,
    val site: String = "",
    val lastUsedAt: Long = 0L,
    /** 2.5.0: recent redemptions as "ts|ip" entries joined by ";" (max 20, newest last). */
    val usageLog: String = ""
) {
    /** 2.5.0: parsed usage records (ts to ip), newest first. */
    fun usageList(): List<Pair<Long, String>> =
        usageLog.split(';').mapNotNull { part ->
            val i = part.indexOf('|')
            if (i <= 0) null else {
                val ts = part.substring(0, i).toLongOrNull() ?: return@mapNotNull null
                Pair(ts, part.substring(i + 1))
            }
        }.sortedByDescending { it.first }

    fun active(now: Long): Boolean = !revoked && expiresAt > now && (maxUses == 0 || uses < maxUses)
}

class TicketStore(private val file: File) {
    private val lock = Any()
    private val tickets = ArrayList<AccessTicket>()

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
                if (p.size < 9 || p[0] != "T") return@forEachLine
                val id = p[1]
                val token = p[2]
                if (id.isEmpty() || token.isEmpty()) return@forEachLine
                val label = secB64d(p[3])?.let { cleanLabel(it) } ?: "临时访客"
                val created = p[4].toLongOrNull() ?: 0L
                val expires = p[5].toLongOrNull() ?: 0L
                val maxUses = p[6].toIntOrNull() ?: 0
                val uses = p[7].toIntOrNull() ?: 0
                val revoked = p[8] == "1"
                val site = if (p.size >= 10) (secB64d(p[9]) ?: "") else ""
                val lastUsed = if (p.size >= 11) (p[10].toLongOrNull() ?: 0L) else 0L
                val usageX = if (p.size >= 12) (secB64d(p[11]) ?: "") else ""
                if (tickets.any { it.id == id || it.token == token }) return@forEachLine
                tickets.add(AccessTicket(id, token, label, created, expires, maxUses, uses, revoked, site, lastUsed, usageX))
            }
        } catch (_: Throwable) {
        }
    }

    private fun saveLocked() {
        try {
            val parent = file.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val sb = StringBuilder("LANPAGE_TICKETS_V1\n")
            for (t in tickets) {
                sb.append("T\t").append(t.id).append('\t').append(t.token).append('\t')
                    .append(secB64e(t.label)).append('\t').append(t.createdAt).append('\t').append(t.expiresAt)
                    .append('\t').append(t.maxUses).append('\t').append(t.uses).append('\t')
                    .append(if (t.revoked) "1" else "0").append('\t')
                    .append(secB64e(t.site)).append('\t').append(t.lastUsedAt).append('\t')
                    .append(secB64e(t.usageLog)).append('\n')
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

    private fun cleanLabel(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return "临时访客"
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

    fun snapshot(): List<AccessTicket> = synchronized(lock) { ArrayList(tickets) }

    /**
     * Creates a ticket. [ttlMinutes] 10..10080, [maxUses] 0 = unlimited (max 1000).
     */
    fun add(rawLabel: String?, ttlMinutes: Int, maxUses: Int, now: Long = System.currentTimeMillis(), rawSite: String? = ""): Pair<AccessTicket?, String?> {
        if (ttlMinutes !in 10..10080) return Pair(null, "有效期需在 10 分钟到 7 天（10080 分钟）之间")
        if (maxUses !in 0..1000) return Pair(null, "使用次数上限需为 0–1000（0 表示不限次数）")
        val site = rawSite?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (site.isNotEmpty() && !Regex("^[a-z0-9][a-z0-9_-]{0,31}$").matches(site)) return Pair(null, "绑定站点路径不合法")
        val label = cleanLabel(rawLabel) ?: return Pair(null, "标签不能超过 24 个字，且不能包含控制字符")
        synchronized(lock) {
            val activeCount = tickets.count { it.active(now) }
            if (activeCount >= 50) return Pair(null, "有效通行券最多 50 张，请先撤销不再使用的券")
            val id = secId("t", 7, tickets.map { it.id }.toSet())
            var token = newToken()
            while (tickets.any { it.token == token }) token = newToken()
            val ticket = AccessTicket(id, token, label, now, now + ttlMinutes * 60_000L, maxUses, 0, false, site, 0L)
            tickets.add(ticket)
            // Drop long-expired tickets to keep the file bounded.
            if (tickets.size > 200) {
                tickets.removeAll { it.expiresAt + 7 * 86_400_000L < now }
            }
            saveLocked()
            return Pair(ticket, null)
        }
    }

    private fun newToken(): String {
        val bytes = ByteArray(10)
        secRng.nextBytes(bytes)
        val sb = StringBuilder()
        for (b in bytes) sb.append(String.format(Locale.ROOT, "%02x", b.toInt() and 0xFF))
        return sb.toString()
    }

    /** Redeems a ticket link (enforces maxUses); 2.5.0 records the client IP in the usage history. */
    @JvmOverloads
    fun redeem(token: String, now: Long = System.currentTimeMillis(), ip: String = ""): Boolean = synchronized(lock) {
        val idx = tickets.indexOfFirst { it.token == token }
        if (idx < 0) return false
        val t = tickets[idx]
        if (!t.active(now)) return false
        val entry = now.toString() + "|" + ip.take(40)
        val log = (t.usageLog.split(';').filter { it.isNotEmpty() } + entry).takeLast(20).joinToString(";")
        tickets[idx] = t.copy(uses = t.uses + 1, lastUsedAt = now, usageLog = log)
        saveLocked()
        true
    }

    /** Returns the ticket for a cookie token when it still grants portal access. */
    fun cookieTicket(token: String, now: Long = System.currentTimeMillis()): AccessTicket? = synchronized(lock) {
        val t = tickets.firstOrNull { it.token == token } ?: return null
        if (t.revoked || t.expiresAt <= now) null else t
    }

    /** True when a ticket cookie should still grant access (revoked / expired reject). */
    fun cookieValid(token: String, now: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        val t = tickets.firstOrNull { it.token == token } ?: return false
        !t.revoked && t.expiresAt > now
    }

    fun revoke(id: String): Boolean = synchronized(lock) {
        val idx = tickets.indexOfFirst { it.id == id }
        if (idx < 0) return false
        val t = tickets[idx]
        if (t.revoked) return true
        tickets[idx] = t.copy(revoked = true)
        saveLocked()
        true
    }

    fun delete(id: String): Boolean = synchronized(lock) {
        val removed = tickets.removeAll { it.id == id }
        if (removed) saveLocked()
        removed
    }
}

// =========================================================================
// Admin operation audit log
// =========================================================================

data class AuditEntry(
    val ts: Long,
    val ip: String,
    val action: String,
    val detail: String,
    val ok: Boolean
)

class AuditStore(private val file: File) {
    private val lock = Any()
    private val entries = ArrayDeque<AuditEntry>()
    private var dirty = false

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
                if (p.size < 6 || p[0] != "A") return@forEachLine
                val ts = p[1].toLongOrNull() ?: return@forEachLine
                val action = secB64d(p[3]) ?: ""
                val detail = secB64d(p[4]) ?: ""
                entries.addLast(AuditEntry(ts, p[2], action, detail, p[5] == "1"))
                while (entries.size > MAX_ENTRIES) entries.removeFirst()
            }
        } catch (_: Throwable) {
        }
    }

    fun add(ip: String, action: String, detail: String, ok: Boolean = true, now: Long = System.currentTimeMillis()) {
        val cleanAction = action.take(40)
        val cleanDetail = detail.replace(Regex("[\\u0000-\\u001F\\u007F]+"), " ").take(300)
        synchronized(lock) {
            entries.addLast(AuditEntry(now, ip.take(64), cleanAction, cleanDetail, ok))
            while (entries.size > MAX_ENTRIES) entries.removeFirst()
            dirty = true
        }
    }

    fun snapshot(): List<AuditEntry> = synchronized(lock) {
        val out = ArrayList<AuditEntry>(entries.size)
        for (i in entries.indices.reversed()) out.add(entries[i])
        out
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            dirty = true
        }
    }

    fun flushIfDirty() {
        synchronized(lock) {
            if (!dirty) return
            val sb = StringBuilder("LANPAGE_AUDIT_V1\n")
            for (e in entries) {
                sb.append("A\t").append(e.ts).append('\t').append(e.ip).append('\t')
                    .append(secB64e(e.action)).append('\t').append(secB64e(e.detail)).append('\t')
                    .append(if (e.ok) "1" else "0").append('\n')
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

    companion object {
        const val MAX_ENTRIES = 500
    }
}