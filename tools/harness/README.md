# The test harness

Checks that hold every format to a rule from outside Smalt: a specification, a reference tool or an invariant. A check is
one implementation over a table of formats. It fails for the bugs it finds and keeps failing until they are fixed, so
normal builds leave the harness out.

## Run

```
python tools/harness/harness.py run                       # everything
python tools/harness/harness.py run --check cost          # one check
python tools/harness/harness.py run --shard 2/4           # one of four parts; the parts hold every case once
python tools/harness/harness.py run --case 'seek:webm/'   # the cases whose id the expression is found in
python tools/harness/harness.py report                    # sum up the last run again
```

`run` builds the modules, runs the checks and prints what did not pass; it exits with 1 on a failure, an error or when no
case ran or every one was skipped. Arguments after `--` go to Maven (`-- -Dsmalt.test.jvmArgs=-Xmx1g`). Maven alone does it too:
`mvn -Pharness -Dgroups=harness-cost -Dmaven.test.failure.ignore=true -pl it,desktop -am test`.

The files the checks read are made once and kept in `target/harness-corpus` (`-Dsmalt.harness.corpus=<directory>` moves
it).

## Report

`target/harness/results.jsonl` at the root holds one object for each case, from the `target/harness/*.jsonl` of the
modules:

| Key | Value |
|---|---|
| `check` | the check, for example `cost` |
| `input` | the case id, `<operation>:<format>/<name>`, for example `audio-seek:webm/opus/defaults` |
| `format` | the format, for example `webm/opus` |
| `module` | the module that ran it |
| `verdict` | `pass`, `fail`, `difference`, `skip` or `error` |
| `details` | `rules` stated, `broken` ones (rule, message and the difference that covers it), `judges` asked, `measures`, `error` |

`error` is a case that judged nothing: an outside tool failed, or an exception ended it. It fails the run, as `fail` does.

## Every way to open a file

`--check ways` holds every way to hand a file to Smalt to what the path gives, and a reader that was used to a fresh one:

| Cases | What is judged | By |
|---|---|---|
| `audio:`, `video:`, `packets:`, `probe:`, `image:` | memory, channels, short reads, one-way streams and HTTP servers with ranges, short parts, a redirect, no ranges and no length (`Ways`) | the path; ffmpeg judges the path itself: every sample, every picture of a video, the pictures of an image (webpmux and dwebp those of an animated WebP) |
| `endless:` | a stream that goes on after the file plays as the file | the file, ffmpeg on the same address |
| `sound:`, `sound-endless:`, `imageio:` | the same through `AudioSystem` and `ImageIO`, from files, URLs and streams | the `File`, which ffmpeg judges |
| `imageio-region:` | a region is that part of the picture | the whole picture |
| `audio-sequence:`, `video-sequence:`, `packet-sequence:`, `image-sequence:`, `sound-sequence:`, `imageio-sequence:` | random programs of reads, seeks, skips, marks, regions, thumbnails and metadata on one source and one reader | a fresh reader that did only the last seek |

The programs come from fixed seeds (`Programs`); `-Dsmalt.harness.seed=<n>` or `SMALT_HARNESS_SEED` tries others. A
failure names its seed and the shortest program that still fails.

## Extreme values

`--check extremes` passes times around one tick, 71 minutes, 2^31, 2^32, 2^33 and 2^53 and lengths of 0, 1 and a frame
give or take one. A value is in the file as it was given, or the call that passes it refuses it and the writer still
finishes a file.

| Cases | What is judged | By |
|---|---|---|
| `mux:`, `write:` | every muxer that stores times, and `VideoWriter` over it | ffprobe, MP4Box where they differ |
| `encode:` | every video encoder gives a packet the times of its picture | the times given |
| `animate:` | every animation writer | ffprobe, webpmux |
| `demux:` | files ffmpeg wrote with such times | ffprobe, MP4Box |
| `length:` | sounds of extreme lengths | the samples written, ffmpeg |
| `nothing:` | writers finished before anything was written: a file that opens, or a refusal | |

## Siblings

