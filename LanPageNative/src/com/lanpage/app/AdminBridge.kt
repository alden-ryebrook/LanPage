package com.lanpage.app

import java.io.File
import java.security.SecureRandom
import java.util.Locale

data class AdminCredentials(val user: String, val pass: String)

const val DEFAULT_PORTAL_TITLE = "轻页 · 我的局域网小站"
const val DEFAULT_PORTAL_SUBTITLE = "手机上的局域网小站 · 只读静态文件"
const val VISITOR_MODE_OPEN = "open"
const val VISITOR_MODE_ALLOWLIST = "allowlist"
const val DEFAULT_LOG_LIMIT = 500
const val DEFAULT_HTTPS_PORT = 8443
const val STARTUP_MODE_AUTO = "auto"
const val STARTUP_MODE_CONFIRM = "confirm"
const val STARTUP_MODE_MANUAL = "manual"
val PORTAL_THEMES = listOf("green", "indigo", "brick", "amber")

/** Effective portal presentation settings (null fields fall back to server defaults). */
data class PortalConfig(
    val title: String? = null,
    val subtitle: String? = null,
    val enabled: Boolean = true,
    val directoryListing: Boolean = true,
    val announcement: String = "",
    val footer: String = "",
    val theme: String = "green",
    val accent: String = ""
)

data class AdminServerSnapshot(
    val version: String,
    val port: Int,
    val bindMode: String,
    val bindIp: String,
    val manualIp: String,
    val autoStart: Boolean,
    val ifaces: List<LanIface>,
    val portalTitle: String = DEFAULT_PORTAL_TITLE,
    val portalSubtitle: String = DEFAULT_PORTAL_SUBTITLE,
    val portalEnabled: Boolean = true,
    val directoryListing: Boolean = true,
    val visitorMode: String = VISITOR_MODE_OPEN,
    val logLimit: Int = DEFAULT_LOG_LIMIT,
    val startupMode: String = STARTUP_MODE_AUTO,
    val httpsEnabled: Boolean = false,
    val httpsPort: Int = DEFAULT_HTTPS_PORT,
    val httpsRedirect: Boolean = false,
    val customDomains: String = "",
    val portalAnnouncement: String = "",
    val portalFooter: String = "",
    val portalTheme: String = "green",
    val globalRateLimit: Int = 0,
    val storeWriteLimit: Int = 30,
    val loginMaxFails: Int = 5,
    val loginLockMinutes: Int = 1,
    val sessionTimeoutMinutes: Int = 720,
    val frameProtect: Boolean = true,
    // ---- 2.4.0 ----
    val logKeepDays: Int = 0,
    val speedtestEnabled: Boolean = false,
    val healthzEnabled: Boolean = true,
    val workerThreads: Int = 8,
    val rateLimitExempt: String = "",
    val maxConnPerIp: Int = 0,
    val autoBanEnabled: Boolean = false,
    val autoBanThreshold: Int = 20,
    val autoBanMinutes: Int = 10,
    val dailyStopTime: String = "",
    val idleStopMinutes: Int = 0,
    val lowSpaceMb: Int = 500,
    // ---- 2.5.0 ----
    val adminAllowlist: String = "",
    val globalMaintenance: Boolean = false,
    val globalMaintenanceMsg: String = "",
    val uaBlocklist: String = "",
    val bandwidthKbps: Int = 0,
    val dailyIpLimit: Int = 0,
    val sensitiveGuard: Boolean = true,
    val strictMethods: Boolean = false,
    val globalHeaders: String = "",
    val logNoUa: Boolean = false,
    val backupEnabled: Boolean = false,
    val backupTime: String = "03:00",
    val backupKeep: Int = 7,
    val portalAccent: String = ""
)

