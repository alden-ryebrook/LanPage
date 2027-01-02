package com.lanpage.app

import java.util.Locale

/**
 * 轻页 LanPage 0.0.2 · 共享多语言引擎。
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
    @Volatile private var segmentRegex: Regex? = null
    @Volatile private var segmentMap: Map<String, String> = emptyMap()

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

    /**
     * 供 Service / BroadcastReceiver 等非 Activity 组件调用：首次初始化 assets 词典，
     * 并按用户保存的语言设置加载（不会把已选语言重置为系统语言）。
     */
    fun ensureAndroid(context: Any) {
        // 用反射访问 Android API，保证同一份源码也能在桌面 JVM 内核上编译。
        val app: Any = try {
            context.javaClass.getMethod("getApplicationContext").invoke(context) ?: context
        } catch (_: Throwable) {
            context
        }
        if (loader == null) {
            init { code ->
                try {
                    val assets = app.javaClass.getMethod("getAssets").invoke(app)
                    val stream = assets.javaClass.getMethod("open", String::class.java)
                        .invoke(assets, "i18n/$code.tsv") as java.io.InputStream
                    stream.use { it.readBytes().toString(Charsets.UTF_8) }
                } catch (_: Throwable) {
                    null
                }
            }
        }
        val saved: String? = try {
            val prefs = app.javaClass
                .getMethod("getSharedPreferences", String::class.java, Int::class.javaPrimitiveType)
                .invoke(app, "lanpage_settings", 0)
            prefs.javaClass.getMethod("getString", String::class.java, String::class.java)
                .invoke(prefs, "language", null) as? String
        } catch (_: Throwable) {
            null
        }
        val code = languageForCode(saved ?: Locale.getDefault().toLanguageTag()).code
        if (currentCode != code) setLanguage(code)
    }

    fun translate(text: String): String {
        if (text.isEmpty() || currentCode == "zh-CN") return text
        val current = lookup(table, text)
        if (current != null) return current
        val fallback = lookup(english, text)
        if (fallback != null) return fallback
        // 动态拼接的提示（例如 “已创建站点「xxx」”）先按已知词条做最长匹配替换，
        // 避免运行时拼接后的句子查不到整句而回退成中文。
        val bySegments = translateSegments(text, table)
        if (bySegments != null) return bySegments
        val byEnglishSegments = translateSegments(text, english)
        if (byEnglishSegments != null) return byEnglishSegments
        return text
    }

    private fun lookup(map: Map<String, String>, text: String): String? {
        map[text]?.let { return it }
        if (text.indexOf('\n') >= 0 || text.indexOf('\t') >= 0) {
            val escaped = text.replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t")
            map[escaped]?.let { return it }
        }
        return null
    }

    private fun translateSegments(text: String, map: Map<String, String>): String? {
        if (map.isEmpty()) return null
        val rx = segmentRegex
        if (rx == null || segmentMap !== map) {
            synchronized(this) {
                if (segmentRegex == null || segmentMap !== map) {
                    val keys = map.keys.filter { it.isNotEmpty() }.sortedByDescending { it.length }
                    segmentMap = map
                    segmentRegex = if (keys.isEmpty()) null else Regex(keys.joinToString("|") { Regex.escape(it) })
                }
            }
        }
        val compiled = segmentRegex ?: return null
        var matched = false
        val replaced = compiled.replace(text) { m ->
            val hit = map[m.value]
            if (hit != null) { matched = true; hit } else m.value
        }
        return if (matched) replaced else null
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
        segmentRegex = null
        segmentMap = emptyMap()
    }

    private fun parse(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (line in raw.lineSequence()) {
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) continue
            val tab = line.indexOf('\t')
            if (tab <= 0) continue
            val key = unescapeKey(line.substring(0, tab))
            val value = line.substring(tab + 1)
            if (key.isNotEmpty() && value.isNotEmpty()) out[key] = value
        }
        return out
    }

    private fun unescapeKey(key: String): String {
        if (key.indexOf('\\') < 0) return key
        return key.replace("\\n", "\n").replace("\\t", "\t").replace("\\\\", "\\")
    }
}
