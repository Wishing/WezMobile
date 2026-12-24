#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SRC="${REPO_ROOT}/ios/WezMobile"
TMP_BIN="/tmp/wezmobile-swift-logic-tests"

python3 "${REPO_ROOT}/scripts/sync-shared.py"

swiftc \
  "${SRC}/AppLanguage.swift" \
  "${SRC}/GeneratedSharedConfig.swift" \
  "${SRC}/TerminalZoom.swift" \
  "${SRC}/TerminalScrollAccumulator.swift" \
  "${SRC}/ProfileStore.swift" \
  "${SRC}/ProxyStore.swift" \
  "${SRC}/TransportResolver.swift" \
  "${SRC}/AppUpdateParser.swift" \
  "${SRC}/MuxReconnectController.swift" \
  "${SRC}/NetworkChangeMonitor.swift" \
  "${REPO_ROOT}/ios/Tests/LogicTests.swift" \
  -o "${TMP_BIN}"

"${TMP_BIN}"
rm -f "${TMP_BIN}"