/** 2.3.0 tunables saved through /admin/api/settings/advanced. */
data class AdvancedSettings(
    val startupMode: String = STARTUP_MODE_AUTO,
    val httpsEnabled: Boolean = false,
    val httpsPort: Int = DEFAULT_HTTPS_PORT,
    val httpsRedirect: Boolean = false,
    val customDomains: String = "",
    val portalAnnouncement: String = "",
    val portalFooter: String = "",
    val portalTheme: String = "green",
    val globalRateLimit: Int = 0,
    val storeWriteLimit: Int = 30,
    val loginMaxFails: Int = 5,
    val loginLockMinutes: Int = 1,
    val sessionTimeoutMinutes: Int = 720,
    val frameProtect: Boolean = true,
    // ---- 2.4.0 ----
    val logKeepDays: Int = 0,
    val speedtestEnabled: Boolean = false,
    val healthzEnabled: Boolean = true,
    val workerThreads: Int = 8,
    val rateLimitExempt: String = "",
    val maxConnPerIp: Int = 0,
    val autoBanEnabled: Boolean = false,
    val autoBanThreshold: Int = 20,
    val autoBanMinutes: Int = 10,
    val dailyStopTime: String = "",
    val idleStopMinutes: Int = 0,
    val lowSpaceMb: Int = 500,
    // ---- 2.5.0 ----
    val adminAllowlist: String = "",
    val globalMaintenance: Boolean = false,
    val globalMaintenanceMsg: String = "",
    val uaBlocklist: String = "",
    val bandwidthKbps: Int = 0,
    val dailyIpLimit: Int = 0,
    val sensitiveGuard: Boolean = true,
    val strictMethods: Boolean = false,
    val globalHeaders: String = "",
    val logNoUa: Boolean = false,
    val backupEnabled: Boolean = false,
    val backupTime: String = "03:00",
    val backupKeep: Int = 7,
    val portalAccent: String = ""
)

val HHMM_RE = Regex("^([01]\\d|2[0-3]):[0-5][0-9]$")

fun isValidHhmm(text: String?): Boolean = text != null && HHMM_RE.matches(text)

fun isValidStartupMode(mode: String?): Boolean =
    mode == STARTUP_MODE_AUTO || mode == STARTUP_MODE_CONFIRM || mode == STARTUP_MODE_MANUAL

fun isValidPortalTheme(theme: String?): Boolean = theme != null && theme in PORTAL_THEMES

