package com.lanpage.app

import java.io.File
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale

/** One published website mounted at /<slug>/. Files live in sitesDir/<id>/. */
data class Site(
    val id: String,
    val slug: String,
    val title: String,
    val entry: String?,
    val createdAt: Long,
    /** Force the entry file to be downloaded even when it could be shown inline. */
    val entryDownload: Boolean = false,
    /** Allow pages in this site to use the local JSON record API /api/store/<slug>/... */
    val dataEnabled: Boolean = false
)

/** A resolved site ready to be served by the HTTP server. */
data class SiteMount(
    val id: String,
    val slug: String,
    val title: String,
    val content: SiteContent,
    val entry: String?,
    val entryDownload: Boolean = false,
    val dataEnabled: Boolean = false,
    val opts: SiteOptions = SiteOptions()
) {
    val urlPath: String get() = "/$slug/"
    val origin: String get() = content.origin
    val available: Boolean get() = content.available
}

/**
 * Storage and validation rules for the multi-site layout. Pure JVM so the
 * same rules are used by the Android UI, the admin API and desktop tests.
 */
object Sites {
    private const val HEADER = "LANPAGE_SITES_V1"
    private const val MAX_SLUG_LEN = 32
    private val RESERVED = setOf("admin", "api", "assets", "favicon.ico", "robots.txt")
    private val SLUG_PATTERN = Regex("^[a-z0-9][a-z0-9_-]{0,31}$")
    private val ID_PATTERN = Regex("^[a-z0-9][a-z0-9_-]{1,40}$")
    private val rng = SecureRandom()
    private val ID_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"

    fun sitesDir(filesDir: File): File = File(filesDir, "sites").apply { mkdirs() }

    fun storeFile(filesDir: File): File = File(filesDir, "sites.conf")

    fun isReservedSlug(slug: String): Boolean = slug.lowercase(Locale.ROOT) in RESERVED

    /** Returns the normalized slug, or null when invalid / reserved. */
    fun normalizeSlug(raw: String?): String? {
        if (raw == null) return null
        var text = raw.trim().lowercase(Locale.ROOT)
        while (text.startsWith("/")) text = text.substring(1)
        while (text.endsWith("/")) text = text.dropLast(1)
        if (text.length !in 1..MAX_SLUG_LEN) return null
        if (!SLUG_PATTERN.matches(text)) return null
        if (isReservedSlug(text)) return null
        return text
    }

    /** Builds a readable, URL-safe slug from a folder/file name, avoiding collisions. */
    fun slugFromName(name: String, taken: Set<String>): String {
        val lower = name.trim().lowercase(Locale.ROOT)
        val sb = StringBuilder()
        var pendingDash = false
        for (ch in lower) {
            val keep = (ch in 'a'..'z') || (ch in '0'..'9') || ch == '_' || ch == '-'
            if (keep) {
                if (pendingDash && sb.isNotEmpty()) sb.append('-')
                pendingDash = false
                sb.append(ch)
            } else {
                pendingDash = true
            }
        }
        var base = sb.toString().trim('-', '_')
        if (base.length > 28) base = base.substring(0, 28).trim('-', '_')
        if (base.isEmpty()) base = "site"
        if (!(base[0] in 'a'..'z' || base[0] in '0'..'9')) base = "site-$base"
        if (base.length > 28) base = base.substring(0, 28).trim('-', '_').ifEmpty { "site" }

        var candidate = base
        var index = 2
        while (candidate in taken || isReservedSlug(candidate) || !SLUG_PATTERN.matches(candidate)) {
            val suffix = "-$index"
            val head = if (base.length + suffix.length > MAX_SLUG_LEN) base.substring(0, MAX_SLUG_LEN - suffix.length).trimEnd('-', '_') else base
            candidate = (head.ifEmpty { "site" }) + suffix
            index++
        }
        return candidate
    }

    /** Sanitized display title (max 40 chars); null when nothing usable remains. */
    fun cleanTitle(raw: String?): String? {
        if (raw == null) return null
        val sb = StringBuilder()
        for (ch in raw.trim()) {
            if (ch.code < 0x20 || ch.code == 0x7F) {
                if (sb.isNotEmpty() && sb.last() != ' ') sb.append(' ')
            } else {
                sb.append(ch)
            }
        }
        val cleaned = sb.toString().trim().replace(Regex("\\s+"), " ")
        if (cleaned.isEmpty()) return null
        return cleaned.take(40).trim().ifEmpty { null }
    }

    fun newId(existingIds: Set<String>): String {
        while (true) {
            val sb = StringBuilder("s")
            repeat(9) { sb.append(ID_ALPHABET[rng.nextInt(ID_ALPHABET.length)]) }
            val id = sb.toString()
            if (id !in existingIds) return id
        }
    }

