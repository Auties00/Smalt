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

`run` builds the modules (with `--check` only those that hold it and what they need), runs the checks and prints what did not pass; it exits with 1 on a failure or an error, and
when the run does not count: its last lines state how many cases were planned, ran, were skipped (by reason), rejected,
never ended or did not change with a planted bug (`counts.py`). A run does not count when a planned case never ended, when
none was planned or ran, when more were skipped than ran, when a report is cut off, without a plan or older than a day
(`--old`), when a case was reported twice or never planned, or when one was skipped for another reason than that it does
not apply (`input:`, `platform:`). `--may-miss <case>=<reason>` accepts such a skip by the name the report gives it, and
`<reason>=<number>` that many of them; one that accepts nothing, or another number, fails the run. A run requires every outside tool (`SMALT_TEST_REQUIRE_ORACLES=true`), so that a missing one fails its case. `report FILE...` sums up single reports, and `--control
REPORT` compares a run with a planted bug to one without it: at least one case must differ, and the control must
have judged every one. Arguments after `--` go to Maven (`-- -Dsmalt.test.jvmArgs=-Xmx1g`). Maven alone does it too:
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

A check may try a case again where a busy machine can break a rule by itself, but never in silence: a rule that only
some tries broke is in the measure `unsteady`, with what was measured in both tries and whether the reference broke it
too. The summary lists it under `UNSTEADY` and says how many cases have one, whatever their verdict. It fails the run
where the same case breaks the same rule once in two runs in a row, or where more than 5 % of the cases of a check are
unsteady in their last run (two at least): noise that breaks one try in twenty breaks two tries of a case in every third
run of 171 cases, so beyond that a second try tells nothing. The two last runs of each case are in
`target/harness/unsteady.json`; a CI that starts from a clean directory has to keep that file from one run to the next.

`error` is a case that judged nothing: an outside tool failed, or an exception ended it. It fails the run, as `fail` does.

## Every way to open a file

`--check ways` holds every way to hand a file to Smalt to what the path gives, and a reader that was used to a fresh one:

| Cases | What is judged | By |
|---|---|---|
| `audio:`, `video:`, `packets:`, `probe:`, `image:` | memory, channels, short reads, one-way streams and HTTP servers with ranges, short parts, a redirect, no ranges and no length (`Ways`) | the path; ffmpeg judges the path itself: every sample, every picture of a video, the pictures of an image (webpmux and dwebp those of an animated WebP) |
| `transcode-sync:` | a sound or pictures that begin late, a gap in the sound, a source trimmed or joined, with the sound, the pictures, both or neither coded again: each tone still comes with its white picture | ffprobe and ffmpeg read both from the result; what ffmpeg makes of the same is measured beside it and does not judge |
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
| `virtual-camera:`, `control:`, `pipewire-control:` | the cameras of the Linux job, under the same two conditions | v4l2-ctl, as ffmpeg itself loses pictures of a fast camera; the kernel's own value of a control |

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

`PrintWindow` does not wait for the window to finish painting: `print-window.ps1`, without Smalt, got up to 3 torn pictures of
600 on a hosted machine, of two paintings up to 64 ms apart. For that way alone a picture with the later painting above one seam
and the one before it below passes, if everything under the painted time is that of a whole picture to the pixel. The report
counts them: where more than one is torn, 600 more pictures are read, and at most 4 of 600 may be. Every other mixture fails.

A picture that shows something else than the window is kept in `capture/target/harness/pictures`, with the ones before and after
it.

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

`known.tsv` names the bug behind a failure: one line for one exact symptom in a rule of some cases, with a failure it stands for and
one beside it that it must not take. Nothing passes because of it. The report writes the bug behind the message and ends with how many
broken rules are of bugs with a number and how many of none.

## The checks on edits

