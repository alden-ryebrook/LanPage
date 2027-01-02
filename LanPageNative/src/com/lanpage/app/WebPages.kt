package com.lanpage.app

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class Palette(
    val primary: String,
    val dark: String,
    val soft: String,
    val bg: String,
    val card: String,
    val ink: String,
    val muted: String,
    val border: String
)

object Palettes {
    private val GREEN = Palette("#1E6B58", "#165446", "#E3EFE9", "#F5F2EB", "#FFFDF9", "#18231F", "#64706A", "#E5DFD3")
    private val INDIGO = Palette("#3451B2", "#273C88", "#E6EBFA", "#F4F5FA", "#FFFFFF", "#1B2140", "#5F6885", "#DDE2F2")
    private val BRICK = Palette("#A24B35", "#813826", "#F7E6E0", "#FAF3EF", "#FFFDFB", "#2B1D19", "#7A6660", "#EADBD4")
    private val AMBER = Palette("#8A5A12", "#6C450B", "#F6ECD8", "#FAF6EC", "#FFFDF8", "#282015", "#756857", "#E8DFCC")

    fun of(theme: String?): Palette = when (theme) {
        "indigo" -> INDIGO
        "brick" -> BRICK
        "amber" -> AMBER
        else -> GREEN
    }

    /**
     * 2.5.0: derives a palette from a custom #RRGGBB accent (portalAccent). Invalid or
     * empty accents fall back to the named theme palette.
     */
    fun of(theme: String?, accent: String?): Palette {
        val base = of(theme)
        val hex = accent?.trim().orEmpty()
        if (!Regex("^#[0-9A-Fa-f]{6}$").matches(hex)) return base
        val r = hex.substring(1, 3).toInt(16)
        val g = hex.substring(3, 5).toInt(16)
        val b = hex.substring(5, 7).toInt(16)
        fun mix(c: Int, target: Int, ratio: Double): Int = (c + (target - c) * ratio).toInt().coerceIn(0, 255)
        fun hx(r0: Int, g0: Int, b0: Int): String = String.format("#%02X%02X%02X", r0, g0, b0)
        val soft = hx(mix(r, 255, 0.88), mix(g, 255, 0.88), mix(b, 255, 0.88))
        val dark = hx(mix(r, 0, 0.3), mix(g, 0, 0.3), mix(b, 0, 0.3))
        return base.copy(primary = hex.uppercase(), dark = dark, soft = soft)
    }
}

/** 2.5.0: per-folder file count + total size shown in directory listings. */
data class DirSummary(val files: Int, val bytes: Long)

/** HTML pages shared by portal / directory listing / trust guide / notices / site unlock. */
object WebPages {
    const val TEXT_INLINE_MAX_BYTES = 1024L * 1024L

    fun willAttach(name: String, size: Long): Boolean {
        if (isHtmlPath(name)) return false
        if (isTextPath(name)) return size > TEXT_INLINE_MAX_BYTES
        return !isPreviewableMime(NativeCore.mimeType(name))
    }

    fun esc(text: String): String {
        val sb = StringBuilder(text.length + 16)
        for (ch in text) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&#39;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun fmtTime(ts: Long): String =
        if (ts <= 0L) "—" else SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(ts))

    private fun baseCss(p: Palette): String = StringBuilder().apply {
        append("*{box-sizing:border-box}")
        append("body{font-family:system-ui,-apple-system,'PingFang SC','Microsoft YaHei',sans-serif;background:${p.bg};color:${p.ink};margin:0;padding:28px 16px 36px}")
        append("a{color:${p.primary}}")
        append(".page{max-width:880px;margin:0 auto}")
        append(".top{display:flex;align-items:center;gap:12px;margin-bottom:18px;flex-wrap:wrap}")
        append(".logo{width:46px;height:46px;border-radius:14px;background:${p.primary};color:#FFF8E8;display:flex;align-items:center;justify-content:center;font-weight:800;font-size:15px;flex:none}")
        append(".kicker{font-size:11px;letter-spacing:.16em;color:${p.primary};font-weight:700;margin:0 0 3px}")
        append("h1{font-size:23px;margin:0}.sub{font-size:13px;color:${p.muted};margin:6px 0 0;line-height:1.6}")
        append(".pill{margin-left:auto;background:${p.soft};color:${p.primary};border-radius:999px;padding:6px 12px;font-size:12px;font-weight:700}")
        append(".card{background:${p.card};border:1px solid ${p.border};border-radius:20px;padding:18px;box-shadow:0 12px 26px rgba(20,37,32,.05)}")
        append(".btn{display:inline-block;background:${p.primary};color:#fff;text-decoration:none;border:0;border-radius:12px;padding:10px 16px;font-weight:700;font-size:14px;cursor:pointer}")
        append(".btn.ghost{background:${p.card};color:${p.primary};border:1px solid ${p.border}}")
        append("code{background:${p.soft};color:${p.primary};border-radius:6px;padding:1px 6px;font-family:ui-monospace,Menlo,monospace;font-size:.92em;word-break:break-all}")
        append(".foot{margin-top:24px;font-size:12px;color:${p.muted};display:flex;justify-content:space-between;gap:10px;flex-wrap:wrap}")
    }.toString()

    // ---------------------------------------------------------------------
    // Portal
    // ---------------------------------------------------------------------

