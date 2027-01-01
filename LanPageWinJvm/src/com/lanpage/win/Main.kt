package com.lanpage.win

import com.lanpage.app.AccountRoles
import com.lanpage.app.DeployManager
import com.lanpage.app.DeployProviders
import com.lanpage.app.FileContent
import com.lanpage.app.NetDiag
import com.lanpage.app.Site
import com.lanpage.app.lanInterfaces
import com.lanpage.app.resolvedBindIp
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun helpText(): String = """
轻页 LanPage ${platformLabel()} ${DesktopBackend.APP_VERSION} · 命令行（CMD）版
局域网静态网站 + 网页管理后台（与手机版同一套服务端内核和后台页面）

用法：
  LanPage-CMD.exe <命令> [选项]          （Linux：./lanpage <命令> [选项]）

常用命令：
  serve [选项] [网站文件夹...]   在前台启动服务（Ctrl+C 停止）。可带 -p 端口、--open、网站文件夹
  status                         查看服务是否在运行、访问地址、端口
  urls                           打印站点门户 / 管理后台地址（可复制到手机浏览器）
  stop                           停止正在运行的服务
  sites                          列出已导入的站点
  sites scan                     重新扫描「网站」文件夹（新增/同步站点，需先停服务）
  add <文件夹> [--name 名称]      导入一个网站文件夹为站点（需先停服务，再 serve）
  remove <站点>                  删除站点（站点名 / 访问路径 / ID 均可；源文件夹不会被删）
  password [--reset]             查看主管理员账号密码；加 --reset 重置主管理员密码
  accounts                       列出后台全部账号（管理员 / 普通用户只读）
  accounts add <用户名> <密码> [admin|user]   新增后台账号（需先 stop，改完再 serve）
  accounts role <用户名> <admin|user>         修改账号角色（至少保留一个管理员）
  accounts passwd <用户名> <新密码>           修改账号密码（4–32 位）
  accounts delete <用户名>                    删除账号（主管理员不可删除）
  import-demo [chat|demo]        导入内置示例站：chat=示例聊天室（可存聊天记录与用户），demo=示例网站
  netdiag [--ports 80,443,8080] [--timeout 800]
                                 检测本机各网卡 IP 的通道与端口，并判断能否不输端口号（80 端口）直接访问
  deploy                         查看部署账号连接状态与最近的部署记录
  deploy connect <平台> <令牌> [账户ID]   连接部署账号；平台 = github | cloudflare | netlify
  deploy run <站点> [--provider 平台] [--target 名称] [--private] [--message 说明]
                                 一键上传站点并部署到已连接的平台，输出公网链接
  deploy disconnect <平台>        断开部署账号
  deploy history                 查看全部部署记录
  config [--port N] [--title 标题] [--subtitle 副标题] [--bind auto|loopback|manual]
         [--manual-ip IP]        查看或修改常用设置（修改前请先 stop，改完再 serve）
  gui                            打开图形界面
  help                           显示本帮助
  version                        显示版本号

全局选项（可放在任意位置）：
  --data <目录>                  指定数据目录（默认：程序目录下的「LanPage数据」）

serve 的选项：
  -p, --port <端口>              监听端口（默认 80：直接输入 IP 即可访问，无需端口号）
         --open                  启动后用默认浏览器打开站点门户
         --reset-password        重置管理后台密码并显示新密码

说明：
  · 默认监听 0.0.0.0:80；80 被占用或权限不足时本次自动改用 8080 并提示。
  · 管理后台与手机版是同一套页面（2.9.0）：多站点、每站点自定义域名与绑定本机 IP、多账号与
    管理员/普通用户只读、网站测速工具、IP/端口检测与不带端口号访问检测、示例聊天室、访问记录、
    站点访问密码门、一键部署、本地 DNS、HTTPS 证书、备份等全部可用。
  · 首次启动自动生成管理员密码，显示在窗口里并写入数据目录的「管理员密码.txt」。
  · 「网站」文件夹在程序目录下：每个子文件夹是一个站点，serve 启动时自动导入/同步。
""".trimIndent()

private fun say(msg: String) = println(msg)
private fun warn(msg: String) = System.err.println(msg)

fun main(args: Array<String>) {
    val code = CliRunner(args.toList()).run()
    if (code != 0) kotlin.system.exitProcess(code)
}

private class CliRunner(rawArgs: List<String>) {
    val dataArg: String?
    val rest: List<String>

    init {
        var d: String? = null
        val r = ArrayList<String>()
        var i = 0
        while (i < rawArgs.size) {
            val a = rawArgs[i]
            when {
                a == "--data" && i + 1 < rawArgs.size -> {
                    d = rawArgs[i + 1]
                    i += 2
                }
                a.startsWith("--data=") -> {
                    d = a.removePrefix("--data=")
                    i++
                }
                else -> {
                    r.add(a)
                    i++
                }
            }
        }
        dataArg = d
        rest = r
    }

    private fun homeDir(): File = resolveHomeDir()

