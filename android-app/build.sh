#!/usr/bin/env bash
# Builds android-app/build/droidpod.apk without Gradle: aapt2, javac, d8,
# zipalign and apksigner from the Android SDK are all it needs.
#
# Environment (all optional):
#   ANDROID_HOME / ANDROID_SDK_ROOT   Android SDK location
#   JAVA_HOME                         JDK 17 or newer
#   TARGET_ABI                        arm64-v8a (default) or armeabi-v7a;
#                                     must match the libtsfunnel.so build
#   KEYSTORE_PATH, KEYSTORE_PASS,     release signing key; without KEYSTORE_PATH
#   KEY_ALIAS, KEY_PASS               the APK is signed with a local debug key
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$DIR/.." && pwd)"
BUILD="$DIR/build"

die() {
  echo "ERROR: $*" >&2
  exit 1
}

# ---- JDK ---------------------------------------------------------------------
if [ -z "${JAVA_HOME:-}" ] && [ "$(uname -s)" = "Darwin" ]; then
  for candidate in \
    /opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home \
    /usr/local/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home \
    "$(/usr/libexec/java_home -v 17 2>/dev/null || true)"; do
    if [ -n "$candidate" ] && [ -x "$candidate/bin/javac" ]; then
      JAVA_HOME="$candidate"
      break
    fi
  done
fi
if [ -n "${JAVA_HOME:-}" ]; then
  [ -x "$JAVA_HOME/bin/javac" ] || die "JAVA_HOME=$JAVA_HOME has no bin/javac."
  export JAVA_HOME
  export PATH="$JAVA_HOME/bin:$PATH"
fi
command -v javac >/dev/null 2>&1 || die "javac not found. Install JDK 17 or set JAVA_HOME."
command -v keytool >/dev/null 2>&1 || die "keytool not found. Install JDK 17 or set JAVA_HOME."
command -v zip >/dev/null 2>&1 || die "zip not found."
command -v unzip >/dev/null 2>&1 || die "unzip not found."

# ---- Android SDK -------------------------------------------------------------
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK" ]; then
  case "$(uname -s)" in
    Darwin) SDK="$HOME/Library/Android/sdk" ;;
    *) SDK="$HOME/Android/Sdk" ;;
  esac
fi
[ -d "$SDK" ] || die "Android SDK not found at $SDK. Set ANDROID_HOME."

# Prints the highest "<major>[.x.y]" directory name in $1 whose major version
# is at least $3, preferring major version $2 when it is installed.
pick_version() {
  local dir="$1" preferred="$2" minimum="$3" strip="${4:-}"
  [ -d "$dir" ] || return 0
  local all
  all="$(ls -1 "$dir" | sed "s/^$strip//" | grep -E '^[0-9]+(\.[0-9]+)*$' | sort -t. -k1,1n -k2,2n -k3,3n || true)"
  local best
  best="$(echo "$all" | awk -F. -v p="$preferred" '$1 == p' | tail -n 1)"
  if [ -z "$best" ]; then
    best="$(echo "$all" | awk -F. -v m="$minimum" '$1 >= m' | tail -n 1)"
  fi
  [ -n "$best" ] && echo "$strip$best"
  return 0
}

BT_VERSION="$(pick_version "$SDK/build-tools" 36 34)"
[ -n "$BT_VERSION" ] || die "No build-tools 34 or newer in $SDK/build-tools. Install one: sdkmanager \"build-tools;36.0.0\""
BT="$SDK/build-tools/$BT_VERSION"

PLATFORM="$(pick_version "$SDK/platforms" 36 34 android-)"
[ -n "$PLATFORM" ] || die "No platform android-34 or newer in $SDK/platforms. Install one: sdkmanager \"platforms;android-36\""
ANDROID_JAR="$SDK/platforms/$PLATFORM/android.jar"
[ -f "$ANDROID_JAR" ] || die "$ANDROID_JAR is missing."

for tool in aapt2 aidl d8 zipalign apksigner; do
  [ -x "$BT/$tool" ] || die "$BT/$tool is missing."
done
echo "Using JDK $(javac -version 2>&1 | awk '{print $2}'), build-tools $BT_VERSION, platform $PLATFORM"

# ---- Native binary -----------------------------------------------------------
TARGET_ABI="${TARGET_ABI:-arm64-v8a}"
case "$TARGET_ABI" in
  arm64-v8a|armeabi-v7a) ;;
  *) die "TARGET_ABI must be arm64-v8a or armeabi-v7a (got: $TARGET_ABI)." ;;
esac

