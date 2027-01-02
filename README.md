# 轻页 LanPage 0.0.2

> **0.0.2 更新**：首次启动显示应用内《安全声明与免责声明》并要求确认；Android 前台服务通知 / 通知渠道 / 提示按应用内语言本地化；补全应用内多语言词典（英语、泰语完整，其余语言已有词条保留并使用英文兜底，不再回退显示中文）；网页管理后台内嵌离线多语言翻译脚本（英语、泰语完整，其余语言回退英文，不再显示中文界面）；WinUI 3 新增语言选择、界面/托盘/弹窗本地化与首次启动免责声明弹窗。

轻页 LanPage 是一个**局域网静态网站服务器 + 网页管理后台**：把手机、Windows 电脑或 Linux 设备变成同一 Wi‑Fi 下可直接访问的小型网站服务器，无需公网、无需额外安装数据库或 Web 服务。

**多语言 / Languages（22）**：[简体中文](docs/i18n/README.zh-CN.md) · [繁體中文](docs/i18n/README.zh-TW.md) · [English](docs/i18n/README.en.md) · [日本語](docs/i18n/README.ja.md) · [한국어](docs/i18n/README.ko.md) · [Español](docs/i18n/README.es.md) · [Français](docs/i18n/README.fr.md) · [Deutsch](docs/i18n/README.de.md) · [Italiano](docs/i18n/README.it.md) · [Português (Brasil)](docs/i18n/README.pt-BR.md) · [Русский](docs/i18n/README.ru.md) · [العربية](docs/i18n/README.ar.md) · [हिन्दी](docs/i18n/README.hi.md) · [Bahasa Indonesia](docs/i18n/README.id.md) · [Tiếng Việt](docs/i18n/README.vi.md) · [ไทย](docs/i18n/README.th.md) · [Türkçe](docs/i18n/README.tr.md) · [Nederlands](docs/i18n/README.nl.md) · [Polski](docs/i18n/README.pl.md) · [Українська](docs/i18n/README.uk.md) · [فارسی](docs/i18n/README.fa.md) · [Bahasa Melayu](docs/i18n/README.ms.md)

完整语言列表与切换说明见 [docs/LANGUAGES.md](docs/LANGUAGES.md)。

## 三端功能一致

- **多站点托管**：每个站点挂载在 `http://设备IP:端口/站点名/`，支持自定义首页、目录列表、默认首页、单个文件直接分享、站点别名、自定义域名与本机 IP 绑定。
- **网页管理后台**：浏览器打开 `http://设备IP:端口/admin/` 管理站点、访问口令、访客名单、访问策略、审计日志、实时请求、网络工具、HTTPS、NAS、部署等。
- **在线查看器**：图片、音频、视频（HTTP Range 边下边播）、PDF、文本、Markdown 直接在线预览；内置 ZIP 压缩包只读浏览与文件哈希校验（MD5 / SHA‑1 / SHA‑256）。
- **局域网 NAS**：开启后可通过 `/nas/` 浏览、上传、下载、新建目录；仅允许局域网与回环地址访问。
- **网络工具**：服务器 / 浏览器测速、IP 与端口通道检测、主动 Ping、被 Ping 监测（入站 ICMP）、局域网设备测距（RTT 物理公式估算）、应用层防火墙（请求洪水 / 连接洪水 / 扫描拦截 / 临时封禁）。
- **安全与访问控制**：站点访问口令、提取码式访问、访客名单、IP 白名单 / 黑名单、每日开放时段、到期时间、流量与访问次数限制、防盗链、隐藏规则、TLS/HTTPS、TOTP 两步验证、多账号与普通用户只读。
- **一键公网部署**：支持 GitHub Pages、Cloudflare Pages、Netlify 账号连接与部署记录。
- **多语言**：项目提供 22 种语言词典与多语言 README；Android 原生界面与内置 JVM 桌面界面可切换语言，Windows WinUI 3 界面当前以中文为主，后续可按同一词典扩展。
- **原生界面不变**：Android 端只使用 Android 原生 View（Activity + 系统控件），**不包含 Miuix / Jetpack Compose 等第三方 UI 框架**；本次多语言只增加语言选择与翻译层，原有原生界面布局、网页后台前端页面均保持不变。
- **桌面与移动端**：Android 使用原生 Android View 界面；Windows 使用 WinUI 3 原生桌面界面（`LanPageWinUI3.exe`），内置 .NET 10、Windows App SDK、WebView2 固定运行时与精简 Java 运行时；Linux 保留 JVM 桌面/命令行入口。

