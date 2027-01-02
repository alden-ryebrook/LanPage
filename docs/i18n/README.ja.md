# 轻页 LanPage 0.0.2

轻页 LanPage は LAN 向けの静的 Web サイトサーバー＋Web 管理パネルです。Android スマートフォン、Windows PC、Linux 端末を同じ Wi‑Fi 内の小さな Web サーバーにできます。

## 主な機能

- マルチサイトホスティング：各サイトは `http://端末IP:ポート/サイト名/` で公開。トップページ、ディレクトリ一覧、単一ファイル共有、カスタムドメイン、バインド IP に対応。
- Web 管理パネル：`/admin/` でサイト、アクセス制御、訪問者、監査ログ、リアルタイムリクエスト、ネットワークツール、HTTPS、NAS、ワンクリック配信を管理。
- オンラインビューア：画像、音声・動画、PDF、テキスト、Markdown をプレビュー。ZIP の読み取り閲覧とハッシュ検証。
- LAN NAS：`/nas/` で閲覧、アップロード、ダウンロード、フォルダ作成。LAN とループバックのみ許可。
- ネットワークツール：速度測定、IP/ポート検査、Ping、受信 Ping 監視、LAN 距離推定、アプリ層ファイアウォール。
- 22 言語：アプリに 22 言語の UI を内蔵。Android はネイティブ Android View のまま（Miuix/Compose スキンなし）。

## プロジェクト構成

```text
LanPageNative/   Android + shared server core + web admin assets
LanPageWinJvm/   Windows / Linux desktop (JVM + Swing native UI)
docs/i18n/       README translations (22 languages)
VERSION          0.0.2
```

## ビルド

```bash
cd LanPageWinJvm && bash build.sh
cd LanPageNative && bash scripts/build-android.sh
```

## バージョン

現在の統一バージョン：**0.0.2**（Android `versionName=0.0.2` / `versionCode=1`、デスクトップ `KERNEL_VERSION` / `APP_VERSION`、Web 管理画面 `v0.0.2`）。

## License

[MIT](../../LICENSE)

## セキュリティと免責事項

本プロジェクトは「現状のまま」提供され、明示または黙示の保証はありません。法的に許可されたネットワークと端末でのみ使用し、無許可のアクセス、攻撃、他者の権利侵害に使用しないでください。利用によるリスクと結果は利用者が負い、法律で認められる最大限の範囲で開発者および貢献者は責任を負いません。詳細は DISCLAIMER.md と SECURITY.md を参照してください。

[完整条款 / Full disclaimer](../../DISCLAIMER.md) · [安全策略 / Security policy](../../SECURITY.md)