# Reads the first 20 bytes of an ELF binary and maps little-endian
# (EI_CLASS, e_machine) to the Android ABI name.
detect_elf_abi() {
  local hdr magic class data machine
  hdr="$(od -An -tx1 -N20 "$1" | tr -d '[:space:]')"
  [ "${#hdr}" -ge 40 ] || { echo "not an ELF binary"; return 0; }
  magic="${hdr:0:8}"
  class="${hdr:8:2}"
  data="${hdr:10:2}"
  machine="${hdr:36:4}"
  if [ "$magic" != "7f454c46" ]; then
    echo "not an ELF binary"
    return 0
  fi
  case "$class:$data:$machine" in
    02:01:b700) echo "arm64-v8a" ;;
    01:01:2800) echo "armeabi-v7a" ;;
    *) echo "unsupported ELF (class=0x$class, data=0x$data, machine=0x$machine)" ;;
  esac
}

TSBIN="$ROOT/tsfunnel/libtsfunnel.so"
[ -f "$TSBIN" ] || die "$TSBIN not found. Build it first:
  arm64-v8a:   (cd tsfunnel && CGO_ENABLED=0 GOOS=android GOARCH=arm64 go build -ldflags=\"-s -w\" -o libtsfunnel.so .)
  armeabi-v7a: (cd tsfunnel && CGO_ENABLED=1 GOOS=android GOARCH=arm GOARM=7 CC=<ndk>/toolchains/llvm/prebuilt/<host>/bin/armv7a-linux-androideabi28-clang go build -ldflags=\"-s -w\" -o libtsfunnel.so .)
  then re-run this script with TARGET_ABI=$TARGET_ABI"

TSBIN_ABI="$(detect_elf_abi "$TSBIN")"
if [ "$TSBIN_ABI" != "$TARGET_ABI" ]; then
  case "$TSBIN_ABI" in
    arm64-v8a|armeabi-v7a)
      die "$TSBIN is built for $TSBIN_ABI, but TARGET_ABI=$TARGET_ABI. Rebuild libtsfunnel.so for $TARGET_ABI or pass TARGET_ABI=$TSBIN_ABI."
      ;;
    *)
      die "$TSBIN is $TSBIN_ABI (expected $TARGET_ABI). Rebuild libtsfunnel.so for $TARGET_ABI."
      ;;
  esac
fi

SHIZUKU_VERSION="13.1.5"
SHIZUKU_MAVEN_BASE="https://repo1.maven.org/maven2/dev/rikka/shizuku"
SHIZUKU_DIR="$ROOT/third_party/shizuku"
SHIZUKU_SPECS=(
  "api:4def9bde498ef8626614c2fc5db9af4749c86f16f6c33e3f5658d35e70bab59b"
  "provider:b0f18cd9812464ec171c53cac93a819fe411718a3965c311f01eb4de265381b3"
  "aidl:33fe7191cdd69fcb66d649264f3b0c47acb2f3d6343afc05b98dbbff6f221963"
  "shared:4659642c9339be0a26e9c65bb8648f7ad6d8f4a465f557993ccbc78802381635"
)

sha256_file() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    die "Neither sha256sum nor shasum found; cannot verify Shizuku AAR checksums."
  fi
}

download_file() {
  local url="$1" dest="$2"
  if command -v curl >/dev/null 2>&1; then
    curl -fsSL --retry 3 --connect-timeout 15 -o "$dest" "$url"
  elif command -v wget >/dev/null 2>&1; then
    wget -q -T 15 -t 3 -O "$dest" "$url"
  else
    die "Neither curl nor wget found; cannot download $url"
  fi
}

mkdir -p "$SHIZUKU_DIR"
SHIZUKU_AARS=()
for spec in "${SHIZUKU_SPECS[@]}"; do
  artifact="${spec%%:*}"
  expected_sha="${spec#*:}"
  aar="$SHIZUKU_DIR/shizuku-${artifact}-${SHIZUKU_VERSION}.aar"
  if [ ! -f "$aar" ]; then
    url="$SHIZUKU_MAVEN_BASE/$artifact/$SHIZUKU_VERSION/${artifact}-${SHIZUKU_VERSION}.aar"
    tmp="$SHIZUKU_DIR/.shizuku-${artifact}-${SHIZUKU_VERSION}.$$.tmp"
    echo "Downloading Shizuku $artifact $SHIZUKU_VERSION from Maven Central..."
    if ! download_file "$url" "$tmp"; then
      rm -f "$tmp"
      die "Failed to download $url"
    fi
    actual_sha="$(sha256_file "$tmp")"
    if [ "$actual_sha" != "$expected_sha" ]; then
      rm -f "$tmp"
      die "SHA-256 mismatch for downloaded $aar: expected $expected_sha, got $actual_sha"
    fi
    mv -f "$tmp" "$aar"
  else
    actual_sha="$(sha256_file "$aar")"
    if [ "$actual_sha" != "$expected_sha" ]; then
      die "SHA-256 mismatch for $aar: expected $expected_sha, got $actual_sha"
    fi
  fi
  SHIZUKU_AARS+=("$aar")
