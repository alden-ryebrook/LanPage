package com.lanpage.app

import java.io.File
import java.util.UUID

/**
 * 3.10.0: 一次性表单链接（UUID 后缀）。
 *
 * 每个链接的地址形如：/<slug>/<uuid>/ 或 /<slug>/<uuid>/<landing>。
 * 第一次打开后绑定到当前页面会话；一旦刷新、点击页面里的链接跳走、关闭页面或返回，
 * 链接就会失效（410）。适合一次性填表 / 一次性发放资料。
 */
data class FormLink(
    val id: String,
    val siteId: String,
    val slug: String,
    val label: String = "",
    val landing: String = "",
    val createdAt: Long = 0L,
    val expiresAt: Long = 0L,
    val state: String = STATE_UNUSED,
    val openedAt: Long = 0L,
    val closedAt: Long = 0L,
    val openedIp: String = "",
    val openedUa: String = ""
) {
    companion object {
        const val STATE_UNUSED = "unused"
        const val STATE_ACTIVE = "active"
        const val STATE_CLOSED = "closed"
        const val STATE_REVOKED = "revoked"
        const val STATE_EXPIRED = "expired"
    }
}

class FormLinkStore(private val file: File) {
    private val lock = Any()
    private val links = LinkedHashMap<String, FormLink>()

    init {
        load()
    }

    companion object {
        const val MAX_LINKS = 800
        const val MAX_LABEL_LEN = 40
        const val MAX_LANDING_LEN = 200

        fun isUuid(s: String): Boolean =
            Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$").matches(s)
    }

