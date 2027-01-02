package com.lanpage.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.SSLContext
import javax.net.ssl.X509KeyManager

/**
 * A locally generated trust chain: a private root CA plus a server certificate
 * signed by it. Everything is DER-encoded and signed with ECDSA P-256 /
 * SHA-256 using only the standard JCA providers (works on desktop JVM 17 and
 * Android API 26+), so no BouncyCastle dependency is required.
 */
class TlsIdentity(
    val caCertDer: ByteArray,
    val caKeyPkcs8: ByteArray,
    val serverCertDer: ByteArray,
    val serverKeyPkcs8: ByteArray
) {
    val caCertPem: String get() = TlsSupport.pem("CERTIFICATE", caCertDer)
    val serverCertPem: String get() = TlsSupport.pem("CERTIFICATE", serverCertDer)
}

data class TlsCertInfo(
    val caFingerprint: String,
    val caNotBefore: Long,
    val caNotAfter: Long,
    val serverFingerprint: String,
    val serverNotBefore: Long,
    val serverNotAfter: Long,
    val dnsNames: List<String>,
    val ipAddresses: List<String>,
    val issuer: String,
    val subject: String
)

object TlsSupport {
    private const val CA_DAYS = 3650L
    private const val LEAF_DAYS = 365L
    private const val SERVER_ALIAS = "lanpage"
    private val OID_CN = intArrayOf(2, 5, 4, 3)
    private val OID_O = intArrayOf(2, 5, 4, 10)
    private val OID_OU = intArrayOf(2, 5, 4, 11)

    private val OID_ECDSA_SHA256 = intArrayOf(1, 2, 840, 10045, 4, 3, 2)
    private val OID_BASIC_CONSTRAINTS = intArrayOf(2, 5, 29, 19)
    private val OID_KEY_USAGE = intArrayOf(2, 5, 29, 15)
    private val OID_EXT_KEY_USAGE = intArrayOf(2, 5, 29, 37)
    private val OID_SAN = intArrayOf(2, 5, 29, 17)
    private val OID_SKI = intArrayOf(2, 5, 29, 14)
    private val OID_AKI = intArrayOf(2, 5, 29, 35)
    private val OID_SERVER_AUTH = intArrayOf(1, 3, 6, 1, 5, 5, 7, 3, 1)

    private val random = SecureRandom()

    // ---------------------------------------------------------------------
    // Public API
    // ---------------------------------------------------------------------

    /**
     * Creates a brand new root CA and a leaf certificate for the given host
     * names / IPv4 addresses.
     */
    fun generateRootIdentity(
        dnsNames: List<String>,
        ipAddresses: List<String>,
        now: Long = System.currentTimeMillis()
    ): TlsIdentity {
        val caPair = newEcKeyPair()
        val caSubject = derName("LanPage Local Root CA", "LanPage", "Local Device")
        val caSki = subjectKeyId(caPair)
        val caExtensions = listOf(
            extension(OID_BASIC_CONSTRAINTS, critical = true, value = derSeq(derBoolean(true))),
            extension(OID_KEY_USAGE, critical = true, value = derBitString(byteArrayOf(0x06), 1)),
            extension(OID_SKI, critical = false, value = derOctetString(caSki))
        )
        val caTbs = buildTbs(
            serial = newSerial(),
            signatureAlg = derSeq(derOid(*OID_ECDSA_SHA256)),
            issuer = caSubject,
            notBefore = now - 5 * 60_000L,
            notAfter = now + CA_DAYS * 86_400_000L,
            subject = caSubject,
            spki = caPair.public.encoded,
            extensions = caExtensions
        )
        val caCertDer = signCertificate(caTbs, caPair.private)
        return issueLeaf(caCertDer, caPair.private, caSki, dnsNames, ipAddresses, now)
    }

