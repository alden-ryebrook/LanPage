package com.lanpage.app

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 2.5.1: status of the optional built-in DNS responder. The web admin reads this
 * through [AdminBackend.dnsStatus] and renders the "本地 DNS" card.
 */
data class DnsStatus(
    val enabled: Boolean = false,
    val running: Boolean = false,
    val port: Int = DnsRules.DEFAULT_PORT,
    val upstream: String = DnsRules.DEFAULT_UPSTREAM,
    val error: String = "",
    val queries: Long = 0L,
    val hits: Long = 0L,
    val forwarded: Long = 0L,
    val failed: Long = 0L,
    val names: List<String> = emptyList(),
    val ip: String = ""
)

object DnsRules {
    const val DEFAULT_PORT = 53
    const val DEFAULT_UPSTREAM = "223.5.5.5, 119.29.29.29"

    /** Always-resolvable helper names in addition to the user's custom domains. */
    val LOCAL_NAMES = listOf("lanpage.lan", "lanpage.local", "lan.home")

    fun isIpv4(text: String): Boolean {
        val parts = text.split('.')
        if (parts.size != 4) return false
        for (p in parts) {
            if (p.isEmpty() || p.length > 3) return false
            val v = p.toIntOrNull() ?: return false
            if (v !in 0..255) return false
            if (p.length > 1 && p.startsWith("0")) return false
        }
        return true
    }

    fun isPortNumber(port: Int): Boolean = port in 1..65535

    private fun isIpv6Literal(text: String): Boolean {
        if (!text.contains(':')) return false
        if (text.count { it == ':' } < 2) return false
        return text.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
    }

    /**
     * Parses upstream DNS servers (IPv4 or IPv6, optionally with ":port").
     * Empty input falls back to [DEFAULT_UPSTREAM]. Returns (list, error).
     */
    fun parseUpstreams(raw: String?): Pair<List<String>?, String?> {
        val text = (raw ?: "").trim()
        if (text.isEmpty()) return Pair(DEFAULT_UPSTREAM.split(",").map { it.trim() }, null)
        val parts = text.split(',', '，', ' ', '\n', '\t', ';', '；').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size > 4) return Pair(null, "上游 DNS 最多填写 4 个")
        for (p in parts) {
            val host: String
            val port: Int
            if (p.startsWith("[")) {
                val end = p.indexOf(']')
                if (end < 0) return Pair(null, "上游 DNS 格式不正确：$p")
                host = p.substring(1, end)
                val rest = p.substring(end + 1)
                port = if (rest.isEmpty()) 53 else if (rest.startsWith(":")) (rest.substring(1).toIntOrNull() ?: -1) else -1
            } else if (p.count { it == ':' } == 1) {
                // IPv4:port (IPv6 literals always contain at least two colons)
                host = p.substringBefore(':')
                port = p.substringAfter(':').toIntOrNull() ?: -1
            } else {
                host = p
                port = 53
            }
            if (!isIpv4(host) && !isIpv6Literal(host)) return Pair(null, "上游 DNS 格式不正确：$p（请填写 IP，如 223.5.5.5）")
            if (!isPortNumber(port)) return Pair(null, "上游 DNS 端口不正确：$p")
        }
        return Pair(parts, null)
    }

    fun upstreamHostPort(entry: String): Pair<String, Int> {
        if (entry.startsWith("[")) {
            val end = entry.indexOf(']')
            if (end > 0) {
                val host = entry.substring(1, end)
                val rest = entry.substring(end + 1)
                val port = if (rest.startsWith(":")) rest.substring(1).toIntOrNull() ?: 53 else 53
                return Pair(host, port)
            }
        }
        if (entry.count { it == ':' } == 1) {
            val h = entry.substringBefore(':')
            val pr = entry.substringAfter(':').toIntOrNull()
            if (isIpv4(h) && pr != null) return Pair(h, pr)
        }
        return Pair(entry, 53)
    }

    fun cleanNames(raw: String): List<String> =
        raw.split(',', '，', ' ', '\n', '\t', ';', '；')
            .map { it.trim().lowercase(Locale.ROOT).trimEnd('.') }
            .filter { it.isNotEmpty() && it.length <= 253 && it.all { ch -> ch.isLetterOrDigit() || ch == '.' || ch == '-' || ch == '_' } }
            .distinct()

    /** Custom domains pasted by the user, cleaned the same way as [cleanNames]. */
    fun cleanCustomDomains(raw: String): List<String> = cleanNames(raw)

    /** True when [name] (FQDN without trailing dot) is one of the locally answered names (exact match). */
    fun matchesLocal(name: String, localNames: List<String>): Boolean {
        val n = name.trimEnd('.').lowercase(Locale.ROOT)
        if (n.isEmpty()) return false
        for (d in localNames) if (n == d) return true
        return false
    }

    fun ipv4Bytes(text: String?): ByteArray? {
        if (text == null || !isIpv4(text)) return null
        val out = ByteArray(4)
        val parts = text.split('.')
        for (i in 0 until 4) out[i] = ((parts[i].toIntOrNull() ?: return null) and 0xFF).toByte()
        return out
    }
}

