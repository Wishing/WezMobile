#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
IOS_DIR="${REPO_ROOT}/ios"
PROJECT="${IOS_DIR}/WezMobile.xcodeproj"
DERIVED_DATA="${IOS_DIR}/Build/DerivedData"
DIST_DIR="${IOS_DIR}/Build/dist"
STAGE_DIR="${IOS_DIR}/Build/ipa-stage"

python3 "${REPO_ROOT}/scripts/sync-shared.py"

if [[ "${GITHUB_REF:-}" == refs/tags/v* ]]; then
  VERSION_TAG="${GITHUB_REF_NAME}"
else
  MARKETING_VERSION="$(sed -n 's/.*MARKETING_VERSION:[[:space:]]*"\([^"]*\)".*/\1/p' "${IOS_DIR}/project.yml" | head -n 1)"
  VERSION_TAG="v${MARKETING_VERSION:-0.0.0}"
fi

IPA_NAME="WezMobile-${VERSION_TAG}-ios-arm64-unsigned.ipa"

xcodebuild build \
  -project "${PROJECT}" \
  -scheme WezMobile \
  -configuration Release \
  -destination 'generic/platform=iOS' \
  -derivedDataPath "${DERIVED_DATA}" \
  CODE_SIGNING_ALLOWED=NO \
  CODE_SIGNING_REQUIRED=NO

APP_PATH="${DERIVED_DATA}/Build/Products/Release-iphoneos/WezMobile.app"
if [[ ! -d "${APP_PATH}" ]]; then
  echo "error: expected app bundle at ${APP_PATH}" >&2
  exit 1
fi

rm -rf "${STAGE_DIR}"
mkdir -p "${STAGE_DIR}/Payload" "${DIST_DIR}"
cp -R "${APP_PATH}" "${STAGE_DIR}/Payload/WezMobile.app"

rm -f "${DIST_DIR}/${IPA_NAME}" "${DIST_DIR}/${IPA_NAME}.sha256"
(cd "${STAGE_DIR}" && zip -r -y -q "${DIST_DIR}/${IPA_NAME}" Payload)
(cd "${DIST_DIR}" && shasum -a 256 "${IPA_NAME}" > "${IPA_NAME}.sha256")

python3 "${IOS_DIR}/Scripts/generate-altstore-source.py" \
  --version-tag "${VERSION_TAG}" \
  --ipa-path "${DIST_DIR}/${IPA_NAME}" \
  --project-yml "${IOS_DIR}/project.yml" \
  --readme "${REPO_ROOT}/README.md" \
  --output "${DIST_DIR}/altstore-source.json"

rm -rf "${STAGE_DIR}"

ls -lh "${DIST_DIR}/${IPA_NAME}" "${DIST_DIR}/${IPA_NAME}.sha256" "${DIST_DIR}/altstore-source.json"