    private fun dataDir(): File {
        val home = homeDir()
        return dataArg?.let { File(it).absoluteFile } ?: resolveDataDir(home)
    }

    private fun backend(): DesktopBackend {
        val home = homeDir()
        val dir = dataDir()
        dir.mkdirs()
        return DesktopBackend(home, dir)
    }

    private fun runningState(): RunState? {
        val dir = dataDir()
        val rs = readRunState(dir) ?: return null
        if (isPidAlive(rs.pid)) return rs
        clearRunState(dir)
        return null
    }

    fun run(): Int {
        val first = rest.firstOrNull()
        val cmd = first?.lowercase(Locale.ROOT) ?: ""
        return when (cmd) {
            "", "help", "-h", "--help", "/?" -> {
                say(helpText())
                0
            }
            "version", "-v", "--version" -> {
                say("轻页 LanPage ${platformLabel()} ${DesktopBackend.APP_VERSION}（命令行版；服务端内核 ${DesktopBackend.KERNEL_VERSION}）")
                0
            }
            "gui", "--gui" -> {
                try {
                    guiMain()
                    0
                } catch (t: Throwable) {
                    warn("无法打开图形界面：${t.message ?: t.javaClass.simpleName}")
                    1
                }
            }
            "serve", "start", "run" -> serve(rest.drop(1))
            "status" -> status()
            "urls" -> urlsCmd()
            "stop" -> stopCmd()
            "sites", "site" -> sitesCmd(rest.drop(1))
            "add", "import" -> addCmd(rest.drop(1))
            "remove", "rm", "delete", "del" -> removeCmd(rest.drop(1))
            "password", "passwd", "pass" -> passwdCmd(rest.drop(1))
            "accounts", "account", "users", "user" -> accountsCmd(rest.drop(1))
            "import-demo", "demo" -> importDemoCmd(rest.drop(1))
            "netdiag", "net-diag", "ports" -> netdiagCmd(rest.drop(1))
            "deploy" -> deployCmd(rest.drop(1))
            "config", "settings" -> configCmd(rest.drop(1))
            else -> {
                if (first!!.startsWith("-") || File(first).isDirectory) {
                    serve(rest)
                } else {
                    warn("未知命令：$first")
                    say("")
                    say(helpText())
                    1
                }
            }
        }
    }

    // ------------------------------------------------------------------ status / urls / stop

    private fun status(): Int {
        val rs = runningState()
        if (rs == null) {
            say("  轻页 LanPage 服务：○ 未在运行")
            say("  数据目录   ${dataDir().absolutePath}")
            say("  启动服务   LanPage-CMD.exe serve")
            return 1
        }
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
        say("  轻页 LanPage 服务：● 运行中（PID ${rs.pid}）")
        say("  站点门户   ${rs.primaryUrl}")
        say("  管理后台   ${rs.adminUrl}")
        say("  监听       ${rs.bindIp}:${rs.port}" + (if (rs.httpsPort > 0) "   HTTPS :${rs.httpsPort}" else ""))
        say("  启动时间   ${fmt.format(Date(rs.startedAt))}")
        say("  数据目录   ${dataDir().absolutePath}")
        return 0
    }

    private fun urlsCmd(): Int {
        val rs = runningState()
        if (rs != null) {
            say("  站点门户   ${rs.primaryUrl}")
            say("  管理后台   ${rs.adminUrl}")
            if (rs.httpsPort > 0) {
                val host = rs.primaryUrl.removePrefix("http://").substringBefore('/').substringBefore(':')
                say("  HTTPS      ${httpsUrlFor(host, rs.httpsPort, "/")}")
            }
            return 0
        }
        val b = backend()
        val snap = b.serverSnapshot()
        val (ip, portal, admin) = primaryUrls(b)
        say("  （服务未在运行；以下为按当前设置计算的地址，启动后生效）")
        say("  站点门户   $portal")
        say("  管理后台   $admin")
        for (it in lanInterfaces()) {
            if (it.ip == ip) continue
            say("  其他网卡   ${urlFor(it.ip, snap.port, "/")}   （${it.name}）")
        }
        say("  仅本机     ${urlFor("127.0.0.1", snap.port, "/")}  ·  ${urlFor("127.0.0.1", snap.port, "/admin/")}")
        if (snap.httpsEnabled) say("  HTTPS      ${httpsUrlFor(ip, snap.httpsPort, "/")}")
        return 0
    }

    private fun stopCmd(): Int {
        val dir = dataDir()
        val rs = readRunState(dir)
        if (rs == null || !isPidAlive(rs.pid)) {
            clearRunState(dir)
            say("  服务未在运行。")
            return 0
        }
        try {
            ProcessHandle.of(rs.pid).ifPresent { it.destroy() }
        } catch (_: Throwable) {
        }
        var waited = 0
        while (waited < 50 && isPidAlive(rs.pid)) {
            try {
                Thread.sleep(100L)
            } catch (_: InterruptedException) {
                break
            }
            waited++
        }
        if (isPidAlive(rs.pid)) {
            try {
                ProcessHandle.of(rs.pid).ifPresent { it.destroyForcibly() }
            } catch (_: Throwable) {
            }
            try {
                Thread.sleep(400L)
            } catch (_: InterruptedException) {
            }
        }
        clearRunState(dir)
        if (isPidAlive(rs.pid)) {
            warn("  ! 未能停止进程 ${rs.pid}，请手动结束它。")
            return 1
        }
        say("  已停止轻页服务（PID ${rs.pid}）。")
        return 0
    }

