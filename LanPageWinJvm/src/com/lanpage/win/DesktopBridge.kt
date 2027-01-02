package com.lanpage.win

import com.lanpage.app.DeployManager
import com.lanpage.app.DeployOutcome
import com.lanpage.app.DeployProviders
import com.lanpage.app.FileContent
import com.lanpage.app.Site
import com.lanpage.app.lanInterfaces
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import java.util.Base64
import java.util.Locale

/**
 * WinUI 3 风格桌面前端（C# WPF-UI）与共享 Kotlin 内核之间的本地 stdin/stdout 桥。
 *
 * 协议（UTF-8，一行一条；参数与返回 JSON 均用 Base64 编码，避免换行/制表符问题）：
 *   请求： <id>\t<cmd>\t<base64(arg1)>\t<base64(arg2)>...
 *   响应： R\t<id>\t<base64(json)>
 *   事件： E\t<type>\t<base64(json)>
 *
 * 由桌面壳以 `java -cp app/lanpage.jar com.lanpage.win.DesktopBridgeKt` 启动。
 */
object DesktopBridgeMain {
    @JvmStatic
    fun main(args: Array<String>) {
        var dataOverride: String? = null
        var i = 0
        while (i < args.size) {
            val a = args[i]
            if ((a == "--data" || a == "-d") && i + 1 < args.size) {
                dataOverride = args[i + 1]; i += 2
            } else if (a.startsWith("--data=")) {
                dataOverride = a.substringAfter("="); i++
            } else i++
        }
        val protocolOut = PrintStream(FileOutputStream(FileDescriptor.out), true, "UTF-8")
        // 内核里若有 println 诊断输出，重定向到 stderr，保证 stdout 只走协议
        System.setOut(System.err)

        val home = resolveHomeDir()
        val dataDir = if (!dataOverride.isNullOrBlank()) File(dataOverride).absoluteFile else resolveDataDir(home)
        dataDir.mkdirs()
        val backend = try {
            DesktopBackend(home, dataDir)
        } catch (t: Throwable) {
            protocolOut.println("E\tfatal\t" + b64("{\"message\":" + js("初始化失败：" + (t.message ?: t.javaClass.simpleName)) + "}"))
            protocolOut.flush()
            return
        }
        backend.onRestarted = {
            try { writeRunState(dataDir, backend) } catch (_: Throwable) {}
            emit(protocolOut, "restarted", "{\"running\":" + bool(backend.isRunning()) + ",\"message\":" + js("已按新设置重启完成") + "}")
        }
        val reader = System.`in`.bufferedReader(Charsets.UTF_8)
        while (true) {
            val line = try { reader.readLine() } catch (_: Throwable) { null } ?: break
            if (line.isBlank()) continue
            val parts = line.split("\t")
            if (parts.size < 2) continue
            val id = parts[0]
            val cmd = parts[1]
            val a = parts.drop(2).map { try { String(Base64.getDecoder().decode(it), Charsets.UTF_8) } catch (_: Throwable) { "" } }
            var quit = false
            val payload: String = try {
                when (cmd) {
                    "snapshot" -> snapshotJson(backend, home, dataDir)
                    "start" -> startService(backend, home, dataDir)
                    "stop" -> stopService(backend, dataDir)
                    "restart" -> restartService(backend, home, dataDir)
                    "save-settings" -> saveSettings(backend, a)
                    "rescan" -> rescanSites(backend, home)
                    "import-folder" -> importFolder(backend, a)
                    "publish-local" -> publishLocal(backend, a)
                    "update-site" -> updateSite(backend, a)
                    "site-files" -> siteFiles(backend, a)
                    "delete-site" -> deleteSite(backend, a)
                    "deploy-state" -> deployState(backend)
                    "deploy-connect" -> deployConnect(backend, a)
                    "deploy-disconnect" -> deployDisconnect(backend, a)
                    "deploy-run" -> deployRun(backend, protocolOut, a)
                    "quit" -> { quit = true; stopService(backend, dataDir) }
                    "ping" -> "{\"ok\":true,\"pong\":" + js(cmd) + "}"
                    else -> "{\"ok\":false,\"error\":" + js("未知命令：$cmd") + "}"
                }
            } catch (t: Throwable) {
                "{\"ok\":false,\"error\":" + js(t.message ?: t.javaClass.simpleName) + "}"
            }
            protocolOut.println("R\t$id\t" + b64(payload))
            protocolOut.flush()
            if (quit) break
        }
        try {
            if (backend.isRunning()) { backend.stopServers(); clearRunState(dataDir); backend.flush() }
        } catch (_: Throwable) {}
        try { protocolOut.flush() } catch (_: Throwable) {}
    }
}

