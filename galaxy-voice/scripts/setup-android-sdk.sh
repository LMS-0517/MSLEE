#!/usr/bin/env bash
# 안드로이드 SDK를 개발 환경에 설치한다. 이미 설치되어 있으면 빠진 것만 채운다.
# 사용: bash galaxy-voice/scripts/setup-android-sdk.sh
set -euo pipefail

SDK="${ANDROID_HOME:-$HOME/android-sdk}"
TOOLS_ZIP="commandlinetools-linux-17093898_latest.zip"
HERE="$(cd "$(dirname "$0")" && pwd)"
SDKMANAGER="$SDK/cmdline-tools/latest/bin/sdkmanager"

mkdir -p "$SDK/cmdline-tools"
if [ ! -x "$SDKMANAGER" ]; then
  tmp="$(mktemp -d)"
  echo "명령줄 도구 내려받는 중…"
  curl -fsSL --retry 4 --retry-delay 3 -o "$tmp/tools.zip" \
    "https://dl.google.com/android/repository/$TOOLS_ZIP"
  unzip -q "$tmp/tools.zip" -d "$tmp"
  rm -rf "$SDK/cmdline-tools/latest"
  mv "$tmp/cmdline-tools" "$SDK/cmdline-tools/latest"
  rm -rf "$tmp"
fi

# 라이선스 동의(yes가 먼저 끝나며 내는 신호는 무시)
yes 2>/dev/null | "$SDKMANAGER" --sdk_root="$SDK" --licenses >/dev/null 2>&1 || true

"$SDKMANAGER" --sdk_root="$SDK" \
  "platform-tools" "platforms;android-36" "build-tools;36.0.0"

# Gradle이 SDK 위치를 찾도록 기록(저장소에는 올리지 않는 파일)
echo "sdk.dir=$SDK" > "$HERE/../local.properties"
echo "설치 완료: ANDROID_HOME=$SDK"