## 仓库结构

```text
LanPage-0.0.2/
├── README.md                 项目总览（本文件）
├── LICENSE                   MIT 许可证
├── DISCLAIMER.md             完整安全声明与免责声明（中文 / English）
├── SECURITY.md               安全策略与漏洞报告说明
├── VERSION                   当前版本：0.0.2
├── LanPageWinUI3/            Windows 原生桌面壳（C# / WinUI 3 + Windows App SDK）
├── docs/LANGUAGES.md         22 种语言与切换说明
├── docs/i18n/                22 种语言的项目 README
├── tools/i18n_tool.py        本地词典校验 / 同步 / 手动更新脚本
├── .gitignore
├── LanPageNative/            Android 端与三端共享核心
│   ├── AndroidManifest.xml
│   ├── src/com/lanpage/app/  共享服务端内核 + Android 界面与后台桥接
│   ├── assets/admin/         网页管理后台静态资源
│   ├── assets/i18n/          22 种语言词典（TSV，UTF-8）
│   ├── assets/demo-site/     示例网站
│   ├── cpp/                  C++ 原生核心（JNI 可选加速）
│   ├── scripts/              Android / JVM 测试构建脚本
│   └── tests/                JVM 回归测试
└── LanPageWinJvm/            桌面后端内核（JVM）与 Linux/命令行桌面入口
    ├── src/com/lanpage/win/  桌面后台桥接、图形界面、命令行入口
    ├── resources/admin/      桌面内置后台资源（与 Android 同步）
    ├── resources/i18n/       22 种语言词典（与 Android 同步）
    ├── launcher/             Go 编写的 Windows 启动器（GUI / CMD）
    ├── package/              Windows 免安装包构建脚本与使用说明
    ├── build.sh              编译 dist/lanpage.jar
    └── README.md             桌面端详细说明
```

### Windows WinUI 3 离线包结构

Release 中的 `LanPage-WinUI3-0.0.2-Windows.zip` 解压后为完整离线运行目录：

```text
LanPage-WinUI3-0.0.2/
├── LanPageWinUI3.exe    WinUI 3 图形入口
├── app/
│   └── lanpage.jar      服务端内核 + 桌面后台桥接 + 网页管理后台
├── runtime/             精简 Java 运行时（运行 lanpage.jar 后台）
├── WebView2Runtime/     微软 Edge WebView2 固定版运行时（离线，用于内嵌完整功能区）
├── 运行库/               VC++ 离线运行库
├── 网站/                 站点来源目录（含示例网站）
├── 使用说明-WinUI3.txt
├── 免责声明.txt
└── LanPage数据/          首次运行自动创建（不会随升级覆盖）
```

Windows 桌面端主要特性：系统托盘常驻与右键菜单（服务状态 / IP / 打开管理后台 / 启动停止 / 退出）、站点管理、站点独立“另一个访问地址”、服务设置、网络工具（防火墙放行、端口扫描）、完整功能区内嵌网页后台。启动时只需双击 `LanPageWinUI3.exe`，无需另装 .NET 或 WebView2。

## 构建

### 桌面后端（JVM）

环境要求：JDK 17+、Kotlin 编译器（`kotlinc`）。

```bash
cd LanPageWinJvm
bash build.sh
# 产物：LanPageWinJvm/dist/lanpage.jar
```

Windows 免安装包（需 JDK 21 与 PowerShell）：

### Windows WinUI 3 桌面端

环境要求：Windows 10 19041+、.NET 10 SDK、Windows App SDK 2.7.2（NuGet 还原）。先把上面构建出的 `lanpage.jar` 放进运行目录的 `app/lanpage.jar`，再在 `LanPageWinUI3` 目录执行：

```powershell
dotnet publish LanPageWinUI3.csproj -c Release -r win-x64 --self-contained true `
  -p:WindowsAppSDKSelfContained=true -p:WindowsPackageType=None -o publish
