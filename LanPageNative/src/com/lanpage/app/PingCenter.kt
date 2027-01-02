package com.lanpage.app

import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.Properties
import java.util.concurrent.TimeUnit

data class PingLogEntry(
    val id: Long,
    val time: Long,
    val kind: String,      // "out" = 本工具发起的 ping；"in" = 有人 ping 本机（入站 ICMP）
    val operator: String,
    val clientIp: String,
    val target: String,
    val summary: String,
    val raw: String,
    val ok: Boolean,
    val packets: Int = 1,
    val firstSeq: Int = 0,
    val lastSeq: Int = 0,
    val firstAt: Long = time,
    val lastAt: Long = time,
    val minSize: Int = 0,
    val maxSize: Int = 0
)

data class PingMonitorInfo(
    val running: Boolean,
    val mode: String,
    val message: String,
    val canElevate: Boolean = false
)

/**
 * 3.8.0 「阻止其他设备 Ping 本机」状态。
 * enabled = 用户设置里是否开启（默认开启）；active = 系统防火墙规则当前是否真的存在并生效。
 */
data class PingBlockInfo(
    val supported: Boolean,
    val enabled: Boolean,
    val active: Boolean,
    val busy: Boolean,
    val message: String,
    val canElevate: Boolean = false
)

/**
 * 3.2.0 被 Ping 监测（入站 ICMP）+ Ping 日志中心。
 *
 * 重点：当同一局域网内的设备 ping 本机时，记录「谁在 ping 本机」：
 *  - 来源 IP、目标 IP、包大小、ICMP id、序号、到达时间、连续 ping 次数（8 秒内同来源同目标合并为一条）；
 *  - 显示实际收到的 ICMP Echo Request 解码文本，并说明本机内核已自动回复 Echo Reply；
 *  - 说明：对方设备屏幕上那行「来自 xx 的回复…」在对方设备上，本机通过任何用户态程序都读不到；
 *    本机只能记录实际收到的请求包与内核回复事实，不伪造对方的输出文本。
 *
 * 获取入站 ICMP 需要抓包能力（内核不会把 ICMP 请求再交给普通应用）：
 *  - Windows：PowerShell 原始套接字。已经以管理员运行则直接监听；否则后台点「以管理员权限启用监听」会弹出 UAC，
 *    授权后由管理员 PowerShell 监听并把请求写入临时文件，本程序实时读取（无需重启整个程序）。
 *  - Linux / macOS：tcpdump（需要 root / CAP_NET_RAW）。已经是 root 直接监听；否则若系统有 pkexec（桌面环境会弹
 *    授权框）可通过「以管理员权限启用监听」启动；命令行用户可用 sudo ./lanpage serve 或给 tcpdump 授权。
 *  - Android：除 root / 自带 tcpdump 外通常不可用，会明确显示原因，不影响其它功能。
 */
class PingCenter(private val dataDir: File? = null, private val maxLogs: Int = 240) {
    private val lock = Any()
    private val logs = ArrayDeque<PingLogEntry>()
    private var seq = 0L
    @Volatile private var monitorProc: Process? = null
    @Volatile private var monitorRunning = false
    @Volatile private var monitorMode = "未启动"
    @Volatile private var monitorMessage = "正在准备入站 ping 监听…"
    @Volatile private var stopRequested = false
    @Volatile private var stopFile: File? = null
    @Volatile private var tailThread: Thread? = null
    @Volatile private var elevationInProgress = false

    // ---- 阻止其他设备 Ping 本机（Windows 防火墙 ICMP 入站阻止规则） ----
    @Volatile private var blockDesired = true
    @Volatile private var blockRulePresent = false
    @Volatile private var blockBusy = false
    @Volatile private var blockMessage = ""
    @Volatile private var blockLastCheck = 0L
    @Volatile private var blockPrefLoadedFromDisk = false
    private val blockPrefLock = Any()
    private val blockPrefFile: File? = dataDir?.let { File(it, "pingblock.properties") }

    init {
        loadBlockPref()
    }

    private fun isWindowsOs(): Boolean = osName().contains("win")

    private fun blockRuleNameV4(): String = "LanPage 轻页 - 阻止其他设备 Ping 本机 (IPv4)"
    private fun blockRuleNameV6(): String = "LanPage 轻页 - 阻止其他设备 Ping 本机 (IPv6)"

    private fun loadBlockPref() {
        val f = blockPrefFile
        if (f != null && f.isFile) {
            blockPrefLoadedFromDisk = true
            try {
                val p = Properties()
                FileInputStream(f).use { p.load(it) }
                blockDesired = p.getProperty("enabled", "true").trim().lowercase(Locale.ROOT) != "false"
            } catch (_: Throwable) {
                blockDesired = true
            }
        }
    }

    private fun saveBlockPref(enabled: Boolean) {
        val f = blockPrefFile ?: return
        synchronized(blockPrefLock) {
            try {
                f.parentFile?.mkdirs()
                val p = Properties()
                p.setProperty("enabled", if (enabled) "true" else "false")
                FileOutputStream(f).use { p.store(it, "LanPage ping block preference") }
                blockPrefLoadedFromDisk = true
            } catch (_: Throwable) {}
        }
    }

