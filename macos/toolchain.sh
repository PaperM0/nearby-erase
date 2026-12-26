#!/bin/bash
# Selects a working Swift toolchain. On machines where the Command Line Tools
# swift-package is broken, fall back to an installed Xcode (including Xcode on
# an external volume).
if [[ -z "${DEVELOPER_DIR:-}" ]]; then
  if ! swift package --version >/dev/null 2>&1; then
    for candidate in /Applications/Xcode.app /Applications/Xcode-beta.app \
                     /Volumes/*/APPS/Xcode.app /Volumes/*/APPS/Xcode-beta.app \
                     /Volumes/*/Xcode.app /Volumes/*/Xcode-beta.app; do
      if [[ -d "$candidate/Contents/Developer" ]]; then
        export DEVELOPER_DIR="$candidate/Contents/Developer"
        echo "Using Xcode at $candidate" >&2
        break
      fi
    done
  fi
fi
if [[ -n "${DEVELOPER_DIR:-}" ]]; then
  export DEVELOPER_DIR
fi