```

发布后把 `bin/Release/net10.0-windows10.0.29041.0/win-x64/*.pri` 复制到 `publish/`（缺少 `.pri` 会导致 WinUI 3 启动崩溃），再与 `runtime/`、`WebView2Runtime/`、`运行库/`、`网站/` 一起打包。

### Android 端

环境要求：Android SDK（build-tools 35、platform android-35）、NDK r27c、JDK 17、`kotlinc`、zxing-core 与签名 keystore。按需设置 `ANDROID_SDK_ROOT`、`ANDROID_NDK_ROOT`、`JDK17_HOME`、`KOTLINC`、`KOTLIN_STDLIB`、`ZXING_CORE_JAR`，并使用自己的签名文件设置 `KEYSTORE_PATH`、`KEYSTORE_PASS`、`KEY_ALIAS`（不要把 keystore 提交到仓库）：

```bash
cd LanPageNative
KEYSTORE_PATH=/path/to/your.keystore KEYSTORE_PASS=yourpass KEY_ALIAS=lanpage bash scripts/build-android.sh
# 产物：LanPageNative/dist/LanPage-0.0.2.apk
```

## 多语言

- 应用内语言选项位于「设置 → 语言」（Android）或「设置 → 语言」（Windows / Linux 桌面版），共有 **22 种语言**：简体中文、繁體中文、English、日本語、한국어、Español、Français、Deutsch、Italiano、Português (Brasil)、Русский、العربية、हिन्दी、Bahasa Indonesia、Tiếng Việt、ไทย、Türkçe、Nederlands、Polski、Українська、فارسی、Bahasa Melayu。
- Android 端语言偏好保存在应用私有 SharedPreferences，桌面端保存在数据目录 `language.txt`；未选择时自动使用系统语言，无法匹配时回退中文。
- 翻译词典采用 UTF-8 TSV，路径为 `LanPageNative/assets/i18n/<代码>.tsv` 与 `LanPageWinJvm/resources/i18n/<代码>.tsv`；两个目录内容保持一致。翻译引擎 `LanPageNative/src/com/lanpage/app/I18n.kt` 由 Android 与桌面端共享，未命中的深层提示会回退英文词条，再回退中文原文。
- 22 种语言的完整 README 位于 `docs/i18n/README.<代码>.md`。
- 多语言词典离线维护并保存在仓库中，**不依赖任何在线翻译服务**；可用 `python3 tools/i18n_tool.py check` 校验完整性，用 `python3 tools/i18n_tool.py set <语言> <中文原文> "<译文>"` 手动修订。

## 版本号

当前统一版本号：**0.0.2**

- Android：`AndroidManifest.xml` 的 `versionName="0.0.2"`、`versionCode="1"`
- 共享内核：`LanPageNative/src/com/lanpage/app/ServerController.kt` 的 `VERSION`
- 桌面后台：`LanPageWinJvm/src/com/lanpage/win/DesktopBackend.kt` 的 `KERNEL_VERSION` / `APP_VERSION`
- Windows WinUI 3 桌面壳：`LanPageWinUI3/LanPageWinUI3.csproj` 的 `Version` / `FileVersion`，以及 `OverviewPage.xaml.cs` 的界面版本标签
- 网页后台：`assets/admin/index.html` 与 `resources/admin/index.html` 的版本标签 `v0.0.2`

## 下载

GitHub Release `v0.0.2` 提供：

- `LanPage-WinUI3-0.0.2-Windows.zip`：Windows WinUI 3 完整离线包（内置 .NET 10 / WinUI 3 / WebView2Runtime / JRE / VC++ 运行库 / 示例网站）。
- `LanPage-0.0.2-Android.apk`：Android 8.0+ 原生界面安装包（原生 Android View，无 Miuix / Compose 界面）。
- `LanPage-0.0.2-source.zip`：项目源码包（不含构建产物、签名密钥与私有数据）。

## 安全声明与免责声明

本项目按“现状”提供，不附带任何明示或默示担保。请仅在合法授权、你拥有或有权管理的网络、设备和网站上使用；严禁用于未经授权的访问、扫描、攻击、绕过访问控制、窃取数据、侵害隐私或其他违法违规活动。使用本软件产生的一切风险、数据丢失、服务中断、信息泄露、网络攻击、行政处罚、民事赔偿或刑事责任由使用者自行承担；在适用法律允许的最大范围内，开发者与贡献者不承担任何责任。

- 完整免责声明：[DISCLAIMER.md](DISCLAIMER.md)（中文 / English）
- 安全策略与漏洞报告：[SECURITY.md](SECURITY.md)
- 22 种语言简版声明：见各语言 README 末尾及 `docs/i18n/DISCLAIMER.<代码>.md`
- 应用内入口：Android 与内置 JVM 桌面界面「设置」页面提供「安全声明与免责声明」入口；Windows WinUI 3 离线包内附 `免责声明.txt`，仓库同步提供 `DISCLAIMER.md` 与 `SECURITY.md`。

## 许可证

[MIT](LICENSE)