- **`privacy`** strips the location, and all metadata, from the camera files of ExifTool's collection, from the same
  metadata moved into every other format, from one file for each tag about a place in ExifTool's own list, and from files
  with places in further images, videos, trailers and tags. ExifTool reads what is left (with the images and videos carved
  out of the file, which it does not open), and a byte search looks for the planted or original coordinates. Its rules:
  `place:<tag>` (a tag still names a place), `bytes`, `identity:<tag>` (after `stripAll`), `refused`,
  `has-location.before`, `.after` and `.false-alarm` (Smalt's own answer against ExifTool's
  and, after the edit, against the bytes too).
  The route in a video counts as a place (owner, 2026-12-26): the `gpmd` track of GoPro cameras, `camm` tracks and texts
  with a position must be gone after `stripLocation`, and `hasLocation` must report them before.
  `maker-note` is a place left in a maker note, by a name ExifTool knows or by the bytes of the position in any common
  form. A note without a place must stay as it is (`maker-note.dropped`, `.changed`); one with a place
  or the city of a clock is edited so that ExifTool reads the rest as before (`.damaged`), or dropped where that is not
  safe and only if Smalt reports it: it has no way to, so a dropped note fails (`.given-up`) and is named after the camera. `maker-note-setting` is the choice between
  the time of home and of abroad.
  Decided by the owner on 2026-12-26: the city a camera's clock is set to must go (`clock-city`); the map data of GeoTIFF must go (`place:`, and `geotiff:<entry>` where ExifTool reads no more) and
  `hasLocation` reports it; names of places count wherever they stand in XMP and IPTC; and `stripAll` leaves no block that
  no specification knows (`identity-part:<part>`) unless the picture needs it (`Structure` says per format how that is
  told). `neighbour:<name>` is something beside a removed part that has to stay, and `pixels` compares what an outside
  decoder makes of the picture. Open: whether `hasLocation` reports the city of a clock, which is not judged.
  Reports name tags and files, never a value.
  It also looks into what a file holds packed (`Packed`: zlib, gzip, Base64, hexadecimal text, `brob` boxes, which
  ExifTool unpacks with the Perl module `IO::Uncompress::Brotli`, cut XMP and unsynchronised ID3). Deflate streams without
  a header are looked for only where a format keeps data of its own (`RawDeflate` says where and why).
  At most 16 MB of a stream and 64 MB of a file are unpacked. A file with more breaks the rule `searched-whole`: what was
  not searched is not clean.
  The byte search knows a position only from ExifTool or because the harness planted it; for any other file it is blind,
  and `files with a known position` counts how many it covers. It looks for made-up positions too:
  `made-up positions found by chance` should stay 0.
- **`edits`** compares everything `Contents` knows of a file before and after an edit: the parts of a structural walk
  (`Parts`), ExifTool's tags, ffprobe's streams and packets, MKVToolNix, and mutagen as a second reader. What an edit
  declares may change, positions of moved data may change, and every other difference breaks a rule named after it
  (`part:`, `tag:`, `stream:`, `mkvtoolnix:`, `mutagen:`). `survives.<field>` is for writing in another format,
  `attribute.<name>` for the file on the disk.

`exiv2` reads the camera files and the pictures made for the check once more after `stripLocation`.
`mutagen-inspect` comes with the Python package mutagen. On Windows, `-Dsmalt.harness.wsl=<distribution>:<JDK home>` runs
the file attribute case inside a Linux system too.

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
- **Say what a rule compared.** `run.expect` compares; `run.checked` states a rule that a comparison before it has settled;
  `run.reached` states only that the case got there. A case with nothing but the last is no pass: it ends as the skip
  `input:not-judged`, and `harness.py` counts a report that says otherwise in the same way.
- **Ask outside tools through `run.judge` or `run.judgeJson`.** A missing tool is a skip, or a failure where
  `smalt.test.requireOracles` names it; a tool that fails or answers nothing is an error.
- **Tolerances and budgets have their reason next to them**: a specification or a property of the format, never what the
  code does today.
- **Add rows to `Samples` and `Stills`** rather than making files for one check, so that every check gains from them.
  A Smalt-made file goes through `Recipe.java`, and needs an outside judge before anything is concluded from it.
- **Count, do not time**: `Meter` (packets decoded, bytes allocated, file I/O), `CountingSource` (bytes read),
  `testkit.io.FixtureServer` (bytes sent over HTTP).

## The second reader

`--check reader` holds what Smalt writes and says to what another tool reads:

| Cases | What is judged | By |
|---|---|---|
| `mux:<container>/<codec>` | every codec a muxer takes, with every field of the track set: packets, fields, content | ffprobe, ffmpeg |
| `audio-writer:<container>/<codec>` | `AudioWriter` over layouts, rates, depths and lengths; what Smalt refuses, ffmpeg must refuse | ffprobe, ffmpeg |
| `video-writer:<container>/<codec>` | `VideoWriter` with colors, a turn, alpha, odd rates | ffprobe, ffmpeg |
| `remux:<container>/from-<input>` | what ffmpeg's copy into the container keeps, the transcoder's keeps | ffprobe |
| `package:<kind>/from-<input>` | the same for HLS and DASH, and the durations of the playlists | ffprobe |
| `timed:<container>/<payload>` | splice points, ID3, KLV, captions, time codes and chapters after a cut, a speed change, a join and packaging | TSDuck, ffprobe |
| `options:<kind>/<pair>`, `reach:<kind>/<option>` | transcoder options in pairs; every option of an encoder | ffmpeg |
| `describe:<container>/<codec>`, `describe:hosted/<file>` | how Smalt describes files of other tools and devices | ffprobe |
| `sound-*`, `image-*` | Java Sound and ImageIO, written and read | ffprobe, ffmpeg, metaflac, ImageMagick, for JPEG XL djxl |

