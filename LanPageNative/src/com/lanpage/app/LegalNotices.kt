package com.lanpage.app

/**
 * 轻页 LanPage 0.0.2 · 应用内安全声明与免责声明。
 * 完整条款与 22 种语言版本见仓库根目录 DISCLAIMER.md、SECURITY.md 与 docs/i18n/DISCLAIMER.*.md。
 */
object LegalNotices {
    const val TITLE_KEY = "安全声明与免责声明"
    const val LINK_KEY = "查看安全声明与免责声明"
    const val SUMMARY_KEY = "本项目按“现状”提供，不作任何明示或默示担保。请仅在合法授权的网络和设备上使用，禁止未经授权的访问、攻击或侵害他人权益。使用风险与后果由使用者自行承担；在法律允许的最大范围内，开发者与贡献者不承担任何责任。完整条款见仓库 DISCLAIMER.md 与 SECURITY.md。"

    const val FULL_ZH = """轻页 LanPage 安全声明与免责声明

1. 本软件及源代码按“现状”提供，不附带任何明示或默示担保，包括但不限于可用性、安全性、稳定性、无错误、不侵权或适用于特定用途。
2. 本软件仅用于在合法授权、你拥有或有权管理的网络、设备和网站上共享静态文件、管理文件及进行网络诊断。严禁用于未经授权的访问、扫描、攻击、绕过访问控制、窃取数据、侵害他人隐私或其他违法违规活动。
3. 你应自行确认所在国家/地区的法律法规、网络服务商规则和单位制度，并对使用本软件的行为、发布的内容、账号密码、端口、防火墙、HTTPS 证书及公网部署安全负责。
4. 使用本软件产生的一切风险、数据丢失、服务中断、设备故障、信息泄露、网络攻击、行政处罚、民事赔偿或刑事责任，由使用者自行承担。在适用法律允许的最大范围内，开发者与贡献者不承担任何直接、间接、附带、特殊或惩罚性损害赔偿责任。
5. 本声明不排除或限制依法不得排除或限制的责任；若任何条款被认定无效，不影响其余条款效力。
6. 继续下载、安装、运行或使用本软件，即视为你已阅读、理解并同意本声明。完整条款以仓库 DISCLAIMER.md 与 SECURITY.md 为准。"""

    const val FULL_EN = """LanPage Security Statement & Disclaimer

1. This software and source code are provided "AS IS", without any express or implied warranty, including but not limited to availability, security, stability, error-free operation, non-infringement, or fitness for a particular purpose.
2. Use this software only on networks, devices, and websites that you own or are legally authorized to manage, for static-file sharing, file management, and network diagnostics. Unauthorized access, scanning, attacks, bypassing access controls, data theft, privacy violations, or any unlawful activity are strictly prohibited.
3. You are solely responsible for complying with applicable laws and regulations, ISP terms, and organizational policies, and for the content you publish, credentials, ports, firewall rules, HTTPS certificates, and public deployments.
4. All risks, data loss, service interruption, device damage, information disclosure, network attacks, administrative penalties, civil liability, or criminal liability arising from use are borne by the user. To the maximum extent permitted by law, the developers and contributors accept no liability for direct, indirect, incidental, special, or punitive damages.
5. Nothing in this notice excludes or limits liability that cannot be excluded or limited by law; if any provision is held invalid, the remaining provisions remain in effect.
6. By downloading, installing, running, or using this software, you acknowledge that you have read, understood, and agree to this notice. Full terms are in the repository's DISCLAIMER.md and SECURITY.md."""

    @Volatile private var localizedLoader: ((String) -> String?)? = null

    /** 各平台注册按语言代码读取 assets/resources/legal/DISCLAIMER.<code>.txt 的读取器。 */
    fun registerLoader(loader: (String) -> String?) {
        localizedLoader = loader
    }

    fun fullText(): String {
        val code = I18n.current().code
        if (code == "zh-CN") return FULL_ZH.trim()
        if (code == "en") return FULL_EN.trim()
        val loaded = try { localizedLoader?.invoke(code) } catch (_: Throwable) { null }
        if (!loaded.isNullOrBlank()) return loaded.trim()
        val en = try { localizedLoader?.invoke("en") } catch (_: Throwable) { null }
        if (!en.isNullOrBlank()) return en.trim()
        return FULL_EN.trim()
    }

    fun dialogText(): String = fullText()
}
