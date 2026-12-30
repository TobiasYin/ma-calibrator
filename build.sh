#!/usr/bin/env bash
# Portable zero-Gradle build & test script for MA Calibrator Android APK.
# Supports macOS, Linux, and GitHub Actions (auto-detects Android SDK & build-tools).
#
# Usage:
#   ./build.sh            # Build & sign debug APK
#   ./build.sh --test     # Run JVM DSP & delay-math unit tests only
#   ./build.sh --install  # Build & install to connected Android device via ADB
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT_DIR="$SCRIPT_DIR/build"
APK_OUT="$OUT_DIR/ma-calibrator-debug.apk"

run_tests() {
    local test_dir="$OUT_DIR/test-classes"
    rm -rf "$test_dir"
    mkdir -p "$test_dir"
    echo "[test] Compiling and running JVM DSP & DelayMath unit tests..."
    javac --release 11 -d "$test_dir" \
        "$SCRIPT_DIR/src/io/github/tobiasyin/macalibrator/ChirpDetector.java" \
        "$SCRIPT_DIR/src/io/github/tobiasyin/macalibrator/DelayMath.java" \
        "$SCRIPT_DIR/test/CalibrationSelfTest.java"
    java -cp "$test_dir" io.github.tobiasyin.macalibrator.CalibrationSelfTest
}

if [[ "${1:-}" == "--test" ]]; then
    run_tests
    exit 0
fi

find_sdk_root() {
    local candidates=(
        "${ANDROID_SDK_ROOT:-}"
        "${ANDROID_HOME:-}"
        "$HOME/Library/Android/sdk"
        "$HOME/Android/Sdk"
        "/opt/homebrew/share/android-commandlinetools"
        "/usr/local/share/android-commandlinetools"
        "/usr/local/lib/android/sdk"
    )
    for d in "${candidates[@]}"; do
        if [[ -n "$d" && -d "$d/platforms" && -d "$d/build-tools" ]]; then
            echo "$d"
            return 0
        fi
    done
    return 1
}

SDK_ROOT="$(find_sdk_root || true)"
if [[ -z "$SDK_ROOT" ]]; then
    echo "ERROR: Android SDK not found. Set ANDROID_SDK_ROOT or ANDROID_HOME." >&2
    exit 1
fi

PLATFORM_DIR="$(find "$SDK_ROOT/platforms" -mindepth 1 -maxdepth 1 -type d -name 'android-*' | sort -V | tail -n 1)"
BUILD_TOOLS="$(find "$SDK_ROOT/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
PLATFORM_JAR="$PLATFORM_DIR/android.jar"

for req in "$PLATFORM_JAR" "$BUILD_TOOLS/aapt2" "$BUILD_TOOLS/d8" "$BUILD_TOOLS/zipalign" "$BUILD_TOOLS/apksigner"; do
    if [[ ! -e "$req" ]]; then
        echo "ERROR: Missing Android SDK tool/jar: $req" >&2
        exit 1
    fi
done

KEYSTORE="${ANDROID_KEYSTORE:-${HOME}/.android/debug.keystore}"
if [[ ! -f "$KEYSTORE" ]]; then
    mkdir -p "$(dirname "$KEYSTORE")"
    keytool -genkeypair -v -keystore "$KEYSTORE" -storepass android \
        -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 \
        -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
fi

echo "Using SDK: $SDK_ROOT"
echo "Using platform: $(basename "$PLATFORM_DIR"), build-tools: $(basename "$BUILD_TOOLS")"

rm -rf "$OUT_DIR"
mkdir -p "$OUT_DIR/res_compiled" "$OUT_DIR/gen" "$OUT_DIR/classes" "$OUT_DIR/dex"

echo "[1/5] Compiling resources with aapt2..."
"$BUILD_TOOLS/aapt2" compile --dir "$SCRIPT_DIR/res" -o "$OUT_DIR/res_compiled/res.zip"

echo "[2/5] Linking resources and manifest..."
"$BUILD_TOOLS/aapt2" link \
    -o "$OUT_DIR/unaligned.apk" \
    -I "$PLATFORM_JAR" \
    --manifest "$SCRIPT_DIR/AndroidManifest.xml" \
    --java "$OUT_DIR/gen" \
    --min-sdk-version 26 \
    --target-sdk-version 35 \
    "$OUT_DIR/res_compiled/res.zip"

echo "[3/5] Compiling Java sources..."
JAVA_FILES=()
while IFS= read -r f; do
    JAVA_FILES+=("$f")
done < <(find "$SCRIPT_DIR/src" "$OUT_DIR/gen" -name '*.java' | sort)

javac \
    --release 11 \
    -classpath "$PLATFORM_JAR" \
    -d "$OUT_DIR/classes" \
    "${JAVA_FILES[@]}"

echo "[4/5] Dexing with d8..."
CLASS_FILES=()
while IFS= read -r f; do
    CLASS_FILES+=("$f")
done < <(find "$OUT_DIR/classes" -name '*.class' | sort)

"$BUILD_TOOLS/d8" \
    --min-api 26 \
    --lib "$PLATFORM_JAR" \
    --output "$OUT_DIR/dex" \
    "${CLASS_FILES[@]}"

echo "[5/5] Packaging, zipaligning, and signing APK..."
cp "$OUT_DIR/unaligned.apk" "$OUT_DIR/packaged.apk"
(cd "$OUT_DIR/dex" && zip -q -u "$OUT_DIR/packaged.apk" classes*.dex)
"$BUILD_TOOLS/zipalign" -f -p 4 "$OUT_DIR/packaged.apk" "$APK_OUT"
"$BUILD_TOOLS/apksigner" sign \
    --ks "$KEYSTORE" \
    --ks-key-alias androiddebugkey \
    --ks-pass pass:android \
    --key-pass pass:android \
    "$APK_OUT"
"$BUILD_TOOLS/apksigner" verify "$APK_OUT"

echo "Built APK: $APK_OUT ($(wc -c < "$APK_OUT" | tr -d ' ') bytes)"

if [[ "${1:-}" == "--install" ]]; then
    if [[ -n "${ADB_PORT:-}" ]]; then
        echo "Installing via ADB port $ADB_PORT..."
        adb -P "$ADB_PORT" install --no-incremental -r "$APK_OUT"
    else
        echo "Installing via ADB..."
        adb install --no-incremental -r "$APK_OUT"
    fi
fi