    private fun encode(text: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))

    private fun decode(text: String): String? = try {
        String(Base64.getUrlDecoder().decode(text), Charsets.UTF_8)
    } catch (_: Throwable) {
        null
    }

    fun load(storeFile: File): MutableList<Site> {
        val out = ArrayList<Site>()
        if (!storeFile.isFile) return out
        try {
            var headerChecked = false
            storeFile.forEachLine { rawLine ->
                val line = rawLine.trimEnd('\r')
                if (!headerChecked) {
                    headerChecked = true
                    if (line.trim() != HEADER) return@forEachLine
                    return@forEachLine
                }
                if (line.isBlank()) return@forEachLine
                val parts = line.split('\t')
                if (parts.size < 5) return@forEachLine
                val id = parts[0]
                if (!ID_PATTERN.matches(id)) return@forEachLine
                val slug = decode(parts[1])?.let { normalizeSlug(it) } ?: return@forEachLine
                val title = decode(parts[2])?.let { cleanTitle(it) } ?: slug
                val entry = decode(parts[3])?.takeIf { it.isNotEmpty() }
                val createdAt = parts[4].toLongOrNull() ?: 0L
                val entryDownload = parts.getOrNull(5) == "1"
                val dataEnabled = parts.getOrNull(6) == "1"
                if (out.any { it.id == id || it.slug == slug }) return@forEachLine
                out.add(Site(id, slug, title, entry, createdAt, entryDownload, dataEnabled))
            }
        } catch (_: Throwable) {
        }
        return out
    }

    fun save(storeFile: File, sites: List<Site>) {
        val parent = storeFile.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val text = buildString {
            append(HEADER).append('\n')
            for (site in sites) {
                append(site.id).append('\t')
                append(encode(site.slug)).append('\t')
                append(encode(site.title)).append('\t')
                append(encode(site.entry ?: "")).append('\t')
                append(site.createdAt).append('\t')
                append(if (site.entryDownload) "1" else "0").append('\t')
                append(if (site.dataEnabled) "1" else "0").append('\n')
            }
        }
        val tmp = File(parent, storeFile.name + ".tmp")
        try {
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(storeFile)) {
                storeFile.writeText(text, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Throwable) {
            try {
                tmp.delete()
            } catch (_: Throwable) {
            }
            try {
                storeFile.writeText(text, Charsets.UTF_8)
            } catch (_: Throwable) {
            }
        }
    }

    /** index.html (preferred), index.htm, then the first HTML file found. */
    fun autoEntry(content: SiteContent): String? {
        val top = try {
            content.children("") ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
        val topFiles = top.filter { !it.isDirectory && !it.name.startsWith(".") && NativeCore.isSafeRelativePath(it.rel) }
        topFiles.firstOrNull { it.name.equals("index.html", ignoreCase = true) }?.let { return it.rel }
        topFiles.firstOrNull { it.name.equals("index.htm", ignoreCase = true) }?.let { return it.rel }
        return content.listFiles().filter { isHtmlPath(it.rel) }
            .map { it.rel }
            .minByOrNull { it.lowercase(Locale.ROOT) }
    }

    /** index.html (preferred), index.htm, then the first HTML file found. */
    fun autoEntry(siteDir: File): String? = autoEntry(FileContent(siteDir))

    /**
     * Resolves the file served when visiting /<slug>/. A configured entry can
     * be any file inside the site (HTML or a single download/text file). When
     * nothing is configured (or it disappeared) the automatic HTML entry rule
     * is used; null means the directory listing should be shown.
     */
    fun resolveEntry(site: Site, content: SiteContent): String? {
        val configured = site.entry
        if (configured != null && NativeCore.isSafeRelativePath(configured)) {
            val target = try {
                content.stat(configured)
            } catch (_: Throwable) {
                null
            }
            if (target != null && !target.isDirectory) return configured
        }
        return autoEntry(content)
    }

    fun resolveEntry(site: Site, siteDir: File): String? = resolveEntry(site, FileContent(siteDir))

    fun safeFileUnder(rootDir: File, rel: String): File? {
        if (!NativeCore.isSafeRelativePath(rel)) return null
        return try {
            val root = rootDir.canonicalFile
            val target = File(rootDir, rel).canonicalFile
            if (!target.path.startsWith(root.path + File.separator)) return null
            target
        } catch (_: Throwable) {
            null
        }
    }

    fun mounts(sites: List<Site>, sitesDir: File): List<SiteMount> {
        val out = ArrayList<SiteMount>()
        for (site in sites) {
            val dir = File(sitesDir, site.id)
            if (!dir.isDirectory) continue
            val content = FileContent(dir)
            out.add(SiteMount(site.id, site.slug, site.title, content, resolveEntry(site, content), site.entryDownload, site.dataEnabled))
        }
        return out
    }

    fun htmlFiles(siteDir: File): List<String> =
        scanFiles(siteDir).filter { it.isHtml }.map { it.rel }

    fun htmlFiles(content: SiteContent): List<String> =
        content.listFiles().filter { isHtmlPath(it.rel) }.map { it.rel }

    /** Every file that can be chosen as site entry: HTML first, then other files. */
    fun entryFiles(siteDir: File): List<String> = scanFiles(siteDir).map { it.rel }

    fun entryFiles(content: SiteContent): List<String> = content.listFiles().map { it.rel }.sorted()

    fun otherFiles(siteDir: File): List<String> = scanFiles(siteDir).filter { !it.isHtml }.map { it.rel }

    /**
     * Validates and returns the updated Site (does not persist). Second value
     * is an error message suitable for showing to the user.
     */
    fun validateUpdate(
        sites: List<Site>,
        sitesDir: File,
        id: String,
        rawSlug: String?,
        rawTitle: String?,
        rawEntry: String?,
        entryDownload: Boolean? = null,
        dataEnabled: Boolean? = null
    ): Pair<Site?, String?> {
        val current = sites.firstOrNull { it.id == id } ?: return Pair(null, "站点不存在或已被删除")
        val siteDir = File(sitesDir, id)
        if (!siteDir.isDirectory) return Pair(null, "站点目录不存在")

        val slug = normalizeSlug(rawSlug)
            ?: return Pair(null, "访问路径不合法：请使用 1–32 位小写字母、数字、- 或 _，以字母或数字开头，且不能使用 admin、api 等保留名")
        if (sites.any { it.id != id && it.slug == slug }) {
            return Pair(null, "访问路径 /$slug/ 已被其他站点使用")
        }

        val title = cleanTitle(rawTitle) ?: return Pair(null, "请填写站点名称（1–40 个字）")

        val rawEntryText = rawEntry?.trim().orEmpty().removePrefix("/")
        val entry: String? = if (rawEntryText.isEmpty()) {
            null
        } else {
            if (!NativeCore.isSafeRelativePath(rawEntryText)) {
                return Pair(null, "入口文件路径不合法，请选择站点目录内的文件")
            }
            val target = safeFileUnder(siteDir, rawEntryText)
            if (target == null) {
                return Pair(null, "入口文件路径不合法，请选择站点目录内的文件")
            }
            if (!target.isFile) {
                return Pair(null, "入口文件不存在：$rawEntryText")
            }
            rawEntryText
        }

        val updated = current.copy(
            slug = slug,
            title = title,
            entry = entry,
            entryDownload = entryDownload ?: current.entryDownload,
            dataEnabled = dataEnabled ?: current.dataEnabled
        )
        return Pair(updated, null)
    }

    /**
     * Moves a fully copied staging folder into sitesDir as a new site.
     * Returns (site, null) on success or (null, error) on failure.
     */
    fun createFromStaging(
        sitesDir: File,
        stagingDir: File,
        rawName: String?,
        existing: List<Site>,
        now: Long = System.currentTimeMillis()
    ): Pair<Site?, String?> {
        val copied = scanFiles(stagingDir)
        if (copied.isEmpty()) return Pair(null, "没有可导入的文件")
        if (!sitesDir.exists() && !sitesDir.mkdirs()) return Pair(null, "无法创建站点目录")
        val id = newId(existing.map { it.id }.toSet())
        val dest = File(sitesDir, id)
        val moved = if (stagingDir.renameTo(dest)) {
            true
        } else {
            try {
                stagingDir.copyRecursively(dest, overwrite = false)
                stagingDir.deleteRecursively()
                true
            } catch (t: Throwable) {
                try {
                    dest.deleteRecursively()
                } catch (_: Throwable) {
                }
                return Pair(null, "保存站点文件失败：${t.message ?: t.javaClass.simpleName}")
            }
        }
        if (!moved) return Pair(null, "保存站点文件失败")

        val name = rawName?.let { cleanTitle(it) } ?: "我的站点"
        val taken = existing.map { it.slug }.toSet()
        val slug = slugFromName(name, taken)
        val site = Site(id, slug, name, null, now)
        return Pair(site, null)
    }

    /**
     * Loads sites.conf. When there are no sites yet but an old single-site
     * filesDir/webroot exists (upgraded from 2.0.x), migrates its contents into
     * a new site mounted at /home/.
     */
    fun loadOrMigrate(filesDir: File): MutableList<Site> {
        val dir = sitesDir(filesDir)
        val store = storeFile(filesDir)
        val sites = load(store)
        if (sites.isNotEmpty()) return sites
        val legacy = File(filesDir, "webroot")
        val children = try {
            legacy.listFiles()
        } catch (_: Throwable) {
            null
        }
        if (!legacy.isDirectory || children.isNullOrEmpty()) return sites

        val id = newId(emptySet())
        val dest = File(dir, id)
        var moved = legacy.renameTo(dest)
        if (!moved) {
            try {
                legacy.copyRecursively(dest, overwrite = false)
                if (scanFiles(dest).isNotEmpty()) {
                    legacy.deleteRecursively()
                    moved = true
                } else {
                    dest.deleteRecursively()
                }
            } catch (_: Throwable) {
                try {
                    dest.deleteRecursively()
                } catch (_: Throwable) {
                }
            }
        }
        if (!moved) return sites
        val site = Site(id, "home", "首页", null, System.currentTimeMillis())
        sites.add(site)
        save(store, sites)
        return sites
    }
}