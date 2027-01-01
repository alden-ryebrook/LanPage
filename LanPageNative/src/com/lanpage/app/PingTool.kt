package com.lanpage.app

import java.io.ByteArrayOutputStream
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

data class PingResult(
    val target: String,
    val count: Int,
    val sent: Int,
    val received: Int,
    val lossPct: Double,
    val minMs: Double?,
    val avgMs: Double?,
    val maxMs: Double?,
    val jitterMs: Double?,
    val ttl: Int?,
    val ok: Boolean,
    val method: String,
    val raw: String,
    val durationMs: Long,
    val error: String? = null
)

/**
 * 3.2.0 内置 Ping 工具：调用系统 ping 命令并解析输出（中/英文 Windows 与 Linux/macOS 均支持）。
 * 返回完整原始输出文本，后台「Ping 测试与 Ping 日志」可直接展示「ping 完之后显示的这些文本」。
 */
object PingTool {
    private val LINUX_SUMMARY = Regex("(?i)(?:rtt|round-trip)[^=]*=\\s*([0-9.]+)/([0-9.]+)/([0-9.]+)/([0-9.]+)\\s*ms")
    private val WIN_CN_SUMMARY = Regex("最短\\s*=\\s*([0-9]+)ms\\s*[，,]\\s*最长\\s*=\\s*([0-9]+)ms\\s*[，,]\\s*平均\\s*=\\s*([0-9]+)ms")
    private val WIN_EN_SUMMARY = Regex("(?i)Minimum\\s*=\\s*([0-9]+)ms\\s*,\\s*Maximum\\s*=\\s*([0-9]+)ms\\s*,\\s*Average\\s*=\\s*([0-9]+)ms")
    private val TIME_RE = Regex("(?i)(?:time|时间)\\s*([=<])\\s*([0-9]+(?:\\.[0-9]+)?)\\s*ms")
    private val TTL_RE = Regex("(?i)(?:ttl|TTL)\\s*[=:]\\s*([0-9]{1,3})")
    private val LOSS_RE = Regex("(?i)([0-9]+(?:\\.[0-9]+)?)%\\s*(?:packet\\s+)?loss")
    private val LOSS_CN_RE = Regex("丢失\\s*=\\s*[0-9]+\\s*\\(\\s*([0-9.]+)%\\s*丢失")
    private val SAFE_TARGET = Regex("^[0-9A-Za-z._:\\-\\u4e00-\\u9fa5]{1,253}$")

    fun isSafeTarget(target: String): Boolean {
        val t = target.trim()
        if (t.isEmpty() || t.startsWith("-") || t.length > 253) return false
        if (t.contains("://") || t.contains("/") || t.contains("\\") || t.contains(" ") || t.contains(";") || t.contains("&") || t.contains("|")) return false
        return SAFE_TARGET.matches(t)
    }

    fun decodeOutput(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val raw = String(bytes, StandardCharsets.UTF_8)
        if (!raw.contains('\uFFFD')) return raw.replace("\r\n", "\n").replace('\r', '\n')
        return try {
            String(bytes, java.nio.charset.Charset.forName("GBK")).replace("\r\n", "\n").replace('\r', '\n')
        } catch (_: Throwable) {
            raw.replace("\r\n", "\n").replace('\r', '\n')
        }
    }

    fun buildCommand(target: String, count: Int, timeoutMs: Int, osName: String = System.getProperty("os.name", "")): List<String> {
        val os = osName.lowercase(Locale.ROOT)
        val c = count.coerceIn(1, 10)
        val wait = timeoutMs.coerceIn(200, 5000)
        return when {
            os.contains("win") -> listOf("ping", "-n", c.toString(), "-w", wait.toString(), target)
            os.contains("mac") || os.contains("darwin") -> listOf("ping", "-c", c.toString(), "-W", wait.toString(), target)
            else -> listOf("ping", "-c", c.toString(), "-W", ((wait + 999) / 1000).coerceAtLeast(1).toString(), target)
        }
    }

    fun run(target: String, count: Int = 4, timeoutMs: Int = 800): PingResult {
        val t = target.trim()
        val c = count.coerceIn(1, 10)
        val w = timeoutMs.coerceIn(200, 5000)
        if (!isSafeTarget(t)) {
            return PingResult(t, c, 0, 0, 100.0, null, null, null, null, null, false, "ping",
                "目标不合法：请输入 IP 地址或域名（例如 192.168.1.1）", 0, "目标不合法")
        }
        val start = System.currentTimeMillis()
        val cmd = buildCommand(t, c, w)
        var proc: Process? = null
        try {
            proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val buf = ByteArrayOutputStream()
            val gobbler = Thread {
                try {
                    proc!!.inputStream.use { input -> input.copyTo(buf) }
                } catch (_: Throwable) {
                }
            }.apply { isDaemon = true; name = "lanpage-ping-out"; start() }
            val finished = proc.waitFor(c.toLong() * w / 1000L + 6L, TimeUnit.SECONDS)
            if (!finished) {
                try { proc.destroyForcibly() } catch (_: Throwable) {}
                try { proc.waitFor(1, TimeUnit.SECONDS) } catch (_: Throwable) {}
            }
            try { gobbler.join(800) } catch (_: Throwable) {}
            val raw = decodeOutput(buf.toByteArray()).trim()
            val dur = System.currentTimeMillis() - start
            val parsed = parse(t, c, raw)
            return if (!finished) parsed.copy(ok = false, error = if (parsed.error != null) parsed.error else "ping 超时未完成", durationMs = dur, raw = raw.ifEmpty { "ping 超时未完成" })
            else parsed.copy(durationMs = dur, raw = raw.ifEmpty { "ping 没有返回任何文本（命令可能不存在或被执行策略拦截）" }, error = parsed.error ?: if (raw.isEmpty()) "没有 ping 输出" else null)
        } catch (e: Throwable) {
            val dur = System.currentTimeMillis() - start
            val msg = "无法执行系统 ping 命令：${e.message ?: e.javaClass.simpleName}"
            try { proc?.destroyForcibly() } catch (_: Throwable) {}
            return PingResult(t, c, 0, 0, 100.0, null, null, null, null, null, false, "ping", msg, dur, msg)
        }
    }

