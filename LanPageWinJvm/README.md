# 轻页 LanPage · 桌面后端内核与 Linux/命令行入口 0.0.2

> Windows 桌面版已改用原生 WinUI 3 外壳（见仓库根目录 `LanPageWinUI3/` 与 Release 的 `LanPage-WinUI3-0.0.2-Windows.zip`）；本目录主要提供桌面后台桥接、服务端宿主与 Linux/命令行入口。

局域网静态网站服务器 + 网页管理后台 + 一键公网部署。**服务端内核与后台页面直接复用 Android 版**（`LanPageNative/src/com/lanpage/app/` 的纯 JVM Kotlin 多平台代码 + `assets/admin/{index.html,app.js,style.css}` 原样复制），桌面外壳只负责：设置持久化、站点目录导入、「网站」文件夹自动同步、进程启停、图形界面 / 命令行入口。

## 安全声明与免责声明

- 桌面端设置页底部新增「查看安全声明与免责声明」按钮，弹窗显示当前语言摘要 + 中文 / English 完整条款；实现见 `LanPageNative/src/com/lanpage/app/LegalNotices.kt`。
- 完整文档：根目录 `DISCLAIMER.md`、`SECURITY.md`；22 种语言简版位于 `docs/i18n/DISCLAIMER.<代码>.md`。
- 本项目按“现状”提供，不作任何明示或默示担保；请仅在合法授权的网络和设备上使用，使用风险与后果由使用者自行承担。

## 0.0.2 多语言与界面说明

- 桌面端与手机端共用 `I18n.kt` 与 `resources/i18n/*.tsv`，内置 **22 种语言**；在图形界面「设置 → 语言」切换，保存到数据目录 `language.txt`，默认跟随系统语言，未命中时回退英文/中文。
- 桌面界面继续使用 **Swing 原生组件**与原有布局；语言切换只替换界面文字，不改变控件结构。
- 手机端（Android）只使用 Android 原生 View，不包含 Miuix / Jetpack Compose 界面；原有原生界面布局与网页后台前端页面保持不变。
- Android / 桌面共享词典位于 `LanPageNative/assets/i18n/` 与 `LanPageWinJvm/resources/i18n/`；22 种语言项目 README 位于 `docs/i18n/`。

## 0.0.2 新增（手机版 / Windows / Linux 三端功能持平）

- **防火墙 · 防 DDoS / 恶意扫描（后台 → 网络工具）**：应用层防护，可配置单 IP 每 10 秒请求上限（20–5000，默认 240）、单 IP 每 10 秒新建连接上限（10–2000，默认 120）、全站并发连接上限（32–4096，默认 512）、自动封禁时长（1–1440 分钟，默认 10）。拦截常见扫描/路径穿越路径（`/.env`、`/.git`、`/wp-login`、`/phpmyadmin`、`/etc/passwd`、`../`、`%00` 等）；60 秒内连续触发 3 次自动临时封禁该 IP；返回 403 / 429（带 Retry-After）/ 503。后台显示已拦截总数、请求洪水、连接洪水、恶意扫描、并发超限、自动封禁、当前并发连接与封禁中 IP，可保存设置、刷新、清空事件、解除封禁。**本机回环 127.0.0.1 始终放行**；普通用户只读，写接口服务端 403；不能替代路由器/系统防火墙（SYN Flood 等链路层攻击仍需网络设备处理）。
- **被 Ping 监测 · 谁在 Ping 本机（后台 → 网络工具，置顶）**：当同一局域网设备 ping 本机 IP 时，记录来源 IP、目标 IP、包大小、ICMP id、序号、首次/最近到达时间；8 秒内同来源同目标连续 ping 自动合并成一条并显示「连续 N 次」；页面每 2 秒自动刷新。记录本机实际收到的 ICMP Echo Request 解码文本并注明系统已自动回复 Echo Reply（对方屏幕上的「来自 xx 的回复…」文字在对方设备本地，本机读不到，不伪造）。入站监听权限：**Windows** 已管理员运行则直接监听；否则点「以管理员权限启用监听」弹出 UAC，授权后由管理员 PowerShell 原始套接字写入临时文件并实时读取（无需重启程序）；**Linux/macOS** 需安装 `tcpdump`，root 直接监听，桌面环境点「以管理员权限启用监听」经 `pkexec` 弹授权框，或 `sudo ./lanpage serve`；Android 除 root 外通常不可用，界面明确显示原因。**主动 Ping 测试**：调用系统 ping 并解析中英文 Windows / Linux / macOS 输出，展示统计与完整原始文本，日志记录操作账号、来源 IP、目标与原始输出（内存 240 条，可清空）。
- **局域网设备测距（RTT 物理公式，诚实版）**：公式 `单程传播时间 t = (RTT最小 − 固定开销基线) ÷ 2`，`距离 d = 信号速度 v × t`；Wi‑Fi/空气 `v=299792458 m/s`，网线/光纤 `v=200000000 m/s`。输出公式估算值、抖动折算误差 ±、光速上限（`v×RTTmin/2000`，零开销也不可能超过）、`resolvable` 与置信度，并展示原始 ping 输出。当抖动 ≥ 传播延迟时明确标为**「无法分辨」**；即使可分辨也只标注「仅数量级参考，非精确距离」。**原因**：普通 ping 的 RTT 绝大部分来自协议栈/网卡/Wi‑Fi 排队（10 米网线真实传播仅约 0.00005 ms），软件层不可能得到米级准确距离；**单端摄像头/VR 无法知道另一台设备位置**，真正米级定位需要 Wi‑Fi RTT（802.11mc）、UWB 或双端 AR 协作。支持填写固定开销基线校准（可用本机回环 RTT 作参考）；仅允许局域网地址（192.168/10/172.16–31/169.254/本机），公网 IP 返回 400。
- **验证**：JVM 回归 **1827 项** + 宿主机 JNI 32 项全部通过；含真实非回环局域网连接触发 3 次恶意扫描 → 自动封禁 → 解除封禁 E2E；无头浏览器 E2E 验证后台三张新卡片（防火墙设置保存并持久化、Ping 127.0.0.1 完整文本与日志、回环测距 0.00 米与「本机」提示、公网 IP 被拒绝、390px 手机端无横向溢出），0 个非预期 JS 错误。

