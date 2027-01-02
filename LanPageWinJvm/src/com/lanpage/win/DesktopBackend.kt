package com.lanpage.win

import com.lanpage.app.AccountStore
import com.lanpage.app.AdminAssets
import com.lanpage.app.AdminBackend
import com.lanpage.app.AdminCredentials
import com.lanpage.app.AdminServerSnapshot
import com.lanpage.app.AdminUpdateOutcome
import com.lanpage.app.AdvancedSettings
import com.lanpage.app.DEFAULT_HTTPS_PORT
import com.lanpage.app.DEFAULT_LOG_LIMIT
import com.lanpage.app.DEFAULT_PORTAL_SUBTITLE
import com.lanpage.app.DEFAULT_PORTAL_TITLE
import com.lanpage.app.DeployManager
import com.lanpage.app.DeployOutcome
import com.lanpage.app.DnsRules
import com.lanpage.app.LocalDnsServer
import com.lanpage.app.DeviceInfo
import com.lanpage.app.DnsStatus
import com.lanpage.app.FileContent
import com.lanpage.app.DirectFolderContent
import com.lanpage.app.SingleFileContent
import com.lanpage.app.PublishOutcome
import com.lanpage.app.DownloadSettings
import java.nio.file.Files
import com.lanpage.app.Firewall
import com.lanpage.app.FirewallConfig
import com.lanpage.app.HttpServer
import com.lanpage.app.LocalStore
import com.lanpage.app.PortalConfig
import com.lanpage.app.STARTUP_MODE_AUTO
import com.lanpage.app.STARTUP_MODE_CONFIRM
import com.lanpage.app.Site
import com.lanpage.app.SiteContent
import com.lanpage.app.SiteMount
import com.lanpage.app.SiteOptions
import com.lanpage.app.SiteOptionsRules
import com.lanpage.app.Sites
import com.lanpage.app.TlsCertInfo
import com.lanpage.app.TlsIdentity
import com.lanpage.app.TlsSupport
import com.lanpage.app.VISITOR_MODE_OPEN
import com.lanpage.app.adminPasswordError
import com.lanpage.app.adminUrls
import com.lanpage.app.adminUserError
import com.lanpage.app.cleanPortalLongText
import com.lanpage.app.cleanPortalSubtitle
import com.lanpage.app.cleanPortalTitle
import com.lanpage.app.generateAdminPassword
import com.lanpage.app.isValidIpv4
import com.lanpage.app.isValidLogLimit
import com.lanpage.app.isValidPortalTheme
import com.lanpage.app.isValidStartupMode
import com.lanpage.app.isValidVisitorMode
import com.lanpage.app.lanInterfaces
import com.lanpage.app.resolvedBindIp
import com.lanpage.app.validateAdvancedSettings
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.Properties
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 轻页 LanPage Windows 版（1.0.0）的桌面后端。
 *
 * 复用 Android 版 2.7.1 的纯 JVM 服务端内核（HttpServer / LocalStore / Sites / WebPages / SiteOptions /
 * SiteGateLog / TlsSupport / AdminJson…）和同一套网页管理后台（assets/admin/index.html|app.js|style.css），
 * 只在「设置持久化、站点目录来源、进程生命周期」这几处换成桌面实现：
 *  - 设置保存在 <dataDir>/settings.properties；
 *  - 站点由 exe 旁边的「网站」文件夹（或命令行传入的文件夹）镜像导入到 <dataDir>/sites/<id>/；
 *  - 默认监听 80 端口，手机/电脑直接输入 http://IP 即可访问，无需端口号；
 *  - 2.8.0：与手机版 2.7.1 功能持平 —— 一键部署（GitHub Pages / Cloudflare Pages / Netlify，
 *    使用共享内核里纯 JVM 的 DeployManager，数据存 <dataDir>/deploy）和本地 DNS 响应器
 *    （共享内核 LocalDnsServer）都已接入。
 */
class DesktopBackend(val homeDir: File, val dataDir: File) : AdminBackend {

    companion object {
        /** 服务端内核版本（与 Android 3.6.0 同源）。 */
        const val KERNEL_VERSION = "0.0.2"
        const val APP_VERSION = "0.0.2"
        const val DEFAULT_PORT = 80
        const val MIN_PORT = 1
        const val MAX_PORT = 65535
        const val DEPLOY_UNAVAILABLE = "部署模块不可用：无法写入数据目录（请检查 LanPage数据 文件夹权限或磁盘空间）"
        const val APP_NAME = "轻页 LanPage"
    }

    data class RunningConfig(val bindIp: String, val port: Int)

    private val lock = Any()
    private val prefsFile = File(dataDir, "settings.properties")
    private val props = Properties()
    private val syncFile = File(dataDir, "sync.properties")
    private val syncProps = Properties()
    /** 3.6.0: siteId -> original file/folder path for in-place desktop sites. */
    private val directFile = File(dataDir, "direct.properties")
    private val directTargets = LinkedHashMap<String, String>()

    val sitesDir: File = Sites.sitesDir(dataDir)
    private val storeFile: File = Sites.storeFile(dataDir)
    private val tlsDir: File = File(dataDir, "tls").apply { mkdirs() }
    private val localStore = LocalStore(dataDir)

    /** 2.8.0：一键部署管理器（与手机版同一个实现，纯 JVM）。 */
    private val deployMgr: DeployManager? = try {
        DeployManager(File(dataDir, "deploy"))
    } catch (_: Throwable) {
        null
    }

    /** 2.8.0：内置本地 DNS 响应器（与手机版同一个实现）。 */
    @Volatile
    private var dnsServer: LocalDnsServer? = null
    private val accountsStore: AccountStore by lazy { AccountStore(File(dataDir, "accounts.dat")) }
    @Volatile
    private var dnsError: String = ""
    @Volatile
    private var dnsListenIp: String = "0.0.0.0"

    @Volatile
    private var sites: List<Site> = emptyList()

    @Volatile
    private var tlsIdentity: TlsIdentity? = null

    @Volatile
    private var server: HttpServer? = null

    @Volatile
    private var httpsServer: HttpServer? = null

    @Volatile
    var runningConfig: RunningConfig? = null
        private set

