package com.lanpage.app

import java.util.Locale

/**
 * 3.9.0: 网盘式「提取码」条目。
 *
 * 一个站点可以配置多条提取码，每条提取码对应站点内的一个文件或文件夹（target 留空代表整个站点）。
 * 访客打开站点时只会看到统一的自定义提取页，输入不同提取码会进入各自对应的目标，
 * 页面和提示不会暴露“不同提取码对应不同内容”的差异。
 *
 * [name] / [identityId] / [note] 只保存在后台，用于管理员标记这条提取码发给了谁。
 */
data class ExtractCode(
    val code: String = "",
    val name: String = "",
    val identityId: String = "",
    val target: String = "",
    val note: String = "",
    val enabled: Boolean = true
)

object ExtractCodesRules {
    const val MAX_CODES = 100
    const val MAX_CODE_LEN = 64
    const val MAX_NAME_LEN = 40
    const val MAX_ID_LEN = 64
    const val MAX_NOTE_LEN = 120
    const val MAX_TITLE_LEN = 40
    const val MAX_HEADING_LEN = 60
    const val MAX_MESSAGE_LEN = 200
    const val MAX_PLACEHOLDER_LEN = 40
    const val MAX_BUTTON_LEN = 20

    private fun cleanSingleLine(raw: String?, max: Int): String? {
        val text = raw?.trim().orEmpty()
        if (text.any { it.code < 0x20 || it.code == 0x7F }) return null
        if (text.length > max) return null
        return text
    }

    fun cleanCode(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text.length > MAX_CODE_LEN) return null
        if (text.any { it.code < 0x20 || it.code == 0x7F }) return null
        return text
    }

    fun cleanName(raw: String?): String? = cleanSingleLine(raw, MAX_NAME_LEN)

    fun cleanIdentityId(raw: String?): String? = cleanSingleLine(raw, MAX_ID_LEN)

    fun cleanNote(raw: String?): String? = cleanSingleLine(raw, MAX_NOTE_LEN)

    /** 空字符串 / "." 表示整个站点；其余必须是站点内安全相对路径（不带开头的 /）。 */
    fun cleanTarget(raw: String?): String? {
        var text = raw?.trim().orEmpty().replace('\\', '/')
        while (text.startsWith("/")) text = text.substring(1)
        while (text.endsWith("/")) text = text.dropLast(1)
        if (text.isEmpty() || text == ".") return ""
        if (text.length > 200 || text.any { it.code < 0x20 || it.code == 0x7F }) return null
        if (text == "_lanpage" || text.startsWith("_lanpage/")) return null
        if (!NativeCore.isSafeRelativePath(text)) return null
        return text
    }

    /** 解析后台表格提交的「每行一条、字段用 Tab 分隔」文本。 */
    fun parseTable(raw: String?): Pair<List<ExtractCode>?, String?> {
        val text = raw.orEmpty().replace("\r\n", "\n").replace('\r', '\n')
        val out = ArrayList<ExtractCode>()
        if (text.isBlank()) return Pair(out, null)
        val seen = HashMap<String, Int>()
        var lineNo = 0
        for (line in text.split('\n')) {
            lineNo++
            if (line.isBlank()) continue
            val p = line.split('\t')
            val codeRaw = p.getOrNull(0).orEmpty()
            val nameRaw = p.getOrNull(1).orEmpty()
            val idRaw = p.getOrNull(2).orEmpty()
            val targetRaw = p.getOrNull(3).orEmpty()
            val noteRaw = p.getOrNull(4).orEmpty()
            val enabledRaw = p.getOrNull(5)?.trim()?.lowercase(Locale.ROOT)
            val allEmpty = codeRaw.isBlank() && nameRaw.isBlank() && idRaw.isBlank() && targetRaw.isBlank() && noteRaw.isBlank()
            if (allEmpty) continue
            val code = cleanCode(codeRaw) ?: return Pair(null, "第 $lineNo 行提取码为空或超过 $MAX_CODE_LEN 个字符")
            val name = cleanName(nameRaw) ?: return Pair(null, "第 $lineNo 行对方姓名超过 $MAX_NAME_LEN 个字符或包含控制字符")
            val id = cleanIdentityId(idRaw) ?: return Pair(null, "第 $lineNo 行身份 ID 超过 $MAX_ID_LEN 个字符或包含控制字符")
            val target = cleanTarget(targetRaw) ?: return Pair(null, "第 $lineNo 行对应文件/文件夹路径不合法：$targetRaw")
            val note = cleanNote(noteRaw) ?: return Pair(null, "第 $lineNo 行备注超过 $MAX_NOTE_LEN 个字符或包含控制字符")
            val enabled = when (enabledRaw) {
                null, "" -> true
                "0", "false", "no", "off", "否" -> false
                else -> true
            }
            val prev = seen[code]
            if (prev != null) return Pair(null, "第 $lineNo 行提取码「$code」与第 $prev 行重复")
            seen[code] = lineNo
            out.add(ExtractCode(code = code, name = name, identityId = id, target = target, note = note, enabled = enabled))
            if (out.size > MAX_CODES) return Pair(null, "每个站点最多设置 $MAX_CODES 条提取码")
        }
        return Pair(out, null)
    }

    fun encodeTable(list: List<ExtractCode>): String {
        val sb = StringBuilder()
        for (c in list) {
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(c.code.replace('\t', ' ').replace('\n', ' ')).append('\t')
                .append(c.name.replace('\t', ' ').replace('\n', ' ')).append('\t')
                .append(c.identityId.replace('\t', ' ').replace('\n', ' ')).append('\t')
                .append(c.target.replace('\t', ' ').replace('\n', ' ')).append('\t')
                .append(c.note.replace('\t', ' ').replace('\n', ' ')).append('\t')
                .append(if (c.enabled) "1" else "0")
        }
        return sb.toString()
    }

    fun cleanPageTitle(raw: String?): String? = cleanSingleLine(raw, MAX_TITLE_LEN)
    fun cleanHeading(raw: String?): String? = cleanSingleLine(raw, MAX_HEADING_LEN)

    fun cleanMessage(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.length > MAX_MESSAGE_LEN) return null
        if (text.any { (it.code < 0x20 && it != '\n') || it.code == 0x7F }) return null
        return text
    }

    fun cleanPlaceholder(raw: String?): String? = cleanSingleLine(raw, MAX_PLACEHOLDER_LEN)
    fun cleanButton(raw: String?): String? = cleanSingleLine(raw, MAX_BUTTON_LEN)
}
