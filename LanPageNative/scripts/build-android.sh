#!/usr/bin/env bash
# Build 轻页 LanPage 0.0.1 (Kotlin + C++ + web admin assets) without Gradle.
# Usage: bash scripts/build-android.sh
set -euo pipefail
unset HTTP_PROXY HTTPS_PROXY http_proxy https_proxy ALL_PROXY all_proxy 2>/dev/null || true

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${ANDROID_SDK_ROOT:-/home/user/android-sdk}"
BT="$SDK/build-tools/35.0.0"
PLATFORM="$SDK/platforms/android-35/android.jar"
NDK="${ANDROID_NDK_ROOT:-/home/user/android-toolchain/android-ndk-r27c}"
TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
JDK17="${JDK17_HOME:-/home/user/jdk-17.0.13+11}"
KOTLINC="${KOTLINC:-/home/user/kotlin-toolchain/kotlinc/bin/kotlinc}"
KOTLIN_STDLIB="${KOTLIN_STDLIB:-/home/user/kotlin-toolchain/kotlinc/lib/kotlin-stdlib.jar}"
ZXING="${ZXING_CORE_JAR:-/home/user/android-toolchain/libs/zxing-core-3.5.3.jar}"
VERSION_NAME="0.0.1"
VERSION_CODE="1"
KEYSTORE_PATH="${KEYSTORE_PATH:-$ROOT/android/lanpage-release.keystore}"
KEYSTORE_PASS="${KEYSTORE_PASS:-}"
KEY_ALIAS="${KEY_ALIAS:-lanpage}"
if [ ! -f "$KEYSTORE_PATH" ]; then echo "缺少签名 keystore: $KEYSTORE_PATH（可用 keytool 生成并设置 KEYSTORE_PATH / KEYSTORE_PASS / KEY_ALIAS）" >&2; exit 1; fi
if [ -z "$KEYSTORE_PASS" ]; then echo "请设置 KEYSTORE_PASS 环境变量" >&2; exit 1; fi

for required in "$BT/aapt2" "$BT/d8" "$BT/zipalign" "$BT/apksigner" "$PLATFORM" "$KOTLINC" "$KOTLIN_STDLIB" "$ZXING" "$JDK17/bin/javac" "$JDK17/bin/jar"; do
    if [ ! -e "$required" ]; then
        echo "缺少构建依赖: $required" >&2
        exit 1
    fi
done

BUILD="$ROOT/build"
rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/classes" "$BUILD/app-classes" "$BUILD/dex" "$BUILD/package" "$BUILD/libs" "$ROOT/dist"

echo "==> [1/8] 编译 C++ 核心 (NDK r27c, 3 ABI)"
build_cpp() {
    local abi="$1" cc="$2" extra="$3"
    mkdir -p "$BUILD/libs/$abi"
    # The source uses no C++ stdlib objects, so -nostdlib++ keeps the .so tiny
    # and avoids shipping libc++_shared.so.
    "$TC/$cc" -shared -fPIC -O2 -fvisibility=hidden -nostdlib++ \
        -Wall -Wextra -Werror \
        -Wl,--gc-sections $extra \
        -o "$BUILD/libs/$abi/liblanpage_core.so" \
        "$ROOT/cpp/lanpage_core.cpp"
    echo "    $abi: $(stat -c%s "$BUILD/libs/$abi/liblanpage_core.so") bytes"
}
build_cpp "arm64-v8a" "aarch64-linux-android26-clang++" "-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384"
build_cpp "armeabi-v7a" "armv7a-linux-androideabi26-clang++" ""
build_cpp "x86_64" "x86_64-linux-android26-clang++" "-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384"

echo "==> [2/8] aapt2 编译资源"
"$BT/aapt2" compile --dir "$ROOT/res" -o "$BUILD/res.zip"

echo "==> [3/8] aapt2 链接清单与资源"
"$BT/aapt2" link \
    -o "$BUILD/base.apk" \
    -I "$PLATFORM" \
    --manifest "$ROOT/AndroidManifest.xml" \
    "$BUILD/res.zip" \
    -A "$ROOT/assets" \
    --java "$BUILD/gen" \
    --min-sdk-version 26 \
    --target-sdk-version 34 \
    --version-code "$VERSION_CODE" \
    --version-name "$VERSION_NAME" \
    --auto-add-overlay

echo "==> [4/8] javac 编译 R.java (直接输出到 app-classes，保证 R 进入 dex)"
"$JDK17/bin/javac" -source 8 -target 8 -Xlint:-options -encoding UTF-8 \
    -classpath "$PLATFORM" -d "$BUILD/app-classes" \
    "$BUILD/gen/com/lanpage/app/R.java"

echo "==> [5/8] kotlinc 编译 Kotlin 源码"
"$KOTLINC" -jvm-target 1.8 -no-stdlib -no-reflect -module-name LanPage \
    -classpath "$PLATFORM:$KOTLIN_STDLIB:$ZXING:$BUILD/app-classes" \
    -d "$BUILD/app-classes" \
    "$ROOT"/src/com/lanpage/app/*.kt

"$JDK17/bin/jar" cf "$BUILD/app.jar" -C "$BUILD/app-classes" .

echo "==> [6/8] d8 转换 dex (app + kotlin-stdlib + zxing)"
"$BT/d8" --release --min-api 26 --lib "$PLATFORM" \
    --output "$BUILD/dex" \
    "$BUILD/app.jar" "$KOTLIN_STDLIB" "$ZXING"
ls -l "$BUILD/dex"

echo "==> [7/8] 组装 APK (resources + dex + native libs)"
cp "$BUILD/base.apk" "$BUILD/package/unsigned.apk"
(cd "$BUILD/dex" && zip -q "$BUILD/package/unsigned.apk" classes*.dex)
(cd "$BUILD/libs" && zip -q -r "$BUILD/package/unsigned.apk" .)
"$BT/zipalign" -P 16 -f 4 "$BUILD/package/unsigned.apk" "$BUILD/package/aligned.apk"

echo "==> [8/8] 签名并校验"
OUT="$ROOT/dist/LanPage-$VERSION_NAME.apk"
"$BT/apksigner" sign \
    --ks "$KEYSTORE_PATH" \
    --ks-key-alias "$KEY_ALIAS" \
    --ks-pass "pass:$KEYSTORE_PASS" \
    --key-pass "pass:$KEYSTORE_PASS" \
    --min-sdk-version 26 \
    --out "$OUT" \
    "$BUILD/package/aligned.apk"
"$BT/apksigner" verify --verbose --print-certs "$OUT"
"$BT/zipalign" -c -P 16 4 "$OUT"
echo
echo "APK: $OUT"
ls -lh "$OUT"
sha256sum "$OUT"