private fun emit(out: PrintStream, type: String, json: String) {
    out.println("E\t$type\t" + b64(json))
    out.flush()
}

private fun b64(s: String): String = Base64.getEncoder().encodeToString(s.toByteArray(Charsets.UTF_8))

private fun js(s: String?): String {
    if (s == null) return "null"
    val sb = StringBuilder("\"")
    for (ch in s) {
        when (ch) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            '\b' -> sb.append("\\b")
            '\u000C' -> sb.append("\\f")
            else -> if (ch.code < 0x20) sb.append(String.format("\\u%04x", ch.code)) else sb.append(ch)
        }
    }
    sb.append('"')
    return sb.toString()
}

private fun bool(v: Boolean): String = if (v) "true" else "false"

private fun siteJson(s: Site, ip: String, port: Int, siteDir: File, origin: String = "imported", forceListing: Boolean = false, entryIps: List<String> = emptyList()): String =
    "{\"id\":" + js(s.id) + ",\"slug\":" + js(s.slug) + ",\"title\":" + js(s.title) +
        ",\"entry\":" + js(s.entry ?: "") +
        ",\"entryLabel\":" + js(if (forceListing) "文件列表" else s.entry ?: "自动（index.html 优先）") +
        ",\"entryDownload\":" + bool(s.entryDownload) + ",\"forceListing\":" + bool(forceListing) +
        ",\"origin\":" + js(origin) +
        ",\"url\":" + js(urlFor(ip, port, "/${s.slug}/")) +
        ",\"entryIps\":[" + entryIps.joinToString(",") { js(it) } + "]" +
        ",\"filesDir\":" + js(siteDir.absolutePath) + "}"