    /** Re-signs only the server certificate with the existing root CA. */
    fun resignServer(
        identity: TlsIdentity,
        dnsNames: List<String>,
        ipAddresses: List<String>,
        now: Long = System.currentTimeMillis()
    ): TlsIdentity {
        val caPairPrivate = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(identity.caKeyPkcs8))
        val caSki = subjectKeyId(parseCert(identity.caCertDer))
        return issueLeaf(identity.caCertDer, caPairPrivate, caSki, dnsNames, ipAddresses, now)
    }

    private fun issueLeaf(
        caCertDer: ByteArray,
        caPrivate: PrivateKey,
        caSki: ByteArray,
        dnsNames: List<String>,
        ipAddresses: List<String>,
        now: Long
    ): TlsIdentity {
        val leafPair = newEcKeyPair()
        val leafSki = subjectKeyId(leafPair)
        val issuer = parseCert(caCertDer).subjectX500Principal.encoded
        val subjectCn = dnsNames.firstOrNull() ?: ipAddresses.firstOrNull() ?: "lanpage.local"
        val subject = derName(subjectCn, "LanPage", null)
        val sanNames = ArrayList<String>()
        for (d in dnsNames) if (d.isNotBlank()) sanNames.add(d)
        if (sanNames.isEmpty()) sanNames.add("localhost")
        val sanIps = ArrayList<String>()
        for (ip in ipAddresses) if (parseIpv4(ip) != null && ip !in sanIps) sanIps.add(ip)
        if (sanIps.isEmpty()) sanIps.add("127.0.0.1")

        val exts = listOf(
            extension(OID_BASIC_CONSTRAINTS, critical = true, value = derSeq()),
            extension(OID_KEY_USAGE, critical = true, value = derBitString(byteArrayOf(0x80.toByte()), 7)),
            extension(OID_EXT_KEY_USAGE, critical = false, value = derSeq(derOid(*OID_SERVER_AUTH))),
            extension(OID_SAN, critical = false, value = derSan(sanNames, sanIps)),
            extension(OID_SKI, critical = false, value = derOctetString(leafSki)),
            extension(OID_AKI, critical = false, value = derSeq(derContextPrimitive(0, caSki)))
        )
        val tbs = buildTbs(
            serial = newSerial(),
            signatureAlg = derSeq(derOid(*OID_ECDSA_SHA256)),
            issuer = issuer,
            notBefore = now - 5 * 60_000L,
            notAfter = now + LEAF_DAYS * 86_400_000L,
            subject = subject,
            spki = leafPair.public.encoded,
            extensions = exts
        )
        val leafDer = signCertificate(tbs, caPrivate)
        return TlsIdentity(caCertDer, caPrivate.encoded, leafDer, leafPair.private.encoded)
    }

    fun save(dir: File, identity: TlsIdentity) {
        if (!dir.exists()) dir.mkdirs()
        writeAtomic(File(dir, "ca.crt"), identity.caCertPem.toByteArray(Charsets.US_ASCII))
        writeAtomic(File(dir, "server.crt"), identity.serverCertPem.toByteArray(Charsets.US_ASCII))
        writeAtomic(File(dir, "ca.key"), Base64.getEncoder().encodeToString(identity.caKeyPkcs8).toByteArray(Charsets.US_ASCII))
        writeAtomic(File(dir, "server.key"), Base64.getEncoder().encodeToString(identity.serverKeyPkcs8).toByteArray(Charsets.US_ASCII))
    }

    fun load(dir: File): TlsIdentity? {
        return try {
            val caCrt = File(dir, "ca.crt")
            val caKey = File(dir, "ca.key")
            val serverCrt = File(dir, "server.crt")
            val serverKey = File(dir, "server.key")
            if (!caCrt.isFile || !caKey.isFile || !serverCrt.isFile || !serverKey.isFile) return null
            val caDer = pemToDer(caCrt.readText(Charsets.US_ASCII)) ?: return null
            val serverDer = pemToDer(serverCrt.readText(Charsets.US_ASCII)) ?: return null
            val caKeyBytes = Base64.getDecoder().decode(caKey.readText(Charsets.US_ASCII).trim())
            val serverKeyBytes = Base64.getDecoder().decode(serverKey.readText(Charsets.US_ASCII).trim())
            // Make sure both certificates parse and the private key decodes.
            parseCert(caDer)
            parseCert(serverDer)
            KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(caKeyBytes))
            KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(serverKeyBytes))
            TlsIdentity(caDer, caKeyBytes, serverDer, serverKeyBytes)
        } catch (_: Throwable) {
            null
        }
    }

    fun parseCert(der: ByteArray): X509Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate

    fun fingerprint(cert: X509Certificate): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        val sb = StringBuilder()
        for ((index, b) in digest.withIndex()) {
            if (index > 0) sb.append(':')
            sb.append(String.format(Locale.ROOT, "%02X", b.toInt() and 0xFF))
        }
        return sb.toString()
    }

    fun info(identity: TlsIdentity): TlsCertInfo {
        val ca = parseCert(identity.caCertDer)
        val server = parseCert(identity.serverCertDer)
        val dns = ArrayList<String>()
        val ips = ArrayList<String>()
        try {
            val sans = server.subjectAlternativeNames
            if (sans != null) {
                for (entry in sans) {
                    if (entry.size < 2) continue
                    val type = (entry[0] as? Number)?.toInt() ?: continue
                    val value = entry[1]?.toString() ?: continue
                    if (type == 2) dns.add(value)
                    else if (type == 7) ips.add(value)
                }
            }
        } catch (_: Throwable) {
        }
        return TlsCertInfo(
            caFingerprint = fingerprint(ca),
            caNotBefore = ca.notBefore.time,
            caNotAfter = ca.notAfter.time,
            serverFingerprint = fingerprint(server),
            serverNotBefore = server.notBefore.time,
            serverNotAfter = server.notAfter.time,
            dnsNames = dns,
            ipAddresses = ips,
            issuer = server.issuerX500Principal.name,
            subject = server.subjectX500Principal.name
        )
    }

    /** True when [identity]'s leaf misses any of the requested names/IPs or expires soon. */
    fun needsResign(
        identity: TlsIdentity,
        dnsNames: List<String>,
        ipAddresses: List<String>,
        now: Long = System.currentTimeMillis(),
        renewWithinDays: Int = 30
    ): Boolean {
        return try {
            val cert = parseCert(identity.serverCertDer)
            val remaining = cert.notAfter.time - now
            if (remaining <= renewWithinDays * 86_400_000L) return true
            if (cert.notBefore.time > now + 60_000L) return true
            val info = info(identity)
            for (d in dnsNames) if (d !in info.dnsNames) return true
            for (ip in ipAddresses) if (ip !in info.ipAddresses) return true
            false
        } catch (_: Throwable) {
            true
        }
    }

    fun dnsNamesFor(customDomains: String, extra: List<String> = emptyList()): List<String> {
        val out = LinkedHashSet<String>()
        out.add("localhost")
        out.add("lanpage.local")
        out.addAll(cleanDnsNames(customDomains))
        for (e in extra) {
            val cleaned = cleanDnsNames(e)
            out.addAll(cleaned)
        }
        return out.toList()
    }

    fun cleanDnsNames(raw: String?): List<String> {
        val out = ArrayList<String>()
        if (raw.isNullOrBlank()) return out
        for (part in raw.split(',', '，', ' ', '\n', '\t', ';', '；')) {
            var d = part.trim().lowercase(Locale.ROOT)
            if (d.isEmpty()) continue
            if (d.startsWith("*.")) continue // wildcard domains are not supported
            if (d.length > 253 || d.contains('/') || d.contains(':') || d.startsWith('.') || d.endsWith('.')) continue
            val labels = d.split('.')
            if (labels.any { it.isEmpty() || it.length > 63 || !Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?$").matches(it) }) continue
            if (d !in out) out.add(d)
        }
        return out
    }

    fun cleanIpList(raw: List<String>): List<String> {
        val out = ArrayList<String>()
        for (value in raw) {
            val ip = value.trim()
            if (parseIpv4(ip) != null && ip !in out) out.add(ip)
        }
        return out
    }

    fun createSslContext(identity: TlsIdentity): SSLContext {
        val privateKey = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(identity.serverKeyPkcs8))
        val leaf = parseCert(identity.serverCertDer)
        val ca = parseCert(identity.caCertDer)
        val km = object : X509KeyManager {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> = arrayOf(SERVER_ALIAS)
            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String = SERVER_ALIAS
            override fun getCertificateChain(alias: String?): Array<X509Certificate> = arrayOf(leaf, ca)
            override fun getPrivateKey(alias: String?): PrivateKey = privateKey
        }
        val context = SSLContext.getInstance("TLS")
        context.init(arrayOf(km), null, SecureRandom())
        return context
    }

    fun pem(type: String, der: ByteArray): String {
        val b64 = Base64.getEncoder().encodeToString(der)
        val sb = StringBuilder()
        sb.append("-----BEGIN ").append(type).append("-----\n")
        var i = 0
        while (i < b64.length) {
            val end = minOf(b64.length, i + 64)
            sb.append(b64, i, end).append('\n')
            i = end
        }
        sb.append("-----END ").append(type).append("-----\n")
        return sb.toString()
    }

    fun pemToDer(pem: String): ByteArray? {
        return try {
            val body = pem.replace("-----BEGIN CERTIFICATE-----", "")
                .replace("-----END CERTIFICATE-----", "")
                .replace(Regex("\\s+"), "")
            if (body.isEmpty()) null else Base64.getDecoder().decode(body)
        } catch (_: Throwable) {
            null
        }
    }

    // ---------------------------------------------------------------------
    // Certificate building
    // ---------------------------------------------------------------------

    private fun newEcKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"), random)
        return generator.generateKeyPair()
    }

    private fun newSerial(): BigInteger {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        bytes[0] = (bytes[0].toInt() and 0x7F).toByte()
        val value = BigInteger(1, bytes)
        return if (value == BigInteger.ZERO) BigInteger.ONE else value
    }

    private fun subjectKeyId(pair: KeyPair): ByteArray =
        MessageDigest.getInstance("SHA-1").digest(rawEcPublicKey(pair))

    private fun subjectKeyId(cert: X509Certificate): ByteArray {
        val pub = cert.publicKey
        val raw = if (pub is ECPublicKey) uncompressedPoint(pub.w) else pub.encoded
        return MessageDigest.getInstance("SHA-1").digest(raw)
    }

    private fun rawEcPublicKey(pair: KeyPair): ByteArray =
        uncompressedPoint((pair.public as ECPublicKey).w)

    /** SEC1 uncompressed EC point: 0x04 || X(32) || Y(32). */
    private fun uncompressedPoint(w: java.security.spec.ECPoint): ByteArray {
        val out = ByteArray(65)
        out[0] = 4
        putFixed(out, 1, w.affineX.toByteArray())
        putFixed(out, 33, w.affineY.toByteArray())
        return out
    }

    private fun putFixed(dest: ByteArray, offset: Int, src: ByteArray) {
        val trimmed = if (src.size > 32) src.copyOfRange(src.size - 32, src.size) else src
        System.arraycopy(trimmed, 0, dest, offset + (32 - trimmed.size), trimmed.size)
    }

    private fun buildTbs(
        serial: BigInteger,
        signatureAlg: ByteArray,
        issuer: ByteArray,
        notBefore: Long,
        notAfter: Long,
        subject: ByteArray,
        spki: ByteArray,
        extensions: List<ByteArray>
    ): ByteArray {
        val validity = derSeq(derTime(notBefore), derTime(notAfter))
        return derSeq(
            derExplicit(0, derInteger(BigInteger.valueOf(2))),
            derInteger(serial),
            signatureAlg,
            issuer,
            validity,
            subject,
            spki,
            derExplicit(3, derSeq(*extensions.toTypedArray()))
        )
    }

    private fun signCertificate(tbs: ByteArray, signerKey: PrivateKey): ByteArray {
        val signature = Signature.getInstance("SHA256withECDSA")
        signature.initSign(signerKey)
        signature.update(tbs)
        val sigBytes = signature.sign()
        return derSeq(
            tbs,
            derSeq(derOid(*OID_ECDSA_SHA256)),
            derBitString(sigBytes, 0)
        )
    }

    private fun derName(cn: String, org: String?, orgUnit: String?): ByteArray {
        val rdns = ArrayList<ByteArray>()
        if (orgUnit != null) rdns.add(derRdn(OID_OU, orgUnit))
        if (org != null) rdns.add(derRdn(OID_O, org))
        rdns.add(derRdn(OID_CN, cn))
        return derSeq(*rdns.toTypedArray())
    }

    private fun derRdn(oidArcs: IntArray, value: String): ByteArray =
        derSet(derSeq(derOid(*oidArcs), derUtf8(value)))

    private fun extension(oidArcs: IntArray, critical: Boolean, value: ByteArray): ByteArray {
        val items = ArrayList<ByteArray>()
        items.add(derOid(*oidArcs))
        if (critical) items.add(derTlv(0x01, byteArrayOf(0xFF.toByte())))
        items.add(derOctetString(value))
        return derSeq(*items.toTypedArray())
    }

    private fun derSan(dnsNames: List<String>, ipAddresses: List<String>): ByteArray {
        val entries = ArrayList<ByteArray>()
        for (d in dnsNames) entries.add(derTlv(0x82, d.toByteArray(Charsets.US_ASCII)))
        for (ip in ipAddresses) {
            val bytes = parseIpv4(ip) ?: continue
            entries.add(derTlv(0x87, bytes))
        }
        return derSeq(*entries.toTypedArray())
    }

    private fun parseIpv4(text: String): ByteArray? {
        val parts = text.trim().split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in 0 until 4) {
            if (parts[i].isEmpty() || parts[i].length > 3 || !parts[i].all { it in '0'..'9' }) return null
            if (parts[i].length > 1 && parts[i][0] == '0') return null
            val v = parts[i].toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[i] = v.toByte()
        }
        return out
    }

    // ---------------------------------------------------------------------
    // Minimal DER encoder
    // ---------------------------------------------------------------------

    private fun derTlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = content.size
        when {
            len < 0x80 -> out.write(len)
            len <= 0xFF -> {
                out.write(0x81)
                out.write(len)
            }
            len <= 0xFFFF -> {
                out.write(0x82)
                out.write((len shr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x83)
                out.write((len shr 16) and 0xFF)
                out.write((len shr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun derCat(items: Array<out ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        for (item in items) out.write(item)
        return out.toByteArray()
    }

    private fun derSeq(vararg items: ByteArray): ByteArray = derTlv(0x30, derCat(items))

    private fun derSet(vararg items: ByteArray): ByteArray = derTlv(0x31, derCat(items))

    private fun derBoolean(value: Boolean): ByteArray = derTlv(0x01, byteArrayOf(if (value) 0xFF.toByte() else 0x00))

    private fun derInteger(value: BigInteger): ByteArray = derTlv(0x02, value.toByteArray())

    private fun derOctetString(bytes: ByteArray): ByteArray = derTlv(0x04, bytes)

    private fun derUtf8(text: String): ByteArray = derTlv(0x0C, text.toByteArray(Charsets.UTF_8))

    private fun derBitString(bytes: ByteArray, unusedBits: Int): ByteArray =
        derTlv(0x03, byteArrayOf(unusedBits.toByte()) + bytes)

    private fun derExplicit(number: Int, content: ByteArray): ByteArray = derTlv(0xA0 + number, content)

    private fun derContextPrimitive(number: Int, content: ByteArray): ByteArray = derTlv(0x80 + number, content)

    private fun derTime(epochMs: Long): ByteArray {
        val date = Date(epochMs)
        val year = SimpleDateFormat("yyyy", Locale.ROOT).apply { timeZone = UTC }.format(date).toInt()
        return if (year in 1950..2049) {
            val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.ROOT).apply { timeZone = UTC }
            derTlv(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
        } else {
            val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.ROOT).apply { timeZone = UTC }
            derTlv(0x18, fmt.format(date).toByteArray(Charsets.US_ASCII))
        }
    }

    private fun derOid(vararg arcs: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(arcs[0] * 40 + arcs[1])
        for (i in 2 until arcs.size) {
            var value = arcs[i]
            val stack = ArrayList<Int>()
            stack.add(value and 0x7F)
            value = value ushr 7
            while (value > 0) {
                stack.add((value and 0x7F) or 0x80)
                value = value ushr 7
            }
            for (j in stack.indices.reversed()) out.write(stack[j])
        }
        return derTlv(0x06, out.toByteArray())
    }

    private fun writeAtomic(target: File, data: ByteArray) {
        try {
            val parent = target.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val tmp = File(parent, target.name + ".tmp")
            tmp.writeBytes(data)
            if (!tmp.renameTo(target)) {
                target.writeBytes(data)
                tmp.delete()
            }
        } catch (_: Throwable) {
            try {
                target.writeBytes(data)
            } catch (_: Throwable) {
            }
        }
    }

    private val UTC: TimeZone = TimeZone.getTimeZone("UTC")
}