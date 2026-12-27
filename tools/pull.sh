#!/bin/bash
# Copies the newest trace that is not empty from the TV to traces/ and reads it. Usage: pull.sh TV_ADDRESS
set -euo pipefail
cd "$(dirname "$0")/.."
D=/sdcard/Android/data/local.aircast/files
F=$(adb -s "$1:5555" shell "find $D -name 'trace-*.csv' -size +8k" | tr -d '\r' | sort | tail -1)
[ -n "$F" ] || { echo "no trace on the TV"; exit 1; }
adb -s "$1:5555" pull "$F" traces/ >/dev/null
python3 tools/trace.py "traces/$(basename "$F")"