## 0.0.2 新增（手机版 / Windows / Linux 三端功能持平）

- **实时请求监视（后台 → 访问记录）**：当有设备正在获取文件或发起访问请求时，后台以 **0.25–1.5 秒自适应间隔**自动刷新。刷新间隔按本页与服务器之间最近实测的往返延迟（RTT，平滑后）以及每次轮询返回的 JSON 数据量自动计算（`0.25 + RTT×0.0015 + min(0.35, KB×0.012)`，0.05 秒取整，范围 0.25–1.5 秒），页面明确显示当前实测 RTT、当前刷新间隔、本页轮询吞吐和链路延迟距离等级。
- **正在获取 / 请求中**：实时列出每个进行中的连接——来源 IP、网络类型（本机 / 局域网 / 公网）、设备标签（按 IP + UA 哈希生成的稳定「设备-XXXX」+ 6 色区分）、设备型号与浏览器、访客名称（若在后台访问记录里命名过）、完整 UA、Host、请求方法与路径、所属站点、类型、状态码、已发送字节、进度条、瞬时速度（相邻两次轮询的字节差）与平均速度、已用时间。
- **最近完成**：保留最近 180 条已完成请求（纯内存，不落盘），显示完成时间（精确到 0.1 秒）、设备、IP / 网络 / 访客名、UA、请求、类型、状态、大小、耗时、速度；可按「只看文件 / 下载」过滤、切换最近 20 / 50 / 100 条、暂停 / 继续、清空最近（普通用户只读，隐藏清空按钮且服务端拒绝）；切走页面或隐藏标签页时自动暂停轮询。
- **谁在获取文件**：设备识别支持 iPhone / iPad / Android 机型 / Windows / macOS / Linux、微信 / QQ 浏览器 / Edge / Chrome / Firefox / Safari / curl / okhttp / Android WebView；网络判断区分本机 / 局域网（10/8、172.16/12、192.168/16、169.254/16、fc/fd/fe80）/ 公网。链路延迟距离等级仅按 RTT 估计网络远近（≤2ms 本机/直连、2–15ms 局域网·很近、15–50ms 同网段/同城、50–150ms 同城/周边、150–400ms 跨城/跨网、>400ms 远距离/跨网），**不是精确物理米数**，身份判断需结合 IP、设备型号、UA 与访客名称。
- **验证**：JVM 回归 **1625 项** + 宿主机 JNI 32 项全部通过；无头浏览器 E2E 验证 2 个进行中下载（Android / iPhone 不同 UA 与 IP）实时进度与速度、最近完成记录、自适应当前间隔、暂停/继续、「只看文件 / 下载」、窄窗口切换手机 UI、390px 手机端实时卡片。

## 3.0.0 要点（手机版 / Windows / Linux 三端功能持平）