/** Parsed question section of a DNS query. */
data class DnsQuestion(
    val id: Int,
    val flags: Int,
    val name: String,
    val qType: Int,
    val qClass: Int,
    /** Offset right after the question section (start of the answer section we drop/rebuild). */
    val endOffset: Int
)

/** Minimal DNS wire-format helpers (standard query parsing / A record answering). */
object DnsWire {
    const val TYPE_A = 1
    const val TYPE_AAAA = 28
    const val TYPE_ANY = 255
    const val CLASS_IN = 1
    const val RCODE_NOERROR = 0
    const val RCODE_FORMERR = 1
    const val RCODE_SERVFAIL = 2
    const val RCODE_NXDOMAIN = 3

    private fun u16(data: ByteArray, off: Int): Int =
        ((data[off].toInt() and 0xFF) shl 8) or (data[off + 1].toInt() and 0xFF)

    /** Parses a standard query; returns null for responses, truncated or malformed packets. */
    fun parseQuery(data: ByteArray, length: Int = data.size): DnsQuestion? {
        if (length < 12) return null
        val flags = u16(data, 2)
        if ((flags and 0x8000) != 0) return null
        if (((flags shr 11) and 0xF) != 0) return null // only standard queries
        val qd = u16(data, 4)
        if (qd < 1) return null
        var off = 12
        val sb = StringBuilder()
        var steps = 0
        while (true) {
            if (off >= length || steps++ > 130) return null
            val len = data[off].toInt() and 0xFF
            if (len == 0) {
                off++
                break
            }
            if ((len and 0xC0) != 0) return null // queries never need compression pointers
            if (len > 63 || off + 1 + len > length) return null
            if (sb.isNotEmpty()) sb.append('.')
            sb.append(String(data, off + 1, len, Charsets.ISO_8859_1))
            off += 1 + len
        }
        if (off + 4 > length || sb.isEmpty()) return null
        val qType = u16(data, off)
        val qClass = u16(data, off + 2)
        off += 4
        return DnsQuestion(u16(data, 0), flags, sb.toString().lowercase(Locale.ROOT), qType, qClass, off)
    }

    /**
     * Builds a response echoing the query's question. When [ipv4] is non-null and the
     * question asks for class IN type A/ANY an A record answer (TTL [ttlSec]) is added;
     * otherwise the reply is NOERROR with zero answers.
     */
    fun buildAnswer(query: ByteArray, q: DnsQuestion, ipv4: ByteArray?, ttlSec: Int = 30, rcode: Int = RCODE_NOERROR): ByteArray {
        val qLen = q.endOffset.coerceAtMost(query.size)
        val answer = ipv4 != null && ipv4.size == 4 && (q.qType == TYPE_A || q.qType == TYPE_ANY) && q.qClass == CLASS_IN
        val out = ByteArray(qLen + if (answer) 16 else 0)
        System.arraycopy(query, 0, out, 0, qLen)
        out[0] = query[0]
        out[1] = query[1]
        val rd = q.flags and 0x0100
        val respFlags = 0x8000 or 0x0080 or rd or (rcode and 0xF) // QR + RA + copy RD
        out[2] = ((respFlags shr 8) and 0xFF).toByte()
        out[3] = (respFlags and 0xFF).toByte()
        out[4] = 0
        out[5] = 1
        out[6] = 0
        out[7] = if (answer) 1 else 0
        out[8] = 0
        out[9] = 0
        out[10] = 0
        out[11] = 0
        if (answer && ipv4 != null) {
            var o = qLen
            out[o++] = 0xC0.toByte()
            out[o++] = 0x0C
            out[o++] = 0
            out[o++] = TYPE_A.toByte()
            out[o++] = 0
            out[o++] = CLASS_IN.toByte()
            out[o++] = ((ttlSec ushr 24) and 0xFF).toByte()
            out[o++] = ((ttlSec ushr 16) and 0xFF).toByte()
            out[o++] = ((ttlSec ushr 8) and 0xFF).toByte()
            out[o++] = (ttlSec and 0xFF).toByte()
            out[o++] = 0
            out[o++] = 4
            System.arraycopy(ipv4, 0, out, o, 4)
        }
        return out
    }

