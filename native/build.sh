#!/usr/bin/env bash
set -euo pipefail
export LC_ALL=C

native_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
repo_dir=$(dirname "$native_dir")
sdk_root=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}
output_dir="$native_dir/dist"
version_code=""
version_name=""
codex_version=0.179.0
codex_url="https://registry.npmjs.org/@openai/codex/-/codex-${codex_version}-linux-arm64.tgz"
codex_archive_sha256=8a712f8d26f108851f47c6c0ae84d6992b2e885bf5ef7754327824226307c233
codex_binary_sha256=ee3d5dc0b4aa3dd3ad758d580b91dac0e88a464d24e49c4e506d965969bbf6ac
codex_archive=""
ephemeral_signing=false
application_id=ai.agentos.nativeprobe
compile_sdk=36
target_sdk=36
min_sdk=34
build_tools_version=36.0.0

die() { printf '%s\n' "$*" >&2; exit 1; }

while (($#)); do
  case "$1" in
    --sdk-root|--output-dir|--codex-archive|--version-code|--version-name)
      (($# >= 2)) && [[ -n "$2" ]] || die "Missing argument for $1"
      case "$1" in
        --sdk-root) sdk_root=$2 ;;
        --output-dir) output_dir=$2 ;;
        --codex-archive) codex_archive=$2 ;;
        --version-code) version_code=$2 ;;
        --version-name) version_name=$2 ;;
      esac
      shift 2 ;;
    --ephemeral-signing) ephemeral_signing=true; shift ;;
    -h|--help)
      cat <<'EOF'
Usage: bash native/build.sh [--sdk-root DIR] [--output-dir DIR]
       [--codex-archive FILE] [--version-code N] [--version-name NAME]
       [--ephemeral-signing]

Requires Linux/WSL, Bash, Python 3, Go, JDK 17+, Android SDK platform 36
and build-tools 36.0.0. Uses ANDROID_SDK_ROOT or ANDROID_HOME by default.
Pass the official Codex npm tarball for an offline build with installed tools.
The default signs with a persistent local test key. The CI option generates
an independent disposable test key. Both produce sideloadable test builds.
EOF
      exit 0 ;;
    *) die "Unknown option: $1" ;;
  esac
done

[[ -n "$sdk_root" ]] || die 'Set ANDROID_SDK_ROOT, ANDROID_HOME, or --sdk-root.'
build_tools="$sdk_root/build-tools/$build_tools_version"
android_jar="$sdk_root/platforms/android-$compile_sdk/android.jar"
for file in "$android_jar" "$build_tools/aapt2" "$build_tools/zipalign" \
    "$build_tools/lib/d8.jar" "$build_tools/lib/apksigner.jar"; do
  [[ -r "$file" ]] || die "Android SDK component missing: $file"
done
for command in git go java javac jar keytool python3 sha256sum tar; do
  command -v "$command" >/dev/null || die "Required tool missing: $command"
done

source_commit=$(git -C "$repo_dir" rev-parse HEAD)
source_status=clean
if [[ -n "$(git -C "$repo_dir" status --porcelain -- native .github/workflows/agentos-native-build.yml)" ]]; then
  source_status=modified
fi
if [[ -z "$version_code" ]]; then
  version_code=$((10000 + $(git -C "$repo_dir" rev-list --count HEAD)))
fi
version_name=${version_name:-0.2.0-p0b+${source_commit:0:12}}
[[ "$version_code" =~ ^[1-9][0-9]{0,9}$ ]] && ((version_code <= 2100000000)) || die 'Invalid version code.'
[[ "$version_name" =~ ^[a-zA-Z0-9.+_-]+$ ]] || die 'Invalid version name.'

python3 "$native_dir/build-tools/check_guide.py" \
  --manifest "$native_dir/app/AndroidManifest.xml" \
  --service-xml "$native_dir/app/res/xml/guide_service.xml" \
  --res-dir "$native_dir/app/res"

work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
verify_sha256() { printf '%s  %s\n' "$1" "$2" | sha256sum --check --status || die "SHA-256 mismatch: $2"; }

if [[ -z "$codex_archive" ]]; then
  codex_archive="$work/codex.tgz"
  curl --proto '=https' --proto-redir '=https' --fail --location --silent --show-error \
    --retry 3 --connect-timeout 15 --output "$codex_archive" "$codex_url"
