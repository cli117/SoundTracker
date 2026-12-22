#!/usr/bin/env bash
set -euo pipefail

# Zero-Android-Studio CLI bootstrap for SoundTracker (macOS Apple Silicon / Intel & Linux).
# Ensures local JDK 17 (.tools/jdk), Android NDK r27c (.tools/android-ndk),
# Android SDK CLI packages (android-35, build-tools 34.0.0, cmake 3.22.1, adb),
# local.properties, and the 6 binary build assets (ONNX models, SF2 soundfonts, libonnxruntime.so).

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

CHECK_ONLY=false
SKIP_ASSETS=false

while [[ $# -gt 0 ]]; do
  case "$1" in
    --check)
      CHECK_ONLY=true
      shift
      ;;
    --skip-assets)
      SKIP_ASSETS=true
      shift
      ;;
    *)
      echo "Usage: $0 [--check] [--skip-assets]" >&2
      exit 2
      ;;
  esac
done

OS_NAME="$(uname -s)"
ARCH_NAME="$(uname -m)"

if [[ "$OS_NAME" == "Darwin" ]]; then
  DEFAULT_ANDROID_HOME="$HOME/Library/Android/sdk"
elif [[ "$OS_NAME" == "Linux" ]]; then
  DEFAULT_ANDROID_HOME="$HOME/Android/Sdk"
else
  echo "Unsupported host OS: $OS_NAME (supported: macOS, Linux)" >&2
  exit 1
fi

ANDROID_HOME="${ANDROID_HOME:-$DEFAULT_ANDROID_HOME}"
TOOLS_DIR="$ROOT_DIR/.tools"
JDK_LINK="$TOOLS_DIR/jdk"
NDK_LINK="$TOOLS_DIR/android-ndk"
NDK_VERSION_EXPECTED="27.2.12479018"

ZULU_VERSION="zulu17.70.113-ca-jdk17.0.21.0.3"
CMDLINE_TOOLS_REV="13114758"

has_valid_jdk() {
  [[ -x "$JDK_LINK/bin/java" ]] && "$JDK_LINK/bin/java" -version 2>&1 | grep -q '"17\.'
}

has_valid_ndk() {
  [[ -f "$NDK_LINK/source.properties" ]] && grep -q "Pkg.Revision = ${NDK_VERSION_EXPECTED}" "$NDK_LINK/source.properties"
}

has_valid_sdk() {
  [[ -d "$ANDROID_HOME/platforms/android-35" ]] \
    && [[ -d "$ANDROID_HOME/build-tools/34.0.0" ]] \
    && [[ -d "$ANDROID_HOME/cmake/3.22.1" ]] \
    && [[ -x "$ANDROID_HOME/platform-tools/adb" ]]
}

if [[ "$CHECK_ONLY" == "true" ]]; then
  ALL_OK=true
  if has_valid_jdk; then echo "[OK] JDK 17: $JDK_LINK"; else echo "[MISSING] JDK 17 ($JDK_LINK)"; ALL_OK=false; fi
  if has_valid_ndk; then echo "[OK] Android NDK ${NDK_VERSION_EXPECTED}: $NDK_LINK"; else echo "[MISSING] Android NDK ${NDK_VERSION_EXPECTED} ($NDK_LINK)"; ALL_OK=false; fi
  if has_valid_sdk; then echo "[OK] Android SDK CLI packages: $ANDROID_HOME"; else echo "[MISSING] Android SDK CLI packages ($ANDROID_HOME)"; ALL_OK=false; fi
  if [[ -f "$ROOT_DIR/local.properties" ]]; then echo "[OK] local.properties"; else echo "[MISSING] local.properties"; ALL_OK=false; fi
  if [[ "$SKIP_ASSETS" == "false" ]]; then
    if python3 "$ROOT_DIR/scripts/sync_binary_assets.py" --check; then :; else ALL_OK=false; fi
  fi
  if [[ "$ALL_OK" == "true" ]]; then exit 0; else exit 1; fi
fi

mkdir -p "$TOOLS_DIR/toolchains" "$TOOLS_DIR/downloads"

# 1. Local JDK 17 (Azul Zulu 17)
if has_valid_jdk; then
  echo "==> JDK 17 ready at $JDK_LINK"
else
  if [[ "$OS_NAME" == "Darwin" && "$ARCH_NAME" == "arm64" ]]; then
    JDK_ARCHIVE="${ZULU_VERSION}-macosx_aarch64.tar.gz"
  elif [[ "$OS_NAME" == "Darwin" ]]; then
    JDK_ARCHIVE="${ZULU_VERSION}-macosx_x64.tar.gz"
  elif [[ "$OS_NAME" == "Linux" && "$ARCH_NAME" == "aarch64" ]]; then
    JDK_ARCHIVE="${ZULU_VERSION}-linux_aarch64.tar.gz"
  else
    JDK_ARCHIVE="${ZULU_VERSION}-linux_x64.tar.gz"
  fi
  JDK_URL="https://cdn.azul.com/zulu/bin/${JDK_ARCHIVE}"
  JDK_TAR="$TOOLS_DIR/downloads/${JDK_ARCHIVE}"
  JDK_EXTRACT="$TOOLS_DIR/toolchains/jdk17"

  echo "==> Downloading JDK 17: $JDK_URL"
  curl -fL --retry 3 --connect-timeout 20 -o "$JDK_TAR" "$JDK_URL"
  rm -rf "$JDK_EXTRACT"
  mkdir -p "$JDK_EXTRACT"
  tar -xzf "$JDK_TAR" -C "$JDK_EXTRACT"
  rm -f "$JDK_TAR"

  JDK_HOME_CANDIDATE="$(find "$JDK_EXTRACT" -maxdepth 4 -type f -path '*/bin/java' | head -n 1)"
  if [[ -z "$JDK_HOME_CANDIDATE" ]]; then
    echo "Error: Failed to locate bin/java after extracting JDK archive." >&2
    exit 1
  fi
  JDK_HOME_RESOLVED="$(cd "$(dirname "$JDK_HOME_CANDIDATE")/.." && pwd)"
  ln -sfn "$JDK_HOME_RESOLVED" "$JDK_LINK"
  echo "==> Installed JDK 17 -> $JDK_LINK"