    /** Minimal error response (header only) for unparsable queries. */
    fun buildError(query: ByteArray, length: Int, rcode: Int): ByteArray {
        val out = ByteArray(12)
        if (length >= 2) {
            out[0] = query[0]
            out[1] = query[1]
        }
        val flags = 0x8000 or 0x0080 or (rcode and 0xF)
        out[2] = ((flags shr 8) and 0xFF).toByte()
        out[3] = (flags and 0xFF).toByte()
        return out
    }

    /** A record type check helper: reads the address out of an A record response (for tests). */
    fun firstAnswerIp(data: ByteArray): String? {
        if (data.size < 12) return null
        val qd = u16(data, 4)
        val an = u16(data, 6)
        if (an < 1) return null
        var off = 12
        var guard = 0
        fun skipName(): Boolean {
            while (off < data.size && guard++ < 256) {
                val len = data[off].toInt() and 0xFF
                if (len == 0) { off++; return true }
                if ((len and 0xC0) == 0xC0) { off += 2; return true }
                off += 1 + len
            }
            return false
        }
        repeat(qd) {
            if (!skipName() || off + 4 > data.size) return null
            off += 4
        }
        if (!skipName() || off + 10 > data.size) return null
        val type = u16(data, off)
        val rdLen = u16(data, off + 8)
        off += 10
        if (type != TYPE_A || rdLen != 4 || off + 4 > data.size) return null
        return "${data[off].toInt() and 0xFF}.${data[off + 1].toInt() and 0xFF}.${data[off + 2].toInt() and 0xFF}.${data[off + 3].toInt() and 0xFF}"
    }
}

/**
 * Tiny UDP DNS responder for LAN use (2.5.1):
 *  - names in [localNames] resolve to the phone's LAN IP (A records, 30 s TTL);
 *  - AAAA / other record types for local names return NOERROR / no answer (fast fallback to IPv4);
 *  - every other query is forwarded verbatim to [upstreams] (first that answers wins).
 * Pure JDK sockets so it runs on desktop JVM tests and Android API 26+.
 */
