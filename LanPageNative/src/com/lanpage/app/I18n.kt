package com.lanpage.app

/**
 * 轻页 LanPage 0.0.1 · 共享多语言引擎。
 *
 * Android 端从 assets/i18n/<code>.tsv 加载，Windows / Linux 桌面端从
 * classpath 的 i18n/<code>.tsv 加载。翻译文件采用 UTF-8 TSV：每行「中文原文<TAB>译文」，
 * 以 # 开头的行是注释。未命中的深层提示自动回退英文词条，再回退中文原文。
 */
object I18n {
    data class Language(val code: String, val nativeName: String)

    val LANGUAGES: List<Language> = listOf(
        Language("zh-CN", "简体中文"),
        Language("zh-TW", "繁體中文"),
        Language("en", "English"),
        Language("ja", "日本語"),
        Language("ko", "한국어"),
        Language("es", "Español"),
        Language("fr", "Français"),
        Language("de", "Deutsch"),
        Language("it", "Italiano"),
        Language("pt-BR", "Português (Brasil)"),
        Language("ru", "Русский"),
        Language("ar", "العربية"),
        Language("hi", "हिन्दी"),
        Language("id", "Bahasa Indonesia"),
        Language("vi", "Tiếng Việt"),
        Language("th", "ไทย"),
        Language("tr", "Türkçe"),
        Language("nl", "Nederlands"),
        Language("pl", "Polski"),
        Language("uk", "Українська"),
        Language("fa", "فارسی"),
        Language("ms", "Bahasa Melayu")
    )

    @Volatile private var currentCode: String = "zh-CN"
    @Volatile private var table: Map<String, String> = emptyMap()
    @Volatile private var english: Map<String, String> = emptyMap()
    @Volatile private var loader: ((String) -> String?)? = null

    fun init(loader: (String) -> String?) {
        this.loader = loader
        english = parse(loader("en").orEmpty())
        load(currentCode)
    }

    fun isRtl(): Boolean = currentCode == "ar" || currentCode == "fa"

    fun current(): Language = languageForCode(currentCode)

    fun languageForCode(code: String?): Language {
        val normalized = normalize(code)
        return LANGUAGES.firstOrNull { it.code.equals(normalized, ignoreCase = true) } ?: LANGUAGES.first()
    }

    fun normalize(code: String?): String {
        val raw = code?.trim()?.replace('_', '-').orEmpty()
        if (raw.isEmpty()) return "zh-CN"
        if (raw.equals("zh", true) || raw.startsWith("zh-CN", true) || raw.startsWith("zh-Hans", true)) return "zh-CN"
        if (raw.startsWith("zh-TW", true) || raw.startsWith("zh-HK", true) || raw.startsWith("zh-Hant", true)) return "zh-TW"
        if (raw.startsWith("pt", true)) return "pt-BR"
        return LANGUAGES.firstOrNull { it.code.equals(raw, ignoreCase = true) }?.code ?: "en"
    }

    fun setLanguage(code: String): Language {
        val lang = languageForCode(code)
        currentCode = lang.code
        load(lang.code)
        return lang
    }

    fun setLanguageFromLocale(locale: String?): Language = setLanguage(normalize(locale))

    fun translate(text: String): String {
        if (text.isEmpty() || currentCode == "zh-CN") return text
        val current = table[text]
        if (current != null) return current
        val fallback = english[text]
        if (fallback != null) return fallback
        return text
    }

    /** 兼容旧调用：把中文原文翻译为当前语言。 */
    fun tr(text: String): String = translate(text)

    fun tr(text: String?, fallback: String = ""): String = if (text == null) fallback else translate(text)

    private fun load(code: String) {
        if (code == "zh-CN") {
            table = emptyMap()
            return
        }
        val raw = try {
            loader?.invoke(code)
        } catch (_: Throwable) {
            null
        }
        table = parse(raw.orEmpty())
    }

    private fun parse(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (line in raw.lineSequence()) {
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) continue
            val tab = line.indexOf('\t')
            if (tab <= 0) continue
            val key = line.substring(0, tab)
            val value = line.substring(tab + 1)
            if (key.isNotEmpty() && value.isNotEmpty()) out[key] = value
        }
        return out
    }
}
