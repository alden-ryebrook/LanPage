package com.lanpage.app

import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class NetProbe(
    val ip: String,
    val port: Int,
    val open: Boolean,
    val isLanPage: Boolean,
    val latencyMs: Long,
    val detail: String
)

data class NetDiagResult(
    val time: Long,
    val boundPort: Int,
    val httpsEnabled: Boolean,
    val httpsPort: Int,
    val ips: List<String>,
    val ports: List<Int>,
    val probes: List<NetProbe>,
    val noPortOkIps: List<String>,
    val noPortUsedByOtherIps: List<String>,
    val noPortBlockedIps: List<String>
)

/**
 * 2.9.0 网络诊断：在本机探测各网卡 IP 的常见端口通道是否可达，
 * 并判断「只输入 IP、不带端口号（即 80 端口）」能否直接访问到轻页。
 */
object NetDiag {
    val DEFAULT_PORTS = listOf(80, 443, 8080, 8443)

    /** 解析用户输入的额外端口，如 "80, 8080 9000"，只保留 1–65535。 */
    fun parsePorts(raw: String?, max: Int = 12): List<Int> {
        val out = LinkedHashSet<Int>()
        for (t in raw.orEmpty().split(',', '，', ';', '；', ' ', '\n', '\t', '\r')) {
            val n = t.trim().toIntOrNull() ?: continue
            if (n in 1..65535) out.add(n)
            if (out.size >= max) break
        }
        return out.toList()
    }

