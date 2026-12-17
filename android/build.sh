#!/usr/bin/env bash
# Сборка подписанного APK MX Print для Android 8+ (проверено на Android SDK 36).
#
# Зависимости:
#   * JDK 17 (JAVA_HOME)
#   * Android SDK platform 36 и build-tools 36.0.0 (ANDROID_HOME или ANDROID_SDK_ROOT)
#   * keytool из JDK и apksigner/aapt2/d8/zipalign из build-tools
#
# Ключ подписи создаётся один раз в ~/.config/mxprint/android.keystore
# (пароль mxprint). Тот же ключ нужен для установки обновлений поверх старой версии.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
cd "$HERE"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
BT_VERSION="${BUILD_TOOLS_VERSION:-36.0.0}"
PLATFORM="${ANDROID_PLATFORM:-android-36}"
BT="$SDK/build-tools/$BT_VERSION"
ANDROID_JAR="$SDK/platforms/$PLATFORM/android.jar"

if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/javac" ]]; then
    JAVA_BIN="$JAVA_HOME/bin"
else
    JAVA_BIN="$(dirname "$(command -v javac)")"
fi

for bin in aapt2 d8 zipalign apksigner; do
    [[ -x "$BT/$bin" ]] || { echo "Не найден $BT/$bin — установите Android SDK build-tools $BT_VERSION" >&2; exit 1; }
done
[[ -f "$ANDROID_JAR" ]] || { echo "Не найден $ANDROID_JAR — установите platform $PLATFORM" >&2; exit 1; }
[[ -x "$JAVA_BIN/javac" ]] || { echo "Не найден javac (нужен JDK 17)" >&2; exit 1; }

rm -rf build
mkdir -p build/gen build/classes build/dex

"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/base.apk \
    -I "$ANDROID_JAR" \
    --manifest AndroidManifest.xml \
    build/res.zip \
    --java build/gen \
    --min-sdk-version 26 \
    --target-sdk-version 36 \
    --version-code "${VERSION_CODE:-1}" \
    --version-name "${VERSION_NAME:-0.1.0}"

"$JAVA_BIN/javac" --release 8 -nowarn \
    -classpath "$ANDROID_JAR" -encoding UTF-8 \
    -d build/classes \
    $(find src build/gen -name '*.java')

"$BT/d8" --release --lib "$ANDROID_JAR" --min-api 26 \
    --output build/dex \
    $(find build/classes -name '*.class')

cp build/base.apk build/unsigned.apk
( cd build/dex && zip -q -j ../unsigned.apk classes.dex )
"$BT/zipalign" -f -p 4 build/unsigned.apk build/aligned.apk

KEYSTORE="${MXPRINT_KEYSTORE:-$HOME/.config/mxprint/android.keystore}"
KEY_ALIAS="mxprint"
STORE_PASS="mxprint"
mkdir -p "$(dirname "$KEYSTORE")"
if [[ ! -f "$KEYSTORE" ]]; then
    "$JAVA_BIN/keytool" -genkeypair -keystore "$KEYSTORE" -storepass "$STORE_PASS" \
        -keypass "$STORE_PASS" -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 \
        -validity 10000 -dname "CN=MX Print, OU=Local, O=MX Print, L=Local, ST=Local, C=RU" >/dev/null 2>&1
fi

"$BT/apksigner" sign --ks "$KEYSTORE" --ks-key-alias "$KEY_ALIAS" \
    --ks-pass "pass:$STORE_PASS" --key-pass "pass:$STORE_PASS" \
    --out mxprint-android.apk build/aligned.apk
"$BT/apksigner" verify --verbose mxprint-android.apk | head -8
echo "Готово: $HERE/mxprint-android.apk"
