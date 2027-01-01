package com.lanpage.win

import com.lanpage.app.lanInterfaces
import com.lanpage.app.resolvedBindIp
import java.io.File
import java.util.Locale
import java.util.Properties

/** 轻页桌面版（Windows / Linux）公用的小工具：目录定位、地址拼装、打开浏览器/文件夹、运行状态文件。 */

internal fun isWindows(): Boolean = System.getProperty("os.name", "").lowercase(Locale.ROOT).contains("win")

internal fun platformLabel(): String = if (isWindows()) "Windows 版" else "Linux 版"

/** 程序所在目录：优先 jpackage 启动器给的路径，其次 app/lanpage.jar 的上一级，最后当前目录。 */
internal fun resolveHomeDir(): File {
    System.getProperty("jpackage.app-path")?.takeIf { it.isNotBlank() }?.let { p ->
        File(p).parentFile?.let { return it }
    }
    try {
        val loc = DesktopBackend::class.java.protectionDomain?.codeSource?.location
        if (loc != null) {
            val f = File(loc.toURI())
            val parent = f.parentFile
            if (parent != null) {
                if (parent.name.equals("app", ignoreCase = true) && parent.parentFile != null) return parent.parentFile
                if (f.isFile) return parent
            }
        }
    } catch (_: Throwable) {
    }
    return File(System.getProperty("user.dir", ".")).absoluteFile
}

/** 数据目录：默认程序目录旁的「LanPage数据」；不可写时退到用户目录（Windows: %LOCALAPPDATA%\LanPage，Linux: ~/.local/share/LanPage）。 */
internal fun resolveDataDir(home: File): File {
    val portable = File(home, "LanPage数据")
    val ok = try {
        portable.mkdirs()
        val probe = File.createTempFile(".write-test-", ".tmp", portable)
        probe.delete()
        true
    } catch (_: Throwable) {
        false
    }
    if (ok) return portable
    val local = if (isWindows()) {
        System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home", ".")
    } else {
        val xdg = System.getenv("XDG_DATA_HOME")
        if (!xdg.isNullOrBlank()) xdg else File(System.getProperty("user.home", "."), ".local/share").path
    }
    return File(local, "LanPage").apply { mkdirs() }
}

internal fun urlFor(ip: String, port: Int, path: String = "/"): String =
    if (port == 80) "http://$ip$path" else "http://$ip:$port$path"

internal fun portSuffix(port: Int): String = if (port == 80) "" else ":$port"

internal fun httpsUrlFor(ip: String, port: Int, path: String = "/"): String =
    if (port == 443) "https://$ip$path" else "https://$ip:$port$path"

internal fun openBrowser(url: String) {
    try {
        val os = System.getProperty("os.name", "").lowercase(Locale.ROOT)
        val cmd = when {
            os.contains("win") -> listOf("rundll32", "url.dll,FileProtocolHandler", url)
            os.contains("mac") -> listOf("open", url)
            else -> listOf("xdg-open", url)
        }
        ProcessBuilder(cmd).redirectErrorStream(true).start()
    } catch (_: Throwable) {
        println("  （未能自动打开浏览器，请手动访问：$url）")
    }
}

internal fun openFolder(dir: File) {
    try {
        dir.mkdirs()
        val os = System.getProperty("os.name", "").lowercase(Locale.ROOT)
        val cmd = when {
            os.contains("win") -> listOf("explorer.exe", dir.absolutePath)
            os.contains("mac") -> listOf("open", dir.absolutePath)
            else -> listOf("xdg-open", dir.absolutePath)
        }
        ProcessBuilder(cmd).start()
    } catch (_: Throwable) {
    }
}

/** 运行状态文件（run.properties）：供 CLI 的 status / urls / stop 与 GUI 之间互通。 */
internal data class RunState(
    val pid: Long,
    val port: Int,
    val bindIp: String,
    val primaryUrl: String,
    val adminUrl: String,
    val httpsPort: Int,
    val startedAt: Long
)

internal fun runStateFile(dataDir: File): File = File(dataDir, "run.properties")

internal fun writeRunState(dataDir: File, backend: DesktopBackend) {
    try {
        val rc = backend.runningConfig ?: return
        val snap = backend.serverSnapshot()
        val ip = backend.primaryLanIp() ?: "127.0.0.1"
        val httpsPort = if (backend.httpsActive()) snap.httpsPort else 0
        val p = Properties()
        p.setProperty("pid", ProcessHandle.current().pid().toString())
        p.setProperty("port", rc.port.toString())
        p.setProperty("bindIp", rc.bindIp)
        p.setProperty("primaryUrl", urlFor(ip, rc.port, "/"))
        p.setProperty("adminUrl", urlFor(ip, rc.port, "/admin/"))
        p.setProperty("httpsPort", httpsPort.toString())
        p.setProperty("startedAt", System.currentTimeMillis().toString())
        val f = runStateFile(dataDir)
        f.outputStream().use { p.store(it, "LanPage running state") }
    } catch (_: Throwable) {
    }
}

internal fun clearRunState(dataDir: File) {
    try {
        runStateFile(dataDir).delete()
    } catch (_: Throwable) {
    }
}

internal fun readRunState(dataDir: File): RunState? {
    return try {
        val f = runStateFile(dataDir)
        if (!f.isFile) return null
        val p = Properties()
        f.inputStream().use { p.load(it) }
        val pid = p.getProperty("pid", "0").toLongOrNull() ?: 0L
        if (pid <= 0L) return null
        RunState(
            pid = pid,
            port = p.getProperty("port", "80").toIntOrNull() ?: 80,
            bindIp = p.getProperty("bindIp", "0.0.0.0"),
            primaryUrl = p.getProperty("primaryUrl", ""),
            adminUrl = p.getProperty("adminUrl", ""),
            httpsPort = p.getProperty("httpsPort", "0").toIntOrNull() ?: 0,
            startedAt = p.getProperty("startedAt", "0").toLongOrNull() ?: 0L
        )
    } catch (_: Throwable) {
        null
    }
}