`--check siblings` puts the same questions to codecs with the same contract. A documented answer, or damage that one of
them marks and its sibling does not, is a rule and fails. An option, a side datum or a refusal that one has and its
sibling lacks is listed under `REPORT` in the output (`report.*` in the measures) and fails nothing: it is for the owner
to judge.

## Captured sound and pictures

Two checks of the module `capture`. **`--check replay`** needs no device and runs on every system: it runs the real
sessions of macOS, Windows and Linux on simulated systems (`capture.harness.sim`). A class loader sends the calls of
Smalt's classes to the native linker, the clock and the waits to a simulation, and leaves everything else as it is; the
simulated clock moves only while every thread waits, so a minute takes no time and every run is the same.

| Cases | What is judged |
|---|---|
| `change:` | sessions while a device goes away, changes its rate or loses its service, the default switches, a process starts or ends: every frame arrives, or the sound is back within five seconds, or one read fails and the next reports the end |
| `gate:`, `playback:` | a macOS loopback takes no gated sound for a broken tap; a playback plays every frame once and restarts only after a late cycle |
| `voice:` | the state of the echo canceller against what the API documents |
| `loss:` | frames Windows reports as lost are reported to the caller |
| `screen:`, `volume:`, `devices:`, `permission:` | the thread of a screen session over a scripted grabber; the volume against the device's own control; lists and events; the permission prompt |
| `control:`, `virtual-camera:` | a control has the value set or the change throws; pictures written = read + dropped |

What the simulations take for granted is listed in `SimMac` and `SimWindows`, with its source.

