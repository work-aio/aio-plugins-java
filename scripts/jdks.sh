#!/bin/bash
# Lists the JDKs of this Mac for the panel. This works without any Java.
set -euo pipefail
. "$(dirname "$0")/common.sh"
jdks
