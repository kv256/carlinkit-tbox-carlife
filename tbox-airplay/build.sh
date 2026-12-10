#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK_DIR="${ANDROID_SDK_DIR:-$HOME/Library/Android/sdk}"
if [ ! -d "$SDK_DIR" ] && [ -d "$ROOT/../../android-sdk" ]; then
  SDK_DIR="$ROOT/../../android-sdk"
fi
ANDROID_JAR="$SDK_DIR/platforms/android-28/android.jar"
BUILD_TOOLS="$(ls -d "$SDK_DIR/build-tools/"* 2>/dev/null | sort -V | tail -n 1)"
AAPT2="$BUILD_TOOLS/aapt2"
D8="$BUILD_TOOLS/d8"
ZIPALIGN="$BUILD_TOOLS/zipalign"
APKSIGNER="$BUILD_TOOLS/apksigner"

KEYSTORE="${TBOX_KEYSTORE:-$ROOT/../.keystore/usbswitch-release.jks}"
KEY_ALIAS="${TBOX_KEY_ALIAS:-usbswitch}"
KEY_PASS="${TBOX_KEY_PASS:-tboxusbswitch}"

PREBUILT_ARM64="$ROOT/prebuilt/arm64-v8a"
if [ ! -f "$PREBUILT_ARM64/libnqptp.so" ] || [ ! -f "$PREBUILT_ARM64/libshairport_sync.so" ]; then
  echo "Missing prebuilt arm64 binaries in $PREBUILT_ARM64 (libnqptp.so, libshairport_sync.so)" >&2
  exit 1
fi

OUT="$ROOT/build"
rm -rf "$OUT"
mkdir -p "$OUT/res_flat" "$OUT/gen" "$OUT/classes" "$OUT/dex" "$OUT/apk_stage/lib/arm64-v8a"

"$AAPT2" compile --dir "$ROOT/app/res" -o "$OUT/res_flat/res.zip"
"$AAPT2" link \
  -I "$ANDROID_JAR" \
  --manifest "$ROOT/app/AndroidManifest.xml" \
  --java "$OUT/gen" \
  -o "$OUT/unsigned.apk" \
  "$OUT/res_flat/res.zip"

find "$ROOT/app/src" "$OUT/gen" -name "*.java" > "$OUT/sources.list"
javac -source 8 -target 8 -encoding UTF-8 -cp "$ANDROID_JAR" -d "$OUT/classes" @"$OUT/sources.list"

CLASS_FILES=()
while IFS= read -r -d '' f; do
  CLASS_FILES+=("$f")
done < <(find "$OUT/classes" -name "*.class" -print0)

"$D8" --min-api 26 --lib "$ANDROID_JAR" --output "$OUT/dex" "${CLASS_FILES[@]}"

# Pack classes.dex + arm64 native binaries into APK
cp "$OUT/dex/classes.dex" "$OUT/apk_stage/classes.dex"
cp "$PREBUILT_ARM64/libnqptp.so" "$OUT/apk_stage/lib/arm64-v8a/libnqptp.so"
cp "$PREBUILT_ARM64/libshairport_sync.so" "$OUT/apk_stage/lib/arm64-v8a/libshairport_sync.so"

(cd "$OUT/apk_stage" && zip -q -u "$OUT/unsigned.apk" classes.dex lib/arm64-v8a/libnqptp.so lib/arm64-v8a/libshairport_sync.so)

"$ZIPALIGN" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
"$APKSIGNER" sign \
  --ks "$KEYSTORE" \
  --ks-key-alias "$KEY_ALIAS" \
  --ks-pass "pass:$KEY_PASS" \
  --key-pass "pass:$KEY_PASS" \
  --out "$OUT/TboxAirPlay.apk" \
  "$OUT/aligned.apk"

ls -lh "$OUT/TboxAirPlay.apk"
shasum -a 256 "$OUT/TboxAirPlay.apk"
