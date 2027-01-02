# LanPage 0.0.2

LanPage is a LAN static website server with a web admin panel: turn an Android phone, Windows PC, or Linux device into a small website server reachable by any device on the same Wi‑Fi.

## Features

- Multi-site hosting: each site lives at `http://device-ip:port/site-slug/`, with index pages, directory listings, single-file sharing, custom domains, and bind-IP support.
- Web admin panel: `/admin/` manages sites, access control, visitor lists, audit logs, live requests, network tools, HTTPS, NAS, and one-click deployment.
- Online viewer: images, audio/video, PDF, text, and Markdown previews; read-only ZIP browsing and file hash verification.
- LAN NAS: browse, upload, download, and create folders under `/nas/`; restricted to LAN and loopback addresses.
- Network tools: speed test, IP/port checks, active Ping, inbound Ping monitor, LAN distance estimation, and an application-layer firewall.
- 22 languages: the app ships with 22 UI languages; Android stays on native Android Views (no Miuix/Compose skin).

## Project structure

```text
LanPageNative/   Android + shared server core + web admin assets
LanPageWinJvm/   Windows / Linux desktop (JVM + Swing native UI)
docs/i18n/       README translations (22 languages)
VERSION          0.0.2
```

## Build

```bash
cd LanPageWinJvm && bash build.sh
cd LanPageNative && bash scripts/build-android.sh
```

## Version

Current unified version: **0.0.2** (Android `versionName=0.0.2` / `versionCode=1`; desktop `KERNEL_VERSION` / `APP_VERSION`; web admin `v0.0.2`).

## License

[MIT](../../LICENSE)

## Security & Disclaimer

This project is provided "AS IS", without any express or implied warranty. Use it only on networks and devices you are legally authorized to use; do not use it for unauthorized access, attacks, or infringement of others' rights. You bear all risks and consequences of use; to the maximum extent permitted by law, the developers and contributors accept no liability. See DISCLAIMER.md and SECURITY.md for full terms.

[完整条款 / Full disclaimer](../../DISCLAIMER.md) · [安全策略 / Security policy](../../SECURITY.md)
