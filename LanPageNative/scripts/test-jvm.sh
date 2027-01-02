#!/usr/bin/env bash
# Run the desktop JVM tests (pure-Kotlin multi-site HTTP server + admin API + host-JNI check).
# Usage: bash scripts/test-jvm.sh
set -euo pipefail
unset HTTP_PROXY HTTPS_PROXY http_proxy https_proxy ALL_PROXY all_proxy 2>/dev/null || true

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
if [ -z "${JDK17_HOME:-}" ]; then
  if [ -d "/home/user/jdk-17.0.13+11" ]; then JDK17_HOME="/home/user/jdk-17.0.13+11"
  elif [ -n "${JAVA_HOME:-}" ]; then JDK17_HOME="$JAVA_HOME"
  else JDK17_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")"; fi
fi
JDK17="$JDK17_HOME"
if [ -z "${KOTLINC:-}" ]; then
  if [ -x "/home/user/kotlin-toolchain/kotlinc/bin/kotlinc" ]; then KOTLINC="/home/user/kotlin-toolchain/kotlinc/bin/kotlinc"
  else KOTLINC="$(command -v kotlinc || true)"; fi
fi
if [ ! -x "$KOTLINC" ]; then echo "找不到 kotlinc" >&2; exit 1; fi
OUT="${TMPDIR:-/tmp}/lanpage-jvm-tests"
rm -rf "$OUT"
mkdir -p "$OUT/classes"

echo "==> 编译纯 JVM 测试（NativeCore / Core / SiteStore / AdminBridge / LocalStore / HttpServer / ServerSmokeTest）"
"$KOTLINC" -jvm-target 1.8 -no-reflect -include-runtime \
    -d "$OUT/lanpage-test.jar" \
    "$ROOT/src/com/lanpage/app/NativeCore.kt" \
    "$ROOT/src/com/lanpage/app/Core.kt" \
    "$ROOT/src/com/lanpage/app/SiteStore.kt" \
    "$ROOT/src/com/lanpage/app/AdminBridge.kt" \
    "$ROOT/src/com/lanpage/app/Accounts.kt" \
    "$ROOT/src/com/lanpage/app/NetDiag.kt" \
    "$ROOT/src/com/lanpage/app/FileTools.kt" \
    "$ROOT/src/com/lanpage/app/LiveMonitor.kt" \
    "$ROOT/src/com/lanpage/app/Firewall.kt" \
    "$ROOT/src/com/lanpage/app/PingTool.kt" \
    "$ROOT/src/com/lanpage/app/PingCenter.kt" \
    "$ROOT/src/com/lanpage/app/LanDistance.kt" \
    "$ROOT/src/com/lanpage/app/LocalStore.kt" \
    "$ROOT/src/com/lanpage/app/TlsSupport.kt" \
    "$ROOT/src/com/lanpage/app/SiteContent.kt" \
    "$ROOT/src/com/lanpage/app/SiteOptions.kt" \
    "$ROOT/src/com/lanpage/app/SecurityStores.kt" \
    "$ROOT/src/com/lanpage/app/DirectSource.kt" \
    "$ROOT/src/com/lanpage/app/WebPages.kt" \
    "$ROOT/src/com/lanpage/app/AdminJson.kt" \
    "$ROOT/src/com/lanpage/app/Totp.kt" \
    "$ROOT/src/com/lanpage/app/Markdown.kt" \
    "$ROOT/src/com/lanpage/app/LocalDns.kt" \
    "$ROOT/src/com/lanpage/app/Deploy.kt" \
    "$ROOT/src/com/lanpage/app/SiteGateLog.kt" \
    "$ROOT/src/com/lanpage/app/HttpServer.kt" \
    "$ROOT/tests/ServerSmokeTest.kt"

echo "==> 运行 JVM 测试"
"$JDK17/bin/java" -Dlanpage.assets="$ROOT/assets" -jar "$OUT/lanpage-test.jar"

echo "==> 编译宿主机版 C++ JNI 库并运行对照测试"
g++ -shared -fPIC -O2 \
    -I"$JDK17/include" -I"$JDK17/include/linux" \
    -o "$OUT/liblanpage_core.so" "$ROOT/cpp/lanpage_core.cpp"
"$JDK17/bin/javac" -encoding UTF-8 -cp "$OUT/lanpage-test.jar" -d "$OUT/classes" "$ROOT/tests/HostNativeCheck.java"
"$JDK17/bin/java" -Djava.library.path="$OUT" \
    -cp "$OUT/lanpage-test.jar:$OUT/classes" HostNativeCheck