#!/bin/bash
# Downloads the newest JDK with this number, and only keeps it when its checksum is right.
set -euo pipefail
. "$(dirname "$0")/common.sh"

number="${1:-}"
[[ "$number" =~ ^[0-9]+$ ]] || fail "\"$number\" is not a version of Java."
machine="$(uname -m | sed 's/arm64/aarch64/; s/x86_64/x64/')"
mkdir -p "$downloads"
work="$(mktemp -d "$data/download.XXXXXX")"
trap 'rm -r "$work"' EXIT

curl --disable --fail --silent --show-error --proto '=https' --max-time 30 --output "$work/list" "$list"
field() { plutil -extract "macos.$machine.jdk.$number.tar\\.gz.$1" raw -o - "$work/list"; }
resource="$(field resource)" || fail "There is no Java $number for this Mac."
expected="$(field checksum_sha256)"
name="$(basename "$resource" .tar.gz | sed -E 's/^amazon-corretto-([0-9.]+)-.*/corretto-\1/')"
[[ "$name" =~ ^corretto-[0-9.]+$ ]] || fail "The list of versions looks different than expected."
[ ! -e "$downloads/$name" ] || fail "$name is downloaded already."

echo "Downloading ${name}…"
curl --disable --fail --location --progress-bar --proto '=https' --output "$work/jdk.tar.gz" "https://corretto.aws$resource"
actual="$(shasum -a 256 "$work/jdk.tar.gz" | cut -d' ' -f1)"
[ -n "$expected" ] && [ "$expected" = "$actual" ] || fail "The download is damaged: its checksum is wrong. Nothing was installed."

echo "Unpacking…"
mkdir "$work/unpacked"
tar -xzf "$work/jdk.tar.gz" -C "$work/unpacked"
set -- "$work"/unpacked/*
[ $# = 1 ] && [ -x "$1/Contents/Home/bin/javac" ] || fail "There is no JDK in the download."
mv "$1" "$downloads/$name"
echo "Java $number is ready: $downloads/$name"
