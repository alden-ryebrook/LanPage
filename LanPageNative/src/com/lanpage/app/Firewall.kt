package com.lanpage.app

import java.util.ArrayDeque
import java.util.Locale

/**
 * 3.2.0 应用层防火墙（防 DDoS / 恶意扫描 / 连接洪水）。
 *
 * 只做用户态能可靠做到的部分：
 *  - 单 IP 请求频率限制（10 秒窗口）与连接建立频率限制（10 秒窗口）；
 *  - 全站并发连接上限（缓解连接耗尽型攻击）；
 *  - 常见扫描 / 路径穿越 / 敏感探测路径拦截；
 *  - 短时间内反复触发规则的 IP 自动临时封禁（按配置时长，自动解封）；
 *  - 最近拦截事件与统计保存在内存里，供后台「网络工具 → 防火墙」实时查看。
 *
 * 说明：不替代路由器 / 系统防火墙；SYN Flood 等链路层/内核层攻击仍需路由器或系统防火墙处理。
 */
data class FirewallConfig(
    val enabled: Boolean = true,
    val perIpRequestsPer10s: Int = 240,
    val perIpConnectionsPer10s: Int = 120,
    val maxTotalConnections: Int = 512,
    val banMinutes: Int = 10
) {
    fun normalized(): FirewallConfig = FirewallConfig(
        enabled = enabled,
        perIpRequestsPer10s = perIpRequestsPer10s.coerceIn(20, 5000),
        perIpConnectionsPer10s = perIpConnectionsPer10s.coerceIn(10, 2000),
        maxTotalConnections = maxTotalConnections.coerceIn(32, 4096),
        banMinutes = banMinutes.coerceIn(1, 1440)
    )
}

data class FirewallDecision(
    val blocked: Boolean,
    val status: Int = 0,
    val reason: String = "",
    val retryAfterSec: Int = 0,
    val type: String = ""
)

data class FirewallEvent(
    val time: Long,
    val ip: String,
    val type: String,
    val action: String,
    val reason: String,
    val path: String,
    val method: String,
    val ua: String
)

data class FirewallBan(
    val ip: String,
    val until: Long,
    val reason: String,
    val hits: Int,
    val source: String
)

data class FirewallSnapshot(
    val config: FirewallConfig,
    val activeConnections: Int,
    val blockedTotal: Long,
    val rateBlocked: Long,
    val connectionBlocked: Long,
    val scanBlocked: Long,
    val maxConnBlocked: Long,
    val banTotal: Long,
    val events: List<FirewallEvent>,
    val bans: List<FirewallBan>
)

class Firewall(private val maxEvents: Int = 240) {
    private val lock = Any()
    private val reqHits = HashMap<String, ArrayDeque<Long>>()
    private val connHits = HashMap<String, ArrayDeque<Long>>()
    private val blockStrikes = HashMap<String, ArrayDeque<Long>>()
    private val bans = HashMap<String, BanState>()
    private val events = ArrayDeque<FirewallEvent>()
    private var blockedTotal = 0L
    private var rateBlocked = 0L
    private var connectionBlocked = 0L
    private var scanBlocked = 0L
    private var maxConnBlocked = 0L
    private var banTotal = 0L
    private val lastEventAt = HashMap<String, Long>()

    private class BanState(val until: Long, val reason: String, var hits: Int)

    private fun activeBanLocked(ip: String, now: Long): BanState? {
        val b = bans[ip] ?: return null
        if (b.until <= now) {
            bans.remove(ip)
            return null
        }
        return b
    }

    /** 新连接进入时调用（在读取 HTTP 请求之前）。 */
    fun checkConnection(ip: String, now: Long, activeTotal: Int, cfg: FirewallConfig): FirewallDecision {
        if (!cfg.enabled || isLoopIp(ip)) return FirewallDecision(false)
        synchronized(lock) {
            cleanupLocked(now)
            val ban = activeBanLocked(ip, now)
            if (ban != null) {
                val left = ((ban.until - now + 999) / 1000).coerceAtLeast(1).toInt()
                return FirewallDecision(true, 403, "该 IP 已被防火墙临时封禁：${ban.reason}", left, "ban")
            }
            if (activeTotal >= cfg.maxTotalConnections) {
                maxConnBlocked += 1
                recordEventLocked(now, ip, "conn_max", "拦截", "全站并发连接已达上限 ${cfg.maxTotalConnections}", "", "", "", 1500)
                return FirewallDecision(true, 503, "服务器当前连接已满，请稍后再试", 3, "conn_max")
            }
            val q = connHits.getOrPut(ip) { ArrayDeque() }
            while (q.isNotEmpty() && now - q.first() >= 10_000L) q.removeFirst()
            q.addLast(now)
            if (q.size > cfg.perIpConnectionsPer10s) {
                connectionBlocked += 1
                val reason = "10 秒内新建连接 ${q.size} 次，超过上限 ${cfg.perIpConnectionsPer10s}（疑似连接洪水）"
                recordEventLocked(now, ip, "conn", "拦截", reason, "", "", "", 1200)
                strikeLocked(ip, now, cfg, reason)
                val left = 10 - ((now - q.first()) / 1000).toInt().coerceIn(0, 9)
                return FirewallDecision(true, 429, reason, left.coerceAtLeast(1), "conn")
            }
        }
        return FirewallDecision(false)
    }