class LocalDnsServer(
    private val bindIp: String,
    val port: Int,
    private val localNames: List<String>,
    private val upstreams: List<String>,
    private val resolveIp: () -> String?
) {
    private val running = AtomicBoolean(false)
    @Volatile
    private var socket: DatagramSocket? = null
    @Volatile
    private var acceptThread: Thread? = null
    @Volatile
    private var pool: ExecutorService? = null

    private val queries = AtomicLong()
    private val hits = AtomicLong()
    private val forwarded = AtomicLong()
    private val failed = AtomicLong()

    @Volatile
    private var lastError: String = ""

    /** Actual bound port (useful when constructed with port 0). */
    @Volatile
    var boundPort: Int = port
        private set

    val names: List<String> get() = localNames

    fun stats(): DnsStatus = DnsStatus(
        enabled = true,
        running = running.get(),
        port = if (boundPort > 0) boundPort else port,
        upstream = upstreams.joinToString(", "),
        error = lastError,
        queries = queries.get(),
        hits = hits.get(),
        forwarded = forwarded.get(),
        failed = failed.get(),
        names = localNames,
        ip = resolveIp() ?: ""
    )

    /** Binds the UDP socket and starts the receive loop. Throws on bind failure. */
    fun start() {
        if (running.get()) return
        val s = DatagramSocket(null)
        s.reuseAddress = true
        s.bind(InetSocketAddress(bindIp, port))
        s.soTimeout = 600
        socket = s
        boundPort = s.localPort
        lastError = ""
        val p = Executors.newFixedThreadPool(4) { r ->
            Thread(r, "lanpage-dns-worker").apply { isDaemon = true }
        }
        pool = p
        running.set(true)
        val t = Thread({ receiveLoop(s, p) }, "lanpage-dns-udp")
        t.isDaemon = true
        acceptThread = t
        t.start()
    }

    fun stop() {
        running.set(false)
        try {
            socket?.close()
        } catch (_: Throwable) {
        }
        socket = null
        try {
            pool?.shutdownNow()
        } catch (_: Throwable) {
        }
        pool = null
        acceptThread = null
    }

    private fun receiveLoop(s: DatagramSocket, p: ExecutorService) {
        while (running.get()) {
            try {
                val buf = ByteArray(4096)
                val pkt = DatagramPacket(buf, buf.size)
                s.receive(pkt)
                if (pkt.length <= 0) continue
                val data = pkt.data.copyOf(pkt.length)
                val remote = pkt.socketAddress
                try {
                    p.execute { handle(s, data, remote) }
                } catch (_: Throwable) {
                }
            } catch (_: SocketTimeoutException) {
                // periodic wake-up to re-check the running flag
            } catch (_: Throwable) {
                if (!running.get()) break
            }
        }
    }

    private fun handle(s: DatagramSocket, data: ByteArray, remote: java.net.SocketAddress) {
        try {
            val q = DnsWire.parseQuery(data, data.size)
            if (q == null) {
                if (data.size >= 12) {
                    val err = DnsWire.buildError(data, data.size, DnsWire.RCODE_FORMERR)
                    reply(s, err, remote)
                }
                return
            }
            queries.incrementAndGet()
            if (DnsRules.matchesLocal(q.name, localNames)) {
                when {
                    q.qClass != DnsWire.CLASS_IN -> {
                        hits.incrementAndGet()
                        reply(s, DnsWire.buildAnswer(data, q, null), remote)
                    }
                    q.qType == DnsWire.TYPE_A || q.qType == DnsWire.TYPE_ANY -> {
                        val ip = DnsRules.ipv4Bytes(resolveIp())
                        if (ip == null) {
                            failed.incrementAndGet()
                            reply(s, DnsWire.buildAnswer(data, q, null, rcode = DnsWire.RCODE_SERVFAIL), remote)
                        } else {
                            hits.incrementAndGet()
                            reply(s, DnsWire.buildAnswer(data, q, ip), remote)
                        }
                    }
                    q.qType == DnsWire.TYPE_AAAA -> {
                        hits.incrementAndGet()
                        reply(s, DnsWire.buildAnswer(data, q, null), remote)
                    }
                    else -> {
                        hits.incrementAndGet()
                        reply(s, DnsWire.buildAnswer(data, q, null), remote)
                    }
                }
                return
            }
            val upstreamAnswer = forward(data)
            if (upstreamAnswer != null) {
                forwarded.incrementAndGet()
                reply(s, upstreamAnswer, remote)
            } else {
                failed.incrementAndGet()
                reply(s, DnsWire.buildAnswer(data, q, null, rcode = DnsWire.RCODE_SERVFAIL), remote)
            }
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
            failed.incrementAndGet()
        }
    }

    private fun reply(s: DatagramSocket, payload: ByteArray, remote: java.net.SocketAddress) {
        try {
            s.send(DatagramPacket(payload, payload.size, remote))
        } catch (_: Throwable) {
        }
    }

    private fun forward(query: ByteArray): ByteArray? {
        for (entry in upstreams) {
            val (host, upPort) = DnsRules.upstreamHostPort(entry)
            try {
                DatagramSocket().use { up ->
                    up.soTimeout = 1800
                    up.connect(InetSocketAddress(InetAddress.getByName(host), upPort))
                    up.send(DatagramPacket(query, query.size))
                    val rb = ByteArray(4096)
                    val rp = DatagramPacket(rb, rb.size)
                    up.receive(rp)
                    if (rp.length >= 12) return rb.copyOf(rp.length)
                }
            } catch (_: Throwable) {
                // try the next upstream
            }
        }
        return null
    }
}