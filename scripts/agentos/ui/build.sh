#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../.." && pwd)"

SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
VERSION_CODE=""
VERSION_NAME=""
# Signing key: CLI flags > AGENTOS_* environment variables > fixed testkey default
# (local developers keep working out of the box with app/signing/wayondroid-testkey.jks).
KEYSTORE="${AGENTOS_KEYSTORE:-$REPO_ROOT/app/signing/wayondroid-testkey.jks}"
KS_ALIAS="${AGENTOS_KEY_ALIAS:-wayondroid-testkey}"
KS_PASS="${AGENTOS_STORE_PASS:-wayondroid-testkey}"
KEY_PASS="${AGENTOS_KEY_PASS:-$KS_PASS}"
OUTPUT_APK=""
WITH_VOSK="false"
VOSK_WORKDIR=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --sdk-root) SDK_ROOT="$2"; shift 2 ;;
    --version-code) VERSION_CODE="$2"; shift 2 ;;
    --version-name) VERSION_NAME="$2"; shift 2 ;;
    --keystore) KEYSTORE="$2"; shift 2 ;;
    --ks-alias|--key-alias) KS_ALIAS="$2"; shift 2 ;;
    --ks-pass|--store-pass) KS_PASS="$2"; KEY_PASS="${AGENTOS_KEY_PASS:-$2}"; shift 2 ;;
    --key-pass) KEY_PASS="$2"; shift 2 ;;
    --output) OUTPUT_APK="$2"; shift 2 ;;
    --with-vosk) WITH_VOSK="true"; shift ;;
    --vosk-workdir) VOSK_WORKDIR="$2"; shift 2 ;;
    *) echo "Unknown argument: $1" >&2; exit 2 ;;
  esac
done

if [[ -z "$SDK_ROOT" || ! -d "$SDK_ROOT" ]]; then
  echo "ANDROID_SDK_ROOT / ANDROID_HOME is not set or missing" >&2
  exit 1
fi

BUILD_TOOLS_DIR="$(find "$SDK_ROOT/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
ANDROID_JAR="$(find "$SDK_ROOT/platforms" -mindepth 2 -maxdepth 2 -name android.jar | sort -V | tail -n 1)"
AAPT2="$BUILD_TOOLS_DIR/aapt2"
D8_JAR="$BUILD_TOOLS_DIR/lib/d8.jar"
ZIPALIGN="$BUILD_TOOLS_DIR/zipalign"
APKSIGNER_JAR="$BUILD_TOOLS_DIR/lib/apksigner.jar"

for f in "$ANDROID_JAR" "$AAPT2" "$D8_JAR" "$ZIPALIGN" "$APKSIGNER_JAR"; do
  if [[ ! -f "$f" ]]; then
    echo "Required SDK tool missing: $f" >&2
    exit 1
  fi
done

if [[ -z "$VERSION_CODE" ]]; then
  COUNT="$(git -C "$REPO_ROOT" rev-list --count HEAD 2>/dev/null || echo 1)"
  VERSION_CODE=$((10000 + COUNT))
fi
if [[ -z "$VERSION_NAME" ]]; then
  SHORT_SHA="$(git -C "$REPO_ROOT" rev-parse --short=12 HEAD 2>/dev/null || echo unknown)"
  VERSION_NAME="0.1.0-alpha+${SHORT_SHA}"
fi
if [[ -z "$OUTPUT_APK" ]]; then
  OUTPUT_APK="$REPO_ROOT/dist/AgentOS.apk"
fi
mkdir -p "$(dirname "$OUTPUT_APK")"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

mkdir -p "$WORK/classes"
"$AAPT2" compile --dir "$SCRIPT_DIR/res" -o "$WORK/resources.zip"
sed -E -e "s/android:versionCode=\"[^\"]*\"/android:versionCode=\"$VERSION_CODE\"/" -e "s/android:versionName=\"[^\"]*\"/android:versionName=\"$VERSION_NAME\"/" "$SCRIPT_DIR/AndroidManifest.xml" > "$WORK/AndroidManifest.xml"
"$AAPT2" link -o "$WORK/unsigned.apk" -I "$ANDROID_JAR" --manifest "$WORK/AndroidManifest.xml" "$WORK/resources.zip"

mapfile -t SOURCES < <(find "$SCRIPT_DIR/src" -name '*.java' | sort)
javac --release 8 -encoding UTF-8 -classpath "$ANDROID_JAR" -d "$WORK/classes" "${SOURCES[@]}"
jar cf "$WORK/classes.jar" -C "$WORK/classes" .
java -cp "$D8_JAR" com.android.tools.r8.D8   --release --min-api 26 --lib "$ANDROID_JAR"   --output "$WORK" "$WORK/classes.jar"
jar uf "$WORK/unsigned.apk" -C "$WORK" classes.dex

if [[ "$WITH_VOSK" == "true" ]]; then
  SPEECH_WORK="${VOSK_WORKDIR:-$WORK/vosk}"
  mkdir -p "$SPEECH_WORK"
  python3 "$SCRIPT_DIR/native/prepare.py" "$SPEECH_WORK" >/dev/null
  NDK_CLANG="$(find "$SDK_ROOT/ndk" -path '*/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android26-clang' 2>/dev/null | sort -V | tail -n 1)"
  if [[ -z "$NDK_CLANG" || ! -x "$NDK_CLANG" ]]; then
    echo "Android NDK aarch64-linux-android26-clang not found under $SDK_ROOT/ndk" >&2
    exit 1
  fi
  "$NDK_CLANG" -shared -O2 -fPIC     -Wl,-soname,libmandarin.so     -Wl,-z,max-page-size=16384     -Wl,-z,relro -Wl,-z,now     "$SCRIPT_DIR/native/mandarin.c"     -ldl     -o "$SPEECH_WORK/package/lib/arm64-v8a/libmandarin.so"
  # Store voice-model.zip uncompressed (-0) or normal; jar uf matches build.ps1
  jar uf "$WORK/unsigned.apk"     -C "$SPEECH_WORK/package" assets     -C "$SPEECH_WORK/package" lib
fi

"$ZIPALIGN" -f -p 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"

if [[ ! -f "$KEYSTORE" ]]; then
  echo "Keystore not found: $KEYSTORE" >&2
  exit 1
fi

java -jar "$APKSIGNER_JAR" sign   --ks "$KEYSTORE"   --ks-key-alias "$KS_ALIAS"   --ks-pass "pass:$KS_PASS"   --key-pass "pass:$KEY_PASS"   --out "$WORK/signed.apk"   "$WORK/aligned.apk"

java -jar "$APKSIGNER_JAR" verify --print-certs "$WORK/signed.apk" >/dev/null
mv -f "$WORK/signed.apk" "$OUTPUT_APK"
echo "$OUTPUT_APK"
