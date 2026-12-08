#!/usr/bin/env bash
# 호출어("갤럭시") 엔진에 필요한 파일을 내려받는다. 용량이 커서 저장소에는 넣지 않는다.
#  - sherpa-onnx 안드로이드 라이브러리(Apache-2.0): 폰 안에서 음성 인식 모델을 돌린다.
#  - Silero VAD(MIT): 사람 말소리가 들릴 때만 인식기를 깨운다.
# 한국어 인식 모델(Moonshine tiny-ko, 약 72MB, 비상업용 라이선스)은 여기서 받지 않는다.
# 앱 설정에서 호출어를 켤 때 폰이 직접 내려받는다.
set -euo pipefail
cd "$(dirname "$0")/.."

fetch() { # 경로 주소 sha256
  local path="$1" url="$2" sum="$3"
  if [ -f "$path" ] && echo "$sum  $path" | sha256sum -c --status; then
    echo "이미 있음: $path"
    return
  fi
  mkdir -p "$(dirname "$path")"
  echo "내려받는 중: $url"
  curl -fsSL --retry 4 --retry-delay 2 -o "$path.part" "$url"
  echo "$sum  $path.part" | sha256sum -c --status || { echo "내려받은 파일이 원본과 다릅니다: $path" >&2; rm -f "$path.part"; exit 1; }
  mv "$path.part" "$path"
}

fetch app/libs/sherpa-onnx-2.0.3.aar \
  https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/sherpa-onnx-2.0.3.aar \
  4c766e2e74c9d33d595338c21fe3b305c73ba45d47e96a235675c33142a2ec50
fetch app/src/main/assets/silero_vad.onnx \
  https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx \
  9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6