- **语言与依赖澄清**：Android 手机版**不是 C++ 写的**，三端（Android / Windows / Linux）共享同一套用 **Kotlin/JVM** 编写的纯 JVM 服务端内核 `LanPageNative/src/com/lanpage/app/` 与同一套 HTML/CSS/JS 网页后台（Android 编译为 DEX，桌面编译为 jar）；桌面版自带精简 JRE 运行时，用户无需安装 Java 或其他依赖。内核仍保留可选的原生 C++ JNI 加速模块（二者算法一致，JVM 回退路径完整可用）。
- **在线查看器（免下载）**：目录列表点击文件即可预览——图片图集（上一张/下一张、缩放、1:1）、音频播放器（歌单、上一首/下一首、播放暂停、进度拖动、音量、歌手/专辑/封面元数据，读取 ID3v2 / ID3v1 / FLAC 标签）、视频边下边播（HTTP Range 流式）、PDF、文本（前 4000 行）；所有端点支持 Range。
- **ZIP 压缩包只读查看**：文件树逐层进入，压缩包内图片/音频/视频/PDF/文本可在线预览，条目仅 `inline` 输出，**不能单独下载**；可下载整个压缩包（站点允许下载时）。
- **哈希校验**：文件行右键或 `⋯` 菜单 → 「检查哈希值」，并行计算并展示 MD5 / SHA-1 / SHA-256，可一键复制；压缩包内条目右键也支持哈希。
- **NAS 模式（局域网文件服务器）**：后台「网络工具」开启后自动创建共享文件夹 「NAS」（Windows/Linux 版在程序所在目录（与 LanPage.exe / lanpage 同级）自动创建 「NAS」 文件夹，Android 为 App 外部目录 「NAS」），同一 Wi-Fi 设备访问 `http://本机IP/nas/`，用后台账号密码登录；支持浏览、上传（带进度）、下载、在线预览、哈希、ZIP 查看；管理员可新建/改名/删除，普通用户仅浏览、下载、上传；**仅允许局域网/回环地址**，公网 IP 访问返回 403。
- **普通用户后台只读**：2.9.0 已实现，3.0.0 保持并在 NAS 卡片、手机端菜单中隐藏写操作；HTTP 层仍兜底拒绝普通用户所有后台 POST。
- **手机端后台 UI**：后台网页在窗口宽度 ≤760px（或手机打开）自动切换为移动端布局——顶部简化栏 + 底部 5 项导航 + 「更多」抽屉列出全部 11 个栏目，卡片/表单/弹窗/表格适配触控与窄屏；电脑端窗口缩窄也会自动切换，宽屏保持原桌面布局。
- **其他**：新增测试覆盖查看器接口、哈希、ZIP 列表/条目/Range、ID3 标签与封面、NAS 登录/上传/权限/开关、只读用户、移动端 UI 资源（JVM 回归 **1588 项**全部通过 + 宿主机 JNI 32 项）。

## 2.9.0 要点

- **站点自定义域名 + 绑定本机 IP**：每个站点可在后台「高级设置」里配置自定义域名（支持 `*.example.lan` 通配，按 Host 路由到站点；通配域名同时加入本地 DNS）和绑定 IP（该站点只在指定网卡 IP 上可访问，其他 IP 返回 403）。
- **网站测速工具**：后台「网络工具」一键开关测速页 `/speedtest`；测服务器 ↔ 浏览器的下载/上传速度（8–128MB 下载、4–32MB 上传，流式读取不落盘），支持单位随时切换 Mbps / MB/s / Gbps / GB/s / KB/s，并显示延迟。
- **IP 通道与端口检测（`NetDiag`）**：后台「网络工具」或 CMD `netdiag` 检测本机各网卡 IP 的 80/443/8080/8443/当前端口（可加额外端口），判断每个 IP 能否**不输端口号（80 端口）**直接访问、是否被其他服务占用或被防火墙拦截。
- **多账号与角色**：后台「设置」可添加多个后台账号，角色分「管理员」与「普通用户（只读）」；支持改密码、升降级、删除（至少保留一个管理员，主管理员不可删除）。**主管理员用户名可自定义**（不再固定 admin），改名后旧会话即时失效。主账号仍与 `credentials()` /「管理员密码.txt」同步。
- **示例聊天室**：一键导入「示例聊天室」（Android 资源 `chat-demo-site` 内嵌到 jar），无需服务器即可保存聊天记录与用户信息（`/api/store/<slug>/messages|users`），3 秒轮询、多成员、昵称记忆。
- **GUI 与 CMD 功能持平**：后台 HTML 同一套；GUI 侧栏新增「打开测速页」「IP / 端口检测」，站点页新增「导入示例聊天室」；CMD 新增 `accounts`、`netdiag`、`import-demo` 命令。
- **2.8.0 已有功能全部保留**：一键部署（GitHub Pages / Cloudflare Pages / Netlify）、本地 DNS、HTTPS、站点密码门、访问控制、备份等。

