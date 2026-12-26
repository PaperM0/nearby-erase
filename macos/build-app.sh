#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
source ./toolchain.sh

CONFIG="${CONFIG:-release}"
BUILD_DIR="build"

echo "==> Building NearbyErase ($CONFIG)"
swift build -c "$CONFIG" --product NearbyErase
BIN_DIR="$(swift build -c "$CONFIG" --product NearbyErase --show-bin-path)"

package_app() {
  local app_dir="$1"
  local plist="$2"
  local binary="$3"
  rm -rf "$app_dir"
  mkdir -p "$app_dir/Contents/MacOS" "$app_dir/Contents/Resources"
  cp "$binary" "$app_dir/Contents/MacOS/NearbyErase"
  cp "$plist" "$app_dir/Contents/Info.plist"
  printf 'APPL????' > "$app_dir/Contents/PkgInfo"
  codesign --force --sign - --timestamp=none "$app_dir" >/dev/null
}

package_app "$BUILD_DIR/NearbyErase.app" "Resources/Info.plist" "$BIN_DIR/NearbyErase"

echo "==> Building NearbyErase Mock ($CONFIG)"
swift build -c "$CONFIG" --product NearbyErase -Xswiftc -DMOCK_BUILD --scratch-path .build-mock
MOCK_BIN_DIR="$(swift build -c "$CONFIG" --product NearbyErase -Xswiftc -DMOCK_BUILD --scratch-path .build-mock --show-bin-path)"
package_app "$BUILD_DIR/NearbyErase Mock.app" "Resources/Info-mock.plist" "$MOCK_BIN_DIR/NearbyErase"

echo
echo "Built:"
echo "  $PWD/$BUILD_DIR/NearbyErase.app"
echo "  $PWD/$BUILD_DIR/NearbyErase Mock.app"
echo
echo "Run with: open \"$PWD/$BUILD_DIR/NearbyErase.app\""
