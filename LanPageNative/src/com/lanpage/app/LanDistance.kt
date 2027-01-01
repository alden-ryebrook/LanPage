package com.lanpage.app

import java.util.Locale
import kotlin.math.max

data class DistanceResult(
    val target: String,
    val lan: Boolean,
    val method: String,
    val sent: Int,
    val received: Int,
    val lossPct: Double,
    val minMs: Double?,
    val avgMs: Double?,
    val maxMs: Double?,
    val jitterMs: Double?,
    val ttl: Int?,
    val medium: String,
    val mediumLabel: String,
    val signalSpeedMps: Double,
    val baselineMs: Double,
    val oneWayMs: Double?,
    val distanceMeters: Double?,
    val errorMeters: Double?,
    val resolutionMeters: Double?,
    val maxTheoreticalMeters: Double?,
    val resolvable: Boolean,
    val confidence: String,
    val formula: String,
    val explanation: String,
    val raw: String
)

/**
 * 3.2.0 局域网测距（RTT 传播延迟物理模型）。
 *
 * 物理公式：
 *   单程传播时间 t = (RTT最小 − 固定开销基线) ÷ 2
 *   距离 d = 信号传播速度 v × t
 *   网线/光纤中电磁波速度约 2.0×10^8 m/s，空气中（Wi-Fi）约 2.9979×10^8 m/s。
 *
 * 重要限制（页面与结果会明确标出，不伪造精确度）：
 *   普通 ping 的 RTT 主要是系统协议栈、网卡、Wi-Fi 排队与重传耗时（约 0.1–几 ms），
 *   而 10 米网线的真实传播时间只有约 0.00005 ms。因此只靠软件 RTT 无法得到「米级准确距离」；
 *   本工具给出的是物理公式的理论估算、误差（由抖动折算）与「无论无何不可能超过」的理论上限，
 *   并明确提示「无法分辨」或「仅数量级参考」。真正的米级定位需要 Wi-Fi RTT(802.11mc)、UWB
 *   或双端 AR 协作，单端摄像头/VR 无法知道另一台设备的位置。
 */
object LanDistance {
    const val SPEED_WIFI = 299_792_458.0
    const val SPEED_COPPER = 200_000_000.0
    const val SPEED_FIBER = 200_000_000.0

    fun isLanIp(ip: String): Boolean {
        val s = ip.trim().removePrefix("::ffff:").trim('[', ']').lowercase(Locale.ROOT)
        if (s.contains(':')) {
            return s == "::1" || s.startsWith("fe80:") || s.startsWith("fc") || s.startsWith("fd")
        }
        val parts = s.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        if (parts.any { (it.toIntOrNull() ?: 999) !in 0..255 }) return false
        if (a == 127) return true
        if (a == 10) return true
        if (a == 192 && b == 168) return true
        if (a == 172 && b in 16..31) return true
        if (a == 169 && b == 254) return true
        return false
    }

    fun isLoopbackTarget(ip: String): Boolean {
        val s = ip.trim().removePrefix("::ffff:").trim('[', ']').lowercase(Locale.ROOT)
        return s == "::1" || s == "127.0.0.1" || s.startsWith("127.")
    }

    fun mediumInfo(medium: String): Pair<String, Double> {
        return when (medium.trim().lowercase(Locale.ROOT)) {
            "copper", "ethernet", "cable" -> Pair("网线 / 双绞线（约 0.67c）", SPEED_COPPER)
            "fiber" -> Pair("光纤（约 0.67c）", SPEED_FIBER)
            else -> Pair("Wi-Fi / 空气（约 1.0c）", SPEED_WIFI)
        }
    }

    fun validateBaseline(baselineMs: Double): String? {
        if (baselineMs.isNaN() || baselineMs < 0.0 || baselineMs > 1000.0) return "固定开销基线需在 0–1000 ms 之间（通常 0 或本机回环 RTT）"
        return null
    }

    fun measure(target: String, medium: String = "wifi", baselineMs: Double = 0.0, count: Int = 6): DistanceResult {
        val ping = PingTool.run(target, count.coerceIn(2, 10), 700)
        return compute(target, ping, medium, baselineMs)
    }