internal fun isPidAlive(pid: Long): Boolean = try {
    ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
} catch (_: Throwable) {
    false
}

/** 当前（或按设置计算）的主门户 / 管理后台地址。 */
internal fun primaryUrls(backend: DesktopBackend): Triple<String, String, String> {
    val snap = backend.serverSnapshot()
    val rc = backend.runningConfig
    val port = rc?.port ?: snap.port
    val ip = backend.primaryLanIp() ?: "127.0.0.1"
    return Triple(ip, urlFor(ip, port, "/"), urlFor(ip, port, "/admin/"))
}

/** 在控制台打印服务就绪信息（serve 命令与 GUI 的日志共用同一套文案）。 */
internal fun printReady(backend: DesktopBackend, home: File, dataDir: File, lastSynced: Int, announcePassword: Boolean) {
    val snap = backend.serverSnapshot()
    val port = backend.runningConfig?.port ?: snap.port
    val creds = backend.credentials()
    val ifaces = lanInterfaces()
    val primaryIp = backend.primaryLanIp()
    val win = isWindows()

    println()
    println("  ▸ 轻页 LanPage ${platformLabel()} ${DesktopBackend.APP_VERSION}  ·  局域网静态网站 + 网页管理后台")
    println("    （服务端内核 ${DesktopBackend.KERNEL_VERSION}，与手机版同一套服务端与后台页面）")
    println()
    println("  在手机 / 其他电脑的浏览器打开（需与本机在同一 Wi-Fi / 局域网）：")
    println()
    if (primaryIp != null) {
        println("    ★ 站点门户   ${urlFor(primaryIp, port, "/")}")
        println("     管理后台   ${urlFor(primaryIp, port, "/admin/")}")
    }
    var shown = 0
    for (it in ifaces) {
        if (it.ip == primaryIp) continue
        if (shown >= 3) break
        println("     其他网卡   ${urlFor(it.ip, port, "/")}   （${it.name}）")
        shown++
    }
    println("     仅本机     ${urlFor("127.0.0.1", port, "/")}  ·  ${urlFor("127.0.0.1", port, "/admin/")}")
    if (backend.httpsActive()) {
        val hp = snap.httpsPort
        println("     HTTPS      ${httpsUrlFor(primaryIp ?: "127.0.0.1", hp, "/")}   （自签名证书，可在后台查看 CA 证书）")
    }
    val dns = backend.dnsStatus()
    if (dns.enabled) {
        if (dns.running) println("     本地 DNS   ${dns.ip.ifBlank { primaryIp ?: "127.0.0.1" }}:${dns.port}  →  ${dns.names.joinToString("、")}")
        else if (dns.error.isNotBlank()) println("     本地 DNS   未启动：${dns.error}")
    }
    println()
    println("  管理后台账号   ${creds.user}")
    println("  管理后台密码   ${creds.pass}" + (if (announcePassword) "   （已保存到：${File(dataDir, "管理员密码.txt").absolutePath}）" else ""))
    println("  数据目录       ${dataDir.absolutePath}")
    println("  网站来源       ${File(home, "网站").absolutePath}   （放网站文件夹到这里，重启后自动导入/同步）")

    val sites = backend.sitesSnapshot()
    if (sites.isEmpty()) {
        println("  已导入站点     （还没有站点：把一个含 index.html 的网站文件夹放进上面的「网站」文件夹，再重启本程序）")
    } else {
        println("  已导入站点     ${sites.size} 个" + (if (lastSynced > 0) "（本次新增/更新 $lastSynced 个）" else ""))
        for (s in sites) {
            println("                 · ${s.title}  →  ${urlFor(primaryIp ?: "电脑IP", port, "/${s.slug}/")}")
        }
    }
    println()
    println("  怎么用：")
    println("    1. 同一 Wi-Fi 下的手机/电脑浏览器直接输入上面的 ★ 站点门户地址（默认 80 端口，不用输端口号）")
    println("    2. 打开 ${urlFor(primaryIp ?: "电脑IP", port, "/admin/")} 进入管理后台，手动输入上面的账号和密码登录")
    println("       （和手机版同一个后台：站点、访问记录、访问密码与输密记录、一键部署、本地 DNS、HTTPS 等都能用）")
    println("    3. 添加网站：把网站文件夹放进「网站」文件夹后重启本程序；或命令行：LanPage-CMD.exe add D:\\我的网站")
    println()
    if (win) {
        println("  说明：首次运行如弹出 Windows 防火墙提示，请勾选「专用网络」并点「允许访问」。")
    } else {
        println("  说明：Linux 下监听 80 端口需要 root 或给 java 授予 CAP_NET_BIND_SERVICE 能力；")
        println("        普通用户运行时 80 端口会被拒绝并自动改用 8080（地址带 :8080）。")
    }
    println("        按 Ctrl+C 停止服务。")
    if (System.console() != null) {
        println()
        println("  快捷指令：回车=重新显示地址  o=打开后台  w=打开门户  p=显示密码  r=重启服务  q=退出")
    }
    println()
}

/** 取当前首选局域网 IP（若有）。 */
internal fun preferredIp(backend: DesktopBackend): String? = backend.primaryLanIp()