    // ------------------------------------------------------------------ sites / add / remove

    private fun sitesCmd(sub: List<String>): Int {
        val b = backend()
        if (sub.firstOrNull()?.lowercase(Locale.ROOT) == "scan") {
            if (runningState() != null) {
                warn("  ! 服务正在运行：请先 stop，再执行 sites scan，然后重新 serve。")
                return 1
            }
            val root = File(homeDir(), "网站")
            val n = b.syncSiteSourceFolder(root)
            say("  已扫描 ${root.absolutePath}：新增/更新 $n 个站点")
            b.flush()
            return sitesCmd(emptyList())
        }
        val sites = b.sitesSnapshot()
        if (sites.isEmpty()) {
            say("  还没有站点。把含 index.html 的网站文件夹放进：${File(homeDir(), "网站").absolutePath}")
            say("  或执行：add <文件夹>")
            return 0
        }
        say("  已导入站点 ${sites.size} 个（数据目录：${dataDir().absolutePath}）")
        for ((i, s) in sites.withIndex()) {
            say("  ${i + 1}. ${s.title}   →  /${s.slug}/   入口：${s.entry ?: "自动（优先 index.html）"}")
            say("       文件：${File(b.sitesDir, s.id).absolutePath}")
        }
        return 0
    }

    private fun addCmd(sub: List<String>): Int {
        if (sub.isEmpty()) {
            warn("用法：add <网站文件夹> [--name 站点名称]")
            return 1
        }
        var folderArg: String? = null
        var name: String? = null
        var i = 0
        while (i < sub.size) {
            val a = sub[i]
            if (a == "--name" && i + 1 < sub.size) {
                name = sub[i + 1]
                i += 2
            } else if (a.startsWith("--name=")) {
                name = a.removePrefix("--name=")
                i++
            } else if (folderArg == null) {
                folderArg = a
                i++
            } else {
                i++
            }
        }
        val folder = File(folderArg!!).absoluteFile
        if (!folder.isDirectory) {
            warn("  ! 文件夹不存在：${folder.absolutePath}")
            return 1
        }
        if (runningState() != null) {
            warn("  ! 服务正在运行：请先 stop，再 add，最后重新 serve（也可以把文件夹放进「网站」目录后重启）。")
            return 1
        }
        val b = backend()
        val key = "abs." + folder.path.lowercase(Locale.ROOT)
        val (site, err) = b.importSiteFolder(folder, key, name ?: folder.name, force = false)
        if (site == null) {
            warn("  ! 导入失败：${err ?: "未知错误"}")
            return 1
        }
        b.flush()
        say("  已导入站点：${site.title}  →  /${site.slug}/")
        say("  入口文件：${site.entry ?: "自动（优先 index.html）"}    文件副本：${File(b.sitesDir, site.id).absolutePath}")
        say("  重新 serve 后生效：站内访问 http://电脑IP/${site.slug}/")
        return 0
    }

    private fun removeCmd(sub: List<String>): Int {
        val ref = sub.firstOrNull()
        if (ref == null) {
            warn("用法：remove <站点名 | 访问路径 | 站点ID>")
            return 1
        }
        if (runningState() != null) {
            warn("  ! 服务正在运行：请先 stop，再 remove，最后重新 serve。")
            return 1
        }
        val b = backend()
        val key = ref.trim().removePrefix("/").removeSuffix("/").lowercase(Locale.ROOT)
        val site = b.sitesSnapshot().firstOrNull {
            it.id == ref.trim() || it.slug == key || it.title.equals(ref.trim(), ignoreCase = true)
        }
        if (site == null) {
            warn("  ! 未找到站点：$ref （用 sites 命令查看列表）")
            return 1
        }
        val err = b.deleteSite(site.id)
        b.flush()
        if (err != null) {
            warn("  ! 删除失败：$err")
            return 1
        }
        say("  已删除站点：${site.title}（/${site.slug}/）。源文件夹没有被删除；若它来自「网站」目录，之后不会自动重新导入。")
        return 0
    }

    // ------------------------------------------------------------------ password

    private fun passwdCmd(sub: List<String>): Int {
        val b = backend()
        val reset = sub.any { it == "--reset" }
        if (reset) {
            val newPass = b.resetAdminPassword()
            val c = b.credentials()
            say("  已重置管理后台密码：")
            say("    账号：${c.user}")
            say("    密码：$newPass")
            say("  已写入：${File(dataDir(), "管理员密码.txt").absolutePath}")
            if (runningState() != null) say("  （服务正在运行：新密码立即生效；旧的后台登录会话可点「退出」后重新登录）")
            return 0
        }
        val c = b.credentials()
        say("  管理后台账号：${c.user}")
        say("  管理后台密码：${c.pass}")
        say("  保存位置：${File(dataDir(), "管理员密码.txt").absolutePath}")
        say("  重置密码：password --reset")
        return 0
    }