**`--check live`** plays and shows things, so it needs `SMALT_HARNESS_LIVE=true` and a virtual cable
(`SMALT_TEST_AUDIO_LOOPBACK=<output>|<input>`; VB-Audio's is found by itself), and skips without them:

| Cases | What is judged | By |
|---|---|---|
| `record:`, `leave-out:`, `beside-exclusive:` | every 10 ms block of input, loopback and process loopback: its place in the sound, both channels, the level within 0.5 dB, nothing lost or repeated without a report (`ContinuityMeter`) | the sound played by Java Sound in another process; its recorder tells losses of the cable from the session's. An exclusive session of macOS shuts other processes out, so there both run in the test's own |
| `play:` | the same for a playback | two recorders of Java Sound |
| `moving:`, `frozen:`, `change:`, `sound:` | pictures of a window that paints the time: none old, none out of order, stamps that keep pace, the right colors; the window moved, resized, minimized, closed; its sound with its picture | the painted time |
| `region:` | a region is that part of the source, to the pixel | the painted field; ffmpeg before and after (on Linux the system's, as the pinned one has no x11grab) |
| `process:` | a process loopback while its process moves to another output, starts late, ends | the sound played |
| `device:`, `voice:` | the default, a device, its rate or the service changes; a call with voice processing. They change the machine, so they run only where `GITHUB_ACTIONS` and `SMALT_HARNESS_CHANGES_DEVICES` are both `true` | the sound played; where a playback or a moved player is not heard, a recorder of Java Sound that has to hear Java Sound's own player there |
| `virtual-camera:`, `control:`, `pipewire-control:` | the cameras of the Linux job, under the same two conditions | ffmpeg, the kernel's own value of a control |

After a change only frames that come from then on count, so that a session which delivers nothing any more fails. Sound
that went through another rate is also looked for by its tones below 14 kHz. PulseAudio moves the streams of the old
default sink to the new one, so there the check moves its player back before it asks who hears it.

A hosted Mac draws without a graphics card, and late. There, and only there, `screen-age.swift` captures the same window
with ScreenCaptureKit itself, and the limits for the age of a picture grow by what that capture is late and one refresh, by
100 ms at most (`LateScreen`); without its pictures the case is skipped as unproven. The report has both numbers. In the
same way `screen-sound.swift` listens to the screen when Smalt's session hears none of the window's sound: the case fails
if that program hears it, and is skipped as unproven if it does not.

The call with voice processing has no echo: it holds only that the voice at the microphone comes through and that the
state of the processing is steady. Three rooms made of virtual devices gave no echo that follows its sound by a steady
time. The taps of macOS are traced: their callbacks and rebuilds are in the report.

On CI the devices are set up for these checks first, all at 48 kHz: `change-linux.sh prepare`, `change-windows.ps1
prepare`, and on Windows the newer VB-Audio driver, which has a second output and needs the registry values that its own
set-up writes. If a tone does not come through that one unchanged (`windows-cable-check.ps1`), the job warns, installs the
older driver, and the cases that need a second output are skipped.

Around each sound case the volumes, mutes, defaults and formats of all devices are read with the system's own tools and
must be the same afterwards (`state-unchanged`). A run in which the machine held a thread for longer than the device
buffers is repeated, twice at most, and only if something was lost; so is one of converted sound in which the second
recorder shows that the cable itself broke the sound, as VB-Audio's does now and then. Each run is in the report, and a
machine that stays too busy skips the case (`env:starved`). Recordings stay in memory. The
sounds differ from run to run; the report names the seed, and `SMALT_HARNESS_SEED` repeats it. One run at a time has the
machine: another one waits (`~/.smalt/capture-live.lock`). The job of `capture.yml` runs these checks when it is
dispatched with `harness=true`.

**What a person has to test**, because no hosted machine can. Use a loudspeaker and a microphone, not a headset:

- Echo cancelling (`voice:capture/echo`), on macOS, on Linux with PulseAudio and with PipeWire, and on Windows. Play a
  recorded voice on the default output, talk now and then, and record with `voiceProcessing(true)` and again without. Where
  the session says `APPLIED`, the recorded voice must be hardly heard, and your own must stay whole, also while both talk.
  Play it from the program that records and then from another, such as a browser.
- After such a recording the volume of the microphone in the system's settings is the one from before. PulseAudio's echo
  canceller leaves the source it records at 33 %, with any program.

## Legitimate differences

`differences.tsv` lists where a rule does not hold for a reason that is not a bug. Such a case gets the verdict
`difference`; every run reports it and names the entries the owner has not approved. A new entry says `no`, names its
rule and its cases as narrowly as it can, and gives the reason. For a measured value (`run.atMost`) its last column is
the ceiling, the most the reason explains, such as `1.1*file.bytes` or `2.1*long.file+5000000`: beyond it the case fails. A known bug never goes in: its case fails.

## Write a check

Put the class in `it` (or in `desktop`, for ImageIO and Java Sound), under a `harness.<check>` package:

```java
@Tag("harness")
@Tag("harness-reader")
@DisplayName("Second reader")
class DurationTest {
    @TestFactory
    @DisplayName("ffprobe finds the duration Smalt finds")
    Stream<DynamicTest> durations() throws Exception {
        return Check.of(DurationTest.class).cases("duration", Samples.cases(Samples.audio()), (sample, run) -> {
            var file = Corpus.file(sample.seconds(Samples.SHORT));
            var answer = run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-show_format",
                    file.toString());
            var expected = Double.parseDouble(Json.at(answer, "format", "duration").toString());
            var actual = Media.probe(file).durationMicros().orElseThrow() / 1e6;
            run.measure("seconds", actual);
            // the coarsest clock of these containers is a millisecond
            run.expect("duration", Math.abs(actual - expected) <= 0.001, actual + " s, ffprobe " + expected);
        });
    }
}
```

- **Every test is a `@TestFactory` that returns `Check.cases`.** That gives each case its line in the report and its
  place in a shard. Make files inside the body, not in the list of cases, which every shard builds.
- **State rules with `run.expect` or `run.atMost`**, not with assertions: a broken rule does not end the case, and its name
  is what `differences.tsv` refers to. A case that states no rule is an error.
- **Ask outside tools through `run.judge` or `run.judgeJson`.** A missing tool is a skip, or a failure where
  `smalt.test.requireOracles` names it; a tool that fails or answers nothing is an error.
- **Tolerances and budgets have their reason next to them**: a specification or a property of the format, never what the
  code does today.
- **Add rows to `Samples` and `Stills`** rather than making files for one check, so that every check gains from them.
  A Smalt-made file goes through `Recipe.java`, and needs an outside judge before anything is concluded from it.
- **Count, do not time**: `Meter` (packets decoded, bytes allocated, file I/O), `CountingSource` (bytes read),
  `testkit.io.FixtureServer` (bytes sent over HTTP).

## The quality check

`--check quality` compares every encoder with the reference encoder of its format, on the same material, at the speed of
the same class. The same outside decoder decodes both, and outside tools measure video and pictures; the noise-to-mask
ratio and the band levels of sounds are computed by the test kit from ffmpeg's decodes.

| Operation | What is compared | Rules |
|---|---|---|
| `video` | clips of one kind of content at four constant qualities | `gap.*`: the size needed for the same quality (BD-rate), by the PSNR and SSIM of the luma and the PSNR of luma and chroma together (`yuv`, 6:1:1); `dip`: no single frame is ruined |
| `bitrate` | a clip of six kinds of content at a bitrate, in one pass and two | `bitrate`: not over the target; `part`: no part far behind what the reference reaches at a constant quality and the same total size, or with its own rate control where that is less; `unspent`: no bits left over while a part is behind; `dip` |
| `still` | pictures at four qualities | `gap.*`: BD-rate for PSNR and SSIMULACRA 2 |
| `same` | JPEG and WebP | `identical`: the bytes of cjpeg and cwebp |
| `audio` | sounds at four rates | `gap.*` at the same size: levels of the bands (`spectrum`), noise-to-mask ratio (`nmr`) and share of the frames with audible noise (`disturbed`), and for clicks the noise just before them (`echo`), but only the levels for HE-AAC v2 and for E-AC-3 with spectral extension, which rebuild what the reference codes; `bandwidth.less`; `complete`: no samples lost; `level`: a band the decoder rebuilds from parameters is as loud as in the sound of the reference |
| `lossless` | FLAC and ALAC | `exact`: ffmpeg decodes every sample; `larger`: the size against flac and Apple's encoder |

In `video` and `still`, `order` fails where a finer setting gives a larger file that looks worse.

Two tables hold what the rules compare with:

- **`quality-limits.tsv`: the gap that is allowed.** The owner decides it. Until a row says `yes` its provisional limit is
  in force, which is wide and fails on clear defects only.
- **`quality.tsv`: what every case measured at the last accepted change.** The encoders are deterministic, so the rules
  `loss.*` find a small loss that the wide limits let through. They say nothing about whether the quality is good enough.
  A case without a row breaks the rule `recorded`. JPEG, WebP, FLAC and ALAC need no row.

```
python tools/harness/quality.py table     # the gaps of the last run, for reading
python tools/harness/quality.py record    # record the last run, after a change of an encoder that was measured
```

`record` refuses any case that got worse, however little, so that small losses do not add up unseen; `--accept-loss` is
for a loss that was decided.

Run it in shards: on an 8-core PC busy with other jobs each of three took 19 to 26 minutes, two fifths of that in the
21 `bitrate` cases. That is with AVX2 vectors, two to three times as fast, which a Windows run turns on with
`-- -Dsmalt.test.cpuArgs=-XX:UseAVX=2`; the output of an encoder does not depend on them. The first run also makes the
streams of the reference encoders, which the corpus keeps.

The tools it needs beside ffmpeg are avifenc, heif-enc, cjxl, djxl, ssimulacra2, avifdec, heif-dec, cjpeg, cwebp, flac and
smalt-alacenc. The reference of HE-AAC is the encoder of Windows, through ffmpeg's `aac_mf`.

## What is stable

Other checks build on the package `testkit.harness` in core's tests.

| Stable | May still change |
|---|---|
| `Check.of`, `Check.cases`, `Case`; `CaseRun.expect`, `atMost`, `measure`, `judge`, `judgeJson` | the contents of `Samples` and `Stills`: rows are added, and an id stays once a report has used it |
| `Recipe` and `Corpus.file` | `Meter` and `PacketTable`: methods are added |
| the keys and verdicts of the report, the columns of `differences.tsv` | the text `harness.py` prints |
| the tags `harness` and `harness-<check>`, the `smalt.harness.*` properties | |
