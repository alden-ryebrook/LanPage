package com.lanpage.app

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket

data class RunningConfig(val bindIp: String, val port: Int)

data class SiteUiInfo(
    val resolvedEntry: String?,
    val files: Int,
    val htmls: Int,
    val size: Long,
    val origin: String,
    val available: Boolean,
    /** 2.5.0: all-time request count and last-visit time shown on the app's site card. */
    val requests: Long = 0L,
    val lastAt: Long = 0L
)

/**
 * Single process-wide owner of the HTTP + HTTPS servers, the site list,
 * in-place SAF sources, TLS identity and the shared preferences. Also
 * implements [AdminBackend] for the web admin panel.
 */
object ServerController : AdminBackend {
    const val VERSION = "0.0.2"
    const val PREFS_NAME = "lanpage_settings"

    @Volatile
    private var server: HttpServer? = null

    @Volatile
    private var httpsServer: HttpServer? = null

    // ---- 2.5.1: optional built-in local DNS responder ----
    @Volatile
    private var dnsServer: LocalDnsServer? = null

    @Volatile
    private var dnsError: String = ""

    @Volatile
    private var dnsListenIp: String = "0.0.0.0"

    // ---- 2.6.0: one-click public deployment ----
    @Volatile
    private var deployMgr: DeployManager? = null

    // ---- 2.9.0: multi-account backend ----
    @Volatile
    private var accountsRef: AccountStore? = null

    @Volatile
    var runningConfig: RunningConfig? = null
        private set

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var initialized = false

    private var sitesDirPath: File? = null
    private var storeFilePath: File? = null
    private var tlsDirPath: File? = null

    @Volatile
    private var localStore: LocalStore? = null

    @Volatile
    private var directStore: DirectSourceStore? = null

    @Volatile
    private var tlsIdentity: TlsIdentity? = null

    @Volatile
    private var sites: List<Site> = emptyList()

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var assetsCache: AdminAssets? = null
    private var assetsTried = false

    // ---------------------------------------------------------------------
    // Initialization & shared state
    // ---------------------------------------------------------------------