fi
verify_sha256 "$codex_archive_sha256" "$codex_archive"
tar -xOzf "$codex_archive" package/vendor/aarch64-unknown-linux-musl/bin/codex > "$work/libcodex.so"
verify_sha256 "$codex_binary_sha256" "$work/libcodex.so"

(
  cd "$native_dir/runtime"
  # The offset/virtual-address alignment is validated again on the packaged ELFs.
  export CGO_ENABLED=0 GOOS=linux GOARCH=arm64 GOARM64=v8.0 GOTOOLCHAIN=local
  go build -buildvcs=false -mod=readonly -trimpath -ldflags='-s -w -R 65536' -o "$work/libagentosd.so" ./cmd/daemon
  go build -buildvcs=false -mod=readonly -trimpath -ldflags='-s -w -R 65536' -o "$work/libagentosmcp.so" ./cmd/mcp
)

mkdir -p "$work/classes" "$work/generated" "$work/dex"
resources=()
if [[ -d "$native_dir/app/res" ]]; then
  "$build_tools/aapt2" compile --dir "$native_dir/app/res" -o "$work/resources.zip"
  resources+=("$work/resources.zip")
fi
"$build_tools/aapt2" link -I "$android_jar" --manifest "$native_dir/app/AndroidManifest.xml" \
  --min-sdk-version "$min_sdk" --target-sdk-version "$target_sdk" \
  --version-code "$version_code" --version-name "$version_name" --replace-version \
  --java "$work/generated" -o "$work/unsigned.apk" "${resources[@]}"
