package com.lanpage.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.provider.OpenableColumns
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.CheckBox
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.io.File
import java.util.Locale

/**
 * The single screen of 轻页 (LanPage) 2.1: multiple sites under /<slug>/ plus
 * a web admin panel served by the same local HTTP server.
 * Plain Android framework views only: no WebView, no native UI toolkit.
 */
class MainActivity : Activity() {
    private data class SettingsSnapshot(
        val port: String,
        val bindMode: String,
        val manualIp: String,
        val autoStart: Boolean,
        val startupMode: String
    )

    private lateinit var prefs: SharedPreferences
    private lateinit var staging: File

    private val mainHandler = Handler(Looper.getMainLooper())

    // Settings state
    private var bindMode = "auto" // auto | iface:<name> | loopback | manual
    private var manualIp = ""
    private var portText = "8080"
    private var autoStart = true
    private var startupMode = STARTUP_MODE_CONFIRM
    private var savedSnapshot: SettingsSnapshot? = null

    // Runtime state
    private var runningSnapshot: RunningConfig? = null
    private var starting = false
    private var importInProgress = false
    private var notifPermissionAsked = false
    private var autoStartAttempted = false

    // Sites list cache signature
    private var sitesSignature = ""
    private var sitesBuilt = false

    // Network snapshot
    private var currentIfaces: List<LanIface> = emptyList()
    private var ipKeys: List<String> = emptyList()
    private var ipLabels: List<String> = emptyList()
    private var ifaceSignature = ""

    // Displayed address (used by copy / QR buttons)
    private var displayedUrl = ""
    private var displayedQrAllowed = false
    private var displayedAdminUrl = ""

    // Views - header / address
    private lateinit var statusPill: TextView
    private lateinit var addrCard: LinearLayout
    private lateinit var addrLabel: TextView
    private lateinit var addrPill: TextView
    private lateinit var addrUrl: TextView
    private lateinit var addrNote: TextView
    private lateinit var addrOther: TextView
    private lateinit var addrActions: LinearLayout
    private lateinit var copyBtn: TextView
    private lateinit var qrBtn: TextView
    private lateinit var startBtn: TextView
    private lateinit var stopBtn: TextView

    // Views - sites
    private lateinit var sitesCountText: TextView
    private lateinit var chooseFilesBtn: TextView
    private lateinit var chooseFolderBtn: TextView
    private lateinit var directFolderBtn: TextView
    private lateinit var directFilesBtn: TextView
    private lateinit var sitesListContainer: LinearLayout

    // Views - 2.6.0 public deploy card
    private lateinit var deployHeaderPill: TextView
    private lateinit var deployCardBody: LinearLayout
    private var deployBusy = false
    private var deployProvider = DeployProviders.GITHUB

    // Views - admin card
    private lateinit var adminStatusPill: TextView
    private lateinit var adminUrlText: TextView
    private lateinit var adminAltText: TextView
    private lateinit var adminUserText: TextView
    private lateinit var adminPassText: TextView
    private lateinit var adminHint: TextView
    private lateinit var copyAdminBtn: TextView
    private lateinit var copyCredsBtn: TextView
    private lateinit var openAdminBtn: TextView
    private lateinit var openInAppBtn: TextView
    private lateinit var resetPassBtn: TextView
    private lateinit var changeCredsBtn: TextView
    private lateinit var tlsInfoBtn: TextView

    // Views - settings
    private lateinit var settingsPill: TextView
    private lateinit var portInput: EditText
    private lateinit var ipSpinner: Spinner
    private lateinit var manualInput: EditText
    private lateinit var manualHint: TextView
    private lateinit var startupAutoBtn: TextView
    private lateinit var startupConfirmBtn: TextView
    private lateinit var startupManualBtn: TextView
    private lateinit var httpsInfoText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ServerController.ensureInit(this)
        prefs = getSharedPreferences(ServerController.PREFS_NAME, Context.MODE_PRIVATE)
        staging = File(filesDir, "import_staging")
        I18n.init { code ->
            try {
                assets.open("i18n/$code.tsv").bufferedReader(Charsets.UTF_8).use { it.readText() }
            } catch (_: Throwable) {
                null
            }
        }
        val savedLanguage = prefs.getString("language", null) ?: Locale.getDefault().toLanguageTag()
        I18n.setLanguage(savedLanguage)
        LegalNotices.registerLoader { code ->
            try {
                assets.open("legal/DISCLAIMER.$code.txt").bufferedReader(Charsets.UTF_8).use { it.readText() }
            } catch (_: Throwable) {
                null
            }
        }

        val snap = snapshotFromPrefs()
        savedSnapshot = snap
        applySnapshot(snap)