    fun ensureInit(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val ctx = context.applicationContext
            appContext = ctx
            val filesDir = ctx.filesDir
            sitesDirPath = Sites.sitesDir(filesDir)
            storeFilePath = Sites.storeFile(filesDir)
            tlsDirPath = File(filesDir, "tls").apply { mkdirs() }
            sites = Sites.loadOrMigrate(filesDir)
            localStore = try {
                LocalStore(filesDir)
            } catch (_: Throwable) {
                null
            }
            directStore = try {
                DirectSourceStore(File(filesDir, "direct.conf"))
            } catch (_: Throwable) {
                null
            }
            deployMgr = try {
                DeployManager(File(filesDir, "deploy"))
            } catch (_: Throwable) {
                null
            }
            // Load (or renew) the local TLS identity so HTTPS can start without extra taps.
            try {
                val dir = tlsDirPath!!
                val loaded = TlsSupport.load(dir)
                if (loaded != null) {
                    val dns = TlsSupport.dnsNamesFor(prefs().getString("custom_domains", "") ?: "")
                    val ips = localIpsForTls()
                    if (TlsSupport.needsResign(loaded, dns, ips)) {
                        val resigned = TlsSupport.resignServer(loaded, dns, ips)
                        TlsSupport.save(dir, resigned)
                        tlsIdentity = resigned
                    } else {
                        tlsIdentity = loaded
                    }
                }
            } catch (_: Throwable) {
            }
            initialized = true
        }
    }

    private fun ctx(): Context = appContext ?: throw IllegalStateException("ServerController is not initialized")

    private fun prefs(): SharedPreferences = ctx().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun sites(context: Context): List<Site> {
        ensureInit(context)
        return sites
    }

    fun sitesDir(context: Context): File {
        ensureInit(context)
        return sitesDirPath!!
    }

    fun directSourceOf(context: Context, siteId: String): DirectSource? {
        ensureInit(context)
        return directStore?.get(siteId)
    }

    fun directIds(context: Context): Set<String> {
        ensureInit(context)
        return directStore?.allIds() ?: emptySet()
    }

    fun siteHtmlFiles(context: Context, siteId: String): List<String> {
        ensureInit(context)
        val site = sites.firstOrNull { it.id == siteId } ?: return emptyList()
        val content = contentForSiteLocked(site) ?: return emptyList()
        return try {
            Sites.htmlFiles(content)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    internal fun contentForSiteLocked(site: Site): SiteContent? {
        val direct = directStore?.get(site.id)
        if (direct != null) {
            val c = appContext ?: return null
            return SafSiteContent(c, direct)
        }
        val dir = File(sitesDirPath ?: return null, site.id)
        if (!dir.isDirectory) return null
        return FileContent(dir)
    }

    fun siteUiInfo(context: Context, site: Site): SiteUiInfo {
        ensureInit(context)
        val content = contentForSiteLocked(site)
            ?: return SiteUiInfo(null, 0, 0, 0L, if (directStore?.get(site.id) != null) "direct" else "imported", false)
        return try {
            val files = content.listFiles().filter { !it.isDirectory }
            val resolved = Sites.resolveEntry(site, content)
            val stat = try {
                localStore?.analytics?.snapshot()?.sites?.get(site.slug)
            } catch (_: Throwable) {
                null
            }
            SiteUiInfo(
                resolved,
                files.size,
                files.count { isHtmlPath(it.rel) },
                files.sumOf { maxOf(0L, it.size) },
                content.origin,
                content.available,
                stat?.requests ?: 0L,
                stat?.lastAt ?: 0L
            )
        } catch (_: Throwable) {
            SiteUiInfo(null, 0, 0, 0L, content.origin, false)
        }
    }

    fun entryFilesFor(context: Context, site: Site): List<String> {
        ensureInit(context)
        val content = contentForSiteLocked(site) ?: return emptyList()
        return try {
            Sites.entryFiles(content)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** Moves a finished staging folder into sitesDir as a brand new site. */
    fun addSiteFromStaging(context: Context, staging: File, rawName: String?): Pair<Site?, String?> {
        ensureInit(context)
        synchronized(this) {
            val (site, error) = Sites.createFromStaging(sitesDirPath!!, staging, rawName, sites)
            if (site == null) return Pair(null, error)
            val updated = sites + site
            Sites.save(storeFilePath!!, updated)
            sites = updated
            refreshMountsLocked()
            return Pair(site, null)
        }
    }

    /**
     * 2.5.0: one-tap built-in demo site (assets/demo-site/ copied into app storage)
     * so new users can see multi-page navigation, Markdown preview, search and robots.
     */
    fun importDemoSite(context: Context): Pair<Site?, String?> {
        ensureInit(context)
        val app = context.applicationContext
        val staging = File(app.filesDir, "import_staging")
        try {
            if (staging.exists()) staging.deleteRecursively()
            staging.mkdirs()
            val am = app.assets
            val names = am.list("demo-site") ?: emptyArray()
            if (names.isEmpty()) return Pair(null, "内置示例站点资源缺失")
            fun copyAsset(path: String, target: File) {
                val children = am.list(path) ?: emptyArray()
                if (children.isNotEmpty()) {
                    target.mkdirs()
                    for (c in children) copyAsset("$path/$c", File(target, c))
                } else {
                    target.parentFile?.mkdirs()
                    am.open(path).use { ins -> target.outputStream().use { out -> ins.copyTo(out, 32 * 1024) } }
                }
            }
            copyAsset("demo-site", staging)
            val (site, error) = addSiteFromStaging(app, staging, "轻页示例站")
            if (site == null) return Pair(null, error)
            // Enable the demo features so the sample pages show them off immediately.
            val demoOpts = SiteOptions(
                description = "内置示例：多页面、Markdown 预览、站内搜索、文件索引",
                category = "示例",
                markdownRender = true,
                searchEnabled = true,
                autoRobots = true,
                apiIndex = true,
                portalBackButton = true,
                badge = "示例"
            )
            localStore?.siteOptions?.set(site.id, demoOpts)
            refreshMountsLocked()
            return Pair(site, null)
        } catch (e: Throwable) {
            return Pair(null, "导入示例站点失败：${e.message ?: "未知错误"}")
        } finally {
            try {
                if (staging.exists()) staging.deleteRecursively()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 2.9.0: 内置示例聊天网站（assets/chat-demo-site/），自动开启本地数据接口，
     * 聊天记录与用户信息通过 /api/store/<slug>/messages 与 /api/store/<slug>/users 持久化保存。
     */
    fun importChatDemoSite(context: Context): Pair<Site?, String?> {
        ensureInit(context)
        val app = context.applicationContext
        val staging = File(app.filesDir, "import_staging_chat")
        try {
            if (staging.exists()) staging.deleteRecursively()
            staging.mkdirs()
            val am = app.assets
            val names = am.list("chat-demo-site") ?: emptyArray()
            if (names.isEmpty()) return Pair(null, "内置聊天室示例资源缺失")
            fun copyAsset(path: String, target: File) {
                val children = am.list(path) ?: emptyArray()
                if (children.isNotEmpty()) {
                    target.mkdirs()
                    for (c in children) copyAsset("$path/$c", File(target, c))
                } else {
                    target.parentFile?.mkdirs()
                    am.open(path).use { ins -> target.outputStream().use { out -> ins.copyTo(out, 32 * 1024) } }
                }
            }
            copyAsset("chat-demo-site", staging)
            val (site, error) = addSiteFromStaging(app, staging, "示例聊天室")
            if (site == null) return Pair(null, error)
            val err = updateSite(site.id, site.slug, site.title, null, null, true)
            if (err != null) return Pair(null, err)
            val chatOpts = SiteOptions(
                description = "内置示例：可保存聊天记录与用户信息的聊天室（本地数据接口演示）",
                category = "示例",
                badge = "聊天",
                searchEnabled = false,
                portalBackButton = true
            )
            localStore?.siteOptions?.set(site.id, chatOpts)
            refreshMountsLocked()
            val updated = sites.firstOrNull { it.id == site.id } ?: site
            return Pair(updated, null)
        } catch (e: Throwable) {
            return Pair(null, "导入聊天室示例失败：${e.message ?: "未知错误"}")
        } finally {
            try {
                if (staging.exists()) staging.deleteRecursively()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 2.5.0: imports a site from a ZIP archive chosen with the system picker.
     * Safety: no absolute paths / "..", max 4000 entries, max 1 GB total, max 256 MB per file,
     * and ZIP-bomb ratio guard (uncompressed total <= 200× compressed size, with a 64 MB floor).
     */
    fun importZipSite(context: Context, uri: android.net.Uri, rawTitle: String?): Pair<Site?, String?> {
        ensureInit(context)
        val app = context.applicationContext
        val staging = File(app.filesDir, "import_staging")
        try {
            if (staging.exists()) staging.deleteRecursively()
            staging.mkdirs()
            val resolver = app.contentResolver
            var total = 0L
            var entries = 0
            var compressedHint = 0L
            try {
                resolver.openAssetFileDescriptor(uri, "r")?.use { afd -> if (afd.length > 0) compressedHint = afd.length }
            } catch (_: Throwable) {
            }
            val maxTotal = 1024L * 1024L * 1024L
            val maxSingle = 256L * 1024L * 1024L
            val bombCap = maxOf(64L * 1024L * 1024L, compressedHint * 200L)
            val input = resolver.openInputStream(uri) ?: return Pair(null, "无法读取所选的 ZIP 文件")
            java.util.zip.ZipInputStream(java.io.BufferedInputStream(input, 64 * 1024)).use { zis ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val entry = try {
                        zis.nextEntry
                    } catch (e: Throwable) {
                        return Pair(null, "ZIP 文件已损坏或格式不支持")
                    } ?: break
                    val rawName = entry.name.replace('\\', '/')
                    if (rawName.startsWith("/") || rawName.contains("..") || rawName.contains(':')) {
                        return Pair(null, "ZIP 内含不安全的路径：$rawName")
                    }
                    entries++
                    if (entries > 4000) return Pair(null, "ZIP 内文件数量超过 4000 个，请精简后再导入")
                    if (entry.isDirectory) {
                        File(staging, rawName).mkdirs()
                        continue
                    }
                    val target = File(staging, rawName)
                    if (!target.canonicalPath.startsWith(staging.canonicalPath + File.separator)) {
                        return Pair(null, "ZIP 内含不安全的路径：$rawName")
                    }
                    if (entry.size > maxSingle) return Pair(null, "ZIP 内单个文件超过 256 MB：$rawName")
                    target.parentFile?.mkdirs()
                    target.outputStream().use { out ->
                        while (true) {
                            val n = zis.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > maxTotal) return Pair(null, "ZIP 解压后超过 1 GB，已中止导入")
                            if (total > bombCap) return Pair(null, "ZIP 压缩比异常（可能是压缩炸弹），已中止导入")
                            out.write(buf, 0, n)
                        }
                    }
                }
            }
            if (entries == 0) return Pair(null, "ZIP 文件是空的")
            // If everything sits inside one top-level folder, lift it up so index.html is found at the root.
            val top = staging.listFiles()?.filter { it.name != "__MACOSX" && !it.name.startsWith(".") } ?: emptyList()
            var source = staging
            if (top.size == 1 && top[0].isDirectory) {
                val inner = top[0].listFiles()?.filter { !it.name.startsWith(".") } ?: emptyList()
                if (inner.any { it.isFile && isHtmlPath(it.name) } || inner.any { it.isDirectory }) source = top[0]
            }
            // Move the chosen source folder's children up into a clean staging folder when needed.
            if (source != staging) {
                val moved = File(app.filesDir, "import_staging2")
                if (moved.exists()) moved.deleteRecursively()
                if (source.renameTo(moved)) {
                    staging.deleteRecursively()
                    if (!moved.renameTo(staging)) {
                        // Fallback: copy children manually
                        staging.mkdirs()
                        moved.listFiles()?.forEach { it.copyRecursively(File(staging, it.name), overwrite = true) }
                        moved.deleteRecursively()
                    }
                }
            }
            val (site, error) = addSiteFromStaging(app, staging, rawTitle ?: source.name)
            return Pair(site, error)
        } catch (e: Throwable) {
            return Pair(null, "导入 ZIP 失败：${e.message ?: "未知错误"}")
        } finally {
            try {
                if (staging.exists()) staging.deleteRecursively()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Registers a site whose files stay in place through SAF (nothing copied).
     * [treeUri] is used when kind == "tree"; [docs] when kind == "docs".
     */
    fun addDirectSite(
        context: Context,
        kind: String,
        treeUri: String,
        docs: List<DirectDoc>,
        rawName: String?
    ): Pair<Site?, String?> {
        ensureInit(context)
        synchronized(this) {
            if (kind == "tree" && treeUri.isEmpty()) return Pair(null, "没有收到文件夹授权")
            if (kind == "docs" && docs.isEmpty()) return Pair(null, "没有收到文件授权")
            val site = DirectSites.create(sites, rawName)
            val updated = sites + site
            Sites.save(storeFilePath!!, updated)
            sites = updated
            val source = if (kind == "tree") DirectSource(site.id, "tree", treeUri = treeUri) else DirectSource(site.id, "docs", docs = docs)
            directStore?.set(source)
            refreshMountsLocked()
            return Pair(site, null)
        }
    }

    private fun localIpsForTls(): List<String> {
        val out = LinkedHashSet<String>()
        out.add("127.0.0.1")
        for (iface in lanInterfaces()) out.add(iface.ip)
        return out.toList()
    }

    private fun buildMountsLocked(): List<SiteMount> {
        val out = ArrayList<Pair<SiteMount, Long>>()
        for (site in sites) {
            val content = try {
                contentForSiteLocked(site)
            } catch (_: Throwable) {
                null
            } ?: continue
            val opts = localStore?.siteOptions?.get(site.id) ?: SiteOptions()
            val entry = try {
                Sites.resolveEntry(site, content)
            } catch (_: Throwable) {
                null
            }
            val mount = SiteMount(site.id, site.slug, site.title, content, entry, site.entryDownload, site.dataEnabled, opts)
            out.add(Pair(mount, site.createdAt))
        }
        // Portal / site order: explicit order first, then creation time.
        return out.sortedWith(compareBy<Pair<SiteMount, Long>> { it.first.opts.order }.thenBy { it.second }).map { it.first }
    }

    private fun refreshMountsLocked() {
        val built = buildMountsLocked()
        server?.updateMounts(built)
        httpsServer?.updateMounts(built)
    }

    // ---------------------------------------------------------------------
    // AdminBackend: sites
    // ---------------------------------------------------------------------

    override fun version(): String = VERSION

    override fun sitesSnapshot(): List<Site> = sites

    override fun siteOrigin(id: String): String = if (directStore?.get(id) != null) "direct" else "imported"

    private fun validateSiteUpdate(
        site: Site,
        rawSlug: String?,
        rawTitle: String?,
        rawEntry: String?,
        entryDownload: Boolean?,
        dataEnabled: Boolean?
    ): Pair<Site?, String?> {
        val slug = Sites.normalizeSlug(rawSlug)
            ?: return Pair(null, "访问路径不合法：请使用 1–32 位小写字母、数字、- 或 _，以字母或数字开头，且不能使用 admin、api 等保留名")
        if (sites.any { it.id != site.id && it.slug == slug }) {
            return Pair(null, "访问路径 /$slug/ 已被其他站点使用")
        }
        val aliasClash = sites.any { other ->
            other.id != site.id && (localStore?.siteOptions?.get(other.id)?.aliases?.contains(slug) == true)
        }
        if (aliasClash) return Pair(null, "访问路径 /$slug/ 已被其他站点用作别名")
        val title = Sites.cleanTitle(rawTitle) ?: return Pair(null, "请填写站点名称（1–40 个字）")
        val rawEntryText = rawEntry?.trim().orEmpty().removePrefix("/")
        val entry: String? = if (rawEntryText.isEmpty()) {
            null
        } else {
            if (!NativeCore.isSafeRelativePath(rawEntryText)) {
                return Pair(null, "入口文件路径不合法，请选择站点目录内的文件")
            }
            val content = contentForSiteLocked(site)
                ?: return Pair(null, if (directStore?.get(site.id) != null) "站点文件授权不可用，请重新选择文件夹/文件" else "站点目录不存在")
            val stat = try {
                content.stat(rawEntryText)
            } catch (_: Throwable) {
                null
            }
            if (stat == null || stat.isDirectory) return Pair(null, "入口文件不存在：$rawEntryText")
            rawEntryText
        }
        return Pair(
            site.copy(
                slug = slug,
                title = title,
                entry = entry,
                entryDownload = entryDownload ?: site.entryDownload,
                dataEnabled = dataEnabled ?: site.dataEnabled
            ),
            null
        )
    }

    override fun updateSite(
        id: String,
        slug: String,
        title: String,
        entry: String?,
        entryDownload: Boolean?,
        dataEnabled: Boolean?
    ): String? {
        ensureInit(ctx())
        synchronized(this) {
            val current = sites.firstOrNull { it.id == id } ?: return "站点不存在或已被删除"
            val (updated, error) = validateSiteUpdate(current, slug, title, entry, entryDownload, dataEnabled)
            if (updated == null) return error ?: "站点设置不合法"
            val list = sites.map { if (it.id == id) updated else it }
            Sites.save(storeFilePath!!, list)
            sites = list
            refreshMountsLocked()
            return null
        }
    }

    override fun deleteSite(id: String): String? {
        ensureInit(ctx())
        synchronized(this) {
            val existing = sites.firstOrNull { it.id == id } ?: return "站点不存在或已被删除"
            val list = sites.filterNot { it.id == existing.id }
            Sites.save(storeFilePath!!, list)
            sites = list
            try {
                (sitesDirPath)?.let { File(it, id).deleteRecursively() }
            } catch (_: Throwable) {
            }
            try {
                directStore?.delete(id)
            } catch (_: Throwable) {
            }
            try {
                localStore?.onSiteDeleted(id)
            } catch (_: Throwable) {
            }
            refreshMountsLocked()
            return null
        }
    }

    override fun updateSiteOptions(id: String, opts: SiteOptions): String? {
        ensureInit(ctx())
        synchronized(this) {
            val existing = sites.firstOrNull { it.id == id } ?: return "站点不存在"
            if (opts.aliases.isNotEmpty()) {
                for (a in opts.aliases) {
                    if (a == existing.slug) return "别名不能和本站访问路径相同"
                    if (sites.any { it.id != id && it.slug == a }) return "别名 /$a/ 已被其他站点用作访问路径"
                    val clash = sites.any { other ->
                        other.id != id && localStore?.siteOptions?.get(other.id)?.aliases?.contains(a) == true
                    }
                    if (clash) return "别名 /$a/ 已被其他站点使用"
                }
            }
            for (d in opts.domains) {
                val clashDomain = sites.any { other ->
                    other.id != id && localStore?.siteOptions?.get(other.id)?.domains?.contains(d) == true
                }
                if (clashDomain) return "自定义域名 $d 已被其他站点使用"
            }
            localStore?.siteOptions?.set(id, opts)
            refreshMountsLocked()
            val rc = runningConfig
            if (rc != null && dnsPrefs().first) {
                try {
                    startDnsLocked(rc.bindIp)
                } catch (_: Throwable) {
                }
            }
            return null
        }
    }

    override fun moveSite(id: String, direction: Int): String? {
        ensureInit(ctx())
        synchronized(this) {
            val index = sites.indexOfFirst { it.id == id }
            if (index < 0) return "站点不存在"
            val target = index + direction
            if (target !in sites.indices) return if (direction < 0) "已经在最前面了" else "已经在最后面了"
            val list = sites.toMutableList()
            val tmp = list[index]
            list[index] = list[target]
            list[target] = tmp
            Sites.save(storeFilePath!!, list)
            sites = list
            refreshMountsLocked()
            return null
        }
    }

    override fun cloneSite(id: String): Pair<Site?, String?> {
        ensureInit(ctx())
        synchronized(this) {
            val existing = sites.firstOrNull { it.id == id } ?: return Pair(null, "站点不存在")
            if (directStore?.get(id) != null) {
                return Pair(null, "原地引用的站点不占用应用空间，也不支持直接复制；请用“复制导入”从原文件夹再导入一份")
            }
            val newId = Sites.newId(sites.map { it.id }.toSet())
            val newSlug = Sites.slugFromName(existing.slug + "-copy", sites.map { it.slug }.toSet())
            val newTitle = Sites.cleanTitle(existing.title + " 副本") ?: "站点副本"
            val src = File(sitesDirPath!!, existing.id)
            if (!src.isDirectory) return Pair(null, "站点目录不存在")
            val dst = File(sitesDirPath, newId)
            try {
                src.copyRecursively(dst, overwrite = true)
            } catch (t: Throwable) {
                try {
                    dst.deleteRecursively()
                } catch (_: Throwable) {
                }
                return Pair(null, "复制文件失败：${t.message ?: t.javaClass.simpleName}")
            }
            val created = Site(newId, newSlug, newTitle, existing.entry, System.currentTimeMillis(), existing.entryDownload, existing.dataEnabled)
            val list = sites + created
            Sites.save(storeFilePath!!, list)
            sites = list
            try {
                localStore?.siteOptions?.get(existing.id)?.let { localStore?.siteOptions?.set(newId, it.copy(order = it.order + 1)) }
            } catch (_: Throwable) {
            }
            refreshMountsLocked()
            return Pair(created, null)
        }
    }

    override fun refreshSite(id: String): String? {
        ensureInit(ctx())
        synchronized(this) {
            if (sites.none { it.id == id }) return "站点不存在"
            refreshMountsLocked()
            return null
        }
    }

    override fun batchSites(action: String, ids: List<String>): Pair<Int, String?> {
        ensureInit(ctx())
        synchronized(this) {
            var affected = 0
            when (action) {
                "enable", "disable" -> {
                    val enable = action == "enable"
                    for (id in ids) {
                        if (sites.none { it.id == id }) continue
                        val cur = localStore?.siteOptions?.get(id) ?: SiteOptions()
                        localStore?.siteOptions?.set(id, cur.copy(enabled = enable))
                        affected++
                    }
                }
                "delete" -> {
                    val removed = sites.filter { it.id in ids }
                    if (removed.isEmpty()) return Pair(0, "所选站点不存在或已被删除")
                    val list = sites.filterNot { it.id in ids }
                    Sites.save(storeFilePath!!, list)
                    sites = list
                    for (site in removed) {
                        try {
                            File(sitesDirPath!!, site.id).deleteRecursively()
                        } catch (_: Throwable) {
                        }
                        try {
                            directStore?.delete(site.id)
                        } catch (_: Throwable) {
                        }
                        try {
                            localStore?.onSiteDeleted(site.id)
                        } catch (_: Throwable) {
                        }
                        affected++
                    }
                }
                else -> return Pair(0, "批量操作不合法")
            }
            refreshMountsLocked()
            return Pair(affected, null)
        }
    }

    // ---------------------------------------------------------------------
    // AdminBackend: credentials
    // ---------------------------------------------------------------------

    override fun credentials(): AdminCredentials {
        val p = prefs()
        val savedUser = p.getString("admin_user", "admin")
        val user = if (adminUserError(savedUser) == null) savedUser!!.trim() else "admin"
        val existing = p.getString("admin_pass", null)
        val pass: String = if (!existing.isNullOrEmpty()) {
            existing
        } else {
            synchronized(this) {
                val again = p.getString("admin_pass", null)
                if (!again.isNullOrEmpty()) {
                    again
                } else {
                    val generated = generateAdminPassword()
                    p.edit().putString("admin_user", user).putString("admin_pass", generated).apply()
                    generated
                }
            }
        }
        return AdminCredentials(user, pass)
    }

    override fun importBuiltinSite(kind: String): Pair<Site?, String?> {
        ensureInit(ctx())
        return if (kind == "chat") importChatDemoSite(ctx()) else importDemoSite(ctx())
    }

    override fun nasEnabled(): Boolean = prefs().getBoolean("nas_enabled", false)

    override fun nasFolder(): File? {
        val c = appContext ?: return null
        val base = try { c.getExternalFilesDir(null) } catch (_: Throwable) { null } ?: c.filesDir
        val f = File(base, "NAS")
        try { f.mkdirs() } catch (_: Throwable) {}
        return f
    }

    override fun updateNasSettings(enabled: Boolean): String? {
        ensureInit(ctx())
        if (enabled) {
            val f = nasFolder() ?: return "无法创建 NAS 文件夹"
            if (!f.isDirectory) return "无法创建 NAS 文件夹：${f.absolutePath}"
        }
        prefs().edit().putBoolean("nas_enabled", enabled).apply()
        return null
    }

    override fun accountStore(): AccountStore? {
        val c = appContext ?: return null
        val existing = accountsRef
        if (existing != null) return existing
        return synchronized(this) {
            accountsRef ?: AccountStore(File(c.filesDir, "accounts.dat")).also { accountsRef = it }
        }
    }

    override fun updateCredentials(user: String, newPass: String): String? {
        adminUserError(user)?.let { return it }
        adminPasswordError(newPass)?.let { return it }
        val cleanUser = user.trim()
        val acct = accountStore()
        if (acct != null && acct.primaryRenameConflict(cleanUser) && !cleanUser.equals(credentials().user, ignoreCase = true)) {
            return "用户名「$cleanUser」已被其他后台账号使用，请先修改或删除该账号"
        }
        synchronized(this) {
            prefs().edit().putString("admin_user", cleanUser).putString("admin_pass", newPass).apply()
            try {
                acct?.syncPrimary(cleanUser, newPass)
            } catch (_: Throwable) {
            }
        }
        server?.clearAdminSessions()
        httpsServer?.clearAdminSessions()
        return null
    }

    /** App-side escape hatch: generates and saves a fresh password. */
    fun resetAdminPassword(): String {
        val generated = generateAdminPassword()
        synchronized(this) {
            prefs().edit().putString("admin_pass", generated).apply()
            try {
                accountsRef?.syncPrimary(credentials().user, generated)
            } catch (_: Throwable) {
            }
        }
        server?.clearAdminSessions()
        httpsServer?.clearAdminSessions()
        return generated
    }

    // ---------------------------------------------------------------------
    // AdminBackend: server settings
    // ---------------------------------------------------------------------

    override fun serverSnapshot(): AdminServerSnapshot {
        val p = prefs()
        val port = (p.getString("port", "8080")?.toIntOrNull() ?: 8080).let { if (it in 1024..65535) it else 8080 }
        val mode = p.getString("bind_mode", "auto") ?: "auto"
        val manual = p.getString("manual_ip", "") ?: ""
        val auto = p.getBoolean("auto_start", true)
        val ifaces = lanInterfaces()
        val bindIp = resolvedBindIp(mode, manual, ifaces) ?: "0.0.0.0"
        val rawTitle = p.getString("portal_title", "") ?: ""
        val title = if (rawTitle.isEmpty()) DEFAULT_PORTAL_TITLE else rawTitle
        val subtitle = p.getString("portal_subtitle", DEFAULT_PORTAL_SUBTITLE) ?: DEFAULT_PORTAL_SUBTITLE
        val portalEnabled = p.getBoolean("portal_enabled", true)
        val directoryListing = p.getBoolean("directory_listing", true)
        val rawMode = p.getString("visitor_mode", VISITOR_MODE_OPEN) ?: VISITOR_MODE_OPEN
        val visitorMode = if (isValidVisitorMode(rawMode)) rawMode else VISITOR_MODE_OPEN
        val rawLimit = p.getString("log_limit", DEFAULT_LOG_LIMIT.toString())?.toIntOrNull() ?: DEFAULT_LOG_LIMIT
        val logLimit = if (isValidLogLimit(rawLimit)) rawLimit else DEFAULT_LOG_LIMIT

        val rawStartup = p.getString("startup_mode", STARTUP_MODE_CONFIRM) ?: STARTUP_MODE_CONFIRM
        val startupMode = if (isValidStartupMode(rawStartup)) rawStartup else STARTUP_MODE_CONFIRM
        val httpsEnabled = p.getBoolean("https_enabled", false)
        val rawHttpsPort = p.getString("https_port", DEFAULT_HTTPS_PORT.toString())?.toIntOrNull() ?: DEFAULT_HTTPS_PORT
        val httpsPort = if (rawHttpsPort in 1024..65535) rawHttpsPort else DEFAULT_HTTPS_PORT
        val httpsRedirect = p.getBoolean("https_redirect", false)
        val customDomains = p.getString("custom_domains", "") ?: ""
        val announcement = cleanPortalLongText(p.getString("portal_announcement", "") ?: "", 200) ?: ""
        val footer = cleanPortalLongText(p.getString("portal_footer", "") ?: "", 80) ?: ""
        val rawTheme = p.getString("portal_theme", "green") ?: "green"
        val theme = if (isValidPortalTheme(rawTheme)) rawTheme else "green"
        val globalRate = (p.getString("global_rate_limit", "0")?.toIntOrNull() ?: 0).coerceIn(0, 600)
        val storeWrite = (p.getString("store_write_limit", "30")?.toIntOrNull() ?: 30).coerceIn(0, 600)
        val loginMax = (p.getString("login_max_fails", "5")?.toIntOrNull() ?: 5).coerceIn(3, 10)
        val loginLock = (p.getString("login_lock_minutes", "1")?.toIntOrNull() ?: 1).coerceIn(1, 30)
        val sessionTimeout = (p.getString("session_timeout_minutes", "720")?.toIntOrNull() ?: 720).coerceIn(15, 720)
        val frameProtect = p.getBoolean("frame_protect", true)
        val logKeepDays = (p.getString("log_keep_days", "0")?.toIntOrNull() ?: 0).coerceIn(0, 365)
        val speedtestEnabled = p.getBoolean("speedtest_enabled", false)
        val healthzEnabled = p.getBoolean("healthz_enabled", true)
        val workerThreads = (p.getString("worker_threads", "8")?.toIntOrNull() ?: 8).coerceIn(4, 32)
        val rateLimitExempt = p.getString("rate_limit_exempt", "") ?: ""
        val maxConnPerIp = (p.getString("max_conn_per_ip", "0")?.toIntOrNull() ?: 0).coerceIn(0, 64)
        val autoBanEnabled = p.getBoolean("auto_ban_enabled", false)
        val autoBanThreshold = (p.getString("auto_ban_threshold", "20")?.toIntOrNull() ?: 20).coerceIn(5, 200)
        val autoBanMinutes = (p.getString("auto_ban_minutes", "10")?.toIntOrNull() ?: 10).coerceIn(1, 1440)
        val dailyStopTime = p.getString("daily_stop_time", "") ?: ""
        val idleStopMinutes = (p.getString("idle_stop_minutes", "0")?.toIntOrNull() ?: 0).coerceIn(0, 1440)
        val lowSpaceMb = (p.getString("low_space_mb", "500")?.toIntOrNull() ?: 500).coerceIn(0, 102400)
        // ---- 2.5.0 ----
        val adminAllowlist = p.getString("admin_allowlist", "") ?: ""
        val globalMaintenance = p.getBoolean("global_maintenance", false)
        val globalMaintenanceMsg = p.getString("global_maintenance_msg", "") ?: ""
        val uaBlocklist = p.getString("ua_blocklist", "") ?: ""
        val bandwidthKbps = (p.getString("bandwidth_kbps", "0")?.toIntOrNull() ?: 0).coerceIn(0, 1000000)
        val dailyIpLimit = (p.getString("daily_ip_limit", "0")?.toIntOrNull() ?: 0).coerceIn(0, 1000000)
        val sensitiveGuard = p.getBoolean("sensitive_guard", true)
        val strictMethods = p.getBoolean("strict_methods", false)
        val globalHeaders = p.getString("global_headers", "") ?: ""
        val logNoUa = p.getBoolean("log_no_ua", false)
        val backupEnabled = p.getBoolean("backup_enabled", false)
        val backupTime = p.getString("backup_time", "03:00") ?: "03:00"
        val backupKeep = (p.getString("backup_keep", "7")?.toIntOrNull() ?: 7).coerceIn(1, 30)
        val portalAccent = p.getString("portal_accent", "") ?: ""

        return AdminServerSnapshot(
            VERSION, port, mode, bindIp, manual, auto, ifaces,
            title, subtitle, portalEnabled, directoryListing, visitorMode, logLimit,
            startupMode, httpsEnabled, httpsPort, httpsRedirect, customDomains,
            announcement, footer, theme, globalRate, storeWrite, loginMax, loginLock, sessionTimeout, frameProtect,
            logKeepDays, speedtestEnabled, healthzEnabled, workerThreads, rateLimitExempt, maxConnPerIp,
            autoBanEnabled, autoBanThreshold, autoBanMinutes, dailyStopTime, idleStopMinutes, lowSpaceMb,
            adminAllowlist, globalMaintenance, globalMaintenanceMsg, uaBlocklist, bandwidthKbps, dailyIpLimit,
            sensitiveGuard, strictMethods, globalHeaders, logNoUa, backupEnabled, backupTime, backupKeep, portalAccent
        )
    }

    override fun visitorMode(): String = serverSnapshot().visitorMode

    override fun portalConfig(): PortalConfig {
        val snap = serverSnapshot()
        return PortalConfig(
            snap.portalTitle, snap.portalSubtitle, snap.portalEnabled, snap.directoryListing,
            snap.portalAnnouncement, snap.portalFooter, snap.portalTheme, snap.portalAccent
        )
    }

    override fun directoryListingEnabled(): Boolean = prefs().getBoolean("directory_listing", true)

    override fun logLimit(): Int = serverSnapshot().logLimit

    override fun updateServerSettings(
        port: Int,
        bindMode: String,
        manualIp: String,
        autoStart: Boolean,
        portalTitle: String,
        portalSubtitle: String,
        portalEnabled: Boolean,
        directoryListing: Boolean,
        visitorMode: String,
        logLimit: Int
    ): AdminUpdateOutcome {
        if (port !in 1024..65535) return AdminUpdateOutcome(error = "端口请填写 1024–65535 之间的数字")
        val titleToSave = if (portalTitle.isBlank()) DEFAULT_PORTAL_TITLE else portalTitle.trim()
        cleanPortalTitle(titleToSave) ?: return AdminUpdateOutcome(error = "门户标题需为 1–40 个字符，且不能包含控制字符")
        val subtitleToSave = cleanPortalSubtitle(portalSubtitle)
            ?: return AdminUpdateOutcome(error = "门户副标题不能超过 80 个字符，且不能包含控制字符")
        if (!isValidVisitorMode(visitorMode)) return AdminUpdateOutcome(error = "访问模式不合法")
        if (!isValidLogLimit(logLimit)) return AdminUpdateOutcome(error = "访问日志保留条数需在 50–2000 之间")
        val ifaces = lanInterfaces()
        val manual = manualIp.trim()
        val bindIp: String = when {
            bindMode == "auto" -> "0.0.0.0"
            bindMode == "loopback" -> "127.0.0.1"
            bindMode.startsWith("iface:") -> {
                val name = bindMode.removePrefix("iface:")
                ifaces.firstOrNull { it.name == name }?.ip
                    ?: return AdminUpdateOutcome(error = "所选网卡当前不可用，请重新选择监听 IP（推荐“自动”）")
            }
            bindMode == "manual" -> {
                if (!isValidIpv4(manual)) {
                    return AdminUpdateOutcome(error = "请填写正确的 IPv4 地址，例如 192.168.1.23")
                }
                if (ifaces.none { it.ip == manual }) {
                    val available = if (ifaces.isEmpty()) "当前未检测到局域网网卡 IP，请先连接 Wi‑Fi"
                    else "可用地址：" + ifaces.joinToString("、") { it.ip }
                    return AdminUpdateOutcome(error = "这个 IP 不是本机当前网卡地址。$available")
                }
                manual
            }
            else -> return AdminUpdateOutcome(error = "监听方式不合法")
        }

        val snap = serverSnapshot()
        if (snap.httpsEnabled && snap.httpsPort == port) {
            return AdminUpdateOutcome(error = "HTTP 端口不能与 HTTPS 端口相同（HTTPS 当前为 ${snap.httpsPort}）")
        }

        val rc = runningConfig
        if (rc != null && (port != rc.port || bindIp != rc.bindIp)) {
            val probeError = probeBind(bindIp, port)
            if (probeError != null) return AdminUpdateOutcome(error = probeError)
        }

        val restart = rc != null && (rc.port != port || rc.bindIp != bindIp)
        // 2.3.0: startup_mode 由「启动方式」单独管理（高级设置 / App 三选一按钮保存），
        // 这里保存端口/门户等服务设置时不再改写它，只同步旧的 auto_start 兼容字段。
        prefs().edit()
            .putString("port", port.toString())
            .putString("bind_mode", bindMode)
            .putString("manual_ip", manual)
            .putBoolean("auto_start", startupMode() == STARTUP_MODE_AUTO)
            .putString("portal_title", titleToSave)
            .putString("portal_subtitle", subtitleToSave)
            .putBoolean("portal_enabled", portalEnabled)
            .putBoolean("directory_listing", directoryListing)
            .putString("visitor_mode", visitorMode)
            .putString("log_limit", logLimit.toString())
            .apply()

        val urls = adminUrls(port, bindMode, manual, ifaces)
        if (restart) scheduleRestart(750L)
        return AdminUpdateOutcome(error = null, restart = restart, urls = urls)
    }

    private fun probeBind(bindIp: String, port: Int): String? {
        return try {
            val probe = ServerSocket()
            try {
                probe.reuseAddress = true
                probe.bind(InetSocketAddress(InetAddress.getByName(bindIp), port), 1)
            } finally {
                try {
                    probe.close()
                } catch (_: Throwable) {
                }
            }
            null
        } catch (_: Throwable) {
            "无法监听 $bindIp:$port（端口可能已被占用），设置未保存"
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        mainHandler.postDelayed({
            val context = appContext ?: return@postDelayed
            val snap = serverSnapshot()
            val ifaces = lanInterfaces()
            val bindIp = resolvedBindIp(snap.bindMode, snap.manualIp, ifaces) ?: return@postDelayed
            val result = start(context, bindIp, snap.port)
            if (result.isSuccess) {
                startForegroundService(context, bindIp, snap.port)
            } else {
                try {
                    context.stopService(android.content.Intent(context, LanPageService::class.java))
                } catch (_: Throwable) {
                }
            }
        }, delayMs)
    }

    override fun updateVisitorMode(mode: String): String? {
        if (!isValidVisitorMode(mode)) return "访问模式不合法"
        prefs().edit().putString("visitor_mode", mode).apply()
        return null
    }

    override fun requestStop() {
        stopRequested = true
        mainHandler.postDelayed({
            val context = appContext ?: return@postDelayed
            stop()
            try {
                context.stopService(android.content.Intent(context, LanPageService::class.java))
            } catch (_: Throwable) {
            }
        }, 550L)
    }

    // ---------------------------------------------------------------------
    // AdminBackend: advanced settings & TLS
    // ---------------------------------------------------------------------

    private fun adminUrlsFor(snap: AdminServerSnapshot, https: Boolean): List<String> {
        val out = ArrayList<String>()
        out.addAll(adminUrls(snap.port, snap.bindMode, snap.manualIp, snap.ifaces))
        if (https && snap.httpsEnabled) {
            for (u in adminUrls(snap.httpsPort, snap.bindMode, snap.manualIp, snap.ifaces)) {
                out.add(u.replaceFirst("http://", "https://"))
            }
        }
        return out
    }

    override fun updateAdvancedSettings(settings: AdvancedSettings): AdminUpdateOutcome {
        ensureInit(ctx())
        synchronized(this) {
            val (checked, err) = validateAdvancedSettings(settings)
            if (checked == null) return AdminUpdateOutcome(error = err ?: "高级设置不合法")
            val snap = serverSnapshot()
            if (checked.httpsEnabled && checked.httpsPort == snap.port) {
                return AdminUpdateOutcome(error = "HTTPS 端口不能与 HTTP 端口（${snap.port}）相同")
            }
            val rc = runningConfig
            if (rc != null && checked.httpsEnabled) {
                val currentHttpsPort = if (snap.httpsEnabled) snap.httpsPort else 0
                if (checked.httpsPort != currentHttpsPort) {
                    val probeError = probeBind(snap.bindIp, checked.httpsPort)
                    if (probeError != null) return AdminUpdateOutcome(error = "HTTPS $probeError")
                }
            }
            if (checked.httpsEnabled && tlsIdentity == null) {
                val created = TlsSupport.generateRootIdentity(TlsSupport.dnsNamesFor(checked.customDomains), localIpsForTls())
                saveTlsLocked(created)
            } else if (checked.customDomains != snap.customDomains && tlsIdentity != null) {
                val resigned = TlsSupport.resignServer(tlsIdentity!!, TlsSupport.dnsNamesFor(checked.customDomains), localIpsForTls())
                saveTlsLocked(resigned)
            }
            prefs().edit()
                .putString("startup_mode", checked.startupMode)
                .putBoolean("https_enabled", checked.httpsEnabled)
                .putString("https_port", checked.httpsPort.toString())
                .putBoolean("https_redirect", checked.httpsRedirect)
                .putString("custom_domains", checked.customDomains)
                .putString("portal_announcement", checked.portalAnnouncement)
                .putString("portal_footer", checked.portalFooter)
                .putString("portal_theme", checked.portalTheme)
                .putString("global_rate_limit", checked.globalRateLimit.toString())
                .putString("store_write_limit", checked.storeWriteLimit.toString())
                .putString("login_max_fails", checked.loginMaxFails.toString())
                .putString("login_lock_minutes", checked.loginLockMinutes.toString())
                .putString("session_timeout_minutes", checked.sessionTimeoutMinutes.toString())
                .putBoolean("frame_protect", checked.frameProtect)
                .putString("log_keep_days", checked.logKeepDays.toString())
                .putBoolean("speedtest_enabled", checked.speedtestEnabled)
                .putBoolean("healthz_enabled", checked.healthzEnabled)
                .putString("worker_threads", checked.workerThreads.toString())
                .putString("rate_limit_exempt", checked.rateLimitExempt)
                .putString("max_conn_per_ip", checked.maxConnPerIp.toString())
                .putBoolean("auto_ban_enabled", checked.autoBanEnabled)
                .putString("auto_ban_threshold", checked.autoBanThreshold.toString())
                .putString("auto_ban_minutes", checked.autoBanMinutes.toString())
                .putString("daily_stop_time", checked.dailyStopTime)
                .putString("idle_stop_minutes", checked.idleStopMinutes.toString())
                .putString("low_space_mb", checked.lowSpaceMb.toString())
                // ---- 2.5.0 ----
                .putString("admin_allowlist", checked.adminAllowlist)
                .putBoolean("global_maintenance", checked.globalMaintenance)
                .putString("global_maintenance_msg", checked.globalMaintenanceMsg)
                .putString("ua_blocklist", checked.uaBlocklist)
                .putString("bandwidth_kbps", checked.bandwidthKbps.toString())
                .putString("daily_ip_limit", checked.dailyIpLimit.toString())
                .putBoolean("sensitive_guard", checked.sensitiveGuard)
                .putBoolean("strict_methods", checked.strictMethods)
                .putString("global_headers", checked.globalHeaders)
                .putBoolean("log_no_ua", checked.logNoUa)
                .putBoolean("backup_enabled", checked.backupEnabled)
                .putString("backup_time", checked.backupTime.ifEmpty { "03:00" })
                .putString("backup_keep", checked.backupKeep.toString())
                .putString("portal_accent", checked.portalAccent)
                .apply()
            val restart = rc != null && (
                checked.httpsEnabled != snap.httpsEnabled ||
                    checked.httpsPort != snap.httpsPort ||
                    checked.httpsRedirect != snap.httpsRedirect ||
                    checked.customDomains != snap.customDomains ||
                    checked.workerThreads != snap.workerThreads
                )
            if (restart) scheduleRestart(750L)
            val newSnap = serverSnapshot()
            return AdminUpdateOutcome(error = null, restart = restart, urls = adminUrlsFor(newSnap, true))
        }
    }

    override fun resetAdvancedSettings(): AdminUpdateOutcome {
        ensureInit(ctx())
        synchronized(this) {
            prefs().edit()
                .putString("startup_mode", STARTUP_MODE_CONFIRM)
                .putBoolean("https_enabled", false)
                .putString("https_port", DEFAULT_HTTPS_PORT.toString())
                .putBoolean("https_redirect", false)
                .putString("custom_domains", "")
                .putString("portal_announcement", "")
                .putString("portal_footer", "")
                .putString("portal_theme", "green")
                .putString("global_rate_limit", "0")
                .putString("store_write_limit", "30")
                .putString("login_max_fails", "5")
                .putString("login_lock_minutes", "1")
                .putString("session_timeout_minutes", "720")
                .putBoolean("frame_protect", true)
                .putString("log_keep_days", "0")
                .putBoolean("speedtest_enabled", false)
                .putBoolean("healthz_enabled", true)
                .putString("worker_threads", "8")
                .putString("rate_limit_exempt", "")
                .putString("max_conn_per_ip", "0")
                .putBoolean("auto_ban_enabled", false)
                .putString("auto_ban_threshold", "20")
                .putString("auto_ban_minutes", "10")
                .putString("daily_stop_time", "")
                .putString("idle_stop_minutes", "0")
                .putString("low_space_mb", "500")
                // ---- 2.5.0 ----
                .putString("admin_allowlist", "")
                .putBoolean("global_maintenance", false)
                .putString("global_maintenance_msg", "")
                .putString("ua_blocklist", "")
                .putString("bandwidth_kbps", "0")
                .putString("daily_ip_limit", "0")
                .putBoolean("sensitive_guard", true)
                .putBoolean("strict_methods", false)
                .putString("global_headers", "")
                .putBoolean("log_no_ua", false)
                .putBoolean("backup_enabled", false)
                .putString("backup_time", "03:00")
                .putString("backup_keep", "7")
                .putString("portal_accent", "")
                // ---- 2.5.1 ----
                .putBoolean("dns_enabled", false)
                .putString("dns_port", DnsRules.DEFAULT_PORT.toString())
                .putString("dns_upstream", DnsRules.DEFAULT_UPSTREAM)
                // ---- 0.0.2 防火墙 ----
                .putBoolean("firewall_enabled", true)
                .putString("firewall_requests_10s", "240")
                .putString("firewall_conns_10s", "120")
                .putString("firewall_max_conn_total", "512")
                .putString("firewall_ban_minutes", "10")
                .apply()
            val restart = isRunning()
            if (restart) scheduleRestart(750L)
            return AdminUpdateOutcome(error = null, restart = restart, urls = adminUrlsFor(serverSnapshot(), true))
        }
    }

    private fun saveTlsLocked(identity: TlsIdentity) {
        tlsIdentity = identity
        try {
            tlsDirPath?.let { TlsSupport.save(it, identity) }
        } catch (_: Throwable) {
        }
    }

    override fun regenerateTls(resetRoot: Boolean): AdminUpdateOutcome {
        ensureInit(ctx())
        synchronized(this) {
            try {
                val domains = prefs().getString("custom_domains", "") ?: ""
                val dns = TlsSupport.dnsNamesFor(domains)
                val ips = localIpsForTls()
                val existing = tlsIdentity
                val next = if (resetRoot || existing == null) {
                    TlsSupport.generateRootIdentity(dns, ips)
                } else {
                    TlsSupport.resignServer(existing, dns, ips)
                }
                saveTlsLocked(next)
                val restart = isRunning()
                if (restart) scheduleRestart(750L)
                return AdminUpdateOutcome(error = null, restart = restart, urls = adminUrlsFor(serverSnapshot(), true))
            } catch (t: Throwable) {
                return AdminUpdateOutcome(error = "生成证书失败：${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    override fun caCertPem(): String {
        val id = tlsIdentity ?: return ""
        return try {
            TlsSupport.pem("CERTIFICATE", id.caCertDer)
        } catch (_: Throwable) {
            ""
        }
    }

    override fun tlsInfo(): TlsCertInfo? = try {
        tlsIdentity?.let { TlsSupport.info(it) }
    } catch (_: Throwable) {
        null
    }

    override fun httpsPort(): Int = serverSnapshot().httpsPort

    override fun httpsActive(): Boolean = httpsServer != null

    override fun httpsRedirectPort(): Int {
        val snap = serverSnapshot()
        return if (snap.httpsEnabled && snap.httpsRedirect) snap.httpsPort else 0
    }

    override fun globalRateLimit(): Int = serverSnapshot().globalRateLimit

    override fun storeWriteLimit(): Int = serverSnapshot().storeWriteLimit

    override fun loginMaxFails(): Int = serverSnapshot().loginMaxFails

    override fun loginLockMinutes(): Int = serverSnapshot().loginLockMinutes

    override fun sessionTimeoutMinutes(): Int = serverSnapshot().sessionTimeoutMinutes

    override fun frameProtect(): Boolean = prefs().getBoolean("frame_protect", true)

    /** App-side convenience: change the startup mode from the main screen spinner. */
    fun setStartupMode(mode: String) {
        if (!isValidStartupMode(mode)) return
        prefs().edit().putString("startup_mode", mode).apply()
    }

    fun startupMode(): String = serverSnapshot().startupMode

    // ---------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------

    fun isRunning(): Boolean = server != null && runningConfig != null

    fun runningHttpsPort(): Int {
        val s = httpsServer ?: return 0
        return try {
            s.boundPort
        } catch (_: Throwable) {
            0
        }
    }

    // ---- 0.0.2 防火墙配置 ----
    override fun firewallConfig(): FirewallConfig {
        ensureInit(ctx())
        val p = prefs()
        return FirewallConfig(
            enabled = p.getBoolean("firewall_enabled", true),
            perIpRequestsPer10s = (p.getString("firewall_requests_10s", "240")?.toIntOrNull() ?: 240).coerceIn(20, 5000),
            perIpConnectionsPer10s = (p.getString("firewall_conns_10s", "120")?.toIntOrNull() ?: 120).coerceIn(10, 2000),
            maxTotalConnections = (p.getString("firewall_max_conn_total", "512")?.toIntOrNull() ?: 512).coerceIn(32, 4096),
            banMinutes = (p.getString("firewall_ban_minutes", "10")?.toIntOrNull() ?: 10).coerceIn(1, 1440)
        )
    }

    override fun updateFirewallConfig(config: FirewallConfig): AdminUpdateOutcome {
        ensureInit(ctx())
        synchronized(this) {
            val err = Firewall.validateConfig(config)
            if (err != null) return AdminUpdateOutcome(error = err)
            prefs().edit()
                .putBoolean("firewall_enabled", config.enabled)
                .putString("firewall_requests_10s", config.perIpRequestsPer10s.toString())
                .putString("firewall_conns_10s", config.perIpConnectionsPer10s.toString())
                .putString("firewall_max_conn_total", config.maxTotalConnections.toString())
                .putString("firewall_ban_minutes", config.banMinutes.toString())
                .apply()
            return AdminUpdateOutcome(error = null, restart = false, urls = adminUrlsFor(serverSnapshot(), true))
        }
    }

    // ---- 2.4.0 AdminBackend getters ----
    override fun logKeepDays(): Int = serverSnapshot().logKeepDays
    override fun speedtestEnabled(): Boolean = serverSnapshot().speedtestEnabled
    override fun healthzEnabled(): Boolean = serverSnapshot().healthzEnabled
    override fun workerThreads(): Int = serverSnapshot().workerThreads
    override fun rateLimitExempt(): String = serverSnapshot().rateLimitExempt
    override fun maxConnPerIp(): Int = serverSnapshot().maxConnPerIp
    override fun autoBanEnabled(): Boolean = serverSnapshot().autoBanEnabled
    override fun autoBanThreshold(): Int = serverSnapshot().autoBanThreshold
    override fun autoBanMinutes(): Int = serverSnapshot().autoBanMinutes
    override fun dailyStopTime(): String = serverSnapshot().dailyStopTime
    override fun idleStopMinutes(): Int = serverSnapshot().idleStopMinutes
    override fun lowSpaceMb(): Int = serverSnapshot().lowSpaceMb

    override fun deviceInfo(): DeviceInfo {
        var batteryPercent = -1
        var charging = false
        var diskFree = 0L
        var diskTotal = 0L
        var storagePath = ""
        try {
            val c = ctx()
            val bm = c.getSystemService(Context.BATTERY_SERVICE) as? android.os.BatteryManager
            if (bm != null) {
                val level = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
                if (level in 0..100) batteryPercent = level
                try {
                    charging = bm.isCharging
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
        try {
            val dir = ctx().filesDir
            storagePath = dir.absolutePath
            val sf = android.os.StatFs(dir.absolutePath)
            diskFree = if (android.os.Build.VERSION.SDK_INT >= 18) sf.availableBytes else sf.availableBlocks.toLong() * sf.blockSize.toLong()
            diskTotal = if (android.os.Build.VERSION.SDK_INT >= 18) sf.totalBytes else sf.blockCount.toLong() * sf.blockSize.toLong()
        } catch (_: Throwable) {
        }
        return DeviceInfo(batteryPercent, charging, diskFree, diskTotal, storagePath, NativeCore.available)
    }

    @Volatile private var stopRequested = false
    @Volatile private var lastDailyStopDate = ""
    private var stopWatcher: Thread? = null

    private fun startStopWatcher() {
        try {
            stopWatcher?.interrupt()
        } catch (_: Throwable) {
        }
        val t = Thread {
            while (!stopRequested && isRunning()) {
                try {
                    Thread.sleep(15_000L)
                } catch (_: InterruptedException) {
                    break
                }
                if (stopRequested || !isRunning()) break
                try {
                    val now = System.currentTimeMillis()
                    val daily = dailyStopTime()
                    if (daily.length == 5 && daily[2] == ':') {
                        val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT).format(java.util.Date(now))
                        val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).format(java.util.Date(now))
                        if (fmt == daily && day != lastDailyStopDate) {
                            lastDailyStopDate = day
                            localStore?.audit?.add("app", "定时停止服务", "到达每日停止时间 $daily")
                            requestStop()
                            break
                        }
                    }
                    val idle = idleStopMinutes()
                    if (idle > 0) {
                        val last = server?.lastRequestAtMs ?: now
                        if (now - last >= idle.toLong() * 60_000L) {
                            localStore?.audit?.add("app", "空闲停止服务", "超过 $idle 分钟没有访问，自动停止")
                            requestStop()
                            break
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        }
        t.isDaemon = true
        t.name = "lanpage-stop-watcher"
        stopWatcher = t
        t.start()
    }

    fun start(context: Context, bindIp: String, port: Int): Result<RunningConfig> {
        ensureInit(context)
        stop()
        val snap = serverSnapshot()
        if (snap.httpsEnabled && snap.httpsPort == port) {
            return Result.failure(IllegalStateException("HTTPS 端口（${snap.httpsPort}）不能与 HTTP 端口相同"))
        }
        val mounts = synchronized(this) { buildMountsLocked() }
        val workers = snap.workerThreads.coerceIn(4, 32)
        val httpInstance = HttpServer(loadAdminAssets(context), this, snap.portalTitle, localStore, null)
        httpInstance.updateMounts(mounts)
        var httpsInstance: HttpServer? = null
        stopRequested = false
        try {
            httpInstance.start(bindIp, port, workers)
            if (snap.httpsEnabled) {
                if (tlsIdentity == null) {
                    val created = TlsSupport.generateRootIdentity(TlsSupport.dnsNamesFor(snap.customDomains), localIpsForTls())
                    saveTlsLocked(created)
                }
                val tls = tlsIdentity
                if (tls == null) {
                    httpInstance.stop()
                    return Result.failure(IllegalStateException("HTTPS 证书不可用"))
                }
                val https = HttpServer(loadAdminAssets(context), this, snap.portalTitle, localStore, tls)
                https.updateMounts(mounts)
                https.start(bindIp, snap.httpsPort, workers)
                httpsInstance = https
            }
            server = httpInstance
            httpsServer = httpsInstance
            val config = RunningConfig(bindIp, port)
            runningConfig = config
            startDnsLocked(bindIp)
            try {
                localStore?.audit?.add("app", "启动服务", "监听 $bindIp:$port" + (if (httpsInstance != null) " / HTTPS ${snap.httpsPort}" else "") + (if (dnsServer != null) " / 本地 DNS :${dnsServer?.boundPort}" else ""))
            } catch (_: Throwable) {
            }
            startStopWatcher()
            return Result.success(config)
        } catch (t: Throwable) {
            stopDnsLocked()
            try {
                httpsInstance?.stop()
            } catch (_: Throwable) {
            }
            try {
                httpInstance.stop()
            } catch (_: Throwable) {
            }
            return Result.failure(t)
        }
    }

    fun stop() {
        stopRequested = true
        val wasRunning = isRunning()
        stopDnsLocked()
        val oldHttps = httpsServer
        val old = server
        httpsServer = null
        server = null
        runningConfig = null
        try {
            oldHttps?.stop()
        } catch (_: Throwable) {
        }
        try {
            old?.stop()
        } catch (_: Throwable) {
        }
        if (wasRunning) {
            try {
                localStore?.audit?.add("app", "停止服务", "已停止局域网共享")
            } catch (_: Throwable) {
            }
        }
    }

    // ---------------------------------------------------------------------
    // 2.5.1: built-in local DNS responder (custom domains -> this phone's IP)
    // ---------------------------------------------------------------------

    private fun dnsPrefs(): Triple<Boolean, Int, String> {
        val p = prefs()
        val enabled = p.getBoolean("dns_enabled", false)
        val port = (p.getString("dns_port", DnsRules.DEFAULT_PORT.toString())?.toIntOrNull() ?: DnsRules.DEFAULT_PORT)
            .let { if (DnsRules.isPortNumber(it)) it else DnsRules.DEFAULT_PORT }
        val upstream = p.getString("dns_upstream", DnsRules.DEFAULT_UPSTREAM) ?: DnsRules.DEFAULT_UPSTREAM
        return Triple(enabled, port, upstream)
    }

    private fun localDnsNames(customDomains: String): List<String> {
        val out = LinkedHashSet<String>()
        out.addAll(DnsRules.cleanCustomDomains(customDomains))
        out.addAll(DnsRules.LOCAL_NAMES)
        // 2.9.0: 每个站点自定义的域名也纳入内置 DNS 解析（通配符域名不做 A 记录）。
        try {
            for (o in localStore?.siteOptions?.all()?.values ?: emptyList()) {
                for (d in o.domains) {
                    if (!d.startsWith("*.") && d.isNotBlank()) out.add(d.lowercase())
                }
            }
        } catch (_: Throwable) {
        }
        return out.toList()
    }

    private fun stopDnsLocked() {
        val old = dnsServer
        dnsServer = null
        try {
            old?.stop()
        } catch (_: Throwable) {
        }
    }

    /** Starts the DNS responder when enabled; failures are recorded in [dnsError] and never block HTTP startup. */
    private fun startDnsLocked(bindIp: String) {
        stopDnsLocked()
        dnsError = ""
        val (enabled, port, upstreamRaw) = dnsPrefs()
        if (!enabled) return
        val (ups, upErr) = DnsRules.parseUpstreams(upstreamRaw)
        if (ups == null) {
            dnsError = upErr ?: "上游 DNS 不合法"
            return
        }
        val names = localDnsNames(prefs().getString("custom_domains", "") ?: "")
        val listen = if (bindIp == "loopback") "127.0.0.1" else if (bindIp.isBlank()) "0.0.0.0" else bindIp
        try {
            val server = LocalDnsServer(listen, port, names, ups) {
                val ifaces = lanInterfaces()
                preferredLan(ifaces)?.ip ?: ifaces.firstOrNull()?.ip
            }
            server.start()
            dnsServer = server
            dnsListenIp = listen
        } catch (t: Throwable) {
            val msg = t.message ?: t.javaClass.simpleName
            dnsError = "无法监听 UDP $port 端口：$msg（可能被其他应用占用，或系统限制 1024 以下端口；标准 DNS 端口为 53）"
        }
    }

    override fun updateDnsSettings(enabled: Boolean, port: Int, upstream: String): AdminUpdateOutcome {
        ensureInit(ctx())
        if (!DnsRules.isPortNumber(port)) return AdminUpdateOutcome(error = "DNS 端口请填写 1–65535 之间的数字")
        val (ups, upErr) = DnsRules.parseUpstreams(upstream)
        if (ups == null) return AdminUpdateOutcome(error = upErr ?: "上游 DNS 不合法")
        val cleanUpstream = ups.joinToString(", ")
        prefs().edit()
            .putBoolean("dns_enabled", enabled)
            .putString("dns_port", port.toString())
            .putString("dns_upstream", cleanUpstream)
            .apply()
        synchronized(this) {
            val rc = runningConfig
            if (rc != null) {
                // DNS only: restart the responder in place, the HTTP/HTTPS listeners stay untouched.
                startDnsLocked(rc.bindIp)
            } else {
                dnsError = ""
            }
        }
        return AdminUpdateOutcome(error = null, restart = false, urls = emptyList())
    }

    override fun dnsStatus(): DnsStatus {
        if (appContext == null) return DnsStatus()
        ensureInit(ctx())
        val (enabled, port, upstream) = dnsPrefs()
        val running = dnsServer
        if (running != null) {
            val st = running.stats()
            return st.copy(enabled = enabled, error = dnsError)
        }
        val names = localDnsNames(prefs().getString("custom_domains", "") ?: "")
        val ifaces = try {
            lanInterfaces()
        } catch (_: Throwable) {
            emptyList()
        }
        val ip = preferredLan(ifaces)?.ip ?: ifaces.firstOrNull()?.ip ?: ""
        return DnsStatus(
            enabled = enabled,
            running = false,
            port = port,
            upstream = upstream,
            error = if (enabled) dnsError.ifBlank { if (isRunning()) "" else "服务未启动" } else "",
            names = names,
            ip = ip
        )
    }

    // ---------------------------------------------------------------------
    // 2.6.0: one-click deployment to GitHub Pages (used by both the web admin
    // API and the native App UI)
    // ---------------------------------------------------------------------

    override fun deployManager(): DeployManager? {
        if (appContext != null) ensureInit(ctx())
        return deployMgr
    }

    /** Runs a full GitHub Pages deploy for [siteId] on the calling (background) thread. */
    fun deploySiteToGitHub(
        siteId: String,
        repoName: String,
        privateRepo: Boolean,
        commitMessage: String = "",
        onProgress: ((String) -> Unit)? = null
    ): DeployOutcome = deploySiteTo(DeployProviders.GITHUB, siteId, repoName, privateRepo, commitMessage, onProgress)

    /** 2.7.0: deploy a local site to any connected provider (github / cloudflare / netlify). */
    fun deploySiteTo(
        provider: String,
        siteId: String,
        targetName: String,
        privateRepo: Boolean = false,
        commitMessage: String = "",
        onProgress: ((String) -> Unit)? = null
    ): DeployOutcome {
        ensureInit(ctx())
        val mgr = deployMgr ?: return DeployOutcome(false, error = "部署模块不可用")
        val site: Site
        val content: SiteContent
        synchronized(this) {
            site = sites.firstOrNull { it.id == siteId } ?: return DeployOutcome(false, error = "站点不存在或已被删除")
            content = try {
                contentForSiteLocked(site)
            } catch (_: Throwable) {
                null
            } ?: return DeployOutcome(false, error = "站点文件不可用（原地引用授权可能已失效，请重新选择文件夹/文件）")
        }
        if (!content.available) return DeployOutcome(false, error = "站点文件当前不可用，请检查原文件夹是否还在")
        return mgr.deploySite(site, content, provider, targetName, privateRepo, commitMessage, onProgress = onProgress)
    }

    override fun connectDeployAccount(provider: String, token: String, accountId: String): DeployOutcome {
        ensureInit(ctx())
        val mgr = deployMgr ?: return DeployOutcome(false, error = "部署模块不可用")
        return mgr.connect(provider, token, accountId)
    }

    override fun disconnectDeployAccount(provider: String) {
        ensureInit(ctx())
        deployMgr?.disconnect(provider)
    }

    /** 2.5.1: DER bytes of the local root CA for one-tap installation via KeyChain. */
    fun caCertDer(): ByteArray? {
        if (appContext == null) return null
        ensureInit(ctx())
        return tlsIdentity?.caCertDer
    }

    fun startForegroundService(context: Context, bindIp: String, port: Int): Boolean {
        return try {
            val ip = if (bindIp == "0.0.0.0") {
                preferredLan(lanInterfaces())?.ip ?: "127.0.0.1"
            } else bindIp
            var url = "http://$ip:$port"
            val hp = runningHttpsPort()
            if (hp > 0) url += " · https://$ip:$hp"
            I18n.ensureAndroid(context)
            val intent = android.content.Intent(context, LanPageService::class.java).apply {
                action = LanPageService.ACTION_START
                putExtra(LanPageService.EXTRA_TITLE, I18n.tr("轻页正在共享局域网网页"))
                putExtra(LanPageService.EXTRA_CONTENT, I18n.tr("$url · 点按打开应用"))
            }
            context.startForegroundService(intent)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun loadAdminAssets(context: Context): AdminAssets? {
        assetsCache?.let { return it }
        if (assetsTried) return null
        synchronized(this) {
            if (assetsTried) return assetsCache
            assetsTried = true
            assetsCache = try {
                val am = context.applicationContext.assets
                fun read(name: String): String =
                    am.open("admin/$name").bufferedReader(Charsets.UTF_8).use { it.readText() }
                fun readOpt(name: String): String = try { read(name) } catch (_: Throwable) { "" }
                AdminAssets(
                    read("index.html"), read("style.css"), read("app.js"),
                    readOpt("viewer.js"), readOpt("viewer.css"),
                    readOpt("nas.html"), readOpt("nas.css"), readOpt("nas.js"),
                    readOpt("i18n.js")
                )
            } catch (_: Throwable) {
                null
            }
        }
        return assetsCache
    }
}