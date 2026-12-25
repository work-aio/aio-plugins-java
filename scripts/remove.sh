#!/bin/bash
# Removes a JDK that download.sh put there. Never touches another one. The input is its home.
set -euo pipefail
. "$(dirname "$0")/common.sh"

read -r home || true
folder="${home%/Contents/Home}"
name="$(basename "$folder")"
[ "$folder" = "$downloads/$name" ] && [[ "$name" =~ ^corretto-[0-9.]+$ ]] && [ -d "$folder" ] ||
  fail "This JDK was not downloaded here."
rm -r "$folder"
