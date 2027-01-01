package com.lanpage.app

import java.util.Locale

/**
 * Small dependency-free Markdown → HTML renderer for [SiteOptions.markdownRender]
 * (2.5.0). Covers the common README syntax: headings, paragraphs, bold/italic,
 * inline code, fenced code blocks, unordered / ordered lists, blockquotes,
 * horizontal rules, links and images. Raw HTML is escaped (safe by default).
 */
object Markdown {
    fun render(source: String): String {
        val lines = source.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val sb = StringBuilder(source.length * 2 + 64)
        var i = 0
        var inCode = false
        var listType = "" // "ul" | "ol" | ""
        val para = ArrayList<String>()

        fun flushPara() {
            if (para.isEmpty()) return
            sb.append("<p>").append(inline(para.joinToString(" "))).append("</p>\n")
            para.clear()
        }
        fun closeList() {
            if (listType.isNotEmpty()) {
                sb.append("</").append(listType).append(">\n")
                listType = ""
            }
        }
        while (i < lines.size) {
            val raw = lines[i]
            val line = raw.trimEnd()
            if (line.trimStart().startsWith("```")) {
                flushPara(); closeList()
                if (!inCode) {
                    inCode = true
                    sb.append("<pre><code>")
                } else {
                    inCode = false
                    sb.append("</code></pre>\n")
                }
                i++
                continue
            }
            if (inCode) {
                sb.append(WebPages.esc(raw)).append('\n')
                i++
                continue
            }
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> { flushPara(); closeList() }
                trimmed.matches(Regex("^#{1,6}\\s+.*")) -> {
                    flushPara(); closeList()
                    val level = trimmed.takeWhile { it == '#' }.length
                    val text = trimmed.drop(level).trim().replace(Regex("\\s+#+\\s*$"), "")
                    sb.append("<h").append(level).append('>').append(inline(text)).append("</h").append(level).append(">\n")
                }
                trimmed.matches(Regex("^(-{3,}|\\*{3,}|_{3,})$")) -> {
                    flushPara(); closeList(); sb.append("<hr>\n")
                }
                trimmed.startsWith(">") -> {
                    flushPara(); closeList()
                    sb.append("<blockquote>").append(inline(trimmed.drop(1).trim())).append("</blockquote>\n")
                }
                trimmed.matches(Regex("^[-*+]\\s+.*")) -> {
                    flushPara()
                    if (listType != "ul") { closeList(); sb.append("<ul>\n"); listType = "ul" }
                    sb.append("<li>").append(inline(trimmed.drop(2).trim())).append("</li>\n")
                }
                trimmed.matches(Regex("^\\d+[.)]\\s+.*")) -> {
                    flushPara()
                    if (listType != "ol") { closeList(); sb.append("<ol>\n"); listType = "ol" }
                    sb.append("<li>").append(inline(trimmed.replaceFirst(Regex("^\\d+[.)]\\s+"), ""))).append("</li>\n")
                }
                else -> para.add(trimmed)
            }
            i++
        }
        flushPara(); closeList()
        if (inCode) sb.append("</code></pre>\n")
        return sb.toString()
    }

    private val INLINE_CODE = Regex("`([^`]+)`")
    private val IMAGE = Regex("!\\[([^\\]]*)]\\(([^)\\s]+)(?:\\s+\"([^\"]*)\")?\\)")
    private val LINK = Regex("\\[([^\\]]+)]\\(([^)\\s]+)(?:\\s+\"([^\"]*)\")?\\)")
    private val BOLD = Regex("\\*\\*([^*]+)\\*\\*|__([^_]+)__")
    private val ITALIC = Regex("\\*([^*\\s][^*]*)\\*|_([^_\\s][^_]*)_")
    private val STRIKE = Regex("~~([^~]+)~~")

    /** Escapes HTML first, then applies inline Markdown; only http(s)/mailto/relative links are kept. */
    fun inline(text: String): String {
        val codeSlots = ArrayList<String>()
        var work = INLINE_CODE.replace(text) { m ->
            codeSlots.add("<code>" + WebPages.esc(m.groupValues[1]) + "</code>")
            "\u0001" + (codeSlots.size - 1) + "\u0001"
        }
        work = WebPages.esc(work)
        work = IMAGE.replace(work) { m ->
            val alt = m.groupValues[1]
            val url = safeUrl(m.groupValues[2])
            if (url == null) alt else "<img alt=\"$alt\" src=\"$url\" loading=\"lazy\">"
        }
        work = LINK.replace(work) { m ->
            val label = m.groupValues[1]
            val url = safeUrl(m.groupValues[2])
            if (url == null) label else "<a href=\"$url\" target=\"_blank\" rel=\"noopener noreferrer\">$label</a>"
        }
        work = BOLD.replace(work) { m -> "<strong>" + (m.groupValues[1].ifEmpty { m.groupValues[2] }) + "</strong>" }
        work = STRIKE.replace(work) { m -> "<del>" + m.groupValues[1] + "</del>" }
        work = ITALIC.replace(work) { m -> "<em>" + (m.groupValues[1].ifEmpty { m.groupValues[2] }) + "</em>" }
        // restore inline code
        work = Regex("\u0001(\\d+)\u0001").replace(work) { m -> codeSlots.getOrNull(m.groupValues[1].toIntOrNull() ?: -1) ?: "" }
        return work
    }

    private fun safeUrl(raw: String): String? {
        val url = raw.trim()
        val lower = url.lowercase(Locale.ROOT)
        if (url.isEmpty()) return null
        if (lower.startsWith("javascript:") || lower.startsWith("data:") || lower.startsWith("vbscript:")) return null
        return url.replace("\"", "%22").replace("<", "%3C").replace(">", "%3E")
    }
}