    /** 纯函数：把 ping 结果代入物理公式；便于单元测试。 */
    fun compute(target: String, ping: PingResult, medium: String, baselineMs: Double): DistanceResult {
        val (label, v) = mediumInfo(medium)
        val cleanBase = if (baselineMs.isNaN()) 0.0 else baselineMs.coerceIn(0.0, 1000.0)
        val min = ping.minMs
        val jitter = ping.jitterMs ?: 0.0
        val lan = isLanIp(target)
        if (isLoopbackTarget(target)) {
            return DistanceResult(
                target, lan, ping.method, ping.sent, ping.received, ping.lossPct, ping.minMs, ping.avgMs, ping.maxMs, ping.jitterMs, ping.ttl,
                medium, label, v, cleanBase, null, 0.0, 0.0, 0.0, null, false, "本机（回环地址，0 米）",
                "目标就是本机回环地址，距离 = 0 米（同一台设备内部，不经过任何网线或无线链路）。",
                "127.0.0.1 / ::1 是本机回环地址，数据不离开当前设备，因此距离为 0 米；请填写同一局域网内另一台设备的 IP 来测距。" +
                    (if (ping.received > 0) "本次回环 RTT 最小 ${fmt(min ?: 0.0, 3)} ms，可作为「固定开销基线」参考。" else "本次回环 ping 没有回复。"),
                ping.raw
            )
        }
        if (ping.received <= 0 || min == null) {
            return DistanceResult(
                target, lan, ping.method, ping.sent, ping.received, ping.lossPct, ping.minMs, ping.avgMs, ping.maxMs, ping.jitterMs, ping.ttl,
                medium, label, v, cleanBase, null, null, null, null, null, false, "无数据",
                "单程传播时间与距离无法计算：没有收到目标回复。",
                "目标 ${target} 没有响应 ping（${ping.error ?: "可能禁 ping、离线或不在同一局域网"}）。可改用管理员 ping 测试确认它是否在线；距离估算仅在收到 ICMP 回复时才有数据。",
                ping.raw
            )
        }
        val delta = min - cleanBase
        val oneWay = max(0.0, delta / 2.0)
        val distance = if (delta > 0.0) v * oneWay / 1000.0 else 0.0
        val resolution = v * jitter / 2000.0
        val maxTheoretical = v * min / 2000.0
        val margin = max(0.02, jitter)
        val resolvable = delta > margin && distance > 0.0
        val confidence = when {
            !resolvable -> "无法分辨（抖动 ≥ 传播延迟）"
            delta < jitter * 4.0 -> "低（仅数量级参考，非精确距离）"
            else -> "中（仅数量级参考，非精确距离；仍受系统与 Wi-Fi 排队影响）"
        }
        val oneWayText = fmt(oneWay, 5)
        val distText = fmtMeters(distance)
        val errText = fmtMeters(resolution)
        val maxText = fmtMeters(maxTheoretical)
        val formula = "单程传播时间 = (RTT最小 − 基线) ÷ 2 = (${fmt(min, 3)} − ${fmt(cleanBase, 3)}) ÷ 2 = $oneWayText ms；" +
            "距离 = 信号速度 × 单程传播时间 = ${fmtSpeed(v)} × ${oneWayText} ms = $distText"
        val explanation = if (!resolvable) {
            "无法分辨真实距离：RTT 最小 ${fmt(min, 3)} ms、抖动 ${fmt(jitter, 3)} ms、基线 ${fmt(cleanBase, 3)} ms，" +
                "传播延迟（${fmt(delta, 3)} ms）不大于测量抖动（${fmt(jitter, 3)} ms）。" +
                "本次抖动折算距离误差约 ±$errText，按光速上限「即使零处理开销距离也 ≤ $maxText」。" +
                "也就是说，同一局域网里几米到数百米甚至更远的设备都可能给出这个 RTT；想要米级准确距离，需要 Wi-Fi RTT(802.11mc)、UWB 或双端 AR 协作，单靠 ping RTT 做不到。"
        } else {
            "按公式估算约 $distText，但由抖动折算的误差约 ±$errText；RTT 还包含网卡/协议栈/Wi-Fi 排队开销，" +
                "因此只能作为数量级参考，不能当作精确距离（光速上限：全部 RTT 都算传播时距离 ≤ $maxText）。" +
                "若要提高可信度，请把「固定开销基线」设为你用已知距离设备校准出的 RTT，并保持局域网空闲。"
        }
        return DistanceResult(
            target, lan, ping.method, ping.sent, ping.received, ping.lossPct,
            ping.minMs, ping.avgMs, ping.maxMs, ping.jitterMs, ping.ttl,
            medium, label, v, cleanBase, oneWay, distance, resolution, resolution, maxTheoretical,
            resolvable, confidence, formula, explanation, ping.raw
        )
    }

    private fun fmt(v: Double, digits: Int): String = String.format(Locale.ROOT, "%.${digits}f", v).trimEnd('0').trimEnd('.').ifEmpty { "0" }

    private fun fmtSpeed(v: Double): String = String.format(Locale.ROOT, "%.0f m/s", v)

    private fun fmtMeters(m: Double): String {
        if (m.isNaN() || m.isInfinite()) return "—"
        if (m >= 1000.0) return String.format(Locale.ROOT, "%.2f 公里（%.0f 米）", m / 1000.0, m)
        if (m >= 10.0) return String.format(Locale.ROOT, "%.1f 米", m)
        return String.format(Locale.ROOT, "%.2f 米", m)
    }
}