    data class InboundPing(val src: String, val dst: String, val size: Int, val seq: Int, val id: Int = 0)

    fun addOutbound(operator: String, clientIp: String, r: PingResult): PingLogEntry {
        val summary = if (r.ok) {
            "发送 ${r.sent}，接收 ${r.received}，丢包 ${fmtPct(r.lossPct)}，平均 ${fmtMs(r.avgMs)} ms（最小 ${fmtMs(r.minMs)} / 最大 ${fmtMs(r.maxMs)}）"
        } else {
            "发送 ${r.sent}，接收 ${r.received}，${r.error ?: "没有收到回复"}"
        }
        val now = System.currentTimeMillis()
        return append(PingLogEntry(0, now, "out", operator, clientIp, r.target, summary, r.raw.take(4000), r.ok, 1, 0, 0, now, now, 0, 0))
    }

    /** 收到一个发往本机的 ICMP Echo Request。8 秒内同来源同目标会合并成一条「连续 ping 记录」。 */
    fun addInbound(src: String, dst: String, size: Int, seqNo: Int, idNo: Int = 0, now: Long = System.currentTimeMillis()): PingLogEntry {
        val cleanSrc = src.trim().removePrefix("::ffff:").trim('[', ']')
        val cleanDst = dst.trim().removePrefix("::ffff:").trim('[', ']')
        synchronized(lock) {
            val head = logs.peekFirst()
            if (head != null && head.kind == "in" && head.clientIp == cleanSrc && head.target == cleanDst &&
                now >= head.lastAt && now - head.lastAt <= 8000L && head.packets < 9999) {
                val n = head.packets + 1
                val minS = minOf(head.minSize, size)
                val maxS = maxOf(head.maxSize, size)
                val updated = head.copy(
                    packets = n,
                    lastSeq = seqNo,
                    lastAt = now,
                    minSize = minS,
                    maxSize = maxS,
                    summary = inboundSummary(cleanSrc, cleanDst, n, head.firstSeq, seqNo, minS, maxS, head.firstAt, now),
                    raw = inboundRaw(cleanSrc, cleanDst, n, head.firstSeq, seqNo, idNo, size, minS, maxS, head.firstAt, now)
                )
                logs.removeFirst()
                logs.addFirst(updated)
                return updated
            }
            val entry = PingLogEntry(
                0, now, "in", "访客", cleanSrc, cleanDst,
                inboundSummary(cleanSrc, cleanDst, 1, seqNo, seqNo, size, size, now, now),
                inboundRaw(cleanSrc, cleanDst, 1, seqNo, seqNo, idNo, size, size, size, now, now),
                true, 1, seqNo, seqNo, now, now, size, size
            )
            return append(entry)
        }
    }

    private fun inboundSummary(src: String, dst: String, packets: Int, firstSeq: Int, lastSeq: Int, minS: Int, maxS: Int, firstAt: Long, lastAt: Long): String {
        val sizeTxt = if (minS == maxS) "$minS 字节" else "$minS–$maxS 字节"
        val seqTxt = if (firstSeq == lastSeq) "序号 $firstSeq" else "序号 $firstSeq–$lastSeq"
        val span = if (packets > 1) "，持续 ${fmtSec(lastAt - firstAt)}" else ""
        return "有人 ping 本机：来源 $src → 本机 $dst，共收到 $packets 个 ICMP Echo Request（$seqTxt，$sizeTxt$span），本机系统已自动回复 Echo Reply"
    }

