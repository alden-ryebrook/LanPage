package com.lanpage.app

import java.util.Locale

object JsonUtil {
    fun str(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> {
                    if (ch.code < 0x20 || ch.code == 0x7F) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    fun error(message: String): String = "{\"ok\":false,\"error\":${str(message)}}"

    fun strArray(values: List<String>): String = values.joinToString(",", "[", "]") { str(it) }
}

/** Runtime-only facts of a live HttpServer, shown in the overview. */
data class AutoBanInfo(val ip: String, val until: Long, val reason: String, val hits: Int)
data class ServerLive(
    val uptimeSec: Long = 0L,
    val startedAt: Long = 0L,
    val activeConnections: Int = 0,
    val totalConnections: Long = 0L,
    val sentBytes: Long = 0L,
    val cacheFiles: Int = 0,
    val cacheBytes: Long = 0L,
    val keepAliveReused: Long = 0L,
    val gzipSavedBytes: Long = 0L,
    val autoBans: List<AutoBanInfo> = emptyList(),
    // ---- 2.5.0 ----
    val startupMs: Long = 0L,
    val onlineNow: Int = 0,
    val samples: List<SamplePoint> = emptyList(),
    val manualBans: List<AutoBanInfo> = emptyList()
)

/** One runtime sample (2.5.0): active connections / requests per minute / sent bytes. */
data class SamplePoint(val t: Long, val active: Int, val reqMin: Int, val bytes: Long)

object AdminJson {
    fun timeText(ts: Long): String =
        if (ts <= 0L) "" else java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(java.util.Date(ts))

    private fun jstr(value: String): String = JsonUtil.str(value)

    fun records(records: List<DataRecord>): String {
        val sb = StringBuilder("[")
        for ((index, r) in records.withIndex()) {
            if (index > 0) sb.append(',')
            sb.append("{\"id\":").append(r.id).append(",\"createdAt\":").append(r.createdAt)
                .append(",\"time\":").append(jstr(timeText(r.createdAt)))
                .append(",\"value\":").append(r.value).append('}')
        }
        sb.append("]")
        return sb.toString()
    }

    // ---------------------------------------------------------------------
    // /admin/api/state
    // ---------------------------------------------------------------------

    fun state(
        backend: AdminBackend,
        mountsSnapshot: List<SiteMount>,
        store: LocalStore?,
        adminAvailable: Boolean,
        live: ServerLive? = null,
        sessionUser: String? = null,
        sessionRole: String = AccountRoles.ADMIN
    ): String {
        val creds = backend.credentials()
        val snap = backend.serverSnapshot()
        val sites = backend.sitesSnapshot()
        val mountById = mountsSnapshot.associateBy { it.id }
        val analyticsSnap = store?.analytics?.snapshot()
        val rules = store?.visitors?.snapshot() ?: emptyList()
        val blocks = store?.blocks?.snapshot() ?: emptyList()
        val tickets = store?.tickets?.snapshot() ?: emptyList()
        val sb = StringBuilder()
        sb.append("{\"ok\":true,")
        sb.append("\"version\":").append(jstr(backend.version())).append(',')
        val curUser = sessionUser?.takeIf { it.isNotBlank() } ?: creds.user
        val curRole = if (AccountRoles.valid(sessionRole)) sessionRole else AccountRoles.ADMIN
        sb.append("\"adminUser\":").append(jstr(curUser)).append(',')
        sb.append("\"primaryAdminUser\":").append(jstr(creds.user)).append(',')
        sb.append("\"role\":").append(jstr(curRole)).append(',')
        sb.append("\"roleLabel\":").append(jstr(AccountRoles.label(curRole))).append(',')
        sb.append("\"accountsEnabled\":").append(backend.accountStore() != null).append(',')
        sb.append("\"adminAvailable\":").append(adminAvailable).append(',')
        sb.append("\"server\":{")
        sb.append("\"port\":").append(snap.port).append(',')
        sb.append("\"bindMode\":").append(jstr(snap.bindMode)).append(',')
        sb.append("\"bindIp\":").append(jstr(snap.bindIp)).append(',')
        sb.append("\"manualIp\":").append(jstr(snap.manualIp)).append(',')
        sb.append("\"autoStart\":").append(snap.autoStart).append(',')
        sb.append("\"portalTitle\":").append(jstr(snap.portalTitle)).append(',')
        sb.append("\"portalSubtitle\":").append(jstr(snap.portalSubtitle)).append(',')
        sb.append("\"portalEnabled\":").append(snap.portalEnabled).append(',')
        sb.append("\"directoryListing\":").append(snap.directoryListing).append(',')
        sb.append("\"visitorMode\":").append(jstr(snap.visitorMode)).append(',')
        sb.append("\"logLimit\":").append(snap.logLimit).append(',')
        sb.append("\"startupMode\":").append(jstr(snap.startupMode)).append(',')
        sb.append("\"httpsEnabled\":").append(snap.httpsEnabled).append(',')
        sb.append("\"httpsPort\":").append(snap.httpsPort).append(',')
        sb.append("\"httpsActive\":").append(backend.httpsActive()).append(',')
        sb.append("\"httpsRedirect\":").append(snap.httpsRedirect).append(',')
        sb.append("\"customDomains\":").append(jstr(snap.customDomains)).append(',')
        sb.append("\"portalAnnouncement\":").append(jstr(snap.portalAnnouncement)).append(',')
        sb.append("\"portalFooter\":").append(jstr(snap.portalFooter)).append(',')
        sb.append("\"portalTheme\":").append(jstr(snap.portalTheme)).append(',')
        sb.append("\"globalRateLimit\":").append(snap.globalRateLimit).append(',')
        sb.append("\"storeWriteLimit\":").append(snap.storeWriteLimit).append(',')
        sb.append("\"loginMaxFails\":").append(snap.loginMaxFails).append(',')
        sb.append("\"loginLockMinutes\":").append(snap.loginLockMinutes).append(',')
        sb.append("\"sessionTimeoutMinutes\":").append(snap.sessionTimeoutMinutes).append(',')
        sb.append("\"frameProtect\":").append(snap.frameProtect).append(',')
        sb.append("\"logKeepDays\":").append(snap.logKeepDays).append(',')
        sb.append("\"speedtestEnabled\":").append(snap.speedtestEnabled).append(',')
        sb.append("\"healthzEnabled\":").append(snap.healthzEnabled).append(',')
        sb.append("\"workerThreads\":").append(snap.workerThreads).append(',')
        sb.append("\"rateLimitExempt\":").append(jstr(snap.rateLimitExempt)).append(',')
        sb.append("\"maxConnPerIp\":").append(snap.maxConnPerIp).append(',')
        sb.append("\"autoBanEnabled\":").append(snap.autoBanEnabled).append(',')
        sb.append("\"autoBanThreshold\":").append(snap.autoBanThreshold).append(',')
        sb.append("\"autoBanMinutes\":").append(snap.autoBanMinutes).append(',')
        sb.append("\"dailyStopTime\":").append(jstr(snap.dailyStopTime)).append(',')
        sb.append("\"idleStopMinutes\":").append(snap.idleStopMinutes).append(',')
        sb.append("\"lowSpaceMb\":").append(snap.lowSpaceMb).append(',')
        sb.append("\"adminAllowlist\":").append(jstr(snap.adminAllowlist)).append(',')
        sb.append("\"globalMaintenance\":").append(snap.globalMaintenance).append(',')
        sb.append("\"globalMaintenanceMsg\":").append(jstr(snap.globalMaintenanceMsg)).append(',')
        sb.append("\"uaBlocklist\":").append(jstr(snap.uaBlocklist)).append(',')
        sb.append("\"bandwidthKbps\":").append(snap.bandwidthKbps).append(',')
        sb.append("\"dailyIpLimit\":").append(snap.dailyIpLimit).append(',')
        sb.append("\"sensitiveGuard\":").append(snap.sensitiveGuard).append(',')
        sb.append("\"strictMethods\":").append(snap.strictMethods).append(',')
        sb.append("\"globalHeaders\":").append(jstr(snap.globalHeaders)).append(',')
        sb.append("\"logNoUa\":").append(snap.logNoUa).append(',')
        sb.append("\"backupEnabled\":").append(snap.backupEnabled).append(',')
        sb.append("\"backupTime\":").append(jstr(snap.backupTime)).append(',')
        sb.append("\"backupKeep\":").append(snap.backupKeep).append(',')
        sb.append("\"portalAccent\":").append(jstr(snap.portalAccent)).append(',')
        val tlsInfo = backend.tlsInfo()
        sb.append("\"tls\":")
        if (tlsInfo == null) {
            sb.append("null")
        } else {
            sb.append("{")
            sb.append("\"caFingerprint\":").append(jstr(tlsInfo.caFingerprint)).append(',')
            sb.append("\"caNotBefore\":").append(tlsInfo.caNotBefore).append(',')
            sb.append("\"caNotAfter\":").append(tlsInfo.caNotAfter).append(',')
            sb.append("\"serverFingerprint\":").append(jstr(tlsInfo.serverFingerprint)).append(',')
            sb.append("\"serverNotBefore\":").append(tlsInfo.serverNotBefore).append(',')
            sb.append("\"serverNotAfter\":").append(tlsInfo.serverNotAfter).append(',')
            sb.append("\"dnsNames\":").append(JsonUtil.strArray(tlsInfo.dnsNames)).append(',')
            sb.append("\"ipAddresses\":").append(JsonUtil.strArray(tlsInfo.ipAddresses)).append(',')
            sb.append("\"issuer\":").append(jstr(tlsInfo.issuer)).append(',')
            sb.append("\"subject\":").append(jstr(tlsInfo.subject))
            sb.append("}")
        }
        sb.append(',')
        // ---- 2.5.1: built-in local DNS status ----
        val dns = backend.dnsStatus()
        sb.append("\"dns\":{")
        sb.append("\"enabled\":").append(dns.enabled).append(',')
        sb.append("\"running\":").append(dns.running).append(',')
        sb.append("\"port\":").append(dns.port).append(',')
        sb.append("\"upstream\":").append(jstr(dns.upstream)).append(',')
        sb.append("\"error\":").append(jstr(dns.error)).append(',')
        sb.append("\"queries\":").append(dns.queries).append(',')
        sb.append("\"hits\":").append(dns.hits).append(',')
        sb.append("\"forwarded\":").append(dns.forwarded).append(',')
        sb.append("\"failed\":").append(dns.failed).append(',')
        sb.append("\"ip\":").append(jstr(dns.ip)).append(',')
        sb.append("\"names\":").append(JsonUtil.strArray(dns.names))
        sb.append("},")
        sb.append("\"ifaces\":[")
        for ((index, iface) in snap.ifaces.withIndex()) {
            if (index > 0) sb.append(',')
            sb.append("{\"name\":").append(jstr(iface.name)).append(",\"ip\":").append(jstr(iface.ip)).append('}')
        }
        sb.append("]},")
        sb.append("\"sites\":[")
        for ((index, site) in sites.withIndex()) {
            if (index > 0) sb.append(',')
            val mount = mountById[site.id]
            val opts = mount?.opts ?: store?.siteOptions?.get(site.id) ?: SiteOptions()
            val files = try {
                mount?.content?.listFiles() ?: emptyList()
            } catch (_: Throwable) {
                emptyList()
            }
            val htmlFiles = files.filter { isHtmlPath(it.rel) }.map { it.rel }
            val otherFiles = files.filter { !isHtmlPath(it.rel) }.map { it.rel }.take(200)
            val resolvedEntry = mount?.entry ?: ""
            val origin = mount?.origin ?: backend.siteOrigin(site.id)
            sb.append("{\"id\":").append(jstr(site.id))
            sb.append(",\"slug\":").append(jstr(site.slug))
            sb.append(",\"title\":").append(jstr(site.title))
            sb.append(",\"path\":").append(jstr("/${site.slug}/"))
            sb.append(",\"entry\":").append(jstr(site.entry ?: ""))
            sb.append(",\"entryDownload\":").append(site.entryDownload)
            sb.append(",\"forceListing\":").append(opts.forceListing)
            sb.append(",\"dataEnabled\":").append(site.dataEnabled)
            sb.append(",\"resolvedEntry\":").append(jstr(resolvedEntry))
            sb.append(",\"files\":").append(files.size)
            sb.append(",\"htmls\":").append(htmlFiles.size)
            sb.append(",\"size\":").append(files.sumOf { it.size })
            sb.append(",\"origin\":").append(jstr(origin))
            sb.append(",\"directPath\":").append(jstr(backend.siteDirectPath(site.id)))
            sb.append(",\"available\":").append(mount?.available ?: false)
            sb.append(",\"enabled\":").append(opts.enabled)
            sb.append(",\"order\":").append(opts.order)
            sb.append(",\"badge\":").append(jstr(opts.badge))
            sb.append(",\"description\":").append(jstr(opts.description))
            sb.append(",\"portalHidden\":").append(opts.portalHidden)
            sb.append(",\"passwordSet\":").append(opts.passwordSet)
            sb.append(",\"allowDownload\":").append(opts.allowDownload)
            sb.append(",\"maintenance\":").append(opts.maintenance)
            sb.append(",\"maintenanceMessage\":").append(jstr(opts.maintenanceMessage))
            sb.append(",\"redirectUrl\":").append(jstr(opts.redirectUrl))
            sb.append(",\"cacheSeconds\":").append(opts.cacheSeconds)
            sb.append(",\"customHeaders\":[")
            for ((hIndex, h) in opts.customHeaders.withIndex()) {
                if (hIndex > 0) sb.append(',')
                sb.append("{\"name\":").append(jstr(h.name)).append(",\"value\":").append(jstr(h.value)).append('}')
            }
            sb.append("],\"customHeadersText\":").append(jstr(SiteOptionsRules.headersToText(opts.customHeaders)))
            sb.append(",\"custom404\":").append(jstr(opts.custom404))
            sb.append(",\"allowlistOnly\":").append(opts.allowlistOnly)
            sb.append(",\"hourlyLimit\":").append(opts.hourlyLimit)
            sb.append(",\"expiresAt\":").append(opts.expiresAt)
            sb.append(",\"openFrom\":").append(jstr(opts.openFrom))
            sb.append(",\"openTo\":").append(jstr(opts.openTo))
            sb.append(",\"dailyBytesLimit\":").append(opts.dailyBytesLimit)
            sb.append(",\"aliases\":").append(JsonUtil.strArray(opts.aliases))
            sb.append(",\"blockedExts\":").append(JsonUtil.strArray(opts.blockedExts))
            sb.append(",\"hidePatterns\":").append(JsonUtil.strArray(opts.hidePatterns))
            sb.append(",\"hotlinkProtect\":").append(opts.hotlinkProtect)
            sb.append(",\"allowedReferers\":").append(JsonUtil.strArray(opts.allowedReferers))
            sb.append(",\"forceDownloadAll\":").append(opts.forceDownloadAll)
            sb.append(",\"noListing\":").append(opts.noListing)
            sb.append(",\"maxFileMb\":").append(opts.maxFileMb)
            sb.append(",\"totalLimit\":").append(opts.totalLimit)
            sb.append(",\"category\":").append(jstr(opts.category))
            sb.append(",\"markdownRender\":").append(opts.markdownRender)
            sb.append(",\"mimeMap\":").append(jstr(opts.mimeOverrides.joinToString("\n")))
            sb.append(",\"injectHtml\":").append(jstr(opts.injectHtml))
            sb.append(",\"portalBackButton\":").append(opts.portalBackButton)
            sb.append(",\"noindex\":").append(opts.noindex)
            sb.append(",\"autoRobots\":").append(opts.autoRobots)
            sb.append(",\"apiIndex\":").append(opts.apiIndex)
            sb.append(",\"maxListing\":").append(opts.maxListing)
            sb.append(",\"ipAllow\":").append(JsonUtil.strArray(opts.ipAllow))
            sb.append(",\"ipBlock\":").append(JsonUtil.strArray(opts.ipBlock))
            sb.append(",\"changeNote\":").append(jstr(opts.changeNote))
            sb.append(",\"searchEnabled\":").append(opts.searchEnabled)
            sb.append(",\"domains\":").append(JsonUtil.strArray(opts.domains))
            sb.append(",\"bindIps\":").append(JsonUtil.strArray(opts.bindIps))
            sb.append(",\"entryIps\":").append(JsonUtil.strArray(opts.entryIps))
            // ---- 3.9.0 网盘式提取码 ----
            sb.append(",\"extractEnabled\":").append(opts.extractEnabled)
            sb.append(",\"extractActive\":").append(opts.extractActive)
            sb.append(",\"extractTitle\":").append(jstr(opts.extractTitle))
            sb.append(",\"extractHeading\":").append(jstr(opts.extractHeading))
            sb.append(",\"extractMessage\":").append(jstr(opts.extractMessage))
            sb.append(",\"extractPlaceholder\":").append(jstr(opts.extractPlaceholder))
            sb.append(",\"extractButton\":").append(jstr(opts.extractButton))
            sb.append(",\"extractCodes\":[")
            for ((ecIndex, ec) in opts.extractCodes.withIndex()) {
                if (ecIndex > 0) sb.append(',')
                sb.append("{\"code\":").append(jstr(ec.code))
                    .append(",\"name\":").append(jstr(ec.name))
                    .append(",\"identityId\":").append(jstr(ec.identityId))
                    .append(",\"target\":").append(jstr(ec.target))
                    .append(",\"note\":").append(jstr(ec.note))
                    .append(",\"enabled\":").append(ec.enabled).append('}')
            }
            sb.append(']')
            // ---- 3.10.0 一次性表单链接（UUID 后缀） ----
            sb.append(",\"formLinks\":[")
            val fls = store?.formLinks?.snapshot(site.id) ?: emptyList()
            for ((flIndex, fl) in fls.withIndex()) {
                if (flIndex > 0) sb.append(',')
                sb.append("{\"id\":").append(jstr(fl.id))
                    .append(",\"label\":").append(jstr(fl.label))
                    .append(",\"landing\":").append(jstr(fl.landing))
                    .append(",\"state\":").append(jstr(fl.state))
                    .append(",\"createdAt\":").append(fl.createdAt)
                    .append(",\"expiresAt\":").append(fl.expiresAt)
                    .append(",\"openedAt\":").append(fl.openedAt)
                    .append(",\"closedAt\":").append(fl.closedAt)
                    .append(",\"openedIp\":").append(jstr(fl.openedIp))
                    .append('}')
            }
            sb.append(']')
            sb.append(",\"collectionCount\":").append(store?.data?.collections(site.id)?.size ?: 0)
            val siteStat = analyticsSnap?.sites?.get(site.slug)
            sb.append(",\"statRequests\":").append(siteStat?.requests ?: 0L)
            sb.append(",\"statBytes\":").append(siteStat?.bytes ?: 0L)
            sb.append(",\"statLastAt\":").append(siteStat?.lastAt ?: 0L)
            sb.append(",\"htmlFiles\":").append(JsonUtil.strArray(htmlFiles))
            sb.append(",\"otherFiles\":").append(JsonUtil.strArray(otherFiles))
            sb.append(",\"collections\":[")
            val cols = store?.data?.collections(site.id) ?: emptyList()
            for ((cIndex, col) in cols.withIndex()) {
                if (cIndex > 0) sb.append(',')
                sb.append("{\"name\":").append(jstr(col.name)).append(",\"count\":").append(col.count)
                    .append(",\"bytes\":").append(col.bytes).append('}')
            }
            sb.append("]}")
        }
        sb.append("],")
        sb.append("\"visitors\":").append(visitorsJson(rules, analyticsSnap)).append(',')
        sb.append("\"blocks\":").append(blocksJson(blocks)).append(',')
        sb.append("\"tickets\":").append(ticketsJson(tickets, System.currentTimeMillis())).append(',')
        sb.append("\"candidates\":").append(candidatesJson(analyticsSnap, rules, blocks)).append(',')
        sb.append("\"auditCount\":").append(store?.audit?.snapshot()?.size ?: 0).append(',')
        sb.append("\"stats\":").append(statsJson(backend, analyticsSnap, store))
        sb.append(',')
        val dev = backend.deviceInfo()
        val lowSpace = snap.lowSpaceMb > 0 && dev.diskTotalBytes > 0 && dev.diskFreeBytes >= 0 &&
            dev.diskFreeBytes < snap.lowSpaceMb.toLong() * 1024L * 1024L
        sb.append("\"device\":{\"batteryPercent\":").append(dev.batteryPercent)
        sb.append(",\"charging\":").append(dev.charging)
        sb.append(",\"diskFreeBytes\":").append(dev.diskFreeBytes)
        sb.append(",\"diskTotalBytes\":").append(dev.diskTotalBytes)
        sb.append(",\"storagePath\":").append(jstr(dev.storagePath))
        sb.append(",\"nativeLoaded\":").append(dev.nativeLoaded)
        sb.append(",\"lowSpace\":").append(lowSpace).append('}')
        sb.append(',')
        sb.append("\"runtime\":{")
        val lv = live
        sb.append("\"uptimeSec\":").append(lv?.uptimeSec ?: 0L)
        sb.append(",\"startedAt\":").append(lv?.startedAt ?: 0L)
        sb.append(",\"activeConnections\":").append(lv?.activeConnections ?: 0)
        sb.append(",\"totalConnections\":").append(lv?.totalConnections ?: 0L)
        sb.append(",\"sentBytes\":").append(lv?.sentBytes ?: 0L)
        sb.append(",\"cacheFiles\":").append(lv?.cacheFiles ?: 0)
        sb.append(",\"cacheBytes\":").append(lv?.cacheBytes ?: 0L)
        sb.append(",\"keepAliveReused\":").append(lv?.keepAliveReused ?: 0L)
        sb.append(",\"gzipSavedBytes\":").append(lv?.gzipSavedBytes ?: 0L)
        sb.append(",\"autoBans\":[")
        val bans = lv?.autoBans ?: emptyList()
        for ((bi, b) in bans.withIndex()) {
            if (bi > 0) sb.append(',')
            sb.append("{\"ip\":").append(jstr(b.ip)).append(",\"until\":").append(b.until)
                .append(",\"reason\":").append(jstr(b.reason)).append(",\"hits\":").append(b.hits).append('}')
        }
        sb.append("]")
        sb.append(",\"startupMs\":").append(lv?.startupMs ?: 0L)
        sb.append(",\"onlineNow\":").append(lv?.onlineNow ?: 0)
        sb.append(",\"manualBans\":[")
        val mBans = lv?.manualBans ?: emptyList()
        for ((bi, b) in mBans.withIndex()) {
            if (bi > 0) sb.append(',')
            sb.append("{\"ip\":").append(jstr(b.ip)).append(",\"until\":").append(b.until)
                .append(",\"reason\":").append(jstr(b.reason)).append(",\"hits\":").append(b.hits).append('}')
        }
        sb.append("],\"samples\":[")
        val samples = lv?.samples ?: emptyList()
        for ((si, sp) in samples.withIndex()) {
            if (si > 0) sb.append(',')
            sb.append("{\"t\":").append(sp.t).append(",\"active\":").append(sp.active)
                .append(",\"reqMin\":").append(sp.reqMin).append(",\"bytes\":").append(sp.bytes).append('}')
        }
        sb.append("]}")
        sb.append(',')
        sb.append("\"recent\":[")
        val recent = analyticsSnap?.recent ?: emptyList()
        for ((ri, e) in recent.takeLast(8).reversed().withIndex()) {
            if (ri > 0) sb.append(',')
            sb.append(logEntryJson(e))
        }
        sb.append(']')
        sb.append('}')
        return sb.toString()
    }

    fun visitorsJson(rules: List<VisitorRule>, snap: AnalyticsSnapshot?): String {
        val sb = StringBuilder("[")
        for ((index, rule) in rules.withIndex()) {
            if (index > 0) sb.append(',')
            var hits = 0L
            var blocked = 0L
            var lastSeen = 0L
            val ips = ArrayList<String>()
            if (snap != null) {
                for ((ip, stat) in snap.visitors) {
                    if (!Visitors.matches(rule.pattern, ip)) continue
                    if (stat.requests <= 0) continue
                    hits += maxOf(0L, stat.requests - stat.blocked)
                    blocked += stat.blocked
                    if (stat.lastSeen > lastSeen) lastSeen = stat.lastSeen
                    if (ips.size < 5) ips.add(ip)
                }
            }
            sb.append("{\"id\":").append(jstr(rule.id))
            sb.append(",\"name\":").append(jstr(rule.name))
            sb.append(",\"pattern\":").append(jstr(rule.pattern))
            sb.append(",\"note\":").append(jstr(rule.note))
            sb.append(",\"createdAt\":").append(rule.createdAt)
            sb.append(",\"hits\":").append(hits)
            sb.append(",\"blocked\":").append(blocked)
            sb.append(",\"lastSeen\":").append(lastSeen)
            sb.append(",\"expiresAt\":").append(rule.expiresAt)
            sb.append(",\"expired\":").append(rule.expired(System.currentTimeMillis()))
            sb.append(",\"ips\":[").append(ips.joinToString(",") { jstr(it) }).append("]}")
        }
        sb.append("]")
        return sb.toString()
    }

    fun blocksJson(blocks: List<VisitorRule>): String {
        val sb = StringBuilder("[")
        for ((index, b) in blocks.withIndex()) {
            if (index > 0) sb.append(',')
            sb.append("{\"id\":").append(jstr(b.id))
            sb.append(",\"name\":").append(jstr(b.name))
            sb.append(",\"pattern\":").append(jstr(b.pattern))
            sb.append(",\"note\":").append(jstr(b.note))
            sb.append(",\"createdAt\":").append(b.createdAt).append('}')
        }
        sb.append("]")
        return sb.toString()
    }

    fun ticketsJson(tickets: List<AccessTicket>, now: Long): String {
        val sb = StringBuilder("[")
        var first = true
        for (t in tickets) {
            if (!first) sb.append(',')
            first = false
            val active = t.active(now)
            val status = when {
                t.revoked -> "revoked"
                t.expiresAt <= now -> "expired"
                t.maxUses > 0 && t.uses >= t.maxUses -> "used"
                else -> "active"
            }
            sb.append("{\"id\":").append(jstr(t.id))
            sb.append(",\"label\":").append(jstr(t.label))
            sb.append(",\"token\":").append(jstr(t.token))
            sb.append(",\"url\":").append(jstr("/?ticket=${t.token}"))
            sb.append(",\"createdAt\":").append(t.createdAt)
            sb.append(",\"expiresAt\":").append(t.expiresAt)
            sb.append(",\"maxUses\":").append(t.maxUses)
            sb.append(",\"uses\":").append(t.uses)
            sb.append(",\"revoked\":").append(t.revoked)
            sb.append(",\"site\":").append(jstr(t.site))
            sb.append(",\"lastUsedAt\":").append(t.lastUsedAt)
            sb.append(",\"usage\":[").append(t.usageList().take(20).joinToString(",") {
                "{\"ts\":" + it.first + ",\"ip\":" + jstr(it.second) + "}"
            }).append("]")
            sb.append(",\"active\":").append(active)
            sb.append(",\"status\":").append(jstr(status))
            sb.append(",\"statusText\":").append(jstr(when (status) {
                "active" -> "有效"
                "used" -> "已用尽"
                "expired" -> "已过期"
                else -> "已撤销"
            }))
            sb.append('}')
        }
        sb.append("]")
        return sb.toString()
    }

    /** Active visitor IPs that are neither allow-listed nor blocked. */
    fun candidatesJson(snap: AnalyticsSnapshot?, rules: List<VisitorRule>, blocks: List<VisitorRule>): String {
        val sb = StringBuilder("[")
        if (snap != null) {
            val list = snap.visitors.entries.filter { (ip, v) ->
                v.requests > 0 && !ip.startsWith("127.") && ip != "::1" && ip != "0:0:0:0:0:0:0:1" &&
                    rules.none { Visitors.matches(it.pattern, ip) } && blocks.none { Visitors.matches(it.pattern, ip) }
            }.sortedByDescending { it.value.lastSeen }.take(30)
            for ((index, pair) in list.withIndex()) {
                val ip = pair.key
                val v = pair.value
                if (index > 0) sb.append(',')
                sb.append("{\"ip\":").append(jstr(ip))
                sb.append(",\"requests\":").append(v.requests)
                sb.append(",\"blocked\":").append(v.blocked)
                sb.append(",\"lastSeen\":").append(v.lastSeen)
                sb.append(",\"lastSeenText\":").append(jstr(timeText(v.lastSeen)))
                sb.append(",\"lastPath\":").append(jstr(v.lastPath))
                sb.append(",\"lastSite\":").append(jstr(v.lastSite))
                sb.append(",\"name\":").append(jstr(v.name)).append('}')
            }
        }
        sb.append("]")
        return sb.toString()
    }

    fun statsJson(backend: AdminBackend, snap: AnalyticsSnapshot?, st: LocalStore?): String {
        val sb = StringBuilder("{")
        sb.append("\"totalRequests\":").append(snap?.totalRequests ?: 0L).append(',')
        sb.append("\"totalBlocked\":").append(snap?.totalBlocked ?: 0L).append(',')
        sb.append("\"totalBytes\":").append(snap?.totalBytes ?: 0L).append(',')
        sb.append("\"totalVisitors\":").append(snap?.visitors?.size ?: 0).append(',')
        val now = System.currentTimeMillis()
        val todayKey = st?.analytics?.dateKey(now) ?: ""
        val today = snap?.days?.firstOrNull { it.first == todayKey }?.second
        sb.append("\"today\":{\"date\":").append(jstr(todayKey))
        sb.append(",\"requests\":").append(today?.requests ?: 0L)
        sb.append(",\"blocked\":").append(today?.blocked ?: 0L)
        sb.append(",\"bytes\":").append(today?.bytes ?: 0L).append("},\"days\":[")
        val days = snap?.days ?: emptyList()
        for ((index, pair) in days.withIndex()) {
            if (index > 0) sb.append(',')
            sb.append("{\"date\":").append(jstr(pair.first))
            sb.append(",\"requests\":").append(pair.second.requests)
            sb.append(",\"blocked\":").append(pair.second.blocked)
            sb.append(",\"bytes\":").append(pair.second.bytes).append('}')
        }
        sb.append("],\"sites\":[")
        val sites = backend.sitesSnapshot()
        for ((index, site) in sites.withIndex()) {
            if (index > 0) sb.append(',')
            val stat = snap?.sites?.get(site.slug)
            sb.append("{\"id\":").append(jstr(site.id))
            sb.append(",\"slug\":").append(jstr(site.slug))
            sb.append(",\"title\":").append(jstr(site.title))
            sb.append(",\"requests\":").append(stat?.requests ?: 0L)
            sb.append(",\"bytes\":").append(stat?.bytes ?: 0L)
            sb.append(",\"lastAt\":").append(stat?.lastAt ?: 0L).append('}')
        }
        // Close the sites array + the root object; dropLast(1) below removes the closing brace
        // and the 2.5.0 analytics fields are appended in its place before the final brace.
        sb.append("]}")
        val sb2 = StringBuilder()
        // ---- 2.5.0 analytics ----
        val hourly = snap?.hourly ?: List(24) { 0L }
        sb2.append(",\"hourly\":[").append(hourly.joinToString(",")).append(']')
        val rec = snap?.recent ?: emptyList()
        fun top(map: Map<String, Int>, n: Int): String =
            map.entries.sortedByDescending { it.value }.take(n).joinToString(",", "[", "]") { "{\"k\":" + jstr(it.key) + ",\"n\":" + it.value + "}" }
        val pathCount = HashMap<String, Int>()
        val ipCount = HashMap<String, Int>()
        val uaCount = HashMap<String, Int>()
        val statusCount = HashMap<String, Int>()
        for (e in rec) {
            pathCount[e.path] = (pathCount[e.path] ?: 0) + 1
            ipCount[e.ip] = (ipCount[e.ip] ?: 0) + 1
            if (e.ua.isNotEmpty()) uaCount[e.ua.take(80)] = (uaCount[e.ua.take(80)] ?: 0) + 1
            statusCount[e.status.toString()] = (statusCount[e.status.toString()] ?: 0) + 1
        }
        sb2.append(",\"topPaths\":").append(top(pathCount, 10))
        sb2.append(",\"topIps\":").append(top(ipCount, 10))
        sb2.append(",\"topUas\":").append(top(uaCount, 5))
        sb2.append(",\"statusDist\":").append(top(statusCount, 12))
        val fh = snap?.fileHits ?: emptyMap()
        sb2.append(",\"topFiles\":[").append(fh.entries.sortedByDescending { it.value }.take(10).joinToString(",") {
            val s0 = it.key.substringBefore('|')
            val p0 = it.key.substringAfter('|')
            "{\"site\":" + jstr(s0) + ",\"path\":" + jstr(p0) + ",\"n\":" + it.value + "}"
        }).append(']')
        val nowMs = System.currentTimeMillis()
        val online = rec.filter { nowMs - it.ts <= 60_000L }.map { it.ip }.distinct().size
        sb2.append(",\"onlineNow\":").append(online)
        sb2.append(",\"heat\":").append(sitesJsonHeat(snap, backend.sitesSnapshot()))
        sb2.append('}')
        return sb.toString().dropLast(1) + sb2.toString()
    }

    private fun sitesJsonHeat(snap: AnalyticsSnapshot?, sites: List<Site>): String {
        val day = snap?.days?.lastOrNull()?.second
        val todayKey = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(java.util.Date())
        val today = snap?.days?.firstOrNull { it.first == todayKey }?.second
        // Per-site today heat is approximated from today's recent-log entries; null-safe.
        val counts = HashMap<String, Int>()
        for (e in snap?.recent ?: emptyList()) {
            if (e.site.isNotEmpty()) counts[e.site] = (counts[e.site] ?: 0) + 1
        }
        return counts.entries.sortedByDescending { it.value }.joinToString(",", "{", "}") { jstr(it.key) + ":" + it.value }
    }

    // ---------------------------------------------------------------------
    // Logs / audit / exports
    // ---------------------------------------------------------------------

    fun logEntryJson(e: LogEntry): String {
        val sb = StringBuilder("{")
        sb.append("\"time\":").append(jstr(timeText(e.ts)))
        sb.append(",\"ts\":").append(e.ts)
        sb.append(",\"ip\":").append(jstr(e.ip))
        sb.append(",\"name\":").append(jstr(e.name))
        sb.append(",\"site\":").append(jstr(e.site))
        sb.append(",\"method\":").append(jstr(e.method))
        sb.append(",\"path\":").append(jstr(e.path))
        sb.append(",\"status\":").append(e.status)
        sb.append(",\"bytes\":").append(e.bytes)
        sb.append(",\"kind\":").append(jstr(e.kind))
        sb.append(",\"ua\":").append(jstr(e.ua))
        sb.append('}')
        return sb.toString()
    }

    fun logsJson(snap: AnalyticsSnapshot, query: Map<String, String>, limit: Int, retention: Int): String {
        val siteFilter = query["site"]?.trim().orEmpty()
        val kindFilter = query["kind"]?.trim().orEmpty()
        val statusFilter = query["status"]?.trim().orEmpty()
        val q = query["q"]?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val matched = ArrayList<LogEntry>()
        for (entry in snap.recent.asReversed()) {
            if (siteFilter.isNotEmpty() && entry.site != siteFilter) continue
            if (kindFilter.isNotEmpty() && entry.kind != kindFilter) continue
            if (statusFilter == "blocked" && entry.kind != "blocked") continue
            if (statusFilter == "ratelimit" && entry.kind != "ratelimit") continue
            if (statusFilter == "ok" && (entry.kind == "blocked" || entry.kind == "ratelimit" || entry.status >= 400)) continue
            if (statusFilter == "error" && (entry.kind == "blocked" || entry.kind == "ratelimit" || entry.status < 400)) continue
            if (q.isNotEmpty()) {
                val hay = (entry.ip + " " + entry.name + " " + entry.path + " " + entry.ua + " " + entry.site).lowercase(Locale.ROOT)
                if (!hay.contains(q)) continue
            }
            matched.add(entry)
        }
        val shown = matched.take(limit)
        var s2 = 0
        var s3 = 0
        var s4 = 0
        var s5 = 0
        for (e in matched) {
            when (e.status / 100) {
                2 -> s2++
                3 -> s3++
                4 -> s4++
                5 -> s5++
            }
        }
        val sb = StringBuilder("{")
        sb.append("\"ok\":true,\"total\":").append(matched.size).append(',')
        sb.append("\"retention\":").append(retention).append(',')
        sb.append("\"summary\":{\"s2\":").append(s2).append(",\"s3\":").append(s3)
            .append(",\"s4\":").append(s4).append(",\"s5\":").append(s5).append("},")
        sb.append("\"entries\":[")
        for ((index, e) in shown.withIndex()) {
            if (index > 0) sb.append(',')
            sb.append(logEntryJson(e))
        }
        sb.append("]}")
        return sb.toString()
    }

    fun logsExportJson(backend: AdminBackend, st: LocalStore, now: Long): String {
        val snap = st.analytics.snapshot()
        val sb = StringBuilder("{")
        sb.append("\"ok\":true,\"app\":\"LanPage\",\"version\":").append(jstr(backend.version()))
        sb.append(",\"exportedAt\":").append(jstr(timeText(now)))
        sb.append(",\"totals\":{\"requests\":").append(snap.totalRequests)
        sb.append(",\"blocked\":").append(snap.totalBlocked)
        sb.append(",\"bytes\":").append(snap.totalBytes)
        sb.append(",\"visitors\":").append(snap.visitors.size).append("},\"days\":[")
        for ((index, pair) in snap.days.withIndex()) {
            if (index > 0) sb.append(',')
            sb.append("{\"date\":").append(jstr(pair.first)).append(",\"requests\":").append(pair.second.requests)
                .append(",\"blocked\":").append(pair.second.blocked).append(",\"bytes\":").append(pair.second.bytes).append('}')
        }
        sb.append("],\"sites\":[")
        var first = true
        for ((slug, stat) in snap.sites) {
            if (!first) sb.append(',')
            first = false
            sb.append("{\"slug\":").append(jstr(slug)).append(",\"requests\":").append(stat.requests)
                .append(",\"bytes\":").append(stat.bytes).append(",\"lastAt\":").append(stat.lastAt).append('}')
        }
        sb.append("],\"visitors\":[")
        first = true
        for ((ip, v) in snap.visitors) {
            if (!first) sb.append(',')
            first = false
            sb.append("{\"ip\":").append(jstr(ip)).append(",\"firstSeen\":").append(jstr(timeText(v.firstSeen)))
                .append(",\"lastSeen\":").append(jstr(timeText(v.lastSeen))).append(",\"requests\":").append(v.requests)
                .append(",\"bytes\":").append(v.bytes).append(",\"blocked\":").append(v.blocked)
                .append(",\"name\":").append(jstr(v.name)).append(",\"lastPath\":").append(jstr(v.lastPath))
                .append(",\"lastSite\":").append(jstr(v.lastSite)).append(",\"lastUa\":").append(jstr(v.lastUa)).append('}')
        }
        sb.append("],\"visitorRules\":[")
        for ((index, rule) in st.visitors.snapshot().withIndex()) {
            if (index > 0) sb.append(',')
            sb.append("{\"name\":").append(jstr(rule.name)).append(",\"pattern\":").append(jstr(rule.pattern))
                .append(",\"note\":").append(jstr(rule.note)).append(",\"createdAt\":").append(jstr(timeText(rule.createdAt))).append('}')
        }
        sb.append("],\"logs\":[")
        for ((index, e) in snap.recent.withIndex()) {
            if (index > 0) sb.append(',')
            sb.append(logEntryJson(e))
        }
        sb.append("]}")
        return sb.toString()
    }

    fun dataExportJson(site: Site, st: LocalStore, now: Long): String {
        val all = st.data.exportSite(site.id)
        val sb = StringBuilder("{")
        sb.append("\"ok\":true,\"exportedAt\":").append(jstr(timeText(now)))
        sb.append(",\"site\":{\"id\":").append(jstr(site.id)).append(",\"slug\":").append(jstr(site.slug))
            .append(",\"title\":").append(jstr(site.title)).append("},\"collections\":{")
        var i = 0
        for ((name, records) in all) {
            if (i++ > 0) sb.append(',')
            sb.append(jstr(name)).append(':').append(records(records))
        }
        sb.append("}}")
        return sb.toString()
    }

    fun accessExportJson(backend: AdminBackend, st: LocalStore, now: Long): String {
        val sb = StringBuilder("{")
        sb.append("\"ok\":true,\"app\":\"LanPage\",\"version\":").append(jstr(backend.version()))
        sb.append(",\"exportedAt\":").append(jstr(timeText(now)))
        sb.append(",\"visitorRules\":[")
        for ((index, rule) in st.visitors.snapshot().withIndex()) {
            if (index > 0) sb.append(',')
            sb.append("{\"id\":").append(jstr(rule.id)).append(",\"name\":").append(jstr(rule.name))
                .append(",\"pattern\":").append(jstr(rule.pattern)).append(",\"note\":").append(jstr(rule.note))
                .append(",\"createdAt\":").append(jstr(timeText(rule.createdAt))).append('}')
        }
        sb.append("],\"blocks\":[")
        for ((index, b) in st.blocks.snapshot().withIndex()) {
            if (index > 0) sb.append(',')
            sb.append("{\"id\":").append(jstr(b.id)).append(",\"name\":").append(jstr(b.name))
                .append(",\"pattern\":").append(jstr(b.pattern)).append(",\"note\":").append(jstr(b.note))
                .append(",\"createdAt\":").append(jstr(timeText(b.createdAt))).append('}')
        }
        sb.append("],\"tickets\":[")
        for ((index, t) in st.tickets.snapshot().withIndex()) {
            if (index > 0) sb.append(',')
            sb.append("{\"id\":").append(jstr(t.id)).append(",\"label\":").append(jstr(t.label))
                .append(",\"token\":").append(jstr(t.token)).append(",\"createdAt\":").append(jstr(timeText(t.createdAt)))
                .append(",\"expiresAt\":").append(jstr(timeText(t.expiresAt))).append(",\"maxUses\":").append(t.maxUses)
                .append(",\"uses\":").append(t.uses).append(",\"revoked\":").append(t.revoked)
                .append(",\"site\":").append(jstr(t.site)).append(",\"lastUsedAt\":").append(jstr(timeText(t.lastUsedAt))).append('}')
        }
        sb.append("]}")
        return sb.toString()
    }

    fun auditJson(st: LocalStore, query: Map<String, String>, limit: Int): String {
        val q = query["q"]?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val all = st.audit.snapshot()
        val matched = all.filter { e ->
            q.isEmpty() || (e.ip + " " + e.action + " " + e.detail).lowercase(Locale.ROOT).contains(q)
        }
        val shown = matched.take(limit)
        val sb = StringBuilder("{")
        sb.append("\"ok\":true,\"total\":").append(matched.size).append(",\"retention\":").append(AuditStore.MAX_ENTRIES).append(",\"entries\":[")
        for ((index, e) in shown.withIndex()) {
            if (index > 0) sb.append(',')
            sb.append("{\"time\":").append(jstr(timeText(e.ts)))
            sb.append(",\"ts\":").append(e.ts)
            sb.append(",\"ip\":").append(jstr(e.ip))
            sb.append(",\"action\":").append(jstr(e.action))
            sb.append(",\"detail\":").append(jstr(e.detail))
            sb.append(",\"ok\":").append(e.ok).append('}')
        }
        sb.append("]}")
        return sb.toString()
    }

    fun auditExportJson(backend: AdminBackend, st: LocalStore, now: Long): String {
        val sb = StringBuilder("{")
        sb.append("\"ok\":true,\"app\":\"LanPage\",\"version\":").append(jstr(backend.version()))
        sb.append(",\"exportedAt\":").append(jstr(timeText(now))).append(",\"entries\":[")
        for ((index, e) in st.audit.snapshot().withIndex()) {
            if (index > 0) sb.append(',')
            sb.append("{\"time\":").append(jstr(timeText(e.ts))).append(",\"ts\":").append(e.ts)
                .append(",\"ip\":").append(jstr(e.ip)).append(",\"action\":").append(jstr(e.action))
                .append(",\"detail\":").append(jstr(e.detail)).append(",\"ok\":").append(e.ok).append('}')
        }
        sb.append("]}")
        return sb.toString()
    }
}