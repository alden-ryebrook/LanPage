# 轻页 LanPage 0.0.2 · 多语言说明 / Languages

应用内与项目文档共支持 **22 种语言**。应用语言在「设置 → 语言」选择，默认跟随系统语言；文档语言见下表。

| 语言 | 代码 | 项目 README | 安全声明与免责声明 |
| --- | --- | --- | --- |
| 简体中文 | `zh-CN` | [README.zh-CN.md](i18n/README.zh-CN.md) | [DISCLAIMER](i18n/DISCLAIMER.zh-CN.md) |
| 繁體中文 | `zh-TW` | [README.zh-TW.md](i18n/README.zh-TW.md) | [DISCLAIMER](i18n/DISCLAIMER.zh-TW.md) |
| English | `en` | [README.en.md](i18n/README.en.md) | [DISCLAIMER](i18n/DISCLAIMER.en.md) |
| 日本語 | `ja` | [README.ja.md](i18n/README.ja.md) | [DISCLAIMER](i18n/DISCLAIMER.ja.md) |
| 한국어 | `ko` | [README.ko.md](i18n/README.ko.md) | [DISCLAIMER](i18n/DISCLAIMER.ko.md) |
| Español | `es` | [README.es.md](i18n/README.es.md) | [DISCLAIMER](i18n/DISCLAIMER.es.md) |
| Français | `fr` | [README.fr.md](i18n/README.fr.md) | [DISCLAIMER](i18n/DISCLAIMER.fr.md) |
| Deutsch | `de` | [README.de.md](i18n/README.de.md) | [DISCLAIMER](i18n/DISCLAIMER.de.md) |
| Italiano | `it` | [README.it.md](i18n/README.it.md) | [DISCLAIMER](i18n/DISCLAIMER.it.md) |
| Português (Brasil) | `pt-BR` | [README.pt-BR.md](i18n/README.pt-BR.md) | [DISCLAIMER](i18n/DISCLAIMER.pt-BR.md) |
| Русский | `ru` | [README.ru.md](i18n/README.ru.md) | [DISCLAIMER](i18n/DISCLAIMER.ru.md) |
| العربية | `ar` | [README.ar.md](i18n/README.ar.md) | [DISCLAIMER](i18n/DISCLAIMER.ar.md) |
| हिन्दी | `hi` | [README.hi.md](i18n/README.hi.md) | [DISCLAIMER](i18n/DISCLAIMER.hi.md) |
| Bahasa Indonesia | `id` | [README.id.md](i18n/README.id.md) | [DISCLAIMER](i18n/DISCLAIMER.id.md) |
| Tiếng Việt | `vi` | [README.vi.md](i18n/README.vi.md) | [DISCLAIMER](i18n/DISCLAIMER.vi.md) |
| ไทย | `th` | [README.th.md](i18n/README.th.md) | [DISCLAIMER](i18n/DISCLAIMER.th.md) |
| Türkçe | `tr` | [README.tr.md](i18n/README.tr.md) | [DISCLAIMER](i18n/DISCLAIMER.tr.md) |
| Nederlands | `nl` | [README.nl.md](i18n/README.nl.md) | [DISCLAIMER](i18n/DISCLAIMER.nl.md) |
| Polski | `pl` | [README.pl.md](i18n/README.pl.md) | [DISCLAIMER](i18n/DISCLAIMER.pl.md) |
| Українська | `uk` | [README.uk.md](i18n/README.uk.md) | [DISCLAIMER](i18n/DISCLAIMER.uk.md) |
| فارسی | `fa` | [README.fa.md](i18n/README.fa.md) | [DISCLAIMER](i18n/DISCLAIMER.fa.md) |
| Bahasa Melayu | `ms` | [README.ms.md](i18n/README.ms.md) | [DISCLAIMER](i18n/DISCLAIMER.ms.md) |

## 翻译文件位置

- 应用词典：`LanPageNative/assets/i18n/<代码>.tsv` 与 `LanPageWinJvm/resources/i18n/<代码>.tsv`（UTF-8，每行「中文原文<TAB>译文」）。
- 共享翻译引擎：`LanPageNative/src/com/lanpage/app/I18n.kt`（Android 与桌面端共用）。
- 手机端：仅使用 Android 原生控件（`TextView` / `Button` / `Spinner` / `Activity`），不引入 Miuix 或 Jetpack Compose 皮肤；原有原生界面布局保持不变，仅在「设置」卡片顶部新增语言下拉框。
- 桌面端：保持原有 Swing 原生界面与标签页布局，在「设置」页顶部新增语言下拉框；翻译只替换界面文字，不改控件结构。
- 网页管理后台：布局与样式保持不变，新增离线界面翻译脚本 `assets/admin/i18n.js`（英语、泰语完整词典；其余语言回退英文），打开后台时按服务器当前语言自动翻译界面，不调用任何在线翻译服务。

## 本地维护脚本

`tools/i18n_tool.py` 为离线工具，不联网、不调用任何在线翻译接口：

```bash
python3 tools/i18n_tool.py check                         # 校验 22 种语言、79 条词条、两端一致
python3 tools/i18n_tool.py lookup 启动服务               # 查看同一词条的全部译文
python3 tools/i18n_tool.py set en 启动服务 "Start Service"  # 手动修订并同步两端
python3 tools/i18n_tool.py sync                          # 从 Android 端同步到桌面端
```

## 应用内安全声明与免责声明

- Android：主界面底部「安全提示」卡片内新增「查看安全声明与免责声明」，点击弹出完整声明（当前语言摘要 + 中文 / English 完整条款）。
- Windows / Linux 桌面版：设置页底部新增「查看安全声明与免责声明」按钮，点击弹出完整声明窗口。
- 文档：根目录 `DISCLAIMER.md`、`SECURITY.md`，以及 22 种语言的 `docs/i18n/DISCLAIMER.<代码>.md`。