A warning of a tool is a rule too, named by its words: `warning.<first words>`. It is excused where ffmpeg says the same
about a file of its own, or where the file proves it wrong (`Harmless`), and nowhere else. A value that one tool alone
disputes is listed under `measures` as `undecided.<field>`, and does not fail.

What ffprobe cannot read has another judge: MP4Box and mkvmerge for files, mkvinfo for the packets of codecs that no tool
here decodes, TSDuck for tables. Of AV1 in a transport stream ffmpeg hands out the data, whose pictures it decodes once the
start codes are taken out, and GPAC, which refuses Smalt's form, writes its own of the same pictures to compare with. A file that no tool here reads fails (`codec.named`).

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

## Packages in players

`--check players` packages content with `Packager` and plays it in Chrome, headless and with a profile of its own: HLS in
hls.js and Shaka Player, DASH in Shaka Player, single files in the media element. The pictures carry their number and the
sounds their second and language, so the page reads what is seen and heard from pixels and samples.

| Operation | What is judged |
|---|---|
| `play` | presentations on demand: they play to the end, every picture is decoded and at its time, every second sounds as it should, the sound fits the pictures to 10 ms, nothing is missing in the buffer, seeks land on the right picture and tone, the language, the cues and the key frames of trick play are the right ones |
| `live` | the packager fed in real time and joined after 7 s: played to the end without a jump, the delay between making and showing a picture, the date the player gives it, that the oldest picture on offer is there, and that the last DASH manifest is static and lists every segment, so that a viewer who comes after the end can watch from the start |
| `short` | content of one packet and a little more |
| `file` | single files |
| `cues` | the place of WebVTT cues against Chrome's, and that none covers another |
| `advice` | the target duration that a refused package is advised to declare is enough |
| `conformance` | the DASH-IF conformance checker |

Where a rule does not hold, the case is tried again. A clean second try is enough; where it breaks other rules there is
a third, and what two of them break stays broken, or else what the third breaks (the rest is `unsteady`, see Report). It
is then asked of a package of the same content by ffmpeg or GPAC. That package gets as many tries, two at least. Where
the player breaks it there too, the player is at fault: `report.player` names it and nothing fails. A reference excuses
only the same fault: one without subtitles says nothing about cues, a sound that is off by another time there is no
excuse, and neither is one hole where there are two. A page cannot read the pictures of an encrypted presentation, so
those are taken from the screen after each seek.

A player that joins a live presentation late counts its time from the oldest segment left, so a timeline that is off by
whole segments shows in the dates and the delay alone.

The complaints of the checker count unless both other packagers get them as well (`report.shared`). It is wrong about
some rules: it finds no service description in any manifest and counts the samples of GPAC's fragments wrong too, and of
the decoding times ffprobe judges instead. On encrypted packages and on FLAC, from any packager, it ends with an error,
and so does its module for the segments of low latency on any package, so those are not run.

It needs, beside ffmpeg and MP4Box:

- Chrome, in its usual place or named by `SMALT_HARNESS_CHROME`;
- hls.js 1.7.5 in `hlsjs` and Shaka Player 5.4.0 in `shaka`, their releases unpacked in the directory
  `SMALT_HARNESS_PLAYERS`; the check compares their checksums;
- for `conformance`, `SMALT_HARNESS_DASHIF`: the command that runs `tools/harness/players/dashif.sh`, which says how to set
  the checker up. The checker does not run on Windows itself; there the command goes through WSL.

A case without its tool is skipped with the reason `oracle:chrome`, `oracle:hls.js`, `oracle:shaka-player` or
`oracle:dashif`.

## Hosted files

`--check hosted` plays and shows every hosted file of other makers (`tools/testdata/vectors.tsv` and the archive sets of USAC,
AAC and T.83), and holds the whole of it, every sample of every channel and every plane of every picture, to somebody else:

| Cases | What is judged | By |
|---|---|---|
| `sound:usac/`, `sound:aac/`, `sound:minimp3/` | the sequences of ISO/IEC 23003-3, 14496-26, 11172-4 and 13818-4 | the waveform of the set, with the limit of its standard; libxaac or ffmpeg where a set has none |
| `refused:aac/` | the streams of object types that Smalt leaves out | a refusal that names the feature and does not blame the file |
| `sound:file/`, `video:file/` | the sound and the video of every other file | ffmpeg, and the length that the file states |
| `video:h264/`, `video:hevc/` | the streams of ITU-T H.264.1 and H.265.1, put into a container by mkvmerge or MP4Box | the pictures or the checksum in the archive, else the reference decoder of H.264 (`h264-reference-decoder.tsv`), else ffmpeg |
| `video:argon/` | the streams of Argon Design | the checksum of the suite, over the pictures of every layer |
| `video:vp80/`, `video:vp90/`, `video:av1/`, `video:dav1d/` and alike | the streams of libvpx, libaom and dav1d | the checksum that the project publishes, else ffmpeg |
| `video:harmful/` | streams made to harm a decoder | pictures or a `MediaException`, and nothing else |
| `image:` | every picture, PngSuite, the BMP suite, the pictures of libtiff and T.83 | the pictures of the set, libheif, avifdec, djxl, dwebp, djpeg, ffmpeg, ImageMagick |
| `subtitle:` | every subtitle | ffmpeg, which reads what Smalt writes too |
| `inventory:` | every hosted file has a case, or a proof of what else it is | the manifest, the files themselves and the sources of the tests |