    private fun key(siteId: String, id: String): String = "$siteId|$id"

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
                if (p.size < 13 || p[0] != "F") return@forEachLine
                val id = p[1]
                if (!isUuid(id)) return@forEachLine
                var state = p[7].ifBlank { FormLink.STATE_UNUSED }
                // 服务重启后内存里的页面会话已经不存在，上次“正在填写”的链接按已失效处理。
                if (state == FormLink.STATE_ACTIVE) state = FormLink.STATE_CLOSED
                val link = FormLink(
                    id = id.lowercase(),
                    siteId = p[2],
                    slug = p[3],
                    label = b64d(p[4]) ?: "",
                    landing = b64d(p[5]) ?: "",
                    createdAt = p[6].toLongOrNull() ?: 0L,
                    expiresAt = p[8].toLongOrNull() ?: 0L,
                    state = state,
                    openedAt = p[9].toLongOrNull() ?: 0L,
                    closedAt = p[10].toLongOrNull() ?: 0L,
                    openedIp = b64d(p[11]) ?: "",
                    openedUa = b64d(p[12]) ?: ""
                )
                links[key(link.siteId, link.id)] = link
            }
        } catch (_: Throwable) {
        }
    }

    private fun persistLocked() {
        try {
            val sb = StringBuilder("LANPAGE_FORMLINK_V1\n")
            for (l in links.values) {
                sb.append("F\t").append(l.id).append('\t').append(l.siteId).append('\t').append(l.slug).append('\t')
                    .append(b64e(l.label)).append('\t').append(b64e(l.landing)).append('\t')
                    .append(l.createdAt).append('\t').append(l.state).append('\t').append(l.expiresAt).append('\t')
                    .append(l.openedAt).append('\t').append(l.closedAt).append('\t')
                    .append(b64e(l.openedIp)).append('\t').append(b64e(l.openedUa)).append('\n')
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

    /** 规范化过期状态；返回规范化后的副本。 */
    private fun normalizeLocked(l: FormLink, now: Long): FormLink {
        if ((l.state == FormLink.STATE_UNUSED || l.state == FormLink.STATE_ACTIVE) && l.expiresAt > 0L && now > l.expiresAt) {
            val closed = l.copy(state = FormLink.STATE_EXPIRED, closedAt = l.closedAt.takeIf { it > 0L } ?: now)
            links[key(l.siteId, l.id)] = closed
            persistLocked()
            return closed
        }
        return l
    }

    fun snapshot(siteId: String? = null, now: Long = System.currentTimeMillis()): List<FormLink> = synchronized(lock) {
        val out = ArrayList<FormLink>()
        for (l in links.values) {
            if (siteId != null && l.siteId != siteId) continue
            out.add(normalizeLocked(l, now))
        }
        out.sortedByDescending { it.createdAt }
    }

    fun find(siteId: String, id: String): FormLink? = synchronized(lock) {
        val l = links[key(siteId, id.lowercase())] ?: return null
        normalizeLocked(l, System.currentTimeMillis())
    }

    fun findBySlug(slug: String, id: String, now: Long): FormLink? = synchronized(lock) {
        val lower = id.lowercase()
        val found = links.values.firstOrNull { it.slug == slug && it.id == lower } ?: return null
        normalizeLocked(found, now)
    }

    fun create(siteId: String, slug: String, label: String, landing: String, expiresMinutes: Long, now: Long): FormLink {
        synchronized(lock) {
            // 清理最旧的已失效/已撤销链接，避免文件无限增长。
            while (links.size >= MAX_LINKS) {
                val victim = links.values.filter { it.state != FormLink.STATE_ACTIVE && it.state != FormLink.STATE_UNUSED }
                    .minByOrNull { it.createdAt } ?: links.values.minByOrNull { it.createdAt } ?: break
                links.remove(key(victim.siteId, victim.id))
            }
            var id = UUID.randomUUID().toString().lowercase()
            while (links.values.any { it.id == id }) id = UUID.randomUUID().toString().lowercase()
            val expiresAt = if (expiresMinutes > 0) now + expiresMinutes * 60_000L else 0L
            val link = FormLink(
                id = id, siteId = siteId, slug = slug,
                label = label.take(MAX_LABEL_LEN), landing = landing.take(MAX_LANDING_LEN),
                createdAt = now, expiresAt = expiresAt, state = FormLink.STATE_UNUSED
            )
            links[key(siteId, id)] = link
            persistLocked()
            return link
        }
    }

    /** 原子占用：只有未使用且未过期的链接可以被首次打开；成功时直接置为 active。 */
    fun claimOpen(siteId: String, id: String, ip: String, ua: String, now: Long): FormLink? = synchronized(lock) {
        val k = key(siteId, id.lowercase())
        val cur = links[k] ?: return null
        val norm = normalizeLocked(cur, now)
        if (norm.state != FormLink.STATE_UNUSED) return null
        val opened = norm.copy(
            state = FormLink.STATE_ACTIVE, openedAt = now, openedIp = ip.take(64),
            openedUa = ua.replace(Regex("[\\u0000-\\u001F\\u007F]+"), " ").take(200)
        )
        links[k] = opened
        persistLocked()
        return opened
    }

    fun markClosed(siteId: String, id: String, now: Long, state: String = FormLink.STATE_CLOSED): Boolean = synchronized(lock) {
        val k = key(siteId, id.lowercase())
        val cur = links[k] ?: return false
        if (cur.state == FormLink.STATE_ACTIVE || cur.state == FormLink.STATE_UNUSED) {
            links[k] = cur.copy(state = state, closedAt = now)
            persistLocked()
            return true
        }
        false
    }

    fun revoke(siteId: String, id: String, now: Long): Boolean = synchronized(lock) {
        val k = key(siteId, id.lowercase())
        val cur = links[k] ?: return false
        links[k] = cur.copy(state = FormLink.STATE_REVOKED, closedAt = now)
        persistLocked()
        true
    }

    fun delete(siteId: String, id: String): Boolean = synchronized(lock) {
        val removed = links.remove(key(siteId, id.lowercase()))
        if (removed != null) persistLocked()
        removed != null
    }

    fun deleteForSite(siteId: String) {
        synchronized(lock) {
            val changed = links.entries.removeAll { it.value.siteId == siteId }
            if (changed) persistLocked()
        }
    }

    fun updateSlug(siteId: String, newSlug: String) {
        synchronized(lock) {
            var changed = false
            for ((k, l) in links.entries.toList()) {
                if (l.siteId == siteId && l.slug != newSlug) {
                    links[k] = l.copy(slug = newSlug)
                    changed = true
                }
            }
            if (changed) persistLocked()
        }
    }

    private fun b64e(text: String): String =
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))

    private fun b64d(text: String): String? = try {
        String(java.util.Base64.getUrlDecoder().decode(text), Charsets.UTF_8)
    } catch (_: Throwable) {
        null
    }
}
