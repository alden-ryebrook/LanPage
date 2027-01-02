package com.lanpage.win

import com.lanpage.app.AdminServerSnapshot
import com.lanpage.app.AdvancedSettings
import com.lanpage.app.DeployManager
import com.lanpage.app.DeployProviders
import com.lanpage.app.FileContent
import com.lanpage.app.I18n
import com.lanpage.app.LegalNotices
import com.lanpage.app.Site
import com.lanpage.app.lanInterfaces
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GraphicsEnvironment
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JFileChooser
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JScrollPane
import javax.swing.JSpinner
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.JToggleButton
import javax.swing.ListSelectionModel
import javax.swing.SpinnerNumberModel
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.border.EmptyBorder
import javax.swing.table.DefaultTableModel

// ============================================================================
// 轻页 LanPage 桌面版 · 图形界面（Swing；Windows / Linux 通用）
// ============================================================================

private val G_BG = Color(0xFB, 0xF6, 0xEE)
private val G_CARD = Color(0xFF, 0xFD, 0xF8)
private val G_GREEN = Color(0x1F, 0x5C, 0x44)
private val G_GREEN_SOFT = Color(0xE3, 0xF0, 0xE8)
private val G_INK = Color(0x22, 0x33, 0x2C)
private val G_MUTED = Color(0x6B, 0x77, 0x70)
private val G_BORDER = Color(0xE3, 0xDB, 0xCA)
private val G_RED = Color(0xB4, 0x3D, 0x31)
private val G_WHITE = Color(0xFF, 0xFF, 0xFF)

private val gFontFamily: String by lazy {
    val prefer = listOf(
        "Microsoft YaHei UI", "Microsoft YaHei", "PingFang SC", "Noto Sans CJK SC",
        "Noto Sans SC", "Source Han Sans SC", "WenQuanYi Micro Hei", "SansSerif"
    )
    val avail = try {
        GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames.toSet()
    } catch (_: Throwable) {
        emptySet()
    }
    prefer.firstOrNull { it in avail } ?: "SansSerif"
}

private fun gfont(size: Int, style: Int = Font.PLAIN): Font = Font(gFontFamily, style, size)

internal fun advancedFromSnapshot(
    s: AdminServerSnapshot,
    httpsEnabled: Boolean = s.httpsEnabled,
    httpsPort: Int = s.httpsPort
): AdvancedSettings = AdvancedSettings(
    startupMode = s.startupMode,
    httpsEnabled = httpsEnabled,
    httpsPort = httpsPort,
    httpsRedirect = s.httpsRedirect,
    customDomains = s.customDomains,
    portalAnnouncement = s.portalAnnouncement,
    portalFooter = s.portalFooter,
    portalTheme = s.portalTheme,
    globalRateLimit = s.globalRateLimit,
    storeWriteLimit = s.storeWriteLimit,
    loginMaxFails = s.loginMaxFails,
    loginLockMinutes = s.loginLockMinutes,
    sessionTimeoutMinutes = s.sessionTimeoutMinutes,
    frameProtect = s.frameProtect,
    logKeepDays = s.logKeepDays,
    speedtestEnabled = s.speedtestEnabled,
    healthzEnabled = s.healthzEnabled,
    workerThreads = s.workerThreads,
    rateLimitExempt = s.rateLimitExempt,
    maxConnPerIp = s.maxConnPerIp,
    autoBanEnabled = s.autoBanEnabled,
    autoBanThreshold = s.autoBanThreshold,
    autoBanMinutes = s.autoBanMinutes,
    dailyStopTime = s.dailyStopTime,
    idleStopMinutes = s.idleStopMinutes,
    lowSpaceMb = s.lowSpaceMb,
    adminAllowlist = s.adminAllowlist,
    globalMaintenance = s.globalMaintenance,
    globalMaintenanceMsg = s.globalMaintenanceMsg,
    uaBlocklist = s.uaBlocklist,
    bandwidthKbps = s.bandwidthKbps,
    dailyIpLimit = s.dailyIpLimit,
    sensitiveGuard = s.sensitiveGuard,
    strictMethods = s.strictMethods,
    globalHeaders = s.globalHeaders,
    logNoUa = s.logNoUa,
    backupEnabled = s.backupEnabled,
    backupTime = s.backupTime,
    backupKeep = s.backupKeep,
    portalAccent = s.portalAccent
)

/** 图形界面入口（JVM 入口类 com.lanpage.win.GuiEntry；Windows 下由 LanPage.exe 以 javaw 方式拉起）。 */
object GuiEntry {
    @JvmStatic
    fun main(args: Array<String>) {
        var dataOverride: String? = null
        var i = 0
        while (i < args.size) {
            val a = args[i]
            if ((a == "--data" || a == "-d") && i + 1 < args.size) {
                dataOverride = args[i + 1]
                i += 2
            } else if (a.startsWith("--data=")) {
                dataOverride = a.substringAfter("=")
                i++
            } else {
                i++
            }
        }
        guiMain(dataOverride)
    }
}

fun guiMain(dataDirOverride: String? = null) {
    System.setProperty("awt.useSystemAAFontSettings", "on")
    try {
        UIManager.put("nimbusBase", Color(0x1F, 0x5C, 0x44))
        UIManager.put("nimbusBlueGrey", Color(0xD9, 0xD2, 0xC2))
        UIManager.put("control", G_BG)
        UIManager.put("nimbusSelectionBackground", Color(0x3A, 0x8A, 0x6A))
        UIManager.put("nimbusSelection", G_GREEN_SOFT)
        UIManager.put("nimbusFocus", Color(0x2E, 0x7D, 0x5E))
        UIManager.put("nimbusLightBackground", Color(0xFF, 0xFD, 0xF8))
        UIManager.put("info", Color(0xFD, 0xF3, 0xD6))
        UIManager.setLookAndFeel("javax.swing.plaf.nimbus.NimbusLookAndFeel")
    } catch (_: Throwable) {
        try {
            UIManager.setLookAndFeel(UIManager.getCrossPlatformLookAndFeelClassName())
        } catch (_: Throwable) {
        }
    }
    val f13 = gfont(13)
    for (k in listOf(
        "Label.font", "Button.font", "ToggleButton.font", "TextField.font", "PasswordField.font",
        "TextArea.font", "Table.font", "TableHeader.font", "TabbedPane.font", "ComboBox.font",
        "CheckBox.font", "OptionPane.messageFont", "OptionPane.buttonFont", "Spinner.font",
        "ToolTip.font", "FormattedTextField.font"
    )) {
        UIManager.put(k, f13)
    }

    val home = resolveHomeDir()
    val dataDir = if (!dataDirOverride.isNullOrBlank()) File(dataDirOverride).absoluteFile else resolveDataDir(home)
    dataDir.mkdirs()
    I18n.init { code ->
        try {
            I18n::class.java.classLoader.getResourceAsStream("i18n/$code.tsv")
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        } catch (_: Throwable) {
            null
        }
    }
    val savedLang = try {
        File(dataDir, "language.txt").takeIf { it.isFile }?.readText(Charsets.UTF_8)?.trim().orEmpty()
    } catch (_: Throwable) { "" }
    I18n.setLanguage(savedLang.ifBlank { Locale.getDefault().toLanguageTag() })
    LegalNotices.registerLoader { code ->
        try {
            I18n::class.java.classLoader.getResourceAsStream("legal/DISCLAIMER.$code.txt")
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        } catch (_: Throwable) { null }
    }
    val backend = try {
        DesktopBackend(home, dataDir)
    } catch (t: Throwable) {
        try {
            JOptionPane.showMessageDialog(null, "初始化失败：${t.message ?: t.javaClass.simpleName}", "轻页 LanPage", JOptionPane.ERROR_MESSAGE)
        } catch (_: Throwable) {
            System.err.println("初始化失败：${t.message ?: t.javaClass.simpleName}")
        }
        return
    }
    SwingUtilities.invokeLater {
        try {
            LanPageGui(home, dataDir, backend).show()
        } catch (t: Throwable) {
            t.printStackTrace()
            try {
                JOptionPane.showMessageDialog(
                    null,
                    "启动图形界面失败：${t.message ?: t.javaClass.simpleName}\n\n可以改用命令行：LanPage-CMD.exe serve",
                    "轻页 LanPage", JOptionPane.ERROR_MESSAGE
                )
            } catch (_: Throwable) {
            }
        }
    }
}

private const val I18N_BASE = "lanpage.i18n.base"
private const val I18N_LAST = "lanpage.i18n.last"

