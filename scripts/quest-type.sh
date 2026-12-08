#!/usr/bin/env bash
# quest-type.sh — type a secret on the host, inject it into the focused field on the Quest.
#
# Nothing lands in shell history, argv, or the device keyboard; the text goes
# straight into whatever EditText has focus. Use it for the 50-char Google
# password in MicroG's login WebView, a Spotify password, anything.
#
#   ./quest-type.sh                 # prompt for secret, type it, press Enter
#   ./quest-type.sh --no-enter      # type only
#   ./quest-type.sh --tap 250 420   # tap a field first, then type
#   echo -n "hunter2" | ./quest-type.sh --stdin
#
# Env: ADB_SERIAL (default 10.3.0.49:5555)

set -euo pipefail
SERIAL="${ADB_SERIAL:?set ADB_SERIAL, e.g. export ADB_SERIAL=192.168.1.50:5555}"

tap_x=""; tap_y=""; enter=1; from_stdin=0
while [ $# -gt 0 ]; do
  case "$1" in
    --tap) tap_x="$2"; tap_y="$3"; shift 3 ;;
    --no-enter) enter=0; shift ;;
    --stdin) from_stdin=1; shift ;;
    -h|--help) sed -n '2,14p' "$0"; exit 0 ;;
    *) echo "unknown arg: $1" >&2; exit 2 ;;
  esac
done

secret=""
if [ "$from_stdin" = 1 ]; then
  IFS= read -r secret || true
else
  printf 'secret (not echoed): ' >&2
  IFS= read -rs secret
  printf '\n' >&2
fi
[ -n "$secret" ] || { echo "empty, nothing sent" >&2; exit 1; }

if [ -n "$tap_x" ]; then
  adb -s "$SERIAL" shell input tap "$tap_x" "$tap_y"
  sleep 0.4
fi

# `input text` takes one argument: %s is the only escape it understands.
# Wrap for the device shell so quotes/spaces/globs survive both shells.
payload="${secret// /%s}"
payload="'${payload//\'/\'\\\'\'}'"

adb -s "$SERIAL" shell "input text $payload"
if [ "$enter" = 1 ]; then
  adb -s "$SERIAL" shell input keyevent 66
fi

unset secret payload
echo "sent" >&2