    // ------------------------------------------------------------------ accounts / demo / netdiag (2.9.0)

    private fun accountsCmd(sub: List<String>): Int {
        val b = backend()
        val store = b.accountStore()
        val action = sub.firstOrNull()?.lowercase(Locale.ROOT) ?: "list"
        if (action == "" || action == "list") {
            val list = store.all()
            say("  后台账号 ${list.size} 个（数据目录：${dataDir().absolutePath}）")
            for (a in list) {
                say("  · ${a.user}  [${AccountRoles.label(a.role)}]${if (a.primary) "  （主管理员）" else ""}")
            }
            say("  新增：accounts add <用户名> <密码> [admin|user]；改角色：accounts role <用户名> <admin|user>；改密码：accounts passwd <用户名> <新密码>；删除：accounts delete <用户名>")
            return 0
        }
        if (runningState() != null) {
            warn("  ! 服务正在运行：请先 stop，改完再 serve，新的账号设置才会生效。")
            return 1
        }
        fun deny(msg: String?): Int {
            warn("  ! $msg")
            return 1
        }
        return when (action) {
            "add", "new", "create" -> {
                val user = sub.getOrNull(1)?.trim().orEmpty()
                val pass = sub.getOrNull(2).orEmpty()
                val role = sub.getOrNull(3)?.lowercase(Locale.ROOT) ?: AccountRoles.USER
                if (user.isEmpty() || pass.isEmpty()) {
                    warn("用法：accounts add <用户名> <密码> [admin|user]")
                    return 1
                }
                val err = store.upsert(original = null, user = user, pass = pass, role = role)
                if (err != null) return deny(err)
                say("  ✓ 已新增账号：$user（${AccountRoles.label(role)}）")
                0
            }
            "role", "set-role" -> {
                val user = sub.getOrNull(1)?.trim().orEmpty()
                val role = sub.getOrNull(2)?.lowercase(Locale.ROOT).orEmpty()
                val cur = store.find(user) ?: return deny("账号不存在：$user")
                if (cur.primary) return deny("主管理员账号不能在这里修改角色")
                if (!AccountRoles.valid(role)) return deny("角色只能是 admin 或 user")
                val err = store.upsert(original = cur.user, user = cur.user, pass = "", role = role)
                if (err != null) return deny(err)
                say("  ✓ 已修改角色：${cur.user} → ${AccountRoles.label(role)}")
                0
            }
            "passwd", "pass", "password", "reset" -> {
                val user = sub.getOrNull(1)?.trim().orEmpty()
                val pass = sub.getOrNull(2).orEmpty()
                if (pass.isEmpty()) {
                    warn("用法：accounts passwd <用户名> <新密码>")
                    return 1
                }
                val cur = store.find(user) ?: return deny("账号不存在：$user")
                if (cur.primary) {
                    val e = b.updateCredentials(cur.user, pass)
                    if (e != null) return deny(e)
                    say("  ✓ 已修改主管理员密码：${cur.user}（同步到「管理员密码.txt」）")
                    return 0
                }
                val err = store.upsert(original = cur.user, user = cur.user, pass = pass, role = cur.role)
                if (err != null) return deny(err)
                say("  ✓ 已修改密码：${cur.user}")
                0
            }
            "delete", "del", "rm", "remove" -> {
                val user = sub.getOrNull(1)?.trim().orEmpty()
                val err = store.delete(user)
                if (err != null) return deny(err)
                say("  ✓ 已删除账号：$user")
                0
            }
            else -> {
                warn("未知的 accounts 子命令：$action")
                warn("用法：accounts [list | add <用户名> <密码> [admin|user] | role <用户名> <admin|user> | passwd <用户名> <新密码> | delete <用户名>]")
                1
            }
        }
    }

    private fun importDemoCmd(sub: List<String>): Int {
        val kind = (sub.firstOrNull()?.lowercase(Locale.ROOT) ?: "chat").let {
            when (it) {
                "demo", "site", "website" -> "demo"
                else -> "chat"
            }
        }
        if (runningState() != null) {
            warn("  ! 服务正在运行：请先 stop，再 import-demo，然后重新 serve（也可以直接在管理后台「站点」里一键导入，无需重启）。")
            return 1
        }
        val b = backend()
        val (site, err) = b.importBuiltinSite(kind)
        if (site == null) {
            warn("  ! 导入失败：${err ?: "未知错误"}")
            return 1
        }
        b.flush()
        say("  ✓ 已导入「${site.title}」 →  /${site.slug}/")
        if (kind == "chat") {
            say("    这是可保存聊天记录与用户信息的示例聊天室（后台数据集合 messages / users）。")
            say("    启动服务后，同一 Wi-Fi 下打开 http://电脑IP/${site.slug}/ 即可体验。")
        }
        return 0
    }