/** 递归翻译 Swing 界面文字；只替换命中词典的文本，保持界面布局与原中文界面不变。 */
private fun localizeSwing(root: java.awt.Component) {
    fun applyText(owner: javax.swing.JComponent, current: String, setter: (String) -> Unit) {
        if (current.isEmpty()) return
        var base = owner.getClientProperty(I18N_BASE) as? String
        val last = owner.getClientProperty(I18N_LAST) as? String
        if (base == null) base = current
        if (current != last && current != base) base = current
        owner.putClientProperty(I18N_BASE, base)
        val translated = I18n.tr(base)
        owner.putClientProperty(I18N_LAST, translated)
        if (translated != current) setter(translated)
    }
    when (root) {
        is javax.swing.text.JTextComponent -> applyText(root, root.text ?: "") { root.text = it }
        is javax.swing.JLabel -> applyText(root, root.text ?: "") { root.text = it }
        is javax.swing.AbstractButton -> applyText(root, root.text ?: "") { root.text = it }
        is javax.swing.JTabbedPane -> {
            val count = root.tabCount
            if (count > 0) {
                var bases = root.getClientProperty(I18N_BASE + ".tabs") as? List<*>
                if (bases == null || bases.size != count) bases = (0 until count).map { root.getTitleAt(it) }
                root.putClientProperty(I18N_BASE + ".tabs", bases)
                for (i in 0 until count) {
                    val base = bases[i] as? String ?: continue
                    val translated = I18n.tr(base)
                    if (root.getTitleAt(i) != translated) root.setTitleAt(i, translated)
                }
            }
        }
        is javax.swing.JTable -> {
            val cols = root.columnModel.columnCount
            if (cols > 0) {
                var bases = root.getClientProperty(I18N_BASE + ".cols") as? List<*>
                if (bases == null || bases.size != cols) bases = (0 until cols).map { root.columnModel.getColumn(it).headerValue?.toString() ?: "" }
                root.putClientProperty(I18N_BASE + ".cols", bases)
                for (i in 0 until cols) {
                    val base = bases[i] as? String ?: continue
                    val translated = I18n.tr(base)
                    val col = root.columnModel.getColumn(i)
                    if (col.headerValue?.toString() != translated) col.headerValue = translated
                }
            }
        }
    }
    if (root is java.awt.Container) {
        for (i in 0 until root.componentCount) localizeSwing(root.getComponent(i))
    }
}

private class LanPageGui(private val home: File, private val dataDir: File, private val backend: DesktopBackend) {

    private var frame: JFrame? = null
    private var rootPanel: JPanel? = null
    private var closing = false

    // ---------- sidebar ----------
    private val statusPill = JLabel("○ 已停止")
    private val svcStateLabel = JLabel("○ 已停止")
    private val portalField = JTextField(22)
    private val adminField = JTextField(22)
    private val accountLabel = JLabel("admin")
    private val passField = JPasswordField(13)
    private val showPassToggle = JToggleButton("显示")
    private var pasteOpenBtn: JButton? = null
    private lateinit var hintLabel: JLabel
    private lateinit var startBtn: JButton
    private lateinit var stopBtn: JButton
    private lateinit var restartBtn: JButton

    // ---------- overview ----------
    private val lanRows = JPanel()
    private val overviewModel = object : DefaultTableModel(arrayOf<Any>("站点名称", "访问路径", "入口文件", "访问地址"), 0) {
        override fun isCellEditable(row: Int, column: Int): Boolean = false
    }
    private val overviewTable = JTable(overviewModel)

    // ---------- sites ----------
    private val sitesModel = object : DefaultTableModel(arrayOf<Any>("站点名称", "访问路径", "入口文件", "访问地址", "文件目录"), 0) {
        override fun isCellEditable(row: Int, column: Int): Boolean = false
    }
    private val siteTable = JTable(sitesModel)

    // ---------- settings ----------
    private val portSpinner = JSpinner(SpinnerNumberModel(80, 1, 65535, 1))
    private val bindCombo = JComboBox<String>()
    private val titleField = JTextField(26)
    private val subtitleField = JTextField(26)
    private val httpsCheck = JCheckBox("同时开启 HTTPS（自签名证书）")
    private val httpsPortSpinner = JSpinner(SpinnerNumberModel(8443, 1024, 65535, 1))
    private val settingsMsg = JLabel(" ")
    private var bindChoices: List<Pair<String, String>> = emptyList()

    // ---------- deploy ----------
    private val deployProviderCombo = JComboBox(listOf("GitHub Pages（用户名.github.io/仓库名/）", "Cloudflare Pages（*.pages.dev）", "Netlify（*.netlify.app）").toTypedArray<String>())
    private val deployTokenField = JPasswordField(28)
    private val deployAccountField = JTextField(22)
    private val deployAccountsArea = JTextArea(4, 30)
    private val deploySiteCombo = JComboBox<String>()
    private val deployTargetField = JTextField(18)
    private val deployPrivateCheck = JCheckBox("部署为私有仓库（仅 GitHub；Pages 在私有仓库通常需要付费套餐）")
    private val deployMessageField = JTextField(22)
    private val deployRunBtn = JButton("一键上传并部署")
    private val deployProgress = JTextArea(4, 30)
    private val deployStatusLabel = JLabel(" ")
    private val deployLinkField = JTextField(30)
    private val deployHistoryArea = JTextArea(5, 30)
    private var deploySiteIds: List<String> = emptyList()

    // ---------- logs ----------
    private val logArea = JTextArea(12, 60)

    // ---------- state ----------
    private var running = false
    private var primaryIp: String? = null
    private var portalUrl = ""
    private var adminUrl = ""
    private var passVisible = false
    private var sitesCache: List<Site> = emptyList()
    private val deployTimeFmt = SimpleDateFormat("MM-dd HH:mm", Locale.ROOT)

    // ======================================================================
    // 构建界面
    // ======================================================================

    fun show() {
        val f = JFrame("轻页 LanPage ${platformLabel()} · 桌面控制台  v${DesktopBackend.APP_VERSION}")
        frame = f
        f.defaultCloseOperation = JFrame.DO_NOTHING_ON_CLOSE
        f.minimumSize = Dimension(1000, 680)
        f.size = Dimension(1240, 800)
        f.setLocationRelativeTo(null)
        f.addWindowListener(object : WindowAdapter() {
            override fun windowClosing(e: WindowEvent?) = exitApp()
        })
        val root = JPanel(BorderLayout())
        root.background = G_BG
        rootPanel = root
        f.contentPane = root
        root.add(buildHeader(), BorderLayout.NORTH)

        val center = JPanel(BorderLayout())
        center.background = G_BG
        center.add(buildSidebar(), BorderLayout.WEST)
        center.add(buildTabs(), BorderLayout.CENTER)
        root.add(center, BorderLayout.CENTER)

        val statusBar = JLabel("  数据目录：${dataDir.absolutePath}    ·    网站目录：${File(home, "网站").absolutePath}")
        statusBar.font = gfont(11)
        statusBar.foreground = G_MUTED
        statusBar.border = EmptyBorder(4, 8, 6, 8)
        statusBar.background = G_BG
        statusBar.isOpaque = true
        root.add(statusBar, BorderLayout.SOUTH)

        backend.onRestarted = {
            try {
                writeRunState(dataDir, backend)
            } catch (_: Throwable) {
            }
            SwingUtilities.invokeLater {
                settingsMsg.foreground = G_GREEN
                settingsMsg.text = "✓ 已保存并按新设置重启完成"
                log("↻ 服务已按新设置重启")
                refreshAll()
            }
        }
        Runtime.getRuntime().addShutdownHook(Thread {
            try {
                clearRunState(dataDir)
                backend.stopServers()
                backend.flush()
            } catch (_: Throwable) {
            }
        })

        passField.echoChar = '•'
        passField.isEditable = false
        passField.background = G_WHITE

        refreshAll()
        loadSettingsForm()
        f.isVisible = true
        localizeSwing(root)
        log("轻页 LanPage ${platformLabel()} ${DesktopBackend.APP_VERSION} 已启动（图形界面）。数据目录：${dataDir.absolutePath}")
        log("窗口保持打开即服务可用；关闭窗口会停止服务并退出。")
    }

    private fun buildHeader(): JPanel {
        val p = JPanel(BorderLayout())
        p.background = G_GREEN
        p.border = EmptyBorder(14, 20, 14, 20)
        val left = JPanel()
        left.isOpaque = false
        left.layout = BoxLayout(left, BoxLayout.Y_AXIS)
        val t = JLabel("轻页 LanPage")
        t.font = gfont(22, Font.BOLD)
        t.foreground = G_WHITE
        t.alignmentX = 0f
        val s = JLabel("局域网静态网站 · 桌面控制台    ${platformLabel()} v${DesktopBackend.APP_VERSION}    ·    与手机版同一套后台")
        s.font = gfont(12)
        s.foreground = Color(0xC9, 0xE2, 0xD5)
        s.alignmentX = 0f
        left.add(t)
        left.add(Box.createVerticalStrut(3))
        left.add(s)
        p.add(left, BorderLayout.WEST)

        statusPill.font = gfont(13, Font.BOLD)
        statusPill.isOpaque = true
        statusPill.border = EmptyBorder(7, 16, 7, 16)
        statusPill.horizontalAlignment = SwingConstants.CENTER
        statusPill.background = Color(0xE9, 0xE4, 0xD8)
        statusPill.foreground = G_MUTED
        val right = JPanel(BorderLayout())
        right.isOpaque = false
        right.add(statusPill, BorderLayout.CENTER)
        p.add(right, BorderLayout.EAST)
        return p
    }

    // ------------------------------ 侧栏 ------------------------------

    private fun caption(text: String): JLabel {
        val l = JLabel(text)
        l.font = gfont(11, Font.BOLD)
        l.foreground = G_MUTED
        l.alignmentX = 0f
        return l
    }