private fun snapshotJson(backend: DesktopBackend, home: File, dataDir: File): String {
    val snap = backend.serverSnapshot()
    val running = backend.isRunning()
    val rc = backend.runningConfig
    val port = rc?.port ?: snap.port
    val primaryIp = backend.primaryLanIp()
    val ipForUrl = primaryIp ?: "127.0.0.1"
    val portalUrl = if (primaryIp != null) urlFor(primaryIp, port, "/") else ""
    val adminUrl = if (primaryIp != null) urlFor(primaryIp, port, "/admin/") else ""
    val creds = backend.credentials()
    val sites = backend.sitesSnapshot()
    val ifaces = try { lanInterfaces() } catch (_: Throwable) { emptyList() }
    val sorted = ifaces.sortedBy { it.ip != primaryIp }

    val sb = StringBuilder("{")
    sb.append("\"version\":").append(js(DesktopBackend.APP_VERSION)).append(',')
    sb.append("\"kernelVersion\":").append(js(DesktopBackend.KERNEL_VERSION)).append(',')
    sb.append("\"platform\":").append(js(platformLabel())).append(',')
    sb.append("\"homeDir\":").append(js(home.absolutePath)).append(',')
    sb.append("\"dataDir\":").append(js(dataDir.absolutePath)).append(',')
    sb.append("\"siteRoot\":").append(js(File(home, "网站").absolutePath)).append(',')
    sb.append("\"sitesDir\":").append(js(backend.sitesDir.absolutePath)).append(',')
    sb.append("\"running\":").append(bool(running)).append(',')
    sb.append("\"port\":").append(port).append(',')
    sb.append("\"bindMode\":").append(js(snap.bindMode)).append(',')
    sb.append("\"manualIp\":").append(js(snap.manualIp)).append(',')
    sb.append("\"primaryIp\":").append(js(primaryIp ?: "")).append(',')
    sb.append("\"portalUrl\":").append(js(portalUrl)).append(',')
    sb.append("\"adminUrl\":").append(js(adminUrl)).append(',')
    sb.append("\"httpsEnabled\":").append(bool(snap.httpsEnabled)).append(',')
    sb.append("\"httpsPort\":").append(snap.httpsPort).append(',')
    sb.append("\"httpsActive\":").append(bool(backend.httpsActive())).append(',')
    sb.append("\"portalTitle\":").append(js(snap.portalTitle)).append(',')
    sb.append("\"portalSubtitle\":").append(js(snap.portalSubtitle)).append(',')
    sb.append("\"username\":").append(js(creds.user)).append(',')
    sb.append("\"password\":").append(js(creds.pass)).append(',')

    sb.append("\"settings\":{")
    sb.append("\"port\":").append(snap.port).append(',')
    sb.append("\"bindMode\":").append(js(snap.bindMode)).append(',')
    sb.append("\"manualIp\":").append(js(snap.manualIp)).append(',')
    sb.append("\"autoStart\":").append(bool(snap.autoStart)).append(',')
    sb.append("\"portalTitle\":").append(js(snap.portalTitle)).append(',')
    sb.append("\"portalSubtitle\":").append(js(snap.portalSubtitle)).append(',')
    sb.append("\"portalEnabled\":").append(bool(snap.portalEnabled)).append(',')
    sb.append("\"directoryListing\":").append(bool(snap.directoryListing)).append(',')
    sb.append("\"visitorMode\":").append(js(snap.visitorMode)).append(',')
    sb.append("\"logLimit\":").append(snap.logLimit).append(',')
    sb.append("\"httpsEnabled\":").append(bool(snap.httpsEnabled)).append(',')
    sb.append("\"httpsPort\":").append(snap.httpsPort)
    sb.append("},")

    sb.append("\"sites\":[")
    sites.forEachIndexed { idx, s ->
        if (idx > 0) sb.append(',')
        val sd = if (backend.siteOrigin(s.id) == "direct") File(backend.siteDirectPath(s.id)) else File(backend.sitesDir, s.id)
        sb.append(siteJson(s, ipForUrl, port, sd, backend.siteOrigin(s.id), backend.siteForceListing(s.id), backend.siteEntryIps(s.id)))
    }
    sb.append("],")

    sb.append("\"interfaces\":[")
    var first = true
    for (i in sorted) {
        if (!first) sb.append(',')
        first = false
        sb.append("{\"ip\":").append(js(i.ip)).append(",\"name\":").append(js(i.name))
            .append(",\"primary\":").append(bool(i.ip == primaryIp)).append(",\"local\":false}")
    }
    if (!first) sb.append(',')
    sb.append("{\"ip\":\"127.0.0.1\",\"name\":\"localhost\",\"primary\":false,\"local\":true}")
    sb.append("]}")
    return sb.toString()
}

private fun startService(backend: DesktopBackend, home: File, dataDir: File): String {
    if (backend.isRunning()) return "{\"ok\":true,\"synced\":0,\"already\":true}"
    val siteRoot = File(home, "网站").apply { if (!exists()) mkdirs() }
    val synced = try { backend.syncSiteSourceFolder(siteRoot) } catch (_: Throwable) { 0 }
    val err = backend.restartServers()
    if (err == null) {
        try { writeRunState(dataDir, backend) } catch (_: Throwable) {}
        return "{\"ok\":true,\"synced\":" + synced + ",\"error\":null}"
    }
    return "{\"ok\":false,\"synced\":" + synced + ",\"error\":" + js(err) + "}"
}