/** Validates and normalizes advanced settings; second value is an error message. */
fun validateAdvancedSettings(raw: AdvancedSettings): Pair<AdvancedSettings?, String?> {
    if (!isValidStartupMode(raw.startupMode)) return Pair(null, "启动方式不合法")
    if (raw.httpsPort !in 1024..65535) return Pair(null, "HTTPS 端口请填写 1024–65535 之间的数字")
    if (!isValidPortalTheme(raw.portalTheme)) return Pair(null, "门户配色不合法")
    if (raw.globalRateLimit !in 0..600) return Pair(null, "每 IP 每分钟请求上限需在 0–600 之间（0 表示不限）")
    if (raw.storeWriteLimit !in 0..600) return Pair(null, "数据接口写入上限需在 0–600 之间（0 表示不限）")
    if (raw.loginMaxFails !in 3..10) return Pair(null, "登录失败锁定次数需在 3–10 之间")
    if (raw.loginLockMinutes !in 1..30) return Pair(null, "登录锁定时长需在 1–30 分钟之间")
    if (raw.sessionTimeoutMinutes !in 15..720) return Pair(null, "后台会话超时需在 15–720 分钟之间")
    val domains = TlsSupport.cleanDnsNames(raw.customDomains)
    val rawDomainParts = raw.customDomains.split(',', '，', ' ', '\n', '\t', ';', '；').filter { it.isNotBlank() }
    if (domains.size > 10) return Pair(null, "自定义域名最多 10 个")
    if (rawDomainParts.any { it.trim().startsWith("*.") }) return Pair(null, "不支持通配域名（*.example.com），请填写具体域名")
    if (domains.size < rawDomainParts.count { it.trim().isNotEmpty() }) {
        return Pair(null, "自定义域名格式不正确，请填写如 lan.home、nas.lan 的域名（不含 http:// 与端口）")
    }
    val announcement = cleanPortalLongText(raw.portalAnnouncement, 200)
        ?: return Pair(null, "门户公告不能超过 200 个字符，且不能包含控制字符")
    val footer = cleanPortalLongText(raw.portalFooter, 80)
        ?: return Pair(null, "门户页脚不能超过 80 个字符，且不能包含控制字符")
    if (raw.logKeepDays !in 0..365) return Pair(null, "访问日志保留天数需在 0–365 之间（0 表示不自动清理）")
    if (raw.workerThreads !in 4..32) return Pair(null, "并发线程数需在 4–32 之间")
    if (raw.maxConnPerIp !in 0..64) return Pair(null, "单 IP 并发连接上限需在 0–64 之间（0 表示不限）")
    if (raw.autoBanThreshold !in 5..200) return Pair(null, "自动封禁阈值需在 5–200 之间")
    if (raw.autoBanMinutes !in 1..1440) return Pair(null, "自动封禁时长需在 1–1440 分钟之间")
    if (raw.idleStopMinutes !in 0..1440) return Pair(null, "空闲自动停止需在 0–1440 分钟之间（0 表示关闭）")
    if (raw.lowSpaceMb !in 0..102400) return Pair(null, "低存储告警阈值需在 0–102400 MB 之间（0 表示关闭）")
    val stopTime = raw.dailyStopTime.trim()
    if (stopTime.isNotEmpty() && stopTime != "0" && !isValidHhmm(stopTime)) return Pair(null, "每日定时停止时间格式应为 HH:mm（如 23:30），留空表示关闭")
    val exemptRaw = raw.rateLimitExempt.trim()
    val exemptList = ArrayList<String>()
    if (exemptRaw.isNotEmpty()) {
        for (tok in exemptRaw.split(',', '，', ';', '；', ' ', '\n', '\t')) {
            val t = tok.trim()
            if (t.isEmpty()) continue
            val okSingle = isValidIpv4(t)
            val okWild = t.split('.').let { parts ->
            parts.size == 4 && parts.all { part -> part == "*" || ((part.toIntOrNull() ?: 999) in 0..255 && (part.length == 1 || !part.startsWith("0"))) }
        }
            if (!okSingle && !okWild) return Pair(null, "免限速 IP 不合法：$t（填 192.168.1.5 或 192.168.1.*）")
            exemptList.add(t)
        }
        if (exemptList.size > 20) return Pair(null, "免限速 IP 最多 20 条")
    }
    // ---- 2.5.0 validation ----
    val (allowList, allowErr) = cleanIpPatternList(raw.adminAllowlist, 20, "后台访问白名单")
    if (allowList == null) return Pair(null, allowErr)
    val (uaList, uaErr) = cleanUaBlocklist(raw.uaBlocklist)
    if (uaList == null) return Pair(null, uaErr)
    val maintMsg = cleanPortalLongText(raw.globalMaintenanceMsg, 200)
        ?: return Pair(null, "维护模式提示不能超过 200 个字符，且不能包含控制字符")
    if (raw.bandwidthKbps !in 0..1000000) return Pair(null, "单连接限速需在 0–1000000 KB/s 之间（0 表示不限）")
    if (raw.dailyIpLimit !in 0..1000000) return Pair(null, "每 IP 每日请求上限需在 0–1000000 之间（0 表示不限）")
    if (raw.backupKeep !in 1..30) return Pair(null, "自动备份保留份数需在 1–30 之间")
    val backupTime = raw.backupTime.trim()
    if (backupTime.isNotEmpty() && !isValidHhmm(backupTime)) return Pair(null, "自动备份时间格式应为 HH:mm（如 03:00）")
    val accentRaw = raw.portalAccent.trim()
    if (accentRaw.isNotEmpty() && !Regex("^#[0-9A-Fa-f]{6}$").matches(accentRaw)) return Pair(null, "门户主题色需为 #RRGGBB 格式（如 #1E6B58），留空使用配色方案")
    val (gh, ghErr) = SiteOptionsRules.parseHeaders(raw.globalHeaders)
    if (gh == null) return Pair(null, "全局响应头：" + ghErr)
    val cleaned = raw.copy(
        adminAllowlist = allowList.joinToString(", "),
        globalMaintenanceMsg = maintMsg,
        uaBlocklist = uaList.joinToString("\n"),
        backupTime = backupTime,
        portalAccent = if (accentRaw.isEmpty()) "" else accentRaw.uppercase(Locale.ROOT),
        globalHeaders = SiteOptionsRules.headersToText(gh),
        customDomains = domains.joinToString(", "),
        portalAnnouncement = announcement,
        portalFooter = footer,
        dailyStopTime = if (stopTime == "0") "" else stopTime,
        rateLimitExempt = exemptList.joinToString(", ")
    )
    return Pair(cleaned, null)
}