    private fun netdiagCmd(sub: List<String>): Int {
        var extraRaw: String? = null
        var timeoutMs = 800
        var i = 0
        while (i < sub.size) {
            val a = sub[i]
            when {
                a == "--ports" || a == "-p" -> {
                    extraRaw = sub.getOrNull(i + 1); i += 2
                }
                a.startsWith("--ports=") -> {
                    extraRaw = a.removePrefix("--ports="); i++
                }
                a == "--timeout" -> {
                    timeoutMs = sub.getOrNull(i + 1)?.toIntOrNull()?.coerceIn(100, 10000) ?: 800; i += 2
                }
                else -> i++
            }
        }
        val b = backend()
        val snap = b.serverSnapshot()
        val running = runningState() != null
        val boundPort = b.runningConfig?.port ?: snap.port
        val extra = NetDiag.parsePorts(extraRaw, max = 8)
        val ifaces = lanInterfaces()
        say("  正在检测本机各 IP 的通道与端口（最多约 ${(timeoutMs / 1000.0 + 1).toInt()} 秒）…")
        val r = NetDiag.run(
            ifaces = ifaces,
            boundPort = boundPort,
            httpsEnabled = snap.httpsEnabled,
            httpsPort = snap.httpsPort,
            extraPorts = extra,
            timeoutMs = timeoutMs
        )
        say("")
        say(NetDiag.formatText(r))
        say("")
        say("  提示：${if (running) "服务正在运行（端口 $boundPort）。" else "服务当前未在运行（按配置端口 $boundPort 判断）。"}")
        if (r.noPortOkIps.isEmpty()) {
            say("  → 暂无 IP 能不带端口号直接访问：请把服务端口设为 80（需管理员/root 权限且未被占用），或改用域名/反向代理。")
        } else {
            say("  → 不带端口号即可访问的地址：")
            for (ip in r.noPortOkIps) say("       http://$ip/")
        }
        return 0
    }

    // ------------------------------------------------------------------ deploy

