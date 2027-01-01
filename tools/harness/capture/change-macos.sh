#!/usr/bin/env bash
# Changes the sound devices of a CI machine: change-macos.sh <verb> <name of the device> [rate]. The verbs are default,
# disable (an aggregate device of the name is destroyed), enable (it is created over BlackHole 16ch), rate and restart
# (CoreAudio's daemon). It refuses to run anywhere but on a GitHub runner whose job allows it.
set -euo pipefail
[ "${GITHUB_ACTIONS:-}" = true ] && [ "${SMALT_HARNESS_CHANGES_DEVICES:-}" = true ] || { echo "this machine must not be changed"; exit 1; }
case "$1" in
  default) SwitchAudioSource -s "$2" -t output ;;
  restart) sudo killall -9 coreaudiod; sleep 3 ;;
  disable | enable | rate) swift "$(dirname "$0")/change-macos.swift" "$@" ;;
  *) echo "unknown verb $1"; exit 1 ;;
esac