/** Splits an IP / wildcard pattern list ("192.168.1.5, 10.0.*.*"); returns cleaned entries. */
fun cleanIpPatternList(raw: String?, max: Int, label: String): Pair<List<String>?, String?> {
    val out = ArrayList<String>()
    for (tok in raw.orEmpty().split(',', '，', ';', '；', ' ', '\n', '\t')) {
        val t = tok.trim()
        if (t.isEmpty()) continue
        val okSingle = isValidIpv4(t)
        val okWild = t.split('.').let { parts ->
            parts.size == 4 && parts.all { part -> part == "*" || ((part.toIntOrNull() ?: 999) in 0..255 && (part.length == 1 || !part.startsWith("0"))) }
        }
        if (!okSingle && !okWild) return Pair(null, "$label 地址不合法：$t（填 192.168.1.5 或 192.168.1.*）")
        if (t !in out) out.add(t)
        if (out.size > max) return Pair(null, "$label 最多 $max 条")
    }
    return Pair(out, null)
}

/** Cleans the User-Agent keyword blocklist (max 30 keywords, each 1–40 chars, lowercase). */
fun cleanUaBlocklist(raw: String?): Pair<List<String>?, String?> {
    val out = ArrayList<String>()
    for (line in raw.orEmpty().split(',', '，', ';', '；', '\n', '\r')) {
        var t = line.trim().lowercase(Locale.ROOT)
        if (t.isEmpty()) continue
        if (t.length > 40) return Pair(null, "UA 黑名单关键字不能超过 40 个字符：${t.take(20)}…")
        if (t.any { it.code < 0x20 || it.code == 0x7F }) return Pair(null, "UA 黑名单关键字不能包含控制字符")
        if (t !in out) out.add(t)
        if (out.size > 30) return Pair(null, "UA 黑名单最多 30 个关键字")
    }
    return Pair(out, null)
}

/** Multi-line-free trimmed text; "" allowed, null when too long or control chars present. */
fun cleanPortalLongText(raw: String?, max: Int): String? {
    val text = raw?.trim().orEmpty()
    if (text.length > max) return null
    if (text.any { it.code < 0x20 || it.code == 0x7F }) return null
    return text
}

fun cleanPortalTitle(raw: String?): String? {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty() || text.length > 40) return null
    if (text.any { it.code < 0x20 || it.code == 0x7F }) return null
    return text
}

fun cleanPortalSubtitle(raw: String?): String? {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty()) return ""
    if (text.length > 80) return null
    if (text.any { it.code < 0x20 || it.code == 0x7F }) return null
    return text
}

fun isValidVisitorMode(mode: String?): Boolean = mode == VISITOR_MODE_OPEN || mode == VISITOR_MODE_ALLOWLIST

fun isValidLogLimit(value: Int): Boolean = value in 50..2000

/** Result of changing server settings from the web admin panel. */
data class AdminUpdateOutcome(
    val error: String? = null,
    val restart: Boolean = false,
    val urls: List<String> = emptyList()
)