private fun stopService(backend: DesktopBackend, dataDir: File): String {
    try {
        backend.stopServers()
        clearRunState(dataDir)
        backend.flush()
    } catch (t: Throwable) {
        return "{\"ok\":false,\"error\":" + js(t.message ?: t.javaClass.simpleName) + "}"
    }
    return "{\"ok\":true,\"error\":null}"
}

private fun restartService(backend: DesktopBackend, home: File, dataDir: File): String {
    val siteRoot = File(home, "网站").apply { if (!exists()) mkdirs() }
    val synced = try { backend.syncSiteSourceFolder(siteRoot) } catch (_: Throwable) { 0 }
    val err = backend.restartServers()
    if (err == null) {
        try { writeRunState(dataDir, backend) } catch (_: Throwable) {}
        return "{\"ok\":true,\"synced\":" + synced + ",\"error\":null}"
    }
    return "{\"ok\":false,\"synced\":" + synced + ",\"error\":" + js(err) + "}"
}

private fun saveSettings(backend: DesktopBackend, a: List<String>): String {
    if (a.size < 8) return "{\"ok\":false,\"error\":" + js("参数不足") + "}"
    val port = a[0].trim().toIntOrNull() ?: 80
    val bindMode = a[1]
    val manualIp = a[2]
    val title = a[3].trim()
    val subtitle = a[4].trim()
    val httpsOn = a[5] == "1" || a[5].equals("true", true)
    val httpsPort = a[6].trim().toIntOrNull() ?: 8443
    val snap0 = backend.serverSnapshot()
    val directoryListing = if (a.size >= 9) (a[8] == "1" || a[8].equals("true", true)) else snap0.directoryListing
    var err: String? = null
    var restart = false
    val out1 = backend.updateServerSettings(
        port = port, bindMode = bindMode, manualIp = manualIp, autoStart = snap0.autoStart,
        portalTitle = title, portalSubtitle = subtitle, portalEnabled = snap0.portalEnabled,
        directoryListing = directoryListing, visitorMode = snap0.visitorMode, logLimit = snap0.logLimit
    )
    if (out1.error != null) err = out1.error else restart = restart || out1.restart
    if (err == null && (httpsOn != snap0.httpsEnabled || httpsPort != snap0.httpsPort)) {
        val snap1 = backend.serverSnapshot()
        val out2 = backend.updateAdvancedSettings(advancedFromSnapshot(snap1, httpsOn, httpsPort))
        if (out2.error != null) err = out2.error else restart = restart || out2.restart
    }
    val running = backend.isRunning()
    val message = when {
        err != null -> null
        running && restart -> "已保存，服务将按新设置自动重启…"
        running -> "已保存"
        else -> "已保存，启动服务后生效"
    }
    return "{\"ok\":" + bool(err == null) + ",\"error\":" + js(err) + ",\"restart\":" + bool(restart) + ",\"message\":" + js(message ?: "") + "}"
}

private fun rescanSites(backend: DesktopBackend, home: File): String {
    val n = try { backend.syncSiteSourceFolder(File(home, "网站")) } catch (t: Throwable) {
        return "{\"ok\":false,\"error\":" + js(t.message ?: t.javaClass.simpleName) + "}"
    }
    return "{\"ok\":true,\"count\":" + n + "}"
}

private fun importFolder(backend: DesktopBackend, a: List<String>): String {
    if (a.size < 2) return "{\"ok\":false,\"error\":" + js("参数不足") + "}"
    val folder = File(a[0])
    if (!folder.isDirectory) return "{\"ok\":false,\"error\":" + js("文件夹不存在：" + a[0]) + "}"
    val rawName = a[1].trim().ifEmpty { folder.name }
    val key = "abs." + folder.path.lowercase(Locale.ROOT)
    val (site, err) = backend.importSiteFolder(folder, key, rawName, force = false)
    if (site == null) return "{\"ok\":false,\"error\":" + js(err ?: "未知错误") + "}"
    val sd = if (backend.siteOrigin(site.id) == "direct") File(backend.siteDirectPath(site.id)) else File(backend.sitesDir, site.id)
    return "{\"ok\":true,\"error\":null,\"site\":" + siteJson(site, backend.primaryLanIp() ?: "127.0.0.1", backend.runningConfig?.port ?: backend.serverSnapshot().port, sd, backend.siteOrigin(site.id), backend.siteForceListing(site.id)) + "}"
}