fi

export JAVA_HOME="$JDK_LINK"
export PATH="$JAVA_HOME/bin:$PATH"

# 2. Local Android NDK r27c (27.2.12479018)
if has_valid_ndk; then
  echo "==> Android NDK ${NDK_VERSION_EXPECTED} ready at $NDK_LINK"
else
  if [[ "$OS_NAME" == "Darwin" ]]; then
    NDK_ARCHIVE="android-ndk-r27c-darwin.zip"
  else
    NDK_ARCHIVE="android-ndk-r27c-linux.zip"
  fi
  NDK_URL="https://dl.google.com/android/repository/${NDK_ARCHIVE}"
  NDK_ZIP="$TOOLS_DIR/downloads/${NDK_ARCHIVE}"
  NDK_EXTRACT="$TOOLS_DIR/toolchains/ndk-r27c"

  echo "==> Downloading Android NDK r27c: $NDK_URL"
  curl -fL --retry 3 --connect-timeout 20 -o "$NDK_ZIP" "$NDK_URL"
  rm -rf "$NDK_EXTRACT"
  mkdir -p "$NDK_EXTRACT"
  unzip -q "$NDK_ZIP" -d "$NDK_EXTRACT"
  rm -f "$NDK_ZIP"

  NDK_DIR_RESOLVED="$NDK_EXTRACT/android-ndk-r27c"
  if [[ ! -f "$NDK_DIR_RESOLVED/source.properties" ]]; then
    echo "Error: Failed to locate extracted NDK at $NDK_DIR_RESOLVED" >&2
    exit 1
  fi
  ln -sfn "$NDK_DIR_RESOLVED" "$NDK_LINK"
  echo "==> Installed Android NDK r27c -> $NDK_LINK"
fi

# 3. Android SDK CLI packages (no Android Studio required)
if has_valid_sdk; then
  echo "==> Android SDK CLI packages ready at $ANDROID_HOME"
else
  mkdir -p "$ANDROID_HOME"
  SDKMANAGER="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
  if [[ ! -x "$SDKMANAGER" ]]; then
    if [[ "$OS_NAME" == "Darwin" ]]; then
      CMD_ARCHIVE="commandlinetools-mac-${CMDLINE_TOOLS_REV}_latest.zip"
    else
      CMD_ARCHIVE="commandlinetools-linux-${CMDLINE_TOOLS_REV}_latest.zip"
    fi
    CMD_URL="https://dl.google.com/android/repository/${CMD_ARCHIVE}"
    CMD_ZIP="$TOOLS_DIR/downloads/${CMD_ARCHIVE}"
    CMD_TMP="$TOOLS_DIR/downloads/cmdline-tools-extract"

    echo "==> Downloading Android Command-line Tools: $CMD_URL"
    curl -fL --retry 3 --connect-timeout 20 -o "$CMD_ZIP" "$CMD_URL"
    rm -rf "$CMD_TMP" "$ANDROID_HOME/cmdline-tools/latest"
    mkdir -p "$CMD_TMP" "$ANDROID_HOME/cmdline-tools"
    unzip -q "$CMD_ZIP" -d "$CMD_TMP"
    mv "$CMD_TMP/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
    rm -rf "$CMD_TMP" "$CMD_ZIP"
  fi

  echo "==> Accepting Android SDK licenses and installing required CLI packages..."
  set +o pipefail
  yes | "$SDKMANAGER" --sdk_root="$ANDROID_HOME" --licenses >/dev/null
  set -o pipefail
  "$SDKMANAGER" --sdk_root="$ANDROID_HOME" \
    "platform-tools" \
    "platforms;android-35" \
    "build-tools;34.0.0" \
    "cmake;3.22.1"
  echo "==> Installed Android SDK CLI packages at $ANDROID_HOME"
fi

# 4. Ensure local.properties points to ANDROID_HOME
if [[ ! -f "$ROOT_DIR/local.properties" ]]; then
  printf 'sdk.dir=%s\n' "$ANDROID_HOME" > "$ROOT_DIR/local.properties"
  echo "==> Created local.properties -> sdk.dir=$ANDROID_HOME"
fi

# 5. Sync binary assets (ONNX models, SF2 soundfonts, libonnxruntime.so)
if [[ "$SKIP_ASSETS" == "false" ]]; then
  python3 "$ROOT_DIR/scripts/sync_binary_assets.py"
fi

echo "==> SoundTracker dev environment is ready."
echo "    export JAVA_HOME=\"$JDK_LINK\""
echo "    export ANDROID_HOME=\"$ANDROID_HOME\""
