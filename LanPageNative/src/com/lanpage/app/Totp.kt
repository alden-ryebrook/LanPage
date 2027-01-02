package com.lanpage.app

import java.io.File
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * RFC 6238 TOTP (HMAC-SHA1, 30 s step, 6 digits) used for optional two-factor
 * login of the web admin panel (2.5.0). Pure JVM so desktop tests can run it.
 */
object Totp {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private val rng = SecureRandom()

    /** Generates a 160-bit secret in Base32 (32 chars, no padding). */
    fun generateSecret(): String {
        val bytes = ByteArray(20)
        rng.nextBytes(bytes)
        return base32Encode(bytes)
    }

    fun base32Encode(data: ByteArray): String {
        val sb = StringBuilder()
        var buffer = 0
        var bits = 0
        for (b in data) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                sb.append(ALPHABET[(buffer shr bits) and 31])
            }
        }
        if (bits > 0) sb.append(ALPHABET[(buffer shl (5 - bits)) and 31])
        return sb.toString()
    }

    fun base32Decode(text: String): ByteArray? {
        val clean = text.trim().uppercase().replace(" ", "").replace("-", "").trimEnd('=')
        if (clean.isEmpty() || clean.length > 128) return null
        val out = java.io.ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (ch in clean) {
            val idx = ALPHABET.indexOf(ch)
            if (idx < 0) return null
            buffer = (buffer shl 5) or idx
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out.write((buffer shr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }

    fun normalizeSecret(raw: String?): String? {
        val clean = raw?.trim()?.uppercase()?.replace(" ", "")?.replace("-", "").orEmpty()
        if (clean.length !in 16..64) return null
        if (base32Decode(clean) == null) return null
        return clean
    }

    fun hotp(secret: String, counter: Long, digits: Int = 6): String? {
        val key = base32Decode(secret) ?: return null
        return try {
            val mac = Mac.getInstance("HmacSHA1")
            mac.init(SecretKeySpec(key, "HmacSHA1"))
            val msg = ByteArray(8)
            var v = counter
            for (i in 7 downTo 0) {
                msg[i] = (v and 0xFF).toByte()
                v = v ushr 8
            }
            val hash = mac.doFinal(msg)
            val off = hash[hash.size - 1].toInt() and 0x0F
            val bin = ((hash[off].toInt() and 0x7F) shl 24) or
                ((hash[off + 1].toInt() and 0xFF) shl 16) or
                ((hash[off + 2].toInt() and 0xFF) shl 8) or
                (hash[off + 3].toInt() and 0xFF)
            String.format(java.util.Locale.ROOT, "%0${digits}d", bin % Math.pow(10.0, digits.toDouble()).toInt())
        } catch (_: Throwable) {
            null
        }
    }

    /** Verifies a 6-digit code, accepting the previous / current / next 30 s step. */
    fun verify(secret: String?, code: String?, nowMs: Long = System.currentTimeMillis(), window: Int = 1): Boolean =
        matchStep(secret, code, nowMs, window) >= 0L

    /**
     * Returns the 30 s step a code matched (the current step is preferred over its
     * neighbours), or -1 when the code is not valid inside the ±window.
     */
    fun matchStep(secret: String?, code: String?, nowMs: Long = System.currentTimeMillis(), window: Int = 1): Long {
        if (secret.isNullOrBlank()) return -1L
        val c = code?.trim()?.replace(" ", "").orEmpty()
        if (c.length != 6 || !c.all { it in '0'..'9' }) return -1L
        val step = nowMs / 30_000L
        for (d in 0..window) {
            for (candidate in if (d == 0) longArrayOf(step) else longArrayOf(step - d, step + d)) {
                if (candidate < 0) continue
                val expect = hotp(secret, candidate) ?: continue
                if (java.security.MessageDigest.isEqual(expect.toByteArray(), c.toByteArray())) return candidate
            }
        }
        return -1L
    }

    fun otpauthUri(secret: String, account: String, issuer: String = "LanPage"): String {
        val label = java.net.URLEncoder.encode("$issuer:$account", "UTF-8").replace("+", "%20")
        return "otpauth://totp/$label?secret=$secret&issuer=$issuer&digits=6&period=30"
    }
}

/** Persists the optional admin TOTP secret + enabled flag in filesDir/totp.conf. */
class TotpStore(private val file: File) {
    private val lock = Any()
    private var secret: String = ""
    private var enabled: Boolean = false
    private var lastUsedStep: Long = -1L

    init {
        load()
    }

    private fun load() {
        if (!file.isFile) return
        try {
            var headerOk = false
            file.forEachLine { raw ->
                val line = raw.trim()
                if (!headerOk) {
                    headerOk = true
                    return@forEachLine
                }
                if (line.isEmpty()) return@forEachLine
                val p = line.split('\t')
                when (p.getOrNull(0)) {
                    "secret" -> secret = Totp.normalizeSecret(p.getOrNull(1)) ?: ""
                    "enabled" -> enabled = p.getOrNull(1) == "1"
                    "step" -> lastUsedStep = p.getOrNull(1)?.toLongOrNull() ?: -1L
                }
            }
        } catch (_: Throwable) {
        }
        if (secret.isEmpty()) enabled = false
    }

    private fun saveLocked() {
        try {
            val parent = file.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val sb = StringBuilder("LANPAGE_TOTP_V1\n")
            if (secret.isNotEmpty()) sb.append("secret\t").append(secret).append('\n')
            sb.append("enabled\t").append(if (enabled) "1" else "0").append('\n')
            sb.append("step\t").append(lastUsedStep).append('\n')
            val tmp = File(parent, file.name + ".tmp")
            tmp.writeText(sb.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(sb.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    fun isEnabled(): Boolean = synchronized(lock) { enabled && secret.isNotEmpty() }

    fun hasSecret(): Boolean = synchronized(lock) { secret.isNotEmpty() }

    /** Creates a fresh (not yet enabled) secret and returns it for QR / manual entry. */
    fun setup(): String = synchronized(lock) {
        secret = Totp.generateSecret()
        enabled = false
        lastUsedStep = -1L
        saveLocked()
        secret
    }

    fun pendingSecret(): String = synchronized(lock) { secret }

    /** Enables TOTP after verifying a code generated from the pending secret. */
    fun enable(code: String?): String? = synchronized(lock) {
        if (secret.isEmpty()) return "请先生成两步验证密钥"
        val matched = Totp.matchStep(secret, code, System.currentTimeMillis(), 1)
        if (matched < 0L) return "验证码不正确，请核对手机上的 6 位数字"
        enabled = true
        // Remember the matched step so the same code cannot be replayed for a login.
        lastUsedStep = matched
        saveLocked()
        return null
    }

    fun disable(): String = synchronized(lock) {
        secret = ""
        enabled = false
        lastUsedStep = -1L
        saveLocked()
        ""
    }

    /**
     * Verifies a login code. The same 30 s step cannot be replayed twice
     * (lastUsedStep guard), which stops a captured code from being reused.
     */
    fun verifyLogin(code: String?, now: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        if (!enabled || secret.isEmpty()) return true
        val matched = Totp.matchStep(secret, code, now, 1)
        if (matched < 0L) return false
        // Codes matching a step that was already used (or older) are rejected as replays.
        if (matched <= lastUsedStep) return false
        lastUsedStep = matched
        saveLocked()
        true
    }
}