/** Static web admin assets (HTML/CSS/JS). */
class AdminAssets(
    val html: String,
    val css: String,
    val js: String,
    val viewerJs: String = "",
    val viewerCss: String = "",
    val nasHtml: String = "",
    val nasCss: String = "",
    val nasJs: String = "",
    val i18nJs: String = ""
)

/**
 * Bridge between HttpServer's admin API and the Android application state.
 * Implemented by ServerController on device and by a fake in desktop tests.
 */
interface AdminBackend {
    fun version(): String
    fun credentials(): AdminCredentials
    fun updateCredentials(user: String, newPass: String): String?
    /** 2.9.0 多账号存储；未启用时返回 null（回退为单主账号模式）。 */
    fun accountStore(): AccountStore? = null
    /** 2.9.0 导入内置示例站点：kind = "demo"（通用示例）或 "chat"（示例聊天室）。 */
    fun importBuiltinSite(kind: String): Pair<Site?, String?> = Pair(null, "当前环境不支持导入内置示例站点")
    /** 3.0.0 NAS 模式：开启后 /nas/ 提供局域网文件管理器（需账号密码登录）。 */
    fun nasEnabled(): Boolean = false
    fun nasFolder(): File? = null
    fun updateNasSettings(enabled: Boolean): String? = "当前环境不支持 NAS 模式"
    fun serverSnapshot(): AdminServerSnapshot

    /**
     * Saves server/portal/access settings. Only a change of port or listen
     * address requires a restart (reported via [AdminUpdateOutcome.restart]).
     */
    fun updateServerSettings(
        port: Int,
        bindMode: String,
        manualIp: String,
        autoStart: Boolean,
        portalTitle: String = DEFAULT_PORTAL_TITLE,
        portalSubtitle: String = DEFAULT_PORTAL_SUBTITLE,
        portalEnabled: Boolean = true,
        directoryListing: Boolean = true,
        visitorMode: String = VISITOR_MODE_OPEN,
        logLimit: Int = DEFAULT_LOG_LIMIT
    ): AdminUpdateOutcome

    fun sitesSnapshot(): List<Site>
    /** "imported" (copy) or "direct" (SAF, served in place). */
    fun siteOrigin(id: String): String = "imported"
    fun updateSite(
        id: String,
        slug: String,
        title: String,
        entry: String?,
        entryDownload: Boolean? = null,
        dataEnabled: Boolean? = null
    ): String?
    fun deleteSite(id: String): String?
    fun requestStop()

    // Lightweight live lookups used by HttpServer while serving requests.
    fun visitorMode(): String = VISITOR_MODE_OPEN
    fun portalConfig(): PortalConfig? = null
    fun directoryListingEnabled(): Boolean = true
    fun logLimit(): Int = DEFAULT_LOG_LIMIT
    fun updateVisitorMode(mode: String): String?

    // ---- 2.3.0 additions (defaults keep older test backends working) ----
    fun updateSiteOptions(id: String, opts: SiteOptions): String? = "当前环境不支持站点高级设置"
    fun moveSite(id: String, direction: Int): String? = "当前环境不支持调整站点顺序"
    fun cloneSite(id: String): Pair<Site?, String?> = Pair(null, "当前环境不支持复制站点")
    fun refreshSite(id: String): String? = null
    fun batchSites(action: String, ids: List<String>): Pair<Int, String?> = Pair(0, "当前环境不支持批量操作")
    fun updateAdvancedSettings(settings: AdvancedSettings): AdminUpdateOutcome =
        AdminUpdateOutcome(error = "当前环境不支持高级设置")
    fun resetAdvancedSettings(): AdminUpdateOutcome = AdminUpdateOutcome(error = "当前环境不支持恢复默认设置")
    fun regenerateTls(resetRoot: Boolean): AdminUpdateOutcome =
        AdminUpdateOutcome(error = "当前环境不支持本地 HTTPS 证书管理")
    fun caCertPem(): String = ""
    fun tlsInfo(): TlsCertInfo? = null
    fun httpsPort(): Int = 0
    fun httpsActive(): Boolean = false
    fun httpsRedirectPort(): Int = 0
    fun globalRateLimit(): Int = 0
    fun storeWriteLimit(): Int = 30
    fun loginMaxFails(): Int = 5
    fun loginLockMinutes(): Int = 1
    fun sessionTimeoutMinutes(): Int = 720
    fun frameProtect(): Boolean = true

