# 輕頁 LanPage 0.0.2

輕頁 LanPage 是區區域網路靜態網站伺服器 + 網頁管理後台：把手機、Windows 或 Linux 裝置變成同一 Wi‑Fi 下可直接存取的小型網站伺服器。

## 主要功能

- 多站點託管：每個站點掛載在 `http://裝置IP:埠/站點名/`，支援首頁、目錄列表、單一檔案分享、自訂網域與本機 IP 綁定。
- 網頁管理後台：`/admin/` 管理站點、存取控制、訪客名單、稽核日誌、即時請求、網路工具、HTTPS、NAS 與一鍵部署。
- 線上檢視器：圖片、影音、PDF、文字、Markdown 線上預覽；ZIP 唯讀瀏覽與檔案雜湊校驗。
- 區域網路 NAS：`/nas/` 瀏覽、上傳、下載、新增目錄，僅允許區域網路與回環位址。
- 網路工具：測速、IP/埠檢測、主動 Ping、被 Ping 監測、區域網路裝置測距與應用層防火牆。
- 多語言：應用內建 22 種語言介面，Android 端維持 Android 原生 View 介面，不使用 Miuix/Compose 外觀。

## 專案結構

```text
LanPageNative/   Android + shared server core + web admin assets
LanPageWinJvm/   Windows / Linux desktop (JVM + Swing native UI)
docs/i18n/       README translations (22 languages)
VERSION          0.0.2
```

## 建置

```bash
cd LanPageWinJvm && bash build.sh
cd LanPageNative && bash scripts/build-android.sh
```

## 版本號

目前統一版本：**0.0.2**（Android `versionName=0.0.2` / `versionCode=1`；桌面 `KERNEL_VERSION` / `APP_VERSION`；網頁後台 `v0.0.2`）。

## License

[MIT](../../LICENSE)

## 安全聲明與免責聲明

本專案按「現狀」提供，不作任何明示或默示擔保。請僅在合法授權的網路與裝置上使用，禁止未經授權的存取、攻擊或侵害他人權益。使用風險與後果由使用者自行承擔；在法律允許的最大範圍內，開發者與貢獻者不承擔任何責任。完整條款見倉庫 DISCLAIMER.md 與 SECURITY.md。

[完整条款 / Full disclaimer](../../DISCLAIMER.md) · [安全策略 / Security policy](../../SECURITY.md)