private fun publishLocal(backend: DesktopBackend, a: List<String>): String {
    if (a.size < 3) return "{\"ok\":false,\"error\":" + js("参数不足") + "}"
    val out = backend.publishLocalPath(a[0], a[1].trim().takeIf { it.isNotEmpty() }, if (a[2] == "copy") "copy" else "link")
    val site = out.site ?: return "{\"ok\":false,\"error\":" + js(out.error ?: "发布失败") + "}"
    val sd = if (backend.siteOrigin(site.id) == "direct") File(backend.siteDirectPath(site.id)) else File(backend.sitesDir, site.id)
    return "{\"ok\":true,\"error\":null,\"linked\":" + bool(out.linked) +
        ",\"site\":" + siteJson(site, backend.primaryLanIp() ?: "127.0.0.1", backend.runningConfig?.port ?: backend.serverSnapshot().port, sd, backend.siteOrigin(site.id), backend.siteForceListing(site.id), backend.siteEntryIps(site.id)) + "}"
}

private fun updateSite(backend: DesktopBackend, a: List<String>): String {
    if (a.size < 6) return "{\"ok\":false,\"error\":" + js("参数不足") + "}"
    val id = a[0]
    val slug = a[1].trim()
    val title = a[2].trim()
    val entry = a[3].trim().takeIf { it.isNotEmpty() }
    val entryDownload = a[4] == "1" || a[4].equals("true", true)
    val forceListing = a[5] == "1" || a[5].equals("true", true)
    val entryIpsRaw = a.getOrNull(6) ?: ""
    val err1 = backend.updateSite(id, slug, title, entry, entryDownload, null)
    if (err1 != null) return "{\"ok\":false,\"error\":" + js(err1) + "}"
    val err2 = backend.setSiteForceListing(id, forceListing)
    if (err2 != null) return "{\"ok\":false,\"error\":" + js(err2) + "}"
    val err3 = backend.setSiteEntryIps(id, entryIpsRaw)
    if (err3 != null) return "{\"ok\":false,\"error\":" + js(err3) + "}"
    return "{\"ok\":true,\"error\":null}"
}

private fun siteFiles(backend: DesktopBackend, a: List<String>): String {
    if (a.isEmpty()) return "{\"ok\":false,\"error\":" + js("缺少站点 ID") + ",\"files\":[]}"
    val files = backend.listSiteFiles(a[0])
    val sb = StringBuilder("{\"ok\":true,\"files\":[")
    files.forEachIndexed { idx, f ->
        if (idx > 0) sb.append(',')
        sb.append(js(f))
    }
    sb.append("]}")
    return sb.toString()
}

private fun deleteSite(backend: DesktopBackend, a: List<String>): String {
    if (a.isEmpty()) return "{\"ok\":false,\"error\":" + js("缺少站点 ID") + "}"
    val err = backend.deleteSite(a[0])
    try { backend.flush() } catch (_: Throwable) {}
    return "{\"ok\":" + bool(err == null) + ",\"error\":" + js(err) + "}"
}

private fun deployOutcomeJson(o: DeployOutcome): String =
    "{\"ok\":" + bool(o.ok) + ",\"error\":" + js(o.error) + ",\"url\":" + js(o.url ?: "") +
        ",\"message\":" + js(o.message ?: "") + "}"