    // ---- 2.4.0 additions (defaults keep test backends working) ----
    fun logKeepDays(): Int = serverSnapshot().logKeepDays
    fun speedtestEnabled(): Boolean = serverSnapshot().speedtestEnabled
    fun healthzEnabled(): Boolean = serverSnapshot().healthzEnabled
    fun workerThreads(): Int = serverSnapshot().workerThreads
    fun rateLimitExempt(): String = serverSnapshot().rateLimitExempt
    fun maxConnPerIp(): Int = serverSnapshot().maxConnPerIp
    fun autoBanEnabled(): Boolean = serverSnapshot().autoBanEnabled
    fun autoBanThreshold(): Int = serverSnapshot().autoBanThreshold
    fun autoBanMinutes(): Int = serverSnapshot().autoBanMinutes
    fun dailyStopTime(): String = serverSnapshot().dailyStopTime
    fun idleStopMinutes(): Int = serverSnapshot().idleStopMinutes
    fun lowSpaceMb(): Int = serverSnapshot().lowSpaceMb
    fun deviceInfo(): DeviceInfo = DeviceInfo()

    // ---- 2.5.0 additions (defaults read from the snapshot so simple backends keep working) ----
    fun adminAllowlist(): String = serverSnapshot().adminAllowlist
    fun globalMaintenance(): Boolean = serverSnapshot().globalMaintenance
    fun globalMaintenanceMsg(): String = serverSnapshot().globalMaintenanceMsg
    fun uaBlocklist(): String = serverSnapshot().uaBlocklist
    fun bandwidthKbps(): Int = serverSnapshot().bandwidthKbps
    fun dailyIpLimit(): Int = serverSnapshot().dailyIpLimit
    fun sensitiveGuard(): Boolean = serverSnapshot().sensitiveGuard
    fun strictMethods(): Boolean = serverSnapshot().strictMethods
    fun globalHeaders(): String = serverSnapshot().globalHeaders
    fun logNoUa(): Boolean = serverSnapshot().logNoUa
    fun backupEnabled(): Boolean = serverSnapshot().backupEnabled
    fun backupTime(): String = serverSnapshot().backupTime
    fun backupKeep(): Int = serverSnapshot().backupKeep
    fun portalAccent(): String = serverSnapshot().portalAccent

    // ---- 2.5.1: optional built-in local DNS responder ----
    fun dnsStatus(): DnsStatus = DnsStatus()
    fun updateDnsSettings(enabled: Boolean, port: Int, upstream: String): AdminUpdateOutcome =
        AdminUpdateOutcome(error = "当前环境不支持本地 DNS 设置")

    // ---- 2.6.0: one-click public deployment (GitHub Pages) ----
    /** Shared deploy manager (credentials + history). Null when the backend has no writable storage. */
    fun deployManager(): DeployManager? = null

    /** 2.7.1-win: 当 deployManager() 为 null 时给后台界面的提示（Android 端保持原文案）。 */
    fun deployUnavailableError(): String = "本地存储不可用"

    // ---- 2.7.0: multi-provider deployment (GitHub Pages / Cloudflare Pages / Netlify) ----
    fun connectDeployAccount(provider: String, token: String, accountId: String = ""): DeployOutcome =
        deployManager()?.connect(provider, token, accountId) ?: DeployOutcome(false, error = "部署模块不可用")

    fun disconnectDeployAccount(provider: String) {
        deployManager()?.disconnect(provider)
    }