    private fun deployCmd(sub: List<String>): Int {
        val b = backend()
        val mgr = b.deployManager()
        if (mgr == null) {
            warn("  ! 部署模块不可用：无法写入数据目录（${dataDir().absolutePath}）")
            return 1
        }
        val action = sub.firstOrNull()?.lowercase(Locale.ROOT) ?: ""
        return when (action) {
            "", "list", "status" -> deployOverview(mgr)
            "connect" -> deployConnect(mgr, sub.drop(1))
            "disconnect" -> {
                val pv = sub.getOrNull(1)?.lowercase(Locale.ROOT) ?: ""
                if (pv !in DeployProviders.ALL) {
                    warn("用法：deploy disconnect <github|cloudflare|netlify>")
                    return 1
                }
                mgr.disconnect(pv)
                say("  已断开 ${DeployProviders.label(pv)} 账号，令牌已从本机删除。")
                0
            }
            "run", "deploy" -> deployRun(mgr, b, sub.drop(1))
            "history" -> {
                val list = mgr.history()
                if (list.isEmpty()) say("  还没有部署记录。")
                else {
                    val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.ROOT)
                    say("  部署记录（${list.size} 条）：")
                    for (r in list) {
                        say("  · ${fmt.format(Date(r.ts))}  ${DeployProviders.label(r.provider)}  ${r.title}  [${r.status}]  ${r.url.ifBlank { r.statusText }}")
                    }
                }
                0
            }
            else -> {
                warn("未知的 deploy 子命令：$action")
                warn("用法：deploy [list | connect <平台> <令牌> [账户ID] | run <站点> ... | disconnect <平台> | history]")
                1
            }
        }
    }

    private fun deployOverview(mgr: DeployManager): Int {
        say("  部署账号连接状态：")
        for (pv in DeployProviders.ALL) {
            val acc = mgr.account(pv)
            if (acc != null) {
                say("    ${DeployProviders.label(pv).padEnd(18)} 已连接 · ${acc.login}${if (acc.name.isNotBlank()) "（${acc.name}）" else ""}")
            } else {
                say("    ${DeployProviders.label(pv).padEnd(18)} 未连接")
            }
        }
        val hist = mgr.history()
        if (hist.isEmpty()) {
            say("  部署记录：暂无")
        } else {
            val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.ROOT)
            say("  最近部署记录：")
            for (r in hist.take(8)) {
                say("    · ${fmt.format(Date(r.ts))}  ${DeployProviders.label(r.provider)}  ${r.title}  [${r.status}]  ${r.url}")
            }
        }
        return 0
    }

    private fun deployConnect(mgr: DeployManager, sub: List<String>): Int {
        val pv = sub.getOrNull(0)?.lowercase(Locale.ROOT) ?: ""
        if (pv !in DeployProviders.ALL) {
            warn("用法：deploy connect <github|cloudflare|netlify> <访问令牌> [Cloudflare 账户ID（可选）]")
            return 1
        }
        val token = sub.getOrNull(1)?.trim() ?: ""
        val accountId = sub.getOrNull(2)?.trim() ?: ""
        if (token.isEmpty()) {
            warn("  ! 缺少访问令牌。GitHub 需要带 repo 权限的 Personal Access Token。")
            return 1
        }
        say("  正在验证 ${DeployProviders.label(pv)} 令牌…")
        val out = try {
            mgr.connect(pv, token, accountId)
        } catch (t: Throwable) {
            warn("  ! 连接失败（网络不通或服务不可达）：${t.javaClass.simpleName}${t.message?.let { "：$it" } ?: ""}")
            return 1
        }
        if (!out.ok) {
            warn("  ! 连接失败：${out.error ?: "未知错误"}")
            return 1
        }
        say("  ✓ ${out.message ?: "已连接 ${DeployProviders.label(pv)}"}")
        val acc = mgr.account(pv)
        if (acc != null) say("    当前账号：${acc.login}${if (acc.name.isNotBlank()) "（${acc.name}）" else ""}")
        return 0
    }

    private fun deployRun(mgr: DeployManager, b: DesktopBackend, sub: List<String>): Int {
        var siteRef: String? = null
        var provider = DeployProviders.GITHUB
        var target = ""
        var privateRepo = false
        var message = ""
        var i = 0
        while (i < sub.size) {
            val a = sub[i]
            when {
                a == "--provider" || a == "-p" -> {
                    provider = sub.getOrNull(i + 1)?.lowercase(Locale.ROOT) ?: ""
                    i += 2
                }
                a == "--target" || a == "--repo" || a == "--name" -> {
                    target = sub.getOrNull(i + 1) ?: ""
                    i += 2
                }
                a == "--private" -> {
                    privateRepo = true
                    i++
                }
                a == "--message" || a == "-m" -> {
                    message = sub.getOrNull(i + 1) ?: ""
                    i += 2
                }
                a.startsWith("--") -> i++
                siteRef == null -> {
                    siteRef = a
                    i++
                }
                else -> i++
            }
        }
        if (provider !in DeployProviders.ALL) {
            warn("  ! 不支持的部署平台：$provider（可选 github / cloudflare / netlify）")
            return 1
        }
        if (siteRef == null) {
            warn("用法：deploy run <站点名|访问路径|ID> [--provider github|cloudflare|netlify] [--target 仓库/项目名] [--private] [--message 提交说明]")
            return 1
        }
        val key = siteRef.trim().removePrefix("/").removeSuffix("/").lowercase(Locale.ROOT)
        val site: Site? = b.sitesSnapshot().firstOrNull {
            it.id == siteRef.trim() || it.slug == key || it.title.equals(siteRef.trim(), ignoreCase = true)
        }
        if (site == null) {
            warn("  ! 未找到站点：$siteRef（用 sites 查看列表）")
            return 1
        }
        val label = DeployProviders.label(provider)
        if (mgr.account(provider) == null) {
            warn("  ! 还没有连接 $label 账号，请先执行：deploy connect $provider <令牌>")
            return 1
        }
        val dir = File(b.sitesDir, site.id)
        if (!dir.isDirectory) {
            warn("  ! 站点文件目录不存在：${dir.absolutePath}")
            return 1
        }
        say("  正在部署「${site.title}」到 $label${if (target.isNotBlank()) "（目标：$target）" else ""}…")
        val outcome = try {
            mgr.deploySite(site, FileContent(dir), provider, target, privateRepo, message) { p ->
                say("    · $p")
            }
        } catch (t: Throwable) {
            warn("  ! 部署失败（网络不通或服务不可达）：${t.javaClass.simpleName}${t.message?.let { "：$it" } ?: ""}")
            return 1
        }
        if (!outcome.ok) {
            warn("  ! 部署失败：${outcome.error ?: "未知错误"}")
            return 1
        }
        say("  ✓ ${outcome.message ?: "部署成功"}")
        val url = outcome.url ?: ""
        if (url.isNotBlank()) {
            say("  公网链接：$url")
            say("  （首次部署可能需要 1–3 分钟生效；可复制到手机浏览器访问）")
        }
        return 0
    }

    // ------------------------------------------------------------------ config

    private fun configCmd(sub: List<String>): Int {
        val b = backend()
        val snap = b.serverSnapshot()
        var port: Int? = null
        var title: String? = null
        var subtitle: String? = null
        var bind: String? = null
        var manualIp: String? = null
        var i = 0
        while (i < sub.size) {
            val a = sub[i]
            when (a) {
                "--port", "-p" -> {
                    port = sub.getOrNull(i + 1)?.toIntOrNull()
                    if (port == null) {
                        warn("  ! 端口号不合法")
                        return 1
                    }
                    i += 2
                }
                "--title" -> {
                    title = sub.getOrNull(i + 1); i += 2
                }
                "--subtitle" -> {
                    subtitle = sub.getOrNull(i + 1); i += 2
                }
                "--bind" -> {
                    bind = sub.getOrNull(i + 1); i += 2
                }
                "--manual-ip" -> {
                    manualIp = sub.getOrNull(i + 1); i += 2
                }
                else -> i++
            }
        }
        if (port == null && title == null && subtitle == null && bind == null && manualIp == null) {
            val (_, portal, admin) = primaryUrls(b)
            say("  当前设置（${dataDir().absolutePath}）：")
            say("    监听端口    ${snap.port}    （80 = 直接输入 IP 访问）")
            say("    监听方式    ${describeBind(snap.bindMode, snap.manualIp)}    实际监听 ${snap.bindIp}")
            say("    门户标题    ${snap.portalTitle}")
            say("    门户副标题  ${snap.portalSubtitle}")
            say("    访问地址    $portal   ·   $admin")
            say("    本地 HTTPS  ${if (snap.httpsEnabled) "已开启（端口 ${snap.httpsPort}）" else "未开启"}")
            val dns = b.dnsStatus()
            say("    本地 DNS    ${if (dns.enabled) "已开启（UDP ${dns.port}）" else "未开启"}")
            say("  修改示例：config --port 80 --title \"我的实验室\" --bind auto")
            say("  其它设置（HTTPS / DNS / 访问控制等）请在管理后台或 GUI「设置」里修改。")
            return 0
        }
        if (runningState() != null) {
            warn("  ! 服务正在运行：请先 stop，改完再 serve（或直接在管理后台「设置」里改，会自动重启）。")
            return 1
        }
        val newPort = port ?: snap.port
        val newMode = when (bind?.lowercase(Locale.ROOT) ?: snap.bindMode) {
            "auto" -> "auto"
            "loopback", "local", "localonly" -> "loopback"
            "manual" -> "manual"
            else -> {
                warn("  ! --bind 只能是 auto 或 loopback（手动指定 IP 用：--bind manual --manual-ip 192.168.1.5）")
                return 1
            }
        }
        val newManual = manualIp ?: snap.manualIp
        val out = b.updateServerSettings(
            port = newPort, bindMode = newMode, manualIp = newManual, autoStart = snap.autoStart,
            portalTitle = title ?: snap.portalTitle, portalSubtitle = subtitle ?: snap.portalSubtitle,
            portalEnabled = snap.portalEnabled, directoryListing = snap.directoryListing,
            visitorMode = snap.visitorMode, logLimit = snap.logLimit
        )
        if (out.error != null) {
            warn("  ! 保存失败：${out.error}")
            return 1
        }
        val s2 = b.serverSnapshot()
        say("  ✓ 已保存：端口 ${s2.port}，监听 ${describeBind(s2.bindMode, s2.manualIp)}（${s2.bindIp}），标题「${s2.portalTitle}」")
        say("  重新运行 serve 后生效。")
        return 0
    }

    private fun describeBind(mode: String, manual: String): String = when (mode) {
        "loopback" -> "仅本机 127.0.0.1"
        "manual" -> "手动指定 $manual"
        else -> "自动 0.0.0.0（所有网卡）"
    }

    // ------------------------------------------------------------------ serve（前台服务；兼容旧参数）

    private data class ServeOptions(
        var open: Boolean = false,
        var port: Int? = null,
        val folders: MutableList<String> = mutableListOf()
    )

    private fun parseServe(args: List<String>): ServeOptions? {
        val o = ServeOptions()
        var i = 0
        while (i < args.size) {
            val a = args[i]
            when {
                a == "--open" -> o.open = true
                a == "-p" || a == "--port" -> {
                    if (i + 1 >= args.size) {
                        warn("参数错误：缺少端口号，例如 -p 8080")
                        return null
                    }
                    i++
                    val p = args[i].trim().toIntOrNull()
                    if (p == null) {
                        warn("参数错误：端口号「${args[i]}」不是数字")
                        return null
                    }
                    o.port = p
                }
                a.startsWith("--port=") -> {
                    val v = a.removePrefix("--port=")
                    val p = v.trim().toIntOrNull()
                    if (p == null) {
                        warn("参数错误：端口号「$v」不是数字")
                        return null
                    }
                    o.port = p
                }
                a == "--reset-password" -> resetAndExit()
                a == "-h" || a == "--help" || a == "/?" -> {
                    say(helpText())
                    return null
                }
                a.startsWith("-") -> {
                    warn("参数错误：不认识的选项「$a」")
                    return null
                }
                else -> o.folders.add(a)
            }
            i++
        }
        return o
    }

    private fun resetAndExit(): Nothing {
        val b = backend()
        val pass = b.resetAdminPassword()
        val c = b.credentials()
        say("已重置管理后台密码：账号 ${c.user} / 密码 $pass")
        say("新密码已写入：${File(dataDir(), "管理员密码.txt").absolutePath}")
        kotlin.system.exitProcess(0)
    }

    private fun serve(args: List<String>): Int {
        val opts = parseServe(args) ?: return 0
        val home = homeDir()
        val dir = dataDir()
        val existing = readRunState(dir)
        if (existing != null && isPidAlive(existing.pid) && existing.pid != ProcessHandle.current().pid()) {
            warn("  ! 已经有一个轻页服务在运行（PID ${existing.pid}，${existing.primaryUrl}）。")
            warn("    先停止它：LanPage-CMD.exe stop    或换一个数据目录：--data <目录>")
            return 1
        }
        dir.mkdirs()
        val backend = try {
            DesktopBackend(home, dir)
        } catch (t: Throwable) {
            warn("初始化失败：${t.message ?: t.javaClass.simpleName}")
            return 1
        }
        opts.port?.let { p ->
            val e = backend.overridePort(p)
            if (e != null) {
                warn("参数错误：$e")
                return 1
            }
        }
        val siteRoot = File(home, "网站")
        if (!siteRoot.exists()) siteRoot.mkdirs()
        val synced = backend.syncSiteSourceFolder(siteRoot)
        for (raw in opts.folders) {
            val folder = File(raw).absoluteFile
            if (!folder.isDirectory) {
                say("  ! 指定的网站文件夹不存在，已跳过：${folder.absolutePath}")
                continue
            }
            val key = "abs." + folder.path.lowercase(Locale.ROOT)
            val (site, err) = backend.importSiteFolder(folder, key, null, force = true)
            if (site == null && err != null) say("  ! 导入「${folder.name}」失败：$err")
        }
        val snap = backend.serverSnapshot()
        val ifaces = lanInterfaces()
        val bindIp = resolvedBindIp(snap.bindMode, snap.manualIp, ifaces) ?: "0.0.0.0"
        var err = backend.startServers(bindIp, snap.port)
        if (err != null && snap.port == DesktopBackend.DEFAULT_PORT && opts.port == null) {
            say("  ! 端口 80 无法监听：$err")
            if (isWindows()) {
                say("  → 本次自动改用端口 8080（访问地址会带 :8080）。想用纯 IP 访问，请关闭占用 80 端口的程序后重启本程序。")
            } else {
                say("  → 本次自动改用端口 8080（访问地址会带 :8080）。想用纯 IP 访问，请用 root 运行，或执行：")
                say("     sudo setcap 'cap_net_bind_service=+ep' \"$home/runtime/bin/java\"   然后重新启动。")
            }
            backend.overridePort(8080)
            err = backend.startServers(bindIp, 8080)
        }
        if (err != null) {
            warn("  ✗ $err")
            warn("    可以换个端口试试：LanPage-CMD.exe serve -p 8080")
            if (System.console() != null && isWindows()) pauseBeforeExit()
            return 1
        }
        backend.writeAdminCredentialFile()
        writeRunState(dir, backend)

        backend.onRestarted = {
            writeRunState(dir, backend)
            say("")
            say("  ↻ 服务已按新设置重启。")
            printReady(backend, home, dir, 0, announcePassword = false)
        }
        backend.onExitRequested = {
            clearRunState(dir)
            say("")
            say("  后台已请求停止服务，程序退出。")
            kotlin.system.exitProcess(0)
        }
        Runtime.getRuntime().addShutdownHook(Thread {
            try {
                clearRunState(dir)
                backend.stopServers()
                backend.flush()
            } catch (_: Throwable) {
            }
        })

        printReady(backend, home, dir, synced, announcePassword = true)
        if (opts.open) {
            val port = backend.runningConfig?.port ?: snap.port
            openBrowser("http://127.0.0.1${portSuffix(port)}/")
        }
        if (System.console() != null) startConsoleCommands(backend, home, dir)
        while (true) {
            try {
                Thread.sleep(60_000L)
            } catch (_: InterruptedException) {
                break
            }
        }
        return 0
    }

    private fun startConsoleCommands(backend: DesktopBackend, home: File, dir: File) {
        val t = Thread {
            while (true) {
                val line = try {
                    readLine()
                } catch (_: Throwable) {
                    null
                } ?: break
                when (line.trim().lowercase(Locale.ROOT)) {
                    "", "h" -> printReady(backend, home, dir, 0, announcePassword = false)
                    "o" -> openBrowser("http://127.0.0.1" + portSuffix(backend.runningConfig?.port ?: 80) + "/admin/")
                    "w" -> openBrowser("http://127.0.0.1" + portSuffix(backend.runningConfig?.port ?: 80) + "/")
                    "p" -> {
                        val c = backend.credentials()
                        say("  管理后台   ${urlFor("127.0.0.1", backend.runningConfig?.port ?: 80, "/admin/")}")
                        say("  账号：${c.user}    密码：${c.pass}")
                    }
                    "r" -> {
                        val e = backend.restartServers()
                        if (e != null) say("  ! 重启失败：$e")
                    }
                    "q", "exit", "quit" -> {
                        clearRunState(dir)
                        backend.stopServers()
                        backend.flush()
                        kotlin.system.exitProcess(0)
                    }
                    else -> say("  未知指令。回车=刷新地址，o=打开后台，w=打开门户，p=显示密码，r=重启，q=退出")
                }
            }
        }
        t.isDaemon = true
        t.name = "lanpage-console"
        t.start()
    }
}

private fun pauseBeforeExit() {
    if (System.console() != null) {
        try {
            print("按回车键退出…")
            readLine()
        } catch (_: Throwable) {
        }
    }
}