- **功能与手机版持平**：`DesktopBackend` 接回 `DeployManager`（GitHub Pages / Cloudflare Pages / Netlify 一键部署、查看记录、断开）与 `LocalDnsServer`（本地 DNS，后台可开关/改端口/上游）。后台「一键部署」「本地 DNS」页面全部可用。
- **图形界面（Swing）**：`com.lanpage.win.GuiEntry`，侧栏（服务状态、门户/后台地址复制打开、账号密码、复制密码并打开后台、启动/停止/重启）+ 标签页：概览（局域网地址列表、站点表）、站点（导入文件夹、重扫描、删除、打开）、设置（端口/监听/标题/HTTPS）、一键部署（三平台账号连接/断开、选站点+仓库名+私有+提交说明+进度+公网链接复制/打开+部署记录）、日志。
- **命令行版（多子命令）**：`serve/start/run`、`status`、`urls`、`stop`、`sites`、`add`、`remove`、`password [--reset]`、`deploy [list|connect|disconnect|run|history]`、`config`、`gui`、`version`、`help`；全局 `--data <目录>`。服务运行时写 `run.properties` 供 `status/urls/stop` 使用。
- **Linux 版**：同一份 jar + 自带 Temurin JRE 21 Linux x64，`./lanpage`（命令行）与 `./lanpage-gui`（图形界面）两个启动脚本。
- **Windows 版**：LanPage.exe（GUI 启动器，windowsgui 子系统调 `javaw.exe` + `GuiEntry`）与 `LanPage-CMD.exe`（控制台启动器调 `java.exe` + `MainKt`，无参数默认 `serve`）。
- **默认 80 端口，直接输入 IP 就能进**：`http://192.168.x.x/` 站点门户，`http://192.168.x.x/admin/` 管理后台。Linux 普通用户绑定 80 失败时自动退回 8080，并在提示里给出 `setcap` 命令。
- **绿色便携**：不安装、不写注册表；数据在 `LanPage数据/`，自带 Java 运行时，无需电脑装 Java。

## 目录结构（Windows 发布包）

```
LanPage.exe              图形界面版启动器（无黑色控制台）
LanPage-CMD.exe          命令行版启动器（控制台；无参数 = serve）
app/lanpage.jar          共享内核 + DesktopBackend + CLI + GUI + AppEnv + 内嵌 admin 资源
runtime/                 Temurin JRE 21 (Windows x64，含 javaw.exe)
网站/示例网站/index.html  站点来源文件夹：每个子文件夹是一个站点，启动时导入/同步
使用说明.txt
添加防火墙规则.bat        （可选）一键放行 TCP 80/8080/8443、UDP 53 入站
LanPage数据/             首次启动后生成：settings.properties、sites.conf、sites/、tls/、deploy/、管理员密码.txt、run.properties …
```

Linux 发布包：`lanpage`、`lanpage-gui`、`app/lanpage.jar`、`runtime/`（Temurin JRE 21 Linux x64）、`网站/示例网站/index.html`、`使用说明.txt`。

## 源码结构

```
src/com/lanpage/win/DesktopBackend.kt   AdminBackend 的桌面实现（设置、站点、TLS、部署、DNS、启停）
src/com/lanpage/win/AppEnv.kt           路径解析、地址拼接、打开浏览器/文件夹、run.properties、输出辅助
src/com/lanpage/win/Main.kt             命令行版（com.lanpage.win.MainKt）
src/com/lanpage/win/GuiMain.kt          图形界面（com.lanpage.win.GuiEntry）
resources/admin/                        后台网页资源（与 Android assets/admin 逐字节一致）
resources/chat-demo-site/               示例聊天室资源（与 Android assets/chat-demo-site 逐字节一致）
launcher/cmd/main.go                    Windows 命令行启动器（-> LanPage-CMD.exe）
launcher/gui/main.go                    Windows 图形界面启动器（-> LanPage.exe）
build.sh                                共享内核 + 桌面四文件 -> dist/lanpage.jar（写 Main-Class）
package/                                使用说明、防火墙 bat、示例网站
```

## 构建