done

rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/libs" "$BUILD/classes" "$BUILD/dex" "$BUILD/native/lib/$TARGET_ABI"
cp "$TSBIN" "$BUILD/native/lib/$TARGET_ABI/libtsfunnel.so"
chmod 755 "$BUILD/native/lib/$TARGET_ABI/libtsfunnel.so"

echo "[1/8] extract Shizuku AARs..."
LIB_JARS=()
LIBS_CP=""
for aar in "${SHIZUKU_AARS[@]}"; do
  jar_out="$BUILD/libs/$(basename "$aar" .aar).jar"
  unzip -p "$aar" classes.jar > "$jar_out"
  [ -s "$jar_out" ] || die "Failed to extract classes.jar from $aar"
  LIB_JARS+=("$jar_out")
  LIBS_CP="${LIBS_CP:+$LIBS_CP:}$jar_out"
done

echo "[2/8] aidl..."
while IFS= read -r aidl_file; do
  "$BT/aidl" --lang=java -I "$DIR/src" -o "$BUILD/gen" "$aidl_file"
done < <(find "$DIR/src" -name "*.aidl" | sort)

echo "[3/8] aapt2 compile..."
"$BT/aapt2" compile --dir "$DIR/res" -o "$BUILD/res.zip"

echo "[4/8] aapt2 link..."
"$BT/aapt2" link \
  -o "$BUILD/unaligned.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$DIR/AndroidManifest.xml" \
  --java "$BUILD/gen" \
  "$BUILD/res.zip"

echo "[5/8] javac..."
find "$DIR/src" "$BUILD/gen" -name "*.java" > "$BUILD/sources.txt"
javac -encoding UTF-8 -source 11 -target 11 -Xlint:-options \
  -classpath "$ANDROID_JAR${LIBS_CP:+:$LIBS_CP}" -d "$BUILD/classes" @"$BUILD/sources.txt"

echo "[6/8] d8..."
find "$BUILD/classes" -name "*.class" > "$BUILD/classes.txt"
# shellcheck disable=SC2046
"$BT/d8" --min-api 28 --lib "$ANDROID_JAR" --output "$BUILD/dex" $(cat "$BUILD/classes.txt") "${LIB_JARS[@]}"

echo "[7/8] package classes.dex + libtsfunnel.so & zipalign..."
cp "$BUILD/unaligned.apk" "$BUILD/with-dex.apk"
(cd "$BUILD/dex" && zip -q -u "$BUILD/with-dex.apk" classes*.dex)
# Stored, not compressed: the binary is run from the extracted native lib dir.
(cd "$BUILD/native" && zip -q -u -0 "$BUILD/with-dex.apk" "lib/$TARGET_ABI/libtsfunnel.so")
"$BT/zipalign" -f -p 4 "$BUILD/with-dex.apk" "$BUILD/aligned.apk"

echo "[8/8] sign..."
if [ -n "${KEYSTORE_PATH:-}" ]; then
  [ -f "$KEYSTORE_PATH" ] || die "KEYSTORE_PATH=$KEYSTORE_PATH does not exist."
  [ -n "${KEYSTORE_PASS:-}" ] || die "KEYSTORE_PASS is required with KEYSTORE_PATH."
  [ -n "${KEY_ALIAS:-}" ] || die "KEY_ALIAS is required with KEYSTORE_PATH."
  export KEYSTORE_PASS
  export KEY_PASS="${KEY_PASS:-$KEYSTORE_PASS}"
  SIGNED_WITH="release key \"$KEY_ALIAS\""
  KEYSTORE="$KEYSTORE_PATH"
else
  # A debug key that exists only on this machine. An APK signed with it can
  # only be updated by APKs built here, so keep the file around.
  KEYSTORE="$DIR/debug.keystore"
  export KEYSTORE_PASS=android
  export KEY_PASS=android
  KEY_ALIAS=debug
  if [ ! -f "$KEYSTORE" ]; then
    keytool -genkeypair -keystore "$KEYSTORE" -storepass android -alias debug \
      -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
      -dname "CN=DroidPod Debug,O=DroidPod,C=US" >/dev/null 2>&1 \
      || die "Could not create $KEYSTORE."
  fi
  SIGNED_WITH="local debug key"
fi
# Passwords travel through the environment, not the command line, so they do
# not show up in process listings or CI logs.
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-key-alias "$KEY_ALIAS" \
  --ks-pass env:KEYSTORE_PASS --key-pass env:KEY_PASS \
  --out "$BUILD/droidpod.apk" "$BUILD/aligned.apk"
"$BT/apksigner" verify "$BUILD/droidpod.apk"

echo "Built $BUILD/droidpod.apk ($TARGET_ABI, signed with $SIGNED_WITH)"
ls -lh "$BUILD/droidpod.apk"