    /** 每个 HTTP 请求解析出 IP、路径、方法、UA 后调用。 */
    fun checkRequest(ip: String, path: String, method: String, ua: String, now: Long, cfg: FirewallConfig): FirewallDecision {
        if (!cfg.enabled || isLoopIp(ip)) return FirewallDecision(false)
        synchronized(lock) {
            cleanupLocked(now)
            val ban = activeBanLocked(ip, now)
            if (ban != null) {
                val left = ((ban.until - now + 999) / 1000).coerceAtLeast(1).toInt()
                return FirewallDecision(true, 403, "该 IP 已被防火墙临时封禁：${ban.reason}", left, "ban")
            }
            val attack = attackReason(path)
            if (attack != null) {
                scanBlocked += 1
                recordEventLocked(now, ip, "scan", "拦截", attack, path.take(240), method, ua.take(160), 0)
                strikeLocked(ip, now, cfg, "恶意扫描：$attack")
                return FirewallDecision(true, 403, "请求已被防火墙拦截：$attack", 0, "scan")
            }
            val q = reqHits.getOrPut(ip) { ArrayDeque() }
            while (q.isNotEmpty() && now - q.first() >= 10_000L) q.removeFirst()
            q.addLast(now)
            if (q.size > cfg.perIpRequestsPer10s) {
                rateBlocked += 1
                val reason = "10 秒内请求 ${q.size} 次，超过上限 ${cfg.perIpRequestsPer10s}（疑似请求洪水）"
                recordEventLocked(now, ip, "rate", "拦截", reason, path.take(240), method, ua.take(160), 1000)
                strikeLocked(ip, now, cfg, reason)
                val left = 10 - ((now - q.first()) / 1000).toInt().coerceIn(0, 9)
                return FirewallDecision(true, 429, reason, left.coerceAtLeast(1), "rate")
            }
        }
        return FirewallDecision(false)
    }

    private fun strikeLocked(ip: String, now: Long, cfg: FirewallConfig, reason: String) {
        val q = blockStrikes.getOrPut(ip) { ArrayDeque() }
        while (q.isNotEmpty() && now - q.first() > 60_000L) q.removeFirst()
        q.addLast(now)
        if (q.size >= 3) {
            val until = now + cfg.banMinutes * 60_000L
            val banReason = reason.take(80)
            bans[ip] = BanState(until, "1 分钟内连续触发防火墙 ${q.size} 次：$banReason", q.size)
            banTotal += 1
            blockStrikes.remove(ip)
            recordEventLocked(now, ip, "ban", "临时封禁", "封禁 ${cfg.banMinutes} 分钟（$banReason）", "", "", "", 0)
        }
    }

    private fun recordEventLocked(now: Long, ip: String, type: String, action: String, reason: String, path: String, method: String, ua: String, minGapMs: Long) {
        blockedTotal += 1
        if (minGapMs > 0) {
            val key = ip + "|" + type
            val last = lastEventAt[key] ?: 0L
            if (now - last < minGapMs) return
            lastEventAt[key] = now
            if (lastEventAt.size > 600) {
                val cut = now - 60_000L
                lastEventAt.entries.removeAll { it.value < cut }
            }
        }
        events.addLast(FirewallEvent(now, ip, type, action, reason.take(160), path.take(240), method.take(10), ua.take(160)))
        while (events.size > maxEvents) events.removeFirst()
    }

    fun ban(ip: String, minutes: Int, reason: String, now: Long = System.currentTimeMillis()) {
        if (!isValidIpv4(ip) || isLoopIp(ip)) return
        synchronized(lock) {
            val min = minutes.coerceIn(1, 1440)
            bans[ip] = BanState(now + min * 60_000L, reason.take(80), 0)
            banTotal += 1
            recordEventLocked(now, ip, "ban", "临时封禁", "封禁 $min 分钟（${reason.take(80)}）", "", "", "", 0)
        }
    }

    fun unban(ip: String): Boolean {
        val removed = synchronized(lock) {
            val a = bans.remove(ip) != null
            blockStrikes.remove(ip)
            a
        }
        return removed
    }