```bash
# 1) jar（需要 JDK17 + kotlinc）
bash build.sh

# 2) Windows 启动器（交叉编译）
cd launcher
GOOS=windows GOARCH=amd64 CGO_ENABLED=0 go build -trimpath -ldflags "-s -w" -o ../dist/LanPage-CMD.exe ./cmd
GOOS=windows GOARCH=amd64 CGO_ENABLED=0 go build -trimpath -ldflags "-s -w -H=windowsgui" -o ../dist/LanPage.exe ./gui
```

运行（源码调试）：
```bash
java -jar dist/lanpage.jar serve -p 8080        # 命令行
java -cp dist/lanpage.jar com.lanpage.win.GuiEntry   # 图形界面
```

## 测试要点（已验证）

- CLI：`version/accounts/import-demo/netdiag/sites/add/config/password/deploy list`、`serve/status/urls/stop`、后台登录 + `state`、密码门 401/302 + `sitegate/logs`。
- 2.9.0 无头浏览器 E2E：后台登录、导入聊天室、添加只读账号并验证只读界面、网络工具生成检测报告、聊天室发消息并跨刷新持久化、测速页上传/下载与单位切换（Mbps→MB/s→Gbps），0 个 JS 错误。
- 0.0.2 无头浏览器 E2E：入站「被 Ping 监测」卡片通过接口模拟验证「有人 Ping 本机 · 来源 192.168.1.88 · 连续 4 次」、解码文本默认展开、2 秒自动轮询（4.6 秒内 2 次请求）、「以管理员权限启用监听」按钮显示与 `action=elevate` 提交、`elevating` 状态「等待管理员授权…」；手机端入站卡片正常、横向溢出 0px。另：后台 v0.0.2；防火墙启用状态/统计显示、保存 `banMinutes=12` 后刷新仍为 12（持久化）、恢复 10；Ping `127.0.0.1` 2 次成功并展示原始 `PING ... icmp_seq=1 ... rtt min/avg/max/mdev` 文本，Ping 日志记录 `操作人 admin · 来源 IP 127.0.0.1`，停止/重启入站监听状态正确（本机无 tcpdump 时明确显示不可用原因）；回环测距显示 0.00 米/本机（回环地址）/计算公式与诚实说明；公网 IP 8.8.8.8 被 400 拒绝；390px 手机端底部导航/网络工具各卡片/测距结果布局正常，横向溢出 0px。
- 0.0.2 无头浏览器 E2E：两个不同 UA / IP 的限速大文件下载同时进行时，`/admin/api/live` 返回 active 条目与实时字节、设备标签（`设备-5D73 Android · Pixel 8 · Chrome`、`设备-1895 iPhone · Safari`）、网络类型（公网 / 本机）、速度与进度；后台页面实测 RTT / 自适应刷新间隔（约 0.35 秒）/ 链路等级 / 只看文件过滤 / 暂停继续均正常；窄窗口自动切手机 UI，390px 手机端「更多 → 访问记录」实时卡片与活动列表正常，0 个 JS 错误。
- 3.0.0 无头浏览器 E2E：桌面后台 NAS 卡片开关、图片查看器翻页、音频歌单/播放暂停/进度/下一首/元数据与封面、ZIP 压缩包只读预览且无条目下载链接、MD5/SHA-256 哈希弹窗、视频进度播放、NAS 登录与网页上传、390px 手机端底部导航 + 抽屉 11 栏目 + 窄窗口自动切换，全部通过；普通用户后台只读横幅与 NAS 写按钮隐藏验证通过。
- 一键部署 E2E：`-Dlanpage.deploy.githubApi=http://127.0.0.1:19001` 指向本地模拟 GitHub API，`deploy connect github ghp_testtoken1234` → `deploy run 外部测试站 --target demo-site` → 成功返回公网链接，`deploy history` 有记录，`/admin/api/deploy/state` 显示已连接。
- 本地 DNS：后台 `POST /admin/api/dns/save` 开启后 UDP 端口监听成功，`/admin/api/state` 的 `server.dns` 显示 running。
- GUI：Xvfb 下启动、点击「启动服务」、同步「网站」目录 2 个站点、切到「一键部署」页正常。
- Linux 包：自带 JRE 运行 `./lanpage serve`、`status`、`stop` 与 `./lanpage-gui` 均正常。

## Windows 单文件便携版

`launcher/onefile/` 提供单文件启动器源码和 `build-onefile.sh`。构建时把精简 Java 运行时、`lanpage.jar` 与示例网站压缩嵌入同一个 `LanPage.exe`；双击后首次运行会自动把运行时解压到 `%LOCALAPPDATA%\LanPage\payload\`，并在 exe 旁按需创建「网站」文件夹，不需要另外安装 Java。数据目录仍为 exe 旁的「LanPage数据」。