        buildUi()
        updateStartupModeButtons()
        syncRunningState()
        refreshIfaceOptions()
        refreshSites()
        refreshDeployCard()
        refreshTop()
        maybeShowFirstRunDisclaimer()
    }

    private fun maybeShowFirstRunDisclaimer() {
        if (prefs.getBoolean("disclaimer_accepted_v1", false)) return
        val body = textView(LegalNotices.fullText(), 12.5f, INK).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(18), dp(12), dp(18), dp(8))
        }
        val scroll = ScrollView(this).apply { addView(body) }
        val dialog = AlertDialog.Builder(this)
            .setTitle(I18n.tr(LegalNotices.TITLE_KEY))
            .setMessage(I18n.tr("请阅读并同意以下安全声明与免责声明后再使用本应用。"))
            .setView(scroll)
            .setCancelable(false)
            .setPositiveButton(I18n.tr("同意并继续")) { d, _ ->
                prefs.edit().putBoolean("disclaimer_accepted_v1", true).apply()
                d.dismiss()
            }
            .setNegativeButton(I18n.tr("退出")) { _, _ -> finishAffinity() }
            .create()
        dialog.setCanceledOnTouchOutside(false)
        dialog.show()
    }

    override fun onResume() {
        super.onResume()
        syncRunningState()
        reloadSettingsFromPrefs(false)
        refreshIfaceOptions()
        refreshSitesIfChanged()
        refreshDeployCard()
        refreshTop()
        if (!autoStartAttempted) {
            autoStartAttempted = true
            if (!ServerController.isRunning() && !starting) {
                when (startupMode) {
                    STARTUP_MODE_AUTO -> startWithCurrentSettings(auto = true)
                    STARTUP_MODE_CONFIRM -> showStartupConfirmPanel()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        syncRunningState()
        reloadSettingsFromPrefs(false)
        refreshIfaceOptions()
        refreshSitesIfChanged()
        refreshTop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            // Coming back from the browser / notification shade / quick settings
            // may mean the service stopped or the web admin changed settings.
            syncRunningState()
            reloadSettingsFromPrefs(false)
            refreshIfaceOptions()
            refreshSitesIfChanged()
            refreshDeployCard()
            refreshTop()
        }
    }

    @Deprecated("Deprecated in Android")
    override fun onBackPressed() {
        if (ServerController.isRunning() && !isFinishing) {
            moveTaskToBack(true)
            toast("共享仍在后台运行，可从通知栏停止")
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ---------------------------------------------------------------------
    // State & persistence
    // ---------------------------------------------------------------------

    private fun snapshotFromPrefs(): SettingsSnapshot {
        val rawPort = prefs.getString("port", "8080") ?: "8080"
        val port = rawPort.trim().toIntOrNull()?.let { if (it in 1024..65535) it.toString() else "8080" } ?: "8080"
        val mode = prefs.getString("bind_mode", "auto") ?: "auto"
        val manual = prefs.getString("manual_ip", "") ?: ""
        val autoLegacy = prefs.getBoolean("auto_start", true)
        val modeRaw = prefs.getString("startup_mode", null)
        val sm = when {
            modeRaw != null && isValidStartupMode(modeRaw) -> modeRaw
            !prefs.contains("startup_mode") && autoLegacy && prefs.contains("auto_start") -> STARTUP_MODE_CONFIRM
            else -> STARTUP_MODE_CONFIRM
        }
        return SettingsSnapshot(port, mode, manual, sm == STARTUP_MODE_AUTO, sm)
    }

    private fun applySnapshot(snap: SettingsSnapshot) {
        portText = snap.port
        bindMode = snap.bindMode
        manualIp = snap.manualIp
        autoStart = snap.autoStart
        startupMode = snap.startupMode
    }

    private fun persistSettings() {
        prefs.edit()
            .putString("port", portText)
            .putString("bind_mode", bindMode)
            .putString("manual_ip", manualIp)
            .putBoolean("auto_start", autoStart)
            .putString("startup_mode", startupMode)
            .apply()
        savedSnapshot = snapshotFromPrefs()
    }

    /** Picks up changes made from the web admin panel or another source. */
    private fun reloadSettingsFromPrefs(force: Boolean) {
        val snap = snapshotFromPrefs()
        if (!force && snap == savedSnapshot) return
        savedSnapshot = snap
        applySnapshot(snap)
        if (!::portInput.isInitialized) return
        if (portInput.text.toString() != portText) {
            portInput.setText(portText)
            portInput.setSelection(portInput.text.length)
        }
        updateStartupModeButtons()
        if (manualInput.text.toString() != manualIp) {
            manualInput.setText(manualIp)
            manualInput.setSelection(manualInput.text.length)
        }
        refreshIfaceOptions()
        updateManualVisibility()
        refreshManualHint()
        refreshTop()
    }

    private fun syncRunningState() {
        if (ServerController.isRunning()) {
            val config = ServerController.runningConfig
            if (config != null) runningSnapshot = config
        } else {
            runningSnapshot = null
        }
    }

    // ---------------------------------------------------------------------
    // UI construction
    // ---------------------------------------------------------------------

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun dp(value: Float): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun matchLp(bottomMarginDp: Int = 0, topMarginDp: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(bottomMarginDp)
            topMargin = dp(topMarginDp)
        }

    private fun textView(text: String, sizeSp: Float, color: Int, bold: Boolean = false): TextView {
        val view = TextView(this)
        view.text = I18n.tr(text)
        view.textSize = sizeSp
        view.setTextColor(color)
        if (bold) view.setTypeface(Typeface.DEFAULT_BOLD)
        return view
    }

    private fun rounded(
        bg: Int,
        radiusDp: Float,
        strokeColor: Int? = null,
        strokeDp: Float = 1f
    ): GradientDrawable {
        val drawable = GradientDrawable()
        drawable.shape = GradientDrawable.RECTANGLE
        drawable.setColor(bg)
        drawable.cornerRadius = dp(radiusDp).toFloat()
        if (strokeColor != null) drawable.setStroke(dp(strokeDp), strokeColor)
        return drawable
    }

    private fun buttonView(
        label: String,
        bg: Int,
        fg: Int,
        minHeightDp: Int,
        radiusDp: Float = 14f,
        bold: Boolean = true,
        strokeColor: Int? = null,
        rippleColor: Int = 0x221E6B58,
        fontSizeSp: Float = 15f
    ): TextView {
        val view = textView(label, fontSizeSp, fg, bold)
        view.gravity = Gravity.CENTER
        view.minHeight = dp(minHeightDp)
        view.isClickable = true
        view.isFocusable = true
        view.setPadding(dp(8), dp(7), dp(8), dp(7))
        val content = rounded(bg, radiusDp, strokeColor, 1f)
        view.background = RippleDrawable(ColorStateList.valueOf(rippleColor), content, null)
        return view
    }

    private fun actionLink(label: String, color: Int, onClick: () -> Unit): TextView {
        val view = textView(label, 12f, color, true)
        view.setPadding(dp(8), dp(5), dp(2), dp(5))
        view.isClickable = true
        view.isFocusable = true
        view.setOnClickListener { onClick() }
        return view
    }

    private fun cardView(): LinearLayout {
        val card = LinearLayout(this)
        card.orientation = LinearLayout.VERTICAL
        card.background = rounded(CARD, 22f, BORDER, 1f)
        card.setPadding(dp(18), dp(18), dp(18), dp(18))
        card.elevation = dp(1).toFloat()
        return card
    }

    private fun pill(label: String, fg: Int, bg: Int): TextView =
        textView(label, 12f, fg, true).apply {
            background = rounded(bg, 999f)
            setPadding(dp(10), dp(5), dp(10), dp(5))
        }

    private fun hideKeyboard(view: View) {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        } catch (_: Throwable) {
        }
    }

    private fun localizeViewTree(view: View) {
        if (view is TextView) {
            val cur = view.text?.toString()
            if (!cur.isNullOrEmpty()) {
                val translated = I18n.tr(cur)
                if (translated != cur) view.text = translated
            }
            val hint = view.hint?.toString()
            if (!hint.isNullOrEmpty()) {
                val translatedHint = I18n.tr(hint)
                if (translatedHint != hint) view.hint = translatedHint
            }
            return
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) localizeViewTree(view.getChildAt(i))
        }
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(BG)
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            setPadding(dp(16), dp(14), dp(16), dp(32))
        }
        scroll.addView(
            content,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        )
        setContentView(scroll)
        scroll.viewTreeObserver.addOnGlobalLayoutListener { localizeViewTree(scroll) }
        buildHeader(content)
        buildAddressCard(content)
        buildMainButtons(content)
        buildSitesCard(content)
        buildDeployCard(content)
        buildAdminCard(content)
        buildSettingsCard(content)
        buildSafetyCard(content)
        buildFooter(content)
    }

    private fun buildHeader(parent: LinearLayout) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val logo = ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        row.addView(logo, LinearLayout.LayoutParams(dp(46), dp(46)))

        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(textView("轻页", 26f, INK, true))
        val badge = textView("LANPAGE", 10f, GREEN, true).apply {
            letterSpacing = 0.12f
            background = rounded(GREEN_SOFT, 999f)
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }
        titleRow.addView(badge, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = dp(8) })
        titleCol.addView(titleRow)
        val subtitle = textView("手机上的本地网页小站 · 多站点 + 管理后台", 12f, MUTED)
        titleCol.addView(subtitle, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(2) })
        row.addView(titleCol, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ).apply { leftMargin = dp(10) })

        statusPill = textView("未启动", 12f, MUTED, true).apply {
            gravity = Gravity.CENTER
            background = rounded(0xFFEDE7DC.toInt(), 999f)
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        row.addView(statusPill)
        parent.addView(row, matchLp(16))
    }

    private fun buildAddressCard(parent: LinearLayout) {
        addrCard = cardView()
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        addrLabel = textView("启动后访问地址", 13f, MUTED)
        topRow.addView(addrLabel, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        addrPill = textView("尚未启动", 12f, MUTED, true).apply {
            background = rounded(0xFFEDE7DC.toInt(), 999f)
            setPadding(dp(10), dp(5), dp(10), dp(5))
        }
        topRow.addView(addrPill)
        addrCard.addView(topRow)

        addrUrl = textView("", 22f, INK, true).apply {
            typeface = Typeface.MONOSPACE
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        addrCard.addView(addrUrl, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })

        addrNote = textView("", 13f, MUTED).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        addrCard.addView(addrNote, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        addrOther = textView("", 12f, MUTED).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
            visibility = View.GONE
        }
        addrCard.addView(addrOther, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })

        addrActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        copyBtn = buttonView("复制地址", 0x33FFFFFF, Color.WHITE, 42, 12f, true, rippleColor = 0x55FFFFFF, fontSizeSp = 14f)
        qrBtn = buttonView("二维码", CREAM, GREEN_DARK, 42, 12f, true, rippleColor = 0x441E6B58, fontSizeSp = 14f)
        addrActions.addView(copyBtn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        addrActions.addView(qrBtn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ).apply { leftMargin = dp(10) })
        addrActions.visibility = View.GONE
        addrCard.addView(addrActions, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) })

        copyBtn.setOnClickListener { copyText("访问地址", displayedUrl) }
        qrBtn.setOnClickListener { showQrDialog(displayedUrl) }

        parent.addView(addrCard, matchLp(12))
    }

    private fun buildMainButtons(parent: LinearLayout) {
        startBtn = buttonView("启动局域网共享 →", GREEN, Color.WHITE, 56, 16f, true, rippleColor = 0x55FFFFFF, fontSizeSp = 17f)
        startBtn.setOnClickListener { onStartClicked() }
        parent.addView(startBtn, matchLp(10))

        stopBtn = buttonView("停止共享", RED_SOFT, RED, 50, 14f, true, rippleColor = 0x33B4483C, fontSizeSp = 15f)
        stopBtn.visibility = View.GONE
        stopBtn.setOnClickListener { stopSharing() }
        parent.addView(stopBtn, matchLp(8))
    }

    private fun buildSitesCard(parent: LinearLayout) {
        val card = cardView()
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(textView("网站站点", 18f, INK, true), LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        sitesCountText = textView("尚未导入", 12f, MUTED)
        header.addView(sitesCountText)
        card.addView(header)

        val desc = textView("选择一个文件夹，或一个 / 多个 HTML 文件（如 /home/、/game/）：默认原地引用，只记录系统授权，不复制文件、不占应用空间，几十 GB 的网站文件夹也能直接用。文本/图片/PDF/音视频直接打开，其他文件点击下载；路径、名称、入口和下载方式之后都能修改。", 13f, MUTED).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        card.addView(desc, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        val directRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        directFolderBtn = buttonView("选择文件夹", GREEN, Color.WHITE, 46, 13f, true, rippleColor = 0x55FFFFFF, fontSizeSp = 13.5f)
        directFilesBtn = buttonView("选择文件 / HTML", GREEN_SOFT, GREEN, 46, 13f, true, fontSizeSp = 13.5f)
        directFolderBtn.setOnClickListener { pickDirectFolder() }
        directFilesBtn.setOnClickListener { pickDirectFiles() }
        directRow.addView(directFolderBtn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.35f
        ))
        directRow.addView(directFilesBtn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ).apply { leftMargin = dp(10) })
        card.addView(directRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) })

        val desc2 = textView("复制导入（会占用应用存储空间，适合少量文件或需要独立保存的内容）", 12f, MUTED).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
            visibility = View.GONE
        }
        card.addView(desc2, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) })

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        chooseFilesBtn = buttonView("复制导入文件", CARD, INK, 44, 13f, true, strokeColor = BORDER, fontSizeSp = 13.5f)
        chooseFolderBtn = buttonView("复制导入文件夹", CARD, INK, 44, 13f, true, strokeColor = BORDER, fontSizeSp = 13.5f)
        chooseFilesBtn.setOnClickListener { pickHtmlFiles() }
        chooseFolderBtn.setOnClickListener { pickFolder() }
        btnRow.addView(chooseFilesBtn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        btnRow.addView(chooseFolderBtn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ).apply { leftMargin = dp(10) })
        btnRow.visibility = View.GONE
        card.addView(btnRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        val copyToggle = textView("改用复制导入（会占用应用空间）", 12.5f, GREEN, true).apply {
            setPadding(dp(2), dp(10), dp(2), dp(2))
            setOnClickListener {
                val show = desc2.visibility != View.VISIBLE
                desc2.visibility = if (show) View.VISIBLE else View.GONE
                btnRow.visibility = if (show) View.VISIBLE else View.GONE
                text = if (show) "收起复制导入" else "改用复制导入（会占用应用空间）"
            }
        }
        card.addView(copyToggle, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        // 2.5.0: one-tap demo site + ZIP archive import (copied into app storage).
        val extraRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(2), dp(4), dp(2), dp(0))
        }
        val demoBtn = buttonView("导入示例站点", GREEN_SOFT, GREEN, 38, 10f, true, fontSizeSp = 12.5f)
        val zipBtn = buttonView("导入 ZIP 压缩包", CARD, INK, 38, 10f, true, strokeColor = BORDER, fontSizeSp = 12.5f)
        demoBtn.setOnClickListener { onImportDemoClicked() }
        zipBtn.setOnClickListener { pickZipImport() }
        extraRow.addView(demoBtn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        extraRow.addView(zipBtn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ).apply { leftMargin = dp(8) })
        card.addView(extraRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        // 2.9.0: demo chat site (messages + users stored via local data API)
        val chatDemoBtn = buttonView("导入示例聊天室（含聊天记录与用户存储）", GREEN_SOFT, GREEN, 38, 10f, true, fontSizeSp = 12.5f)
        chatDemoBtn.setOnClickListener { onImportChatDemoClicked() }
        card.addView(chatDemoBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6); leftMargin = dp(2); rightMargin = dp(2) })

        sitesListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(sitesListContainer, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) })

        parent.addView(card, matchLp(14))
    }

    // ---------------------------------------------------------------------
    // 2.6.0: public deployment to GitHub Pages (in-app)
    // ---------------------------------------------------------------------

    private fun deployShortLabel(provider: String): String = when (provider) {
        DeployProviders.CLOUDFLARE -> "Cloudflare Pages"
        DeployProviders.NETLIFY -> "Netlify"
        else -> "GitHub Pages"
    }

    private fun currentDeployProvider(): String {
        if (deployProvider !in DeployProviders.ALL) deployProvider = DeployProviders.GITHUB
        return deployProvider
    }

    private fun saveDeployProvider(pv: String) {
        deployProvider = pv
        try {
            getSharedPreferences("lanpage_ui", MODE_PRIVATE).edit().putString("deploy_provider", pv).apply()
        } catch (_: Throwable) {
        }
    }

    private fun buildDeployCard(parent: LinearLayout) {
        try {
            deployProvider = getSharedPreferences("lanpage_ui", MODE_PRIVATE).getString("deploy_provider", DeployProviders.GITHUB) ?: DeployProviders.GITHUB
        } catch (_: Throwable) {
        }
        val card = cardView()
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(textView("公开部署（GitHub / Cloudflare / Netlify）", 18f, INK, true), LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        deployHeaderPill = pill("未连接", MUTED, 0xFFEDE7DC.toInt())
        header.addView(deployHeaderPill)
        card.addView(header)

        val desc = textView("局域网链接只能在同一个 Wi‑Fi 下打开；连接任一公网部署平台后，可把站点一键上传成公开网站，得到 https://… 公网链接（GitHub Pages / Cloudflare Pages / Netlify），任何人在公网都能访问。", 13f, MUTED).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        card.addView(desc, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        deployCardBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(deployCardBody, matchLp(0, 10))
        parent.addView(card, matchLp(14))
    }

    private fun deployStatusLabel(status: String): Pair<String, Int> = when (status.lowercase(Locale.ROOT)) {
        "built" -> Pair("已上线", GREEN)
        "building" -> Pair("构建中", GOLD)
        "queued" -> Pair("排队中", GOLD)
        "errored" -> Pair("构建失败", RED)
        else -> Pair(status.ifBlank { "未知" }, MUTED)
    }

    private fun deployTimeText(ts: Long): String =
        java.text.SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(java.util.Date(ts))

    /** Rebuilds the deploy card: provider picker, connection state, per-site deploy buttons and recent records. */
    private fun refreshDeployCard() {
        if (!::deployCardBody.isInitialized) return
        val mgr = try {
            ServerController.deployManager()
        } catch (_: Throwable) {
            null
        }
        val pv = currentDeployProvider()
        val acct = mgr?.account(pv)
        val connectedCount = DeployProviders.ALL.count { mgr?.account(it) != null }
        if (acct != null) {
            deployHeaderPill.text = "已连接 $connectedCount/${DeployProviders.ALL.size}"
            deployHeaderPill.setTextColor(GREEN)
            deployHeaderPill.background = rounded(GREEN_SOFT, 999f)
        } else {
            deployHeaderPill.text = if (connectedCount > 0) "已连接 $connectedCount/${DeployProviders.ALL.size}" else "未连接"
            deployHeaderPill.setTextColor(if (connectedCount > 0) GREEN else MUTED)
            deployHeaderPill.background = rounded(if (connectedCount > 0) GREEN_SOFT else 0xFFEDE7DC.toInt(), 999f)
        }

        val body = deployCardBody
        body.removeAllViews()

        // --- provider picker ---
        body.addView(textView("选择部署平台", 12.5f, INK, true))
        val pickRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((idx, p) in DeployProviders.ALL.withIndex()) {
            val short = when (p) {
                DeployProviders.CLOUDFLARE -> "Cloudflare"
                DeployProviders.NETLIFY -> "Netlify"
                else -> "GitHub"
            }
            val selected = p == pv
            val btn = buttonView(short, if (selected) GREEN else GREEN_SOFT, if (selected) Color.WHITE else GREEN, 38, 10f, true, fontSizeSp = 12.5f)
            btn.setOnClickListener {
                if (deployProvider == p) return@setOnClickListener
                saveDeployProvider(p)
                refreshDeployCard()
            }
            pickRow.addView(btn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (idx > 0) leftMargin = dp(6)
            })
        }
        body.addView(pickRow, matchLp(0, 6))

        // --- current provider account block ---
        val label = deployShortLabel(pv)
        if (acct != null) {
            val namePart = if (acct.name.isNotBlank() && acct.name != acct.login) " · ${acct.name}" else ""
            val detailPart = if (pv == DeployProviders.CLOUDFLARE && acct.detail.isNotBlank()) " · Account ${acct.detail.take(8)}…" else ""
            body.addView(textView("已连接 $label：${acct.login}$namePart$detailPart", 14f, INK, true).apply {
                setLineSpacing(dp(2).toFloat(), 1f)
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) })
            body.addView(textView("令牌 ${acct.hint} 只保存在本机 App 私有目录，不会显示在日志或备份里", 11.5f, MUTED).apply {
                setLineSpacing(dp(2).toFloat(), 1f)
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(3) })
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val discBtn = buttonView("断开 $label 账号", CARD, RED, 40, 11f, true, strokeColor = BORDER, fontSizeSp = 13f)
            discBtn.setOnClickListener { confirmDisconnectProvider(pv) }
            row.addView(discBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            body.addView(row, matchLp(0, 8))
        } else {
            val intro = when (pv) {
                DeployProviders.CLOUDFLARE -> "还没有连接 Cloudflare 账号。连接后站点会以 Direct Upload 方式直接上传到 Cloudflare Pages，公网链接形如 https://项目名.pages.dev/ 。"
                DeployProviders.NETLIFY -> "还没有连接 Netlify 账号。连接后站点会直接上传到 Netlify 站点，公网链接形如 https://站点名.netlify.app/ 。"
                else -> "还没有连接 GitHub 账号。连接后站点会推送到 GitHub 仓库并开启 GitHub Pages，公网链接形如 https://用户名.github.io/仓库名/ 。"
            }
            body.addView(textView(intro, 13f, MUTED).apply {
                setLineSpacing(dp(2.5f).toFloat(), 1f)
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) })
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val connBtn = buttonView("连接 $label 账号", GREEN, Color.WHITE, 42, 12f, true, rippleColor = 0x55FFFFFF, fontSizeSp = 13.5f)
            connBtn.setOnClickListener { showConnectProviderDialog(null) }
            row.addView(connBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            body.addView(row, matchLp(0, 8))
        }

        // --- sites ---
        val sites = try {
            ServerController.sites(this)
        } catch (_: Throwable) {
            emptyList()
        }
        val divider1 = View(this).apply { setBackgroundColor(BORDER) }
        body.addView(divider1, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply { topMargin = dp(12); bottomMargin = dp(10) })
        body.addView(textView("选择要公开的站点（将部署到 $label）", 13.5f, INK, true))
        if (sites.isEmpty()) {
            body.addView(textView("还没有站点：先在上方导入 HTML 文件或文件夹，再回来一键部署。", 12.5f, MUTED).apply {
                setLineSpacing(dp(2).toFloat(), 1f)
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(5) })
        } else {
            for (site in sites) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(7), 0, dp(2))
                }
                val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                textCol.addView(textView(site.title, 14f, INK, true))
                textCol.addView(textView("/${site.slug}/ · 局域网访问", 11.5f, MUTED))
                row.addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                val deployBtn = buttonView(if (acct == null) "连接后部署" else "部署到公网", GREEN_SOFT, GREEN, 38, 10f, true, fontSizeSp = 12.5f)
                deployBtn.setOnClickListener {
                    if (deployBusy) { toast("正在部署中，请稍候…"); return@setOnClickListener }
                    val curPv = currentDeployProvider()
                    if (ServerController.deployManager()?.account(curPv) == null) {
                        showConnectProviderDialog(site)
                    } else {
                        showDeployDialog(site)
                    }
                }
                row.addView(deployBtn, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = dp(8) })
                body.addView(row)
            }
        }

        // --- recent deployments ---
        val hist = try {
            mgr?.history() ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
        if (hist.isNotEmpty()) {
            val divider2 = View(this).apply { setBackgroundColor(BORDER) }
            body.addView(divider2, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply { topMargin = dp(12); bottomMargin = dp(10) })
            val titleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            titleRow.addView(textView("公开部署记录", 13.5f, INK, true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            titleRow.addView(textView("${hist.size} 条", 11.5f, MUTED))
            body.addView(titleRow)
            for (rec in hist.take(8)) {
                val item = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = rounded(0xFFFBF8F2.toInt(), 14f, 0xFFEFEAE0.toInt(), 1f)
                    setPadding(dp(11), dp(9), dp(11), dp(7))
                }
                val plabel = DeployProviders.label(rec.provider)
                val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                top.addView(textView("${rec.title.ifBlank { rec.slug }} · $plabel", 13.5f, INK, true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                val (stLabel, stColor) = deployStatusLabel(rec.status)
                val stBg = when (stColor) {
                    GREEN -> GREEN_SOFT
                    GOLD -> GOLD_SOFT
                    RED -> RED_SOFT
                    else -> 0xFFEDE7DC.toInt()
                }
                top.addView(pill(stLabel, stColor, stBg))
                item.addView(top)
                val kindPart = when (rec.provider) {
                    DeployProviders.GITHUB -> "${rec.repo} · 分支 ${rec.branch} · 提交 ${rec.commit.take(7)}"
                    DeployProviders.CLOUDFLARE -> "项目 ${rec.repo} · 部署 ${rec.commit.take(8)}"
                    DeployProviders.NETLIFY -> "站点 ${rec.repo} · 部署 ${rec.commit.take(8)}"
                    else -> rec.repo
                }
                item.addView(textView("$kindPart · ${deployTimeText(rec.ts)}", 11f, MUTED).apply {
                    setLineSpacing(dp(2).toFloat(), 1f)
                }, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(3) })
                val urlView = textView(rec.url, 12.5f, GREEN, true).apply {
                    typeface = Typeface.MONOSPACE
                    setLineSpacing(dp(2).toFloat(), 1f)
                }
                item.addView(urlView, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(3) })
                if (rec.statusText.isNotBlank()) {
                    item.addView(textView(rec.statusText, 11.5f, if (rec.status == "errored") RED else MUTED).apply {
                        setLineSpacing(dp(2).toFloat(), 1f)
                    }, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(2) })
                }
                val links = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                links.addView(actionLink("复制链接", GREEN) { copyText("公网链接", rec.url) })
                links.addView(actionLink("打开站点", GREEN) { openBrowser(rec.url) })
                links.addView(actionLink("刷新状态", GREEN) { refreshDeployRecord(rec) })
                links.addView(actionLink("删除记录", RED) { confirmDeleteDeployRecord(rec) })
                item.addView(links, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(1) })
                body.addView(item, matchLp(8, 8))
            }
        }
    }

    private fun showConnectProviderDialog(pendingSite: Site?) {
        val pv = currentDeployProvider()
        val label = deployShortLabel(pv)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        val stepsText: String
        val openLabel: String
        val openUrl: String
        val tokenLabel: String
        val tokenHint: String
        when (pv) {
            DeployProviders.CLOUDFLARE -> {
                stepsText = "1. 点“打开 Cloudflare 创建令牌”，在浏览器里登录或注册 Cloudflare。\n" +
                    "2. 创建 API 令牌（Custom token）：权限选 Account → Cloudflare Pages → Edit 和 Account → Account Settings → Read。\n" +
                    "3. 回到轻页，把令牌粘贴到下面（Account ID 可留空，自动使用第一个账户），点“验证并连接”。\n\n" +
                    "令牌只保存在这台手机的 App 私有目录，不会上传到别处。"
                openLabel = "打开 Cloudflare 创建令牌（需已登录 / 注册）"
                openUrl = "https://dash.cloudflare.com/profile/api-tokens"
                tokenLabel = "粘贴 Cloudflare API 令牌"
                tokenHint = "粘贴 Cloudflare API Token"
            }
            DeployProviders.NETLIFY -> {
                stepsText = "1. 点“打开 Netlify 生成令牌”，在浏览器里登录或注册 Netlify。\n" +
                    "2. 在 Personal access tokens 页面点 New access token，复制生成的令牌。\n" +
                    "3. 回到轻页，把令牌粘贴到下面，点“验证并连接”。\n\n" +
                    "令牌只保存在这台手机的 App 私有目录，不会上传到别处。"
                openLabel = "打开 Netlify 生成令牌（需已登录 / 注册）"
                openUrl = "https://app.netlify.com/user/applications#personal-access-tokens"
                tokenLabel = "粘贴 Netlify 访问令牌"
                tokenHint = "粘贴 Netlify 令牌"
            }
            else -> {
                stepsText = "1. 点“打开 GitHub 生成令牌”，在浏览器里登录或注册 GitHub。\n" +
                    "2. 在令牌页面勾选 repo 权限，点底部的 Generate new token，复制生成的令牌（ghp_… 开头）。\n" +
                    "3. 回到轻页，把令牌粘贴到下面，点“验证并连接”。\n\n" +
                    "令牌只保存在这台手机的 App 私有目录，不会上传到别处。"
                openLabel = "打开 GitHub 生成令牌（需已登录 / 注册）"
                openUrl = "https://github.com/settings/tokens/new?scopes=repo&description=LanPage"
                tokenLabel = "粘贴 GitHub 令牌"
                tokenHint = "ghp_… 或 github_pat_…"
            }
        }
        val steps = textView(stepsText, 12.5f, MUTED).apply { setLineSpacing(dp(2.5f).toFloat(), 1f) }
        box.addView(steps)

        val openBtn = buttonView(openLabel, GREEN_SOFT, GREEN, 42, 11f, true, fontSizeSp = 13f)
        openBtn.setOnClickListener { openBrowser(openUrl) }
        box.addView(openBtn, matchLp(0, 10))

        box.addView(textView(tokenLabel, 12f, MUTED), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })
        val tokenInput = EditText(this).apply {
            hint = tokenHint
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
            textSize = 14f
            setTextColor(INK)
            setHintTextColor(0xFF9AA39E.toInt())
            background = rounded(Color.WHITE, 12f, BORDER, 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        box.addView(tokenInput, matchLp(0, 4))

        val accountInput: EditText?
        if (pv == DeployProviders.CLOUDFLARE) {
            box.addView(textView("Cloudflare Account ID（可选，留空自动选择第一个账户）", 12f, MUTED), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) })
            accountInput = EditText(this).apply {
                hint = "例如 023e105f4ecef8ad9ca31a8372d0c353"
                inputType = InputType.TYPE_CLASS_TEXT
                isSingleLine = true
                textSize = 14f
                setTextColor(INK)
                setHintTextColor(0xFF9AA39E.toInt())
                background = rounded(Color.WHITE, 12f, BORDER, 1f)
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            box.addView(accountInput, matchLp(0, 4))
        } else {
            accountInput = null
        }

        val errText = textView("", 12.5f, RED).apply {
            visibility = View.GONE
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        box.addView(errText, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })

        val dialog = AlertDialog.Builder(this)
            .setTitle(I18n.tr("连接 $label 账号"))
            .setView(box)
            .setNegativeButton(I18n.tr("取消"), null)
            .setPositiveButton(I18n.tr("验证并连接"), null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                val token = tokenInput.text.toString().trim()
                if (token.isEmpty()) {
                    errText.text = "请先粘贴 $label 的访问令牌"
                    errText.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                val btn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                btn?.isEnabled = false
                btn?.text = "正在验证…"
                errText.visibility = View.GONE
                val accountId = accountInput?.text?.toString()?.trim().orEmpty()
                Thread {
                    val mgr = ServerController.deployManager()
                    val outcome = if (mgr == null) {
                        DeployOutcome(false, error = "部署模块不可用")
                    } else {
                        mgr.connect(pv, token, accountId)
                    }
                    runOnUiThread {
                        try {
                            if (outcome.ok) {
                                hideKeyboard(tokenInput)
                                dialog.dismiss()
                                toast(outcome.message ?: "已连接 $label 账号")
                                refreshDeployCard()
                                if (pendingSite != null) {
                                    val live = ServerController.sites(this).firstOrNull { it.id == pendingSite.id }
                                    if (live != null) showDeployDialog(live) else toast("站点已不存在")
                                }
                            } else {
                                errText.text = outcome.error ?: "连接失败"
                                errText.visibility = View.VISIBLE
                                btn?.isEnabled = true
                                btn?.text = "验证并连接"
                            }
                        } catch (_: Throwable) {
                        }
                    }
                }.start()
            }
        }
        try {
            dialog.show()
        } catch (t: Throwable) {
            toast("无法打开连接窗口：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun confirmDisconnectProvider(pv: String) {
        val label = deployShortLabel(pv)
        AlertDialog.Builder(this)
            .setTitle(I18n.tr("断开 $label 账号？"))
            .setMessage(I18n.tr("断开后会删除本机保存的 $label 令牌，下次部署需要重新粘贴；已经部署出去的网站不受影响，仍可正常访问。"))
            .setNegativeButton(I18n.tr("取消"), null)
            .setPositiveButton(I18n.tr("断开连接")) { _, _ ->
                try {
                    ServerController.deployManager()?.disconnect(pv)
                } catch (_: Throwable) {
                }
                toast("已断开 $label 账号")
                refreshDeployCard()
            }
            .show()
    }

    private fun showDeployDialog(site: Site) {
        val pv = currentDeployProvider()
        val label = deployShortLabel(pv)
        val acct = ServerController.deployManager()?.account(pv)
        if (acct == null) {
            showConnectProviderDialog(site)
            return
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        val intro = when (pv) {
            DeployProviders.CLOUDFLARE -> "将把站点「${site.title}」（/${site.slug}/）的全部网页文件以 Direct Upload 方式上传到 Cloudflare Pages，并生成任何人都能访问的公网链接（https://项目名.pages.dev/）。\n当前账号：${acct.login}"
            DeployProviders.NETLIFY -> "将把站点「${site.title}」（/${site.slug}/）的全部网页文件直接上传到 Netlify，并生成任何人都能访问的公网链接（https://站点名.netlify.app/）。\n当前账号：${acct.login}"
            else -> "将把站点「${site.title}」（/${site.slug}/）的全部网页文件上传到 GitHub Pages，并生成任何人都能访问的公网链接（https://用户名.github.io/仓库名/）。\n当前账号：@${acct.login}"
        }
        box.addView(textView(intro, 12.5f, MUTED).apply {
            setLineSpacing(dp(2.5f).toFloat(), 1f)
        })

        val targetLabel = when (pv) {
            DeployProviders.CLOUDFLARE -> "Cloudflare Pages 项目名（小写字母、数字、连字符；同名项目会更新为最新版本）"
            DeployProviders.NETLIFY -> "Netlify 站点名（小写字母、数字、连字符；同名站点会更新为最新版本）"
            else -> "仓库名（同名的轻页仓库会更新为新版本，不会覆盖别人的仓库）"
        }
        box.addView(textView(targetLabel, 12f, MUTED), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) })
        val defaultName = sanitizeHostName(site.slug + "-site", 58).ifEmpty { "my-site" }
        val repoInput = EditText(this).apply {
            setText(if (pv == DeployProviders.GITHUB) sanitizeRepoName(site.slug + "-site") else defaultName)
            hint = "例如 my-site"
            inputType = InputType.TYPE_CLASS_TEXT
            isSingleLine = true
            textSize = 14f
            setTextColor(INK)
            setHintTextColor(0xFF9AA39E.toInt())
            background = rounded(Color.WHITE, 12f, BORDER, 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        box.addView(repoInput, matchLp(0, 4))

        val privBox: CheckBox? = if (pv == DeployProviders.GITHUB) {
            CheckBox(this).apply {
                text = "部署为私有仓库（GitHub Pages 私有仓库通常需要付费套餐，默认不勾选）"
                textSize = 12.5f
                setTextColor(MUTED)
            }.also { cb ->
                box.addView(cb, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) })
            }
        } else null

        val tipText = when (pv) {
            DeployProviders.GITHUB -> "提示：隐藏文件（.git、.env 等）和密钥文件会自动跳过；单文件最大 20MB，总计最大 45MB。首次部署后通常 1–3 分钟生效。"
            else -> "提示：隐藏文件（.git、.env 等）和密钥文件会自动跳过；单文件最大 20MB，总计最大 45MB。上传完成后通常几秒到 1 分钟生效。"
        }
        val tip = textView(tipText, 11.5f, MUTED).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        box.addView(tip, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })

        val errText = textView("", 12.5f, RED).apply { visibility = View.GONE }
        box.addView(errText, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })

        val dialog = AlertDialog.Builder(this)
            .setTitle(I18n.tr("一键部署到 $label"))
            .setView(box)
            .setNegativeButton(I18n.tr("取消"), null)
            .setPositiveButton(I18n.tr("开始部署"), null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                val rawName = repoInput.text.toString()
                val target: String
                if (pv == DeployProviders.GITHUB) {
                    target = sanitizeRepoName(rawName)
                    if (target.isEmpty()) {
                        errText.text = "仓库名不合法：只能包含字母、数字、点、下划线和连字符，例如 my-site"
                        errText.visibility = View.VISIBLE
                        return@setOnClickListener
                    }
                } else {
                    target = sanitizeHostName(rawName, if (pv == DeployProviders.CLOUDFLARE) 58 else 63)
                    if (target.isEmpty()) {
                        errText.text = "名称不合法：只能包含小写字母、数字和连字符，例如 my-site"
                        errText.visibility = View.VISIBLE
                        return@setOnClickListener
                    }
                }
                hideKeyboard(repoInput)
                dialog.dismiss()
                runDeploy(site, pv, target, privBox?.isChecked ?: false)
            }
        }
        try {
            dialog.show()
        } catch (t: Throwable) {
            toast("无法打开部署窗口：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun runDeploy(site: Site, provider: String, targetName: String, privateRepo: Boolean) {
        if (deployBusy) { toast("正在部署中，请稍候…"); return }
        deployBusy = true
        val label = deployShortLabel(provider)
        val progress = AlertDialog.Builder(this)
            .setTitle(I18n.tr("正在部署到 $label…"))
            .setMessage(I18n.tr("准备中…"))
            .setCancelable(false)
            .create()
        try {
            progress.show()
        } catch (_: Throwable) {
        }
        Thread {
            val outcome = try {
                ServerController.deploySiteTo(provider, site.id, targetName, privateRepo, "", onProgress = { msg ->
                    runOnUiThread {
                        try {
                            progress.setMessage(I18n.tr(msg))
                        } catch (_: Throwable) {
                        }
                    }
                })
            } catch (t: Throwable) {
                DeployOutcome(false, error = "部署出错：${t.message ?: t.javaClass.simpleName}")
            }
            runOnUiThread {
                deployBusy = false
                try {
                    progress.dismiss()
                } catch (_: Throwable) {
                }
                refreshDeployCard()
                if (outcome.ok && outcome.url != null) {
                    showDeployResultDialog(site, outcome)
                } else {
                    AlertDialog.Builder(this)
                        .setTitle(I18n.tr("部署失败"))
                        .setMessage(I18n.tr(outcome.error ?: "未知错误，请稍后重试"))
                        .setPositiveButton(I18n.tr("知道了"), null)
                        .show()
                }
            }
        }.start()
    }

    private fun showDeployResultDialog(site: Site, outcome: DeployOutcome) {
        val url = outcome.url ?: return
        val tip = if (outcome.record?.provider == DeployProviders.GITHUB) {
            "首次部署通常 1–3 分钟生效；可在部署记录里点“刷新状态”查看是否已上线。"
        } else {
            "通常几秒到 1 分钟生效；可在部署记录里点“刷新状态”查看是否已上线。"
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(I18n.tr("部署成功：${site.title}"))
            .setMessage(I18n.tr("公网链接已生成：\n$url\n\n${outcome.message ?: ""}\n\n任何人（不需要同一个 Wi‑Fi）都可以打开这个链接。$tip"))
            .setNegativeButton(I18n.tr("关闭"), null)
            .setNeutralButton(I18n.tr("复制链接"), null)
            .setPositiveButton(I18n.tr("打开站点")) { _, _ -> openBrowser(url) }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                copyText("公网链接", url)
            }
        }
        try {
            dialog.show()
        } catch (t: Throwable) {
            toast("无法打开结果窗口：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun refreshDeployRecord(rec: DeployRecord) {
        if (deployBusy) { toast("正在处理中，请稍候…"); return }
        deployBusy = true
        Thread {
            val outcome = try {
                ServerController.deployManager()?.refreshRecord(rec.id)
                    ?: DeployOutcome(false, error = "部署模块不可用")
            } catch (t: Throwable) {
                DeployOutcome(false, error = "刷新失败：${t.message ?: t.javaClass.simpleName}")
            }
            runOnUiThread {
                deployBusy = false
                refreshDeployCard()
                if (outcome.ok) toast(outcome.message ?: "状态已刷新") else toast(outcome.error ?: "刷新失败")
            }
        }.start()
    }

    private fun confirmDeleteDeployRecord(rec: DeployRecord) {
        AlertDialog.Builder(this)
            .setTitle(I18n.tr("删除部署记录？"))
            .setMessage(I18n.tr("只删除这条历史记录，部署平台上的项目和已经部署的网站不会被删除，公网链接仍然可以访问。"))
            .setNegativeButton(I18n.tr("取消"), null)
            .setPositiveButton(I18n.tr("删除记录")) { _, _ ->
                try {
                    ServerController.deployManager()?.deleteRecord(rec.id)
                } catch (_: Throwable) {
                }
                toast("已删除部署记录")
                refreshDeployCard()
            }
            .show()
    }

    private fun buildAdminCard(parent: LinearLayout) {
        val card = cardView()
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(textView("网页管理后台", 18f, INK, true), LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        adminStatusPill = pill("未启动", MUTED, 0xFFEDE7DC.toInt())
        header.addView(adminStatusPill)
        card.addView(header)

        val desc = textView("启动共享后，用局域网里任意设备的浏览器打开后台地址，输入账号密码登录，就能管理站点路径、首页、访问端口、监听 IP、自动启动和后台账号密码，也能停止服务。", 13f, MUTED).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        card.addView(desc, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        card.addView(textView("后台地址", 12f, MUTED), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(14) })
        adminUrlText = textView("", 18f, GREEN_DARK, true).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        card.addView(adminUrlText, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4) })
        adminAltText = textView("", 11.5f, MUTED).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
            visibility = View.GONE
        }
        card.addView(adminAltText, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4) })

        val credBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xFFFBF8F2.toInt(), 14f, 0xFFEFEAE0.toInt(), 1f)
            setPadding(dp(12), dp(8), dp(8), dp(8))
        }
        val userRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        userRow.addView(textView("账号", 12f, MUTED), LinearLayout.LayoutParams(dp(40), LinearLayout.LayoutParams.WRAP_CONTENT))
        adminUserText = textView("", 15f, INK, true).apply { typeface = Typeface.MONOSPACE }
        userRow.addView(adminUserText, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        userRow.addView(actionLink("复制", GREEN) { copyText("后台账号", adminUserText.text.toString()) })
        credBox.addView(userRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        val divider = View(this).apply { setBackgroundColor(0xFFEFEAE0.toInt()) }
        credBox.addView(divider, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(1)
        ).apply { topMargin = dp(4); bottomMargin = dp(4) })
        val passRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        passRow.addView(textView("密码", 12f, MUTED), LinearLayout.LayoutParams(dp(40), LinearLayout.LayoutParams.WRAP_CONTENT))
        adminPassText = textView("", 15f, INK, true).apply { typeface = Typeface.MONOSPACE }
        passRow.addView(adminPassText, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        passRow.addView(actionLink("复制", GREEN) { copyText("后台密码", adminPassText.text.toString()) })
        credBox.addView(passRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        card.addView(credBox, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) })

        val actions1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        copyAdminBtn = buttonView("复制后台地址", GREEN_SOFT, GREEN, 44, 12f, true, fontSizeSp = 13.5f)
        copyCredsBtn = buttonView("复制账号密码", CARD, INK, 44, 12f, true, strokeColor = BORDER, fontSizeSp = 13.5f)
        copyAdminBtn.setOnClickListener { onCopyAdminAddress() }
        copyCredsBtn.setOnClickListener { onCopyCredentials() }
        actions1.addView(copyAdminBtn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        actions1.addView(copyCredsBtn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ).apply { leftMargin = dp(10) })
        card.addView(actions1, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })

        // 2.7.0: in-app WebView admin (password auto-copied, pasted manually)
        val actionsInApp = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        openInAppBtn = buttonView("应用内打开后台（自动复制密码）", GREEN, Color.WHITE, 46, 12f, true, rippleColor = 0x55FFFFFF, fontSizeSp = 14f)
        openInAppBtn.setOnClickListener { onOpenAdminInAppClicked() }
        actionsInApp.addView(openInAppBtn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        card.addView(actionsInApp, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        val actions2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        openAdminBtn = buttonView("在浏览器打开后台", CARD, GREEN, 44, 12f, true, strokeColor = BORDER, fontSizeSp = 13.5f)
        changeCredsBtn = buttonView("修改账号密码", CARD, INK, 44, 12f, true, strokeColor = BORDER, fontSizeSp = 13.5f)
        openAdminBtn.setOnClickListener { onOpenAdminClicked() }
        changeCredsBtn.setOnClickListener { showChangeCredentialsDialog() }
        actions2.addView(openAdminBtn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        actions2.addView(changeCredsBtn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ).apply { leftMargin = dp(10) })
        card.addView(actions2, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        val actions3 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tlsInfoBtn = buttonView("HTTPS 证书与信任引导", CARD, GREEN, 44, 12f, true, strokeColor = BORDER, fontSizeSp = 13.5f)
        resetPassBtn = buttonView("重置密码", CARD, RED, 44, 12f, true, strokeColor = 0xFFEBC9C3.toInt(), fontSizeSp = 13.5f)
        tlsInfoBtn.setOnClickListener { showTlsInfoDialog() }
        resetPassBtn.setOnClickListener { confirmResetPassword() }
        actions3.addView(tlsInfoBtn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f
        ))
        actions3.addView(resetPassBtn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ).apply { leftMargin = dp(10) })
        card.addView(actions3, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        // 2.9.0: network tools (speedtest page + IP/port diagnostics)
        val actionsTools = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val speedBtn = buttonView("打开测速页", CARD, GREEN, 44, 12f, true, strokeColor = BORDER, fontSizeSp = 13.5f)
        val diagBtn = buttonView("IP / 端口检测", CARD, GREEN, 44, 12f, true, strokeColor = BORDER, fontSizeSp = 13.5f)
        speedBtn.setOnClickListener { onOpenSpeedtestClicked() }
        diagBtn.setOnClickListener { showNetDiagDialog() }
        actionsTools.addView(speedBtn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        actionsTools.addView(diagBtn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ).apply { leftMargin = dp(10) })
        card.addView(actionsTools, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        adminHint = textView("", 12f, MUTED).apply {
            setLineSpacing(dp(2.5f).toFloat(), 1f)
        }
        card.addView(adminHint, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })

        parent.addView(card, matchLp(14))
    }

    private fun onOpenSpeedtestClicked() {
        if (!ServerController.isRunning()) {
            toast("请先启动局域网共享")
            return
        }
        val snap = ServerController.serverSnapshot()
        if (!snap.speedtestEnabled) {
            toast("测速页未开启：请在「网页管理后台 → 设置 → 高级设置」或「网络工具」里一键开启 /speedtest")
            return
        }
        val base = if (displayedUrl.isNotEmpty()) displayedUrl else "http://${previewIp()}:${snap.port}"
        openBrowser("$base/speedtest")
    }

    /** 2.9.0: in-app IP channel / port diagnostics and port-less (80) access check. */
    private fun showNetDiagDialog() {
        val snap = ServerController.serverSnapshot()
        val ifaces = snap.ifaces
        toast("正在检测本机 IP 与端口…")
        Thread {
            val text = try {
                NetDiag.formatText(NetDiag.run(ifaces, snap.port, snap.httpsEnabled, snap.httpsPort))
            } catch (t: Throwable) {
                "网络检测失败：${t.message ?: t.javaClass.simpleName}"
            }
            runOnUiThread {
                AlertDialog.Builder(this)
                    .setTitle(I18n.tr("IP 通道与端口检测"))
                    .setMessage(I18n.tr(text))
                    .setPositiveButton(I18n.tr("复制结果")) { _, _ -> copyText("网络检测结果", text) }
                    .setNegativeButton(I18n.tr("关闭"), null)
                    .show()
            }
        }.start()
    }

    private fun buildSettingsCard(parent: LinearLayout) {
        val card = cardView()
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(textView("访问设置", 18f, INK, true), LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        settingsPill = pill("启动前可调整", GREEN, GREEN_SOFT)
        header.addView(settingsPill)
        card.addView(header)

        // Language: native Android Spinner, keeps the original native UI.
        val langRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        langRow.addView(textView("语言", 15f, INK, true), LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        val languageNames = I18n.LANGUAGES.map { it.nativeName }
        val languageSpinner = Spinner(this).apply {
            background = rounded(Color.WHITE, 12f, BORDER, 1f)
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, languageNames).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setSelection(I18n.LANGUAGES.indexOfFirst { it.code == I18n.current().code }.coerceAtLeast(0))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    val chosen = I18n.LANGUAGES.getOrNull(position) ?: return
                    if (chosen.code != I18n.current().code) {
                        prefs.edit().putString("language", chosen.code).apply()
                        I18n.setLanguage(chosen.code)
                        recreate()
                    }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        langRow.addView(languageSpinner, LinearLayout.LayoutParams(dp(176), LinearLayout.LayoutParams.WRAP_CONTENT))
        card.addView(langRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(14) })

        // Port
        val portRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        portRow.addView(textView("访问端口", 15f, INK, true), LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        portInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(5))
            textSize = 17f
            setTextColor(INK)
            setHintTextColor(0xFF9AA39E.toInt())
            gravity = Gravity.CENTER
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
            background = rounded(Color.WHITE, 12f, BORDER, 1f)
            setPadding(dp(8), dp(10), dp(8), dp(10))
            hint = "8080"
            setText(portText)
            setSelection(text.length)
            setOnEditorActionListener { v, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    hideKeyboard(v)
                    true
                } else {
                    false
                }
            }
        }
        portInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                portText = s?.toString() ?: ""
                persistSettings()
                refreshTop()
            }
        })
        portRow.addView(portInput, LinearLayout.LayoutParams(dp(108), LinearLayout.LayoutParams.WRAP_CONTENT))
        card.addView(portRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(14) })

        val presetRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val presets = listOf("8080", "8000", "3000", "5173", "9000")
        for ((index, preset) in presets.withIndex()) {
            val chip = buttonView(preset, 0xFFF4F0E7.toInt(), INK, 36, 10f, true, fontSizeSp = 13f)
            chip.setOnClickListener {
                portInput.setText(preset)
                portInput.setSelection(portInput.text.length)
            }
            presetRow.addView(chip, LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { if (index > 0) leftMargin = dp(6) })
        }
        card.addView(presetRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })

        // Listen IP
        val ipLabel = textView("监听 IP 地址", 15f, INK, true)
        card.addView(ipLabel, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(16) })

        val spinnerBox = FrameLayout(this).apply {
            background = rounded(Color.WHITE, 12f, BORDER, 1f)
            minimumHeight = dp(50)
        }
        ipSpinner = Spinner(this).apply {
            background = null
            minimumHeight = dp(48)
        }
        spinnerBox.addView(ipSpinner, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ))
        val arrow = textView("▾", 14f, MUTED, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), 0, dp(14), 0)
            setOnClickListener { ipSpinner.performClick() }
        }
        spinnerBox.addView(arrow, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            dp(48),
            Gravity.END or Gravity.CENTER_VERTICAL
        ))
        card.addView(spinnerBox, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        manualInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            textSize = 15f
            setTextColor(INK)
            setHintTextColor(0xFF9AA39E.toInt())
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
            background = rounded(Color.WHITE, 12f, BORDER, 1f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            hint = "例如 192.168.1.23"
            setText(manualIp)
            setSelection(text.length)
            setOnEditorActionListener { v, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    hideKeyboard(v)
                    true
                } else {
                    false
                }
            }
        }
        manualInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                manualIp = s?.toString()?.trim() ?: ""
                persistSettings()
                refreshTop()
            }
        })
        card.addView(manualInput, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        manualHint = textView("", 12f, MUTED).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        card.addView(manualHint, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })

        // Startup mode (three choices)
        card.addView(textView("打开应用时", 15f, INK, true), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(16) })
        card.addView(textView("默认“先设置再启动”：打开 App 后先确认端口、IP 和站点，再决定是否启动；也可以在网页后台的高级设置里修改。", 12f, MUTED).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(3) })

        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        startupAutoBtn = buttonView("自动启动", CARD, INK, 42, 12f, true, strokeColor = BORDER, fontSizeSp = 13f)
        startupConfirmBtn = buttonView("先设置再启动", CARD, INK, 42, 12f, true, strokeColor = BORDER, fontSizeSp = 13f)
        startupManualBtn = buttonView("仅手动", CARD, INK, 42, 12f, true, strokeColor = BORDER, fontSizeSp = 13f)
        startupAutoBtn.setOnClickListener { setStartupModeFromUi(STARTUP_MODE_AUTO) }
        startupConfirmBtn.setOnClickListener { setStartupModeFromUi(STARTUP_MODE_CONFIRM) }
        startupManualBtn.setOnClickListener { setStartupModeFromUi(STARTUP_MODE_MANUAL) }
        modeRow.addView(startupAutoBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        modeRow.addView(startupConfirmBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.25f).apply { leftMargin = dp(8) })
        modeRow.addView(startupManualBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(8) })
        card.addView(modeRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })

        val tlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(0xFFFBF8F2.toInt(), 12f, 0xFFEFEAE0.toInt(), 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        httpsInfoText = textView("", 12.5f, INK).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
            setOnClickListener { showTlsInfoDialog() }
        }
        tlsRow.addView(httpsInfoText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        tlsRow.setOnClickListener { showTlsInfoDialog() }
        card.addView(tlsRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(14) })

        val help = textView("“自动”会监听手机的所有网卡，Wi‑Fi 或热点下其他设备都能访问。运行中修改端口或监听 IP 后，点上方“应用并重启”才会生效；在网页管理后台保存这些设置时，服务会自动重启。HTTPS 开关、端口、自定义域名、证书重签与门户外观等更细的设置都在网页后台的“高级设置 / HTTPS”里。", 12f, MUTED).apply {
            setLineSpacing(dp(2.5f).toFloat(), 1f)
        }
        card.addView(help, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) })

        parent.addView(card, matchLp(14))
        updateManualVisibility()
    }

    private fun buildSafetyCard(parent: LinearLayout) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xFFFBF4E6.toInt(), 18f, 0xFFEADFC8.toInt(), 1f)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        card.addView(textView("安全提示", 13f, GOLD, true))
        val body = textView("网站页面是公开的只读静态文件：同一局域网内知道地址的人都能打开，请只共享愿意公开的内容。管理后台（/admin/）和其中的设置受账号密码保护；密码请妥善保管，忘记可在本页重置。", 12.5f, 0xFF7A5A22.toInt()).apply {
            setLineSpacing(dp(2.5f).toFloat(), 1f)
        }
        card.addView(body, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(5) })
        val disclaimerLink = textView(LegalNotices.LINK_KEY, 12.5f, GOLD, true).apply {
            setPadding(dp(0), dp(9), 0, 0)
            setOnClickListener { showDisclaimerDialog() }
        }
        card.addView(disclaimerLink, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        parent.addView(card, matchLp(6))
    }

    private fun showDisclaimerDialog() {
        val body = textView(LegalNotices.dialogText(), 12.5f, INK).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(18), dp(12), dp(18), dp(8))
        }
        val scroll = ScrollView(this).apply { addView(body) }
        AlertDialog.Builder(this)
            .setTitle(I18n.tr(LegalNotices.TITLE_KEY))
            .setView(scroll)
            .setPositiveButton(I18n.tr("确定"), null)
            .show()
    }

    private fun buildFooter(parent: LinearLayout) {
        val footer = textView("轻页 LanPage ${ServerController.VERSION} · Kotlin + C++ · 原地引用 + HTTPS + 网页管理后台", 11.5f, 0xFF8A938E.toInt()).apply {
            gravity = Gravity.CENTER
        }
        parent.addView(footer, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(18) })
    }

    // ---------------------------------------------------------------------
    // Network interfaces & spinner
    // ---------------------------------------------------------------------

    private fun signatureOf(ifaces: List<LanIface>): String =
        ifaces.joinToString("|") { it.name + "=" + it.ip }

    private fun refreshIfaceOptions() {
        if (!::ipSpinner.isInitialized) return
        val ifaces = lanInterfaces()
        val signature = signatureOf(ifaces)
        currentIfaces = ifaces
        if (signature == ifaceSignature && ipKeys.isNotEmpty()) {
            if (bindMode !in ipKeys) {
                bindMode = "auto"
                persistSettings()
            }
            val current = ipKeys.indexOf(bindMode).coerceAtLeast(0)
            if (ipSpinner.selectedItemPosition != current) ipSpinner.setSelection(current, false)
            updateManualVisibility()
            refreshManualHint()
            return
        }
        ifaceSignature = signature

        val keys = ArrayList<String>()
        val labels = ArrayList<String>()
        keys.add("auto")
        labels.add("自动 · 所有网卡（推荐）")
        for (iface in ifaces) {
            keys.add("iface:${iface.name}")
            labels.add("${iface.ip}（${iface.name}）")
        }
        keys.add("loopback")
        labels.add("仅本机 127.0.0.1")
        keys.add("manual")
        labels.add("手动指定 IP…")

        if (bindMode !in keys) {
            bindMode = "auto"
            persistSettings()
        }
        ipKeys = keys
        ipLabels = labels

        val adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, labels) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent) as TextView
                view.setTextColor(INK)
                view.textSize = 15f
                view.gravity = Gravity.CENTER_VERTICAL
                view.setPadding(dp(14), dp(12), dp(40), dp(12))
                return view
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getDropDownView(position, convertView, parent) as TextView
                view.setTextColor(INK)
                view.textSize = 15f
                view.setPadding(dp(14), dp(12), dp(14), dp(12))
                return view
            }
        }
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)

        ipSpinner.onItemSelectedListener = null
        ipSpinner.adapter = adapter
        val selected = ipKeys.indexOf(bindMode).coerceAtLeast(0)
        ipSpinner.setSelection(selected, false)
        ipSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val key = ipKeys.getOrNull(position) ?: return
                if (key == bindMode) return
                bindMode = key
                persistSettings()
                updateManualVisibility()
                refreshTop()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        updateManualVisibility()
        refreshManualHint()
    }

    private fun updateManualVisibility() {
        val visible = if (bindMode == "manual") View.VISIBLE else View.GONE
        if (::manualInput.isInitialized) manualInput.visibility = visible
        if (::manualHint.isInitialized) manualHint.visibility = visible
    }

    private fun refreshManualHint() {
        if (!::manualHint.isInitialized) return
        manualHint.text = if (currentIfaces.isEmpty()) {
            "当前没有检测到局域网网卡 IP。请先连接 Wi‑Fi 或开启热点后再试。"
        } else {
            "需填写本机当前网卡地址：" + currentIfaces.joinToString("、") { "${it.ip}（${it.name}）" }
        }
    }

    // ---------------------------------------------------------------------
    // Top area: status pill, address card, buttons
    // ---------------------------------------------------------------------

    private fun previewIp(): String {
        return when {
            bindMode == "loopback" -> "127.0.0.1"
            bindMode.startsWith("iface:") -> currentIfaces.firstOrNull { "iface:${it.name}" == bindMode }?.ip ?: "127.0.0.1"
            bindMode == "manual" -> manualIp.trim().ifEmpty { "你的IP" }
            else -> preferredLan(currentIfaces)?.ip ?: "127.0.0.1"
        }
    }

    private fun currentBaseIp(): String {
        val config = if (ServerController.isRunning()) ServerController.runningConfig else null
        if (config != null) {
            return when {
                config.bindIp == "0.0.0.0" -> preferredLan(currentIfaces)?.ip ?: "127.0.0.1"
                config.bindIp == "127.0.0.1" -> "127.0.0.1"
                else -> config.bindIp
            }
        }
        return previewIp()
    }

    private fun currentPort(): Int =
        ServerController.runningConfig?.port
            ?: portText.trim().toIntOrNull()?.takeIf { it in 1024..65535 }
            ?: DEFAULT_PORT

    private fun siteUrl(slug: String): String = "http://${currentBaseIp()}:${currentPort()}/$slug/"
    private fun portalUrl(): String = "http://${currentBaseIp()}:${currentPort()}/"

    private fun configsDiffer(config: RunningConfig): Boolean {
        val bind = when {
            bindMode == "auto" -> "0.0.0.0"
            bindMode == "loopback" -> "127.0.0.1"
            bindMode.startsWith("iface:") -> currentIfaces.firstOrNull { "iface:${it.name}" == bindMode }?.ip ?: return true
            bindMode == "manual" -> manualIp.trim()
            else -> return true
        }
        val port = portText.trim().toIntOrNull() ?: return true
        return bind != config.bindIp || port != config.port
    }

    private fun refreshTop() {
        val running = ServerController.isRunning()
        if (!running) runningSnapshot = null
        val config = if (running) runningSnapshot else null

        val desiredPort = portText.trim().toIntOrNull()?.takeIf { it in 1024..65535 } ?: DEFAULT_PORT

        var url: String
        var note: String
        var other = ""
        var showCopy = false
        var showQr = false

        if (config != null) {
            val bound = config.bindIp
            when {
                bound == "0.0.0.0" -> {
                    val primary = preferredLan(currentIfaces)
                    if (primary != null) {
                        url = "http://${primary.ip}:${config.port}"
                        val rest = currentIfaces.filter { it.ip != primary.ip }
                        other = if (rest.isEmpty()) "" else "其他网卡地址：" + rest.joinToString("  ·  ") { "http://${it.ip}:${config.port}" }
                        note = "让对方连接同一个 Wi‑Fi，在浏览器输入这个地址会打开站点门户；管理后台入口在 /admin/，账号密码见下方卡片。"
                        showCopy = true
                        showQr = true
                    } else {
                        url = "http://127.0.0.1:${config.port}"
                        note = "未检测到局域网 IP：请先连接 Wi‑Fi 或开启热点。当前只有这台手机自己能打开。"
                        showCopy = true
                    }
                }
                bound == "127.0.0.1" -> {
                    url = "http://127.0.0.1:${config.port}"
                    note = "仅本机可访问；同一 Wi‑Fi 下的其他设备打不开这个地址。"
                    showCopy = true
                }
                else -> {
                    url = "http://${bound}:${config.port}"
                    note = "仅监听所选网卡地址；同一局域网下输入这个地址即可打开站点门户。"
                    showCopy = true
                    showQr = isValidIpv4(bound) && bound != "127.0.0.1"
                }
            }
        } else {
            val ip = previewIp()
            url = "http://${ip}:${desiredPort}"
            note = when {
                bindMode == "loopback" -> "仅本机可访问；同一 Wi‑Fi 下的其他设备打不开这个地址。"
                bindMode == "manual" && manualIp.trim().isEmpty() -> "填写本机网卡 IP 后再启动；可在下方“监听 IP 地址”里查看可用地址。"
                bindMode == "manual" -> "启动前请确认这个 IP 是本机当前网卡地址；同一 Wi‑Fi 下其他设备输入该地址即可打开。"
                preferredLan(currentIfaces) == null -> "未检测到局域网 IP：请先连接 Wi‑Fi 或开启热点；连接后这里会显示局域网地址。"
                else -> "让对方连接同一个 Wi‑Fi，在浏览器里输入这个地址会打开站点门户；下方卡片里有管理后台地址和账号密码。"
            }
        }

        displayedUrl = url
        displayedQrAllowed = showQr

        val pillText: String
        if (config != null) {
            pillText = "运行中"
            addrCard.background = rounded(GREEN_DARK, 22f)
            addrLabel.text = "正在共享 · 访问地址"
            addrLabel.setTextColor(0xCCFFFFFF.toInt())
            addrPill.text = pillText
            addrPill.setTextColor(GREEN_DARK)
            addrPill.background = rounded(CREAM, 999f)
            addrUrl.setTextColor(Color.WHITE)
            addrUrl.text = url
            addrNote.setTextColor(0xD9FFF8E8.toInt())
            addrNote.text = note
            addrOther.setTextColor(0xCCFFF8E8.toInt())
            addrOther.text = other
            addrOther.visibility = if (other.isEmpty()) View.GONE else View.VISIBLE
            addrActions.visibility = if (showCopy || showQr) View.VISIBLE else View.GONE
            copyBtn.visibility = if (showCopy) View.VISIBLE else View.GONE
            qrBtn.visibility = if (showQr) View.VISIBLE else View.GONE
        } else {
            pillText = if (starting) "启动中…" else "尚未启动"
            addrCard.background = rounded(CARD, 22f, BORDER, 1f)
            addrLabel.text = "启动后访问地址"
            addrLabel.setTextColor(MUTED)
            addrPill.text = pillText
            addrPill.setTextColor(if (starting) GREEN else MUTED)
            addrPill.background = rounded(if (starting) GREEN_SOFT else 0xFFEDE7DC.toInt(), 999f)
            addrUrl.setTextColor(INK)
            addrUrl.text = url
            addrNote.setTextColor(MUTED)
            addrNote.text = note
            addrOther.text = ""
            addrOther.visibility = View.GONE
            addrActions.visibility = View.GONE
        }

        // Header pill
        if (config != null) {
            statusPill.text = "运行中"
            statusPill.setTextColor(GREEN)
            statusPill.background = rounded(GREEN_SOFT, 999f)
        } else if (starting) {
            statusPill.text = "启动中…"
            statusPill.setTextColor(GREEN)
            statusPill.background = rounded(GREEN_SOFT, 999f)
        } else {
            statusPill.text = "未启动"
            statusPill.setTextColor(MUTED)
            statusPill.background = rounded(0xFFEDE7DC.toInt(), 999f)
        }

        if (::httpsInfoText.isInitialized) updateHttpsInfoText()
        val dirty = config != null && configsDiffer(config)
        if (config == null) {
            startBtn.visibility = View.VISIBLE
            startBtn.text = if (starting) "正在启动…" else "启动局域网共享 →"
            startBtn.isEnabled = !starting
            startBtn.alpha = if (starting) 0.72f else 1f
            stopBtn.visibility = View.GONE
            stopBtn.isEnabled = true
        } else {
            startBtn.visibility = if (dirty) View.VISIBLE else View.GONE
            startBtn.text = if (starting) "正在应用…" else "应用并重启 →"
            startBtn.isEnabled = !starting
            startBtn.alpha = 1f
            stopBtn.visibility = View.VISIBLE
            stopBtn.isEnabled = !starting
            stopBtn.alpha = if (starting) 0.6f else 1f
        }

        // Settings pill
        if (::settingsPill.isInitialized) {
            when {
                config == null -> {
                    settingsPill.text = "启动前可调整"
                    settingsPill.setTextColor(GREEN)
                    settingsPill.background = rounded(GREEN_SOFT, 999f)
                }
                dirty -> {
                    settingsPill.text = "有改动 · 应用后生效"
                    settingsPill.setTextColor(GOLD)
                    settingsPill.background = rounded(GOLD_SOFT, 999f)
                }
                else -> {
                    settingsPill.text = "已生效"
                    settingsPill.setTextColor(GREEN)
                    settingsPill.background = rounded(GREEN_SOFT, 999f)
                }
            }
        }

        if (::adminStatusPill.isInitialized) refreshAdminCard()
    }

    // ---------------------------------------------------------------------
    // Web admin card
    // ---------------------------------------------------------------------

    private fun refreshAdminCard() {
        if (!::adminUrlText.isInitialized) return
        val creds = ServerController.credentials()
        adminUserText.text = creds.user
        adminPassText.text = creds.pass

        val running = ServerController.isRunning()
        val config = if (running) ServerController.runningConfig else null
        val ifaces = currentIfaces.ifEmpty { lanInterfaces() }
        val port = config?.port ?: portText.trim().toIntOrNull()?.takeIf { it in 1024..65535 } ?: DEFAULT_PORT

        val primaryIp: String
        val ipList: List<String>
        if (config != null) {
            when {
                config.bindIp == "0.0.0.0" -> {
                    val primary = preferredLan(ifaces)
                    if (primary != null) {
                        primaryIp = primary.ip
                        ipList = ifaces.map { it.ip }.distinct()
                    } else {
                        primaryIp = "127.0.0.1"
                        ipList = listOf("127.0.0.1")
                    }
                }
                config.bindIp == "127.0.0.1" -> {
                    primaryIp = "127.0.0.1"
                    ipList = listOf("127.0.0.1")
                }
                else -> {
                    primaryIp = config.bindIp
                    ipList = listOf(config.bindIp)
                }
            }
        } else {
            primaryIp = previewIp()
            ipList = listOf(primaryIp)
        }
        val primary = "http://$primaryIp:$port/admin/"
        displayedAdminUrl = primary
        adminUrlText.text = primary
        val others = ipList.filter { it != primaryIp }
        val altParts = ArrayList<String>()
        if (others.isNotEmpty()) altParts.add("其他网卡：" + others.joinToString("  ·  ") { "http://$it:$port/admin/" })
        val hp = ServerController.runningHttpsPort()
        if (hp > 0) {
            val hostIp = if (primaryIp == "127.0.0.1" && ipList.isNotEmpty()) primaryIp else primaryIp
            altParts.add("HTTPS：https://$hostIp:$hp/admin/（信任证书后可用）")
        }
        if (altParts.isEmpty()) {
            adminAltText.text = ""
            adminAltText.visibility = View.GONE
        } else {
            adminAltText.text = altParts.joinToString("\n")
            adminAltText.visibility = View.VISIBLE
        }

        when {
            running -> {
                adminStatusPill.text = "运行中"
                adminStatusPill.setTextColor(GREEN)
                adminStatusPill.background = rounded(GREEN_SOFT, 999f)
            }
            starting -> {
                adminStatusPill.text = "启动中…"
                adminStatusPill.setTextColor(GREEN)
                adminStatusPill.background = rounded(GREEN_SOFT, 999f)
            }
            else -> {
                adminStatusPill.text = "未启动"
                adminStatusPill.setTextColor(MUTED)
                adminStatusPill.background = rounded(0xFFEDE7DC.toInt(), 999f)
            }
        }

        adminHint.text = when {
            running && config?.bindIp == "127.0.0.1" ->
                "当前仅监听本机 127.0.0.1，只有这台手机能打开后台；要给别人用，请把监听 IP 改成“自动”。"
            running ->
                "让同一 Wi‑Fi 下的人用浏览器打开上面的地址，输入账号密码登录，就能修改站点路径（如 /home/、/game/）、首页、端口、监听 IP、自动启动和后台账号密码，也能停止服务。新增或替换站点文件仍需回到本页导入。"
            !running && bindMode == "manual" && manualIp.trim().isEmpty() ->
                "请先在下方“监听 IP 地址”里填写本机当前网卡 IP；启动后同一 Wi‑Fi 下的设备即可在浏览器打开后台。"
            else ->
                "启动局域网共享后，同一 Wi‑Fi 下的设备用浏览器打开上面的地址，输入账号密码即可进入管理后台。"
        }
        openAdminBtn.alpha = if (running) 1f else 0.55f
        if (::openInAppBtn.isInitialized) openInAppBtn.alpha = if (running) 1f else 0.55f
    }

    private fun onCopyAdminAddress() {
        val url = displayedAdminUrl
        if (url.isBlank() || url.contains("你的IP")) {
            toast("请先填写本机网卡 IP")
            return
        }
        copyText("后台地址", url)
    }

    private fun onCopyCredentials() {
        val url = displayedAdminUrl
        val user = adminUserText.text.toString()
        val pass = adminPassText.text.toString()
        val text = buildString {
            append("轻页管理后台\n")
            if (!url.isBlank() && !url.contains("你的IP")) append("地址：").append(url).append('\n')
            append("账号：").append(user).append('\n')
            append("密码：").append(pass)
        }
        copyText("后台账号密码", text)
    }

    /** 2.7.0: open the admin panel inside the app; the password is copied to the clipboard (never auto-filled). */
    private fun onOpenAdminInAppClicked() {
        if (!ServerController.isRunning()) {
            toast("请先启动局域网共享，再打开管理后台")
            return
        }
        val url = displayedAdminUrl
        if (url.isBlank() || url.contains("你的IP")) {
            toast("请先填写本机网卡 IP")
            return
        }
        try {
            val creds = ServerController.credentials()
            val manager = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            manager?.setPrimaryClip(ClipData.newPlainText("轻页后台密码", creds.pass))
            toast("后台密码已自动复制到剪贴板：登录时在密码框长按 → 粘贴即可")
        } catch (t: Throwable) {
            toast("复制后台密码失败：${t.message ?: t.javaClass.simpleName}（可在后台卡片手动查看密码）")
        }
        try {
            startActivity(Intent(this, AdminWebActivity::class.java).putExtra("url", url))
        } catch (t: Throwable) {
            toast("无法打开应用内浏览器：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun onOpenAdminClicked() {
        if (!ServerController.isRunning()) {
            toast("请先启动局域网共享")
            return
        }
        val url = displayedAdminUrl
        if (url.isBlank() || url.contains("你的IP")) {
            toast("请先填写本机网卡 IP")
            return
        }
        openBrowser(url)
    }

    private fun confirmResetPassword() {
        AlertDialog.Builder(this)
            .setTitle(I18n.tr("重置后台密码？"))
            .setMessage(I18n.tr("会生成一个新的随机密码，所有已经登录后台的设备都会退出，需要用新密码重新登录。"))
            .setNegativeButton(I18n.tr("取消"), null)
            .setPositiveButton(I18n.tr("重置")) { _, _ ->
                val fresh = ServerController.resetAdminPassword()
                refreshTop()
                toast("后台密码已重置：$fresh")
            }
            .show()
    }

    private fun openBrowser(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (t: Throwable) {
            toast("无法打开浏览器：${t.message ?: t.javaClass.simpleName}")
        }
    }

    // ---------------------------------------------------------------------
    // Sites section
    // ---------------------------------------------------------------------

    private fun sitesSignatureOf(list: List<Site>): String =
        list.joinToString("|") { "${it.id},${it.slug},${it.title},${it.entry ?: ""}" }

    private fun refreshSitesIfChanged() {
        val list = ServerController.sites(this)
        val sig = sitesSignatureOf(list)
        if (sitesBuilt && sig == sitesSignature) return
        refreshSites()
    }

    private fun refreshSites() {
        if (!::sitesListContainer.isInitialized) return
        val list = ServerController.sites(this)
        sitesSignature = sitesSignatureOf(list)
        sitesBuilt = true

        sitesCountText.text = when {
            importInProgress -> "正在导入…"
            list.isEmpty() -> "尚未导入"
            else -> "${list.size} 个站点"
        }
        chooseFilesBtn.isEnabled = !importInProgress
        chooseFolderBtn.isEnabled = !importInProgress
        chooseFilesBtn.alpha = if (importInProgress) 0.5f else 1f
        chooseFolderBtn.alpha = if (importInProgress) 0.5f else 1f
        if (::directFolderBtn.isInitialized) {
            directFolderBtn.isEnabled = !importInProgress
            directFilesBtn.isEnabled = !importInProgress
            directFolderBtn.alpha = if (importInProgress) 0.5f else 1f
            directFilesBtn.alpha = if (importInProgress) 0.5f else 1f
        }

        sitesListContainer.removeAllViews()

        if (importInProgress) {
            val busy = textView("正在处理所选内容并创建站点，请稍候…", 13f, GREEN, true).apply {
                gravity = Gravity.CENTER
                background = rounded(GREEN_SOFT, 12f)
                setPadding(dp(12), dp(11), dp(12), dp(11))
            }
            sitesListContainer.addView(busy, matchLp(8))
        }

        if (list.isEmpty()) {
            if (!importInProgress) {
                val empty = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    background = rounded(0xFFFBF8F2.toInt(), 16f, 0xFFEFEAE0.toInt(), 1f)
                    setPadding(dp(20), dp(22), dp(20), dp(22))
                }
                val icon = textView("</>", 19f, GREEN, true).apply {
                    gravity = Gravity.CENTER
                    background = rounded(GREEN_SOFT, 16f)
                }
                empty.addView(icon, LinearLayout.LayoutParams(dp(52), dp(52)))
                val title = textView("这里还没有站点", 15f, INK, true)
                empty.addView(title, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) })
                val sub = textView("支持直接“引用文件夹/文件”（不复制、不占空间，几十 GB 也能用），也支持“复制导入”。每次加入都会成为一个独立站点，自动分配 /home/、/game/ 这样的路径；HTML 优先作为首页，带图片、CSS、JS 的网页建议引用整个文件夹。", 12f, MUTED).apply {
                    gravity = Gravity.CENTER
                    setLineSpacing(dp(2).toFloat(), 1f)
                }
                empty.addView(sub, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) })
                sitesListContainer.addView(empty, matchLp(0))
            }
            return
        }

        for (site in list) {
            sitesListContainer.addView(buildSiteCard(site), matchLp(10))
        }
    }

    private fun formatVisitTime(ts: Long): String {
        val now = System.currentTimeMillis()
        val fmt = if (now - ts < 86_400_000L) java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT)
        else java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.ROOT)
        return fmt.format(java.util.Date(ts))
    }

    private fun buildSiteCard(site: Site): LinearLayout {
        val info = ServerController.siteUiInfo(this, site)
        val resolved = info.resolvedEntry
        val isDirect = info.origin == "direct"

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xFFFBF8F2.toInt(), 16f, 0xFFEFEAE0.toInt(), 1f)
            setPadding(dp(13), dp(12), dp(13), dp(10))
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener {
                val live = ServerController.sites(this@MainActivity).firstOrNull { it.id == site.id }
                if (live != null) {
                    copyText("站点链接", siteUrl(live.slug))
                }
            }
        }
        val pathChip = textView("/${site.slug}/", 12.5f, GREEN, true).apply {
            typeface = Typeface.MONOSPACE
            background = rounded(GREEN_SOFT, 999f)
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        topRow.addView(pathChip)
        if (isDirect) {
            val originChip = textView("原地引用 · 不占空间", 11f, GREEN_DARK, true).apply {
                background = rounded(0xFFEAF3ED.toInt(), 999f)
                setPadding(dp(8), dp(3), dp(8), dp(3))
            }
            topRow.addView(originChip, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(6) })
        }
        card.addView(topRow)

        val title = textView(site.title, 16f, INK, true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(dp(1).toFloat(), 1.05f)
        }
        card.addView(title, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        val visitText = if (info.requests > 0) {
            " · 访问 ${info.requests} 次" + (if (info.lastAt > 0) "（最近 ${formatVisitTime(info.lastAt)}）" else "")
        } else " · 尚未被访问"
        val metaText = "首页：${resolved ?: "显示文件列表"} · ${info.files} 个文件（${info.htmls} 个 HTML）· ${if (info.size > 0) formatBytes(info.size) else "大小未知"}$visitText"
        val meta = textView(metaText, 12f, MUTED).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        card.addView(meta, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(5) })

        if (isDirect && !info.available) {
            val warn = textView("原地引用的授权已失效（原文件夹被移动/删除或系统撤销了权限）。站点当前无法访问，请删除后重新“引用文件夹/文件”，或改用复制导入。", 12f, RED, true).apply {
                setLineSpacing(dp(2).toFloat(), 1f)
            }
            card.addView(warn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(5) })
        } else if (resolved == null) {
            val warn = textView("未设置默认入口，打开时显示文件列表；文本/图片/PDF/音视频点击可直接打开，其他文件点击下载。", 12f, GOLD, true).apply {
                setLineSpacing(dp(2).toFloat(), 1f)
            }
            card.addView(warn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(5) })
        }

        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val openBtn = buttonView("打开站点", GREEN_SOFT, GREEN, 40, 11f, true, fontSizeSp = 13.5f)
        val copyLinkBtn = buttonView("复制链接", CARD, INK, 40, 11f, true, strokeColor = BORDER, fontSizeSp = 13.5f)
        val qrBtn = buttonView("二维码", CARD, INK, 40, 11f, true, strokeColor = BORDER, fontSizeSp = 13.5f)
        openBtn.setOnClickListener { onOpenSiteClicked(site.id) }
        copyLinkBtn.setOnClickListener { onCopySiteLink(site.id) }
        qrBtn.setOnClickListener { showQrDialog(siteUrl(site.slug)) }
        row1.addView(openBtn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.2f
        ))
        row1.addView(copyLinkBtn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ).apply { leftMargin = dp(8) })
        row1.addView(qrBtn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f
        ).apply { leftMargin = dp(8) })
        card.addView(row1, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(11) })

        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val editBtn = buttonView("编辑路径/首页", CARD, INK, 40, 11f, true, strokeColor = BORDER, fontSizeSp = 13.5f)
        val deleteBtn = buttonView("删除站点", RED_SOFT, RED, 40, 11f, true, fontSizeSp = 13.5f)
        editBtn.setOnClickListener { onEditSiteClicked(site.id) }
        deleteBtn.setOnClickListener { onDeleteSiteClicked(site.id) }
        row2.addView(editBtn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        row2.addView(deleteBtn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ).apply { leftMargin = dp(8) })
        card.addView(row2, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        val refreshBtn = actionLink("刷新文件信息", GREEN) {
            val err = ServerController.refreshSite(site.id)
            if (err != null) toast(err) else {
                refreshSites()
                toast("已刷新站点文件信息")
            }
        }
        card.addView(refreshBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })

        return card
    }

    private fun onOpenSiteClicked(siteId: String) {
        if (!ServerController.isRunning()) {
            toast("请先启动局域网共享")
            return
        }
        val site = ServerController.sites(this).firstOrNull { it.id == siteId } ?: run {
            toast("站点不存在或已被删除")
            return
        }
        val url = siteUrl(site.slug)
        if (url.contains("你的IP")) {
            toast("请先填写本机网卡 IP")
            return
        }
        openBrowser(url)
    }

    private fun onCopySiteLink(siteId: String) {
        val site = ServerController.sites(this).firstOrNull { it.id == siteId } ?: run {
            toast("站点不存在或已被删除")
            return
        }
        copyText("站点链接", siteUrl(site.slug))
    }

    private fun onEditSiteClicked(siteId: String) {
        val site = ServerController.sites(this).firstOrNull { it.id == siteId } ?: run {
            toast("站点不存在或已被删除")
            return
        }
        showEditSiteDialog(site)
    }

    private fun onDeleteSiteClicked(siteId: String) {
        val site = ServerController.sites(this).firstOrNull { it.id == siteId } ?: run {
            toast("站点不存在或已被删除")
            return
        }
        confirmDeleteSite(site)
    }

    private fun dialogSpinnerAdapter(items: List<String>): ArrayAdapter<String> {
        val adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent) as TextView
                view.setTextColor(INK)
                view.textSize = 15f
                view.gravity = Gravity.CENTER_VERTICAL
                view.setPadding(dp(12), dp(11), dp(34), dp(11))
                view.ellipsize = TextUtils.TruncateAt.MIDDLE
                view.maxLines = 1
                return view
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getDropDownView(position, convertView, parent) as TextView
                view.setTextColor(INK)
                view.textSize = 15f
                view.setPadding(dp(12), dp(12), dp(12), dp(12))
                return view
            }
        }
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        return adapter
    }

    private fun showEditSiteDialog(site: Site) {
        val entryFiles = ServerController.entryFilesFor(this, site)
        val siteInfo = ServerController.siteUiInfo(this, site)

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(6), dp(20), dp(4))
        }

        val labelColor = INK
        box.addView(textView("访问路径（IP 后缀）", 13f, labelColor, true))
        val slugInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            filters = arrayOf(InputFilter.LengthFilter(32))
            textSize = 16f
            setTextColor(INK)
            isSingleLine = true
            background = rounded(Color.WHITE, 12f, BORDER, 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setText(site.slug)
            setSelection(text.length)
        }
        box.addView(slugInput, matchLp(6))
        val preview = textView("完整地址：/${site.slug}/", 12f, MUTED).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        box.addView(preview, matchLp(0, 4))
        slugInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val current = s?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty().ifEmpty { "…" }
                preview.text = "完整地址：/$current/"
            }
        })

        box.addView(textView("站点名称", 13f, labelColor, true), matchLp(0, 12))
        val titleInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            filters = arrayOf(InputFilter.LengthFilter(40))
            textSize = 16f
            setTextColor(INK)
            isSingleLine = true
            background = rounded(Color.WHITE, 12f, BORDER, 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setText(site.title)
            setSelection(text.length)
        }
        box.addView(titleInput, matchLp(0, 6))

        box.addView(textView("默认入口（访问站点根路径时打开，可选任意文件）", 13f, labelColor, true), matchLp(0, 12))
        val entries = ArrayList<String>()
        val keys = ArrayList<String>()
        entries.add("自动选择（${siteInfo.resolvedEntry ?: "显示文件列表"}）")
        keys.add("")
        for (file in entryFiles) {
            entries.add(file)
            keys.add(file)
        }
        var selectedIndex = 0
        val configured = site.entry
        if (!configured.isNullOrEmpty()) {
            val idx = keys.indexOf(configured)
            if (idx >= 0) {
                selectedIndex = idx
            } else {
                entries.add("$configured（已失效）")
                keys.add(configured)
                selectedIndex = entries.size - 1
            }
        }
        val spinnerBox = FrameLayout(this).apply {
            background = rounded(Color.WHITE, 12f, BORDER, 1f)
            minimumHeight = dp(46)
        }
        val spinner = Spinner(this).apply {
            background = null
            minimumHeight = dp(44)
            adapter = dialogSpinnerAdapter(entries)
            setSelection(selectedIndex, false)
        }
        spinnerBox.addView(spinner, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ))
        val arrow = textView("▾", 13f, MUTED, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), 0, dp(12), 0)
            setOnClickListener { spinner.performClick() }
        }
        spinnerBox.addView(arrow, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            dp(44),
            Gravity.END or Gravity.CENTER_VERTICAL
        ))
        box.addView(spinnerBox, matchLp(0, 6))

        val errorText = textView("", 12.5f, RED, true).apply {
            visibility = View.GONE
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        box.addView(errorText, matchLp(0, 10))

        val scroll = ScrollView(this).apply {
            addView(box, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ))
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(I18n.tr("编辑站点"))
            .setView(scroll)
            .setNegativeButton(I18n.tr("取消"), null)
            .setPositiveButton(I18n.tr("保存"), null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                val slug = slugInput.text.toString().trim().lowercase(Locale.ROOT)
                val title = titleInput.text.toString().trim()
                val entryKey = keys.getOrNull(spinner.selectedItemPosition) ?: ""
                val entry = entryKey.takeIf { it.isNotEmpty() }
                val err = ServerController.updateSite(site.id, slug, title, entry, site.entryDownload, site.dataEnabled)
                if (err != null) {
                    errorText.text = err
                    errorText.visibility = View.VISIBLE
                } else {
                    hideKeyboard(slugInput)
                    dialog.dismiss()
                    refreshSites()
                    refreshTop()
                    toast("已更新站点：/$slug/")
                }
            }
        }
        try {
            dialog.show()
        } catch (t: Throwable) {
            toast("无法打开编辑窗口：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun confirmDeleteSite(site: Site) {
        AlertDialog.Builder(this)
            .setTitle(I18n.tr("删除站点？"))
            .setMessage(if (ServerController.siteOrigin(site.id) == "direct") {
                "站点「${site.title}」（/${site.slug}/）是原地引用站点。\n\n删除后这个路径会立即无法访问，App 只会移除授权记录，不会删除或修改手机里原来的文件夹和文件。"
            } else {
                "站点「${site.title}」（/${site.slug}/）\n\n删除后这个路径会立即无法访问，App 私有目录里该站点已复制导入的网页文件也会被清除，不会影响手机里原来的文件。"
            })
            .setNegativeButton(I18n.tr("取消"), null)
            .setPositiveButton(I18n.tr("删除")) { _, _ ->
                val err = ServerController.deleteSite(site.id)
                if (err != null) {
                    toast(err)
                    return@setPositiveButton
                }
                refreshSites()
                refreshTop()
                toast("已删除站点：/${site.slug}/")
            }
            .show()
    }

    // ---------------------------------------------------------------------
    // Import (SAF)
    // ---------------------------------------------------------------------

    // ---------------------------------------------------------------------
    // 2.3.0: startup mode, HTTPS, in-app credentials, in-place SAF sites
    // ---------------------------------------------------------------------

    private fun setStartupModeFromUi(mode: String) {
        startupMode = mode
        autoStart = mode == STARTUP_MODE_AUTO
        persistSettings()
        updateStartupModeButtons()
        refreshTop()
        when (mode) {
            STARTUP_MODE_AUTO -> toast("已设为：打开应用时自动启动共享")
            STARTUP_MODE_CONFIRM -> toast("已设为：打开应用时先确认设置再启动")
            else -> toast("已设为：仅手动启动")
        }
    }

    private fun updateStartupModeButtons() {
        if (!::startupAutoBtn.isInitialized) return
        fun style(btn: TextView, active: Boolean) {
            btn.background = if (active) rounded(GREEN, 12f) else rounded(CARD, 12f, BORDER, 1f)
            btn.setTextColor(if (active) Color.WHITE else INK)
        }
        style(startupAutoBtn, startupMode == STARTUP_MODE_AUTO)
        style(startupConfirmBtn, startupMode == STARTUP_MODE_CONFIRM)
        style(startupManualBtn, startupMode == STARTUP_MODE_MANUAL)
    }

    private fun updateHttpsInfoText() {
        if (!::httpsInfoText.isInitialized) return
        val snap = ServerController.serverSnapshot()
        val hp = ServerController.runningHttpsPort()
        val tip = "点击查看证书与信任引导 ›"
        httpsInfoText.text = if (snap.httpsEnabled) {
            val state = if (hp > 0) "运行中 https://${currentBaseIp()}:$hp" else "已开启，启动后生效（端口 ${snap.httpsPort}）"
            "HTTPS：$state\n本地 CA 证书已内置，信任后浏览器不再提示不安全。$tip"
        } else {
            "HTTPS：未开启（HTTP :${currentPort()}）\n可在网页后台“高级设置 / HTTPS”里开启，同开 HTTP 与 HTTPS。$tip"
        }
    }

    private fun showTlsInfoDialog() {
        val snap = ServerController.serverSnapshot()
        val hp = ServerController.runningHttpsPort()
        val ip = currentBaseIp()
        val ifaces = currentIfaces.ifEmpty { lanInterfaces() }
        val httpsBase = if (hp > 0) "https://$ip:$hp" else if (snap.httpsEnabled) "https://$ip:${snap.httpsPort}" else ""
        val sb = StringBuilder()
        if (snap.httpsEnabled) {
            sb.append("HTTPS 已开启：").append(if (hp > 0) "正在监听" else "下次启动生效").append("\n")
            sb.append("地址：").append(httpsBase).append("\n")
            sb.append("HTTP 地址仍然可用：http://").append(ip).append(':').append(currentPort()).append("\n")
            if (snap.httpsRedirect) sb.append("已开启 HTTP → HTTPS 自动跳转（/ca.crt 与 /trust 除外）。\n")
        } else {
            sb.append("HTTPS 当前未开启。启动共享后，在网页管理后台“设置 → HTTPS 与本地证书”里打开开关，即可同时开启 HTTP 与 HTTPS。\n")
        }
        sb.append("\n本地证书说明：\n")
        sb.append("· 轻页内置自建根证书 CA，并为 localhost、lanpage.local、自定义域名（")
            .append(snap.customDomains.ifBlank { "未填写" }).append("）及本机局域网 IP 签发服务器证书；\n")
        sb.append("· 浏览器默认不信任自建 CA。如果看到“你的连接不是专用连接 / NET::ERR_CERT_AUTHORITY_INVALID”，说明当前设备还没有信任根证书：在这台手机上点下方「安装根证书到本机」一键安装（弹窗里选“CA 证书”）；其他设备打开 ")
            .append(if (httpsBase.isNotEmpty()) "$httpsBase/trust" else "http(s)://IP:端口/trust")
            .append(" 按步骤安装。注意必须装进「CA 证书」分类，不能装成「VPN 和应用」，装完要把浏览器彻底关掉重开；\n")
        sb.append("· 证书下载直链：").append(if (httpsBase.isNotEmpty()) "$httpsBase/ca.crt" else "/ca.crt").append("；\n")
        sb.append("· 证书由 App 在本机离线生成，不会上传到任何服务器。可在网页后台的 HTTPS 页重签服务器证书或重置根证书（重置后所有设备需要重新安装）。\n")
        sb.append("· 自定义域名（如 example.lan）只写进证书，不会自动改公网 DNS；域名在公网指向别人时浏览器会打开外网。要让域名访问到本机：在路由器 / hosts 里把它指向手机 IP，或在网页后台开启「本地 DNS」并把访问设备的 DNS 改成手机 IP。\n")
        if (hp > 0) sb.append("\n复制 HTTPS 后台地址：https://$ip:$hp/admin/\n复制信任引导：https://$ip:$hp/trust")
        try {
            AlertDialog.Builder(this)
                .setTitle(I18n.tr("HTTPS 与本地证书"))
                .setMessage(I18n.tr(sb.toString()))
                .setPositiveButton(I18n.tr("关闭"), null)
                .setNeutralButton(I18n.tr("安装根证书到本机")) { _, _ -> installRootCa() }
                .show()
        } catch (_: Throwable) {
            showDetailDialog("HTTPS 与本地证书", sb.toString())
        }
    }

    /** 2.5.1: opens the system CA installer pre-filled with the app's root certificate. */
    private fun installRootCa() {
        val der = ServerController.caCertDer()
        if (der == null || der.isEmpty()) {
            toast("还没有根证书：请先开启 HTTPS 并保存，或点“重签服务器证书”")
            return
        }
        try {
            val intent = android.security.KeyChain.createInstallIntent()
            intent.putExtra(android.security.KeyChain.EXTRA_CERTIFICATE, der)
            intent.putExtra(android.security.KeyChain.EXTRA_NAME, "轻页 LanPage 本地根证书")
            startActivity(intent)
            toast("请在系统弹窗里确认安装（必须是“CA 证书”）")
        } catch (t: Throwable) {
            toast("无法打开系统证书安装界面：" + (t.message ?: "未知错误") + "；请用浏览器打开 /trust 按步骤安装")
        }
    }

    private fun showChangeCredentialsDialog() {
        val creds = ServerController.credentials()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        box.addView(textView("后台账号", 13f, INK, true))
        val userInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            filters = arrayOf(InputFilter.LengthFilter(20))
            textSize = 16f
            setTextColor(INK)
            isSingleLine = true
            background = rounded(Color.WHITE, 12f, BORDER, 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setText(creds.user)
            setSelection(text.length)
        }
        box.addView(userInput, matchLp(6))
        box.addView(textView("新密码（4–32 位）", 13f, INK, true), matchLp(0, 12))
        val passInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(32))
            textSize = 16f
            setTextColor(INK)
            isSingleLine = true
            hint = "输入新密码"
            background = rounded(Color.WHITE, 12f, BORDER, 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        box.addView(passInput, matchLp(6))
        box.addView(textView("再次输入新密码", 13f, INK, true), matchLp(0, 12))
        val pass2Input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(32))
            textSize = 16f
            setTextColor(INK)
            isSingleLine = true
            hint = "再输入一次"
            background = rounded(Color.WHITE, 12f, BORDER, 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        box.addView(pass2Input, matchLp(6))
        val note = textView("在 App 内直接修改不需要输入旧密码；修改后所有已登录后台的设备会被退出，网页端改密码仍需再次验证当前密码。", 12f, MUTED).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        box.addView(note, matchLp(0, 10))
        val errorText = textView("", 12.5f, RED, true).apply { visibility = View.GONE }
        box.addView(errorText, matchLp(0, 6))

        val dialog = AlertDialog.Builder(this)
            .setTitle(I18n.tr("修改后台账号密码"))
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton(I18n.tr("取消"), null)
            .setPositiveButton(I18n.tr("保存"), null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                val user = userInput.text.toString().trim()
                val p1 = passInput.text.toString()
                val p2 = pass2Input.text.toString()
                val err = when {
                    p1 != p2 -> "两次输入的新密码不一致"
                    else -> {
                        adminUserError(user) ?: adminPasswordError(p1) ?: ServerController.updateCredentials(user, p1)
                    }
                }
                if (err != null) {
                    errorText.text = err
                    errorText.visibility = View.VISIBLE
                } else {
                    hideKeyboard(passInput)
                    dialog.dismiss()
                    refreshTop()
                    toast("后台账号密码已更新，旧登录已全部退出")
                }
            }
        }
        try {
            dialog.show()
        } catch (t: Throwable) {
            toast("无法打开修改窗口：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun showStartupConfirmPanel() {
        val list = ServerController.sites(this)
        val port = portText.trim().toIntOrNull()?.takeIf { it in 1024..65535 } ?: DEFAULT_PORT
        val ip = previewIp()
        val snap = ServerController.serverSnapshot()
        val msg = buildString {
            append("启动方式：先设置再启动\n")
            append("访问地址：http://").append(ip).append(':').append(port).append("\n")
            if (snap.httpsEnabled) append("HTTPS：https://").append(ip).append(':').append(snap.httpsPort).append("（信任根证书后不弹警告）\n")
            append("站点数量：").append(list.size).append(" 个")
            if (list.isNotEmpty()) append("（").append(list.take(4).joinToString("、") { "/${it.slug}/" }).append(if (list.size > 4) " 等" else "").append("）")
            append("\n\n请确认端口、监听 IP 和已导入的站点是否符合预期；需要调整可先点“暂不启动”关闭本窗口，在页面里设置好后再启动。")
        }
        AlertDialog.Builder(this)
            .setTitle(I18n.tr("准备就绪，现在启动共享？"))
            .setMessage(I18n.tr(msg))
            .setNegativeButton(I18n.tr("暂不启动"), null)
            .setPositiveButton(I18n.tr("启动共享")) { _, _ -> startWithCurrentSettings(auto = false) }
            .show()
    }

    private fun pickDirectFolder() {
        if (importInProgress) {
            toast("上一批文件还在处理，请稍候")
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        try {
            startActivityForResult(intent, REQ_DIRECT_TREE)
        } catch (t: Throwable) {
            toast("无法打开系统文件夹选择器：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun pickDirectFiles() {
        if (importInProgress) {
            toast("上一批文件还在处理，请稍候")
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            putExtra(Intent.EXTRA_TITLE, "选择要原地引用的文件")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        try {
            startActivityForResult(intent, REQ_DIRECT_FILES)
        } catch (_: Throwable) {
            val fallback = Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
            try {
                startActivityForResult(Intent.createChooser(fallback, "选择文件"), REQ_DIRECT_FILES)
            } catch (t2: Throwable) {
                toast("无法打开系统文件选择器：${t2.message ?: t2.javaClass.simpleName}")
            }
        }
    }

    /** 2.5.0: imports the built-in demo site (assets/demo-site) as a new site. */
    private fun onImportDemoClicked() {
        if (importInProgress) {
            toast("上一批文件还在处理，请稍候")
            return
        }
        importInProgress = true
        val appContext = applicationContext
        refreshSites()
        Thread {
            val (site, error) = ServerController.importDemoSite(appContext)
            runOnUiThread {
                importInProgress = false
                if (site == null) {
                    toast(error ?: "导入示例站点失败")
                } else {
                    toast("已导入示例站点：/${site.slug}/")
                }
                refreshSites()
                refreshTop()
            }
        }.start()
    }

    /** 2.9.0: imports the built-in demo chat site (assets/chat-demo-site). */
    private fun onImportChatDemoClicked() {
        if (importInProgress) {
            toast("上一批文件还在处理，请稍候")
            return
        }
        importInProgress = true
        val appContext = applicationContext
        refreshSites()
        Thread {
            val (site, error) = ServerController.importChatDemoSite(appContext)
            runOnUiThread {
                importInProgress = false
                if (site == null) {
                    toast(error ?: "导入示例聊天室失败")
                } else {
                    toast("已导入示例聊天室：/${site.slug}/（已开启本地数据接口）")
                }
                refreshSites()
                refreshTop()
            }
        }.start()
    }

    private fun pickZipImport() {
        if (importInProgress) {
            toast("上一批文件还在处理，请稍候")
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, "选择网站 ZIP 压缩包")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivityForResult(intent, REQ_ZIP_IMPORT)
        } catch (_: Throwable) {
            val fallback = Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/zip"
            }
            try {
                startActivityForResult(Intent.createChooser(fallback, "选择 ZIP 文件"), REQ_ZIP_IMPORT)
            } catch (t2: Throwable) {
                toast("无法打开系统文件选择器：${t2.message ?: t2.javaClass.simpleName}")
            }
        }
    }

    private fun startZipImport(uri: Uri) {
        importInProgress = true
        val appContext = applicationContext
        refreshSites()
        val name = displayNameOf(uri, "zip-site").substringBeforeLast('.').takeIf { it.isNotBlank() }
        Thread {
            val (site, error) = ServerController.importZipSite(appContext, uri, name)
            runOnUiThread {
                importInProgress = false
                if (site == null) {
                    toast(error ?: "导入 ZIP 失败")
                } else {
                    toast("已从 ZIP 导入：/${site.slug}/")
                }
                refreshSites()
                refreshTop()
            }
        }.start()
    }

    private fun displayNameOf(uri: Uri, fallback: String): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val n = c.getString(idx)
                        if (!n.isNullOrBlank()) return n
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return try {
            uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: fallback
        } catch (_: Throwable) {
            fallback
        }
    }

    private fun sanitizeDocName(raw: String, fallback: String): String {
        var n = raw.replace('\\', '_').replace('/', '_').trim().trimStart('.')
        if (n.length > 120) {
            val dot = n.lastIndexOf('.')
            n = if (dot > 0) n.substring(0, 100) + n.substring(dot) else n.substring(0, 120)
        }
        if (n.isEmpty()) n = fallback
        return n
    }

    private fun startDirectFolder(uri: Uri) {
        if (importInProgress) {
            toast("上一批文件还在处理，请稍候")
            return
        }
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Throwable) {
        }
        importInProgress = true
        refreshSites()
        val appContext = applicationContext
        val uriText = uri.toString()
        Thread({
            val result: ImportResult = try {
                val authorized = contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
                if (!authorized) {
                    ImportResult(false, "文件夹授权未生效", "系统没有授予长期读取权限，无法原地引用。可以改用“复制导入文件夹”，或重新选择一次。")
                } else {
                    val rawName = displayNameOf(uri, "文件夹")
                    val pair = ServerController.addDirectSite(appContext, "tree", uriText, emptyList(), rawName)
                    val site = pair.first
                    if (site == null) {
                        ImportResult(false, "创建站点失败", pair.second ?: "未知错误")
                    } else {
                        val info = ServerController.siteUiInfo(appContext, site)
                        val sb = StringBuilder()
                        sb.append("访问路径：/").append(site.slug).append("/\n")
                        sb.append("首页：").append(info.resolvedEntry ?: "显示文件列表").append("\n")
                        sb.append("来源：原地引用（不复制文件，不占用 App 空间）\n")
                        sb.append("已发现 ").append(info.files).append(" 个文件，其中 ").append(info.htmls).append(" 个 HTML")
                        if (info.size > 0) sb.append("，共 ").append(formatBytes(info.size))
                        sb.append("。\n\n文件仍保留在原来的文件夹里，App 只保存系统授权。请不要删除或移动原文件夹；若以后授权失效，站点卡片会提示，重新选择一次即可。")
                        ImportResult(true, "已引用站点「${site.title}」", sb.toString(), site.slug, site.title, info.files, info.htmls, info.size)
                    }
                }
            } catch (t: Throwable) {
                ImportResult(false, "引用文件夹失败", t.message ?: t.javaClass.simpleName)
            }
            mainHandler.post {
                importInProgress = false
                if (isFinishing || isDestroyed) return@post
                refreshSites()
                refreshTop()
                showDetailDialog(result.title, result.detail)
            }
        }, "lanpage-direct-tree").start()
    }

    private fun startDirectFiles(uris: List<Uri>) {
        if (importInProgress) {
            toast("上一批文件还在处理，请稍候")
            return
        }
        for (u in uris) {
            try {
                contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Throwable) {
            }
        }
        importInProgress = true
        refreshSites()
        val appContext = applicationContext
        Thread({
            val result: ImportResult = try {
                val docs = ArrayList<DirectDoc>()
                val used = HashSet<String>()
                for ((index, u) in uris.withIndex()) {
                    val authorized = contentResolver.persistedUriPermissions.any { it.uri == u && it.isReadPermission }
                    if (!authorized) continue
                    val raw = displayNameOf(u, "文件${index + 1}")
                    var name = sanitizeDocName(raw, "文件${index + 1}")
                    if (isHtmlPath(name)) {
                        val stem = name.substringBeforeLast('.').ifEmpty { "index" }
                        if (used.any { it.equals("$stem.html", ignoreCase = true) || it.equals("$stem.htm", ignoreCase = true) }) {
                            name = "$stem-${index + 1}.html"
                        }
                    }
                    var n = 2
                    while (used.any { it.equals(name, ignoreCase = true) }) {
                        val ext = name.substringAfterLast('.', "")
                        val base = if (ext.isEmpty()) name else name.substringBeforeLast('.')
                        name = if (ext.isEmpty()) "$base-$n" else "$base-$n.$ext"
                        n++
                    }
                    used.add(name)
                    docs.add(DirectDoc(name, u.toString()))
                }
                if (docs.isEmpty()) {
                    ImportResult(false, "文件授权未生效", "系统没有授予长期读取权限，无法原地引用。可以改用“复制导入文件”，或重新选择一次。")
                } else {
                    val rawName = if (docs.size == 1) docs[0].name else "网页文件组"
                    val pair = ServerController.addDirectSite(appContext, "docs", "", docs, rawName)
                    val site = pair.first
                    if (site == null) {
                        ImportResult(false, "创建站点失败", pair.second ?: "未知错误")
                    } else {
                        val info = ServerController.siteUiInfo(appContext, site)
                        val sb = StringBuilder()
                        sb.append("访问路径：/").append(site.slug).append("/\n")
                        sb.append("首页：").append(info.resolvedEntry ?: "显示文件列表").append("\n")
                        sb.append("来源：原地引用（不复制文件，不占用 App 空间）\n")
                        sb.append("已引用 ").append(docs.size).append(" 个文件：").append(docs.take(6).joinToString("、") { it.name })
                        if (docs.size > 6) sb.append(" 等")
                        sb.append("。\n\n注意：单独引用多个文件时，它们会平铺在同一个站点目录里，原文件夹中的相对路径（如 css/style.css）不会自动带过来；带图片、CSS、JS 的网页建议改为“引用文件夹”。")
                        if (uris.size > docs.size) sb.append("\n\n有 ").append(uris.size - docs.size).append(" 个文件未获得长期读取权限，已跳过。")
                        ImportResult(true, "已引用站点「${site.title}」", sb.toString(), site.slug, site.title, docs.size, docs.count { isHtmlPath(it.name) }, info.size)
                    }
                }
            } catch (t: Throwable) {
                ImportResult(false, "引用文件失败", t.message ?: t.javaClass.simpleName)
            }
            mainHandler.post {
                importInProgress = false
                if (isFinishing || isDestroyed) return@post
                refreshSites()
                refreshTop()
                showDetailDialog(result.title, result.detail)
            }
        }, "lanpage-direct-files").start()
    }

    private fun pickHtmlFiles() {
        if (importInProgress) {
            toast("上一批文件还在导入，请稍候")
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            putExtra(Intent.EXTRA_TITLE, "选择文件")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivityForResult(intent, REQ_PICK_FILES)
        } catch (_: Throwable) {
            val fallback = Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
            try {
                startActivityForResult(Intent.createChooser(fallback, "选择文件"), REQ_PICK_FILES)
            } catch (t2: Throwable) {
                toast("无法打开系统文件选择器：${t2.message ?: t2.javaClass.simpleName}")
            }
        }
    }

    private fun pickFolder() {
        if (importInProgress) {
            toast("上一批文件还在导入，请稍候")
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        try {
            startActivityForResult(intent, REQ_PICK_TREE)
        } catch (t: Throwable) {
            toast("无法打开系统文件夹选择器：${t.message ?: t.javaClass.simpleName}。可以改用“选择文件 / HTML”再试。")
        }
    }

    @Deprecated("Deprecated in Android")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != Activity.RESULT_OK) return
        when (requestCode) {
            REQ_PICK_FILES -> {
                val uris = ArrayList<String>()
                val clip = data?.clipData
                if (clip != null) {
                    for (index in 0 until clip.itemCount) {
                        val uri = clip.getItemAt(index).uri
                        if (uri != null) uris.add(uri.toString())
                    }
                } else {
                    data?.data?.let { uris.add(it.toString()) }
                }
                if (uris.isEmpty()) {
                    toast("没有选中文件")
                } else {
                    startImport(uris, tree = false)
                }
            }
            REQ_PICK_TREE -> {
                val uri = data?.data
                if (uri == null) {
                    toast("没有选中文件夹")
                } else {
                    try {
                        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    } catch (_: Throwable) {
                    }
                    startImport(listOf(uri.toString()), tree = true)
                }
            }
            REQ_DIRECT_TREE -> {
                val uri = data?.data
                if (uri == null) {
                    toast("没有选中文件夹")
                } else {
                    startDirectFolder(uri)
                }
            }
            REQ_ZIP_IMPORT -> {
                val uri = data?.data
                if (uri == null) {
                    toast("没有选中 ZIP 文件")
                } else {
                    startZipImport(uri)
                }
            }
            REQ_DIRECT_FILES -> {
                val uris = ArrayList<Uri>()
                val clip = data?.clipData
                if (clip != null) {
                    for (index in 0 until clip.itemCount) {
                        val uri = clip.getItemAt(index).uri
                        if (uri != null) uris.add(uri)
                    }
                } else {
                    data?.data?.let { uris.add(it) }
                }
                if (uris.isEmpty()) {
                    toast("没有选中文件")
                } else {
                    startDirectFiles(uris)
                }
            }
        }
    }

    private fun startImport(uris: List<String>, tree: Boolean) {
        if (importInProgress) {
            toast("上一批内容还在导入，请稍候")
            return
        }
        importInProgress = true
        refreshSites()
        val appContext = applicationContext
        val stagingDir = staging
        Thread({
            val result: ImportResult = try {
                val stats = ImportManager.copySelection(appContext, uris, tree, stagingDir)
                if (stats.files == 0) {
                    val detail = if (stats.problems.isEmpty()) {
                        "选中的内容里没有可读取的文件，或文件太大超出单次导入限制。"
                    } else {
                        "没有导入任何文件，原因：\n" + stats.problems.take(8).joinToString("\n") { "· $it" }
                    }
                    ImportResult(false, "没有导入任何内容", detail)
                } else {
                    val rawName = if (tree) ImportManager.treeName(appContext, uris[0]) else ImportManager.filesBaseName(appContext, uris)
                    val pair = ServerController.addSiteFromStaging(appContext, stagingDir, rawName)
                    val site = pair.first
                    val error = pair.second
                    if (site == null) {
                        ImportResult(false, "创建站点失败", error ?: "未知错误")
                    } else {
                        val siteDir = File(ServerController.sitesDir(appContext), site.id)
                        val resolved = Sites.resolveEntry(site, siteDir)
                        val sb = StringBuilder()
                        sb.append("访问路径：/").append(site.slug).append("/\n")
                        sb.append("首页：").append(resolved ?: "显示文件列表").append("\n")
                        sb.append("已导入 ").append(stats.files).append(" 个文件，其中 ")
                            .append(stats.htmlFiles).append(" 个 HTML，共 ").append(formatBytes(stats.bytes)).append("。")
                        if (stats.htmlFiles == 0) {
                            sb.append("\n\n提示：这次没有导入到 HTML 文件，站点打开时显示文件列表；文本/图片/PDF/音视频点击可直接打开，其他文件点击下载。也可以在站点卡片里把入口设为某个文件，或在管理后台设置“入口强制下载”。")
                        }
                        if (stats.problems.isNotEmpty()) {
                            sb.append("\n\n部分内容未能读取（共 ").append(stats.problems.size).append(" 项）：\n")
                            for (p in stats.problems.take(5)) sb.append("· ").append(p).append('\n')
                        }
                        sb.append("\n\n可以在站点卡片里修改访问路径、名称和首页，也可以打开管理后台统一管理。")
                        ImportResult(true, "已创建站点「${site.title}」", sb.toString(), site.slug, site.title, stats.files, stats.htmlFiles, stats.bytes)
                    }
                }
            } catch (t: Throwable) {
                ImportResult(false, "导入失败", t.message ?: t.javaClass.simpleName)
            } finally {
                try {
                    if (stagingDir.exists()) stagingDir.deleteRecursively()
                } catch (_: Throwable) {
                }
            }
            mainHandler.post {
                importInProgress = false
                if (isFinishing || isDestroyed) return@post
                refreshSites()
                refreshTop()
                showDetailDialog(result.title, result.detail)
            }
        }, "lanpage-import").start()
    }

    private fun showDetailDialog(title: String, message: String) {
        try {
            AlertDialog.Builder(this)
                .setTitle(I18n.tr(title))
                .setMessage(I18n.tr(message))
                .setPositiveButton(I18n.tr("知道了"), null)
                .show()
        } catch (_: Throwable) {
            toast("$title：$message")
        }
    }

    // ---------------------------------------------------------------------
    // Start / stop server
    // ---------------------------------------------------------------------

    private fun resolveBind(ifaces: List<LanIface>): Pair<String?, String?> {
        return when {
            bindMode == "auto" -> Pair("0.0.0.0", null)
            bindMode == "loopback" -> Pair("127.0.0.1", null)
            bindMode.startsWith("iface:") -> {
                val ip = ifaces.firstOrNull { "iface:${it.name}" == bindMode }?.ip
                if (ip == null) Pair(null, "所选网卡当前不可用，请在“监听 IP 地址”里重新选择（推荐“自动”）")
                else Pair(ip, null)
            }
            bindMode == "manual" -> {
                val ip = manualIp.trim()
                when {
                    !isValidIpv4(ip) -> Pair(null, "请填写正确的 IPv4 地址，例如 192.168.1.23")
                    ifaces.none { it.ip == ip } -> {
                        val available = if (ifaces.isEmpty()) "当前未检测到局域网网卡 IP，请先连接 Wi‑Fi"
                        else "可用地址：" + ifaces.joinToString("、") { it.ip }
                        Pair(null, "这个 IP 不是本机当前网卡地址。$available")
                    }
                    else -> Pair(ip, null)
                }
            }
            else -> Pair("0.0.0.0", null)
        }
    }

    private fun onStartClicked() {
        startWithCurrentSettings(auto = false)
    }

    private fun startWithCurrentSettings(auto: Boolean) {
        if (starting) return
        refreshIfaceOptions()
        val port = portText.trim().toIntOrNull()
        if (port == null || port !in 1024..65535) {
            if (!auto) {
                toast("端口请填写 1024–65535 之间的数字")
                portInput.requestFocus()
            } else {
                toast("自动启动失败：端口请填写 1024–65535 之间的数字")
                portInput.requestFocus()
            }
            return
        }
        val ifaces = currentIfaces
        if (bindMode !in ipKeys) {
            bindMode = "auto"
            persistSettings()
        }
        val (resolved, bindError) = resolveBind(ifaces)
        if (resolved == null) {
            if (!auto) {
                toast(bindError ?: "监听地址不可用")
                if (bindMode == "manual") manualInput.requestFocus()
            } else {
                toast("自动启动失败：${bindError ?: "监听地址不可用"}")
            }
            return
        }
        val bindIp = resolved

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !notifPermissionAsked
        ) {
            notifPermissionAsked = true
            try {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
            } catch (_: Throwable) {
            }
        }

        starting = true
        refreshTop()
        hideKeyboard(portInput)
        val appContext = applicationContext
        Thread({
            val result = ServerController.start(appContext, bindIp, port)
            mainHandler.post {
                starting = false
                if (isFinishing || isDestroyed) return@post
                if (result.isSuccess) {
                    val config = result.getOrNull()
                    runningSnapshot = config
                    persistSettings()
                    if (config != null) {
                        val foregroundOk = ServerController.startForegroundService(appContext, config.bindIp, config.port)
                        if (!foregroundOk) toast("后台保活启动失败，回到前台时共享仍然可用")
                    }
                    refreshTop()
                    toast(if (auto) "已自动启动局域网共享" else "已启动局域网共享")
                } else {
                    runningSnapshot = ServerController.runningConfig
                    try {
                        stopService(Intent(appContext, LanPageService::class.java))
                    } catch (_: Throwable) {
                    }
                    refreshTop()
                    val reason = result.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
                        ?: result.exceptionOrNull()?.javaClass?.simpleName
                        ?: "未知错误"
                    toast("启动失败：$reason（端口可能已被占用，换一个端口再试）")
                }
            }
        }, "lanpage-start").start()
    }

    private fun stopSharing() {
        ServerController.stop()
        runningSnapshot = null
        starting = false
        try {
            stopService(Intent(this, LanPageService::class.java))
        } catch (_: Throwable) {
        }
        refreshTop()
        toast("已停止共享")
    }

    // ---------------------------------------------------------------------
    // Copy & QR
    // ---------------------------------------------------------------------

    private fun copyText(label: String, text: String) {
        if (text.isBlank()) return
        try {
            val manager = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            manager?.setPrimaryClip(ClipData.newPlainText(label, text))
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) toast("$label 已复制")
        } catch (t: Throwable) {
            toast("复制失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun isLanReachable(url: String): Boolean {
        val host = url.substringAfter("://", "").substringBefore(':').substringBefore('/')
        return isValidIpv4(host) && host != "127.0.0.1"
    }

    private fun showQrDialog(url: String) {
        if (url.isBlank() || !isLanReachable(url)) {
            toast("当前不是局域网地址，其他设备无法扫码访问")
            return
        }
        try {
            val bitmap = makeQrBitmap(url, 720) ?: throw IllegalStateException("二维码生成失败")
            val dialog = Dialog(this)
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = rounded(CARD, 24f, BORDER, 1f)
                setPadding(dp(22), dp(22), dp(22), dp(18))
            }
            box.addView(textView("扫码打开站点门户", 19f, INK, true))

            val imgBox = FrameLayout(this).apply {
                background = rounded(Color.WHITE, 16f, BORDER, 1f)
                setPadding(dp(10), dp(10), dp(10), dp(10))
            }
            val image = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setImageBitmap(bitmap)
            }
            imgBox.addView(image, FrameLayout.LayoutParams(dp(244), dp(244)))
            box.addView(imgBox, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) })

            val urlView = textView(url, 14f, GREEN_DARK, true).apply {
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER
                setLineSpacing(dp(2).toFloat(), 1f)
                setTextIsSelectable(true)
            }
            box.addView(urlView, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) })

            val tip = textView("让对方连接同一个 Wi‑Fi，用相机或微信扫一扫打开；页面底部有管理后台入口。", 12f, MUTED).apply {
                gravity = Gravity.CENTER
                setLineSpacing(dp(2).toFloat(), 1f)
            }
            box.addView(tip, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) })

            val close = buttonView("关闭", GREEN, Color.WHITE, 46, 14f, true, rippleColor = 0x55FFFFFF)
            close.setOnClickListener { dialog.dismiss() }
            box.addView(close, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) })

            dialog.setContentView(box)
            dialog.window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                val width = (resources.displayMetrics.widthPixels * 0.86f).toInt()
                setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
            }
            dialog.show()
        } catch (t: Throwable) {
            toast("二维码生成失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun makeQrBitmap(content: String, size: Int): Bitmap? {
        val hints = HashMap<EncodeHintType, Any>()
        hints[EncodeHintType.CHARACTER_SET] = "UTF-8"
        hints[EncodeHintType.MARGIN] = 1
        hints[EncodeHintType.ERROR_CORRECTION] = ErrorCorrectionLevel.M
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, hints)
        val width = matrix.width
        val height = matrix.height
        val pixels = IntArray(width * height)
        val dark = 0xFF142520.toInt()
        val light = 0xFFFFFFFF.toInt()
        var offset = 0
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                pixels[offset++] = if (matrix.get(x, y)) dark else light
            }
        }
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, width, 0, 0, width, height)
        }
    }

    // ---------------------------------------------------------------------
    // Small helpers
    // ---------------------------------------------------------------------

    private fun toast(message: String) {
        try {
            val text = I18n.tr(message)
            Toast.makeText(this, text, if (text.length > 30) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val REQ_PICK_FILES = 1001
        private const val REQ_PICK_TREE = 1002
        private const val REQ_NOTIFICATIONS = 1003
        private const val REQ_DIRECT_TREE = 1004
        private const val REQ_DIRECT_FILES = 1005
        private const val REQ_ZIP_IMPORT = 1006
        private const val DEFAULT_PORT = 8080

        // Palette shared with the original design
        private val BG = 0xFFF5F2EB.toInt()
        private val CARD = 0xFFFFFDF9.toInt()
        private val BORDER = 0xFFE5DFD3.toInt()
        private val GREEN = 0xFF1E6B58.toInt()
        private val GREEN_DARK = 0xFF165446.toInt()
        private val GREEN_SOFT = 0xFFE3EFE9.toInt()
        private val INK = 0xFF18231F.toInt()
        private val MUTED = 0xFF64706A.toInt()
        private val GOLD = 0xFF9A6A22.toInt()
        private val GOLD_SOFT = 0xFFF7ECD8.toInt()
        private val RED = 0xFFB4483C.toInt()
        private val RED_SOFT = 0xFFF8E4DF.toInt()
        private val CREAM = 0xFFFFF8E8.toInt()
    }
}