    fun clearEvents() {
        synchronized(lock) { events.clear() }
    }

    fun resetRuntime() {
        synchronized(lock) {
            reqHits.clear(); connHits.clear(); blockStrikes.clear(); bans.clear(); events.clear(); lastEventAt.clear()
            blockedTotal = 0; rateBlocked = 0; connectionBlocked = 0; scanBlocked = 0; maxConnBlocked = 0; banTotal = 0
        }
    }

    fun snapshot(cfg: FirewallConfig, activeConnections: Int, extraBans: List<FirewallBan> = emptyList(), now: Long = System.currentTimeMillis()): FirewallSnapshot {
        val outBans = ArrayList<FirewallBan>()
        val outEvents: List<FirewallEvent>
        val stats: List<Long>
        synchronized(lock) {
            cleanupLocked(now)
            for ((ip, b) in bans) outBans.add(FirewallBan(ip, b.until, b.reason, b.hits, "firewall"))
            outEvents = events.toList()
            stats = listOf(blockedTotal, rateBlocked, connectionBlocked, scanBlocked, maxConnBlocked, banTotal)
        }
        for (b in extraBans) {
            if (outBans.none { it.ip == b.ip }) outBans.add(b)
        }
        outBans.sortBy { it.until }
        return FirewallSnapshot(cfg, activeConnections, stats[0], stats[1], stats[2], stats[3], stats[4], stats[5], outEvents.reversed(), outBans)
    }

    private fun cleanupLocked(now: Long) {
        if (reqHits.size > 512) {
            val it = reqHits.entries.iterator()
            while (it.hasNext()) {
                val q = it.next().value
                while (q.isNotEmpty() && now - q.first() >= 10_000L) q.removeFirst()
                if (q.isEmpty()) it.remove()
            }
        }
        if (connHits.size > 512) {
            val it = connHits.entries.iterator()
            while (it.hasNext()) {
                val q = it.next().value
                while (q.isNotEmpty() && now - q.first() >= 10_000L) q.removeFirst()
                if (q.isEmpty()) it.remove()
            }
        }
        if (blockStrikes.size > 1000) {
            val cut = now - 60_000L
            val it = blockStrikes.entries.iterator()
            while (it.hasNext()) {
                val q = it.next().value
                while (q.isNotEmpty() && q.first() < cut) q.removeFirst()
                if (q.isEmpty()) it.remove()
            }
        }
        if (bans.size > 500) {
            val it = bans.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.until <= now) it.remove()
            }
        }
    }

    companion object {
        private fun isLoopIp(ip: String): Boolean {
            val s = ip.trim().removePrefix("::ffff:").lowercase(Locale.ROOT)
            return s == "::1" || s == "127.0.0.1" || s.startsWith("127.")
        }

        private val ATTACK_PATTERNS = listOf(
            "/.env", "/.git", "/.svn", "/.hg", "/wp-login", "/wp-admin", "/xmlrpc.php",
            "/phpmyadmin", "/phpinfo", "/pma/", "/etc/passwd", "/proc/self", "/cgi-bin/",
            "/actuator", "/vendor/phpunit", "/boaform", "/hnap1", "/setup.cgi", "/shell.php",
            "/eval-stdin.php", "/server-status", "/druid/", "/solr/"
        )

        /** 明显恶意的扫描 / 路径穿越特征；返回中文原因，未命中返回 null。 */
        fun attackReason(path: String): String? {
            val lower = path.lowercase(Locale.ROOT)
            if (lower.contains("../") || lower.contains("..\\") || lower.contains("%2e%2e") || lower.contains("%00")) return "路径穿越探测"
            val clean = lower.substringBefore('?')
            for (p in ATTACK_PATTERNS) {
                if (clean == p || clean.startsWith("$p/") || clean.endsWith(p) || clean.contains("$p/")) return "敏感路径扫描（$p）"
            }
            if (clean.contains("phpmyadmin") || clean.contains("wp-login") || clean.contains("xmlrpc.php")) return "常见漏洞扫描"
            return null
        }

        fun validateConfig(cfg: FirewallConfig): String? {
            if (cfg.perIpRequestsPer10s !in 20..5000) return "单 IP 每 10 秒请求上限需在 20–5000 之间"
            if (cfg.perIpConnectionsPer10s !in 10..2000) return "单 IP 每 10 秒新连接上限需在 10–2000 之间"
            if (cfg.maxTotalConnections !in 32..4096) return "全站并发连接上限需在 32–4096 之间"
            if (cfg.banMinutes !in 1..1440) return "恶意 IP 封禁时长需在 1–1440 分钟之间"
            return null
        }
    }
}