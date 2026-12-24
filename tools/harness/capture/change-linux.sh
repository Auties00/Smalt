#!/usr/bin/env bash
# Changes the sound devices of a CI machine: change-linux.sh <verb> <sink> [rate]. The verbs are default, disable (the
# null sink of the name goes away), enable (it comes back, at 48 kHz), rate (it comes back at another) and restart (the
# sound server). It refuses to run anywhere but on a GitHub runner whose job allows it.
set -euo pipefail
[ "${GITHUB_ACTIONS:-}" = true ] && [ "${SMALT_HARNESS_CHANGES_DEVICES:-}" = true ] || { echo "this machine must not be changed"; exit 1; }
verb="$1" name="${2:-smalt}" rate="${3:-48000}"
unload() { pactl list short modules | awk -v name="sink_name=$name" '$2 == "module-null-sink" && index($0, name) { print $1 }' | xargs -r -n 1 pactl unload-module; }
load() { pactl load-module module-null-sink "sink_name=$name" "rate=$1" "sink_properties=device.description=$name" > /dev/null; }
main() { pactl set-default-sink smalt; pactl set-default-source smalt.monitor; }
case "$verb" in
  default) pactl set-default-sink "$name"; pactl set-default-source "$name.monitor" ;;
  disable) unload ;;
  enable) unload; load 48000; main ;;
  rate) unload; load "$rate"; main ;;
  restart) pactl exit; sleep 1; pulseaudio -D --start --exit-idle-time=-1; name=smalt; load 48000; main ;;
  *) echo "unknown verb $verb"; exit 1 ;;
esac
