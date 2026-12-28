#!/bin/bash
# Starts the part of the plugin that is written in Java, which gets the JDKs of this Mac in AIO_JDKS.
# It is compiled the first time, and again after an update of the plugin.
set -euo pipefail
. "$(dirname "$0")/common.sh"

AIO_JDKS="$(jdks)"
home="$(own_jdk "$AIO_JDKS")"
[ -n "$home" ] || fail "This needs a JDK of version 17 or later. Download one in the Java tab."

sum="$(cat "$plugin"/src/*.java <(echo "$home") | shasum | cut -c1-16)"
classes="$data/classes/$sum"
if [ ! -d "$classes" ]; then
  mkdir -p "$data/classes"
  work="$(mktemp -d "$data/classes/new.XXXXXX")"
  "$home/bin/javac" -nowarn -encoding UTF-8 --release 17 -d "$work" "$plugin"/src/*.java >&2 ||
    { rm -r "$work"; fail "The plugin could not be compiled."; }
  # Two can be at this at the same time. A link is made at once or not at all, and one of them is enough.
  ln -sn "$work" "$classes" 2> /dev/null || rm -r "$work"
fi
export AIO_JDKS AIO_DATA="$data" AIO_HOME="$home" AIO_PLUGIN="$plugin"
# The service stays, so it has a limit, and gives back what it does not need.
limits=""
[ "$1" = serve ] && limits="-Xms32m -Xmx256m -XX:SoftRefLRUPolicyMSPerMB=5 -XX:MinHeapFreeRatio=5 -XX:MaxHeapFreeRatio=15 -XX:-ShrinkHeapInSteps"
# shellcheck disable=SC2086
exec "$home/bin/java" -XX:TieredStopAtLevel=1 -XX:+UseSerialGC $limits -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 \
  -Dstderr.encoding=UTF-8 -cp "$classes" Main "$@"