    // ---- 3.2.0: application firewall (anti-DDoS / anti-scan) ----
    fun firewallConfig(): FirewallConfig = FirewallConfig()
    fun updateFirewallConfig(config: FirewallConfig): AdminUpdateOutcome =
        AdminUpdateOutcome(error = "当前环境不支持防火墙设置")

    // ---- 3.6.0: arbitrary file publishing, in-place desktop references & large-file download queue ----
    /** Publish a local file or folder (desktop only); mode = "link" (in place) or "copy". */
    fun publishLocalPath(rawPath: String, rawTitle: String?, mode: String): PublishOutcome =
        PublishOutcome(error = "当前环境不支持从本机路径发布；手机端请在 App 内用「引用文件夹/文件」或「复制导入」。")
    /** Absolute original path for an in-place referenced desktop site ("" otherwise). */
    fun siteDirectPath(id: String): String = ""
    fun downloadSettings(): DownloadSettings = DownloadSettings()
    fun updateDownloadSettings(enabled: Boolean, uplinkMbps: Int, thresholdMb: Int): String? =
        "当前环境不支持调整下载排队设置"
}

/** Result of publishing a local file/folder as a downloadable site (3.6.0). */
data class PublishOutcome(
    val site: Site? = null,
    val error: String? = null,
    val linked: Boolean = false,
    val shortcutPath: String = "",
    val directPath: String = ""
)

/** Device / runtime facts shown in the admin overview (2.4.0). Unknown values are -1 / 0. */
data class DeviceInfo(
    val batteryPercent: Int = -1,
    val charging: Boolean = false,
    val diskFreeBytes: Long = 0L,
    val diskTotalBytes: Long = 0L,
    val storagePath: String = "",
    val nativeLoaded: Boolean = false
)

/** Effective listen address for a bind mode, or null when it cannot be resolved. */
fun resolvedBindIp(mode: String, manualIp: String, ifaces: List<LanIface>): String? = when {
    mode == "auto" -> "0.0.0.0"
    mode == "loopback" -> "127.0.0.1"
    mode.startsWith("iface:") -> ifaces.firstOrNull { "iface:${it.name}" == mode }?.ip
    mode == "manual" -> manualIp.trim().takeIf { isValidIpv4(it) }
    else -> null
}

/** Admin panel URLs reachable with the given listen configuration. */
fun adminUrls(port: Int, mode: String, manualIp: String, ifaces: List<LanIface>): List<String> {
    val ips: List<String> = when {
        mode == "auto" -> ifaces.map { it.ip }.ifEmpty { listOf("127.0.0.1") }
        mode == "loopback" -> listOf("127.0.0.1")
        mode.startsWith("iface:") -> listOfNotNull(ifaces.firstOrNull { "iface:${it.name}" == mode }?.ip)
        mode == "manual" -> listOfNotNull(manualIp.trim().takeIf { isValidIpv4(it) })
        else -> emptyList()
    }
    return ips.distinct().map { "http://$it:$port/admin/" }
}

private val PASS_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
private val PASS_RNG = SecureRandom()

/** Generates an easy-to-type password like "K7PM-Q4RX". */
fun generateAdminPassword(): String {
    fun block(): String = (1..4).map { PASS_ALPHABET[PASS_RNG.nextInt(PASS_ALPHABET.length)] }.joinToString("")
    return block() + "-" + block()
}

fun adminUserError(raw: String?): String? {
    val user = raw?.trim().orEmpty()
    if (user.length !in 2..24 || !Regex("^[A-Za-z0-9_.-]+$").matches(user)) {
        return "管理员账号需为 2–24 位字母、数字、点、下划线或短横线"
    }
    return null
}

fun adminPasswordError(raw: String?): String? {
    val pass = raw ?: ""
    if (pass.length !in 4..32 || pass.any { it.code < 0x21 || it.code > 0x7E }) {
        return "密码需为 4–32 位可见字符，且不能包含空格"
    }
    return null
}