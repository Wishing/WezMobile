#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
RUST_MANIFEST="${REPO_ROOT}/rust/Cargo.toml"
INCLUDE_DIR="${REPO_ROOT}/rust/wezmobile-ios/include"
OUT_DIR="${REPO_ROOT}/ios/Build"
XCFRAMEWORK="${OUT_DIR}/WezMobileCore.xcframework"
STATIC_LIB="${REPO_ROOT}/rust/target/aarch64-apple-ios/release/libwezmobile_ios.a"

export IPHONEOS_DEPLOYMENT_TARGET=16.0

cargo build \
  --manifest-path "${RUST_MANIFEST}" \
  --release \
  --locked \
  --target aarch64-apple-ios \
  -p wezmobile-ios

rm -rf "${XCFRAMEWORK}"
mkdir -p "${OUT_DIR}"

xcodebuild -create-xcframework \
  -library "${STATIC_LIB}" \
  -headers "${INCLUDE_DIR}" \
  -output "${XCFRAMEWORK}"

echo "Built ${XCFRAMEWORK}"