    private fun hline(vararg comps: Component): JPanel {
        // 输入框 + 按钮：输入框占满剩余宽度，按钮固定靠右，避免窄侧栏里按钮被裁掉
        if (comps.size >= 2 && comps[0] is JTextField) {
            val p = JPanel(BorderLayout(6, 0))
            p.isOpaque = false
            p.alignmentX = 0f
            p.maximumSize = Dimension(10000, 34)
            p.add(comps[0], BorderLayout.CENTER)
            val btns = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0))
            btns.isOpaque = false
            for (i in 1 until comps.size) btns.add(comps[i])
            p.add(btns, BorderLayout.EAST)
            return p
        }
        val p = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0))
        p.isOpaque = false
        p.alignmentX = 0f
        p.maximumSize = Dimension(10000, 36)
        for (c in comps) p.add(c)
        return p
    }

    private fun smallBtn(text: String, onClick: () -> Unit): JButton {
        val b = JButton(text)
        b.font = gfont(12)
        b.margin = Insets(4, 9, 4, 9)
        b.isFocusPainted = false
        b.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        b.addActionListener { onClick() }
        return b
    }

    private fun buildSidebar(): JPanel {
        val inner = JPanel()
        inner.layout = BoxLayout(inner, BoxLayout.Y_AXIS)
        inner.background = G_BG
        inner.border = EmptyBorder(14, 14, 12, 8)

        val card = JPanel()
        card.layout = BoxLayout(card, BoxLayout.Y_AXIS)
        card.background = G_CARD
        card.border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(G_BORDER), EmptyBorder(12, 14, 14, 14))
        card.alignmentX = 0f

        // 服务状态
        svcStateLabel.font = gfont(14, Font.BOLD)
        svcStateLabel.foreground = G_MUTED
        val svcRow = JPanel(BorderLayout())
        svcRow.isOpaque = false
        svcRow.alignmentX = 0f
        svcRow.maximumSize = Dimension(10000, 26)
        val svcCap = JLabel("服务状态")
        svcCap.font = gfont(12, Font.BOLD)
        svcCap.foreground = G_INK
        svcRow.add(svcCap, BorderLayout.WEST)
        val svcRight = JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0))
        svcRight.isOpaque = false
        svcRight.add(svcStateLabel)
        svcRow.add(svcRight, BorderLayout.EAST)
        card.add(svcRow)
        card.add(Box.createVerticalStrut(6))

        // 门户地址
        card.add(caption("站点门户（手机浏览器输入这个）"))
        styleUrlField(portalField)
        card.add(hline(portalField, smallBtn("复制") { copyToClipboard(portalField.text); toast("门户地址已复制") }))
        card.add(Box.createVerticalStrut(6))

        // 后台地址
        card.add(caption("管理后台"))
        styleUrlField(adminField)
        card.add(hline(adminField, smallBtn("打开") { if (adminField.text.startsWith("http")) openBrowser(adminField.text) else toast("请先启动服务") }))
        card.add(Box.createVerticalStrut(8))

        // 账号
        card.add(caption("管理员账号"))
        accountLabel.font = gfont(14, Font.BOLD)
        accountLabel.foreground = G_INK
        card.add(hline(accountLabel, smallBtn("复制账号") { copyToClipboard(accountLabel.text); toast("账号已复制") }))
        card.add(Box.createVerticalStrut(6))

        // 密码
        card.add(caption("管理员密码（登录后台用，保存在 管理员密码.txt）"))
        passField.font = gfont(14, Font.BOLD)
        passField.foreground = G_GREEN
        passField.isOpaque = true
        passField.border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(G_BORDER), EmptyBorder(3, 6, 3, 6))
        passField.toolTipText = "后台登录密码"
        passField.preferredSize = Dimension(150, 30)
        passField.minimumSize = Dimension(70, 30)
        showPassToggle.font = gfont(12)
        showPassToggle.isFocusPainted = false
        showPassToggle.addActionListener {
            passVisible = showPassToggle.isSelected
            passField.echoChar = if (passVisible) '\u0000' else '•'
            showPassToggle.text = if (passVisible) "隐藏" else "显示"
        }
        card.add(hline(passField, showPassToggle, smallBtn("复制密码") {
            val c = backend.credentials()
            copyToClipboard(c.pass)
            toast("密码已复制到剪贴板，粘贴（Ctrl+V）即可")
        }))
        card.add(Box.createVerticalStrut(8))

        // 复制密码并打开后台
        val pOpen = JButton("复制密码并打开后台 →")
        pOpen.font = gfont(14, Font.BOLD)
        pOpen.isFocusPainted = false
        pOpen.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        pOpen.alignmentX = 0f
        pOpen.maximumSize = Dimension(10000, 42)
        pOpen.addActionListener { copyPasswordAndOpenAdmin() }
        pasteOpenBtn = pOpen
        card.add(pOpen)
        card.add(Box.createVerticalStrut(6))

        hintLabel = JLabel(
            "<html><body style='width:380px'>点它会把后台密码复制到剪贴板，并用默认浏览器打开管理后台登录页。" +
                "登录时请自己点一下「密码」输入框 → 粘贴（Ctrl+V）→ 点登录，<b>不会自动填充</b>。</body></html>"
        )
        hintLabel.font = gfont(11)
        hintLabel.foreground = G_MUTED
        hintLabel.alignmentX = 0f
        card.add(hintLabel)
        card.add(Box.createVerticalStrut(10))

        // 控制按钮
        startBtn = JButton("启动服务")
        stopBtn = JButton("停止服务")
        restartBtn = JButton("重启")
        for (b in listOf(startBtn, stopBtn, restartBtn)) {
            b.font = gfont(13, Font.BOLD)
            b.isFocusPainted = false
            b.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        }
        startBtn.addActionListener { startService() }
        stopBtn.addActionListener { stopService() }
        restartBtn.addActionListener { restartService() }
        val ctl = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0))
        ctl.isOpaque = false
        ctl.alignmentX = 0f
        ctl.maximumSize = Dimension(10000, 40)
        ctl.add(startBtn)
        ctl.add(stopBtn)
        ctl.add(restartBtn)
        card.add(ctl)
        inner.add(card)
        inner.add(Box.createVerticalStrut(8))

        val tip = JLabel("<html><body style='width:380px'>· 关闭窗口会停止服务并退出。<br>· 站点来自程序旁的「网站」文件夹（每个子文件夹一个站点），也可以在「站点」页从任意文件夹导入。</body></html>")
        tip.font = gfont(11)
        tip.foreground = G_MUTED
        tip.alignmentX = 0f
        inner.add(tip)
        inner.add(Box.createVerticalGlue())

        // 宽度回报 0：让 JViewport 把内容宽度强制拉伸为滚动区宽度，避免内容按 preferred 宽度溢出被裁掉
        val wrap = object : JPanel(BorderLayout()) {
            override fun getPreferredSize(): Dimension {
                val d = super.getPreferredSize()
                return Dimension(0, d.height)
            }
        }
        wrap.background = G_BG
        wrap.add(inner, BorderLayout.NORTH)
        val scroll = JScrollPane(wrap, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER)
        scroll.border = null
        scroll.preferredSize = Dimension(500, 100)
        scroll.viewport.background = G_BG
        scroll.background = G_BG
        val holder = JPanel(BorderLayout())
        holder.background = G_BG
        holder.add(scroll, BorderLayout.CENTER)
        return holder
    }

    private fun styleUrlField(f: JTextField) {
        f.isEditable = false
        f.font = gfont(13, Font.BOLD)
        f.foreground = G_GREEN
        f.background = G_WHITE
        f.border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(G_BORDER), EmptyBorder(4, 8, 4, 8))
        f.preferredSize = Dimension(190, 30)
        f.minimumSize = Dimension(80, 30)
        f.cursor = Cursor.getPredefinedCursor(Cursor.TEXT_CURSOR)
    }

    // ------------------------------ 标签页 ------------------------------

    private fun buildTabs(): JTabbedPane {
        val tabs = JTabbedPane()
        tabs.font = gfont(13, Font.BOLD)
        tabs.addTab("概览", buildOverviewTab())
        tabs.addTab("站点", buildSitesTab())
        tabs.addTab("设置", buildSettingsTab())
        tabs.addTab("一键部署", buildDeployTab())
        tabs.addTab("日志", buildLogTab())
        tabs.addChangeListener {
            when (tabs.selectedIndex) {
                2 -> loadSettingsForm()
                3 -> {
                    refreshDeployPanel()
                    refreshDeploySiteCombo()
                }
            }
        }
        return tabs
    }

    private fun sectionTitle(text: String): JLabel {
        val l = JLabel(text)
        l.font = gfont(13, Font.BOLD)
        l.foreground = G_GREEN
        l.border = EmptyBorder(0, 2, 2, 0)
        return l
    }

    private fun styleTable(t: JTable) {
        t.font = gfont(13)
        t.rowHeight = 30
        t.setShowGrid(false)
        t.setShowHorizontalLines(true)
        t.gridColor = G_BORDER
        t.background = G_CARD
        t.foreground = G_INK
        t.selectionBackground = G_GREEN_SOFT
        t.selectionForeground = G_INK
        t.tableHeader.font = gfont(12, Font.BOLD)
        t.tableHeader.background = G_BG
        t.tableHeader.foreground = G_MUTED
        t.setFillsViewportHeight(true)
        t.selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION
    }

    private fun buildOverviewTab(): Component {
        val p = JPanel(BorderLayout(0, 12))
        p.background = G_BG
        p.border = EmptyBorder(14, 14, 12, 12)

        val top = JPanel(BorderLayout(0, 6))
        top.isOpaque = false
        top.add(sectionTitle("局域网访问地址（同一 Wi-Fi / 局域网内，用手机、平板、其他电脑的浏览器打开）"), BorderLayout.NORTH)
        lanRows.layout = BoxLayout(lanRows, BoxLayout.Y_AXIS)
        lanRows.isOpaque = false
        val lanScroll = JScrollPane(lanRows, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER)
        lanScroll.preferredSize = Dimension(600, 190)
        lanScroll.border = null
        lanScroll.viewport.background = G_BG
        lanScroll.background = G_BG
        top.add(lanScroll, BorderLayout.CENTER)
        val quick = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0))
        quick.isOpaque = false
        quick.add(smallBtn("刷新") { refreshAll(); toast("已刷新") })
        quick.add(smallBtn("打开网站文件夹") { openFolder(File(home, "网站")) })
        quick.add(smallBtn("打开数据目录") { openFolder(dataDir) })
        top.add(quick, BorderLayout.SOUTH)
        p.add(top, BorderLayout.NORTH)

        val mid = JPanel(BorderLayout(0, 6))
        mid.isOpaque = false
        mid.add(sectionTitle("已导入站点（双击某一行用浏览器打开；更多操作在「站点」页）"), BorderLayout.NORTH)
        styleTable(overviewTable)
        overviewTable.columnModel.getColumn(0).preferredWidth = 170
        overviewTable.columnModel.getColumn(1).preferredWidth = 100
        overviewTable.columnModel.getColumn(2).preferredWidth = 130
        overviewTable.columnModel.getColumn(3).preferredWidth = 260
        overviewTable.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2) openSiteByRow(overviewTable.selectedRow)
            }
        })
        mid.add(JScrollPane(overviewTable), BorderLayout.CENTER)
        p.add(mid, BorderLayout.CENTER)
        return p
    }

    private fun buildSitesTab(): Component {
        val p = JPanel(BorderLayout(0, 8))
        p.background = G_BG
        p.border = EmptyBorder(14, 14, 12, 12)

        val bar = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0))
        bar.isOpaque = false
        bar.add(smallBtn("＋ 导入网站文件夹…") { importFolderDialog() })
        bar.add(smallBtn("重新扫描「网站」目录") { rescanSites() })
        bar.add(smallBtn("打开网站文件夹") { openFolder(File(home, "网站")) })
        bar.add(smallBtn("打开数据目录") { openFolder(dataDir) })
        bar.add(smallBtn("刷新") { refreshAll() })
        p.add(bar, BorderLayout.NORTH)

        styleTable(siteTable)
        siteTable.columnModel.getColumn(0).preferredWidth = 150
        siteTable.columnModel.getColumn(1).preferredWidth = 90
        siteTable.columnModel.getColumn(2).preferredWidth = 120
        siteTable.columnModel.getColumn(3).preferredWidth = 230
        siteTable.columnModel.getColumn(4).preferredWidth = 220
        siteTable.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2) openSiteByRow(siteTable.selectedRow)
            }
        })
        p.add(JScrollPane(siteTable), BorderLayout.CENTER)

        val bottom = JPanel(BorderLayout(0, 4))
        bottom.isOpaque = false
        val actions = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0))
        actions.isOpaque = false
        actions.add(smallBtn("打开选中站点") { openSiteByRow(siteTable.selectedRow) })
        actions.add(smallBtn("复制选中站点链接") {
            val s = sitesCache.getOrNull(siteTable.selectedRow)
            if (s == null) toast("请先在列表里选中一个站点") else {
                copyToClipboard(siteUrlFor(s))
                toast("已复制：${siteUrlFor(s)}")
            }
        })
        actions.add(smallBtn("删除选中站点") { deleteSelectedSite() })
        bottom.add(actions, BorderLayout.WEST)
        val hint = JLabel(
            "<html>把含 index.html 的网站文件夹放进程序旁的「网站」目录，再点「重新扫描」即可导入 / 同步更新。" +
                "删除站点只移除轻页里的副本与记录，不会删除源文件夹；来自「网站」目录的站点删除后不会再次自动导入。</html>"
        )
        hint.font = gfont(11)
        hint.foreground = G_MUTED
        bottom.add(hint, BorderLayout.CENTER)
        p.add(bottom, BorderLayout.SOUTH)
        return p
    }

    private fun spinnerCols(sp: JSpinner, cols: Int) {
        sp.preferredSize = Dimension(cols * 12 + 40, 30)
        try {
            (sp.editor as JSpinner.DefaultEditor).textField.columns = cols
        } catch (_: Throwable) {
        }
    }

    private fun buildSettingsTab(): Component {
        val p = JPanel(BorderLayout(0, 8))
        p.background = G_BG
        p.border = EmptyBorder(14, 14, 12, 12)

        val title = sectionTitle("常用设置（保存后：服务在运行会自动按新设置重启；未运行则下次启动生效）")
        p.add(title, BorderLayout.NORTH)

        val form = JPanel(GridBagLayout())
        form.background = G_CARD
        form.border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(G_BORDER), EmptyBorder(16, 18, 16, 18))
        val gbc = GridBagConstraints()
        gbc.insets = Insets(7, 6, 7, 6)
        gbc.anchor = GridBagConstraints.WEST
        var row = 0

        fun addRow(label: String, comp: Component, hint: String? = null) {
            gbc.gridx = 0
            gbc.gridy = row
            gbc.weightx = 0.0
            gbc.fill = GridBagConstraints.NONE
            val l = JLabel(label)
            l.font = gfont(13, Font.BOLD)
            l.foreground = G_INK
            form.add(l, gbc)
            gbc.gridx = 1
            gbc.weightx = 1.0
            gbc.fill = GridBagConstraints.HORIZONTAL
            form.add(comp, gbc)
            if (hint != null) {
                gbc.gridx = 2
                gbc.weightx = 0.0
                gbc.fill = GridBagConstraints.NONE
                val h = JLabel(hint)
                h.font = gfont(11)
                h.foreground = G_MUTED
                form.add(h, gbc)
            }
            row++
        }

        val langCombo = JComboBox(I18n.LANGUAGES.map { it.nativeName }.toTypedArray())
        langCombo.font = gfont(13)
        langCombo.selectedIndex = I18n.LANGUAGES.indexOfFirst { it.code == I18n.current().code }.coerceAtLeast(0)
        langCombo.addActionListener {
            val chosen = I18n.LANGUAGES.getOrNull(langCombo.selectedIndex) ?: return@addActionListener
            if (chosen.code != I18n.current().code) {
                I18n.setLanguage(chosen.code)
                try { File(dataDir, "language.txt").writeText(chosen.code, Charsets.UTF_8) } catch (_: Throwable) {}
                rootPanel?.let { localizeSwing(it) }
                refreshAll()
            }
        }
        addRow("语言", langCombo, "支持 22 种语言 · 22 languages")

        spinnerCols(portSpinner, 6)
        addRow("监听端口", portSpinner, "默认 80：别人直接输入 http://电脑IP 就能访问，不用输端口号")
        bindCombo.font = gfont(13)
        addRow("监听 IP", bindCombo, "一般选「自动」即可")
        titleField.font = gfont(13)
        addRow("门户标题", titleField)
        subtitleField.font = gfont(13)
        addRow("门户副标题", subtitleField)
        spinnerCols(httpsPortSpinner, 6)
        val httpsRow = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0))
        httpsRow.isOpaque = false
        httpsRow.add(httpsCheck)
        val hpLabel = JLabel("HTTPS 端口")
        hpLabel.font = gfont(12)
        hpLabel.foreground = G_MUTED
        httpsRow.add(hpLabel)
        httpsRow.add(httpsPortSpinner)
        addRow("本地 HTTPS", httpsRow, "自签名证书，首次开启会生成 CA")

        val btnRow = JPanel(FlowLayout(FlowLayout.LEFT, 10, 0))
        btnRow.isOpaque = false
        val saveBtn = JButton("保存设置")
        saveBtn.font = gfont(13, Font.BOLD)
        saveBtn.isFocusPainted = false
        saveBtn.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        saveBtn.addActionListener { saveSettings() }
        btnRow.add(saveBtn)
        btnRow.add(smallBtn("在浏览器打开管理后台「设置」（访问控制 / DNS / 主题 / 备份等高级项）") {
            val url = adminUrl.ifEmpty { if (running) "http://127.0.0.1${portSuffix(backend.runningConfig?.port ?: 80)}/admin/" else "" }
            if (url.isEmpty()) toast("请先启动服务，再打开管理后台") else openBrowser(url)
        })
        settingsMsg.font = gfont(12, Font.BOLD)
        settingsMsg.foreground = G_GREEN
        btnRow.add(settingsMsg)
        gbc.gridx = 0
        gbc.gridy = row
        gbc.gridwidth = 3
        gbc.fill = GridBagConstraints.HORIZONTAL
        gbc.weightx = 1.0
        form.add(btnRow, gbc)
        row++
        gbc.gridwidth = 1

        val wrap = JPanel(BorderLayout())
        wrap.background = G_BG
        wrap.border = EmptyBorder(0, 0, 0, 0)
        val formHolder = JPanel(BorderLayout())
        formHolder.background = G_BG
        formHolder.add(form, BorderLayout.NORTH)
        wrap.add(formHolder, BorderLayout.NORTH)

        val paths = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0))
        paths.isOpaque = false
        paths.add(smallBtn("打开网站文件夹") { openFolder(File(home, "网站")) })
        paths.add(smallBtn("打开数据目录") { openFolder(dataDir) })
        paths.add(smallBtn(LegalNotices.LINK_KEY) { showDisclaimerDialog() })
        val pathInfo = JLabel(" 数据：${dataDir.absolutePath}")
        pathInfo.font = gfont(11)
        pathInfo.foreground = G_MUTED
        val south = JPanel(BorderLayout(0, 4))
        south.isOpaque = false
        south.add(paths, BorderLayout.NORTH)
        south.add(pathInfo, BorderLayout.SOUTH)
        p.add(wrap, BorderLayout.CENTER)
        p.add(south, BorderLayout.SOUTH)
        return p
    }

    private fun card(title: String, body: Component): JPanel {
        val c = JPanel(BorderLayout(0, 8))
        c.background = G_CARD
        c.border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(G_BORDER), EmptyBorder(12, 14, 12, 14))
        c.alignmentX = 0f
        val t = JLabel(title)
        t.font = gfont(13, Font.BOLD)
        t.foreground = G_GREEN
        c.add(t, BorderLayout.NORTH)
        c.add(body, BorderLayout.CENTER)
        return c
    }

    private fun buildDeployTab(): Component {
        val content = JPanel()
        content.layout = BoxLayout(content, BoxLayout.Y_AXIS)
        content.background = G_BG
        content.border = EmptyBorder(12, 12, 12, 10)

        // -------- ① 连接部署账号 --------
        val body1 = JPanel(GridBagLayout())
        body1.isOpaque = false
        val g1 = GridBagConstraints()
        g1.insets = Insets(4, 4, 4, 4)
        g1.anchor = GridBagConstraints.WEST
        g1.fill = GridBagConstraints.HORIZONTAL
        g1.gridx = 0; g1.gridy = 0; g1.weightx = 0.0
        val l1 = JLabel("部署平台")
        l1.font = gfont(13, Font.BOLD)
        body1.add(l1, g1)
        g1.gridx = 1; g1.weightx = 1.0
        deployProviderCombo.font = gfont(13)
        deployProviderCombo.addActionListener { updateDeployAccountHint() }
        body1.add(deployProviderCombo, g1)
        g1.gridx = 0; g1.gridy = 1; g1.weightx = 0.0
        val l2 = JLabel("访问令牌")
        l2.font = gfont(13, Font.BOLD)
        body1.add(l2, g1)
        g1.gridx = 1; g1.weightx = 1.0
        deployTokenField.font = gfont(13)
        deployTokenField.toolTipText = "GitHub：ghp_… 或 github_pat_…（需 repo 权限）；Cloudflare：API 令牌；Netlify：Personal Access Token"
        body1.add(deployTokenField, g1)
        g1.gridx = 0; g1.gridy = 2; g1.weightx = 0.0
        val l3 = JLabel("账户 ID")
        l3.font = gfont(13, Font.BOLD)
        body1.add(l3, g1)
        g1.gridx = 1; g1.weightx = 1.0
        deployAccountField.font = gfont(13)
        body1.add(deployAccountField, g1)
        g1.gridx = 0; g1.gridy = 3; g1.gridwidth = 2
        val btns1 = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0))
        btns1.isOpaque = false
        btns1.add(smallBtn("验证并连接") { connectDeployAccount() })
        btns1.add(smallBtn("断开当前平台账号") { disconnectDeployAccount() })
        btns1.add(smallBtn("打开令牌生成页") { openTokenPage() })
        body1.add(btns1, g1)
        g1.gridy = 4
        val hint1 = JLabel("<html>GitHub 需要带 <b>repo</b> 权限的 Personal Access Token（令牌仅保存在本机 数据目录\\deploy，不会回显）。<br>Cloudflare 需要 <b>Account → Cloudflare Pages → Edit</b> 权限的 API 令牌；账户 ID 留空会自动取第一个账户。</html>")
        hint1.font = gfont(11)
        hint1.foreground = G_MUTED
        body1.add(hint1, g1)
        g1.gridy = 5
        deployAccountsArea.isEditable = false
        deployAccountsArea.font = gfont(12)
        deployAccountsArea.background = G_CARD
        deployAccountsArea.foreground = G_INK
        deployAccountsArea.border = EmptyBorder(4, 4, 4, 4)
        body1.add(deployAccountsArea, g1)
        val card1 = card("① 连接部署账号（公网一键部署，和手机版同一套功能）", body1)
        content.add(card1)
        content.add(Box.createVerticalStrut(10))

        // -------- ② 部署站点 --------
        val body2 = JPanel(GridBagLayout())
        body2.isOpaque = false
        val g2 = GridBagConstraints()
        g2.insets = Insets(4, 4, 4, 4)
        g2.anchor = GridBagConstraints.WEST
        g2.fill = GridBagConstraints.HORIZONTAL
        g2.gridx = 0; g2.gridy = 0; g2.weightx = 0.0
        body2.add(JLabel("选择站点").apply { font = gfont(13, Font.BOLD) }, g2)
        g2.gridx = 1; g2.weightx = 1.0
        deploySiteCombo.font = gfont(13)
        body2.add(deploySiteCombo, g2)
        g2.gridx = 0; g2.gridy = 1; g2.weightx = 0.0
        body2.add(JLabel("仓库 / 项目名").apply { font = gfont(13, Font.BOLD) }, g2)
        g2.gridx = 1; g2.weightx = 1.0
        deployTargetField.font = gfont(13)
        body2.add(deployTargetField, g2)
        g2.gridx = 1; g2.gridy = 2
        val hint2 = JLabel("留空默认用 <站点路径>-site；同名轻页仓库会更新为新版本，不会覆盖别人的仓库。")
        hint2.font = gfont(11)
        hint2.foreground = G_MUTED
        body2.add(hint2, g2)
        g2.gridx = 1; g2.gridy = 3
        deployPrivateCheck.isOpaque = false
        deployPrivateCheck.font = gfont(12)
        body2.add(deployPrivateCheck, g2)
        g2.gridx = 0; g2.gridy = 4; g2.weightx = 0.0
        body2.add(JLabel("提交说明").apply { font = gfont(13, Font.BOLD) }, g2)
        g2.gridx = 1; g2.weightx = 1.0
        deployMessageField.font = gfont(13)
        body2.add(deployMessageField, g2)
        g2.gridx = 0; g2.gridy = 5; g2.gridwidth = 2
        val runRow = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0))
        runRow.isOpaque = false
        deployRunBtn.font = gfont(14, Font.BOLD)
        deployRunBtn.isFocusPainted = false
        deployRunBtn.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        deployRunBtn.addActionListener { runDeploy() }
        runRow.add(deployRunBtn)
        deployStatusLabel.font = gfont(12, Font.BOLD)
        deployStatusLabel.foreground = G_GREEN
        runRow.add(deployStatusLabel)
        body2.add(runRow, g2)
        g2.gridy = 6
        deployProgress.isEditable = false
        deployProgress.font = gfont(12)
        deployProgress.background = G_BG
        deployProgress.foreground = G_INK
        deployProgress.border = EmptyBorder(4, 6, 4, 6)
        body2.add(JScrollPane(deployProgress), g2)
        g2.gridy = 7
        val linkRow = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0))
        linkRow.isOpaque = false
        deployLinkField.font = gfont(13, Font.BOLD)
        deployLinkField.foreground = G_GREEN
        deployLinkField.background = G_WHITE
        deployLinkField.preferredSize = Dimension(380, 30)
        deployLinkField.toolTipText = "部署成功后的公网访问链接"
        linkRow.add(JLabel("公网链接：").apply { font = gfont(13, Font.BOLD) })
        linkRow.add(deployLinkField)
        linkRow.add(smallBtn("复制链接") {
            val u = deployLinkField.text.trim()
            if (u.isEmpty()) toast("还没有部署链接") else {
                copyToClipboard(u); toast("链接已复制：$u")
            }
        })
        linkRow.add(smallBtn("打开站点") {
            val u = deployLinkField.text.trim()
            if (u.startsWith("http")) openBrowser(u) else toast("还没有部署链接")
        })
        body2.add(linkRow, g2)
        val card2 = card("② 上传并部署站点（部署完成后这里会出现公网链接，可复制或打开）", body2)
        content.add(card2)
        content.add(Box.createVerticalStrut(10))

        // -------- ③ 部署记录 --------
        val body3 = JPanel(BorderLayout(0, 4))
        body3.isOpaque = false
        deployHistoryArea.isEditable = false
        deployHistoryArea.font = gfont(12)
        deployHistoryArea.background = G_CARD
        deployHistoryArea.foreground = G_INK
        val hs = JScrollPane(deployHistoryArea)
        hs.preferredSize = Dimension(600, 110)
        body3.add(hs, BorderLayout.CENTER)
        val refreshRow = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0))
        refreshRow.isOpaque = false
        refreshRow.add(smallBtn("刷新部署状态与记录") { refreshDeployPanel(); refreshAll(); toast("已刷新") })
        body3.add(refreshRow, BorderLayout.SOUTH)
        content.add(card("③ 部署记录", body3))
        content.add(Box.createVerticalStrut(8))

        val wrap = JPanel(BorderLayout())
        wrap.background = G_BG
        wrap.add(content, BorderLayout.NORTH)
        updateDeployAccountHint()
        val scroll = JScrollPane(wrap, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER)
        scroll.border = null
        scroll.getVerticalScrollBar().unitIncrement = 16
        scroll.viewport.background = G_BG
        return scroll
    }

    private fun buildLogTab(): Component {
        val p = JPanel(BorderLayout(0, 8))
        p.background = G_BG
        p.border = EmptyBorder(14, 14, 12, 12)
        logArea.isEditable = false
        logArea.font = Font(Font.MONOSPACED, Font.PLAIN, 12)
        logArea.background = G_CARD
        logArea.foreground = G_INK
        logArea.border = EmptyBorder(6, 8, 6, 8)
        p.add(JScrollPane(logArea), BorderLayout.CENTER)
        val bar = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0))
        bar.isOpaque = false
        bar.add(smallBtn("清空日志") { logArea.text = "" })
        bar.add(smallBtn("打开数据目录") { openFolder(dataDir) })
        bar.add(smallBtn("打开日志文件（lanpage-gui.log）") {
            try {
                val f = File(dataDir, "lanpage-gui.log")
                if (!f.exists()) f.writeText("")
                openFolder(dataDir)
            } catch (_: Throwable) {
            }
        })
        val tip = JLabel("  日志同时写入 数据目录\\lanpage-gui.log")
        tip.font = gfont(11)
        tip.foreground = G_MUTED
        bar.add(tip)
        p.add(bar, BorderLayout.SOUTH)
        return p
    }

    // ======================================================================
    // 状态刷新
    // ======================================================================

    private fun refreshAll() {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater { refreshAll() }
            return
        }
        val snap = backend.serverSnapshot()
        running = backend.isRunning()
        val rc = backend.runningConfig
        val port = rc?.port ?: snap.port
        primaryIp = backend.primaryLanIp()
        portalUrl = primaryIp?.let { urlFor(it, port, "/") } ?: ""
        adminUrl = primaryIp?.let { urlFor(it, port, "/admin/") } ?: ""

        svcStateLabel.text = if (running) "● 运行中" else "○ 已停止"
        svcStateLabel.foreground = if (running) G_GREEN else G_MUTED
        statusPill.text = if (running) "● 运行中   ·   ${if (snap.httpsEnabled) "HTTPS + " else ""}端口 $port" else "○ 已停止"
        statusPill.background = if (running) G_GREEN_SOFT else Color(0xE9, 0xE4, 0xD8)
        statusPill.foreground = if (running) G_GREEN else G_MUTED

        portalField.text = when {
            portalUrl.isNotEmpty() -> portalUrl
            running -> "http://127.0.0.1${portSuffix(port)}/"
            else -> "未检测到局域网网卡"
        }
        adminField.text = when {
            adminUrl.isNotEmpty() -> adminUrl
            running -> "http://127.0.0.1${portSuffix(port)}/admin/"
            else -> "未检测到局域网网卡"
        }
        startBtn.isEnabled = !running
        stopBtn.isEnabled = running
        restartBtn.isEnabled = running

        val creds = backend.credentials()
        accountLabel.text = creds.user
        passField.text = creds.pass

        sitesCache = backend.sitesSnapshot()
        rebuildSiteModels(port)
        rebuildLanRows(snap, port)
        refreshDeployPanel()
        refreshDeploySiteCombo()
        rootPanel?.let { localizeSwing(it) }
    }

    private fun siteUrlFor(s: Site): String {
        val snap = backend.serverSnapshot()
        val port = backend.runningConfig?.port ?: snap.port
        val ip = primaryIp ?: "127.0.0.1"
        return urlFor(ip, port, "/${s.slug}/")
    }

    private fun rebuildSiteModels(port: Int) {
        overviewModel.rowCount = 0
        sitesModel.rowCount = 0
        val ip = primaryIp ?: "127.0.0.1"
        for (s in sitesCache) {
            val link = urlFor(ip, port, "/${s.slug}/")
            val entry = s.entry ?: "自动（index.html）"
            overviewModel.addRow(arrayOf<Any>(s.title, "/${s.slug}/", entry, link))
            sitesModel.addRow(arrayOf<Any>(s.title, "/${s.slug}/", entry, link, File(backend.sitesDir, s.id).absolutePath))
        }
    }

    private fun rebuildLanRows(snap: AdminServerSnapshot, port: Int) {
        lanRows.removeAll()
        val ifaces = lanInterfaces()
        val primary = primaryIp
        fun addRow(ip: String, name: String, isPrimary: Boolean, isLocal: Boolean) {
            val portal = urlFor(ip, port, "/")
            val row = JPanel(BorderLayout(8, 0))
            row.background = if (isPrimary) G_GREEN_SOFT else G_CARD
            row.border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(if (isPrimary) Color(0xBF, 0xDC, 0xCC) else G_BORDER), EmptyBorder(8, 12, 8, 8))
            row.alignmentX = 0f
            row.maximumSize = Dimension(10000, 46)
            val left = JLabel(if (isPrimary) "★ $ip" else "   $ip")
            left.font = gfont(14, Font.BOLD)
            left.foreground = if (isPrimary) G_GREEN else G_INK
            left.preferredSize = Dimension(150, 28)
            row.add(left, BorderLayout.WEST)
            val midP = JPanel(BorderLayout(6, 0))
            midP.isOpaque = false
            val tag = JLabel(if (isLocal) "仅本机" else if (isPrimary) "$name · 推荐" else name)
            tag.font = gfont(11)
            tag.foreground = G_MUTED
            midP.add(tag, BorderLayout.NORTH)
            val url = JLabel(portal)
            url.font = gfont(14, Font.BOLD)
            url.foreground = G_INK
            midP.add(url, BorderLayout.SOUTH)
            row.add(midP, BorderLayout.CENTER)
            val btnP = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 6))
            btnP.isOpaque = false
            btnP.add(smallBtn("复制") { copyToClipboard(portal); toast("已复制：$portal") })
            btnP.add(smallBtn("打开") { openBrowser(portal) })
            row.add(btnP, BorderLayout.EAST)
            lanRows.add(row)
            lanRows.add(Box.createVerticalStrut(6))
        }
        if (ifaces.isEmpty()) {
            val empty = JLabel("未检测到局域网网卡：请确认电脑已连接 Wi-Fi 或网线，然后点「刷新」。")
            empty.font = gfont(12)
            empty.foreground = G_MUTED
            empty.alignmentX = 0f
            lanRows.add(empty)
            lanRows.add(Box.createVerticalStrut(6))
        }
        val sorted = ifaces.sortedBy { it.ip != primary }
        for (it in sorted) addRow(it.ip, it.name, it.ip == primary, false)
        if (primary == null) {
            // 没有任何局域网网卡时，也展示本机地址
        }
        addRow("127.0.0.1", "localhost", false, true)
        lanRows.revalidate()
        lanRows.repaint()
    }

    private fun refreshDeploySiteCombo() {
        val prevId = deploySiteIds.getOrNull(deploySiteCombo.selectedIndex)
        deploySiteIds = sitesCache.map { it.id }
        val names = sitesCache.map { "${it.title}  (/${it.slug}/)" }
        deploySiteCombo.model = DefaultComboBoxModel(names.toTypedArray())
        val keep = deploySiteIds.indexOf(prevId)
        if (keep >= 0) deploySiteCombo.selectedIndex = keep
    }

    private fun refreshDeployPanel() {
        val m = backend.deployManager()
        if (m == null) {
            deployAccountsArea.text = "部署模块不可用：无法写入数据目录（${dataDir.absolutePath}）。"
            deployHistoryArea.text = ""
            return
        }
        try {
            val sb = StringBuilder()
            for (pv in DeployProviders.ALL) {
                val acc = runCatching { m.account(pv) }.getOrNull()
                if (acc != null) {
                    sb.append("● ${DeployProviders.label(pv)}：已连接 · ${acc.login}")
                    if (acc.name.isNotBlank()) sb.append("（${acc.name}）")
                    if (acc.detail.isNotBlank()) sb.append("  ·  ${acc.detail}")
                    sb.append('\n')
                } else {
                    sb.append("○ ${DeployProviders.label(pv)}：未连接\n")
                }
            }
            deployAccountsArea.text = sb.toString().trimEnd()
            val hist = try {
                m.history()
            } catch (_: Throwable) {
                emptyList<com.lanpage.app.DeployRecord>()
            }
            deployHistoryArea.text = if (hist.isEmpty()) "还没有部署记录。连接平台并部署一次后，这里会记录每次部署的时间、平台、站点、状态和公网链接。"
            else hist.joinToString("\n") { r ->
                "${deployTimeFmt.format(Date(r.ts))}   ${DeployProviders.label(r.provider)}   ${r.title}   [${r.status}]   ${r.url.ifBlank { r.statusText }}"
            }
        } catch (t: Throwable) {
            deployAccountsArea.text = "读取部署状态失败：${t.message ?: t.javaClass.simpleName}"
        }
    }

    private fun updateDeployAccountHint() {
        val idx = deployProviderCombo.selectedIndex
        deployAccountField.isEnabled = idx == 1
        deployAccountField.toolTipText = if (idx == 1) "Cloudflare 账户 ID（留空自动选择第一个账户）" else "仅 Cloudflare Pages 需要填写，可留空"
    }

    // ------------------------------ 设置表单 ------------------------------

    private fun loadSettingsForm() {
        val snap = backend.serverSnapshot()
        val ifaces = try {
            lanInterfaces()
        } catch (_: Throwable) {
            emptyList()
        }
        val choices = ArrayList<Pair<String, String>>()
        choices.add("自动（所有网卡 0.0.0.0，推荐）" to "auto")
        choices.add("仅本机（127.0.0.1，其他设备访问不到）" to "loopback")
        for (i in ifaces) choices.add("指定网卡：${i.name}（${i.ip}）" to "manual:${i.ip}")
        bindChoices = choices
        bindCombo.model = DefaultComboBoxModel(choices.map { it.first }.toTypedArray())
        val idx = when {
            snap.bindMode == "loopback" -> 1
            snap.bindMode == "manual" -> {
                val k = choices.indexOfFirst { it.second == "manual:${snap.manualIp}" }
                if (k >= 0) k else 0
            }
            else -> 0
        }
        bindCombo.selectedIndex = idx
        portSpinner.value = snap.port
        titleField.text = snap.portalTitle
        subtitleField.text = snap.portalSubtitle
        httpsCheck.isSelected = snap.httpsEnabled
        httpsPortSpinner.value = if (snap.httpsPort in 1024..65535) snap.httpsPort else 8443
    }

    private fun showDisclaimerDialog() {
        val area = JTextArea(LegalNotices.dialogText())
        area.isEditable = false
        area.lineWrap = true
        area.wrapStyleWord = true
        area.font = gfont(12)
        area.background = G_CARD
        area.foreground = G_INK
        area.border = EmptyBorder(10, 12, 10, 12)
        val scroll = JScrollPane(area)
        scroll.preferredSize = Dimension(640, 430)
        scroll.border = BorderFactory.createLineBorder(G_BORDER)
        JOptionPane.showMessageDialog(frame, scroll, I18n.tr(LegalNotices.TITLE_KEY), JOptionPane.INFORMATION_MESSAGE)
    }

    private fun saveSettings() {
        val port = (portSpinner.value as? Number)?.toInt() ?: 80
        val choice = bindChoices.getOrNull(bindCombo.selectedIndex)?.second ?: "auto"
        val mode: String
        val manualIp: String
        if (choice.startsWith("manual:")) {
            mode = "manual"
            manualIp = choice.removePrefix("manual:")
        } else {
            mode = choice
            manualIp = ""
        }
        val title = titleField.text.trim()
        val subtitle = subtitleField.text.trim()
        val httpsOn = httpsCheck.isSelected
        val httpsPort = (httpsPortSpinner.value as? Number)?.toInt() ?: 8443

        val snap0 = backend.serverSnapshot()
        settingsMsg.foreground = G_MUTED
        settingsMsg.text = "正在保存…"
        bg {
            var err: String? = null
            val out1 = backend.updateServerSettings(
                port = port, bindMode = mode, manualIp = manualIp, autoStart = snap0.autoStart,
                portalTitle = title, portalSubtitle = subtitle, portalEnabled = snap0.portalEnabled,
                directoryListing = snap0.directoryListing, visitorMode = snap0.visitorMode, logLimit = snap0.logLimit
            )
            if (out1.error != null) {
                err = out1.error
            } else if (httpsOn != snap0.httpsEnabled || httpsPort != snap0.httpsPort) {
                val snap1 = backend.serverSnapshot()
                val out2 = backend.updateAdvancedSettings(advancedFromSnapshot(snap1, httpsOn, httpsPort))
                if (out2.error != null) err = out2.error
            }
            val finalErr = err
            SwingUtilities.invokeLater {
                if (finalErr != null) {
                    settingsMsg.foreground = G_RED
                    settingsMsg.text = "保存失败：$finalErr"
                    log("保存设置失败：$finalErr")
                } else {
                    settingsMsg.foreground = G_GREEN
                    settingsMsg.text = if (backend.isRunning()) "✓ 已保存，服务将按新设置自动重启…" else "✓ 已保存，启动服务后生效"
                    log("设置已保存：端口 $port，监听 $mode${if (manualIp.isNotEmpty()) "（$manualIp）" else ""}，标题「$title」" + if (httpsOn != snap0.httpsEnabled) "，HTTPS ${if (httpsOn) "开启" else "关闭"}" else "")
                    loadSettingsForm()
                    refreshAll()
                }
            }
        }
    }

    // ======================================================================
    // 操作
    // ======================================================================

    private fun bg(work: () -> Unit) {
        Thread {
            try {
                work()
            } catch (t: Throwable) {
                SwingUtilities.invokeLater {
                    log("操作出错：${t.message ?: t.javaClass.simpleName}")
                    toast("操作出错：${t.message ?: t.javaClass.simpleName}")
                }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun startService() {
        if (backend.isRunning()) return
        log("正在启动服务…")
        bg {
            // 与手机版 / 命令行版一致：启动前把程序旁「网站」文件夹里的网站同步导入
            val siteRoot = File(home, "网站").apply { if (!exists()) mkdirs() }
            val synced = try {
                backend.syncSiteSourceFolder(siteRoot)
            } catch (_: Throwable) {
                0
            }
            if (synced > 0) log("已从「网站」目录同步 $synced 个站点")
            val err = backend.restartServers()
            if (err == null) {
                writeRunState(dataDir, backend)
                val b = backend
                val c = b.credentials()
                SwingUtilities.invokeLater {
                    val (_, portal, admin) = primaryUrls(b)
                    log("服务已启动：门户 $portal   后台 $admin")
                    log("管理员账号 ${c.user} · 密码 ${c.pass}")
                    refreshAll()
                }
            } else {
                SwingUtilities.invokeLater {
                    log("启动失败：$err")
                    JOptionPane.showMessageDialog(frame, "启动失败：$err\n\n可以在「设置」里换一个端口（例如 8080）。", "轻页 LanPage", JOptionPane.ERROR_MESSAGE)
                    refreshAll()
                }
            }
        }
    }

    private fun stopService() {
        if (!backend.isRunning()) return
        bg {
            backend.stopServers()
            clearRunState(dataDir)
            backend.flush()
            SwingUtilities.invokeLater {
                log("服务已停止。")
                refreshAll()
            }
        }
    }

    private fun restartService() {
        log("正在重启服务…")
        bg {
            try {
                backend.syncSiteSourceFolder(File(home, "网站").apply { if (!exists()) mkdirs() })
            } catch (_: Throwable) {
            }
            val err = backend.restartServers()
            SwingUtilities.invokeLater {
                if (err == null) {
                    writeRunState(dataDir, backend)
                    log("服务已重启。")
                } else {
                    log("重启失败：$err")
                }
                refreshAll()
            }
        }
    }

    private fun copyPasswordAndOpenAdmin() {
        val c = backend.credentials()
        copyToClipboard(c.pass)
        if (backend.isRunning()) {
            val url = adminUrl.ifEmpty { "http://127.0.0.1${portSuffix(backend.runningConfig?.port ?: 80)}/admin/" }
            openBrowser(url)
            hintLabel.text = "<html><body style='width:380px'><b>密码已复制到剪贴板</b>，并已用浏览器打开管理后台。" +
                "请在登录页<b>自己点一下密码输入框 → 粘贴（Ctrl+V）→ 点登录</b>（不会自动填充）。账号：${c.user}</body></html>"
            log("已复制后台密码并打开管理后台：$url")
            toast("密码已复制，已打开管理后台——请手动粘贴密码登录")
        } else {
            hintLabel.text = "<html><body style='width:380px'>服务还没启动：<b>密码已复制到剪贴板</b>。请先点左侧「启动服务」，再点本按钮打开管理后台。</body></html>"
            log("已复制后台密码（服务未启动，未打开管理后台）")
            toast("密码已复制；请先启动服务")
        }
    }

    private fun openSiteByRow(row: Int) {
        val s = sitesCache.getOrNull(row)
        if (s == null) {
            toast("请先在列表里选中一个站点")
            return
        }
        if (!backend.isRunning()) {
            toast("服务未启动：请先点「启动服务」")
            return
        }
        val url = siteUrlFor(s)
        openBrowser(url)
        log("打开站点：${s.title} → $url")
    }

    private fun importFolderDialog() {
        val chooser = JFileChooser()
        chooser.fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        chooser.dialogTitle = "选择网站文件夹（里面应有 index.html 等文件）"
        chooser.currentDirectory = home
        if (chooser.showOpenDialog(frame) != JFileChooser.APPROVE_OPTION) return
        val folder = chooser.selectedFile ?: return
        if (!folder.isDirectory) return
        val input = JOptionPane.showInputDialog(frame, "站点名称（显示在门户和后台里）：", folder.name)
        if (input == null) return
        val rawName = input.trim().ifEmpty { folder.name }
        bg {
            val key = "abs." + folder.path.lowercase(Locale.ROOT)
            val (site, err) = backend.importSiteFolder(folder, key, rawName, force = false)
            SwingUtilities.invokeLater {
                if (site == null) {
                    log("导入失败：${err ?: "未知错误"}")
                    JOptionPane.showMessageDialog(frame, "导入失败：${err ?: "未知错误"}", "轻页 LanPage", JOptionPane.WARNING_MESSAGE)
                } else {
                    log("已导入 / 同步站点：${site.title} → /${site.slug}/（来源：${folder.absolutePath}）")
                    toast("已导入：${site.title} → /${site.slug}/")
                }
                refreshAll()
            }
        }
    }

    private fun rescanSites() {
        bg {
            val n = backend.syncSiteSourceFolder(File(home, "网站"))
            SwingUtilities.invokeLater {
                log("已扫描「网站」目录：新增 / 更新 $n 个站点")
                toast("已扫描「网站」目录：新增 / 更新 $n 个站点")
                refreshAll()
            }
        }
    }

    private fun deleteSelectedSite() {
        val s = sitesCache.getOrNull(siteTable.selectedRow)
        if (s == null) {
            toast("请先在列表里选中要删除的站点")
            return
        }
        val r = JOptionPane.showConfirmDialog(
            frame,
            "确定删除站点「${s.title}」（/${s.slug}/）吗？\n\n· 只删除轻页里的站点副本与记录，不会删除你的源文件夹。\n· 如果它来自「网站」目录，删除后不会再次自动导入（想恢复可重新用「导入网站文件夹」）。",
            "删除站点", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE
        )
        if (r != JOptionPane.YES_OPTION) return
        bg {
            val err = backend.deleteSite(s.id)
            backend.flush()
            SwingUtilities.invokeLater {
                if (err != null) {
                    log("删除失败：$err")
                    toast("删除失败：$err")
                } else {
                    log("已删除站点：${s.title}（/${s.slug}/）")
                    toast("已删除：${s.title}")
                }
                refreshAll()
            }
        }
    }

    // ------------------------------ 一键部署 ------------------------------

    private fun currentProvider(): String = when (deployProviderCombo.selectedIndex) {
        1 -> DeployProviders.CLOUDFLARE
        2 -> DeployProviders.NETLIFY
        else -> DeployProviders.GITHUB
    }

    private fun openTokenPage() {
        val url = when (currentProvider()) {
            DeployProviders.GITHUB -> "https://github.com/settings/tokens/new?scopes=repo&description=LanPage"
            DeployProviders.CLOUDFLARE -> "https://dash.cloudflare.com/profile/api-tokens"
            else -> "https://app.netlify.com/user/applications#personal-access-tokens"
        }
        openBrowser(url)
    }

    private fun connectDeployAccount() {
        val m = backend.deployManager()
        if (m == null) {
            toast("部署模块不可用")
            return
        }
        val pv = currentProvider()
        val token = String(deployTokenField.password).trim()
        val accountId = deployAccountField.text.trim()
        if (token.isEmpty()) {
            deployStatusLabel.foreground = G_RED
            deployStatusLabel.text = "请先粘贴 ${DeployProviders.label(pv)} 的访问令牌"
            return
        }
        deployStatusLabel.foreground = G_MUTED
        deployStatusLabel.text = "正在验证令牌…"
        log("正在连接 ${DeployProviders.label(pv)} …")
        bg {
            val out = m.connect(pv, token, accountId)
            SwingUtilities.invokeLater {
                if (out.ok) {
                    deployTokenField.text = ""
                    deployStatusLabel.foreground = G_GREEN
                    deployStatusLabel.text = "✓ " + (out.message ?: "已连接 ${DeployProviders.label(pv)}")
                    log("✓ " + (out.message ?: "已连接 ${DeployProviders.label(pv)}"))
                } else {
                    deployStatusLabel.foreground = G_RED
                    deployStatusLabel.text = "✗ " + (out.error ?: "连接失败")
                    log("连接失败（${DeployProviders.label(pv)}）：${out.error ?: "未知错误"}")
                }
                refreshDeployPanel()
            }
        }
    }

    private fun disconnectDeployAccount() {
        val m = backend.deployManager() ?: return
        val pv = currentProvider()
        val acc = m.account(pv)
        if (acc == null) {
            toast("${DeployProviders.label(pv)} 当前未连接")
            return
        }
        val r = JOptionPane.showConfirmDialog(frame, "确定断开 ${DeployProviders.label(pv)} 账号（${acc.login}）吗？\n令牌会从本机删除，已部署的网站不受影响。", "断开部署账号", JOptionPane.YES_NO_OPTION)
        if (r != JOptionPane.YES_OPTION) return
        bg {
            m.disconnect(pv)
            SwingUtilities.invokeLater {
                deployStatusLabel.foreground = G_GREEN
                deployStatusLabel.text = "已断开 ${DeployProviders.label(pv)}"
                log("已断开 ${DeployProviders.label(pv)} 账号")
                refreshDeployPanel()
            }
        }
    }

    private fun runDeploy() {
        val m = backend.deployManager()
        if (m == null) {
            toast("部署模块不可用")
            return
        }
        val idx = deploySiteCombo.selectedIndex
        val siteId = deploySiteIds.getOrNull(idx)
        val site = sitesCache.firstOrNull { it.id == siteId }
        if (site == null) {
            deployStatusLabel.foreground = G_RED
            deployStatusLabel.text = "请先选择一个要部署的站点（还没有站点就先在「站点」页导入）"
            return
        }
        val pv = currentProvider()
        if (m.account(pv) == null) {
            deployStatusLabel.foreground = G_RED
            deployStatusLabel.text = "请先在上方连接 ${DeployProviders.label(pv)} 账号"
            return
        }
        val dir = File(backend.sitesDir, site.id)
        if (!dir.isDirectory) {
            deployStatusLabel.foreground = G_RED
            deployStatusLabel.text = "站点文件目录不存在：${dir.absolutePath}"
            return
        }
        val target = deployTargetField.text.trim()
        val privateRepo = deployPrivateCheck.isSelected
        val msg = deployMessageField.text.trim()
        deployRunBtn.isEnabled = false
        deployProgress.text = ""
        deployStatusLabel.foreground = G_MUTED
        deployStatusLabel.text = "正在部署到 ${DeployProviders.label(pv)}…"
        log("开始部署：${site.title} → ${DeployProviders.label(pv)}${if (target.isNotBlank()) "（$target）" else ""}")
        Thread {
            var outcome: com.lanpage.app.DeployOutcome? = null
            var error: Throwable? = null
            try {
                outcome = m.deploySite(site, FileContent(dir), pv, target, privateRepo, msg) { p ->
                    SwingUtilities.invokeLater {
                        deployProgress.append("· $p\n")
                        deployProgress.caretPosition = deployProgress.document.length
                    }
                }
            } catch (t: Throwable) {
                error = t
            }
            val out = outcome
            val err = error
            SwingUtilities.invokeLater {
                deployRunBtn.isEnabled = true
                if (out != null && out.ok) {
                    val url = out.url ?: ""
                    deployLinkField.text = url
                    deployStatusLabel.foreground = G_GREEN
                    deployStatusLabel.text = "✓ " + (out.message ?: "部署成功")
                    log("✓ " + (out.message ?: "部署成功") + if (url.isNotBlank()) "  公网链接：$url" else "")
                } else {
                    val why = out?.error ?: err?.message ?: "未知错误"
                    deployStatusLabel.foreground = G_RED
                    deployStatusLabel.text = "✗ 部署失败：$why"
                    log("部署失败：$why")
                }
                refreshDeployPanel()
                refreshAll()
            }
        }.apply { isDaemon = true }.start()
    }

    // ------------------------------ 小工具 ------------------------------

    private fun copyToClipboard(text: String) {
        try {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
        } catch (_: Throwable) {
        }
    }

    private fun toast(msg: String) {
        hintLabel.text = "<html><body style='width:380px'>$msg</body></html>"
    }

    private fun log(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date())
        val line = "[$ts] $msg\n"
        try {
            FileOutputStream(File(dataDir, "lanpage-gui.log"), true).use { it.write(line.toByteArray(Charsets.UTF_8)) }
        } catch (_: Throwable) {
        }
        val append = { logArea.append(line); logArea.caretPosition = logArea.document.length }
        if (SwingUtilities.isEventDispatchThread()) append() else SwingUtilities.invokeLater { append() }
    }

    private fun exitApp() {
        if (closing) return
        closing = true
        if (backend.isRunning()) {
            val r = JOptionPane.showConfirmDialog(frame, "关闭窗口会停止正在运行的轻页服务，确定退出吗？", "退出轻页", JOptionPane.YES_NO_OPTION)
            if (r != JOptionPane.YES_OPTION) {
                closing = false
                return
            }
        }
        try {
            clearRunState(dataDir)
            backend.stopServers()
            backend.flush()
        } catch (_: Throwable) {
        }
        frame?.dispose()
        kotlin.system.exitProcess(0)
    }
}