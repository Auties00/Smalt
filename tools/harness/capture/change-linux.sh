#!/usr/bin/env bash
# Changes the sound devices of a CI machine: change-linux.sh <verb> <sink> [rate]. The verbs are default, disable (the
# null sink of the name goes away), enable (it comes back, at 48 kHz), rate (it comes back at another) and restart (the
# sound server), and prepare, which gives the checks two sinks they know: at 48 kHz, at full volume, and without the
# modules that remember the volume and the sink of an earlier stream. It refuses to run anywhere but on a GitHub runner
# whose job allows it.
set -euo pipefail
[ "${GITHUB_ACTIONS:-}" = true ] && [ "${SMALT_HARNESS_CHANGES_DEVICES:-}" = true ] || { echo "this machine must not be changed"; exit 1; }
verb="$1" name="${2:-smalt}" rate="${3:-48000}"
# the whole argument: smalt-second begins with smalt
unload() { pactl list short modules | awk -v name="sink_name=$name" '$2 == "module-null-sink" { for (i = 3; i <= NF; i++) if ($i == name) print $1 }' | xargs -r -n 1 pactl unload-module; }
load() { pactl load-module module-null-sink "sink_name=$name" "rate=$1" "sink_properties=device.description=$name" > /dev/null; }
prepare() {
  pactl unload-module module-stream-restore || true
  pactl unload-module module-device-restore || true
  for name in smalt smalt-second; do
    unload; load 48000
    pactl set-sink-volume "$name" 100%; pactl set-source-volume "$name.monitor" 100%
    pactl set-sink-mute "$name" 0; pactl set-source-mute "$name.monitor" 0
  done
  main
}
main() { pactl set-default-sink smalt; pactl set-default-source smalt.monitor; }
case "$verb" in
  default) pactl set-default-sink "$name"; pactl set-default-source "$name.monitor" ;;
  disable) unload ;;
  enable) unload; load 48000; main ;;
  rate) unload; load "$rate"; main ;;
  restart) pactl exit; sleep 1; pulseaudio -D --start --exit-idle-time=-1; prepare ;;
  prepare) prepare ;;
  *) echo "unknown verb $verb"; exit 1 ;;
esac
