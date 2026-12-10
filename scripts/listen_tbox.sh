#!/usr/bin/env bash
set -euo pipefail

# Stream live Tbox CarLife MEDIA audio (AirPlay, YouTube, BT music, etc.) to the host speakers.
# Usage: bash scripts/listen_tbox.sh --serial <box-ip>:5555

ADB="${ADB_BIN:-$(command -v adb || true)}"
SERIAL=""
while [ $# -gt 0 ]; do
  case "$1" in
    --serial|-s) SERIAL="${2:?}"; shift 2 ;;
    *) echo "Usage: $0 [--serial <ip>:5555]" >&2; exit 2 ;;
  esac
done

if [ -z "$ADB" ]; then
  echo "adb not found; set ADB_BIN or add adb to PATH" >&2
  exit 1
fi
if ! command -v ffplay >/dev/null 2>&1; then
  echo "ffplay not found; install ffmpeg (brew install ffmpeg)" >&2
  exit 1
fi

ADB_ARGS=()
if [ -n "$SERIAL" ]; then
  ADB_ARGS=(-s "$SERIAL")
fi

cleanup() {
  "$ADB" "${ADB_ARGS[@]}" shell 'su -c "pkill -f \"[o]rg.carlife.hulab.AudioTap\" 2>/dev/null || true"' >/dev/null 2>&1 || true
}
trap cleanup INT TERM EXIT

# Ensure no stale AudioTap holds the AudioPolicy
cleanup

echo "Listening to Tbox MEDIA audio (48 kHz stereo PCM -> ffplay). Press Ctrl+C to stop." >&2
"$ADB" "${ADB_ARGS[@]}" exec-out \
  'su -c "CLASSPATH=/data/adb/carlife/carlife-md-api28.jar exec app_process /system/bin org.carlife.hulab.AudioTap 2>/dev/null"' \
  | ffplay -f s16le -ar 48000 -ch_layout stereo -nodisp -loglevel warning -
