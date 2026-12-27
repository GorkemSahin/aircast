#!/bin/bash
# Plays a test stream with a recorded trace's timing on the TV, then reads the new trace. No phone needed.
# Usage: replay.sh TV_ADDRESS stream.bin [raw]     raw: leave the stream's header as the phone sends it
# Make a stream: swiftc $(bash fix-modulemap.sh) -O -swift-version 5 -target arm64-apple-macos14.0 make_replay.swift -o make_replay; ./make_replay trace.csv stream.bin
set -euo pipefail
cd "$(dirname "$0")/.."
A="adb -s $1:5555"
D=/sdcard/Android/data/local.aircast/files
# Somebody may be mirroring right now. This test restarts the app and would cut them off.
P=$($A shell pidof local.aircast | tr -d '\r' || true)
if [ -n "$P" ]; then
  L=$($A shell "logcat -d --pid=$P" | grep -E "AirCast *: (mirroring|connected|the phone is gone)" | tail -1)
  case "$L" in *"mirroring true"*|*connected*) echo "a device is mirroring now, not started: $L"; exit 1;; esac
fi
$A push "$2" $D/replay.bin >/dev/null
$A shell am force-stop local.aircast
$A shell am start -n local.aircast/.MainActivity --ez trace true --es replay $D/replay.bin --ez raw "$([ "${3:-}" = raw ] && echo true || echo false)" >/dev/null
from=$($A shell "date '+%m-%d %H:%M:%S.000'" | tr -d '\r')
for i in $(seq 90); do
  sleep 1
  $A shell "logcat -d -T '$from'" | grep -q "replay ended" && break
done
$A shell "logcat -d -v time -T '$from'" > .build/replay.log
grep -E "media-info: |sound moved|replay|FATAL|[EW]/AirCast" .build/replay.log | cut -c1-140 | tail -40
grep "sound error" .build/replay.log | awk '{print $(NF-4),$(NF-2),$NF}' | tr '\n' ';' ; echo
tools/pull.sh "$1"
