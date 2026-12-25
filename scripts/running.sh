#!/bin/bash
# What was started in this project and still runs, each as: configuration, name, nonce of the debugger.
#   running.sh           lists it
#   running.sh stop      stops the configuration in the input
#   running.sh stop-all  stops everything
set -euo pipefail
. "$(dirname "$0")/common.sh"

# The records of what still runs. One can be left over, and its number can be used by another program since.
alive() {
  local file pid
  for file in "$running"/*; do
    [ -f "$file" ] || continue
    pid="$(basename "$file")"
    if [ "$(sed -n 1p "$file")" = "$(began "$pid")" ]; then echo "$file"; else rm -f "$file"; fi
  done
}

# A program and all that it started.
family() {
  local child
  echo "$1"
  for child in $(pgrep -P "$1" || true); do family "$child"; done
}

stop() {
  local pid pids left time
  pids="$(family "$(basename "$1")")"
  # Asked first, so that it can end in good order.
  for pid in $pids; do kill -TERM "$pid" 2> /dev/null || true; done
  for ((time = 0; time < 40; time++)); do
    left=""
    for pid in $pids; do kill -0 "$pid" 2> /dev/null && left="$left $pid"; done
    [ -n "$left" ] || break
    sleep 0.2
  done
  # One that a debugger has stopped cannot end by itself.
  for pid in $left; do kill -KILL "$pid" 2> /dev/null || true; done
  rm -f "$1"
}

case "${1:-list}" in
  list) alive | while IFS= read -r file; do sed -n 2p "$file"; done ;;
  stop)
    wanted="$(cat)"
    alive | while IFS= read -r file; do
      [ "$(sed -n 2p "$file" | cut -f1)" = "$wanted" ] && stop "$file"
      true
    done
    ;;
  stop-all)
    found="$(alive)"
    [ -n "$found" ] || { echo "Nothing runs that was started here."; exit 0; }
    while IFS= read -r file; do
      echo "Stopping $(sed -n 2p "$file" | cut -f2)…"
      stop "$file"
    done <<< "$found"
    echo "Stopped."
    ;;
esac