    private fun inboundRaw(src: String, dst: String, packets: Int, firstSeq: Int, lastSeq: Int, idNo: Int, lastSize: Int, minS: Int, maxS: Int, firstAt: Long, lastAt: Long): String {
        val tf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)
        val seqRange = if (firstSeq == lastSeq) "$firstSeq" else "$firstSeq – $lastSeq"
        return buildString {
            append("收到来自 $src 的 ICMP Echo Request（对方正在 ping 本机）\n")
            append("来源：$src\n")
            append("目标：$dst\n")
            append("已收到请求：$packets 个；序号 seq：$seqRange\n")
            append("ICMP 标识符 id：${if (idNo > 0) idNo.toString() else "（系统未提供 / 未知）"}\n")
            append("最近一个包大小：$lastSize 字节（含 IP/ICMP 头）；最小 $minS / 最大 $maxS 字节\n")
            append("首次到达：${tf.format(Date(firstAt))}\n")
            append("最近到达：${tf.format(Date(lastAt))}\n")
            append("处理：本机内核已自动回复 ICMP Echo Reply（类型 0），对方设备应显示「来自 $dst 的回复…」。\n")
            append("说明：对方设备屏幕上的 ping 输出文字在对方设备本地，本机无法读取；以上是本机实际收到的请求包解码内容。")
        }
    }

    private fun append(e: PingLogEntry): PingLogEntry {
        synchronized(lock) {
            seq += 1
            val saved = e.copy(id = seq)
            logs.addFirst(saved)
            while (logs.size > maxLogs) logs.removeLast()
            return saved
        }
    }

    fun clear() {
        synchronized(lock) { logs.clear() }
    }

    fun snapshot(limit: Int = 80): List<PingLogEntry> = synchronized(lock) { logs.take(limit.coerceIn(1, maxLogs)) }

    fun monitorInfo(): PingMonitorInfo = PingMonitorInfo(monitorRunning, monitorMode, monitorMessage, canElevateNow())

    // ---------------------------------------------------------------------
    // 启动 / 停止入站监听
    // ---------------------------------------------------------------------

    /** 启动入站 ICMP 监听（如果已经在运行则不重复启动）。 */
    fun startInboundMonitor() {
        synchronized(this) {
            if (monitorRunning || elevationInProgress) return
            val os = osName()
            if (os.contains("win")) {
                if (isWindowsAdmin()) startWindowsRawMonitor()
                else setUnavailable("当前不是以管理员身份运行，无法监听别人 ping 本机。请点击「以管理员权限启用监听」并在系统弹出的 UAC 提示中点「是」（无需重启整个程序）。")
            } else {
                if (findTcpdump() == null) {
                    setUnavailable(unixNoTcpdumpMessage())
                } else {
                    // 非 root 也先尝试直接启动：若 tcpdump 自身带 cap_net_raw 或系统允许，则可以成功；否则退出时会提示权限原因。
                    startTcpdumpMonitor()
                }
            }
        }
    }

    fun restartInboundMonitor() {
        stopInboundMonitor()
        Thread.sleep(180)
        startInboundMonitor()
    }

    /** 后台按钮「以管理员权限启用监听」：Windows 走 UAC 提权 PowerShell；Linux/macOS 尝试 pkexec 提权 tcpdump。 */
    fun elevateInboundMonitor() {
        synchronized(this) {
            if (monitorRunning || elevationInProgress) return
            val os = osName()
            if (os.contains("win")) {
                if (isWindowsAdmin()) startWindowsRawMonitor() else startWindowsElevatedMonitor()
            } else {
                val bin = findTcpdump()
                if (bin == null) {
                    setUnavailable(unixNoTcpdumpMessage())
                    return
                }
                if (isRoot()) { startTcpdumpMonitor(); return }
                val pk = findExecutable("pkexec")
                if (pk == null) {
                    setUnavailable("当前不是 root，且系统没有 pkexec（polkit）可用来弹出授权框。请用命令行运行：sudo ./lanpage serve（Linux）或 sudo ./lanpage-gui；也可安装 tcpdump 并授予它 CAP_NET_RAW。")
                    return
                }
                startPkexecTcpdumpMonitor(pk, bin)
            }
        }
    }

    fun stopInboundMonitor() {
        synchronized(this) {
            stopRequested = true
            try { stopFile?.writeText("stop") } catch (_: Throwable) {}
            try { monitorProc?.destroy() } catch (_: Throwable) {}
            try { monitorProc?.destroyForcibly() } catch (_: Throwable) {}
            monitorProc = null
            monitorRunning = false
            elevationInProgress = false
            if (monitorMode != "unavailable") monitorMessage = "入站 ping 监听已停止。"
            monitorMode = "unavailable"
        }
    }

    private fun setUnavailable(msg: String) {
        monitorRunning = false
        monitorMode = "unavailable"
        monitorMessage = msg
    }

    // ---------------------------------------------------------------------
    // 「阻止其他设备 Ping 本机」：Windows 防火墙入站 ICMP 阻止规则（默认开启，可手动关闭）
    // ---------------------------------------------------------------------

    fun pingBlockInfo(): PingBlockInfo {
        if (!isWindowsOs()) {
            return PingBlockInfo(
                supported = false, enabled = false, active = false, busy = false,
                message = "「阻止其他设备 Ping 本机」目前只支持 Windows 系统防火墙；当前系统需要手动配置防火墙 ICMP 规则。",
                canElevate = false
            )
        }
        refreshBlockRuleStatus(false)
        val active = blockRulePresent
        val desired = blockDesired
        val busy = blockBusy
        val msg = when {
            busy -> "正在等待管理员授权，请在系统弹出的 UAC 提示里点「是」…"
            active && desired -> "已开启：其他设备 Ping 本机会被 Windows 防火墙直接丢弃，不会回复（对方会显示请求超时）。"
            !active && !desired -> "已关闭：其他设备可以正常 Ping 本机。"
            desired && !active -> "已设为开启，但系统防火墙规则还没生效：打开下方开关并在管理员弹窗点「是」即可。"
            else -> "正在关闭阻止 Ping，但防火墙规则还在：请重新关闭并允许管理员授权。"
        }
        return PingBlockInfo(true, desired, active, busy, msg, !busy)
    }

    /** 首次启动（还没保存过开关设置）时按默认开启自动尝试写入防火墙规则；之后以用户手动开关为准。 */
    fun ensurePingBlockOnStart() {
        if (!isWindowsOs()) return
        refreshBlockRuleStatus(true)
        if (blockPrefLoadedFromDisk) return
        if (!blockDesired || blockRulePresent || blockBusy) return
        setBlockPing(true)
    }

    /** 开启/关闭“阻止其他设备 Ping 本机”。会弹 UAC 授权，后台线程执行并立即返回。 */
    fun setBlockPing(enable: Boolean) {
        if (!isWindowsOs()) return
        synchronized(this) {
            if (blockBusy) return
            blockBusy = true
            blockDesired = enable
            blockLastCheck = 0L
            saveBlockPref(enable)
        }
        Thread({
            try {
                applyBlockRulesElevated(enable)
            } catch (_: Throwable) {
            } finally {
                synchronized(this) {
                    blockBusy = false
                    blockLastCheck = 0L
                    refreshBlockRuleStatus(true)
                }
            }
        }, "lanpage-ping-block").apply { isDaemon = true; start() }
    }

    private fun refreshBlockRuleStatus(force: Boolean) {
        if (!isWindowsOs()) return
        if (!force && System.currentTimeMillis() - blockLastCheck < 5000L) return
        synchronized(this) {
            if (!force && System.currentTimeMillis() - blockLastCheck < 5000L) return
            blockRulePresent = queryBlockRulePresent()
            blockLastCheck = System.currentTimeMillis()
        }
    }

    private fun queryBlockRulePresent(): Boolean {
        val v4 = runNetshShow(blockRuleNameV4())
        val v6 = runNetshShow(blockRuleNameV6())
        return v4 || v6
    }

    private fun runNetshShow(ruleName: String): Boolean {
        return try {
            val p = ProcessBuilder("netsh", "advfirewall", "firewall", "show", "rule", "name=$ruleName")
                .redirectErrorStream(true).start()
            val out = p.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val finished = p.waitFor(5, TimeUnit.SECONDS)
            if (!finished) { try { p.destroyForcibly() } catch (_: Throwable) {} ; return false }
            val code = p.exitValue()
            val missing = out.contains("No rules match", true) || out.contains("没有与指定标准相匹配的规则") || out.contains("没有与指定标准", false)
            code == 0 && !missing
        } catch (_: Throwable) { false }
    }

    private fun applyBlockRulesElevated(enable: Boolean): Pair<Boolean, String> {
        val dir = File(System.getProperty("java.io.tmpdir") ?: ".", "lanpage-ping-block").apply { mkdirs() }
        val tag = "b" + System.nanoTime()
        val scriptFile = File(dir, "block-$tag.ps1")
        val launcherFile = File(dir, "launch-$tag.ps1")
        val resultFile = File(dir, "block-$tag.res")
        try { resultFile.delete() } catch (_: Throwable) {}
        val cmdBlock = if (enable) {
            """
                & netsh advfirewall firewall add rule "name=§r4" dir=in action=block protocol=icmpv4:8,any profile=any enable=yes | Out-Null
                if(§LASTEXITCODE -ne 0){ throw ('IPv4 规则添加失败（netsh 退出码 ' + §LASTEXITCODE + '）') }
                & netsh advfirewall firewall add rule "name=§r6" dir=in action=block protocol=icmpv6:128,any profile=any enable=yes | Out-Null
                if(§LASTEXITCODE -ne 0){ & netsh advfirewall firewall delete rule "name=§r4" | Out-Null; throw ('IPv6 规则添加失败（netsh 退出码 ' + §LASTEXITCODE + '）') }
            """.trimIndent()
        } else {
            """
                & netsh advfirewall firewall delete rule "name=§r4" | Out-Null
                & netsh advfirewall firewall delete rule "name=§r6" | Out-Null
            """.trimIndent()
        }
        val script = """
            §ErrorActionPreference='Stop'
            §r4 = '__R4__'
            §r6 = '__R6__'
            §out = __OUT__
            try {
              __CMD__
              Set-Content -LiteralPath §out -Value 'OK' -Encoding UTF8
            } catch {
              Set-Content -LiteralPath §out -Value ('ERR:' + §_.Exception.Message) -Encoding UTF8
              exit 1
            }
        """.trimIndent()
            .replace("§", "$")
            .replace("__R4__", blockRuleNameV4().replace("'", "''"))
            .replace("__R6__", blockRuleNameV6().replace("'", "''"))
            .replace("__OUT__", psQuote(resultFile.absolutePath))
            .replace("__CMD__", cmdBlock.replace("§", "$"))
        val argLine = "-NoProfile -NonInteractive -ExecutionPolicy Bypass -File \"" + scriptFile.absolutePath + "\""
        val launcher = """
            §ErrorActionPreference='Stop'
            try {
              §p = Start-Process -FilePath 'powershell.exe' -Verb RunAs -WindowStyle Hidden -PassThru -Wait -ArgumentList __ARG__
              exit §p.ExitCode
            } catch {
              Write-Output ('LPERR:' + §_.Exception.Message)
              exit 1223
            }
        """.trimIndent().replace("§", "$").replace("__ARG__", psQuote(argLine))
        var output = ""
        var exitCode = -1
        try {
            scriptFile.writeText("\uFEFF" + script, Charsets.UTF_8)
            launcherFile.writeText("\uFEFF" + launcher, Charsets.UTF_8)
            val p = ProcessBuilder("powershell", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", launcherFile.absolutePath)
                .redirectErrorStream(true).start()
            output = p.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            if (!p.waitFor(120, TimeUnit.SECONDS)) { try { p.destroyForcibly() } catch (_: Throwable) {} }
            else exitCode = p.exitValue()
        } catch (_: Throwable) {
        }
        return try {
            val res = if (resultFile.isFile) resultFile.readText(Charsets.UTF_8).trimStart('\uFEFF').trim() else ""
            when {
                res.equals("OK", true) -> Pair(true, "")
                res.startsWith("ERR:") -> Pair(false, res.removePrefix("ERR:").trim().take(180))
                output.contains("LPERR") || exitCode == 1223 || output.contains("canceled", true) || output.contains("取消") ->
                    Pair(false, "已取消管理员授权，系统防火墙规则未修改")
                else -> Pair(false, "未能获取管理员授权或防火墙规则命令执行失败")
            }
        } finally {
            try { scriptFile.delete() } catch (_: Throwable) {}
            try { launcherFile.delete() } catch (_: Throwable) {}
            try { resultFile.delete() } catch (_: Throwable) {}
        }
    }

    // ---------------------------------------------------------------------
    // Windows：当前已是管理员 → 直接 PowerShell 抓包；否则 UAC 提权子进程 + 临时文件
    // ---------------------------------------------------------------------

    /**
     * Windows SIO_RCVALL 抓包循环：必须绑定到具体本地 IPv4 地址（不能绑 0.0.0.0，否则报“参数无效”），
     * 所以枚举本机所有已启用的非回环 IPv4 网卡，每个网卡开一个原始 IP 套接字，轮询抓取 ICMP Echo Request。
     */
    private fun windowsRcvAllBody(whileCondition: String, emitStatement: String): String {
        val tpl = """
            §ips = @()
            foreach(§ni in [System.Net.NetworkInformation.NetworkInterface]::GetAllNetworkInterfaces()){
              if(§ni.OperationalStatus -ne [System.Net.NetworkInformation.OperationalStatus]::Up){ continue }
              if(§ni.NetworkInterfaceType -eq [System.Net.NetworkInformation.NetworkInterfaceType]::Loopback){ continue }
              foreach(§ua in §ni.GetIPProperties().UnicastAddresses){
                if(§ua.Address.AddressFamily -eq [System.Net.Sockets.AddressFamily]::InterNetwork){
                  §ip = §ua.Address.ToString()
                  if(§ips -notcontains §ip){ §ips += §ip }
                }
              }
            }
            §socks = @()
            §errs = @()
            foreach(§ip in §ips){
              try {
                §s = New-Object System.Net.Sockets.Socket([System.Net.Sockets.AddressFamily]::InterNetwork,[System.Net.Sockets.SocketType]::Raw,[System.Net.Sockets.ProtocolType]::IP)
                §s.Bind((New-Object System.Net.IPEndPoint([System.Net.IPAddress]::Parse(§ip),0)))
                §s.IOControl([System.Net.Sockets.IOControlCode]::ReceiveAll,[byte[]](1,0,0,0),§null)
                §s.Blocking = §false
                §socks += [pscustomobject]@{ Sock = §s; Buf = (New-Object byte[] 65535) }
              } catch { §errs += (§ip + ': ' + §_.Exception.Message) }
            }
            if(§socks.Count -eq 0){ throw ('没有可抓包的 IPv4 网卡：' + (§errs -join '; ')) }
            __WHILE__ {
              foreach(§x in §socks){
                try {
                  if(§x.Sock.Poll(60000,[System.Net.Sockets.SelectMode]::SelectRead)){
                    §buf = §x.Buf
                    §n = §x.Sock.Receive(§buf)
                    if(§n -ge 28 -and (([int]§buf[0] -shr 4) -eq 4) -and (§buf[9] -eq 1)){
                      §ihl = (([int]§buf[0] -band 0x0f)*4)
                      if(§n -ge (§ihl+8) -and §buf[§ihl] -eq 8){
                        §src = [System.Net.IPAddress]::new([byte[]]§buf[12..15]).ToString()
                        §dst = [System.Net.IPAddress]::new([byte[]]§buf[16..19]).ToString()
                        §sq = (([int]§buf[§ihl+6] -shl 8) -bor [int]§buf[§ihl+7])
                        §id = (([int]§buf[§ihl+4] -shl 8) -bor [int]§buf[§ihl+5])
                        §sz = §n-§ihl
                        if(§ips -contains §dst){
                          __EMIT__
                        }
                      }
                    }
                  }
                } catch [System.Net.Sockets.SocketException] {
                  if(§_.Exception.SocketErrorCode -ne [System.Net.Sockets.SocketError]::WouldBlock){ throw }
                }
              }
            }
        """.trimIndent()
        return tpl.replace("§", "$").replace("__WHILE__", whileCondition).replace("__EMIT__", emitStatement)
    }

    private fun startWindowsRawMonitor() {
        // 注意：Windows 上 ProtocolType.Icmp 原始套接字的被动 ReceiveFrom 经常收不到入站 ping；
        // 这里改为管理员权限下 ProtocolType.IP + SIO_RCVALL 抓完整 IPv4 包，再筛选 ICMP Echo Request。
        val body = windowsRcvAllBody(
            "while(\$true)",
            "Write-Output (\"LPPING`t{0}`t{1}`t{2}`t{3}`t{4}\" -f \$src,\$dst,\$sz,\$sq,\$id); [Console]::Out.Flush()"
        )
        val script = """
            §ErrorActionPreference='Stop'
            [Console]::OutputEncoding=[System.Text.Encoding]::UTF8
            __BODY__
        """.trimIndent().replace("§", "$").replace("__BODY__", body)
        val cmd = listOf("powershell", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-ExecutionPolicy", "Bypass", "-Command", script)
        try {
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            val p = pb.start()
            stopRequested = false
            monitorProc = p
            monitorRunning = true
            monitorMode = "windows-rcvall"
            monitorMessage = "正在监听入站 ICMP（Windows 抓包模式，管理员权限）。有人 ping 本机时会自动出现在下方列表。"
            startReader(p, "windows")
        } catch (e: Throwable) {
            setUnavailable("无法启动入站 ping 监听（Windows PowerShell 不可用）：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun psQuote(text: String): String = "'" + text.replace("'", "''") + "'"

    private fun startWindowsElevatedMonitor() {
        try {
            val dir = File(System.getProperty("java.io.tmpdir") ?: ".", "lanpage-ping-monitor").apply { mkdirs() }
            val tag = "t" + System.nanoTime()
            val scriptFile = File(dir, "listen-$tag.ps1")
            val launcherFile = File(dir, "launch-$tag.ps1")
            val outFile = File(dir, "ping-$tag.out")
            val stopF = File(dir, "ping-$tag.stop")
            val captureBody = windowsRcvAllBody(
                "while(-not (Test-Path \$stop))",
                "\$sw.WriteLine((\"LPPING`t{0}`t{1}`t{2}`t{3}`t{4}\" -f \$src,\$dst,\$sz,\$sq,\$id))"
            )
            val script = """
                §ErrorActionPreference='Stop'
                [Console]::OutputEncoding=[System.Text.Encoding]::UTF8
                §out = __OUT__
                §stop = __STOP__
                §fs = [System.IO.File]::Open(§out, [System.IO.FileMode]::Create, [System.IO.FileAccess]::Write, [System.IO.FileShare]::ReadWrite)
                §sw = New-Object System.IO.StreamWriter(§fs, (New-Object System.Text.UTF8Encoding(§false)))
                §sw.AutoFlush = §true
                try {
            __BODY__
                } catch {
                  §sw.WriteLine("LPERR`t" + §_.Exception.Message)
                } finally {
                  §sw.Close(); §fs.Close()
                }
            """.trimIndent().replace("§", "$").replace("__OUT__", psQuote(outFile.absolutePath)).replace("__STOP__", psQuote(stopF.absolutePath)).replace("__BODY__", captureBody)
            scriptFile.writeText("\uFEFF" + script, Charsets.UTF_8)
            val argLine = "-NoProfile -NonInteractive -ExecutionPolicy Bypass -File \"" + scriptFile.absolutePath + "\""
            val launcher = """
                §ErrorActionPreference='Stop'
                try {
                  Start-Process -FilePath 'powershell.exe' -Verb RunAs -WindowStyle Hidden -ArgumentList __ARG__
                  Write-Output 'LPOK'
                } catch {
                  Write-Output ('LPERR:' + §_.Exception.Message)
                  exit 1
                }
            """.trimIndent().replace("§", "$").replace("__ARG__", psQuote(argLine))
            launcherFile.writeText("\uFEFF" + launcher, Charsets.UTF_8)
            try { outFile.delete() } catch (_: Throwable) {}
            try { stopF.delete() } catch (_: Throwable) {}
            stopFile = stopF
            stopRequested = false
            elevationInProgress = true
            monitorRunning = false
            monitorMode = "elevating"
            monitorMessage = "已弹出管理员授权（UAC）提示，请点击「是」允许监听入站 ICMP；授权后会自动开始监听（无需重启程序）。"
            Thread({
                var output = ""
                try {
                    val pb = ProcessBuilder("powershell", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", launcherFile.absolutePath).redirectErrorStream(true)
                    val p = pb.start()
                    output = p.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                    p.waitFor(45, TimeUnit.SECONDS)
                } catch (e: Throwable) {
                    output = "LPERR:" + (e.message ?: e.javaClass.simpleName)
                }
                synchronized(this) {
                    elevationInProgress = false
                    if (stopRequested) return@synchronized
                    if (output.contains("LPOK")) {
                        monitorRunning = true
                        monitorMode = "windows-rcvall-elevated"
                        monitorMessage = "正在监听入站 ICMP（管理员权限 Windows 抓包模式）。有人 ping 本机时会自动出现在下方列表。"
                        startTail(outFile, stopF)
                    } else {
                        val err = output.lines().firstOrNull { it.contains("LPERR") || it.contains("取消") || it.contains("cancel", true) }?.trim() ?: output.trim().take(160)
                        setUnavailable("未能获得管理员权限：${err.ifEmpty { "UAC 被取消或 PowerShell 无法启动" }}（可再次点击「以管理员权限启用监听」）")
                    }
                }
            }, "lanpage-ping-elevate").apply { isDaemon = true; start() }
        } catch (e: Throwable) {
            elevationInProgress = false
            setUnavailable("无法发起管理员授权监听：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 读取管理员 PowerShell 写入的临时文件；每 0.12 秒检查一次新增内容。 */
    private fun startTail(outFile: File, stopF: File) {
        stopRequested = false
        val t = Thread({
            var br: BufferedReader? = null
            try {
                var waited = 0
                while (!outFile.exists() && waited < 200 && !stopRequested) {
                    Thread.sleep(100); waited++
                }
                if (!outFile.exists()) {
                    synchronized(this) {
                        if (!stopRequested) setUnavailable("管理员监听已启动但未产生输出文件（可能被系统策略拦截）")
                    }
                    return@Thread
                }
                br = BufferedReader(InputStreamReader(FileInputStream(outFile), Charsets.UTF_8))
                while (!stopRequested) {
                    val line = br.readLine()
                    if (line == null) {
                        if (stopF.exists()) break
                        Thread.sleep(120)
                        continue
                    }
                    if (line.isBlank()) continue
                    if (line.startsWith("LPERR\t")) {
                        synchronized(this) {
                            setUnavailable("管理员监听出错：" + line.removePrefix("LPERR\t").take(160))
                        }
                        break
                    }
                    val parsed = parseMonitorLine(line) ?: continue
                    addInbound(parsed.src, parsed.dst, parsed.size, parsed.seq, parsed.id)
                }
            } catch (_: Throwable) {
            } finally {
                try { br?.close() } catch (_: Throwable) {}
                synchronized(this) {
                    if (tailThread === Thread.currentThread()) {
                        tailThread = null
                        if (!stopRequested && monitorMode == "windows-rcvall-elevated") {
                            setUnavailable("管理员监听进程已结束。可点击「以管理员权限启用监听」重新开启。")
                        }
                    }
                }
            }
        }, "lanpage-ping-tail").apply { isDaemon = true; start() }
        tailThread = t
    }

    private fun isWindowsAdmin(): Boolean {
        return try {
            val pb = ProcessBuilder("powershell", "-NoProfile", "-NonInteractive", "-Command",
                "([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)")
                .redirectErrorStream(true)
            val p = pb.start()
            val out = p.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            p.waitFor(3, TimeUnit.SECONDS)
            out.contains("True", true)
        } catch (_: Throwable) {
            false
        }
    }

    // ---------------------------------------------------------------------
    // Linux / macOS：tcpdump 直接监听或 pkexec 提权
    // ---------------------------------------------------------------------

    private fun unixNoTcpdumpMessage(): String {
        return "未找到 tcpdump，无法监听别人 ping 本机。请先安装 tcpdump（例如 sudo apt install tcpdump 或 sudo dnf install tcpdump），" +
            "然后以 root / sudo 运行本程序，或在桌面环境点击「以管理员权限启用监听」授权。Windows 版以管理员运行即可。"
    }

    private fun findExecutable(name: String): String? {
        val direct = listOf("/usr/sbin/$name", "/sbin/$name", "/usr/bin/$name", "/usr/local/sbin/$name", "/usr/local/bin/$name", "/bin/$name")
        for (p in direct) if (File(p).canExecute()) return p
        val path = System.getenv("PATH") ?: ""
        for (dir in path.split(File.pathSeparator)) {
            val f = File(dir, name)
            if (f.canExecute()) return f.absolutePath
        }
        return null
    }

    private fun findTcpdump(): String? = findExecutable("tcpdump")

    private fun isRoot(): Boolean {
        val u = System.getProperty("user.name", "")
        return u == "root" || u == "0"
    }

    private fun startTcpdumpMonitor() {
        val bin = findTcpdump()
        if (bin == null) {
            setUnavailable(unixNoTcpdumpMessage())
            return
        }
        try {
            val pb = ProcessBuilder(bin, "-i", "any", "-n", "-l", "icmp and icmp[icmptype] == 8").redirectErrorStream(true)
            val p = pb.start()
            stopRequested = false
            monitorProc = p
            monitorRunning = true
            monitorMode = "tcpdump"
            monitorMessage = "正在监听入站 ICMP（tcpdump -i any）。有人 ping 本机时会自动出现在下方列表。"
            startReader(p, "unix")
        } catch (e: Throwable) {
            monitorRunning = false
            monitorMode = "unavailable"
            monitorMessage = "无法启动 tcpdump 入站监听：${e.message ?: e.javaClass.simpleName}"
        }
    }

    private fun startPkexecTcpdumpMonitor(pkexec: String, tcpdump: String) {
        try {
            val pb = ProcessBuilder(pkexec, tcpdump, "-i", "any", "-n", "-l", "icmp and icmp[icmptype] == 8").redirectErrorStream(true)
            val p = pb.start()
            stopRequested = false
            monitorProc = p
            monitorRunning = true
            monitorMode = "tcpdump-elevated"
            monitorMessage = "正在请求管理员授权运行 tcpdump（如系统弹出密码/授权框请确认）。授权后有人 ping 本机时会自动出现在下方列表。"
            startReader(p, "unix-pkexec")
        } catch (e: Throwable) {
            monitorRunning = false
            monitorMode = "unavailable"
            monitorMessage = "无法通过 pkexec 启动 tcpdump 入站监听：${e.message ?: e.javaClass.simpleName}"
        }
    }

    private fun startReader(p: Process, platform: String) {
        Thread({
            var lastLine = ""
            try {
                BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8)).use { br ->
                    while (true) {
                        val line = br.readLine() ?: break
                        if (line.isNotBlank()) {
                            lastLine = line
                            val parsed = parseMonitorLine(line) ?: continue
                            addInbound(parsed.src, parsed.dst, parsed.size, parsed.seq, parsed.id)
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                val stillCurrent = synchronized(this) { monitorProc === p }
                if (stillCurrent) {
                    monitorProc = null
                    if (!stopRequested) {
                        monitorRunning = false
                        monitorMode = "unavailable"
                        val hint = when {
                            lastLine.contains("permission", true) || lastLine.contains("Operation not permitted", true) || lastLine.contains("Permission denied", true) ->
                                "需要 root 或 CAP_NET_RAW 权限：请用 sudo ./lanpage serve，或在桌面点击「以管理员权限启用监听」授权"
                            lastLine.contains("not found", true) || lastLine.contains("No such file", true) -> "未找到 tcpdump，请先安装（sudo apt install tcpdump）"
                            lastLine.contains("polkit", true) || lastLine.contains("dismissed", true) || lastLine.contains("Not authorized", true) || lastLine.contains("取消", true) || lastLine.contains("Request dismissed", true) ->
                                "管理员授权被取消或未获授权（可再次点击「以管理员权限启用监听」）"
                            platform == "windows" && (lastLine.contains("Access", true) || lastLine.contains("拒绝", true) || lastLine.contains("Administrator", true) || lastLine.contains("管理员", true)) ->
                                "需要以管理员身份运行 LanPage 才能监听别人 ping 本机"
                            lastLine.isNotBlank() -> lastLine.take(160)
                            else -> "监听进程已退出"
                        }
                        monitorMessage = "入站 ping 监听不可用：$hint"
                    }
                }
            }
        }, "lanpage-ping-inbound").apply { isDaemon = true; start() }
    }

    private fun canElevateNow(): Boolean {
        synchronized(this) {
            if (monitorRunning || elevationInProgress) return false
            val os = osName()
            if (os.contains("win")) return true
            if (isRoot()) return false
            if (findTcpdump() == null) return false
            return findExecutable("pkexec") != null
        }
    }

    private fun osName(): String = System.getProperty("os.name", "").lowercase(Locale.ROOT)

    companion object {
        private val TCPDUMP_RE = Regex("IP6?\\s+(\\S+)\\s+>\\s+(\\S+):\\s+ICMP6?,?\\s+echo request.*?(?:id\\s+(\\d+).*?)?seq\\s+(\\d+).*?length\\s+(\\d+)")

        /**
         * 解析 tcpdump 或 Windows 原始套接字监听输出的一行；无法识别返回 null。
         * tcpdump 示例：`12:00:01.123456 IP 192.168.1.5.54321 > 192.168.1.10: ICMP echo request, id 1, seq 3, length 64`
         * Windows 行：`LPPING\t192.168.1.5\t192.168.1.10\t32\t1\t12345`（最后一项 id 可缺省）
         */
        fun parseMonitorLine(line: String): InboundPing? {
            val t = line.trim()
            if (t.startsWith("LPPING\t")) {
                val parts = t.split('\t')
                if (parts.size >= 5) {
                    val src = parts[1].trim()
                    val dst = parts[2].trim()
                    val size = parts[3].trim().toIntOrNull() ?: return null
                    val sq = parts[4].trim().toIntOrNull() ?: 0
                    val id = parts.getOrNull(5)?.trim()?.toIntOrNull() ?: 0
                    return InboundPing(src, dst, size, sq, id)
                }
            }
            val m = TCPDUMP_RE.find(t) ?: return null
            val src = stripPort(m.groupValues[1])
            val dst = stripPort(m.groupValues[2])
            val id = m.groupValues[3].toIntOrNull() ?: 0
            val sq = m.groupValues[4].toIntOrNull() ?: 0
            val size = m.groupValues[5].toIntOrNull() ?: 0
            return InboundPing(src, dst, size, sq, id)
        }

        /** tcpdump 的 IPv4 地址可能带 .port 后缀（如 192.168.1.5.54321），去掉端口；IPv6 保留。 */
        internal fun stripPort(addr: String): String {
            val a = addr.trim()
            if (a.contains(':')) return a
            val idx = a.lastIndexOf('.')
            if (idx <= 0) return a
            val port = a.substring(idx + 1)
            if (port.isNotEmpty() && port.all { it.isDigit() } && a.substring(0, idx).count { it == '.' } == 3) return a.substring(0, idx)
            return a
        }

        private fun fmtSec(ms: Long): String {
            if (ms < 1000) return "${ms}ms"
            return String.format(Locale.ROOT, "%.1f 秒", ms / 1000.0)
        }

        private fun fmtMs(v: Double?): String {
            if (v == null) return "—"
            return if (v >= 100) String.format(Locale.ROOT, "%.0f", v) else String.format(Locale.ROOT, "%.2f", v)
        }

        private fun fmtPct(v: Double): String {
            return if (v == v.toLong().toDouble()) "${v.toLong()}%" else String.format(Locale.ROOT, "%.1f%%", v)
        }
    }
}