    fun portal(
        title: String,
        subtitle: String,
        announcement: String,
        customFooter: String,
        list: List<SiteMount>,
        showAdminLink: Boolean,
        showTrustLink: Boolean,
        theme: String,
        accent: String = "",
        heat: Map<String, Int> = emptyMap(),
        onlineNow: Int = 0,
        totalRequests: Long = 0L
    ): String {
        val p = Palettes.of(theme, accent)
        val sb = StringBuilder()
        sb.append("<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">")
        sb.append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
        sb.append("<title>").append(esc(title)).append("</title><style>")
        sb.append(baseCss(p))
        sb.append(".lead{font-size:14px;color:${p.muted};margin:0 0 14px;line-height:1.65}")
        sb.append(".notice-bar{background:${p.soft};border:1px solid ${p.border};color:${p.primary};border-radius:14px;padding:11px 14px;font-size:13.5px;font-weight:600;line-height:1.6;margin:0 0 14px;white-space:pre-line}")
        sb.append(".search{width:100%;border:1px solid ${p.border};background:${p.card};border-radius:12px;padding:11px 13px;font-size:14px;color:${p.ink};margin:0 0 14px;outline:none}")
        sb.append(".search:focus{border-color:${p.primary}}")
        sb.append(".grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(240px,1fr));gap:14px}")
        sb.append("a.site{display:block;background:${p.card};border:1px solid ${p.border};border-radius:20px;padding:18px;text-decoration:none;color:${p.ink};box-shadow:0 12px 26px rgba(20,37,32,.05);transition:transform .15s ease,border-color .15s ease}")
        sb.append("a.site:hover{transform:translateY(-3px);border-color:${p.primary}}")
        sb.append("a.site .path{display:inline-block;font-family:ui-monospace,SFMono-Regular,Menlo,monospace;font-size:12px;font-weight:700;color:${p.primary};background:${p.soft};border-radius:999px;padding:4px 10px;margin-bottom:10px}")
        sb.append(".badge{display:inline-block;font-size:13px;margin-right:6px;vertical-align:middle;background:${p.soft};border-radius:8px;padding:1px 6px}")
        sb.append("a.site h2{font-size:18px;margin:0 0 6px;word-break:break-word}")
        sb.append("a.site .desc{font-size:12.5px;color:${p.muted};margin:0 0 6px;line-height:1.55}")
        sb.append("a.site p.hint{margin:0;font-size:12.5px;color:${p.muted};font-weight:600}")
        sb.append(".cat{font-size:13px;font-weight:800;color:${p.primary};margin:18px 0 10px;display:flex;align-items:center;gap:8px}")
        sb.append(".cat:before{content:'';width:4px;height:14px;border-radius:2px;background:${p.primary}}")
        sb.append(".heat{display:inline-block;font-size:11.5px;font-weight:700;color:${p.primary};background:${p.soft};border-radius:999px;padding:2px 8px;margin-left:6px;vertical-align:middle}")
        sb.append(".live{font-size:12px;color:${p.muted};margin:0 0 12px}")
        sb.append(".empty{background:${p.card};border:1px dashed ${p.border};border-radius:22px;padding:38px 22px;text-align:center}")
        sb.append(".empty .ic{width:56px;height:56px;border-radius:18px;background:${p.soft};color:${p.primary};display:flex;align-items:center;justify-content:center;font-weight:800;margin:0 auto 12px;font-size:17px}")
        sb.append(".empty h2{font-size:18px;margin:0 0 8px}.empty p{font-size:13px;color:${p.muted};line-height:1.7;margin:0}")
        sb.append(".foot a{color:${p.primary};font-weight:700;text-decoration:none}.foot a:hover{text-decoration:underline}")
        sb.append("</style></head><body><div class=\"page\">")
        sb.append("<header class=\"top\"><div class=\"logo\">&lt;/&gt;</div><div><p class=\"kicker\">LANPAGE · 轻页</p><h1>")
            .append(esc(title)).append("</h1>")
        if (subtitle.isNotBlank()) sb.append("<p class=\"sub\">").append(esc(subtitle)).append("</p>")
        sb.append("</div><span class=\"pill\">").append(list.size).append(" 个站点</span></header>")
        // 2.5.0: live counters (online devices / total visits) are shown on the admin overview instead,
        // keeping the public portal output stable between GET and HEAD (Content-Length must match).
        if (announcement.isNotBlank()) {
            sb.append("<div class=\"notice-bar\">").append(esc(announcement)).append("</div>")
        }
        if (list.isEmpty()) {
            sb.append("<div class=\"empty\"><div class=\"ic\">&lt;/&gt;</div><h2>还没有发布任何站点</h2>")
            sb.append("<p>在手机「轻页」里选择文件夹或文件（可原地引用，不占额外空间），会自动创建一个站点并分配访问路径（例如 <strong>/home/</strong>、<strong>/game/</strong>）。<br>也可以登录管理后台修改站点路径、名称、入口文件和访问策略。</p></div>")
        } else {
            sb.append("<p class=\"lead\">下面这些站点都运行在这台手机上。点开卡片即可访问；其他 HTML 页面也可以直接用 <code>/站点路径/</code> 互相链接。文本与图片可直接在浏览器打开，其他文件会提供下载。</p>")
            if (list.size >= 4) {
                sb.append("<input id=\"siteSearch\" class=\"search\" type=\"search\" placeholder=\"搜索站点名称、路径或简介…\" aria-label=\"搜索站点\">")
            }
            // 2.5.0: group cards by site category (sites without a category come last under "其他").
            val cats = LinkedHashSet<String>()
            for (m in list) if (m.opts.category.isNotBlank()) cats.add(m.opts.category)
            val groups = ArrayList<Pair<String, List<SiteMount>>>()
            for (c in cats) groups.add(Pair(c, list.filter { it.opts.category == c }))
            val uncategorized = list.filter { it.opts.category.isBlank() }
            if (uncategorized.isNotEmpty()) groups.add(Pair(if (cats.isEmpty()) "" else "其他", uncategorized))
            sb.append("<div id=\"siteGrid\">")
            for ((cat, members) in groups) {
                if (cat.isNotEmpty()) sb.append("<h2 class=\"cat\">").append(esc(cat)).append("</h2>")
                sb.append("<div class=\"grid\">")
                for (mount in members) {
                    val entry = mount.entry
                    val nonHtmlEntry = entry != null && !isHtmlPath(entry)
                    val hint = when {
                        nonHtmlEntry && mount.entryDownload -> "点击直接下载文件 →"
                        nonHtmlEntry -> "点击打开或下载文件 →"
                        else -> "点击打开站点 →"
                    }
                    val searchText = buildString {
                        append(mount.title).append(' ').append(mount.slug).append(' ')
                        append(mount.opts.badge).append(' ').append(mount.opts.description).append(' ').append(mount.opts.category)
                    }.lowercase(Locale.ROOT)
                    val h = heat[mount.slug] ?: 0
                    sb.append("<a class=\"site\" href=\"/").append(esc(mount.slug)).append("/\" data-search=\"")
                        .append(esc(searchText)).append("\" data-cat=\"").append(esc(cat)).append("\"><span class=\"path\">/")
                        .append(esc(mount.slug)).append("/</span>")
                    if (mount.opts.badge.isNotBlank()) sb.append("<span class=\"badge\">").append(esc(mount.opts.badge)).append("</span>")
                    if (h > 0) sb.append("<span class=\"heat\">今日 ").append(h).append(" 次访问</span>")
                    sb.append("<h2>").append(esc(mount.title)).append("</h2>")
                    if (mount.opts.description.isNotBlank()) sb.append("<p class=\"desc\">").append(esc(mount.opts.description)).append("</p>")
                    sb.append("<p class=\"hint\">").append(hint).append("</p></a>")
                }
                sb.append("</div>")
            }
            sb.append("</div>")
            if (list.size >= 4) {
                sb.append("<p id=\"searchEmpty\" class=\"lead\" style=\"margin-top:14px\" hidden>没有找到匹配的站点。</p>")
                sb.append("<script>")
                sb.append("(function(){var i=document.getElementById('siteSearch');if(!i)return;var cards=Array.prototype.slice.call(document.querySelectorAll('#siteGrid a.site'));")
                sb.append("var empty=document.getElementById('searchEmpty');i.addEventListener('input',function(){var q=(i.value||'').trim().toLowerCase();var n=0;")
                sb.append("cards.forEach(function(c){var hit=!q||(c.getAttribute('data-search')||'').indexOf(q)>=0;c.style.display=hit?'':'none';if(hit)n++;});")
                sb.append("Array.prototype.forEach.call(document.querySelectorAll('.cat'),function(h){var g=h.nextElementSibling;var show=false;if(g){Array.prototype.forEach.call(g.querySelectorAll('a.site'),function(x){if(x.style.display!=='none')show=true;});g.style.display=show?'':'none';}h.style.display=show?'':'none';});")
                sb.append("if(empty)empty.hidden=n>0;});})();")
                sb.append("</script>")
            }
        }
        sb.append("<footer class=\"foot\"><span>")
        sb.append(esc(if (customFooter.isBlank()) "由手机「轻页」在局域网共享 · 只读静态文件" else customFooter))
        sb.append("</span><span>")
        if (showTrustLink) sb.append("<a href=\"/trust\">HTTPS 证书信任引导</a> · ")
        if (showAdminLink) sb.append("<a href=\"/admin/\">管理后台 →</a>")
        sb.append("</span></footer></div></body></html>")
        return sb.toString()
    }

    // ---------------------------------------------------------------------
    // Directory listing
    // ---------------------------------------------------------------------

    private fun fileTime(ts: Long): String {
        return java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(java.util.Date(ts))
    }

    fun directory(
        siteTitle: String,
        displayPath: String,
        rel: String,
        visible: List<ContentEntry>,
        allowDownload: Boolean,
        theme: String,
        sortBy: String = "",
        order: String = "",
        filterQuery: String = "",
        totalCount: Int = -1,
        dirSummaries: Map<String, Any> = emptyMap(),
        injectHtml: String = "",
        accent: String = ""
    ): String {
        val p = Palettes.of(theme, accent)
        @Suppress("UNCHECKED_CAST")
        val summaries = dirSummaries as? Map<String, Any> ?: emptyMap()
        val sb = StringBuilder()
        sb.append("<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">")
        sb.append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
        sb.append("<title>目录 ").append(esc(displayPath)).append(" · ").append(esc(siteTitle)).append("</title><link rel=\"stylesheet\" href=\"/_lanpage/viewer.css\"><style>")
        sb.append("body{font-family:system-ui,-apple-system,'PingFang SC','Microsoft YaHei',sans-serif;background:${p.bg};color:${p.ink};margin:0;padding:28px 18px;}")
        sb.append(".wrap{max-width:780px;margin:0 auto}.kicker{font-size:12px;letter-spacing:.14em;color:${p.primary};font-weight:700;margin:0 0 6px}")
        sb.append("h1{font-size:22px;margin:0 0 12px;word-break:break-all}.tip{font-size:12.5px;color:${p.muted};line-height:1.7;margin:0 0 12px}")
        sb.append(".card{background:${p.card};border:1px solid ${p.border};border-radius:18px;padding:6px 16px;box-shadow:0 12px 30px rgba(20,37,32,.05)}")
        sb.append(".row{display:flex;align-items:center;gap:10px;padding:12px 2px;border-bottom:1px solid ${p.border}}.row:last-child{border-bottom:0}")
        sb.append("a.row{color:${p.ink};text-decoration:none}a.row:hover{color:${p.primary}}")
        sb.append(".row.file .main{display:flex;align-items:center;gap:12px;flex:1;min-width:0;color:inherit;text-decoration:none}.row.file .main:hover .name{color:${p.primary}}")
        sb.append(".txt{min-width:0;flex:1}.acts{display:flex;gap:6px;flex:none}")
        sb.append(".act{font-size:12px;font-weight:700;color:${p.primary};background:${p.soft};border:1px solid ${p.border};border-radius:9px;padding:5px 9px;text-decoration:none;white-space:nowrap}")
        sb.append(".act.strong{background:${p.primary};color:#FFF8E8;border-color:${p.primary}}")
        sb.append(".act.off{opacity:.45;pointer-events:none}")
        sb.append(".ic{width:34px;height:34px;border-radius:10px;background:${p.soft};color:${p.primary};display:flex;align-items:center;justify-content:center;font-size:11px;font-weight:700;flex:none}")
        sb.append(".name{font-size:15px;font-weight:600;word-break:break-all}.meta{font-size:12px;color:${p.muted};margin-top:2px}")
        sb.append(".foot{margin-top:16px;font-size:12px;color:${p.muted}}code{background:${p.soft};color:${p.primary};border-radius:6px;padding:1px 5px;font-family:ui-monospace,Menlo,monospace;font-size:.92em}")
        sb.append(".crumbs{font-size:12.5px;margin:0 0 8px;color:${p.muted};word-break:break-all}.crumbs a{color:${p.primary};text-decoration:none;font-weight:700}")
        sb.append(".filter{width:100%;border:1px solid ${p.border};background:${p.card};border-radius:12px;padding:10px 12px;font-size:14px;color:${p.ink};margin:0 0 10px;outline:none}.filter:focus{border-color:${p.primary}}")
        sb.append(".more{font-size:12.5px;color:${p.primary};font-weight:700;margin:8px 0 0}")
        sb.append("</style></head><body><div class=\"wrap\"><p class=\"kicker\">LanPage · 轻页 · ").append(esc(siteTitle))
            .append("</p><h1>目录 ").append(esc(displayPath)).append("</h1>")
        // 2.5.0: breadcrumb navigation (站点 / 子目录 / …)
        sb.append("<nav class=\"crumbs\" aria-label=\"面包屑导航\"><a href=\"/\">门户</a>")
        sb.append(" / <a href=\"/").append(esc(siteTitleToSlug(displayPath))).append("/\">").append(esc(siteTitle)).append("</a>")
        if (rel.isNotEmpty()) {
            val parts = rel.split('/').filter { it.isNotEmpty() }
            var acc = ""
            for ((pi, part) in parts.withIndex()) {
                acc = if (acc.isEmpty()) part else "$acc/$part"
                sb.append(" / ")
                if (pi == parts.lastIndex) sb.append("<strong>").append(esc(part)).append("</strong>")
                else sb.append("<a href=\"").append(pctEncodePath(acc) + "/").append("\">").append(esc(part)).append("</a>")
            }
        }
        sb.append("</nav>")
        sb.append("<p class=\"tip\">点击文件可在线预览：图片图集、音频播放器（歌单/进度/歌手/专辑封面）、视频边下边播、PDF、文本与压缩包目录查看；<strong>右键文件（手机长按或点 ⋯）可检查 MD5 / SHA-1 / SHA-256 哈希</strong>。压缩包内文件只读不可单独下载，可下载整个压缩包。需要直接下载时在地址后加 <code>?download=1</code>，或把路径改成 <code>/dl/站点/文件</code>。")
        if (!allowDownload) sb.append(" <strong>该站点已禁止下载文件，仅可直接预览的内容可打开。</strong>")
        sb.append("</p>")
        // 2.4.0: sort bar + online zip download
        val curSort = sortBy.trim().lowercase(Locale.ROOT).let { if (it in setOf("name", "size", "time")) it else "name" }
        val curDesc = order.trim().lowercase(Locale.ROOT) in setOf("desc", "down", "reverse")
        val nextOrder = if (curDesc) "asc" else "desc"
        fun sortHref(key: String): String = displayPath + "?sort=" + key + "&order=" + (if (key == curSort) nextOrder else "asc")
        sb.append("<p class=\"tip\">排序：")
        sb.append("<a class=\"act").append(if (curSort == "name") " strong" else "").append("\" href=\"").append(esc(sortHref("name"))).append("\">名称").append(if (curSort == "name" && curDesc) " ↓" else " ↑").append("</a> ")
        sb.append("<a class=\"act").append(if (curSort == "size") " strong" else "").append("\" href=\"").append(esc(sortHref("size"))).append("\">大小").append(if (curSort == "size" && curDesc) " ↓" else " ↑").append("</a> ")
        sb.append("<a class=\"act").append(if (curSort == "time") " strong" else "").append("\" href=\"").append(esc(sortHref("time"))).append("\">修改时间").append(if (curSort == "time" && curDesc) " ↓" else " ↑").append("</a>")
        if (allowDownload && visible.isNotEmpty()) {
            sb.append(" · <a class=\"act strong\" href=\"").append(esc(displayPath + "?zip=1")).append("\">打包下载 ZIP</a>")
        }
        sb.append("</p>")
        if (visible.size >= 8) {
            sb.append("<input id=\"dirFilter\" class=\"filter\" type=\"search\" placeholder=\"筛选当前目录的文件名…\" value=\"").append(esc(filterQuery)).append("\" aria-label=\"筛选文件名\">")
        }
        sb.append("<p id=\"filterEmpty\" class=\"tip\" hidden>没有匹配的文件。</p>")
        sb.append("<div class=\"card\" id=\"dirCard\" data-allow-download=\"").append(if (allowDownload) "1" else "0").append("\">")
        sb.append("<a class=\"row\" href=\"../\"><span class=\"ic\">↑</span><span><div class=\"name\">")
            .append(if (rel.isEmpty()) "站点门户" else "返回上一级").append("</div></span></a>")
        if (visible.isEmpty()) {
            sb.append("<div class=\"row\"><span class=\"meta\">这个目录是空的。</span></div>")
        }
        for (entry in visible) {
            val name = entry.name
            val href = pctEncodeSegment(name) + if (entry.isDirectory) "/" else ""
            if (entry.isDirectory) {
                val sum = summaries[name]
                val sumText = when (sum) {
                    is DirSummary -> " · ${sum.files} 个文件 · ${formatBytes(sum.bytes)}"
                    else -> ""
                }
                sb.append("<a class=\"row\" data-name=\"").append(esc(name.lowercase(Locale.ROOT))).append("\" href=\"").append(href).append("\"><span class=\"ic\">DIR")
                    .append("</span><span><div class=\"name\">").append(esc(name)).append("/</div><div class=\"meta\">文件夹").append(esc(sumText)).append("</div></span></a>")
                continue
            }
            val childRel = if (rel.isEmpty()) name else "$rel/$name"
            val attach = willAttach(childRel, entry.size)
            val kind = fileKindLabel(name)
            val timeText = if (entry.lastModified > 0L) " · " + fileTime(entry.lastModified) else ""
            val meta = formatBytes(entry.size) + " · " + kind + timeText + when {
                !allowDownload && attach -> " · 已禁止下载"
                attach -> " · 点击下载"
                else -> ""
            }
            val icon = esc(mimeShortLabel(name))
            val pk = FileTools.previewKind(name)
            val dataAttrs = " data-path=\"" + esc(childRel) + "\" data-url=\"" + esc(href) + "\" data-filename=\"" + esc(name) +
                "\" data-size=\"" + entry.size + "\" data-kind=\"" + pk + "\""
            if (!allowDownload && attach) {
                sb.append("<div class=\"row file\" data-name=\"").append(esc(name.lowercase(Locale.ROOT))).append("\"").append(dataAttrs).append("><span class=\"ic\">").append(icon)
                    .append("</span><span class=\"txt\"><div class=\"name\">").append(esc(name))
                    .append("</div><div class=\"meta\">").append(esc(meta)).append("</div></span></div>")
                continue
            }
            val viewHref = if (attach) "$href?download=1" else href
            val dlHref = "$href?download=1"
            sb.append("<div class=\"row file\" data-name=\"").append(esc(name.lowercase(Locale.ROOT))).append("\"").append(dataAttrs).append("><a class=\"main\" href=\"").append(viewHref).append("\"><span class=\"ic\">")
                .append(icon).append("</span><span class=\"txt\"><div class=\"name\">")
                .append(esc(name)).append("</div><div class=\"meta\">").append(esc(meta)).append("</div></span></a>")
            sb.append("<div class=\"acts\">")
            if (!attach) sb.append("<a class=\"act\" href=\"").append(href).append("\">打开</a>")
            if (allowDownload) sb.append("<a class=\"act strong\" href=\"").append(dlHref).append("\">下载</a>")
            sb.append("</div></div>")
        }
        sb.append("</div>")
        if (totalCount > visible.size) {
            sb.append("<p class=\"more\">本目录共有 ").append(totalCount).append(" 项，按当前限制只显示前 ").append(visible.size).append(" 项（可在管理后台调大「目录最多显示条数」）。</p>")
        }
        if (visible.size >= 8) {
            sb.append("<script>(function(){var i=document.getElementById('dirFilter'),card=document.getElementById('dirCard'),empty=document.getElementById('filterEmpty');if(!i||!card)return;")
            sb.append("var rows=Array.prototype.slice.call(card.querySelectorAll('.row[data-name]'));var up=card.querySelector('.row:not([data-name])');")
            sb.append("function apply(){var q=(i.value||'').trim().toLowerCase();var n=0;rows.forEach(function(r){var hit=!q||(r.getAttribute('data-name')||'').indexOf(q)>=0;r.style.display=hit?'':'none';if(hit)n++;});if(empty)empty.hidden=n>0||!q;}i.addEventListener('input',apply);if(i.value)apply();})();</script>")
        }
        sb.append("<p class=\"foot\">由手机「轻页」在局域网共享 · 只读静态文件</p>")
        if (injectHtml.isNotBlank()) sb.append("<div class=\"inject\">").append(injectHtml).append("</div>")
        sb.append("<script>window.__LP_ALLOW_DOWNLOAD__=").append(if (allowDownload) "true" else "false").append(";</script>")
        sb.append("<script defer src=\"/_lanpage/viewer.js\"></script>")
        sb.append("</div></body></html>")
        return sb.toString()
    }

    /** 2.5.0: rendered Markdown page (replaces the raw text when a site enables markdownRender). */
    fun markdownPage(siteTitle: String, slug: String, rel: String, htmlBody: String, theme: String, accent: String = "", injectHtml: String = "", backButton: Boolean = true): String {
        val p = Palettes.of(theme, accent)
        val sb = StringBuilder()
        sb.append("<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">")
        sb.append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
        sb.append("<title>").append(esc(rel.substringAfterLast('/'))).append(" · ").append(esc(siteTitle)).append("</title><style>")
        sb.append(baseCss(p))
        sb.append(".md{background:${p.card};border:1px solid ${p.border};border-radius:20px;padding:22px 24px;box-shadow:0 12px 26px rgba(20,37,32,.05);font-size:15px;line-height:1.8;word-break:break-word}")
        sb.append(".md h1{font-size:24px;margin:4px 0 14px;padding-bottom:8px;border-bottom:1px solid ${p.border}}.md h2{font-size:20px;margin:22px 0 10px}.md h3{font-size:17px;margin:18px 0 8px}.md h4,.md h5,.md h6{font-size:15px;margin:14px 0 6px}")
        sb.append(".md p{margin:8px 0}.md ul,.md ol{padding-left:22px;margin:8px 0}.md li{margin:4px 0}")
        sb.append(".md pre{background:${p.soft};border-radius:12px;padding:12px 14px;overflow:auto;font-size:13px;line-height:1.6}.md pre code{background:none;padding:0;color:${p.ink}}")
        sb.append(".md blockquote{margin:10px 0;padding:6px 14px;border-left:4px solid ${p.primary};background:${p.soft};border-radius:0 10px 10px 0;color:${p.muted}}")
        sb.append(".md img{max-width:100%;border-radius:10px}.md hr{border:0;border-top:1px solid ${p.border};margin:18px 0}")
        sb.append(".md table{border-collapse:collapse}.md a{color:${p.primary}}")
        sb.append("</style></head><body><div class=\"page\">")
        sb.append("<header class=\"top\"><div class=\"logo\">&lt;/&gt;</div><div><p class=\"kicker\">LANPAGE · /").append(esc(slug)).append("/</p><h1>").append(esc(siteTitle)).append("</h1>")
        sb.append("<p class=\"sub\">Markdown 在线预览 · <a href=\"").append(esc(pctEncodePath(rel))).append("?download=1\">下载源文件</a></p></div></header>")
        sb.append("<article class=\"md\">").append(htmlBody).append("</article>")
        if (injectHtml.isNotBlank()) sb.append("<div class=\"inject\">").append(injectHtml).append("</div>")
        sb.append("<footer class=\"foot\"><span>由手机「轻页」渲染 · 只读静态文件</span><a href=\"/").append(esc(slug)).append("/\">返回目录 →</a></footer>")
        sb.append("</div>")
        sb.append(backButtonCss(p, backButton))
        sb.append("</body></html>")
        return sb.toString()
    }

    /** Floating "back to portal" button CSS + markup, appended to decorated HTML pages (2.5.0). */
    fun backButtonCss(p: Palette, enabled: Boolean): String {
        if (!enabled) return ""
        return "<style>.lanpage-back{position:fixed;right:16px;bottom:18px;z-index:2147483000;background:${p.primary};color:#fff!important;text-decoration:none;border-radius:999px;padding:9px 15px;font:700 13px/1 system-ui,-apple-system,'PingFang SC',sans-serif;box-shadow:0 8px 22px rgba(0,0,0,.22)}.lanpage-back:hover{filter:brightness(1.08)}@media print{.lanpage-back{display:none}}</style>" +
            "<a class=\"lanpage-back\" href=\"/\" title=\"返回轻页门户\">← 返回门户</a>"
    }

    // ---------------------------------------------------------------------
    // Notices (blocked / rate limited / maintenance / errors / unlock)
    // ---------------------------------------------------------------------

    private fun noticeShell(
        p: Palette,
        code: String,
        heading: String,
        bodyHtml: String,
        extraHtml: String = ""
    ): String {
        return "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>${esc(code)} ${esc(heading)}</title><style>" +
            baseCss(p) +
            ".box{max-width:560px;margin:8vh auto 0;text-align:center}.big{font-size:40px;font-weight:800;color:${p.primary};margin:0 0 6px}" +
            ".msg{font-size:14px;color:${p.muted};line-height:1.8;margin:10px 0 0;white-space:pre-line}" +
            "</style></head><body><div class=\"box\"><div class=\"card\">" +
            "<div class=\"big\">${esc(code)}</div><h1 style=\"font-size:18px;margin:0 0 4px\">${esc(heading)}</h1>" +
            "<p class=\"msg\">${esc(bodyHtml)}</p>$extraHtml</div>" +
            "<p class=\"foot\" style=\"justify-content:center\"><span>LanPage · 轻页 · 局域网小站</span></p></div></body></html>"
    }

    fun notice(code: String, heading: String, message: String, theme: String): String =
        noticeShell(Palettes.of(theme), code, heading, message)

    fun unlockPage(siteTitle: String, slug: String, error: String?, theme: String): String {
        val p = Palettes.of(theme)
        val errHtml = if (!error.isNullOrBlank())
            "<p role=\"alert\" style=\"color:#B4483C;font-size:12.5px;font-weight:700;margin:0;text-align:left\">${esc(error)}</p>" else ""
        val form = "<form method=\"post\" action=\"/${esc(slug)}/_lanpage/unlock\" style=\"margin-top:14px;display:flex;flex-direction:column;gap:10px;text-align:left\">" +
            "<div style=\"text-align:center\">" +
            "<div class=\"lock\" style=\"margin:0 auto 12px\">🔒</div>" +
            "<h1 style=\"font-size:21px;margin:0 0 6px\">此网站受到保护</h1>" +
            "<p class=\"sub\" style=\"margin:0\">请输入访问密码后再进行访问。</p>" +
            "</div>" +
            "<label for=\"lanpage-pass\" style=\"font-size:12.5px;color:${p.muted};font-weight:700\">访问密码</label>" +
            "<input id=\"lanpage-pass\" name=\"pass\" type=\"password\" autocomplete=\"off\" autofocus placeholder=\"请输入访问密码\" style=\"border:1px solid ${p.border};border-radius:12px;padding:11px 12px;font-size:15px;color:${p.ink};background:#fff;width:100%;box-sizing:border-box\">" +
            errHtml +
            "<button class=\"btn\" type=\"submit\">验证并访问</button>" +
            "<p style=\"font-size:12px;color:${p.muted};margin:0;text-align:center\">验证通过后，这台设备 12 小时内无需重复输入密码；忘记密码请联系站点管理员。</p>" +
            "</form>"
        return "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<title>此网站受到保护 · ${esc(siteTitle)}</title><style>${baseCss(p)}.box{max-width:420px;margin:9vh auto 0}.lock{width:52px;height:52px;border-radius:16px;background:${p.soft};color:${p.primary};display:flex;align-items:center;justify-content:center;font-size:22px;font-weight:800;margin-bottom:12px}</style>" +
            "</head><body><div class=\"box\"><div class=\"card\"><p class=\"kicker\" style=\"text-align:center\">LANPAGE · ${esc(siteTitle)} · /${esc(slug)}/</p>$form</div></div></body></html>"
    }

    /**
     * 3.9.0: 网盘式提取码输入页。标题 / 主标题 / 说明 / 输入框提示 / 按钮文字都可在后台自定义。
     * 页面不会显示站点名称或“不同提取码对应不同文件”的提示，避免暴露差异。
     */
    fun extractPage(opts: SiteOptions, slug: String, error: String?, theme: String): String {
        val p = Palettes.of(theme)
        val pageTitle = opts.extractTitle.ifBlank { "文件提取" }
        val heading = opts.extractHeading.ifBlank { "该文件受到保护" }
        val message = opts.extractMessage.ifBlank { "请输入提取码后获取文件" }
        val placeholder = opts.extractPlaceholder.ifBlank { "请输入提取码" }
        val buttonText = opts.extractButton.ifBlank { "提取文件" }
        val errHtml = if (!error.isNullOrBlank())
            "<p role=\"alert\" style=\"color:#B4483C;font-size:12.5px;font-weight:700;margin:0;text-align:left\">${esc(error)}</p>" else ""
        val form = "<form method=\"post\" action=\"/${esc(slug)}/_lanpage/extract\" style=\"margin-top:14px;display:flex;flex-direction:column;gap:10px;text-align:left\">" +
            "<div style=\"text-align:center\">" +
            "<div class=\"lock\" style=\"margin:0 auto 12px\">🔒</div>" +
            "<h1 style=\"font-size:21px;margin:0 0 6px\">${esc(heading)}</h1>" +
            "<p class=\"sub\" style=\"margin:0\">${esc(message)}</p>" +
            "</div>" +
            "<label for=\"lanpage-code\" style=\"font-size:12.5px;color:${p.muted};font-weight:700\">提取码</label>" +
            "<input id=\"lanpage-code\" name=\"code\" type=\"text\" autocomplete=\"off\" autocapitalize=\"off\" spellcheck=\"false\" autofocus placeholder=\"${esc(placeholder)}\" style=\"border:1px solid ${p.border};border-radius:12px;padding:11px 12px;font-size:15px;color:${p.ink};background:#fff;width:100%;box-sizing:border-box\">" +
            errHtml +
            "<button class=\"btn\" type=\"submit\">${esc(buttonText)}</button>" +
            "<p style=\"font-size:12px;color:${p.muted};margin:0;text-align:center\">验证通过后，这台设备 12 小时内无需重复输入；如无法提取请联系分享人。</p>" +
            "</form>"
        return "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<title>${esc(pageTitle)}</title><style>${baseCss(p)}.box{max-width:420px;margin:9vh auto 0}.lock{width:52px;height:52px;border-radius:16px;background:${p.soft};color:${p.primary};display:flex;align-items:center;justify-content:center;font-size:22px;font-weight:800;margin-bottom:12px}</style>" +
            "</head><body><div class=\"box\"><div class=\"card\"><p class=\"kicker\" style=\"text-align:center\">LANPAGE</p>$form</div></div></body></html>"
    }

    // ---------------------------------------------------------------------
    // Trust guide (/trust)
    // ---------------------------------------------------------------------

    fun trustPage(
        httpBase: String,
        httpsUrl: String,
        httpsPort: Int,
        info: TlsCertInfo?,
        active: Boolean,
        theme: String
    ): String {
        val p = Palettes.of(theme)
        val sb = StringBuilder()
        sb.append("<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">")
        sb.append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
        sb.append("<title>HTTPS 证书信任引导 · 轻页</title><style>")
        sb.append(baseCss(p))
        sb.append(".steps{font-size:13.5px;line-height:1.85;color:${p.ink};padding-left:20px;margin:10px 0 0}")
        sb.append(".steps li{margin-bottom:6px}.fp{font-family:ui-monospace,Menlo,monospace;font-size:12px;word-break:break-all;background:${p.soft};color:${p.primary};border-radius:8px;padding:6px 8px;margin-top:6px;display:block}")
        sb.append("h2{font-size:16px;margin:0 0 4px}.block{margin-top:14px}.block:first-child{margin-top:0}")
        sb.append("</style></head><body><div class=\"page\">")
        sb.append("<header class=\"top\"><div class=\"logo\">&lt;/&gt;</div><div><p class=\"kicker\">LANPAGE · 本地 HTTPS</p><h1>让浏览器信任本地 HTTPS 证书</h1>")
        sb.append("<p class=\"sub\">把下面的根证书安装为设备的受信任证书，之后访问 HTTPS 地址就不会再出现“不安全”警告。</p></div></header>")
        if (!active || info == null) {
            sb.append("<div class=\"card\"><h2>HTTPS 还没有开启</h2>")
            sb.append("<p class=\"lead\" style=\"margin:8px 0 0\">请先在手机 App 或管理后台的「HTTPS 与证书」里开启 HTTPS。开启后回到本页即可下载根证书。</p></div>")
        } else {
            sb.append("<div class=\"card\">")
            sb.append("<h2>1. 下载根证书</h2>")
            sb.append("<p class=\"lead\" style=\"margin:6px 0 10px\">这是这台手机本地生成的根证书（CA），只用于给本机局域网小站签发证书。下载后请核对下面的指纹再安装。</p>")
            sb.append("<a class=\"btn\" href=\"/ca.crt\">下载根证书 lanpage-ca.crt</a> ")
            sb.append("<a class=\"btn ghost\" href=\"").append(esc(httpsUrl)).append("\">打开 HTTPS 地址</a>")
            sb.append("<p style=\"margin:12px 0 0;font-size:12.5px;color:${p.muted}\">HTTPS 端口：<strong>").append(httpsPort).append("</strong> · HTTPS 地址：<code>").append(esc(httpsUrl)).append("</code></p>")
            sb.append("<p style=\"font-size:12.5px;color:${p.muted};margin:10px 0 0\">根证书 SHA-256 指纹：</p><span class=\"fp\">").append(esc(info.caFingerprint)).append("</span>")
            sb.append("<p style=\"font-size:12.5px;color:${p.muted};margin:8px 0 0\">服务器证书 SHA-256 指纹：</p><span class=\"fp\">").append(esc(info.serverFingerprint)).append("</span>")
            sb.append("<p style=\"font-size:12px;color:${p.muted};margin:8px 0 0\">服务器证书包含的地址：").append(esc((info.dnsNames + info.ipAddresses).joinToString("、"))).append(" · 有效期至 ").append(esc(fmtTime(info.serverNotAfter))).append("</p>")
            sb.append("</div>")
            sb.append("<div class=\"card\" style=\"margin-top:14px\"><div class=\"block\"><h2>2. 把根证书安装为受信任证书</h2>")
            sb.append("<p class=\"lead\" style=\"margin:6px 0 0\">只安装一次即可；重新打开 HTTPS 后，同一 Wi‑Fi 下的其他设备也需要各自安装这个根证书。</p></div>")
            sb.append("<div class=\"block\"><h2>Android</h2>")
            sb.append("<p class=\"lead\" style=\"margin:8px 0 0;padding:8px 10px;border-radius:8px;background:#FFF4E5;color:#8A4B00\">看到“你的连接不是专用连接 / NET::ERR_CERT_AUTHORITY_INVALID”= 这台设备还没有信任轻页根证书。按下面步骤装一次即可。如果就在运行轻页的这台手机上访问，可直接打开轻页 App →「HTTPS 证书与信任引导」→「安装根证书到本机」一键调起系统安装界面。</p>")
            sb.append("<ol class=\"steps\"><li>在本页点「下载根证书」（文件名 <code>lanpage-ca.crt</code>）。</li>")
            sb.append("<li><strong>必须选「CA 证书」安装，不要选「VPN 和应用」</strong>（选错分类 Chrome 不会信任它）：<br>· 小米 / HyperOS：设置 → 更多设置 → 系统安全 → 加密与凭据 → 安装证书 → CA 证书<br>· 华为 / 荣耀：设置 → 安全 → 更多安全设置 → 加密和凭据 → 从存储设备安装 → CA 证书<br>· OPPO / vivo / 一加 / 真我：设置 → 安全（或隐私）→ 系统安全 → 加密与凭据 → 安装证书 → CA 证书<br>· 原生 Android / 三星：设置 → 安全 → 加密与凭据 → 安装证书 → CA 证书（可在设置里直接搜索“CA 证书”）</li>")
            sb.append("<li>选择刚下载的 <code>lanpage-ca.crt</code>，按提示确认安装（可能需要输入锁屏密码）。</li>")
            sb.append("<li>从多任务里把浏览器<strong>彻底划掉再重新打开</strong> <code>").append(esc(httpsUrl)).append("</code>。</li>")
            sb.append("<li>验证是否成功：设置 → 安全 → 加密与凭据 → 受信任的凭据 →「用户」标签，应能看到 <code>LanPage Local Root CA</code>。</li>")
            sb.append("<li>仍然提示不受信任时：多数是装进了「VPN 和应用用户证书」——先删掉它，再按第 2 步重装到「CA 证书」；无痕模式、隐私空间 / 应用分身不会读取用户证书，请用普通窗口访问。</li></ol></div>")
            sb.append("<div class=\"block\"><h2>iPhone / iPad</h2><ol class=\"steps\"><li>用 Safari 打开本页并点「下载根证书」，在弹窗里允许下载描述文件。</li><li>打开「设置 → 已下载描述文件」安装它；再到「设置 → 通用 → 关于本机 → 证书信任设置」，为 LanPage Local Root CA 打开完全信任开关。</li><li>回到 Safari 重新打开 HTTPS 地址。</li></ol></div>")
            sb.append("<div class=\"block\"><h2>Windows</h2><ol class=\"steps\"><li>下载 <code>lanpage-ca.crt</code>，双击打开 →「安装证书」。</li><li>选择「本地计算机」或「当前用户」→「将所有的证书都放入下列存储」→ 浏览并选择「受信任的根证书颁发机构」→ 完成。</li><li>重启浏览器后打开 HTTPS 地址（Chrome / Edge 会直接信任；Firefox 可在设置中开启“使用操作系统证书存储”或手动导入）。</li></ol></div>")
            sb.append("<div class=\"block\"><h2>macOS</h2><ol class=\"steps\"><li>下载并双击 <code>lanpage-ca.crt</code>，把证书加入“系统”钥匙串。</li><li>在钥匙串访问里双击「LanPage Local Root CA」→ 信任 → 设为「始终信任」。</li><li>重启 Safari / Chrome 后打开 HTTPS 地址。</li></ol></div>")
            sb.append("</div>")
            sb.append("<div class=\"card\" style=\"margin-top:14px\"><h2>常见问题</h2><ol class=\"steps\">")
            sb.append("<li>不安装根证书也能用 HTTPS，只是浏览器会提示“证书不受信任”；点“继续访问”后同样可以打开页面。</li>")
            sb.append("<li>手机换了 Wi‑Fi、IP 变化后，到后台「HTTPS 与证书」点「重签服务器证书」，再用新地址访问即可；根证书不用重装。</li>")
            sb.append("<li>如果点了「重置根证书」，旧根证书立即失效，所有设备都需要重新下载安装新的根证书。</li>")
            sb.append("<li>想让浏览器不再弹警告，<strong>每个要访问的设备都要各自安装一次根证书</strong>；只在手机上装了，电脑 / 别的手机仍会提示。</li>")
            sb.append("<li>证书只对证书信息里列出的地址有效：手机 IP 变了或访问了没写进「自定义域名」的名字，会再次提示不受信任——到后台「HTTPS 与证书」重签服务器证书即可（根证书不用重装）。</li>")
            sb.append("<li><strong>关于自定义域名（如 aiuse.ai）：</strong>它只是写进证书的“名字”，轻页不会也不能替你修改公网 DNS。域名在公网指向别人的服务器时，浏览器当然打开的是外网网站。想让域名访问到这台手机有两种办法：① 在路由器自定义 DNS / 设备的 hosts 文件里把该域名指向手机 IP；② 在后台「HTTPS 与证书 → 本地 DNS」开启本地 DNS，把访问设备的 DNS 改成这台手机的 IP，再把域名填进「自定义域名」。</li>")
            sb.append("</ol></div>")
        }
        sb.append("<footer class=\"foot\"><span>LanPage · 轻页 · 本地 HTTPS</span><a href=\"/\">返回站点门户 →</a></footer>")
        sb.append("</div></body></html>")
        return sb.toString()
    }

    /** "/slug/sub/" → "slug" (first path segment of the directory listing URL). */
    private fun siteTitleToSlug(displayPath: String): String =
        displayPath.removePrefix("/").substringBefore('/').ifEmpty { "" }

    fun pctEncodePath(path: String): String = path.split('/').filter { it.isNotEmpty() }.joinToString("/") { pctEncodeSegment(it) }

    fun pctEncodeSegment(segment: String): String {
        val sb = StringBuilder()
        for (byte in segment.toByteArray(Charsets.UTF_8)) {
            val value = byte.toInt() and 0xFF
            val ch = value.toChar()
            val keep = (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch == '-' || ch == '.' || ch == '_' || ch == '~'
            if (keep) sb.append(ch) else sb.append('%').append(String.format(Locale.ROOT, "%02X", value))
        }
        return sb.toString()
    }
    private fun jsQuote(text: String): String {
        val sb = StringBuilder()
        for (ch in text) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '\'' -> sb.append("\\'")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '<' -> sb.append("\\u003c")
                '>' -> sb.append("\\u003e")
                '&' -> sb.append("\\u0026")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * 3.6.0: waiting room page for large downloads when adaptive concurrency is full.
     * Polls /<slug>/_lanpage/queue/status and automatically starts the download when it is the user's turn.
     */
    fun downloadWaitPage(
        siteTitle: String, slug: String, rel: String, totalBytes: Long,
        ticket: String, position: Int, ahead: Int, waitingCount: Int,
        maxConcurrent: Int, estWaitSec: Int, theme: String?
    ): String {
        val p = Palettes.of(theme)
        val fileName = rel.substringAfterLast('/')
        val dlUrl = "/" + slug + "/" + pctEncodePath(rel) + "?download=1&dq=" + ticket
        val statusUrl = "/" + slug + "/_lanpage/queue/status?path=" + pctEncodePath(rel) + "&dq=" + ticket
        val estText = if (estWaitSec >= 120) "${estWaitSec / 60} 分 ${estWaitSec % 60} 秒" else "$estWaitSec 秒"
        val sb = StringBuilder()
        sb.append("<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">")
        sb.append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1,viewport-fit=cover\">")
        sb.append("<meta name=\"theme-color\" content=\"").append(p.primary).append("\">")
        sb.append("<title>正在排队 · ").append(esc(fileName)).append("</title>")
        sb.append("<style>")
        sb.append("*{box-sizing:border-box}html,body{margin:0;min-height:100%;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI','PingFang SC','Microsoft YaHei',sans-serif;}")
        sb.append("body{background:radial-gradient(1200px 600px at 50% -10%,").append(p.soft).append(" 0%,").append(p.bg).append(" 55%,#fff 100%);color:").append(p.ink).append(";display:flex;align-items:center;justify-content:center;padding:20px 14px;min-height:100vh;}")
        sb.append(".card{width:100%;max-width:520px;background:").append(p.card).append(";border:1px solid ").append(p.border).append(";border-radius:24px;padding:28px 22px 22px;box-shadow:0 24px 70px rgba(0,0,0,.10);text-align:center;}")
        sb.append(".brand{display:inline-flex;align-items:center;gap:8px;font-size:12px;letter-spacing:.08em;color:").append(p.muted).append(";text-transform:uppercase;margin-bottom:18px;}")
        sb.append(".dot{width:8px;height:8px;border-radius:50%;background:").append(p.primary).append(";box-shadow:0 0 0 5px ").append(p.soft).append(";}")
        sb.append(".ring{width:112px;height:112px;margin:0 auto 18px;border-radius:50%;display:flex;flex-direction:column;align-items:center;justify-content:center;background:").append(p.soft).append(";border:1px solid ").append(p.border).append(";position:relative;}")
        sb.append(".ring:before{content:'';position:absolute;inset:-7px;border-radius:50%;border:2px dashed ").append(p.primary).append(";opacity:.35;animation:spin 14s linear infinite}")
        sb.append("@keyframes spin{to{transform:rotate(360deg)}}.ring small{font-size:12px;color:").append(p.muted).append("}.ring strong{font-size:34px;line-height:1.1;color:").append(p.primary).append(";font-variant-numeric:tabular-nums}")
        sb.append("h1{font-size:21px;margin:0 0 8px;letter-spacing:-.01em}.file{font-size:13px;color:").append(p.muted).append(";word-break:break-all;margin-bottom:16px;line-height:1.6}")
        sb.append(".lead{font-size:15px;line-height:1.75;margin:0 0 14px}.lead b{color:").append(p.primary).append(";font-size:18px}")
        sb.append(".info{background:").append(p.bg).append(";border:1px solid ").append(p.border).append(";border-radius:14px;padding:12px 14px;text-align:left;font-size:13px;line-height:1.8;color:").append(p.muted).append("}")
        sb.append(".info span{color:").append(p.ink).append(";font-weight:600}.bar{height:6px;border-radius:99px;background:").append(p.soft).append(";overflow:hidden;margin:18px 0 10px}.bar i{display:block;width:38%;height:100%;border-radius:99px;background:linear-gradient(90deg,transparent,").append(p.primary).append(",transparent);animation:slide 1.4s ease-in-out infinite}")
        sb.append("@keyframes slide{0%{transform:translateX(-120%)}100%{transform:translateX(320%)}}.hint{font-size:12px;color:").append(p.muted).append(";line-height:1.7;margin:0}.status{min-height:20px;font-size:12px;margin-top:10px;color:").append(p.primary).append(";font-weight:600}")
        sb.append("@media(max-width:420px){.card{padding:24px 16px 18px;border-radius:20px}.ring{width:96px;height:96px}.ring strong{font-size:29px}h1{font-size:19px}}")
        sb.append("</style></head><body><main class=\"card\">")
        sb.append("<div class=\"brand\"><i class=\"dot\"></i>LanPage · 轻页 · 下载排队</div>")
        sb.append("<div class=\"ring\"><small>当前排第</small><strong id=\"lpPos\">").append(position).append("</strong><small>位</small></div>")
        sb.append("<h1>下载请求较多，正在为你排队</h1>")
        sb.append("<div class=\"file\">").append(esc(fileName)).append(" · ").append(esc(formatBytes(totalBytes))).append("</div>")
        sb.append("<p class=\"lead\">前面还有 <b id=\"lpAhead\">").append(ahead).append("</b> 个下载任务<br>你是第 <b id=\"lpPosText\">").append(position).append("</b> 个，预计等待约 <b id=\"lpWait\">").append(esc(estText)).append("</b></p>")
        sb.append("<div class=\"info\">")
        sb.append("<div>同文件并发上限：<span id=\"lpLimit\">").append(maxConcurrent).append("</span> 个（按文件大小与本机上行带宽自动计算）</div>")
        sb.append("<div>当前排队人数：<span id=\"lpWaiting\">").append(waitingCount).append("</span> 人</div>")
        sb.append("<div>排序规则：先到先得，同一文件按队列顺序依次放行</div>")
        sb.append("</div>")
        sb.append("<div class=\"bar\"><i></i></div>")
        sb.append("<p class=\"hint\">请保持此页面打开。轮到你时会自动开始下载，无需手动刷新。</p>")
        sb.append("<div class=\"status\" id=\"lpStatus\">正在等待空闲下载通道…</div>")
        sb.append("</main><script>(function(){")
        sb.append("var statusUrl='").append(jsQuote(statusUrl)).append("';")
        sb.append("var dlUrl='").append(jsQuote(dlUrl)).append("';")
        sb.append("var timer=null,busy=false,started=false;")
        sb.append("function el(id){return document.getElementById(id);}")
        sb.append("function fmtSec(s){s=Math.max(0,Number(s)||0);return s>=120?Math.floor(s/60)+' 分 '+(s%60)+' 秒':s+' 秒';}")
        sb.append("function setText(id,v){var e=el(id);if(e)e.textContent=v;}")
        sb.append("function poll(){")
        sb.append("if(started||busy)return;busy=true;")
        sb.append("fetch(statusUrl,{cache:'no-store',credentials:'same-origin'}).then(function(r){")
        sb.append("if(r.status===401){location.reload();return null;}return r.json();}).then(function(d){")
        sb.append("busy=false;if(!d||started)return;")
        sb.append("if(d.ok===false){setText('lpStatus','排队信息已更新，正在重新排队…');location.href=location.pathname;return;}")
        sb.append("setText('lpPos',d.position);setText('lpPosText',d.position);setText('lpAhead',d.ahead);")
        sb.append("setText('lpWaiting',d.waiting);setText('lpLimit',d.maxConcurrent);setText('lpWait',fmtSec(d.estWaitSec));")
        sb.append("if(d.ready){started=true;setText('lpStatus','轮到你了，正在开始下载…');clearInterval(timer);setTimeout(function(){location.replace(dlUrl);},450);}")
        sb.append("else{setText('lpStatus','当前有 '+d.active+' 个下载进行中，等待队列前进中…');}")
        sb.append("}).catch(function(){busy=false;setText('lpStatus','网络波动，正在重试…');});}")
        sb.append("poll();timer=setInterval(poll,1000);")
        sb.append("document.addEventListener('visibilitychange',function(){if(!document.hidden)poll();});")
        sb.append("})();</script></body></html>")
        return sb.toString()
    }

}