    fun probe(ip: String, port: Int, timeoutMs: Int = 800, ownPorts: Set<Int> = emptySet()): NetProbe {
        val start = System.nanoTime()
        var sock: Socket? = null
        try {
            sock = Socket()
            sock.connect(InetSocketAddress(ip, port), timeoutMs)
            val latency = (System.nanoTime() - start) / 1_000_000L
            sock.soTimeout = timeoutMs
            var isLanPage = false
            var detail = "端口开放（其他服务）"
            try {
                val out = sock.getOutputStream()
                out.write("GET /healthz HTTP/1.0\r\nHost: $ip\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                val text = readSome(sock, 4096)
                if (text.contains("\"name\":\"LanPage\"") || text.contains("LanPage")) {
                    isLanPage = true
                    detail = "轻页 LanPage 服务"
                } else if (port in ownPorts) {
                    isLanPage = true
                    detail = "轻页 LanPage 服务"
                }
            } catch (_: Throwable) {
                if (port in ownPorts) {
                    isLanPage = true
                    detail = "轻页 LanPage 服务"
                }
            }
            if (!isLanPage && port !in ownPorts) {
                // 再试一次首页（例如 /healthz 被管理员关闭，或普通网页服务）
                try {
                    sock.close()
                    sock = Socket()
                    sock.connect(InetSocketAddress(ip, port), timeoutMs)
                    sock.soTimeout = timeoutMs
                    val out = sock.getOutputStream()
                    out.write("GET / HTTP/1.0\r\nHost: $ip\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    val text = readSome(sock, 2048)
                    if (text.contains("LanPage") || text.contains("轻页") || text.contains("lanpage")) {
                        isLanPage = true
                        detail = "轻页 LanPage 服务"
                    }
                } catch (_: Throwable) {
                }
            }
            return NetProbe(ip, port, true, isLanPage, latency, detail)
        } catch (_: Throwable) {
            return NetProbe(ip, port, false, false, -1L, "端口未开放或被防火墙拦截")
        } finally {
            try {
                sock?.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun readSome(sock: Socket, limit: Int): String {
        val buf = ByteArray(limit)
        val inp = sock.getInputStream()
        var total = 0
        try {
            while (total < limit) {
                val n = inp.read(buf, total, limit - total)
                if (n <= 0) break
                total += n
                if (total >= 64) {
                    val s = String(buf, 0, total, Charsets.UTF_8)
                    if (s.contains("\r\n\r\n") || s.contains("\n\n")) break
                }
            }
        } catch (_: Throwable) {
        }
        return String(buf, 0, total, Charsets.UTF_8)
    }

    fun run(
        ifaces: List<LanIface>,
        boundPort: Int,
        httpsEnabled: Boolean = false,
        httpsPort: Int = DEFAULT_HTTPS_PORT,
        extraPorts: List<Int> = emptyList(),
        timeoutMs: Int = 800
    ): NetDiagResult {
        val ips = LinkedHashSet<String>()
        for (f in ifaces) {
            val ip = f.ip.trim()
            if (ip.isNotEmpty()) ips.add(ip)
        }
        if (ips.isEmpty()) ips.add("127.0.0.1")
        val ports = LinkedHashSet<Int>()
        ports.addAll(DEFAULT_PORTS)
        if (boundPort in 1..65535) ports.add(boundPort)
        if (httpsEnabled && httpsPort in 1..65535) ports.add(httpsPort)
        for (p in extraPorts) if (p in 1..65535) ports.add(p)
        val portList = ports.toList().take(14)
        val ownPorts = HashSet<Int>()
        if (boundPort in 1..65535) ownPorts.add(boundPort)
        if (httpsEnabled && httpsPort in 1..65535) ownPorts.add(httpsPort)
        val ipList = ips.toList()
        val probes = ArrayList<NetProbe>()
        val tasks = ArrayList<Callable<NetProbe>>()
        for (ip in ipList) for (port in portList) tasks.add(Callable { probe(ip, port, timeoutMs, ownPorts) })
        val pool = Executors.newFixedThreadPool(tasks.size.coerceIn(1, 24))
        try {
            val futures = pool.invokeAll(tasks, (timeoutMs * 3 + 4000).toLong(), TimeUnit.MILLISECONDS)
            for (f in futures) {
                try {
                    if (f.isDone && !f.isCancelled) probes.add(f.get())
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        } finally {
            try {
                pool.shutdownNow()
            } catch (_: Throwable) {
            }
        }
        // Keep deterministic order ip x port.
        val byKey = probes.associateBy { it.ip + "|" + it.port }
        val ordered = ArrayList<NetProbe>()
        for (ip in ipList) for (port in portList) {
            byKey[ip + "|" + port]?.let { ordered.add(it) }
        }
        val okIps = ArrayList<String>()
        val otherIps = ArrayList<String>()
        val blockedIps = ArrayList<String>()
        for (ip in ipList) {
            val p80 = ordered.firstOrNull { it.ip == ip && it.port == 80 }
            when {
                p80 == null -> blockedIps.add(ip)
                p80.open && p80.isLanPage -> okIps.add(ip)
                p80.open -> otherIps.add(ip)
                else -> blockedIps.add(ip)
            }
        }
        return NetDiagResult(
            System.currentTimeMillis(), boundPort, httpsEnabled, httpsPort,
            ipList, portList, ordered, okIps, otherIps, blockedIps
        )
    }

    /** 纯文本报告（用于 Android 原生对话框 / 命令行）。 */
    fun formatText(r: NetDiagResult): String {
        val sb = StringBuilder()
        sb.append("本机服务端口：${r.boundPort}")
        if (r.httpsEnabled) sb.append("（HTTPS：${r.httpsPort}）")
        sb.append("\n\n【本机 IP 通道 / 端口检测】\n")
        for (ip in r.ips) {
            sb.append("● $ip\n")
            for (p in r.probes.filter { it.ip == ip }) {
                val mark = when {
                    p.open && p.isLanPage -> "✓ 开放 · ${p.detail} · ${p.latencyMs} ms"
                    p.open -> "○ 开放 · ${p.detail} · ${p.latencyMs} ms"
                    else -> "✗ 未开放"
                }
                sb.append("  端口 ${p.port}：$mark\n")
            }
        }
        sb.append("\n【不带端口号（80 端口）访问检测】\n")
        for (ip in r.ips) {
            when {
                ip in r.noPortOkIps -> sb.append("✓ http://$ip/ 可直接访问轻页（无需端口号）\n")
                ip in r.noPortUsedByOtherIps -> sb.append("✗ http://$ip/ 的 80 端口被其他程序占用，不是轻页；请访问 http://$ip:${r.boundPort}/\n")
                else -> sb.append("✗ http://$ip/ 无法直接访问：80 端口未开放；需要输入端口号 http://$ip:${r.boundPort}/\n")
            }
        }
        if (r.httpsEnabled) sb.append("HTTPS：https://<IP>:${r.httpsPort}/\n")
        return sb.toString().trimEnd()
    }
}