    private val adminAssets: AdminAssets? = loadAssets()

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "lanpage-scheduler").apply { isDaemon = true }
    }

    @Volatile
    private var stopRequested = false
    @Volatile
    private var lastDailyStopDate = ""
    private var stopWatcher: Thread? = null

    /** 后台点了「停止服务」后由 Main 注入的退出动作（默认直接退出进程）。 */
    @Volatile
    var onExitRequested: (() -> Unit)? = null

    init {
        dataDir.mkdirs()
        sitesDir.mkdirs()
        tlsDir.mkdirs()
        loadProps()
        loadSyncProps()
        loadDirectTargets()
        sites = Sites.loadOrMigrate(dataDir)
        cleanupOrphansAsync()
        try {
            val loaded = TlsSupport.load(tlsDir)
            if (loaded != null) {
                val dns = TlsSupport.dnsNamesFor(s("custom_domains", ""))
                val ips = localIpsForTls()
                if (TlsSupport.needsResign(loaded, dns, ips)) {
                    val resigned = TlsSupport.resignServer(loaded, dns, ips)
                    TlsSupport.save(tlsDir, resigned)
                    tlsIdentity = resigned
                } else {
                    tlsIdentity = loaded
                }
            }
        } catch (_: Throwable) {
        }
    }

    // ---------------------------------------------------------------------
    // 设置持久化（Properties 文件，线程安全）
    // ---------------------------------------------------------------------

    private fun loadProps() {
        try {
            if (prefsFile.isFile) prefsFile.inputStream().use { props.load(it) }
        } catch (_: Throwable) {
        }
    }

    private fun savePropsLocked() {
        try {
            val tmp = File(dataDir, "settings.properties.tmp")
            tmp.outputStream().use { props.store(it, "LanPage Windows settings") }
            if (!tmp.renameTo(prefsFile)) {
                tmp.copyTo(prefsFile, overwrite = true)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    private fun s(key: String, def: String = ""): String = synchronized(lock) { props.getProperty(key, def) ?: def }
    private fun b(key: String, def: Boolean): Boolean = s(key, def.toString()).toBoolean()
    private fun setProp(key: String, value: String) = synchronized(lock) { props.setProperty(key, value); savePropsLocked() }

    private fun loadSyncProps() {
        try {
            if (syncFile.isFile) syncFile.inputStream().use { syncProps.load(it) }
        } catch (_: Throwable) {
        }
    }

    private fun saveSyncLocked() {
        try {
            val tmp = File(dataDir, "sync.properties.tmp")
            tmp.outputStream().use { syncProps.store(it, "LanPage site sync map") }
            if (!tmp.renameTo(syncFile)) {
                tmp.copyTo(syncFile, overwrite = true)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    private fun loadDirectTargets() {
        try {
            if (directFile.isFile) {
                val p = Properties()
                directFile.inputStream().use { p.load(it) }
                for (k in p.stringPropertyNames()) {
                    val v = p.getProperty(k, "").trim()
                    if (k.isNotEmpty() && v.isNotEmpty()) directTargets[k] = v
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun saveDirectLocked() {
        try {
            val tmp = File(dataDir, "direct.properties.tmp")
            val p = Properties()
            for ((k, v) in directTargets) p.setProperty(k, v)
            tmp.outputStream().use { p.store(it, "LanPage in-place desktop sites") }
            if (!tmp.renameTo(directFile)) {
                tmp.copyTo(directFile, overwrite = true)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    // ---------------------------------------------------------------------
    // 站点：从「网站」文件夹 / 命令行文件夹镜像导入
    // ---------------------------------------------------------------------

    private fun isSkippedName(name: String): Boolean =
        name.startsWith(".") || name == "Thumbs.db" || name == "desktop.ini" || name == "node_modules" || name == "__pycache__"

    /** 递归复制文件夹内容（跳过隐藏文件、.git、node_modules 等）。遵循符号链接（只复制文件）。 */
    private fun copyDirContent(src: File, dst: File) {
        dst.mkdirs()
        val children = src.listFiles() ?: return
        for (c in children) {
            if (isSkippedName(c.name)) continue
            val to = File(dst, c.name)
            if (c.isDirectory) {
                copyDirContent(c, to)
            } else if (c.isFile) {
                c.copyTo(to, overwrite = true)
            }
        }
    }

    private fun folderSignature(dir: File): String {
        var count = 0
        var total = 0L
        var newest = 0L
        fun walk(d: File) {
            val children = d.listFiles() ?: return
            for (c in children) {
                if (isSkippedName(c.name)) continue
                if (c.isDirectory) walk(c)
                else if (c.isFile) {
                    count++
                    total += c.length()
                    if (c.lastModified() > newest) newest = c.lastModified()
                }
            }
        }
        walk(dir)
        return "$count:$total:$newest"
    }

    /**
     * 导入或同步一个站点文件夹（复制到 <dataDir>/sites/<id>/）。
     * @param sourceKey 来源标识（同步表里的 key，例如 "dir.我的网站" 或 "abs.D:\\web"）
     * @param force 为 true 时忽略「已删除」记录，强制重新导入
     * @return Pair(站点, 错误信息)。若来源已被用户删除且未 force，返回 Pair(null, null)。
     */
    fun importSiteFolder(folder: File, sourceKey: String, rawTitle: String?, force: Boolean = false): Pair<Site?, String?> {
        synchronized(lock) {
            if (!folder.isDirectory) return Pair(null, "文件夹不存在：${folder.absolutePath}")
            val mapped = syncProps.getProperty(sourceKey)
            val existing = mapped?.let { id -> sites.firstOrNull { it.id == id } }
            if (existing != null) {
                if (directTargets.containsKey(existing.id)) {
                    syncProps.setProperty("$sourceKey.sig", folderSignature(folder))
                    saveSyncLocked()
                    return Pair(existing, null)
                }
                val sig = folderSignature(folder)
                if (syncProps.getProperty("$sourceKey.sig") == sig) return Pair(existing, null)
                // 源文件夹有改动 → 重新镜像
                val dest = File(sitesDir, existing.id)
                val tmp = File(sitesDir, ".resync-${existing.id}")
                try {
                    tmp.deleteRecursively()
                    copyDirContent(folder, tmp)
                    dest.deleteRecursively()
                    if (!tmp.renameTo(dest)) {
                        tmp.copyRecursively(dest, overwrite = true)
                        tmp.deleteRecursively()
                    }
                    syncProps.setProperty("$sourceKey.sig", folderSignature(folder))
                    saveSyncLocked()
                    refreshMountsLocked()
                    return Pair(existing, null)
                } catch (t: Throwable) {
                    try {
                        tmp.deleteRecursively()
                    } catch (_: Throwable) {
                    }
                    return Pair(null, "同步站点文件失败：${t.message ?: t.javaClass.simpleName}")
                }
            }
            if (mapped == "removed" && !force) return Pair(null, null)
            val staging = File(sitesDir, ".staging-" + System.nanoTime())
            try {
                staging.deleteRecursively()
                copyDirContent(folder, staging)
                if (Sites.entryFiles(staging).isEmpty()) {
                    staging.deleteRecursively()
                    return Pair(null, "文件夹里没有可导入的文件：${folder.absolutePath}")
                }
                val (site, err) = Sites.createFromStaging(sitesDir, staging, rawTitle ?: folder.name, sites)
                if (site == null) {
                    try {
                        staging.deleteRecursively()
                    } catch (_: Throwable) {
                    }
                    return Pair(null, err ?: "导入失败")
                }
                val list = sites + site
                Sites.save(storeFile, list)
                sites = list
                syncProps.setProperty(sourceKey, site.id)
                syncProps.setProperty("$sourceKey.sig", folderSignature(folder))
                saveSyncLocked()
                refreshMountsLocked()
                return Pair(site, null)
            } catch (t: Throwable) {
                try {
                    staging.deleteRecursively()
                } catch (_: Throwable) {
                }
                return Pair(null, "导入失败：${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    private fun isOsWindows(): Boolean = System.getProperty("os.name", "").lowercase().contains("win")

    private fun samePath(a: File, b: File): Boolean = try {
        a.canonicalPath.equals(b.canonicalPath, ignoreCase = isOsWindows())
    } catch (_: Throwable) { false }

    private fun isInside(file: File, parent: File): Boolean = try {
        val f = file.canonicalPath
        val p = parent.canonicalPath
        f == p || f.startsWith(p + File.separator)
    } catch (_: Throwable) { false }

    /** True for symlinks and Windows directory junctions (canonical path differs from the link path). */
    private fun isLinkLike(file: File): Boolean = try {
        if (Files.isSymbolicLink(file.toPath())) true else {
            val abs = file.absoluteFile.toPath().normalize().toString()
            val can = file.canonicalFile.toPath().normalize().toString()
            !abs.equals(can, ignoreCase = isOsWindows())
        }
    } catch (_: Throwable) { false }

    /** 3.7.0: direct sites are served live, so a cheap signature is enough and avoids walking huge trees on every start. */
    private fun targetSignature(target: File): String =
        if (target.isDirectory) "d:${target.lastModified()}:${target.list()?.size ?: 0}" else "${target.length()}:${target.lastModified()}"

    private fun deleteDirectoryAsync(dir: File) {
        Thread {
            try {
                repeat(3) { attempt ->
                    if (!dir.exists()) return@Thread
                    dir.deleteRecursively()
                    if (!dir.exists()) return@Thread
                    try { Thread.sleep(350L * (attempt + 1)) } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {}
        }.apply { isDaemon = true; name = "lanpage-cleanup" }.start()
    }

    /** 清理中断导入留下的 .staging-* 以及已不在站点列表里的孤立副本（后台执行，不阻塞启动）。 */
    private fun cleanupOrphansAsync() {
        Thread {
            try {
                Thread.sleep(1200L)
                val valid = synchronized(lock) { sites.map { it.id }.toSet() }
                val direct = synchronized(lock) { directTargets.keys.toSet() }
                val children = sitesDir.listFiles() ?: return@Thread
                for (c in children) {
                    if (!c.isDirectory) continue
                    val orphan = c.name.startsWith(".staging-") || (!valid.contains(c.name) && !direct.contains(c.name))
                    if (orphan) {
                        try { c.deleteRecursively() } catch (_: Throwable) {}
                    }
                }
            } catch (_: Throwable) {}
        }.apply { isDaemon = true; name = "lanpage-orphan-cleaner" }.start()
    }

    /** 解析 Windows 快捷方式 (.lnk) 的目标路径（通过系统 WScript.Shell）。 */
    private fun resolveWindowsShortcut(file: File): File? {
        if (!isOsWindows()) return null
        return try {
            val escaped = file.absolutePath.replace("'", "''")
            val script = "[Console]::OutputEncoding=[System.Text.Encoding]::UTF8; " +
                "\$s=(New-Object -ComObject WScript.Shell).CreateShortcut('$escaped'); if(\$s.TargetPath){[Console]::Out.Write(\$s.TargetPath)}"
            val proc = ProcessBuilder("powershell", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-Command", script)
                .redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader(Charsets.UTF_8).readText().trim()
            if (!proc.waitFor(8, java.util.concurrent.TimeUnit.SECONDS)) { proc.destroyForcibly(); return null }
            if (out.isNotEmpty() && File(out).exists()) File(out) else null
        } catch (_: Throwable) { null }
    }

    private fun isHtmlName(name: String): Boolean {
        val n = name.lowercase()
        return n.endsWith(".html") || n.endsWith(".htm")
    }

    private fun pointerFileName(base: String): String = "$base.lanpage-link"

    private fun writePointer(file: File, target: File) {
        file.writeText("# LanPage shortcut v1\ntarget=${target.absolutePath}\n", Charsets.UTF_8)
    }

    private fun readPointerTarget(file: File): File? {
        return try {
            val text = file.readText(Charsets.UTF_8)
            var target: String? = null
            for (line in text.lineSequence()) {
                val t = line.trim()
                if (t.startsWith("target=")) { target = t.removePrefix("target=").trim(); break }
            }
            if (target == null && !text.startsWith("#")) target = text.trim().takeIf { it.isNotEmpty() }
            target?.let { File(it) }
        } catch (_: Throwable) { null }
    }

    private fun uniqueShortcutBase(sourceRoot: File, rawName: String, isDir: Boolean): String {
        val safe = rawName.trim().ifEmpty { "分享" }.replace(Regex("[\\/:*?\"<>|]"), "_").take(80).ifEmpty { "分享" }
        var base = safe
        var n = 2
        while (true) {
            val candidate = if (isDir) File(sourceRoot, base) else File(sourceRoot, pointerFileName(base))
            if (!candidate.exists()) return base
            base = "${safe} (${n})"
            n++
        }
    }

    private fun findExistingShortcut(sourceRoot: File, rawName: String, target: File): File? {
        val safe = rawName.trim().ifEmpty { "分享" }.replace(Regex("[\\/:*?\"<>|]"), "_").take(80).ifEmpty { "分享" }
        for (n in 1..99) {
            val base = if (n == 1) safe else "$safe ($n)"
            val dirLink = File(sourceRoot, base)
            if (dirLink.exists() && isLinkLike(dirLink) && samePath(dirLink.canonicalFile, target)) return dirLink
            val ptr = File(sourceRoot, pointerFileName(base))
            if (ptr.isFile) {
                val t = readPointerTarget(ptr)
                if (t != null && samePath(t, target)) return ptr
            } else if (dirLink.isFile && isLinkLike(dirLink) && samePath(dirLink.canonicalFile, target)) {
                return dirLink
            }
        }
        return null
    }

    /** Creates a shortcut in <home>/网站: NTFS junction / symlink for folders, .lanpage-link for single files. */
    private fun createShortcutInSourceRoot(sourceRoot: File, target: File): Pair<File?, String?> {
        if (!sourceRoot.exists()) sourceRoot.mkdirs()
        return try {
            findExistingShortcut(sourceRoot, target.name, target)?.let { return Pair(it, null) }
            if (target.isDirectory) {
                val base = uniqueShortcutBase(sourceRoot, target.name, true)
                val link = File(sourceRoot, base)
                if (isOsWindows()) {
                    val proc = ProcessBuilder("cmd", "/c", "mklink", "/J", link.absolutePath, target.absolutePath)
                        .redirectErrorStream(true).start()
                    val done = proc.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)
                    if (done && proc.exitValue() == 0 && link.exists()) return Pair(link, null)
                } else {
                    try {
                        Files.createSymbolicLink(link.toPath(), target.toPath())
                        return Pair(link, null)
                    } catch (_: Throwable) {
                    }
                }
                val ptr = File(sourceRoot, pointerFileName(base))
                writePointer(ptr, target)
                Pair(ptr, null)
            } else {
                if (!isOsWindows()) {
                    val base = uniqueShortcutBase(sourceRoot, target.name, true)
                    val link = File(sourceRoot, base)
                    try {
                        Files.createSymbolicLink(link.toPath(), target.toPath())
                        return Pair(link, null)
                    } catch (_: Throwable) {
                    }
                }
                // Windows (and fallback): a lightweight pointer file handled directly by the scanner,
                // so serving never duplicates the file even across drives.
                val base = uniqueShortcutBase(sourceRoot, target.name, false)
                val ptr = File(sourceRoot, pointerFileName(base))
                writePointer(ptr, target)
                Pair(ptr, null)
            }
        } catch (t: Throwable) {
            Pair(null, "创建快捷方式失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    /**
     * Registers an existing file/folder as an in-place (direct) site without
     * copying. Reuses the mapped site when already imported.
     */
    private fun ensureDirectSiteLocked(
        target: File, sourceKey: String, rawTitle: String?, force: Boolean = false
    ): Pair<Site?, String?> {
        val canonical = try { target.canonicalFile } catch (_: Throwable) { target.absoluteFile }
        val sig = targetSignature(canonical)
        val mapped = syncProps.getProperty(sourceKey)
        val existing = mapped?.let { id -> sites.firstOrNull { it.id == id } }
        if (existing != null) {
            if (directTargets.containsKey(existing.id)) {
                syncProps.setProperty("$sourceKey.sig", sig)
                saveSyncLocked()
                return Pair(existing, null)
            }
            // The same source key previously pointed to an imported copy; turn it into an in-place site
            // and delete the old duplicate copy in the background (the source folder is kept intact).
            directTargets[existing.id] = canonical.absolutePath
            val oldCopy = File(sitesDir, existing.id)
            if (oldCopy.exists()) deleteDirectoryAsync(oldCopy)
            saveDirectLocked()
            syncProps.setProperty("$sourceKey.sig", sig)
            saveSyncLocked()
            refreshMountsLocked()
            return Pair(existing, null)
        }
        if (mapped == "removed" && !force) return Pair(null, null)
        // Avoid registering the same path twice under different shortcut names.
        val sameTarget = sites.firstOrNull { st ->
            val p = directTargets[st.id]
            p != null && samePath(File(p), canonical)
        }
        if (sameTarget != null) {
            syncProps.setProperty(sourceKey, sameTarget.id)
            syncProps.setProperty("$sourceKey.sig", sig)
            saveSyncLocked()
            return Pair(sameTarget, null)
        }
        if (!canonical.exists()) return Pair(null, "路径不存在：${canonical.absolutePath}")
        val name = rawTitle?.let { Sites.cleanTitle(it) } ?: Sites.cleanTitle(canonical.name) ?: "文件分享"
        val slug = Sites.slugFromName(name, sites.map { it.slug }.toSet())
        val id = Sites.newId(sites.map { it.id }.toSet())
        val isFile = canonical.isFile
        val created = Site(
            id = id, slug = slug, title = name,
            entry = if (isFile) canonical.name else null,
            createdAt = System.currentTimeMillis(),
            entryDownload = isFile && !isHtmlName(canonical.name)
        )
        val list = sites + created
        Sites.save(storeFile, list)
        sites = list
        directTargets[id] = canonical.absolutePath
        saveDirectLocked()
        syncProps.setProperty(sourceKey, id)
        syncProps.setProperty("$sourceKey.sig", sig)
        saveSyncLocked()
        refreshMountsLocked()
        return Pair(created, null)
    }

    /**
     * Imports a single file by copying it into a one-file site. A non-HTML
     * file automatically becomes a direct download when visiting /slug/.
     */
    private fun importSingleFile(file: File, sourceKey: String, rawTitle: String?, force: Boolean = false): Pair<Site?, String?> {
        synchronized(lock) {
            if (!file.isFile) return Pair(null, "文件不存在：${file.absolutePath}")
            val sig = targetSignature(file)
            val mapped = syncProps.getProperty(sourceKey)
            val existing = mapped?.let { id -> sites.firstOrNull { it.id == id } }
            if (existing != null && directTargets.containsKey(existing.id)) return Pair(existing, null)
            if (existing != null) {
                if (syncProps.getProperty("$sourceKey.sig") == sig) return Pair(existing, null)
                val dest = File(sitesDir, existing.id)
                val tmp = File(sitesDir, ".resync-${existing.id}")
                try {
                    tmp.deleteRecursively()
                    tmp.mkdirs()
                    if (isSkippedName(file.name)) return Pair(null, "文件名不可导入")
                    file.copyTo(File(tmp, file.name), overwrite = true)
                    dest.deleteRecursively()
                    if (!tmp.renameTo(dest)) {
                        tmp.copyRecursively(dest, overwrite = true)
                        tmp.deleteRecursively()
                    }
                    val updated = existing.copy(entry = file.name, entryDownload = !isHtmlName(file.name))
                    val list = sites.map { if (it.id == existing.id) updated else it }
                    Sites.save(storeFile, list)
                    sites = list
                    syncProps.setProperty("$sourceKey.sig", sig)
                    saveSyncLocked()
                    refreshMountsLocked()
                    return Pair(updated, null)
                } catch (t: Throwable) {
                    try { tmp.deleteRecursively() } catch (_: Throwable) {}
                    return Pair(null, "同步文件失败：${t.message ?: t.javaClass.simpleName}")
                }
            }
            if (mapped == "removed" && !force) return Pair(null, null)
            if (isSkippedName(file.name)) return Pair(null, null)
            val staging = File(sitesDir, ".staging-" + System.nanoTime())
            try {
                staging.deleteRecursively()
                staging.mkdirs()
                file.copyTo(File(staging, file.name), overwrite = true)
                val (site, err) = Sites.createFromStaging(sitesDir, staging, rawTitle ?: file.name, sites)
                if (site == null) {
                    try { staging.deleteRecursively() } catch (_: Throwable) {}
                    return Pair(null, err ?: "导入失败")
                }
                val updated = site.copy(entry = file.name, entryDownload = !isHtmlName(file.name))
                val list = sites + updated
                Sites.save(storeFile, list)
                sites = list
                syncProps.setProperty(sourceKey, site.id)
                syncProps.setProperty("$sourceKey.sig", sig)
                saveSyncLocked()
                refreshMountsLocked()
                return Pair(updated, null)
            } catch (t: Throwable) {
                try { staging.deleteRecursively() } catch (_: Throwable) {}
                return Pair(null, "导入失败：${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    /**
     * 3.7.0: 扫描「网站」目录并全部按「原地引用」发布（不再复制大文件夹到数据目录）。
     * 支持普通文件夹、符号链接/目录联接、.lanpage-link 指针文件，以及 Windows .lnk 快捷方式。
     * Returns the number of new or changed sites.
     */
    fun syncSiteSourceFolder(sourceRoot: File): Int {
        if (!sourceRoot.isDirectory) return 0
        var imported = 0
        val children = sourceRoot.listFiles() ?: return 0
        for (child in children.sortedBy { it.name }) {
            if (isSkippedName(child.name)) continue
            val label = child.name
            var baseName = label
            var key = "dir.$label"
            var target: File? = null
            var isPointer = false
            var isWinShortcut = false
            if (child.isFile && label.endsWith(".lanpage-link")) {
                isPointer = true
                baseName = label.removeSuffix(".lanpage-link")
                target = readPointerTarget(child)
                key = (if (target?.isDirectory == true) "dir." else "file.") + baseName
            } else if (child.isFile && label.endsWith(".lnk", ignoreCase = true)) {
                isWinShortcut = true
                baseName = label.dropLast(4)
                key = "lnk." + baseName
                target = resolveWindowsShortcut(child)
                if (target == null) {
                    println("  ! 无法解析快捷方式「$label」")
                    continue
                }
            }
            val before = syncProps.getProperty(key)
            val beforeSig = syncProps.getProperty("$key.sig")
            val hadSite = before != null && before != "removed" && sites.any { it.id == before }
            var site: Site? = null
            var err: String? = null
            if (child.isDirectory) {
                val dirTarget = if (isLinkLike(child)) (try { child.canonicalFile } catch (_: Throwable) { child }) else child
                val r = ensureDirectSiteLocked(dirTarget, key, baseName)
                site = r.first; err = r.second
            } else if (isPointer) {
                if (target == null) {
                    err = "快捷方式文件内容无效：${child.absolutePath}"
                } else {
                    val r = ensureDirectSiteLocked(target, key, baseName)
                    site = r.first; err = r.second
                }
            } else if (isWinShortcut) {
                val r = ensureDirectSiteLocked(target!!, key, baseName)
                site = r.first; err = r.second
            } else if (child.isFile) {
                if (isLinkLike(child)) {
                    val t = try { child.canonicalFile } catch (_: Throwable) { child }
                    val r = ensureDirectSiteLocked(t, key, baseName)
                    site = r.first; err = r.second
                } else {
                    val r = importSingleFile(child, key, baseName)
                    site = r.first; err = r.second
                }
            }
            if (err != null) {
                println("  ! 导入「$baseName」失败：$err")
            } else if (site != null) {
                val isNew = !hadSite
                val changed = syncProps.getProperty("$key.sig") != beforeSig
                if (isNew || changed) imported++
            }
        }
        return imported
    }

    /** 3.6.0: publish an arbitrary local file or folder from the web admin (desktop). */
    override fun publishLocalPath(rawPath: String, rawTitle: String?, mode: String): PublishOutcome {
        synchronized(lock) {
            var text = rawPath.trim().trim('"', '\'', '“', '”')
            if (text.isEmpty()) return PublishOutcome(error = "请填写要发布的文件或文件夹路径")
            if (text == "~" || text.startsWith("~/") || text.startsWith("~\\")) {
                text = System.getProperty("user.home", "") + text.removePrefix("~")
            }
            val f0 = File(text)
            val target = try {
                (if (f0.isAbsolute) f0 else File(homeDir, text)).canonicalFile
            } catch (_: Throwable) {
                return PublishOutcome(error = "路径不合法：$rawPath")
            }
            if (!target.exists()) return PublishOutcome(error = "路径不存在：${target.absolutePath}")
            if (!(target.isDirectory || target.isFile)) return PublishOutcome(error = "仅支持普通文件或文件夹")
            if (isInside(target, dataDir) || isInside(target, sitesDir)) {
                return PublishOutcome(error = "不能发布轻页的数据目录或站点副本目录")
            }
            val sourceRoot = File(homeDir, "网站").apply { if (!exists()) mkdirs() }
            if (isInside(target, sourceRoot)) {
                return PublishOutcome(error = "这个路径已经在「网站」文件夹里，点“刷新文件”或等待自动扫描即可。若要原地引用其他位置，请填写外部路径。")
            }
            val linkMode = mode != "copy"
            if (linkMode) {
                val (shortcut, serr) = createShortcutInSourceRoot(sourceRoot, target)
                if (shortcut == null) return PublishOutcome(error = serr ?: "无法创建快捷方式")
                val baseName = shortcut.name.removeSuffix(".lanpage-link")
                val key = (if (target.isDirectory) "dir." else "file.") + baseName
                val (site, err) = ensureDirectSiteLocked(target, key, rawTitle?.takeIf { it.isNotBlank() } ?: baseName, true)
                if (site == null) return PublishOutcome(error = err ?: "发布失败")
                return PublishOutcome(site = site, linked = true, shortcutPath = shortcut.absolutePath, directPath = target.absolutePath)
            }
            // Copy mode: snapshot the file/folder into an independent site.
            val staging = File(sitesDir, ".staging-" + System.nanoTime())
            try {
                staging.deleteRecursively()
                if (target.isDirectory) {
                    copyDirContent(target, staging)
                } else {
                    staging.mkdirs()
                    target.copyTo(File(staging, target.name), overwrite = true)
                }
                if (Sites.entryFiles(staging).isEmpty()) return PublishOutcome(error = "文件夹里没有可发布的文件")
                val title = rawTitle?.takeIf { it.isNotBlank() } ?: target.name
                val (site, err) = Sites.createFromStaging(sitesDir, staging, title, sites)
                if (site == null) {
                    try { staging.deleteRecursively() } catch (_: Throwable) {}
                    return PublishOutcome(error = err ?: "发布失败")
                }
                val updated = if (target.isFile) site.copy(entry = target.name, entryDownload = !isHtmlName(target.name)) else site
                val list = sites + updated
                Sites.save(storeFile, list)
                sites = list
                refreshMountsLocked()
                return PublishOutcome(site = updated, linked = false, directPath = target.absolutePath)
            } catch (t: Throwable) {
                try { staging.deleteRecursively() } catch (_: Throwable) {}
                return PublishOutcome(error = "复制发布失败：${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    override fun siteDirectPath(id: String): String = synchronized(lock) { directTargets[id] ?: "" }

    override fun downloadSettings(): DownloadSettings = synchronized(lock) {
        DownloadSettings(
            enabled = props.getProperty("dl_queue_enabled", "true").toBoolean(),
            uplinkMbps = (props.getProperty("dl_uplink_mbps", "100").toIntOrNull() ?: 100).coerceIn(8, 100000),
            thresholdMb = (props.getProperty("dl_threshold_mb", "64").toIntOrNull() ?: 64).coerceIn(1, 102400)
        )
    }

    override fun updateDownloadSettings(enabled: Boolean, uplinkMbps: Int, thresholdMb: Int): String? {
        if (uplinkMbps !in 8..100000) return "上行带宽需为 8–100000 Mbps（1–12500 MB/s）"
        if (thresholdMb !in 1..102400) return "大文件阈值需为 1–102400 MB"
        synchronized(lock) {
            props.setProperty("dl_queue_enabled", enabled.toString())
            props.setProperty("dl_uplink_mbps", uplinkMbps.toString())
            props.setProperty("dl_threshold_mb", thresholdMb.toString())
            savePropsLocked()
        }
        return null
    }

    private fun markSourceRemovedLocked(siteId: String) {
        var changed = false
        for (k in syncProps.stringPropertyNames().toList()) {
            if (k.startsWith("dir.") || k.startsWith("abs.") || k.startsWith("file.")) {
                if (!k.endsWith(".sig") && syncProps.getProperty(k) == siteId) {
                    syncProps.setProperty(k, "removed")
                    changed = true
                }
            }
        }
        if (changed) saveSyncLocked()
    }

    // ---------------------------------------------------------------------
    // 挂载 & 启停
    // ---------------------------------------------------------------------

    private fun localIpsForTls(): List<String> {
        val out = LinkedHashSet<String>()
        out.add("127.0.0.1")
        for (iface in lanInterfaces()) out.add(iface.ip)
        return out.toList()
    }

    private fun contentForSiteLocked(site: Site): SiteContent? {
        val directPath = directTargets[site.id]
        if (directPath != null) {
            val target = File(directPath)
            return if (target.isFile) SingleFileContent(target) else DirectFolderContent(target)
        }
        val dir = File(sitesDir, site.id)
        if (!dir.isDirectory) return null
        return FileContent(dir)
    }

    private fun forgetDirectLocked(siteId: String) {
        if (directTargets.remove(siteId) != null) saveDirectLocked()
    }

    private fun buildMountsLocked(): List<SiteMount> {
        val out = ArrayList<Pair<SiteMount, Long>>()
        for (site in sites) {
            val content = try {
                contentForSiteLocked(site)
            } catch (_: Throwable) {
                null
            } ?: continue
            val opts = localStore.siteOptions.get(site.id) ?: SiteOptions()
            val entry = if (opts.forceListing) null else try {
                Sites.resolveEntry(site, content)
            } catch (_: Throwable) {
                null
            }
            val mount = SiteMount(site.id, site.slug, site.title, content, entry, site.entryDownload, site.dataEnabled, opts)
            out.add(Pair(mount, site.createdAt))
        }
        return out.sortedWith(compareBy<Pair<SiteMount, Long>> { it.first.opts.order }.thenBy { it.second }).map { it.first }
    }

    private fun refreshMountsLocked() {
        val built = buildMountsLocked()
        server?.updateMounts(built)
        httpsServer?.updateMounts(built)
    }

    fun isRunning(): Boolean = server != null && runningConfig != null

    /** 启动（或重启）HTTP / HTTPS 服务。返回 null 表示成功，否则为错误信息。 */
    fun startServers(bindIp: String, port: Int): String? {
        stopServers()
        val snap = serverSnapshot()
        if (snap.httpsEnabled && snap.httpsPort == port) return "HTTPS 端口（${snap.httpsPort}）不能与 HTTP 端口相同"
        val mounts = synchronized(lock) { buildMountsLocked() }
        val workers = snap.workerThreads.coerceIn(4, 32)
        val http = HttpServer(adminAssets, this, snap.portalTitle, localStore, null)
        http.updateMounts(mounts)
        var https: HttpServer? = null
        stopRequested = false
        return try {
            http.start(bindIp, port, workers)
            if (snap.httpsEnabled) {
                if (tlsIdentity == null) {
                    val created = TlsSupport.generateRootIdentity(TlsSupport.dnsNamesFor(snap.customDomains), localIpsForTls())
                    saveTlsLocked(created)
                }
                val tls = tlsIdentity
                if (tls == null) {
                    http.stop()
                    return "HTTPS 证书不可用"
                }
                val h = HttpServer(adminAssets, this, snap.portalTitle, localStore, tls)
                h.updateMounts(mounts)
                h.start(bindIp, snap.httpsPort, workers)
                https = h
            }
            server = http
            httpsServer = https
            runningConfig = RunningConfig(bindIp, port)
            startDnsLocked(bindIp)
            try {
                localStore.audit.add("app", "启动服务", "监听 $bindIp:$port" + (if (https != null) " / HTTPS ${snap.httpsPort}" else "") + (if (dnsServer != null) " / 本地 DNS :$dnsListenIp:${dnsServer?.port}" else ""))
            } catch (_: Throwable) {
            }
            startStopWatcher()
            null
        } catch (t: Throwable) {
            try {
                https?.stop()
            } catch (_: Throwable) {
            }
            try {
                http.stop()
            } catch (_: Throwable) {
            }
            stopDnsLocked()
            server = null
            httpsServer = null
            runningConfig = null
            "启动失败：${t.message ?: t.javaClass.simpleName}"
        }
    }

    fun stopServers() {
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
                localStore.audit.add("app", "停止服务", "已停止局域网共享")
            } catch (_: Throwable) {
            }
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        scheduler.schedule({
            val err = restartServers()
            if (err != null) {
                println("\n  ! 重启服务失败：$err")
            } else {
                printlnRestartNotice()
            }
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    /** 按当前保存的设置重启服务。返回 null 或错误信息。 */
    fun restartServers(): String? {
        val snap = serverSnapshot()
        val bindIp = resolvedBindIp(snap.bindMode, snap.manualIp, lanInterfaces()) ?: "0.0.0.0"
        return startServers(bindIp, snap.port)
    }

    @Volatile
    var onRestarted: (() -> Unit)? = null

    private fun printlnRestartNotice() {
        try {
            onRestarted?.invoke()
        } catch (_: Throwable) {
        }
    }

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
                            localStore.audit.add("app", "定时停止服务", "到达每日停止时间 $daily")
                            requestStop()
                            break
                        }
                    }
                    val idle = idleStopMinutes()
                    if (idle > 0) {
                        val last = server?.lastRequestAtMs ?: now
                        if (now - last >= idle.toLong() * 60_000L) {
                            localStore.audit.add("app", "空闲停止服务", "超过 $idle 分钟没有访问，自动停止")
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
            "无法监听 $bindIp:$port（端口可能已被其他程序占用），设置未保存"
        }
    }

    // ---------------------------------------------------------------------
    // AdminBackend: 基础信息
    // ---------------------------------------------------------------------

    override fun version(): String = KERNEL_VERSION

    override fun deployManager(): DeployManager? = deployMgr

    override fun deployUnavailableError(): String = DEPLOY_UNAVAILABLE

    override fun sitesSnapshot(): List<Site> = sites

    override fun siteOrigin(id: String): String = synchronized(lock) { if (directTargets.containsKey(id)) "direct" else "imported" }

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
            other.id != site.id && (localStore.siteOptions.get(other.id)?.aliases?.contains(slug) == true)
        }
        if (aliasClash) return Pair(null, "访问路径 /$slug/ 已被其他站点用作别名")
        val title = Sites.cleanTitle(rawTitle) ?: return Pair(null, "请填写站点名称（1–40 个字）")
        val rawEntryText = rawEntry?.trim().orEmpty().removePrefix("/")
        val entry: String? = if (rawEntryText.isEmpty()) {
            null
        } else {
            if (!com.lanpage.app.NativeCore.isSafeRelativePath(rawEntryText)) {
                return Pair(null, "入口文件路径不合法，请选择站点目录内的文件")
            }
            val content = contentForSiteLocked(site) ?: return Pair(null, "站点目录不存在")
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
        synchronized(lock) {
            val current = sites.firstOrNull { it.id == id } ?: return "站点不存在或已被删除"
            val (updated, error) = validateSiteUpdate(current, slug, title, entry, entryDownload, dataEnabled)
            if (updated == null) return error ?: "站点设置不合法"
            val list = sites.map { if (it.id == id) updated else it }
            Sites.save(storeFile, list)
            sites = list
            refreshMountsLocked()
            return null
        }
    }

    override fun deleteSite(id: String): String? {
        synchronized(lock) {
            val existing = sites.firstOrNull { it.id == id } ?: return "站点不存在或已被删除"
            val list = sites.filterNot { it.id == existing.id }
            Sites.save(storeFile, list)
            sites = list
            if (!directTargets.containsKey(id)) {
                val copyDir = File(sitesDir, id)
                if (copyDir.exists()) deleteDirectoryAsync(copyDir)
            }
            forgetDirectLocked(id)
            try {
                localStore.onSiteDeleted(id)
            } catch (_: Throwable) {
            }
            markSourceRemovedLocked(id)
            refreshMountsLocked()
            return null
        }
    }

    /** 3.7.0: 设置单个站点是否始终显示文件列表。 */
    fun setSiteForceListing(id: String, force: Boolean): String? {
        synchronized(lock) {
            if (sites.none { it.id == id }) return "站点不存在"
            val cur = localStore.siteOptions.get(id)
            if (cur.forceListing == force) return null
            return updateSiteOptions(id, cur.copy(forceListing = force))
        }
    }

    fun siteForceListing(id: String): Boolean = localStore.siteOptions.get(id).forceListing

    /** 3.8.0: 站点单独使用的另一个访问地址（IP），用于根路径直达本站。 */
    fun siteEntryIps(id: String): List<String> = localStore.siteOptions.get(id).entryIps

    fun setSiteEntryIps(id: String, raw: String): String? {
        synchronized(lock) {
            if (sites.none { it.id == id }) return "站点不存在"
            val (cleaned, err) = SiteOptionsRules.cleanEntryIps(raw)
            if (cleaned == null) return err ?: "访问地址格式不正确"
            val cur = localStore.siteOptions.get(id)
            if (cur.entryIps == cleaned) return null
            return updateSiteOptions(id, cur.copy(entryIps = cleaned))
        }
    }

    /** 3.7.0: 列出站点目录里的文件（供入口文件选择器使用）。 */
    fun listSiteFiles(id: String, limit: Int = 2000): List<String> {
        val site = sites.firstOrNull { it.id == id } ?: return emptyList()
        val root: File = directTargets[id]?.let { File(it) } ?: File(sitesDir, id)
        if (!root.exists()) return emptyList()
        if (root.isFile) return listOf(root.name)
        val out = ArrayList<String>()
        try {
            root.walkTopDown()
                .onEnter { it == root || !isSkippedName(it.name) }
                .filter { it.isFile && !isSkippedName(it.name) }
                .forEach { f ->
                    if (out.size < limit) {
                        val rel = try { f.relativeTo(root).path.replace(File.separatorChar, '/') } catch (_: Throwable) { f.name }
                        out.add(rel)
                    }
                }
        } catch (_: Throwable) {}
        return out.sortedWith(compareBy<String> { !it.lowercase().endsWith(".html") && !it.lowercase().endsWith(".htm") }.thenBy { it.lowercase() })
    }

    override fun updateSiteOptions(id: String, opts: SiteOptions): String? {
        synchronized(lock) {
            val existing = sites.firstOrNull { it.id == id } ?: return "站点不存在"
            if (opts.aliases.isNotEmpty()) {
                for (a in opts.aliases) {
                    if (a == existing.slug) return "别名不能和本站访问路径相同"
                    if (sites.any { it.id != id && it.slug == a }) return "别名 /$a/ 已被其他站点用作访问路径"
                    val clash = sites.any { other ->
                        other.id != id && localStore.siteOptions.get(other.id)?.aliases?.contains(a) == true
                    }
                    if (clash) return "别名 /$a/ 已被其他站点使用"
                }
            }
            for (d in opts.domains) {
                val clashDomain = sites.any { other ->
                    other.id != id && localStore.siteOptions.get(other.id)?.domains?.contains(d) == true
                }
                if (clashDomain) return "自定义域名 $d 已被其他站点使用"
            }
            for (eip in opts.entryIps) {
                val clashEntryIp = sites.any { other ->
                    other.id != id && localStore.siteOptions.get(other.id)?.entryIps?.contains(eip) == true
                }
                if (clashEntryIp) return "访问地址 $eip 已被其他站点使用（每个地址只能给一个站点）"
            }
            localStore.siteOptions.set(id, opts)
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
        synchronized(lock) {
            val index = sites.indexOfFirst { it.id == id }
            if (index < 0) return "站点不存在"
            val target = index + direction
            if (target !in sites.indices) return if (direction < 0) "已经在最前面了" else "已经在最后面了"
            val list = sites.toMutableList()
            val tmp = list[index]
            list[index] = list[target]
            list[target] = tmp
            Sites.save(storeFile, list)
            sites = list
            refreshMountsLocked()
            return null
        }
    }

    override fun cloneSite(id: String): Pair<Site?, String?> {
        synchronized(lock) {
            val existing = sites.firstOrNull { it.id == id } ?: return Pair(null, "站点不存在")
            if (directTargets.containsKey(id)) return Pair(null, "原地引用站点不占空间、无需复制；如需副本请用“发布文件/文件夹”的复制模式重新添加")
            val newId = Sites.newId(sites.map { it.id }.toSet())
            val newSlug = Sites.slugFromName(existing.slug + "-copy", sites.map { it.slug }.toSet())
            val newTitle = Sites.cleanTitle(existing.title + " 副本") ?: "站点副本"
            val src = File(sitesDir, existing.id)
            if (!src.isDirectory) return Pair(null, "站点目录不存在")
            val dst = File(sitesDir, newId)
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
            Sites.save(storeFile, list)
            sites = list
            try {
                localStore.siteOptions.get(existing.id)?.let { localStore.siteOptions.set(newId, it.copy(order = it.order + 1)) }
            } catch (_: Throwable) {
            }
            refreshMountsLocked()
            return Pair(created, null)
        }
    }

    override fun refreshSite(id: String): String? {
        synchronized(lock) {
            if (sites.none { it.id == id }) return "站点不存在"
            refreshMountsLocked()
            return null
        }
    }

    override fun batchSites(action: String, ids: List<String>): Pair<Int, String?> {
        synchronized(lock) {
            var affected = 0
            when (action) {
                "enable", "disable" -> {
                    val enable = action == "enable"
                    for (id in ids) {
                        if (sites.none { it.id == id }) continue
                        val cur = localStore.siteOptions.get(id) ?: SiteOptions()
                        localStore.siteOptions.set(id, cur.copy(enabled = enable))
                        affected++
                    }
                }
                "delete" -> {
                    val removed = sites.filter { it.id in ids }
                    if (removed.isEmpty()) return Pair(0, "所选站点不存在或已被删除")
                    val list = sites.filterNot { it.id in ids }
                    Sites.save(storeFile, list)
                    sites = list
                    for (site in removed) {
                        if (!directTargets.containsKey(site.id)) {
                            try {
                                File(sitesDir, site.id).deleteRecursively()
                            } catch (_: Throwable) {
                            }
                        }
                        forgetDirectLocked(site.id)
                        try {
                            localStore.onSiteDeleted(site.id)
                        } catch (_: Throwable) {
                        }
                        markSourceRemovedLocked(site.id)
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
    // AdminBackend: 管理员账号
    // ---------------------------------------------------------------------

    override fun credentials(): AdminCredentials {
        val savedUser = s("admin_user", "admin")
        val user = if (adminUserError(savedUser) == null) savedUser.trim() else "admin"
        var pass = s("admin_pass", "")
        if (pass.isEmpty()) {
            synchronized(lock) {
                pass = props.getProperty("admin_pass", "")
                if (pass.isEmpty()) {
                    pass = generateAdminPassword()
                    props.setProperty("admin_user", user)
                    props.setProperty("admin_pass", pass)
                    savePropsLocked()
                }
            }
        }
        return AdminCredentials(user, pass)
    }

    override fun accountStore(): AccountStore = accountsStore

    override fun nasEnabled(): Boolean = b("nas_enabled", false)

    override fun nasFolder(): File = File(homeDir, "NAS").also { try { it.mkdirs() } catch (_: Throwable) {} }

    override fun updateNasSettings(enabled: Boolean): String? {
        if (enabled) {
            val f = nasFolder()
            if (!f.isDirectory) return "无法创建 NAS 文件夹：${f.absolutePath}"
        }
        setProp("nas_enabled", enabled.toString())
        return null
    }

    override fun updateCredentials(user: String, newPass: String): String? {
        adminUserError(user)?.let { return it }
        adminPasswordError(newPass)?.let { return it }
        val cleanUser = user.trim()
        synchronized(lock) {
            if (accountsStore.primaryRenameConflict(cleanUser) && !cleanUser.equals(credentials().user, ignoreCase = true)) {
                return "用户名「$cleanUser」已被其他后台账号使用，请先修改或删除该账号"
            }
            props.setProperty("admin_user", cleanUser)
            props.setProperty("admin_pass", newPass)
            savePropsLocked()
            try {
                accountsStore.syncPrimary(cleanUser, newPass)
            } catch (_: Throwable) {
            }
        }
        server?.clearAdminSessions()
        httpsServer?.clearAdminSessions()
        writeAdminCredentialFile()
        return null
    }

    /** 生成并保存一个新密码（--reset-password 或忘记密码时使用）。 */
    fun resetAdminPassword(): String {
        val generated = generateAdminPassword()
        synchronized(lock) {
            props.setProperty("admin_pass", generated)
            savePropsLocked()
            try {
                accountsStore.syncPrimary(credentials().user, generated)
            } catch (_: Throwable) {
            }
        }
        server?.clearAdminSessions()
        httpsServer?.clearAdminSessions()
        writeAdminCredentialFile()
        return generated
    }

    /** 把当前后台地址、账号、密码写到 <dataDir>/管理员密码.txt，便于忘记时查看。 */
    fun writeAdminCredentialFile() {
        try {
            val c = credentials()
            val snap = serverSnapshot()
            val ip = primaryLanIp()
            val base = if (ip != null) "http${if (snap.httpsEnabled) "s" else ""}://$ip${if (snap.port == 80) "" else ":" + snap.port}/" else ""
            val text = """
                轻页 LanPage Windows 版 · 管理后台登录信息
                ==========================================

                管理后台：${if (base.isNotEmpty()) base + "admin/" else "（启动服务后在控制台查看地址）"}
                站点门户：${if (base.isNotEmpty()) base else "（启动服务后在控制台查看地址）"}
                管理员账号：${c.user}
                管理员密码：${c.pass}

                说明：
                · 后台登录页需要手动输入上面的账号和密码（不会自动填充）。
                · 在后台「设置」里改密后，本文件会自动更新。
                · 忘记密码时，可运行：LanPage.exe --reset-password
            """.trimIndent()
            File(dataDir, "管理员密码.txt").writeText(text, Charsets.UTF_8)
        } catch (_: Throwable) {
        }
    }

    // ---------------------------------------------------------------------
    // AdminBackend: 服务设置
    // ---------------------------------------------------------------------

    override fun serverSnapshot(): AdminServerSnapshot {
        val rawPort = s("port", DEFAULT_PORT.toString()).toIntOrNull() ?: DEFAULT_PORT
        val port = if (rawPort in MIN_PORT..MAX_PORT) rawPort else DEFAULT_PORT
        val mode = s("bind_mode", "auto")
        val manual = s("manual_ip", "")
        val auto = b("auto_start", true)
        val ifaces = lanInterfaces()
        val bindIp = resolvedBindIp(mode, manual, ifaces) ?: "0.0.0.0"
        val rawTitle = s("portal_title", "")
        val title = if (rawTitle.isEmpty()) DEFAULT_PORTAL_TITLE else rawTitle
        val subtitle = s("portal_subtitle", DEFAULT_PORTAL_SUBTITLE)
        val portalEnabled = b("portal_enabled", true)
        val directoryListing = b("directory_listing", true)
        val rawMode = s("visitor_mode", VISITOR_MODE_OPEN)
        val visitorMode = if (isValidVisitorMode(rawMode)) rawMode else VISITOR_MODE_OPEN
        val rawLimit = s("log_limit", DEFAULT_LOG_LIMIT.toString()).toIntOrNull() ?: DEFAULT_LOG_LIMIT
        val logLimit = if (isValidLogLimit(rawLimit)) rawLimit else DEFAULT_LOG_LIMIT
        val rawStartup = s("startup_mode", STARTUP_MODE_CONFIRM)
        val startupMode = if (isValidStartupMode(rawStartup)) rawStartup else STARTUP_MODE_CONFIRM
        val httpsEnabled = b("https_enabled", false)
        val rawHttpsPort = s("https_port", DEFAULT_HTTPS_PORT.toString()).toIntOrNull() ?: DEFAULT_HTTPS_PORT
        val httpsPort = if (rawHttpsPort in 1024..65535) rawHttpsPort else DEFAULT_HTTPS_PORT
        val httpsRedirect = b("https_redirect", false)
        val customDomains = s("custom_domains", "")
        val announcement = cleanPortalLongText(s("portal_announcement", ""), 200) ?: ""
        val footer = cleanPortalLongText(s("portal_footer", ""), 80) ?: ""
        val rawTheme = s("portal_theme", "green")
        val theme = if (isValidPortalTheme(rawTheme)) rawTheme else "green"
        val globalRate = (s("global_rate_limit", "0").toIntOrNull() ?: 0).coerceIn(0, 600)
        val storeWrite = (s("store_write_limit", "30").toIntOrNull() ?: 30).coerceIn(0, 600)
        val loginMax = (s("login_max_fails", "5").toIntOrNull() ?: 5).coerceIn(3, 10)
        val loginLock = (s("login_lock_minutes", "1").toIntOrNull() ?: 1).coerceIn(1, 30)
        val sessionTimeout = (s("session_timeout_minutes", "720").toIntOrNull() ?: 720).coerceIn(15, 720)
        val frameProtect = b("frame_protect", true)
        val logKeepDays = (s("log_keep_days", "0").toIntOrNull() ?: 0).coerceIn(0, 365)
        val speedtestEnabled = b("speedtest_enabled", false)
        val healthzEnabled = b("healthz_enabled", true)
        val workerThreads = (s("worker_threads", "8").toIntOrNull() ?: 8).coerceIn(4, 32)
        val rateLimitExempt = s("rate_limit_exempt", "")
        val maxConnPerIp = (s("max_conn_per_ip", "0").toIntOrNull() ?: 0).coerceIn(0, 64)
        val autoBanEnabled = b("auto_ban_enabled", false)
        val autoBanThreshold = (s("auto_ban_threshold", "20").toIntOrNull() ?: 20).coerceIn(5, 200)
        val autoBanMinutes = (s("auto_ban_minutes", "10").toIntOrNull() ?: 10).coerceIn(1, 1440)
        val dailyStopTime = s("daily_stop_time", "")
        val idleStopMinutes = (s("idle_stop_minutes", "0").toIntOrNull() ?: 0).coerceIn(0, 1440)
        val lowSpaceMb = (s("low_space_mb", "500").toIntOrNull() ?: 500).coerceIn(0, 102400)
        val adminAllowlist = s("admin_allowlist", "")
        val globalMaintenance = b("global_maintenance", false)
        val globalMaintenanceMsg = s("global_maintenance_msg", "")
        val uaBlocklist = s("ua_blocklist", "")
        val bandwidthKbps = (s("bandwidth_kbps", "0").toIntOrNull() ?: 0).coerceIn(0, 1000000)
        val dailyIpLimit = (s("daily_ip_limit", "0").toIntOrNull() ?: 0).coerceIn(0, 1000000)
        val sensitiveGuard = b("sensitive_guard", true)
        val strictMethods = b("strict_methods", false)
        val globalHeaders = s("global_headers", "")
        val logNoUa = b("log_no_ua", false)
        val backupEnabled = b("backup_enabled", false)
        val backupTime = s("backup_time", "03:00")
        val backupKeep = (s("backup_keep", "7").toIntOrNull() ?: 7).coerceIn(1, 30)
        val portalAccent = s("portal_accent", "")

        return AdminServerSnapshot(
            KERNEL_VERSION, port, mode, bindIp, manual, auto, ifaces,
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

    override fun directoryListingEnabled(): Boolean = b("directory_listing", true)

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
        if (port !in MIN_PORT..MAX_PORT) return AdminUpdateOutcome(error = "端口请填写 1–65535 之间的数字（80 表示直接输入 IP 访问）")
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
                    val available = if (ifaces.isEmpty()) "当前未检测到局域网网卡 IP，请先连接网络"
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
        synchronized(lock) {
            props.setProperty("port", port.toString())
            props.setProperty("bind_mode", bindMode)
            props.setProperty("manual_ip", manual)
            props.setProperty("auto_start", (s("startup_mode", STARTUP_MODE_CONFIRM) == STARTUP_MODE_AUTO).toString())
            props.setProperty("portal_title", titleToSave)
            props.setProperty("portal_subtitle", subtitleToSave)
            props.setProperty("portal_enabled", portalEnabled.toString())
            props.setProperty("directory_listing", directoryListing.toString())
            props.setProperty("visitor_mode", visitorMode)
            props.setProperty("log_limit", logLimit.toString())
            savePropsLocked()
        }
        val urls = adminUrls(port, bindMode, manual, ifaces)
        if (restart) scheduleRestart(750L)
        return AdminUpdateOutcome(error = null, restart = restart, urls = urls)
    }

    override fun updateVisitorMode(mode: String): String? {
        if (!isValidVisitorMode(mode)) return "访问模式不合法"
        setProp("visitor_mode", mode)
        return null
    }

    override fun requestStop() {
        stopRequested = true
        scheduler.schedule({
            stopServers()
            try {
                onExitRequested?.invoke()
            } catch (_: Throwable) {
            }
        }, 550L, TimeUnit.MILLISECONDS)
    }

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

    // ---------------------------------------------------------------------
    // AdminBackend: 高级设置 & 本地 HTTPS & 3.2.0 防火墙
    // ---------------------------------------------------------------------

    override fun firewallConfig(): FirewallConfig = FirewallConfig(
        enabled = b("firewall_enabled", true),
        perIpRequestsPer10s = (s("firewall_requests_10s", "240").toIntOrNull() ?: 240).coerceIn(20, 5000),
        perIpConnectionsPer10s = (s("firewall_conns_10s", "120").toIntOrNull() ?: 120).coerceIn(10, 2000),
        maxTotalConnections = (s("firewall_max_conn_total", "512").toIntOrNull() ?: 512).coerceIn(32, 4096),
        banMinutes = (s("firewall_ban_minutes", "10").toIntOrNull() ?: 10).coerceIn(1, 1440)
    )

    override fun updateFirewallConfig(config: FirewallConfig): AdminUpdateOutcome {
        synchronized(lock) {
            val err = Firewall.validateConfig(config)
            if (err != null) return AdminUpdateOutcome(error = err)
            props.setProperty("firewall_enabled", config.enabled.toString())
            props.setProperty("firewall_requests_10s", config.perIpRequestsPer10s.toString())
            props.setProperty("firewall_conns_10s", config.perIpConnectionsPer10s.toString())
            props.setProperty("firewall_max_conn_total", config.maxTotalConnections.toString())
            props.setProperty("firewall_ban_minutes", config.banMinutes.toString())
            savePropsLocked()
            val newSnap = serverSnapshot()
            return AdminUpdateOutcome(error = null, restart = false, urls = adminUrlsFor(newSnap, true))
        }
    }

    override fun updateAdvancedSettings(settings: AdvancedSettings): AdminUpdateOutcome {
        synchronized(lock) {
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
            props.setProperty("startup_mode", checked.startupMode)
            props.setProperty("https_enabled", checked.httpsEnabled.toString())
            props.setProperty("https_port", checked.httpsPort.toString())
            props.setProperty("https_redirect", checked.httpsRedirect.toString())
            props.setProperty("custom_domains", checked.customDomains)
            props.setProperty("portal_announcement", checked.portalAnnouncement)
            props.setProperty("portal_footer", checked.portalFooter)
            props.setProperty("portal_theme", checked.portalTheme)
            props.setProperty("global_rate_limit", checked.globalRateLimit.toString())
            props.setProperty("store_write_limit", checked.storeWriteLimit.toString())
            props.setProperty("login_max_fails", checked.loginMaxFails.toString())
            props.setProperty("login_lock_minutes", checked.loginLockMinutes.toString())
            props.setProperty("session_timeout_minutes", checked.sessionTimeoutMinutes.toString())
            props.setProperty("frame_protect", checked.frameProtect.toString())
            props.setProperty("log_keep_days", checked.logKeepDays.toString())
            props.setProperty("speedtest_enabled", checked.speedtestEnabled.toString())
            props.setProperty("healthz_enabled", checked.healthzEnabled.toString())
            props.setProperty("worker_threads", checked.workerThreads.toString())
            props.setProperty("rate_limit_exempt", checked.rateLimitExempt)
            props.setProperty("max_conn_per_ip", checked.maxConnPerIp.toString())
            props.setProperty("auto_ban_enabled", checked.autoBanEnabled.toString())
            props.setProperty("auto_ban_threshold", checked.autoBanThreshold.toString())
            props.setProperty("auto_ban_minutes", checked.autoBanMinutes.toString())
            props.setProperty("daily_stop_time", checked.dailyStopTime)
            props.setProperty("idle_stop_minutes", checked.idleStopMinutes.toString())
            props.setProperty("low_space_mb", checked.lowSpaceMb.toString())
            props.setProperty("admin_allowlist", checked.adminAllowlist)
            props.setProperty("global_maintenance", checked.globalMaintenance.toString())
            props.setProperty("global_maintenance_msg", checked.globalMaintenanceMsg)
            props.setProperty("ua_blocklist", checked.uaBlocklist)
            props.setProperty("bandwidth_kbps", checked.bandwidthKbps.toString())
            props.setProperty("daily_ip_limit", checked.dailyIpLimit.toString())
            props.setProperty("sensitive_guard", checked.sensitiveGuard.toString())
            props.setProperty("strict_methods", checked.strictMethods.toString())
            props.setProperty("global_headers", checked.globalHeaders)
            props.setProperty("log_no_ua", checked.logNoUa.toString())
            props.setProperty("backup_enabled", checked.backupEnabled.toString())
            props.setProperty("backup_time", checked.backupTime.ifEmpty { "03:00" })
            props.setProperty("backup_keep", checked.backupKeep.toString())
            props.setProperty("portal_accent", checked.portalAccent)
            savePropsLocked()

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
        synchronized(lock) {
            props.setProperty("startup_mode", STARTUP_MODE_CONFIRM)
            props.setProperty("https_enabled", "false")
            props.setProperty("https_port", DEFAULT_HTTPS_PORT.toString())
            props.setProperty("https_redirect", "false")
            props.setProperty("custom_domains", "")
            props.setProperty("portal_announcement", "")
            props.setProperty("portal_footer", "")
            props.setProperty("portal_theme", "green")
            props.setProperty("global_rate_limit", "0")
            props.setProperty("store_write_limit", "30")
            props.setProperty("login_max_fails", "5")
            props.setProperty("login_lock_minutes", "1")
            props.setProperty("session_timeout_minutes", "720")
            props.setProperty("frame_protect", "true")
            props.setProperty("log_keep_days", "0")
            props.setProperty("speedtest_enabled", "false")
            props.setProperty("healthz_enabled", "true")
            props.setProperty("worker_threads", "8")
            props.setProperty("rate_limit_exempt", "")
            props.setProperty("max_conn_per_ip", "0")
            props.setProperty("auto_ban_enabled", "false")
            props.setProperty("auto_ban_threshold", "20")
            props.setProperty("auto_ban_minutes", "10")
            props.setProperty("daily_stop_time", "")
            props.setProperty("idle_stop_minutes", "0")
            props.setProperty("low_space_mb", "500")
            props.setProperty("admin_allowlist", "")
            props.setProperty("global_maintenance", "false")
            props.setProperty("global_maintenance_msg", "")
            props.setProperty("ua_blocklist", "")
            props.setProperty("bandwidth_kbps", "0")
            props.setProperty("daily_ip_limit", "0")
            props.setProperty("sensitive_guard", "true")
            props.setProperty("strict_methods", "false")
            props.setProperty("global_headers", "")
            props.setProperty("log_no_ua", "false")
            props.setProperty("backup_enabled", "false")
            props.setProperty("backup_time", "03:00")
            props.setProperty("backup_keep", "7")
            props.setProperty("portal_accent", "")
            props.setProperty("dns_enabled", "false")
            props.setProperty("dns_port", DnsRules.DEFAULT_PORT.toString())
            props.setProperty("dns_upstream", DnsRules.DEFAULT_UPSTREAM)
            savePropsLocked()
            val restart = isRunning()
            if (restart) scheduleRestart(750L)
            return AdminUpdateOutcome(error = null, restart = restart, urls = adminUrlsFor(serverSnapshot(), true))
        }
    }

    private fun saveTlsLocked(identity: TlsIdentity) {
        tlsIdentity = identity
        try {
            TlsSupport.save(tlsDir, identity)
        } catch (_: Throwable) {
        }
    }

    override fun regenerateTls(resetRoot: Boolean): AdminUpdateOutcome {
        synchronized(lock) {
            try {
                val domains = s("custom_domains", "")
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
    override fun frameProtect(): Boolean = b("frame_protect", true)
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
    override fun adminAllowlist(): String = serverSnapshot().adminAllowlist
    override fun globalMaintenance(): Boolean = serverSnapshot().globalMaintenance
    override fun globalMaintenanceMsg(): String = serverSnapshot().globalMaintenanceMsg
    override fun uaBlocklist(): String = serverSnapshot().uaBlocklist
    override fun bandwidthKbps(): Int = serverSnapshot().bandwidthKbps
    override fun dailyIpLimit(): Int = serverSnapshot().dailyIpLimit
    override fun sensitiveGuard(): Boolean = serverSnapshot().sensitiveGuard
    override fun strictMethods(): Boolean = serverSnapshot().strictMethods
    override fun globalHeaders(): String = serverSnapshot().globalHeaders
    override fun logNoUa(): Boolean = serverSnapshot().logNoUa
    override fun backupEnabled(): Boolean = serverSnapshot().backupEnabled
    override fun backupTime(): String = serverSnapshot().backupTime
    override fun backupKeep(): Int = serverSnapshot().backupKeep
    override fun portalAccent(): String = serverSnapshot().portalAccent

    override fun deviceInfo(): DeviceInfo {
        val dir = if (dataDir.exists()) dataDir else dataDir.parentFile ?: dataDir
        return DeviceInfo(
            batteryPercent = -1,
            charging = false,
            diskFreeBytes = dir.usableSpace,
            diskTotalBytes = dir.totalSpace,
            storagePath = dataDir.absolutePath,
            nativeLoaded = false
        )
    }

    // ---------------------------------------------------------------------
    // 2.8.0（与手机版 2.5.1 起相同的本地 DNS 响应器）：自定义域名 / lanpage.lan 等解析到本机 IP
    // ---------------------------------------------------------------------

    private fun dnsPrefs(): Triple<Boolean, Int, String> {
        val enabled = b("dns_enabled", false)
        val port = (s("dns_port", DnsRules.DEFAULT_PORT.toString()).toIntOrNull() ?: DnsRules.DEFAULT_PORT)
            .let { if (DnsRules.isPortNumber(it)) it else DnsRules.DEFAULT_PORT }
        val upstream = s("dns_upstream", DnsRules.DEFAULT_UPSTREAM).ifBlank { DnsRules.DEFAULT_UPSTREAM }
        return Triple(enabled, port, upstream)
    }

    private fun localDnsNames(customDomains: String): List<String> {
        val out = LinkedHashSet<String>()
        out.addAll(DnsRules.cleanCustomDomains(customDomains))
        out.addAll(DnsRules.LOCAL_NAMES)
        try {
            for (o in localStore.siteOptions.all().values) {
                for (d in o.domains) {
                    if (!d.startsWith("*.") && d.isNotBlank()) out.add(d.lowercase())
                }
            }
        } catch (_: Throwable) {
        }
        return out.toList()
    }

    /** 2.9.0: 导入内置示例（聊天室来自 jar 内嵌资源；通用示例来自安装包「网站/示例网站」）。 */
    override fun importBuiltinSite(kind: String): Pair<Site?, String?> {
        if (kind == "demo") {
            val dir = File(File(homeDir, "网站"), "示例网站")
            if (dir.isDirectory) return importSiteFolder(dir, "dir.示例网站", "轻页示例站", true)
            return Pair(null, "未找到「网站/示例网站」文件夹；桌面版示例站随安装包提供，请查看安装目录")
        }
        synchronized(lock) {
            val staging = File(sitesDir, ".staging-chat-" + System.nanoTime())
            try {
                staging.deleteRecursively()
                staging.mkdirs()
                for (name in listOf("index.html", "style.css", "app.js")) {
                    val ins = DesktopBackend::class.java.getResourceAsStream("/chat-demo-site/$name")
                        ?: return Pair(null, "缺少内置聊天室示例资源：$name")
                    ins.use { input -> File(staging, name).outputStream().use { out -> input.copyTo(out) } }
                }
                val (site, err) = Sites.createFromStaging(sitesDir, staging, "示例聊天室", sites)
                if (site == null) return Pair(null, err ?: "导入失败")
                val updated = site.copy(dataEnabled = true)
                val list = sites + updated
                Sites.save(storeFile, list)
                sites = list
                localStore.siteOptions.set(
                    site.id,
                    SiteOptions(
                        description = "内置示例：可保存聊天记录与用户信息的聊天室（本地数据接口演示）",
                        category = "示例",
                        badge = "聊天",
                        searchEnabled = false,
                        portalBackButton = true
                    )
                )
                refreshMountsLocked()
                return Pair(updated, null)
            } catch (t: Throwable) {
                return Pair(null, "导入聊天室示例失败：${t.message ?: t.javaClass.simpleName}")
            } finally {
                try {
                    staging.deleteRecursively()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun stopDnsLocked() {
        val old = dnsServer
        dnsServer = null
        try {
            old?.stop()
        } catch (_: Throwable) {
        }
    }

    /** 按设置启动 DNS 响应器；失败只记录在 dnsError 里，不影响 HTTP 服务。 */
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
        val names = localDnsNames(s("custom_domains", ""))
        val listen = if (bindIp == "loopback") "127.0.0.1" else if (bindIp.isBlank()) "0.0.0.0" else bindIp
        try {
            val srv = LocalDnsServer(listen, port, names, ups) { primaryLanIp() }
            srv.start()
            dnsServer = srv
            dnsListenIp = listen
        } catch (t: Throwable) {
            val msg = t.message ?: t.javaClass.simpleName
            dnsError = "无法监听 UDP $port 端口：$msg（可能被其他程序占用；Linux 下 1024 以下端口需要管理员权限，标准 DNS 端口为 53）"
        }
    }

    override fun updateDnsSettings(enabled: Boolean, port: Int, upstream: String): AdminUpdateOutcome {
        if (!DnsRules.isPortNumber(port)) return AdminUpdateOutcome(error = "DNS 端口请填写 1–65535 之间的数字")
        val (ups, upErr) = DnsRules.parseUpstreams(upstream)
        if (ups == null) return AdminUpdateOutcome(error = upErr ?: "上游 DNS 不合法")
        val cleanUpstream = ups.joinToString(", ")
        synchronized(lock) {
            props.setProperty("dns_enabled", enabled.toString())
            props.setProperty("dns_port", port.toString())
            props.setProperty("dns_upstream", cleanUpstream)
            savePropsLocked()
            val rc = runningConfig
            if (rc != null) startDnsLocked(rc.bindIp) else dnsError = ""
        }
        return AdminUpdateOutcome(error = null, restart = false, urls = emptyList())
    }

    override fun dnsStatus(): DnsStatus {
        val (enabled, port, upstream) = dnsPrefs()
        val running = dnsServer
        if (running != null) {
            val st = running.stats()
            return st.copy(enabled = enabled, error = dnsError)
        }
        val names = localDnsNames(s("custom_domains", ""))
        val ifaces = try {
            lanInterfaces()
        } catch (_: Throwable) {
            emptyList()
        }
        val ip = primaryLanIp() ?: ifaces.firstOrNull()?.ip ?: ""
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
    // 杂项：资源加载、地址、端口设置
    // ---------------------------------------------------------------------

    private fun loadAssets(): AdminAssets? = try {
        fun read(name: String): String {
            val stream = DesktopBackend::class.java.getResourceAsStream("/admin/$name")
                ?: throw IllegalStateException("缺少后台资源 admin/$name")
            return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
        fun readOpt(name: String): String = try { read(name) } catch (_: Throwable) { "" }
        AdminAssets(
            read("index.html"), read("style.css"), read("app.js"),
            readOpt("viewer.js"), readOpt("viewer.css"),
            readOpt("nas.html"), readOpt("nas.css"), readOpt("nas.js"),
            readOpt("i18n.js")
        )
    } catch (t: Throwable) {
        println("  ! 后台界面资源加载失败：${t.message ?: t.javaClass.simpleName}")
        null
    }

    /** 程序内修改监听端口（--port 参数用）；端口可为 1–65535，默认 80。 */
    fun overridePort(port: Int): String? {
        if (port !in MIN_PORT..MAX_PORT) return "端口号 $port 无效，应为 1–65535"
        setProp("port", port.toString())
        return null
    }

    fun flush() {
        try {
            localStore.flush()
        } catch (_: Throwable) {
        }
    }

    fun primaryLanIp(): String? {
        val ifaces = lanInterfaces()
        if (ifaces.isEmpty()) return null
        // 优先 192.168.* / 10.* / 172.16-31.* 的常见内网地址
        fun score(ip: String): Int = when {
            ip.startsWith("192.168.") -> 0
            ip.startsWith("10.") -> 1
            Regex("^172\\.(1[6-9]|2[0-9]|3[01])\\.").containsMatchIn(ip) -> 2
            else -> 3
        }
        return ifaces.sortedWith(compareBy({ score(it.ip) }, { it.name })).first().ip
    }
}