mapfile -d '' -t sources < <(find "$native_dir/app/src" "$work/generated" -name '*.java' -type f -print0 | sort -z)
((${#sources[@]})) || die 'No probe Java sources found.'
javac --release 8 -encoding UTF-8 -classpath "$android_jar" -d "$work/classes" "${sources[@]}"
jar cf "$work/classes.jar" -C "$work/classes" .
java -cp "$build_tools/lib/d8.jar" com.android.tools.r8.D8 --release --min-api "$min_sdk" \
  --lib "$android_jar" --output "$work/dex" "$work/classes.jar"
python3 "$native_dir/build-tools/apk.py" pack "$work/unsigned.apk" "$work"
"$build_tools/zipalign" -P 16 -f 4 "$work/unsigned.apk" "$work/aligned.apk"

key_dir=${XDG_DATA_HOME:-$HOME/.local/share}/agentos-native
signing_mode=local-test
if "$ephemeral_signing"; then
  key_dir="$work/signing"
  signing_mode=ephemeral-ci-test
fi
key_alias=agentos-native-probe
key_path="$key_dir/probe-debug.p12"
# Keep the private test key outside the repo. Publish a new key atomically so
# concurrent local builds sign with the same certificate.
if [[ ! -f "$key_path" ]]; then
  (
    umask 077
    mkdir -p "$key_dir"
    candidate=$(mktemp -d "$key_dir/.key.XXXXXXXX")
    trap 'rm -rf -- "$candidate"' EXIT
    keytool -genkeypair -noprompt -storetype PKCS12 -keystore "$candidate/key.p12" \
      -storepass android -keypass android -alias "$key_alias" -keyalg RSA -keysize 2048 \
      -validity 10000 -dname 'CN=AgentOS Native P0-A Test'
    ln "$candidate/key.p12" "$key_path" || [[ -f "$key_path" ]]
  )
fi
apksigner=(java -jar "$build_tools/lib/apksigner.jar")
"${apksigner[@]}" sign --ks "$key_path" --ks-key-alias "$key_alias" --ks-pass pass:android \
  --min-sdk-version "$min_sdk" --v3-signing-enabled true --v4-signing-enabled false \
  --out "$work/AgentOS-Native.apk" "$work/aligned.apk"
"${apksigner[@]}" verify --verbose --print-certs "$work/AgentOS-Native.apk" > "$work/signature.txt"
grep -Eq '^Verified using v3 scheme .*: true$' "$work/signature.txt" || die 'Missing APK Signature Scheme v3.'
"$build_tools/zipalign" -c -P 16 4 "$work/AgentOS-Native.apk"
"$build_tools/aapt2" dump badging "$work/AgentOS-Native.apk" > "$work/badging.txt"
grep -Fq "package: name='$application_id' versionCode='$version_code' versionName='$version_name'" "$work/badging.txt" || die 'APK package or version mismatch.'
grep -Fxq "minSdkVersion:'$min_sdk'" "$work/badging.txt" || die 'APK minimum SDK mismatch.'
grep -Fxq "targetSdkVersion:'$target_sdk'" "$work/badging.txt" || die 'APK target SDK mismatch.'
if awk '/^uses-permission/ && $0 !~ /^uses-permission: name='\''android\.permission\.(INTERNET|ACCESS_NETWORK_STATE|RECORD_AUDIO|SYSTEM_ALERT_WINDOW|FOREGROUND_SERVICE|FOREGROUND_SERVICE_SPECIAL_USE|FOREGROUND_SERVICE_MICROPHONE)'\''$/ { bad=1 } END { exit !bad }' "$work/badging.txt"; then
  die 'APK declares a disallowed permission.'
fi
"$build_tools/aapt2" dump xmltree --file AndroidManifest.xml "$work/AgentOS-Native.apk" > "$work/manifest.txt"
python3 "$native_dir/build-tools/check_guide.py" \
  --badging "$work/badging.txt" \
  --xmltree "$work/manifest.txt"
grep -Eq 'android:extractNativeLibs.*=(true|\(type 0x12\)0xffffffff)$' "$work/manifest.txt" || die 'APK must extract its native executables on install.'
grep -Eq 'android:name.*="(\.|ai\.agentos\.nativeprobe\.)GuideService"' "$work/manifest.txt" || die 'APK missing .GuideService.'
grep -Fq 'android.permission.BIND_ACCESSIBILITY_SERVICE' "$work/manifest.txt" || die 'APK .GuideService missing BIND_ACCESSIBILITY_SERVICE.'
grep -Eq 'android:name.*="(\.|ai\.agentos\.nativeprobe\.)DesktopService"' "$work/manifest.txt" || die 'APK missing .DesktopService.'
grep -Fq 'android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE' "$work/manifest.txt" || die 'APK .DesktopService missing PROPERTY_SPECIAL_USE_FGS_SUBTYPE.'
python3 "$native_dir/build-tools/apk.py" verify "$work/AgentOS-Native.apk" "$work" > "$work/elf.txt"

{
  printf 'source_commit=%s\nsource_status=%s\n' "$source_commit" "$source_status"
  printf 'stage=p0b\n'
  printf 'application_id=%s\nabi=arm64-v8a\n' "$application_id"
  printf 'version_code=%s\nversion_name=%s\n' "$version_code" "$version_name"
  printf 'compile_sdk=%s\nmin_sdk=%s\ntarget_sdk=%s\nbuild_tools=%s\n' "$compile_sdk" "$min_sdk" "$target_sdk" "$build_tools_version"
  printf 'go_version=%s\n' "$(GOTOOLCHAIN=local go version)"
  printf 'java_compiler=%s\n' "$(javac -version 2>&1)"
  printf 'codex_version=%s\ncodex_source=%s\n' "$codex_version" "$codex_url"
  printf 'codex_archive_sha256=%s\ncodex_binary_sha256=%s\n' "$codex_archive_sha256" "$codex_binary_sha256"
  printf 'signing_mode=%s\nsigning_cert_sha256=%s\n' "$signing_mode" \
    "$(awk '/certificate SHA-256 digest:/ {print $NF; exit}' "$work/signature.txt")"
  printf 'apk_signature_scheme=v3\nextract_native_libs=true\n'
  printf 'guide_manifest_check=passed\n'
  printf 'desktop_manifest_check=passed\n'
  cat "$work/elf.txt"
} > "$work/BUILD_INFO.txt"
(cd "$work" && sha256sum AgentOS-Native.apk BUILD_INFO.txt > SHA256SUMS.txt)

mkdir -p "$output_dir"
for file in AgentOS-Native.apk BUILD_INFO.txt SHA256SUMS.txt; do
  mv -f -- "$work/$file" "$output_dir/$file"
done
printf '%s\n' "$output_dir/AgentOS-Native.apk"
