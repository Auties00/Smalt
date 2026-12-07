#!/bin/sh
# Writes the nellymoser-ffmpeg-* vectors of the open-audio area: FLV files of Nellymoser Asao that FFmpeg's encoder
# wrote at every rate it codes, so the FLV headers cover the three sound formats (5 at 8 kHz, 4 at 16 kHz, 6 with the
# SoundRate field at 11025, 22050 and 44100 Hz). Every input is a synthetic lavfi signal: a gliding voice-like tone,
# a steady tone, a burst of noise and a stretch of silence, so blocks of every bit allocation occur.
#
# Tool, run as a black box: FFmpeg 8.0.1 (MSYS2 UCRT64 build).
#
# usage: make-vectors.sh OUTPUT_DIRECTORY
set -eu
out=$1
mkdir -p "$out"
cd "$out"

signal='if(lt(t,1.2),0.45*sin(2*PI*(140+60*sin(2*PI*0.8*t))*t)*(0.6+0.4*sin(2*PI*3*t))+0.1*sin(2*PI*900*t),if(lt(t,1.6),0.5*(random(0)-0.5),if(lt(t,1.8),0,0.3*sin(2*PI*2500*t))))'
for rate in 8000 11025 16000 22050 44100; do
    ffmpeg -v error -y -f lavfi -i "aevalsrc=exprs='$signal':s=$rate:d=2.2" -c:a nellymoser nellymoser-ffmpeg-$rate.flv
done
