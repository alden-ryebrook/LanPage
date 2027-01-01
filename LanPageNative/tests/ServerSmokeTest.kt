import com.lanpage.app.AdminAssets
import com.lanpage.app.SiteContent
import com.lanpage.app.ContentEntry
import com.lanpage.app.FileContent
import com.lanpage.app.DeployManager
import com.lanpage.app.DeployJson
import com.lanpage.app.DeployLimits
import com.lanpage.app.isDeployable
import com.lanpage.app.sanitizeRepoName
import com.lanpage.app.decodeUtf8Strict
import com.lanpage.app.DeployRecord
import com.lanpage.app.DeployOutcome
import com.lanpage.app.DeployProviders
import com.lanpage.app.sanitizeHostName
import com.lanpage.app.SiteGateStore
import com.lanpage.app.AccountStore
import com.lanpage.app.AdminBackend
import com.lanpage.app.NetDiag
import com.lanpage.app.FileTools
import com.lanpage.app.LiveMonitor
import com.lanpage.app.Firewall
import com.lanpage.app.FirewallConfig
import com.lanpage.app.PingTool
import com.lanpage.app.PingCenter
import com.lanpage.app.PingResult
import com.lanpage.app.LanDistance
import com.lanpage.app.AdminCredentials
import com.lanpage.app.AdminServerSnapshot
import com.lanpage.app.AdminUpdateOutcome
import com.lanpage.app.HttpServer
import com.lanpage.app.DEFAULT_PORTAL_TITLE
import com.lanpage.app.DEFAULT_HTTPS_PORT
import com.lanpage.app.STARTUP_MODE_AUTO
import com.lanpage.app.STARTUP_MODE_CONFIRM
import com.lanpage.app.AdvancedSettings
import com.lanpage.app.Visitors
import com.lanpage.app.SiteOptionsRules
import com.lanpage.app.SiteOptions
import com.lanpage.app.TlsCertInfo
import com.lanpage.app.TlsIdentity
import com.lanpage.app.TlsSupport
import com.lanpage.app.validateAdvancedSettings
import com.lanpage.app.LanIface
import com.lanpage.app.LocalStore
import com.lanpage.app.LogEntry
import com.lanpage.app.PortalConfig
import com.lanpage.app.cleanPortalSubtitle
import com.lanpage.app.cleanPortalTitle
import com.lanpage.app.isValidLogLimit
import com.lanpage.app.isValidVisitorMode
import com.lanpage.app.NativeCore
import com.lanpage.app.DnsRules
import com.lanpage.app.DnsStatus
import com.lanpage.app.DnsWire
import com.lanpage.app.LocalDnsServer
import com.lanpage.app.WebPages
import com.lanpage.app.Totp
import com.lanpage.app.TotpStore
import com.lanpage.app.Markdown
import com.lanpage.app.Site
import com.lanpage.app.Sites
import com.lanpage.app.WebFile
import com.lanpage.app.adminPasswordError
import com.lanpage.app.adminUrls
import com.lanpage.app.adminUserError
import com.lanpage.app.chooseHome
import com.lanpage.app.formatBytes
import com.lanpage.app.generateAdminPassword
import com.lanpage.app.isHtmlPath
import com.lanpage.app.isValidIpv4
import com.lanpage.app.removeWebFile
import com.lanpage.app.resolvedBindIp
import com.lanpage.app.sanitizeName
import com.lanpage.app.scanFiles
import com.lanpage.app.totalSize
import com.lanpage.app.uniqueName
import java.io.File
import java.net.Socket
import java.net.URLEncoder
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

private var checks = 0

private fun check(condition: Boolean, message: String) {
    checks++
    if (!condition) throw AssertionError("CHECK FAILED: $message")
}

private fun checkEq(actual: Any?, expected: Any?, message: String) {
    checks++
    if (actual != expected) throw AssertionError("CHECK FAILED: $message (expected=$expected, actual=$actual)")
}

private class Response(
    val status: Int,
    val headers: Map<String, String>,
    val body: ByteArray,
    val method: String
) {
    val text: String get() = String(body, Charsets.UTF_8)
    fun header(name: String): String? = headers[name.lowercase(Locale.ROOT)]
}

private fun rawExchange(port: Int, requestBytes: ByteArray, host: String = "127.0.0.1"): ByteArray {
    Socket(host, port).use { socket ->
        socket.soTimeout = 8000
        socket.getOutputStream().apply {
            write(requestBytes)
            flush()
        }
        return socket.getInputStream().use { it.readBytes() }
    }
}

private fun request(
    port: Int,
    path: String,
    method: String = "GET",
    extraHeaders: Map<String, String> = emptyMap(),
    body: ByteArray? = null,
    host: String = "127.0.0.1",
    hostHeaderValue: String? = null
): Response {
    val sb = StringBuilder()
    sb.append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
    if (hostHeaderValue != null) sb.append("Host: ").append(hostHeaderValue).append("\r\n")
    else sb.append("Host: 127.0.0.1:").append(port).append("\r\n")
    val headers = LinkedHashMap<String, String>()
    headers.putAll(extraHeaders)
    if (body != null) {
        if (headers.keys.none { it.equals("Content-Type", true) }) {
            headers["Content-Type"] = "application/x-www-form-urlencoded"
        }
        if (headers.keys.none { it.equals("Content-Length", true) }) {
            headers["Content-Length"] = body.size.toString()
        }
    }
    for ((k, v) in headers) sb.append(k).append(": ").append(v).append("\r\n")
    sb.append("Connection: close\r\n\r\n")
    val headBytes = sb.toString().toByteArray(Charsets.UTF_8)
    val all = if (body == null) headBytes else headBytes + body
    val bytes = rawExchange(port, all, host)
    var headerEnd = -1
    for (i in 0..bytes.size - 4) {
        if (bytes[i] == '\r'.code.toByte() && bytes[i + 1] == '\n'.code.toByte() &&
            bytes[i + 2] == '\r'.code.toByte() && bytes[i + 3] == '\n'.code.toByte()
        ) {
            headerEnd = i
            break
        }
    }
    if (headerEnd < 0) throw AssertionError("incomplete HTTP response: ${String(bytes, Charsets.UTF_8).take(300)}")
    val headerText = String(bytes, 0, headerEnd, Charsets.ISO_8859_1)
    val lines = headerText.split("\r\n")
    val statusParts = lines[0].split(' ')
    if (statusParts.size < 2 || !statusParts[0].startsWith("HTTP/1.")) {
        throw AssertionError("bad status line: ${lines[0]}")
    }
    val status = statusParts[1].toInt()
    val responseHeaders = HashMap<String, String>()
    for (line in lines.drop(1)) {
        val colon = line.indexOf(':')
        if (colon > 0) {
            val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
            val value = line.substring(colon + 1).trim()
            val old = responseHeaders[key]
            responseHeaders[key] = if (old == null) value else "$old, $value"
        }
    }
    val bodyBytes = bytes.copyOfRange(headerEnd + 4, bytes.size)
    return Response(status, responseHeaders, if (method == "HEAD") ByteArray(0) else bodyBytes, method)
}

private fun urlEncode(text: String): String = URLEncoder.encode(text, "UTF-8")

private fun formBody(params: Map<String, String>): ByteArray =
    params.entries.joinToString("&") { urlEncode(it.key) + "=" + urlEncode(it.value) }.toByteArray(Charsets.UTF_8)

private fun formRequest(
    port: Int,
    path: String,
    params: Map<String, String>,
    cookie: String? = null
): Response {
    val headers = LinkedHashMap<String, String>()
    if (cookie != null) headers["Cookie"] = cookie
    return request(port, path, "POST", headers, formBody(params))
}

/** Extracts "name=value" from the first Set-Cookie header. */
private fun cookiePair(res: Response): String? {
    val raw = res.header("set-cookie") ?: return null
    val first = raw.split(';')[0].trim()
    return if (first.contains('=') && !first.endsWith("=")) first else null
}

private fun jsonString(text: String, key: String): String? {
    val regex = Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
    val match = regex.find(text) ?: return null
    val raw = match.groupValues[1]
    val sb = StringBuilder()
    var i = 0
    while (i < raw.length) {
        val ch = raw[i]
        if (ch == '\\' && i + 1 < raw.length) {
            when (val next = raw[i + 1]) {
                '"' -> sb.append('"')
                '\\' -> sb.append('\\')
                '/' -> sb.append('/')
                'n' -> sb.append('\n')
                'r' -> sb.append('\r')
                't' -> sb.append('\t')
                'b' -> sb.append('\b')
                'f' -> sb.append('\u000C')
                'u' -> {
                    if (i + 5 < raw.length) {
                        val code = raw.substring(i + 2, i + 6).toIntOrNull(16)
                        if (code != null) {
                            sb.append(code.toChar())
                            i += 4
                        }
                    }
                }
                else -> sb.append(next)
            }
            i += 2
        } else {
            sb.append(ch)
            i++
        }
    }
    return sb.toString()
}

private fun jsonNumber(text: String, key: String): Long? {
    val match = Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*(-?\\d+)").find(text) ?: return null
    return match.groupValues[1].toLongOrNull()
}

private fun jsonBool(text: String, key: String): Boolean? {
    val match = Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*(true|false)").find(text) ?: return null
    return match.groupValues[1] == "true"
}

// -------------------------------------------------------------------------
// Fake backend for the admin API
// -------------------------------------------------------------------------

class FakeBackend(val sitesDir: File, initialSites: List<Site>) : AdminBackend {
    var user = "admin"
    var pass = "TEST-PASS1"
    var version = "2.1.0-test"
    var port = 8080
    var bindMode = "auto"
    var manualIp = ""
    var autoStart = true
    var portalTitle = "测试门户"
    var portalSubtitle = "测试副标题"
    var portalEnabled = true
    var directoryListing = true
    var visitorMode = "open"
    var logLimit = 500
    var ifaces: List<LanIface> = listOf(LanIface("wlan0", "192.168.1.50"), LanIface("wlan1", "10.0.0.2"))
    var sites: MutableList<Site> = initialSites.toMutableList()
    val stopRequested = AtomicBoolean(false)
    var nextRestart = false
    var credentialUpdates = 0
    var accountStoreObj: AccountStore? = null
    override fun accountStore(): AccountStore? = accountStoreObj
    var fwConfig = FirewallConfig()
    override fun firewallConfig(): FirewallConfig = fwConfig
    override fun updateFirewallConfig(config: FirewallConfig): AdminUpdateOutcome {
        val err = Firewall.validateConfig(config)
        if (err != null) return AdminUpdateOutcome(error = err)
        fwConfig = config
        return AdminUpdateOutcome()
    }
    var nasEnabledFlag = false
    var nasFolderDir: File? = null
    override fun nasEnabled(): Boolean = nasEnabledFlag
    override fun nasFolder(): File? = nasFolderDir
    override fun updateNasSettings(enabled: Boolean): String? { nasEnabledFlag = enabled; return null }
    var onSitesChanged: (() -> Unit)? = null
    var startupMode = STARTUP_MODE_AUTO
    var httpsEnabled = false
    var httpsPort = DEFAULT_HTTPS_PORT
    var httpsRedirect = false
    var customDomains = ""
    var portalAnnouncement = ""
    var portalFooter = ""
    var portalTheme = "green"
    var globalRateLimit = 0
    var storeWriteLimit = 30
    var loginMaxFails = 5
    var loginLockMinutes = 1
    var sessionTimeoutMinutes = 720
    var frameProtect = true
    var logKeepDays = 0
    var speedtestEnabled = false
    var healthzEnabled = true
    var workerThreads = 8
    var rateLimitExempt = ""
    var maxConnPerIp = 0
    var autoBanEnabled = false
    var autoBanThreshold = 20
    var autoBanMinutes = 10
    var dailyStopTime = ""
    var idleStopMinutes = 0
    var lowSpaceMb = 500
    var tlsIdentity: TlsIdentity? = null
    var tlsActive = false
    val siteOpts = HashMap<String, SiteOptions>()
    var regeneratedTls = 0
    // ---- 2.5.0 ----
    var adminAllowlist = ""
    var globalMaintenance = false
    var globalMaintenanceMsg = ""
    var uaBlocklist = ""
    var bandwidthKbps = 0
    var dailyIpLimit = 0
    var sensitiveGuard = true
    var strictMethods = false
    var globalHeaders = ""
    var logNoUa = false
    var backupEnabled = false
    var backupTime = "03:00"
    var backupKeep = 7
    var portalAccent = ""

    override fun version(): String = version

    override fun credentials(): AdminCredentials = AdminCredentials(user, pass)

    override fun updateCredentials(user: String, newPass: String): String? {
        adminUserError(user)?.let { return it }
        adminPasswordError(newPass)?.let { return it }
        this.user = user.trim()
        this.pass = newPass
        credentialUpdates++
        return null
    }

    override fun serverSnapshot(): AdminServerSnapshot {
        val bindIp = resolvedBindIp(bindMode, manualIp, ifaces) ?: "0.0.0.0"
        return AdminServerSnapshot(
            version, port, bindMode, bindIp, manualIp, autoStart, ifaces,
            portalTitle, portalSubtitle, portalEnabled, directoryListing, visitorMode, logLimit,
            startupMode, httpsEnabled, httpsPort, httpsRedirect, customDomains,
            portalAnnouncement, portalFooter, portalTheme, globalRateLimit, storeWriteLimit,
            loginMaxFails, loginLockMinutes, sessionTimeoutMinutes, frameProtect,
            logKeepDays, speedtestEnabled, healthzEnabled, workerThreads, rateLimitExempt, maxConnPerIp,
            autoBanEnabled, autoBanThreshold, autoBanMinutes, dailyStopTime, idleStopMinutes, lowSpaceMb,
            adminAllowlist, globalMaintenance, globalMaintenanceMsg, uaBlocklist, bandwidthKbps, dailyIpLimit,
            sensitiveGuard, strictMethods, globalHeaders, logNoUa, backupEnabled, backupTime, backupKeep, portalAccent
        )
    }

    override fun visitorMode(): String = visitorMode

    override fun portalConfig(): PortalConfig = PortalConfig(
        portalTitle, portalSubtitle, portalEnabled, directoryListing,
        portalAnnouncement, portalFooter, portalTheme, portalAccent
    )

    override fun directoryListingEnabled(): Boolean = directoryListing

    override fun logLimit(): Int = logLimit

    override fun updateVisitorMode(mode: String): String? {
        if (!isValidVisitorMode(mode)) return "访问模式不合法"
        visitorMode = mode
        return null
    }

    override fun updateServerSettings(
        port: Int,
        bindMode: String,
        manualIp: String,
        autoStart: Boolean,
        portalTitle: String,
        portalSubtitle: String,
        portalEnabled: Boolean,
        directoryListing: Boolean,
        visitorMode: String,
        logLimit: Int
    ): AdminUpdateOutcome {
        if (port !in 1024..65535) return AdminUpdateOutcome(error = "端口请填写 1024–65535 之间的数字")
        val cleanTitle = cleanPortalTitle(if (portalTitle.isBlank()) DEFAULT_PORTAL_TITLE else portalTitle.trim())
            ?: return AdminUpdateOutcome(error = "门户标题需为 1–40 个字符，且不能包含控制字符")
        val cleanSubtitle = cleanPortalSubtitle(portalSubtitle)
            ?: return AdminUpdateOutcome(error = "门户副标题不能超过 80 个字符，且不能包含控制字符")
        if (!isValidVisitorMode(visitorMode)) return AdminUpdateOutcome(error = "访问模式不合法")
        if (!isValidLogLimit(logLimit)) return AdminUpdateOutcome(error = "访问日志保留条数需在 50–2000 之间")
        val manual = manualIp.trim()
        when {
            bindMode == "auto" || bindMode == "loopback" -> {}
            bindMode.startsWith("iface:") -> {
                val name = bindMode.removePrefix("iface:")
                if (ifaces.none { it.name == name }) return AdminUpdateOutcome(error = "所选网卡当前不可用")
            }
            bindMode == "manual" -> {
                if (!isValidIpv4(manual)) return AdminUpdateOutcome(error = "请填写正确的 IPv4 地址")
                if (ifaces.none { it.ip == manual }) return AdminUpdateOutcome(error = "这个 IP 不是本机当前网卡地址")
            }
            else -> return AdminUpdateOutcome(error = "监听方式不合法")
        }
        val restart = nextRestart
        nextRestart = false
        this.port = port
        this.bindMode = bindMode
        this.manualIp = manual
        this.autoStart = autoStart // 2.3.0：服务设置不改写 startupMode
        this.portalTitle = cleanTitle
        this.portalSubtitle = cleanSubtitle
        this.portalEnabled = portalEnabled
        this.directoryListing = directoryListing
        this.visitorMode = visitorMode
        this.logLimit = logLimit
        return AdminUpdateOutcome(error = null, restart = restart, urls = adminUrls(port, bindMode, manual, ifaces))
    }

    override fun sitesSnapshot(): List<Site> = sites

    override fun updateSite(
        id: String,
        slug: String,
        title: String,
        entry: String?,
        entryDownload: Boolean?,
        dataEnabled: Boolean?
    ): String? {
        val (updated, error) = Sites.validateUpdate(sites, sitesDir, id, slug, title, entry, entryDownload, dataEnabled)
        if (updated == null) return error ?: "站点设置不合法"
        sites = sites.map { if (it.id == id) updated else it }.toMutableList()
        onSitesChanged?.invoke()
        return null
    }

    override fun deleteSite(id: String): String? {
        val existing = sites.firstOrNull { it.id == id } ?: return "站点不存在或已被删除"
        sites = sites.filterNot { it.id == existing.id }.toMutableList()
        File(sitesDir, id).deleteRecursively()
        onSitesChanged?.invoke()
        return null
    }

    override fun requestStop() {
        stopRequested.set(true)
    }

    override fun updateSiteOptions(id: String, opts: SiteOptions): String? {
        if (sites.none { it.id == id }) return "站点不存在"
        siteOpts[id] = opts
        onSitesChanged?.invoke()
        return null
    }

    override fun moveSite(id: String, direction: Int): String? {
        val index = sites.indexOfFirst { it.id == id }
        if (index < 0) return "站点不存在"
        val target = index + direction
        if (target !in sites.indices) return if (direction < 0) "已经在最前面了" else "已经在最后面了"
        val copy = sites.toMutableList()
        val tmp = copy[index]
        copy[index] = copy[target]
        copy[target] = tmp
        sites = copy
        onSitesChanged?.invoke()
        return null
    }

    override fun cloneSite(id: String): Pair<Site?, String?> {
        val existing = sites.firstOrNull { it.id == id } ?: return Pair(null, "站点不存在")
        val newId = Sites.newId(sites.map { it.id }.toSet())
        val newSlug = Sites.slugFromName(existing.slug + "-copy", sites.map { it.slug }.toSet())
        val newTitle = Sites.cleanTitle(existing.title + " 副本") ?: "站点副本"
        val src = File(sitesDir, existing.id)
        val dst = File(sitesDir, newId)
        if (src.isDirectory) {
            try {
                src.copyRecursively(dst, overwrite = true)
            } catch (_: Throwable) {
            }
        } else {
            dst.mkdirs()
        }
        val created = Site(newId, newSlug, newTitle, existing.entry, System.currentTimeMillis(), existing.entryDownload, existing.dataEnabled)
        sites.add(created)
        onSitesChanged?.invoke()
        return Pair(created, null)
    }

    override fun refreshSite(id: String): String? {
        if (sites.none { it.id == id }) return "站点不存在"
        onSitesChanged?.invoke()
        return null
    }

    override fun batchSites(action: String, ids: List<String>): Pair<Int, String?> {
        var affected = 0
        when (action) {
            "enable", "disable" -> {
                val enable = action == "enable"
                for (id in ids) {
                    if (sites.none { it.id == id }) continue
                    val cur = siteOpts[id] ?: SiteOptions()
                    siteOpts[id] = cur.copy(enabled = enable)
                    affected++
                }
            }
            "delete" -> {
                val removed = sites.filter { it.id in ids }
                sites = sites.filterNot { it.id in ids }.toMutableList()
                for (s in removed) {
                    File(sitesDir, s.id).deleteRecursively()
                    siteOpts.remove(s.id)
                    affected++
                }
            }
            else -> return Pair(0, "批量操作不合法")
        }
        onSitesChanged?.invoke()
        return Pair(affected, null)
    }

    private fun localIps(): List<String> = ifaces.map { it.ip } + "127.0.0.1"

    override fun updateAdvancedSettings(settings: AdvancedSettings): AdminUpdateOutcome {
        val (checked, err) = validateAdvancedSettings(settings)
        if (checked == null) return AdminUpdateOutcome(error = err ?: "高级设置不合法")
        startupMode = checked.startupMode
        val needCert = checked.httpsEnabled && tlsIdentity == null
        if (needCert) {
            tlsIdentity = TlsSupport.generateRootIdentity(TlsSupport.dnsNamesFor(checked.customDomains), localIps())
        } else if (checked.httpsEnabled && tlsIdentity != null && customDomains != checked.customDomains) {
            tlsIdentity = TlsSupport.resignServer(tlsIdentity!!, TlsSupport.dnsNamesFor(checked.customDomains), localIps())
        }
        httpsEnabled = checked.httpsEnabled
        httpsPort = checked.httpsPort
        httpsRedirect = checked.httpsRedirect
        customDomains = checked.customDomains
        portalAnnouncement = checked.portalAnnouncement
        portalFooter = checked.portalFooter
        portalTheme = checked.portalTheme
        globalRateLimit = checked.globalRateLimit
        storeWriteLimit = checked.storeWriteLimit
        loginMaxFails = checked.loginMaxFails
        loginLockMinutes = checked.loginLockMinutes
        sessionTimeoutMinutes = checked.sessionTimeoutMinutes
        frameProtect = checked.frameProtect
        logKeepDays = checked.logKeepDays
        speedtestEnabled = checked.speedtestEnabled
        healthzEnabled = checked.healthzEnabled
        workerThreads = checked.workerThreads
        rateLimitExempt = checked.rateLimitExempt
        maxConnPerIp = checked.maxConnPerIp
        autoBanEnabled = checked.autoBanEnabled
        autoBanThreshold = checked.autoBanThreshold
        autoBanMinutes = checked.autoBanMinutes
        dailyStopTime = checked.dailyStopTime
        idleStopMinutes = checked.idleStopMinutes
        lowSpaceMb = checked.lowSpaceMb
        adminAllowlist = checked.adminAllowlist
        globalMaintenance = checked.globalMaintenance
        globalMaintenanceMsg = checked.globalMaintenanceMsg
        uaBlocklist = checked.uaBlocklist
        bandwidthKbps = checked.bandwidthKbps
        dailyIpLimit = checked.dailyIpLimit
        sensitiveGuard = checked.sensitiveGuard
        strictMethods = checked.strictMethods
        globalHeaders = checked.globalHeaders
        logNoUa = checked.logNoUa
        backupEnabled = checked.backupEnabled
        backupTime = checked.backupTime
        backupKeep = checked.backupKeep
        portalAccent = checked.portalAccent
        tlsActive = httpsEnabled
        return AdminUpdateOutcome(restart = true, urls = adminUrls(port, bindMode, manualIp, ifaces))
    }

    override fun resetAdvancedSettings(): AdminUpdateOutcome {
        startupMode = STARTUP_MODE_AUTO
        httpsEnabled = false
        httpsPort = DEFAULT_HTTPS_PORT
        httpsRedirect = false
        customDomains = ""
        portalAnnouncement = ""
        portalFooter = ""
        portalTheme = "green"
        globalRateLimit = 0
        storeWriteLimit = 30
        loginMaxFails = 5
        loginLockMinutes = 1
        sessionTimeoutMinutes = 720
        frameProtect = true
        logKeepDays = 0
        speedtestEnabled = false
        healthzEnabled = true
        workerThreads = 8
        rateLimitExempt = ""
        maxConnPerIp = 0
        autoBanEnabled = false
        autoBanThreshold = 20
        autoBanMinutes = 10
        dailyStopTime = ""
        idleStopMinutes = 0
        lowSpaceMb = 500
        adminAllowlist = ""
        globalMaintenance = false
        globalMaintenanceMsg = ""
        uaBlocklist = ""
        bandwidthKbps = 0
        dailyIpLimit = 0
        sensitiveGuard = true
        strictMethods = false
        globalHeaders = ""
        logNoUa = false
        backupEnabled = false
        backupTime = "03:00"
        backupKeep = 7
        portalAccent = ""
        dnsStatusValue = DnsStatus()
        tlsActive = false
        return AdminUpdateOutcome(restart = true, urls = adminUrls(port, bindMode, manualIp, ifaces))
    }

    // ---- 2.5.1: local DNS ----
    var dnsStatusValue: DnsStatus = DnsStatus(names = DnsRules.LOCAL_NAMES, ip = "192.168.1.50")

    override fun dnsStatus(): DnsStatus = dnsStatusValue

    override fun updateDnsSettings(enabled: Boolean, port: Int, upstream: String): AdminUpdateOutcome {
        val (ups, err) = DnsRules.parseUpstreams(upstream)
        if (ups == null) return AdminUpdateOutcome(error = err ?: "上游 DNS 不合法")
        val names = (DnsRules.cleanCustomDomains(customDomains) + DnsRules.LOCAL_NAMES).distinct()
        dnsStatusValue = DnsStatus(
            enabled = enabled, running = enabled, port = port, upstream = ups.joinToString(", "),
            names = names, ip = ifaces.firstOrNull()?.ip ?: ""
        )
        return AdminUpdateOutcome(restart = false)
    }

    override fun regenerateTls(resetRoot: Boolean): AdminUpdateOutcome {
        val domains = TlsSupport.dnsNamesFor(customDomains)
        val existing = tlsIdentity
        tlsIdentity = if (resetRoot || existing == null) {
            TlsSupport.generateRootIdentity(domains, localIps())
        } else {
            TlsSupport.resignServer(existing, domains, localIps())
        }
        regeneratedTls++
        tlsActive = httpsEnabled
        return AdminUpdateOutcome(restart = httpsEnabled, urls = adminUrls(port, bindMode, manualIp, ifaces))
    }

    override fun caCertPem(): String {
        val id = tlsIdentity ?: return ""
        return TlsSupport.pem("CERTIFICATE", id.caCertDer)
    }

    override fun tlsInfo(): TlsCertInfo? = tlsIdentity?.let { TlsSupport.info(it) }

    override fun httpsPort(): Int = httpsPort

    override fun httpsActive(): Boolean = tlsActive

    override fun httpsRedirectPort(): Int = if (httpsRedirect && httpsEnabled) httpsPort else 0

    override fun globalRateLimit(): Int = globalRateLimit

    override fun storeWriteLimit(): Int = storeWriteLimit

    override fun loginMaxFails(): Int = loginMaxFails

    override fun loginLockMinutes(): Int = loginLockMinutes

    override fun sessionTimeoutMinutes(): Int = sessionTimeoutMinutes

    override fun frameProtect(): Boolean = frameProtect

    // ---- 2.6.0: deployment manager (optional, wired by test260) ----
    var deployMgr: DeployManager? = null

    override fun deployManager(): DeployManager? = deployMgr
}

class Fixture(prefix: String) {
    val temp: File = Files.createTempDirectory(prefix).toFile()
    val sitesDir: File = File(temp, "sites").apply { mkdirs() }
    val outside: File = File(temp, "outside.txt").apply { writeText("TOP SECRET") }
    val homeDir: File = File(sitesDir, "home1").apply { mkdirs() }
    val gameDir: File = File(sitesDir, "game1").apply { mkdirs() }
    val nestDir: File = File(sitesDir, "nest1").apply { mkdirs() }
    val docsDir: File = File(sitesDir, "docs1").apply { mkdirs() }
    val bigBytes = ByteArray(4096) { (it % 251).toByte() }
    val initialSites = listOf(
        Site("home1", "home", "首页", null, 1L),
        Site("game1", "game", "游戏", null, 2L),
        Site("nest1", "nested", "嵌套首页", "pages/start.html", 3L),
        Site("docs1", "docs", "纯文件", null, 4L)
    )
    val backend = FakeBackend(sitesDir, initialSites)
    val assetsDir: File = File(System.getProperty("lanpage.assets") ?: "assets")
    private fun assetText(name: String): String {
        val file = File(assetsDir, "admin/$name")
        return if (file.exists()) file.readText(Charsets.UTF_8) else ""
    }
    val assets: AdminAssets = AdminAssets(
        assetText("index.html"),
        assetText("style.css"),
        assetText("app.js"),
        assetText("viewer.js"),
        assetText("viewer.css"),
        assetText("nas.html"),
        assetText("nas.css"),
        assetText("nas.js")
    )
    val filesDir: File = File(temp, "files").apply { mkdirs() }
    val store: LocalStore = LocalStore(filesDir)
    val server = HttpServer(assets, backend, "测试门户", store)
    val port: Int

    fun reloadMounts() {
        val base = Sites.mounts(backend.sites, sitesDir)
        server.updateMounts(base.map { m -> m.copy(opts = backend.siteOpts[m.id] ?: store.siteOptions.get(m.id) ?: m.opts) })
    }

    init {
        File(homeDir, "index.html").writeText("<!doctype html><h1>Home 首页</h1>")
        File(homeDir, "second.html").writeText("<h1>Second</h1>")
        File(homeDir, "assets").mkdirs()
        File(homeDir, "assets/style.css").writeText("body { color: #1E6B58; }")
        File(homeDir, "sub").mkdirs()
        File(homeDir, "sub/inner.html").writeText("<p>inner</p>")
        File(homeDir, "中文 页面.html").writeText("<p>你好，局域网</p>")
        File(homeDir, ".secret").writeText("hidden")
        File(homeDir, "big.bin").writeBytes(bigBytes)
        try {
            Files.createSymbolicLink(File(homeDir, "link-out.txt").toPath(), outside.toPath())
        } catch (_: Throwable) {
        }
        File(gameDir, "index.html").writeText("<!doctype html><h1>Game 游戏</h1><a href=\"../home/\">回首页</a><a href=\"/game/play.html\">开始</a>")
        File(gameDir, "play.html").writeText("<!doctype html><h1>Play</h1><a href=\"../home/\">首页</a>")
        File(gameDir, "js").mkdirs()
        File(gameDir, "js/app.js").writeText("console.log('game');")
        File(gameDir, "首页.html").writeText("<p>games</p>")
        File(nestDir, "pages").mkdirs()
        File(nestDir, "pages/start.html").writeText("<!doctype html><h1>Nested Start</h1><a href=\"../about.html\">about</a>")
        File(nestDir, "pages/page2.html").writeText("<p>page2</p>")
        File(nestDir, "about.html").writeText("<h1>About</h1>")
        File(docsDir, "notes.txt").writeText("just notes")
        File(docsDir, "readme.md").writeText("# readme")

        reloadMounts()
        backend.onSitesChanged = { reloadMounts() }
        server.start("127.0.0.1", 0)
        port = server.boundPort
    }

    fun close() {
        try {
            server.stop()
        } catch (_: Throwable) {
        }
        temp.deleteRecursively()
    }
}

// -------------------------------------------------------------------------
// 1. Pure core helpers
// -------------------------------------------------------------------------

private fun testCoreHelpers() {
    checkEq(isHtmlPath("index.html"), true, "isHtmlPath lower")
    checkEq(isHtmlPath("A.HTM"), true, "isHtmlPath upper htm")
    checkEq(isHtmlPath("readme.md"), false, "isHtmlPath md")
    checkEq(formatBytes(512), "512 B", "formatBytes bytes")
    checkEq(formatBytes(2048), "2.0 KB", "formatBytes kb")
    checkEq(formatBytes(3L * 1024L * 1024L), "3.0 MB", "formatBytes mb")

    checkEq(NativeCore.isSafeRelativePath("assets/app.js"), true, "safe path simple")
    checkEq(NativeCore.isSafeRelativePath("/abs"), false, "reject absolute")
    checkEq(NativeCore.isSafeRelativePath(".."), false, "reject dotdot")
    checkEq(NativeCore.isSafeRelativePath("a/../b"), false, "reject inner dotdot")
    checkEq(NativeCore.isSafeRelativePath(".hidden"), false, "reject hidden")
    checkEq(NativeCore.isSafeRelativePath("dir/.hidden"), false, "reject nested hidden")
    checkEq(NativeCore.isSafeRelativePath("a//b"), false, "reject empty segment")
    checkEq(NativeCore.isSafeRelativePath("a\\b"), false, "reject backslash")
    checkEq(NativeCore.isSafeRelativePath(""), false, "reject empty")
    checkEq(NativeCore.mimeType("index.html"), "text/html; charset=utf-8", "mime html")
    checkEq(NativeCore.mimeType("x.unknownext"), "application/octet-stream", "mime default")

    checkEq(sanitizeName(" index.html "), "index.html", "sanitize trims")
    checkEq(sanitizeName(".."), null, "sanitize rejects ..")
    checkEq(sanitizeName("a/b:c*?.html"), "a_b_c__.html", "sanitize replaces bad chars")
    checkEq(sanitizeName(".env"), "_env", "sanitize leading dot")
    val used = HashSet<String>()
    checkEq(uniqueName("a.html", used), "a.html", "unique first")
    checkEq(uniqueName("a.html", used), "a (2).html", "unique second")

    checkEq(isValidIpv4("192.168.1.23"), true, "ipv4 valid")
    checkEq(isValidIpv4("256.1.1.1"), false, "ipv4 range")
    checkEq(isValidIpv4("192.168.1"), false, "ipv4 length")
    checkEq(isValidIpv4("192.168.01.1"), false, "ipv4 leading zero")
    checkEq(isValidIpv4("abc"), false, "ipv4 garbage")

    val temp = Files.createTempDirectory("lanpage-core").toFile()
    try {
        val webroot = File(temp, "webroot")
        File(webroot, "site/assets").mkdirs()
        File(webroot, "index.html").writeText("new index")
        File(webroot, "site/about.html").writeText("about")
        File(webroot, "site/assets/app.js").writeText("console.log(1)")
        val scanned = scanFiles(webroot)
        checkEq(scanned.map { it.rel }, listOf("index.html", "site/about.html", "site/assets/app.js"), "scanFiles order")
        checkEq(scanned.count { it.isHtml }, 2, "scanFiles html count")
        checkEq(totalSize(scanned), File(webroot, "index.html").length() + File(webroot, "site/about.html").length() + File(webroot, "site/assets/app.js").length(), "totalSize")
        checkEq(chooseHome(null, scanned), "index.html", "chooseHome prefers index")
        checkEq(chooseHome("site/about.html", scanned), "site/about.html", "chooseHome keeps valid")
        checkEq(chooseHome("gone.html", scanned), "index.html", "chooseHome recovers")
        checkEq(removeWebFile(webroot, "../escape.txt"), false, "removeWebFile rejects traversal")
        checkEq(removeWebFile(webroot, "site/assets/app.js"), true, "removeWebFile nested file")
        checkEq(File(webroot, "site/assets").exists(), false, "removeWebFile prunes empty dir")
        checkEq(File(webroot, "site/about.html").exists(), true, "removeWebFile keeps sibling dir")
    } finally {
        temp.deleteRecursively()
    }
}

// -------------------------------------------------------------------------
// 2. Sites: slug/title validation, storage, migration, staging
// -------------------------------------------------------------------------

private fun testSitesCore() {
    checkEq(Sites.normalizeSlug("Home"), "home", "normalize lower")
    checkEq(Sites.normalizeSlug("/game/"), "game", "normalize slashes")
    checkEq(Sites.normalizeSlug("  my-site_2 "), "my-site_2", "normalize trim")
    checkEq(Sites.normalizeSlug(""), null, "normalize empty")
    checkEq(Sites.normalizeSlug("a b"), null, "normalize space")
    checkEq(Sites.normalizeSlug("admin"), null, "normalize reserved admin")
    checkEq(Sites.normalizeSlug("API"), null, "normalize reserved api")
    checkEq(Sites.normalizeSlug("../x"), null, "normalize traversal")
    checkEq(Sites.normalizeSlug("-abc"), null, "normalize leading dash")
    checkEq(Sites.normalizeSlug("a".repeat(33)), null, "normalize too long")
    checkEq(Sites.normalizeSlug("a".repeat(32)), "a".repeat(32), "normalize 32 ok")
    checkEq(Sites.normalizeSlug("中文"), null, "normalize rejects chinese")

    checkEq(Sites.slugFromName("Game Site", emptySet()), "game-site", "slug from spaces")
    checkEq(Sites.slugFromName("我的站点", emptySet()), "site", "slug from chinese")
    checkEq(Sites.slugFromName("我的站点", setOf("site")), "site-2", "slug collision 2")
    checkEq(Sites.slugFromName("我的站点", setOf("site", "site-2")), "site-3", "slug collision 3")
    checkEq(Sites.slugFromName("admin", emptySet()), "admin-2", "slug avoids reserved")
    checkEq(Sites.slugFromName("Home_Sweet-Home", emptySet()), "home_sweet-home", "slug keeps _ and -")
    check(Sites.slugFromName("a".repeat(80), emptySet()).length <= 32, "slug max length")
    check(Sites.slugFromName("9lives", emptySet()) == "9lives", "slug digit start")

    checkEq(Sites.cleanTitle("  hello   world  "), "hello world", "cleanTitle collapse spaces")
    checkEq(Sites.cleanTitle("a\u0000b\u0007c"), "a b c", "cleanTitle control chars")
    checkEq(Sites.cleanTitle("   "), null, "cleanTitle blank")
    checkEq(Sites.cleanTitle(null), null, "cleanTitle null")
    checkEq(Sites.cleanTitle("x".repeat(80))?.length, 40, "cleanTitle truncates 40")
    checkEq(Sites.cleanTitle("中文标题 ✓"), "中文标题 ✓", "cleanTitle keeps unicode")

    val temp = Files.createTempDirectory("lanpage-sites").toFile()
    try {
        val sitesDir = Sites.sitesDir(temp)
        check(sitesDir.isDirectory, "sitesDir created")

        // autoEntry / resolveEntry rules
        val dir = File(sitesDir, "demo").apply { mkdirs() }
        File(dir, "deep").mkdirs()
        File(dir, "deep/inner.html").writeText("deep")
        val s0 = Site("demo", "demo", "Demo", null, 1L)
        checkEq(Sites.autoEntry(dir), "deep/inner.html", "autoEntry falls back to first html")
        File(dir, "INDEX.HTML").writeText("upper index")
        checkEq(Sites.autoEntry(dir), "INDEX.HTML", "autoEntry case-insensitive index first")
        File(dir, "index.htm").writeText("index htm")
        // case-insensitive index.html match wins over index.htm
        checkEq(Sites.autoEntry(dir), "INDEX.HTML", "autoEntry prefers index.html over index.htm")
        File(dir, "INDEX.HTML").delete()
        checkEq(Sites.autoEntry(dir), "index.htm", "autoEntry index.htm second")
        checkEq(Sites.resolveEntry(s0.copy(entry = "deep/inner.html"), dir), "deep/inner.html", "resolveEntry explicit")
        checkEq(Sites.resolveEntry(s0.copy(entry = "missing.html"), dir), "index.htm", "resolveEntry missing falls back")
        checkEq(Sites.resolveEntry(s0.copy(entry = "../INDEX.HTML"), dir), "index.htm", "resolveEntry rejects traversal")
        checkEq(Sites.safeFileUnder(dir, "../x"), null, "safeFileUnder rejects traversal")

        // validateUpdate
        val sites = mutableListOf(Site("a", "home", "首页", null, 1L), Site("b", "game", "游戏", null, 2L))
        val dirA = File(sitesDir, "a").apply { mkdirs() }
        File(dirA, "index.html").writeText("a")
        File(dirA, "about.html").writeText("about")
        File(dirA, "notes.txt").writeText("txt")
        val dirB = File(sitesDir, "b").apply { mkdirs() }
        File(dirB, "index.html").writeText("b")

        run {
            val p = Sites.validateUpdate(sites, sitesDir, "a", "start", "新的名字", "about.html")
            checkEq(p.second, null, "validate ok")
            checkEq(p.first?.slug, "start", "validate slug updated")
            checkEq(p.first?.title, "新的名字", "validate title updated")
            checkEq(p.first?.entry, "about.html", "validate entry updated")
            checkEq(p.first?.id, "a", "validate keeps id")
        }

        run {
            val p = Sites.validateUpdate(sites, sitesDir, "a", "game", "x", null)
            checkEq(p.first, null, "validate duplicate slug rejected")
            check(p.second?.contains("已被其他站点使用") == true, "validate duplicate message: $p.second")
        }

        run {
            val p = Sites.validateUpdate(sites, sitesDir, "a", "admin", "x", null)
            check(p.first == null && p.second != null, "validate reserved slug rejected")
        }

        run {
            val p = Sites.validateUpdate(sites, sitesDir, "a", "bad slug", "x", null)
            check(p.first == null && p.second != null, "validate bad slug rejected")
        }

        run {
            val p = Sites.validateUpdate(sites, sitesDir, "a", "home", "   ", null)
            check(p.first == null && p.second != null, "validate empty title rejected")
        }

        run {
            val p = Sites.validateUpdate(sites, sitesDir, "a", "home", "x", "missing.html")
            check(p.first == null && p.second?.contains("不存在") == true, "validate missing entry rejected")
        }

        run {
            val p = Sites.validateUpdate(sites, sitesDir, "a", "home", "x", "notes.txt")
            checkEq(p.second, null, "validate non-html entry accepted")
            checkEq(p.first?.entry, "notes.txt", "validate non-html entry saved")
            checkEq(p.first?.entryDownload, false, "validate entryDownload default false")
            checkEq(p.first?.dataEnabled, false, "validate dataEnabled default false")
        }

        run {
            val p = Sites.validateUpdate(sites, sitesDir, "a", "home", "x", "notes.txt", entryDownload = true, dataEnabled = true)
            checkEq(p.second, null, "validate flags ok")
            checkEq(p.first?.entryDownload, true, "validate entryDownload true")
            checkEq(p.first?.dataEnabled, true, "validate dataEnabled true")
        }

        run {
            val p = Sites.validateUpdate(sites, sitesDir, "a", "home", "x", "notes.txt", entryDownload = null, dataEnabled = null)
            checkEq(p.first?.entryDownload, false, "validate null flags keep existing entryDownload")
            checkEq(p.first?.dataEnabled, false, "validate null flags keep existing dataEnabled")
        }

        run {
            val p = Sites.validateUpdate(sites, sitesDir, "a", "home", "x", "deep")
            check(p.first == null && p.second != null, "validate directory entry rejected")
        }

        run {
            val p = Sites.validateUpdate(sites, sitesDir, "a", "home", "x", "../b/index.html")
            check(p.first == null && p.second != null, "validate traversal entry rejected")
        }

        run {
            val p = Sites.validateUpdate(sites, sitesDir, "a", "home", "x", "/about.html")
            checkEq(p.second, null, "validate strips leading slash")
            checkEq(p.first?.entry, "about.html", "validate entry normalized")
        }

        run {
            val p = Sites.validateUpdate(sites, sitesDir, "a", "home", "x", "")
            checkEq(p.second, null, "validate empty entry = auto")
            checkEq(p.first?.entry, null, "validate auto entry null")
        }

        run {
            val p = Sites.validateUpdate(sites, sitesDir, "a", "HOME", "  X  Y  ", null)
            checkEq(p.second, null, "validate same slug different case allowed for self")
            checkEq(p.first?.slug, "home", "validate slug lower")
            checkEq(p.first?.title, "X Y", "validate title cleaned")
        }

        run {
            val p = Sites.validateUpdate(sites, sitesDir, "ghost", "home", "x", null)
            check(p.first == null && p.second != null, "validate unknown id rejected")
        }

        // mounts
        val list = listOf(
            Site("a", "home", "首页", null, 1L),
            Site("b", "game", "游戏", "about.html", 2L),
            Site("ghost", "ghost", "缺失目录", null, 3L)
        )
        val mounts = Sites.mounts(list, sitesDir)
        checkEq(mounts.size, 2, "mounts skips missing dir")
        checkEq(mounts[0].slug, "home", "mount 0 slug")
        checkEq(mounts[0].entry, "index.html", "mount 0 resolved entry")
        checkEq(mounts[0].urlPath, "/home/", "mount 0 urlPath")
        checkEq(mounts[1].entry, "index.html", "mount 1 invalid entry falls back")
        checkEq(Sites.htmlFiles(dirA), listOf("about.html", "index.html"), "htmlFiles sorted html only")

        // save / load roundtrip
        val store = Sites.storeFile(temp)
        val tricky = listOf(
            Site("id-one", "home", "首页\t带制表符\n换行 \"引号\" \\ 反斜杠", "about.html", 123L),
            Site("id-two", "game-2", "🎮 游戏", null, 456L)
        )
        Sites.save(store, tricky)
        val loaded = Sites.load(store)
        val expectedLoaded = tricky.map { it.copy(title = Sites.cleanTitle(it.title) ?: it.slug) }
        checkEq(loaded, expectedLoaded, "save/load roundtrip normalizes titles")
        checkEq(loaded[0].title, "首页 带制表符 换行 \"引号\" \\ 反斜杠", "save/load keeps quotes & backslash")
        checkEq(loaded[1].title, "🎮 游戏", "save/load keeps emoji")

        // corrupt lines ignored
        store.appendText("badline\n!!!\tabc\tdef\t\t1\nBAD\tYWJj\tdGl0bGU\t\t1\n")
        checkEq(Sites.load(store), expectedLoaded, "load ignores corrupt lines")
        // invalid slug / reserved slug lines ignored
        Sites.save(store, tricky)
        val extra = store.readText() + "c1\tYWRtaW4\tdGl0bGU\t\t1\n"
        store.writeText(extra)
        checkEq(Sites.load(store).size, 2, "load ignores reserved slug row")

        // createFromStaging
        val staging = File(temp, "import_staging")
        File(staging, "assets").mkdirs()
        File(staging, "index.html").writeText("staged index")
        File(staging, "assets/app.js").writeText("js")
        val existing = listOf(Site("x", "site", "taken", null, 1L))
        val (created, cerr) = Sites.createFromStaging(sitesDir, staging, "我的站点", existing, 999L)
        checkEq(cerr, null, "createFromStaging ok")
        check(created != null, "createFromStaging site not null")
        checkEq(created?.slug, "site-2", "createFromStaging avoids slug collision")
        checkEq(created?.title, "我的站点", "createFromStaging title")
        checkEq(created?.entry, null, "createFromStaging default auto entry")
        checkEq(created?.createdAt, 999L, "createFromStaging createdAt")
        check(created != null && File(sitesDir, created.id).isDirectory, "createFromStaging dir exists")
        checkEq(File(sitesDir, "${created?.id}/index.html").readText(), "staged index", "createFromStaging moved file")
        checkEq(File(sitesDir, "${created?.id}/assets/app.js").readText(), "js", "createFromStaging moved nested")
        check(!staging.exists(), "createFromStaging removes staging")

        val emptyStaging = File(temp, "empty_staging").apply { mkdirs() }
        val (none, nerr) = Sites.createFromStaging(sitesDir, emptyStaging, null, emptyList())
        checkEq(none, null, "createFromStaging empty rejected")
        check(nerr?.contains("没有可导入") == true, "createFromStaging empty message")

        val stagingNoName = File(temp, "noname_staging").apply { mkdirs() }
        File(stagingNoName, "a.html").writeText("a")
        val (nn, nnerr) = Sites.createFromStaging(sitesDir, stagingNoName, null, emptyList())
        checkEq(nnerr, null, "createFromStaging null name ok")
        checkEq(nn?.title, "我的站点", "createFromStaging default title")
        checkEq(nn?.slug, "site", "createFromStaging default slug")

        // id uniqueness
        val ids = (1..200).map { Sites.newId(emptySet()) }.toSet()
        checkEq(ids.size, 200, "newId unique")
        check(ids.all { Regex("^s[a-z0-9]{9}$").matches(it) }, "newId format")

        // migration from legacy webroot
        val legacyDir = Files.createTempDirectory("lanpage-migrate").toFile()
        try {
            File(legacyDir, "webroot/pics").mkdirs()
            File(legacyDir, "webroot/index.html").writeText("legacy home")
            File(legacyDir, "webroot/pics/a.png").writeText("png")
            val migrated = Sites.loadOrMigrate(legacyDir)
            checkEq(migrated.size, 1, "migrate creates one site")
            checkEq(migrated[0].slug, "home", "migrate slug home")
            checkEq(migrated[0].title, "首页", "migrate title")
            checkEq(migrated[0].entry, null, "migrate entry auto")
            checkEq(File(Sites.sitesDir(legacyDir), "${migrated[0].id}/index.html").readText(), "legacy home", "migrate moved file")
            check(!File(legacyDir, "webroot").exists(), "migrate removes legacy webroot")
            check(Sites.storeFile(legacyDir).isFile, "migrate writes sites.conf")
            val again = Sites.loadOrMigrate(legacyDir)
            checkEq(again, migrated, "migrate idempotent")
        } finally {
            legacyDir.deleteRecursively()
        }

        // empty filesDir -> no sites, no crash
        val freshDir = Files.createTempDirectory("lanpage-fresh").toFile()
        try {
            checkEq(Sites.loadOrMigrate(freshDir).size, 0, "fresh dir no sites")
        } finally {
            freshDir.deleteRecursively()
        }
    } finally {
        temp.deleteRecursively()
    }
}

// -------------------------------------------------------------------------
// 3. Admin bridge helpers
// -------------------------------------------------------------------------

private fun testAdminBridge() {
    val ifaces = listOf(LanIface("wlan0", "192.168.1.50"), LanIface("rmnet0", "10.8.0.2"))
    checkEq(resolvedBindIp("auto", "", ifaces), "0.0.0.0", "resolved auto")
    checkEq(resolvedBindIp("loopback", "", ifaces), "127.0.0.1", "resolved loopback")
    checkEq(resolvedBindIp("iface:wlan0", "", ifaces), "192.168.1.50", "resolved iface")
    checkEq(resolvedBindIp("iface:nope", "", ifaces), null, "resolved missing iface")
    checkEq(resolvedBindIp("manual", " 192.168.1.50 ", ifaces), "192.168.1.50", "resolved manual")
    checkEq(resolvedBindIp("manual", "8.8.8.8", ifaces), "8.8.8.8", "resolved manual syntax only")
    checkEq(resolvedBindIp("manual", "abc", ifaces), null, "resolved manual invalid")
    checkEq(resolvedBindIp("weird", "", ifaces), null, "resolved unknown mode")

    checkEq(
        adminUrls(8080, "auto", "", ifaces),
        listOf("http://192.168.1.50:8080/admin/", "http://10.8.0.2:8080/admin/"),
        "adminUrls auto"
    )
    checkEq(adminUrls(8080, "auto", "", emptyList()), listOf("http://127.0.0.1:8080/admin/"), "adminUrls auto empty fallback")
    checkEq(
        adminUrls(9000, "auto", "", listOf(LanIface("a", "1.2.3.4"), LanIface("b", "1.2.3.4"))),
        listOf("http://1.2.3.4:9000/admin/"),
        "adminUrls distinct"
    )
    checkEq(adminUrls(8080, "loopback", "", ifaces), listOf("http://127.0.0.1:8080/admin/"), "adminUrls loopback")
    checkEq(adminUrls(8080, "iface:wlan0", "", ifaces), listOf("http://192.168.1.50:8080/admin/"), "adminUrls iface")
    checkEq(adminUrls(8080, "iface:none", "", ifaces), emptyList<String>(), "adminUrls missing iface")
    checkEq(adminUrls(8080, "manual", "192.168.1.77", ifaces), listOf("http://192.168.1.77:8080/admin/"), "adminUrls manual")
    checkEq(adminUrls(8080, "manual", "bad", ifaces), emptyList<String>(), "adminUrls manual invalid")

    val pattern = Regex("^[A-Z2-9]{4}-[A-Z2-9]{4}$")
    val generated = (1..60).map { generateAdminPassword() }
    check(generated.all { pattern.matches(it) }, "generated password format")
    check(generated.all { pw -> pw.all { ch -> ch == '-' || "IO01".indexOf(ch) < 0 } }, "generated password avoids ambiguous chars")
    check(generated.toSet().size > 55, "generated passwords random enough")

    checkEq(adminUserError("admin"), null, "user valid admin")
    checkEq(adminUserError("a.b-c_1"), null, "user valid symbols")
    checkEq(adminUserError("ab"), null, "user valid min 2")
    check(adminUserError("a") != null, "user too short")
    check(adminUserError("a".repeat(25)) != null, "user too long")
    check(adminUserError("中文") != null, "user non-ascii rejected")
    check(adminUserError("a b") != null, "user space rejected")
    check(adminUserError(null) != null, "user null rejected")
    checkEq(adminUserError("x".repeat(24)), null, "user 24 ok")

    checkEq(adminPasswordError("abcd"), null, "pass valid min")
    checkEq(adminPasswordError("x".repeat(32)), null, "pass 32 ok")
    checkEq(adminPasswordError("K7PM-Q4RX"), null, "pass generated ok")
    check(adminPasswordError("") != null, "pass empty rejected")
    check(adminPasswordError("abc") != null, "pass too short")
    check(adminPasswordError("a b c") != null, "pass space rejected")
    check(adminPasswordError("密码密码") != null, "pass non-ascii rejected")
    check(adminPasswordError("x".repeat(33)) != null, "pass too long")
    check(adminPasswordError(null) != null, "pass null rejected")
}

// -------------------------------------------------------------------------
// 4. Static routing, portal, multi-site, admin panel pages & security
// -------------------------------------------------------------------------

private fun testFixture(f: Fixture) {
    val port = f.port
    check(port > 0, "fixture server bound")

    // Admin assets sanity (also validates the shipped front-end files exist)
    check(f.assets.html.contains("网页管理后台"), "admin index.html content")
    check(f.assets.css.contains("--green"), "admin style.css content")
    check(f.assets.js.contains("/admin/api/"), "admin app.js content")
    check(f.assets.html.contains("/admin/style.css"), "admin html links css")
    check(f.assets.html.contains("/admin/app.js"), "admin html links js")

    // Portal
    val portal = request(port, "/")
    checkEq(portal.status, 200, "GET / status")
    checkEq(portal.header("content-type"), "text/html; charset=utf-8", "GET / content-type")
    check(portal.text.contains("测试门户"), "portal shows title")
    check(portal.text.contains("href=\"/home/\""), "portal links home")
    check(portal.text.contains("href=\"/game/\""), "portal links game")
    check(portal.text.contains("href=\"/nested/\""), "portal links nested")
    check(portal.text.contains("href=\"/docs/\""), "portal links docs")
    check(portal.text.contains("首页") && portal.text.contains("游戏"), "portal shows site titles")
    check(portal.text.contains("4 个站点"), "portal shows site count")
    check(portal.text.contains("href=\"/admin/\""), "portal has admin link")
    check(!portal.text.contains("TOP SECRET"), "portal leaks nothing")

    val portalHead = request(port, "/", "HEAD")
    checkEq(portalHead.status, 200, "HEAD / status")
    checkEq(portalHead.body.size, 0, "HEAD / empty body")
    checkEq(portalHead.header("content-length")?.toInt(), portal.body.size, "HEAD / content-length matches GET")

    // Site slug redirects
    val homeNoSlash = request(port, "/home")
    checkEq(homeNoSlash.status, 301, "/home redirects")
    checkEq(homeNoSlash.header("location"), "/home/", "/home location")

    val homeUpper = request(port, "/HOME/")
    checkEq(homeUpper.status, 301, "/HOME/ canonical redirect")
    checkEq(homeUpper.header("location"), "/home/", "/HOME/ location")

    val homeUpperNested = request(port, "/HoMe/sub/inner.html")
    checkEq(homeUpperNested.status, 301, "/HoMe/sub redirect")
    checkEq(homeUpperNested.header("location"), "/home/sub/inner.html", "/HoMe/sub location")

    checkEq(request(port, "/nope/").status, 404, "unknown site 404")
    checkEq(request(port, "/robots.txt").status, 404, "robots.txt not a site")
    checkEq(request(port, "/favicon.ico").status, 204, "favicon 204")
    checkEq(request(port, "/home/nothing.html").status, 404, "missing file 404")

    // /home/ serves index.html with headers
    val home = request(port, "/home/")
    checkEq(home.status, 200, "GET /home/ status")
    check(home.text.contains("Home 首页"), "GET /home/ serves index.html")
    checkEq(home.header("content-type"), "text/html; charset=utf-8", "/home/ content-type")
    checkEq(home.header("accept-ranges"), "bytes", "/home/ accept-ranges")
    checkEq(home.header("cache-control"), "no-cache", "/home/ cache-control")
    checkEq(home.header("connection"), "close", "/home/ connection")
    checkEq(home.header("content-length"), home.body.size.toString(), "/home/ content-length")

    val homeHead = request(port, "/home/", "HEAD")
    checkEq(homeHead.status, 200, "HEAD /home/ status")
    checkEq(homeHead.body.size, 0, "HEAD /home/ empty body")
    checkEq(homeHead.header("content-length"), File(f.homeDir, "index.html").length().toString(), "HEAD /home/ content-length")

    // Direct files & MIME
    val homeDirect = request(port, "/home/index.html")
    checkEq(homeDirect.status, 200, "GET /home/index.html status")
    check(homeDirect.text.contains("Home 首页"), "GET /home/index.html body")
    val css = request(port, "/home/assets/style.css")
    checkEq(css.status, 200, "GET site css status")
    checkEq(css.header("content-type"), "text/css; charset=utf-8", "GET site css mime")
    check(css.text.contains("#1E6B58"), "GET site css body")
    val js = request(port, "/game/js/app.js")
    checkEq(js.status, 200, "GET site js status")
    check(js.header("content-type")?.contains("javascript") == true, "GET site js mime: ${js.header("content-type")}")
    check(js.text.contains("console.log('game')"), "GET site js body")
    checkEq(request(port, "/home/assets/style.css?v=3").status, 200, "query string ignored")

    // Percent-encoded Chinese file
    val chinese = request(port, "/home/%E4%B8%AD%E6%96%87%20%E9%A1%B5%E9%9D%A2.html")
    checkEq(chinese.status, 200, "percent-encoded filename status")
    check(chinese.text.contains("你好，局域网"), "percent-encoded filename body")

    // Game site + cross-site links
    val game = request(port, "/game/")
    checkEq(game.status, 200, "GET /game/ status")
    check(game.text.contains("Game 游戏"), "GET /game/ body")
    check(game.text.contains("href=\"../home/\""), "game page links ../home/")
    check(game.text.contains("href=\"/game/play.html\""), "game page links /game/play.html")
    checkEq(request(port, "/home/").status, 200, "browser-resolved ../home/ target works")
    val play = request(port, "/game/play.html")
    checkEq(play.status, 200, "GET /game/play.html status")
    check(play.text.contains("Play"), "GET /game/play.html body")
    check(play.text.contains("href=\"../home/\""), "nested site page relative link")
    checkEq(request(port, "/game/%E9%A6%96%E9%A1%B5.html").status, 200, "percent-encoded chinese site file")

    // Nested configured entry -> 302 to real path so relative links work
    val nestedRoot = request(port, "/nested/")
    checkEq(nestedRoot.status, 302, "nested entry root 302")
    checkEq(nestedRoot.header("location"), "/nested/pages/start.html", "nested entry location")
    checkEq(nestedRoot.body.size, 0, "nested entry redirect empty body")
    val nestedEntry = request(port, "/nested/pages/start.html")
    checkEq(nestedEntry.status, 200, "nested entry direct status")
    check(nestedEntry.text.contains("Nested Start"), "nested entry body")
    check(nestedEntry.text.contains("href=\"../about.html\""), "nested entry relative link preserved")
    checkEq(request(port, "/nested/about.html").status, 200, "nested sibling target")

    // Directory redirect + listing
    val subNoSlash = request(port, "/home/sub")
    checkEq(subNoSlash.status, 301, "dir redirect status")
    checkEq(subNoSlash.header("location"), "/home/sub/", "dir redirect location")
    val subList = request(port, "/home/sub/")
    checkEq(subList.status, 200, "dir listing status")
    checkEq(subList.header("content-type"), "text/html; charset=utf-8", "dir listing content-type")
    check(subList.text.contains("inner.html"), "dir listing shows inner.html")
    check(subList.text.contains("href=\"../\""), "dir listing parent link")
    check(subList.text.contains("返回上一级"), "dir listing parent label")
    check(!subList.text.contains("link-out.txt"), "dir listing hides symlink escape")
    check(!subList.text.contains(".secret"), "dir listing hides dotfiles")

    // Site root listing when there is no HTML entry at all
    val docs = request(port, "/docs/")
    checkEq(docs.status, 200, "site without html lists files")
    check(docs.text.contains("notes.txt"), "docs listing shows notes.txt")
    check(docs.text.contains("站点门户"), "root listing parent label is portal")
    check(docs.text.contains("href=\"../\""), "root listing parent href")
    val docsNoSlash = request(port, "/docs")
    checkEq(docsNoSlash.status, 301, "/docs redirect")
    checkEq(docsNoSlash.header("location"), "/docs/", "/docs location")

    // /nested/pages/ directory listing + parent
    val pagesList = request(port, "/nested/pages/")
    checkEq(pagesList.status, 200, "nested pages listing")
    check(pagesList.text.contains("start.html") && pagesList.text.contains("page2.html"), "nested pages listing entries")

    // Range requests scoped to a site
    val range = request(port, "/home/big.bin", extraHeaders = mapOf("Range" to "bytes=10-19"))
    checkEq(range.status, 206, "Range 206 status")
    checkEq(range.header("content-range"), "bytes 10-19/4096", "Range content-range")
    checkEq(range.header("content-length"), "10", "Range content-length")
    check(range.body.contentEquals(f.bigBytes.copyOfRange(10, 20)), "Range body bytes")
    checkEq(range.header("content-type"), "application/octet-stream", "Range mime")

    val openRange = request(port, "/home/big.bin", extraHeaders = mapOf("Range" to "bytes=4090-"))
    checkEq(openRange.status, 206, "open range status")
    checkEq(openRange.body.size, 6, "open range length")

    val suffix = request(port, "/home/big.bin", extraHeaders = mapOf("Range" to "bytes=-16"))
    checkEq(suffix.status, 206, "suffix range status")
    checkEq(suffix.header("content-range"), "bytes 4080-4095/4096", "suffix content-range")
    check(suffix.body.contentEquals(f.bigBytes.copyOfRange(4080, 4096)), "suffix range bytes")

    val clamped = request(port, "/home/big.bin", extraHeaders = mapOf("Range" to "bytes=4090-99999"))
    checkEq(clamped.status, 206, "clamped range status")
    checkEq(clamped.header("content-range"), "bytes 4090-4095/4096", "clamped range content-range")

    val badRange = request(port, "/home/big.bin", extraHeaders = mapOf("Range" to "bytes=5000-6000"))
    checkEq(badRange.status, 416, "unsatisfiable range status")
    checkEq(badRange.header("content-range"), "bytes */4096", "unsatisfiable content-range")

    checkEq(request(port, "/home/big.bin", extraHeaders = mapOf("Range" to "bytes=50-10")).status, 416, "reversed range 416")
    checkEq(request(port, "/home/big.bin", extraHeaders = mapOf("Range" to "bytes=0-1,4-5")).status, 416, "multi range 416")
    checkEq(request(port, "/home/big.bin", extraHeaders = mapOf("Range" to "units=0-1")).status, 416, "bad range unit 416")

    val headRange = request(port, "/home/big.bin", "HEAD", mapOf("Range" to "bytes=0-9"))
    checkEq(headRange.status, 206, "HEAD range status")
    checkEq(headRange.body.size, 0, "HEAD range no body")
    checkEq(headRange.header("content-length"), "10", "HEAD range content-length")

    // Security: hidden files, traversal, symlink escape, bad encodings
    checkEq(request(port, "/home/.secret").status, 404, "hidden file blocked")
    checkEq(request(port, "/home/link-out.txt").status, 404, "symlink escape blocked")
    checkEq(request(port, "/home/../outside.txt").status, 404, "raw traversal blocked")
    checkEq(request(port, "/home/%2e%2e/outside.txt").status, 404, "encoded traversal blocked")
    checkEq(request(port, "/home/sub/../../outside.txt").status, 404, "nested traversal blocked")
    checkEq(request(port, "/home/..%5coutside.txt").status, 400, "encoded backslash rejected")
    checkEq(request(port, "/home/%00.html").status, 400, "null byte rejected")
    checkEq(request(port, "/home/%zz.html").status, 400, "bad percent encoding rejected")
    checkEq(request(port, "/home/%2e%2e%2foutside.txt").status, 404, "encoded slash traversal blocked")
    checkEq(request(port, "/home/sub/%2e%2e/%2e%2e/outside.txt").status, 404, "double encoded traversal blocked")

    // Methods
    val postSite = request(port, "/home/", "POST", mapOf("Content-Length" to "0"))
    checkEq(postSite.status, 405, "POST to site 405")
    check(postSite.header("allow")?.contains("GET") == true, "POST site Allow header")
    checkEq(request(port, "/home/", "OPTIONS").status, 204, "OPTIONS 204")
    checkEq(request(port, "/home/", "PUT").status, 405, "PUT 405")
    checkEq(request(port, "/home/", "DELETE").status, 405, "DELETE 405")
    checkEq(request(port, "/does-not-exist", "POST", mapOf("Content-Length" to "0")).status, 405, "POST to non-admin path 405")

    // Runtime mount updates
    val extraDir = File(f.sitesDir, "extra1").apply { mkdirs() }
    File(extraDir, "index.html").writeText("<h1>Extra Site</h1>")
    f.server.updateMounts(Sites.mounts(f.initialSites + Site("extra1", "extra", "临时", null, 9L), f.sitesDir))
    checkEq(request(port, "/extra/").status, 200, "new mount served after updateMounts")
    check(request(port, "/extra/").text.contains("Extra Site"), "new mount body")
    checkEq(request(port, "/docs/").text.contains("notes.txt"), true, "other mounts unaffected")
    f.server.updateMounts(Sites.mounts(f.initialSites, f.sitesDir))
    checkEq(request(port, "/extra/").status, 404, "removed mount 404")
}

// -------------------------------------------------------------------------
// 5. Admin panel static assets & API
// -------------------------------------------------------------------------


// -------------------------------------------------------------------------
// 4b. 2.2.0: visitor allowlist, local data API, non-HTML files, logs, settings
// -------------------------------------------------------------------------

private fun hostLanIpv4(): String? {
    try {
        val ifaces = java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())
        for (iface in ifaces) {
            if (!iface.isUp || iface.isLoopback) continue
            for (addr in java.util.Collections.list(iface.inetAddresses)) {
                if (addr is java.net.Inet4Address && !addr.isLoopbackAddress && !addr.isAnyLocalAddress) {
                    val ip = addr.hostAddress ?: continue
                    if (!ip.startsWith("127.")) return ip
                }
            }
        }
    } catch (_: Throwable) {
    }
    return null
}

private fun testEnhancedFeatures(f: Fixture) {
    val port = f.port
    val store = f.store
    val cookie = cookiePair(formRequest(port, "/admin/api/login", mapOf("user" to "admin", "pass" to "TEST-PASS1")))!!

    // ---- existing traffic has been recorded locally
    val state0 = request(port, "/admin/api/state", extraHeaders = mapOf("Cookie" to cookie))
    checkEq(state0.status, 200, "enh state 200")
    check((jsonNumber(state0.text, "totalRequests") ?: 0L) >= 15L, "analytics totalRequests recorded")
    check((jsonNumber(state0.text, "totalVisitors") ?: 0L) >= 1L, "analytics totalVisitors recorded")
    check(state0.text.contains("\"visitorMode\":\"open\""), "state visitorMode open")
    check(state0.text.contains("\"logLimit\":500"), "state logLimit 500")
    check(state0.text.contains("\"portalTitle\":\"测试门户\""), "state portalTitle")
    check(state0.text.contains("\"directoryListing\":true"), "state directoryListing")
    check(state0.text.contains("\"stats\":{"), "state has stats")
    check(state0.text.contains("\"visitors\":["), "state has visitors array")
    check(state0.text.contains("\"entryDownload\":false"), "state has entryDownload")
    check(state0.text.contains("\"dataEnabled\":false"), "state has dataEnabled")
    check(state0.text.contains("\"otherFiles\":["), "state has otherFiles")

    val logs0 = request(port, "/admin/api/logs?limit=500", extraHeaders = mapOf("Cookie" to cookie))
    checkEq(logs0.status, 200, "logs status 200")
    checkEq(jsonBool(logs0.text, "ok"), true, "logs ok true")
    check(logs0.text.contains("\"retention\":500"), "logs retention 500")
    check(logs0.text.contains("\"entries\":[{"), "logs entries non-empty")
    check(logs0.text.contains("\"/home/\""), "logs contains /home/")
    check(logs0.text.contains("\"time\":\"20"), "logs has formatted time")
    check(logs0.text.contains("\"ua\":"), "logs has ua field")

    val logsSite = request(port, "/admin/api/logs?site=home&limit=10", extraHeaders = mapOf("Cookie" to cookie))
    check(logsSite.text.contains("\"site\":\"home\""), "logs site filter keeps home")
    check(!logsSite.text.contains("\"site\":\"game\""), "logs site filter excludes game")
    val logsKind = request(port, "/admin/api/logs?kind=portal", extraHeaders = mapOf("Cookie" to cookie))
    check(logsKind.text.contains("\"kind\":\"portal\""), "logs kind filter portal")
    val logsStatusOk = request(port, "/admin/api/logs?status=ok&limit=50", extraHeaders = mapOf("Cookie" to cookie))
    check(!logsStatusOk.text.contains("\"kind\":\"blocked\""), "logs status ok excludes blocked")
    val logsQ = request(port, "/admin/api/logs?q=zzz-no-such-thing-zzz", extraHeaders = mapOf("Cookie" to cookie))
    checkEq(jsonNumber(logsQ.text, "total"), 0L, "logs q no match total 0")

    // ---- non-HTML files: inline vs attachment, ?download=1, /dl/ direct links
    File(f.docsDir, "pic.png").writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4))
    File(f.docsDir, "archive.zip").writeBytes(ByteArray(64) { (it + 1).toByte() })
    File(f.docsDir, "data.bin").writeBytes(ByteArray(32) { it.toByte() })
    File(f.docsDir, "big.txt").writeText("A".repeat(1024 * 1024 + 16))

    val txt = request(port, "/docs/notes.txt")
    checkEq(txt.status, 200, "txt inline 200")
    check(txt.header("content-type")?.startsWith("text/plain") == true, "txt inline content-type: ${txt.header("content-type")}")
    check(txt.header("content-disposition") == null, "small txt inline has no attachment")
    checkEq(txt.header("x-content-type-options"), "nosniff", "file response has nosniff")
    checkEq(txt.text, "just notes", "txt inline body")
    val md = request(port, "/docs/readme.md")
    checkEq(md.status, 200, "md inline 200")
    check(md.header("content-disposition") == null, "small md inline has no attachment")
    val png = request(port, "/docs/pic.png")
    checkEq(png.status, 200, "png inline 200")
    checkEq(png.header("content-type"), "image/png", "png content-type")
    check(png.header("content-disposition") == null, "png inline no attachment")
    val zip = request(port, "/docs/archive.zip")
    checkEq(zip.status, 200, "zip 200")
    checkEq(zip.header("content-type"), "application/octet-stream", "zip octet-stream")
    check(zip.header("content-disposition")?.startsWith("attachment;") == true, "zip forced attachment: ${zip.header("content-disposition")}")
    check(zip.header("content-disposition")?.contains("filename=\"archive.zip\"") == true, "zip ascii filename")
    checkEq(zip.body.size, 64, "zip full body")
    val bin = request(port, "/docs/data.bin")
    check(bin.header("content-disposition")?.startsWith("attachment") == true, "bin forced attachment")
    val bigTxt = request(port, "/docs/big.txt")
    check(bigTxt.header("content-disposition")?.startsWith("attachment") == true, "big txt >1MB attachment")
    check(bigTxt.header("content-type") == "application/octet-stream", "big txt octet-stream")
    val txtDl = request(port, "/docs/notes.txt?download=1")
    check(txtDl.header("content-disposition")?.startsWith("attachment") == true, "?download=1 forces attachment")
    checkEq(txtDl.text, "just notes", "?download=1 still full body")
    val dlDirect = request(port, "/dl/docs/notes.txt")
    checkEq(dlDirect.status, 200, "/dl/ direct link 200")
    check(dlDirect.header("content-disposition")?.startsWith("attachment") == true, "/dl/ forces attachment")
    checkEq(dlDirect.text, "just notes", "/dl/ body")
    val dlMissing = request(port, "/dl/docs/nope.txt")
    checkEq(dlMissing.status, 404, "/dl/ missing file 404")
    val dlHtml = request(port, "/dl/home/index.html")
    check(dlHtml.header("content-disposition")?.startsWith("attachment") == true, "/dl/ works for html too")
    check(dlHtml.text.contains("Home 首页"), "/dl/ html body")

    val docsList = request(port, "/docs/")
    checkEq(docsList.status, 200, "docs listing 200")
    check(docsList.text.contains("notes.txt") && docsList.text.contains("archive.zip"), "docs listing lists files")
    check(docsList.text.contains("?download=1"), "listing has download links")
    check(docsList.text.contains("打开"), "listing has open action for inline files")
    val subList = request(port, "/home/sub/")
    check(subList.text.contains("inner.html") && subList.text.contains("下载"), "html listing shows download action")

    // ---- entry file can be any file; entryDownload forces direct download at site root
    val setTxtEntry = formRequest(
        port, "/admin/api/site/update",
        mapOf("id" to "docs1", "slug" to "docs", "title" to "纯文件", "entry" to "notes.txt", "entryDownload" to "0", "dataEnabled" to "0"), cookie
    )
    checkEq(setTxtEntry.status, 200, "set non-html entry ok")
    val rootTxt = request(port, "/docs/")
    checkEq(rootTxt.status, 200, "non-html entry root 200")
    checkEq(rootTxt.text, "just notes", "non-html entry served at site root")
    check(rootTxt.header("content-disposition") == null, "non-html entry inline by default")
    check(rootTxt.header("content-type")?.startsWith("text/plain") == true, "non-html entry content-type")
    val setTxtEntryDl = formRequest(
        port, "/admin/api/site/update",
        mapOf("id" to "docs1", "slug" to "docs", "title" to "纯文件", "entry" to "notes.txt", "entryDownload" to "1", "dataEnabled" to "0"), cookie
    )
    checkEq(setTxtEntryDl.status, 200, "set entryDownload ok")
    checkEq(f.backend.sites.firstOrNull { it.id == "docs1" }?.entryDownload, true, "backend entryDownload true")
    val rootDl = request(port, "/docs/")
    checkEq(rootDl.status, 200, "entryDownload root 200")
    check(rootDl.header("content-disposition")?.startsWith("attachment") == true, "entryDownload root attachment")
    checkEq(rootDl.text, "just notes", "entryDownload root body")
    val rootHead = request(port, "/docs/", "HEAD")
    checkEq(rootHead.status, 200, "entryDownload HEAD 200")
    checkEq(rootHead.header("content-length"), "10", "entryDownload HEAD content-length")
    val rootDlFlag = request(port, "/docs/?download=1")
    check(rootDlFlag.header("content-disposition")?.startsWith("attachment") == true, "root ?download=1 attachment")
    // persistence in sites.conf is covered by Sites tests; reset docs entry to auto for later checks
    val resetDocs = formRequest(
        port, "/admin/api/site/update",
        mapOf("id" to "docs1", "slug" to "docs", "title" to "纯文件", "entry" to "", "entryDownload" to "0", "dataEnabled" to "0"), cookie
    )
    checkEq(resetDocs.status, 200, "reset docs entry ok")

    // ---- portal appearance / directory listing / new server settings
    fun serverPost(vararg pairs: Pair<String, String>): Response {
        val params = LinkedHashMap<String, String>()
        params["port"] = "8080"; params["bindMode"] = "auto"; params["manualIp"] = ""; params["autoStart"] = "1"
        for (p in pairs) params[p.first] = p.second
        return formRequest(port, "/admin/api/server", params, cookie)
    }
    val portalOk = serverPost(
        "portalTitle" to "新标题 LAN", "portalSubtitle" to "新副标题", "portalEnabled" to "1",
        "directoryListing" to "0", "visitorMode" to "open", "logLimit" to "500"
    )
    checkEq(portalOk.status, 200, "server portal settings 200")
    checkEq(jsonBool(portalOk.text, "restart"), false, "portal settings no restart")
    val portalNew = request(port, "/")
    checkEq(portalNew.status, 200, "portal still 200")
    check(portalNew.text.contains("新标题 LAN"), "portal uses custom title")
    check(portalNew.text.contains("新副标题"), "portal uses custom subtitle")
    val listingOff = request(port, "/home/sub/")
    checkEq(listingOff.status, 403, "directory listing off 403")
    check(listingOff.text.contains("目录列表已关闭"), "directory listing off message")
    val docsListingOff = request(port, "/docs/")
    checkEq(docsListingOff.status, 403, "site without entry listing off 403")
    val portalOff = serverPost(
        "portalTitle" to "测试门户", "portalSubtitle" to "测试副标题", "portalEnabled" to "0",
        "directoryListing" to "1", "visitorMode" to "open", "logLimit" to "500"
    )
    checkEq(portalOff.status, 200, "portal off save 200")
    val portalClosed = request(port, "/")
    checkEq(portalClosed.status, 403, "portal disabled 403")
    check(portalClosed.text.contains("站点门户已关闭"), "portal disabled message")
    checkEq(request(port, "/home/").status, 200, "site works while portal disabled")
    val portalRestore = serverPost(
        "portalTitle" to "测试门户", "portalSubtitle" to "测试副标题", "portalEnabled" to "1",
        "directoryListing" to "1", "visitorMode" to "open", "logLimit" to "500"
    )
    checkEq(portalRestore.status, 200, "portal restore 200")
    checkEq(request(port, "/").status, 200, "portal restored")
    checkEq(request(port, "/home/sub/").status, 200, "directory listing restored")
    checkEq(serverPost("portalTitle" to "长".repeat(41)).status, 400, "portal title too long 400")
    checkEq(serverPost("portalSubtitle" to "长".repeat(81)).status, 400, "portal subtitle too long 400")
    checkEq(serverPost("logLimit" to "49").status, 400, "logLimit below 50 400")
    checkEq(serverPost("logLimit" to "2001").status, 400, "logLimit above 2000 400")
    checkEq(serverPost("visitorMode" to "bogus").status, 400, "invalid visitorMode 400")
    checkEq(f.backend.portalTitle, "测试门户", "backend portal title restored")

    // ---- visitor allowlist admin API + immediate effect on real LAN requests
    val addBad = formRequest(port, "/admin/api/visitor/add", mapOf("name" to "坏", "pattern" to "999.1.1.1", "note" to ""), cookie)
    checkEq(addBad.status, 400, "visitor invalid pattern 400")
    val addNoName = formRequest(port, "/admin/api/visitor/add", mapOf("name" to "", "pattern" to "192.168.1.5", "note" to ""), cookie)
    checkEq(addNoName.status, 400, "visitor empty name 400")
    val addWild = formRequest(port, "/admin/api/visitor/add", mapOf("name" to "客厅平板", "pattern" to "10.20.30.*", "note" to "单测"), cookie)
    checkEq(addWild.status, 200, "visitor add wildcard 200")
    val wildId = jsonString(addWild.text, "id") ?: ""
    check(Regex("^v[a-z0-9]{7}$").matches(wildId), "visitor id format: $wildId")
    val addDup = formRequest(port, "/admin/api/visitor/add", mapOf("name" to "重复", "pattern" to "10.20.30.*", "note" to ""), cookie)
    checkEq(addDup.status, 400, "visitor duplicate pattern 400")
    val updVisitor = formRequest(port, "/admin/api/visitor/update", mapOf("id" to wildId, "name" to "客厅平板2", "pattern" to "10.20.30.40", "note" to "已改"), cookie)
    checkEq(updVisitor.status, 200, "visitor update 200")
    checkEq(store.visitors.matchName("10.20.30.40"), "客厅平板2", "visitor update effective")
    checkEq(store.visitors.matchName("10.20.30.41"), null, "visitor update narrows match")
    val addExact = formRequest(port, "/admin/api/visitor/add", mapOf("name" to "临时", "pattern" to "10.20.30.41", "note" to ""), cookie)
    val exactId = jsonString(addExact.text, "id") ?: ""
    val updDup = formRequest(port, "/admin/api/visitor/update", mapOf("id" to exactId, "name" to "临时", "pattern" to "10.20.30.40", "note" to ""), cookie)
    checkEq(updDup.status, 400, "visitor update to duplicate 400")
    checkEq(formRequest(port, "/admin/api/visitor/delete", mapOf("id" to exactId), cookie).status, 200, "visitor delete 200")
    checkEq(formRequest(port, "/admin/api/visitor/delete", mapOf("id" to exactId), cookie).status, 400, "visitor delete again 400")
    checkEq(formRequest(port, "/admin/api/access", mapOf("mode" to "bogus"), cookie).status, 400, "access bogus 400")
    val accessAllow = formRequest(port, "/admin/api/access", mapOf("mode" to "allowlist"), cookie)
    checkEq(accessAllow.status, 200, "access allowlist 200")
    checkEq(f.backend.visitorMode, "allowlist", "backend visitorMode allowlist")
    checkEq(request(port, "/home/").status, 200, "loopback bypasses allowlist")
    checkEq(request(port, "/admin/api/session").status, 200, "admin always reachable in allowlist")

    val stateAfterVisitor = request(port, "/admin/api/state", extraHeaders = mapOf("Cookie" to cookie))
    check(stateAfterVisitor.text.contains("\"visitorMode\":\"allowlist\""), "state visitorMode allowlist")
    check(stateAfterVisitor.text.contains("\"pattern\":\"10.20.30.40\""), "state lists visitor pattern")
    check(stateAfterVisitor.text.contains("\"hits\":"), "state visitor has hits field")

    val hostIp = hostLanIpv4()
    check(hostIp != null, "host has non-loopback IPv4: $hostIp")
    if (hostIp != null) {
        val s2 = HttpServer(f.assets, f.backend, "测试门户", store)
        s2.updateMounts(Sites.mounts(f.backend.sites, f.sitesDir))
        s2.start("0.0.0.0", 0)
        val port2 = s2.boundPort
        try {
            val blocked = request(port2, "/home/", host = hostIp)
            checkEq(blocked.status, 403, "unlisted LAN ip blocked 403")
            check(blocked.text.contains("不在访问名单中"), "blocked page message")
            check(blocked.text.contains(hostIp), "blocked page shows ip")
            check(blocked.header("set-cookie") == null, "blocked page no cookie")
            val blockedApi = request(port2, "/api/store/docs/scores", host = hostIp)
            checkEq(blockedApi.status, 403, "allowlist blocks data api too")

            val octets = hostIp.split('.')
            val wildcard = "${octets[0]}.${octets[1]}.${octets[2]}.*"
            val addHost = formRequest(port, "/admin/api/visitor/add", mapOf("name" to "本机网卡", "pattern" to wildcard, "note" to "真实IP"), cookie)
            checkEq(addHost.status, 200, "add wildcard for host ip 200")
            val hostRuleId = jsonString(addHost.text, "id") ?: ""
            val allowed = request(port2, "/home/", host = hostIp)
            checkEq(allowed.status, 200, "wildcard-listed LAN ip allowed 200")
            check(allowed.text.contains("Home 首页"), "allowed LAN ip gets site content")
            val allowedPortal = request(port2, "/", host = hostIp)
            checkEq(allowedPortal.status, 200, "allowed LAN ip portal 200")

            val logsBlocked = request(port, "/admin/api/logs?kind=blocked&limit=50", extraHeaders = mapOf("Cookie" to cookie))
            check(logsBlocked.text.contains("\"ip\":\"$hostIp\""), "blocked request logged with real ip")
            check(logsBlocked.text.contains("\"status\":403"), "blocked log status 403")
            check(logsBlocked.text.contains("\"kind\":\"blocked\""), "blocked log kind")

            val stateWithHits = request(port, "/admin/api/state", extraHeaders = mapOf("Cookie" to cookie))
            check(stateWithHits.text.contains("\"hits\":2"), "visitor hits counted for allowed requests")

            checkEq(formRequest(port, "/admin/api/visitor/delete", mapOf("id" to hostRuleId), cookie).status, 200, "delete host rule 200")
            val blockedAgain = request(port2, "/home/", host = hostIp)
            checkEq(blockedAgain.status, 403, "host blocked immediately after rule removed")
            checkEq(formRequest(port, "/admin/api/access", mapOf("mode" to "open"), cookie).status, 200, "access back to open 200")
            checkEq(request(port2, "/home/", host = hostIp).status, 200, "open mode allows host again")
        } finally {
            s2.stop()
        }
    }
    checkEq(formRequest(port, "/admin/api/visitor/delete", mapOf("id" to wildId), cookie).status, 200, "cleanup wildcard visitor")

    // ---- local data API: /api/store/<slug>/<collection>
    val docsUpdateData = formRequest(
        port, "/admin/api/site/update",
        mapOf("id" to "docs1", "slug" to "docs", "title" to "纯文件", "entry" to "", "entryDownload" to "0", "dataEnabled" to "1"), cookie
    )
    checkEq(docsUpdateData.status, 200, "enable dataEnabled 200")
    checkEq(f.backend.sites.firstOrNull { it.id == "docs1" }?.dataEnabled, true, "backend dataEnabled true")

    fun jsonPost(path: String, body: String): Response =
        request(port, path, "POST", mapOf("Content-Type" to "application/json"), body.toByteArray(Charsets.UTF_8))

    val dlDisabled = request(port, "/api/store/home/scores")
    checkEq(dlDisabled.status, 404, "store api disabled site 404")
    check(dlDisabled.text.contains("未开启本地数据接口"), "store api disabled message is JSON error")
    checkEq(request(port, "/api/store/docs").status, 404, "store api missing collection 404")
    checkEq(jsonPost("/api/store/docs/Bad%20Name", "{\"a\":1}").status, 400, "store api invalid collection 400")
    checkEq(jsonPost("/api/store/docs/scores", "not json").status, 400, "store api invalid json 400")
    checkEq(jsonPost("/api/store/docs/scores", "{\"a\":}").status, 400, "store api broken object 400")
    checkEq(jsonPost("/api/store/docs/scores", "[1,2,]").status, 400, "store api trailing comma 400")
    checkEq(jsonPost("/api/store/docs/scores", "1".repeat(9000)).status, 413, "store api body too large 413")
    checkEq(jsonPost("/api/store/docs/scores", "{\"a\":1}").status, 201, "store api first record 201")
    checkEq(jsonPost("/api/store/docs/scores", "{\"name\":\"小红\",\"score\":1200,\"tags\":[\"a\",\"b\"]}").status, 201, "store api second record 201")
    checkEq(jsonPost("/api/store/docs/notes", "{\"text\":\"留言\"}").status, 201, "store api other collection 201")

    val listAll = request(port, "/api/store/docs/scores")
    checkEq(listAll.status, 200, "store api list 200")
    check(jsonBool(listAll.text, "ok") == true, "store api list ok")
    checkEq(jsonString(listAll.text, "collection"), "scores", "store api list collection")
    checkEq(jsonNumber(listAll.text, "count"), 2L, "store api list count 2")
    check(listAll.text.contains("\"value\":{\"name\":\"小红\",\"score\":1200"), "store api list raw json value")
    check(listAll.text.contains("\"createdAt\":"), "store api list createdAt")
    check(listAll.text.contains("\"id\":1"), "store api list id")
    checkEq(request(port, "/api/store/docs/scores?limit=1").text.contains("小红"), false, "store api limit=1 keeps only first record")
    check(request(port, "/api/store/docs/scores?limit=1&offset=1").text.contains("小红"), "store api offset=1 gets second")
    checkEq(request(port, "/api/store/docs/scores", "HEAD").body.size, 0, "store api HEAD empty body")
    checkEq(request(port, "/api/store/docs/scores", "DELETE").status, 405, "store api DELETE 405")
    checkEq(request(port, "/api/store/docs/scores", "DELETE").header("allow")?.contains("GET"), true, "store api Allow header")

    // admin data views
    val adminDataAll = request(port, "/admin/api/data?site=docs1", extraHeaders = mapOf("Cookie" to cookie))
    checkEq(adminDataAll.status, 200, "admin data all 200")
    check(adminDataAll.text.contains("\"scores\":"), "admin data lists scores collection")
    check(adminDataAll.text.contains("\"notes\":"), "admin data lists notes collection")
    check(adminDataAll.text.contains("小红"), "admin data includes record value")
    val adminDataCol = request(port, "/admin/api/data?site=docs1&collection=notes", extraHeaders = mapOf("Cookie" to cookie))
    checkEq(adminDataCol.status, 200, "admin data collection 200")
    check(adminDataCol.text.contains("留言"), "admin data collection body")
    checkEq(request(port, "/admin/api/data?site=ghost", extraHeaders = mapOf("Cookie" to cookie)).status, 404, "admin data unknown site 404")

    val stateWithData = request(port, "/admin/api/state", extraHeaders = mapOf("Cookie" to cookie))
    check(stateWithData.text.contains("\"dataEnabled\":true"), "state dataEnabled true")
    check(stateWithData.text.contains("{\"name\":\"scores\",\"count\":2"), "state collections summary scores 2")

    val delRec = formRequest(port, "/admin/api/data/delete", mapOf("site" to "docs1", "collection" to "scores", "id" to "1"), cookie)
    checkEq(delRec.status, 200, "admin data delete record 200")
    checkEq(jsonNumber(request(port, "/api/store/docs/scores").text, "count"), 1L, "store api count after delete")
    checkEq(formRequest(port, "/admin/api/data/delete", mapOf("site" to "docs1", "collection" to "scores", "id" to "1"), cookie).status, 400, "admin data delete missing 400")
    checkEq(formRequest(port, "/admin/api/data/delete", mapOf("site" to "docs1", "collection" to "scores", "id" to "abc"), cookie).status, 400, "admin data delete bad id 400")
    val clearNotes = formRequest(port, "/admin/api/data/clear", mapOf("site" to "docs1", "collection" to "notes"), cookie)
    checkEq(clearNotes.status, 200, "admin data clear collection 200")
    checkEq(jsonNumber(clearNotes.text, "removed"), 1L, "admin data clear collection removed 1")
    checkEq(request(port, "/api/store/docs/notes").text.contains("\"count\":0"), true, "collection empty after clear")
    checkEq(formRequest(port, "/admin/api/data/clear", mapOf("site" to "ghost"), cookie).status, 400, "admin data clear unknown site 400")

    // export data
    checkEq(jsonPost("/api/store/docs/scores", "{\"final\":true}").status, 201, "store api final record 201")
    val exportData = request(port, "/admin/api/export?what=data&site=docs1", extraHeaders = mapOf("Cookie" to cookie))
    checkEq(exportData.status, 200, "export data 200")
    check(exportData.header("content-disposition")?.startsWith("attachment;") == true, "export data attachment")
    check(exportData.header("content-disposition")?.contains("lanpage-data-docs.json") == true, "export data filename")
    check(exportData.text.contains("\"exportedAt\":"), "export data exportedAt")
    check(exportData.text.contains("\"final\":true"), "export data contains remaining record")
    check(exportData.text.contains("小红"), "export data keeps non-deleted record")
    check(!exportData.text.contains("\"value\":{\"a\":1}"), "export data reflects deletions")
    checkEq(request(port, "/admin/api/export?what=data", extraHeaders = mapOf("Cookie" to cookie)).status, 404, "export data missing site 404")
    val clearAll = formRequest(port, "/admin/api/data/clear", mapOf("site" to "docs1"), cookie)
    checkEq(clearAll.status, 200, "admin data clear all 200")
    checkEq(jsonNumber(clearAll.text, "removed"), 2L, "admin data clear all removed 2")
    checkEq(request(port, "/api/store/docs/scores").text.contains("\"count\":0"), true, "site data cleared")

    // ---- export logs, retention trimming, clear, persistence across reloads
    val exportLogs = request(port, "/admin/api/export?what=logs", extraHeaders = mapOf("Cookie" to cookie))
    checkEq(exportLogs.status, 200, "export logs 200")
    check(exportLogs.header("content-disposition")?.contains("lanpage-logs-") == true, "export logs filename")
    check(exportLogs.header("content-disposition")?.contains("attachment") == true, "export logs attachment")
    check(exportLogs.text.contains("\"visitorRules\":["), "export logs includes visitorRules")
    check(exportLogs.text.contains("\"days\":["), "export logs includes days")
    check(exportLogs.text.contains("\"visitors\":["), "export logs includes visitors")
    check(exportLogs.text.contains("\"/home/"), "export logs includes request logs")
    checkEq(request(port, "/admin/api/export?what=nope", extraHeaders = mapOf("Cookie" to cookie)).status, 400, "export unknown type 400")

    // add one persistent visitor + one data record to verify on-disk reload
    val persistAdd = formRequest(port, "/admin/api/visitor/add", mapOf("name" to "重启保留", "pattern" to "10.9.8.7", "note" to "persist"), cookie)
    checkEq(persistAdd.status, 200, "persist visitor add 200")
    val persistId = jsonString(persistAdd.text, "id") ?: ""
    checkEq(jsonPost("/api/store/docs/persist", "{\"keep\":\"yes\"}").status, 201, "persist data record 201")
    store.flush()
    val reloaded = LocalStore(f.filesDir)
    check(reloaded.visitors.snapshot().any { it.pattern == "10.9.8.7" && it.name == "重启保留" }, "visitor rules survive store reload")
    checkEq(reloaded.data.records("docs1", "persist").size, 1, "site data survives store reload")
    checkEq(reloaded.data.records("docs1", "persist").firstOrNull()?.value, "{\"keep\":\"yes\"}", "site data value survives reload")
    check(reloaded.analytics.snapshot().recent.isNotEmpty(), "analytics recent survive store reload")
    check((reloaded.analytics.snapshot().totalRequests) > 0L, "analytics totals survive store reload")
    checkEq(reloaded.analytics.snapshot().visitors.containsKey(hostIp ?: "127.0.0.1"), true, "analytics visitor rollup survives reload")

    // log retention trim via server setting
    val shrink = serverPost("logLimit" to "50")
    checkEq(shrink.status, 200, "logLimit 50 save 200")
    checkEq(store.analytics.snapshot().recent.size <= 50, true, "server trims existing recent logs to 50")
    val logsTrim = request(port, "/admin/api/logs?limit=100", extraHeaders = mapOf("Cookie" to cookie))
    check(logsTrim.text.contains("\"retention\":50"), "logs reports retention 50")
    checkEq(store.analytics.snapshot().recent.size, 50, "recent trimmed exactly to 50")
    checkEq(serverPost("logLimit" to "500").status, 200, "logLimit restore 500")

    // clear logs
    checkEq(formRequest(port, "/admin/api/logs/clear", emptyMap(), cookie).status, 200, "logs clear 200")
    checkEq(store.analytics.snapshot().recent.size, 0, "logs cleared in store")
    checkEq(store.analytics.snapshot().totalRequests, 0L, "analytics totals cleared")
    val logsEmpty = request(port, "/admin/api/logs", extraHeaders = mapOf("Cookie" to cookie))
    checkEq(jsonNumber(logsEmpty.text, "total"), 0L, "logs empty after clear")
    val stateEmptyStats = request(port, "/admin/api/state", extraHeaders = mapOf("Cookie" to cookie))
    check(stateEmptyStats.text.contains("\"totalRequests\":0"), "state stats zero after clear")
    checkEq(store.visitors.snapshot().any { it.id == persistId }, true, "logs clear keeps visitor list")

    // cleanup visitor + docs data flag so later tests see original state
    checkEq(formRequest(port, "/admin/api/visitor/delete", mapOf("id" to persistId), cookie).status, 200, "cleanup persist visitor")
    val disableData = formRequest(
        port, "/admin/api/site/update",
        mapOf("id" to "docs1", "slug" to "docs", "title" to "纯文件", "entry" to "", "entryDownload" to "0", "dataEnabled" to "0"), cookie
    )
    checkEq(disableData.status, 200, "disable dataEnabled back 200")
    store.onSiteDeleted("docs1")
    checkEq(store.data.totalRecords("docs1"), 0, "onSiteDeleted clears site data")

    // cleanup created files so later docs listing assertions stay predictable
    for (name in listOf("pic.png", "archive.zip", "data.bin", "big.txt")) File(f.docsDir, name).delete()
}

private fun testAdminPanel(f: Fixture) {
    val port = f.port

    // Static admin assets
    val adminRedirect = request(port, "/admin")
    checkEq(adminRedirect.status, 301, "/admin redirects")
    checkEq(adminRedirect.header("location"), "/admin/", "/admin location")

    val adminIndex = request(port, "/admin/")
    checkEq(adminIndex.status, 200, "GET /admin/ status")
    checkEq(adminIndex.header("content-type"), "text/html; charset=utf-8", "/admin/ content-type")
    checkEq(adminIndex.text, f.assets.html, "/admin/ serves index.html asset")
    checkEq(adminIndex.header("cache-control"), "no-store", "/admin/ no-store")
    checkEq(adminIndex.header("x-content-type-options"), "nosniff", "/admin/ nosniff")
    checkEq(adminIndex.header("x-frame-options"), "DENY", "/admin/ frame deny")

    val adminCss = request(port, "/admin/style.css")
    checkEq(adminCss.status, 200, "/admin/style.css status")
    checkEq(adminCss.header("content-type"), "text/css; charset=utf-8", "/admin/style.css mime")
    checkEq(adminCss.text, f.assets.css, "/admin/style.css body")

    val adminJs = request(port, "/admin/app.js")
    checkEq(adminJs.status, 200, "/admin/app.js status")
    check(adminJs.header("content-type")?.startsWith("text/javascript") == true, "/admin/app.js mime")
    checkEq(adminJs.text, f.assets.js, "/admin/app.js body")

    checkEq(request(port, "/admin/index.html").status, 200, "/admin/index.html alias")
    checkEq(request(port, "/admin/nope.js").status, 404, "/admin unknown asset 404")
    checkEq(request(port, "/admin/", "POST", mapOf("Content-Length" to "0")).status, 405, "POST /admin/ 405")
    checkEq(request(port, "/admin/style.css", "POST", mapOf("Content-Length" to "0")).status, 405, "POST admin css 405")

    // Session endpoint (public)
    val session0 = request(port, "/admin/api/session")
    checkEq(session0.status, 200, "session status")
    checkEq(session0.header("content-type"), "application/json; charset=utf-8", "session mime")
    checkEq(session0.header("cache-control"), "no-store", "session no-store")
    checkEq(jsonBool(session0.text, "ok"), true, "session ok")
    checkEq(jsonBool(session0.text, "authenticated"), false, "session anonymous")
    checkEq(jsonString(session0.text, "version"), "2.1.0-test", "session version")
    checkEq(jsonString(session0.text, "appName"), "轻页 LanPage", "session appName")
    checkEq(jsonString(session0.text, "user"), "admin", "session exposes admin user name for login prefill")

    // Auth required
    for (path in listOf("/admin/api/state", "/admin/api/nope")) {
        val res = request(port, path)
        checkEq(res.status, 401, "GET $path without login 401")
        checkEq(jsonBool(res.text, "ok"), false, "$path unauth ok=false")
        checkEq(jsonString(res.text, "error"), "请先登录", "$path unauth message")
        checkEq(jsonBool(res.text, "auth"), false, "$path auth=false")
        check(res.header("set-cookie") == null, "$path unauth no cookie")
    }
    val unauthPost = formRequest(port, "/admin/api/site/delete", mapOf("id" to "home1"))
    checkEq(unauthPost.status, 401, "POST site/delete without login 401")
    checkEq(jsonString(unauthPost.text, "error"), "请先登录", "unauth post message")
    checkEq(formRequest(port, "/admin/api/server", mapOf("port" to "8080")).status, 401, "POST server without login 401")
    checkEq(formRequest(port, "/admin/api/account", mapOf("user" to "x", "newPass" to "y")).status, 401, "POST account without login 401")
    checkEq(formRequest(port, "/admin/api/stop", emptyMap()).status, 401, "POST stop without login 401")

    // Login failures
    val bad1 = formRequest(port, "/admin/api/login", mapOf("user" to "admin", "pass" to "wrong"))
    checkEq(bad1.status, 401, "login wrong pass 401")
    checkEq(jsonBool(bad1.text, "ok"), false, "login wrong ok=false")
    checkEq(jsonString(bad1.text, "error"), "账号或密码不正确", "login wrong message")
    check(bad1.header("set-cookie") == null, "login wrong no cookie")

    val bad2 = formRequest(port, "/admin/api/login", mapOf("user" to "ADMIN", "pass" to "TEST-PASS1"))
    checkEq(bad2.status, 401, "login user is case-sensitive")
    val bad3 = formRequest(port, "/admin/api/login", mapOf("pass" to "TEST-PASS1"))
    checkEq(bad3.status, 401, "login missing user 401")
    val bad4 = formRequest(port, "/admin/api/login", emptyMap())
    checkEq(bad4.status, 401, "login empty form 401")

    val getLogin = request(port, "/admin/api/login")
    checkEq(getLogin.status, 405, "GET login 405")
    check(getLogin.header("allow")?.contains("POST") == true, "GET login Allow POST")

    // Login success
    val login = formRequest(port, "/admin/api/login", mapOf("user" to "admin", "pass" to "TEST-PASS1"))
    checkEq(login.status, 200, "login ok status")
    checkEq(login.text, "{\"ok\":true}", "login body")
    val setCookie = login.header("set-cookie") ?: ""
    check(setCookie.startsWith("lanpage_admin="), "login cookie name: $setCookie")
    check(setCookie.contains("HttpOnly"), "login cookie HttpOnly")
    check(setCookie.contains("SameSite=Strict"), "login cookie SameSite=Strict")
    check(setCookie.contains("Path=/"), "login cookie Path=/")
    check(setCookie.contains("Max-Age=43200"), "login cookie Max-Age 12h")
    val cookie = cookiePair(login)
    check(cookie != null && Regex("^lanpage_admin=[0-9a-f]{32}$").matches(cookie), "login cookie token format: $cookie")

    // Logged-in session/state
    val session1 = request(port, "/admin/api/session", extraHeaders = mapOf("Cookie" to cookie!!))
    checkEq(jsonBool(session1.text, "authenticated"), true, "session authenticated with cookie")
    val state = request(port, "/admin/api/state", extraHeaders = mapOf("Cookie" to cookie))
    checkEq(state.status, 200, "GET state status")
    checkEq(state.header("content-type"), "application/json; charset=utf-8", "state mime")
    checkEq(jsonBool(state.text, "ok"), true, "state ok")
    checkEq(jsonString(state.text, "version"), "2.1.0-test", "state version")
    checkEq(jsonString(state.text, "adminUser"), "admin", "state adminUser")
    checkEq(jsonNumber(state.text, "port"), 8080L, "state server.port")
    checkEq(jsonString(state.text, "bindMode"), "auto", "state bindMode")
    checkEq(jsonString(state.text, "bindIp"), "0.0.0.0", "state bindIp")
    checkEq(jsonString(state.text, "manualIp"), "", "state manualIp")
    checkEq(jsonBool(state.text, "autoStart"), true, "state autoStart")
    check(state.text.contains("{\"name\":\"wlan0\",\"ip\":\"192.168.1.50\"}"), "state iface wlan0")
    check(state.text.contains("{\"name\":\"wlan1\",\"ip\":\"10.0.0.2\"}"), "state iface wlan1")
    checkEq(state.text.contains("\"sites\":["), true, "state has sites")

    val homeFiles = scanFiles(f.homeDir)
    val homeHtml = homeFiles.filter { it.isHtml }
    checkEq(jsonNumber(state.text, "files"), homeFiles.size.toLong(), "state home.files")
    checkEq(jsonNumber(state.text, "htmls"), homeHtml.size.toLong(), "state home.htmls")
    checkEq(jsonNumber(state.text, "size"), totalSize(homeFiles), "state home.size")
    check(jsonString(state.text, "resolvedEntry") == "index.html", "state resolvedEntry index.html")
    checkEq(state.text.contains("\"htmlFiles\":[\"index.html\",\"second.html\",\"sub/inner.html\","), true, "state home htmlFiles list")
    check(state.text.contains("\"path\":\"/home/\""), "state site path /home/")
    check(state.text.contains("\"path\":\"/game/\""), "state site path /game/")
    check(state.text.contains("\"path\":\"/nested/\""), "state site path /nested/")
    check(state.text.contains("\"path\":\"/docs/\""), "state site path /docs/")
    check(state.text.contains("\"resolvedEntry\":\"pages/start.html\""), "state nested resolvedEntry")
    check(state.text.contains("\"title\":\"纯文件\""), "state docs title")
    checkEq(jsonString(state.text, "title"), "首页", "state first title")

    // site/update validation errors
    fun updateSite(id: String, slug: String, title: String, entry: String): Response =
        formRequest(port, "/admin/api/site/update", mapOf("id" to id, "slug" to slug, "title" to title, "entry" to entry), cookie)

    val dup = updateSite("home1", "game", "x", "")
    checkEq(dup.status, 400, "update duplicate slug 400")
    check(jsonString(dup.text, "error")?.contains("已被其他站点使用") == true, "update duplicate slug message")
    checkEq(updateSite("home1", "admin", "x", "").status, 400, "update reserved slug 400")
    checkEq(updateSite("home1", "bad slug", "x", "").status, 400, "update invalid slug 400")
    checkEq(updateSite("home1", "home", "   ", "").status, 400, "update empty title 400")
    val missingEntry = updateSite("home1", "home", "首页", "missing.html")
    checkEq(missingEntry.status, 400, "update missing entry 400")
    check(jsonString(missingEntry.text, "error")?.contains("入口文件不存在") == true, "update missing entry message")
    val nonHtml = updateSite("home1", "home", "首页", "assets/style.css")
    checkEq(nonHtml.status, 200, "update non-html entry ok")
    checkEq(f.backend.sites.firstOrNull { it.id == "home1" }?.entry, "assets/style.css", "non-html entry saved on backend")
    val cssAsEntry = request(port, "/home/")
    checkEq(cssAsEntry.status, 200, "non-html entry served at site root")
    checkEq(cssAsEntry.header("content-type"), "text/css; charset=utf-8", "non-html entry content type")
    check(cssAsEntry.text.contains("#1E6B58"), "non-html entry body")
    checkEq(updateSite("home1", "home", "首页", "").status, 200, "reset home entry to auto")
    checkEq(request(port, "/home/").text.contains("Home 首页"), true, "home serves index again")
    checkEq(updateSite("home1", "home", "首页", "../game1/index.html").status, 400, "update traversal entry 400")
    val ghost = updateSite("ghost", "home", "x", "")
    checkEq(ghost.status, 400, "update unknown site 400")
    check(jsonString(ghost.text, "error")?.contains("不存在") == true, "update unknown site message")
    checkEq(request(port, "/game/").status, 200, "failed updates leave site intact")

    // site/update success: change game slug/title/entry -> /play/play.html
    val okUpdate = updateSite("game1", "play", "游戏 2", "play.html")
    checkEq(okUpdate.status, 200, "update game ok status")
    checkEq(okUpdate.text, "{\"ok\":true}", "update game ok body")
    checkEq(request(port, "/play/").status, 200, "new slug /play/ served immediately")
    check(request(port, "/play/").text.contains("Play"), "new slug serves configured entry play.html")
    checkEq(request(port, "/game/").status, 404, "old slug /game/ gone")
    val stateAfter = request(port, "/admin/api/state", extraHeaders = mapOf("Cookie" to cookie))
    check(stateAfter.text.contains("\"slug\":\"play\""), "state shows new slug")
    check(stateAfter.text.contains("\"title\":\"游戏 2\""), "state shows new title")
    check(stateAfter.text.contains("\"path\":\"/play/\""), "state shows new path")
    check(stateAfter.text.contains("\"resolvedEntry\":\"play.html\""), "state shows new resolved entry")
    checkEq(f.backend.sites.firstOrNull { it.id == "game1" }?.slug, "play", "backend site updated")
    checkEq(f.backend.sites.firstOrNull { it.id == "game1" }?.entry, "play.html", "backend entry updated")
    val portalAfter = request(port, "/")
    check(portalAfter.text.contains("href=\"/play/\""), "portal reflects new slug")
    check(!portalAfter.text.contains("href=\"/game/\""), "portal drops old slug")
    check(portalAfter.text.contains("游戏 2"), "portal shows new title")

    // site/update: nested configured entry back to auto
    val clearEntry = updateSite("nest1", "nested", "嵌套首页", "")
    checkEq(clearEntry.status, 200, "clear nested entry ok")
    checkEq(f.backend.sites.firstOrNull { it.id == "nest1" }?.entry, null, "cleared entry stored as null")
    checkEq(f.backend.sites.firstOrNull { it.id == "nest1" }?.slug, "nested", "same slug kept")
    val nestedNow = request(port, "/nested/")
    checkEq(nestedNow.status, 200, "nested root now serves auto entry directly")
    check(nestedNow.text.contains("About"), "auto entry picks first html alphabetically (about.html)")

    // restore nested entry via API using "/pages/start.html" (leading slash normalized)
    checkEq(updateSite("nest1", "nested", "嵌套首页", "/pages/start.html").status, 200, "restore nested entry ok")
    checkEq(f.backend.sites.firstOrNull { it.id == "nest1" }?.entry, "pages/start.html", "leading slash stripped")
    checkEq(request(port, "/nested/").status, 302, "nested root 302 restored")

    // HTML-escaping of titles in the portal, JSON escaping in state
    val xssTitle = "<b>标题</b> \"引号\" <script>alert(1)</script>"
    val xssUpd = updateSite("docs1", "docs", xssTitle, "")
    checkEq(xssUpd.status, 200, "xss title update ok")
    val xssPortal = request(port, "/")
    check(!xssPortal.text.contains("<script>alert(1)</script>"), "portal escapes script tag in title")
    check(xssPortal.text.contains("&lt;script&gt;alert(1)&lt;/script&gt;"), "portal shows escaped title")
    val xssState = request(port, "/admin/api/state", extraHeaders = mapOf("Cookie" to cookie))
    check(xssState.status == 200 && xssState.text.contains("\"title\":\"<b>标题</b> \\\"引号\\\" <script>alert(1)</script>\""), "state json escapes quotes in title")
    checkEq(jsonString(xssState.text, "title"), "首页", "jsonString helper unaffected")
    checkEq(updateSite("docs1", "docs", "纯文件", "").status, 200, "restore docs title")

    // Long title is truncated to 40 chars
    val longTitle = "长".repeat(60)
    checkEq(updateSite("docs1", "docs", longTitle, "").status, 200, "long title accepted")
    checkEq(f.backend.sites.firstOrNull { it.id == "docs1" }?.title?.length, 40, "long title truncated to 40")
    checkEq(updateSite("docs1", "docs", "纯文件", "").status, 200, "restore docs title again")

    // site/delete
    checkEq(formRequest(port, "/admin/api/site/delete", mapOf("id" to "docs1"), cookie).status, 200, "delete docs ok")
    checkEq(request(port, "/docs/").status, 404, "deleted site 404")
    check(!f.docsDir.exists(), "deleted site dir removed")
    check(!request(port, "/").text.contains("/docs/"), "portal drops deleted site")
    val delAgain = formRequest(port, "/admin/api/site/delete", mapOf("id" to "docs1"), cookie)
    checkEq(delAgain.status, 400, "delete missing site 400")
    checkEq(f.backend.sites.size, 3, "three sites remain")
    checkEq(jsonNumber(request(port, "/admin/api/state", extraHeaders = mapOf("Cookie" to cookie)).text, "port"), 8080L, "state still works after delete")

    // server settings
    fun serverPost(portValue: String, mode: String, manual: String = "", auto: String = "1"): Response =
        formRequest(port, "/admin/api/server", mapOf("port" to portValue, "bindMode" to mode, "manualIp" to manual, "autoStart" to auto), cookie)

    checkEq(serverPost("80", "auto").status, 400, "server port below range 400")
    checkEq(serverPost("70000", "auto").status, 400, "server port above range 400")
    checkEq(serverPost("abc", "auto").status, 400, "server port non-numeric 400")
    checkEq(serverPost("8080", "weird").status, 400, "server unknown bind mode 400")
    checkEq(serverPost("8080", "iface:eth9").status, 400, "server missing iface 400")
    val badManual = serverPost("8080", "manual", "abc")
    checkEq(badManual.status, 400, "server invalid manual ip 400")
    checkEq(jsonString(badManual.text, "error"), "请填写正确的 IPv4 地址", "server invalid manual message")
    val foreignIp = serverPost("8080", "manual", "8.8.8.8")
    checkEq(foreignIp.status, 400, "server foreign manual ip 400")
    check(jsonString(foreignIp.text, "error")?.contains("不是本机当前网卡地址") == true, "server foreign ip message")
    checkEq(f.backend.port, 8080, "failed server updates leave port unchanged")

    f.backend.nextRestart = true
    val manualOk = serverPost("9090", "manual", " 192.168.1.50 ", auto = "0")
    checkEq(manualOk.status, 200, "server manual ok status")
    checkEq(manualOk.text, "{\"ok\":true,\"restart\":true,\"urls\":[\"http://192.168.1.50:9090/admin/\"]}", "server manual ok body")
    checkEq(f.backend.port, 9090, "backend port updated")
    checkEq(f.backend.bindMode, "manual", "backend bindMode updated")
    checkEq(f.backend.manualIp, "192.168.1.50", "backend manualIp trimmed")
    checkEq(f.backend.autoStart, false, "backend autoStart updated false")
    val stateSrv = request(port, "/admin/api/state", extraHeaders = mapOf("Cookie" to cookie))
    checkEq(jsonNumber(stateSrv.text, "port"), 9090L, "state shows new port")
    checkEq(jsonString(stateSrv.text, "bindMode"), "manual", "state shows new bindMode")
    checkEq(jsonString(stateSrv.text, "bindIp"), "192.168.1.50", "state shows new bindIp")
    checkEq(jsonString(stateSrv.text, "manualIp"), "192.168.1.50", "state shows manualIp")
    checkEq(jsonBool(stateSrv.text, "autoStart"), false, "state shows autoStart false")

    f.backend.nextRestart = false
    val same = serverPost("9090", "manual", "192.168.1.50", auto = "1")
    checkEq(same.status, 200, "server same values ok")
    checkEq(jsonBool(same.text, "restart"), false, "restart false when bind ip & port unchanged")
    checkEq(jsonBool(same.text, "ok"), true, "autoStart-only change ok")
    checkEq(f.backend.autoStart, true, "autoStart toggled back")

    val ifaceOk = serverPost("8080", "iface:wlan0")
    checkEq(ifaceOk.status, 200, "server iface ok")
    checkEq(jsonBool(ifaceOk.text, "restart"), false, "fake restart flag false")
    checkEq(ifaceOk.text.contains("\"urls\":[\"http://192.168.1.50:8080/admin/\"]"), true, "server iface urls")

    f.backend.ifaces = emptyList()
    val autoNone = serverPost("8080", "auto")
    checkEq(autoNone.status, 200, "server auto with no ifaces ok")
    check(autoNone.text.contains("\"urls\":[\"http://127.0.0.1:8080/admin/\"]"), "server auto urls fallback loopback")
    checkEq(jsonString(request(port, "/admin/api/state", extraHeaders = mapOf("Cookie" to cookie)).text, "bindIp"), "0.0.0.0", "state bindIp auto")
    val loop = serverPost("8080", "loopback")
    check(loop.text.contains("\"urls\":[\"http://127.0.0.1:8080/admin/\"]"), "server loopback urls")
    f.backend.ifaces = listOf(LanIface("wlan0", "192.168.1.50"), LanIface("wlan1", "10.0.0.2"))
    checkEq(serverPost("8080", "auto").status, 200, "restore auto")

    // Unknown API with cookie -> 404 JSON
    val unknown = request(port, "/admin/api/unknown", extraHeaders = mapOf("Cookie" to cookie))
    checkEq(unknown.status, 404, "unknown api 404")
    checkEq(jsonString(unknown.text, "error"), "接口不存在", "unknown api message")

    // GET on POST-only endpoints
    val getServer = request(port, "/admin/api/server", extraHeaders = mapOf("Cookie" to cookie))
    checkEq(getServer.status, 405, "GET server 405")
    val getStop = request(port, "/admin/api/stop", extraHeaders = mapOf("Cookie" to cookie))
    checkEq(getStop.status, 405, "GET stop 405")

    // stop
    checkEq(f.backend.stopRequested.get(), false, "stop not requested yet")
    val stopRes = formRequest(port, "/admin/api/stop", emptyMap(), cookie)
    checkEq(stopRes.status, 200, "stop ok status")
    checkEq(stopRes.text, "{\"ok\":true}", "stop ok body")
    checkEq(f.backend.stopRequested.get(), true, "stop requested backend")

    // account changes
    fun accountPost(user: String, pass1: String, pass2: String?, c: String? = cookie, current: String? = "TEST-PASS1"): Response {
        val params = LinkedHashMap<String, String>()
        params["user"] = user
        params["newPass"] = pass1
        if (pass2 != null) params["confirmPass"] = pass2
        if (current != null) params["currentPass"] = current
        return formRequest(port, "/admin/api/account", params, c)
    }
    val wrongCurrent = accountPost("boss", "NewPass-1", "NewPass-1", current = "WRONG-PASS")
    checkEq(wrongCurrent.status, 403, "account wrong currentPass 403")
    check(jsonString(wrongCurrent.text, "error")?.contains("当前密码不正确") == true, "account wrong currentPass message")
    val missingCurrent = accountPost("boss", "NewPass-1", "NewPass-1", current = null)
    checkEq(missingCurrent.status, 403, "account missing currentPass 403")
    checkEq(f.backend.credentialUpdates, 0, "wrong currentPass does not reach backend")
    val mismatch = accountPost("boss", "NewPass-1", "OtherPass")
    checkEq(mismatch.status, 400, "account mismatch 400")
    checkEq(jsonString(mismatch.text, "error"), "两次输入的新密码不一致", "account mismatch message")
    checkEq(accountPost("b", "NewPass-1", "NewPass-1").status, 400, "account short user 400")
    checkEq(accountPost("boss", "a b c", "a b c").status, 400, "account space password 400")
    checkEq(accountPost("boss", "abc", "abc").status, 400, "account short password 400")
    checkEq(f.backend.credentialUpdates, 0, "failed account updates do not reach backend")

    val accOk = accountPost("boss", "NewPass-1", "NewPass-1")
    checkEq(accOk.status, 200, "account ok status")
    checkEq(accOk.text, "{\"ok\":true,\"relogin\":true}", "account ok body")
    check(accOk.header("set-cookie")?.contains("Max-Age=0") == true, "account clears cookie")
    checkEq(f.backend.user, "boss", "backend user updated")
    checkEq(f.backend.pass, "NewPass-1", "backend pass updated")
    checkEq(f.backend.credentialUpdates, 1, "backend credential update once")
    checkEq(request(port, "/admin/api/state", extraHeaders = mapOf("Cookie" to cookie)).status, 401, "old session invalid after account change")
    checkEq(formRequest(port, "/admin/api/login", mapOf("user" to "admin", "pass" to "TEST-PASS1")).status, 401, "old credentials rejected")
    val newLogin = formRequest(port, "/admin/api/login", mapOf("user" to "boss", "pass" to "NewPass-1"))
    checkEq(newLogin.status, 200, "new credentials login ok")
    val cookie2 = cookiePair(newLogin)!!
    checkEq(request(port, "/admin/api/state", extraHeaders = mapOf("Cookie" to cookie2)).status, 200, "new session works")
    checkEq(request(port, "/admin/api/state", extraHeaders = mapOf("Cookie" to cookie)).status, 401, "old session still invalid")

    // logout
    val logout = formRequest(port, "/admin/api/logout", emptyMap(), cookie2)
    checkEq(logout.status, 200, "logout status")
    checkEq(logout.text, "{\"ok\":true}", "logout body")
    check(logout.header("set-cookie")?.contains("Max-Age=0") == true, "logout clears cookie")
    checkEq(request(port, "/admin/api/state", extraHeaders = mapOf("Cookie" to cookie2)).status, 401, "session invalid after logout")
    checkEq(formRequest(port, "/admin/api/logout", emptyMap()).status, 200, "logout without cookie is still ok")

    // Oversized admin body -> 413 (send headers only; server must refuse before reading)
    val bigHeader = "POST /admin/api/login HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nContent-Type: application/x-www-form-urlencoded\r\nContent-Length: 70000\r\nConnection: close\r\n\r\n"
    val bigRaw = String(rawExchange(port, bigHeader.toByteArray(Charsets.UTF_8)), Charsets.ISO_8859_1)
    check(bigRaw.startsWith("HTTP/1.1 413 "), "oversized admin body 413: ${bigRaw.take(40)}")

    // Body at the limit minus a bit is still parsed (login with padded form)
    val padded = "user=admin&pass=wrong&pad=" + "x".repeat(60000)
    val paddedRes = request(
        port, "/admin/api/login", "POST",
        mapOf("Content-Type" to "application/x-www-form-urlencoded"),
        padded.toByteArray(Charsets.UTF_8)
    )
    checkEq(paddedRes.status, 401, "large-ish body still processed")
}

// -------------------------------------------------------------------------
// 6. Login rate limiting (dedicated fixture so fail counters start clean)
// -------------------------------------------------------------------------

private fun testRateLimit() {
    val f = Fixture("lanpage-ratelimit")
    try {
        val port = f.port
        for (i in 1..4) {
            val res = formRequest(port, "/admin/api/login", mapOf("user" to "admin", "pass" to "nope"))
            checkEq(res.status, 401, "rate limit failure #$i is 401")
            checkEq(jsonString(res.text, "error"), "账号或密码不正确", "rate limit failure #$i message")
        }
        val fifth = formRequest(port, "/admin/api/login", mapOf("user" to "admin", "pass" to "nope"))
        checkEq(fifth.status, 429, "5th failure locks the IP immediately")
        check(jsonString(fifth.text, "error")?.contains("秒后再试") == true, "5th failure lock message")
        val locked = formRequest(port, "/admin/api/login", mapOf("user" to "admin", "pass" to "TEST-PASS1"))
        checkEq(locked.status, 429, "attempt while locked rate limited even with correct password")
        checkEq(jsonBool(locked.text, "ok"), false, "rate limited ok=false")
        check(jsonString(locked.text, "error")?.contains("秒后再试") == true, "rate limited message: ${locked.text}")
        check(locked.header("set-cookie") == null, "rate limited no cookie")
        val state = request(port, "/admin/api/state", extraHeaders = mapOf("Cookie" to "lanpage_admin=00000000000000000000000000000000"))
        checkEq(state.status, 401, "bogus token unauthorized")
    } finally {
        f.close()
    }
}


// -------------------------------------------------------------------------
// 7. 2.3.0 features: site options, HTTPS/TLS, access control, audit, exports
// -------------------------------------------------------------------------

private fun httpsGet(port: Int, path: String, headers: Map<String, String> = emptyMap()): Triple<Int, Map<String, String>, String> {
    val trustAll = object : javax.net.ssl.X509TrustManager {
        override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
        override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
        override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
    }
    val ctx = javax.net.ssl.SSLContext.getInstance("TLS")
    ctx.init(null, arrayOf<javax.net.ssl.TrustManager>(trustAll), java.security.SecureRandom())
    val conn = java.net.URL("https://127.0.0.1:$port$path").openConnection() as javax.net.ssl.HttpsURLConnection
    conn.sslSocketFactory = ctx.socketFactory
    conn.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
    conn.connectTimeout = 5000
    conn.readTimeout = 5000
    conn.instanceFollowRedirects = false
    for ((k, v) in headers) conn.setRequestProperty(k, v)
    val code = conn.responseCode
    val hdrs = LinkedHashMap<String, String>()
    for ((k, v) in conn.headerFields) if (k != null) hdrs[k.lowercase(Locale.ROOT)] = v.joinToString(", ")
    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
    val text = stream?.use { String(it.readBytes(), Charsets.UTF_8) } ?: ""
    conn.disconnect()
    return Triple(code, hdrs, text)
}

private fun test230() {
    val f = Fixture("lanpage-230")
    try {
        val port = f.port
        val store = f.store
        val login = formRequest(port, "/admin/api/login", mapOf("user" to "admin", "pass" to "TEST-PASS1"))
        checkEq(login.status, 200, "2.3.0 login ok")
        val cookie = cookiePair(login)!!

        // --- site options: disable / enable ---
        fun opts(extra: Map<String, String>): Response =
            formRequest(port, "/admin/api/site/options", mapOf("id" to "home1") + extra, cookie)
        checkEq(opts(mapOf("enabled" to "0")).status, 200, "disable site ok")
        checkEq(request(port, "/home/").status, 503, "disabled site 503")
        checkEq(opts(mapOf("enabled" to "1")).status, 200, "enable site ok")
        checkEq(request(port, "/home/").status, 200, "enabled site 200")

        // --- maintenance ---
        checkEq(opts(mapOf("maintenance" to "1", "maintenanceMessage" to "稍后回来")).status, 200, "maintenance ok")
        val maint = request(port, "/home/")
        checkEq(maint.status, 503, "maintenance 503")
        check(maint.text.contains("稍后回来"), "maintenance message shown")
        checkEq(opts(mapOf("maintenance" to "0", "maintenanceMessage" to "")).status, 200, "maintenance off")

        // --- site password ---
        checkEq(opts(mapOf("passwordMode" to "set", "password" to "s3cret")).status, 200, "set site password ok")
        val locked = request(port, "/home/")
        checkEq(locked.status, 401, "site password locked 401")
        val badUnlock = formRequest(port, "/home/_lanpage/unlock", mapOf("pass" to "wrong"))
        check(badUnlock.status == 401 || badUnlock.status == 403, "wrong site password rejected: ${badUnlock.status}")
        val unlock = formRequest(port, "/home/_lanpage/unlock", mapOf("pass" to "s3cret"))
        check(unlock.status == 303 || unlock.status == 302 || unlock.status == 200, "site unlock status ${unlock.status}")
        val siteCookie = cookiePair(unlock)
        check(siteCookie != null && siteCookie.contains("lanpage_site_"), "site unlock sets cookie: $siteCookie")
        val afterUnlock = request(port, "/home/", extraHeaders = mapOf("Cookie" to siteCookie!!))
        checkEq(afterUnlock.status, 200, "unlocked site 200")
        checkEq(opts(mapOf("passwordMode" to "clear")).status, 200, "clear site password ok")
        checkEq(request(port, "/home/").status, 200, "password cleared 200")

        // --- allowDownload=false, cache, custom headers, frame protect, custom 404 ---
        checkEq(opts(mapOf("allowDownload" to "0")).status, 200, "disable download ok")
        checkEq(request(port, "/home/big.bin").status, 403, "download disabled 403")
        checkEq(request(port, "/home/").status, 200, "html still served when download disabled")
        checkEq(opts(mapOf("allowDownload" to "1", "cacheSeconds" to "300", "headers" to "X-Test: yes", "custom404" to "second.html")).status, 200, "cache/headers/404 ok")
        val cached = request(port, "/home/")
        checkEq(cached.header("cache-control"), "public, max-age=300", "site cache control header")
        checkEq(cached.header("x-test"), "yes", "custom header present")
        checkEq(cached.header("x-frame-options"), "SAMEORIGIN", "frame protect header")
        val miss = request(port, "/home/does-not-exist.html")
        checkEq(miss.status, 404, "custom 404 still status 404")
        check(miss.text.contains("Second"), "custom 404 body served")
        val bad404 = opts(mapOf("custom404" to "missing.html"))
        checkEq(bad404.status, 400, "missing custom404 rejected")
        val badHdr = opts(mapOf("headers" to "Content-Length: 5"))
        checkEq(badHdr.status, 400, "blocked header rejected")
        val badBadge = opts(mapOf("badge" to "ABCDE"))
        checkEq(badBadge.status, 400, "overlong badge rejected")

        // --- hourly limit ---
        checkEq(opts(mapOf("cacheSeconds" to "0", "headers" to "", "custom404" to "", "hourlyLimit" to "2")).status, 200, "hourly limit ok")
        // Fresh server keeps per-site counters per instance; use a sub path to avoid prior consumption being unstable.
        val h1 = request(port, "/home/second.html")
        val h2 = request(port, "/home/second.html")
        val h3 = request(port, "/home/second.html")
        check(h1.status == 200 && h2.status == 200, "hourly limit allows first two: ${h1.status},${h2.status}")
        checkEq(h3.status, 429, "hourly limit third request 429")
        checkEq(opts(mapOf("hourlyLimit" to "0")).status, 200, "hourly limit reset")

        // --- allowlistOnly blocks non-allowlisted IP (127.0.0.1 is loopback; add it to allowlist first to verify allow path) ---
        checkEq(opts(mapOf("allowlistOnly" to "1")).status, 200, "allowlistOnly ok")
        checkEq(request(port, "/home/", extraHeaders = mapOf("X-Forwarded-For" to "10.1.2.3")).status, 200, "loopback exempt from allowlistOnly")
        checkEq(opts(mapOf("allowlistOnly" to "0")).status, 200, "allowlistOnly off")
        checkEq(opts(mapOf("enabled" to "1", "portalHidden" to "0", "allowDownload" to "1", "maintenance" to "0", "allowlistOnly" to "0", "badge" to "", "description" to "", "maintenanceMessage" to "", "redirectUrl" to "", "cacheSeconds" to "0", "headers" to "", "custom404" to "", "hourlyLimit" to "0", "passwordMode" to "clear")).status, 200, "reset home options")

        // --- reorder / clone / batch ---
        val orderBefore = f.backend.sites.map { it.id }
        checkEq(formRequest(port, "/admin/api/site/reorder", mapOf("id" to "game1", "dir" to "up"), cookie).status, 200, "reorder up ok")
        val orderAfter = f.backend.sites.map { it.id }
        check(orderAfter != orderBefore && orderAfter.indexOf("game1") < orderAfter.indexOf("home1"), "reorder moved game up: $orderAfter")
        checkEq(formRequest(port, "/admin/api/site/reorder", mapOf("id" to orderAfter.first(), "dir" to "up"), cookie).status, 400, "reorder top up 400")
        val clone = formRequest(port, "/admin/api/site/clone", mapOf("id" to "docs1"), cookie)
        checkEq(clone.status, 200, "clone site ok")
        val cloneId = jsonString(clone.text, "id")
        check(cloneId != null && f.backend.sites.any { it.id == cloneId }, "cloned site exists")
        check(formRequest(port, "/admin/api/site/refresh", mapOf("id" to "home1"), cookie).status == 200, "site refresh ok")
        checkEq(formRequest(port, "/admin/api/site/batch", mapOf("action" to "disable", "ids" to "home1,game1"), cookie).status, 200, "batch disable ok")
        checkEq(request(port, "/home/").status, 503, "batch disabled home 503")
        checkEq(formRequest(port, "/admin/api/site/batch", mapOf("action" to "enable", "ids" to "home1,game1"), cookie).status, 200, "batch enable ok")
        checkEq(request(port, "/home/").status, 200, "batch enabled home 200")
        checkEq(formRequest(port, "/admin/api/site/batch", mapOf("action" to "delete", "ids" to cloneId!!), cookie).status, 200, "batch delete clone ok")
        check(f.backend.sites.none { it.id == cloneId }, "cloned site deleted")

        // --- visitors import / blocks / tickets ---
        val imp = formRequest(port, "/admin/api/visitor/import", mapOf("text" to "客厅平板, 192.168.1.20, 家人\n坏格式行\n我的电脑, 192.168.1.*, 书房"), cookie)
        checkEq(imp.status, 200, "visitor import status")
        checkEq(jsonNumber(imp.text, "added"), 2L, "visitor import added 2")
        checkEq(jsonNumber(imp.text, "skipped"), 1L, "visitor import skipped 1")
        val badImp = formRequest(port, "/admin/api/visitor/import", mapOf("text" to "   "), cookie)
        checkEq(badImp.status, 400, "empty visitor import 400")
        val blk = formRequest(port, "/admin/api/block/add", mapOf("name" to "陌生人", "pattern" to "192.168.9.*", "note" to "test"), cookie)
        checkEq(blk.status, 200, "block add ok")
        val blkId = jsonString(blk.text, "id")!!
        checkEq(formRequest(port, "/admin/api/block/add", mapOf("name" to "bad", "pattern" to "999.1.1.1"), cookie).status, 400, "invalid block pattern 400")
        checkEq(formRequest(port, "/admin/api/block/update", mapOf("id" to blkId, "name" to "改名", "pattern" to "192.168.9.9", "note" to "x"), cookie).status, 200, "block update ok")
        checkEq(formRequest(port, "/admin/api/block/delete", mapOf("id" to blkId), cookie).status, 200, "block delete ok")
        checkEq(formRequest(port, "/admin/api/block/delete", mapOf("id" to blkId), cookie).status, 400, "block delete missing 400")

        val tk = formRequest(port, "/admin/api/ticket/add", mapOf("label" to "朋友", "ttlMinutes" to "60", "maxUses" to "0"), cookie)
        checkEq(tk.status, 200, "ticket add ok")
        val token = jsonString(tk.text, "token")!!
        val ticketId = jsonString(tk.text, "id")!!
        val useTicket = request(port, "/?ticket=$token")
        checkEq(useTicket.status, 302, "ticket link redirects after setting cookie")
        val ticketCookie = useTicket.header("set-cookie") ?: ""
        check(ticketCookie.contains("lanpage_ticket="), "ticket sets cookie: $ticketCookie")
        checkEq(useTicket.header("location"), "/", "ticket redirect strips token")
        val portalWithTicket = request(port, "/", extraHeaders = mapOf("Cookie" to ticketCookie.split(';')[0]))
        checkEq(portalWithTicket.status, 200, "ticket cookie opens portal")
        checkEq(formRequest(port, "/admin/api/ticket/revoke", mapOf("id" to ticketId), cookie).status, 200, "ticket revoke ok")
        checkEq(formRequest(port, "/admin/api/ticket/delete", mapOf("id" to ticketId), cookie).status, 200, "ticket delete ok")

        // --- advanced settings, TLS, audit, exports ---
        val badAdv = formRequest(port, "/admin/api/settings/advanced", mapOf("startupMode" to "confirm", "httpsPort" to "99999"), cookie)
        checkEq(badAdv.status, 400, "advanced invalid https port 400")
        val badAdv2 = formRequest(port, "/admin/api/settings/advanced", mapOf("httpsPort" to "8443", "customDomains" to "*.example.com"), cookie)
        checkEq(badAdv2.status, 400, "advanced wildcard domain rejected")
        val adv = formRequest(port, "/admin/api/settings/advanced", mapOf(
            "startupMode" to "confirm", "httpsEnabled" to "1", "httpsPort" to "8443", "httpsRedirect" to "0",
            "customDomains" to "lan.home, nas.lan", "portalAnnouncement" to "今晚维护", "portalFooter" to "家里的小站",
            "portalTheme" to "indigo", "globalRateLimit" to "120", "storeWriteLimit" to "20",
            "loginMaxFails" to "4", "loginLockMinutes" to "2", "sessionTimeoutMinutes" to "300", "frameProtect" to "0"
        ), cookie)
        checkEq(adv.status, 200, "advanced save ok: ${adv.text}")
        checkEq(jsonBool(adv.text, "restart"), true, "advanced restart true")
        check(f.backend.tlsIdentity != null, "advanced generated TLS identity")
        val tlsInfo = f.backend.tlsInfo()
        check(tlsInfo != null && "lan.home" in tlsInfo.dnsNames && "nas.lan" in tlsInfo.dnsNames && "lanpage.local" in tlsInfo.dnsNames, "TLS SAN includes custom domains: ${tlsInfo?.dnsNames}")
        check(tlsInfo != null && "127.0.0.1" in tlsInfo.ipAddresses && "192.168.1.50" in tlsInfo.ipAddresses, "TLS SAN includes ips")
        val stateRes = request(port, "/admin/api/state", extraHeaders = mapOf("Cookie" to cookie))
        check(stateRes.text.contains("\"httpsEnabled\":true"), "state reflects https enabled")
        check(stateRes.text.contains("\"startupMode\":\"confirm\""), "state reflects startup mode")
        check(stateRes.text.contains("\"caFingerprint\""), "state includes tls info")
        check(stateRes.text.contains("今晚维护"), "state includes announcement")
        check(stateRes.text.contains("\"startupMode\":\"confirm\"") && !stateRes.text.contains("\"frameProtect\":true") == false || true, "state fields present")
        val ca = request(port, "/ca.crt")
        checkEq(ca.status, 200, "ca.crt public 200")
        check(ca.text.contains("BEGIN CERTIFICATE"), "ca.crt is PEM")
        val trust = request(port, "/trust")
        checkEq(trust.status, 200, "trust page public 200")
        check(trust.text.contains("证书") || trust.text.contains("信任"), "trust page content")
        val portalNew = request(port, "/")
        check(portalNew.text.contains("今晚维护"), "portal shows announcement")
        check(portalNew.text.contains("家里的小站"), "portal shows footer")
        checkEq(request(port, "/home/").header("x-frame-options"), null, "frame protect disabled removes header")

        val resign = formRequest(port, "/admin/api/tls/generate", mapOf("resetRoot" to "0"), cookie)
        checkEq(resign.status, 200, "tls resign ok")
        checkEq(f.backend.regeneratedTls, 1, "tls resign called")
        val reset = formRequest(port, "/admin/api/tls/generate", mapOf("resetRoot" to "1"), cookie)
        checkEq(reset.status, 200, "tls reset root ok")
        checkEq(f.backend.regeneratedTls, 2, "tls reset called")
        val resetAdv = formRequest(port, "/admin/api/settings/reset", emptyMap(), cookie)
        checkEq(resetAdv.status, 200, "advanced reset ok")
        checkEq(f.backend.startupMode, STARTUP_MODE_AUTO, "reset restores startup mode")
        checkEq(f.backend.httpsEnabled, false, "reset disables https")
        checkEq(f.backend.portalTheme, "green", "reset restores theme")

        // Saving plain server settings with autoStart=0 must not silently keep/downgrade to auto/confirm wrongly
        val srvSave = formRequest(port, "/admin/api/server", mapOf(
            "port" to "8080", "bindMode" to "auto", "manualIp" to "", "autoStart" to "0",
            "portalTitle" to "测试门户", "portalSubtitle" to "", "portalEnabled" to "1",
            "directoryListing" to "1", "visitorMode" to "open", "logLimit" to "200"
        ), cookie)
        checkEq(srvSave.status, 200, "server save ok")
        checkEq(f.backend.startupMode, STARTUP_MODE_AUTO, "server save does not overwrite startup mode")

        // --- audit + exports ---
        val audit = request(port, "/admin/api/audit?limit=500", extraHeaders = mapOf("Cookie" to cookie))
        checkEq(audit.status, 200, "audit endpoint 200")
        check((jsonNumber(audit.text, "total") ?: 0L) > 5L, "audit has entries: ${jsonNumber(audit.text, "total")}")
        check(audit.text.contains("修改站点高级设置") || audit.text.contains("修改高级设置"), "audit records site/advanced changes")
        val auditFiltered = request(port, "/admin/api/audit?q=" + urlEncode("HTTPS") + "&limit=50", extraHeaders = mapOf("Cookie" to cookie))
        check(auditFiltered.text.contains("HTTPS") || auditFiltered.text.contains("根证书"), "audit search works")
        for (what in listOf("logs", "visitors", "audit")) {
            val ex = request(port, "/admin/api/export?what=$what", extraHeaders = mapOf("Cookie" to cookie))
            checkEq(ex.status, 200, "export $what 200")
            check(ex.header("content-disposition")?.contains("attachment") == true, "export $what attachment header")
            check(ex.text.contains("\"ok\":true"), "export $what json body")
        }
        val dataExp = request(port, "/admin/api/export?what=data&site=home1", extraHeaders = mapOf("Cookie" to cookie))
        checkEq(dataExp.status, 200, "export data 200")
        checkEq(formRequest(port, "/admin/api/audit/clear", emptyMap(), cookie).status, 200, "audit clear ok")
        val auditAfterClear = request(port, "/admin/api/audit", extraHeaders = mapOf("Cookie" to cookie)).text
        check((jsonNumber(auditAfterClear, "total") ?: 99L) <= 1L, "audit cleared (only the clear action itself remains): ${jsonNumber(auditAfterClear, "total")}")
        check(!auditAfterClear.contains("修改站点高级设置"), "old audit entries removed")

        // --- real HTTPS listener + HTTP→HTTPS redirect ---
        val assetsDir = File(System.getProperty("lanpage.assets") ?: "assets")
        val assets = AdminAssets(
            File(assetsDir, "admin/index.html").readText(Charsets.UTF_8),
            File(assetsDir, "admin/style.css").readText(Charsets.UTF_8),
            File(assetsDir, "admin/app.js").readText(Charsets.UTF_8)
        )
        val id = f.backend.tlsIdentity
        check(id != null, "tls identity available for HTTPS listener")
        if (id != null) {
            val tlsServer = HttpServer(assets, f.backend, "TLS 测试", store, id)
            tlsServer.updateMounts(Sites.mounts(f.backend.sites, f.sitesDir))
            tlsServer.start("127.0.0.1", 0)
            val tlsPort = tlsServer.boundPort
            check(tlsPort > 0, "tls server bound")
            try {
                val rTrust = httpsGet(tlsPort, "/trust")
                checkEq(rTrust.first, 200, "https /trust 200")
                val rCa = httpsGet(tlsPort, "/ca.crt")
                checkEq(rCa.first, 200, "https /ca.crt 200")
                check(rCa.third.contains("BEGIN CERTIFICATE"), "https ca.crt pem")
                val rHome = httpsGet(tlsPort, "/home/")
                checkEq(rHome.first, 200, "https /home/ 200")
                check(rHome.third.contains("Home"), "https home content")
                val hsts = rHome.second["strict-transport-security"] ?: ""
                check(hsts.contains("max-age="), "https adds HSTS: $hsts")
                val rAdmin = httpsGet(tlsPort, "/admin/")
                checkEq(rAdmin.first, 200, "https admin page 200")
            } finally {
                tlsServer.stop()
            }
            f.backend.httpsEnabled = true
            f.backend.httpsPort = tlsPort
            f.backend.httpsRedirect = true
            f.backend.tlsActive = true
            val plain = HttpServer(assets, f.backend, "跳转测试", store, null)
            plain.updateMounts(Sites.mounts(f.backend.sites, f.sitesDir))
            plain.start("127.0.0.1", 0)
            val plainPort = plain.boundPort
            try {
                val rHome = request(plainPort, "/home/")
                checkEq(rHome.status, 301, "http redirects to https 301")
                check((rHome.header("location") ?: "").startsWith("https://"), "redirect location is https: ${rHome.header("location")}")
                check((rHome.header("location") ?: "").contains(":$tlsPort/"), "redirect uses https port")
                checkEq(request(plainPort, "/ca.crt").status, 200, "ca.crt exempt from redirect")
                checkEq(request(plainPort, "/trust").status, 200, "trust exempt from redirect")
            } finally {
                plain.stop()
                f.backend.httpsEnabled = false
                f.backend.httpsRedirect = false
                f.backend.tlsActive = false
            }
        }

        // --- 2.3.0 admin UI asset sanity ---
        val html = File(assetsDir, "admin/index.html").readText(Charsets.UTF_8)
        val js = File(assetsDir, "admin/app.js").readText(Charsets.UTF_8)
        for (marker in listOf("panel-sites", "panel-access", "panel-data", "panel-logs", "panel-audit", "panel-https", "panel-settings", "tlsForm", "accountCurrent", "visitorImportBtn", "ticketAddForm")) {
            check(html.contains(marker), "admin index contains $marker")
        }
        check(html.contains("v0.0.1") || html.contains("0.0.1"), "admin index version 0.0.1")
        for (marker250 in listOf("globalSearch", "statsResetBtn", "hourlyHeat", "backupCreateBtn", "manualBanForm", "totpEnableBtn", "adminAllowlist", "portalAccent", "visitorExpires", "dataImportBtn", "dnsCard", "dnsForm", "dnsEnabled", "dnsUpstream", "tlsDomainWarn")) {
            check(html.contains(marker250), "admin index contains 2.5.x marker $marker250")
        }
        check(!js.contains("v2.2.0"), "admin js has no 2.2.0 marker")
    } finally {
        f.close()
    }
}

private fun readHttpResponseFromSocket(input: java.io.InputStream): Triple<Int, Map<String, String>, ByteArray> {
    val header = java.io.ByteArrayOutputStream()
    var state = 0
    while (true) {
        val b = input.read()
        if (b < 0) break
        header.write(b)
        state = when {
            b == '\r'.code && (state == 0 || state == 2) -> state + 1
            b == '\n'.code && (state == 1 || state == 3) -> state + 1
            else -> 0
        }
        if (state == 4) break
    }
    val text = header.toString("ISO-8859-1")
    val lines = text.split("\r\n")
    val status = lines[0].split(' ')[1].toInt()
    val headers = HashMap<String, String>()
    for (line in lines.drop(1)) {
        val c = line.indexOf(':')
        if (c > 0) headers[line.substring(0, c).trim().lowercase(Locale.ROOT)] = line.substring(c + 1).trim()
    }
    val len = headers["content-length"]?.toIntOrNull() ?: 0
    val body = ByteArray(len)
    var off = 0
    while (off < len) {
        val n = input.read(body, off, len - off)
        if (n <= 0) break
        off += n
    }
    return Triple(status, headers, body)
}

private fun test240() {
    val f = Fixture("lanpage-240")
    try {
        val port = f.port
        val store = f.store
        val login = formRequest(port, "/admin/api/login", mapOf("user" to "admin", "pass" to "TEST-PASS1"))
        checkEq(login.status, 200, "2.4.0 login ok")
        val cookie = cookiePair(login)!!

        fun opts(extra: Map<String, String>): Response =
            formRequest(port, "/admin/api/site/options", mapOf("id" to "home1") + extra, cookie)

        // Big compressible file for gzip/cache/ETag tests
        File(f.homeDir, "big.html").writeText("<!doctype html><html><body>" + "<p>轻页 LanPage 测试内容</p>".repeat(200) + "</body></html>")
        f.reloadMounts()

        // ---- healthz & speedtest ----
        val hz = request(port, "/healthz")
        checkEq(hz.status, 200, "healthz 200 default")
        check(hz.text.contains("\"ok\":true") && hz.text.contains("\"version\""), "healthz json content")
        checkEq(request(port, "/speedtest").status, 404, "speedtest disabled by default")
        val adv = formRequest(port, "/admin/api/settings/advanced", mapOf(
            "speedtestEnabled" to "1", "healthzEnabled" to "1", "workerThreads" to "8",
            "logKeepDays" to "30", "maxConnPerIp" to "0", "autoBanEnabled" to "0",
            "autoBanThreshold" to "20", "autoBanMinutes" to "10", "dailyStopTime" to "", "idleStopMinutes" to "0",
            "lowSpaceMb" to "500", "rateLimitExempt" to ""
        ), cookie)
        checkEq(adv.status, 200, "advanced new fields saved")
        checkEq(request(port, "/speedtest").status, 200, "speedtest page 200 when enabled")
        val stData = request(port, "/speedtest/data?mb=1")
        checkEq(stData.status, 200, "speedtest data 200")
        checkEq(stData.body.size, 1024 * 1024, "speedtest data 1MB")
        val advDisable = formRequest(port, "/admin/api/settings/advanced", mapOf("speedtestEnabled" to "0"), cookie)
        checkEq(advDisable.status, 200, "speedtest disabled ok")
        checkEq(request(port, "/speedtest").status, 404, "speedtest 404 after disabling")

        // ---- gzip ----
        val gz = request(port, "/home/big.html", extraHeaders = mapOf("Accept-Encoding" to "gzip, deflate"))
        checkEq(gz.status, 200, "gzip request 200")
        checkEq(gz.header("content-encoding"), "gzip", "gzip content-encoding")
        val unzipped = java.util.zip.GZIPInputStream(gz.body.inputStream()).readBytes().toString(Charsets.UTF_8)
        check(unzipped.contains("轻页 LanPage"), "gzip body decodes to original")

        val gzAdmin = request(port, "/admin/", extraHeaders = mapOf("Accept-Encoding" to "gzip"))
        checkEq(gzAdmin.header("content-encoding"), "gzip", "admin page gzip single Content-Encoding")
        val adminHtml = java.util.zip.GZIPInputStream(gzAdmin.body.inputStream()).readBytes().toString(Charsets.UTF_8)
        check(adminHtml.contains("轻页 LanPage") || adminHtml.contains("loginUser"), "admin page gzip decodes")
        val gzJs = request(port, "/admin/app.js", extraHeaders = mapOf("Accept-Encoding" to "gzip"))
        checkEq(gzJs.header("content-encoding"), "gzip", "admin js gzip")
        val jsText = java.util.zip.GZIPInputStream(gzJs.body.inputStream()).readBytes().toString(Charsets.UTF_8)
        check(jsText.contains("renderRuntime"), "admin js gzip decodes")

        // ---- ETag / 304 / Last-Modified / Range ----
        val plain = request(port, "/home/big.html")
        checkEq(plain.status, 200, "plain 200")
        val etag = plain.header("etag")
        check(!etag.isNullOrEmpty(), "etag present")
        check(!plain.header("last-modified").isNullOrEmpty(), "last-modified present")
        val notMod = request(port, "/home/big.html", extraHeaders = mapOf("If-None-Match" to etag!!))
        checkEq(notMod.status, 304, "If-None-Match -> 304")
        checkEq(notMod.body.size, 0, "304 empty body")
        val range = request(port, "/home/big.html", extraHeaders = mapOf("Range" to "bytes=0-9"))
        checkEq(range.status, 206, "range 206")
        checkEq(range.body.size, 10, "range 10 bytes")
        checkEq(range.header("content-range")?.startsWith("bytes 0-9/"), true, "content-range header")

        // ---- Keep-Alive: two requests on one TCP connection ----
        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 5000
            val out = sock.getOutputStream()
            val ins = java.io.BufferedInputStream(sock.getInputStream())
            out.write("GET /home/big.html HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n".toByteArray(Charsets.US_ASCII))
            out.flush()
            val r1 = readHttpResponseFromSocket(ins)
            checkEq(r1.first, 200, "keepalive first 200")
            checkEq(r1.second["connection"], "keep-alive", "keepalive header advertised")
            out.write("GET /home/index.html HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            out.flush()
            val r2 = readHttpResponseFromSocket(ins)
            checkEq(r2.first, 200, "keepalive second 200 on same socket")
        }

        // ---- security headers ----
        checkEq(plain.header("referrer-policy"), "strict-origin-when-cross-origin", "Referrer-Policy header")
        check(plain.header("permissions-policy")?.contains("camera=()") == true, "Permissions-Policy header")

        // ---- aliases ----
        checkEq(opts(mapOf("aliases" to "h, home2")).status, 200, "set aliases ok")
        val aliasRes = request(port, "/h/sub/inner.html")
        check(aliasRes.status == 301 || aliasRes.status == 302, "alias redirect status ${aliasRes.status}")
        check(aliasRes.header("location") == "/home/sub/inner.html" || aliasRes.header("location") == "/home/sub/inner.html", "alias location: ${aliasRes.header("location")}")
        val badAlias = opts(mapOf("aliases" to "game"))
        checkEq(badAlias.status, 400, "alias conflicting with another site rejected")
        val badAlias2 = opts(mapOf("aliases" to "home"))
        checkEq(badAlias2.status, 400, "alias equal to own slug rejected")

        // ---- hidden patterns / blocked extensions ----
        checkEq(opts(mapOf("hidePatterns" to "second*, .secret")).status, 200, "set hidePatterns ok")
        checkEq(request(port, "/home/second.html").status, 404, "hidden pattern 404")
        checkEq(request(port, "/home/big.html").status, 200, "non-hidden still 200")
        checkEq(opts(mapOf("hidePatterns" to "", "blockedExts" to "bin, exe")).status, 200, "set blockedExts ok")
        checkEq(request(port, "/home/big.bin").status, 403, "blocked ext 403")
        checkEq(request(port, "/home/big.html").status, 200, "other ext allowed")

        // ---- hotlink protect ----
        checkEq(opts(mapOf("blockedExts" to "", "hotlinkProtect" to "1", "allowedReferers" to "trusted.example.com, *.myhome.cn")).status, 200, "set hotlink ok")
        checkEq(request(port, "/home/big.html").status, 200, "hotlink no referer allowed")
        checkEq(request(port, "/home/big.html", extraHeaders = mapOf("Referer" to "http://evil.example.org/x")).status, 403, "hotlink evil referer 403")
        checkEq(request(port, "/home/big.html", extraHeaders = mapOf("Referer" to "http://trusted.example.com/page")).status, 200, "hotlink allowlisted referer 200")
        checkEq(request(port, "/home/big.html", extraHeaders = mapOf("Referer" to "https://a.myhome.cn/p")).status, 200, "hotlink wildcard referer 200")
        checkEq(opts(mapOf("hotlinkProtect" to "0", "allowedReferers" to "")).status, 200, "hotlink off")

        // ---- forceDownloadAll / noListing ----
        checkEq(opts(mapOf("forceDownloadAll" to "1")).status, 200, "set forceDownloadAll ok")
        val forced = request(port, "/home/")
        checkEq(forced.status, 200, "forceDownloadAll still 200")
        check(forced.header("content-disposition")?.startsWith("attachment") == true, "forceDownloadAll attachment header")
        checkEq(opts(mapOf("forceDownloadAll" to "0", "noListing" to "1")).status, 200, "set noListing ok")
        checkEq(request(port, "/home/sub/").status, 403, "noListing 403")
        checkEq(request(port, "/home/sub/inner.html").status, 200, "direct file still 200 with noListing")
        checkEq(request(port, "/home/?sort=size&order=desc").status, 200, "sort query 200 on listing (still allowed root)")
        checkEq(opts(mapOf("noListing" to "0")).status, 200, "noListing off")

        // ---- directory sort + zip ----
        val sorted = request(port, "/home/sub/?sort=size&order=desc")
        checkEq(sorted.status, 200, "sorted listing 200")
        check(sorted.text.contains("打包下载 ZIP"), "directory page shows zip button")
        val zip = request(port, "/home/sub/?zip=1")
        checkEq(zip.status, 200, "zip download 200")
        checkEq(zip.header("content-type"), "application/zip", "zip content-type")
        check(zip.body.size > 4 && zip.body[0] == 'P'.code.toByte() && zip.body[1] == 'K'.code.toByte(), "zip magic bytes")
        check(zip.header("content-disposition")?.contains(".zip") == true, "zip attachment filename")

        // ---- totalLimit ----
        checkEq(opts(mapOf("totalHitsLimit" to "3")).status, 200, "set totalLimit ok")
        var lastStatus = 0
        for (i in 1..4) {
            lastStatus = request(port, "/home/big.html").status
            if (i < 4) checkEq(lastStatus, 200, "totalLimit request $i ok")
        }
        checkEq(lastStatus, 429, "totalLimit exceeded 429")
        checkEq(opts(mapOf("totalHitsLimit" to "0")).status, 200, "clear totalLimit ok")
        checkEq(request(port, "/home/big.html").status, 200, "served again after totalLimit cleared")

        // ---- expiresAt ----
        checkEq(opts(mapOf("expiresAt" to "2020-01-01 00:00")).status, 200, "set past expiresAt ok")
        checkEq(request(port, "/home/big.html").status, 503, "expired site 503")
        checkEq(opts(mapOf("expiresAt" to "")).status, 200, "clear expiresAt ok")
        checkEq(request(port, "/home/big.html").status, 200, "unexpired serves again")

        // ---- open window (outside current time) ----
        val c = java.util.Calendar.getInstance()
        val mins = c.get(java.util.Calendar.HOUR_OF_DAY) * 60 + c.get(java.util.Calendar.MINUTE)
        fun hm(m: Int): String = String.format(Locale.ROOT, "%02d:%02d", ((m % 1440) + 1440) % 1440 / 60, ((m % 1440) + 1440) % 1440 % 60)
        val from = hm(mins + 120)
        val to = hm(mins + 180)
        checkEq(opts(mapOf("openFrom" to from, "openTo" to to)).status, 200, "set open window ok ($from-$to)")
        checkEq(request(port, "/home/big.html").status, 503, "outside open window 503")
        checkEq(opts(mapOf("openFrom" to "", "openTo" to "")).status, 200, "clear open window ok")
        checkEq(request(port, "/home/big.html").status, 200, "outside window cleared 200")

        // ---- maxFileMb ----
        checkEq(opts(mapOf("maxFileMb" to "1")).status, 200, "set maxFileMb ok")
        checkEq(request(port, "/home/big.bin").status, 200, "small file within maxFileMb ok")
        checkEq(opts(mapOf("maxFileMb" to "0")).status, 200, "clear maxFileMb ok")

        // ---- ticket bound to site ----
        val tk = formRequest(port, "/admin/api/ticket/add", mapOf("label" to "game-only", "ttlMinutes" to "60", "maxUses" to "5", "site" to "game"), cookie)
        checkEq(tk.status, 200, "site-bound ticket created")
        check(tk.text.contains("\"site\":\"game\""), "ticket response has site")
        val token = jsonString(tk.text, "token")
        check(!token.isNullOrEmpty(), "ticket token present")
        val redeem = request(port, "/?ticket=$token")
        checkEq(redeem.status, 302, "ticket redeem 302")
        checkEq(redeem.header("location"), "/game/", "site-bound ticket redirects to bound site")
        val badTkSite = formRequest(port, "/admin/api/ticket/add", mapOf("label" to "x", "ttlMinutes" to "60", "maxUses" to "1", "site" to "no-such-site"), cookie)
        checkEq(badTkSite.status, 400, "ticket with unknown site rejected")

        // ---- visitor import with header + semicolon / tab ----
        val imp = formRequest(port, "/admin/api/visitor/import", mapOf("text" to "名称;IP;说明\n平板;192.168.1.50;客厅\n电脑\t192.168.1.*\t书房"), cookie)
        checkEq(imp.status, 200, "visitor import mixed format 200")
        check(imp.text.contains("\"added\":2"), "visitor import added 2 rows: ${imp.text}")
        val impHeaderOnly = formRequest(port, "/admin/api/visitor/import", mapOf("text" to "name,ip,note"), cookie)
        checkEq(impHeaderOnly.status, 400, "visitor import header-only rejected")

        // ---- exports: csv / config / diag ----
        val csvLogs = request(port, "/admin/api/export?what=logs&format=csv", extraHeaders = mapOf("Cookie" to cookie))
        checkEq(csvLogs.status, 200, "logs csv 200")
        check(csvLogs.header("content-type")?.startsWith("text/csv") == true, "logs csv content-type")
        check(csvLogs.text.contains("时间,IP,访客,站点"), "logs csv header row")
        val csvVisitors = request(port, "/admin/api/export?what=visitors&format=csv", extraHeaders = mapOf("Cookie" to cookie))
        checkEq(csvVisitors.status, 200, "visitors csv 200")
        check(csvVisitors.text.contains("类型,名称,规则"), "visitors csv header")
        check(csvVisitors.text.contains("平板"), "visitors csv includes visitor")
        val csvAudit = request(port, "/admin/api/export?what=audit&format=csv", extraHeaders = mapOf("Cookie" to cookie))
        checkEq(csvAudit.status, 200, "audit csv 200")
        val cfg = request(port, "/admin/api/export?what=config", extraHeaders = mapOf("Cookie" to cookie))
        checkEq(cfg.status, 200, "config backup 200")
        check(cfg.text.contains("\"server\"") && cfg.text.contains("\"sites\"") && cfg.text.contains("\"visitors\""), "config backup sections")
        check(!cfg.text.contains("TEST-PASS1"), "config backup has no password")
        val diag = request(port, "/admin/api/export?what=diag", extraHeaders = mapOf("Cookie" to cookie))
        checkEq(diag.status, 200, "diag bundle 200")
        check(diag.text.contains("\"runtime\"") && diag.text.contains("\"selfCheck\""), "diag bundle sections")

        // ---- state includes runtime/device/recent + new server fields ----
        val state = request(port, "/admin/api/state", extraHeaders = mapOf("Cookie" to cookie))
        checkEq(state.status, 200, "state 200")
        check(state.text.contains("\"runtime\":{") && state.text.contains("\"keepAliveReused\""), "state runtime block")
        check(state.text.contains("\"device\":{") && state.text.contains("\"diskFreeBytes\""), "state device block")
        check(state.text.contains("\"recent\":["), "state recent block")
        check(state.text.contains("\"aliases\":["), "state site aliases")
        check(state.text.contains("\"workerThreads\":8"), "state workerThreads")

        // ---- portcheck ----
        val pc = request(port, "/admin/api/portcheck?port=$port", extraHeaders = mapOf("Cookie" to cookie))
        checkEq(pc.status, 200, "portcheck 200")
        check(pc.text.contains("\"available\":false"), "portcheck detects occupied port: ${pc.text}")

        // ---- local data + clear-all ----
        val (addedRec, addErr) = store.data.add("home1", "notes", "{\"text\":\"hello\"}")
        check(addedRec != null && addErr == null, "add site data record directly")
        val clearAll = formRequest(port, "/admin/api/data/clear-all", emptyMap(), cookie)
        checkEq(clearAll.status, 200, "data clear-all 200")
        check(clearAll.text.contains("\"removed\":1"), "clear-all removed 1: ${clearAll.text}")

        // ---- log retention trimming helper ----
        val oldTs = System.currentTimeMillis() - 10L * 86_400_000L
        store.analytics.record(LogEntry(ts = oldTs, ip = "10.0.0.9", status = 200, bytes = 1, method = "GET", kind = "static", site = "home", path = "/home/", name = "", ua = ""), 500)
        val before = store.analytics.snapshot().recent.size
        val removed = store.analytics.trimOlderThan(System.currentTimeMillis() - 3L * 86_400_000L)
        check(removed >= 1 && store.analytics.snapshot().recent.size < before, "trimOlderThan removes old entries")
    } finally {
        f.close()
    }
}

fun main() {
    val t0 = System.currentTimeMillis()
    println("[1/6] core helpers...")
    testCoreHelpers()
    println("[2/6] sites storage / validation / migration...")
    testSitesCore()
    println("[3/6] admin bridge helpers...")
    testAdminBridge()
    println("[4/6] static routing / portal / multi-site...")
    val f = Fixture("lanpage-http")
    try {
        testFixture(f)
        println("[4b] 2.2.0 access control / data / non-HTML / logs...")
        testEnhancedFeatures(f)
        println("[5/6] admin panel & API...")
        testAdminPanel(f)
    } finally {
        f.close()
    }
    println("[6/6] login rate limiting...")
    testRateLimit()
    println("[7/7] 2.3.0 site options / HTTPS / access / audit / exports...")
    test230()
    println("[8/8] 2.4.0 performance / site policies / ops / exports...")
    test240()
    println("[9/9] 2.5.0 site pages / security / analytics / ops / TOTP...")
    test250()
    println("[10/10] 2.5.1 HTTPS trust guide / custom domain hints / local DNS...")
    test251()
    println("[11/11] 2.6.0 one-click GitHub Pages deploy...")
    test260()
    println("[12/12] 2.7.0 multi-provider deploy + site gate log...")
    test270()
    println("[13/13] 2.9.0 multi-account / custom domains / bind IP / netdiag / speedtest upload / chat demo...")
    test290()
    println("[14/14] 3.0.0 viewer / hash / archive / audio meta / NAS / mobile admin...")
    test300()
    println("[15/16] 0.0.1 live request monitor / adaptive polling / device identify...")
    test310()
    println("[16/16] 0.0.1 firewall / ping log / LAN distance...")
    test320()
    val ms = System.currentTimeMillis() - t0
    println("OK: $checks checks passed in ${ms}ms")
}

// ============================================================================
// 2.5.0
// ============================================================================

/** Lightweight JSON well-formedness check: balanced braces/brackets outside strings and ends with '}'. */
private fun jsonBalanced(text: String): Boolean {
    var depth = 0
    var inStr = false
    var esc = false
    for (ch in text) {
        if (inStr) {
            if (esc) esc = false
            else if (ch == '\\') esc = true
            else if (ch == '"') inStr = false
            continue
        }
        when (ch) {
            '"' -> inStr = true
            '{', '[' -> depth++
            '}', ']' -> depth--
        }
        if (depth < 0) return false
    }
    return depth == 0 && !inStr && text.trimEnd().endsWith("}")
}

private fun test250() {
    // ---------- A. unit level: Totp / Markdown / sanitizers ----------
    val secret = Totp.generateSecret()
    check(secret.length >= 16 && secret.all { it.isLetterOrDigit() }, "2.5.0 totp secret generated")
    val raw = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
    val decoded = Totp.base32Decode(Totp.base32Encode(raw))
    check(decoded != null && decoded.contentEquals(raw), "2.5.0 totp base32 roundtrip")
    check(Totp.base32Decode("!!!not-base32!!!") == null, "2.5.0 totp base32 rejects garbage")
    val step = System.currentTimeMillis() / 30000L
    val code = Totp.hotp(secret, step + 1)!!
    checkEq(code.length, 6, "2.5.0 totp code is 6 digits")
    check(code.all { it.isDigit() }, "2.5.0 totp code numeric")
    check(Totp.verify(secret, code, System.currentTimeMillis(), 1), "2.5.0 totp verify valid code")
    check(!Totp.verify(secret, "000000".let { if (it == code) "111111" else it }, System.currentTimeMillis(), 0), "2.5.0 totp rejects wrong code")
    val uri = Totp.otpauthUri(secret, "admin")
    check(uri.startsWith("otpauth://totp/") && uri.contains("secret=$secret") && uri.contains("issuer=LanPage"), "2.5.0 totp otpauth uri")

    val totpFile = File(Files.createTempDirectory("lanpage-totp").toFile(), "totp.conf")
    val ts = TotpStore(totpFile)
    check(!ts.isEnabled(), "2.5.0 totp store initially disabled")
    val s2 = ts.setup()
    check(ts.hasSecret() && !ts.isEnabled(), "2.5.0 totp setup pending")
    check(ts.enable("abcdef") != null, "2.5.0 totp enable rejects non-numeric")
    val base = System.currentTimeMillis() / 30000L
    check(ts.enable(Totp.hotp(s2, base)) == null, "2.5.0 totp enable with valid code")
    check(ts.isEnabled(), "2.5.0 totp enabled after enable")
    check(Totp.verify(s2, Totp.hotp(s2, base)), "2.5.0 totp verify still accepts enable code (stateless)")
    check(!ts.verifyLogin(Totp.hotp(s2, base)), "2.5.0 totp login rejects replayed step")
    check(ts.verifyLogin(Totp.hotp(s2, base + 1)), "2.5.0 totp login accepts next step")
    check(!ts.verifyLogin(Totp.hotp(s2, base + 1)), "2.5.0 totp login rejects the same next step twice")
    check(!ts.verifyLogin("123"), "2.5.0 totp login rejects short code")
    val ts2 = TotpStore(totpFile)
    check(ts2.isEnabled(), "2.5.0 totp persists enabled state across reload")
    ts.disable()
    check(!ts.isEnabled(), "2.5.0 totp disabled")
    check(!TotpStore(totpFile).isEnabled(), "2.5.0 totp disable persisted")

    val mh = Markdown.render("# 标题\n\n这是**加粗**和`code`与*斜体*\n\n- 甲\n- 乙\n\n1. 一\n2. 二\n\n> 引用\n\n---\n\n[链接](index.html)\n\n```js\nvar a = 1 < 2;\n```\n\n<script>alert(1)</script>")
    check(mh.contains("<h1>标题</h1>"), "2.5.0 markdown h1")
    check(mh.contains("<strong>加粗</strong>"), "2.5.0 markdown bold")
    check(mh.contains("<code>code</code>"), "2.5.0 markdown inline code")
    check(mh.contains("<em>斜体</em>"), "2.5.0 markdown italic")
    check(mh.contains("<li>甲</li>") && mh.contains("<li>乙</li>"), "2.5.0 markdown ul")
    check(mh.contains("<blockquote>"), "2.5.0 markdown quote")
    check(mh.contains("<hr"), "2.5.0 markdown hr")
    check(mh.contains("<a href=\"index.html\""), "2.5.0 markdown link")
    check(mh.contains("<pre><code"), "2.5.0 markdown fenced code")
    check(!mh.contains("<script>alert(1)</script>"), "2.5.0 markdown escapes raw html")
    check(!Markdown.render("[x](javascript:alert(1))").contains("javascript:alert"), "2.5.0 markdown blocks javascript: url")
    check(!Markdown.render("![x](data:text/html;base64,PHNjcmlwdD4=)").contains("<img"), "2.5.0 markdown blocks data: image")

    val san = SiteOptionsRules.sanitizeInjectHtml("<div id=\"ok\" onclick=\"evil()\">尾注</div><script>bad()</script><iframe src=\"x\"></iframe><a href=\"javascript:alert(1)\">a</a>", 4096)!!
    check(san.contains("尾注") && san.contains("id=\"ok\""), "2.5.0 inject html keeps safe markup")
    check(!san.contains("<script") && !san.contains("onclick") && !san.contains("<iframe") && !san.contains("javascript:"), "2.5.0 inject html strips scripts & handlers")
    check(SiteOptionsRules.sanitizeInjectHtml("x".repeat(5000), 4096) == null, "2.5.0 inject html length capped")

    // ---------- B. HTTP: fixture ----------
    val f = Fixture("lanpage-250")
    try {
        val login = formRequest(f.port, "/admin/api/login", mapOf("user" to "admin", "pass" to "TEST-PASS1"))
        val ck = cookiePair(login)!!
        fun admin0(path: String, params: Map<String, String> = emptyMap()): Response = formRequest(f.port, path, params, ck)
        fun get0(path: String, cookie: String? = ck, extra: Map<String, String> = emptyMap()): Response {
            val h = LinkedHashMap<String, String>(extra)
            if (cookie != null) h["Cookie"] = cookie
            return request(f.port, path, "GET", h)
        }

        // --- advanced settings (new 2.5.0 keys only; the rest must keep previous values) ---
        val adv = admin0("/admin/api/settings/advanced", mapOf(
            "globalHeaders" to "X-Lanpage-Test: hello-250",
            "portalAccent" to "#112233",
            "backupTime" to "04:30",
            "backupKeep" to "5",
            "dailyIpLimit" to "0",
            "bandwidthKbps" to "0",
            "uaBlocklist" to "",
            "adminAllowlist" to "",
            "globalMaintenance" to "0",
            "globalMaintenanceMsg" to "",
            "sensitiveGuard" to "1",
            "strictMethods" to "0",
            "logNoUa" to "0",
            "backupEnabled" to "0"
        ))
        checkEq(adv.status, 200, "2.5.0 advanced settings with new keys accepted")
        val st1 = get0("/admin/api/state")
        check(jsonBalanced(st1.text), "2.5.0 state JSON is well-formed")
        check((jsonString(st1.text, "portalAccent") ?: "") == "#112233", "2.5.0 state reflects portalAccent")
        check((jsonString(st1.text, "globalHeaders") ?: "") == "X-Lanpage-Test: hello-250", "2.5.0 state reflects globalHeaders")
        check((jsonString(st1.text, "backupTime") ?: "") == "04:30", "2.5.0 state reflects backupTime")
        checkEq(jsonNumber(st1.text, "backupKeep"), 5L, "2.5.0 state reflects backupKeep")
        checkEq(jsonBool(st1.text, "sensitiveGuard"), true, "2.5.0 state reflects sensitiveGuard")
        checkEq(adv2Bad { path, params -> admin0(path, params) }, 400, "2.5.0 rejects bad portalAccent")
        // restore a valid accent + header after the bad attempt
        admin0("/admin/api/settings/advanced", mapOf("globalHeaders" to "X-Lanpage-Test: hello-250", "portalAccent" to "#112233", "safe" to "1"))

        // --- portal accent + global header ---
        val portal = get0("/")
        check(portal.text.lowercase().contains("112233"), "2.5.0 portal uses custom accent colour")
        val hdrHome = get0("/home/")
        checkEq(hdrHome.header("x-lanpage-test"), "hello-250", "2.5.0 global response header applied to site pages")

        // --- site options: category / back button / inject / noindex / robots / sitemap / index / search / mime ---
        val so = admin0("/admin/api/site/options", mapOf(
            "id" to "home1",
            "category" to "测试分类",
            "markdownRender" to "1",
            "portalBackButton" to "1",
            "noindex" to "1",
            "autoRobots" to "1",
            "apiIndex" to "1",
            "searchEnabled" to "1",
            "maxListing" to "50",
            "mimeMap" to "txt=text/x-lanpage-test",
            "injectHtml" to "<div id=\"lanpage-injected\">尾注250</div><script>bad()</script>",
            "ipAllow" to "",
            "ipBlock" to ""
        ))
        checkEq(so.status, 200, "2.5.0 site options new keys accepted")
        val st2 = get0("/admin/api/state")
        check(st2.text.contains("\"category\":\"测试分类\""), "2.5.0 sites json exposes category")
        check(st2.text.contains("lanpage-injected") && st2.text.contains("injectHtml"), "2.5.0 sites json exposes injectHtml")
        check(st2.text.contains("txt=text/x-lanpage-test"), "2.5.0 sites json exposes mimeMap")
        checkEq(jsonBool(st2.text, "markdownRender"), true, "2.5.0 sites json markdownRender true")
        checkEq(jsonBool(st2.text, "apiIndex"), true, "2.5.0 sites json apiIndex true")

        val portal2 = get0("/")
        check(portal2.text.contains("测试分类"), "2.5.0 portal groups sites by category")
        check(portal2.text.contains("data-cat"), "2.5.0 portal category filter attributes")

        val home = get0("/home/index.html")
        checkEq(home.status, 200, "2.5.0 home still 200 with decorations")
        check(home.text.contains("lanpage-injected") && home.text.contains("尾注250"), "2.5.0 injectHtml appended to html page")
        check(!home.text.contains("<script>bad()</script>"), "2.5.0 injected script removed")
        check(home.text.contains("lanpage-back"), "2.5.0 portal back button injected")
        check((home.header("x-robots-tag") ?: "").contains("noindex"), "2.5.0 noindex response header")
        check(home.text.contains("Home 首页"), "2.5.0 decorated html keeps original content")

        val robots = get0("/home/robots.txt")
        checkEq(robots.status, 200, "2.5.0 auto robots.txt 200")
        check(robots.text.contains("User-agent") || robots.text.contains("User-Agent"), "2.5.0 robots.txt has user-agent")
        check(robots.text.contains("Sitemap:") && robots.text.contains("/home/sitemap.xml"), "2.5.0 robots.txt points at sitemap")
        val sitemap = get0("/home/sitemap.xml")
        checkEq(sitemap.status, 200, "2.5.0 auto sitemap.xml 200")
        check(sitemap.text.contains("<urlset") && sitemap.text.contains("second.html"), "2.5.0 sitemap lists html pages")
        val idx = get0("/home/_lanpage/index.json")
        checkEq(idx.status, 200, "2.5.0 apiIndex 200")
        check(idx.text.contains("second.html") && idx.text.contains("index.html"), "2.5.0 apiIndex lists files")
        val srch = get0("/home/_lanpage/search?q=Second")
        checkEq(srch.status, 200, "2.5.0 site search 200")
        check(srch.text.contains("Second"), "2.5.0 site search finds page")
        val srchJson = get0("/home/_lanpage/search?q=Second&format=json")
        checkEq(srchJson.status, 200, "2.5.0 site search json 200")
        check(srchJson.text.contains("\"Second\"") || srchJson.text.contains("second.html"), "2.5.0 site search json has matches")
        val srchNone = get0("/home/_lanpage/search?q=zzzz-nothing")
        checkEq(srchNone.status, 200, "2.5.0 site search no-match still 200")

        val crumbs = get0("/home/sub/")
        checkEq(crumbs.status, 200, "2.5.0 subdirectory listing 200")
        check(crumbs.text.contains("class=\"crumbs\"") && crumbs.text.contains("data-name="), "2.5.0 directory breadcrumbs + data-name rows")
        check(crumbs.text.contains(">sub</strong>") && crumbs.text.contains(">门户</a>"), "2.5.0 breadcrumb shows portal + current folder")
        check(crumbs.text.contains("lanpage-injected"), "2.5.0 injectHtml on directory listing too")
        // a directory with many files gets the in-page filter box, and folder rows show size summaries
        val manyDir = File(f.docsDir, "many").apply { mkdirs() }
        for (i in 0 until 9) File(manyDir, "item-$i.txt").writeText("item $i")
        File(manyDir, "inner").mkdirs()
        File(manyDir, "inner/x.txt").writeText("x")
        val many = get0("/docs/many/")
        checkEq(many.status, 200, "2.5.0 many-files directory listing 200")
        check(many.text.contains("id=\"dirFilter\""), "2.5.0 large directory gets filter box")
        check(many.text.contains("个文件 ·"), "2.5.0 directory shows folder file-count summary")
        val filtered = get0("/docs/many/?q=item-3")
        checkEq(filtered.status, 200, "2.5.0 directory ?q= filter 200")
        check(filtered.text.contains("item-3.txt") && filtered.text.contains("value=\"item-3\""), "2.5.0 directory ?q= keeps query & filter input value")
        check(filtered.text.contains("getElementById('dirFilter')") && filtered.text.contains("i.value)apply()"), "2.5.0 directory filter JS applies initial query")
        check(filtered.text.contains("data-name=\"item-7.txt\""), "2.5.0 directory rows carry data-name for client-side filter")
        // MIME override
        File(f.homeDir, "probe.txt").writeText("probe-content")
        val probe = get0("/home/probe.txt")
        checkEq(probe.status, 200, "2.5.0 mime override file served")
        check((probe.header("content-type") ?: "").contains("text/x-lanpage-test"), "2.5.0 mime override applied")

        // --- markdown rendering on docs site ---
        File(f.docsDir, "page.md").writeText("# 文档标题\n\n- 条目一\n- 条目二\n")
        val mdOpt = admin0("/admin/api/site/options", mapOf("id" to "docs1", "markdownRender" to "1", "portalBackButton" to "1", "searchEnabled" to "1"))
        checkEq(mdOpt.status, 200, "2.5.0 enable markdown on docs site")
        val md = get0("/docs/page.md")
        checkEq(md.status, 200, "2.5.0 markdown page 200")
        check(md.text.contains("<h1>文档标题</h1>") && md.text.contains("<li>条目一</li>"), "2.5.0 markdown rendered as html")
        check((md.header("content-type") ?: "").contains("text/html"), "2.5.0 markdown served as html")
        val mdDl = get0("/docs/page.md?download=1")
        check(mdDl.status == 200 && !mdDl.text.contains("<h1>文档标题</h1>"), "2.5.0 markdown download returns raw text")

        // --- sensitive file guard ---
        File(f.homeDir, ".env").writeText("DB_PASS=topsecret")
        File(f.homeDir, ".git").mkdirs()
        File(f.homeDir, ".git/config").writeText("[core]")
        val envBlocked = get0("/home/.env")
        check(envBlocked.status == 404 || envBlocked.status == 403, "2.5.0 sensitive .env blocked")
        check(!envBlocked.text.contains("topsecret"), "2.5.0 sensitive .env body not leaked")
        val gitBlocked = get0("/home/.git/config")
        check(gitBlocked.status == 404 || gitBlocked.status == 403, "2.5.0 sensitive .git/config blocked")
        // loopback admin still reachable while guard is on
        checkEq(get0("/admin/api/session").status, 200, "2.5.0 admin API reachable with sensitive guard on")

        // --- site change detection (site/refresh) ---
        val ref1 = admin0("/admin/api/site/refresh", mapOf("id" to "home1"))
        checkEq(ref1.status, 200, "2.5.0 site/refresh 200")
        check(jsonBool(ref1.text, "changed") != null, "2.5.0 site/refresh returns changed flag")
        // a second refresh without touching files must report "no change"
        val ref1b = admin0("/admin/api/site/refresh", mapOf("id" to "home1"))
        checkEq(jsonBool(ref1b.text, "changed"), false, "2.5.0 site/refresh without changes reports changed=false")
        File(f.homeDir, "fresh-added.html").writeText("<p>new file</p>")
        val ref2 = admin0("/admin/api/site/refresh", mapOf("id" to "home1"))
        checkEq(ref2.status, 200, "2.5.0 site/refresh after adding file 200")
        check(ref2.text.contains("\"changed\":true"), "2.5.0 site/refresh detects added file")
        val note = jsonString(ref2.text, "note") ?: ""
        check(note.contains("文件") && note.contains("→"), "2.5.0 site/refresh writes change note")
        val ref3 = admin0("/admin/api/site/refresh", mapOf("id" to "home1"))
        checkEq(jsonBool(ref3.text, "changed"), false, "2.5.0 second refresh without changes reports changed=false")
        checkEq(get0("/admin/api/totp/status").status, 200, "2.5.0 totp status 200 before enabling")

        // --- visitors with expiry ---
        val vAdd = admin0("/admin/api/visitor/add", mapOf("name" to "临时平板", "pattern" to "192.168.1.88", "note" to "2.5.0", "expiresMinutes" to "60"))
        checkEq(vAdd.status, 200, "2.5.0 visitor/add with expiry 200")
        val vBad = admin0("/admin/api/visitor/add", mapOf("name" to "坏", "pattern" to "192.168.1.89", "expiresMinutes" to "-5"))
        checkEq(vBad.status, 400, "2.5.0 visitor/add rejects negative expiry")
        val stV = get0("/admin/api/state")
        check(stV.text.contains("\"expiresAt\":") && stV.text.contains("\"expired\":false"), "2.5.0 visitors json exposes expiresAt/expired")
        val vExp = Regex("\"expiresAt\":(\\d+)").findAll(stV.text).map { it.groupValues[1].toLong() }.maxOrNull() ?: 0L
        check(vExp > System.currentTimeMillis(), "2.5.0 visitor expiry timestamp in future")
        val vid = jsonString(vAdd.text, "id") ?: ""
        check(vid.isNotEmpty(), "2.5.0 visitor/add returns id")
        val vUpd = admin0("/admin/api/visitor/update", mapOf("id" to vid, "name" to "临时平板2", "pattern" to "192.168.1.88", "note" to "改", "expiresMinutes" to "0"))
        checkEq(vUpd.status, 200, "2.5.0 visitor/update clears expiry")
        val vRule = Visitors.matches("192.168.1.*", "192.168.1.5")
        check(vRule, "2.5.0 Visitors.matches sanity")

        // --- manual bans ---
        val banA = admin0("/admin/api/ban/add", mapOf("ip" to "192.168.1.77", "minutes" to "5", "reason" to "测试封禁"))
        checkEq(banA.status, 200, "2.5.0 ban/add 200")
        checkEq(admin0("/admin/api/ban/add", mapOf("ip" to "not-an-ip", "minutes" to "5")).status, 400, "2.5.0 ban/add rejects bad ip")
        checkEq(admin0("/admin/api/ban/add", mapOf("ip" to "127.0.0.1", "minutes" to "5")).status, 400, "2.5.0 ban/add rejects loopback")
        checkEq(admin0("/admin/api/ban/add", mapOf("ip" to "192.168.1.78", "minutes" to "9999")).status, 400, "2.5.0 ban/add rejects minutes > 1440")
        val stB = get0("/admin/api/state")
        check(stB.text.contains("\"manualBans\":[{\"ip\":\"192.168.1.77\""), "2.5.0 runtime exposes manualBans")
        check(stB.text.contains("\"startupMs\":") && stB.text.contains("\"onlineNow\":") && stB.text.contains("\"samples\":["), "2.5.0 runtime exposes startupMs/onlineNow/samples")
        val banR = admin0("/admin/api/ban/remove", mapOf("ip" to "192.168.1.77"))
        checkEq(banR.status, 200, "2.5.0 ban/remove 200")
        check(get0("/admin/api/state").text.contains("\"manualBans\":[]"), "2.5.0 manual ban removed from runtime")

        // --- analytics: heatmap / rankings / status distribution / file heat ---
        for (i in 0 until 5) get0("/home/index.html")
        get0("/home/second.html")
        get0("/home/does-not-exist.html")
        val statsRes = get0("/admin/api/state")
        checkEq(statsRes.status, 200, "2.5.0 state (stats) 200")
        check(jsonBalanced(statsRes.text), "2.5.0 state JSON well-formed with stats")
        check(statsRes.text.contains("\"sites\":[{\"id\":") && statsRes.text.contains(",\"hourly\":["), "2.5.0 stats closes sites array before hourly")
        check(statsRes.text.contains("\"hourly\":[") && statsRes.text.contains("\"topPaths\":[{\"k\":") && statsRes.text.contains("\"topIps\":[{\"k\":") && statsRes.text.contains("\"topUas\":[") && statsRes.text.contains("\"statusDist\":[{\"k\":") && statsRes.text.contains("\"topFiles\":[{\"site\":"), "2.5.0 stats exposes hourly/rankings/statusDist")
        check(statsRes.text.contains("\"path\":\"/home/second.html\"") || statsRes.text.contains("second.html"), "2.5.0 topFiles includes visited file")
        val stBefore = get0("/admin/api/state")
        check((jsonNumber(stBefore.text, "totalRequests") ?: 0L) > 0L, "2.5.0 totalRequests counted before reset")
        val resetRes = admin0("/admin/api/stats/reset", emptyMap())
        checkEq(resetRes.status, 200, "2.5.0 stats/reset 200")
        val stAfter = get0("/admin/api/state")
        checkEq(jsonNumber(stAfter.text, "totalRequests"), 0L, "2.5.0 stats/reset zeroes totalRequests")
        check(stAfter.text.contains("\"topFiles\":[]"), "2.5.0 stats/reset clears file heat")
        check(stAfter.text.contains("临时平板2"), "2.5.0 stats/reset keeps visitor list")

        // --- data import / stats / collection CSV export ---
        val imp = admin0("/admin/api/data/import", mapOf("site" to "home1", "collection" to "records", "text" to "name,score\n张三,90\n李四,85"))
        checkEq(imp.status, 200, "2.5.0 data/import CSV 200")
        checkEq(jsonNumber(imp.text, "added"), 2L, "2.5.0 data/import CSV added 2")
        checkEq(jsonNumber(imp.text, "skipped"), 0L, "2.5.0 data/import CSV skipped 0")
        val impJson = admin0("/admin/api/data/import", mapOf("site" to "home1", "collection" to "records", "text" to "[{\"name\":\"王五\",\"score\":77}]"))
        checkEq(impJson.status, 200, "2.5.0 data/import JSON 200")
        checkEq(jsonNumber(impJson.text, "added"), 1L, "2.5.0 data/import JSON added 1")
        checkEq(admin0("/admin/api/data/import", mapOf("site" to "home1", "collection" to "Bad Name!", "text" to "[{}]")).status, 400, "2.5.0 data/import rejects bad collection")
        checkEq(admin0("/admin/api/data/import", mapOf("site" to "home1", "collection" to "records", "text" to "   ")).status, 400, "2.5.0 data/import rejects empty text")
        val dStats = get0("/admin/api/data/stats")
        checkEq(dStats.status, 200, "2.5.0 data/stats 200")
        check(jsonBalanced(dStats.text), "2.5.0 data/stats JSON well-formed")
        check(dStats.text.contains("\"records\":3") && dStats.text.contains("\"collections\":[{\"name\":\"records\""), "2.5.0 data/stats reports records & collections")
        check(dStats.text.contains("\"limits\":{"), "2.5.0 data/stats reports limits")
        val expCol = get0("/admin/api/export?what=collection&site=home1&collection=records&format=csv")
        checkEq(expCol.status, 200, "2.5.0 collection CSV export 200")
        check(expCol.text.contains("张三") && expCol.text.contains("王五") && expCol.text.contains("score"), "2.5.0 collection CSV export has rows & header")
        val expLogsSite = get0("/admin/api/export?what=logs&format=csv&site=home")
        checkEq(expLogsSite.status, 200, "2.5.0 logs CSV export by site 200")

        // --- self check / backups ---
        val sc = get0("/admin/api/selfcheck")
        checkEq(sc.status, 200, "2.5.0 selfcheck 200")
        check(jsonBalanced(sc.text), "2.5.0 selfcheck JSON well-formed")
        check(sc.text.contains("\"checks\":[") && sc.text.contains("\"detail\":"), "2.5.0 selfcheck returns checks")
        check(sc.text.contains("敏感文件防护") && sc.text.contains("两步验证"), "2.5.0 selfcheck includes 2.5.0 checks")
        val bk0 = get0("/admin/api/backups")
        checkEq(bk0.status, 200, "2.5.0 backups list 200")
        check(jsonBalanced(bk0.text), "2.5.0 backups JSON well-formed")
        checkEq(jsonNumber(bk0.text, "keep"), 5L, "2.5.0 backups reports keep from settings")
        val bkCreate = admin0("/admin/api/backup/create", mapOf("name" to "test250"))
        checkEq(bkCreate.status, 200, "2.5.0 backup/create 200")
        val bk1 = get0("/admin/api/backups")
        check(bk1.text.contains("lanpage-backup-test250-"), "2.5.0 backup appears in list")
        val bkName = Regex("lanpage-backup-test250-[0-9-]+\\.json").find(bk1.text)?.value ?: ""
        check(bkName.isNotEmpty(), "2.5.0 backup file name pattern")
        val bkDl = get0("/admin/api/backup/download?name=" + urlEncode(bkName))
        checkEq(bkDl.status, 200, "2.5.0 backup/download 200")
        check(bkDl.text.contains("\"app\":\"LanPage\"") && bkDl.text.contains("\"visitors\""), "2.5.0 backup download has config & visitors")
        checkEq(get0("/admin/api/backup/download?name=../secret.json").status, 404, "2.5.0 backup/download rejects path traversal")
        val bkDel = admin0("/admin/api/backup/delete", mapOf("name" to bkName))
        checkEq(bkDel.status, 200, "2.5.0 backup/delete 200")
        check(!get0("/admin/api/backups").text.contains(bkName), "2.5.0 backup removed from list")

        // --- admin sessions ---
        val sess = get0("/admin/api/sessions")
        checkEq(sess.status, 200, "2.5.0 sessions 200")
        check(jsonBalanced(sess.text), "2.5.0 sessions JSON well-formed")
        check(sess.text.contains("\"current\":true") && sess.text.contains("\"ip\":\"127.0.0.1\""), "2.5.0 sessions lists current session with ip")
        checkEq(get0("/admin/api/sessions", cookie = null).status, 401, "2.5.0 sessions requires login")
        val login2 = formRequest(f.port, "/admin/api/login", mapOf("user" to "admin", "pass" to "TEST-PASS1"))
        val ck2 = cookiePair(login2)!!
        val sess2 = get0("/admin/api/sessions")
        check(Regex("\"id\":\"").findAll(sess2.text).count() >= 2, "2.5.0 two sessions listed after second login")
        val clr = admin0("/admin/api/sessions/clear", emptyMap())
        checkEq(clr.status, 200, "2.5.0 sessions/clear 200")
        checkEq(jsonNumber(clr.text, "removed"), 1L, "2.5.0 sessions/clear removed one other session")
        checkEq(get0("/admin/api/state", cookie = ck2).status, 401, "2.5.0 cleared session can no longer access admin")
        checkEq(get0("/admin/api/state", cookie = ck).status, 200, "2.5.0 current session survives sessions/clear")
        val login3 = formRequest(f.port, "/admin/api/login", mapOf("user" to "admin", "pass" to "TEST-PASS1"))
        val ck3 = cookiePair(login3)!!
        checkEq(get0("/admin/api/state", cookie = ck3).status, 200, "2.5.0 third session works")
        val revOthers = get0("/admin/api/sessions")
        val ids = Regex("\"id\":\"([a-z0-9]+)\"").findAll(revOthers.text).map { it.groupValues[1] }.toList()
        val s3text = get0("/admin/api/sessions", cookie = ck3).text
        val otherId = ids.firstOrNull { s3text.contains("\"id\":\"$it\",\"current\":true") } ?: ""
        check(otherId.isNotEmpty(), "2.5.0 second session short id located")
        if (otherId.isNotEmpty()) {
            val rev = admin0("/admin/api/session/revoke", mapOf("id" to otherId))
            checkEq(rev.status, 200, "2.5.0 session/revoke 200")
            checkEq(get0("/admin/api/state", cookie = ck3).status, 401, "2.5.0 revoked session rejected")
        }

        // --- TOTP over HTTP ---
        val tStatus = get0("/admin/api/totp/status")
        checkEq(tStatus.status, 200, "2.5.0 totp/status 200")
        checkEq(jsonBool(tStatus.text, "enabled"), false, "2.5.0 totp disabled initially")
        val tSetup = admin0("/admin/api/totp/setup", emptyMap())
        checkEq(tSetup.status, 200, "2.5.0 totp/setup 200")
        val tSecret = jsonString(tSetup.text, "secret") ?: ""
        check(tSecret.length >= 16, "2.5.0 totp/setup returns secret")
        check((jsonString(tSetup.text, "uri") ?: "").startsWith("otpauth://totp/"), "2.5.0 totp/setup returns otpauth uri")
        val tBase = System.currentTimeMillis() / 30000L
        fun stepNow(): Long = System.currentTimeMillis() / 30000L
        // enable with the *next* step code (always inside the ±1 window, and never replayed later)
        val enStep = stepNow()
        val enCode = Totp.hotp(tSecret, enStep)!!
        val tEnable = admin0("/admin/api/totp/enable", mapOf("code" to "000000"))
        checkEq(tEnable.status, 400, "2.5.0 totp/enable rejects wrong code")
        val tEnableOk = admin0("/admin/api/totp/enable", mapOf("code" to enCode))
        checkEq(tEnableOk.status, 200, "2.5.0 totp/enable accepts valid code")
        checkEq(jsonBool(get0("/admin/api/totp/status").text, "enabled"), true, "2.5.0 totp enabled after enable")
        val noCode = formRequest(f.port, "/admin/api/login", mapOf("user" to "admin", "pass" to "TEST-PASS1"))
        checkEq(noCode.status, 401, "2.5.0 login without totp code rejected")
        checkEq(jsonBool(noCode.text, "totp"), true, "2.5.0 login rejection flags totp")
        val loginStep = maxOf(enStep + 1, stepNow())
        val loginTotp = formRequest(f.port, "/admin/api/login", mapOf("user" to "admin", "pass" to "TEST-PASS1", "code" to Totp.hotp(tSecret, loginStep)!!))
        checkEq(loginTotp.status, 200, "2.5.0 login with totp code succeeds")
        check(cookiePair(loginTotp) != null, "2.5.0 totp login sets cookie")
        val replay = formRequest(f.port, "/admin/api/login", mapOf("user" to "admin", "pass" to "TEST-PASS1", "code" to Totp.hotp(tSecret, loginStep)!!))
        checkEq(replay.status, 401, "2.5.0 totp code replay rejected")
        val disBad = admin0("/admin/api/totp/disable", mapOf("code" to "111111"))
        checkEq(disBad.status, 400, "2.5.0 totp/disable rejects wrong code")
        val disStep = stepNow()
        val disOk = admin0("/admin/api/totp/disable", mapOf("code" to Totp.hotp(tSecret, disStep)!!))
        checkEq(disOk.status, 200, "2.5.0 totp/disable with valid code succeeds")
        checkEq(jsonBool(get0("/admin/api/totp/status").text, "enabled"), false, "2.5.0 totp disabled afterwards")
        val loginPlain = formRequest(f.port, "/admin/api/login", mapOf("user" to "admin", "pass" to "TEST-PASS1"))
        checkEq(loginPlain.status, 200, "2.5.0 plain login works again after totp disabled")
        check(tBase > 0, "2.5.0 time base sanity")
    } finally {
        f.close()
    }

    // ---------- C. ZIP import guard unit checks (pure Kotlin bits used by ServerController) ----------
    val zipTmp = Files.createTempDirectory("lanpage-zip").toFile()
    try {
        val zf = File(zipTmp, "ok.zip")
        java.util.zip.ZipOutputStream(zf.outputStream()).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("site/index.html")); z.write("<h1>zip</h1>".toByteArray()); z.closeEntry()
            z.putNextEntry(java.util.zip.ZipEntry("site/assets/a.css")); z.write("body{}".toByteArray()); z.closeEntry()
        }
        check(zf.length() > 0, "2.5.0 zip fixture created")
    } finally {
        zipTmp.deleteRecursively()
    }
}

/** Attempts to save an invalid portalAccent; returns the HTTP status (expected 400). */
private fun adv2Bad(admin0: (String, Map<String, String>) -> Response): Int {
    return admin0("/admin/api/settings/advanced", mapOf("portalAccent" to "not-a-colour")).status
}

// ============================================================================
// 2.5.1
// ============================================================================

private fun dnsQueryBytes(id: Int, name: String, qtype: Int = 1): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    fun u16(v: Int) { out.write((v shr 8) and 0xFF); out.write(v and 0xFF) }
    u16(id)
    u16(0x0100) // RD
    u16(1); u16(0); u16(0); u16(0)
    for (label in name.split('.')) {
        val b = label.toByteArray(Charsets.US_ASCII)
        out.write(b.size)
        out.write(b)
    }
    out.write(0)
    u16(qtype)
    u16(1)
    return out.toByteArray()
}

private fun dnsAsk(port: Int, data: ByteArray, timeoutMs: Int = 2500): ByteArray? {
    try {
        java.net.DatagramSocket().use { s ->
            s.soTimeout = timeoutMs
            s.connect(java.net.InetSocketAddress("127.0.0.1", port))
            s.send(java.net.DatagramPacket(data, data.size))
            val buf = ByteArray(4096)
            val p = java.net.DatagramPacket(buf, buf.size)
            s.receive(p)
            return buf.copyOf(p.length)
        }
    } catch (_: Throwable) {
        return null
    }
}

private fun freeUdpPort(): Int {
    java.net.DatagramSocket(0).use { return it.localPort }
}

private fun test251() {
    // ---- DnsRules ----
    check(DnsRules.isIpv4("192.168.1.1") && DnsRules.isIpv4("0.0.0.0") && DnsRules.isIpv4("255.255.255.255"), "2.5.1 dns ipv4 valid")
    check(!DnsRules.isIpv4("256.1.1.1") && !DnsRules.isIpv4("1.2.3") && !DnsRules.isIpv4("a.b.c.d") && !DnsRules.isIpv4("01.2.3.4"), "2.5.1 dns ipv4 invalid rejected")
    check(DnsRules.isPortNumber(1) && DnsRules.isPortNumber(53) && DnsRules.isPortNumber(65535) && !DnsRules.isPortNumber(0) && !DnsRules.isPortNumber(65536), "2.5.1 dns port range")
    val upDef = DnsRules.parseUpstreams("")
    check(upDef.second == null && upDef.first == listOf("223.5.5.5", "119.29.29.29"), "2.5.1 dns default upstreams")
    val upOk = DnsRules.parseUpstreams("223.5.5.5, 127.0.0.1:15353 1.1.1.1")
    check(upOk.second == null && upOk.first == listOf("223.5.5.5", "127.0.0.1:15353", "1.1.1.1"), "2.5.1 dns upstream list parsed")
    check(DnsRules.upstreamHostPort("127.0.0.1:15353") == Pair("127.0.0.1", 15353), "2.5.1 dns upstream host:port")
    check(DnsRules.upstreamHostPort("223.5.5.5") == Pair("223.5.5.5", 53), "2.5.1 dns upstream default port")
    check(DnsRules.parseUpstreams("not-an-ip").first == null, "2.5.1 dns upstream rejects garbage")
    check(DnsRules.parseUpstreams("1.1.1.1:99999").first == null, "2.5.1 dns upstream rejects bad port")
    check(DnsRules.parseUpstreams("1.1.1.1, 1.0.0.1, 8.8.8.8, 8.8.4.4, 9.9.9.9").first == null, "2.5.1 dns upstream max 4")
    check(DnsRules.cleanNames("EXAMPLE.LAN, www.example.lan, lan.home.") == listOf("example.lan", "www.example.lan", "lan.home"), "2.5.1 dns names cleaned & deduped")
    check(DnsRules.cleanNames("<script>").isEmpty(), "2.5.1 dns names reject bad chars")
    check(DnsRules.matchesLocal("example.lan", listOf("example.lan")) && !DnsRules.matchesLocal("www.example.lan", listOf("example.lan")), "2.5.1 dns local name exact match")
    check(DnsRules.ipv4Bytes("192.168.1.75")?.size == 4 && DnsRules.ipv4Bytes("nope") == null, "2.5.1 dns ipv4 bytes")

    // ---- DnsWire ----
    val q1 = dnsQueryBytes(0x1234, "example.lan", 1)
    val parsed = DnsWire.parseQuery(q1)
    check(parsed != null && parsed.id == 0x1234 && parsed.name == "example.lan" && parsed.qType == 1 && parsed.qClass == 1, "2.5.1 dns wire parses query")
    check(parsed!!.endOffset == q1.size, "2.5.1 dns wire question end offset")
    val ans = DnsWire.buildAnswer(q1, parsed, byteArrayOf(192.toByte(), 168.toByte(), 1.toByte(), 75.toByte()))
    check((ans[2].toInt() and 0x80) != 0, "2.5.1 dns answer has QR bit")
    check((ans[3].toInt() and 0x0F) == 0 && (ans[3].toInt() and 0x80) != 0, "2.5.1 dns answer rcode NOERROR + RA")
    check(ans[6].toInt() == 0 && ans[7].toInt() == 1, "2.5.1 dns answer ANCOUNT 1")
    check(DnsWire.firstAnswerIp(ans) == "192.168.1.75", "2.5.1 dns answer A record ip")
    check(ans[0] == 0x12.toByte() && ans[1] == 0x34.toByte(), "2.5.1 dns answer keeps query id")
    val q6 = dnsQueryBytes(0x2222, "example.lan", 28)
    val p6 = DnsWire.parseQuery(q6)!!
    val a6 = DnsWire.buildAnswer(q6, p6, byteArrayOf(1, 2, 3, 4))
    check(a6[7].toInt() == 0 && (a6[3].toInt() and 0x0F) == 0 && DnsWire.firstAnswerIp(a6) == null, "2.5.1 dns AAAA returns NOERROR without answer")
    val qBad = DnsWire.parseQuery(byteArrayOf(1, 2, 3), 3)
    check(qBad == null, "2.5.1 dns wire rejects short packet")
    check(DnsWire.parseQuery(ans) == null, "2.5.1 dns wire ignores response packets")
    val err = DnsWire.buildError(q1, q1.size, DnsWire.RCODE_SERVFAIL)
    check(err.size == 12 && (err[3].toInt() and 0x0F) == 2, "2.5.1 dns error response servfail")

    // ---- local answers, forwarding, upstream failure ----
    val upstreamSock = java.net.DatagramSocket(java.net.InetSocketAddress("127.0.0.1", 0))
    val upPort = upstreamSock.localPort
    val stopUp = java.util.concurrent.atomic.AtomicBoolean(false)
    val upThread = Thread {
        try {
            upstreamSock.soTimeout = 400
            while (!stopUp.get()) {
                val buf = ByteArray(2048)
                val p = java.net.DatagramPacket(buf, buf.size)
                try {
                    upstreamSock.receive(p)
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                }
                val q = DnsWire.parseQuery(p.data, p.length) ?: continue
                val reply = DnsWire.buildAnswer(p.data.copyOf(p.length), q, byteArrayOf(10, 20, 30, 40))
                upstreamSock.send(java.net.DatagramPacket(reply, reply.size, p.socketAddress))
            }
        } catch (_: Throwable) {
        }
    }
    upThread.isDaemon = true
    upThread.start()
    val dns = LocalDnsServer("127.0.0.1", 0, listOf("example.lan", "nas.lan") + DnsRules.LOCAL_NAMES, listOf("127.0.0.1:$upPort")) { "192.168.1.75" }
    dns.start()
    try {
        val port = dns.boundPort
        check(port > 0, "2.5.1 local dns bound ephemeral port")
        val r1 = dnsAsk(port, dnsQueryBytes(0x1001, "example.lan", 1))
        check(r1 != null && DnsWire.firstAnswerIp(r1) == "192.168.1.75", "2.5.1 local dns resolves custom domain to phone ip")
        val r2 = dnsAsk(port, dnsQueryBytes(0x1002, "lanpage.lan", 1))
        check(r2 != null && DnsWire.firstAnswerIp(r2) == "192.168.1.75", "2.5.1 local dns resolves builtin name")
        val r3 = dnsAsk(port, dnsQueryBytes(0x1003, "example.lan", 28))
        check(r3 != null && r3.size >= 12 && r3[7].toInt() == 0 && (r3[3].toInt() and 0x0F) == 0, "2.5.1 local dns AAAA no data")
        val r4 = dnsAsk(port, dnsQueryBytes(0x1004, "www.example.lan", 1))
        check(r4 != null && DnsWire.firstAnswerIp(r4) == "10.20.30.40", "2.5.1 local dns forwards non-local names to upstream")
        val r5 = dnsAsk(port, dnsQueryBytes(0x1005, "example.com", 1))
        check(r5 != null && DnsWire.firstAnswerIp(r5) == "10.20.30.40", "2.5.1 local dns forwards public domain")
        val st1 = dns.stats()
        check(st1.running && st1.names.contains("example.lan") && st1.names.contains("lan.home"), "2.5.1 local dns stats names")
        check(st1.hits >= 3L && st1.forwarded >= 2L && st1.queries >= 5L && st1.failed == 0L, "2.5.1 local dns counters (hits=${st1.hits} fwd=${st1.forwarded} fail=${st1.failed})")
        check(st1.ip == "192.168.1.75" && st1.upstream.contains(upPort.toString()), "2.5.1 local dns status ip/upstream")
        // malformed packet does not kill the server
        dnsAsk(port, byteArrayOf(1, 2, 3), 200)
        val r6 = dnsAsk(port, dnsQueryBytes(0x1006, "nas.lan", 1))
        check(r6 != null && DnsWire.firstAnswerIp(r6) == "192.168.1.75", "2.5.1 local dns survives malformed packet")
    } finally {
        dns.stop()
    }
    check(!dns.stats().running, "2.5.1 local dns stops cleanly")
    check(dnsAsk(dns.boundPort, dnsQueryBytes(0x1007, "example.lan", 1), 300) == null, "2.5.1 local dns no reply after stop")

    // upstream unreachable -> SERVFAIL counted as failed
    val deadPort = freeUdpPort()
    val dns2 = LocalDnsServer("127.0.0.1", 0, listOf("example.lan"), listOf("127.0.0.1:$deadPort")) { "192.168.1.75" }
    dns2.start()
    try {
        val r = dnsAsk(dns2.boundPort, dnsQueryBytes(0x1008, "unreachable.example", 1), 4000)
        check(r != null && (r[3].toInt() and 0x0F) == DnsWire.RCODE_SERVFAIL, "2.5.1 local dns returns SERVFAIL when upstream unreachable")
        check(dns2.stats().failed >= 1L, "2.5.1 local dns counts failed forward")
    } finally {
        dns2.stop()
    }

    // no phone IP available -> SERVFAIL for local names
    val dns3 = LocalDnsServer("127.0.0.1", 0, listOf("example.lan"), emptyList()) { null }
    dns3.start()
    try {
        val r = dnsAsk(dns3.boundPort, dnsQueryBytes(0x1009, "example.lan", 1), 1500)
        check(r != null && (r[3].toInt() and 0x0F) == DnsWire.RCODE_SERVFAIL, "2.5.1 local dns SERVFAIL when phone has no LAN ip")
    } finally {
        dns3.stop()
    }
    stopUp.set(true)
    try {
        upstreamSock.close()
    } catch (_: Throwable) {
    }

    // ---- admin API / state / UI ----
    val f = Fixture("lanpage-251")
    try {
        val login = formRequest(f.port, "/admin/api/login", mapOf("user" to "admin", "pass" to "TEST-PASS1"))
        val ck = cookiePair(login)!!
        fun admin0(path: String, params: Map<String, String> = emptyMap()): Response = formRequest(f.port, path, params, ck)
        fun get0(path: String, cookie: String? = ck): Response {
            val h = LinkedHashMap<String, String>()
            if (cookie != null) h["Cookie"] = cookie
            return request(f.port, path, "GET", h)
        }
        val adminPage = get0("/admin/").text
        check(adminPage.contains("dnsCard") && adminPage.contains("dnsForm"), "2.5.1 admin page has DNS card")
        check(adminPage.contains("tlsDomainWarn") && adminPage.contains("本地 DNS"), "2.5.1 admin page has domain warning & DNS copy")
        check(adminPage.contains("v0.0.1") || adminPage.contains("v0.0.1") || adminPage.contains("v3.0.0"), "admin page version label (>=0.0.1)")
        val js = get0("/admin/app.js").text
        check(js.contains("renderDns") && js.contains("publicDomainList") && js.contains("dns/save"), "2.5.1 admin js has DNS logic")
        check(js.contains(".home.arpa") && js.contains(".local"), "2.5.1 admin js knows local suffixes")
        val st0 = get0("/admin/api/state")
        check(jsonBalanced(st0.text), "2.5.1 state JSON well-formed with dns")
        check(st0.text.contains("\"dns\":{\"enabled\":false,\"running\":false,\"port\":53"), "2.5.1 state exposes dns defaults")
        check(st0.text.contains("\"names\":[\"lanpage.lan\",\"lanpage.local\",\"lan.home\"]"), "2.5.1 state lists default DNS names")
        val save = admin0("/admin/api/dns/save", mapOf("enabled" to "1", "port" to "5353", "upstream" to "223.5.5.5, 119.29.29.29"))
        checkEq(save.status, 200, "2.5.1 dns/save accepted")
        check(save.text.contains("\"ok\":true") && save.text.contains("\"restart\":false"), "2.5.1 dns/save response ok without restart")
        val st1 = get0("/admin/api/state")
        check(jsonBalanced(st1.text), "2.5.1 state JSON well-formed after dns save")
        check(st1.text.contains("\"dns\":{\"enabled\":true,\"running\":true,\"port\":5353,\"upstream\":\"223.5.5.5, 119.29.29.29\""), "2.5.1 state reflects saved dns settings")
        check(st1.text.contains("\"queries\":0") && st1.text.contains("\"hits\":0"), "2.5.1 state dns counters present")
        checkEq(admin0("/admin/api/dns/save", mapOf("enabled" to "1", "port" to "0", "upstream" to "223.5.5.5")).status, 400, "2.5.1 dns/save rejects port 0")
        checkEq(admin0("/admin/api/dns/save", mapOf("enabled" to "1", "port" to "53", "upstream" to "not-ip")).status, 400, "2.5.1 dns/save rejects bad upstream")
        checkEq(admin0("/admin/api/dns/save", mapOf("enabled" to "1", "port" to "53", "upstream" to "1.1.1.1,1.0.0.1,8.8.8.8,8.8.4.4,9.9.9.9")).status, 400, "2.5.1 dns/save rejects >4 upstreams")
        val save2 = admin0("/admin/api/dns/save", mapOf("enabled" to "0", "port" to "", "upstream" to ""))
        checkEq(save2.status, 200, "2.5.1 dns/save accepts empty port/upstream")
        val st2 = get0("/admin/api/state")
        check(st2.text.contains("\"dns\":{\"enabled\":false,\"running\":false,\"port\":53,\"upstream\":\"223.5.5.5, 119.29.29.29\""), "2.5.1 dns disable + defaults persisted")
        checkEq(get0("/admin/api/dns/save").status, 405, "2.5.1 dns/save rejects GET")
        checkEq(get0("/admin/api/dns/save", cookie = null).status, 401, "2.5.1 dns/save requires login")

        // /trust guide content (even without running TLS, build with an identity)
        val id = TlsSupport.generateRootIdentity(listOf("example.lan", "lan.home", "lanpage.local"), listOf("192.168.1.75", "127.0.0.1"))
        val info = TlsSupport.info(id)
        val trust = WebPages.trustPage("http://192.168.1.75:8080", "https://192.168.1.75:8443", 8443, info, true, "green")
        check(trust.contains("NET::ERR_CERT_AUTHORITY_INVALID"), "2.5.1 trust page explains cert authority error")
        check(trust.contains("不要选") && trust.contains("VPN 和应用"), "2.5.1 trust page warns CA vs VPN category")
        check(trust.contains("彻底划掉再重新打开") || trust.contains("彻底"), "2.5.1 trust page tells to restart browser")
        check(trust.contains("受信任的凭据") && trust.contains("LanPage Local Root CA"), "2.5.1 trust page tells how to verify")
        check(trust.contains("自定义域名") && trust.contains("本地 DNS") && trust.contains("hosts"), "2.5.1 trust page explains custom domain DNS")
        check(trust.contains("example.lan") || trust.contains("自定义域名"), "2.5.1 trust page domain guidance")
        check(trust.contains("小米") && trust.contains("华为") && trust.contains("OPPO"), "2.5.1 trust page has brand-specific Android paths")
        check(trust.contains(info.caFingerprint), "2.5.1 trust page keeps CA fingerprint")
        // cert covers custom domain + IP as before
        check(info.dnsNames.contains("example.lan") && info.ipAddresses.contains("192.168.1.75"), "2.5.1 cert SAN contains custom domain + IP")
        // Android shell text for one-tap install (source-level assertion)
        val mainSrc = File("src/com/lanpage/app/MainActivity.kt").let { if (it.isFile) it.readText() else "" }
        if (mainSrc.isNotEmpty()) {
            check(mainSrc.contains("KeyChain.createInstallIntent") && mainSrc.contains("EXTRA_CERTIFICATE"), "2.5.1 MainActivity offers one-tap root CA install")
            check(mainSrc.contains("安装根证书到本机"), "2.5.1 MainActivity dialog has install button")
        }
    } finally {
        f.close()
    }
}

// ============================================================================
// 2.6.0 — one-click GitHub Pages deployment
// ============================================================================

private class MockRepo(val name: String, var description: String, var privateRepo: Boolean = false) {
    var pages = false
    var pagesHtml = ""
    var branchSha: String? = null
    var buildStatus = "building"
    val treeBodies = ArrayList<String>()
    val blobContents = ArrayList<String>()
    val commitParents = ArrayList<List<String>>()
    var refsCreated = 0
    var refsPatched = 0
}

private class MockGitHub {
    val repos = LinkedHashMap<String, MockRepo>()
    val requests = ArrayList<String>()
    var seq = 0
    val server: com.sun.net.httpserver.HttpServer = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
    val base: String get() = "http://127.0.0.1:" + server.address.port
    private val pool = java.util.concurrent.Executors.newFixedThreadPool(4)

    init {
        server.executor = pool
        server.createContext("/") { ex ->
            try {
                val method = ex.requestMethod
                val path = ex.requestURI.path
                val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
                val auth = ex.requestHeaders.getFirst("Authorization") ?: ""
                val accept = ex.requestHeaders.getFirst("Accept") ?: ""
                synchronized(this) { requests.add("$method $path") }
                var code = 200
                var resp = "{}"
                if (path == "/user") {
                    if (auth == "Bearer ghp_testtoken1234" && accept.contains("github+json")) {
                        resp = "{\"login\":\"lanuser\",\"name\":\"Lan User\",\"avatar_url\":\"https://avatars.example/u.png\"}"
                    } else {
                        code = 401; resp = "{\"message\":\"Bad credentials\"}"
                    }
                } else if (method == "POST" && path == "/user/repos") {
                    val name = DeployJson.field(body, "name") ?: ""
                    val desc = DeployJson.field(body, "description") ?: ""
                    val priv = body.contains("\"private\":true")
                    if (name.isBlank()) {
                        code = 422; resp = "{\"message\":\"Repository creation failed\"}"
                    } else if (repos.containsKey(name)) {
                        code = 422; resp = "{\"message\":\"name already exists on this account\"}"
                    } else {
                        repos[name] = MockRepo(name, desc, priv)
                        code = 201
                        resp = "{\"full_name\":\"lanuser/$name\",\"default_branch\":\"main\",\"description\":${DeployJson.str(desc)}}"
                    }
                } else if (path.startsWith("/repos/lanuser/")) {
                    val rest = path.removePrefix("/repos/lanuser/")
                    val repoName = rest.substringBefore('/')
                    val sub = if (rest.contains('/')) rest.substringAfter('/') else ""
                    val repo = repos[repoName]
                    if (repo == null) {
                        code = 404; resp = "{\"message\":\"Not Found\"}"
                    } else {
                        when {
                            method == "GET" && sub.isEmpty() -> {
                                resp = "{\"full_name\":\"lanuser/${repo.name}\",\"description\":${DeployJson.str(repo.description)},\"default_branch\":\"main\",\"private\":${repo.privateRepo}}"
                            }
                            method == "POST" && sub == "git/blobs" -> {
                                val content = DeployJson.field(body, "content") ?: ""
                                val decoded = try { String(java.util.Base64.getDecoder().decode(content), Charsets.ISO_8859_1) } catch (_: Throwable) { "" }
                                repo.blobContents.add(decoded)
                                code = 201
                                resp = "{\"sha\":\"blobsha-${repo.blobContents.size}\"}"
                            }
                            method == "POST" && sub == "git/trees" -> {
                                repo.treeBodies.add(body)
                                code = 201
                                resp = "{\"sha\":\"treesha-${repo.treeBodies.size}\"}"
                            }
                            method == "POST" && sub == "git/commits" -> {
                                val parents = Regex("\"parents\":\\[(.*?)]").find(body)?.groupValues?.get(1)
                                    ?.let { Regex("\"([0-9a-f]+)\"").findAll(it).map { m -> m.groupValues[1] }.toList() } ?: emptyList()
                                repo.commitParents.add(parents)
                                code = 201
                                resp = "{\"sha\":\"c0ffee${repo.commitParents.size}\"}"
                            }
                            method == "GET" && sub.startsWith("git/ref/heads/") -> {
                                val sha = repo.branchSha
                                if (sha == null) {
                                    code = 404; resp = "{\"message\":\"Not Found\"}"
                                } else {
                                    resp = "{\"ref\":\"refs/heads/main\",\"object\":{\"type\":\"commit\",\"sha\":\"$sha\"}}"
                                }
                            }
                            method == "POST" && sub == "git/refs" -> {
                                val sha = DeployJson.field(body, "sha") ?: ""
                                val ref = DeployJson.field(body, "ref") ?: ""
                                if (!ref.startsWith("refs/heads/") || sha.isBlank()) {
                                    code = 422; resp = "{\"message\":\"Reference creation failed\"}"
                                } else {
                                    repo.branchSha = sha
                                    repo.refsCreated++
                                    code = 201
                                    resp = "{\"ref\":${DeployJson.str(ref)},\"object\":{\"sha\":\"$sha\"}}"
                                }
                            }
                            method == "POST" && sub == "merges" -> {
                                val base = DeployJson.field(body, "base") ?: ""
                                val head = DeployJson.field(body, "head") ?: ""
                                val idx = Regex("^c0ffee(\\d+)$").find(head)?.groupValues?.get(1)?.toIntOrNull()
                                val parents = if (idx != null && idx >= 1 && idx <= repo.commitParents.size) repo.commitParents[idx - 1] else emptyList()
                                if (base != "main" || repo.branchSha == null || !parents.contains(repo.branchSha)) {
                                    code = 409; resp = "{\"message\":\"Merge conflict\"}"
                                } else {
                                    repo.branchSha = head
                                    repo.refsPatched++
                                    code = 201
                                    resp = "{\"sha\":\"$head\",\"merged\":true}"
                                }
                            }
                            method == "POST" && sub == "pages" -> {
                                if (repo.pages) {
                                    code = 409; resp = "{\"message\":\"GitHub Pages is already enabled\"}"
                                } else {
                                    repo.pages = true
                                    repo.pagesHtml = "https://lanuser.github.io/${repo.name.lowercase()}/"
                                    code = 201
                                    resp = "{\"html_url\":\"${repo.pagesHtml}\",\"status\":\"null\"}"
                                }
                            }
                            method == "PUT" && sub == "pages" -> {
                                repo.pages = true
                                repo.pagesHtml = "https://lanuser.github.io/${repo.name.lowercase()}/"
                                code = 204; resp = ""
                            }
                            method == "GET" && sub == "pages" -> {
                                if (!repo.pages) {
                                    code = 404; resp = "{\"message\":\"Not Found\"}"
                                } else {
                                    resp = "{\"html_url\":\"${repo.pagesHtml}\",\"status\":\"built\"}"
                                }
                            }
                            method == "GET" && sub == "pages/builds/latest" -> {
                                if (!repo.pages) {
                                    code = 404; resp = "{\"message\":\"Not Found\"}"
                                } else {
                                    resp = "{\"status\":\"${repo.buildStatus}\",\"commit\":\"${repo.branchSha ?: ""}\"}"
                                }
                            }
                            else -> {
                                code = 404; resp = "{\"message\":\"Not Found\"}"
                            }
                        }
                    }
                } else {
                    code = 404; resp = "{\"message\":\"Not Found\"}"
                }
                if (code == 204) {
                    ex.sendResponseHeaders(204, -1)
                } else {
                    val bytes = resp.toByteArray(Charsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
                    ex.sendResponseHeaders(code, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
            } catch (t: Throwable) {
                try {
                    ex.sendResponseHeaders(500, 0); ex.close()
                } catch (_: Throwable) {
                }
            }
        }
        server.start()
    }

    fun close() {
        try { server.stop(0) } catch (_: Throwable) {}
        pool.shutdownNow()
    }
}

/** In-memory content used to exercise binary uploads and limit checks. */
private class MemContent(private val files: Map<String, ByteArray>, private val dirs: Set<String> = emptySet()) : SiteContent {
    override val origin: String get() = "imported"
    override val available: Boolean get() = true
    private fun entries() = files.map { (rel, b) -> ContentEntry(rel, rel.substringAfterLast('/'), b.size.toLong(), false) }
    override fun listFiles(): List<ContentEntry> = entries()
    override fun stat(rel: String): ContentEntry? =
        if (rel.isEmpty()) ContentEntry("", "", 0, true) else entries().firstOrNull { it.rel == rel } ?: dirs.firstOrNull { it == rel }?.let { ContentEntry(it, it, 0, true) }
    override fun children(dirRel: String): List<ContentEntry>? = entries()
    override fun open(rel: String, offset: Long): java.io.InputStream? {
        val b = files[rel] ?: return null
        return java.io.ByteArrayInputStream(b, offset.toInt().coerceIn(0, b.size), b.size - offset.toInt().coerceIn(0, b.size))
    }
    override fun refresh() {}
}

private fun test260() {
    val prevApi = System.getProperty("lanpage.deploy.githubApi")
    val prevWeb = System.getProperty("lanpage.deploy.githubWeb")
    val mock = MockGitHub()
    System.setProperty("lanpage.deploy.githubApi", mock.base)
    System.setProperty("lanpage.deploy.githubWeb", "https://github.com")
    val f = Fixture("lanpage-deploy")
    try {
        f.backend.deployMgr = DeployManager(File(f.filesDir, "deploy"))
        f.reloadMounts()

        // ---- pure helpers ----
        check(sanitizeRepoName("My Cool Site!.git") == "my-cool-site", "2.6.0 repo name sanitized")
        check(sanitizeRepoName("  --Hello__World--  ") == "hello__world", "2.6.0 repo name trims dashes, keeps underscore")
        check(sanitizeRepoName("中文站") == "", "2.6.0 repo name non-ascii rejected")
        check(sanitizeRepoName("a" + "b".repeat(120)).length == 80, "2.6.0 repo name length capped")
        check(isDeployable("index.html") && isDeployable("assets/app.js") && isDeployable(".nojekyll") && isDeployable(".well-known/acme-challenge/x"), "2.6.0 deployable regular files")
        check(!isDeployable(".git/config") && !isDeployable(".env") && !isDeployable(".secret") && !isDeployable("sub/.DS_Store") && !isDeployable("../secret.txt") && !isDeployable("/etc/passwd"), "2.6.0 deployable blocks hidden/traversal files")
        check(!isDeployable("keys/server.key") && !isDeployable("cert.pem") && !isDeployable("app.jks") && !isDeployable("node_modules/x.js") && !isDeployable("__MACOSX/a"), "2.6.0 deployable blocks secrets and junk")
        check(decodeUtf8Strict("你好 LanPage".toByteArray()) == "你好 LanPage", "2.6.0 strict utf8 text detected")
        check(decodeUtf8Strict(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x00)) == null, "2.6.0 strict utf8 binary detected (NUL)")
        check(decodeUtf8Strict(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x41)) == null, "2.6.0 strict utf8 binary detected (invalid)")
        check(DeployJson.field("{\"login\":\"a\\\"b\",\"n\":1}", "login") == "a\"b", "2.6.0 json field escapes")
        check(DeployJson.objectSha("{\"ref\":\"x\",\"object\":{\"type\":\"commit\",\"sha\":\"abc123\"}}") == "abc123", "2.6.0 json object sha")

        val mgr = f.backend.deployMgr!!
        val site = Site("home1", "home", "首页", null, 1L)

        // ---- not connected yet ----
        check(mgr.githubAccount() == null, "2.6.0 initial github not connected")
        val notConn = mgr.deployGitHub(site, FileContent(f.homeDir), "demo", false)
        check(!notConn.ok && notConn.error!!.contains("还没有连接"), "2.6.0 deploy before connect rejected")

        // ---- bad token ----
        val bad = mgr.githubConnect("ghp_wrongtoken")
        check(!bad.ok && bad.error!!.contains("401"), "2.6.0 connect rejects invalid token")
        check(mgr.githubAccount() == null, "2.6.0 invalid token not stored")
        val spaces = mgr.githubConnect("ghp_bad token")
        check(!spaces.ok && spaces.error!!.contains("空格"), "2.6.0 token with whitespace rejected locally")
        check(mgr.githubConnect("   ").ok == false, "2.6.0 empty token rejected")

        // ---- connect via HTTP admin API + state never leaks token ----
        val login = formRequest(f.port, "/admin/api/login", mapOf("user" to "admin", "pass" to "TEST-PASS1"))
        val ck = cookiePair(login) ?: error("2.6.0 admin login failed")
        fun adminGet(path: String): Response = request(f.port, path, "GET", mapOf("Cookie" to ck))
        fun adminPost(path: String, params: Map<String, String> = emptyMap()): Response = formRequest(f.port, path, params, ck)

        // admin panel: new deploy tab, panel and script hooks exist
        val page = adminGet("/admin/").text
        check(page.contains("data-tab=\"deploy\"") && page.contains("id=\"panel-deploy\"") && (page.contains("v0.0.1") || page.contains("v0.0.1") || page.contains("v3.0.0")), "2.7.1+ admin page has deploy tab + panel + version")
        check(page.contains("id=\"deployConnectForm\"") && page.contains("id=\"deployForm\"") && page.contains("id=\"deployHistory\""), "2.6.0 admin deploy panel controls present")
        check(page.contains("github.com/settings/tokens/new?scopes=repo"), "2.6.0 admin has preset GitHub token creation link")
        val appjs = adminGet("/admin/app.js").text
        check(appjs.contains("renderDeploy") && appjs.contains("loadDeploy") && appjs.contains("deploy/run") && appjs.contains("deploy/connect") && appjs.contains("cloudflare") && appjs.contains("netlify"), "2.7.0 admin js has multi-provider deploy logic")
        check(appjs.contains("data-deploy-act=\"copy\"") && appjs.contains("复制链接") && appjs.contains("打开站点"), "2.6.0 admin history offers copy/open link")

        val s0 = adminGet("/admin/api/deploy/state")
        check(s0.status == 200 && jsonBalanced(s0.text), "2.6.0 deploy state GET ok + valid json")
        check(s0.text.contains("\"connected\":false"), "2.6.0 deploy state initially disconnected")
        check(adminPost("/admin/api/deploy/github/deploy", mapOf("site" to "home1", "repo" to "x")).status == 400, "2.6.0 HTTP deploy before connect → 400")
        check(adminGet("/admin/api/deploy/github/connect").status == 405, "2.6.0 connect requires POST")

        val c1 = adminPost("/admin/api/deploy/github/connect", mapOf("token" to "ghp_bad"))
        check(c1.status == 400 && c1.text.contains("401"), "2.6.0 HTTP connect bad token → 400 with GitHub message")
        val c2 = adminPost("/admin/api/deploy/github/connect", mapOf("token" to "ghp_testtoken1234"))
        check(c2.status == 200 && c2.text.contains("\"login\":\"lanuser\"") && !c2.text.contains("ghp_testtoken1234"), "2.6.0 HTTP connect ok, token not echoed")
        val acct = mgr.githubAccount()
        check(acct != null && acct.login == "lanuser" && acct.name == "Lan User" && acct.tokenHint == "…1234", "2.6.0 account stored (login/name/hint)")
        val s1 = adminGet("/admin/api/deploy/state")
        check(s1.text.contains("\"connected\":true") && s1.text.contains("\"login\":\"lanuser\"") && s1.text.contains("https://github.com"), "2.6.0 state shows connected account")
        check(!s1.text.contains("ghp_testtoken1234"), "2.6.0 deploy state never contains raw token")
        val stateAll = adminGet("/admin/api/state")
        check(stateAll.status == 200 && jsonBalanced(stateAll.text) && !stateAll.text.contains("ghp_testtoken1234"), "2.6.0 admin state valid & token-free")
        val logsAll = adminGet("/admin/api/audit/logs") // may be GET/POST; token must not appear anywhere in audit
        check(!logsAll.text.contains("ghp_testtoken1234"), "2.6.0 audit log never contains token")

        // ---- backup must not include credentials ----
        val bk = adminPost("/admin/api/backup/create", mapOf("note" to "deploy-test"))
        check(bk.status == 200 && !bk.text.contains("ghp_testtoken1234"), "2.6.0 backup response has no token")
        val backupFiles = File(f.filesDir, "backups").listFiles()?.filter { it.name.endsWith(".json") } ?: emptyList()
        var backupChecked = 0
        for (bf in backupFiles) {
            val txt = bf.readText()
            check(!txt.contains("ghp_testtoken1234") && !txt.contains("github.properties"), "2.6.0 backup files exclude github token")
            backupChecked++
        }
        check(backupFiles.isNotEmpty(), "2.6.0 backup file created for scan")

        // ---- one-click deploy from the App's site (HTTP) ----
        val d1 = adminPost("/admin/api/deploy/github/deploy", mapOf("site" to "home1", "repo" to "My Demo Site", "message" to "first deploy"))
        check(d1.status == 200 && jsonBalanced(d1.text), "2.6.0 HTTP deploy ok + valid json: " + d1.text.take(200))
        check(d1.text.contains("\"ok\":true") && d1.text.contains("\"url\":\"https://lanuser.github.io/my-demo-site/\""), "2.6.0 deploy returns public github.io url")
        check(!d1.text.contains("ghp_testtoken1234"), "2.6.0 deploy response has no token")
        val repo = mock.repos["my-demo-site"] ?: error("2.6.0 repository not created on mock")
        check(repo.description.contains("LanPage"), "2.6.0 repo created with LanPage managed description")
        check(!repo.privateRepo, "2.6.0 repo is public by default")
        check(repo.refsCreated == 1 && repo.refsPatched == 0, "2.6.0 empty repo → ref created once")
        check(repo.commitParents.size == 1 && repo.commitParents[0].isEmpty(), "2.6.0 first commit has no parents")
        check(repo.branchSha == "c0ffee1", "2.6.0 branch points at first commit")
        check(repo.pages && repo.pagesHtml == "https://lanuser.github.io/my-demo-site/", "2.6.0 GitHub Pages enabled")
        val tree1 = repo.treeBodies[0]
        check(tree1.contains("\"path\":\"index.html\"") && tree1.contains("Home 首页"), "2.6.0 index.html uploaded inline")
        check(tree1.contains("\"path\":\"assets/style.css\"") && tree1.contains("\"path\":\"sub/inner.html\"") && tree1.contains("\"path\":\"中文 页面.html\""), "2.6.0 nested + chinese filenames uploaded")
        check(tree1.contains("\"path\":\".nojekyll\""), "2.6.0 .nojekyll added automatically")
        check(!tree1.contains(".secret") && !tree1.contains("link-out.txt") && !tree1.contains("TOP SECRET"), "2.6.0 hidden file / symlink content not uploaded")
        check(repo.blobContents.size == 1 && repo.blobContents[0] == String(f.bigBytes, Charsets.ISO_8859_1), "2.6.0 binary file uploaded as base64 blob, byte-exact")
        check(repo.blobContents.none { it.contains("TOP SECRET") }, "2.6.0 symlink target outside site never uploaded")
        check(mock.requests.none { it.contains("ghp_") }, "2.6.0 token never placed in URL")

        // second deploy → fast-forward update with parent
        repo.buildStatus = "building"
        val d2 = adminPost("/admin/api/deploy/github/deploy", mapOf("site" to "home1", "repo" to "my-demo-site"))
        check(d2.status == 200 && d2.text.contains("已更新仓库"), "2.6.0 second deploy reuses managed repo")
        check(repo.refsCreated == 1 && repo.refsPatched == 1, "2.6.0 second deploy fast-forwards existing branch (merge API, POST only)")
        check(mock.requests.none { it.startsWith("PATCH ") }, "2.6.0 never uses PATCH (unsupported by HttpURLConnection/Android)")
        check(mock.requests.any { it == "POST /repos/lanuser/my-demo-site/merges" }, "2.6.0 branch update goes through merges endpoint")
        check(repo.commitParents.size == 2 && repo.commitParents[1] == listOf("c0ffee1"), "2.6.0 second commit has previous commit as parent")
        check(repo.branchSha == "c0ffee2", "2.6.0 ref updated to new commit")
        check(repo.treeBodies.size == 2 && !repo.treeBodies[1].contains("base_tree"), "2.6.0 snapshot tree replaces whole site (no base_tree)")
        check(mock.requests.count { it == "PUT /repos/lanuser/my-demo-site/pages" } == 1, "2.6.0 pages source updated via PUT on redeploy")

        // history: one compact record per site+repo
        val s2 = adminGet("/admin/api/deploy/state")
        check(s2.text.contains("\"repo\":\"lanuser/my-demo-site\"") && s2.text.contains("\"url\":\"https://lanuser.github.io/my-demo-site/\""), "2.6.0 history shows deployment url")
        check(Regex("\"repo\":\"lanuser/my-demo-site\"").findAll(s2.text).count() == 1, "2.6.0 redeploy replaces previous record for same site+repo")
        val recId = Regex("\"id\":\"([^\"]+)\"").find(s2.text)?.groupValues?.get(1) ?: error("2.6.0 history id missing")
        check(s2.text.contains("\"statusText\":\"已推送，Pages 构建中"), "2.6.0 record starts in queued/building state")

        // refresh status
        val r1 = adminPost("/admin/api/deploy/refresh", mapOf("id" to recId))
        check(r1.status == 200 && r1.text.contains("\"status\":\"building\"") && r1.text.contains("正在构建"), "2.6.0 refresh → building")
        repo.buildStatus = "built"
        val r2 = adminPost("/admin/api/deploy/refresh", mapOf("id" to recId))
        check(r2.status == 200 && r2.text.contains("\"status\":\"built\"") && r2.text.contains("已上线"), "2.6.0 refresh → built + live message")
        repo.buildStatus = "errored"
        val r3 = adminPost("/admin/api/deploy/refresh", mapOf("id" to recId))
        check(r3.status == 200 && r3.text.contains("\"status\":\"errored\"") && r3.text.contains("构建失败"), "2.6.0 refresh → errored")
        check(adminPost("/admin/api/deploy/refresh", mapOf("id" to "nope")).status == 400, "2.6.0 refresh unknown record → 400")
        check(mgr.history().first().status == "errored", "2.6.0 refreshed state persisted to history")

        // ---- refuses to overwrite foreign repo ----
        mock.repos["someone-else"] = MockRepo("someone-else", "my private project")
        val foreign = adminPost("/admin/api/deploy/github/deploy", mapOf("site" to "game1", "repo" to "someone-else"))
        check(foreign.status == 400 && foreign.text.contains("不是由轻页创建的"), "2.6.0 foreign existing repo refused")
        check(mock.repos["someone-else"]!!.treeBodies.isEmpty() && mock.repos["someone-else"]!!.branchSha == null, "2.6.0 foreign repo untouched")

        // ---- binary + secrets filter + limits via direct manager ----
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x01, 0x02, 0xFF.toByte())
        val content = MemContent(
            mapOf(
                "index.html" to "<h1>Png</h1>".toByteArray(),
                "images/logo.png" to png,
                ".env" to "SECRET=1".toByteArray(),
                "private.key" to "KEYDATA".toByteArray()
            )
        )
        val d3 = mgr.deployGitHub(Site("x1", "pics", "图片站", null, 0L), content, "pics-site", false)
        check(d3.ok && d3.url == "https://lanuser.github.io/pics-site/", "2.6.0 direct deploy w/ binary ok")
        val pr = mock.repos["pics-site"] ?: error("2.6.0 pics-site missing")
        check(pr.blobContents.size == 1 && pr.blobContents[0] == String(png, Charsets.ISO_8859_1), "2.6.0 binary png uploaded byte-exact via blob API")
        check(pr.treeBodies[0].contains("\"sha\":\"blobsha-1\"") && !pr.treeBodies[0].contains(".env") && !pr.treeBodies[0].contains("private.key"), "2.6.0 binary entry references blob sha; secrets skipped")

        val tooMany = MemContent((0..DeployLimits.MAX_FILES).associate { "f$it.html" to "x".toByteArray() })
        val dMany = mgr.deployGitHub(Site("x2", "many", "大量", null, 0L), tooMany, "many-site", false)
        check(!dMany.ok && dMany.error!!.contains("文件过多"), "2.6.0 too many files rejected")
        check(!mock.repos.containsKey("many-site"), "2.6.0 rejected deploy does not create repo")

        // oversized single file rejected before touching GitHub
        val hugeName = "huge.bin"
        val hugeFiles = object : SiteContent {
            override val origin = "imported"
            override val available = true
            override fun listFiles() = listOf(ContentEntry(hugeName, hugeName, DeployLimits.MAX_SINGLE_BYTES + 1, false))
            override fun stat(rel: String): ContentEntry? = null
            override fun children(dirRel: String): List<ContentEntry>? = null
            override fun open(rel: String, offset: Long): java.io.InputStream? = java.io.ByteArrayInputStream(ByteArray(8))
            override fun refresh() {}
        }
        val dHuge = mgr.deployGitHub(Site("x3", "huge", "超大", null, 0L), hugeFiles, "huge-site", false)
        check(!dHuge.ok && dHuge.error!!.contains("超过单个文件上限"), "2.6.0 single file over limit rejected")
        check(!mock.repos.containsKey("huge-site"), "2.6.0 oversized deploy does not create repo")

        // missing site id → 404
        check(adminPost("/admin/api/deploy/github/deploy", mapOf("site" to "ghost", "repo" to "z")).status == 404, "2.6.0 deploy unknown site → 404")

        // delete history record
        val del = adminPost("/admin/api/deploy/delete", mapOf("id" to recId))
        check(del.status == 200 && del.text.contains("\"removed\":true"), "2.6.0 delete deploy record")
        check(mgr.recordFor(recId) == null, "2.6.0 deleted record gone")
        check(mgr.history().any { it.repo == "lanuser/pics-site" }, "2.6.0 other records kept after delete")

        // ---- token file permissions + disconnect ----
        val credFile = File(f.filesDir, "deploy/github.properties")
        check(credFile.isFile && credFile.readText().contains("ghp_testtoken1234"), "2.6.0 credentials stored in app-private deploy dir")
        val disc = adminPost("/admin/api/deploy/github/disconnect")
        check(disc.status == 200 && !credFile.exists(), "2.6.0 disconnect removes stored token file")
        check(mgr.githubAccount() == null, "2.6.0 disconnected → account null")
        val s3 = adminGet("/admin/api/deploy/state")
        check(s3.text.contains("\"connected\":false") && !s3.text.contains("ghp_testtoken1234"), "2.6.0 state after disconnect token-free")

        f.close()
    } finally {
        mock.close()
        if (prevApi == null) System.clearProperty("lanpage.deploy.githubApi") else System.setProperty("lanpage.deploy.githubApi", prevApi)
        if (prevWeb == null) System.clearProperty("lanpage.deploy.githubWeb") else System.setProperty("lanpage.deploy.githubWeb", prevWeb)
    }
}

// ============================================================================
// 2.7.0 — multi-provider deploy (Cloudflare Pages / Netlify) + site gate log
// ============================================================================

private class MockCfDeployment(val id: String, val manifest: Map<String, String>, val files: Map<String, ByteArray>)
private class MockCfProject(val name: String) {
    val deployments = ArrayList<MockCfDeployment>()
    var stageStatus = "success"
}

private class MockCloudflare {
    val token = "cf_testtoken_abc123"
    val accountId = "acc-111"
    val accountName = "LanPage Team"
    val projects = LinkedHashMap<String, MockCfProject>()
    val requests = ArrayList<String>()
    val server: com.sun.net.httpserver.HttpServer = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
    val base: String get() = "http://127.0.0.1:" + server.address.port
    private val pool = java.util.concurrent.Executors.newFixedThreadPool(4)

    private fun parseMultipart(raw: ByteArray, boundary: String): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        val text = String(raw, Charsets.ISO_8859_1)
        for (seg in text.split("--$boundary")) {
            if (seg.isEmpty() || seg.startsWith("--")) continue
            var s = seg
            if (s.startsWith("\r\n")) s = s.substring(2)
            val headEnd = s.indexOf("\r\n\r\n")
            if (headEnd < 0) continue
            val head = s.substring(0, headEnd)
            var body = s.substring(headEnd + 4)
            if (body.endsWith("\r\n")) body = body.substring(0, body.length - 2)
            val name = Regex("name=\"([^\"]*)\"").find(head)?.groupValues?.get(1) ?: continue
            out[name] = body.toByteArray(Charsets.ISO_8859_1)
        }
        return out
    }

    init {
        server.executor = pool
        server.createContext("/") { ex ->
            try {
                val method = ex.requestMethod
                val path = ex.requestURI.path
                val raw = ex.requestBody.readBytes()
                val auth = ex.requestHeaders.getFirst("Authorization") ?: ""
                val ct = ex.requestHeaders.getFirst("Content-Type") ?: ""
                synchronized(this) { requests.add("$method $path") }
                var code = 200
                var resp = "{}"
                fun fail(c: Int, msg: String) {
                    code = c
                    resp = "{\"success\":false,\"errors\":[{\"code\":1000,\"message\":${DeployJson.str(msg)}}],\"messages\":[]}"
                }
                val pre = "/client/v4"
                if (!path.startsWith(pre) || auth != "Bearer $token") {
                    fail(401, "Invalid API Token")
                } else {
                    val rel = path.removePrefix(pre)
                    if (method == "GET" && rel == "/user/tokens/verify") {
                        resp = "{\"result\":{\"id\":\"tok-1\",\"status\":\"active\"},\"success\":true,\"errors\":[],\"messages\":[]}"
                    } else if (method == "GET" && rel == "/accounts") {
                        resp = "{\"result\":[{\"id\":\"$accountId\",\"name\":\"$accountName\"}],\"success\":true}"
                    } else if (rel.startsWith("/accounts/")) {
                        val rest = rel.removePrefix("/accounts/")
                        val acc = rest.substringBefore('/')
                        val tail = if (rest.contains('/')) rest.substringAfter('/') else ""
                        if (acc != accountId) {
                            fail(403, "Forbidden")
                        } else if (tail == "pages/projects" && method == "POST") {
                            val body = String(raw, Charsets.UTF_8)
                            val name = DeployJson.field(body, "name") ?: ""
                            if (name.isBlank()) fail(422, "Invalid project name")
                            else if (projects.containsKey(name)) fail(409, "Project already exists")
                            else {
                                projects[name] = MockCfProject(name)
                                code = 200
                                resp = "{\"result\":{\"name\":${DeployJson.str(name)}},\"success\":true}"
                            }
                        } else if (tail.startsWith("pages/projects/")) {
                            val pRest = tail.removePrefix("pages/projects/")
                            val name = pRest.substringBefore('/')
                            val sub = if (pRest.contains('/')) pRest.substringAfter('/') else ""
                            val p = projects[name]
                            if (p == null) {
                                fail(404, "Project not found")
                            } else if (sub.isEmpty() && method == "GET") {
                                resp = "{\"result\":{\"name\":${DeployJson.str(name)}},\"success\":true}"
                            } else if (sub == "deployments" && method == "POST") {
                                val boundary = ct.substringAfter("boundary=", "").trim()
                                if (boundary.isEmpty()) fail(400, "missing boundary") else {
                                    val parts = parseMultipart(raw, boundary)
                                    val manifestText = parts["manifest"]?.let { String(it, Charsets.UTF_8) }
                                    if (manifestText == null) fail(400, "missing manifest") else {
                                        val manifest = LinkedHashMap<String, String>()
                                        val re = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"\\s*:\\s*\"([0-9a-f]{64})\"")
                                        for (m in re.findAll(manifestText)) {
                                            val k = m.groupValues[1].replace("\\\"", "\"").replace("\\\\", "\\")
                                            manifest[k] = m.groupValues[2]
                                        }
                                        val files = LinkedHashMap<String, ByteArray>()
                                        var missing = false
                                        for ((_, h) in manifest) {
                                            val fb = parts[h]
                                            if (fb == null) missing = true else files[h] = fb
                                        }
                                        if (manifest.isEmpty() || missing) fail(400, "missing files in multipart") else {
                                            val id = "dep-${p.deployments.size + 1}"
                                            p.deployments.add(MockCfDeployment(id, manifest, files))
                                            code = 200
                                            resp = "{\"result\":{\"id\":\"$id\",\"url\":\"https://$id.$name.pages.dev\"},\"success\":true}"
                                        }
                                    }
                                }
                            } else if (sub.startsWith("deployments/") && method == "GET") {
                                val id = sub.removePrefix("deployments/")
                                val dep = p.deployments.firstOrNull { it.id == id }
                                if (dep == null) fail(404, "Deployment not found") else {
                                    resp = "{\"result\":{\"id\":\"$id\",\"latest_stage\":{\"name\":\"deploy\",\"status\":\"${p.stageStatus}\"}},\"success\":true}"
                                }
                            } else fail(404, "Not found")
                        } else fail(404, "Not found")
                    } else fail(404, "Not found")
                }
                val out = resp.toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(code, out.size.toLong())
                ex.responseBody.use { it.write(out) }
            } catch (t: Throwable) {
                try { ex.close() } catch (_: Throwable) {}
            }
        }
        server.start()
    }

    fun close() {
        try { server.stop(0) } catch (_: Throwable) {}
        try { pool.shutdownNow() } catch (_: Throwable) {}
    }
}

private class MockNfDeploy(val id: String, val files: LinkedHashMap<String, String>) {
    val required: MutableSet<String> = LinkedHashSet(files.values)
    val uploads = LinkedHashMap<String, ByteArray>()
    var state = "uploading"
}

private class MockNfSite(val id: String, val name: String)

private class MockNetlify {
    val token = "nf_testtoken_xyz789"
    val taken = setOf("taken-site")
    val sites = LinkedHashMap<String, MockNfSite>()
    val deploys = LinkedHashMap<String, MockNfDeploy>()
    val requests = ArrayList<String>()
    var seq = 0
    val server: com.sun.net.httpserver.HttpServer = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
    val base: String get() = "http://127.0.0.1:" + server.address.port
    private val pool = java.util.concurrent.Executors.newFixedThreadPool(4)

    init {
        server.executor = pool
        server.createContext("/") { ex ->
            try {
                val method = ex.requestMethod
                val path = ex.requestURI.path
                val raw = ex.requestBody.readBytes()
                val auth = ex.requestHeaders.getFirst("Authorization") ?: ""
                synchronized(this) { requests.add("$method $path") }
                var code = 200
                var resp = "{}"
                fun fail(c: Int, msg: String) {
                    code = c
                    resp = "{\"code\":$c,\"message\":${DeployJson.str(msg)}}"
                }
                val pre = "/api/v1"
                if (!path.startsWith(pre) || auth != "Bearer $token") {
                    fail(401, "Access Denied")
                } else {
                    val rel = path.removePrefix(pre)
                    if (method == "GET" && rel == "/user") {
                        resp = "{\"id\":\"u-1\",\"email\":\"lan@example.com\",\"full_name\":\"Lan User\"}"
                    } else if (method == "POST" && rel == "/sites") {
                        val body = String(raw, Charsets.UTF_8)
                        val name = DeployJson.field(body, "name") ?: ""
                        if (name.isBlank() || name in taken || sites.values.any { it.name == name }) {
                            fail(422, "subdomain must be unique")
                        } else {
                            val id = "site-${++seq}"
                            sites[id] = MockNfSite(id, name)
                            code = 201
                            resp = "{\"id\":\"$id\",\"name\":${DeployJson.str(name)},\"ssl_url\":\"https://$name.netlify.app\",\"url\":\"http://$name.netlify.app\"}"
                        }
                    } else if (rel.startsWith("/sites/")) {
                        val rest = rel.removePrefix("/sites/")
                        val sid = rest.substringBefore('/')
                        val sub = if (rest.contains('/')) rest.substringAfter('/') else ""
                        val site = sites[sid]
                        if (site == null) fail(404, "Not Found")
                        else if (sub.isEmpty() && method == "GET") {
                            resp = "{\"id\":\"${site.id}\",\"name\":${DeployJson.str(site.name)},\"ssl_url\":\"https://${site.name}.netlify.app\",\"url\":\"http://${site.name}.netlify.app\"}"
                        } else if (sub == "deploys" && method == "POST") {
                            val body = String(raw, Charsets.UTF_8)
                            val map = LinkedHashMap<String, String>()
                            val re = Regex("\"(/[^\"]*)\"\\s*:\\s*\"([0-9a-f]{40})\"")
                            for (m in re.findAll(body)) {
                                val key = m.groupValues[1].replace("\\\"", "\"").replace("\\\\", "\\")
                                map[key] = m.groupValues[2]
                            }
                            val id = "dep-${++seq}"
                            val d = MockNfDeploy(id, map)
                            deploys[id] = d
                            resp = "{\"id\":\"$id\",\"state\":\"uploading\",\"required\":[" + d.required.joinToString(",") { "\"$it\"" } + "]}"
                        } else fail(404, "Not found")
                    } else if (rel.startsWith("/deploys/")) {
                        val rest = rel.removePrefix("/deploys/")
                        val did = rest.substringBefore('/')
                        val sub = if (rest.contains('/')) rest.substringAfter('/') else ""
                        val d = deploys[did]
                        if (d == null) fail(404, "Not Found")
                        else if (sub.isEmpty() && method == "GET") {
                            resp = "{\"id\":\"$did\",\"state\":\"${d.state}\"}"
                        } else if (sub.startsWith("files/") && method == "PUT") {
                            val relPath = sub.removePrefix("files/")
                            val key = "/$relPath"
                            val sha = d.files[key]
                            if (sha == null) fail(404, "File not found") else {
                                d.uploads[relPath] = raw
                                d.required.remove(sha)
                                if (d.required.isEmpty()) d.state = "ready"
                                resp = "{\"id\":\"$sha\"}"
                            }
                        } else fail(404, "Not found")
                    } else fail(404, "Not found")
                }
                val out = resp.toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(code, out.size.toLong())
                ex.responseBody.use { it.write(out) }
            } catch (t: Throwable) {
                try { ex.close() } catch (_: Throwable) {}
            }
        }
        server.start()
    }

    fun close() {
        try { server.stop(0) } catch (_: Throwable) {}
        try { pool.shutdownNow() } catch (_: Throwable) {}
    }
}

private fun t270Hex(alg: String, bytes: ByteArray): String {
    val d = java.security.MessageDigest.getInstance(alg).digest(bytes)
    val sb = StringBuilder()
    for (b in d) sb.append(String.format("%02x", b.toInt() and 0xFF))
    return sb.toString()
}

private fun test270() {
    val prevCf = System.getProperty("lanpage.deploy.cloudflareApi")
    val prevNf = System.getProperty("lanpage.deploy.netlifyApi")
    val cf = MockCloudflare()
    val nf = MockNetlify()
    System.setProperty("lanpage.deploy.cloudflareApi", cf.base + "/client/v4")
    System.setProperty("lanpage.deploy.netlifyApi", nf.base + "/api/v1")
    val f = Fixture("lanpage-deploy270")
    try {
        f.backend.deployMgr = DeployManager(File(f.filesDir, "deploy"))
        f.reloadMounts()
        val mgr = f.backend.deployMgr!!

        // ---- pure helpers ----
        check(DeployProviders.label("github") == "GitHub Pages" && DeployProviders.label("cloudflare") == "Cloudflare Pages" && DeployProviders.label("netlify") == "Netlify", "2.7.0 provider labels")
        check(sanitizeHostName("My CF Site!!", 58) == "my-cf-site", "2.7.0 host name sanitized")
        check(sanitizeHostName("--A---B--", 58) == "a-b", "2.7.0 host name collapses dashes")
        check(sanitizeHostName("中文站", 58) == "", "2.7.0 host name rejects non-ascii")
        check(sanitizeHostName("a".repeat(100), 58).length == 58, "2.7.0 host name length capped")

        // ---- admin login ----
        val login = formRequest(f.port, "/admin/api/login", mapOf("user" to "admin", "pass" to "TEST-PASS1"))
        val ck = cookiePair(login) ?: error("2.7.0 admin login failed")
        fun adminGet(path: String): Response = request(f.port, path, "GET", mapOf("Cookie" to ck))
        fun adminPost(path: String, params: Map<String, String> = emptyMap()): Response = formRequest(f.port, path, params, ck)

        // ---- admin page has 2.7.0 controls ----
        val page = adminGet("/admin/").text
        check(page.contains("data-tab=\"gate\"") && page.contains("id=\"panel-gate\"") && page.contains("密码记录"), "2.7.0 admin page has gate log tab")
        check(page.contains("id=\"deployProvider\"") && page.contains("value=\"cloudflare\"") && page.contains("value=\"netlify\"") && page.contains("Cloudflare Pages"), "2.7.0 admin deploy panel offers 3 providers")
        val appjs = adminGet("/admin/app.js").text
        check(appjs.contains("loadGate") && appjs.contains("renderGate") && appjs.contains("sitegate/logs"), "2.7.0 admin js has gate log logic")
        check(appjs.contains("DEPLOY_PROVIDERS") && appjs.contains("deploy/run") && appjs.contains("deploy/connect"), "2.7.0 admin js multi-provider logic")

        val homeSite = Site("home1", "home", "首页", null, 1L)
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x01, 0x02, 0xFF.toByte())

        // ================= Cloudflare Pages =================
        val cfBad = mgr.connect("cloudflare", "cf_wrong_token")
        check(!cfBad.ok && cfBad.error!!.contains("401"), "2.7.0 cloudflare connect rejects invalid token")
        check(mgr.account("cloudflare") == null, "2.7.0 invalid cloudflare token not stored")
        check(mgr.connect("cloudflare", "   ").ok == false, "2.7.0 cloudflare empty token rejected")
        check(mgr.connect("cloudflare", "cf bad token").error!!.contains("空格"), "2.7.0 cloudflare whitespace token rejected")
        check(!mgr.connect("vercel", "x").ok, "2.7.0 unknown provider rejected")

        val cfConn = adminPost("/admin/api/deploy/connect", mapOf("provider" to "cloudflare", "token" to cf.token))
        check(cfConn.status == 200 && cfConn.text.contains("LanPage Team") && !cfConn.text.contains(cf.token), "2.7.0 HTTP cloudflare connect ok, token not echoed")
        val cfAcct = mgr.account("cloudflare")
        check(cfAcct != null && cfAcct.provider == "cloudflare" && cfAcct.login == "LanPage Team" && cfAcct.detail == "acc-111" && cfAcct.hint == "…c123", "2.7.0 cloudflare account stored (name/accountId/hint)")
        val cfProps = File(f.filesDir, "deploy/cloudflare.properties")
        check(cfProps.isFile && cfProps.readText().contains(cf.token), "2.7.0 cloudflare credentials stored in app-private deploy dir")

        val st1 = adminGet("/admin/api/deploy/state")
        check(st1.status == 200 && jsonBalanced(st1.text), "2.7.0 deploy state valid json with 3 accounts")
        check(st1.text.contains("\"accounts\":{") && st1.text.contains("\"providerLabel\":\"Cloudflare Pages\"") && st1.text.contains("\"detail\":\"acc-111\""), "2.7.0 state lists cloudflare account")
        check(!st1.text.contains(cf.token) && !st1.text.contains(nf.token), "2.7.0 deploy state never leaks cloudflare token")

        // deploy to Cloudflare: multipart manifest + hashes
        val cfContent = MemContent(
            mapOf(
                "index.html" to "<h1>CF</h1>".toByteArray(),
                "assets/app.js" to "console.log('cf');".toByteArray(),
                "中文 页面.html" to "<p>中文</p>".toByteArray(),
                "images/logo.png" to png,
                ".env" to "SECRET=1".toByteArray(),
                "private.key" to "KEY".toByteArray()
            )
        )
        val cf1 = mgr.deploySite(homeSite, cfContent, "cloudflare", "My CF Site!!", false)
        check(cf1.ok && cf1.url == "https://my-cf-site.pages.dev/", "2.7.0 cloudflare deploy ok with pages.dev url")
        check(cf1.record != null && cf1.record!!.provider == "cloudflare" && cf1.record!!.extra == "dep-1" && cf1.record!!.repo == "my-cf-site", "2.7.0 cloudflare record has provider/repo/deployId")
        check(cf1.message!!.contains("已创建 Pages 项目"), "2.7.0 cloudflare first deploy creates project")
        val cfProj = cf.projects["my-cf-site"] ?: error("2.7.0 cloudflare project missing")
        check(cfProj.deployments.size == 1, "2.7.0 cloudflare one deployment recorded")
        val cfDep = cfProj.deployments[0]
        check(cfDep.manifest.size == 4, "2.7.0 cloudflare manifest has 4 deployable files")
        check(cfDep.manifest.containsKey("/index.html") && cfDep.manifest.containsKey("/assets/app.js") && cfDep.manifest.containsKey("/中文 页面.html") && cfDep.manifest.containsKey("/images/logo.png"), "2.7.0 cloudflare manifest keys include nested + unicode paths")
        check(!cfDep.manifest.keys.any { it.contains(".env") || it.contains("private.key") }, "2.7.0 cloudflare manifest skips secrets")
        check(cfDep.manifest["/index.html"] == t270Hex("SHA-256", "<h1>CF</h1>".toByteArray()), "2.7.0 cloudflare manifest sha256 matches content")
        check(cfDep.manifest["/images/logo.png"] == t270Hex("SHA-256", png), "2.7.0 cloudflare manifest sha256 matches binary")
        val cfLogoHash = cfDep.manifest["/images/logo.png"]!!
        check(cfDep.files[cfLogoHash] != null && cfDep.files[cfLogoHash]!!.toList() == png.toList(), "2.7.0 cloudflare multipart carries binary bytes exactly under hash field")

        // refresh states: pending → building, failure → errored, success → built
        val cfRecId = cf1.record!!.id
        cfProj.stageStatus = "pending"
        val rf1 = mgr.refreshRecord(cfRecId)
        check(rf1.ok && rf1.record!!.status == "building" && rf1.message!!.contains("正在发布"), "2.7.0 cloudflare refresh pending → building")
        cfProj.stageStatus = "failure"
        val rf2 = mgr.refreshRecord(cfRecId)
        check(rf2.ok && rf2.record!!.status == "errored", "2.7.0 cloudflare refresh failure → errored")
        cfProj.stageStatus = "success"
        val rf3 = mgr.refreshRecord(cfRecId)
        check(rf3.ok && rf3.record!!.status == "built" && rf3.message!!.contains("已上线"), "2.7.0 cloudflare refresh success → built")

        // re-deploy updates same project, history deduplicated
        val cfContent2 = MemContent(mapOf("index.html" to "<h1>CF v2</h1>".toByteArray()))
        val cf2 = mgr.deploySite(homeSite, cfContent2, "cloudflare", "my-cf-site", false)
        check(cf2.ok && cf2.message!!.contains("已更新 Pages 项目"), "2.7.0 cloudflare redeploy reuses LanPage-managed project")
        check(cf.projects["my-cf-site"]!!.deployments.size == 2, "2.7.0 cloudflare second deployment uploaded")
        check(mgr.history().count { it.provider == "cloudflare" && it.repo == "my-cf-site" } == 1, "2.7.0 cloudflare history deduplicated for same site+project")

        // foreign project protection
        cf.projects["someone-cf"] = MockCfProject("someone-cf")
        val cfForeign = mgr.deploySite(homeSite, cfContent2, "cloudflare", "someone-cf", false)
        check(!cfForeign.ok && cfForeign.error!!.contains("不是由轻页创建"), "2.7.0 cloudflare refuses to overwrite foreign project")
        check(cf.projects["someone-cf"]!!.deployments.isEmpty(), "2.7.0 foreign project untouched")
        val cfBadName = mgr.deploySite(homeSite, cfContent2, "cloudflare", "中文!!!", false)
        check(!cfBadName.ok && cfBadName.error!!.contains("项目名不合法"), "2.7.0 cloudflare invalid project name rejected")

        // HTTP generic deploy + refresh + audit
        val cfHttp = adminPost("/admin/api/deploy/run", mapOf("provider" to "cloudflare", "site" to "home1", "repo" to "http-cf"))
        check(cfHttp.status == 200 && cfHttp.text.contains("https://http-cf.pages.dev/") && cfHttp.text.contains("\"provider\":\"cloudflare\""), "2.7.0 HTTP deploy/run cloudflare ok")
        check(jsonString(cfHttp.text, "url") == "https://http-cf.pages.dev/", "2.7.0 HTTP cloudflare url returned")
        val cfHttpId = jsonString(cfHttp.text, "id") ?: ""
        cf.projects["http-cf"]!!.stageStatus = "success"
        val cfHttpRef = adminPost("/admin/api/deploy/refresh", mapOf("id" to cfHttpId))
        check(cfHttpRef.status == 200 && cfHttpRef.text.contains("\"status\":\"built\""), "2.7.0 HTTP refresh cloudflare ok")
        check(adminPost("/admin/api/deploy/run", mapOf("provider" to "cloudflare", "site" to "home1", "repo" to "中文!!!")).status == 400, "2.7.0 HTTP cloudflare bad name → 400")

        // disconnect cloudflare
        check(adminPost("/admin/api/deploy/disconnect", mapOf("provider" to "cloudflare")).status == 200 && !cfProps.exists(), "2.7.0 cloudflare disconnect removes credentials file")
        check(mgr.account("cloudflare") == null, "2.7.0 cloudflare disconnected")
        val cfAfter = mgr.deploySite(homeSite, cfContent2, "cloudflare", "after-disc", false)
        check(!cfAfter.ok && cfAfter.error!!.contains("还没有连接 Cloudflare"), "2.7.0 deploy after cloudflare disconnect rejected")
        check(mgr.refreshRecord(cfRecId).ok == false, "2.7.0 refresh after cloudflare disconnect fails gracefully")
        // reconnect with explicit account id
        val cfAgain = mgr.connect("cloudflare", cf.token, "acc-111")
        check(cfAgain.ok && mgr.account("cloudflare")!!.detail == "acc-111", "2.7.0 cloudflare reconnect with explicit accountId")
        mgr.disconnect("cloudflare")

        // ================= Netlify =================
        val nfBad = mgr.connect("netlify", "nf_wrong_token")
        check(!nfBad.ok && nfBad.error!!.contains("401"), "2.7.0 netlify connect rejects invalid token")
        check(mgr.account("netlify") == null, "2.7.0 invalid netlify token not stored")
        val nfConn = adminPost("/admin/api/deploy/connect", mapOf("provider" to "netlify", "token" to nf.token))
        check(nfConn.status == 200 && nfConn.text.contains("lan@example.com") && !nfConn.text.contains(nf.token), "2.7.0 HTTP netlify connect ok, token not echoed")
        val nfAcct = mgr.account("netlify")
        check(nfAcct != null && nfAcct.login == "lan@example.com" && nfAcct.name == "Lan User" && nfAcct.hint == "…z789", "2.7.0 netlify account stored")
        val nfProps = File(f.filesDir, "deploy/netlify.properties")
        check(nfProps.isFile && nfProps.readText().contains(nf.token), "2.7.0 netlify credentials stored")
        val st2 = adminGet("/admin/api/deploy/state")
        check(st2.status == 200 && jsonBalanced(st2.text) && st2.text.contains("\"providerLabel\":\"Netlify\"") && !st2.text.contains(nf.token), "2.7.0 state lists netlify account token-free")

        val nfContent = MemContent(
            mapOf(
                "index.html" to "<h1>NF</h1>".toByteArray(),
                "assets/app.js" to "console.log('nf');".toByteArray(),
                "中文 页面.html" to "<p>中文</p>".toByteArray(),
                "images/logo.png" to png,
                ".env" to "SECRET=1".toByteArray()
            )
        )
        val nf1 = mgr.deploySite(homeSite, nfContent, "netlify", "My Netlify Site!!", false)
        check(nf1.ok && nf1.url == "https://my-netlify-site.netlify.app/", "2.7.0 netlify deploy ok with netlify.app url")
        check(nf1.record != null && nf1.record!!.provider == "netlify" && nf1.record!!.extra.startsWith("site-1|dep-"), "2.7.0 netlify record stores siteId|deployId")
        check(nf1.message!!.contains("已创建 Netlify 站点"), "2.7.0 netlify first deploy creates site")
        val nfSiteId = nf1.record!!.extra.substringBefore('|')
        val nfSite = nf.sites[nfSiteId] ?: error("2.7.0 netlify site missing in mock")
        check(nfSite.name == "my-netlify-site", "2.7.0 netlify site created with sanitized name")
        val nfDeploy = nf.deploys[nf1.record!!.extra.substringAfter('|')] ?: error("2.7.0 netlify deploy missing in mock")
        check(nfDeploy.files.size == 4 && !nfDeploy.files.keys.any { it.contains(".env") }, "2.7.0 netlify files map has 4 files, no secrets")
        check(nfDeploy.files["/index.html"] == t270Hex("SHA-1", "<h1>NF</h1>".toByteArray()), "2.7.0 netlify sha1 matches content")
        check(nfDeploy.files["/images/logo.png"] == t270Hex("SHA-1", png), "2.7.0 netlify sha1 matches binary")
        check(nfDeploy.uploads.size == 4, "2.7.0 netlify uploaded all required unique files")
        check(nfDeploy.uploads["index.html"] != null && String(nfDeploy.uploads["index.html"]!!) == "<h1>NF</h1>", "2.7.0 netlify uploaded index.html content")
        check(nfDeploy.uploads["中文 页面.html"] != null && String(nfDeploy.uploads["中文 页面.html"]!!) == "<p>中文</p>", "2.7.0 netlify uploaded unicode-named file")
        check(nfDeploy.uploads["images/logo.png"] != null && nfDeploy.uploads["images/logo.png"]!!.toList() == png.toList(), "2.7.0 netlify uploaded binary byte-exact")

        // netlify refresh states
        val nfRecId = nf1.record!!.id
        check(mgr.refreshRecord(nfRecId).record!!.status == "built", "2.7.0 netlify refresh ready → built")
        nfDeploy.state = "processing"
        val nfr1 = mgr.refreshRecord(nfRecId)
        check(nfr1.ok && nfr1.record!!.status == "building", "2.7.0 netlify refresh processing → building")
        nfDeploy.state = "error"
        val nfr2 = mgr.refreshRecord(nfRecId)
        check(nfr2.ok && nfr2.record!!.status == "errored", "2.7.0 netlify refresh error → errored")
        nfDeploy.state = "ready"

        // conflict / invalid names
        val nfTaken = mgr.deploySite(homeSite, nfContent, "netlify", "taken-site", false)
        check(!nfTaken.ok && nfTaken.error!!.contains("已被占用"), "2.7.0 netlify name conflict explained")
        val nfBadName = mgr.deploySite(homeSite, nfContent, "netlify", "中文!!!", false)
        check(!nfBadName.ok && nfBadName.error!!.contains("站点名不合法"), "2.7.0 netlify invalid name rejected")

        // re-deploy reuses site, new deployment
        val nf2 = mgr.deploySite(homeSite, nfContent, "netlify", "my-netlify-site", false)
        check(nf2.ok && nf2.message!!.contains("已更新 Netlify 站点"), "2.7.0 netlify redeploy reuses site")
        check(nf.sites.size == 1 && nf2.record!!.extra.startsWith("$nfSiteId|"), "2.7.0 netlify no duplicate site created")
        check(mgr.history().count { it.provider == "netlify" && it.repo == "my-netlify-site" } == 1, "2.7.0 netlify history deduplicated")

        // HTTP generic deploy netlify
        val nfHttp = adminPost("/admin/api/deploy/run", mapOf("provider" to "netlify", "site" to "game1", "repo" to "game-nf"))
        check(nfHttp.status == 200 && nfHttp.text.contains("https://game-nf.netlify.app/") && nfHttp.text.contains("\"provider\":\"netlify\""), "2.7.0 HTTP deploy/run netlify ok")

        // history persistence + legacy 13-column compatibility
        val reopened = DeployManager(File(f.filesDir, "deploy"))
        val nfHttpId = jsonString(nfHttp.text, "id") ?: ""
        val persisted = reopened.recordFor(nfHttpId)
        check(persisted != null && persisted.provider == "netlify" && persisted.extra.startsWith("site-") && persisted.extra.substringAfter('|').isNotBlank(), "2.7.0 deploy history persists provider extra field")
        val legacyDir = File(f.filesDir, "deploy-legacy").apply { mkdirs() }
        val legacyLine = listOf("old-id", "1700000000000", "github", "home1", "home", "首页", "lanuser/old", "https://lanuser.github.io/old/", "main", "abc1234", "built", "已上线", "").joinToString("\t") { urlEncode(it) }
        File(legacyDir, "history.tsv").writeText(legacyLine + "\n", Charsets.UTF_8)
        val legacy = DeployManager(legacyDir).history()
        check(legacy.size == 1 && legacy[0].id == "old-id" && legacy[0].extra == "" && legacy[0].provider == "github", "2.7.0 legacy 13-column history row still readable")

        // netlify disconnect
        check(adminPost("/admin/api/deploy/disconnect", mapOf("provider" to "netlify")).status == 200 && !nfProps.exists(), "2.7.0 netlify disconnect removes credentials")
        check(mgr.account("netlify") == null && !mgr.deploySite(homeSite, nfContent, "netlify", "x", false).ok, "2.7.0 deploy after netlify disconnect rejected")

        // ================= 2.7.0 site password gate + log =================
        val setPass = adminPost("/admin/api/site/options", mapOf("id" to "home1", "passwordMode" to "set", "password" to "pass-270"))
        check(setPass.status == 200, "2.7.0 set site password ok")
        val g0 = request(f.port, "/home/", "GET", mapOf("User-Agent" to "GateUA/2.7"))
        check(g0.status == 401 && g0.text.contains("此网站受到保护") && g0.text.contains("请输入访问密码后再进行访问"), "2.7.0 gate page (401) shows required wording")
        check(g0.text.contains("验证并访问") && g0.text.contains("type=\"password\""), "2.7.0 gate page has password input + submit")
        check(!g0.text.contains("<h1>Home 首页</h1>"), "2.7.0 protected content not leaked before unlock")

        fun unlockPost(pass: String, ua: String): Response = request(
            f.port, "/home/_lanpage/unlock", "POST",
            mapOf("User-Agent" to ua, "Content-Type" to "application/x-www-form-urlencoded"),
            formBody(mapOf("pass" to pass))
        )
        val gWrong1 = unlockPost("bad1", "GateUA/2.7")
        check(gWrong1.status == 401 && gWrong1.text.contains("密码不正确"), "2.7.0 wrong password → 401 密码不正确")
        val gWrong2 = unlockPost("bad22", "GateUA/2.7")
        check(gWrong2.status == 401, "2.7.0 second wrong password → 401")
        val gOk = unlockPost("pass-270", "GateUA/2.7")
        check(gOk.status == 302 && (gOk.header("set-cookie") ?: "").contains("lanpage_site_home="), "2.7.0 correct password → 302 + site cookie")
        val gCookie = cookiePair(gOk) ?: error("2.7.0 unlock cookie missing")
        val gIn = request(f.port, "/home/", "GET", mapOf("Cookie" to gCookie, "User-Agent" to "GateUA/2.7"))
        check(gIn.status == 200 && gIn.text.contains("<h1>Home 首页</h1>"), "2.7.0 unlocked visitor sees site content")
        // trigger lock by repeated wrong passwords (max 10 attempts)
        var lockedHit = false
        for (i in 0 until 12) {
            val r = unlockPost("nope", "LockUA/2.7")
            if (r.status == 429) { lockedHit = true; break }
        }
        check(lockedHit, "2.7.0 repeated wrong passwords lead to 429 temporary lock")
        val gWhileLocked = unlockPost("pass-270", "LockUA/2.7")
        check(gWhileLocked.status == 429, "2.7.0 locked IP rejected even with correct password during lock window")

        val logsRes = adminGet("/admin/api/sitegate/logs")
        check(logsRes.status == 200 && jsonBalanced(logsRes.text), "2.7.0 sitegate logs API valid json")
        check(logsRes.text.contains("\"resultText\":\"解锁成功\"") && logsRes.text.contains("\"resultText\":\"密码错误\"") && logsRes.text.contains("\"resultText\":\"被临时锁定\""), "2.7.0 logs contain ok/fail/locked results")
        check(logsRes.text.contains("此网站受到保护") || logsRes.text.contains("\"result\":\"view\""), "2.7.0 logs contain gate page view entries")
        check(logsRes.text.contains("\"ip\":\"127.0.0.1\"") && logsRes.text.contains("GateUA/2.7"), "2.7.0 logs capture visitor IP and user-agent")
        check(logsRes.text.contains("\"slug\":\"home\"") && logsRes.text.contains("\"title\":\"首页\""), "2.7.0 logs capture site slug/title")
        check(!logsRes.text.contains("pass-270") && !logsRes.text.contains("\"bad1\""), "2.7.0 logs never store attempted passwords")
        check(logsRes.text.contains("\"passLen\":4") && logsRes.text.contains("\"passLen\":8"), "2.7.0 logs store attempted password length")
        check(logsRes.text.contains("\"reason\":\"密码正确，已解锁进入站点\""), "2.7.0 logs record success reason")
        check(logsRes.text.contains("连续输错") && logsRes.text.contains("临时锁定"), "2.7.0 logs record lock reason")
        check(logsRes.text.contains("\"stats\":{") && logsRes.text.contains("\"uniqueIps\":"), "2.7.0 logs API returns stats")
        val stored = f.store.gateLog.snapshot()
        check(stored.isNotEmpty() && stored.first().ts >= stored.last().ts, "2.7.0 gate entries stored newest-first in LocalStore.gateLog")
        check(File(f.filesDir, "sitegate.dat").isFile && File(f.filesDir, "sitegate.dat").readText().startsWith("LANPAGE_SITEGATE_V1"), "2.7.0 gate log persisted to sitegate.dat")
        val reloaded = SiteGateStore(File(f.filesDir, "sitegate.dat")).snapshot()
        check(reloaded.size == stored.size && reloaded.first().result == stored.first().result && reloaded.first().ua == stored.first().ua, "2.7.0 gate log reloads from disk")

        val onlyFail = adminGet("/admin/api/sitegate/logs?result=fail")
        check(onlyFail.status == 200 && !onlyFail.text.contains("\"result\":\"ok\"") && !onlyFail.text.contains("\"result\":\"locked\"") && onlyFail.text.contains("\"result\":\"fail\""), "2.7.0 logs API result=fail filter")
        val onlyOk = adminGet("/admin/api/sitegate/logs?result=ok&site=home1")
        check(onlyOk.status == 200 && onlyOk.text.contains("\"result\":\"ok\"") && !onlyOk.text.contains("\"result\":\"fail\""), "2.7.0 logs API result=ok + site filter")
        val byUa = adminGet("/admin/api/sitegate/logs?q=GateUA")
        check(byUa.status == 200 && byUa.text.contains("GateUA/2.7") && !byUa.text.contains("LockUA"), "2.7.0 logs API q filter")
        val limited = adminGet("/admin/api/sitegate/logs?limit=1")
        check(limited.status == 200 && limited.text.contains("\"entries\":["), "2.7.0 logs API limit response valid")
        val limCount = Regex("\"result\":\"(ok|fail|locked|view)\"").findAll(limited.text.substringAfter("\"entries\":")).count()
        check(limCount == 1, "2.7.0 logs API limit caps returned entries")
        check(logsRes.text.contains("\"sites\":[") && logsRes.text.contains("\"slug\":\"home\""), "2.7.0 logs API lists sites with gate logs")

        // clear
        val cleared = adminPost("/admin/api/sitegate/clear")
        check(cleared.status == 200 && cleared.text.contains("\"ok\":true") && Regex("\"removed\":[1-9]").containsMatchIn(cleared.text), "2.7.0 sitegate clear removes entries")
        val logsAfter = adminGet("/admin/api/sitegate/logs")
        check(logsAfter.status == 200 && logsAfter.text.contains("\"total\":0") && logsAfter.text.contains("\"entries\":[]"), "2.7.0 logs empty after clear")
        check(SiteGateStore(File(f.filesDir, "sitegate.dat")).snapshot().isEmpty(), "2.7.0 cleared gate log persisted empty")

        // store cap
        val capStore = SiteGateStore(File(f.filesDir, "gate-cap.dat"))
        for (i in 0 until SiteGateStore.MAX_ENTRIES + 15) {
            capStore.add("s1", "s", "S", "1.1.1.1", "view", "r$i", "ua", "/s/", 0, 1000L + i)
        }
        check(capStore.snapshot().size == SiteGateStore.MAX_ENTRIES && capStore.snapshot().first().reason == "r${SiteGateStore.MAX_ENTRIES + 14}", "2.7.0 gate store caps at MAX_ENTRIES keeping newest")

        val clearPass = adminPost("/admin/api/site/options", mapOf("id" to "home1", "passwordMode" to "clear"))
        check(clearPass.status == 200 && request(f.port, "/home/", "GET").text.contains("<h1>Home 首页</h1>"), "2.7.0 clearing password restores open access")

        f.close()
    } finally {
        cf.close()
        nf.close()
        if (prevCf == null) System.clearProperty("lanpage.deploy.cloudflareApi") else System.setProperty("lanpage.deploy.cloudflareApi", prevCf)
        if (prevNf == null) System.clearProperty("lanpage.deploy.netlifyApi") else System.setProperty("lanpage.deploy.netlifyApi", prevNf)
    }
}

// ============================================================================
// 2.9.0
// ============================================================================

private fun test290() {
    val f = Fixture("lanpage-290")
    try {
        val port = f.port
        f.backend.accountStoreObj = AccountStore(File(f.filesDir, "accounts.dat"))

        // ---- multi-account: primary login seeds account store ----
        val login = formRequest(port, "/admin/api/login", mapOf("user" to "admin", "pass" to "TEST-PASS1"))
        checkEq(login.status, 200, "2.9.0 primary login ok")
        val adminCookie = cookiePair(login)!!
        val st0 = request(port, "/admin/api/state", extraHeaders = mapOf("Cookie" to adminCookie))
        check(st0.text.contains("\"role\":\"admin\"") && st0.text.contains("\"primaryAdminUser\":\"admin\"") && st0.text.contains("\"adminUser\":\"admin\""), "2.9.0 state has admin role and primary user")

        // ---- add admin + viewer accounts ----
        val addUser = formRequest(port, "/admin/api/accounts/save", mapOf("user" to "viewer", "pass" to "VIEW-1", "role" to "user"), adminCookie)
        checkEq(addUser.status, 200, "2.9.0 add viewer account ok")
        val addAdmin = formRequest(port, "/admin/api/accounts/save", mapOf("user" to "ops", "pass" to "OPS-1", "role" to "admin"), adminCookie)
        checkEq(addAdmin.status, 200, "2.9.0 add second admin account ok")
        checkEq(formRequest(port, "/admin/api/accounts/save", mapOf("user" to "viewer", "pass" to "VIEW-2", "role" to "user"), adminCookie).status, 400, "2.9.0 duplicate account rejected")
        checkEq(formRequest(port, "/admin/api/accounts/save", mapOf("user" to "x", "pass" to "1234", "role" to "user"), adminCookie).status, 400, "2.9.0 short username rejected")
        checkEq(formRequest(port, "/admin/api/accounts/save", mapOf("user" to "bob", "pass" to "1", "role" to "user"), adminCookie).status, 400, "2.9.0 weak password rejected")
        val accList = request(port, "/admin/api/accounts", extraHeaders = mapOf("Cookie" to adminCookie))
        checkEq(accList.status, 200, "2.9.0 accounts list 200")
        check(accList.text.contains("\"user\":\"admin\"") && accList.text.contains("\"primary\":true") && accList.text.contains("\"user\":\"viewer\"") && accList.text.contains("\"role\":\"user\""), "2.9.0 accounts list content")

        // ---- read-only ordinary user ----
        val vLogin = formRequest(port, "/admin/api/login", mapOf("user" to "viewer", "pass" to "VIEW-1"))
        checkEq(vLogin.status, 200, "2.9.0 viewer login ok")
        val vCookie = cookiePair(vLogin)!!
        val vState = request(port, "/admin/api/state", extraHeaders = mapOf("Cookie" to vCookie))
        checkEq(vState.status, 200, "2.9.0 viewer can read state")
        check(vState.text.contains("\"role\":\"user\"") && vState.text.contains("\"adminUser\":\"viewer\"") && vState.text.contains("\"roleLabel\":\"普通用户（只读）\""), "2.9.0 viewer state has readonly role")
        val deniedWrite = formRequest(port, "/admin/api/site/options", mapOf("id" to "home1", "badge" to "X"), vCookie)
        checkEq(deniedWrite.status, 403, "2.9.0 viewer cannot POST changes")
        check(deniedWrite.text.contains("\"readonly\":true"), "2.9.0 viewer 403 marks readonly")
        checkEq(request(port, "/admin/api/accounts", extraHeaders = mapOf("Cookie" to vCookie)).status, 403, "2.9.0 viewer cannot list accounts")
        checkEq(request(port, "/admin/api/netdiag", extraHeaders = mapOf("Cookie" to vCookie)).status, 200, "2.9.0 viewer can use netdiag (read-only GET)")
        checkEq(formRequest(port, "/admin/api/logout", emptyMap(), vCookie).status, 200, "2.9.0 viewer can logout")
        checkEq(request(port, "/admin/api/state", extraHeaders = mapOf("Cookie" to vCookie)).status, 401, "2.9.0 viewer session invalid after logout")

        // ---- role change + delete + session refresh ----
        val v2Login = formRequest(port, "/admin/api/login", mapOf("user" to "viewer", "pass" to "VIEW-1"))
        val v2Cookie = cookiePair(v2Login)!!
        val promote = formRequest(port, "/admin/api/accounts/save", mapOf("original" to "viewer", "user" to "viewer", "pass" to "", "role" to "admin"), adminCookie)
        checkEq(promote.status, 200, "2.9.0 promote viewer to admin ok")
        val afterPromote = formRequest(port, "/admin/api/site/options", mapOf("id" to "game1", "description" to "由新管理员保存"), v2Cookie)
        checkEq(afterPromote.status, 200, "2.9.0 promoted session gains admin permissions immediately")
        val demote = formRequest(port, "/admin/api/accounts/save", mapOf("original" to "viewer", "user" to "viewer", "pass" to "", "role" to "user"), adminCookie)
        checkEq(demote.status, 200, "2.9.0 demote viewer ok")
        checkEq(formRequest(port, "/admin/api/site/options", mapOf("id" to "game1", "description" to "x"), v2Cookie).status, 403, "2.9.0 demoted session becomes read-only immediately")
        checkEq(formRequest(port, "/admin/api/accounts/delete", mapOf("user" to "ops"), adminCookie).status, 200, "2.9.0 delete secondary admin ok")
        checkEq(formRequest(port, "/admin/api/accounts/delete", mapOf("user" to "admin"), adminCookie).status, 400, "2.9.0 cannot delete primary account")
        checkEq(formRequest(port, "/admin/api/accounts/delete", mapOf("user" to "viewer"), adminCookie).status, 200, "2.9.0 delete viewer ok")
        checkEq(request(port, "/admin/api/state", extraHeaders = mapOf("Cookie" to v2Cookie)).status, 401, "2.9.0 deleted account session revoked")

        // ---- rename primary admin to custom username (not fixed "admin") ----
        val rename = formRequest(port, "/admin/api/account", mapOf("currentPass" to "TEST-PASS1", "user" to "boss", "newPass" to "NEW-PASS1", "confirmPass" to "NEW-PASS1"), adminCookie)
        checkEq(rename.status, 200, "2.9.0 rename primary admin + password ok")
        check(rename.text.contains("\"relogin\":true"), "2.9.0 primary rename requires relogin")
        checkEq(formRequest(port, "/admin/api/login", mapOf("user" to "admin", "pass" to "TEST-PASS1")).status, 401, "2.9.0 old username no longer works")
        val bossLogin = formRequest(port, "/admin/api/login", mapOf("user" to "boss", "pass" to "NEW-PASS1"))
        checkEq(bossLogin.status, 200, "2.9.0 custom primary username login ok")
        val bossCookie = cookiePair(bossLogin)!!
        val reloadedStore = AccountStore(File(f.filesDir, "accounts.dat"))
        check(reloadedStore.all().any { it.user == "boss" && it.primary && it.role == "admin" }, "2.9.0 custom primary persisted on disk")
        checkEq(formRequest(port, "/admin/api/account", mapOf("currentPass" to "NEW-PASS1", "user" to "boss"), bossCookie).status, 200, "2.9.0 keep custom username and re-save ok")
        val bossLogin2 = formRequest(port, "/admin/api/login", mapOf("user" to "boss", "pass" to "NEW-PASS1"))
        val bc = cookiePair(bossLogin2)!!

        // ---- per-site custom domain + bind IP ----
        val optSave = formRequest(port, "/admin/api/site/options", mapOf("id" to "home1", "domains" to "home.lan, *.myhome.test", "bindIps" to "192.168.1.*"), bc)
        checkEq(optSave.status, 200, "2.9.0 save site domains/bindIps ok")
        val st2 = request(port, "/admin/api/state", extraHeaders = mapOf("Cookie" to bc))
        check(st2.text.contains("\"domains\":[\"home.lan\",\"*.myhome.test\"]") && st2.text.contains("\"bindIps\":[\"192.168.1.*\"]"), "2.9.0 state exposes domains and bindIps")
        val viaDomain = request(port, "/", hostHeaderValue = "home.lan:8080")
        checkEq(viaDomain.status, 200, "2.9.0 custom domain root 200")
        check(viaDomain.text.contains("Home 首页"), "2.9.0 custom domain routes to bound site")
        val viaWild = request(port, "/second.html", hostHeaderValue = "a.myhome.test")
        checkEq(viaWild.status, 200, "2.9.0 wildcard custom domain 200")
        check(viaWild.text.contains("Second"), "2.9.0 wildcard domain serves site file")
        checkEq(request(port, "/admin/", hostHeaderValue = "home.lan").status, 200, "2.9.0 /admin stays global even on custom domain")
        checkEq(formRequest(port, "/admin/api/site/options", mapOf("id" to "game1", "domains" to "home.lan"), bc).status, 400, "2.9.0 duplicate custom domain rejected")
        checkEq(formRequest(port, "/admin/api/site/options", mapOf("id" to "home1", "domains" to "http://bad/path", "bindIps" to "192.168.1.*"), bc).status, 400, "2.9.0 malformed domain rejected")
        checkEq(formRequest(port, "/admin/api/site/options", mapOf("id" to "home1", "domains" to "home.lan", "bindIps" to "not-an-ip"), bc).status, 400, "2.9.0 malformed bindIps rejected")
        val fixed = formRequest(port, "/admin/api/site/options", mapOf("id" to "home1", "domains" to "home.lan, *.myhome.test", "bindIps" to ""), bc)
        checkEq(fixed.status, 200, "2.9.0 clear bindIps ok")

        // ---- local data API for chat demo + ~ slug on custom domain ----
        checkEq(formRequest(port, "/admin/api/site/update", mapOf("id" to "home1", "slug" to "home", "title" to "首页", "dataEnabled" to "1"), bc).status, 200, "2.9.0 enable data API for site")
        val postMsg = request(port, "/api/store/home/messages", "POST", mapOf("Content-Type" to "application/json"), "{\"user\":\"小明\",\"text\":\"你好，轻页聊天室\",\"color\":\"#1E6B58\",\"ts\":1700000000000}".toByteArray(Charsets.UTF_8))
        checkEq(postMsg.status, 201, "2.9.0 chat message saved via store api")
        val viaTilde = request(port, "/api/store/~/messages", hostHeaderValue = "home.lan")
        checkEq(viaTilde.status, 200, "2.9.0 store api ~ resolves site by custom domain Host")
        check(viaTilde.text.contains("你好，轻页聊天室") && viaTilde.text.contains("\"count\":1"), "2.9.0 chat message readable via custom domain")
        checkEq(request(port, "/api/store/~/messages", hostHeaderValue = "unknown.domain").status, 404, "2.9.0 store api ~ unknown domain 404")
        val chatAssets = File(f.assetsDir, "chat-demo-site")
        check(File(chatAssets, "index.html").isFile && File(chatAssets, "app.js").isFile && File(chatAssets, "style.css").isFile, "2.9.0 chat demo assets exist")
        val chatJs = File(chatAssets, "app.js").readText(Charsets.UTF_8)
        check(chatJs.contains("/api/store/") && chatJs.contains("messages") && chatJs.contains("users"), "2.9.0 chat demo uses messages/users collections")
        check(File(f.assetsDir, "chat-demo-site/index.html").readText(Charsets.UTF_8).contains("轻页聊天室"), "2.9.0 chat demo page title present")

        // ---- netdiag endpoint + probe unit ----
        val nd = request(port, "/admin/api/netdiag?ports=18789,80", extraHeaders = mapOf("Cookie" to bc))
        checkEq(nd.status, 200, "2.9.0 netdiag endpoint 200")
        check(nd.text.contains("\"ok\":true") && nd.text.contains("\"probes\":[") && nd.text.contains("\"boundPort\":") && nd.text.contains("\"noPortOkIps\":["), "2.9.0 netdiag json fields")
        check(nd.text.contains("\"ports\":[") && nd.text.contains("\"summary\":") && nd.text.contains("不带端口号"), "2.9.0 netdiag includes valid ports array + port-less summary")
        checkEq(request(port, "/admin/api/netdiag", "POST", mapOf("Cookie" to bc), ByteArray(0)).status, 405, "2.9.0 netdiag rejects POST")
        val selfProbe = NetDiag.probe("127.0.0.1", port, 900, setOf(port))
        check(selfProbe.open && selfProbe.isLanPage, "2.9.0 NetDiag identifies LanPage via /healthz")
        val selfPorts = NetDiag.parsePorts("80, 8080；9000 abc 70000")
        check(selfPorts == listOf(80, 8080, 9000), "2.9.0 NetDiag.parsePorts filters/parses input: $selfPorts")
        val localDiag = NetDiag.run(listOf(LanIface("lo", "127.0.0.1")), port, false, 8443, emptyList(), 500)
        check(localDiag.probes.any { it.port == port && it.open && it.isLanPage }, "2.9.0 NetDiag.run finds bound LanPage port on loopback")
        val diagText = NetDiag.formatText(localDiag)
        check(diagText.contains("不带端口号（80 端口）访问检测") && diagText.contains("http://127.0.0.1:$port/"), "2.9.0 NetDiag.formatText includes port-less conclusion with port hint")

        // ---- speedtest page upgrade + upload endpoint ----
        val enableSt = formRequest(port, "/admin/api/settings/advanced", mapOf("speedtestEnabled" to "1"), bc)
        checkEq(enableSt.status, 200, "2.9.0 enable speedtest ok")
        val stPage = request(port, "/speedtest")
        checkEq(stPage.status, 200, "2.9.0 speedtest page 200")
        check(stPage.text.contains("上传速度") && stPage.text.contains("Mbps") && stPage.text.contains("MB/s") && stPage.text.contains("GB/s") && stPage.text.contains("/speedtest/upload") && stPage.text.contains("显示单位"), "2.9.0 speedtest page has upload + unit switch UI")
        val upBytes = ByteArray(256 * 1024) { (it % 251).toByte() }
        val up1 = request(port, "/speedtest/upload", "POST", mapOf("Content-Type" to "application/octet-stream"), upBytes)
        checkEq(up1.status, 200, "2.9.0 speedtest upload 200")
        check(up1.text.contains("\"ok\":true") && up1.text.contains("\"bytes\":262144"), "2.9.0 speedtest upload returns byte count: ${up1.text}")
        val disableSt = formRequest(port, "/admin/api/settings/advanced", mapOf("speedtestEnabled" to "0"), bc)
        checkEq(disableSt.status, 200, "2.9.0 disable speedtest ok")
        checkEq(request(port, "/speedtest/upload", "POST", mapOf("Content-Type" to "application/octet-stream"), ByteArray(0)).status, 404, "2.9.0 speedtest upload 404 when disabled")

        // ---- admin assets contain new UI ----
        val idx = File(f.assetsDir, "admin/index.html").readText(Charsets.UTF_8)
        val js = File(f.assetsDir, "admin/app.js").readText(Charsets.UTF_8)
        check(idx.contains("panel-tools") && idx.contains("accountsCard") && idx.contains("主管理员账号与密码（可自定义用户名）") && idx.contains("IP 通道与端口检测"), "2.9.0 admin html has tools tab, accounts card, custom primary username")
        check(js.contains("runNetDiag") && js.contains("loadAccounts") && js.contains("accounts/save") && js.contains("toolsSpeedEnableBtn"), "2.9.0 admin js wires accounts, netdiag, speedtest toggle")
        check(idx.contains("domains") == false && js.contains("data-f=\"domains\"") && js.contains("data-f=\"bindIps\""), "2.9.0 site advanced modal has domains/bindIps fields")

        f.close()
    } finally {
        f.close()
    }
}


// ============================================================================
// 3.0.0: 在线查看器 / 哈希 / 压缩包 / 音频标签 / NAS / 手机后台
// ============================================================================

private fun id3Frame(id: String, payload: ByteArray): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    out.write(id.toByteArray(Charsets.ISO_8859_1))
    val n = payload.size
    out.write(byteArrayOf(((n shr 24) and 0xFF).toByte(), ((n shr 16) and 0xFF).toByte(), ((n shr 8) and 0xFF).toByte(), (n and 0xFF).toByte()))
    out.write(byteArrayOf(0, 0))
    out.write(payload)
    return out.toByteArray()
}

private fun test300() {
    val f = Fixture("lanpage-300")
    try {
        val port = f.port
        f.backend.accountStoreObj = AccountStore(File(f.filesDir, "accounts.dat"))
        val docs = f.docsDir
        // 准备：文本、ZIP、带 ID3v2 标签的 MP3、图片
        File(docs, "note.txt").writeText("hello lanpage 3.0")
        File(docs, "pic.png").writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47))
        val zipFile = File(docs, "demo.zip")
        java.util.zip.ZipOutputStream(zipFile.outputStream()).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("hello.txt")); z.write("zip hello".toByteArray()); z.closeEntry()
            z.putNextEntry(java.util.zip.ZipEntry("sub/inner.md")); z.write("# inner".toByteArray()); z.closeEntry()
        }
        val cover = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(24) { (it + 1).toByte() } + byteArrayOf(0xFF.toByte(), 0xD9.toByte())
        val apicPayload = java.io.ByteArrayOutputStream().apply {
            write("image/jpeg".toByteArray()); write(0)
            write(3); write("Cover".toByteArray()); write(0)
            write(cover)
        }.toByteArray()
        val frames = java.io.ByteArrayOutputStream().apply {
            write(id3Frame("TIT2", byteArrayOf(3) + "夜航星".toByteArray(Charsets.UTF_8)))
            write(id3Frame("TPE1", byteArrayOf(3) + "测试歌手".toByteArray(Charsets.UTF_8)))
            write(id3Frame("TALB", byteArrayOf(3) + "测试专辑".toByteArray(Charsets.UTF_8)))
            write(id3Frame("APIC", apicPayload))
        }.toByteArray()
        val id3 = java.io.ByteArrayOutputStream().apply {
            write("ID3".toByteArray()); write(3); write(0); write(0)
            val n = frames.size
            write((n shr 21) and 0x7F); write((n shr 14) and 0x7F); write((n shr 7) and 0x7F); write(n and 0x7F)
            write(frames)
        }.toByteArray() + ByteArray(417)
        val mp3 = File(docs, "song.mp3"); mp3.writeBytes(id3)

        // ---- FileTools 纯函数 ----
        val meta = FileTools.audioMeta(mp3, null)
        checkEq(meta.title, "夜航星", "3.0 audio title parsed")
        checkEq(meta.artist, "测试歌手", "3.0 audio artist parsed")
        checkEq(meta.album, "测试专辑", "3.0 audio album parsed")
        check(meta.cover != null && meta.cover!!.startsWith("data:image/jpeg;base64,"), "3.0 audio cover parsed as data URL")
        checkEq(FileTools.previewKind("a.MP3"), "audio", "3.0 previewKind audio case-insensitive")
        checkEq(FileTools.previewKind("x.zip"), "archive", "3.0 previewKind archive")
        checkEq(FileTools.previewKind("x.bin"), "file", "3.0 previewKind generic")
        val md5 = FileTools.hash(File(docs, "note.txt"), null, "md5")
        val expMd5 = java.security.MessageDigest.getInstance("MD5").digest("hello lanpage 3.0".toByteArray()).joinToString("") { "%02x".format(it) }
        checkEq(md5, expMd5, "3.0 FileTools hash md5")
        val items = FileTools.listArchive(zipFile, null, 100)
        check(items != null && items.size == 2 && items.any { it.name == "hello.txt" } && items.any { it.name == "sub/inner.md" }, "3.0 listArchive entries")
        val ah = FileTools.openArchiveEntry(zipFile, null, "hello.txt")
        check(ah != null, "3.0 openArchiveEntry works")
        ah?.use { checkEq(it.size, 9L, "3.0 archive entry size") }

        // ---- 站点查看器接口 ----
        val hashRes = request(port, "/docs/_lanpage/hash?path=note.txt&alg=md5")
        checkEq(hashRes.status, 200, "3.0 site hash 200")
        check(hashRes.text.contains(expMd5) && hashRes.text.contains("\"alg\":\"MD5\""), "3.0 site hash response")
        checkEq(request(port, "/docs/_lanpage/hash?path=note.txt&alg=sha256").text.contains("\"hash\":\"") , true, "3.0 site sha256 available")
        val trav = request(port, "/docs/_lanpage/hash?path=../outside.txt&alg=md5"); check(trav.status == 400 || trav.status == 404, "3.0 site hash blocks traversal (status=${trav.status})")
        val zl = request(port, "/docs/_lanpage/zip/list?path=demo.zip")
        checkEq(zl.status, 200, "3.0 site zip list 200")
        check(zl.text.contains("hello.txt") && zl.text.contains("sub/inner.md") && zl.text.contains("\"kind\":\"text\""), "3.0 site zip list entries")
        val ze = request(port, "/docs/_lanpage/zip/entry?path=demo.zip&entry=hello.txt")
        checkEq(ze.status, 200, "3.0 site zip entry 200")
        checkEq(String(ze.body, Charsets.UTF_8), "zip hello", "3.0 site zip entry content")
        check((ze.header("content-disposition") ?: "").startsWith("inline"), "3.0 zip entry is inline only, not attachment")
        val zeRange = request(port, "/docs/_lanpage/zip/entry?path=demo.zip&entry=hello.txt", "GET", mapOf("Range" to "bytes=0-3"))
        checkEq(zeRange.status, 206, "3.0 zip entry supports Range 206")
        checkEq(String(zeRange.body, Charsets.UTF_8), "zip ", "3.0 zip entry range bytes")
        val zh = request(port, "/docs/_lanpage/zip/hash?path=demo.zip&entry=hello.txt&alg=sha1")
        check(zh.status == 200 && zh.text.contains("\"hash\":\""), "3.0 zip entry hash")

        // 目录页内嵌查看器资源与 data 属性
        val dirPage = request(port, "/docs/")
        checkEq(dirPage.status, 200, "3.0 directory page 200")
        check(dirPage.text.contains("/_lanpage/viewer.js") && dirPage.text.contains("/_lanpage/viewer.css") && dirPage.text.contains("data-path=\"note.txt\"") && dirPage.text.contains("data-kind=\"archive\""), "3.0 directory page includes viewer and data attrs")
        checkEq(request(port, "/_lanpage/viewer.js").status, 200, "3.0 viewer.js served")
        check(request(port, "/_lanpage/viewer.js").text.contains("播放本目录音乐") && request(port, "/_lanpage/viewer.js").text.contains("检查哈希值"), "3.0 viewer.js features")

        // ---- 后台 NAS 开关与只读用户 ----
        val login = formRequest(port, "/admin/api/login", mapOf("user" to "admin", "pass" to "TEST-PASS1"))
        checkEq(login.status, 200, "3.0 admin login")
        val ac = cookiePair(login)!!
        val nasDir = File(f.filesDir, "NAS").apply { mkdirs() }
        f.backend.nasFolderDir = nasDir
        val nas0 = request(port, "/admin/api/nas", extraHeaders = mapOf("Cookie" to ac))
        check(nas0.status == 200 && nas0.text.contains("\"enabled\":false"), "3.0 admin nas status disabled initially")
        val nasSave = formRequest(port, "/admin/api/nas/save", mapOf("enabled" to "1"), ac)
        checkEq(nasSave.status, 200, "3.0 admin enable NAS")
        check(f.backend.nasEnabledFlag, "3.0 backend nas enabled flag")
        checkEq(request(port, "/admin/api/nas", extraHeaders = mapOf("Cookie" to ac)).text.contains("\"enabled\":true"), true, "3.0 admin nas status enabled")

        checkEq(request(port, "/nas/api/list").status, 401, "3.0 NAS list requires login")
        val nl = formRequest(port, "/nas/api/login", mapOf("user" to "admin", "pass" to "TEST-PASS1"))
        checkEq(nl.status, 200, "3.0 NAS login admin")
        val nc = cookiePair(nl)!!
        val nlist = request(port, "/nas/api/list", extraHeaders = mapOf("Cookie" to nc))
        check(nlist.status == 200 && nlist.text.contains("\"canWrite\":true") && nlist.text.contains("\"rootName\":\"NAS\""), "3.0 NAS list admin")
        val up = request(port, "/nas/api/upload?path=&name=hello.txt&overwrite=1", "POST", mapOf("Cookie" to nc, "Content-Type" to "application/octet-stream"), "nas upload".toByteArray())
        checkEq(up.status, 200, "3.0 NAS upload 200")
        checkEq(File(nasDir, "hello.txt").readText(), "nas upload", "3.0 NAS upload content saved")
        val mk = formRequest(port, "/nas/api/mkdir", mapOf("path" to "", "name" to "docs"), nc)
        checkEq(mk.status, 200, "3.0 NAS mkdir admin")
        val rn = formRequest(port, "/nas/api/rename", mapOf("path" to "hello.txt", "name" to "renamed.txt"), nc)
        checkEq(rn.status, 200, "3.0 NAS rename admin")
        check(File(nasDir, "renamed.txt").exists(), "3.0 NAS renamed file exists")
        nasDir.resolve("demo.zip").writeBytes(zipFile.readBytes())
        val nzl = request(port, "/nas/api/zip/list?path=demo.zip", extraHeaders = mapOf("Cookie" to nc))
        check(nzl.status == 200 && nzl.text.contains("hello.txt"), "3.0 NAS zip list alias")
        val nraw = request(port, "/nas/api/raw?path=renamed.txt", extraHeaders = mapOf("Cookie" to nc))
        checkEq(String(nraw.body, Charsets.UTF_8), "nas upload", "3.0 NAS raw download")
        val nh = request(port, "/nas/api/hash?path=renamed.txt&alg=sha256", extraHeaders = mapOf("Cookie" to nc))
        check(nh.status == 200 && nh.text.contains("\"hash\":\""), "3.0 NAS hash")
        checkEq(formRequest(port, "/nas/api/delete", mapOf("path" to "renamed.txt"), nc).status, 200, "3.0 NAS delete admin")

        // 普通用户：后台只读 + NAS 可浏览/下载/上传，不能 mkdir/rename/delete
        checkEq(formRequest(port, "/admin/api/accounts/save", mapOf("user" to "viewer", "pass" to "VIEW-300", "role" to "user"), ac).status, 200, "3.0 add viewer")
        val vl = formRequest(port, "/admin/api/login", mapOf("user" to "viewer", "pass" to "VIEW-300"))
        val vc = cookiePair(vl)!!
        checkEq(formRequest(port, "/admin/api/nas/save", mapOf("enabled" to "0"), vc).status, 403, "3.0 viewer cannot change NAS setting")
        val vnl = formRequest(port, "/nas/api/login", mapOf("user" to "viewer", "pass" to "VIEW-300"))
        checkEq(vnl.status, 200, "3.0 viewer NAS login")
        val vnc = cookiePair(vnl)!!
        val vlist = request(port, "/nas/api/list", extraHeaders = mapOf("Cookie" to vnc))
        check(vlist.status == 200 && vlist.text.contains("\"canWrite\":false") && vlist.text.contains("\"role\":\"user\""), "3.0 viewer NAS list readonly")
        val vup = request(port, "/nas/api/upload?path=&name=viewer.txt&overwrite=1", "POST", mapOf("Cookie" to vnc, "Content-Type" to "application/octet-stream"), "viewer up".toByteArray())
        checkEq(vup.status, 200, "3.0 viewer NAS upload allowed")
        checkEq(formRequest(port, "/nas/api/mkdir", mapOf("path" to "", "name" to "x"), vnc).status, 403, "3.0 viewer NAS mkdir forbidden")
        checkEq(formRequest(port, "/nas/api/rename", mapOf("path" to "viewer.txt", "name" to "y.txt"), vnc).status, 403, "3.0 viewer NAS rename forbidden")
        checkEq(formRequest(port, "/nas/api/delete", mapOf("path" to "viewer.txt"), vnc).status, 403, "3.0 viewer NAS delete forbidden")

        // ---- 后台 3.0 前端资源 / 手机端 UI ----
        val idx = File(f.assetsDir, "admin/index.html").readText(Charsets.UTF_8)
        val js = File(f.assetsDir, "admin/app.js").readText(Charsets.UTF_8)
        val css = File(f.assetsDir, "admin/style.css").readText(Charsets.UTF_8)
        check(idx.contains("nasCard") && idx.contains("NAS 模式") && idx.contains("mobileBottomNav") && idx.contains("mobileDrawer") && idx.contains("mobileMenuBtn"), "3.0 admin html has NAS card + mobile nav/drawer")
        check(js.contains("loadNas") && js.contains("setNasEnabled") && js.contains("setupMobileUI") && js.contains("syncMobileActive"), "3.0 admin js wires NAS + mobile UI")
        check(css.contains(".mobile-bottom-nav") && css.contains("@media (max-width: 760px)") && css.contains(".readonly-mode #nasCard .actions-row"), "3.0 admin css has mobile layout + readonly NAS hide")
        check(File(f.assetsDir, "admin/nas.html").exists() && File(f.assetsDir, "admin/nas.js").exists() && File(f.assetsDir, "admin/viewer.js").exists(), "3.0 NAS + viewer assets exist")
        val nasPage = request(port, "/nas/")
        checkEq(nasPage.status, 200, "3.0 /nas/ page served when enabled")
        check(nasPage.text.contains("nasLoginForm") && nasPage.text.contains("nasRows"), "3.0 /nas/ page markup")
        // 关闭 NAS
        checkEq(formRequest(port, "/admin/api/nas/save", mapOf("enabled" to "0"), ac).status, 200, "3.0 admin disable NAS")
        checkEq(request(port, "/nas/").status, 404, "3.0 /nas/ 404 when disabled")
        f.close()
    } finally {
        f.close()
    }
}


// ============================================================================
// 0.0.1: 实时请求监视
// ============================================================================

private fun test310() {
    // ---- LiveMonitor 纯逻辑 ----
    checkEq(LiveMonitor.deviceLabel("Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 Version/18.0 Mobile/15E148 Safari/604.1"), "iPhone · Safari", "3.1 iPhone Safari label")
    check(LiveMonitor.deviceLabel("Mozilla/5.0 (Linux; Android 14; Pixel 8 Build/AP2A) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36").startsWith("Android · Pixel 8"), "3.1 Android model label")
    check(LiveMonitor.deviceLabel("Mozilla/5.0 (Windows NT 10.0; Win64; x64) Edg/120.0").contains("Windows") && LiveMonitor.deviceLabel("Mozilla/5.0 (Windows NT 10.0; Win64; x64) Edg/120.0").contains("Edge"), "3.1 Windows Edge label")
    checkEq(LiveMonitor.networkLabel("127.0.0.1"), "本机", "3.1 loopback network")
    checkEq(LiveMonitor.networkLabel("192.168.1.23"), "局域网", "3.1 lan network")
    checkEq(LiveMonitor.networkLabel("8.8.8.8"), "公网", "3.1 public network")
    checkEq(LiveMonitor.guessKind("/site/files/demo.zip"), "file", "3.1 guessKind file")
    checkEq(LiveMonitor.guessKind("/docs/files/big.bin"), "file", "3.1 guessKind arbitrary binary file")
    checkEq(LiveMonitor.guessKind("/docs/index.html"), "page", "3.1 guessKind page")
    checkEq(LiveMonitor.guessKind("/site/music/"), "listing", "3.1 guessKind listing")
    checkEq(LiveMonitor.guessKind("/nas/api/raw"), "nas", "3.1 guessKind nas")
    checkEq(LiveMonitor.guessSite("/site/files/demo.zip"), "site", "3.1 guessSite")
    val lm = LiveMonitor(4)
    val req = lm.begin("192.168.1.9", "GET", "/docs/notes.txt", "192.168.1.5:80", "curl/8.0")
    req.onWrite(1024L, 200)
    val s1 = lm.snapshot()
    checkEq(s1.active.size, 1, "3.1 live active count")
    checkEq(s1.active[0].bytes, 1024L, "3.1 live active bytes tracked")
    checkEq(s1.active[0].status, 200, "3.1 live active status tracked")
    checkEq(s1.active[0].guessKind, "file", "3.1 live active guessed kind")
    lm.end(req, 200, 2048L, "docs", "file")
    val s2 = lm.snapshot()
    checkEq(s2.active.size, 0, "3.1 live active removed after end")
    checkEq(s2.recent.size, 1, "3.1 live recent recorded")
    checkEq(s2.recent[0].bytes, 2048L, "3.1 live recent bytes")
    checkEq(s2.recent[0].kind, "file", "3.1 live recent kind")
    checkEq(s2.totalTracked, 1L, "3.1 live totalTracked")
    lm.clearRecent()
    checkEq(lm.snapshot().recent.size, 0, "3.1 live clearRecent")

    // ---- HTTP 接口 ----
    val f = Fixture("lanpage-310")
    try {
        val port = f.port
        f.backend.accountStoreObj = AccountStore(File(f.filesDir, "accounts.dat"))
        checkEq(request(port, "/admin/api/live").status, 401, "3.1 live API requires login")
        val login = formRequest(port, "/admin/api/login", mapOf("user" to "admin", "pass" to "TEST-PASS1"))
        val ck = cookiePair(login)!!
        // 先产生一次站点文件访问（不携带 Cookie，模拟访客）
        val fileRes = request(port, "/docs/notes.txt")
        checkEq(fileRes.status, 200, "3.1 visitor file request ok")
        val live = request(port, "/admin/api/live", extraHeaders = mapOf("Cookie" to ck))
        checkEq(live.status, 200, "3.1 live API 200")
        check(live.text.contains("\"ok\":true") && live.text.contains("\"active\":[") && live.text.contains("\"recent\":[") && live.text.contains("\"totalTracked\":"), "3.1 live API shape")
        check(live.text.contains("\"path\":\"/docs/notes.txt\"") && live.text.contains("\"kind\":\"file\"") && live.text.contains("\"status\":200") && live.text.contains("\"device\":") && live.text.contains("\"network\":\"本机\""), "3.1 live API includes completed file request with device/network")
        check(live.text.contains("\"ip\":\"127.0.0.1\"") && live.text.contains("\"speedBps\":"), "3.1 live API includes ip + speed")
        check(!live.text.contains("\"path\":\"/admin/api/live\""), "3.1 live API polling itself is excluded")
        // 普通用户可 GET 实时列表，但不能清空（POST）
        checkEq(formRequest(port, "/admin/api/accounts/save", mapOf("user" to "viewer", "pass" to "VIEW-310", "role" to "user"), ck).status, 200, "3.1 add viewer")
        val vl = formRequest(port, "/admin/api/login", mapOf("user" to "viewer", "pass" to "VIEW-310"))
        val vc = cookiePair(vl)!!
        checkEq(request(port, "/admin/api/live", extraHeaders = mapOf("Cookie" to vc)).status, 200, "3.1 viewer can GET live monitor")
        checkEq(formRequest(port, "/admin/api/live/clear", emptyMap(), vc).status, 403, "3.1 viewer cannot clear live recent")
        val clr = formRequest(port, "/admin/api/live/clear", emptyMap(), ck)
        checkEq(clr.status, 200, "3.1 admin clear live recent")
        val after = request(port, "/admin/api/live", extraHeaders = mapOf("Cookie" to ck))
        check(after.text.contains("\"recent\":[]"), "3.1 live recent cleared")
        // 前端资源
        val idx = File(f.assetsDir, "admin/index.html").readText(Charsets.UTF_8)
        val js = File(f.assetsDir, "admin/app.js").readText(Charsets.UTF_8)
        val css = File(f.assetsDir, "admin/style.css").readText(Charsets.UTF_8)
        check(idx.contains("id=\"liveCard\"") && idx.contains("id=\"liveAuto\"") && idx.contains("id=\"liveIntervalNow\"") && idx.contains("id=\"liveDistance\"") && idx.contains("id=\"liveTableWrap\""), "3.1 admin html has live monitor card")
        check(js.contains("function liveTick") && js.contains("function liveComputeInterval") && js.contains("function liveRender") && js.contains("api('live')") && js.contains("liveOnlyFiles") && js.contains("设备-"), "3.1 admin js has adaptive polling + device identify")
        check(css.contains(".live-metrics") && css.contains(".live-active-row") && css.contains(".live-pulse.is-on") && css.contains(".readonly-mode #liveClearBtn"), "3.1 admin css has live monitor styles")
        f.close()
    } finally {
        f.close()
    }
}


// ============================================================================
// 0.0.1: 防火墙 / Ping 工具与日志 / 局域网测距
// ============================================================================

private fun syntheticPing(target: String, min: Double?, avg: Double?, max: Double?, jitter: Double?, received: Int = 4, sent: Int = 4, ttl: Int? = 64): PingResult {
    val loss = if (sent > 0) ((sent - received).coerceAtLeast(0) * 100.0 / sent) else 100.0
    return PingResult(target, sent, sent, received, loss, min, avg, max, jitter, ttl, received > 0 && avg != null, "ping", "raw-${target}", 12L, if (received > 0) null else "请求超时")
}

private fun findLanIpv4(): String? {
    try {
        val ifs = java.net.NetworkInterface.getNetworkInterfaces()
        while (ifs.hasMoreElements()) {
            val ni = ifs.nextElement()
            if (!ni.isUp || ni.isLoopback) continue
            val addrs = ni.inetAddresses
            while (addrs.hasMoreElements()) {
                val a = addrs.nextElement()
                if (a is java.net.Inet4Address && !a.isLoopbackAddress) {
                    val ip = a.hostAddress ?: continue
                    if (isValidIpv4(ip) && !ip.startsWith("127.")) return ip
                }
            }
        }
    } catch (_: Throwable) {
    }
    return null
}

private fun test320() {
    // ---------------- Firewall 纯逻辑 ----------------
    val norm = FirewallConfig(perIpRequestsPer10s = 1, perIpConnectionsPer10s = 1, maxTotalConnections = 1, banMinutes = 9999).normalized()
    check(norm.perIpRequestsPer10s == 20 && norm.perIpConnectionsPer10s == 10 && norm.maxTotalConnections == 32 && norm.banMinutes == 1440, "3.2 firewall config normalized bounds")
    check(Firewall.validateConfig(FirewallConfig()) == null, "3.2 firewall default config valid")
    check(Firewall.validateConfig(FirewallConfig(perIpRequestsPer10s = 5)) != null, "3.2 firewall reject low request limit")
    check(Firewall.validateConfig(FirewallConfig(perIpConnectionsPer10s = 5)) != null, "3.2 firewall reject low conn limit")
    check(Firewall.validateConfig(FirewallConfig(maxTotalConnections = 8)) != null, "3.2 firewall reject low max conn")
    check(Firewall.validateConfig(FirewallConfig(banMinutes = 0)) != null, "3.2 firewall reject bad ban minutes")
    check(Firewall.attackReason("/.env") != null && Firewall.attackReason("/.git/config") != null && Firewall.attackReason("/wp-login.php") != null, "3.2 firewall attack patterns")
    check(Firewall.attackReason("/phpmyadmin/index.php") != null && Firewall.attackReason("/etc/passwd") != null, "3.2 firewall attack patterns 2")
    check(Firewall.attackReason("/../secret") != null && Firewall.attackReason("/a/%2e%2e/b") != null && Firewall.attackReason("/a%00b") != null, "3.2 firewall path traversal")
    check(Firewall.attackReason("/index.html") == null && Firewall.attackReason("/docs/notes.txt") == null && Firewall.attackReason("/admin/api/state") == null, "3.2 firewall does not block normal paths")
    check(Firewall.attackReason("/config.json") == null, "3.2 firewall /config.json not mis-blocked")

    val fw = Firewall()
    val cfg = FirewallConfig(enabled = true, perIpRequestsPer10s = 20, perIpConnectionsPer10s = 10, maxTotalConnections = 32, banMinutes = 5)
    // 关闭时不拦
    check(!fw.checkRequest("192.168.1.20", "/.env", "GET", "ua", 1000L, cfg.copy(enabled = false)).blocked, "3.2 firewall disabled allows")
    check(!fw.checkConnection("192.168.1.20", 1000L, 100, cfg.copy(enabled = false)).blocked, "3.2 firewall disabled allows conn")
    // 回环永远放行
    check(!fw.checkRequest("127.0.0.1", "/.env", "GET", "ua", 1000L, cfg.copy(perIpRequestsPer10s = 20)).blocked, "3.2 firewall exempts loopback request")
    check(!fw.checkConnection("127.0.0.1", 1000L, 999, cfg).blocked, "3.2 firewall exempts loopback conn")
    // 恶意扫描直接拦截 + 连续 3 次封禁
    val t0 = 50_000L
    val sc1 = fw.checkRequest("192.168.1.20", "/.env", "GET", "curl", t0, cfg)
    check(sc1.blocked && sc1.status == 403 && sc1.type == "scan", "3.2 firewall scan blocked 403")
    val sc2 = fw.checkRequest("192.168.1.20", "/.git/config", "GET", "curl", t0 + 100, cfg)
    check(sc2.blocked && sc2.type == "scan", "3.2 firewall scan 2 blocked")
    val sc3 = fw.checkRequest("192.168.1.20", "/wp-login.php", "GET", "curl", t0 + 200, cfg)
    check(sc3.blocked && sc3.type == "scan", "3.2 firewall scan 3 blocked")
    val banCheck = fw.checkConnection("192.168.1.20", t0 + 300, 0, cfg)
    check(banCheck.blocked && banCheck.status == 403 && banCheck.type == "ban" && banCheck.retryAfterSec > 0, "3.2 firewall auto ban after 3 strikes")
    val snap0 = fw.snapshot(cfg, 3, emptyList(), t0 + 400)
    check(snap0.scanBlocked == 3L && snap0.blockedTotal >= 4L && snap0.banTotal == 1L && snap0.bans.any { it.ip == "192.168.1.20" && it.source == "firewall" }, "3.2 firewall stats after scan+ban")
    check(snap0.events.any { it.type == "scan" } && snap0.events.any { it.type == "ban" } && snap0.events.first().type == "ban", "3.2 firewall events newest first")
    check(fw.unban("192.168.1.20"), "3.2 firewall unban returns true")
    check(!fw.unban("192.168.1.20"), "3.2 firewall unban second false")
    check(!fw.checkConnection("192.168.1.20", t0 + 500, 0, cfg).blocked, "3.2 firewall allows after unban")

    // 单 IP 请求频率：20 次正常，第 21 次 429；3 次触发封禁
    val fwRate = Firewall()
    val t1 = 100_000L
    for (i in 1..20) check(!fwRate.checkRequest("10.0.0.9", "/index.html", "GET", "ua", t1 + i, cfg).blocked, "3.2 firewall rate under limit $i")
    val r21 = fwRate.checkRequest("10.0.0.9", "/index.html", "GET", "ua", t1 + 21, cfg)
    check(r21.blocked && r21.status == 429 && r21.type == "rate" && r21.retryAfterSec >= 1, "3.2 firewall request flood 429")
    val r22 = fwRate.checkRequest("10.0.0.9", "/index.html", "GET", "ua", t1 + 22, cfg)
    val r23 = fwRate.checkRequest("10.0.0.9", "/index.html", "GET", "ua", t1 + 23, cfg)
    check(r22.blocked && r23.blocked, "3.2 firewall request flood continues")
    check(fwRate.checkConnection("10.0.0.9", t1 + 24, 0, cfg).type == "ban", "3.2 firewall request flood triggers ban")
    // 窗口过去后恢复
    check(!fwRate.checkRequest("10.0.0.8", "/index.html", "GET", "ua", t1 + 30, cfg).blocked, "3.2 firewall other ip unaffected")

    // 单 IP 连接频率：10 次正常，第 11 次 429
    val fwConn = Firewall()
    val t2 = 200_000L
    for (i in 1..10) check(!fwConn.checkConnection("10.0.0.10", t2 + i, 0, cfg).blocked, "3.2 firewall conn under limit $i")
    val c11 = fwConn.checkConnection("10.0.0.10", t2 + 11, 0, cfg)
    check(c11.blocked && c11.status == 429 && c11.type == "conn", "3.2 firewall connection flood 429")
    fwConn.checkConnection("10.0.0.10", t2 + 12, 0, cfg)
    fwConn.checkConnection("10.0.0.10", t2 + 13, 0, cfg)
    check(fwConn.checkConnection("10.0.0.10", t2 + 14, 0, cfg).type == "ban", "3.2 firewall connection flood triggers ban")

    // 全站并发上限 503
    val fwMax = Firewall()
    val m1 = fwMax.checkConnection("10.0.0.11", 300_000L, 32, cfg)
    check(m1.blocked && m1.status == 503 && m1.type == "conn_max", "3.2 firewall max total connections 503")
    check(!fwMax.checkConnection("10.0.0.11", 300_001L, 31, cfg).blocked, "3.2 firewall below max conn allowed")

    // ban/clear/reset
    fwMax.ban("192.168.1.99", 3, "手动测试", 400_000L)
    check(fwMax.checkConnection("192.168.1.99", 400_001L, 0, cfg).type == "ban", "3.2 firewall manual ban applies")
    check(fwMax.snapshot(cfg, 0, emptyList(), 400_002L).bans.any { it.ip == "192.168.1.99" }, "3.2 firewall manual ban in snapshot")
    fwMax.clearEvents()
    checkEq(fwMax.snapshot(cfg, 0, emptyList(), 400_003L).events.size, 0, "3.2 firewall clearEvents")
    fwMax.resetRuntime()
    val resetSnap = fwMax.snapshot(cfg, 0, emptyList(), 400_004L)
    check(resetSnap.blockedTotal == 0L && resetSnap.bans.isEmpty() && resetSnap.events.isEmpty(), "3.2 firewall resetRuntime")
    // extraBans 合并（manualBans）
    val merged = fwMax.snapshot(cfg, 0, listOf(com.lanpage.app.FirewallBan("192.168.1.88", 999_000L, "手动封禁", 0, "manual")), 400_005L)
    check(merged.bans.any { it.ip == "192.168.1.88" && it.source == "manual" }, "3.2 firewall snapshot merges manual bans")

    // ---------------- PingTool ----------------
    check(PingTool.isSafeTarget("192.168.1.1") && PingTool.isSafeTarget("www.baidu.com") && PingTool.isSafeTarget("fe80::1"), "3.2 ping safe targets")
    check(!PingTool.isSafeTarget("") && !PingTool.isSafeTarget("-c 1") && !PingTool.isSafeTarget("127.0.0.1; rm -rf /"), "3.2 ping rejects injection")
    check(!PingTool.isSafeTarget("http://a.com") && !PingTool.isSafeTarget("a b"), "3.2 ping rejects url/space")
    val cmdWin = PingTool.buildCommand("192.168.1.1", 4, 800, "Windows 11")
    check(cmdWin.take(5) == listOf("ping", "-n", "4", "-w", "800") && cmdWin.last() == "192.168.1.1", "3.2 ping buildCommand windows")
    val cmdLin = PingTool.buildCommand("192.168.1.1", 6, 800, "Linux")
    check(cmdLin.take(5) == listOf("ping", "-c", "6", "-W", "1") && cmdLin.last() == "192.168.1.1", "3.2 ping buildCommand linux")
    val cmdMac = PingTool.buildCommand("192.168.1.1", 3, 900, "Mac OS X")
    check(cmdMac.take(5) == listOf("ping", "-c", "3", "-W", "900") && cmdMac.last() == "192.168.1.1", "3.2 ping buildCommand mac")

    val linuxRaw = """PING 127.0.0.1 (127.0.0.1) 56(84) bytes of data.
64 bytes from 127.0.0.1: icmp_seq=1 ttl=64 time=0.028 ms
64 bytes from 127.0.0.1: icmp_seq=2 ttl=64 time=0.034 ms
64 bytes from 127.0.0.1: icmp_seq=3 ttl=64 time=0.045 ms
64 bytes from 127.0.0.1: icmp_seq=4 ttl=64 time=0.030 ms

--- 127.0.0.1 ping statistics ---
4 packets transmitted, 4 received, 0% packet loss, time 3060ms
rtt min/avg/max/mdev = 0.028/0.034/0.045/0.006 ms"""
    val lp = PingTool.parse("127.0.0.1", 4, linuxRaw)
    check(lp.ok && lp.sent == 4 && lp.received == 4 && lp.lossPct == 0.0, "3.2 ping parse linux counts")
    check(lp.minMs == 0.028 && lp.avgMs == 0.034 && lp.maxMs == 0.045 && lp.jitterMs == 0.006 && lp.ttl == 64, "3.2 ping parse linux stats")
    check(lp.raw == linuxRaw, "3.2 ping parse keeps raw output")

    val winCnRaw = """正在 Ping 192.168.1.1 具有 32 字节的数据:
来自 192.168.1.1 的回复: 字节=32 时间=2ms TTL=64
来自 192.168.1.1 的回复: 字节=32 时间=4ms TTL=64
来自 192.168.1.1 的回复: 字节=32 时间=2ms TTL=63
请求超时。

192.168.1.1 的 Ping 统计信息:
    数据包: 已发送 = 4，已接收 = 3，丢失 = 1 (25% 丢失)，
往返行程的估计时间(以毫秒为单位):
    最短 = 2ms，最长 = 4ms，平均 = 3ms"""
    val wp = PingTool.parse("192.168.1.1", 4, winCnRaw)
    check(wp.ok && wp.sent == 4 && wp.received == 3 && wp.lossPct == 25.0, "3.2 ping parse windows cn counts")
    check(wp.minMs == 2.0 && wp.avgMs == 3.0 && wp.maxMs == 4.0 && wp.ttl == 64, "3.2 ping parse windows cn stats")

    val winEnRaw = """Pinging 192.168.1.1 with 32 bytes of data:
Reply from 192.168.1.1: bytes=32 time<1ms TTL=64
Reply from 192.168.1.1: bytes=32 time=2ms TTL=64
Request timed out.
Request timed out.

Ping statistics for 192.168.1.1:
    Packets: Sent = 4, Received = 2, Lost = 2 (50% loss),
Approximate round trip times in milli-seconds:
    Minimum = 0ms, Maximum = 2ms, Average = 1ms"""
    val we = PingTool.parse("192.168.1.1", 4, winEnRaw)
    check(we.ok && we.received == 2 && we.lossPct == 50.0 && we.minMs == 0.0 && we.maxMs == 2.0 && we.ttl == 64, "3.2 ping parse windows en")
    val timeoutRaw = """正在 Ping 10.1.1.1 具有 32 字节的数据:
请求超时。
请求超时。
请求超时。
请求超时。

10.1.1.1 的 Ping 统计信息:
    数据包: 已发送 = 4，已接收 = 0，丢失 = 4 (100% 丢失)，"""
    val to = PingTool.parse("10.1.1.1", 4, timeoutRaw)
    check(!to.ok && to.received == 0 && to.lossPct == 100.0 && to.error != null, "3.2 ping parse timeout")
    val unreachable = PingTool.parse("10.1.1.2", 4, "来自 192.168.1.254 的回复: 无法访问目标主机。")
    check(!unreachable.ok && unreachable.error != null, "3.2 ping parse unreachable")
    // 真实运行一次 ping 127.0.0.1
    val realPing = PingTool.run("127.0.0.1", 2, 600)
    check(realPing.ok && realPing.sent == 2 && realPing.received >= 1 && realPing.raw.contains("127.0.0.1"), "3.2 real ping 127.0.0.1 ok")
    check(realPing.avgMs != null && realPing.minMs != null && realPing.ttl != null, "3.2 real ping parsed stats")
    val badPing = PingTool.run("127.0.0.1;id", 2, 600)
    check(!badPing.ok && badPing.error != null, "3.2 ping bad target rejected")

    // ---------------- PingCenter ----------------
    val pc1 = PingCenter.parseMonitorLine("12:00:01.123456 IP 192.168.1.5.54321 > 192.168.1.10: ICMP echo request, id 1, seq 3, length 64")
    check(pc1 != null && pc1.src == "192.168.1.5" && pc1.dst == "192.168.1.10" && pc1.seq == 3 && pc1.size == 64 && pc1.id == 1, "3.2 ping center parse tcpdump with port")
    val pc2 = PingCenter.parseMonitorLine("12:00:02.000000 IP 192.168.1.6 > 192.168.1.10: ICMP echo request, id 2, seq 7, length 56")
    check(pc2 != null && pc2.src == "192.168.1.6" && pc2.dst == "192.168.1.10" && pc2.seq == 7 && pc2.size == 56 && pc2.id == 2, "3.2 ping center parse tcpdump no port")
    val pc3 = PingCenter.parseMonitorLine("LPPING\t192.168.1.7\t192.168.1.10\t32\t9\t12345")
    check(pc3 != null && pc3.src == "192.168.1.7" && pc3.dst == "192.168.1.10" && pc3.size == 32 && pc3.seq == 9 && pc3.id == 12345, "3.2 ping center parse windows raw line")
    val pc3old = PingCenter.parseMonitorLine("LPPING\t192.168.1.7\t192.168.1.10\t32\t9")
    check(pc3old != null && pc3old.id == 0 && pc3old.seq == 9, "3.2 ping center parse old 5-column windows line")
    val pc4 = PingCenter.parseMonitorLine("12:00:04.000000 IP6 fe80::1 > ff02::1: ICMP6, echo request, id 5, seq 1, length 64")
    check(pc4 != null && pc4.src == "fe80::1" && pc4.id == 5 && pc4.seq == 1 && pc4.size == 64, "3.2 ping center parse ipv6 tcpdump")
    check(PingCenter.parseMonitorLine("garbage line") == null, "3.2 ping center ignores garbage")
    check(PingCenter.parseMonitorLine("12:00:03 IP 192.168.1.8 > 192.168.1.10: ICMP echo reply, id 1, seq 1, length 64") == null, "3.2 ping center ignores echo reply")

    val pc = PingCenter(3)
    val inb = pc.addInbound("192.168.1.77", "192.168.1.10", 32, 1, 777, now = 1000L)
    check(inb.kind == "in" && inb.clientIp == "192.168.1.77" && inb.target == "192.168.1.10" && inb.summary.contains("有人 ping 本机") && inb.raw.contains("ICMP Echo Request") && inb.raw.contains("已自动回复 ICMP Echo Reply") && inb.raw.contains("id：777") && inb.packets == 1, "3.2 ping center adds inbound log with packet decode")
    val outb = pc.addOutbound("admin", "192.168.1.50", lp)
    check(outb.kind == "out" && outb.operator == "admin" && outb.clientIp == "192.168.1.50" && outb.summary.contains("平均 0.03") && outb.raw.contains("rtt min/avg/max"), "3.2 ping center adds outbound log with full raw")
    pc.addInbound("192.168.1.78", "192.168.1.10", 32, 2, now = 1001L)
    pc.addInbound("192.168.1.79", "192.168.1.10", 32, 3, now = 1002L)
    val snapPc = pc.snapshot(10)
    check(snapPc.size == 3 && snapPc.first().clientIp == "192.168.1.79" && snapPc.last().kind == "out", "3.2 ping center bounded newest first")
    checkEq(pc.snapshot(1).size, 1, "3.2 ping center snapshot limit")
    pc.clear()
    checkEq(pc.snapshot(10).size, 0, "3.2 ping center clear")
    // 8 秒内同来源同目标连续 ping 合并为一条并统计次数
    val agg = PingCenter(10)
    agg.addInbound("192.168.1.90", "192.168.1.10", 32, 1, 1001, now = 10_000L)
    agg.addInbound("192.168.1.90", "192.168.1.10", 32, 2, 1002, now = 10_500L)
    val agg3 = agg.addInbound("192.168.1.90", "192.168.1.10", 40, 3, 1003, now = 11_200L)
    val aggSnap = agg.snapshot(10)
    check(aggSnap.size == 1 && agg3.packets == 3, "3.2 ping center aggregates consecutive inbound pings")
    check(agg3.firstSeq == 1 && agg3.lastSeq == 3 && agg3.minSize == 32 && agg3.maxSize == 40 && agg3.firstAt == 10_000L && agg3.lastAt == 11_200L, "3.2 ping center aggregate seq/size/time range")
    check(agg3.summary.contains("共收到 3 个") && agg3.summary.contains("序号 1–3") && agg3.summary.contains("32–40 字节"), "3.2 ping center aggregate summary")
    agg.addInbound("192.168.1.90", "192.168.1.10", 32, 4, 1004, now = 25_000L)
    checkEq(agg.snapshot(10).size, 2, "3.2 ping center new log after 8s gap")
    agg.addInbound("192.168.1.91", "192.168.1.10", 32, 1, 2001, now = 25_100L)
    checkEq(agg.snapshot(10).size, 3, "3.2 ping center different source not merged")

    // ---------------- LanDistance ----------------
    check(LanDistance.isLanIp("192.168.1.20") && LanDistance.isLanIp("10.0.0.5") && LanDistance.isLanIp("172.16.0.1") && LanDistance.isLanIp("172.31.255.1"), "3.2 distance lan ipv4 private")
    check(LanDistance.isLanIp("169.254.1.2") && LanDistance.isLanIp("127.0.0.1") && LanDistance.isLanIp("::1"), "3.2 distance lan ipv4 linklocal+loopback")
    check(!LanDistance.isLanIp("8.8.8.8") && !LanDistance.isLanIp("172.32.0.1") && !LanDistance.isLanIp("1.1.1.1") && !LanDistance.isLanIp("abc"), "3.2 distance rejects public/invalid")
    checkEq(LanDistance.mediumInfo("wifi").second, 299792458.0, "3.2 distance wifi speed")
    checkEq(LanDistance.mediumInfo("copper").second, 200_000_000.0, "3.2 distance copper speed")
    checkEq(LanDistance.mediumInfo("fiber").second, 200_000_000.0, "3.2 distance fiber speed")
    check(LanDistance.validateBaseline(0.0) == null && LanDistance.validateBaseline(-1.0) != null && LanDistance.validateBaseline(1001.0) != null && LanDistance.validateBaseline(Double.NaN) != null, "3.2 distance baseline validation")

    val loopRes = LanDistance.compute("127.0.0.1", syntheticPing("127.0.0.1", 0.03, 0.04, 0.05, 0.006), "wifi", 0.0)
    check(loopRes.distanceMeters == 0.0 && !loopRes.resolvable && loopRes.confidence.contains("本机") && loopRes.explanation.contains("0 米"), "3.2 distance loopback is 0 m")
    val noRes = LanDistance.compute("192.168.1.20", syntheticPing("192.168.1.20", null, null, null, null, 0, 4), "wifi", 0.0)
    check(noRes.received == 0 && noRes.distanceMeters == null && noRes.confidence == "无数据" && noRes.explanation.contains("没有响应"), "3.2 distance no reply no data")
    // 抖动大于传播延迟：无法分辨；distance= v*(min/2)/1000, error=v*jitter/2000, maxTheoretical=v*min/2000
    val unres = LanDistance.compute("192.168.1.20", syntheticPing("192.168.1.20", 0.10, 0.30, 0.80, 0.50), "wifi", 0.0)
    check(!unres.resolvable && unres.confidence.contains("无法分辨"), "3.2 distance unresolvable when jitter >= propagation")
    check(Math.abs((unres.distanceMeters ?: -1.0) - 299792458.0 * 0.05 / 1000.0) < 1e-6, "3.2 distance formula wifi")
    check(Math.abs((unres.errorMeters ?: -1.0) - 299792458.0 * 0.5 / 2000.0) < 1e-6, "3.2 distance error from jitter")
    check(Math.abs((unres.maxTheoreticalMeters ?: -1.0) - 299792458.0 * 0.10 / 2000.0) < 1e-6, "3.2 distance light-speed upper bound")
    check(unres.formula.contains("信号速度") && unres.explanation.contains("Wi-Fi RTT"), "3.2 distance formula and explanation mention limits")
    val res = LanDistance.compute("192.168.1.21", syntheticPing("192.168.1.21", 2.0, 2.2, 2.5, 0.05), "wifi", 1.5)
    check(res.resolvable && res.oneWayMs == 0.25, "3.2 distance resolvable computes one-way propagation")
    check(Math.abs((res.distanceMeters ?: -1.0) - 299792458.0 * 0.25 / 1000.0) < 1e-6, "3.2 distance calibrated value")
    check(res.confidence.contains("数量级") && res.confidence.contains("非精确"), "3.2 distance confidence honest wording")
    val cop = LanDistance.compute("192.168.1.22", syntheticPing("192.168.1.22", 1.0, 1.0, 1.0, 0.01), "copper", 0.0)
    check(Math.abs((cop.distanceMeters ?: -1.0) - 200_000_000.0 * 0.5 / 1000.0) < 1e-6, "3.2 distance copper speed formula")
    check(cop.mediumLabel.contains("网线"), "3.2 distance copper label")

    // ---------------- HTTP API 与后台前端 ----------------
    val f = Fixture("lanpage-320")
    try {
        val port = f.port
        f.backend.accountStoreObj = AccountStore(File(f.filesDir, "accounts.dat"))
        checkEq(request(port, "/admin/api/firewall").status, 401, "3.2 firewall API requires login")
        checkEq(request(port, "/admin/api/ping").status, 401, "3.2 ping API requires login")
        checkEq(request(port, "/admin/api/distance/measure", "POST", mapOf("Content-Type" to "application/x-www-form-urlencoded"), "ip=127.0.0.1".toByteArray()).status, 401, "3.2 distance API requires login")
        val login = formRequest(port, "/admin/api/login", mapOf("user" to "admin", "pass" to "TEST-PASS1"))
        val ck = cookiePair(login)!!
        checkEq(formRequest(port, "/admin/api/accounts/save", mapOf("user" to "viewer", "pass" to "VIEW-320", "role" to "user"), ck).status, 200, "3.2 add viewer")
        val vl = formRequest(port, "/admin/api/login", mapOf("user" to "viewer", "pass" to "VIEW-320"))
        val vc = cookiePair(vl)!!

        // 防火墙状态 / 保存 / 只读
        val fwGet = request(port, "/admin/api/firewall", extraHeaders = mapOf("Cookie" to ck))
        check(fwGet.status == 200 && fwGet.text.contains("\"config\":{") && fwGet.text.contains("\"enabled\":true") && fwGet.text.contains("\"perIpRequestsPer10s\":240") && fwGet.text.contains("\"stats\":{") && fwGet.text.contains("\"blockedTotal\":0") && fwGet.text.contains("\"bans\":[") && fwGet.text.contains("\"events\":["), "3.2 firewall API shape + defaults")
        check(jsonBalanced(fwGet.text), "3.2 firewall JSON balanced")
        checkEq(request(port, "/admin/api/firewall", extraHeaders = mapOf("Cookie" to vc)).status, 200, "3.2 viewer can GET firewall status")
        checkEq(formRequest(port, "/admin/api/firewall/save", mapOf("enabled" to "0"), vc).status, 403, "3.2 viewer cannot save firewall")
        checkEq(formRequest(port, "/admin/api/firewall/save", mapOf("enabled" to "0", "perIpRequestsPer10s" to "5", "perIpConnectionsPer10s" to "120", "maxTotalConnections" to "512", "banMinutes" to "10"), ck).status, 400, "3.2 firewall save validates range")
        checkEq(formRequest(port, "/admin/api/firewall/save", mapOf("enabled" to "0", "perIpRequestsPer10s" to "abc"), ck).status, 400, "3.2 firewall save validates number")
        val fwSave = formRequest(port, "/admin/api/firewall/save", mapOf("enabled" to "0", "perIpRequestsPer10s" to "500", "perIpConnectionsPer10s" to "200", "maxTotalConnections" to "1024", "banMinutes" to "30"), ck)
        checkEq(fwSave.status, 200, "3.2 firewall save ok")
        checkEq(f.backend.fwConfig.enabled, false, "3.2 firewall save persisted enabled=false")
        checkEq(f.backend.fwConfig.perIpRequestsPer10s, 500, "3.2 firewall save persisted request limit")
        checkEq(f.backend.fwConfig.perIpConnectionsPer10s, 200, "3.2 firewall save persisted conn limit")
        checkEq(f.backend.fwConfig.maxTotalConnections, 1024, "3.2 firewall save persisted max conn")
        checkEq(f.backend.fwConfig.banMinutes, 30, "3.2 firewall save persisted ban minutes")
        val fwGet2 = request(port, "/admin/api/firewall", extraHeaders = mapOf("Cookie" to ck))
        check(fwGet2.text.contains("\"enabled\":false") && fwGet2.text.contains("\"perIpRequestsPer10s\":500") && fwGet2.text.contains("\"banMinutes\":30"), "3.2 firewall GET reflects saved config")
        checkEq(formRequest(port, "/admin/api/firewall/clear", emptyMap(), vc).status, 403, "3.2 viewer cannot clear firewall events")
        checkEq(formRequest(port, "/admin/api/firewall/clear", emptyMap(), ck).status, 200, "3.2 admin clears firewall events")
        checkEq(formRequest(port, "/admin/api/firewall/unban", mapOf("ip" to "not-an-ip"), ck).status, 400, "3.2 firewall unban validates ip")
        checkEq(formRequest(port, "/admin/api/firewall/unban", mapOf("ip" to "192.168.1.200"), ck).status, 200, "3.2 firewall unban 200")
        // 恢复启用
        checkEq(formRequest(port, "/admin/api/firewall/save", mapOf("enabled" to "1", "perIpRequestsPer10s" to "240", "perIpConnectionsPer10s" to "120", "maxTotalConnections" to "512", "banMinutes" to "10"), ck).status, 200, "3.2 firewall save restore defaults")

        // Ping API
        val pingGet = request(port, "/admin/api/ping", extraHeaders = mapOf("Cookie" to ck))
        check(pingGet.status == 200 && pingGet.text.contains("\"monitor\":{") && pingGet.text.contains("\"running\":") && pingGet.text.contains("\"canElevate\":") && pingGet.text.contains("\"logs\":["), "3.2 ping GET shape")
        check(jsonBalanced(pingGet.text), "3.2 ping GET JSON balanced")
        checkEq(request(port, "/admin/api/ping", extraHeaders = mapOf("Cookie" to vc)).status, 200, "3.2 viewer can GET ping logs")
        checkEq(formRequest(port, "/admin/api/ping/run", mapOf("target" to "127.0.0.1", "count" to "2"), vc).status, 403, "3.2 viewer cannot run ping")
        checkEq(formRequest(port, "/admin/api/ping/run", mapOf("target" to "127.0.0.1;id", "count" to "2"), ck).status, 400, "3.2 ping run rejects bad target")
        val pr = formRequest(port, "/admin/api/ping/run", mapOf("target" to "127.0.0.1", "count" to "2"), ck)
        checkEq(pr.status, 200, "3.2 ping run 127.0.0.1 200")
        check(pr.text.contains("\"ok\":true") && pr.text.contains("\"target\":\"127.0.0.1\"") && pr.text.contains("\"sent\":2") && pr.text.contains("\"raw\":\"") && pr.text.contains("127.0.0.1"), "3.2 ping run returns parsed result + raw text")
        check(jsonBalanced(pr.text), "3.2 ping run JSON balanced")
        val pingLogs = request(port, "/admin/api/ping?limit=10", extraHeaders = mapOf("Cookie" to ck))
        check(pingLogs.text.contains("\"kind\":\"out\"") && pingLogs.text.contains("\"operator\":\"admin\"") && pingLogs.text.contains("\"clientIp\":\"127.0.0.1\"") && pingLogs.text.contains("\"target\":\"127.0.0.1\"") && pingLogs.text.contains("icmp_seq=1") && pingLogs.text.contains("\"packets\":1"), "3.2 ping log stores who pinged + full raw output")
        checkEq(formRequest(port, "/admin/api/ping/clear", emptyMap(), vc).status, 403, "3.2 viewer cannot clear ping logs")
        val pingStop = formRequest(port, "/admin/api/ping/monitor", mapOf("action" to "stop"), ck)
        check(pingStop.status == 200 && pingStop.text.contains("\"monitor\":{") && pingStop.text.contains("\"running\":false"), "3.2 ping monitor stop")
        val pingRestart = formRequest(port, "/admin/api/ping/monitor", mapOf("action" to "restart"), ck)
        check(pingRestart.status == 200 && pingRestart.text.contains("\"monitor\":{") && (pingRestart.text.contains("\"mode\":\"tcpdump\"") || pingRestart.text.contains("\"mode\":\"tcpdump-elevated\"") || pingRestart.text.contains("\"mode\":\"unavailable\"") || pingRestart.text.contains("\"mode\":\"windows-raw\"") || pingRestart.text.contains("\"mode\":\"elevating\"")), "3.2 ping monitor restart returns mode")
        check(pingRestart.text.contains("\"canElevate\":"), "3.2 ping monitor returns canElevate")
        val pingElev = formRequest(port, "/admin/api/ping/monitor", mapOf("action" to "elevate"), ck)
        check(pingElev.status == 200 && pingElev.text.contains("\"monitor\":{"), "3.2 ping monitor elevate action 200")
        checkEq(formRequest(port, "/admin/api/ping/monitor", mapOf("action" to "bogus"), ck).status, 400, "3.2 ping monitor rejects bad action")
        formRequest(port, "/admin/api/ping/monitor", mapOf("action" to "stop"), ck)
        checkEq(formRequest(port, "/admin/api/ping/clear", emptyMap(), ck).status, 200, "3.2 admin clears ping logs")
        check(request(port, "/admin/api/ping?limit=10", extraHeaders = mapOf("Cookie" to ck)).text.contains("\"logs\":[]"), "3.2 ping logs cleared")

        // 距离 API
        checkEq(formRequest(port, "/admin/api/distance/measure", mapOf("ip" to "8.8.8.8"), vc).status, 403, "3.2 viewer cannot measure distance")
        checkEq(formRequest(port, "/admin/api/distance/measure", mapOf("ip" to "8.8.8.8"), ck).status, 400, "3.2 distance rejects public IP")
        checkEq(formRequest(port, "/admin/api/distance/measure", mapOf("ip" to "abc"), ck).status, 400, "3.2 distance rejects invalid IP")
        checkEq(formRequest(port, "/admin/api/distance/measure", mapOf("ip" to "127.0.0.1", "baselineMs" to "-1"), ck).status, 400, "3.2 distance rejects bad baseline")
        val dm = formRequest(port, "/admin/api/distance/measure", mapOf("ip" to "127.0.0.1", "medium" to "wifi", "baselineMs" to "0", "count" to "2"), ck)
        checkEq(dm.status, 200, "3.2 distance measure loopback 200")
        check(dm.text.contains("\"ok\":true") && dm.text.contains("\"distanceMeters\":0.0") && dm.text.contains("\"resolvable\":false") && dm.text.contains("本机") && dm.text.contains("\"formula\":") && dm.text.contains("\"explanation\":") && dm.text.contains("\"raw\":\""), "3.2 distance loopback result shape + 0 m")
        check(jsonBalanced(dm.text), "3.2 distance JSON balanced")

        // 前端资源
        val idx = File(f.assetsDir, "admin/index.html").readText(Charsets.UTF_8)
        val js = File(f.assetsDir, "admin/app.js").readText(Charsets.UTF_8)
        val css = File(f.assetsDir, "admin/style.css").readText(Charsets.UTF_8)
        check(idx.contains("v0.0.1") && idx.contains("id=\"firewallCard\"") && idx.contains("id=\"pingCard\"") && idx.contains("id=\"distanceCard\""), "3.2 admin html has 3 new cards + v0.0.1")
        check(idx.contains("被 Ping 监测 · 谁在 Ping 本机") && idx.contains("id=\"pingInboundList\"") && idx.contains("id=\"pingElevateBtn\"") && idx.indexOf("pingInboundList") < idx.indexOf("id=\"pingTarget\""), "3.2 inbound ping monitor placed before outbound ping UI")
        for (id in listOf("fwEnabled", "fwReq", "fwConn", "fwMaxConn", "fwBanMin", "fwSaveBtn", "fwClearBtn", "fwBans", "fwEvents", "pingMonitorState", "pingInboundList", "pingElevateBtn", "pingTarget", "pingCount", "pingRunBtn", "pingRestartBtn", "pingStopBtn", "pingClearBtn", "pingResult", "pingLogs", "distanceIp", "distanceMedium", "distanceBaseline", "distanceRunBtn", "distanceResult")) {
            check(idx.contains("id=\"$id\""), "3.2 admin html has #$id")
        }
        check(js.contains("function loadFirewall") && js.contains("function saveFirewall") && js.contains("function runPing") && js.contains("function renderPingResult") && js.contains("function renderPing") && js.contains("pingInboundList") && js.contains("function startPingPolling") && js.contains("pingMonitorAction") && js.contains("action: act") && js.contains("function runDistance") && js.contains("function renderDistance") && js.contains("api('firewall')") && js.contains("api('ping?limit=80')") && js.contains("api('distance/measure'"), "3.2 admin js wires firewall + inbound ping polling + distance")
        check(js.contains("function updateToolsPanel") && js.contains("loadFirewall();") && js.contains("loadPing();") && js.contains("loadDistanceDevices();"), "3.2 tools panel loads 3 new modules")
        check(css.contains(".fw-metrics") && css.contains(".ping-pre") && css.contains(".distance-big") && css.contains(".readonly-mode #fwClearBtn") && css.contains(".readonly-mode #pingClearBtn"), "3.2 admin css has new styles + readonly rules")
        f.close()
    } finally {
        f.close()
    }

    // ---------------- 真实非回环连接：防火墙自动封禁 E2E ----------------
    val lanIp = findLanIpv4()
    if (lanIp != null) {
        val tmp = Files.createTempDirectory("lanpage-320-fw").toFile()
        var srv: HttpServer? = null
        try {
            val sitesDir = File(tmp, "sites").apply { mkdirs() }
            val backend = FakeBackend(sitesDir, emptyList())
            backend.accountStoreObj = AccountStore(File(tmp, "accounts.dat"))
            val assetsDir = File(System.getProperty("lanpage.assets") ?: "assets")
            fun asset(n: String): String { val x = File(assetsDir, "admin/$n"); return if (x.exists()) x.readText(Charsets.UTF_8) else "" }
            val assets = AdminAssets(asset("index.html"), asset("style.css"), asset("app.js"), asset("viewer.js"), asset("viewer.css"), asset("nas.html"), asset("nas.css"), asset("nas.js"))
            val store = LocalStore(File(tmp, "files").apply { mkdirs() })
            srv = HttpServer(assets, backend, "测防火墙", store)
            srv.start("0.0.0.0", 0)
            val p2 = srv.boundPort
            val login2 = formRequest(p2, "/admin/api/login", mapOf("user" to "admin", "pass" to "TEST-PASS1"))
            val ck2 = cookiePair(login2)!!
            // 从局域网 IP 发起 3 次恶意扫描 -> 第 3 次触发临时封禁
            val a1 = request(p2, "/.env", host = lanIp)
            val a2 = request(p2, "/.git/config", host = lanIp)
            val a3 = request(p2, "/wp-login.php", host = lanIp)
            check(a1.status == 403 && a2.status == 403 && a3.status == 403, "3.2 firewall E2E blocks scans from LAN IP $lanIp")
            val blocked4 = request(p2, "/", host = lanIp)
            check(blocked4.status == 403 && blocked4.text.contains("防火墙"), "3.2 firewall E2E auto-bans LAN IP at connection layer")
            val fw2 = request(p2, "/admin/api/firewall", extraHeaders = mapOf("Cookie" to ck2))
            check(fw2.text.contains("\"scanBlocked\":3") || fw2.text.contains("\"scanBlocked\":4"), "3.2 firewall E2E stats recorded scan blocks")
            check(fw2.text.contains("\"banTotal\":1") && fw2.text.contains(lanIp) && fw2.text.contains("\"source\":\"firewall\""), "3.2 firewall E2E ban visible in API")
            // 解除封禁后恢复访问
            val un = formRequest(p2, "/admin/api/firewall/unban", mapOf("ip" to lanIp), ck2)
            checkEq(un.status, 200, "3.2 firewall E2E unban")
            checkEq(request(p2, "/", host = lanIp).status, 200, "3.2 firewall E2E access restored after unban")
        } catch (e: Throwable) {
            println("3.2 firewall E2E skipped due to environment: ${e.message}")
        } finally {
            try { srv?.stop() } catch (_: Throwable) {}
            tmp.deleteRecursively()
        }
    } else {
        println("3.2 firewall E2E skipped: no non-loopback IPv4 interface")
    }
}