private fun deployState(backend: DesktopBackend): String {
    val m: DeployManager = backend.deployManager()
        ?: return "{\"ok\":false,\"error\":" + js(backend.deployUnavailableError()) + ",\"accounts\":[],\"history\":[]}"
    val sb = StringBuilder("{\"ok\":true,\"error\":null,\"accounts\":[")
    DeployProviders.ALL.forEachIndexed { idx, pv ->
        if (idx > 0) sb.append(',')
        val acc = try { m.account(pv) } catch (_: Throwable) { null }
        sb.append("{\"provider\":").append(js(pv)).append(",\"label\":").append(js(DeployProviders.label(pv)))
            .append(",\"connected\":").append(bool(acc != null))
            .append(",\"login\":").append(js(acc?.login ?: ""))
            .append(",\"name\":").append(js(acc?.name ?: ""))
            .append(",\"detail\":").append(js(acc?.detail ?: "")).append("}")
    }
    sb.append("],\"history\":[")
    val hist = try { m.history() } catch (_: Throwable) { emptyList() }
    hist.take(40).forEachIndexed { idx, r ->
        if (idx > 0) sb.append(',')
        sb.append("{\"id\":").append(js(r.id)).append(",\"ts\":").append(r.ts)
            .append(",\"provider\":").append(js(r.provider)).append(",\"providerLabel\":").append(js(DeployProviders.label(r.provider)))
            .append(",\"siteId\":").append(js(r.siteId)).append(",\"slug\":").append(js(r.slug))
            .append(",\"title\":").append(js(r.title)).append(",\"url\":").append(js(r.url))
            .append(",\"status\":").append(js(r.status)).append(",\"statusText\":").append(js(r.statusText)).append("}")
    }
    sb.append("]}")
    return sb.toString()
}

private fun deployConnect(backend: DesktopBackend, a: List<String>): String {
    if (a.size < 3) return "{\"ok\":false,\"error\":" + js("参数不足") + "}"
    val m = backend.deployManager() ?: return "{\"ok\":false,\"error\":" + js(backend.deployUnavailableError()) + "}"
    val pv = a[0].trim().lowercase(Locale.ROOT)
    val token = a[1].trim()
    val accountId = a[2].trim()
    if (token.isEmpty()) return "{\"ok\":false,\"error\":" + js("请先粘贴访问令牌") + "}"
    return deployOutcomeJson(m.connect(pv, token, accountId))
}

private fun deployDisconnect(backend: DesktopBackend, a: List<String>): String {
    if (a.isEmpty()) return "{\"ok\":false,\"error\":" + js("缺少平台") + "}"
    val m = backend.deployManager() ?: return "{\"ok\":false,\"error\":" + js(backend.deployUnavailableError()) + "}"
    return try {
        m.disconnect(a[0].trim().lowercase(Locale.ROOT))
        "{\"ok\":true,\"error\":null}"
    } catch (t: Throwable) {
        "{\"ok\":false,\"error\":" + js(t.message ?: t.javaClass.simpleName) + "}"
    }
}

private fun deployRun(backend: DesktopBackend, out: PrintStream, a: List<String>): String {
    if (a.size < 5) return "{\"ok\":false,\"error\":" + js("参数不足") + "}"
    val m = backend.deployManager() ?: return "{\"ok\":false,\"error\":" + js(backend.deployUnavailableError()) + "}"
    val siteId = a[0]
    val provider = a[1].trim().lowercase(Locale.ROOT)
    val target = a[2].trim()
    val privateRepo = a[3] == "1" || a[3].equals("true", true)
    val message = a[4].trim()
    val site = backend.sitesSnapshot().firstOrNull { it.id == siteId }
        ?: return "{\"ok\":false,\"error\":" + js("站点不存在") + "}"
    if (m.account(provider) == null) return "{\"ok\":false,\"error\":" + js("请先连接 ${DeployProviders.label(provider)} 账号") + "}"
    val dir = File(backend.sitesDir, site.id)
    if (!dir.isDirectory) return "{\"ok\":false,\"error\":" + js("站点文件目录不存在：" + dir.absolutePath) + "}"
    return try {
        val outRes = m.deploySite(site, FileContent(dir), provider, target, privateRepo, message) { p ->
            emit(out, "progress", "{\"text\":" + js(p) + "}")
        }
        deployOutcomeJson(outRes)
    } catch (t: Throwable) {
        "{\"ok\":false,\"error\":" + js(t.message ?: t.javaClass.simpleName) + "}"
    }
}
