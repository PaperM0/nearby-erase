#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
source ./toolchain.sh

swift build -c release --product ProtocolSelfTest
BIN_DIR="$(swift build -c release --product ProtocolSelfTest --show-bin-path)"
"$BIN_DIR/ProtocolSelfTest"
