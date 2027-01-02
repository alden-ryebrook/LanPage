#!/usr/bin/env bash
# 构建轻页 LanPage Windows/Linux 版（JVM 复用 Android 服务端内核 + 同一套网页后台）
# 产物：dist/lanpage.jar（已内嵌 resources/admin 后台资源）
# 之后在 Windows 上用 jlink + jpackage 打成自带运行时的 LanPage.exe。
set -euo pipefail
unset HTTP_PROXY HTTPS_PROXY http_proxy https_proxy ALL_PROXY all_proxy 2>/dev/null || true

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
APP="$ROOT/LanPageNative/src/com/lanpage/app"
JDK17="${JDK17_HOME:-/home/user/jdk-17.0.13+11}"
KOTLINC="${KOTLINC:-/home/user/kotlin-toolchain/kotlinc/bin/kotlinc}"

mkdir -p "$HERE/dist"
OUT="$HERE/dist/lanpage.jar"
rm -f "$OUT"

echo "==> 编译共享服务端内核 + Windows 桌面后端"
"$KOTLINC" -jvm-target 1.8 -no-reflect -include-runtime \
    -d "$OUT" \
    "$APP/NativeCore.kt" \
    "$APP/I18n.kt" \
    "$APP/LegalNotices.kt" \
    "$APP/Core.kt" \
    "$APP/SiteStore.kt" \
    "$APP/AdminBridge.kt" \
    "$APP/Accounts.kt" \
    "$APP/NetDiag.kt" \
    "$APP/FileTools.kt" \
    "$APP/LiveMonitor.kt" \
    "$APP/Firewall.kt" \
    "$APP/PingTool.kt" \
    "$APP/PingCenter.kt" \
    "$APP/LanDistance.kt" \
    "$APP/LocalStore.kt" \
    "$APP/TlsSupport.kt" \
    "$APP/SiteContent.kt" \
    "$APP/DownloadQueue.kt" \
    "$APP/ExtractCodes.kt" \
    "$APP/FormLinkStore.kt" \
    "$APP/SiteOptions.kt" \
    "$APP/SecurityStores.kt" \
    "$APP/DirectSource.kt" \
    "$APP/WebPages.kt" \
    "$APP/AdminJson.kt" \
    "$APP/Totp.kt" \
    "$APP/Markdown.kt" \
    "$APP/LocalDns.kt" \
    "$APP/Deploy.kt" \
    "$APP/SiteGateLog.kt" \
    "$APP/HttpServer.kt" \
    "$HERE/src/com/lanpage/win/DesktopBackend.kt" \
    "$HERE/src/com/lanpage/win/AppEnv.kt" \
    "$HERE/src/com/lanpage/win/Main.kt" \
    "$HERE/src/com/lanpage/win/GuiMain.kt" \
    "$HERE/src/com/lanpage/win/DesktopBridge.kt"

echo "==> 内嵌后台网页资源与示例聊天室（与 Android 3.5.0 assets 逐字节一致）"
"$JDK17/bin/jar" uf "$OUT" -C "$HERE/resources" admin -C "$HERE/resources" chat-demo-site -C "$HERE/resources" i18n -C "$HERE/resources" legal

echo "==> 明确入口 Main-Class（命令行版 com.lanpage.win.MainKt；GUI 入口类 com.lanpage.win.GuiEntry）"
MF="$HERE/dist/manifest-add.txt"
printf 'Main-Class: com.lanpage.win.MainKt\n' > "$MF"
"$JDK17/bin/jar" ufm "$OUT" "$MF"
rm -f "$MF"

echo "==> 校验"
"$JDK17/bin/jar" tf "$OUT" | grep -E '^admin/|^com/lanpage/win/' | sort
ls -l "$OUT"
sha256sum "$OUT"