#!/usr/bin/env bash
# 폰에 설치할 APK를 만든다: 테스트 → 줄인 코드 검사 → 빌드·서명 → 서명과 내용 확인.
#
# 서명 키는 저장소에 없다. 구글 드라이브의 "갤럭시 앱 서명 키 (지우지 마세요)" 폴더에서
# 두 파일을 내려받아 위치를 알려 준다(저장소 폴더 밖에 둘 것).
#   GV_KEYSTORE=/경로/galaxyvoice-release.p12 \
#   GV_KEYSTORE_NOTE=/경로/galaxyvoice-서명키-안내.txt \
#   bash galaxy-voice/scripts/build-release.sh
# 항상 같은 키로 서명해야 폰에서 지우지 않고 덮어 설치된다(권한·설정 유지).
set -euo pipefail
export LC_ALL=C.UTF-8 LANG=C.UTF-8

PROJ="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${ANDROID_HOME:-$HOME/android-sdk}"
TOOLS="$SDK/build-tools/36.0.0"
# 처음 만든 서명 키의 인증서 지문(공개해도 되는 값). 다른 키로 서명한 APK는 덮어 설치가 안 되므로 여기서 막는다.
EXPECTED_CERT="e5eeae820f5cff30f9b7f1f7be2b56a59cfe15e0112194a292ae540261c469bf"

: "${GV_KEYSTORE:?서명 키 파일 위치를 GV_KEYSTORE로 알려 주세요(이 파일 맨 위 설명 참고).}"
GV_KEYSTORE="$(readlink -f "$GV_KEYSTORE")"
[ -f "$GV_KEYSTORE" ] || { echo "서명 키 파일이 없습니다: $GV_KEYSTORE" >&2; exit 1; }
if [ -z "${GV_KEYSTORE_PASSWORD:-}" ]; then
  : "${GV_KEYSTORE_NOTE:?안내 파일 위치를 GV_KEYSTORE_NOTE로 알려 주세요(비밀번호가 들어 있습니다).}"
  GV_KEYSTORE_PASSWORD="$(sed -n 's/^키 저장소 비밀번호[^:]*: //p' "$GV_KEYSTORE_NOTE" | tr -d '\r\n')"
  [ -n "$GV_KEYSTORE_PASSWORD" ] || { echo "안내 파일에서 비밀번호를 찾지 못했습니다." >&2; exit 1; }
fi
export GV_KEYSTORE GV_KEYSTORE_PASSWORD

cd "$PROJ"
bash "$PROJ/scripts/fetch-wake-engine.sh"
echo "1/4 단위 테스트"
./gradlew --no-daemon -q --console=plain :app:testDebugUnitTest

echo "2/4 줄인 코드에서 Claude 클라이언트 검사"
bash "$PROJ/scripts/check-shrunk-sdk.sh"

echo "3/4 릴리스 빌드·서명"
./gradlew --no-daemon -q --console=plain :app:assembleRelease
APK="$PROJ/app/build/outputs/apk/release/app-release.apk"

echo "4/4 확인"
CERT="$("$TOOLS/apksigner" verify --print-certs "$APK" | sed -n 's/^Signer #1 certificate SHA-256 digest: //p')"
[ "$CERT" = "$EXPECTED_CERT" ] || { echo "서명 키가 처음 만든 키와 다릅니다: $CERT" >&2; exit 1; }
BADGING="$("$TOOLS/aapt2" dump badging "$APK")"
VERSION="$(sed -n "s/^package:.* versionName='\([^']*\)'.*/\1/p" <<<"$BADGING")"
echo "$BADGING" | grep -E "^(package:|application-label:|uses-permission:|sdkVersion:|targetSdkVersion:)"

mkdir -p "$PROJ/dist"
OUT="$PROJ/dist/galaxy-v$VERSION.apk"
cp "$APK" "$OUT"
echo "완성: $OUT ($(($(stat -c %s "$OUT") / 1024 / 1024))MB, 서명 확인됨)"
