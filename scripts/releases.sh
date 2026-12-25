#!/bin/bash
# Lists the versions of Java that can be downloaded, the newest first: number, whole version.
set -euo pipefail
. "$(dirname "$0")/common.sh"

machine="$(uname -m | sed 's/arm64/aarch64/; s/x86_64/x64/')"
curl --disable --fail --silent --show-error --proto '=https' --max-time 30 "$list" |
  plutil -extract "macos.$machine.jdk" json -o - - |
  grep -oE '"resource":"[^"]*tar\.gz"' |
  sed -E 's#.*resources\\?/([0-9]+)([0-9.]*)\\?/.*#\1	\1\2#' | sort -rn