Then the same file is entered at other places, opened in every way of `--check ways`, stripped of its place and of its tags, and
copied into every container that takes its codec. Each of these has to give the very samples and pictures that were compared
before, and ffprobe or GPAC the very packets.

Where the reference of a set and ffmpeg disagree the set decides, and `ffmpeg.agrees` in the measures says where ffmpeg differs.
Where a set begins its waveform behind the packets that prime a decoder, without saying so, the place is the one at which it lies
in the sound of another decoder (`reference.placed-by`). Noise that every decoder draws for itself (`al18`, `al19`) is told from
the rest by two outside decoders: where they agree, Smalt has to agree too, and elsewhere it has to be as loud, band by band and
moment by moment. A stream that no tool gives ascending times (`ascends` is false) has no rule on times and seeks.

The streams of H.264 and HEVC have no container, and the detour through one has limits. mkvmerge writes broken parameter sets for
two of them, `PPCV444I3_2008` and `PPH444I3_2008`: neither Smalt nor ffmpeg can read its file, and both read the stream from MP4.
It also drops pictures in front of the first parameter sets that it understands. So a file of mkvmerge that Smalt refuses, or that
holds fewer pictures than one of ffmpeg, is no finding: the stream then goes through MP4Box or ffmpeg.

No excuse counts without a proof. A hosted file without a case has to be a font or a color profile by its bytes, the content or
the description of a file that is tested, a part that a manifest names, or the input of another test that gives its whole name; a
format that Smalt leaves out has to be refused. What none of this proves stands by name in `unproven.txt`, as not tested. Eleven
streams of H.264 were once excused by their ending as a format left out, while Smalt plays them.

`xaacdec` is built by `tools/testdata/libxaac.py` and found on the path. What no tool here can judge ends as `input:no-judge`.

Faults planted into a copy of the product showed what the first rules let through. Keep what came from it:

| Missed or nearly missed | What came from it |
|---|---|
| 12-bit JPEG a little too bright all over: every sample was within the 2 of 255 that two decoders may differ by | `judge.bias`: the mean difference of each channel has to stay near zero, closer the larger the picture is |
| a wrong rounding in the plane prediction of H.264: two streams did not show it, a third (`CAMA1_TOSHIBA_B`) does | run whole sets; a few streams of a set do not stand for it |
| a picture lost at the end of a stream with layers (Argon): the checksum did not fit, and that was only noted | a reference that does not fit is a failure, or the case says by name who judges instead |
| a wrong filter of PNG: the vector kernel ran, and the fault was in the plain one | plant into both, and run the plain kernels too (`-Dsmalt.simd=false`) |
| the turn that a HEIF or AVIF file states: nothing looked at it, as both pictures were compared unturned | `orientation`: the picture, turned as Smalt says, has to lie closest to what libheif shows |

## Training runs

`--check training` judges `smalt-aot`, each case in JVMs of its own. `train` gives a training nothing useful to do in
seven ways and asks that the report says so; the methods that `-XX:+PrintCompilation` lists are the judge. `output` runs
each workload with a changed `Blackhole` that notes what it is given, and asks that every workload hands over a result
other than zero, calls Smalt before each, reads packets and pictures to the end, and that every place that hands one
over is reached. That the result is the right one is for the checks of the codecs. `cache` trains, writes the AOT cache,
starts an application with it and counts the classes that still come from jars.

## What is stable

Other checks build on the package `testkit.harness` in core's tests.

| Stable | May still change |
|---|---|
| `Check.of`, `Check.cases`, `Case`; `CaseRun.expect`, `atMost`, `measure`, `judge`, `judgeJson` | the contents of `Samples` and `Stills`: rows are added, and an id stays once a report has used it |
| `Recipe` and `Corpus.file` | `Meter` and `PacketTable`: methods are added |
| the keys and verdicts of the report, the columns of `differences.tsv` | the text `harness.py` prints |
| the tags `harness` and `harness-<check>`, the `smalt.harness.*` properties | |
