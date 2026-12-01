#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 1 ]]; then
  echo "Usage: $0 <generated-android-assets-root>" >&2
  exit 2
fi

root="$1/ppocr-experiment/models"
base=https://paddle-model-ecology.bj.bcebos.com/paddlex/official_inference_model/paddle3.0.0
mkdir -p "$root/det" "$root/rec"
tmp=$(mktemp -d "$root/.fetch.XXXXXXXX")
trap 'rm -f "$tmp"/{det.tar,rec.tar,det.onnx,rec.onnx,rec.yml}; rmdir "$tmp"' EXIT

verify_sha() {
  local expected=$1 file=$2
  local actual
  actual=$(sha256sum "$file")
  if [[ ${actual%% *} != "$expected" ]]; then
    echo "SHA-256 verification failed for $file" >&2
    return 1
  fi
}

download() {
  local archive="$tmp/$1.tar" stem="PP-OCRv5_mobile_$1_onnx_infer"
  curl --fail --silent --show-error --location --proto '=https' \
    --connect-timeout 20 --max-time 180 --retry 2 --output "$archive" "$base/$stem.tar"
  verify_sha "$2" "$archive"
}

download det 781056046c9ed77a15c94681605db6a0f62317c2e9cce6931c71da2478d4bc30
download rec f7e792bc836f36e7ef895ad47c426d75b0b75b1650caa6d63fe9418441ffba8c

# Stream exactly the pinned regular-file members without unpacking the rest of the tar.
tar -xOf "$tmp/det.tar" PP-OCRv5_mobile_det_onnx_infer/inference.onnx > "$tmp/det.onnx"
tar -xOf "$tmp/rec.tar" PP-OCRv5_mobile_rec_onnx_infer/inference.onnx > "$tmp/rec.onnx"
tar -xOf "$tmp/rec.tar" PP-OCRv5_mobile_rec_onnx_infer/inference.yml > "$tmp/rec.yml"
verify_sha a431985659dc921974177a95adcfbb90fd9e51989a5e04d70d0b75f597b6e61d "$tmp/det.onnx"
verify_sha da72dc72ca4dc220df0dfde68c1dedc31c58d3e76a25871122e5056227d50092 "$tmp/rec.onnx"
verify_sha 5dfeb2777f6d0db8177d8128a8acfcf6e6276dc4ac73ea3bf0dc06d6a5e85d8e "$tmp/rec.yml"

mv -f "$tmp/det.onnx" "$root/det/inference.onnx"
mv -f "$tmp/rec.onnx" "$root/rec/inference.onnx"
mv -f "$tmp/rec.yml" "$root/rec/inference.yml"