    /** 解析系统 ping 输出（中/英文 Windows、Linux、macOS）。 */
    fun parse(target: String, count: Int, raw: String): PingResult {
        val lines = raw.split('\n')
        val samples = ArrayList<Double>()
        var ttl: Int? = null
        val replyLines = lines.filter {
            val l = it.lowercase(Locale.ROOT)
            (it.contains("回复") || l.contains("reply") || l.contains("bytes from")) && !it.contains("统计") && !l.contains("statistics")
        }
        for (line in replyLines) {
            val m = TIME_RE.find(line) ?: continue
            val sym = m.groupValues[1]
            val num = m.groupValues[2].toDoubleOrNull() ?: continue
            samples.add(if (sym == "<" || sym == "=" && num == 0.0) 0.5 else num)
            if (ttl == null) {
                val tm = TTL_RE.find(line)
                if (tm != null) ttl = tm.groupValues[1].toIntOrNull()
            }
        }
        if (ttl == null && replyLines.isNotEmpty()) {
            val tm = TTL_RE.find(replyLines[0])
            if (tm != null) ttl = tm.groupValues[1].toIntOrNull()
        }
        var min: Double? = null
        var avg: Double? = null
        var max: Double? = null
        var mdev: Double? = null
        val lm = LINUX_SUMMARY.find(raw)
        if (lm != null) {
            min = lm.groupValues[1].toDoubleOrNull()
            avg = lm.groupValues[2].toDoubleOrNull()
            max = lm.groupValues[3].toDoubleOrNull()
            mdev = lm.groupValues[4].toDoubleOrNull()
        } else {
            val wm = WIN_CN_SUMMARY.find(raw) ?: WIN_EN_SUMMARY.find(raw)
            if (wm != null) {
                min = wm.groupValues[1].toDoubleOrNull()
                max = wm.groupValues[2].toDoubleOrNull()
                avg = wm.groupValues[3].toDoubleOrNull()
            }
        }
        if (min == null && samples.isNotEmpty()) min = samples.minOrNull()
        if (max == null && samples.isNotEmpty()) max = samples.maxOrNull()
        if (avg == null && samples.isNotEmpty()) avg = samples.sum() / samples.size
        val jitter: Double? = when {
            mdev != null && mdev > 0.0 -> mdev
            samples.size >= 2 && avg != null -> {
                var sum = 0.0
                for (s in samples) sum += (s - avg) * (s - avg)
                sqrt(sum / samples.size)
            }
            else -> 0.0
        }
        val sent = count.coerceAtLeast(1)
        val received = if (replyLines.isNotEmpty() && samples.isNotEmpty()) replyLines.size.coerceAtMost(sent) else if (raw.contains("0 received", true) || raw.contains("已接收 = 0")) 0 else {
            // Some localized outputs may not contain reply lines but have summary avg.
            if (avg != null) sent else 0
        }
        var lossPct = if (sent > 0) ((sent - received).coerceAtLeast(0) * 100.0 / sent) else 100.0
        val lossMatch = LOSS_RE.find(raw) ?: LOSS_CN_RE.find(raw)
        if (lossMatch != null) lossMatch.groupValues[1].toDoubleOrNull()?.let { lossPct = it }
        val ok = received > 0 && avg != null
        val err = when {
            ok -> null
            raw.isBlank() -> "没有 ping 输出"
            raw.contains("无法访问目标主机", true) || raw.contains("Destination host unreachable", true) || raw.contains("不可达") -> "目标不可达"
            raw.contains("请求超时", true) || raw.contains("Request timed out", true) || raw.contains("100% packet loss", true) || raw.contains("100% 丢失") -> "请求超时（目标可能禁 ping 或不在线）"
            raw.contains("could not find host", true) || raw.contains("找不到主机", true) || raw.contains("Name or service not known", true) || raw.contains("unknown host", true) -> "无法解析目标地址"
            else -> "没有收到 ping 回复（目标可能禁 ping，或被防火墙拦截）"
        }
        return PingResult(target.trim(), count, sent, received, lossPct, min, avg, max, jitter, ttl, ok, "ping", raw, 0, err)
    }
}