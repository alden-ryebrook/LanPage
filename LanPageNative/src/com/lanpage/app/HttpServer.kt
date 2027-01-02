package com.lanpage.app

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.Channels
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Read-only static HTTP/HTTPS server (2.3.0):
 *  - portal, multi-site mounts (/<slug>/...) backed by [SiteContent] (imported copy or SAF in-place),
 *  - per-site policies (enable, maintenance, password, redirect, allow-list, hourly limit, custom 404/headers/cache),
 *  - global visitor allow-list / IP block list / temporary tickets / rate limits,
 *  - local HTTPS with an app-generated root CA ([TlsIdentity]) + /ca.crt + /trust guide,
 *  - local JSON record API for pages (/api/store/<slug>/<collection>),
 *  - analytics + request log + admin audit log persisted through [LocalStore],
 *  - web admin panel at /admin/ with cookie login and JSON API.
 *
 * Pure JVM/Kotlin so the same code runs on Android and in desktop tests.
 */
class HttpServer(
    private val adminAssets: AdminAssets? = null,
    private val admin: AdminBackend? = null,
    private val portalTitle: String = DEFAULT_PORTAL_TITLE,
    private val store: LocalStore? = null,
    private val tls: TlsIdentity? = null
) {
    @Volatile
    var mounts: List<SiteMount> = emptyList()

    @Volatile
    private var running = false
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var pool: ExecutorService? = null
    private var flusher: ScheduledExecutorService? = null
    private val startedAtMs: Long = System.currentTimeMillis()
    private val activeConns = AtomicInteger(0)
    private val totalConns = AtomicLong(0L)
    private val sentBytesTotal = AtomicLong(0L)
    private val keepAliveReused = AtomicLong(0L)
    private val gzipSavedTotal = AtomicLong(0L)
    private val connPerIp = ConcurrentHashMap<String, AtomicInteger>()
    private val autoBans = ConcurrentHashMap<String, AutoBanInfoState>()
    private val banHits = HashMap<String, ArrayDeque<Long>>()
    private val siteTotalHits = HashMap<String, Long>()
    private val siteDayBytes = HashMap<String, Long>()
    private var lastLogTrimAt = 0L
    /** 3.6.0: adaptive large-file download queue (per server instance). */
    private val downloadQueue = DownloadQueue()
    // ---- 2.5.0 runtime state ----
    private var startupCostMs = 0L
    private val manualBans = ConcurrentHashMap<String, AutoBanInfoState>()
    private val ipDayHits = HashMap<String, Long>()
    private val runtimeSamples = ArrayDeque<SamplePoint>()
    private val reqMinute = ArrayDeque<Long>()
    private val sessionMeta = ConcurrentHashMap<String, SessionMeta>()
    private val ipLastSeen = ConcurrentHashMap<String, Long>()
    private val searchIndexCache = ConcurrentHashMap<String, SearchIndex>()
    private val dirSummaryCache = ConcurrentHashMap<String, Pair<Long, Map<String, DirSummary>>>()
    /** 2.5.0: file-count / total-bytes / newest-mtime seen for each site at the last refresh, used for change notes. */
    private val siteFileSnapshots = ConcurrentHashMap<String, Triple<Int, Long, Long>>()
    private var lastBackupDate = ""
    private val totpStore: TotpStore? = if (store != null) TotpStore(File(store.rootDir, "totp.conf")) else null
    @Volatile private var cachedGlobalHeadersRaw: String = ""
    @Volatile private var cachedGlobalHeaders: List<HeaderPair> = emptyList()

    private class SessionMeta(val created: Long, var lastSeen: Long, val ip: String, val ua: String, var lastPath: String)
    private class SearchDoc(val path: String, val title: String, val text: String, val mtime: Long)
    private class SearchIndex(val sig: String, val docs: List<SearchDoc>)

    private class AutoBanInfoState(val until: Long, val reason: String, val hits: Int)

    /** Bounded LRU cache for small static files (key -> bytes). Guarded by cacheLock. */
    private val cacheLock = Any()
    private val smallCache = object : LinkedHashMap<String, ByteArray>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean = size > 400
    }
    private var smallCacheBytes = 0L

    private class LogMeta(var site: String, var kind: String)

    /** Counts body bytes and remembers the response status code (set by writeHeaders). */
    private class TrackOutputStream(out: OutputStream, private val counter: java.util.concurrent.atomic.AtomicLong) : FilterOutputStream(out) {
        @Volatile var statusCode: Int = 0
        @Volatile var bodyBytes: Long = 0L
        @Volatile var keepAlive: Boolean = false
        @Volatile var clientKeepAlive: Boolean = true
        @Volatile var acceptGzip: Boolean = false
        @Volatile var ifNoneMatch: String? = null
        @Volatile var ifModifiedSince: Long = -1L
        @Volatile var forceClose: Boolean = false
        @Volatile var bytesPerSec: Int = 0
        @Volatile var live: LiveMonitor.Request? = null
        private var nextSlotNanos: Long = 0L
        private var bodyStarted = false

        /** 2.5.0: paces body writes so one connection never exceeds [bytesPerSec] (0 = unlimited). */
        private fun pace(len: Int) {
            val rate = bytesPerSec
            if (rate <= 0 || len <= 0 || !bodyStarted) return
            val now = System.nanoTime()
            val cost = (len.toLong() * 1_000_000_000L) / rate.toLong()
            val start = if (nextSlotNanos < now) now else nextSlotNanos
            nextSlotNanos = start + cost
            val waitNanos = start - now
            if (waitNanos >= 1_000_000L) {
                try {
                    Thread.sleep(waitNanos / 1_000_000L, (waitNanos % 1_000_000L).toInt())
                } catch (_: Throwable) {
                }
            }
        }

        fun reset() {
            live = null
            bytesPerSec = 0
            nextSlotNanos = 0L
            statusCode = 0
            bodyBytes = 0L
            bodyStarted = false
            keepAlive = false
            clientKeepAlive = true
            acceptGzip = false
            ifNoneMatch = null
            ifModifiedSince = -1L
            forceClose = false
        }

        fun beginBody(code: Int) {
            statusCode = code
            bodyStarted = true
            live?.status = code
        }

        override fun write(b: Int) {
            if (bodyStarted) {
                bodyBytes += 1
                counter.addAndGet(1L)
                live?.onWrite(bodyBytes, statusCode)
                pace(1)
            }
            out.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (bodyStarted && len > 0) {
                bodyBytes += len
                counter.addAndGet(len.toLong())
                live?.onWrite(bodyBytes, statusCode)
                pace(len)
            }
            out.write(b, off, len)
        }
    }

    private val secureRandom = SecureRandom()
    private val adminLock = Any()
    private val rateLock = Any()
    /** 3.1.0: 实时请求监视（内存中保留进行中 + 最近完成的请求，供后台自适应轮询）。 */
    private val liveMonitor = LiveMonitor()
    /** 3.2.0: 应用层防火墙（限速 / 连接洪水 / 扫描拦截 / 临时封禁）。 */
    private val firewall = Firewall()
    /** 3.2.0: Ping 工具日志 + 入站 ping 监听；3.8.0 增加“阻止其他设备 Ping 本机”。 */
    private val pingCenter = PingCenter(store?.rootDir)
    private val sessions = HashMap<String, Long>()
    /** 3.0.0 NAS sessions: token -> session (12h idle expiry). */
    private val nasSessions = HashMap<String, NasSession>()
    private class NasSession(val user: String, val role: String, var lastSeen: Long, val ip: String)
    /** 2.9.0: token -> role / username for multi-account admin sessions. */
    private val sessionRoles = HashMap<String, String>()
    private val sessionUsers = HashMap<String, String>()
    private val loginStates = HashMap<String, LoginState>()
    /** "slug|token" -> expiry millis, for site password cookies. */
    private val siteUnlockTokens = HashMap<String, Long>()
    /** 3.9.0: "slug|token" -> 提取码会话（只允许访问对应目标文件/文件夹）。 */
    private val siteExtractTokens = HashMap<String, ExtractSession>()

    private data class ExtractSession(val expiresAt: Long, val target: String)

    /** 3.10.0: "slug|uuid" -> 当前页面会话（只允许打开一次；刷新/离开后失效）。 */
    private val formSessions = HashMap<String, FormSession>()

    private class FormSession(val nonce: String, val createdAt: Long, var firstDocumentPending: Boolean)
    private val globalRateHits = HashMap<String, ArrayDeque<Long>>()
    private val siteHourHits = HashMap<String, ArrayDeque<Long>>()
    private val storeWriteHits = HashMap<String, ArrayDeque<Long>>()

    private class LoginState {
        var fails: Int = 0
        var lockedUntil: Long = 0L
    }

    private data class LoginResult(
        val token: String?,
        val error: String?,
        val rateLimited: Boolean,
        val user: String = "",
        val role: String = AccountRoles.ADMIN
    )

    fun updateMounts(newMounts: List<SiteMount>) {
        mounts = ArrayList(newMounts)
        clearSmallCache()
        // First sighting of a site seeds its snapshot; later refreshes compare against it.
        for (m in newMounts) {
            if (!siteFileSnapshots.containsKey(m.id)) {
                val snap = siteFileSnapshot(m)
                if (snap.first >= 0) siteFileSnapshots[m.id] = snap
            }
        }
    }

    /** Count / bytes / newest mtime of a mount's files, or (-1,-1,-1) when unavailable. */
    private fun siteFileSnapshot(m: SiteMount): Triple<Int, Long, Long> {
        val files = try {
            m.content.listFiles()
        } catch (_: Throwable) {
            return Triple(-1, -1L, -1L)
        }
        val regular = files.filter { !it.isDirectory }
        return Triple(regular.size, regular.sumOf { it.size }, regular.maxOfOrNull { it.lastModified } ?: 0L)
    }

    val boundPort: Int
        get() = try {
            serverSocket?.localPort ?: 0
        } catch (_: Throwable) {
            0
        }

    val isTls: Boolean get() = tls != null

    /** Last time any request line arrived (used by the idle auto-stop watcher, 2.4.0). */
    @Volatile var lastRequestAtMs: Long = System.currentTimeMillis()
        private set

    fun start(bindIp: String, port: Int, workerThreads: Int = 8) {
        val t0 = System.currentTimeMillis()
        val identity = tls
        val socket: ServerSocket = if (identity != null) {
            TlsSupport.createSslContext(identity).serverSocketFactory.createServerSocket() as ServerSocket
        } else {
            ServerSocket()
        }
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(InetAddress.getByName(bindIp), port), 256)
        serverSocket = socket
        running = true
        val executor = Executors.newFixedThreadPool(workerThreads.coerceIn(4, 32)) { runnable ->
            Thread(runnable, "lanpage-http-worker").apply { isDaemon = true }
        }
        pool = executor
        if (store != null) {
            val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "lanpage-flush").apply { isDaemon = true }
            }
            scheduler.scheduleWithFixedDelay({
                try {
                    store.flush()
                } catch (_: Throwable) {
                }
            }, 2L, 2L, TimeUnit.SECONDS)
            // 2.5.0: runtime sampling (every 30 s) + scheduled local backup check (every 30 s)
            scheduler.scheduleWithFixedDelay({
                try {
                    sampleRuntime()
                } catch (_: Throwable) {
                }
                try {
                    maybeAutoBackup()
                } catch (_: Throwable) {
                }
            }, 30L, 30L, TimeUnit.SECONDS)
            flusher = scheduler
        }
        acceptThread = Thread({ acceptLoop(socket, executor) }, "lanpage-http-accept").apply {
            isDaemon = true
            start()
        }
        try {
            // 只在实际提供服务的 HTTP 实例上启动一次入站 ICMP 监听（HTTPS 实例跳过）。
            if (tls == null) {
                pingCenter.startInboundMonitor()
                // 3.8.0：首次启动默认开启“阻止其他设备 Ping 本机”（写入 Windows 防火墙规则；已授权过则不会重复弹窗）。
                try { pingCenter.ensurePingBlockOnStart() } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {
        }
        startupCostMs = (System.currentTimeMillis() - t0).coerceAtLeast(0L)
    }

    /** 2.5.0: records one runtime sample (keeps the last 60 = ~30 minutes). */
    private fun sampleRuntime() {
        val now = System.currentTimeMillis()
        var req = 0
        synchronized(rateLock) {
            while (reqMinute.isNotEmpty() && now - reqMinute.first() > 60_000L) reqMinute.removeFirst()
            req = reqMinute.size
            runtimeSamples.addLast(SamplePoint(now, activeConns.get(), req, sentBytesTotal.get()))
            while (runtimeSamples.size > 60) runtimeSamples.removeFirst()
        }
    }

    /** 2.5.0: writes a JSON snapshot of local config/data into filesDir/backups/ when the daily time matches. */
    private fun maybeAutoBackup() {
        val st = store ?: return
        if (admin?.backupEnabled() != true) return
        val time = admin?.backupTime()?.trim().orEmpty()
        if (time.length != 5) return
        val now = System.currentTimeMillis()
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
        val hhmm = SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(now))
        val today = fmt.format(Date(now))
        if (hhmm != time || lastBackupDate == today) return
        lastBackupDate = today
        try {
            createBackup(st, "auto-$today", admin?.backupKeep() ?: 7)
        } catch (_: Throwable) {
        }
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Throwable) {
        }
        serverSocket = null
        try {
            pool?.shutdownNow()
        } catch (_: Throwable) {
        }
        pool = null
        try {
            flusher?.shutdownNow()
        } catch (_: Throwable) {
        }
        flusher = null
        try {
            acceptThread?.interrupt()
        } catch (_: Throwable) {
        }
        acceptThread = null
        try {
            pingCenter.stopInboundMonitor()
        } catch (_: Throwable) {
        }
        try {
            store?.flush()
        } catch (_: Throwable) {
        }
    }

    /** Invalidates every logged-in admin browser session. */
    fun clearAdminSessions() {
        synchronized(adminLock) {
            sessions.clear()
            sessionMeta.clear()
            sessionRoles.clear()
            sessionUsers.clear()
        }
    }

    private fun registerSession(token: String, ip: String, ua: String = "", user: String = "", role: String = AccountRoles.ADMIN) {
        val now = System.currentTimeMillis()
        sessionMeta[token] = SessionMeta(now, now, ip, ua.take(120), "/admin/")
        synchronized(adminLock) {
            sessionRoles[token] = if (AccountRoles.valid(role)) role else AccountRoles.ADMIN
            sessionUsers[token] = user.ifEmpty { admin?.credentials()?.user ?: "admin" }
        }
        // Drop metadata of sessions that no longer exist.
        if (sessionMeta.size > 50) sessionMeta.keys.removeAll { !sessions.containsKey(it) }
    }

    /** 2.9.0: current session's username / role (falls back to primary admin). */
    private fun sessionUserOf(token: String?): String =
        token?.let { synchronized(adminLock) { sessionUsers[it] } } ?: (admin?.credentials()?.user ?: "admin")

    private fun sessionRoleOf(token: String?): String =
        token?.let { synchronized(adminLock) { sessionRoles[it] } } ?: AccountRoles.ADMIN

    private fun sessionIdOf(token: String): String = token.take(8)

    private fun findSessionByShortId(shortId: String): String? {
        if (shortId.length < 6) return null
        val matches = synchronized(adminLock) { sessions.keys.filter { it.startsWith(shortId) } }
        return if (matches.size == 1) matches[0] else null
    }

    private fun acceptLoop(socket: ServerSocket, executor: ExecutorService) {
        while (running) {
            val client: Socket = try {
                socket.accept()
            } catch (_: Throwable) {
                if (!running || socket.isClosed) break
                continue
            }
            try {
                executor.execute { handleClient(client) }
            } catch (_: Throwable) {
                try {
                    client.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    // ---------------------------------------------------------------------
    // Request parsing & routing
    // ---------------------------------------------------------------------

    private fun handleClient(socket: Socket) {
        try {
            socket.tcpNoDelay = true
        } catch (_: Throwable) {
        }
        val ipKey = try {
            normalizeIp(socket.inetAddress?.hostAddress ?: "unknown")
        } catch (_: Throwable) {
            "unknown"
        }
        var perIp: AtomicInteger? = null
        // ---- 3.2.0 防火墙：全站并发连接上限 / 单 IP 新建连接频率 / 临时封禁 ----
        val fwCfg = admin?.firewallConfig() ?: FirewallConfig()
        if (!isLoopbackIp(ipKey)) {
            val dec = firewall.checkConnection(ipKey, System.currentTimeMillis(), activeConns.get(), fwCfg)
            if (dec.blocked) {
                try {
                    val body = ("请求已被防火墙拦截：${dec.reason}").toByteArray(Charsets.UTF_8)
                    val statusText = when (dec.status) {
                        503 -> "503 Service Unavailable"
                        403 -> "403 Forbidden"
                        else -> "429 Too Many Requests"
                    }
                    val raw = socket.getOutputStream()
                    val head = "HTTP/1.1 $statusText\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${body.size}\r\nRetry-After: ${dec.retryAfterSec.coerceAtLeast(1)}\r\nConnection: close\r\n\r\n"
                    raw.write(head.toByteArray(Charsets.US_ASCII))
                    raw.write(body)
                    raw.flush()
                } catch (_: Throwable) {
                }
                try { socket.close() } catch (_: Throwable) {}
                return
            }
        }
        val limit = admin?.maxConnPerIp() ?: 0
        if (limit > 0 && !isLoopbackIp(ipKey)) {
            perIp = connPerIp.computeIfAbsent(ipKey) { AtomicInteger(0) }
            if (perIp.incrementAndGet() > limit) {
                perIp.decrementAndGet()
                try {
                    val raw = socket.getOutputStream()
                    raw.write("HTTP/1.1 429 Too Many Requests\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: 36\r\nRetry-After: 5\r\nConnection: close\r\n\r\n同时连接数过多，请稍后再试。".toByteArray(Charsets.UTF_8))
                    raw.flush()
                } catch (_: Throwable) {
                }
                try { socket.close() } catch (_: Throwable) {}
                return
            }
        }
        totalConns.incrementAndGet()
        activeConns.incrementAndGet()
        try {
            socket.use { client ->
                client.soTimeout = KEEPALIVE_TIMEOUT_MS
                val input = BufferedInputStream(client.getInputStream(), 16384)
                val output = TrackOutputStream(BufferedOutputStream(client.getOutputStream(), 32768), sentBytesTotal)
                var served = 0
                while (running && served < MAX_KEEPALIVE_REQUESTS) {
                    val requestLine = try {
                        readLine(input, 8192)
                    } catch (_: Throwable) {
                        null
                    }
                    if (requestLine.isNullOrEmpty()) break
                    lastRequestAtMs = System.currentTimeMillis()
                    output.reset()
                    handleOneRequest(client, input, output, requestLine)
                    served++
                    if (!output.keepAlive) break
                    if (served >= 1) keepAliveReused.incrementAndGet()
                }
            }
        } catch (_: Throwable) {
        } finally {
            activeConns.decrementAndGet()
            perIp?.decrementAndGet()
            if (connPerIp.size > 2048) {
                val it = connPerIp.entries.iterator()
                while (it.hasNext()) {
                    val e = it.next()
                    if (e.value.get() <= 0) it.remove()
                }
            }
        }
    }

    private fun handleOneRequest(client: Socket, input: BufferedInputStream, output: TrackOutputStream, requestLine: String) {
        var tracking: TrackOutputStream? = null
        var logMethod = ""
        var logPath = ""
        var logUa = ""
        var logIp = ""
        var logMeta: LogMeta? = null
        var liveReq: LiveMonitor.Request? = null
        try {
            run {
                val rangeHeader0: String? = null
                var rangeHeader: String? = rangeHeader0
                var cookieHeader: String? = null
                var contentLength = -1L
                var headerBytes = 0
                var headerTooLarge = false
                var ua = ""
                var hostHeader = ""
                var refererHeader = ""
                var connectionHeader = ""
                var acceptEncoding = ""
                var acceptHeader = ""
                var secFetchDest = ""
                var secFetchMode = ""
                var ifNoneMatchHeader: String? = null
                var ifModifiedSinceHeader: String? = null
                while (true) {
                    val line = readLine(input, 16384) ?: break
                    if (line.isEmpty()) break
                    headerBytes += line.length
                    if (headerBytes > MAX_HEADER_BYTES) {
                        headerTooLarge = true
                        break
                    }
                    val colon = line.indexOf(':')
                    if (colon <= 0) continue
                    val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                    val value = line.substring(colon + 1).trim()
                    when (name) {
                        "range" -> rangeHeader = value
                        "cookie" -> cookieHeader = if (cookieHeader == null) value else "$cookieHeader; $value"
                        "content-length" -> contentLength = value.toLongOrNull() ?: -1L
                        "user-agent" -> ua = value.take(180)
                        "host" -> hostHeader = value.take(180)
                        "referer" -> refererHeader = value.take(300)
                        "connection" -> connectionHeader = value.lowercase(Locale.ROOT)
                        "accept-encoding" -> acceptEncoding = value.lowercase(Locale.ROOT)
                        "accept" -> acceptHeader = value.take(200)
                        "sec-fetch-dest" -> secFetchDest = value.lowercase(Locale.ROOT)
                        "sec-fetch-mode" -> secFetchMode = value.lowercase(Locale.ROOT)
                        "if-none-match" -> ifNoneMatchHeader = value.take(200)
                        "if-modified-since" -> ifModifiedSinceHeader = value.take(80)
                    }
                }
                logUa = ua
                if (headerTooLarge) {
                    sendError(output, 431, "Request Header Fields Too Large", false)
                    return
                }

                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    sendError(output, 400, "Bad Request", false)
                    return
                }
                val httpVersion = parts.getOrNull(2)?.uppercase(Locale.ROOT) ?: "HTTP/1.1"
                output.clientKeepAlive = (httpVersion != "HTTP/1.0") && !connectionHeader.contains("close")
                output.acceptGzip = acceptEncoding.contains("gzip")
                output.ifNoneMatch = ifNoneMatchHeader
                output.ifModifiedSince = parseHttpDateMs(ifModifiedSinceHeader)
                val method = parts[0].uppercase(Locale.ROOT)
                val target = parts[1]
                logMethod = method

                if (method == "OPTIONS") {
                    writeHeaders(
                        output, "204 No Content",
                        listOf("Allow: GET, HEAD, POST, OPTIONS", "Content-Length: 0", "Connection: close")
                    )
                    return
                }
                if (method != "GET" && method != "HEAD" && method != "POST") {
                    val bytes = errorBody(405, "Method Not Allowed")
                    // 2.5.0 strictMethods: unusual verbs (PROPFIND / TRACE / PUT / DELETE ...) are logged as
                    // blocked requests and therefore count toward automatic banning / analytics.
                    if (admin?.strictMethods() == true) {
                        logMethod = method.take(16)
                        logPath = parts[1].take(240)
                        logMeta = LogMeta("", "blocked")
                        tracking = output
                    }
                    writeSimple(
                        output, "405 Method Not Allowed", bytes, "text/html; charset=utf-8",
                        listOf("Allow: GET, HEAD, POST, OPTIONS"), false
                    )
                    return
                }

                // ---- 2.9.0: /speedtest/upload raw bandwidth upload (no disk writes) ----
                if (method == "POST" && (target == "/speedtest/upload" || target.startsWith("/speedtest/upload?"))) {
                    logMeta = null
                    if (admin?.speedtestEnabled() != true) {
                        disableKeepAlive(output)
                        writeJson(output, 404, errorJson("Not Found"), emptyList(), false)
                        return
                    }
                    if (contentLength < 0L || contentLength > MAX_SPEED_UPLOAD) {
                        disableKeepAlive(output)
                        writeJson(output, 413, errorJson("上传测速数据需为 1 B–256 MB"), emptyList(), false)
                        return
                    }
                    val startNs = System.nanoTime()
                    val buffer = ByteArray(64 * 1024)
                    var left = contentLength
                    var readTotal = 0L
                    if (left > 0L) {
                        while (left > 0L) {
                            val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                            if (n < 0) break
                            left -= n
                            readTotal += n
                        }
                    }
                    if (left > 0L) {
                        disableKeepAlive(output)
                        writeJson(output, 400, errorJson("上传数据不完整"), emptyList(), false)
                        return
                    }
                    val ms = (System.nanoTime() - startNs) / 1_000_000.0
                    val mbps = if (ms > 0.001) (readTotal * 8.0 / 1_000_000.0) / (ms / 1000.0) else 0.0
                    val allowed = output as? TrackOutputStream
                    if (allowed != null) allowed.clientKeepAlive = false
                    writeJson(
                        output, 200,
                        String.format(Locale.ROOT, "{\"ok\":true,\"bytes\":%d,\"ms\":%.2f,\"mbps\":%.3f}", readTotal, ms, mbps),
                        listOf("Cache-Control: no-store", "Connection: close"), false
                    )
                    return
                }

                // ---- 3.0.0: NAS raw file upload (streamed to disk, no 64KB body limit) ----
                if (method == "POST" && (target == "/nas/api/upload" || target.startsWith("/nas/api/upload?"))) {
                    handleNasUploadRaw(client, input, output, target, contentLength, cookieHeader)
                    return
                }

                var postBody: ByteArray? = null
                if (method == "POST") {
                    if (contentLength > MAX_ADMIN_BODY) {
                        writeSimple(
                            output, "413 Payload Too Large", errorBody(413, "Payload Too Large"),
                            "text/html; charset=utf-8", emptyList(), false
                        )
                        return
                    }
                    val length = if (contentLength > 0L) contentLength.toInt() else 0
                    val buffer = ByteArray(length)
                    var offset = 0
                    while (offset < length) {
                        val read = input.read(buffer, offset, length - offset)
                        if (read < 0) break
                        offset += read
                    }
                    if (offset != length) {
                        sendError(output, 400, "Bad Request", false)
                        return
                    }
                    postBody = buffer
                }

                val head = method == "HEAD"
                if (!target.startsWith("/")) {
                    sendError(output, 400, "Bad Request", head)
                    return
                }
                val queryIdx = target.indexOf('?')
                val rawPath = if (queryIdx >= 0) target.substring(0, queryIdx) else target
                val rawQuery = if (queryIdx >= 0) target.substring(queryIdx + 1) else ""
                val decodedRaw = percentDecode(rawPath)
                if (decodedRaw == null || decodedRaw.contains('\u0000') || decodedRaw.contains('\\')) {
                    sendError(output, 400, "Bad Request", head)
                    return
                }
                var decoded: String = decodedRaw
                val trailingSlash = decoded.endsWith("/")
                val clientIp = try {
                    client.inetAddress?.hostAddress ?: "unknown"
                } catch (_: Throwable) {
                    "unknown"
                }
                val ip = normalizeIp(clientIp)
                val localIp = try {
                    normalizeIp(client.localAddress?.hostAddress ?: "")
                } catch (_: Throwable) {
                    ""
                }
                logIp = ip
                tracking = output
                logPath = decoded.take(240)
                if (!decoded.startsWith("/admin/api/live")) {
                    liveReq = liveMonitor.begin(ip, method, decoded, hostHeader, ua)
                    output.live = liveReq
                }
                val queryParams = parseQuery(rawQuery)
                val loopback0 = isLoopbackIp(ip)
                // ---- 3.2.0 防火墙：单 IP 请求频率 / 恶意扫描 / 临时封禁 ----
                if (!loopback0) {
                    val fwDec = firewall.checkRequest(ip, decoded, method, ua, System.currentTimeMillis(), admin?.firewallConfig() ?: FirewallConfig())
                    if (fwDec.blocked) {
                        logMeta = LogMeta(decoded.removePrefix("/").substringBefore('/').take(32), "blocked")
                        val statusLine = if (fwDec.status == 429) "429 Too Many Requests" else "403 Forbidden"
                        val code = if (fwDec.status == 429) "429" else "403"
                        sendNotice(
                            output, statusLine, code, "请求已被防火墙拦截",
                            "你的 IP 地址：$ip\n${fwDec.reason}\n如有疑问请联系管理员。",
                            head, blocked = true, extraHeaders = if (fwDec.retryAfterSec > 0) listOf("Retry-After: ${fwDec.retryAfterSec}") else emptyList()
                        )
                        return
                    }
                }
                ipLastSeen[ip] = System.currentTimeMillis()
                if (ipLastSeen.size > 2000) {
                    val cut = System.currentTimeMillis() - 120_000L
                    ipLastSeen.entries.removeAll { it.value < cut }
                }
                // 2.5.0: single-connection bandwidth limit (KB/s), 0 = unlimited
                val bw = admin?.bandwidthKbps() ?: 0
                if (bw > 0) output.bytesPerSec = bw.coerceIn(1, 1000000) * 1024

                // ---- 2.5.0 UA blocklist (loopback exempt) ----
                val uaRaw = admin?.uaBlocklist().orEmpty()
                if (uaRaw.isNotBlank() && !loopback0) {
                    val uaLower = ua.lowercase(Locale.ROOT)
                    val blockedUa = uaRaw.split(',', '，', ';', '；', '\n').map { it.trim().lowercase(Locale.ROOT) }.firstOrNull { it.isNotEmpty() && uaLower.contains(it) }
                    if (blockedUa != null) {
                        logMeta = LogMeta("", "blocked")
                        sendNotice(
                            output, "403 Forbidden", "403", "当前客户端被禁止访问",
                            "你的 IP 地址：$ip\n这个站点不接受当前浏览器 / 客户端（User-Agent 命中黑名单关键字：$blockedUa）。如有疑问请联系管理员。",
                            head, blocked = true
                        )
                        return
                    }
                }
                // ---- 2.5.0 admin panel IP allow-list (loopback always allowed) ----
                if ((decoded == "/admin" || decoded.startsWith("/admin/")) && !loopback0) {
                    val allowRaw = admin?.adminAllowlist().orEmpty()
                    val tokens = allowRaw.split(',', '，', ';', '；', ' ', '\t').map { it.trim() }.filter { it.isNotEmpty() }
                    if (tokens.isNotEmpty() && tokens.none { Visitors.matches(it, ip) || it == ip }) {
                        sendNotice(
                            output, "403 Forbidden", "403", "管理后台仅允许白名单设备访问",
                            "你的 IP 地址：$ip\n当前后台访问白名单只允许：${tokens.joinToString("、")}。请在手机「轻页」App 的其他设置里调整或清空白名单。",
                            head, blocked = true
                        )
                        logMeta = null
                        return
                    }
                }
                // ---- 2.5.0 sensitive file guard (applies to every public path) ----
                if (admin?.sensitiveGuard() != false && isSensitivePath(decoded) && !decoded.startsWith("/admin/")) {
                    logMeta = LogMeta(decoded.removePrefix("/").substringBefore('/').take(32), "blocked")
                    sendError(output, 404, "Not Found", head)
                    return
                }

                // ---- HTTP -> HTTPS redirect (only /ca.crt and /trust are exempt) ----
                val redirectPort = admin?.httpsRedirectPort() ?: 0
                if (tls == null && redirectPort > 0 && decoded != "/ca.crt" && decoded != "/trust" && decoded != "/trust/" && decoded != "/healthz" && !decoded.startsWith("/speedtest")) {
                    val host = hostOnly(hostHeader)
                    val location = "https://${if (host.isEmpty()) "127.0.0.1" else host}:$redirectPort$rawPath" +
                        (if (rawQuery.isEmpty()) "" else "?$rawQuery")
                    redirect(output, location, "301 Moved Permanently")
                    logMeta = null
                    return
                }

                // ---- Public root certificate download (no login, never logged) ----
                if (decoded == "/ca.crt") {
                    if (method == "POST") {
                        sendError(output, 405, "Method Not Allowed", false, listOf("Allow: GET, HEAD"))
                        logMeta = null
                        return
                    }
                    val pem = admin?.caCertPem().orEmpty()
                    if (pem.isBlank()) {
                        sendError(output, 404, "尚未生成 HTTPS 根证书", head)
                    } else {
                        writeSimple(
                            output, "200 OK", pem.toByteArray(Charsets.UTF_8), "application/x-x509-ca-cert",
                            listOf(
                                "Content-Disposition: attachment; filename=\"lanpage-ca.crt\"",
                                "X-Content-Type-Options: nosniff"
                            ),
                            head, cacheControl = "no-store"
                        )
                    }
                    logMeta = null
                    return
                }

                // ---- Public TLS trust guide ----
                if (decoded == "/trust" || decoded == "/trust/") {
                    if (method == "POST") {
                        sendError(output, 405, "Method Not Allowed", false, listOf("Allow: GET, HEAD"))
                        logMeta = null
                        return
                    }
                    val meta = LogMeta("", "portal")
                    logMeta = meta
                    val backend = admin
                    if (backend == null) {
                        sendError(output, 404, "Not Found", head)
                        return
                    }
                    val port = backend.httpsPort().takeIf { it > 0 } ?: DEFAULT_HTTPS_PORT
                    val host = hostOnly(hostHeader).ifEmpty { "127.0.0.1" }
                    val httpsUrl = "https://$host:$port/"
                    val html = WebPages.trustPage(
                        "http://$host:${boundPortOr(8080)}/", httpsUrl, port,
                        backend.tlsInfo(), backend.httpsActive(), portalTheme()
                    )
                    writeSimple(
                        output, "200 OK", html.toByteArray(Charsets.UTF_8), "text/html; charset=utf-8",
                        listOf("X-Content-Type-Options: nosniff"), head, cacheControl = "no-store"
                    )
                    return
                }

                // Admin panel & API (always reachable, never written to visitor logs)
                if (decoded == "/admin" || decoded == "/admin/" || decoded.startsWith("/admin/")) {
                    if (admin == null || adminAssets == null) {
                        sendError(output, 404, "Not Found", head)
                        return
                    }
                    if (decoded == "/admin") {
                        redirect(output, "/admin/")
                        return
                    }
                    val sub = decoded.removePrefix("/admin/")
                    handleAdmin(output, sub, method, head, postBody ?: ByteArray(0), cookieHeader, ip, queryParams)
                    return
                }

                // ---- 3.0.0: globally served inline viewer assets (used by directory listings) ----
                if (decoded == "/_lanpage/viewer.js" || decoded == "/_lanpage/viewer.css") {
                    logMeta = null
                    if (method == "POST") { sendError(output, 405, "Method Not Allowed", head, listOf("Allow: GET, HEAD")); return }
                    val isJs = decoded.endsWith(".js")
                    val body = (if (isJs) adminAssets?.viewerJs else adminAssets?.viewerCss).orEmpty()
                    if (body.isEmpty()) { sendError(output, 404, "Not Found", head); return }
                    writeSimple(
                        output, "200 OK", body.toByteArray(Charsets.UTF_8),
                        if (isJs) "application/javascript; charset=utf-8" else "text/css; charset=utf-8",
                        listOf("X-Content-Type-Options: nosniff"), head, cacheControl = "no-cache"
                    )
                    return
                }

                // ---- 3.0.0: NAS 模式（局域网文件服务器，需账号密码登录，仅限局域网） ----
                if (decoded == "/nas" || decoded == "/nas/" || decoded.startsWith("/nas/")) {
                    logMeta = null
                    if (admin?.nasEnabled() != true) {
                        sendError(output, 404, "Not Found", head)
                        return
                    }
                    if (!isLanClientIp(ip)) {
                        sendNotice(
                            output, "403 Forbidden", "403", "NAS 模式仅限局域网访问",
                            "你的 IP 地址：$ip 不是局域网地址。NAS 文件服务器只允许同一个 Wi-Fi / 局域网内的设备访问。", head
                        )
                        return
                    }
                    handleNas(output, decoded, method, head, postBody ?: ByteArray(0), cookieHeader, ip, queryParams, rangeHeader, contentLength)
                    return
                }

                // Everything below serves public content and is recorded locally.
                val meta = LogMeta("", "site")
                logMeta = meta
                val now = System.currentTimeMillis()
                val st = store
                val loopback = isLoopbackIp(ip)

                // ---- 2.4.0 automatic temporary ban for scanners / repeated 4xx from one IP ----
                if (!loopback) {
                    val ban = activeAutoBan(ip, now)
                    if (ban != null) {
                        meta.site = decoded.removePrefix("/").substringBefore('/').take(32)
                        meta.kind = "blocked"
                        val left = ((ban.until - now + 999) / 1000).coerceAtLeast(1)
                        sendNotice(
                            output, "403 Forbidden", "403", "已临时限制访问",
                            "你的 IP 地址：$ip\n短时间内错误请求过多（${ban.reason}），已临时限制访问，请约 $left 秒后再试。",
                            head, blocked = true, extraHeaders = listOf("Retry-After: $left")
                        )
                        return
                    }
                }

                // ---- /healthz public health check (JSON, can be disabled in settings) ----
                if (decoded == "/healthz" || decoded == "/healthz/") {
                    logMeta = null
                    if (admin?.healthzEnabled() == false) {
                        sendError(output, 404, "Not Found", head)
                        return
                    }
                    if (method == "POST") {
                        sendError(output, 405, "Method Not Allowed", false, listOf("Allow: GET, HEAD"))
                        return
                    }
                    val up = ((now - startedAtMs) / 1000L).coerceAtLeast(0L)
                    val json = "{\"ok\":true,\"name\":\"LanPage\",\"version\":${jstr(admin?.version() ?: "unknown")},\"uptimeSec\":$up,\"sites\":${mounts.size},\"activeConnections\":${activeConns.get()},\"sentBytes\":${sentBytesTotal.get()}}"
                    writeJson(output, 200, json, listOf("Cache-Control: no-store"), head)
                    return
                }

                // ---- /speedtest LAN bandwidth test (disabled by default) ----
                if (decoded == "/speedtest" || decoded == "/speedtest/" || decoded == "/speedtest/data") {
                    logMeta = null
                    if (admin?.speedtestEnabled() != true) {
                        sendError(output, 404, "Not Found", head)
                        return
                    }
                    if (method == "POST") {
                        sendError(output, 405, "Method Not Allowed", false, listOf("Allow: GET, HEAD"))
                        return
                    }
                    if (decoded == "/speedtest/data") {
                        val mb = (queryParams["mb"]?.trim()?.toIntOrNull() ?: 64).coerceIn(1, 512)
                        val total = mb.toLong() * 1024L * 1024L
                        val hdrs = ArrayList<String>()
                        hdrs.add("Content-Type: application/octet-stream")
                        hdrs.add("Content-Length: $total")
                        hdrs.add("Cache-Control: no-store")
                        hdrs.add("X-Content-Type-Options: nosniff")
                        disableKeepAlive(output)
                        writeHeaders(output, "200 OK", hdrs)
                        if (!head) {
                            val chunk = ByteArray(64 * 1024)
                            var left = total
                            while (left > 0L) {
                                val n = minOf(left, chunk.size.toLong()).toInt()
                                output.write(chunk, 0, n)
                                left -= n
                            }
                            output.flush()
                        }
                        return
                    }
                    val html = speedTestHtml()
                    writeSimple(
                        output, "200 OK", html.toByteArray(Charsets.UTF_8), "text/html; charset=utf-8",
                        listOf("X-Content-Type-Options: nosniff"), head, cacheControl = "no-store"
                    )
                    return
                }

                // ---- Temporary ticket links: /?ticket=<token> ----
                var ticketCookie: String? = null
                val ticketParam = queryParams["ticket"]?.trim()
                if (!ticketParam.isNullOrEmpty()) {
                    val tkBefore = st?.tickets?.snapshot()?.firstOrNull { it.token == ticketParam }
                    val ok = st != null && st.tickets.redeem(ticketParam, now, ip)
                    if (!ok) {
                        meta.site = decoded.removePrefix("/").substringBefore('/').take(32)
                        meta.kind = "blocked"
                        sendNotice(output, "403 Forbidden", "403", "通行券不可用", "这张临时通行券无效、已过期、已撤销或使用次数已用尽。请联系管理员重新生成。", head)
                        return
                    }
                    ticketCookie = ticketParam
                    val expiresAt = st?.tickets?.snapshot()?.firstOrNull { it.token == ticketParam }?.expiresAt ?: (now + 86_400_000L)
                    val maxAge = ((expiresAt - now) / 1000L).coerceIn(60L, 30L * 86_400L)
                    val newQuery = rawQuery.split('&').filter { pair ->
                        val key = pair.substringBefore('=')
                        parseQueryPart(key) != "ticket"
                    }.joinToString("&")
                    val boundSite = tkBefore?.site.orEmpty()
                    val location = if (boundSite.isNotEmpty()) "/$boundSite/" + (if (newQuery.isEmpty()) "" else "?$newQuery")
                        else rawPath + (if (newQuery.isEmpty()) "" else "?$newQuery")
                    writeHeaders(
                        output, "302 Found",
                        listOf(
                            "Location: $location",
                            "Set-Cookie: $TICKET_COOKIE=$ticketParam; Path=/; HttpOnly; SameSite=Lax; Max-Age=$maxAge",
                            "Content-Length: 0"
                        )
                    )
                    return
                }
                val cookieTicketToken = ticketCookie ?: cookieValue(cookieHeader, TICKET_COOKIE)
                val ticketObj = if (st != null && cookieTicketToken != null) st.tickets.cookieTicket(cookieTicketToken, now) else null
                val ticketOk: Boolean = ticketObj != null

                // ---- 2.5.0 global maintenance mode (loopback, allow-listed visitors and ticket holders are exempt) ----
                if (admin?.globalMaintenance() == true && !loopback0 && !ticketOk && st?.visitors?.matchName(ip) == null) {
                    logMeta = LogMeta("", "blocked")
                    val msg = admin?.globalMaintenanceMsg()?.takeIf { it.isNotBlank() }
                        ?: "站点管理员已开启维护模式，所有站点暂时停止访问，请稍后再来。"
                    sendNotice(output, "503 Service Unavailable", "503", "站点维护中", msg + "\n你的 IP 地址：$ip", head, mount = null, extraHeaders = listOf("Retry-After: 120"))
                    return
                }

                // ---- 2.5.0 per-IP daily request limit (exempt: loopback, rate-limit-exempt IPs) ----
                val dailyIpCap = admin?.dailyIpLimit() ?: 0
                if (dailyIpCap > 0 && !loopback0 && !isRateExempt(ip)) {
                    val dk = ip + "|" + SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date(now))
                    val over = synchronized(rateLock) {
                        val cur = ipDayHits[dk] ?: 0L
                        if (cur >= dailyIpCap) true else {
                            ipDayHits[dk] = cur + 1L
                            if (ipDayHits.size > 2000) ipDayHits.keys.removeAll { !it.endsWith(dk.substringAfter('|')) }
                            false
                        }
                    }
                    if (over) {
                        meta.kind = "ratelimit"
                        sendNotice(
                            output, "429 Too Many Requests", "429", "今日访问次数已用完",
                            "每个设备每天最多请求 $dailyIpCap 次，你的设备今天已达到上限（IP：$ip），请明天再试。",
                            head, extraHeaders = listOf("Retry-After: 3600")
                        )
                        return
                    }
                }

                // ---- IP block list (takes precedence over the allow-list; loopback exempt) ----
                if (!loopback && st != null) {
                    val blocked = st.blocks.match(ip)
                    if (blocked != null) {
                        meta.site = decoded.removePrefix("/").substringBefore('/').take(32)
                        meta.kind = "blocked"
                        sendNotice(
                            output, "403 Forbidden", "403", "这台设备已被禁止访问",
                            "你的 IP 地址：$ip\n该设备在管理后台的 IP 黑名单中（规则：${blocked.name} / ${blocked.pattern}）。如有疑问请联系管理员。",
                            head, blocked = true
                        )
                        return
                    }
                }

                // ---- Global visitor allow-list ----
                val mode = admin?.visitorMode() ?: VISITOR_MODE_OPEN
                if (mode == VISITOR_MODE_ALLOWLIST && !loopback && st?.visitors?.matchName(ip) == null && !ticketOk) {
                    meta.site = decoded.removePrefix("/").substringBefore('/').take(32)
                    meta.kind = "blocked"
                    sendNotice(
                        output, "403 Forbidden", "403", "这台设备暂时不在访问名单中",
                        "你的 IP 地址：$ip\n请让手机「轻页」的管理员登录管理后台 → 访问控制，把这个 IP 或所在网段（例如 192.168.1.*）加入访客名单，或生成一张临时通行券。",
                        head, blocked = true
                    )
                    return
                }

                // ---- Global per-IP rate limit (requests per minute) ----
                val globalLimit = admin?.globalRateLimit() ?: 0
                if (globalLimit > 0 && !isRateExempt(ip) && !allowRate(globalRateHits, ip, globalLimit, 60_000L, now)) {
                    meta.site = decoded.removePrefix("/").substringBefore('/').take(32)
                    meta.kind = "ratelimit"
                    val retry = retryAfter(globalRateHits, ip, 60_000L, now, 60)
                    sendNotice(
                        output, "429 Too Many Requests", "429", "访问太频繁了",
                        "每分钟最多 $globalLimit 次请求，请 $retry 秒后再试。",
                        head, extraHeaders = listOf("Retry-After: $retry")
                    )
                    return
                }

                // Local JSON record API for pages: /api/store/<slug>/<collection>
                if (decoded == "/api" || decoded.startsWith("/api/")) {
                    handleStoreApi(output, decoded, method, head, postBody ?: ByteArray(0), queryParams, meta, ip, cookieHeader, ticketOk, loopback, localIp, hostHeader)
                    return
                }

                // ---- 2.9.0: per-site custom domain routing (Host header -> site slug) ----
                val reqHost = hostOnly(hostHeader).lowercase(Locale.ROOT).trimEnd('.')
                val isSystemPath = decoded.startsWith("/admin") || decoded == "/healthz" || decoded == "/healthz/" ||
                    decoded.startsWith("/speedtest") || decoded == "/ca.crt" || decoded == "/trust" ||
                    decoded == "/trust/" || decoded.startsWith("/dl/") || decoded.startsWith("/api/") ||
                    decoded == "/favicon.ico"
                var domainRouted = false
                if (reqHost.isNotEmpty() && !reqHost.startsWith("[") &&
                    reqHost != "localhost" && reqHost != "127.0.0.1" && !isSystemPath) {
                    val domainMount = mounts.firstOrNull { m -> m.opts.domains.any { SiteOptionsRules.hostMatchesDomain(reqHost, it) } }
                    if (domainMount != null) {
                        decoded = if (decoded == "/" || decoded.isEmpty()) "/" + domainMount.slug + "/" else "/" + domainMount.slug + decoded
                        domainRouted = true
                    }
                }

                // ---- 3.8.0: per-site dedicated entry IP. Requests hitting the server on that local IP
                // are served from the bound site at the root path (no /slug/ suffix needed); /slug/ still works.
                if (!domainRouted && !isSystemPath && localIp.isNotEmpty()) {
                    val entryMount = mounts.firstOrNull { m ->
                        m.opts.entryIps.any { p -> Visitors.matches(p, localIp) || p == localIp }
                    }
                    if (entryMount != null) {
                        val entrySlug = entryMount.slug
                        val relPath = decoded.removePrefix("/")
                        val firstSeg = relPath.substringBefore('/').lowercase(Locale.ROOT)
                        val alreadySite = firstSeg == entrySlug || entryMount.opts.aliases.any { it.equals(firstSeg, ignoreCase = true) }
                        if (!alreadySite) {
                            decoded = "/" + entrySlug + (if (decoded == "/" || decoded.isEmpty()) "/" else decoded)
                        }
                    }
                }

                // Everything else is read-only static content, except the site unlock form POST.
                if (method == "POST") {
                    val unlockSlug = decoded.removePrefix("/").substringBefore('/')
                    val unlockRest = decoded.removePrefix("/").let { if (it.contains('/')) it.substringAfter('/').trimEnd('/') else "" }
                    val unlockMount = mounts.firstOrNull { it.slug == unlockSlug }
                    val passwordPost = unlockMount != null && unlockMount.opts.passwordSet && unlockRest == "_lanpage/unlock"
                    val extractPost = unlockMount != null && unlockMount.opts.extractActive && unlockRest == "_lanpage/extract"
                    val formClosePost = unlockRest.endsWith("_lanpage/form_close")
                    if (!passwordPost && !extractPost && !formClosePost) {
                        sendError(output, 405, "Method Not Allowed", false, listOf("Allow: GET, HEAD, OPTIONS"))
                        return
                    }
                }

                if (decoded == "/favicon.ico") {
                    writeHeaders(output, "204 No Content", listOf("Content-Length: 0", "Connection: close"))
                    logMeta = null
                    return
                }

                if (decoded == "/") {
                    meta.kind = "portal"
                    val portal = admin?.portalConfig()
                    if (portal != null && !portal.enabled) {
                        sendError(output, 403, "站点门户已关闭，请直接访问站点路径或打开 /admin/ 管理后台", head)
                        return
                    }
                    sendPortal(output, head)
                    return
                }

                // Clean "direct download" prefix: /dl/<slug>/<path> == <path>?download=1
                var downloadFlag = isDownloadQuery(queryParams)
                var routePath = decoded
                if (decoded.startsWith("/dl/")) {
                    downloadFlag = true
                    routePath = "/" + decoded.removePrefix("/dl/")
                }
                val noSlash = routePath.removePrefix("/")
                val first = noSlash.substringBefore('/')
                val hasSlashAfterFirst = noSlash.contains('/')
                var restRaw: String? = if (hasSlashAfterFirst) noSlash.substringAfter('/') else null
                val mountsSnapshot = mounts
                val mount = mountsSnapshot.firstOrNull { it.slug == first }
                if (mount == null) {
                    val aliasMount = mountsSnapshot.firstOrNull { m -> m.opts.aliases.any { it == first.lowercase(Locale.ROOT) } }
                    if (aliasMount != null) {
                        val dlPrefix = decoded.startsWith("/dl/")
                        val location = (if (dlPrefix) "/dl/" else "/") + aliasMount.slug + "/" +
                            (if (restRaw != null) percentEncodePath(restRaw) else "") +
                            (if (downloadFlag && !dlPrefix) "?download=1" else "")
                        redirect(output, location, "302 Found")
                        return
                    }
                    val alt = mountsSnapshot.firstOrNull { it.slug == first.lowercase(Locale.ROOT) }
                    if (alt != null) {
                        val dlPrefix = decoded.startsWith("/dl/")
                        val location = (if (dlPrefix) "/dl/" else "/") + alt.slug + "/" +
                            (if (restRaw != null) percentEncodePath(restRaw) else "") +
                            (if (downloadFlag && !dlPrefix) "?download=1" else "")
                        redirect(output, location)
                    } else {
                        meta.kind = "miss"
                        sendError(output, 404, "Not Found", head)
                    }
                    return
                }
                meta.site = mount.slug
                val opts = mount.opts

                // ---- 2.9.0: 每站点可绑定指定本机网卡 IP（按请求命中的本机地址过滤，本机回环访问始终放行） ----
                if (opts.bindIps.isNotEmpty() && !loopback) {
                    val boundOk = localIp.isNotEmpty() && opts.bindIps.any { Visitors.matches(it, localIp) || it == localIp }
                    if (!boundOk) {
                        meta.kind = "blocked"
                        sendNotice(
                            output, "403 Forbidden", "403", "该站点未绑定到当前 IP",
                            "站点「${mount.title}」仅允许通过指定网卡 IP 访问（${opts.bindIps.joinToString("、")}），当前访问命中的本机地址是 ${localIp.ifEmpty { "未知" }}。请换用对应 IP 的地址访问。",
                            head, mount = mount
                        )
                        return
                    }
                }

                // ---- 2.4.0: expiry / daily open window / total hits / daily traffic ----
                if (opts.expiresAt > 0L && now > opts.expiresAt) {
                    meta.kind = "blocked"
                    sendNotice(
                        output, "503 Service Unavailable", "503", "站点已到期",
                        "站点「${mount.title}」的共享期限已于 ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(opts.expiresAt))} 到期，现已自动关闭。", head, mount = mount
                    )
                    return
                }
                if (opts.openFrom.isNotEmpty() && opts.openTo.isNotEmpty()) {
                    val cal = java.util.Calendar.getInstance()
                    val mins = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
                    val from = opts.openFrom.substring(0, 2).toInt() * 60 + opts.openFrom.substring(3, 5).toInt()
                    val to = opts.openTo.substring(0, 2).toInt() * 60 + opts.openTo.substring(3, 5).toInt()
                    val open = if (from < to) (mins in from until to) else (mins >= from || mins < to)
                    if (!open) {
                        meta.kind = "blocked"
                        sendNotice(
                            output, "503 Service Unavailable", "503", "当前不在开放时间",
                            "站点「${mount.title}」每天仅在 ${opts.openFrom}–${opts.openTo} 开放，现在不在开放时段，请稍后再访问。", head, mount = mount
                        )
                        return
                    }
                }
                if (opts.totalLimit > 0L) {
                    val reached = synchronized(rateLock) {
                        val cur = siteTotalHits[mount.slug] ?: 0L
                        if (cur >= opts.totalLimit) true else { siteTotalHits[mount.slug] = cur + 1; false }
                    }
                    if (reached) {
                        meta.kind = "ratelimit"
                        sendNotice(
                            output, "429 Too Many Requests", "429", "该站点访问次数已用完",
                            "站点「${mount.title}」设置了总访问次数上限（${opts.totalLimit} 次），已达到上限。", head, mount = mount
                        )
                        return
                    }
                }
                if (opts.dailyBytesLimit > 0L) {
                    val dayKey = mount.slug + "|" + SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date(now))
                    val used = synchronized(rateLock) { siteDayBytes[dayKey] ?: 0L }
                    if (used >= opts.dailyBytesLimit) {
                        meta.kind = "ratelimit"
                        sendNotice(
                            output, "429 Too Many Requests", "429", "该站点今日流量已用完",
                            "站点「${mount.title}」设置了每日流量上限（${opts.dailyBytesLimit / (1024L * 1024L)} MB），今日已用完，明天会自动恢复。", head, mount = mount
                        )
                        return
                    }
                }

                // ---- Site-level policies ----
                if (opts.redirectUrl.isNotBlank()) {
                    meta.kind = "site"
                    redirect(output, opts.redirectUrl, "302 Found")
                    return
                }
                if (!opts.enabled) {
                    meta.kind = "blocked"
                    sendNotice(
                        output, "503 Service Unavailable", "503", "站点已停用",
                        "站点「${mount.title}」已被管理员停用，请稍后再访问。", head, mount = mount
                    )
                    return
                }
                if (opts.maintenance) {
                    meta.kind = "blocked"
                    val msg = opts.maintenanceMessage.ifBlank { "站点「${mount.title}」正在维护中，请稍后再访问。" }
                    sendNotice(output, "503 Service Unavailable", "503", "站点维护中", msg, head, mount = mount)
                    return
                }
                if (!mount.available) {
                    meta.kind = "blocked"
                    val msg = if (mount.origin == "direct") {
                        "站点「${mount.title}」原地引用的文件或文件夹已被移动、删除或无法读取。请恢复原位置，或在后台删除后重新发布/引用。"
                    } else {
                        "站点「${mount.title}」的文件暂时不可用。"
                    }
                    sendNotice(output, "503 Service Unavailable", "503", "站点文件不可用", msg, head, mount = mount)
                    return
                }
                val siteTicketOk = ticketOk && (ticketObj?.site.isNullOrEmpty() || ticketObj?.site == mount.slug)
                // ---- 2.5.0 site-level IP allow / block rules (loopback exempt) ----
                if (!loopback && opts.ipBlock.isNotEmpty() && opts.ipBlock.any { Visitors.matches(it, ip) || it == ip }) {
                    meta.kind = "blocked"
                    sendNotice(
                        output, "403 Forbidden", "403", "该站点禁止你的设备访问",
                        "你的 IP 地址：$ip\n站点「${mount.title}」的 IP 黑名单包含这个地址。", head, mount = mount, blocked = true
                    )
                    return
                }
                if (!loopback && opts.ipAllow.isNotEmpty() && opts.ipAllow.none { Visitors.matches(it, ip) || it == ip }) {
                    meta.kind = "blocked"
                    sendNotice(
                        output, "403 Forbidden", "403", "该站点仅允许指定设备访问",
                        "你的 IP 地址：$ip\n站点「${mount.title}」设置了 IP 白名单（${opts.ipAllow.joinToString("、")}），当前设备不在其中。",
                        head, mount = mount, blocked = true
                    )
                    return
                }
                if (opts.allowlistOnly && !loopback && st?.visitors?.matchName(ip) == null && !siteTicketOk) {
                    meta.kind = "blocked"
                    sendNotice(
                        output, "403 Forbidden", "403", "该站点仅限访客名单设备访问",
                        "你的 IP 地址：$ip\n请让管理员把这个 IP 加入访客名单，或使用临时通行券访问。", head, blocked = true
                    )
                    return
                }
                if (opts.hourlyLimit > 0 && !isRateExempt(ip) && !allowRate(siteHourHits, mount.slug + "|" + ip, opts.hourlyLimit, 3_600_000L, now)) {
                    meta.kind = "ratelimit"
                    val retry = retryAfter(siteHourHits, mount.slug + "|" + ip, 3_600_000L, now, 60)
                    sendNotice(
                        output, "429 Too Many Requests", "429", "该站点访问次数已达上限",
                        "这个站点每小时最多访问 ${opts.hourlyLimit} 次，请约 $retry 秒后再试。",
                        head, mount = mount, extraHeaders = listOf("Retry-After: $retry")
                    )
                    return
                }

                // ---- 3.10.0 一次性表单链接门禁（UUID 后缀） ----
                var rel = restRaw
                val gate = handleSiteAccessGates(
                    output, mount, st, restRaw, rel, trailingSlash, method, head, postBody,
                    cookieHeader, ip, ua, secFetchDest, secFetchMode, acceptHeader, meta
                )
                if (gate.handled) return
                val formUuid = gate.formUuid
                val sitePrefix = gate.sitePrefix
                rel = gate.rel
                if (gate.mappedRest) restRaw = gate.rel

                if (restRaw == null) {
                    redirect(output, "$sitePrefix/")
                    return
                }
                if (rel != null && rel.isNotEmpty() && !NativeCore.isSafeRelativePath(rel)) {
                    meta.kind = "miss"
                    sendSiteMiss(output, mount, head)
                    return
                }

                val pathRel = rel ?: ""
                // Hidden file patterns (2.4.0): matched segments behave as not found.
                if (opts.hidePatterns.isNotEmpty() && pathRel.isNotEmpty()) {
                    val segs = pathRel.split('/')
                    if (segs.any { seg -> opts.hidePatterns.any { SiteOptionsRules.globMatch(it, seg) } }) {
                        meta.kind = "miss"
                        sendSiteMiss(output, mount, head)
                        return
                    }
                }
                // Blocked extensions (2.4.0).
                if (opts.blockedExts.isNotEmpty() && pathRel.isNotEmpty()) {
                    val ext = pathRel.substringAfterLast('/').substringAfterLast('.', "").lowercase(Locale.ROOT)
                    if (ext.isNotEmpty() && ext in opts.blockedExts) {
                        meta.kind = "blocked"
                        sendNotice(
                            output, "403 Forbidden", "403", "该类型文件禁止访问",
                            "站点「${mount.title}」禁止访问 .$ext 类型的文件。", head, mount = mount
                        )
                        return
                    }
                }
                // Hotlink protection (2.4.0): blank Referer or same host is allowed; other sites need allow-list.
                if (opts.hotlinkProtect && refererHeader.isNotEmpty()) {
                    val refHost = try {
                        java.net.URI(refererHeader).host?.lowercase(Locale.ROOT) ?: ""
                    } catch (_: Throwable) {
                        ""
                    }
                    val ownHost = hostOnly(hostHeader).substringBefore(':').lowercase(Locale.ROOT)
                    val ownHostNoPort = hostOnly(hostHeader).lowercase(Locale.ROOT)
                    val sameHost = refHost.isNotEmpty() && (refHost == ownHost || refHost == ownHostNoPort)
                    val allowed = sameHost || opts.allowedReferers.any { pat ->
                        if (pat.startsWith("*.")) refHost.endsWith(pat.substring(1)) else refHost == pat
                    }
                    if (!allowed) {
                        meta.kind = "blocked"
                        sendNotice(
                            output, "403 Forbidden", "403", "禁止其他网站引用本站资源",
                            "站点「${mount.title}」开启了防盗链，只允许本站页面或管理员放行的来源引用。", head, mount = mount
                        )
                        return
                    }
                }
                // ---- 2.5.0 built-in site endpoints under /<slug>/_lanpage/ ----
                if (pathRel == "_lanpage/search" && opts.searchEnabled) {
                    meta.kind = "site"
                    handleSiteSearch(output, mount, queryParams["q"].orEmpty(), queryParams["format"].orEmpty(), head)
                    return
                }
                if (pathRel == "_lanpage/index.json" && opts.apiIndex) {
                    meta.kind = "site"
                    sendSiteIndexJson(output, mount, head)
                    return
                }
                // ---- 3.0.0: built-in file viewer endpoints (hash / audio tags / zip archive view) ----
                if (pathRel.startsWith("_lanpage/")) {
                    val handled = handleSiteFileTool(output, mount, pathRel, method, head, queryParams, rangeHeader)
                    if (handled) {
                        meta.kind = "file"
                        return
                    }
                }
                val stat = try {
                    mount.content.stat(pathRel)
                } catch (_: Throwable) {
                    null
                }
                if (stat == null) {
                    // 2.5.0 auto-generated robots.txt / sitemap.xml when the site has no such file.
                    if (pathRel == "robots.txt" && opts.autoRobots && method != "POST") {
                        meta.kind = "site"
                        sendAutoRobots(output, mount, head, hostHeader)
                        return
                    }
                    if (pathRel == "sitemap.xml" && opts.autoRobots && method != "POST") {
                        meta.kind = "site"
                        sendAutoSitemap(output, mount, head, hostHeader)
                        return
                    }
                    meta.kind = "miss"
                    sendSiteMiss(output, mount, head)
                    return
                }
                // 2.5.0 Markdown online rendering (opt-in per site; original .md still downloadable / ?download=1).
                if (!stat.isDirectory && opts.markdownRender && isMarkdownPath(pathRel) && !downloadFlag && stat.size in 1..(1024L * 1024L)) {
                    if (sendMarkdownPage(output, mount, pathRel, stat.size, head)) {
                        meta.kind = "site"
                        return
                    }
                }
                if (!stat.isDirectory && opts.maxFileMb > 0 && stat.size > opts.maxFileMb.toLong() * 1024L * 1024L) {
                    meta.kind = "blocked"
                    sendNotice(
                        output, "403 Forbidden", "403", "文件超过站点下载上限",
                        "站点「${mount.title}」单文件下载上限为 ${opts.maxFileMb} MB，这个文件（${formatBytes(stat.size)}）超过上限。", head, mount = mount
                    )
                    return
                }
                if (stat.isDirectory) {
                    if (!trailingSlash) {
                        val suffix = if (pathRel.isEmpty()) "" else percentEncodePath(pathRel) + "/"
                        redirect(output, "$sitePrefix/$suffix" + (if (downloadFlag) "?download=1" else ""))
                        return
                    }
                    val forceListQuery = queryParams["list"] == "1" || queryParams["list"]?.equals("true", true) == true
                    if (pathRel.isEmpty() && mount.entry != null && !forceListQuery) {
                        val entryRel = mount.entry
                        val entryIsHtml = isHtmlPath(entryRel)
                        if (entryIsHtml && entryRel.contains('/')) {
                            redirect(
                                output, "$sitePrefix/${percentEncodePath(entryRel)}" + (if (downloadFlag) "?download=1" else ""),
                                status = "302 Found"
                            )
                            return
                        }
                        val entryStat = try {
                            mount.content.stat(entryRel)
                        } catch (_: Throwable) {
                            null
                        }
                        if (entryStat != null && !entryStat.isDirectory) {
                            val force = downloadFlag || (!entryIsHtml && mount.entryDownload)
                            if (!opts.allowDownload && (force || WebPages.willAttach(entryRel, entryStat.size))) {
                                meta.kind = "blocked"
                                sendNotice(
                                    output, "403 Forbidden", "403", "该站点已禁止下载文件",
                                    "站点「${mount.title}」关闭了文件下载，只能直接预览网页、文本、图片或媒体内容。",
                                    head, mount = mount
                                )
                                return
                            }
                            meta.kind = when {
                                WebPages.willAttach(entryRel, entryStat.size) || force -> "download"
                                entryIsHtml -> "site"
                                else -> "file"
                            }
                            val formBeacon = if (formUuid != null) "$sitePrefix/_lanpage/form_close" else null
                            if (!force && entryIsHtml && trySendDecoratedHtml(output, mount, entryRel, entryStat, head, formBeacon)) return
                            sendFile(output, mount, entryRel, entryStat.size, rangeHeader, head, forceDownload = force, queueTicket = queryParams["dq"], clientIp = ip)
                            return
                        }
                    }
                    if (queryParams["zip"] != null && parseOptionalBool(queryParams["zip"]) != false) {
                        meta.kind = "download"
                        sendDirectoryZip(output, mount, pathRel, head)
                        return
                    }
                    if (opts.noListing || admin?.directoryListingEnabled() == false) {
                        meta.kind = "blocked"
                        sendError(output, 403, "目录列表已关闭，请直接访问具体文件", head)
                        return
                    }
                    meta.kind = "listing"
                    val displayPath = "$sitePrefix/" + (if (pathRel.isEmpty()) "" else "$pathRel/")
                    sendDirectoryListing(output, mount, pathRel, displayPath, head, queryParams["sort"] ?: "", queryParams["order"] ?: "", queryParams["q"] ?: "")
                    return
                }
                val attachByRule = WebPages.willAttach(pathRel, stat.size)
                if (!opts.allowDownload && (downloadFlag || attachByRule)) {
                    meta.kind = "blocked"
                    sendNotice(
                        output, "403 Forbidden", "403", "该站点已禁止下载文件",
                        "站点「${mount.title}」关闭了文件下载，只能直接预览网页、文本、图片或媒体内容。",
                        head, mount = mount
                    )
                    return
                }
                meta.kind = when {
                    downloadFlag || attachByRule -> "download"
                    isHtmlPath(pathRel) -> "site"
                    else -> "file"
                }
                val formBeacon = if (formUuid != null) "$sitePrefix/_lanpage/form_close" else null
                if (!downloadFlag && !attachByRule && isHtmlPath(pathRel) && trySendDecoratedHtml(output, mount, pathRel, stat, head, formBeacon)) return
                sendFile(output, mount, pathRel, stat.size, rangeHeader, head, forceDownload = downloadFlag, queueTicket = queryParams["dq"], clientIp = ip)
            }
        } catch (_: Throwable) {
            // A broken client connection must never affect the server loop.
        } finally {
            val lr = liveReq
            if (lr != null) {
                output.live = null
                liveMonitor.end(lr, output.statusCode, output.bodyBytes, logMeta?.site ?: "", logMeta?.kind ?: "")
            }
            val t = tracking
            val meta = logMeta
            val logs = store
            if (t != null && meta != null && logs != null && logMethod.isNotEmpty() && logIp.isNotEmpty() && t.statusCode > 0) {
                try {
                    val entry = LogEntry(
                        ts = System.currentTimeMillis(),
                        ip = logIp,
                        name = logs.visitors.matchName(logIp) ?: "",
                        site = meta.site,
                        method = logMethod,
                        path = logPath,
                        status = t.statusCode,
                        bytes = t.bodyBytes,
                        kind = meta.kind,
                        ua = if (admin?.logNoUa() == true) "" else logUa
                    )
                    synchronized(rateLock) {
                        reqMinute.addLast(entry.ts)
                        while (reqMinute.size > 5000) reqMinute.removeFirst()
                    }
                    logs.analytics.record(entry, admin?.logLimit() ?: DEFAULT_LOG_LIMIT)
                    if (meta.site.isNotEmpty() && t.bodyBytes > 0L) {
                        val dayKey = meta.site + "|" + SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date(entry.ts))
                        synchronized(rateLock) {
                            siteDayBytes[dayKey] = (siteDayBytes[dayKey] ?: 0L) + t.bodyBytes
                            if (siteDayBytes.size > 1000) {
                                val keep = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date(entry.ts))
                                siteDayBytes.keys.removeAll { !it.endsWith("|$keep") && it.endsWith("|${keep.substring(0, 4)}") == false }
                            }
                        }
                    }
                    if (!isLoopbackIp(logIp) && t.statusCode in 400..499) {
                        recordAutoBanHit(logIp, t.statusCode, entry.ts)
                    }
                    val keepDays = admin?.logKeepDays() ?: 0
                    val nowMs = entry.ts
                    if (keepDays > 0 && nowMs - lastLogTrimAt > 60_000L) {
                        lastLogTrimAt = nowMs
                        try {
                            logs.analytics.trimOlderThan(nowMs - keepDays.toLong() * 86_400_000L)
                        } catch (_: Throwable) {
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        }
    }

    // ---------------------------------------------------------------------
    // 2.5.0 helpers: sensitive files, accent, decorated HTML, markdown, search,
    // robots / sitemap, backups, global headers
    // ---------------------------------------------------------------------

    private fun isSensitivePath(decoded: String): Boolean {
        val segs = decoded.split('/').filter { it.isNotEmpty() }.map { it.lowercase(Locale.ROOT) }
        if (segs.isEmpty()) return false
        for (seg in segs) {
            if (seg == ".git" || seg == ".svn" || seg == ".hg" || seg == ".bzr") return true
        }
        val base = segs.last()
        if (base in SENSITIVE_FILES) return true
        if (base.startsWith(".env") || base.startsWith("id_rsa") || base.startsWith("id_ed25519")) return true
        return false
    }

    private fun isMarkdownPath(rel: String): Boolean {
        val ext = rel.substringAfterLast('/').substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext == "md" || ext == "markdown" || ext == "mdown" || ext == "mkd"
    }

    private fun portalAccentColor(): String {
        val a = admin?.portalAccent()?.trim().orEmpty()
        return if (Regex("^#[0-9A-Fa-f]{6}$").matches(a)) a else ""
    }

    private fun globalHeaders(): List<HeaderPair> {
        val raw = admin?.globalHeaders().orEmpty()
        if (raw == cachedGlobalHeadersRaw) return cachedGlobalHeaders
        val (list, _) = SiteOptionsRules.parseHeaders(raw)
        cachedGlobalHeadersRaw = raw
        cachedGlobalHeaders = list ?: emptyList()
        return cachedGlobalHeaders
    }

    /** 2.5.0: injects the site's footer/banner HTML and the floating "返回门户" button into served HTML files. */
    private fun trySendDecoratedHtml(output: OutputStream, mount: SiteMount, rel: String, st: ContentEntry, head: Boolean, formBeaconUrl: String? = null): Boolean {
        val opts = mount.opts
        if (opts.injectHtml.isEmpty() && !opts.portalBackButton && formBeaconUrl.isNullOrEmpty()) return false
        if (st.size <= 0L || st.size > 2L * 1024L * 1024L) return false
        val raw = readContentBytes(mount.content, rel, st.size) ?: return false
        var html = String(raw, Charsets.UTF_8)
        if (html.startsWith("\uFEFF")) html = html.substring(1)
        val snippet = StringBuilder()
        if (opts.injectHtml.isNotEmpty()) {
            snippet.append("<div class=\"lanpage-inject\" style=\"max-width:880px;margin:18px auto 0;padding:0 12px\">")
                .append(opts.injectHtml).append("</div>")
        }
        if (opts.portalBackButton) {
            val palette = Palettes.of(portalTheme(), portalAccentColor())
            snippet.append(WebPages.backButtonCss(palette, true))
        }
        if (!formBeaconUrl.isNullOrEmpty()) snippet.append(formBeaconScript(formBeaconUrl))
        val lower = html.lowercase(Locale.ROOT)
        val idx = lower.lastIndexOf("</body>")
        val out = if (idx >= 0) html.substring(0, idx) + snippet + html.substring(idx) else html + snippet
        val cache = if (formBeaconUrl != null) "no-store" else if (opts.cacheSeconds > 0) "public, max-age=${opts.cacheSeconds}" else "no-cache"
        writeSimple(
            output, "200 OK", out.toByteArray(Charsets.UTF_8), "text/html; charset=utf-8",
            siteHeaders(mount, if (formBeaconUrl != null) listOf("Cache-Control: no-store") else emptyList()), head, cacheControl = cache
        )
        return true
    }

    private fun sendMarkdownPage(output: OutputStream, mount: SiteMount, rel: String, size: Long, head: Boolean): Boolean {
        val raw = readContentBytes(mount.content, rel, size) ?: return false
        var text = String(raw, Charsets.UTF_8)
        if (text.startsWith("\uFEFF")) text = text.substring(1)
        val body = Markdown.render(text)
        val page = WebPages.markdownPage(
            mount.title, mount.slug, rel, body, portalTheme(), portalAccentColor(),
            mount.opts.injectHtml, mount.opts.portalBackButton
        )
        writeSimple(
            output, "200 OK", page.toByteArray(Charsets.UTF_8), "text/html; charset=utf-8",
            siteHeaders(mount), head
        )
        return true
    }

    private fun extOf(rel: String): String = rel.substringAfterLast('/').substringAfterLast('.', "").lowercase(Locale.ROOT)

    /** Builds (or reuses) the in-memory full-text index of one site: html / txt / md files up to 512 KB, max 500 files. */
    private fun searchIndex(mount: SiteMount): SearchIndex {
        val files = try {
            mount.content.listFiles()
        } catch (_: Throwable) {
            emptyList()
        }
        val picked = files.asSequence().filter { e ->
            !e.isDirectory && e.size in 1..(512L * 1024L) && extOf(e.rel) in setOf("html", "htm", "txt", "md", "markdown", "mkd", "mdown")
        }.take(500).toList()
        val sig = picked.size.toString() + "|" + picked.sumOf { it.size } + "|" + (picked.maxOfOrNull { it.lastModified } ?: 0L)
        val cached = searchIndexCache[mount.id]
        if (cached != null && cached.sig == sig) return cached
        val docs = ArrayList<SearchDoc>(picked.size)
        for (e in picked) {
            val raw = readContentBytes(mount.content, e.rel, e.size) ?: continue
            var text = String(raw, Charsets.UTF_8)
            var title = e.name
            if (extOf(e.rel) == "html" || extOf(e.rel) == "htm") {
                val tm = Regex("(?is)<title[^>]*>(.*?)</title>").find(text)
                if (tm != null) title = tm.groupValues[1].trim().ifEmpty { e.name }
                text = text.replace(Regex("(?is)<(script|style)[^>]*>.*?</\\1>"), " ")
                    .replace(Regex("(?s)<[^>]+>"), " ")
                    .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
            }
            text = text.replace(Regex("\\s+"), " ").trim().take(20_000)
            docs.add(SearchDoc(e.rel, title.take(120), text, e.lastModified))
        }
        val index = SearchIndex(sig, docs)
        searchIndexCache[mount.id] = index
        return index
    }

    /** 2.5.0: /<slug>/_lanpage/search?q=... — site full-text search (HTML page or format=json). */
    private fun handleSiteSearch(output: OutputStream, mount: SiteMount, rawQueryText: String, format: String, head: Boolean) {
        val q = rawQueryText.trim().take(80)
        val terms = q.lowercase(Locale.ROOT).split(' ', '　', ',', '，').map { it.trim() }.filter { it.isNotEmpty() }.take(5)
        val index = searchIndex(mount)
        class Hit(val doc: SearchDoc, val score: Int, val snippet: String)
        val hits = ArrayList<Hit>()
        if (terms.isNotEmpty()) {
            for (doc in index.docs) {
                val lowerText = doc.text.lowercase(Locale.ROOT)
                val lowerTitle = doc.title.lowercase(Locale.ROOT)
                val lowerPath = doc.path.lowercase(Locale.ROOT)
                var ok = true
                var score = 0
                for (t in terms) {
                    val inTitle = lowerTitle.contains(t)
                    val inPath = lowerPath.contains(t)
                    val inText = lowerText.contains(t)
                    if (!inTitle && !inPath && !inText) { ok = false; break }
                    score += (if (inTitle) 6 else 0) + (if (inPath) 3 else 0) + (if (inText) 1 else 0)
                }
                if (!ok) continue
                val firstTerm = terms.firstOrNull { lowerText.contains(it) }
                val snippet = if (firstTerm != null) {
                    val pos = lowerText.indexOf(firstTerm).coerceAtLeast(0)
                    val start = (pos - 40).coerceAtLeast(0)
                    val piece = doc.text.substring(start, minOf(doc.text.length, pos + 80))
                    (if (start > 0) "…" else "") + piece + (if (pos + 80 < doc.text.length) "…" else "")
                } else doc.text.take(90)
                hits.add(Hit(doc, score, snippet))
            }
            hits.sortByDescending { it.score }
        }
        val top = hits.take(30)
        if (format == "json") {
            val sb = StringBuilder("{\"ok\":true,\"q\":").append(jstr(q)).append(",\"total\":").append(hits.size).append(",\"indexed\":").append(index.docs.size).append(",\"results\":[")
            for ((i, h) in top.withIndex()) {
                if (i > 0) sb.append(',')
                sb.append("{\"path\":").append(jstr(h.doc.path)).append(",\"title\":").append(jstr(h.doc.title)).append(",\"snippet\":").append(jstr(h.snippet)).append(",\"mtime\":").append(h.doc.mtime).append('}')
            }
            sb.append("]}")
            writeJson(output, 200, sb.toString(), listOf("Cache-Control: no-store"), head)
            return
        }
        val p = Palettes.of(portalTheme(), portalAccentColor())
        val sb = StringBuilder()
        sb.append("<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
        sb.append("<title>搜索 · ").append(WebPages.esc(mount.title)).append("</title><style>")
        sb.append("body{font-family:system-ui,-apple-system,'PingFang SC','Microsoft YaHei',sans-serif;background:${p.bg};color:${p.ink};margin:0;padding:26px 16px}")
        sb.append(".wrap{max-width:820px;margin:0 auto}.top{display:flex;align-items:center;gap:10px;margin-bottom:14px}.wrap a{color:${p.primary}}")
        sb.append("h1{font-size:21px;margin:0 0 4px}.sub{font-size:12.5px;color:${p.muted};margin:0 0 14px}")
        sb.append("form{display:flex;gap:8px;margin:0 0 16px}input{flex:1;border:1px solid ${p.border};background:${p.card};border-radius:12px;padding:11px 13px;font-size:15px;color:${p.ink};outline:none}input:focus{border-color:${p.primary}}")
        sb.append("button{background:${p.primary};color:#fff;border:0;border-radius:12px;padding:0 18px;font-size:14px;font-weight:700}")
        sb.append(".item{display:block;background:${p.card};border:1px solid ${p.border};border-radius:16px;padding:14px 16px;margin:0 0 10px;text-decoration:none;color:${p.ink};box-shadow:0 10px 22px rgba(20,37,32,.05)}")
        sb.append(".item:hover{border-color:${p.primary}}.item h2{font-size:16px;margin:0 0 4px}.item .path{font-family:ui-monospace,Menlo,monospace;font-size:11.5px;color:${p.primary};word-break:break-all}.item p{font-size:13px;color:${p.muted};margin:6px 0 0;line-height:1.6;word-break:break-word}")
        sb.append(".empty{background:${p.card};border:1px dashed ${p.border};border-radius:16px;padding:28px;text-align:center;color:${p.muted};font-size:13.5px}.foot{margin-top:18px;font-size:12px;color:${p.muted};display:flex;justify-content:space-between}")
        sb.append("</style></head><body><div class=\"wrap\"><p class=\"sub\"><a href=\"/\">门户</a> / <a href=\"/").append(WebPages.esc(mount.slug)).append("/\">").append(WebPages.esc(mount.title)).append("</a> / 搜索</p>")
        sb.append("<h1>站内搜索</h1>")
        sb.append("<p class=\"sub\">在「").append(WebPages.esc(mount.title)).append("」的 HTML / 文本 / Markdown 文件中查找・已索引 ").append(index.docs.size).append(" 个文件</p>")
        sb.append("<form method=\"get\" action=\"/").append(WebPages.esc(mount.slug)).append("/_lanpage/search\"><input name=\"q\" type=\"search\" value=\"").append(WebPages.esc(q)).append("\" placeholder=\"输入关键词，如 课程表、更新说明…\" autofocus><button type=\"submit\">搜索</button></form>")
        if (terms.isEmpty()) {
            sb.append("<div class=\"empty\">输入关键词后按回车开始搜索。</div>")
        } else if (top.isEmpty()) {
            sb.append("<div class=\"empty\">没有找到包含「").append(WebPages.esc(q)).append("」的内容，换个关键词试试。</div>")
        } else {
            sb.append("<p class=\"sub\">找到 ").append(hits.size).append(" 个结果").append(if (hits.size > top.size) "（显示前 ${top.size} 个）" else "").append("</p>")
            for (h in top) {
                sb.append("<a class=\"item\" href=\"/").append(WebPages.esc(mount.slug)).append("/").append(WebPages.pctEncodePath(h.doc.path)).append("\"><h2>")
                    .append(WebPages.esc(h.doc.title)).append("</h2><div class=\"path\">/").append(WebPages.esc(h.doc.path)).append("</div><p>")
                    .append(WebPages.esc(h.snippet)).append("</p></a>")
            }
        }
        sb.append("<p class=\"foot\"><span>LanPage · 轻页 · 站内搜索</span><a href=\"/").append(WebPages.esc(mount.slug)).append("/\">返回站点 →</a></p></div></body></html>")
        writeSimple(output, "200 OK", sb.toString().toByteArray(Charsets.UTF_8), "text/html; charset=utf-8", siteHeaders(mount), head, cacheControl = "no-store")
    }

    /** 2.5.0: /<slug>/_lanpage/index.json — machine-readable file index for scripts / other pages. */
    private fun sendSiteIndexJson(output: OutputStream, mount: SiteMount, head: Boolean) {
        val files = try {
            mount.content.listFiles()
        } catch (_: Throwable) {
            emptyList()
        }
        val sb = StringBuilder("{\"ok\":true,\"site\":").append(jstr(mount.slug)).append(",\"title\":").append(jstr(mount.title))
        sb.append(",\"files\":[")
        var n = 0
        for (e in files) {
            if (e.isDirectory) continue
            if (n >= 2000) break
            if (extOf(e.rel) !in setOf("html", "htm", "txt", "md", "markdown")) continue
            if (n > 0) sb.append(',')
            sb.append("{\"path\":").append(jstr(e.rel)).append(",\"size\":").append(e.size).append(",\"mtime\":").append(e.lastModified).append('}')
            n++
        }
        sb.append("],\"count\":").append(n).append('}')
        writeJson(output, 200, sb.toString(), listOf("Cache-Control: no-store") + siteHeaders(mount), head)
    }

    private fun sendAutoRobots(output: OutputStream, mount: SiteMount, head: Boolean, hostHeader: String = "") {
        val host = hostOnly(hostHeader).ifEmpty { "127.0.0.1" }
        val scheme = if (tls != null) "https" else "http"
        val sb = StringBuilder()
        sb.append("User-agent: *\n")
        if (mount.opts.noindex) sb.append("Disallow: /").append(mount.slug).append("/\n")
        else sb.append("Allow: /").append(mount.slug).append("/\n")
        sb.append("Disallow: /admin\nDisallow: /").append(mount.slug).append("/_lanpage/\n")
        sb.append("Sitemap: ").append(scheme).append("://").append(host).append('/').append(mount.slug).append("/sitemap.xml\n")
        writeSimple(output, "200 OK", sb.toString().toByteArray(Charsets.UTF_8), "text/plain; charset=utf-8", siteHeaders(mount), head, cacheControl = "no-cache")
    }

    private fun sendAutoSitemap(output: OutputStream, mount: SiteMount, head: Boolean, hostHeader: String) {
        val host = hostOnly(hostHeader).ifEmpty { "127.0.0.1" }
        val scheme = if (tls != null) "https" else "http"
        val base = "$scheme://$host"
        val files = try {
            mount.content.listFiles()
        } catch (_: Throwable) {
            emptyList()
        }
        val sb = StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<urlset xmlns=\"http://www.sitemaps.org/schemas/sitemap/0.9\">\n")
        sb.append("<url><loc>").append(xmlEsc("$base/${mount.slug}/")).append("</loc></url>\n")
        var n = 0
        for (e in files) {
            if (e.isDirectory || !isHtmlPath(e.rel) || n >= 2000) continue
            sb.append("<url><loc>").append(xmlEsc("$base/${mount.slug}/${percentEncodePath(e.rel)}")).append("</loc>")
            if (e.lastModified > 0L) sb.append("<lastmod>").append(SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date(e.lastModified))).append("</lastmod>")
            sb.append("</url>\n")
            n++
        }
        sb.append("</urlset>\n")
        writeSimple(output, "200 OK", sb.toString().toByteArray(Charsets.UTF_8), "application/xml; charset=utf-8", siteHeaders(mount), head, cacheControl = "no-cache")
    }

    private fun xmlEsc(text: String): String = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    // ---- 2.5.0 local backups ----

    // ---- 2.7.0 site gate log helper ----
    private fun siteGateLogJson(st: LocalStore, query: Map<String, String>, limit: Int): String {
        val all = try {
            st.gateLog.snapshot()
        } catch (_: Throwable) {
            emptyList()
        }
        var ok = 0
        var fail = 0
        var locked = 0
        var view = 0
        var extractTotal = 0
        val ips = HashSet<String>()
        val sitesSeen = LinkedHashMap<String, Triple<String, String, String>>()
        for (e in all) {
            when (e.result) {
                "ok" -> ok++
                "fail" -> fail++
                "locked" -> locked++
                else -> view++
            }
            if (e.ip.isNotBlank()) ips.add(e.ip)
            if (e.extract) extractTotal++
            if (e.siteId.isNotBlank() && !sitesSeen.containsKey(e.siteId)) sitesSeen[e.siteId] = Triple(e.siteId, e.slug, e.title)
        }
        val fSite = query["site"]?.trim().orEmpty()
        val fResult = query["result"]?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val fQ = query["q"]?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val matched = all.filter { e ->
            (fSite.isEmpty() || e.siteId == fSite || e.slug == fSite) &&
                (fResult.isEmpty() || fResult == "all" || e.result == fResult) &&
                (fQ.isEmpty() || e.ip.lowercase(Locale.ROOT).contains(fQ) || e.ua.lowercase(Locale.ROOT).contains(fQ) ||
                    e.title.lowercase(Locale.ROOT).contains(fQ) || e.slug.lowercase(Locale.ROOT).contains(fQ) ||
                    e.reason.lowercase(Locale.ROOT).contains(fQ) || e.path.lowercase(Locale.ROOT).contains(fQ) ||
                    e.code.lowercase(Locale.ROOT).contains(fQ) || e.recipient.lowercase(Locale.ROOT).contains(fQ) ||
                    e.identityId.lowercase(Locale.ROOT).contains(fQ) || e.target.lowercase(Locale.ROOT).contains(fQ))
        }
        val sb = StringBuilder("{\"ok\":true,\"stats\":{")
        sb.append("\"total\":").append(all.size).append(",\"ok\":").append(ok).append(",\"fail\":").append(fail)
        sb.append(",\"locked\":").append(locked).append(",\"view\":").append(view).append(",\"extract\":").append(extractTotal).append(",\"uniqueIps\":").append(ips.size)
        sb.append("},\"matched\":").append(matched.size).append(",\"entries\":[")
        for ((i, e) in matched.take(limit).withIndex()) {
            if (i > 0) sb.append(',')
            val label = if (e.extract) {
                when (e.result) {
                    "ok" -> "提取成功"
                    "fail" -> "提取码错误"
                    "locked" -> "被临时锁定"
                    else -> "打开提取页"
                }
            } else {
                when (e.result) {
                    "ok" -> "解锁成功"
                    "fail" -> "密码错误"
                    "locked" -> "被临时锁定"
                    else -> "打开密码页"
                }
            }
            sb.append("{\"ts\":").append(e.ts).append(",\"timeText\":").append(jstr(AdminJson.timeText(e.ts)))
            sb.append(",\"siteId\":").append(jstr(e.siteId)).append(",\"slug\":").append(jstr(e.slug)).append(",\"title\":").append(jstr(e.title))
            sb.append(",\"ip\":").append(jstr(e.ip)).append(",\"result\":").append(jstr(e.result)).append(",\"resultText\":").append(jstr(label))
            sb.append(",\"reason\":").append(jstr(e.reason)).append(",\"ua\":").append(jstr(e.ua)).append(",\"path\":").append(jstr(e.path))
            sb.append(",\"passLen\":").append(e.passLen)
            sb.append(",\"extract\":").append(e.extract).append(",\"code\":").append(jstr(e.code))
            sb.append(",\"recipient\":").append(jstr(e.recipient)).append(",\"identityId\":").append(jstr(e.identityId))
            sb.append(",\"target\":").append(jstr(e.target)).append("}")
        }
        sb.append("],\"sites\":[")
        val liveSites = mounts.map { Triple(it.id, it.slug, it.title) }
        val siteMap = LinkedHashMap<String, Triple<String, String, String>>()
        for (t in liveSites) siteMap[t.first] = t
        for ((k, v) in sitesSeen) if (!siteMap.containsKey(k)) siteMap[k] = v
        for ((i, t) in siteMap.values.withIndex()) {
            if (i > 0) sb.append(',')
            sb.append("{\"id\":").append(jstr(t.first)).append(",\"slug\":").append(jstr(t.second)).append(",\"title\":").append(jstr(t.third)).append("}")
        }
        sb.append("]}")
        return sb.toString()
    }

    // ---- 2.6.0 deploy helpers ----
    private fun deployRecordJson(r: DeployRecord?): String {
        if (r == null) return "null"
        return "{\"id\":${jstr(r.id)},\"ts\":${r.ts},\"timeText\":${jstr(AdminJson.timeText(r.ts))}," +
            "\"provider\":${jstr(r.provider)},\"siteId\":${jstr(r.siteId)},\"slug\":${jstr(r.slug)},\"title\":${jstr(r.title)}," +
            "\"repo\":${jstr(r.repo)},\"url\":${jstr(r.url)},\"branch\":${jstr(r.branch)},\"commit\":${jstr(r.commit)}," +
            "\"status\":${jstr(r.status)},\"statusText\":${jstr(r.statusText)}}"
    }

    private fun providerAccountJson(mgr: DeployManager?, provider: String): String {
        val a = mgr?.account(provider)
            ?: return "{\"provider\":${jstr(provider)},\"providerLabel\":${jstr(DeployProviders.label(provider))},\"connected\":false,\"login\":\"\",\"name\":\"\",\"hint\":\"\",\"detail\":\"\"}"
        return "{\"provider\":${jstr(provider)},\"providerLabel\":${jstr(DeployProviders.label(provider))},\"connected\":true," +
            "\"login\":${jstr(a.login)},\"name\":${jstr(a.name)},\"hint\":${jstr(a.hint)},\"detail\":${jstr(a.detail)}}"
    }

    private fun deployStateBody(mgr: DeployManager?): String {
        val acct = mgr?.githubAccount()
        val sb = StringBuilder("{\"ok\":true,\"github\":{")
        if (acct == null) {
            sb.append("\"connected\":false}")
        } else {
            sb.append("\"connected\":true,\"login\":").append(jstr(acct.login))
            sb.append(",\"name\":").append(jstr(acct.name))
            sb.append(",\"avatar\":").append(jstr(acct.avatarUrl))
            sb.append(",\"tokenHint\":").append(jstr(acct.tokenHint))
            sb.append("}")
        }
        sb.append(",\"accounts\":{")
        for ((i, pv) in DeployProviders.ALL.withIndex()) {
            if (i > 0) sb.append(',')
            sb.append(jstr(pv)).append(':').append(providerAccountJson(mgr, pv))
        }
        sb.append("}")
        sb.append(",\"githubWeb\":").append(jstr(DeployEndpoints.githubWeb()))
        sb.append(",\"history\":[")
        val hist = mgr?.history() ?: emptyList()
        for ((i, r) in hist.withIndex()) {
            if (i > 0) sb.append(',')
            sb.append(deployRecordJson(r))
        }
        sb.append("],\"limits\":{\"maxFiles\":").append(DeployLimits.MAX_FILES)
        sb.append(",\"maxTotalBytes\":").append(DeployLimits.MAX_TOTAL_BYTES)
        sb.append(",\"maxSingleBytes\":").append(DeployLimits.MAX_SINGLE_BYTES).append("}}")
        return sb.toString()
    }

    private fun backupsDir(st: LocalStore): File = File(st.rootDir, "backups")

    private fun createBackup(st: LocalStore, rawName: String, keep: Int): File? {
        val backend = admin ?: return null
        val clean = rawName.trim().replace(Regex("[^A-Za-z0-9._-]"), "_").take(40).ifEmpty { "backup" }
        val dir = backupsDir(st)
        if (!dir.exists()) dir.mkdirs()
        val now = System.currentTimeMillis()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date(now))
        val file = File(dir, "lanpage-backup-$clean-$stamp.json")
        file.writeText(buildConfigBackup(backend, st, now), Charsets.UTF_8)
        val all = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.sortedByDescending { it.lastModified() } ?: emptyList()
        val keepN = keep.coerceIn(1, 30)
        for ((i, f) in all.withIndex()) if (i >= keepN && f.absolutePath != file.absolutePath) f.delete()
        return file
    }

    private fun listBackups(st: LocalStore): List<File> =
        backupsDir(st).listFiles { f -> f.isFile && f.name.endsWith(".json") }?.sortedByDescending { it.lastModified() }?.toList() ?: emptyList()

    // ---- 2.5.0 admin helpers: self check, data stats, import parsers ----

    private fun selfCheckJson(backend: AdminBackend, ip: String): String {
        val st = store
        val snap = backend.serverSnapshot()
        val dev = backend.deviceInfo()
        val mountsSnap = mounts
        val lowSpace = snap.lowSpaceMb > 0 && dev.diskTotalBytes > 0 && dev.diskFreeBytes >= 0 && dev.diskFreeBytes < snap.lowSpaceMb.toLong() * 1024L * 1024L
        val bDir = st?.let { backupsDir(it) }
        val backupWritable = if (bDir == null) false else try {
            if (!bDir.exists()) bDir.mkdirs()
            bDir.isDirectory && bDir.canWrite()
        } catch (_: Throwable) {
            false
        }
        fun item(id: String, name: String, ok: Boolean, detail: String): String =
            "{\"id\":" + jstr(id) + ",\"name\":" + jstr(name) + ",\"ok\":" + ok + ",\"detail\":" + jstr(detail) + "}"
        val items = ArrayList<String>()
        items.add(item("native", "原生加速库（C++）", dev.nativeLoaded, if (dev.nativeLoaded) "已加载，MIME 识别与路径校验走原生实现" else "未加载，已回退到纯 Kotlin 实现"))
        items.add(item("port", "监听端口", boundPort > 0, if (boundPort > 0) "正在监听 ${boundPort} 端口（${if (isTls) "HTTPS" else "HTTP"}）" else "当前未监听（可能处于仅后台管理状态）"))
        items.add(item("https", "本地 HTTPS", backend.httpsActive(), if (backend.httpsActive()) "HTTPS 已开启，端口 ${backend.httpsPort()}" else "未开启 HTTPS（局域网 HTTP 也可以用，只是浏览器不显示安全锁）"))
        val unavailable = mountsSnap.count { !it.available }
        items.add(item("sites", "站点文件可用性", unavailable == 0, if (mountsSnap.isEmpty()) "还没有站点" else if (unavailable == 0) "${mountsSnap.size} 个站点全部可用" else "$unavailable 个站点的文件不可用（授权失效或被移除）"))
        items.add(item("space", "设备存储空间", !lowSpace, if (dev.diskTotalBytes > 0) "剩余 ${formatBytes(dev.diskFreeBytes)} / 共 ${formatBytes(dev.diskTotalBytes)}" else "设备未上报存储信息"))
        items.add(item("backupdir", "本地备份目录可写", backupWritable, if (backupWritable) "备份保存在应用私有目录 backups/ 下" else "本地存储不可用或目录不可写"))
        items.add(item("guard", "敏感文件防护", snap.sensitiveGuard, if (snap.sensitiveGuard) "已拦截 .git / .env / 私钥等敏感文件" else "已关闭（访问者可读取 .git、.env 等文件）"))
        items.add(item("totp", "两步验证（TOTP）", true, if (totpStore?.isEnabled() == true) "已开启，登录后台需要动态验证码" else "未开启，仅使用账号密码登录"))
        items.add(item("throttle", "单连接限速", true, if (snap.bandwidthKbps > 0) "${snap.bandwidthKbps} KB/s" else "不限速"))
        items.add(item("maint", "全局维护模式", !snap.globalMaintenance, if (snap.globalMaintenance) "维护中：除本机、访客名单与通行券外全部暂停访问" else "正常运行"))
        val up = ((System.currentTimeMillis() - startedAtMs) / 1000L).coerceAtLeast(0L)
        val failed = items.count { it.contains("\"ok\":false") }
        return "{\"ok\":true,\"version\":${jstr(backend.version())},\"failed\":$failed,\"uptimeSec\":$up,\"checkedAt\":${System.currentTimeMillis()},\"checks\":[${items.joinToString(",")}]}"
    }

    private fun dataStatsJson(st: LocalStore, backend: AdminBackend): String {
        val sb = StringBuilder("{\"ok\":true,\"limits\":{\"maxPerCollection\":${SiteData.MAX_RECORDS_PER_COLLECTION},\"maxPerSite\":${SiteData.MAX_RECORDS_PER_SITE},\"maxValueBytes\":${SiteData.MAX_VALUE_BYTES}},\"sites\":[")
        var totalRecords = 0
        var totalBytes = 0L
        for ((i, site) in backend.sitesSnapshot().withIndex()) {
            if (i > 0) sb.append(',')
            val cols = st.data.collections(site.id)
            val recCount = st.data.totalRecords(site.id)
            val bytes = cols.sumOf { it.bytes }
            val fileBytes = File(File(st.rootDir, "data"), site.id + ".tsv").let { if (it.isFile) it.length() else 0L }
            totalRecords += recCount
            totalBytes += bytes
            sb.append("{\"id\":").append(jstr(site.id)).append(",\"slug\":").append(jstr(site.slug)).append(",\"title\":").append(jstr(site.title))
            sb.append(",\"records\":").append(recCount).append(",\"bytes\":").append(bytes).append(",\"fileBytes\":").append(fileBytes).append(",\"collections\":[")
            for ((ci, c) in cols.withIndex()) {
                if (ci > 0) sb.append(',')
                sb.append("{\"name\":").append(jstr(c.name)).append(",\"count\":").append(c.count).append(",\"bytes\":").append(c.bytes).append('}')
            }
            sb.append("]}")
        }
        sb.append("],\"totalRecords\":").append(totalRecords).append(",\"totalBytes\":").append(totalBytes).append('}')
        return sb.toString()
    }

    /** Extracts top-level scalar fields of a flat JSON object (used for CSV export of site collections). */
    private fun flatJsonFields(json: String): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        val re = Regex("\"((?:[^\"\\\\]|\\\\.)+)\"\\s*:\\s*(\"((?:[^\"\\\\]|\\\\.)*)\"|-?\\d+(?:\\.\\d+)?|true|false|null)")
        for (m in re.findAll(json)) {
            val key = m.groupValues[1]
            val raw = m.groupValues[2]
            val value = if (raw.startsWith("\"")) {
                raw.substring(1, raw.length - 1).replace("\\\"", "\"").replace("\\\\", "\\").replace("\\n", "\n")
            } else raw
            out[key] = value
        }
        return out
    }

    /**
     * 2.5.0 import parser: accepts a JSON array of objects/values or CSV / TSV rows.
     * Returns JSON strings ready for SiteDataStore.add.
     */
    private fun parseImportValues(text: String, max: Int): Pair<List<String>?, String?> {
        val trimmed = text.trim()
        if (trimmed.startsWith("[")) {
            val items = ArrayList<String>()
            var depth = 0
            var inStr = false
            var esc = false
            val cur = StringBuilder()
            for (ch in trimmed) {
                if (inStr) {
                    cur.append(ch)
                    if (esc) esc = false else if (ch == '\\') esc = true else if (ch == '"') inStr = false
                    continue
                }
                when (ch) {
                    '"' -> { inStr = true; cur.append(ch) }
                    '{', '[' -> { depth++; if (depth > 1) cur.append(ch) }
                    '}', ']' -> {
                        depth--
                        if (depth >= 1) cur.append(ch)
                        if (depth == 1 && cur.isNotBlank()) { items.add(cur.toString().trim().trimEnd(',')); cur.setLength(0) }
                        if (depth == 0) break
                    }
                    ',' -> {
                        if (depth == 1) {
                            val v = cur.toString().trim()
                            if (v.isNotEmpty()) items.add(v)
                            cur.setLength(0)
                        } else cur.append(ch)
                    }
                    else -> if (depth >= 1) cur.append(ch)
                }
            }
            val valid = items.filter { SiteData.isValidJson(it) }
            if (items.isEmpty()) return Pair(null, "JSON 数组是空的")
            if (valid.size < items.size) return Pair(null, "JSON 数组中有 ${items.size - valid.size} 项不是合法的对象或值")
            if (valid.size > max) return Pair(null, "一次最多导入 $max 条记录")
            return Pair(valid, null)
        }
        val lines = trimmed.split('\n').map { it.trimEnd('\r') }.filter { it.isNotBlank() }
        if (lines.isEmpty()) return Pair(null, "没有可导入的数据行")
        val delim = if (lines[0].contains('\t')) '\t' else ','
        fun cells(line: String): List<String> {
            val out = ArrayList<String>()
            val sb = StringBuilder()
            var inQ = false
            for (c in line) {
                if (c == '"') { inQ = !inQ; continue }
                if (c == delim && !inQ) { out.add(sb.toString().trim()); sb.setLength(0) } else sb.append(c)
            }
            out.add(sb.toString().trim())
            return out
        }
        val first = cells(lines[0])
        val firstLooksHeader = lines.size >= 2 && first.isNotEmpty() && first.all { it.isNotEmpty() && it.none { ch -> ch.isDigit() } }
        val header = if (firstLooksHeader) first else first.indices.map { "列${it + 1}" }
        val dataLines = if (firstLooksHeader) lines.drop(1) else lines
        if (dataLines.size > max) return Pair(null, "一次最多导入 $max 条记录")
        val out = ArrayList<String>()
        for (line in dataLines) {
            val cs = cells(line)
            val sb = StringBuilder("{")
            for ((i, v) in cs.withIndex()) {
                if (i > 0) sb.append(',')
                val key = header.getOrNull(i)?.takeIf { it.isNotEmpty() } ?: "列${i + 1}"
                sb.append(JsonUtil.str(key)).append(':')
                val num = v.toLongOrNull() ?: v.toDoubleOrNull()?.takeIf { v.contains('.') }
                if (num != null && v.length <= 15) sb.append(v) else sb.append(JsonUtil.str(v))
            }
            sb.append('}')
            out.add(sb.toString())
        }
        return Pair(out, null)
    }

    private fun activeAutoBan(ip: String, now: Long): AutoBanInfoState? {
        // 2.5.0 manual temporary bans always apply (independent of the auto-ban switch).
        val mb = manualBans[ip]
        if (mb != null) {
            if (mb.until <= now) manualBans.remove(ip, mb) else return mb
        }
        if (admin?.autoBanEnabled() != true) return null
        val st = autoBans[ip] ?: return null
        if (st.until <= now) {
            autoBans.remove(ip, st)
            return null
        }
        return st
    }

    private fun recordAutoBanHit(ip: String, status: Int, now: Long) {
        if (admin?.autoBanEnabled() != true) return
        if (isLoopbackIp(ip)) return
        if (store?.visitors?.matchName(ip) != null) return
        val threshold = (admin?.autoBanThreshold() ?: 20).coerceIn(5, 200)
        val minutes = (admin?.autoBanMinutes() ?: 10).coerceIn(1, 1440)
        var count = 0
        synchronized(rateLock) {
            val q = banHits.getOrPut(ip) { ArrayDeque() }
            while (q.isNotEmpty() && now - q.first() >= 60_000L) q.removeFirst()
            q.addLast(now)
            count = q.size
            if (banHits.size > 2000) {
                val it = banHits.entries.iterator()
                while (it.hasNext()) {
                    val e = it.next()
                    if (e.value.isEmpty() || now - e.value.last() >= 60_000L) it.remove()
                }
            }
        }
        if (count >= threshold) {
            val reason = "1 分钟内 $count 次错误请求（最后状态 $status）"
            autoBans[ip] = AutoBanInfoState(now + minutes * 60_000L, reason, count)
            synchronized(rateLock) { banHits.remove(ip) }
        }
    }

    private fun speedTestHtml(): String = """
<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>局域网测速 · 轻页</title>
<style>body{font-family:system-ui,-apple-system,'PingFang SC',sans-serif;background:#F5F2EB;color:#18231F;margin:0;padding:26px 16px}.w{max-width:680px;margin:0 auto}
h1{font-size:22px;margin:0 0 8px}p{color:#64706A;font-size:13.5px;line-height:1.7}.card{background:#FFFBF4;border:1px solid #E8E1D5;border-radius:16px;padding:16px;margin-top:14px}
.row{display:flex;flex-wrap:wrap;gap:12px;align-items:center}.row label{font-size:13px;color:#43504A}select{border:1px solid #D9D2C5;border-radius:8px;padding:7px 8px;font-size:14px;background:#fff}
button{background:#1E6B58;color:#fff;border:0;border-radius:10px;padding:11px 20px;font-size:15px;font-weight:600;cursor:pointer}button:disabled{opacity:.5}
.grid{display:grid;grid-template-columns:1fr 1fr;gap:12px;margin-top:12px}.tile{background:#fff;border:1px solid #E8E1D5;border-radius:14px;padding:14px}
.tile .lbl{font-size:12.5px;color:#64706A}.tile .val{font-size:27px;font-weight:800;color:#1E6B58;margin-top:4px;word-break:break-all}.tile .sub{font-size:12px;color:#7A857F;margin-top:4px}
.note{font-size:12.5px;color:#8A6D3B;background:#FFF6E0;border:1px solid #F0DDB0;border-radius:10px;padding:9px 12px;margin-top:12px;display:none}
@media (max-width:520px){.grid{grid-template-columns:1fr}.tile .val{font-size:24px}}</style></head><body><div class="w">
<h1>局域网测速</h1><p>测的是「当前设备 ↔ 运行轻页的这台机器」之间的局域网速度（下载 + 上传），不经过宽带运营商。点击开始后请保持页面在前台。</p>
<div class="card">
<div class="row"><label>下载数据量</label><select id="dmb"><option>8</option><option>16</option><option selected>32</option><option>64</option><option>128</option></select>
<label>上传数据量</label><select id="umb"><option>4</option><option selected>8</option><option>16</option><option>32</option></select></div>
<div class="row" style="margin-top:10px"><label>显示单位</label><select id="unit"><option value="auto">自动选择</option><option value="mbps">Mbps（兆比特/秒）</option><option value="mbs">MB/s（兆字节/秒）</option><option value="gbps">Gbps（吉比特/秒）</option><option value="gbs">GB/s（吉字节/秒）</option><option value="kbs">KB/s（千字节/秒）</option></select>
<button id="go">开始测速</button></div>
<p id="status" style="margin:10px 0 0">点击「开始测速」，会依次测试下载、上传速度和延迟。</p>
<div class="grid"><div class="tile"><div class="lbl">↓ 下载速度（服务器 → 当前设备）</div><div class="val" id="downOut">—</div><div class="sub" id="downSub">&nbsp;</div></div>
<div class="tile"><div class="lbl">↑ 上传速度（当前设备 → 服务器）</div><div class="val" id="upOut">—</div><div class="sub" id="upSub">&nbsp;</div></div></div>
<div class="tile" style="margin-top:12px"><div class="lbl">延迟（本机 ↔ 轻页服务）</div><div class="val" id="pingOut" style="font-size:20px">—</div><div class="sub" id="allSub">&nbsp;</div></div>
<div class="note" id="note"></div>
</div>
<p style="margin-top:14px"><a href="/" style="color:#1E6B58">← 返回站点门户</a></p></div>
<script>
function el(id){return document.getElementById(id);}
var last={down:0,up:0,downBytes:0,upBytes:0,downMs:0,upMs:0,ping:0,hasDown:false,hasUp:false,hasPing:false};
function fmt(bps,bytesPerSec,unit){
  if(!isFinite(bps)||bps<0)return '—';
  var v='';
  if(unit==='mbps'){v=(bps/1e6).toFixed(bps>=1e8?0:1)+' Mbps';}
  else if(unit==='gbps'){v=(bps/1e9).toFixed(2)+' Gbps';}
  else if(unit==='mbs'){v=(bytesPerSec/1048576).toFixed(2)+' MB/s';}
  else if(unit==='gbs'){v=(bytesPerSec/1073741824).toFixed(3)+' GB/s';}
  else if(unit==='kbs'){v=(bytesPerSec/1024).toFixed(0)+' KB/s';}
  else { if(bps>=1e9){v=(bps/1e9).toFixed(2)+' Gbps';} else {v=(bps/1e6).toFixed(1)+' Mbps';} }
  return v;
}
function render(){
  var unit=el('unit').value;
  if(last.hasDown){var bps=last.down;var bps8=bps/8;el('downOut').textContent=fmt(bps,bps8,unit);
    el('downSub').textContent='下载 '+last.downBytes+' MB 用时 '+(last.downMs/1000).toFixed(2)+' 秒 · '+(bps/1e6).toFixed(1)+' Mbps · '+(bps8/1048576).toFixed(2)+' MB/s';}
  if(last.hasUp){var bps2=last.up;var b2=bps2/8;el('upOut').textContent=fmt(bps2,b2,unit);
    el('upSub').textContent='上传 '+last.upBytes+' MB 用时 '+(last.upMs/1000).toFixed(2)+' 秒 · '+(bps2/1e6).toFixed(1)+' Mbps · '+(b2/1048576).toFixed(2)+' MB/s';}
  if(last.hasPing){el('pingOut').textContent=last.ping.toFixed(1)+' ms';}
  if(last.hasDown&&last.hasUp){el('allSub').textContent='综合估算：约 '+((last.down+last.up)/2/1e6).toFixed(1)+' Mbps 平均双向带宽 · 单位可随时在上方切换。';}
}
function setNote(t){var n=el('note');if(!t){n.style.display='none';n.textContent='';}else{n.style.display='block';n.textContent=t;}}
function measurePing(cb){
  var t0=performance.now();
  fetch('/healthz?t='+Date.now(),{cache:'no-store'}).then(function(r){return r.text();}).then(function(){var ms=performance.now()-t0;last.ping=ms;last.hasPing=true;render();cb();})
  .catch(function(){cb();});
}
function makeBlob(mb){
  var size=mb*1024*1024;var buf=new Uint8Array(size);var x=123456789;
  for(var i=0;i<size;i+=4){x^=x<<13;x^=x>>>17;x^=x<<5;buf[i]=x&255;if(i+1<size)buf[i+1]=(x>>>8)&255;if(i+2<size)buf[i+2]=(x>>>16)&255;if(i+3<size)buf[i+3]=(x>>>24)&255;}
  return new Blob([buf],{type:'application/octet-stream'});
}
function runDownload(mb,done){
  var xhr=new XMLHttpRequest();xhr.open('GET','/speedtest/data?mb='+mb+'&t='+Date.now(),true);xhr.responseType='arraybuffer';xhr.cache=false;
  var t0=performance.now();
  xhr.onprogress=function(e){if(e.lengthComputable&&e.total>0){var p=Math.round(e.loaded/e.total*100);el('status').textContent='正在测试下载… '+p+'%（'+mb+' MB）';}}
  xhr.onload=function(){if(xhr.status!==200){done(new Error('下载测速失败 HTTP '+xhr.status));return;}
    var ms=performance.now()-t0;if(ms<1)ms=1;var bytes=(xhr.response&&xhr.response.byteLength)?xhr.response.byteLength:(mb*1024*1024);
    last.downBytes=Math.round(bytes/1048576);last.downMs=ms;last.down=(bytes*8)/(ms/1000);last.hasDown=true;render();done(null);};
  xhr.onerror=function(){done(new Error('下载测速网络错误'));};
  xhr.send();
}
function runUpload(mb,done){
  el('status').textContent='正在准备上传数据（'+mb+' MB）…';
  var blob=makeBlob(mb);
  var xhr=new XMLHttpRequest();xhr.open('POST','/speedtest/upload?t='+Date.now(),true);
  var t0=performance.now();
  xhr.upload.onprogress=function(e){if(e.lengthComputable&&e.total>0){var p=Math.round(e.loaded/e.total*100);el('status').textContent='正在测试上传… '+p+'%（'+mb+' MB）';}}
  xhr.onload=function(){if(xhr.status!==200){done(new Error('上传测速失败 HTTP '+xhr.status+'：'+String(xhr.responseText||'').slice(0,120)));return;}
    var ms=performance.now()-t0;if(ms<1)ms=1;var bytes=blob.size;last.upBytes=mb;last.upMs=ms;last.up=(bytes*8)/(ms/1000);last.hasUp=true;render();done(null);};
  xhr.onerror=function(){done(new Error('上传测速网络错误'));};
  xhr.send(blob);
}
el('unit').onchange=render;
el('go').onclick=function(){
  var go=el('go');go.disabled=true;setNote('');
  last.hasDown=false;last.hasUp=false;last.hasPing=false;el('downOut').textContent='…';el('upOut').textContent='…';el('pingOut').textContent='…';el('downSub').textContent='';el('upSub').textContent='';el('allSub').textContent='';
  var dmb=Number(el('dmb').value),umb=Number(el('umb').value);
  el('status').textContent='正在测试延迟…';
  measurePing(function(){
    runDownload(dmb,function(err){
      if(err){setNote(String(err.message||err));go.disabled=false;el('status').textContent='测速中断';return;}
      runUpload(umb,function(err2){
        go.disabled=false;
        if(err2){setNote(String(err2.message||err2));el('status').textContent='下载完成，上传未完成';return;}
        el('status').textContent='测速完成 ✓ 可切换上方单位查看不同表示。';
      });
    });
  });
};
</script></body></html>
""".trim()

    private fun csvCell(raw: String): String {
        val v = raw.replace("\r", " ").replace("\n", " ")
        return if (v.contains(',') || v.contains('"') || v.contains(';') || v.contains('\t')) "\"" + v.replace("\"", "\"\"") + "\"" else v
    }

    private fun writeCsv(output: OutputStream, filename: String, content: String, head: Boolean) {
        val bytes = content.toByteArray(Charsets.UTF_8)
        val hdrs = ArrayList<String>()
        hdrs.add("Content-Type: text/csv; charset=utf-8")
        hdrs.add("Content-Disposition: attachment; filename=\"$filename\"")
        hdrs.add("Cache-Control: no-store")
        hdrs.add("Content-Length: ${bytes.size}")
        writeHeaders(output, "200 OK", hdrs)
        if (!head) {
            output.write(bytes)
            output.flush()
        }
    }

    private fun buildConfigBackup(backend: AdminBackend, st: LocalStore, now: Long): String {
        val snap = backend.serverSnapshot()
        val sb = StringBuilder("{")
        sb.append("\"ok\":true,\"app\":\"LanPage\",\"version\":").append(jstr(backend.version()))
        sb.append(",\"exportedAt\":").append(now)
        sb.append(",\"server\":{")
        sb.append("\"port\":").append(snap.port)
        sb.append(",\"bindMode\":").append(jstr(snap.bindMode)).append(",\"manualIp\":").append(jstr(snap.manualIp))
        sb.append(",\"startupMode\":").append(jstr(snap.startupMode)).append(",\"autoStart\":").append(snap.autoStart)
        sb.append(",\"portalTitle\":").append(jstr(snap.portalTitle)).append(",\"portalSubtitle\":").append(jstr(snap.portalSubtitle))
        sb.append(",\"portalEnabled\":").append(snap.portalEnabled).append(",\"directoryListing\":").append(snap.directoryListing)
        sb.append(",\"visitorMode\":").append(jstr(snap.visitorMode)).append(",\"logLimit\":").append(snap.logLimit)
        sb.append(",\"httpsEnabled\":").append(snap.httpsEnabled).append(",\"httpsPort\":").append(snap.httpsPort).append(",\"httpsRedirect\":").append(snap.httpsRedirect)
        sb.append(",\"customDomains\":").append(jstr(snap.customDomains)).append(",\"portalAnnouncement\":").append(jstr(snap.portalAnnouncement))
        sb.append(",\"portalFooter\":").append(jstr(snap.portalFooter)).append(",\"portalTheme\":").append(jstr(snap.portalTheme))
        sb.append(",\"globalRateLimit\":").append(snap.globalRateLimit).append(",\"storeWriteLimit\":").append(snap.storeWriteLimit)
        sb.append(",\"loginMaxFails\":").append(snap.loginMaxFails).append(",\"loginLockMinutes\":").append(snap.loginLockMinutes)
        sb.append(",\"sessionTimeoutMinutes\":").append(snap.sessionTimeoutMinutes).append(",\"frameProtect\":").append(snap.frameProtect)
        sb.append(",\"logKeepDays\":").append(snap.logKeepDays).append(",\"speedtestEnabled\":").append(snap.speedtestEnabled)
        sb.append(",\"healthzEnabled\":").append(snap.healthzEnabled).append(",\"workerThreads\":").append(snap.workerThreads)
        sb.append(",\"rateLimitExempt\":").append(jstr(snap.rateLimitExempt)).append(",\"maxConnPerIp\":").append(snap.maxConnPerIp)
        sb.append(",\"autoBanEnabled\":").append(snap.autoBanEnabled).append(",\"autoBanThreshold\":").append(snap.autoBanThreshold)
        sb.append(",\"autoBanMinutes\":").append(snap.autoBanMinutes).append(",\"dailyStopTime\":").append(jstr(snap.dailyStopTime))
        sb.append(",\"idleStopMinutes\":").append(snap.idleStopMinutes).append(",\"lowSpaceMb\":").append(snap.lowSpaceMb)
        sb.append("},\"sites\":[")
        for ((i, site) in backend.sitesSnapshot().withIndex()) {
            if (i > 0) sb.append(',')
            val o = st.siteOptions?.get(site.id)
            sb.append("{\"id\":").append(jstr(site.id)).append(",\"slug\":").append(jstr(site.slug)).append(",\"title\":").append(jstr(site.title))
            sb.append(",\"entry\":").append(if (site.entry == null) "null" else jstr(site.entry!!)).append(",\"entryDownload\":").append(site.entryDownload)
                .append(",\"dataEnabled\":").append(site.dataEnabled)
            if (o != null) {
                sb.append(",\"options\":{").append("\"enabled\":").append(o.enabled).append(",\"maintenance\":").append(o.maintenance)
                sb.append(",\"passwordSet\":").append(o.passwordSet).append(",\"redirectUrl\":").append(jstr(o.redirectUrl))
                sb.append(",\"cacheSeconds\":").append(o.cacheSeconds).append(",\"allowDownload\":").append(o.allowDownload)
                sb.append(",\"allowlistOnly\":").append(o.allowlistOnly).append(",\"hourlyLimit\":").append(o.hourlyLimit)
                sb.append(",\"expiresAt\":").append(o.expiresAt).append(",\"openFrom\":").append(jstr(o.openFrom)).append(",\"openTo\":").append(jstr(o.openTo))
                sb.append(",\"dailyBytesLimit\":").append(o.dailyBytesLimit).append(",\"aliases\":[")
                for ((j, a) in o.aliases.withIndex()) { if (j > 0) sb.append(','); sb.append(jstr(a)) }
                sb.append("],\"blockedExts\":[")
                for ((j, a) in o.blockedExts.withIndex()) { if (j > 0) sb.append(','); sb.append(jstr(a)) }
                sb.append("],\"hidePatterns\":[")
                for ((j, a) in o.hidePatterns.withIndex()) { if (j > 0) sb.append(','); sb.append(jstr(a)) }
                sb.append("],\"hotlinkProtect\":").append(o.hotlinkProtect).append(",\"allowedReferers\":[")
                for ((j, a) in o.allowedReferers.withIndex()) { if (j > 0) sb.append(','); sb.append(jstr(a)) }
                sb.append("],\"forceDownloadAll\":").append(o.forceDownloadAll).append(",\"forceListing\":").append(o.forceListing).append(",\"noListing\":").append(o.noListing)
                sb.append(",\"maxFileMb\":").append(o.maxFileMb).append(",\"totalLimit\":").append(o.totalLimit).append("}")
            }
            sb.append('}')
        }
        sb.append("],\"visitors\":[")
        for ((i, v) in st.visitors.snapshot().withIndex()) {
            if (i > 0) sb.append(',')
            sb.append("{\"name\":").append(jstr(v.name)).append(",\"pattern\":").append(jstr(v.pattern)).append(",\"note\":").append(jstr(v.note)).append('}')
        }
        sb.append("],\"blocks\":[")
        for ((i, b) in st.blocks.snapshot().withIndex()) {
            if (i > 0) sb.append(',')
            sb.append("{\"name\":").append(jstr(b.name)).append(",\"pattern\":").append(jstr(b.pattern)).append(",\"note\":").append(jstr(b.note)).append('}')
        }
        sb.append("],\"tickets\":[")
        for ((i, t) in st.tickets.snapshot().withIndex()) {
            if (i > 0) sb.append(',')
            sb.append("{\"label\":").append(jstr(t.label)).append(",\"token\":").append(jstr(t.token)).append(",\"site\":").append(jstr(t.site))
                .append(",\"expiresAt\":").append(t.expiresAt).append(",\"maxUses\":").append(t.maxUses).append(",\"uses\":").append(t.uses)
                .append(",\"revoked\":").append(t.revoked).append('}')
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun buildDiagBundle(backend: AdminBackend, st: LocalStore, now: Long): String {
        val live = liveStats()
        val dev = backend.deviceInfo()
        val snap = backend.serverSnapshot()
        val sb = StringBuilder("{")
        sb.append("\"ok\":true,\"generatedAt\":").append(now)
        sb.append(",\"app\":{\"name\":\"轻页 LanPage\",\"version\":").append(jstr(backend.version()))
        sb.append(",\"android\":\"Android\",\"nativeJni\":").append(dev.nativeLoaded).append("}")
        sb.append(",\"runtime\":{\"uptimeSec\":").append(live.uptimeSec).append(",\"startedAt\":").append(live.startedAt)
        sb.append(",\"activeConnections\":").append(live.activeConnections).append(",\"totalConnections\":").append(live.totalConnections)
        sb.append(",\"sentBytes\":").append(live.sentBytes).append(",\"cacheFiles\":").append(live.cacheFiles).append(",\"cacheBytes\":").append(live.cacheBytes)
        sb.append(",\"keepAliveReused\":").append(live.keepAliveReused).append(",\"gzipSavedBytes\":").append(live.gzipSavedBytes)
        sb.append(",\"autoBans\":").append(live.autoBans.size).append("}")
        sb.append(",\"device\":{\"batteryPercent\":").append(dev.batteryPercent).append(",\"charging\":").append(dev.charging)
        sb.append(",\"diskFreeBytes\":").append(dev.diskFreeBytes).append(",\"diskTotalBytes\":").append(dev.diskTotalBytes).append("}")
        sb.append(",\"server\":{\"port\":").append(snap.port).append(",\"bindMode\":").append(jstr(snap.bindMode))
        sb.append(",\"httpsEnabled\":").append(snap.httpsEnabled).append(",\"httpsPort\":").append(snap.httpsPort)
        sb.append(",\"workerThreads\":").append(snap.workerThreads).append(",\"visitorMode\":").append(jstr(snap.visitorMode)).append("}")
        sb.append(",\"sites\":[")
        for ((i, m) in mounts.withIndex()) {
            if (i > 0) sb.append(',')
            val files = try { m.content.listFiles().size } catch (_: Throwable) { -1 }
            sb.append("{\"slug\":").append(jstr(m.slug)).append(",\"origin\":").append(jstr(m.origin))
                .append(",\"available\":").append(m.available).append(",\"files\":").append(files).append("}")
        }
        sb.append("],\"storage\":{\"visitors\":").append(st.visitors.snapshot().size)
        sb.append(",\"blocks\":").append(st.blocks.snapshot().size).append(",\"tickets\":").append(st.tickets.snapshot().size)
        sb.append(",\"audit\":").append(st.audit.snapshot().size).append("}")
        sb.append(",\"selfCheck\":{")
        val dev2 = dev
        val lowSpace = snap.lowSpaceMb > 0 && dev2.diskTotalBytes > 0 && dev2.diskFreeBytes < snap.lowSpaceMb.toLong() * 1024L * 1024L
        sb.append("\"lowSpace\":").append(lowSpace).append(",\"lowSpaceMb\":").append(snap.lowSpaceMb)
        sb.append(",\"https\":").append(snap.httpsEnabled).append(",\"nativeLoaded\":").append(dev2.nativeLoaded)
        sb.append(",\"siteCount\":").append(mounts.size).append(",\"allSitesAvailable\":").append(mounts.all { it.available }).append("}")
        sb.append("}")
        return sb.toString()
    }

    private fun boundPortOr(fallback: Int): Int = boundPort.takeIf { it > 0 } ?: fallback

    private fun hostOnly(host: String?): String {
        val h = host?.trim().orEmpty()
        if (h.isEmpty()) return ""
        if (h.startsWith("[")) {
            val end = h.indexOf(']')
            return if (end > 0) h.substring(0, end + 1) else h
        }
        return h.substringBefore(':')
    }

    private fun portalTheme(): String {
        val theme = admin?.portalConfig()?.theme ?: "green"
        return if (theme in PORTAL_THEMES) theme else "green"
    }

    // ---------------------------------------------------------------------
    // Portal
    // ---------------------------------------------------------------------

    private fun effectivePortalTitle(): String {
        val pc = admin?.portalConfig()
        val configured = pc?.title
        return if (!configured.isNullOrBlank()) configured else portalTitle
    }

    private fun effectivePortalSubtitle(): String {
        val pc = admin?.portalConfig()
        return pc?.subtitle ?: DEFAULT_PORTAL_SUBTITLE
    }

    private fun sendPortal(output: OutputStream, head: Boolean) {
        val pc = admin?.portalConfig()
        val visible = mounts.filter { it.opts.enabled && !it.opts.portalHidden && it.available }
        // 2.5.0: today's per-site heat (from the retained request log) + online devices + total visits.
        val snap = store?.analytics?.snapshot()
        val heat = HashMap<String, Int>()
        val todayKey = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date())
        val dayStart = try {
            SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).parse(todayKey)?.time ?: 0L
        } catch (_: Throwable) {
            0L
        }
        for (e in snap?.recent ?: emptyList()) {
            if (e.site.isNotEmpty() && e.ts >= dayStart) heat[e.site] = (heat[e.site] ?: 0) + 1
        }
        val html = WebPages.portal(
            title = effectivePortalTitle(),
            subtitle = effectivePortalSubtitle(),
            announcement = pc?.announcement ?: "",
            customFooter = pc?.footer ?: "",
            list = visible,
            showAdminLink = admin != null && adminAssets != null,
            showTrustLink = admin?.tlsInfo() != null,
            theme = portalTheme(),
            accent = portalAccentColor(),
            heat = heat,
            onlineNow = onlineCount(),
            totalRequests = snap?.totalRequests ?: 0L
        )
        writeSimple(output, "200 OK", html.toByteArray(Charsets.UTF_8), "text/html; charset=utf-8", listOf("Cache-Control: no-store"), head)
    }

    private fun onlineCount(): Int {
        val now = System.currentTimeMillis()
        var n = 0
        for (v in ipLastSeen.values) if (now - v <= 60_000L) n++
        return n
    }

    // ---------------------------------------------------------------------
    // Site headers / notices / custom 404
    // ---------------------------------------------------------------------

    private fun siteHeaders(mount: SiteMount?, base: List<String> = emptyList()): List<String> {
        val list = ArrayList<String>(base)
        if (mount != null) {
            if (mount.opts.noindex) list.add("X-Robots-Tag: noindex, nofollow")
            for (h in mount.opts.customHeaders) list.add("${h.name}: ${h.value}")
        }
        if (admin?.frameProtect() == true) list.add("X-Frame-Options: SAMEORIGIN")
        return list
    }

    private fun sendNotice(
        output: OutputStream,
        statusLine: String,
        code: String,
        heading: String,
        message: String,
        head: Boolean,
        mount: SiteMount? = null,
        blocked: Boolean = false,
        extraHeaders: List<String> = emptyList()
    ) {
        val html = WebPages.notice(code, heading, message, portalTheme())
        val headers = ArrayList<String>(extraHeaders)
        if (mount != null) {
            headers.addAll(siteHeaders(mount))
        } else if (blocked) {
            headers.add("X-Frame-Options: DENY")
        } else if (admin?.frameProtect() == true) {
            headers.add("X-Frame-Options: DENY")
        }
        writeSimple(output, statusLine, html.toByteArray(Charsets.UTF_8), "text/html; charset=utf-8", headers, head, cacheControl = "no-store")
    }

    /** Serves the site's custom 404 page (still with HTTP 404) when configured; returns false otherwise. */
    private fun sendSiteMiss(output: OutputStream, mount: SiteMount, head: Boolean): Boolean {
        val rel = mount.opts.custom404
        if (rel.isNotEmpty()) {
            val st = try {
                mount.content.stat(rel)
            } catch (_: Throwable) {
                null
            }
            if (st != null && !st.isDirectory) {
                sendFile(output, mount, rel, st.size, null, head, forceInline = true, statusOverride = "404 Not Found")
                return true
            }
        }
        sendError(output, 404, "Not Found", head, if (mount.opts.customHeaders.isEmpty()) emptyList() else siteHeaders(mount))
        return false
    }

    // ---------------------------------------------------------------------
    // Static files, range, download and directory listing
    // ---------------------------------------------------------------------

    private fun inlineContentType(rel: String, opts: SiteOptions? = null): String {
        if (isHtmlPath(rel)) return "text/html; charset=utf-8"
        // 2.5.0 custom MIME overrides (ext=mime rules) take precedence over built-ins.
        if (opts != null && opts.mimeOverrides.isNotEmpty()) {
            val ext = rel.substringAfterLast('/').substringAfterLast('.', "").lowercase(Locale.ROOT)
            if (ext.isNotEmpty()) {
                for (rule in opts.mimeOverrides) {
                    val i = rule.indexOf('=')
                    if (i > 0 && rule.substring(0, i) == ext) {
                        val m = rule.substring(i + 1)
                        if (m.startsWith("text/") && !m.contains("charset")) return "$m; charset=utf-8"
                        return m
                    }
                }
            }
        }
        val native = NativeCore.mimeType(rel)
        val lower = native.lowercase(Locale.ROOT)
        if (isTextPath(rel)) {
            if (lower.isEmpty() || lower == "application/octet-stream") return "text/plain; charset=utf-8"
            if (lower.startsWith("text/") && !lower.contains("charset")) return "$native; charset=utf-8"
            return native
        }
        if (lower == "image/svg+xml" || lower == "application/xml") return if (lower.contains("charset")) native else "$native; charset=utf-8"
        return native
    }

    private fun asciiFallbackName(name: String): String {
        val sb = StringBuilder()
        for (ch in name) {
            if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '.' || ch == '-' || ch == '_') sb.append(ch)
            else if (ch == ' ') sb.append('_')
            else sb.append('_')
        }
        val cleaned = sb.toString().trim('_', '.')
        return if (cleaned.isEmpty()) "download.bin" else cleaned.take(120)
    }

    private fun contentDisposition(name: String): String {
        val encoded = percentEncode(name, allowSlash = false)
        return "attachment; filename=\"${asciiFallbackName(name)}\"; filename*=UTF-8''$encoded"
    }

    private fun isCompressibleMime(mime: String): Boolean {
        val m = mime.lowercase(Locale.ROOT)
        return m.startsWith("text/") || m.contains("javascript") || m.contains("json") || m.contains("xml") || m.contains("svg")
    }

    private fun readContentBytes(content: SiteContent, rel: String, total: Long): ByteArray? {
        if (total < 0L || total > MAX_CACHED_FILE) return null
        val input = try {
            content.open(rel, 0L)
        } catch (_: Throwable) {
            null
        } ?: return null
        try {
            input.use { ins ->
                val out = ByteArrayOutputStream(total.toInt().coerceAtLeast(16))
                val buf = ByteArray(32 * 1024)
                var left = total
                while (left > 0) {
                    val n = ins.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    left -= n
                }
                return if (left == 0L) out.toByteArray() else null
            }
        } catch (_: Throwable) {
            return null
        }
    }

    private fun sendFile(
        output: OutputStream,
        mount: SiteMount,
        rel: String,
        total: Long,
        rangeHeader: String?,
        head: Boolean,
        forceDownload: Boolean = false,
        forceInline: Boolean = false,
        statusOverride: String? = null,
        queueTicket: String? = null,
        clientIp: String = ""
    ) {
        val opts = mount.opts
        val attach = if (forceInline) false else (opts.forceDownloadAll || forceDownload || WebPages.willAttach(rel, total))
        val mime = if (attach) "application/octet-stream" else inlineContentType(rel, mount.opts)
        val track = output as? TrackOutputStream
        val meta = try {
            mount.content.stat(rel)
        } catch (_: Throwable) {
            null
        }
        val lastMod = meta?.lastModified ?: 0L
        val baseHeaders = ArrayList<String>()
        baseHeaders.add("Content-Type: $mime")
        baseHeaders.add("X-Content-Type-Options: nosniff")
        if (attach) baseHeaders.add("Content-Disposition: ${contentDisposition(rel.substringAfterLast('/'))}")
        baseHeaders.addAll(siteHeaders(mount))
        val cache = if (statusOverride != null) "no-cache"
        else if (opts.cacheSeconds > 0) "public, max-age=${opts.cacheSeconds}" else "no-cache"

        if (statusOverride != null || total < 0L) {
            val status = statusOverride ?: "200 OK"
            val hdrs = ArrayList<String>(baseHeaders)
            hdrs.add("Cache-Control: $cache")
            if (total < 0L) hdrs.add("Accept-Ranges: none") else hdrs.add("Content-Length: $total")
            disableKeepAlive(output)
            writeHeaders(output, status, hdrs)
            if (!head) copyFromContent(mount.content, rel, output, 0L, if (total < 0L) -1L else total)
            return
        }

        val etag = "\"" + java.lang.Long.toHexString(total) + "-" + java.lang.Long.toHexString(lastMod) + "-" + Integer.toHexString(rel.hashCode()) + "\""
        baseHeaders.add("ETag: $etag")
        if (lastMod > 0L) baseHeaders.add("Last-Modified: ${httpDate(lastMod)}")

        if (rangeHeader.isNullOrBlank() && track != null) {
            val inm = track.ifNoneMatch
            var notModified = false
            if (!inm.isNullOrBlank()) {
                val tokens = inm.split(',').map { it.trim() }
                notModified = tokens.any { it == "*" || it.removePrefix("W/") == etag }
            } else if (lastMod > 0L && track.ifModifiedSince >= 0L) {
                notModified = (lastMod / 1000L) <= (track.ifModifiedSince / 1000L)
            }
            if (notModified) {
                val hdrs = ArrayList<String>(baseHeaders)
                hdrs.add("Content-Length: 0")
                hdrs.add("Cache-Control: $cache")
                writeHeaders(output, "304 Not Modified", hdrs)
                return
            }
        }

        val wantGzip = track != null && track.acceptGzip && !attach && rangeHeader.isNullOrBlank() &&
            isCompressibleMime(mime) && total in 1024L..(8L * 1024L * 1024L)
        val cacheKey = mount.id + "|" + rel + "|" + total + "|" + lastMod
        if (rangeHeader.isNullOrBlank() && total <= MAX_CACHED_FILE && opts.maxFileMb == 0) {
            var bytes = cacheGet(cacheKey)
            if (bytes == null) {
                bytes = readContentBytes(mount.content, rel, total)
                if (bytes != null) cachePut(cacheKey, bytes)
            }
            if (bytes != null) {
                var payload = bytes
                val hdrs = ArrayList<String>(baseHeaders)
                hdrs.add("Cache-Control: $cache")
                hdrs.add("Accept-Ranges: bytes")
                if (wantGzip) {
                    val gzKey = cacheKey + "|gz"
                    var gz = cacheGet(gzKey)
                    if (gz == null) {
                        try {
                            val bos = ByteArrayOutputStream(bytes.size / 2 + 64)
                            GZIPOutputStream(bos).use { it.write(bytes) }
                            val candidate = bos.toByteArray()
                            if (candidate.size < bytes.size) {
                                gz = candidate
                                cachePut(gzKey, candidate)
                            }
                        } catch (_: Throwable) {
                        }
                    }
                    if (gz != null) {
                        payload = gz
                        hdrs.add("Content-Encoding: gzip")
                        hdrs.add("Vary: Accept-Encoding")
                        gzipSavedTotal.addAndGet((bytes.size - gz.size).toLong())
                    }
                }
                hdrs.add("Content-Length: ${payload.size}")
                writeHeaders(output, "200 OK", hdrs)
                if (!head && payload.isNotEmpty()) {
                    output.write(payload)
                    output.flush()
                }
                return
            }
        }

        if (wantGzip) {
            val plain = readContentBytesAny(mount.content, rel, total)
            if (plain != null) {
                try {
                    val bos = ByteArrayOutputStream(plain.size / 2 + 64)
                    GZIPOutputStream(bos).use { it.write(plain) }
                    val gz = bos.toByteArray()
                    if (gz.size < plain.size) {
                        val hdrs = ArrayList<String>(baseHeaders)
                        hdrs.add("Cache-Control: $cache")
                        hdrs.add("Accept-Ranges: bytes")
                        hdrs.add("Content-Encoding: gzip")
                        hdrs.add("Vary: Accept-Encoding")
                        hdrs.add("Content-Length: ${gz.size}")
                        gzipSavedTotal.addAndGet((plain.size - gz.size).toLong())
                        writeHeaders(output, "200 OK", hdrs)
                        if (!head) {
                            output.write(gz)
                            output.flush()
                        }
                        return
                    }
                } catch (_: Throwable) {
                }
            }
        }

        // 3.6.0: large-file adaptive concurrency / waiting queue (only plain GET downloads;
        // Range requests are left alone so media seeking and resumable downloads still work).
        val ds = try { admin?.downloadSettings() ?: DownloadSettings() } catch (_: Throwable) { DownloadSettings() }
        var lease: DownloadLease? = null
        if (attach && !head && statusOverride == null && rangeHeader.isNullOrBlank() && total >= ds.thresholdBytes && ds.enabled) {
            val maxC = DownloadRules.maxConcurrentFor(total, ds.uplinkMbps)
            val key = mount.id + "|" + rel
            val track = output as? TrackOutputStream
            val slot = downloadQueue.acquire(
                key = key, ip = clientIp, rawTicket = queueTicket, totalBytes = total,
                fileName = rel.substringAfterLast('/'), site = mount.slug, siteTitle = mount.title, path = rel,
                maxConcurrent = maxC, uplinkMbps = ds.uplinkMbps, progress = { track?.bodyBytes ?: 0L }
            )
            if (slot is DownloadSlot.Queued) {
                sendDownloadWaitPage(output, mount, rel, total, slot, head)
                return
            }
            lease = (slot as DownloadSlot.Granted).lease
        }
        try {
            when (val range = parseRange(rangeHeader, total)) {
                is RangeResult.Unsatisfiable -> {
                    writeHeaders(
                        output, "416 Range Not Satisfiable",
                        baseHeaders + listOf(
                            "Content-Range: bytes */$total",
                            "Accept-Ranges: bytes",
                            "Content-Length: 0"
                        )
                    )
                }
                is RangeResult.Valid -> {
                    val length = range.end - range.start + 1
                    writeHeaders(
                        output, "206 Partial Content",
                        baseHeaders + listOf(
                            "Accept-Ranges: bytes",
                            "Content-Range: bytes ${range.start}-${range.end}/$total",
                            "Content-Length: $length",
                            "Cache-Control: $cache"
                        )
                    )
                    if (!head) sendFileRange(mount.content, rel, output, range.start, length)
                }
                RangeResult.None -> {
                    writeHeaders(
                        output, "200 OK",
                        baseHeaders + listOf(
                            "Accept-Ranges: bytes",
                            "Content-Length: $total",
                            "Cache-Control: $cache"
                        )
                    )
                    if (!head) sendFileRange(mount.content, rel, output, 0L, total)
                }
            }
        } finally {
            lease?.release()
        }
    }

    private fun sendDownloadWaitPage(output: OutputStream, mount: SiteMount, rel: String, total: Long, slot: DownloadSlot.Queued, head: Boolean) {
        val html = WebPages.downloadWaitPage(
            mount.title, mount.slug, rel, total, slot.ticket, slot.position, slot.ahead,
            slot.waitingCount, slot.maxConcurrent, slot.estWaitSec, portalTheme()
        )
        writeSimple(
            output, "202 Accepted", html.toByteArray(Charsets.UTF_8), "text/html; charset=utf-8",
            siteHeaders(mount, listOf("Cache-Control: no-store", "X-LanPage-Queue: waiting")), head
        )
    }

    private fun readContentBytesAny(content: SiteContent, rel: String, total: Long): ByteArray? {
        if (total < 0L || total > 8L * 1024L * 1024L) return null
        val input = try {
            content.open(rel, 0L)
        } catch (_: Throwable) {
            null
        } ?: return null
        return try {
            input.use { it.readBytes() }
        } catch (_: Throwable) {
            null
        }
    }

    /** Sends [length] bytes at [offset], using FileChannel.transferTo (zero-copy) for on-disk files. */
    private fun sendFileRange(content: SiteContent, rel: String, output: OutputStream, offset: Long, length: Long) {
        if (length <= 0L) return
        val file = content.fileFor(rel)
        if (file != null && file.isFile) {
            try {
                RandomAccessFile(file, "r").use { raf ->
                    val channel = raf.channel
                    val target = Channels.newChannel(output)
                    var pos = offset
                    var left = length
                    while (left > 0L) {
                        val n = channel.transferTo(pos, left, target)
                        if (n <= 0L) break
                        pos += n
                        left -= n
                    }
                    output.flush()
                    if (left <= 0L) return
                }
            } catch (_: Throwable) {
            }
        }
        copyFromContent(content, rel, output, offset, length)
    }

    private fun copyFromContent(content: SiteContent, rel: String, output: OutputStream, offset: Long, length: Long) {
        if (length == 0L) return
        val input: InputStream = try {
            content.open(rel, offset)
        } catch (_: Throwable) {
            null
        } ?: return
        input.use { ins ->
            val buffer = ByteArray(128 * 1024)
            var remaining = length
            while (true) {
                if (length >= 0 && remaining <= 0L) break
                val want = if (length < 0) buffer.size else minOf(remaining, buffer.size.toLong()).toInt()
                val read = try {
                    ins.read(buffer, 0, want)
                } catch (_: Throwable) {
                    -1
                }
                if (read <= 0) break
                output.write(buffer, 0, read)
                if (length >= 0) remaining -= read
            }
        }
        output.flush()
    }

    private fun sendDirectoryListing(
        output: OutputStream,
        mount: SiteMount,
        rel: String,
        displayPath: String,
        head: Boolean,
        sortBy: String = "",
        order: String = "",
        filterQuery: String = ""
    ) {
        val rawEntries = try {
            mount.content.children(rel) ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
        val opts = mount.opts
        val visible = rawEntries.filter { entry ->
            val name = entry.name
            if (name.isEmpty() || name.startsWith(".") || name.contains('/') || name.contains('\\')) return@filter false
            if (opts.hidePatterns.isNotEmpty() && opts.hidePatterns.any { SiteOptionsRules.globMatch(it, name) }) return@filter false
            if (opts.blockedExts.isNotEmpty() && !entry.isDirectory) {
                val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (ext.isNotEmpty() && ext in opts.blockedExts) return@filter false
            }
            val childRel = if (rel.isEmpty()) name else "$rel/$name"
            NativeCore.isSafeRelativePath(childRel)
        }.let { list ->
            val sort = sortBy.trim().lowercase(Locale.ROOT)
            val desc = order.trim().lowercase(Locale.ROOT) in setOf("desc", "down", "reverse")
            val base = when (sort) {
                "size" -> compareBy<ContentEntry> { it.size }.thenBy { it.name.lowercase(Locale.ROOT) }
                "time" -> compareBy<ContentEntry> { it.lastModified }.thenBy { it.name.lowercase(Locale.ROOT) }
                else -> compareBy<ContentEntry> { it.name.lowercase(Locale.ROOT) }
            }
            val ordered = if (desc) list.sortedWith(base.reversed()) else list.sortedWith(base)
            ordered.sortedWith(compareBy<ContentEntry> { !it.isDirectory })
        }

        // 2.5.0: cap the number of rendered entries + show per-folder file count / total size.
        val maxList = mount.opts.maxListing.coerceIn(50, 5000)
        val totalCount = visible.size
        val shown = if (visible.size > maxList) visible.subList(0, maxList) else visible
        val summaries = dirSummaries(mount, rel)
        val html = WebPages.directory(
            mount.title, displayPath, rel, shown, mount.opts.allowDownload, portalTheme(), sortBy, order,
            filterQuery = filterQuery, totalCount = totalCount, dirSummaries = summaries,
            injectHtml = mount.opts.injectHtml, accent = portalAccentColor()
        )
        writeSimple(
            output, "200 OK", html.toByteArray(Charsets.UTF_8), "text/html; charset=utf-8",
            siteHeaders(mount), head
        )
    }

    /** 2.5.0: file count + total bytes for each direct child folder (cached briefly per mount). */
    private fun dirSummaries(mount: SiteMount, rel: String): Map<String, DirSummary> {
        val key = mount.id + "|" + rel
        val now = System.currentTimeMillis()
        val cached = dirSummaryCache[key]
        if (cached != null && now - cached.first < 15_000L) return cached.second
        val map = HashMap<String, DirSummary>()
        try {
            val all = mount.content.listFiles()
            val prefix = if (rel.isEmpty()) "" else "$rel/"
            for (e in all) {
                if (e.isDirectory || !e.rel.startsWith(prefix)) continue
                val rest = e.rel.substring(prefix.length)
                val idx = rest.indexOf('/')
                if (idx <= 0) continue
                val first = rest.substring(0, idx)
                val cur = map[first] ?: DirSummary(0, 0L)
                map[first] = DirSummary(cur.files + 1, cur.bytes + e.size)
            }
        } catch (_: Throwable) {
        }
        dirSummaryCache[key] = Pair(now, map)
        return map
    }

    /** Streams a directory as a ZIP archive on the fly (no temp file, works for SAF in-place sites too). */
    private fun sendDirectoryZip(output: OutputStream, mount: SiteMount, rel: String, head: Boolean) {
        if (mount.opts.forceDownloadAll || !mount.opts.allowDownload) {
            metaZipDenied(output, mount, head)
            return
        }
        val all = try {
            mount.content.listFiles()
        } catch (_: Throwable) {
            emptyList()
        }
        val prefix = if (rel.isEmpty()) "" else "$rel/"
        val files = all.filter { f ->
            f.rel.isNotEmpty() && !f.isDirectory && f.rel.startsWith(prefix) &&
                f.rel.split('/').none { seg -> seg.startsWith(".") || (mount.opts.hidePatterns.isNotEmpty() && mount.opts.hidePatterns.any { SiteOptionsRules.globMatch(it, seg) }) }
        }
        if (files.size > 2000 || files.sumOf { maxOf(0L, it.size) } > 4L * 1024L * 1024L * 1024L) {
            sendNotice(
                output, "413 Payload Too Large", "413", "目录太大，无法在线打包",
                "在线打包最多 2000 个文件、合计 4 GB；请改为逐个下载文件。", head, mount = mount
            )
            return
        }
        val folderName = if (rel.isEmpty()) mount.slug else rel.substringAfterLast('/')
        val zipName = "$folderName.zip"
        val hdrs = ArrayList<String>()
        hdrs.add("Content-Type: application/zip")
        hdrs.add("Content-Disposition: ${contentDisposition(zipName)}")
        hdrs.add("Cache-Control: no-store")
        hdrs.add("X-Content-Type-Options: nosniff")
        hdrs.addAll(siteHeaders(mount))
        disableKeepAlive(output)
        writeHeaders(output, "200 OK", hdrs)
        if (head) return
        try {
            ZipOutputStream(output, Charsets.UTF_8).use { zos ->
                val buf = ByteArray(128 * 1024)
                for (f in files) {
                    val entryName = f.rel.removePrefix(prefix)
                    if (entryName.isEmpty()) continue
                    zos.putNextEntry(ZipEntry(entryName))
                    val ins = try {
                        mount.content.open(f.rel, 0L)
                    } catch (_: Throwable) {
                        null
                    }
                    if (ins != null) {
                        ins.use { input ->
                            while (true) {
                                val n = try {
                                    input.read(buf)
                                } catch (_: Throwable) {
                                    -1
                                }
                                if (n <= 0) break
                                zos.write(buf, 0, n)
                            }
                        }
                    }
                    zos.closeEntry()
                }
                zos.finish()
            }
            output.flush()
        } catch (_: Throwable) {
        }
    }

    private fun metaZipDenied(output: OutputStream, mount: SiteMount, head: Boolean) {
        sendNotice(
            output, "403 Forbidden", "403", "该站点不允许下载文件",
            "站点「${mount.title}」关闭了文件下载或设置为强制单文件下载，不能在线打包下载。", head, mount = mount
        )
    }

    // ---------------------------------------------------------------------
    // Site password unlock
    // ---------------------------------------------------------------------

    private fun siteCookieName(slug: String): String = "lanpage_site_$slug"

    private fun isSiteUnlocked(cookieHeader: String?, slug: String): Boolean {
        val token = cookieValue(cookieHeader, siteCookieName(slug)) ?: return false
        val now = System.currentTimeMillis()
        synchronized(adminLock) {
            val key = "$slug|$token"
            val expiry = siteUnlockTokens[key] ?: return false
            if (expiry < now) {
                siteUnlockTokens.remove(key)
                return false
            }
            siteUnlockTokens[key] = now + SITE_COOKIE_TTL_MS
            return true
        }
    }

    // ---------------------------------------------------------------------
    // 3.9.0 网盘式提取码
    // ---------------------------------------------------------------------

    private fun extractCookieName(slug: String): String = "lanpage_ex_$slug"

    private fun extractSession(cookieHeader: String?, slug: String): ExtractSession? {
        val token = cookieValue(cookieHeader, extractCookieName(slug)) ?: return null
        val now = System.currentTimeMillis()
        synchronized(adminLock) {
            val key = "$slug|$token"
            val session = siteExtractTokens[key] ?: return null
            if (session.expiresAt < now) {
                siteExtractTokens.remove(key)
                return null
            }
            val refreshed = session.copy(expiresAt = now + SITE_COOKIE_TTL_MS)
            siteExtractTokens[key] = refreshed
            return refreshed
        }
    }

    /** 提取成功后落到哪个地址：文件直接到文件；文件夹优先进入其中的 index.html。 */
    private fun extractLandingUrl(mount: SiteMount, rawTarget: String): String {
        val target = rawTarget.trim('/')
        if (target.isEmpty()) return "/${mount.slug}/"
        val st = try { mount.content.stat(target) } catch (_: Throwable) { null }
        if (st != null && st.isDirectory) {
            for (name in listOf("index.html", "index.htm")) {
                val idxRel = "$target/$name"
                val idx = try { mount.content.stat(idxRel) } catch (_: Throwable) { null }
                if (idx != null && !idx.isDirectory) return "/${mount.slug}/" + percentEncodePath(idxRel)
            }
            return "/${mount.slug}/" + percentEncodePath(target) + "/"
        }
        return "/${mount.slug}/" + percentEncodePath(target)
    }

    // ---------------------------------------------------------------------
    // 3.10.0 一次性表单链接（UUID 后缀）
    // ---------------------------------------------------------------------

    private fun formLinkJson(l: FormLink): String {
        val sb = StringBuilder()
        sb.append("{\"id\":").append(jstr(l.id))
            .append(",\"siteId\":").append(jstr(l.siteId))
            .append(",\"slug\":").append(jstr(l.slug))
            .append(",\"label\":").append(jstr(l.label))
            .append(",\"landing\":").append(jstr(l.landing))
            .append(",\"state\":").append(jstr(l.state))
            .append(",\"createdAt\":").append(l.createdAt)
            .append(",\"expiresAt\":").append(l.expiresAt)
            .append(",\"openedAt\":").append(l.openedAt)
            .append(",\"closedAt\":").append(l.closedAt)
            .append(",\"openedIp\":").append(jstr(l.openedIp))
            .append('}')
        return sb.toString()
    }

    private fun formBeaconScript(closeUrl: String): String =
        "<script>(function(){var sent=false;function bye(){if(sent)return;sent=true;var u=" + jstr(closeUrl) +
            ";try{if(navigator.sendBeacon){navigator.sendBeacon(u);return;}}catch(e){}" +
            "try{var x=new XMLHttpRequest();x.open('POST',u,false);x.send();}catch(e){}}" +
            "window.addEventListener('pagehide',bye);window.addEventListener('beforeunload',bye);})();</script>"

    private fun isFormTopLevel(method: String, secDest: String, secMode: String, acceptHeader: String, subRel: String): Boolean {
        if (method != "GET" && method != "HEAD") return false
        val dest = secDest.lowercase(Locale.ROOT)
        val mode = secMode.lowercase(Locale.ROOT)
        if (dest.isNotEmpty()) return dest == "document" || dest == "iframe" || dest == "frame"
        if (mode.isNotEmpty()) return mode == "navigate"
        if (acceptHeader.lowercase(Locale.ROOT).contains("text/html")) return true
        return subRel.isEmpty() || isHtmlPath(subRel)
    }

    private fun sendFormLinkExpired(output: OutputStream, head: Boolean, meta: LogMeta) {
        meta.kind = "blocked"
        sendNotice(
            output, "410 Gone", "410", "链接已失效",
            "这个一次性表单链接已经使用过或已失效。刷新页面、离开页面或再次打开都会使链接失效；如仍需要填写，请联系分享人重新生成。",
            head
        )
    }

    private class SiteGateResult(
        val handled: Boolean,
        val formUuid: String? = null,
        val sitePrefix: String = "",
        val rel: String? = null,
        val mappedRest: Boolean = false
    )

    /** 一次性表单链接 + 提取码 / 站点口令门禁。返回 handled=true 时响应已写出；否则继续正常提供文件。 */
    private fun handleSiteAccessGates(
        output: OutputStream,
        mount: SiteMount,
        st: LocalStore?,
        restRaw: String?,
        rel0: String?,
        trailingSlash: Boolean,
        method: String,
        head: Boolean,
        postBody: ByteArray?,
        cookieHeader: String?,
        ip: String,
        ua: String,
        secFetchDest: String,
        secFetchMode: String,
        acceptHeader: String,
        meta: LogMeta
    ): SiteGateResult {
        val opts = mount.opts
        var rel = rel0
        var formUuid: String? = null
        var sitePrefix = "/${mount.slug}"
        if (rel != null) {
            val fg = resolveFormLinkGate(
                output, mount, st, rel, trailingSlash, method, head,
                cookieHeader, ip, ua, secFetchDest, secFetchMode, acceptHeader, meta
            )
            if (fg.handled) return SiteGateResult(true)
            if (fg.formUuid != null) {
                val sub = fg.subRel ?: ""
                return SiteGateResult(false, fg.formUuid, "/${mount.slug}/${fg.formUuid}", sub, true)
            }
        }
        if (opts.extractActive) {
            if (rel == "_lanpage/extract") {
                handleSiteExtract(output, mount, method, head, postBody ?: ByteArray(0), cookieHeader, ip, ua)
                return SiteGateResult(true)
            }
            if (handleExtractGate(output, mount, restRaw, rel, meta, head, cookieHeader, ip, ua)) return SiteGateResult(true)
        } else if (opts.passwordSet) {
            if (rel == "_lanpage/unlock") {
                handleSiteUnlock(output, mount, method, head, postBody ?: ByteArray(0), cookieHeader, ip, ua)
                return SiteGateResult(true)
            }
            if (!isSiteUnlocked(cookieHeader, mount.slug)) {
                meta.kind = "blocked"
                if (rel == null || rel.isEmpty() || rel.endsWith(".html") || rel.endsWith(".htm") || rel.endsWith("/")) {
                    try {
                        store?.gateLog?.add(
                            siteId = mount.id, slug = mount.slug, title = mount.title, ip = ip,
                            result = "view", reason = "打开受保护站点，显示密码输入页", ua = ua,
                            path = "/${mount.slug}/" + (rel ?: "")
                        )
                    } catch (_: Throwable) {
                    }
                }
                val html = WebPages.unlockPage(mount.title, mount.slug, null, portalTheme())
                writeSimple(
                    output, "401 Unauthorized", html.toByteArray(Charsets.UTF_8), "text/html; charset=utf-8",
                    siteHeaders(mount, listOf("Cache-Control: no-store")), head
                )
                return SiteGateResult(true)
            }
        }
        return SiteGateResult(false, formUuid, sitePrefix, rel, false)
    }

    private class FormGateResolution(val handled: Boolean, val formUuid: String? = null, val subRel: String? = null)

    private fun resolveFormLinkGate(
        output: OutputStream,
        mount: SiteMount,
        st: LocalStore?,
        rel: String,
        trailingSlash: Boolean,
        method: String,
        head: Boolean,
        cookieHeader: String?,
        ip: String,
        ua: String,
        secFetchDest: String,
        secFetchMode: String,
        acceptHeader: String,
        meta: LogMeta
    ): FormGateResolution {
        val firstSeg = rel.substringBefore('/')
        if (!FormLinkStore.isUuid(firstSeg)) return FormGateResolution(false)
        val subRel = if (rel.contains('/')) rel.substringAfter('/') else ""
        val handled = handleFormLinkGate(
            output, mount, st, firstSeg, subRel, trailingSlash, method, head,
            cookieHeader, ip, ua, secFetchDest, secFetchMode, acceptHeader, meta
        )
        if (handled) return FormGateResolution(true)
        return FormGateResolution(false, firstSeg.lowercase(Locale.ROOT), subRel)
    }

    /**
     * 返回 true 表示已经写出响应（跳转 / 失效页 / 关闭信标 / 错误）；
     * 返回 false 表示当前请求属于有效页面会话，继续按正常静态文件流程返回（路径已映射到 UUID 后面那一段）。
     */
    private fun handleFormLinkGate(
        output: OutputStream,
        mount: SiteMount,
        st: LocalStore?,
        rawUuid: String,
        subRel: String,
        trailingSlash: Boolean,
        method: String,
        head: Boolean,
        cookieHeader: String?,
        ip: String,
        ua: String,
        secFetchDest: String,
        secFetchMode: String,
        acceptHeader: String,
        meta: LogMeta
    ): Boolean {
        val links = st?.formLinks
        val uuid = rawUuid.lowercase(Locale.ROOT)
        val sessionKey = "${mount.slug}|$uuid"
        val now = System.currentTimeMillis()
        if (links == null) {
            sendFormLinkExpired(output, head, meta)
            return true
        }
        // 页面离开/刷新时由注入脚本发来的关闭信标。
        if (subRel == "_lanpage/form_close") {
            val had = synchronized(adminLock) { formSessions.remove(sessionKey) }
            if (had != null) links.markClosed(mount.id, uuid, now)
            meta.kind = "site"
            writeHeaders(output, "204 No Content", listOf("Content-Length: 0", "Connection: close"))
            return true
        }
        val link = links.findBySlug(mount.slug, uuid, now)
        if (link == null || link.siteId != mount.id) {
            sendFormLinkExpired(output, head, meta)
            return true
        }
        if (link.state == FormLink.STATE_UNUSED) {
            if (method != "GET" && method != "HEAD") {
                sendError(output, 405, "Method Not Allowed", head, listOf("Allow: GET, HEAD"))
                return true
            }
            // 先跳到规范地址（配置的落地页 / 站点入口页 / 带斜杠的根路径），这些跳转不消耗链接。
            var desired: String? = null
            if (link.landing.isNotEmpty() && subRel != link.landing) {
                desired = link.landing
            } else if (subRel.isEmpty() && !trailingSlash) {
                desired = ""
            } else if (subRel.isEmpty()) {
                val entry = mount.entry
                if (entry != null && entry.contains('/')) desired = entry
            }
            if (desired != null) {
                redirect(output, "/${mount.slug}/$uuid/" + percentEncodePath(desired), "302 Found")
                return true
            }
            val claimed = links.claimOpen(mount.id, uuid, ip, ua, now)
            if (claimed == null) {
                sendFormLinkExpired(output, head, meta)
                return true
            }
            val nonce = newToken()
            synchronized(adminLock) {
                formSessions[sessionKey] = FormSession(nonce, now, true)
            }
            val here = "/${mount.slug}/$uuid/" + (if (subRel.isEmpty()) "" else percentEncodePath(subRel))
            val cookie = "lanpage_fl=$nonce; Path=/${mount.slug}/$uuid/; HttpOnly; SameSite=Lax"
            writeHeaders(
                output, "302 Found",
                listOf(
                    "Location: $here",
                    "Set-Cookie: $cookie",
                    "Content-Length: 0",
                    "Connection: close",
                    "Cache-Control: no-store"
                )
            )
            return true
        }
        if (link.state == FormLink.STATE_ACTIVE) {
            val session = synchronized(adminLock) { formSessions[sessionKey] }
            if (session == null) {
                links.markClosed(mount.id, uuid, now)
                sendFormLinkExpired(output, head, meta)
                return true
            }
            val nonce = cookieValue(cookieHeader, "lanpage_fl")
            if (nonce == null || nonce != session.nonce) {
                // 链接已绑定到最初打开的页面；复制到别的浏览器/新标签页打开会直接失效。
                sendFormLinkExpired(output, head, meta)
                return true
            }
            val topLevel = isFormTopLevel(method, secFetchDest, secFetchMode, acceptHeader, subRel)
            if (session.firstDocumentPending) {
                if (topLevel) {
                    synchronized(adminLock) { session.firstDocumentPending = false }
                }
                return false
            }
            if (topLevel) {
                // 刷新当前页面，或点击页面里的链接 / 离开后再回来：立即失效。
                synchronized(adminLock) { formSessions.remove(sessionKey) }
                links.markClosed(mount.id, uuid, now, FormLink.STATE_CLOSED)
                sendFormLinkExpired(output, head, meta)
                return true
            }
            return false
        }
        sendFormLinkExpired(output, head, meta)
        return true
    }

    /** 返回 true 表示已经写出了响应（提取页 / 跳转 / 越权 404）；返回 false 继续正常提供文件。 */
    private fun handleExtractGate(
        output: OutputStream,
        mount: SiteMount,
        restRaw: String?,
        rel: String?,
        meta: LogMeta,
        head: Boolean,
        cookieHeader: String?,
        ip: String,
        ua: String
    ): Boolean {
        val opts = mount.opts
        val exSession = extractSession(cookieHeader, mount.slug)
        if (exSession == null) {
            meta.kind = "blocked"
            if (rel == null || rel.isEmpty() || rel.endsWith(".html") || rel.endsWith(".htm")) {
                try {
                    store?.gateLog?.add(
                        siteId = mount.id, slug = mount.slug, title = mount.title, ip = ip,
                        result = "view", reason = "打开提取页，等待输入提取码", ua = ua,
                        path = "/${mount.slug}/" + (rel ?: ""), extract = true
                    )
                } catch (_: Throwable) {
                }
            }
            val html = WebPages.extractPage(opts, mount.slug, null, portalTheme())
            writeSimple(
                output, "401 Unauthorized", html.toByteArray(Charsets.UTF_8), "text/html; charset=utf-8",
                siteHeaders(mount, listOf("Cache-Control: no-store")), head
            )
            return true
        }
        val exTarget = exSession.target.trim('/')
        if (exTarget.isEmpty()) return false
        val targetStat = try { mount.content.stat(exTarget) } catch (_: Throwable) { null }
        val targetIsFile = targetStat != null && !targetStat.isDirectory
        val reqPath = rel ?: ""
        if (targetIsFile) {
            if (restRaw == null || reqPath.isEmpty()) {
                redirect(output, "/${mount.slug}/" + percentEncodePath(exTarget))
                return true
            }
            if (reqPath != exTarget) {
                meta.kind = "miss"
                sendSiteMiss(output, mount, head)
                return true
            }
        } else {
            if (restRaw == null || reqPath.isEmpty() || reqPath == exTarget) {
                redirect(output, extractLandingUrl(mount, exTarget))
                return true
            }
            if (reqPath != exTarget && !reqPath.startsWith("$exTarget/")) {
                meta.kind = "miss"
                sendSiteMiss(output, mount, head)
                return true
            }
        }
        return false
    }

    private fun logExtractAttempt(
        mount: SiteMount,
        ip: String,
        ua: String,
        result: String,
        reason: String,
        passLen: Int,
        code: String = "",
        recipient: String = "",
        identityId: String = "",
        target: String = ""
    ) {
        try {
            store?.gateLog?.add(
                siteId = mount.id, slug = mount.slug, title = mount.title, ip = ip,
                result = result, reason = reason, ua = ua, path = "/${mount.slug}/_lanpage/extract",
                passLen = passLen, extract = true, code = code, recipient = recipient,
                identityId = identityId, target = target
            )
        } catch (_: Throwable) {
        }
    }

    private fun handleSiteExtract(
        output: OutputStream,
        mount: SiteMount,
        method: String,
        head: Boolean,
        body: ByteArray,
        cookieHeader: String?,
        ip: String,
        ua: String
    ) {
        val opts = mount.opts
        if (!opts.extractActive) {
            sendError(output, 404, "Not Found", head)
            return
        }
        val now = System.currentTimeMillis()
        val key = "extract:${mount.slug}:$ip"
        val maxFails = (admin?.loginMaxFails() ?: 5).coerceIn(3, 10)
        val lockMs = (admin?.loginLockMinutes() ?: 1).coerceIn(1, 30) * 60_000L
        var lockedSecs = 0L
        synchronized(adminLock) {
            val state = loginStates[key]
            if (state != null && state.lockedUntil > now) lockedSecs = ((state.lockedUntil - now + 999) / 1000).coerceAtLeast(1)
        }
        if (method == "GET" || method == "HEAD") {
            val html = WebPages.extractPage(opts, mount.slug, null, portalTheme())
            val headers = ArrayList<String>()
            headers.add("Cache-Control: no-store")
            if (lockedSecs > 0) headers.add("Retry-After: $lockedSecs")
            writeSimple(
                output, if (lockedSecs > 0) "429 Too Many Requests" else "200 OK",
                html.toByteArray(Charsets.UTF_8), "text/html; charset=utf-8", siteHeaders(mount, headers), head
            )
            return
        }
        if (method != "POST") {
            sendError(output, 405, "Method Not Allowed", head, listOf("Allow: GET, HEAD, POST"))
            return
        }
        if (lockedSecs > 0) {
            logExtractAttempt(mount, ip, ua, "locked", "尝试次数过多，已临时锁定 ${lockedSecs} 秒", 0)
            val html = WebPages.extractPage(opts, mount.slug, "尝试次数过多，请 $lockedSecs 秒后再试", portalTheme())
            writeSimple(
                output, "429 Too Many Requests", html.toByteArray(Charsets.UTF_8), "text/html; charset=utf-8",
                siteHeaders(mount, listOf("Retry-After: $lockedSecs", "Cache-Control: no-store")), false
            )
            return
        }
        val entered = parseForm(body)["code"].orEmpty().trim()
        if (entered.isEmpty()) {
            val html = WebPages.extractPage(opts, mount.slug, "请输入提取码", portalTheme())
            writeSimple(
                output, "401 Unauthorized", html.toByteArray(Charsets.UTF_8), "text/html; charset=utf-8",
                siteHeaders(mount, listOf("Cache-Control: no-store")), false
            )
            return
        }
        val match = opts.extractCodes.firstOrNull { it.enabled && it.code == entered }
        if (match == null) {
            var message = "提取码不正确，请重新输入"
            var limited = false
            var failCount = 0
            var remaining = 0
            synchronized(adminLock) {
                val state = loginStates[key] ?: LoginState()
                state.fails += 1
                failCount = state.fails
                remaining = (maxFails - state.fails).coerceAtLeast(0)
                if (state.fails >= maxFails) {
                    state.fails = 0
                    state.lockedUntil = now + lockMs
                    limited = true
                    message = "尝试次数过多，请 ${lockMs / 1000} 秒后再试"
                }
                loginStates[key] = state
            }
            if (limited) {
                logExtractAttempt(mount, ip, ua, "locked", "连续输错 $maxFails 次提取码，已临时锁定 ${lockMs / 1000} 秒", entered.length)
            } else {
                logExtractAttempt(mount, ip, ua, "fail", "提取码不正确（该 IP 已连续输错 $failCount 次，还可尝试 $remaining 次）", entered.length)
            }
            val html = WebPages.extractPage(opts, mount.slug, message, portalTheme())
            val headers = ArrayList<String>()
            headers.add("Cache-Control: no-store")
            if (limited) headers.add("Retry-After: ${lockMs / 1000}")
            writeSimple(
                output, if (limited) "429 Too Many Requests" else "401 Unauthorized",
                html.toByteArray(Charsets.UTF_8), "text/html; charset=utf-8", siteHeaders(mount, headers), false
            )
            return
        }
        val whoParts = listOf(match.name, match.identityId).filter { it.isNotBlank() }
        val targetText = match.target.ifBlank { "整个站点" }
        val reason = "提取码正确：" + (if (whoParts.isNotEmpty()) whoParts.joinToString(" / ") + " → " else "") + targetText
        logExtractAttempt(
            mount, ip, ua, "ok", reason, entered.length,
            code = match.code, recipient = match.name, identityId = match.identityId, target = match.target
        )
        synchronized(adminLock) {
            loginStates.remove(key)
            var token = newToken()
            while (siteExtractTokens.containsKey("${mount.slug}|$token")) token = newToken()
            siteExtractTokens["${mount.slug}|$token"] = ExtractSession(now + SITE_COOKIE_TTL_MS, match.target.trim('/'))
            val cookie = "${extractCookieName(mount.slug)}=$token; Path=/${mount.slug}/; HttpOnly; SameSite=Lax; Max-Age=${(SITE_COOKIE_TTL_MS / 1000).toInt()}"
            writeHeaders(
                output, "302 Found",
                listOf("Location: ${extractLandingUrl(mount, match.target)}", "Set-Cookie: $cookie", "Content-Length: 0", "Connection: close")
            )
        }
    }

    private fun logGateAttempt(mount: SiteMount, ip: String, ua: String, result: String, reason: String, passLen: Int) {
        try {
            store?.gateLog?.add(
                siteId = mount.id, slug = mount.slug, title = mount.title, ip = ip,
                result = result, reason = reason, ua = ua, path = "/${mount.slug}/_lanpage/unlock", passLen = passLen
            )
        } catch (_: Throwable) {
        }
    }

    private fun handleSiteUnlock(
        output: OutputStream,
        mount: SiteMount,
        method: String,
        head: Boolean,
        body: ByteArray,
        cookieHeader: String?,
        ip: String,
        ua: String
    ) {
        val opts = mount.opts
        if (!opts.passwordSet) {
            sendError(output, 404, "Not Found", head)
            return
        }
        val now = System.currentTimeMillis()
        val key = "site:${mount.slug}:$ip"
        val maxFails = (admin?.loginMaxFails() ?: 5).coerceIn(3, 10)
        val lockMs = (admin?.loginLockMinutes() ?: 1).coerceIn(1, 30) * 60_000L
        var lockedSecs = 0L
        synchronized(adminLock) {
            val state = loginStates[key]
            if (state != null && state.lockedUntil > now) lockedSecs = ((state.lockedUntil - now + 999) / 1000).coerceAtLeast(1)
        }
        if (method == "GET" || method == "HEAD") {
            val html = WebPages.unlockPage(mount.title, mount.slug, null, portalTheme())
            val headers = ArrayList<String>()
            headers.add("Cache-Control: no-store")
            if (lockedSecs > 0) headers.add("Retry-After: $lockedSecs")
            writeSimple(
                output, if (lockedSecs > 0) "429 Too Many Requests" else "200 OK",
                html.toByteArray(Charsets.UTF_8), "text/html; charset=utf-8", siteHeaders(mount, headers), head
            )
            return
        }
        if (method != "POST") {
            sendError(output, 405, "Method Not Allowed", head, listOf("Allow: GET, HEAD, POST"))
            return
        }
        if (lockedSecs > 0) {
            if (method == "POST") logGateAttempt(mount, ip, ua, "locked", "尝试次数过多，已临时锁定 ${lockedSecs} 秒", 0)
            val html = WebPages.unlockPage(mount.title, mount.slug, "尝试次数过多，请 $lockedSecs 秒后再试", portalTheme())
            writeSimple(
                output, "429 Too Many Requests", html.toByteArray(Charsets.UTF_8), "text/html; charset=utf-8",
                siteHeaders(mount, listOf("Retry-After: $lockedSecs", "Cache-Control: no-store")), false
            )
            return
        }
        val pass = parseForm(body)["pass"].orEmpty()
        val ok = pass.isNotEmpty() && SitePasswords.verify(pass, opts.passwordHash)
        if (!ok) {
            var message = "密码不正确，请重新输入"
            var limited = false
            var failCount = 0
            var remaining = 0
            synchronized(adminLock) {
                val state = loginStates[key] ?: LoginState()
                state.fails += 1
                failCount = state.fails
                remaining = (maxFails - state.fails).coerceAtLeast(0)
                if (state.fails >= maxFails) {
                    state.fails = 0
                    state.lockedUntil = now + lockMs
                    limited = true
                    message = "尝试次数过多，请 ${lockMs / 1000} 秒后再试"
                }
                loginStates[key] = state
            }
            if (limited) {
                logGateAttempt(mount, ip, ua, "locked", "连续输错 $maxFails 次密码，已临时锁定 ${lockMs / 1000} 秒", pass.length)
            } else {
                logGateAttempt(mount, ip, ua, "fail", "密码不正确（该 IP 已连续输错 $failCount 次，还可尝试 $remaining 次）", pass.length)
            }
            val html = WebPages.unlockPage(mount.title, mount.slug, message, portalTheme())
            val headers = ArrayList<String>()
            headers.add("Cache-Control: no-store")
            if (limited) headers.add("Retry-After: ${lockMs / 1000}")
            writeSimple(
                output, if (limited) "429 Too Many Requests" else "401 Unauthorized",
                html.toByteArray(Charsets.UTF_8), "text/html; charset=utf-8", siteHeaders(mount, headers), false
            )
            return
        }
        logGateAttempt(mount, ip, ua, "ok", "密码正确，已解锁进入站点", pass.length)
        synchronized(adminLock) {
            loginStates.remove(key)
            var token = newToken()
            while (siteUnlockTokens.containsKey("${mount.slug}|$token")) token = newToken()
            siteUnlockTokens["${mount.slug}|$token"] = now + SITE_COOKIE_TTL_MS
            val cookie = "${siteCookieName(mount.slug)}=$token; Path=/${mount.slug}/; HttpOnly; SameSite=Lax; Max-Age=${(SITE_COOKIE_TTL_MS / 1000).toInt()}"
            writeHeaders(
                output, "302 Found",
                listOf("Location: /${mount.slug}/", "Set-Cookie: $cookie", "Content-Length: 0", "Connection: close")
            )
        }
    }

    

    // ---------------------------------------------------------------------
    // Site data API (for pages)
    // ---------------------------------------------------------------------

    private fun handleStoreApi(
        output: OutputStream,
        decoded: String,
        method: String,
        head: Boolean,
        body: ByteArray,
        queryParams: Map<String, String>,
        meta: LogMeta,
        ip: String,
        cookieHeader: String?,
        ticketOk: Boolean,
        loopback: Boolean,
        localIp: String = "",
        hostHeader: String? = null
    ) {
        meta.kind = "api"
        if (!decoded.startsWith("/api/store/")) {
            return writeJson(output, 404, errorJson("接口不存在"), listOf("Allow: GET, POST, OPTIONS"), head)
        }
        val rest = decoded.removePrefix("/api/store/").trimEnd('/')
        val segs = rest.split('/')
        if (segs.size != 2 || segs[0].isEmpty() || segs[1].isEmpty()) {
            return writeJson(output, 404, errorJson("接口不存在，用法：/api/store/<站点路径>/<集合名>"), listOf("Allow: GET, POST, OPTIONS"), head)
        }
        val mount = if (segs[0] == "~") {
            // 2.9.0: 自定义域名访问时无需知道站点路径，按 Host 找到绑定该域名的站点；3.8.0 也支持按独立入口 IP 查找
            val host = hostOnly(hostHeader).lowercase(Locale.ROOT).trimEnd('.')
            mounts.firstOrNull { m -> m.opts.domains.any { SiteOptionsRules.hostMatchesDomain(host, it) } }
                ?: mounts.firstOrNull { m -> localIp.isNotEmpty() && m.opts.entryIps.any { p -> Visitors.matches(p, localIp) || p == localIp } }
        } else {
            mounts.firstOrNull { it.slug == segs[0] }
        } ?: return writeJson(output, 404, errorJson("站点不存在或当前域名未绑定站点"), listOf("Allow: GET, POST, OPTIONS"), head)
        meta.site = mount.slug
        if (mount.opts.bindIps.isNotEmpty() && !loopback) {
            val boundOk = localIp.isNotEmpty() && mount.opts.bindIps.any { Visitors.matches(it, localIp) || it == localIp }
            if (!boundOk) {
                return writeJson(output, 403, errorJson("该站点未绑定到当前访问的本机 IP"), listOf("Allow: GET, POST, OPTIONS"), head)
            }
        }
        if (!mount.available) {
            return writeJson(output, 503, errorJson("站点文件暂时不可用"), listOf("Allow: GET, POST, OPTIONS"), head)
        }
        if (!mount.opts.enabled) {
            return writeJson(output, 404, errorJson("站点已停用"), listOf("Allow: GET, POST, OPTIONS"), head)
        }
        if (mount.opts.maintenance) {
            return writeJson(
                output, 503, errorJson(mount.opts.maintenanceMessage.ifBlank { "站点正在维护中" }),
                listOf("Allow: GET, POST, OPTIONS"), head
            )
        }
        if (mount.opts.allowlistOnly && !loopback && store?.visitors?.matchName(ip) == null && !ticketOk) {
            return writeJson(output, 403, errorJson("该站点仅限访客名单设备访问"), listOf("Allow: GET, POST, OPTIONS"), head)
        }
        if (mount.opts.passwordSet && !isSiteUnlocked(cookieHeader, mount.slug)) {
            return writeJson(output, 401, errorJson("该站点需要访问口令，请先在浏览器里打开站点并输入口令解锁"), listOf("Allow: GET, POST, OPTIONS"), head)
        }
        if (!mount.dataEnabled) {
            return writeJson(output, 404, errorJson("该站点未开启本地数据接口，请在管理后台的站点编辑里开启"), listOf("Allow: GET, POST, OPTIONS"), head)
        }
        val collection = SiteData.validCollection(segs[1])
            ?: return writeJson(output, 400, errorJson("集合名称不合法：请使用 1–24 位小写字母、数字、_ 或 -"), listOf("Allow: GET, POST, OPTIONS"), head)
        val st = store ?: return writeJson(output, 503, errorJson("本地存储不可用"), listOf("Allow: GET, POST, OPTIONS"), head)

        if (method == "GET" || method == "HEAD") {
            val all = st.data.records(mount.id, collection)
            val offset = (queryParams["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
            val limit = (queryParams["limit"]?.toIntOrNull() ?: 200).coerceIn(1, 200)
            val page = if (offset >= all.size) emptyList() else all.subList(offset, minOf(all.size, offset + limit))
            val sb = StringBuilder("{")
            sb.append("\"ok\":true,\"collection\":").append(jstr(collection))
            sb.append(",\"count\":").append(all.size)
            sb.append(",\"items\":[")
            for ((index, r) in page.withIndex()) {
                if (index > 0) sb.append(',')
                sb.append("{\"id\":").append(r.id).append(",\"createdAt\":").append(r.createdAt)
                    .append(",\"value\":").append(r.value).append('}')
            }
            sb.append("]}")
            writeJson(output, 200, sb.toString(), listOf("Allow: GET, POST, OPTIONS"), head)
            return
        }
        if (method == "POST") {
            val writeLimit = admin?.storeWriteLimit() ?: 30
            if (writeLimit > 0 && !isRateExempt(ip) && !allowRate(storeWriteHits, ip, writeLimit, 60_000L, System.currentTimeMillis())) {
                meta.kind = "ratelimit"
                return writeJson(
                    output, 429, errorJson("写入太频繁，请稍后再试"),
                    listOf("Allow: GET, POST, OPTIONS", "Retry-After: 60"), false
                )
            }
            if (body.size > SiteData.MAX_VALUE_BYTES) {
                return writeJson(output, 413, errorJson("内容超过 ${SiteData.MAX_VALUE_BYTES / 1024} KB 上限"), listOf("Allow: GET, POST, OPTIONS"), false)
            }
            val text = String(body, Charsets.UTF_8)
            if (!SiteData.isValidJson(text)) {
                return writeJson(output, 400, errorJson("请求体不是合法的 JSON"), listOf("Allow: GET, POST, OPTIONS"), false)
            }
            val (record, error) = st.data.add(mount.id, collection, text)
            if (record == null) {
                writeJson(output, 400, errorJson(error ?: "保存失败"), listOf("Allow: GET, POST, OPTIONS"), false)
            } else {
                writeJson(
                    output, 201,
                    "{\"ok\":true,\"id\":${record.id},\"createdAt\":${record.createdAt}}",
                    listOf("Allow: GET, POST, OPTIONS"), false
                )
            }
            return
        }
        writeJson(output, 405, errorJson("请使用 GET 或 POST"), listOf("Allow: GET, POST, OPTIONS"), false)
    }

    // ---------------------------------------------------------------------
    // Rate limiting helpers
    // ---------------------------------------------------------------------

    private fun allowRate(
        map: HashMap<String, ArrayDeque<Long>>,
        key: String,
        limit: Int,
        windowMs: Long,
        now: Long
    ): Boolean {
        synchronized(rateLock) {
            val q = map.getOrPut(key) { ArrayDeque() }
            while (q.isNotEmpty() && now - q.first() >= windowMs) q.removeFirst()
            if (q.size >= limit) return false
            q.addLast(now)
            if (map.size > 4000) {
                val it = map.entries.iterator()
                while (it.hasNext()) {
                    val e = it.next()
                    if (e.value.isEmpty() || now - e.value.last() >= windowMs) it.remove()
                }
            }
            return true
        }
    }

    private fun retryAfter(
        map: HashMap<String, ArrayDeque<Long>>,
        key: String,
        windowMs: Long,
        now: Long,
        fallback: Int
    ): Int {
        synchronized(rateLock) {
            val q = map[key] ?: return fallback
            val first = q.firstOrNull() ?: return fallback
            val waitMs = windowMs - (now - first)
            if (waitMs <= 0L) return 1
            return ((waitMs + 999) / 1000).toInt().coerceIn(1, 3600)
        }
    }

    // ---------------------------------------------------------------------
    // Admin panel static assets + API
    // ---------------------------------------------------------------------

    private fun handleAdmin(
        output: OutputStream,
        sub: String,
        method: String,
        head: Boolean,
        body: ByteArray,
        cookieHeader: String?,
        clientIp: String,
        queryParams: Map<String, String>
    ) {
        val assets = adminAssets ?: return sendError(output, 404, "Not Found", head)
        val backend = admin ?: return sendError(output, 404, "Not Found", head)

        if (sub.isEmpty() || sub == "index.html") {
            if (method == "POST") {
                return sendError(output, 405, "Method Not Allowed", false, listOf("Allow: GET, HEAD"))
            }
            val html = assets.html.replace("__LANPAGE_LANG__", I18n.current().code)
            val bytes = html.toByteArray(Charsets.UTF_8)
            writeSimple(
                output, "200 OK", bytes, "text/html; charset=utf-8",
                listOf("X-Content-Type-Options: nosniff", "X-Frame-Options: DENY"), head, cacheControl = "no-store"
            )
            return
        }
        if (sub == "i18n.js") {
            if (method == "POST") {
                return sendError(output, 405, "Method Not Allowed", false, listOf("Allow: GET, HEAD"))
            }
            val bytes = assets.i18nJs.toByteArray(Charsets.UTF_8)
            if (bytes.isEmpty()) return sendError(output, 404, "Not Found", head)
            writeSimple(
                output, "200 OK", bytes, "application/javascript; charset=utf-8",
                listOf("X-Content-Type-Options: nosniff"), head, cacheControl = "no-store"
            )
            return
        }
        if (sub == "style.css" || sub == "app.js") {
            if (method == "POST") {
                return sendError(output, 405, "Method Not Allowed", false, listOf("Allow: GET, HEAD"))
            }
            val isCss = sub == "style.css"
            val bytes = (if (isCss) assets.css else assets.js).toByteArray(Charsets.UTF_8)
            writeSimple(
                output, "200 OK", bytes,
                if (isCss) "text/css; charset=utf-8" else "text/javascript; charset=utf-8",
                listOf("X-Content-Type-Options: nosniff"), head, cacheControl = "no-store"
            )
            return
        }
        if (sub.startsWith("api/")) {
            handleAdminApi(output, sub.removePrefix("api/"), method, head, body, cookieHeader, clientIp, backend, queryParams)
            return
        }
        sendError(output, 404, "Not Found", head)
    }

    private fun downloadsSettingsJson(st: DownloadSettings): String {
        val sb = StringBuilder()
        val mbps = st.uplinkMbps
        sb.append("\"enabled\":").append(st.enabled)
        sb.append(",\"uplinkMbps\":").append(mbps)
        sb.append(",\"uplinkMBps\":").append(String.format(Locale.ROOT, "%.2f", mbps / 8.0))
        sb.append(",\"thresholdMb\":").append(st.thresholdMb)
        sb.append(",\"samples\":[")
        val sizes = listOf(100L, 300L, 1024L, 4096L, 10240L)
        for ((i, mb) in sizes.withIndex()) {
            if (i > 0) sb.append(',')
            val total = mb * 1024L * 1024L
            sb.append("{\"label\":\"").append(formatBytes(total)).append("\",\"sizeMb\":").append(mb)
                .append(",\"maxConcurrent\":").append(DownloadRules.maxConcurrentFor(total, mbps)).append('}')
        }
        sb.append("]")
        return sb.toString()
    }

    private fun downloadsSnapshotJson(backend: AdminBackend): String {
        val st = backend.downloadSettings()
        val snap = downloadQueue.snapshot(st.uplinkMbps)
        val sb = StringBuilder("{\"ok\":true,").append(downloadsSettingsJson(st))
        sb.append(",\"perStreamMbps\":").append(DownloadRules.PER_STREAM_MBPS)
        sb.append(",\"totalWaiting\":").append(snap.totalWaiting)
        sb.append(",\"active\":[")
        for ((i, a) in snap.active.withIndex()) {
            if (i > 0) sb.append(',')
            val remain = maxOf(0L, a.totalBytes - a.sentBytes)
            sb.append("{\"id\":").append(a.id)
                .append(",\"ip\":").append(jstr(a.ip))
                .append(",\"site\":").append(jstr(a.site))
                .append(",\"siteTitle\":").append(jstr(a.siteTitle))
                .append(",\"path\":").append(jstr(a.path))
                .append(",\"fileName\":").append(jstr(a.fileName))
                .append(",\"totalBytes\":").append(a.totalBytes)
                .append(",\"sentBytes\":").append(a.sentBytes)
                .append(",\"remainingBytes\":").append(remain)
                .append(",\"speedBps\":").append(a.speedBps)
                .append(",\"startedAt\":").append(a.startedAt)
                .append(",\"maxConcurrent\":").append(a.maxConcurrent)
                .append('}')
        }
        sb.append("],\"queues\":[")
        for ((qi, q) in snap.queues.withIndex()) {
            if (qi > 0) sb.append(',')
            sb.append("{\"key\":").append(jstr(q.key))
                .append(",\"site\":").append(jstr(q.site))
                .append(",\"siteTitle\":").append(jstr(q.siteTitle))
                .append(",\"path\":").append(jstr(q.path))
                .append(",\"fileName\":").append(jstr(q.fileName))
                .append(",\"totalBytes\":").append(q.totalBytes)
                .append(",\"maxConcurrent\":").append(q.maxConcurrent)
                .append(",\"activeCount\":").append(q.activeCount)
                .append(",\"waiting\":[")
            for ((wi, w) in q.waiting.withIndex()) {
                if (wi > 0) sb.append(',')
                sb.append("{\"position\":").append(w.position)
                    .append(",\"ip\":").append(jstr(w.ip))
                    .append(",\"waitedSec\":").append(w.waitedSec)
                    .append(",\"sizeBytes\":").append(w.sizeBytes)
                    .append(",\"estWaitSec\":").append(w.estWaitSec).append('}')
            }
            sb.append("]}")
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun handleAdminApi(
        output: OutputStream,
        action: String,
        method: String,
        head: Boolean,
        body: ByteArray,
        cookieHeader: String?,
        clientIp: String,
        backend: AdminBackend,
        queryParams: Map<String, String>
    ) {
        val params = parseForm(body)

        when (action) {
            "session" -> {
                if (method == "POST") return writeJson(output, 405, errorJson("请求方式不支持"), listOf("Allow: GET, HEAD"))
                val sessionTok = validateSession(cookieHeader, backend)
                val authenticated = sessionTok != null
                val totpOn = totpStore?.isEnabled() == true
                val curUser = if (authenticated) sessionUserOf(sessionTok) else backend.credentials().user
                val curRole = if (authenticated) sessionRoleOf(sessionTok) else AccountRoles.ADMIN
                writeJson(
                    output, 200,
                    "{\"ok\":true,\"authenticated\":$authenticated,\"version\":${jstr(backend.version())},\"appName\":\"轻页 LanPage\",\"user\":${jstr(curUser)},\"role\":${jstr(curRole)},\"roleLabel\":${jstr(AccountRoles.label(curRole))},\"primaryUser\":${jstr(backend.credentials().user)},\"totp\":$totpOn}",
                    emptyList(), head
                )
                return
            }
            "login" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST 登录"), listOf("Allow: POST"))
                val user = params["user"]?.trim().orEmpty()
                val pass = params["pass"].orEmpty()
                val result = attemptLogin(clientIp, user, pass, backend)
                if (result.token == null) {
                    val status = if (result.rateLimited) 429 else 401
                    val message = result.error ?: "账号或密码不正确"
                    audit(clientIp, "登录失败", message, false)
                    val totpHint = if (totpStore?.isEnabled() == true) ",\"totp\":true" else ""
                    writeJson(output, status, "{\"ok\":false,\"error\":${jstr(message)}$totpHint}", emptyList(), false)
                } else {
                    // 2.5.0: optional TOTP two-factor check
                    val ts = totpStore
                    if (ts != null && ts.isEnabled()) {
                        val code = params["code"] ?: params["totp"] ?: ""
                        if (!ts.verifyLogin(code)) {
                            synchronized(adminLock) { sessions.remove(result.token); sessionRoles.remove(result.token); sessionUsers.remove(result.token) }
                            audit(clientIp, "登录失败", "两步验证码不正确", false)
                            writeJson(output, 401, "{\"ok\":false,\"error\":\"两步验证码不正确或已使用过，请输入手机上最新的 6 位验证码\",\"totp\":true}", emptyList(), false)
                            return
                        }
                    }
                    registerSession(result.token, clientIp, "", result.user, result.role)
                    audit(clientIp, "登录成功", "${AccountRoles.label(result.role)} ${result.user} 登录成功")
                    val ttlSeconds = (backend.sessionTimeoutMinutes().coerceIn(15, 720) * 60)
                    writeJson(output, 200, "{\"ok\":true}", listOf("Set-Cookie: ${sessionCookie(result.token, ttlSeconds)}"), false)
                }
                return
            }
            "logout" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                tokenFromCookie(cookieHeader)?.let { token ->
                    val u = sessionUserOf(token)
                    synchronized(adminLock) { sessions.remove(token); sessionRoles.remove(token); sessionUsers.remove(token) }
                    sessionMeta.remove(token)
                    audit(clientIp, "退出登录", "$u 退出登录")
                }
                writeJson(output, 200, "{\"ok\":true}", listOf("Set-Cookie: ${clearCookie()}"), false)
                return
            }
        }

        // Everything else needs a valid admin session.
        val sessionToken = validateSession(cookieHeader, backend)
        if (sessionToken == null) {
            writeJson(output, 401, "{\"ok\":false,\"error\":\"请先登录\",\"auth\":false}", emptyList(), head)
            return
        }
        val curRole = sessionRoleOf(sessionToken)
        val curUser = sessionUserOf(sessionToken)
        // 2.9.0: 普通用户为只读账号，不能执行任何写操作，也不能查看账号管理与备份。
        if (curRole != AccountRoles.ADMIN && (method == "POST" || action == "accounts" || action.startsWith("backup"))) {
            audit(clientIp, "权限不足", "$curUser（普通用户）尝试执行 $action", false)
            writeJson(output, 403, "{\"ok\":false,\"error\":\"普通用户为只读账号，仅管理员可以执行此操作\",\"readonly\":true}", emptyList(), head)
            return
        }

        when (action) {
            "site/publish" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST 发布文件"), listOf("Allow: POST"))
                val rawPath = params["path"]?.trim().orEmpty()
                val title = params["title"]?.trim()?.takeIf { it.isNotEmpty() }
                val mode = if (params["mode"] == "copy") "copy" else "link"
                if (rawPath.isEmpty()) return writeJson(output, 400, errorJson("请填写要发布的文件或文件夹路径"), emptyList(), false)
                val out = backend.publishLocalPath(rawPath, title, mode)
                val site = out.site
                if (site == null) {
                    return writeJson(output, 400, errorJson(out.error ?: "发布失败"), emptyList(), false)
                }
                audit(clientIp, "发布文件", "发布「${site.title}」→ /${site.slug}/（${if (out.linked) "原地引用" else "复制导入"}）")
                val response = StringBuilder("{\"ok\":true,\"id\":").append(jstr(site.id))
                    .append(",\"slug\":").append(jstr(site.slug))
                    .append(",\"title\":").append(jstr(site.title))
                    .append(",\"url\":").append(jstr("/${site.slug}/"))
                    .append(",\"downloadUrl\":").append(jstr("/dl/${site.slug}/"))
                    .append(",\"linked\":").append(out.linked)
                    .append(",\"shortcutPath\":").append(jstr(out.shortcutPath))
                    .append(",\"directPath\":").append(jstr(out.directPath))
                    .append('}')
                writeJson(output, 200, response.toString(), emptyList(), false)
                return
            }
            "downloads" -> {
                if (method == "POST") return writeJson(output, 405, errorJson("请求方式不支持"), listOf("Allow: GET, HEAD"))
                writeJson(output, 200, downloadsSnapshotJson(backend), emptyList(), head)
                return
            }
            "downloads/save" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val enabled = parseOptionalBool(params["enabled"]) ?: true
                val mbpsRaw = params["uplinkMBps"]?.trim().orEmpty()
                val uplinkMbps = params["uplinkMbps"]?.toIntOrNull()
                    ?: mbpsRaw.toDoubleOrNull()?.let { Math.round(it * 8.0).toInt() }
                    ?: backend.downloadSettings().uplinkMbps
                val thresholdMb = params["thresholdMb"]?.toIntOrNull() ?: backend.downloadSettings().thresholdMb
                val err = backend.updateDownloadSettings(enabled, uplinkMbps, thresholdMb)
                if (err != null) return writeJson(output, 400, errorJson(err), emptyList(), false)
                audit(clientIp, "下载排队设置", "启用=${enabled}，上行=${uplinkMbps}Mbps，阈值=${thresholdMb}MB")
                writeJson(output, 200, downloadsSnapshotJson(backend), emptyList(), false)
                return
            }
            "nas" -> {
                if (method == "POST") return writeJson(output, 405, errorJson("请求方式不支持"), listOf("Allow: GET, HEAD"))
                val folder = backend.nasFolder()
                val sb = StringBuilder("{\"ok\":true,\"enabled\":").append(backend.nasEnabled())
                    .append(",\"path\":").append(jstr(folder?.absolutePath ?: ""))
                    .append(",\"exists\":").append(folder?.isDirectory == true)
                    .append(",\"url\":\"/nas/\"}")
                writeJson(output, 200, sb.toString(), emptyList(), head)
            }
            "nas/save" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val enabled = parseOptionalBool(params["enabled"]) ?: false
                val err = backend.updateNasSettings(enabled)
                if (err != null) return writeJson(output, 400, errorJson(err), emptyList(), false)
                val folder = backend.nasFolder()
                audit(clientIp, if (enabled) "开启 NAS 模式" else "关闭 NAS 模式", folder?.absolutePath.orEmpty())
                writeJson(
                    output, 200,
                    "{\"ok\":true,\"enabled\":${backend.nasEnabled()},\"path\":${jstr(folder?.absolutePath ?: "")},\"url\":\"/nas/\"}", emptyList(), false
                )
                return
            }
            "state" -> {
                if (method == "POST") return writeJson(output, 405, errorJson("请求方式不支持"), listOf("Allow: GET, HEAD"))
                writeJson(output, 200, AdminJson.state(backend, mounts, store, adminAssets != null, liveStats(), curUser, curRole), emptyList(), head)
            }
            "accounts" -> {
                if (method == "POST") return writeJson(output, 405, errorJson("请求方式不支持"), listOf("Allow: GET, HEAD"))
                val as2 = backend.accountStore()
                val accounts = if (as2 != null) as2.all() else listOf(AdminAccount(backend.credentials().user, AccountRoles.ADMIN, true, 0L, 0L))
                val sb2 = StringBuilder("{\"ok\":true,\"primary\":").append(jstr(backend.credentials().user)).append(",\"multiAccount\":").append(as2 != null).append(",\"accounts\":[")
                for ((ai, a) in accounts.withIndex()) {
                    if (ai > 0) sb2.append(',')
                    sb2.append("{\"user\":").append(jstr(a.user))
                        .append(",\"role\":").append(jstr(a.role))
                        .append(",\"roleLabel\":").append(jstr(AccountRoles.label(a.role)))
                        .append(",\"primary\":").append(a.primary)
                        .append(",\"createdAt\":").append(a.createdAt)
                        .append(",\"createdText\":").append(jstr(AdminJson.timeText(a.createdAt)))
                        .append(",\"lastLogin\":").append(a.lastLogin)
                        .append(",\"lastLoginText\":").append(jstr(AdminJson.timeText(a.lastLogin)))
                        .append('}')
                }
                sb2.append("]}")
                writeJson(output, 200, sb2.toString(), emptyList(), head)
            }
            "accounts/save" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val as2 = backend.accountStore() ?: return writeJson(output, 400, errorJson("当前环境不支持多账号管理"), emptyList(), false)
                val creds = backend.credentials()
                val original = params["original"]?.trim().orEmpty()
                val user = params["user"]?.trim().orEmpty()
                val pass = params["pass"].orEmpty()
                val role = params["role"]?.trim().orEmpty().ifEmpty { AccountRoles.USER }
                if (original.isEmpty() && user.equals(creds.user, ignoreCase = true) && as2.find(user)?.primary == true) {
                    return writeJson(output, 400, errorJson("主管理员账号请在「主管理员账号与密码」中修改"), emptyList(), false)
                }
                if (original.isNotEmpty() && as2.find(original)?.primary == true) {
                    return writeJson(output, 400, errorJson("主管理员账号请在「主管理员账号与密码」中修改"), emptyList(), false)
                }
                val error = as2.upsert(original.ifEmpty { null }, user, pass, role)
                if (error != null) {
                    audit(clientIp, "保存后台账号", "失败：$error", false)
                    writeJson(output, 400, errorJson(error), emptyList(), false)
                } else {
                    refreshAccountSessions(as2, user, original)
                    audit(clientIp, if (original.isEmpty()) "新增后台账号" else "修改后台账号", "$user（${AccountRoles.label(role)}）")
                    writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
                }
            }
            "accounts/delete" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val as2 = backend.accountStore() ?: return writeJson(output, 400, errorJson("当前环境不支持多账号管理"), emptyList(), false)
                val user = params["user"]?.trim().orEmpty()
                if (user.equals(curUser, ignoreCase = true)) return writeJson(output, 400, errorJson("不能删除当前登录的账号"), emptyList(), false)
                val error = as2.delete(user)
                if (error != null) {
                    audit(clientIp, "删除后台账号", "失败：$error", false)
                    writeJson(output, 400, errorJson(error), emptyList(), false)
                } else {
                    refreshAccountSessions(as2, "", user)
                    audit(clientIp, "删除后台账号", user)
                    writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
                }
            }
            "netdiag" -> {
                if (method == "POST") return writeJson(output, 405, errorJson("请求方式不支持"), listOf("Allow: GET, HEAD"))
                val snap = backend.serverSnapshot()
                val extra = NetDiag.parsePorts(queryParams["ports"])
                val r = NetDiag.run(snap.ifaces, snap.port, snap.httpsEnabled, snap.httpsPort, extra)
                val sb2 = StringBuilder("{\"ok\":true,\"time\":").append(r.time)
                sb2.append(",\"boundPort\":").append(r.boundPort)
                sb2.append(",\"httpsEnabled\":").append(r.httpsEnabled).append(",\"httpsPort\":").append(r.httpsPort)
                sb2.append(",\"ips\":").append(JsonUtil.strArray(r.ips))
                sb2.append(",\"ports\":").append(r.ports.joinToString(separator = ",", prefix = "[", postfix = "]"))
                sb2.append(",\"noPortOkIps\":").append(JsonUtil.strArray(r.noPortOkIps))
                sb2.append(",\"noPortUsedByOtherIps\":").append(JsonUtil.strArray(r.noPortUsedByOtherIps))
                sb2.append(",\"noPortBlockedIps\":").append(JsonUtil.strArray(r.noPortBlockedIps))
                sb2.append(",\"summary\":").append(jstr(NetDiag.formatText(r)))
                sb2.append(",\"probes\":[")
                for ((pi, p) in r.probes.withIndex()) {
                    if (pi > 0) sb2.append(',')
                    sb2.append("{\"ip\":").append(jstr(p.ip)).append(",\"port\":").append(p.port)
                        .append(",\"open\":").append(p.open).append(",\"lanpage\":").append(p.isLanPage)
                        .append(",\"latencyMs\":").append(p.latencyMs).append(",\"detail\":").append(jstr(p.detail)).append('}')
                }
                sb2.append("]}")
                writeJson(output, 200, sb2.toString(), emptyList(), head)
            }
            // ---- 3.2.0 防火墙（防 DDoS / 恶意扫描 / 连接洪水） ----
            "firewall" -> {
                if (method == "POST") return writeJson(output, 405, errorJson("请求方式不支持"), listOf("Allow: GET, HEAD"))
                writeJson(output, 200, firewallJson(backend.firewallConfig()), emptyList(), head)
            }
            "firewall/save" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val cur = backend.firewallConfig()
                var parseErr: String? = null
                fun iparam(key: String, fallback: Int): Int {
                    val raw = params[key] ?: return fallback
                    val n = raw.trim().toIntOrNull()
                    if (n == null) { if (parseErr == null) parseErr = "「$key」需要填写数字"; return fallback }
                    return n
                }
                val cfg = FirewallConfig(
                    enabled = parseOptionalBool(params["enabled"]) ?: cur.enabled,
                    perIpRequestsPer10s = iparam("perIpRequestsPer10s", cur.perIpRequestsPer10s),
                    perIpConnectionsPer10s = iparam("perIpConnectionsPer10s", cur.perIpConnectionsPer10s),
                    maxTotalConnections = iparam("maxTotalConnections", cur.maxTotalConnections),
                    banMinutes = iparam("banMinutes", cur.banMinutes)
                )
                if (parseErr != null) return writeJson(output, 400, errorJson(parseErr ?: "参数不合法"), emptyList(), false)
                val err = Firewall.validateConfig(cfg)
                if (err != null) return writeJson(output, 400, errorJson(err), emptyList(), false)
                val outcome = backend.updateFirewallConfig(cfg)
                if (outcome.error != null) return writeJson(output, 400, errorJson(outcome.error), emptyList(), false)
                audit(clientIp, "修改防火墙设置", "启用=${cfg.enabled} 请求=${cfg.perIpRequestsPer10s}/10秒 连接=${cfg.perIpConnectionsPer10s}/10秒 总并发=${cfg.maxTotalConnections} 封禁=${cfg.banMinutes}分")
                writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
            }
            "firewall/clear" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                firewall.clearEvents()
                audit(clientIp, "清空防火墙记录", "已清空最近拦截事件（统计计数保留）")
                writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
            }
            "firewall/unban" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val target = params["ip"]?.trim().orEmpty()
                if (!isValidIpv4(target)) return writeJson(output, 400, errorJson("请填写正确的 IPv4 地址"), emptyList(), false)
                val a = firewall.unban(target)
                val b = manualBans.remove(target) != null
                if (a || b) audit(clientIp, "防火墙解除封禁", target)
                writeJson(output, 200, "{\"ok\":true,\"removed\":${a || b}}", emptyList(), false)
            }
            // ---- 3.2.0 Ping 工具与 Ping 日志 ----
            "ping" -> {
                if (method == "POST") return writeJson(output, 405, errorJson("请求方式不支持"), listOf("Allow: GET, HEAD"))
                val limit = (queryParams["limit"]?.trim()?.toIntOrNull() ?: 80).coerceIn(1, 200)
                writeJson(output, 200, pingJson(limit), emptyList(), head)
            }
            "ping/run" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val target = params["target"]?.trim().orEmpty()
                if (!PingTool.isSafeTarget(target)) return writeJson(output, 400, errorJson("请输入合法的 IP 地址或域名，例如 192.168.1.1"), emptyList(), false)
                val count = (params["count"]?.trim()?.toIntOrNull() ?: 4).coerceIn(1, 10)
                val result = PingTool.run(target, count, 800)
                pingCenter.addOutbound(curUser, clientIp, result)
                val summary = if (result.ok) "发送 ${result.sent}，接收 ${result.received}，平均 ${String.format(Locale.ROOT, "%.2f", result.avgMs ?: 0.0)} ms" else (result.error ?: "未收到回复")
                audit(clientIp, "Ping 测试", "操作人 $curUser · 目标 $target · $summary")
                writeJson(output, 200, "{\"ok\":true,\"result\":${pingResultJson(result)}}", emptyList(), false)
            }
            "ping/monitor" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val act = params["action"]?.trim()?.lowercase(Locale.ROOT) ?: "restart"
                when (act) {
                    "stop" -> pingCenter.stopInboundMonitor()
                    "elevate" -> pingCenter.elevateInboundMonitor()
                    "restart" -> pingCenter.restartInboundMonitor()
                    else -> return writeJson(output, 400, errorJson("action 只能是 restart / stop / elevate"), emptyList(), false)
                }
                val actLabel = when (act) { "stop" -> "停止"; "elevate" -> "申请管理员权限启用监听"; else -> "重启" }
                audit(clientIp, "Ping 入站监听", actLabel)
                writeJson(output, 200, "{\"ok\":true,\"monitor\":${pingMonitorJson()},\"block\":${pingBlockJson()}}", emptyList(), false)
            }
            "ping/block" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val act = params["action"]?.trim()?.lowercase(Locale.ROOT) ?: "on"
                val enable = when (act) {
                    "on", "true", "1", "enable" -> true
                    "off", "false", "0", "disable" -> false
                    else -> return writeJson(output, 400, errorJson("action 只能是 on 或 off"), emptyList(), false)
                }
                pingCenter.setBlockPing(enable)
                audit(clientIp, "阻止被 Ping", if (enable) "开启：阻止其他设备 Ping 本机" else "关闭：允许其他设备 Ping 本机")
                writeJson(output, 200, "{\"ok\":true,\"block\":${pingBlockJson()}}", emptyList(), false)
            }
            "ping/clear" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                pingCenter.clear()
                audit(clientIp, "清空 Ping 日志", "已清空 Ping 测试与入站 ping 记录")
                writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
            }
            // ---- 3.2.0 局域网测距（RTT 传播延迟物理模型） ----
            "distance/measure" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val ip = normalizeIp(params["ip"]?.trim().orEmpty())
                if (!isValidIpv4(ip)) return writeJson(output, 400, errorJson("请填写局域网内的 IPv4 地址，例如 192.168.1.20"), emptyList(), false)
                if (!LanDistance.isLanIp(ip)) return writeJson(output, 400, errorJson("仅支持同一局域网地址（192.168.x / 10.x / 172.16–31.x / 169.254.x / 本机）；外部网络不估算距离"), emptyList(), false)
                val medium = params["medium"]?.trim()?.lowercase(Locale.ROOT) ?: "wifi"
                val baseline = params["baselineMs"]?.trim()?.toDoubleOrNull() ?: 0.0
                val be = LanDistance.validateBaseline(baseline)
                if (be != null) return writeJson(output, 400, errorJson(be), emptyList(), false)
                val count = (params["count"]?.trim()?.toIntOrNull() ?: 6).coerceIn(2, 10)
                val r = LanDistance.measure(ip, medium, baseline, count)
                audit(clientIp, "局域网测距", "$ip · 最小 ${r.minMs?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "—"} ms · ${r.confidence} · ${r.explanation.take(90)}")
                writeJson(output, 200, "{\"ok\":true,\"result\":${distanceJson(r)}}", emptyList(), false)
            }
            "site/import-demo" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val kind = params["kind"]?.trim()?.lowercase(Locale.ROOT) ?: "demo"
                val (site, error) = backend.importBuiltinSite(kind)
                if (site == null) {
                    audit(clientIp, "导入内置示例", "失败：${error ?: "未知错误"}", false)
                    writeJson(output, 400, errorJson(error ?: "导入失败"), emptyList(), false)
                } else {
                    audit(clientIp, "导入内置示例", "${site.title} → /${site.slug}/")
                    writeJson(output, 200, "{\"ok\":true,\"id\":${jstr(site.id)},\"slug\":${jstr(site.slug)},\"title\":${jstr(site.title)}}", emptyList(), false)
                }
            }
            "site/update" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val id = params["id"]?.trim().orEmpty()
                val slug = params["slug"]?.trim().orEmpty()
                val title = params["title"]?.trim().orEmpty()
                val entry = params["entry"]?.trim()?.takeIf { it.isNotEmpty() }
                val entryDownload = parseOptionalBool(params["entryDownload"])
                val dataEnabled = parseOptionalBool(params["dataEnabled"])
                val error = backend.updateSite(id, slug, title, entry, entryDownload, dataEnabled)
                if (error != null) {
                    audit(clientIp, "修改站点", "失败：$error", false)
                    writeJson(output, 400, errorJson(error), emptyList(), false)
                } else {
                    store?.formLinks?.updateSlug(id, slug)
                    audit(clientIp, "修改站点", "$id → /$slug/（$title）")
                    writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
                }
            }
            "site/delete" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val id = params["id"]?.trim().orEmpty()
                val error = backend.deleteSite(id)
                if (error != null) {
                    audit(clientIp, "删除站点", "失败：$error", false)
                    writeJson(output, 400, errorJson(error), emptyList(), false)
                } else {
                    store?.onSiteDeleted(id)
                    store?.siteOptions?.delete(id)
                    store?.formLinks?.deleteForSite(id)
                    audit(clientIp, "删除站点", id)
                    writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
                }
            }
            "site/options" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val id = params["id"]?.trim().orEmpty()
                val mount = mounts.firstOrNull { it.id == id }
                    ?: return writeJson(output, 400, errorJson("站点不存在"), emptyList(), false)
                val (next, err) = SiteOptionsRules.applyForm(mount.opts, params)
                if (next == null) return writeJson(output, 400, errorJson(err ?: "设置不合法"), emptyList(), false)
                for (ec in next.extractCodes) {
                    if (ec.target.isNotEmpty()) {
                        val targetStat = try { mount.content.stat(ec.target) } catch (_: Throwable) { null }
                        if (targetStat == null) {
                            return writeJson(output, 400, errorJson("提取码「${ec.code}」对应的文件或文件夹不存在：${ec.target}"), emptyList(), false)
                        }
                    }
                }
                for (a in next.aliases) {
                    if (a == mount.slug) return writeJson(output, 400, errorJson("别名不能和本站访问路径相同"), emptyList(), false)
                    if (mounts.any { it.id != id && it.slug == a }) return writeJson(output, 400, errorJson("别名 /$a/ 已被其他站点用作访问路径"), emptyList(), false)
                    if (mounts.any { it.id != id && it.opts.aliases.contains(a) }) return writeJson(output, 400, errorJson("别名 /$a/ 已被其他站点使用"), emptyList(), false)
                }
                for (d in next.domains) {
                    if (mounts.any { it.id != id && it.opts.domains.contains(d) } ||
                        store?.siteOptions?.all()?.any { (sid, so) -> sid != id && so.domains.contains(d) } == true) {
                        return writeJson(output, 400, errorJson("自定义域名 $d 已被其他站点使用"), emptyList(), false)
                    }
                }
                for (eip in next.entryIps) {
                    if (mounts.any { it.id != id && it.opts.entryIps.contains(eip) } ||
                        store?.siteOptions?.all()?.any { (sid, so) -> sid != id && so.entryIps.contains(eip) } == true) {
                        return writeJson(output, 400, errorJson("独立入口 IP $eip 已被其他站点使用"), emptyList(), false)
                    }
                }
                if (next.custom404.isNotEmpty()) {
                    val st = try {
                        mount.content.stat(next.custom404)
                    } catch (_: Throwable) {
                        null
                    }
                    if (st == null || st.isDirectory) {
                        return writeJson(output, 400, errorJson("自定义 404 页面不存在：${next.custom404}"), emptyList(), false)
                    }
                }
                val previous = store?.siteOptions?.get(id) ?: mount.opts
                store?.siteOptions?.set(id, next)
                val error = backend.updateSiteOptions(id, next)
                if (error != null) {
                    store?.siteOptions?.set(id, previous)
                    audit(clientIp, "修改站点高级设置", "失败：$error", false)
                    writeJson(output, 400, errorJson(error), emptyList(), false)
                } else {
                    audit(clientIp, "修改站点高级设置", "${mount.slug}：启用=${next.enabled} 维护=${next.maintenance} 口令=${next.passwordSet} 提取码=${next.extractActive}/${next.extractCodes.size} 仅名单=${next.allowlistOnly}")
                    writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
                }
            }
            "site/formlinks/create" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val siteId = (params["siteId"] ?: params["id"] ?: "").trim()
                val mount = mounts.firstOrNull { it.id == siteId }
                    ?: return writeJson(output, 400, errorJson("站点不存在"), emptyList(), false)
                val label = (params["label"] ?: "").trim()
                if (label.length > FormLinkStore.MAX_LABEL_LEN || label.any { it.code < 0x20 || it.code == 0x7F }) {
                    return writeJson(output, 400, errorJson("标签最多 ${FormLinkStore.MAX_LABEL_LEN} 个字符，且不能包含控制字符"), emptyList(), false)
                }
                var landing = (params["landing"] ?: "").trim().replace('\\', '/')
                while (landing.startsWith("/")) landing = landing.substring(1)
                if (landing == ".") landing = ""
                if (landing.isNotEmpty()) {
                    if (landing.length > FormLinkStore.MAX_LANDING_LEN || landing.any { it.code < 0x20 || it.code == 0x7F } ||
                        !NativeCore.isSafeRelativePath(landing) || landing == "_lanpage" || landing.startsWith("_lanpage/")) {
                        return writeJson(output, 400, errorJson("打开页面路径不合法"), emptyList(), false)
                    }
                    val stLanding = try { mount.content.stat(landing) } catch (_: Throwable) { null }
                    if (stLanding == null || stLanding.isDirectory) {
                        return writeJson(output, 400, errorJson("打开页面不存在或不是具体文件：$landing（留空表示站点首页）"), emptyList(), false)
                    }
                }
                val minsRaw = (params["expiresMinutes"] ?: "").trim()
                val minutes = if (minsRaw.isEmpty()) 1440L else (minsRaw.toLongOrNull() ?: -1L)
                if (minutes < 0L || minutes > 525600L) {
                    return writeJson(output, 400, errorJson("有效期需为 0–525600 分钟（0 表示首次打开前永久有效）"), emptyList(), false)
                }
                val now = System.currentTimeMillis()
                val link = store?.formLinks?.create(mount.id, mount.slug, label, landing, minutes, now)
                    ?: return writeJson(output, 400, errorJson("生成失败，请重试"), emptyList(), false)
                audit(clientIp, "生成一次性表单链接", "${mount.slug}/${link.id} 标签=${label.ifBlank { "无" }} 页面=${landing.ifBlank { "首页" }} 有效期=${if (minutes == 0L) "首次打开前永久" else "${minutes}分钟"}")
                writeJson(output, 200, "{\"ok\":true,\"link\":${formLinkJson(link)}}", emptyList(), false)
            }
            "site/formlinks/revoke" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val siteId = (params["siteId"] ?: "").trim()
                val lid = (params["id"] ?: "").trim().lowercase(Locale.ROOT)
                if (!FormLinkStore.isUuid(lid)) return writeJson(output, 400, errorJson("链接编号不合法"), emptyList(), false)
                val mount = mounts.firstOrNull { it.id == siteId }
                    ?: return writeJson(output, 400, errorJson("站点不存在"), emptyList(), false)
                val cur = store?.formLinks?.find(siteId, lid)
                    ?: return writeJson(output, 404, errorJson("链接不存在或已被删除"), emptyList(), false)
                synchronized(adminLock) {
                    formSessions.remove("${cur.slug}|$lid")
                    formSessions.remove("${mount.slug}|$lid")
                }
                store.formLinks.revoke(siteId, lid, System.currentTimeMillis())
                audit(clientIp, "撤销一次性表单链接", "${cur.slug}/$lid 标签=${cur.label.ifBlank { "无" }}")
                writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
            }
            "site/formlinks/delete" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val siteId = (params["siteId"] ?: "").trim()
                val lid = (params["id"] ?: "").trim().lowercase(Locale.ROOT)
                if (!FormLinkStore.isUuid(lid)) return writeJson(output, 400, errorJson("链接编号不合法"), emptyList(), false)
                val mount = mounts.firstOrNull { it.id == siteId }
                    ?: return writeJson(output, 400, errorJson("站点不存在"), emptyList(), false)
                val cur = store?.formLinks?.find(siteId, lid)
                synchronized(adminLock) {
                    formSessions.remove("${cur?.slug ?: mount.slug}|$lid")
                    formSessions.remove("${mount.slug}|$lid")
                }
                val removed = store?.formLinks?.delete(siteId, lid) == true
                if (!removed) return writeJson(output, 404, errorJson("链接不存在或已被删除"), emptyList(), false)
                audit(clientIp, "删除一次性表单链接", "${cur?.slug ?: mount.slug}/$lid 标签=${cur?.label ?: ""}")
                writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
            }
            "site/reorder" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val id = params["id"]?.trim().orEmpty()
                val direction = when ((params["dir"] ?: params["direction"])?.trim()?.lowercase(Locale.ROOT)) {
                    "up" -> -1
                    "down" -> 1
                    else -> 0
                }
                if (direction == 0) return writeJson(output, 400, errorJson("调整方向不合法"), emptyList(), false)
                val error = backend.moveSite(id, direction)
                if (error != null) writeJson(output, 400, errorJson(error), emptyList(), false)
                else {
                    audit(clientIp, "调整站点顺序", "$id ${if (direction < 0) "上移" else "下移"}")
                    writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
                }
            }
            "site/clone" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val id = params["id"]?.trim().orEmpty()
                val (created, error) = backend.cloneSite(id)
                if (created == null) {
                    writeJson(output, 400, errorJson(error ?: "复制失败"), emptyList(), false)
                } else {
                    audit(clientIp, "复制站点", "$id → ${created.id}（/${created.slug}/）")
                    writeJson(
                        output, 200,
                        "{\"ok\":true,\"id\":${jstr(created.id)},\"slug\":${jstr(created.slug)},\"title\":${jstr(created.title)}}",
                        emptyList(), false
                    )
                }
            }
            "site/refresh" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), emptyList(), false)
                val id = params["id"]?.trim().orEmpty()
                val error = backend.refreshSite(id)
                if (error != null) writeJson(output, 400, errorJson(error), emptyList(), false)
                else {
                    // 2.5.0: compare the live file listing with the snapshot taken at the previous refresh.
                    val m = mounts.firstOrNull { it.id == id }
                    val after = if (m != null) siteFileSnapshot(m) else Triple(-1, -1L, -1L)
                    val before = siteFileSnapshots[id]
                    var note = ""
                    var changed = false
                    if (m != null && after.first >= 0) {
                        if (before != null && after != before) {
                            changed = true
                            note = "更新于 " + SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date()) + "：文件 ${before.first} → ${after.first} 个，总大小 ${formatBytes(before.second)} → ${formatBytes(after.second)}"
                            val cur = store?.siteOptions?.get(id) ?: m.opts
                            val next = cur.copy(changeNote = note.take(120))
                            store?.siteOptions?.set(id, next)
                            backend.updateSiteOptions(id, next)
                        }
                        siteFileSnapshots[id] = after
                    }
                    audit(clientIp, "刷新站点文件", id + (if (changed) "（检测到文件变化：$note）" else "（无变化）"))
                    writeJson(output, 200, "{\"ok\":true,\"changed\":$changed,\"note\":${jstr(note)},\"files\":${after.first}}", emptyList(), false)
                }
            }
            "site/batch" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val act = params["action"]?.trim()?.lowercase(Locale.ROOT).orEmpty()
                if (act != "enable" && act != "disable" && act != "delete") {
                    return writeJson(output, 400, errorJson("批量操作不合法"), emptyList(), false)
                }
                val ids = params["ids"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                if (ids.isEmpty() || ids.size > 200) return writeJson(output, 400, errorJson("请先选择要操作的站点"), emptyList(), false)
                val (affected, error) = backend.batchSites(act, ids)
                if (error != null) {
                    audit(clientIp, "批量操作站点", "失败：$error", false)
                    writeJson(output, 400, errorJson(error), emptyList(), false)
                } else {
                    if (act == "delete") {
                        for (sid in ids) {
                            store?.onSiteDeleted(sid)
                            store?.siteOptions?.delete(sid)
                        }
                    }
                    audit(clientIp, "批量操作站点", "$act × $affected")
                    writeJson(output, 200, "{\"ok\":true,\"affected\":$affected}", emptyList(), false)
                }
            }
            "server" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val port = params["port"]?.trim()?.toIntOrNull()
                if (port == null || port !in 1024..65535) {
                    return writeJson(output, 400, errorJson("端口请填写 1024–65535 之间的数字"), emptyList(), false)
                }
                val snap = backend.serverSnapshot()
                val bindMode = params["bindMode"]?.trim().orEmpty()
                val manualIp = params["manualIp"]?.trim().orEmpty()
                val autoStart = parseOptionalBool(params["autoStart"]) ?: snap.autoStart
                val portalTitle = params["portalTitle"] ?: snap.portalTitle
                val portalSubtitle = params["portalSubtitle"] ?: snap.portalSubtitle
                val portalEnabled = parseOptionalBool(params["portalEnabled"]) ?: snap.portalEnabled
                val directoryListing = parseOptionalBool(params["directoryListing"]) ?: snap.directoryListing
                val visitorMode = params["visitorMode"]?.trim() ?: snap.visitorMode
                val logLimit = params["logLimit"]?.trim()?.toIntOrNull() ?: snap.logLimit
                val outcome = backend.updateServerSettings(
                    port, bindMode, manualIp, autoStart,
                    portalTitle, portalSubtitle, portalEnabled, directoryListing, visitorMode, logLimit
                )
                if (outcome.error != null) {
                    audit(clientIp, "修改服务设置", "失败：${outcome.error}", false)
                    writeJson(output, 400, errorJson(outcome.error), emptyList(), false)
                } else {
                    store?.analytics?.trimRecent(logLimit)
                    audit(clientIp, "修改服务设置", "端口 $port，监听 $bindMode，门户 ${if (portalEnabled) "开" else "关"}，目录列表 ${if (directoryListing) "开" else "关"}，访客模式 $visitorMode")
                    val urlsJson = outcome.urls.joinToString(",", "[", "]") { jstr(it) }
                    writeJson(
                        output, 200,
                        "{\"ok\":true,\"restart\":${outcome.restart},\"urls\":$urlsJson}",
                        emptyList(), false
                    )
                }
            }
            "settings/advanced" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val snap = backend.serverSnapshot()
                var parseError: String? = null
                fun intParam(key: String, fallback: Int): Int {
                    val raw = params[key] ?: return fallback
                    val v = raw.trim().toIntOrNull()
                    if (v == null) {
                        if (parseError == null) parseError = "「$key」需要填写数字"
                        return fallback
                    }
                    return v
                }
                val raw = AdvancedSettings(
                    startupMode = params["startupMode"]?.trim() ?: snap.startupMode,
                    httpsEnabled = parseOptionalBool(params["httpsEnabled"]) ?: snap.httpsEnabled,
                    httpsPort = intParam("httpsPort", snap.httpsPort),
                    httpsRedirect = parseOptionalBool(params["httpsRedirect"]) ?: snap.httpsRedirect,
                    customDomains = params["customDomains"] ?: snap.customDomains,
                    portalAnnouncement = params["portalAnnouncement"] ?: snap.portalAnnouncement,
                    portalFooter = params["portalFooter"] ?: snap.portalFooter,
                    portalTheme = params["portalTheme"]?.trim() ?: snap.portalTheme,
                    globalRateLimit = intParam("globalRateLimit", snap.globalRateLimit),
                    storeWriteLimit = intParam("storeWriteLimit", snap.storeWriteLimit),
                    loginMaxFails = intParam("loginMaxFails", snap.loginMaxFails),
                    loginLockMinutes = intParam("loginLockMinutes", snap.loginLockMinutes),
                    sessionTimeoutMinutes = intParam("sessionTimeoutMinutes", snap.sessionTimeoutMinutes),
                    frameProtect = parseOptionalBool(params["frameProtect"]) ?: snap.frameProtect,
                    logKeepDays = intParam("logKeepDays", snap.logKeepDays),
                    speedtestEnabled = parseOptionalBool(params["speedtestEnabled"]) ?: snap.speedtestEnabled,
                    healthzEnabled = parseOptionalBool(params["healthzEnabled"]) ?: snap.healthzEnabled,
                    workerThreads = intParam("workerThreads", snap.workerThreads),
                    rateLimitExempt = params["rateLimitExempt"] ?: snap.rateLimitExempt,
                    maxConnPerIp = intParam("maxConnPerIp", snap.maxConnPerIp),
                    autoBanEnabled = parseOptionalBool(params["autoBanEnabled"]) ?: snap.autoBanEnabled,
                    autoBanThreshold = intParam("autoBanThreshold", snap.autoBanThreshold),
                    autoBanMinutes = intParam("autoBanMinutes", snap.autoBanMinutes),
                    dailyStopTime = params["dailyStopTime"]?.trim() ?: snap.dailyStopTime,
                    idleStopMinutes = intParam("idleStopMinutes", snap.idleStopMinutes),
                    lowSpaceMb = intParam("lowSpaceMb", snap.lowSpaceMb),
                    // ---- 2.5.0 ----
                    adminAllowlist = params["adminAllowlist"] ?: snap.adminAllowlist,
                    globalMaintenance = parseOptionalBool(params["globalMaintenance"]) ?: snap.globalMaintenance,
                    globalMaintenanceMsg = params["globalMaintenanceMsg"] ?: snap.globalMaintenanceMsg,
                    uaBlocklist = params["uaBlocklist"] ?: snap.uaBlocklist,
                    bandwidthKbps = intParam("bandwidthKbps", snap.bandwidthKbps),
                    dailyIpLimit = intParam("dailyIpLimit", snap.dailyIpLimit),
                    sensitiveGuard = parseOptionalBool(params["sensitiveGuard"]) ?: snap.sensitiveGuard,
                    strictMethods = parseOptionalBool(params["strictMethods"]) ?: snap.strictMethods,
                    globalHeaders = params["globalHeaders"] ?: snap.globalHeaders,
                    logNoUa = parseOptionalBool(params["logNoUa"]) ?: snap.logNoUa,
                    backupEnabled = parseOptionalBool(params["backupEnabled"]) ?: snap.backupEnabled,
                    backupTime = params["backupTime"]?.trim() ?: snap.backupTime,
                    backupKeep = intParam("backupKeep", snap.backupKeep),
                    portalAccent = params["portalAccent"] ?: snap.portalAccent
                )
                if (parseError != null) return writeJson(output, 400, errorJson(parseError ?: "参数不合法"), emptyList(), false)
                val (checked, vErr) = validateAdvancedSettings(raw)
                if (checked == null) return writeJson(output, 400, errorJson(vErr ?: "高级设置不合法"), emptyList(), false)
                val outcome = backend.updateAdvancedSettings(checked)
                if (outcome.error != null) {
                    audit(clientIp, "修改高级设置", "失败：${outcome.error}", false)
                    writeJson(output, 400, errorJson(outcome.error), emptyList(), false)
                } else {
                    audit(clientIp, "修改高级设置", "启动=${checked.startupMode} HTTPS=${checked.httpsEnabled}:${checked.httpsPort} 跳转=${checked.httpsRedirect} 主题=${checked.portalTheme} 限速=${checked.globalRateLimit} 写限速=${checked.storeWriteLimit} 锁定=${checked.loginMaxFails}次/${checked.loginLockMinutes}分 会话=${checked.sessionTimeoutMinutes}分 点击劫持防护=${checked.frameProtect}")
                    val urlsJson = outcome.urls.joinToString(",", "[", "]") { jstr(it) }
                    writeJson(
                        output, 200,
                        "{\"ok\":true,\"restart\":${outcome.restart},\"urls\":$urlsJson,\"httpsActive\":${backend.httpsActive()}}",
                        emptyList(), false
                    )
                }
            }
            "settings/reset" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val outcome = backend.resetAdvancedSettings()
                if (outcome.error != null) {
                    writeJson(output, 400, errorJson(outcome.error), emptyList(), false)
                } else {
                    audit(clientIp, "恢复默认高级设置", "保留账号、站点、访客与黑名单")
                    val urlsJson = outcome.urls.joinToString(",", "[", "]") { jstr(it) }
                    writeJson(output, 200, "{\"ok\":true,\"restart\":${outcome.restart},\"urls\":$urlsJson}", emptyList(), false)
                }
            }
            "dns/save" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val enabled = parseOptionalBool(params["enabled"]) ?: false
                val portRaw = params["port"]?.trim().orEmpty()
                val port = if (portRaw.isEmpty()) DnsRules.DEFAULT_PORT else (portRaw.toIntOrNull() ?: -1)
                if (!DnsRules.isPortNumber(port)) {
                    return writeJson(output, 400, errorJson("DNS 端口请填写 1–65535 之间的数字（标准 DNS 端口是 53）"), emptyList(), false)
                }
                val (ups, upErr) = DnsRules.parseUpstreams(params["upstream"])
                if (ups == null) return writeJson(output, 400, errorJson(upErr ?: "上游 DNS 不合法"), emptyList(), false)
                val outcome = backend.updateDnsSettings(enabled, port, ups.joinToString(", "))
                if (outcome.error != null) {
                    audit(clientIp, "保存本地 DNS 设置", "失败：${outcome.error}", false)
                    writeJson(output, 400, errorJson(outcome.error), emptyList(), false)
                } else {
                    audit(clientIp, "保存本地 DNS 设置", if (enabled) "开启，UDP 端口 $port，上游 ${ups.joinToString(", ")}" else "关闭")
                    writeJson(output, 200, "{\"ok\":true,\"restart\":${outcome.restart}}", emptyList(), false)
                }
            }
            "tls/generate" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val resetRoot = parseOptionalBool(params["resetRoot"]) ?: false
                val outcome = backend.regenerateTls(resetRoot)
                if (outcome.error != null) {
                    audit(clientIp, if (resetRoot) "重置 HTTPS 根证书" else "重签 HTTPS 证书", "失败：${outcome.error}", false)
                    writeJson(output, 400, errorJson(outcome.error), emptyList(), false)
                } else {
                    audit(clientIp, if (resetRoot) "重置 HTTPS 根证书" else "重签 HTTPS 证书", "已生成新的本地证书")
                    val urlsJson = outcome.urls.joinToString(",", "[", "]") { jstr(it) }
                    writeJson(output, 200, "{\"ok\":true,\"restart\":${outcome.restart},\"urls\":$urlsJson}", emptyList(), false)
                }
            }
            "access" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val mode = params["mode"]?.trim().orEmpty()
                if (!isValidVisitorMode(mode)) return writeJson(output, 400, errorJson("访问模式不合法"), emptyList(), false)
                val error = backend.updateVisitorMode(mode)
                if (error != null) writeJson(output, 400, errorJson(error), emptyList(), false)
                else {
                    audit(clientIp, "修改访问模式", if (mode == VISITOR_MODE_ALLOWLIST) "仅名单设备可访问" else "所有设备可访问")
                    writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
                }
            }
            "visitor/add" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val vs = store?.visitors ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), false)
                val expMinutes = params["expiresMinutes"]?.trim()?.toLongOrNull() ?: 0L
                val expAtRaw = params["expiresAt"]?.trim().orEmpty()
                var expiresAt = if (expMinutes > 0L) System.currentTimeMillis() + expMinutes * 60_000L else 0L
                if (expMinutes < 0L || expMinutes > 525600L) return writeJson(output, 400, errorJson("临时有效期需在 0–525600 分钟（365 天）之间"), emptyList(), false)
                if (expAtRaw.isNotEmpty()) {
                    val (ms, e) = SiteOptionsRules.parseExpiresAt(expAtRaw)
                    if (ms == null) return writeJson(output, 400, errorJson(e ?: "有效期格式不正确"), emptyList(), false)
                    if (ms > 0L) expiresAt = ms
                }
                val (rule, error) = vs.add(params["name"], params["pattern"], params["note"], System.currentTimeMillis(), expiresAt)
                if (rule == null) {
                    writeJson(output, 400, errorJson(error ?: "保存失败"), emptyList(), false)
                } else {
                    audit(clientIp, "添加访客", "${rule.name} / ${rule.pattern}" + (if (rule.expiresAt > 0L) "（临时至 ${AdminJson.timeText(rule.expiresAt)}）" else ""))
                    writeJson(output, 200, "{\"ok\":true,\"id\":${jstr(rule.id)}}", emptyList(), false)
                }
            }
            "visitor/update" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val vs = store?.visitors ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), false)
                var newExp: Long? = null
                if (params.containsKey("expiresMinutes")) {
                    val m = params["expiresMinutes"]?.trim()?.toLongOrNull() ?: 0L
                    if (m < 0L || m > 525600L) return writeJson(output, 400, errorJson("临时有效期需在 0–525600 分钟（365 天）之间"), emptyList(), false)
                    newExp = if (m > 0L) System.currentTimeMillis() + m * 60_000L else 0L
                } else if (params.containsKey("expiresAt")) {
                    val raw = params["expiresAt"]?.trim().orEmpty()
                    if (raw.isEmpty() || raw == "0") newExp = 0L
                    else {
                        val (ms, e) = SiteOptionsRules.parseExpiresAt(raw)
                        if (ms == null) return writeJson(output, 400, errorJson(e ?: "有效期格式不正确"), emptyList(), false)
                        newExp = ms
                    }
                }
                val error = vs.update(params["id"]?.trim().orEmpty(), params["name"], params["pattern"], params["note"], newExp)
                if (error != null) writeJson(output, 400, errorJson(error), emptyList(), false)
                else {
                    audit(clientIp, "修改访客", params["id"]?.trim().orEmpty())
                    writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
                }
            }
            "visitor/delete" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val vs = store?.visitors ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), false)
                val vid = params["id"]?.trim().orEmpty()
                if (vs.delete(vid)) {
                    audit(clientIp, "删除访客", vid)
                    writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
                } else {
                    writeJson(output, 400, errorJson("访客不存在或已被删除"), emptyList(), false)
                }
            }
            "visitor/import" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val vs = store?.visitors ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), false)
                val text = (params["text"] ?: params["lines"]).orEmpty().removePrefix("\uFEFF")
                val allLines = text.split('\n').map { it.trim().trim('"') }.filter { it.isNotEmpty() }
                if (allLines.isEmpty()) return writeJson(output, 400, errorJson("请粘贴要导入的名单，每行格式：名称, IP, 说明（支持逗号 / 制表符 / 分号）"), emptyList(), false)
                val firstCells = allLines.first().split(',', '，', '\t', ';').map { it.trim().lowercase(Locale.ROOT) }
                val lines = if (firstCells.any { it == "名称" || it == "name" || it == "姓名" } || firstCells.any { it == "ip" || it == "ip地址" || it == "网段" }) allLines.drop(1) else allLines
                if (lines.isEmpty()) return writeJson(output, 400, errorJson("没有可导入的数据行（只发现了表头）"), emptyList(), false)
                if (lines.size > 500) return writeJson(output, 400, errorJson("一次最多导入 500 行"), emptyList(), false)
                var added = 0
                var skipped = 0
                val errors = ArrayList<String>()
                for ((index, line) in lines.withIndex()) {
                    val parts = line.split(',', '，', '\t', ';').map { it.trim().trim('"') }
                    val name = parts.getOrNull(0)?.takeIf { it.isNotEmpty() }
                    val pattern = parts.getOrNull(1)?.takeIf { it.isNotEmpty() }
                    val note = if (parts.size > 2) parts.drop(2).filter { it.isNotEmpty() }.joinToString(", ") else ""
                    if (pattern == null) {
                        skipped++
                        if (errors.size < 12) errors.add("第 ${index + 1} 行：缺少 IP 或网段（格式：名称, IP, 说明）")
                        continue
                    }
                    val (rule, error) = vs.add(name ?: pattern, pattern, note)
                    if (rule == null) {
                        skipped++
                        if (errors.size < 12) errors.add("第 ${index + 1} 行：${error ?: "格式不正确"}")
                    } else {
                        added++
                    }
                }
                audit(clientIp, "批量导入访客", "成功 $added 条，跳过 $skipped 条")
                writeJson(
                    output, 200,
                    "{\"ok\":true,\"added\":$added,\"skipped\":$skipped,\"errors\":${JsonUtil.strArray(errors)}}",
                    emptyList(), false
                )
            }
            "block/add" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val bs = store?.blocks ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), false)
                val (rule, error) = bs.add(params["name"], params["pattern"], params["note"])
                if (rule == null) writeJson(output, 400, errorJson(error ?: "保存失败"), emptyList(), false)
                else {
                    audit(clientIp, "添加黑名单", "${rule.name} / ${rule.pattern}")
                    writeJson(output, 200, "{\"ok\":true,\"id\":${jstr(rule.id)}}", emptyList(), false)
                }
            }
            "block/update" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val bs = store?.blocks ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), false)
                val error = bs.update(params["id"]?.trim().orEmpty(), params["name"], params["pattern"], params["note"])
                if (error != null) writeJson(output, 400, errorJson(error), emptyList(), false)
                else {
                    audit(clientIp, "修改黑名单", params["id"]?.trim().orEmpty())
                    writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
                }
            }
            "block/delete" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val bs = store?.blocks ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), false)
                val bid = params["id"]?.trim().orEmpty()
                if (bs.delete(bid)) {
                    audit(clientIp, "删除黑名单", bid)
                    writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
                } else {
                    writeJson(output, 400, errorJson("黑名单规则不存在或已被删除"), emptyList(), false)
                }
            }
            "ticket/add" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val ts = store?.tickets ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), false)
                val ttl = params["ttlMinutes"]?.trim()?.toIntOrNull() ?: 60
                val maxUses = params["maxUses"]?.trim()?.toIntOrNull() ?: 0
                val rawSite = params["site"]?.trim().orEmpty()
                if (rawSite.isNotEmpty() && mounts.none { it.slug == rawSite }) {
                    return writeJson(output, 400, errorJson("绑定的站点不存在"), emptyList(), false)
                }
                val (ticket, error) = ts.add(params["label"], ttl, maxUses, System.currentTimeMillis(), rawSite)
                if (ticket == null) {
                    writeJson(output, 400, errorJson(error ?: "生成失败"), emptyList(), false)
                } else {
                    audit(clientIp, "生成通行券", "${ticket.label}（${ticket.maxUses.let { if (it == 0) "不限次数" else "$it 次" }}${if (rawSite.isNotEmpty()) "，仅限站点 $rawSite" else ""}）")
                    val ticketUrl = if (rawSite.isNotEmpty()) "/?ticket=${ticket.token}&next=/$rawSite/" else "/?ticket=${ticket.token}"
                    writeJson(
                        output, 200,
                        "{\"ok\":true,\"id\":${jstr(ticket.id)},\"label\":${jstr(ticket.label)},\"token\":${jstr(ticket.token)},\"site\":${jstr(rawSite)},\"url\":${jstr(ticketUrl)},\"expiresAt\":${ticket.expiresAt},\"maxUses\":${ticket.maxUses}}",
                        emptyList(), false
                    )
                }
            }
            "ticket/revoke" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val ts = store?.tickets ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), false)
                val tid = params["id"]?.trim().orEmpty()
                if (ts.revoke(tid)) {
                    audit(clientIp, "撤销通行券", tid)
                    writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
                } else {
                    writeJson(output, 400, errorJson("通行券不存在"), emptyList(), false)
                }
            }
            "ticket/delete" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val ts = store?.tickets ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), false)
                val tid = params["id"]?.trim().orEmpty()
                if (ts.delete(tid)) {
                    audit(clientIp, "删除通行券", tid)
                    writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
                } else {
                    writeJson(output, 400, errorJson("通行券不存在"), emptyList(), false)
                }
            }
            "live" -> {
                if (method == "POST") return writeJson(output, 405, errorJson("请求方式不支持"), listOf("Allow: GET, HEAD"))
                writeJson(output, 200, liveJson(), listOf("Cache-Control: no-store"), head)
            }
            "live/clear" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                liveMonitor.clearRecent()
                audit(clientIp, "清空实时请求列表", "仅清空内存中的最近完成请求")
                writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
            }
            "logs" -> {
                if (method == "POST") return writeJson(output, 405, errorJson("请求方式不支持"), listOf("Allow: GET, HEAD"))
                val snap = store?.analytics?.snapshot() ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), head)
                val limit = (queryParams["limit"]?.toIntOrNull() ?: 200).coerceIn(1, 2000)
                writeJson(output, 200, AdminJson.logsJson(snap, queryParams, limit, backend.logLimit()), emptyList(), head)
            }
            "logs/clear" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val st = store ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), false)
                st.analytics.clear()
                st.flush()
                audit(clientIp, "清空访问记录", "清空请求分析数据")
                writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
            }
            "data" -> {
                if (method == "POST") return writeJson(output, 405, errorJson("请求方式不支持"), listOf("Allow: GET, HEAD"))
                val st = store ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), head)
                val siteId = queryParams["site"]?.trim().orEmpty()
                val site = backend.sitesSnapshot().firstOrNull { it.id == siteId }
                    ?: return writeJson(output, 404, errorJson("站点不存在"), emptyList(), head)
                val collection = queryParams["collection"]?.trim()?.takeIf { it.isNotEmpty() }
                val q = queryParams["q"]?.trim()?.lowercase(Locale.ROOT).orEmpty()
                val json = if (collection != null) {
                    var records = st.data.records(siteId, collection)
                    if (q.isNotEmpty()) records = records.filter { it.value.lowercase(Locale.ROOT).contains(q) }
                    "{\"ok\":true,\"site\":${jstr(site.id)},\"collection\":${jstr(collection)},\"records\":${AdminJson.records(records)}}"
                } else {
                    val all = st.data.exportSite(siteId)
                    val sb = StringBuilder("{\"ok\":true,\"site\":").append(jstr(site.id)).append(",\"collections\":{")
                    var i = 0
                    for ((name, records) in all) {
                        if (i++ > 0) sb.append(',')
                        val shown = if (q.isEmpty()) records else records.filter { it.value.lowercase(Locale.ROOT).contains(q) }
                        sb.append(jstr(name)).append(':').append(AdminJson.records(shown))
                    }
                    sb.append("}}").toString()
                }
                writeJson(output, 200, json, emptyList(), head)
            }
            "data/delete" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val st = store ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), false)
                val siteId = params["site"]?.trim().orEmpty()
                val collection = params["collection"]?.trim().orEmpty()
                val id = params["id"]?.trim()?.toLongOrNull()
                    ?: return writeJson(output, 400, errorJson("记录编号不合法"), emptyList(), false)
                if (st.data.delete(siteId, collection, id)) {
                    audit(clientIp, "删除本地数据记录", "$collection #$id")
                    writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
                } else {
                    writeJson(output, 400, errorJson("记录不存在或已被删除"), emptyList(), false)
                }
            }
            "data/clear" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val st = store ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), false)
                val siteId = params["site"]?.trim().orEmpty()
                if (backend.sitesSnapshot().none { it.id == siteId }) {
                    return writeJson(output, 400, errorJson("站点不存在"), emptyList(), false)
                }
                val collection = params["collection"]?.trim()?.takeIf { it.isNotEmpty() }
                val removed = st.data.clear(siteId, collection)
                audit(clientIp, "清空本地数据", "$siteId ${collection ?: "全部集合"}，共 $removed 条")
                writeJson(output, 200, "{\"ok\":true,\"removed\":$removed}", emptyList(), false)
            }
            "export" -> {
                if (method == "POST") return writeJson(output, 405, errorJson("请求方式不支持"), listOf("Allow: GET, HEAD"))
                val st = store ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), head)
                val what = queryParams["what"]?.trim() ?: "logs"
                val now = System.currentTimeMillis()
                val dateKey = st.analytics.dateKey(now)
                val csvFormat = queryParams["format"]?.trim()?.lowercase(Locale.ROOT) == "csv"
                if (csvFormat && (what == "logs" || what == "visitors" || what == "audit" || what == "auditlog")) {
                    val snap = st.analytics.snapshot()
                    val sb = StringBuilder("\uFEFF")
                    if (what == "logs") {
                        val siteFilter = queryParams["site"]?.trim().orEmpty()
                        val logRows = if (siteFilter.isEmpty()) snap.recent else snap.recent.filter { it.site == siteFilter }
                        sb.append("时间,IP,访客,站点,方法,路径,状态,字节,类型,UA\r\n")
                        for (e in logRows) {
                            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(e.ts))
                            sb.append(csvCell(ts)).append(',').append(csvCell(e.ip)).append(',').append(csvCell(e.name)).append(',')
                                .append(csvCell(e.site)).append(',').append(csvCell(e.method)).append(',').append(csvCell(e.path)).append(',')
                                .append(e.status).append(',').append(e.bytes).append(',').append(csvCell(e.kind)).append(',').append(csvCell(e.ua)).append("\r\n")
                        }
                        audit(clientIp, "导出数据", "访问记录 CSV（${logRows.size} 行${if (siteFilter.isEmpty()) "" else "，站点 $siteFilter"}）")
                        writeCsv(output, "lanpage-logs-$dateKey${if (siteFilter.isEmpty()) "" else "-$siteFilter"}.csv", sb.toString(), head)
                    } else if (what == "visitors") {
                        sb.append("类型,名称,规则,说明,创建时间,过期时间,次数上限,已用次数,绑定站点,最后使用\r\n")
                        for (v in st.visitors.snapshot()) {
                            sb.append("访客,").append(csvCell(v.name)).append(',').append(csvCell(v.pattern)).append(',').append(csvCell(v.note)).append(",,,,,,\r\n")
                        }
                        for (b in st.blocks.snapshot()) {
                            sb.append("黑名单,").append(csvCell(b.name)).append(',').append(csvCell(b.pattern)).append(',').append(csvCell(b.note)).append(",,,,,,\r\n")
                        }
                        for (t in st.tickets.snapshot()) {
                            sb.append("通行券,").append(csvCell(t.label)).append(',').append(csvCell(t.token)).append(",,")
                                .append(t.createdAt).append(',').append(t.expiresAt).append(',').append(t.maxUses).append(',').append(t.uses).append(',')
                                .append(csvCell(t.site)).append(',').append(t.lastUsedAt).append("\r\n")
                        }
                        audit(clientIp, "导出数据", "访客/黑名单/通行券 CSV")
                        writeCsv(output, "lanpage-access-$dateKey.csv", sb.toString(), head)
                    } else {
                        sb.append("时间,IP,动作,详情,成功\r\n")
                        for (a in st.audit.snapshot()) {
                            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(a.ts))
                            sb.append(csvCell(ts)).append(',').append(csvCell(a.ip)).append(',').append(csvCell(a.action)).append(',')
                                .append(csvCell(a.detail)).append(',').append(if (a.ok) "是" else "否").append("\r\n")
                        }
                        audit(clientIp, "导出数据", "后台审计 CSV")
                        writeCsv(output, "lanpage-audit-$dateKey.csv", sb.toString(), head)
                    }
                    return
                }
                if (what == "collection") {
                    val siteId = queryParams["site"]?.trim().orEmpty()
                    val site = backend.sitesSnapshot().firstOrNull { it.id == siteId }
                        ?: return writeJson(output, 404, errorJson("站点不存在"), emptyList(), head)
                    val col = queryParams["collection"]?.trim().orEmpty()
                    if (SiteData.validCollection(col) == null) return writeJson(output, 400, errorJson("集合名不合法"), emptyList(), head)
                    val records = st.data.records(siteId, col)
                    val cols = LinkedHashSet<String>()
                    val rows = ArrayList<Map<String, String>>()
                    for (r in records) {
                        val m = flatJsonFields(r.value)
                        cols.addAll(m.keys)
                        rows.add(m)
                    }
                    val sb = StringBuilder("\uFEFF")
                    sb.append("id,createdAt")
                    for (c in cols) sb.append(',').append(csvCell(c))
                    sb.append("\r\n")
                    val tsFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
                    for ((ri, r) in records.withIndex()) {
                        sb.append(r.id).append(',').append(csvCell(tsFmt.format(Date(r.createdAt))))
                        val m = rows.getOrNull(ri) ?: emptyMap()
                        for (c in cols) sb.append(',').append(csvCell(m[c] ?: ""))
                        sb.append("\r\n")
                    }
                    audit(clientIp, "导出数据", "站点 ${site.slug} 集合 $col CSV（${records.size} 行）")
                    writeCsv(output, "lanpage-${site.slug}-$col-$dateKey.csv", sb.toString(), head)
                    return
                }
                when (what) {
                    "logs" -> {
                        val json = AdminJson.logsExportJson(backend, st, now)
                        audit(clientIp, "导出数据", "访问记录 JSON")
                        writeJson(
                            output, 200, json,
                            listOf("Content-Disposition: attachment; filename=\"lanpage-logs-$dateKey.json\""), head
                        )
                    }
                    "config" -> {
                        val cfg = buildConfigBackup(backend, st, now)
                        audit(clientIp, "导出数据", "配置备份 JSON")
                        writeJson(output, 200, cfg, listOf("Content-Disposition: attachment; filename=\"lanpage-config-$dateKey.json\""), head)
                    }
                    "diag" -> {
                        val diag = buildDiagBundle(backend, st, now)
                        audit(clientIp, "导出数据", "诊断包 JSON")
                        writeJson(output, 200, diag, listOf("Content-Disposition: attachment; filename=\"lanpage-diag-$dateKey.json\""), head)
                    }
                    "data" -> {
                        val siteId = queryParams["site"]?.trim().orEmpty()
                        val site = backend.sitesSnapshot().firstOrNull { it.id == siteId }
                            ?: return writeJson(output, 404, errorJson("站点不存在"), emptyList(), head)
                        val json = AdminJson.dataExportJson(site, st, now)
                        audit(clientIp, "导出数据", "站点 ${site.slug} 本地数据 JSON")
                        writeJson(
                            output, 200, json,
                            listOf("Content-Disposition: attachment; filename=\"lanpage-data-${site.slug}.json\""), head
                        )
                    }
                    "visitors" -> {
                        val json = AdminJson.accessExportJson(backend, st, now)
                        audit(clientIp, "导出数据", "访客名单 / 黑名单 / 通行券 JSON")
                        writeJson(
                            output, 200, json,
                            listOf("Content-Disposition: attachment; filename=\"lanpage-access-$dateKey.json\""), head
                        )
                    }
                    "audit" -> {
                        val json = AdminJson.auditExportJson(backend, st, now)
                        audit(clientIp, "导出数据", "后台审计日志 JSON")
                        writeJson(
                            output, 200, json,
                            listOf("Content-Disposition: attachment; filename=\"lanpage-audit-$dateKey.json\""), head
                        )
                    }
                    else -> writeJson(output, 400, errorJson("不支持的导出类型"), emptyList(), head)
                }
            }
            "portcheck" -> {
                if (method == "POST") return writeJson(output, 405, errorJson("请求方式不支持"), listOf("Allow: GET, HEAD"))
                val port = queryParams["port"]?.trim()?.toIntOrNull() ?: 0
                if (port !in 1..65535) return writeJson(output, 400, errorJson("端口需要在 1–65535 之间"), emptyList(), head)
                var available = true
                var message = ""
                try {
                    java.net.ServerSocket().use { ss ->
                        ss.reuseAddress = true
                        ss.bind(java.net.InetSocketAddress("127.0.0.1", port))
                    }
                } catch (e: Throwable) {
                    available = false
                    message = e.message ?: "端口被占用或没有权限监听"
                }
                writeJson(output, 200, "{\"ok\":true,\"port\":$port,\"available\":$available,\"message\":${jstr(message)}}", emptyList(), head)
            }
            "data/clear-all" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val st = store ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), false)
                val removed = st.data.clearAll()
                audit(clientIp, "清空全部站点数据", "移除了 $removed 条本地行为数据")
                writeJson(output, 200, "{\"ok\":true,\"removed\":$removed}", emptyList(), false)
            }
            "audit" -> {
                if (method == "POST") return writeJson(output, 405, errorJson("请求方式不支持"), listOf("Allow: GET, HEAD"))
                val st = store ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), head)
                val limit = (queryParams["limit"]?.toIntOrNull() ?: 200).coerceIn(1, AuditStore.MAX_ENTRIES)
                writeJson(output, 200, AdminJson.auditJson(st, queryParams, limit), emptyList(), head)
            }
            "audit/clear" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val st = store ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), false)
                st.audit.clear()
                audit(clientIp, "清空审计日志", "后台操作审计记录已清空")
                st.flush()
                writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
            }
            "account" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val creds = backend.credentials()
                val currentPass = params["currentPass"].orEmpty()
                if (!secureEquals(currentPass, creds.pass)) {
                    audit(clientIp, "修改账号密码", "当前密码验证失败", false)
                    return writeJson(output, 403, errorJson("当前密码不正确，无法修改账号或密码"), emptyList(), false)
                }
                val user = params["user"]?.trim()?.takeIf { it.isNotEmpty() } ?: creds.user
                val newPass = params["newPass"].orEmpty()
                val confirm = params["confirmPass"]
                if (confirm != null && confirm != newPass) {
                    return writeJson(output, 400, errorJson("两次输入的新密码不一致"), emptyList(), false)
                }
                if (!user.equals(creds.user, ignoreCase = true)) {
                    backend.accountStore()?.primaryRenameConflict(user)?.let { conflict ->
                        if (conflict) return writeJson(output, 400, errorJson("用户名「$user」已被其他后台账号使用，请先修改或删除该账号"), emptyList(), false)
                    }
                }
                val finalPass = if (newPass.isEmpty()) creds.pass else newPass
                val error = backend.updateCredentials(user, finalPass)
                if (error != null) {
                    audit(clientIp, "修改账号密码", "失败：$error", false)
                    writeJson(output, 400, errorJson(error), emptyList(), false)
                } else {
                    try {
                        backend.accountStore()?.syncPrimary(user, finalPass)
                    } catch (_: Throwable) {
                    }
                    clearAdminSessions()
                    audit(clientIp, "修改账号密码", "后台账号已更新，所有会话已退出")
                    writeJson(output, 200, "{\"ok\":true,\"relogin\":true}", listOf("Set-Cookie: ${clearCookie()}"), false)
                }
            }
            // ================= 2.5.0 admin APIs =================
            "sessions" -> {
                if (method == "POST") return writeJson(output, 405, errorJson("请求方式不支持"), listOf("Allow: GET, HEAD"))
                val now = System.currentTimeMillis()
                val current = validateSession(cookieHeader, backend)
                val sb = StringBuilder("{\"ok\":true,\"sessions\":[")
                var i = 0
                synchronized(adminLock) {
                    for ((tok, exp) in sessions) {
                        if (exp < now) continue
                        val m = sessionMeta[tok] ?: SessionMeta(now, now, "", "", "")
                        if (i > 0) sb.append(',')
                        sb.append("{\"id\":").append(jstr(sessionIdOf(tok)))
                        sb.append(",\"current\":").append(tok == current)
                        sb.append(",\"created\":").append(m.created)
                        sb.append(",\"createdText\":").append(jstr(AdminJson.timeText(m.created)))
                        sb.append(",\"lastSeen\":").append(m.lastSeen)
                        sb.append(",\"lastSeenText\":").append(jstr(AdminJson.timeText(m.lastSeen)))
                        sb.append(",\"expiresAt\":").append(exp)
                        sb.append(",\"ip\":").append(jstr(m.ip))
                        sb.append(",\"ua\":").append(jstr(m.ua))
                        sb.append(",\"user\":").append(jstr(sessionUsers[tok] ?: backend.credentials().user))
                        sb.append(",\"role\":").append(jstr(sessionRoleOf(tok)))
                        sb.append('}')
                        i++
                    }
                }
                sb.append("]}")
                writeJson(output, 200, sb.toString(), emptyList(), head)
            }
            "session/revoke" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val sid = params["id"]?.trim().orEmpty()
                val tok = findSessionByShortId(sid)
                if (tok == null) return writeJson(output, 404, errorJson("会话不存在或已失效"), emptyList(), false)
                synchronized(adminLock) { sessions.remove(tok); sessionRoles.remove(tok); sessionUsers.remove(tok) }
                sessionMeta.remove(tok)
                val self = tok == sessionToken
                audit(clientIp, "注销后台会话", "会话 $sid" + (if (self) "（当前会话）" else ""))
                writeJson(output, 200, "{\"ok\":true,\"self\":$self}", if (self) listOf("Set-Cookie: ${clearCookie()}") else emptyList(), false)
            }
            "sessions/clear" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                var removed = 0
                synchronized(adminLock) {
                    val it = sessions.keys.iterator()
                    while (it.hasNext()) {
                        val k = it.next()
                        if (k != sessionToken) { it.remove(); sessionMeta.remove(k); sessionRoles.remove(k); sessionUsers.remove(k); removed++ }
                    }
                }
                audit(clientIp, "清理其他后台会话", "已注销 $removed 个其他设备上的会话")
                writeJson(output, 200, "{\"ok\":true,\"removed\":$removed}", emptyList(), false)
            }
            // ================= 2.6.0 one-click public deployment (GitHub Pages) =================
            "deploy/state" -> {
                if (method == "POST") return writeJson(output, 405, errorJson("请求方式不支持"), listOf("Allow: GET, HEAD"))
                writeJson(output, 200, deployStateBody(backend.deployManager()), emptyList(), head)
            }
            "deploy/github/connect" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val mgr = backend.deployManager() ?: return writeJson(output, 503, errorJson(backend.deployUnavailableError()), emptyList(), false)
                val outcome = mgr.githubConnect(params["token"].orEmpty())
                if (!outcome.ok) {
                    audit(clientIp, "连接 GitHub 账号", "失败：${outcome.error}", false)
                    writeJson(output, 400, errorJson(outcome.error ?: "连接失败"), emptyList(), false)
                } else {
                    val acct = mgr.githubAccount()
                    audit(clientIp, "连接 GitHub 账号", "已连接 @" + (acct?.login ?: "未知"))
                    writeJson(output, 200, "{\"ok\":true,\"login\":${jstr(acct?.login ?: "")}}", emptyList(), false)
                }
            }
            "deploy/github/disconnect" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val mgr = backend.deployManager() ?: return writeJson(output, 503, errorJson(backend.deployUnavailableError()), emptyList(), false)
                mgr.githubDisconnect()
                audit(clientIp, "断开 GitHub 账号", "已清除本机保存的 GitHub 令牌")
                writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
            }
            "deploy/github/deploy" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val mgr = backend.deployManager() ?: return writeJson(output, 503, errorJson(backend.deployUnavailableError()), emptyList(), false)
                val siteId = params["site"]?.trim().orEmpty()
                val mount = mounts.firstOrNull { it.id == siteId }
                    ?: return writeJson(output, 404, errorJson("站点不存在或已被删除"), emptyList(), false)
                val repo = params["repo"]?.trim().orEmpty()
                val privateRepo = parseOptionalBool(params["private"]) ?: false
                val msg = params["message"]?.trim().orEmpty()
                val site = Site(mount.id, mount.slug, mount.title, mount.entry, 0L)
                val outcome = mgr.deployGitHub(site, mount.content, repo, privateRepo, msg)
                if (!outcome.ok) {
                    audit(clientIp, "一键部署到 GitHub", "失败：${outcome.error}", false)
                    writeJson(output, 400, errorJson(outcome.error ?: "部署失败"), emptyList(), false)
                } else {
                    audit(clientIp, "一键部署到 GitHub", "${mount.slug} → ${outcome.record?.repo ?: ""}（${outcome.url ?: ""}）")
                    writeJson(output, 200, "{\"ok\":true,\"url\":${jstr(outcome.url ?: "")},\"message\":${jstr(outcome.message ?: "")},\"record\":${deployRecordJson(outcome.record)}}", emptyList(), false)
                }
            }
            // 2.7.0 generic multi-provider routes (github / cloudflare / netlify)
            "deploy/connect" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val provider = params["provider"]?.trim()?.lowercase().orEmpty().ifEmpty { DeployProviders.GITHUB }
                if (provider !in DeployProviders.ALL) return writeJson(output, 400, errorJson("不支持的部署平台"), emptyList(), false)
                val outcome = backend.connectDeployAccount(provider, params["token"].orEmpty(), params["accountId"]?.trim().orEmpty())
                val label = DeployProviders.label(provider)
                if (!outcome.ok) {
                    audit(clientIp, "连接 $label 账号", "失败：${outcome.error}", false)
                    writeJson(output, 400, errorJson(outcome.error ?: "连接失败"), emptyList(), false)
                } else {
                    val a = backend.deployManager()?.account(provider)
                    audit(clientIp, "连接 $label 账号", "已连接 " + (a?.login ?: "未知"))
                    writeJson(output, 200, "{\"ok\":true,\"provider\":${jstr(provider)},\"login\":${jstr(a?.login ?: "")},\"message\":${jstr(outcome.message ?: "")}}", emptyList(), false)
                }
            }
            "deploy/disconnect" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val provider = params["provider"]?.trim()?.lowercase().orEmpty().ifEmpty { DeployProviders.GITHUB }
                if (provider !in DeployProviders.ALL) return writeJson(output, 400, errorJson("不支持的部署平台"), emptyList(), false)
                backend.disconnectDeployAccount(provider)
                val label = DeployProviders.label(provider)
                audit(clientIp, "断开 $label 账号", "已清除本机保存的 $label 令牌")
                writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
            }
            "deploy/run" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val provider = params["provider"]?.trim()?.lowercase().orEmpty().ifEmpty { DeployProviders.GITHUB }
                if (provider !in DeployProviders.ALL) return writeJson(output, 400, errorJson("不支持的部署平台"), emptyList(), false)
                val mgr = backend.deployManager() ?: return writeJson(output, 503, errorJson(backend.deployUnavailableError()), emptyList(), false)
                val siteId = params["site"]?.trim().orEmpty()
                val mount = mounts.firstOrNull { it.id == siteId }
                    ?: return writeJson(output, 404, errorJson("站点不存在或已被删除"), emptyList(), false)
                val target = (params["repo"] ?: params["target"] ?: params["name"])?.trim().orEmpty()
                val privateRepo = parseOptionalBool(params["private"]) ?: false
                val msg = params["message"]?.trim().orEmpty()
                val site = Site(mount.id, mount.slug, mount.title, mount.entry, 0L)
                val outcome = mgr.deploySite(site, mount.content, provider, target, privateRepo, msg)
                val label = DeployProviders.label(provider)
                if (!outcome.ok) {
                    audit(clientIp, "一键部署到 $label", "失败：${outcome.error}", false)
                    writeJson(output, 400, errorJson(outcome.error ?: "部署失败"), emptyList(), false)
                } else {
                    audit(clientIp, "一键部署到 $label", "${mount.slug} → ${outcome.record?.repo ?: ""}（${outcome.url ?: ""}）")
                    writeJson(output, 200, "{\"ok\":true,\"provider\":${jstr(provider)},\"url\":${jstr(outcome.url ?: "")},\"message\":${jstr(outcome.message ?: "")},\"record\":${deployRecordJson(outcome.record)}}", emptyList(), false)
                }
            }
            "deploy/refresh" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val mgr = backend.deployManager() ?: return writeJson(output, 503, errorJson(backend.deployUnavailableError()), emptyList(), false)
                val outcome = mgr.refreshRecord(params["id"]?.trim().orEmpty())
                if (!outcome.ok) {
                    writeJson(output, 400, errorJson(outcome.error ?: "刷新失败"), emptyList(), false)
                } else {
                    writeJson(output, 200, "{\"ok\":true,\"message\":${jstr(outcome.message ?: "")},\"record\":${deployRecordJson(outcome.record)}}", emptyList(), false)
                }
            }
            "deploy/delete" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val mgr = backend.deployManager() ?: return writeJson(output, 503, errorJson(backend.deployUnavailableError()), emptyList(), false)
                val id = params["id"]?.trim().orEmpty()
                val removed = mgr.deleteRecord(id)
                audit(clientIp, "删除部署记录", id)
                writeJson(output, 200, "{\"ok\":true,\"removed\":$removed}", emptyList(), false)
            }
            // ================= 2.7.0 site password gate log =================
            "sitegate/logs" -> {
                if (method == "POST") return writeJson(output, 405, errorJson("请求方式不支持"), listOf("Allow: GET, HEAD"))
                val st = store ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), head)
                val limit = (queryParams["limit"]?.toIntOrNull() ?: 200).coerceIn(1, SiteGateStore.MAX_ENTRIES)
                writeJson(output, 200, siteGateLogJson(st, queryParams, limit), emptyList(), head)
            }
            "sitegate/clear" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val st = store ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), false)
                val before = st.gateLog.snapshot().size
                st.gateLog.clear()
                audit(clientIp, "清空站点密码记录", "已清空 $before 条输入密码 / 解锁记录")
                writeJson(output, 200, "{\"ok\":true,\"removed\":$before}", emptyList(), false)
            }
            "totp/status" -> {
                if (method == "POST") return writeJson(output, 405, errorJson("请求方式不支持"), listOf("Allow: GET, HEAD"))
                val ts = totpStore ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), head)
                writeJson(output, 200, "{\"ok\":true,\"enabled\":${ts.isEnabled()},\"pending\":${ts.hasSecret() && !ts.isEnabled()}}", emptyList(), head)
            }
            "totp/setup" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val ts = totpStore ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), false)
                if (ts.isEnabled()) return writeJson(output, 400, errorJson("两步验证已开启；如需重新生成，请先关闭两步验证"), emptyList(), false)
                val secret = ts.setup()
                val user = backend.credentials().user
                audit(clientIp, "设置两步验证", "已生成新的 TOTP 密钥（尚未启用）")
                writeJson(
                    output, 200,
                    "{\"ok\":true,\"secret\":${jstr(secret)},\"uri\":${jstr(Totp.otpauthUri(secret, user))},\"account\":${jstr(user)}}",
                    emptyList(), false
                )
            }
            "totp/enable" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val ts = totpStore ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), false)
                val err = ts.enable(params["code"])
                if (err != null) {
                    audit(clientIp, "开启两步验证", "失败：$err", false)
                    writeJson(output, 400, errorJson(err), emptyList(), false)
                } else {
                    audit(clientIp, "开启两步验证", "之后登录后台需要密码 + 6 位动态验证码")
                    writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
                }
            }
            "totp/disable" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val ts = totpStore ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), false)
                if (ts.isEnabled() && !Totp.verify(ts.pendingSecret(), params["code"], System.currentTimeMillis(), 1)) {
                    return writeJson(output, 400, errorJson("请输入手机上当前有效的 6 位验证码以关闭两步验证"), emptyList(), false)
                }
                ts.disable()
                audit(clientIp, "关闭两步验证", "后台登录恢复为仅密码")
                writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
            }
            "ban/add" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val target = params["ip"]?.trim().orEmpty()
                if (!isValidIpv4(target)) return writeJson(output, 400, errorJson("请填写正确的 IPv4 地址，例如 192.168.1.50"), emptyList(), false)
                if (isLoopbackIp(target)) return writeJson(output, 400, errorJson("不能封禁本机回环地址 127.0.0.1"), emptyList(), false)
                val minutes = params["minutes"]?.trim()?.toIntOrNull() ?: 30
                if (minutes !in 1..1440) return writeJson(output, 400, errorJson("封禁时长需在 1–1440 分钟之间"), emptyList(), false)
                val reason = (params["reason"]?.trim().orEmpty().take(60)).ifEmpty { "管理员手动封禁" }
                val until = System.currentTimeMillis() + minutes * 60_000L
                manualBans[target] = AutoBanInfoState(until, reason, 0)
                audit(clientIp, "手动临时封禁", "$target ${minutes} 分钟（$reason）")
                writeJson(output, 200, "{\"ok\":true,\"ip\":${jstr(target)},\"until\":$until}", emptyList(), false)
            }
            "ban/remove" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val target = params["ip"]?.trim().orEmpty()
                val removed = manualBans.remove(target) != null
                if (removed) audit(clientIp, "解除临时封禁", target)
                writeJson(output, 200, "{\"ok\":true,\"removed\":$removed}", emptyList(), false)
            }
            "stats/reset" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val st = store ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), false)
                st.analytics.resetStats()
                st.flush()
                audit(clientIp, "重置访问统计", "已清零访问计数、每日趋势、24 小时热力与热门文件排行（保留访客名单 / 黑名单 / 通行券 / 站点数据）")
                writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
            }
            "selfcheck" -> {
                if (method == "POST") return writeJson(output, 405, errorJson("请求方式不支持"), listOf("Allow: GET, HEAD"))
                writeJson(output, 200, selfCheckJson(backend, clientIp), emptyList(), head)
            }
            "backups" -> {
                if (method == "POST") return writeJson(output, 405, errorJson("请求方式不支持"), listOf("Allow: GET, HEAD"))
                val st = store ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), head)
                val sb = StringBuilder("{\"ok\":true,\"enabled\":${backend.backupEnabled()},\"time\":${jstr(backend.backupTime())},\"keep\":${backend.backupKeep()},\"items\":[")
                for ((i, f) in listBackups(st).withIndex()) {
                    if (i > 0) sb.append(',')
                    sb.append("{\"name\":").append(jstr(f.name)).append(",\"size\":").append(f.length()).append(",\"mtime\":").append(f.lastModified()).append(",\"timeText\":").append(jstr(AdminJson.timeText(f.lastModified()))).append('}')
                }
                sb.append("]}")
                writeJson(output, 200, sb.toString(), emptyList(), head)
            }
            "backup/create" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val st = store ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), false)
                val f = try {
                    createBackup(st, params["name"] ?: "manual", backend.backupKeep())
                } catch (e: Throwable) {
                    null
                }
                if (f == null) return writeJson(output, 500, errorJson("备份写入失败"), emptyList(), false)
                audit(clientIp, "创建本地备份", f.name)
                writeJson(output, 200, "{\"ok\":true,\"name\":${jstr(f.name)},\"size\":${f.length()}}", emptyList(), false)
            }
            "backup/delete" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val st = store ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), false)
                val name = params["name"]?.trim().orEmpty()
                val f = File(backupsDir(st), name)
                if (name.isEmpty() || name.contains('/') || name.contains("\\") || !name.endsWith(".json") || !f.isFile) {
                    return writeJson(output, 404, errorJson("备份文件不存在"), emptyList(), false)
                }
                val ok = f.delete()
                if (ok) audit(clientIp, "删除本地备份", name)
                writeJson(output, if (ok) 200 else 500, if (ok) "{\"ok\":true}" else errorJson("删除失败"), emptyList(), false)
            }
            "backup/download" -> {
                if (method == "POST") return writeJson(output, 405, errorJson("请求方式不支持"), listOf("Allow: GET, HEAD"))
                val st = store ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), head)
                val name = queryParams["name"]?.trim().orEmpty()
                val f = File(backupsDir(st), name)
                if (name.isEmpty() || name.contains('/') || name.contains("\\") || !name.endsWith(".json") || !f.isFile) {
                    return writeJson(output, 404, errorJson("备份文件不存在"), emptyList(), head)
                }
                writeSimple(
                    output, "200 OK", f.readBytes(), "application/json; charset=utf-8",
                    listOf("Content-Disposition: attachment; filename=\"$name\"", "Cache-Control: no-store"), head
                )
            }
            "data/stats" -> {
                if (method == "POST") return writeJson(output, 405, errorJson("请求方式不支持"), listOf("Allow: GET, HEAD"))
                val st = store ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), head)
                writeJson(output, 200, dataStatsJson(st, backend), emptyList(), head)
            }
            "data/import" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                val st = store ?: return writeJson(output, 503, errorJson("本地存储不可用"), emptyList(), false)
                val siteId = params["site"]?.trim().orEmpty()
                if (backend.sitesSnapshot().none { it.id == siteId }) return writeJson(output, 404, errorJson("站点不存在"), emptyList(), false)
                val collection = params["collection"]?.trim().orEmpty()
                if (SiteData.validCollection(collection) == null) return writeJson(output, 400, errorJson("集合名需为 1–24 位小写字母、数字、- 或 _"), emptyList(), false)
                val text = (params["text"] ?: params["data"]).orEmpty().removePrefix("\uFEFF").trim()
                if (text.isEmpty()) return writeJson(output, 400, errorJson("请粘贴要导入的 JSON 数组或 CSV 文本"), emptyList(), false)
                val (values, parseErr) = parseImportValues(text, 200)
                if (values == null) return writeJson(output, 400, errorJson(parseErr ?: "导入内容格式不正确"), emptyList(), false)
                var added = 0
                var skipped = 0
                val errors = ArrayList<String>()
                for ((idx, v) in values.withIndex()) {
                    val (rec, err) = st.data.add(siteId, collection, v)
                    if (rec == null) {
                        skipped++
                        if (errors.size < 8) errors.add("第 ${idx + 1} 条：${err ?: "写入失败"}")
                    } else added++
                }
                audit(clientIp, "导入本地数据", "集合 $collection：成功 $added 条，跳过 $skipped 条")
                writeJson(output, 200, "{\"ok\":true,\"added\":$added,\"skipped\":$skipped,\"errors\":${JsonUtil.strArray(errors)}}", emptyList(), false)
            }
            "stop" -> {
                if (method != "POST") return writeJson(output, 405, errorJson("请使用 POST"), listOf("Allow: POST"))
                audit(clientIp, "停止服务", "从网页后台停止局域网服务")
                writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
                try {
                    store?.flush()
                    backend.requestStop()
                } catch (_: Throwable) {
                }
            }
            else -> writeJson(output, 404, errorJson("接口不存在"), emptyList(), head)
        }
    }

    // ---------------------------------------------------------------------
    // Audit, login sessions & low level helpers
    // ---------------------------------------------------------------------

    private fun audit(ip: String, action: String, detail: String, ok: Boolean = true) {
        try {
            store?.audit?.add(ip, action, detail.take(180), ok)
        } catch (_: Throwable) {
        }
    }

    private fun attemptLogin(ip: String, user: String, pass: String, backend: AdminBackend): LoginResult {
        val now = System.currentTimeMillis()
        val maxFails = backend.loginMaxFails().coerceIn(3, 10)
        val lockMinutes = backend.loginLockMinutes().coerceIn(1, 30)
        val lockMs = lockMinutes * 60_000L
        val ttlMs = backend.sessionTimeoutMinutes().coerceIn(15, 720) * 60_000L
        synchronized(adminLock) {
            val state = loginStates[ip]
            if (state != null && state.lockedUntil > now) {
                val secs = ((state.lockedUntil - now + 999) / 1000).coerceAtLeast(1)
                return LoginResult(null, "尝试次数过多，请 $secs 秒后再试", true)
            }
            if (state != null && state.lockedUntil in 1..now) {
                state.lockedUntil = 0L
                state.fails = 0
            }
        }
        val creds = backend.credentials()
        val acctStore = backend.accountStore()
        var ok = false
        var loginUser = creds.user
        var role = AccountRoles.ADMIN
        if (acctStore != null) {
            try {
                acctStore.syncPrimary(creds.user, creds.pass)
                val account = acctStore.verify(user, pass)
                if (account != null) {
                    ok = true
                    loginUser = account.user
                    role = account.role
                }
            } catch (_: Throwable) {
                ok = false
            }
        } else {
            ok = secureEquals(user, creds.user) and secureEquals(pass, creds.pass)
        }
        synchronized(adminLock) {
            if (!ok) {
                val state = loginStates[ip] ?: LoginState()
                state.fails += 1
                var rateLimited = false
                if (state.fails >= maxFails) {
                    state.fails = 0
                    state.lockedUntil = now + lockMs
                    rateLimited = true
                }
                loginStates[ip] = state
                val message = if (rateLimited) "尝试次数过多，请 ${lockMs / 1000} 秒后再试" else "账号或密码不正确"
                return LoginResult(null, message, rateLimited)
            }
            loginStates.remove(ip)
            var token = newToken()
            while (sessions.containsKey(token)) token = newToken()
            sessions[token] = now + ttlMs
            sessionRoles[token] = role
            sessionUsers[token] = loginUser
            return LoginResult(token, null, false, loginUser, role)
        }
    }

    /** 2.9.0: 账号被改名/降级/删除后，立即同步或注销其已有会话。 */
    private fun refreshAccountSessions(store: AccountStore?, newName: String, oldName: String = "") {
        val targets = setOf(newName.trim().lowercase(Locale.ROOT), oldName.trim().lowercase(Locale.ROOT)).filter { it.isNotEmpty() }
        if (targets.isEmpty()) return
        val all = try {
            store?.all() ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
        synchronized(adminLock) {
            for (tok in sessions.keys.toList()) {
                val cur = sessionUsers[tok] ?: continue
                if (cur.lowercase(Locale.ROOT) !in targets) continue
                val acc = all.firstOrNull { it.user.equals(cur, ignoreCase = true) }
                if (acc == null) {
                    sessions.remove(tok)
                    sessionRoles.remove(tok)
                    sessionUsers.remove(tok)
                    sessionMeta.remove(tok)
                } else {
                    sessionRoles[tok] = acc.role
                    sessionUsers[tok] = acc.user
                }
            }
        }
    }

    private fun validateSession(cookieHeader: String?, backend: AdminBackend): String? {
        val token = tokenFromCookie(cookieHeader) ?: return null
        val ttlMs = backend.sessionTimeoutMinutes().coerceIn(15, 720) * 60_000L
        synchronized(adminLock) {
            val expiry = sessions[token] ?: return null
            val now = System.currentTimeMillis()
            if (expiry < now) {
                sessions.remove(token)
                sessionRoles.remove(token)
                sessionUsers.remove(token)
                return null
            }
            sessions[token] = now + ttlMs
            sessionMeta[token]?.let { it.lastSeen = now }
            return token
        }
    }

    private fun tokenFromCookie(header: String?): String? = cookieValue(header, COOKIE_NAME)

    private fun cookieValue(header: String?, name: String): String? {
        if (header == null) return null
        for (part in header.split(';')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            if (part.substring(0, eq).trim() == name) {
                val token = part.substring(eq + 1).trim()
                if (token.isNotEmpty()) return token
            }
        }
        return null
    }

    private fun sessionCookie(token: String, ttlSeconds: Int): String =
        "$COOKIE_NAME=$token; Path=/; HttpOnly; SameSite=Strict; Max-Age=$ttlSeconds"

    private fun clearCookie(): String = "$COOKIE_NAME=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0"

    private fun newToken(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        val sb = StringBuilder()
        for (b in bytes) sb.append(String.format(Locale.ROOT, "%02x", b.toInt() and 0xFF))
        return sb.toString()
    }

    private fun secureEquals(a: String, b: String): Boolean {
        val left = a.toByteArray(Charsets.UTF_8)
        val right = b.toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(left, right)
    }

    private fun parseForm(body: ByteArray): Map<String, String> {
        val out = HashMap<String, String>()
        if (body.isEmpty()) return out
        val text = String(body, Charsets.UTF_8)
        for (pair in text.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val rawKey = if (eq >= 0) pair.substring(0, eq) else pair
            val rawValue = if (eq >= 0) pair.substring(eq + 1) else ""
            val key = formDecode(rawKey) ?: continue
            val value = formDecode(rawValue) ?: continue
            out[key] = value
        }
        return out
    }

    private fun formDecode(text: String): String? = percentDecode(text.replace('+', ' '))

    private fun errorJson(message: String): String = JsonUtil.error(message)

    private fun jstr(value: String): String = JsonUtil.str(value)

    // ---------------------------------------------------------------------
    // 3.0.0: built-in file viewer endpoints + NAS mode
    // ---------------------------------------------------------------------

    private fun isLanClientIp(raw: String): Boolean {
        var ip = normalizeIp(raw).lowercase(Locale.ROOT)
        val pct = ip.indexOf('%'); if (pct > 0) ip = ip.substring(0, pct)
        if (ip.startsWith("[") && ip.endsWith("]")) ip = ip.substring(1, ip.length - 1)
        if (ip == "::1" || ip == "0:0:0:0:0:0:0:1" || ip.startsWith("127.")) return true
        if (ip.startsWith("fe80:") || ip.startsWith("fc") || ip.startsWith("fd")) return true
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        if (a == 10) return true
        if (a == 192 && b == 168) return true
        if (a == 172 && b in 16..31) return true
        if (a == 169 && b == 254) return true
        if (a == 100 && b in 64..127) return true
        return false
    }

    private fun nasSessionOf(cookieHeader: String?): NasSession? {
        val tok = cookieValue(cookieHeader, NAS_COOKIE) ?: return null
        synchronized(adminLock) {
            val sess = nasSessions[tok] ?: return null
            val now = System.currentTimeMillis()
            if (now - sess.lastSeen > 12L * 3600_000L) { nasSessions.remove(tok); return null }
            sess.lastSeen = now
            if (nasSessions.size > 200) nasSessions.entries.removeAll { now - it.value.lastSeen > 12L * 3600_000L }
            return sess
        }
    }

    private fun nasClearCookie(): String = "$NAS_COOKIE=; Path=/nas; HttpOnly; SameSite=Strict; Max-Age=0"

    private fun nasErr(output: OutputStream, status: Int, message: String, head: Boolean = false) {
        writeJson(output, status, "{\"ok\":false,\"error\":${jstr(message)}}", emptyList(), head)
    }

    private fun nasResolve(root: File, relRaw: String?): File? {
        val rel = (relRaw ?: "").trim().trimStart('/').trimEnd('/')
        if (rel.isEmpty()) return root
        if (rel.contains('\\') || rel.contains('\u0000')) return null
        return Sites.safeFileUnder(root, rel)
    }

    private fun nasRelOf(root: File, file: File): String {
        return try {
            val r = root.canonicalFile.toPath().relativize(file.canonicalFile.toPath()).toString().replace('\\', '/')
            r.trim('/')
        } catch (_: Throwable) { "" }
    }

    private fun nasSafeName(nameRaw: String?): String? {
        val n = (nameRaw ?: "").trim()
        if (n.isEmpty() || n == "." || n == ".." || n.length > 180) return null
        if (n.contains('/') || n.contains('\\') || n.contains('\u0000') || n.startsWith(".upload-")) return null
        return n
    }

    private fun handleNasUploadRaw(client: Socket, input: InputStream, output: OutputStream, target: String, contentLength: Long, cookieHeader: String?) {
        try {
            if (admin?.nasEnabled() != true) { nasErr(output, 404, "Not Found"); return }
            val ip = try { normalizeIp(client.inetAddress?.hostAddress ?: "unknown") } catch (_: Throwable) { "unknown" }
            if (!isLanClientIp(ip)) { nasErr(output, 403, "NAS 模式仅限局域网访问"); return }
            if (nasSessionOf(cookieHeader) == null) { nasErr(output, 401, "请先登录 NAS"); return }
            if (contentLength < 0L || contentLength > 1024L * 1024L * 1024L) {
                disableKeepAlive(output); nasErr(output, 413, "上传文件大小需在 0 B–1 GB 之间"); return
            }
            val q = if (target.contains('?')) parseQuery(target.substringAfter('?')) else emptyMap()
            val root = admin?.nasFolder() ?: run { nasErr(output, 500, "NAS 文件夹不可用"); return }
            val dir = nasResolve(root, q["path"]) ?: run { nasErr(output, 400, "目录路径不合法"); return }
            if (!dir.isDirectory) { nasErr(output, 404, "目标目录不存在"); return }
            val name = nasSafeName(q["name"]) ?: run { nasErr(output, 400, "文件名不合法（不能包含斜杠或 ..）"); return }
            val dest = File(dir, name).canonicalFile
            if (!dest.path.startsWith(dir.canonicalPath + File.separator)) { nasErr(output, 400, "文件名不合法"); return }
            val overwrite = parseOptionalBool(q["overwrite"]) ?: false
            if (dest.exists() && !overwrite) { nasErr(output, 409, "同名文件已存在：$name"); return }
            val tmp = File(dir, ".upload-" + System.nanoTime() + ".part")
            var read = 0L
            try {
                tmp.outputStream().use { out ->
                    val buf = ByteArray(128 * 1024)
                    var left = contentLength
                    while (left > 0L) {
                        val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (n < 0) break
                        out.write(buf, 0, n)
                        left -= n
                        read += n
                    }
                    out.flush()
                }
                if (read != contentLength) {
                    try { tmp.delete() } catch (_: Throwable) {}
                    disableKeepAlive(output); nasErr(output, 400, "上传数据不完整（$read / $contentLength 字节）"); return
                }
                if (dest.exists()) { try { dest.delete() } catch (_: Throwable) {} }
                if (!tmp.renameTo(dest)) {
                    tmp.inputStream().use { ins -> dest.outputStream().use { outs -> ins.copyTo(outs) } }
                    try { tmp.delete() } catch (_: Throwable) {}
                }
            } catch (t: Throwable) {
                try { tmp.delete() } catch (_: Throwable) {}
                disableKeepAlive(output); nasErr(output, 500, "保存文件失败：${t.message ?: t.javaClass.simpleName}"); return
            }
            val rel = nasRelOf(root, dest)
            disableKeepAlive(output)
            writeJson(output, 200, "{\"ok\":true,\"name\":${jstr(name)},\"path\":${jstr(rel)},\"size\":$read}", emptyList(), false)
        } catch (t: Throwable) {
            try { disableKeepAlive(output); nasErr(output, 500, "上传失败：${t.message ?: t.javaClass.simpleName}") } catch (_: Throwable) {}
        }
    }

    private fun sendLocalFile(
        output: OutputStream,
        file: File,
        rangeHeader: String?,
        head: Boolean,
        mime: String,
        download: Boolean,
        extraHeaders: List<String> = emptyList()
    ) {
        val total = file.length()
        val base = ArrayList<String>()
        base.add("Content-Type: $mime")
        base.add("X-Content-Type-Options: nosniff")
        base.add("Accept-Ranges: bytes")
        base.add("Cache-Control: no-store")
        if (download) base.add("Content-Disposition: ${contentDisposition(file.name)}")
        base.addAll(extraHeaders)
        disableKeepAlive(output)
        fun copyRange(start: Long, len: Long) {
            if (head || len <= 0L) return
            try {
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(start)
                    val buf = ByteArray(128 * 1024)
                    var left = len
                    while (left > 0L) {
                        val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        left -= n
                    }
                }
                output.flush()
            } catch (_: Throwable) {}
        }
        when (val range = parseRange(rangeHeader, total)) {
            is RangeResult.Unsatisfiable -> writeHeaders(output, "416 Range Not Satisfiable", base + listOf("Content-Range: bytes */$total", "Content-Length: 0"))
            is RangeResult.Valid -> {
                val len = range.end - range.start + 1
                writeHeaders(output, "206 Partial Content", base + listOf("Content-Range: bytes ${range.start}-${range.end}/$total", "Content-Length: $len"))
                copyRange(range.start, len)
            }
            RangeResult.None -> {
                writeHeaders(output, "200 OK", base + listOf("Content-Length: $total"))
                copyRange(0L, total)
            }
        }
    }

    private fun sendArchiveHandle(
        output: OutputStream,
        handle: ArchiveHandle,
        entryName: String,
        rangeHeader: String?,
        head: Boolean,
        extraHeaders: List<String> = emptyList()
    ) {
        try {
            val total = handle.size
            val mime = FileTools.mimeOf(entryName)
            val base = ArrayList<String>()
            base.add("Content-Type: $mime")
            base.add("X-Content-Type-Options: nosniff")
            base.add("Accept-Ranges: bytes")
            base.add("Cache-Control: no-store")
            base.add("Content-Disposition: inline; filename*=UTF-8''${percentEncodeSegment(entryName.substringAfterLast('/'))}")
            base.addAll(extraHeaders)
            disableKeepAlive(output)
            fun skip(n: Long): Boolean {
                var left = n
                val buf = ByteArray(32 * 1024)
                while (left > 0L) {
                    val got = handle.stream.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (got <= 0) return false
                    left -= got
                }
                return true
            }
            fun copy(len: Long) {
                if (head || len <= 0L) return
                var left = len
                val buf = ByteArray(128 * 1024)
                while (left > 0L) {
                    val got = handle.stream.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (got <= 0) break
                    output.write(buf, 0, got)
                    left -= got
                }
                output.flush()
            }
            when (val range = parseRange(rangeHeader, total)) {
                is RangeResult.Unsatisfiable -> writeHeaders(output, "416 Range Not Satisfiable", base + listOf("Content-Range: bytes */$total", "Content-Length: 0"))
                is RangeResult.Valid -> {
                    val len = range.end - range.start + 1
                    if (!skip(range.start)) { writeHeaders(output, "500 Internal Server Error", base + listOf("Content-Length: 0")); return }
                    writeHeaders(output, "206 Partial Content", base + listOf("Content-Range: bytes ${range.start}-${range.end}/$total", "Content-Length: $len"))
                    copy(len)
                }
                RangeResult.None -> {
                    writeHeaders(output, "200 OK", base + listOf("Content-Length: $total"))
                    copy(total)
                }
            }
        } catch (_: Throwable) {
        } finally {
            try { handle.close() } catch (_: Throwable) {}
        }
    }

    private fun streamHash(input: InputStream, alg: String): String {
        val javaAlg = when (alg.trim().lowercase(Locale.ROOT)) {
            "md5" -> "MD5"
            "sha1", "sha-1" -> "SHA-1"
            else -> "SHA-256"
        }
        val md = MessageDigest.getInstance(javaAlg)
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            md.update(buf, 0, n)
        }
        return md.digest().joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xFF) }
    }

    private fun hashLabel(alg: String): String = when (alg.trim().lowercase(Locale.ROOT)) {
        "md5" -> "MD5"
        "sha1", "sha-1" -> "SHA-1"
        else -> "SHA-256"
    }

    /** Handles /<slug>/_lanpage/{hash,media-meta,zip/list,zip/entry,zip/hash}. Returns true when handled. */
    private fun handleSiteFileTool(
        output: OutputStream,
        mount: SiteMount,
        pathRel: String,
        method: String,
        head: Boolean,
        queryParams: Map<String, String>,
        rangeHeader: String?
    ): Boolean {
        val sub = pathRel.removePrefix("_lanpage/")
        val known = sub == "hash" || sub == "media-meta" || sub == "zip/list" || sub == "zip/entry" || sub == "zip/hash" || sub == "queue/status"
        if (!known) return false
        if (method != "GET" && method != "HEAD") {
            sendError(output, 405, "Method Not Allowed", false, listOf("Allow: GET, HEAD"))
            return true
        }
        fun contentRel(): String? {
            val rel = (queryParams["path"] ?: "").trim().trimStart('/').trimEnd('/')
            if (!NativeCore.isSafeRelativePath(rel)) return null
            val st = try { mount.content.stat(rel) } catch (_: Throwable) { null } ?: return null
            if (st.isDirectory) return null
            return rel
        }
        fun fail(code: Int, msg: String) { writeJson(output, code, "{\"ok\":false,\"error\":${jstr(msg)}}", emptyList(), head) }
        when (sub) {
            "queue/status" -> {
                val rel = (queryParams["path"] ?: "").trim().trimStart('/')
                if (rel.isEmpty() || !NativeCore.isSafeRelativePath(rel)) { fail(400, "路径不合法"); return true }
                val key = mount.id + "|" + rel
                val uplink = try { admin?.downloadSettings()?.uplinkMbps ?: 100 } catch (_: Throwable) { 100 }
                val st = downloadQueue.status(key, queryParams["dq"], uplink)
                if (st == null) {
                    writeJson(output, 200, "{\"ok\":false,\"expired\":true}", emptyList(), head)
                } else {
                    val sb = StringBuilder("{\"ok\":true")
                    sb.append(",\"ready\":").append(st["ready"] == true)
                    sb.append(",\"ticket\":").append(jstr(st["ticket"]?.toString() ?: ""))
                    sb.append(",\"position\":").append(st["position"] ?: 1)
                    sb.append(",\"ahead\":").append(st["ahead"] ?: 0)
                    sb.append(",\"waiting\":").append(st["waiting"] ?: 1)
                    sb.append(",\"maxConcurrent\":").append(st["maxConcurrent"] ?: 1)
                    sb.append(",\"active\":").append(st["active"] ?: 0)
                    sb.append(",\"sizeBytes\":").append(st["sizeBytes"] ?: 0L)
                    sb.append(",\"estWaitSec\":").append(st["estWaitSec"] ?: 0)
                    sb.append("}")
                    writeJson(output, 200, sb.toString(), emptyList(), head)
                }
                return true
            }
            "media-meta" -> {
                val rel = contentRel() ?: run { fail(404, "文件不存在"); return true }
                val file = mount.content.fileFor(rel)
                val meta = FileTools.audioMeta(file) { mount.content.open(rel, 0L) }
                val size = try { mount.content.stat(rel)?.size ?: 0L } catch (_: Throwable) { 0L }
                writeJson(output, 200,
                    "{\"ok\":true,\"name\":${jstr(rel.substringAfterLast('/'))},\"size\":$size,\"title\":${jstr(meta.title)},\"artist\":${jstr(meta.artist)},\"album\":${jstr(meta.album)},\"cover\":${jstr(meta.cover)},\"format\":${jstr(meta.format)}}",
                    emptyList(), head)
                return true
            }
            "hash" -> {
                val rel = contentRel() ?: run { fail(404, "文件不存在"); return true }
                val alg = (queryParams["alg"] ?: "sha256").lowercase(Locale.ROOT)
                val file = mount.content.fileFor(rel)
                val hash = FileTools.hash(file, { mount.content.open(rel, 0L) }, alg) ?: run { fail(500, "计算哈希失败"); return true }
                val size = try { mount.content.stat(rel)?.size ?: 0L } catch (_: Throwable) { 0L }
                writeJson(output, 200, "{\"ok\":true,\"alg\":${jstr(hashLabel(alg))},\"hash\":${jstr(hash)},\"size\":$size,\"name\":${jstr(rel.substringAfterLast('/'))}}", emptyList(), head)
                return true
            }
            "zip/list" -> {
                val rel = contentRel() ?: run { fail(404, "压缩包不存在"); return true }
                val file = mount.content.fileFor(rel)
                val entries = FileTools.listArchive(file, { mount.content.open(rel, 0L) }, 3000) ?: run { fail(400, "无法读取压缩包（仅支持 ZIP 格式）"); return true }
                val sb = StringBuilder("{\"ok\":true,\"archive\":${jstr(rel.substringAfterLast('/'))},\"total\":${entries.size},\"entries\":[")
                for ((i, e) in entries.withIndex()) {
                    if (i > 0) sb.append(',')
                    sb.append("{\"name\":").append(jstr(e.name))
                        .append(",\"size\":").append(e.size)
                        .append(",\"compressed\":").append(e.compressed)
                        .append(",\"dir\":").append(e.dir)
                        .append(",\"time\":").append(e.mtime)
                        .append(",\"kind\":").append(jstr(FileTools.previewKind(e.name))).append('}')
                }
                sb.append("]}")
                writeJson(output, 200, sb.toString(), emptyList(), head)
                return true
            }
            "zip/entry" -> {
                val rel = contentRel() ?: run { fail(404, "压缩包不存在"); return true }
                val entry = queryParams["entry"].orEmpty()
                if (entry.isEmpty() || entry.contains("..")) { fail(400, "条目路径不合法"); return true }
                val file = mount.content.fileFor(rel)
                val handle = FileTools.openArchiveEntry(file, { mount.content.open(rel, 0L) }, entry) ?: run { fail(404, "压缩包内不存在该文件"); return true }
                sendArchiveHandle(output, handle, entry, rangeHeader, head)
                return true
            }
            "zip/hash" -> {
                val rel = contentRel() ?: run { fail(404, "压缩包不存在"); return true }
                val entry = queryParams["entry"].orEmpty()
                val alg = (queryParams["alg"] ?: "sha256").lowercase(Locale.ROOT)
                val file = mount.content.fileFor(rel)
                val handle = FileTools.openArchiveEntry(file, { mount.content.open(rel, 0L) }, entry) ?: run { fail(404, "压缩包内不存在该文件"); return true }
                val hash = try { handle.use { streamHash(it.stream, alg) } } catch (_: Throwable) { null } ?: run { fail(500, "计算哈希失败"); return true }
                writeJson(output, 200, "{\"ok\":true,\"alg\":${jstr(hashLabel(alg))},\"hash\":${jstr(hash)},\"entry\":${jstr(entry)}}", emptyList(), head)
                return true
            }
        }
        return false
    }

    private fun handleNas(
        output: OutputStream,
        decoded: String,
        method: String,
        head: Boolean,
        body: ByteArray,
        cookieHeader: String?,
        ip: String,
        queryParams: Map<String, String>,
        rangeHeader: String?,
        contentLength: Long
    ) {
        val backend = admin ?: run { sendError(output, 404, "Not Found", head); return }
        if (decoded == "/nas") { redirect(output, "/nas/"); return }
        // static NAS page assets
        if (decoded == "/nas/" || decoded == "/nas/index.html") {
            if (method != "GET" && method != "HEAD") { sendError(output, 405, "Method Not Allowed", head, listOf("Allow: GET, HEAD")); return }
            val html = (adminAssets?.nasHtml?.takeIf { it.isNotBlank() }
                ?: "<!doctype html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>LanPage NAS</title></head><body><h2>LanPage NAS</h2><p>NAS 页面资源未加载。</p></body></html>")
                .replace("__LANPAGE_LANG__", I18n.current().code)
            writeSimple(output, "200 OK", html.toByteArray(Charsets.UTF_8), "text/html; charset=utf-8", listOf("X-Content-Type-Options: nosniff"), head, cacheControl = "no-store")
            return
        }
        if (decoded == "/nas/nas.css" || decoded == "/nas/nas.js") {
            if (method != "GET" && method != "HEAD") { sendError(output, 405, "Method Not Allowed", head, listOf("Allow: GET, HEAD")); return }
            val isJs = decoded.endsWith(".js")
            val text = (if (isJs) adminAssets?.nasJs else adminAssets?.nasCss).orEmpty()
            if (text.isEmpty()) { sendError(output, 404, "Not Found", head); return }
            writeSimple(output, "200 OK", text.toByteArray(Charsets.UTF_8), if (isJs) "application/javascript; charset=utf-8" else "text/css; charset=utf-8", listOf("X-Content-Type-Options: nosniff"), head, cacheControl = "no-store")
            return
        }
        if (!decoded.startsWith("/nas/api/")) { sendError(output, 404, "Not Found", head); return }
        val action = decoded.removePrefix("/nas/api/").trimEnd('/')
        val q = HashMap(queryParams)
        if (method == "POST" && body.isNotEmpty()) q.putAll(parseForm(body))

        if (action == "login") {
            if (method != "POST") { nasErr(output, 405, "请使用 POST 登录"); return }
            val user = (q["user"] ?: "").trim()
            val pass = q["pass"].orEmpty()
            val creds = backend.credentials()
            val store = backend.accountStore()
            var role = AccountRoles.ADMIN
            var ok = false
            if (user.isNotEmpty() && pass.isNotEmpty()) {
                if (store != null) {
                    try { store.syncPrimary(creds.user, creds.pass) } catch (_: Throwable) {}
                    val acc = try { store.verify(user, pass) } catch (_: Throwable) { null }
                    if (acc != null) { ok = true; role = acc.role }
                } else if (user == creds.user && secureEquals(pass, creds.pass)) ok = true
            }
            if (!ok) { nasErr(output, 401, "用户名或密码不正确"); return }
            val tok = newToken()
            synchronized(adminLock) {
                nasSessions[tok] = NasSession(user, role, System.currentTimeMillis(), ip)
                if (nasSessions.size > 200) {
                    val cut = System.currentTimeMillis() - 12L * 3600_000L
                    nasSessions.entries.removeAll { it.value.lastSeen < cut }
                }
            }
            writeJson(output, 200,
                "{\"ok\":true,\"user\":${jstr(user)},\"role\":${jstr(role)},\"roleLabel\":${jstr(AccountRoles.label(role))}}",
                listOf("Set-Cookie: $NAS_COOKIE=$tok; Path=/nas; HttpOnly; SameSite=Strict; Max-Age=43200"), false)
            return
        }
        if (action == "logout") {
            val tok = cookieValue(cookieHeader, NAS_COOKIE)
            if (tok != null) synchronized(adminLock) { nasSessions.remove(tok) }
            writeJson(output, 200, "{\"ok\":true}", listOf("Set-Cookie: ${nasClearCookie()}"), false)
            return
        }

        val sess = nasSessionOf(cookieHeader)
        if (sess == null) {
            writeJson(output, 401, "{\"ok\":false,\"error\":\"请先登录 NAS\",\"auth\":false}", emptyList(), head)
            return
        }
        val root = backend.nasFolder() ?: run { nasErr(output, 500, "NAS 文件夹不可用"); return }
        if (!root.isDirectory) { try { root.mkdirs() } catch (_: Throwable) {} }
        fun targetOf(key: String = "path"): File? = nasResolve(root, q[key])
        fun isAdmin() = sess.role == AccountRoles.ADMIN

        when (action) {
            "list" -> {
                if (method != "GET" && method != "HEAD") { nasErr(output, 405, "请求方式不支持"); return }
                val dir = targetOf() ?: run { nasErr(output, 400, "路径不合法"); return }
                if (!dir.isDirectory) { nasErr(output, 404, "目录不存在"); return }
                val children = try { dir.listFiles()?.toList() ?: emptyList() } catch (_: Throwable) { emptyList() }
                val sorted = children.filter { !it.name.startsWith(".upload-") && !it.name.contains('\u0000') }
                    .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase(Locale.ROOT) })
                val rel = nasRelOf(root, dir)
                val sb = StringBuilder("{\"ok\":true,\"user\":${jstr(sess.user)},\"role\":${jstr(sess.role)},\"roleLabel\":${jstr(AccountRoles.label(sess.role))}")
                    .append(",\"canWrite\":").append(isAdmin()).append(",\"canUpload\":true")
                    .append(",\"path\":").append(jstr(rel)).append(",\"rootName\":\"NAS\",\"entries\":[")
                for ((i, f) in sorted.withIndex()) {
                    if (i >= 2000) break
                    if (i > 0) sb.append(',')
                    val fre = nasRelOf(root, f)
                    val nm = f.name
                    val dirFlag = f.isDirectory
                    sb.append("{\"name\":").append(jstr(nm))
                        .append(",\"path\":").append(jstr(fre))
                        .append(",\"dir\":").append(dirFlag)
                        .append(",\"size\":").append(if (dirFlag) 0L else f.length())
                        .append(",\"mtime\":").append(f.lastModified())
                        .append(",\"kind\":").append(jstr(if (dirFlag) "dir" else FileTools.previewKind(nm))).append('}')
                }
                sb.append("]}")
                writeJson(output, 200, sb.toString(), emptyList(), head)
                return
            }
            "raw", "download" -> {
                if (method != "GET" && method != "HEAD") { nasErr(output, 405, "请求方式不支持"); return }
                val file = targetOf() ?: run { nasErr(output, 400, "路径不合法"); return }
                if (!file.isFile) { nasErr(output, 404, "文件不存在"); return }
                sendLocalFile(output, file, rangeHeader, head, FileTools.mimeOf(file.name), download = action == "download")
                return
            }
            "hash" -> {
                val file = targetOf() ?: run { nasErr(output, 400, "路径不合法"); return }
                if (!file.isFile) { nasErr(output, 404, "文件不存在"); return }
                val alg = (q["alg"] ?: "sha256").lowercase(Locale.ROOT)
                val hash = FileTools.hash(file, null, alg) ?: run { nasErr(output, 500, "计算哈希失败"); return }
                writeJson(output, 200, "{\"ok\":true,\"alg\":${jstr(hashLabel(alg))},\"hash\":${jstr(hash)},\"size\":${file.length()},\"name\":${jstr(file.name)}}", emptyList(), head)
                return
            }
            "meta", "media-meta" -> {
                val file = targetOf() ?: run { nasErr(output, 400, "路径不合法"); return }
                if (!file.isFile) { nasErr(output, 404, "文件不存在"); return }
                val meta = FileTools.audioMeta(file, null)
                writeJson(output, 200, "{\"ok\":true,\"name\":${jstr(file.name)},\"size\":${file.length()},\"title\":${jstr(meta.title)},\"artist\":${jstr(meta.artist)},\"album\":${jstr(meta.album)},\"cover\":${jstr(meta.cover)},\"format\":${jstr(meta.format)}}", emptyList(), head)
                return
            }
            "zip/list" -> {
                val file = targetOf() ?: run { nasErr(output, 400, "路径不合法"); return }
                if (!file.isFile) { nasErr(output, 404, "压缩包不存在"); return }
                val entries = FileTools.listArchive(file, null, 3000) ?: run { nasErr(output, 400, "无法读取压缩包（仅支持 ZIP 格式）"); return }
                val sb = StringBuilder("{\"ok\":true,\"archive\":${jstr(file.name)},\"total\":${entries.size},\"entries\":[")
                for ((i, e) in entries.withIndex()) {
                    if (i > 0) sb.append(',')
                    sb.append("{\"name\":").append(jstr(e.name)).append(",\"size\":").append(e.size).append(",\"compressed\":").append(e.compressed)
                        .append(",\"dir\":").append(e.dir).append(",\"time\":").append(e.mtime)
                        .append(",\"kind\":").append(jstr(FileTools.previewKind(e.name))).append('}')
                }
                sb.append("]}")
                writeJson(output, 200, sb.toString(), emptyList(), head)
                return
            }
            "zip/entry" -> {
                val file = targetOf() ?: run { nasErr(output, 400, "路径不合法"); return }
                if (!file.isFile) { nasErr(output, 404, "压缩包不存在"); return }
                val entry = q["entry"].orEmpty()
                if (entry.isEmpty() || entry.contains("..")) { nasErr(output, 400, "条目路径不合法"); return }
                val handle = FileTools.openArchiveEntry(file, null, entry) ?: run { nasErr(output, 404, "压缩包内不存在该文件"); return }
                sendArchiveHandle(output, handle, entry, rangeHeader, head)
                return
            }
            "zip/hash" -> {
                val file = targetOf() ?: run { nasErr(output, 400, "路径不合法"); return }
                if (!file.isFile) { nasErr(output, 404, "压缩包不存在"); return }
                val entry = q["entry"].orEmpty()
                val alg = (q["alg"] ?: "sha256").lowercase(Locale.ROOT)
                val handle = FileTools.openArchiveEntry(file, null, entry) ?: run { nasErr(output, 404, "压缩包内不存在该文件"); return }
                val hash = try { handle.use { streamHash(it.stream, alg) } } catch (_: Throwable) { null } ?: run { nasErr(output, 500, "计算哈希失败"); return }
                writeJson(output, 200, "{\"ok\":true,\"alg\":${jstr(hashLabel(alg))},\"hash\":${jstr(hash)},\"entry\":${jstr(entry)}}", emptyList(), head)
                return
            }
            "mkdir" -> {
                if (method != "POST") { nasErr(output, 405, "请使用 POST"); return }
                if (!isAdmin()) { nasErr(output, 403, "普通用户账号仅可浏览、下载和上传，不能新建文件夹"); return }
                val dir = targetOf() ?: run { nasErr(output, 400, "路径不合法"); return }
                if (!dir.isDirectory) { nasErr(output, 404, "目标目录不存在"); return }
                val name = nasSafeName(q["name"]) ?: run { nasErr(output, 400, "文件夹名不合法"); return }
                val nd = File(dir, name)
                if (nd.exists()) { nasErr(output, 409, "同名文件或文件夹已存在"); return }
                if (!nd.mkdirs()) { nasErr(output, 500, "新建文件夹失败"); return }
                writeJson(output, 200, "{\"ok\":true,\"path\":${jstr(nasRelOf(root, nd))}}", emptyList(), false)
                return
            }
            "rename" -> {
                if (method != "POST") { nasErr(output, 405, "请使用 POST"); return }
                if (!isAdmin()) { nasErr(output, 403, "普通用户账号不能重命名文件"); return }
                val src = targetOf() ?: run { nasErr(output, 400, "路径不合法"); return }
                if (src == root || !src.exists()) { nasErr(output, 404, "文件不存在"); return }
                val newName = nasSafeName(q["name"]) ?: run { nasErr(output, 400, "新名称不合法"); return }
                val dest = File(src.parentFile, newName)
                if (dest.exists()) { nasErr(output, 409, "同名文件或文件夹已存在"); return }
                if (!src.renameTo(dest)) { nasErr(output, 500, "重命名失败"); return }
                writeJson(output, 200, "{\"ok\":true,\"path\":${jstr(nasRelOf(root, dest))}}", emptyList(), false)
                return
            }
            "delete" -> {
                if (method != "POST") { nasErr(output, 405, "请使用 POST"); return }
                if (!isAdmin()) { nasErr(output, 403, "普通用户账号不能删除文件"); return }
                val target = targetOf() ?: run { nasErr(output, 400, "路径不合法"); return }
                if (target == root || !target.exists()) { nasErr(output, 404, "文件不存在"); return }
                val ok = try { target.deleteRecursively() } catch (_: Throwable) { false }
                if (!ok && target.exists()) { nasErr(output, 500, "删除失败"); return }
                writeJson(output, 200, "{\"ok\":true}", emptyList(), false)
                return
            }
            else -> nasErr(output, 404, "未知的 NAS 接口")
        }
    }

    // ---------------------------------------------------------------------
    // 3.2.0: 防火墙 / Ping 日志 / 局域网测距 JSON
    // ---------------------------------------------------------------------

    private fun appendNullableNum(sb: StringBuilder, key: String, v: Double?) {
        sb.append(",\"").append(key).append("\":")
        if (v == null || v.isNaN() || v.isInfinite()) sb.append("null")
        else sb.append(String.format(Locale.ROOT, "%.5f", v))
    }

    private fun firewallJson(cfg: FirewallConfig): String {
        val now = System.currentTimeMillis()
        val extra = ArrayList<FirewallBan>()
        for ((ip, b) in manualBans) {
            if (b.until > now) extra.add(FirewallBan(ip, b.until, b.reason, b.hits, "manual"))
        }
        val s = firewall.snapshot(cfg, activeConns.get(), extra, now)
        val sb = StringBuilder(4096)
        sb.append("{\"ok\":true,\"time\":").append(now)
        sb.append(",\"config\":{\"enabled\":").append(cfg.enabled)
        sb.append(",\"perIpRequestsPer10s\":").append(cfg.perIpRequestsPer10s)
        sb.append(",\"perIpConnectionsPer10s\":").append(cfg.perIpConnectionsPer10s)
        sb.append(",\"maxTotalConnections\":").append(cfg.maxTotalConnections)
        sb.append(",\"banMinutes\":").append(cfg.banMinutes).append('}')
        sb.append(",\"activeConnections\":").append(activeConns.get())
        sb.append(",\"stats\":{\"blockedTotal\":").append(s.blockedTotal)
        sb.append(",\"rateBlocked\":").append(s.rateBlocked)
        sb.append(",\"connectionBlocked\":").append(s.connectionBlocked)
        sb.append(",\"scanBlocked\":").append(s.scanBlocked)
        sb.append(",\"maxConnBlocked\":").append(s.maxConnBlocked)
        sb.append(",\"banTotal\":").append(s.banTotal).append('}')
        sb.append(",\"bans\":[")
        for ((i, b) in s.bans.withIndex()) {
            if (i > 0) sb.append(',')
            sb.append("{\"ip\":").append(jstr(b.ip)).append(",\"until\":").append(b.until)
                .append(",\"reason\":").append(jstr(b.reason)).append(",\"hits\":").append(b.hits)
                .append(",\"source\":").append(jstr(b.source)).append('}')
        }
        sb.append("],\"events\":[")
        for ((i, e) in s.events.withIndex()) {
            if (i > 0) sb.append(',')
            sb.append("{\"time\":").append(e.time).append(",\"ip\":").append(jstr(e.ip))
                .append(",\"type\":").append(jstr(e.type)).append(",\"action\":").append(jstr(e.action))
                .append(",\"reason\":").append(jstr(e.reason)).append(",\"path\":").append(jstr(e.path))
                .append(",\"method\":").append(jstr(e.method)).append(",\"ua\":").append(jstr(e.ua)).append('}')
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun pingMonitorJson(): String {
        val m = pingCenter.monitorInfo()
        return "{\"running\":${m.running},\"mode\":${jstr(m.mode)},\"message\":${jstr(m.message)},\"canElevate\":${m.canElevate}}"
    }

    private fun pingBlockJson(): String {
        val b = pingCenter.pingBlockInfo()
        return "{\"supported\":${b.supported},\"enabled\":${b.enabled},\"active\":${b.active},\"busy\":${b.busy},\"canElevate\":${b.canElevate},\"message\":${jstr(b.message)}}"
    }

    private fun pingResultJson(r: PingResult): String {
        val sb = StringBuilder(2048)
        sb.append("{\"target\":").append(jstr(r.target)).append(",\"count\":").append(r.count)
        sb.append(",\"sent\":").append(r.sent).append(",\"received\":").append(r.received)
        sb.append(",\"lossPct\":").append(String.format(Locale.ROOT, "%.2f", r.lossPct))
        appendNullableNum(sb, "minMs", r.minMs)
        appendNullableNum(sb, "avgMs", r.avgMs)
        appendNullableNum(sb, "maxMs", r.maxMs)
        appendNullableNum(sb, "jitterMs", r.jitterMs)
        sb.append(",\"ttl\":").append(r.ttl?.toString() ?: "null")
        sb.append(",\"ok\":").append(r.ok).append(",\"method\":").append(jstr(r.method))
        sb.append(",\"durationMs\":").append(r.durationMs)
        sb.append(",\"error\":").append(if (r.error == null) "null" else jstr(r.error))
        sb.append(",\"raw\":").append(jstr(r.raw)).append('}')
        return sb.toString()
    }

    private fun pingJson(limit: Int): String {
        val sb = StringBuilder(4096)
        sb.append("{\"ok\":true,\"monitor\":").append(pingMonitorJson()).append(",\"block\":").append(pingBlockJson()).append(",\"logs\":[")
        val list = pingCenter.snapshot(limit)
        for ((i, e) in list.withIndex()) {
            if (i > 0) sb.append(',')
            sb.append("{\"id\":").append(e.id).append(",\"time\":").append(e.time)
                .append(",\"kind\":").append(jstr(e.kind)).append(",\"operator\":").append(jstr(e.operator))
                .append(",\"clientIp\":").append(jstr(e.clientIp)).append(",\"target\":").append(jstr(e.target))
                .append(",\"summary\":").append(jstr(e.summary)).append(",\"raw\":").append(jstr(e.raw))
                .append(",\"ok\":").append(e.ok).append(",\"packets\":").append(e.packets)
                .append(",\"firstSeq\":").append(e.firstSeq).append(",\"lastSeq\":").append(e.lastSeq)
                .append(",\"firstAt\":").append(e.firstAt).append(",\"lastAt\":").append(e.lastAt)
                .append(",\"minSize\":").append(e.minSize).append(",\"maxSize\":").append(e.maxSize).append('}')
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun distanceJson(r: DistanceResult): String {
        val sb = StringBuilder(2048)
        sb.append("{\"target\":").append(jstr(r.target)).append(",\"lan\":").append(r.lan)
        sb.append(",\"method\":").append(jstr(r.method)).append(",\"sent\":").append(r.sent).append(",\"received\":").append(r.received)
        sb.append(",\"lossPct\":").append(String.format(Locale.ROOT, "%.2f", r.lossPct))
        appendNullableNum(sb, "minMs", r.minMs)
        appendNullableNum(sb, "avgMs", r.avgMs)
        appendNullableNum(sb, "maxMs", r.maxMs)
        appendNullableNum(sb, "jitterMs", r.jitterMs)
        sb.append(",\"ttl\":").append(r.ttl?.toString() ?: "null")
        sb.append(",\"medium\":").append(jstr(r.medium)).append(",\"mediumLabel\":").append(jstr(r.mediumLabel))
        sb.append(",\"signalSpeedMps\":").append(String.format(Locale.ROOT, "%.0f", r.signalSpeedMps))
        sb.append(",\"baselineMs\":").append(String.format(Locale.ROOT, "%.4f", r.baselineMs))
        appendNullableNum(sb, "oneWayMs", r.oneWayMs)
        appendNullableNum(sb, "distanceMeters", r.distanceMeters)
        appendNullableNum(sb, "errorMeters", r.errorMeters)
        appendNullableNum(sb, "resolutionMeters", r.resolutionMeters)
        appendNullableNum(sb, "maxTheoreticalMeters", r.maxTheoreticalMeters)
        sb.append(",\"resolvable\":").append(r.resolvable).append(",\"confidence\":").append(jstr(r.confidence))
        sb.append(",\"formula\":").append(jstr(r.formula)).append(",\"explanation\":").append(jstr(r.explanation))
        sb.append(",\"raw\":").append(jstr(r.raw)).append('}')
        return sb.toString()
    }

    /** 3.1.0: 实时请求 JSON（进行中 + 最近完成），供后台「实时请求监视」自适应轮询。 */
    private fun liveJson(): String {
        val now = System.currentTimeMillis()
        val snap = liveMonitor.snapshot(now)
        val sb = StringBuilder(8192)
        sb.append("{\"ok\":true,\"now\":").append(now)
        sb.append(",\"totalTracked\":").append(snap.totalTracked)
        sb.append(",\"active\":[")
        for ((i, r) in snap.active.withIndex()) {
            if (i > 0) sb.append(',')
            val visitor = try { store?.visitors?.matchName(r.ip).orEmpty() } catch (_: Throwable) { "" }
            val dur = (now - r.startAt).coerceAtLeast(1L)
            val speed = if (r.bytes > 0) r.bytes * 1000L / dur else 0L
            appendLiveEntry(sb, r.id, true, r.startAt, 0L, r.ip, visitor, LiveMonitor.deviceLabel(r.ua),
                LiveMonitor.networkLabel(r.ip), r.ua, r.host, r.method, r.path, r.guessSite, r.guessKind,
                r.status, r.bytes, dur, speed)
        }
        sb.append("],\"recent\":[")
        for ((i, d) in snap.recent.withIndex()) {
            if (i > 0) sb.append(',')
            val visitor = try { store?.visitors?.matchName(d.ip).orEmpty() } catch (_: Throwable) { "" }
            val dur = (d.endAt - d.startAt).coerceAtLeast(1L)
            val speed = if (d.bytes > 0) d.bytes * 1000L / dur else 0L
            appendLiveEntry(sb, d.id, false, d.startAt, d.endAt, d.ip, visitor, LiveMonitor.deviceLabel(d.ua),
                LiveMonitor.networkLabel(d.ip), d.ua, d.host, d.method, d.path, d.site, d.kind,
                d.status, d.bytes, dur, speed)
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun appendLiveEntry(
        sb: StringBuilder, id: Long, active: Boolean, startAt: Long, endAt: Long,
        ip: String, visitor: String, device: String, network: String, ua: String, host: String,
        method: String, path: String, site: String, kind: String, status: Int, bytes: Long,
        durationMs: Long, speedBps: Long
    ) {
        sb.append("{\"id\":").append(id)
        sb.append(",\"active\":").append(active)
        sb.append(",\"startAt\":").append(startAt)
        sb.append(",\"endAt\":").append(endAt)
        sb.append(",\"ip\":").append(jstr(ip))
        sb.append(",\"visitor\":").append(jstr(visitor))
        sb.append(",\"device\":").append(jstr(device))
        sb.append(",\"network\":").append(jstr(network))
        sb.append(",\"ua\":").append(jstr(ua))
        sb.append(",\"host\":").append(jstr(host))
        sb.append(",\"method\":").append(jstr(method))
        sb.append(",\"path\":").append(jstr(path))
        sb.append(",\"site\":").append(jstr(site))
        sb.append(",\"kind\":").append(jstr(kind))
        sb.append(",\"status\":").append(status)
        sb.append(",\"bytes\":").append(bytes)
        sb.append(",\"durationMs\":").append(durationMs)
        sb.append(",\"speedBps\":").append(speedBps)
        sb.append('}')
    }

    private fun writeJson(
        output: OutputStream,
        status: Int,
        json: String,
        extraHeaders: List<String> = emptyList(),
        head: Boolean = false
    ) {
        val reason = when (status) {
            200 -> "OK"
            201 -> "Created"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            413 -> "Payload Too Large"
            416 -> "Range Not Satisfiable"
            429 -> "Too Many Requests"
            500 -> "Internal Server Error"
            503 -> "Service Unavailable"
            else -> "Error"
        }
        val body = json.toByteArray(Charsets.UTF_8)
        val headers = ArrayList<String>()
        headers.add("Content-Type: application/json; charset=utf-8")
        headers.add("Content-Length: ${body.size}")
        headers.add("Cache-Control: no-store")
        headers.add("X-Content-Type-Options: nosniff")
        headers.addAll(extraHeaders)
        writeHeaders(output, "$status $reason", headers)
        if (!head && body.isNotEmpty()) {
            output.write(body)
            output.flush()
        }
    }

    private fun redirect(output: OutputStream, location: String, status: String = "301 Moved Permanently") {
        writeHeaders(
            output, status,
            listOf("Location: $location", "Content-Length: 0", "Connection: close")
        )
    }

    private fun sendError(
        output: OutputStream,
        code: Int,
        message: String,
        head: Boolean,
        extraHeaders: List<String> = emptyList()
    ) {
        val reason = when (code) {
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            416 -> "Range Not Satisfiable"
            431 -> "Request Header Fields Too Large"
            500 -> "Internal Server Error"
            else -> message
        }
        val bytes = errorBody(code, message)
        writeSimple(output, "$code $reason", bytes, "text/html; charset=utf-8", extraHeaders, head)
    }

    private fun errorBody(code: Int, message: String): ByteArray {
        val html = "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>$code $message</title></head>" +
            "<body style=\"font-family:system-ui,sans-serif;background:#F5F2EB;color:#18231F;padding:40px 22px;text-align:center\">" +
            "<h1 style=\"font-size:42px;margin:0 0 8px;color:#1E6B58\">$code</h1><p style=\"font-size:16px;margin:0\">${escapeHtml(message)}</p>" +
            "<p style=\"font-size:13px;color:#64706A;margin-top:18px\"><a href=\"/\" style=\"color:#1E6B58;text-decoration:none\">LanPage · 轻页</a></p></body></html>"
        return html.toByteArray(Charsets.UTF_8)
    }

    private fun writeSimple(
        output: OutputStream,
        status: String,
        body: ByteArray,
        contentType: String,
        extraHeaders: List<String>,
        head: Boolean,
        cacheControl: String = "no-cache"
    ) {
        val track = output as? TrackOutputStream
        var payload = body
        var encoded = false
        val extra = ArrayList<String>(extraHeaders)
        val compressible = contentType.startsWith("text/") || contentType.contains("javascript") ||
            contentType.contains("json") || contentType.contains("xml") || contentType.contains("svg")
        val alreadyEncoded = extra.any { it.startsWith("Content-Encoding:", ignoreCase = true) }
        if (track != null && track.acceptGzip && compressible && !alreadyEncoded &&
            body.size >= 1024 && body.size <= 8 * 1024 * 1024 && extra.none { it.startsWith("Content-Disposition:", ignoreCase = true) }
        ) {
            try {
                val bos = ByteArrayOutputStream(body.size / 2 + 64)
                GZIPOutputStream(bos).use { it.write(body) }
                val gz = bos.toByteArray()
                if (gz.size < body.size) {
                    payload = gz
                    encoded = true
                    gzipSavedTotal.addAndGet((body.size - gz.size).toLong())
                    extra.add("Content-Encoding: gzip")
                    extra.add("Vary: Accept-Encoding")
                }
            } catch (_: Throwable) {
            }
        }
        val headers = ArrayList<String>()
        headers.add("Content-Type: $contentType")
        headers.add("Content-Length: ${payload.size}")
        headers.add("Cache-Control: $cacheControl")
        headers.addAll(extra)
        writeHeaders(output, status, headers)
        if (!head && payload.isNotEmpty()) {
            output.write(payload)
            output.flush()
        }
    }

    private fun writeHeaders(output: OutputStream, status: String, headers: List<String>) {
        val track = output as? TrackOutputStream
        val hasLength = headers.any { it.startsWith("Content-Length:", ignoreCase = true) }
        val keep = track != null && track.clientKeepAlive && !track.forceClose && hasLength
        val text = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            for (line in headers) {
                if (line.startsWith("Connection:", ignoreCase = true)) continue
                append(line).append("\r\n")
            }
            append("Connection: ").append(if (keep) "keep-alive" else "close").append("\r\n")
            if (keep) {
                append("Keep-Alive: timeout=").append(KEEPALIVE_TIMEOUT_MS / 1000).append(", max=").append(MAX_KEEPALIVE_REQUESTS).append("\r\n")
            }
            if (tls != null && headers.none { it.startsWith("Strict-Transport-Security:", ignoreCase = true) }) {
                append("Strict-Transport-Security: max-age=86400\r\n")
            }
            if (headers.none { it.startsWith("Referrer-Policy:", ignoreCase = true) }) {
                append("Referrer-Policy: strict-origin-when-cross-origin\r\n")
            }
            if (headers.none { it.startsWith("Permissions-Policy:", ignoreCase = true) }) {
                append("Permissions-Policy: camera=(), microphone=(), geolocation=()\r\n")
            }
            // 2.5.0: global extra response headers configured in the admin panel
            for (h in globalHeaders()) {
                if (headers.none { it.startsWith(h.name + ":", ignoreCase = true) }) {
                    append(h.name).append(": ").append(h.value).append("\r\n")
                }
            }
            append("\r\n")
        }
        output.write(text.toByteArray(Charsets.UTF_8))
        output.flush()
        if (track != null) {
            track.keepAlive = keep
            track.beginBody(status.substringBefore(' ').toIntOrNull() ?: 0)
        }
    }

    private fun parseHttpDateMs(raw: String?): Long {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return -1L
        return try {
            val sdf = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
            sdf.timeZone = TimeZone.getTimeZone("GMT")
            sdf.parse(text)?.time ?: -1L
        } catch (_: Throwable) {
            -1L
        }
    }

    private fun httpDate(ms: Long): String {
        val sdf = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("GMT")
        return sdf.format(Date(ms))
    }

    /** Snapshot of runtime counters for the admin state API. */
    fun liveStats(): ServerLive {
        val now = System.currentTimeMillis()
        val bans = ArrayList<AutoBanInfo>()
        val it = autoBans.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.value.until <= now) it.remove() else bans.add(AutoBanInfo(e.key, e.value.until, e.value.reason, e.value.hits))
        }
        val cFiles: Int
        val cBytes: Long
        synchronized(cacheLock) {
            cFiles = smallCache.size
            cBytes = smallCacheBytes
        }
        return ServerLive(
            uptimeSec = ((now - startedAtMs) / 1000L).coerceAtLeast(0L),
            startedAt = startedAtMs,
            activeConnections = activeConns.get(),
            totalConnections = totalConns.get(),
            sentBytes = sentBytesTotal.get(),
            cacheFiles = cFiles,
            cacheBytes = cBytes,
            keepAliveReused = keepAliveReused.get(),
            gzipSavedBytes = gzipSavedTotal.get(),
            autoBans = bans,
            startupMs = startupCostMs,
            onlineNow = onlineCount(),
            samples = synchronized(rateLock) { ArrayList(runtimeSamples) },
            manualBans = manualBans.entries.filter { it.value.until > now }.map { AutoBanInfo(it.key, it.value.until, it.value.reason, it.value.hits) }
        )
    }

    private fun disableKeepAlive(output: OutputStream) {
        (output as? TrackOutputStream)?.let { it.forceClose = true }
    }

    private fun cacheGet(key: String): ByteArray? = synchronized(cacheLock) { smallCache[key] }

    private fun cachePut(key: String, bytes: ByteArray) {
        if (bytes.size > MAX_CACHED_FILE) return
        synchronized(cacheLock) {
            smallCache.remove(key)?.let { smallCacheBytes -= it.size }
            smallCache[key] = bytes
            smallCacheBytes += bytes.size
            val it = smallCache.entries.iterator()
            while (smallCacheBytes > MAX_CACHE_TOTAL && it.hasNext()) {
                val eldest = it.next()
                smallCacheBytes -= eldest.value.size
                it.remove()
            }
        }
    }

    private fun clearSmallCache() {
        synchronized(cacheLock) {
            smallCache.clear()
            smallCacheBytes = 0L
        }
    }

    private fun isRateExempt(ip: String): Boolean {
        val raw = admin?.rateLimitExempt() ?: return false
        if (raw.isBlank()) return false
        for (pat in raw.split(',', '，', ';', '；', ' ', '\n', '\t')) {
            val p = pat.trim()
            if (p.isNotEmpty() && Visitors.matches(p, ip)) return true
        }
        return false
    }

    // ---------------------------------------------------------------------
    // Small parsing helpers for the public routes
    // ---------------------------------------------------------------------

    private fun parseQuery(raw: String): Map<String, String> {
        val out = HashMap<String, String>()
        if (raw.isEmpty()) return out
        for (pair in raw.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val rawKey = if (eq >= 0) pair.substring(0, eq) else pair
            val rawValue = if (eq >= 0) pair.substring(eq + 1) else ""
            val key = parseQueryPart(rawKey) ?: continue
            val value = parseQueryPart(rawValue) ?: continue
            out.putIfAbsent(key, value)
        }
        return out
    }

    private fun parseQueryPart(text: String): String? = percentDecode(text.replace('+', ' '))

    private fun isDownloadQuery(query: Map<String, String>): Boolean {
        if (!query.containsKey("download")) return false
        val v = query["download"]?.trim()?.lowercase(Locale.ROOT) ?: ""
        return v.isEmpty() || v == "1" || v == "true" || v == "yes" || v == "on"
    }

    private fun parseOptionalBool(raw: String?): Boolean? {
        if (raw == null) return null
        return raw.trim().lowercase(Locale.ROOT) in setOf("1", "true", "on", "yes")
    }

    private fun normalizeIp(raw: String): String {
        var ip = raw.trim()
        if (ip.startsWith("::ffff:")) ip = ip.removePrefix("::ffff:")
        if (ip.startsWith("/")) ip = ip.removePrefix("/")
        return ip
    }

    private fun isLoopbackIp(ip: String): Boolean =
        ip == "::1" || ip == "0:0:0:0:0:0:0:1" || ip == "localhost" || ip.startsWith("127.")

    private sealed class RangeResult {
        object None : RangeResult()
        object Unsatisfiable : RangeResult()
        data class Valid(val start: Long, val end: Long) : RangeResult()
    }

    private fun parseRange(header: String?, total: Long): RangeResult {
        if (header.isNullOrBlank()) return RangeResult.None
        val trimmed = header.trim()
        if (!trimmed.startsWith("bytes=", ignoreCase = true)) return RangeResult.Unsatisfiable
        val spec = trimmed.substring(6).trim()
        if (spec.contains(',')) return RangeResult.Unsatisfiable
        val dash = spec.indexOf('-')
        if (dash < 0) return RangeResult.Unsatisfiable
        val startText = spec.substring(0, dash).trim()
        val endText = spec.substring(dash + 1).trim()
        if (total <= 0L) return RangeResult.Unsatisfiable
        if (startText.isEmpty()) {
            val suffix = endText.toLongOrNull() ?: return RangeResult.Unsatisfiable
            if (suffix <= 0L) return RangeResult.Unsatisfiable
            val start = maxOf(0L, total - suffix)
            return RangeResult.Valid(start, total - 1)
        }
        val start = startText.toLongOrNull() ?: return RangeResult.Unsatisfiable
        if (start < 0L || start >= total) return RangeResult.Unsatisfiable
        var end = if (endText.isEmpty()) total - 1 else (endText.toLongOrNull() ?: return RangeResult.Unsatisfiable)
        if (end < start) return RangeResult.Unsatisfiable
        if (end >= total) end = total - 1
        return RangeResult.Valid(start, end)
    }

    private fun readLine(input: InputStream, maxLength: Int): String? {
        val out = ByteArrayOutputStream()
        var sawAny = false
        while (true) {
            val b = input.read()
            if (b == -1) {
                if (!sawAny) return null
                break
            }
            sawAny = true
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                if (out.size() >= maxLength) return null
                out.write(b)
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun percentDecode(text: String): String? {
        val bytes = ByteArrayOutputStream()
        var i = 0
        while (i < text.length) {
            if (text[i] == '%') {
                if (i + 2 >= text.length) return null
                val hi = hexValue(text[i + 1])
                val lo = hexValue(text[i + 2])
                if (hi < 0 || lo < 0) return null
                bytes.write((hi shl 4) or lo)
                i += 3
            } else {
                val start = i
                while (i < text.length && text[i] != '%') i++
                bytes.write(text.substring(start, i).toByteArray(Charsets.UTF_8))
            }
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    private fun hexValue(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> -1
    }

    private fun percentEncodeSegment(segment: String): String = percentEncode(segment, allowSlash = false)

    private fun percentEncodePath(path: String): String = percentEncode(path, allowSlash = true)

    private fun percentEncode(text: String, allowSlash: Boolean): String {
        val sb = StringBuilder()
        for (byte in text.toByteArray(Charsets.UTF_8)) {
            val value = byte.toInt() and 0xFF
            val ch = value.toChar()
            val keep = (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch == '-' || ch == '.' || ch == '_' || ch == '~' ||
                (allowSlash && ch == '/')
            if (keep) {
                sb.append(ch)
            } else {
                sb.append('%').append(String.format(Locale.ROOT, "%02X", value))
            }
        }
        return sb.toString()
    }

    private fun escapeHtml(text: String): String {
        val sb = StringBuilder(text.length + 16)
        for (ch in text) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&#39;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    companion object {
        private const val MAX_HEADER_BYTES = 65536
        private const val MAX_ADMIN_BODY = 65536
        private const val MAX_SPEED_UPLOAD = 256L * 1024L * 1024L
        private const val KEEPALIVE_TIMEOUT_MS = 15000
        private const val MAX_KEEPALIVE_REQUESTS = 200
        private const val MAX_CACHED_FILE = 512 * 1024
        private const val MAX_CACHE_TOTAL = 16L * 1024L * 1024L
        private const val COOKIE_NAME = "lanpage_admin"
        private const val NAS_COOKIE = "lanpage_nas"
        private const val TICKET_COOKIE = "lanpage_ticket"
        private const val SITE_COOKIE_TTL_MS = 12L * 60L * 60L * 1000L
        /** 2.5.0: file / folder names that are never served to visitors when sensitiveGuard is on. */
        private val SENSITIVE_FILES = setOf(
            ".ds_store", "thumbs.db", "desktop.ini", ".htpasswd", ".htaccess", "wp-config.php", "web.config",
            ".npmrc", ".pypirc", ".netrc", "credentials.json", ".gitignore", ".gitattributes", ".gitmodules",
            "lanpage-release.keystore", "id_rsa", "id_dsa", "id_ecdsa", "id_ed25519", "authorized_keys"
        )
    }
}

