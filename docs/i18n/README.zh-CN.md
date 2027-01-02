# 轻页 LanPage 0.0.2

轻页 LanPage 是局域网静态网站服务器 + 网页管理后台：把手机、Windows 或 Linux 设备变成同一 Wi‑Fi 下可直接访问的小型网站服务器。

## 主要功能

- 多站点托管：每个站点挂载在 `http://设备IP:端口/站点名/`，支持首页、目录列表、单个文件分享、自定义域名和本机 IP 绑定。
- 网页管理后台：`/admin/` 管理站点、访问控制、访客名单、审计日志、实时请求、网络工具、HTTPS、NAS 与一键部署。
- 在线查看器：图片、音视频、PDF、文本、Markdown 在线预览；ZIP 只读浏览与文件哈希校验。
- 局域网 NAS：`/nas/` 浏览、上传、下载、新建目录，仅允许局域网与回环地址。
- 网络工具：测速、IP/端口检测、主动 Ping、被 Ping 监测、局域网设备测距与应用层防火墙。
- 多语言：应用内置 22 种语言界面，Android 端保持 Android 原生 View 界面，不使用 Miuix/Compose 皮肤。

## 项目结构

```text
LanPageNative/   Android + shared server core + web admin assets
LanPageWinJvm/   Windows / Linux desktop (JVM + Swing native UI)
docs/i18n/       README translations (22 languages)
VERSION          0.0.2
```

## 构建

```bash
cd LanPageWinJvm && bash build.sh
cd LanPageNative && bash scripts/build-android.sh
```

## 版本号

当前统一版本：**0.0.2**（Android `versionName=0.0.2` / `versionCode=1`；桌面 `KERNEL_VERSION` / `APP_VERSION`；网页后台 `v0.0.2`）。

## License

[MIT](../../LICENSE)

## 安全声明与免责声明

本项目按“现状”提供，不作任何明示或默示担保。请仅在合法授权的网络和设备上使用，禁止未经授权的访问、攻击或侵害他人权益。使用风险与后果由使用者自行承担；在法律允许的最大范围内，开发者与贡献者不承担任何责任。完整条款见仓库 DISCLAIMER.md 与 SECURITY.md。

[完整条款 / Full disclaimer](../../DISCLAIMER.md) · [安全策略 / Security policy](../../SECURITY.md)
