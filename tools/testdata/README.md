# Test data

Smalt's tests read external data that the project hosts itself, and nothing else: no test and no tool downloads
test data from the sources the manifests name, which are kept for provenance and licences only. Missing or
corrupt data fails the test that needs it.

## The hosted data

The data lives in one directory, `SMALT_TESTDATA` (default `~/.smalt/testdata`, `-Dsmalt.testdata` for the
tests), read-only to the tests:

```
vectors/<name>             one file per row of vectors.tsv
archives/<set>.idx         the members of a row of archives.tsv, "path<TAB>size<TAB>crc32" lines
archives/<id>/<member>     those members; <id> is the archive's file name without .zip, a dash and the first 12
                           hex digits of the SHA-256 of its source URL
clips/<name>               one file per row of clips.tsv
```

The manifests describe it:

- `vectors.tsv`: the conformance vectors and sample files (ITU-T and ISO conformance streams, the libvpx, libaom,
  libwebp, Opus, Vorbis and FLAC test vectors, PngSuite, Xiph sequences), one row each: area,
  name, size, SHA-256 and source. Tests read them with `Conformance.vector(name)`, which checks the file against
  its row; `Conformance.vectors(prefix)` lists the names with a prefix.
- `archives.tsv`: sets of members of large ZIP archives (the Argon AV1 coverage streams, the ISO/IEC 14496-26 and
  23003 conformance packages, the DASH-IF livesim-content representations), one row per set: area, name, size, the
  SHA-256 of the set's index, source, a regular expression selecting the members and a licence note. Each member is
  checked against the size and CRC-32 of the index; tests open a set with `Conformance.archive(name)` and read a
  member with `member(path)`.
- `clips.tsv`: raw 4:2:0 clips for the real-time VP8 and VP9 encoder tests, the AVIF encoder quality
  tests and the quality reports, derived with ffmpeg from Xiph sequences (300 frames, the 60 fps sources halved to
  30 fps, and a crop and scale for the 640x480 ones; three frames of `parkrun`; ffmpeg 7.1 on x86-64, whose
  checksums the clips match, while swscale's arm64 kernels scale differently): name, size, SHA-256, source URL and
  SHA-256, start, frames and ffmpeg filter. Tests find them in `Conformance.clips()`.
- `licences.tsv`: the licence or terms of use of every source of `vectors.tsv` and `clips.tsv`, by URL prefix (the
  archive sets carry their own). The project hosts a copy of all this data publicly as its test data; nothing of it
  is committed to the repository. `testdata.py licences`, which the comment lint job of CI runs, fails when a source
  has no note.
- `artifacts.tsv`: the published copy of each area (`containers`, `images`, `mpeg-audio`, `mpeg-video`,
  `open-audio`, `open-video` and `clips`), an OCI artifact on GHCR pinned by digest
  (`ghcr.io/auties00/smalt-testdata@sha256:...`). Each artifact is a set of tar shards of about 1 GB whose paths are
  those of the layout above, so extracting every shard of every area into `SMALT_TESTDATA` gives the whole
  directory.

What the tests derive from the data (oracle outputs, extracted files) goes to a separate writable cache,
`SMALT_CACHE` (default `~/.smalt/cache`, `-Dsmalt.cache` for the tests): `Conformance.cache(sub)` gives the tests
`<cache>/<sub>`, and the oracle scripts of this directory write into the same `<cache>/<sub>` (`testdata.cache_dir`),
so that the tests find their outputs by default. Below, `<cache>` is that directory and `<vectors>` the `vectors`
directory of `SMALT_TESTDATA`; the scripts read the hosted data with `testdata.vector(name)` and
`testdata.member(set, path)`.

## Pulling the data

Pull each artifact of `artifacts.tsv` with [oras](https://oras.land) (logged in to `ghcr.io` with a token that can
read packages) and extract its shards into `SMALT_TESTDATA`:

```
root="${SMALT_TESTDATA:-$HOME/.smalt/testdata}"; mkdir -p "$root"
grep -v '^#' tools/testdata/artifacts.tsv | while IFS=$'\t' read -r area reference; do
  oras pull "$reference" -o "$RUNNER_TEMP/$area"                  # or any scratch directory
  for shard in "$RUNNER_TEMP/$area"/*.tar; do tar -x -C "$root" -f "$shard"; done
done
python tools/testdata/testdata.py verify                          # every file against the manifests
```

Pulling one area (`--area` for `verify`) is enough for the tests that only read that area. CI does the same in
`.github/actions/testdata`, which streams each shard into the directory (`oras blob fetch`) so that the runner's
disk holds the data once; the jobs that pull it need the `packages: read` permission. CI keeps the oracle tools
and the ffmpeg builds in Actions cache entries of the default branch, which
`.github/workflows/warm-caches.yml` fills (when these files change there, and daily) and every other branch
restores; the `pkg/*` snapshot branches never save copies of their own, except of an entry whose inputs they
changed (`.github/scripts/cache-policy.sh`). The test data itself is never cached: every job pulls the pinned
artifacts. The local Maven repository is an entry of the same kind, filled by one job per runner that resolves what
every workflow and profile needs (the `maven` job of `.github/workflows/oracle-tools.yml`, which runs
`.github/scripts/fill-maven-cache.sh`) and only restored by the others (`.github/actions/maven-cache`).

## Changing the data

`testdata.py` checks and publishes the hosted data; it never downloads.

```
python tools/testdata/testdata.py verify [--area A]       # check the data directory against the manifests
python tools/testdata/testdata.py size                    # the size of each area
python tools/testdata/testdata.py licences                # every source has a licence note
python tools/testdata/testdata.py add AREA FILE SOURCE [--name N]
                                                          # copy a local file in and list it in vectors.tsv
python tools/testdata/testdata.py pack [--area A] --out DIR   # write the tar shards of each area's artifact
python tools/testdata/testdata.py push [--area A] --out DIR   # push them with oras and pin them in artifacts.tsv
```

To add a vector, fetch it yourself from its source, `add` it to its area with that source URL (and a
`licences.tsv` note for a new source), read it in the test with `Conformance.vector(name)`, then `pack` and
`push` the area (pushing needs `oras login ghcr.io` with a token that can write packages) and commit the manifests
with the new digest in `artifacts.tsv`. Pack and push only from a data directory that `verify` passes.

## Oracle tools

`oracles.tsv` pins the reference tools the differential tests run as black boxes, per CI platform (`linux-x64`,
`linux-arm64`, `windows-x64`, `macos-arm64`): an archive or package downloaded by URL and SHA-256 where an
official build exists, pinned sources built by `oracles.py` otherwise (libtiff 4.7.1, FLAC 1.5.0, libjxl 0.11.2 on Linux arm64 and macOS, libjpeg-turbo 3.1.3 on Windows, libheif 1.23.7 on Linux, libwebp 1.6.0's dwebp without SIMD on arm64, libopus's
`opus_compare`, mkvalidator on Windows and the small programs of this directory), so that every runner has the same
version of every tool a test runs. The package managers provide the build dependencies, GPAC's MP4Box and
mkvtoolnix on Linux and macOS and TSDuck on macOS, which the container validators of the test kit run where they are
installed, and sox and opus-tools, which no test runs; their versions are recorded, not pinned. mkvalidator is
provisioned on Windows only, where its project builds it: its GCC build of the pinned revision misreads the Seek
elements of every file and crashes; core's `ValidatorsTest` checks the provisioned build against mkvmerge's output.

```
python tools/testdata/oracles.py install            # installs this platform's set into ~/.smalt/oracles
python tools/testdata/oracles.py versions           # prints the version and path of every provisioned tool
python tools/testdata/oracles.py required           # prints the executables the platform provisions
```

`install --github` (CI) also puts the tool directories on `PATH` and sets `SMALT_TEST_REQUIRE_ORACLES` to the
provisioned executables, which makes the test kit's `Oracle` fail instead of skip when one of them is missing;
`versions` fails when a tool is missing or resolves outside its pinned directory. Locally,
`-Dsmalt.test.requireOracles=true` (or a comma-separated list of executables) does the same. The `# Versions:`
comment of `oracles.tsv` explains each choice of version.

### ffmpeg

Every runner has ffmpeg 8.0.3 (8.0 is the first release whose Matroska demuxer maps `V_JPEG2000`, the codec ID
Smalt's muxer writes for JPEG 2000) with the same components: those of ffmpeg itself and the external-library components
of `ffmpeg-oracle/features.tsv` (LAME, opencore-amr and vo-amrwbenc, Speex, Opus, Vorbis, Theora, libvpx with high
bit depth, libwebp, x264, x265 for 8, 10 and 12 bits, libaom, dav1d, rav1e, SVT-AV1, zimg, and libxml2 for the DASH
demuxer), and iconv for `-sub_charenc`, the conversion of subtitle files in legacy code pages
(the C library's on Linux, macOS's libiconv, MSYS2's GNU libiconv on Windows). No prebuilt ffmpeg has all of them (Ubuntu's and BtbN's lack `libvo_amrwbenc` and
`libspeex`, Homebrew's `libvo_amrwbenc`), so `ffmpeg-oracle/build.py` builds ffmpeg and each library, static, from pinned source
releases into `~/.smalt/ffmpeg-8.0.3` (it installs its build tools with apt, Homebrew or MSYS2's pacman, and Rust
through rustup for rav1e; the first build takes most of an hour, and CI caches the prefix under a key of the
script's hash). On Windows it runs under MSYS2 (UCRT64, with MSYS2's Python, Rust and cargo-c). On Linux and macOS
ffmpeg allocates through `ffmpeg-oracle/quarantine.c` (`--malloc-prefix`), which holds back the small blocks ffmpeg
frees for a while: every ffmpeg 7.1 release writes into a 40-byte block it has just freed when it opens its libaom
encoder (FFmpeg ticket #11617, found with AddressSanitizer), which corrupted the heap and crashed libaom encodes on
some macOS and Linux arm64 runners (SIGTRAP from macOS's allocator, SIGSEGV from glibc's). `oracles.py
versions` (through `ffmpeg-oracle/check.py`) fails when ffmpeg lacks a component of `features.tsv` or a smoke run of
one fails (each encoder encodes, each decoder decodes, the DASH demuxer reads back a manifest without a warning,
a Windows-1251 SubRip file converts with `-sub_charenc`),
and core's `SkipTest` fails when a test names an external-library component (`"libx264"`, `assumeEncoder`, `zscale`)
that the file does not list.

A test whose ffmpeg lacks a component skips with the reason id `oracle:ffmpeg-feature` (through the test kit's
`Oracle.missingFeature`), so that a local ffmpeg without, say, the AMR libraries skips the tests that need them.
Where `smalt.test.requireOracles` names ffmpeg, as on CI, it fails instead, and the skip baseline never accepts it.
To get the CI build locally (on Windows from an MSYS2 UCRT64 shell, with MSYS2's own `/usr/bin/python3`, not a
MinGW Python, and a prefix without spaces, which the libraries' configure scripts reject):

```
python tools/testdata/ffmpeg-oracle/build.py --prefix ~/.smalt/ffmpeg-8.0.3   # then put its bin first on PATH
```

## Skip reasons and the skip baseline

Every skip of a test goes through the test kit's `Skip`, with a stable reason id and a free-text detail,
`[family:name] detail`; JUnit's conditions put the same prefix in their `disabledReason`, and core's `SkipTest`
fails on any other way to skip. The families are `oracle` (a tool or a feature of one is missing), `device` (a
capture device), `env` (a property of the machine or JVM), which CI provisions, and the structural `data`,
`simd`, `platform`, `opt-in` and `input`.

`skips.py` reads the surefire reports and counts the skips per CI job (operating system, architecture, SIMD leg
and test set, for example `linux-x64-vector-smoke`), module, test class and reason; `skip-baseline.tsv` holds
the accepted counts.

```
python tools/testdata/skips.py report --job linux-x64-vector-smoke     # counts the reports of the last build
python tools/testdata/skips.py check --job linux-x64-vector-smoke      # fails when a count grew
python tools/testdata/skips.py update --job linux-x64-vector-smoke     # lowers the baseline (never raises)
python tools/testdata/skips.py accept --job linux-x64-vector-smoke     # raises it for skips a change adds
```

A skip is acceptable only when the same test runs and passes on another job. `outcomes` writes the outcome of
every test case of a build, which CI uploads per job (`outcomes-<job>`), and `cover` fails when a test skipped
with a reason of the checked families passed in no other job: CI's `skip-cover` job checks the `simd` and
`platform` skips of a run, and the `device` and `opt-in` ones against the outcomes of the latest full nightly and of
every nightly and capture run of the same commit (`--evidence`, downloaded by `.github/scripts/skip-evidence.sh`); the
nightly's checks its `device`, `opt-in` and `data` skips against its own jobs (the capture
and opt-in jobs) and its `simd` and `platform` ones against the CI run of the same commit, even while some of its jobs
still run, and the latest completed CI run of the branch (of `master` when the branch has none). `impossible-skips.tsv` lists the skips
no hosted runner can run (reason id, job glob, test class glob, reason), which `cover --impossible` accepts and
lists.

```
python tools/testdata/skips.py outcomes --job linux-x64-vector-smoke --out outcomes.tsv
python tools/testdata/skips.py cover outcomes-*.tsv --evidence nightly/outcomes-*.tsv --families simd,platform
```

A push that adds a test only the nightly can run does not wait for the scheduled nightly: dispatch `nightly.yml` on the
pushed commit and, once it has completed, run the `skip-cover` job of the CI run again.

CI runs `check` after every test job and uploads the job's `report` as an artifact (`skips-<job>`). A change that
adds skips on purpose (new opt-in tests, kernels the scalar leg skips) runs `accept`
over that artifact (`--report <file>`) and commits the baseline; `accept` refuses to raise the `oracle`,
`device` and `env` counts, which call for provisioning the tool or device instead (`--environment` overrides,
for a new CI job), and a pull request whose baseline raises them fails (`shrink-only`).

## Capture devices

The capture workflow (`.github/workflows/capture.yml`, run by the nightly) provisions virtual devices on the
hosted runners and names them in `SMALT_CAPTURE_REQUIRE_DEVICES`, so that `Skip.unlessDevice` fails instead of
skipping for a provisioned kind: on Linux an Xvfb screen with a solid red root window (`SMALT_TEST_SCREEN_COLOR`),
a PulseAudio null sink looped to the default source, a v4l2loopback camera fed by ffmpeg, another that nothing feeds
for the virtual camera test (`SMALT_TEST_VIRTUAL_CAMERA`) and, when WirePlumber publishes them, the same cameras as
PipeWire nodes (`PIPEWIRE_RUNTIME_DIR`); on Windows VB-Audio Virtual Cable (`.github/scripts/windows-audio.ps1`) and the runner's
desktop; on macOS BlackHole and the runner's display. `SMALT_TEST_AUDIO_LOOPBACK` names the loopback pair of
`AudioLoopbackLiveTest`, and `SMALT_CAPTURE_LIVE` turns on the macOS live tests.

## PNG oracles

The PNG encoder tests (`PngEncoderFormatsTest`, `PngEncoderChunksTest`, `ApngColorProfileTest`) read Smalt's
output with two independent readers besides ffmpeg, and skip the comparisons whose reader is missing:

- `png-oracle/smalt-pngdump.c`, a small libpng program (libpng 1.6.46 or later, for `cICP`, `mDCV` and `cLLI`)
  that prints the chunks libpng reports with its warnings, or the RGBA expansion of the pixels. Build it with
  `bash tools/testdata/png-oracle/build.sh <directory>` (from an MSYS2 UCRT64 shell on Windows, which provides
  gcc, libpng and zlib) and put the directory on `PATH`; it was checked with libpng 1.6.55.
- `png-oracle/ImageIoPngDump.java`, run by the tests as a source-file program in a separate JVM, so that no
  Smalt module reads `java.desktop`: the JDK's own PNG reader, writing the native metadata tree and the pixels
  as RGBA16.

## BMP oracles

`BmpSuiteTest` (`smalt-image`) decodes Jason Summers's public-domain BMP Suite 2.8 (`bmpsuite-2.8.zip` in
`vectors.tsv`; its generator source is GPL and is never read) and compares every good and questionable file with
the reference image the suite's `html/bmpsuite.html` names. `BmpEncoderTest` reads Smalt's BMP output with three
independent readers besides `BmpDecoder`, and skips the comparisons whose reader is missing:

- `bmp-oracle/ImageIoBmpDump.java`, run by the tests as a source-file program in a separate JVM: the JDK's own BMP
  reader, writing the pixels as RGBA8.
- `bmp-oracle/pillow-bmp-dump.py`, run with `python -P` by the Python of `-Dsmalt.test.python`, of the
  `SMALT_TEST_PYTHON` environment variable (which the CI oracles action sets to the Python of setup-python, since
  the MSYS2 directory it puts on `PATH` on Windows holds a Python without pip), or else the first `python3` or
  `python` on `PATH`: Pillow's reader (checked with Pillow 12.0.0, whose RLE4 reader the test leaves
  out because it misreads BMP Suite's `g/pal4rle.bmp` too).
- ffmpeg.

## AMR reference coders

`AmrDtxReceptionTest` (`smalt-mpeg`) decodes comfort noise streams with damaged, lost and bad-flagged frames, which
ffmpeg's libopencore decoders cannot check (they ignore the quality bit, and opencore's AMR-WB decoder predates the
current concealment and DTX rules of TS 26.173). `AmrReferenceCodingTest` codes full-scale and unusual signals in
every AMR-NB mode, with either voice activity detector and with mode changes on every frame, which saturates the
fixed-point arithmetic the TS 26.074 sequences rarely reach. `python -I tools/testdata/amr-oracle.py <directory>`
downloads the bit-exact ANSI-C simulations of TS 26.073 and TS 26.173 from the 3GPP archive (pinned by SHA-256) and
compiles them, unchanged, with gcc into `<directory>/bin`: the decoders as `smalt-amrnb-ref` (built with `MMS_IO`, so
it reads the storage format) and `smalt-amrwb-ref` (run with `-mime`), and the AMR-NB encoder, with `MMS_IO`, as
`smalt-amrnb-ref-enc` (VAD option 1) and `smalt-amrnb-ref-enc-vad2` (VAD option 2). With that directory on `PATH` the
tests compare every byte and sample with them; without, they check SHA-256 digests the reference coders produced,
pinned in `dtx-reception.tsv` and `reference-coding.tsv` (`-Dsmalt.amr.record=<file>` rewrites them while the
coders are on `PATH`).

## Media Foundation oracle

`mf-oracle/MfAudioDecode.cs` drives the Dolby Digital Plus decoder of Media Foundation through the Source Reader and
writes interleaved 32-bit float samples; build it with `bash tools/testdata/mf-oracle/build.sh <directory>` (it uses
the C# compiler of the .NET Framework that ships with Windows). Its optional arguments ask for a channel count (a
stereo downmix with `2`) and set the decoder's operational mode and dynamic range scale factors through the
decoder's attributes (`CODECAPI_AVDecDDOperationalMode`, `AVDecDDDynamicRangeScaleHigh` and `Low`); mode 3 with both
scales 0 reproduces a stream without dialogue normalization or dynamic range control, and the decoder's default is
RF mode. `Eac3MediaFoundationTest` (`smalt-mpeg`) compares Smalt's E-AC-3 decoder and encoder with it when
`-Dsmalt.test.mfAudioDecode=<directory>/MfAudioDecode.exe` names the driver, and skips otherwise: the transient
pre-noise processing of the Audition streams of ffmpeg ticket 10958 and of forged frames, the pre-noise data and the
enhanced coupling Smalt's encoder writes, the Lo/Ro downmix levels, the line mode dynamic range words and the core
of a 9.1 program. The decoder's output starts 32 samples before Smalt's decode, and it has no decoder for the
reduced sampling rates of 16 to 24 kHz.

## HDR ICC profiles

The high-dynamic-range color tests of `smalt-core` (`HdrColorTest`) read two profiles kept with the tests
(`core/src/test/resources/com/github/auties00/smalt/image/color/hdr/`): `lcms-pq.icc` and `lcms-hlg.icc`, version
4.4 RGB profiles with the BT.2020 primaries, tone curves of 1024 entries and a `cicp` tag, written by Little CMS
2.17 in the 16-byte `cicp` layout it uses. `icc-hdr/smalt-lcmsdump.c` writes them (`smalt-lcmsdump write pq|hlg
<file>`, with the creation date cleared so that the output depends only on the Little CMS version), and
`icc-hdr/profiles.sha256` pins them. The same program is the oracle of the test that has Little CMS read Smalt's
PQ and HLG profiles (`info`: version, color space and `cicp` tag as Little CMS reads them; `gray`: a gray ramp
transformed to Little CMS's sRGB), and of the image transcode test of `it` (`ImageTranscodeMetadataTest`) that
compares Smalt's conversion of Display P3, Adobe RGB and CMYK pixels with Little CMS's (`pixels`: gray, RGB or CMYK
pixels read from standard input, transformed to Little CMS's sRGB with the perceptual intent at 16 or 8 bits). Build it with `bash tools/testdata/icc-hdr/build.sh <lcms2 source directory>
<directory>` against the Little CMS 2.16 or later sources (MIT; checked with the 2.17 release tarball) and put the
directory on `PATH`; without it these tests are skipped.

## Advanced ICC profiles

`AdvancedProfilesTest` (`smalt-core`) checks floating-point `multiProcessElementType` tables (`D2Bn`, `B2Dn`),
device links, abstract and named color profiles and profile chains against Little CMS 2.17. Its profiles and
reference outputs are kept with the test (`core/src/test/resources/com/github/auties00/smalt/image/color/advanced/`)
and written by `icc-advanced/smalt-lcmsadvanced.c`: profiles built through the Little CMS API (segmented curves
of every formula and sampled segments, matrices with offsets, float tables of one to six inputs, Little CMS's own
sRGB and a Display P3, device links made by `cmsTransform2DeviceLink` in versions 2 and 4, a BCHSW abstract
profile, named color lists with L*a*b* and XYZ connection spaces), with the creation date cleared; `cases.tsv`
with the outputs of each chain for the 8-bit and 16-bit input sets the program documents; `pipelines.tsv` with
`cmsPipelineEvalFloat` of every floating-point tag over a float input set; and `named.tsv` with what
`cmsNamedColorInfo` returns. Every computation reads the profiles back from their files. Build and run it with
`bash tools/testdata/icc-advanced/build.sh <lcms2 source directory> <directory>` against the Little CMS 2.17
release tarball (MIT; SHA-256 `6e6f6411db50e85ae8ff7777f01b2da0614aac13b7b9fcbea66dc56a1bc71418`), then copy
`<directory>/data` to the resource directory; `icc-advanced/profiles.sha256` pins every file, and the output is
the same on every run.

## Multi-ink ICC profiles

`MultiInkDifferentialTest` and `MultiInkConversionTest` (`smalt-core`) check multi-ink (`2CLR` to `FCLR`) profiles,
their colorant tables and the conversion of named-ink separations against Little CMS 2.17. The profiles and
reference outputs are kept with the tests (`core/src/test/resources/com/github/auties00/smalt/image/color/inks/`)
and written by `icc-multi-ink/smalt-lcmsinks.c`: output profiles of 2, 3, 5, 6, 7, 8, 12 and 15 inks built through
the Little CMS API from a model of subtractive inks (`lut8Type`, `lut16Type`, `lutAtoBType` with and without a
matrix, an 8-bit CLUT, L*a*b* and XYZ connection spaces, `BToA0` tables inverted numerically from the model,
`clrt` colorant tables, one of them in another ink order than the others), a device link between two ink sets made
by `cmsTransform2DeviceLink` (with `clrt` and `clot`), and Little CMS's sRGB, L*a*b* v4 and XYZ profiles, with the
creation date cleared; `cases.tsv` with the outputs of each chain for the 8-bit, 16-bit (optimized and
unoptimized) and floating-point input sets the program documents; and `colorants.tsv` with the colorant tables as
`cmsNamedColorInfo` returns them. Build and run it with `bash tools/testdata/icc-multi-ink/build.sh <lcms2 source
directory> <directory>` from an MSYS2 UCRT64 shell or any shell with gcc, against the Little CMS 2.17 release
tarball (MIT; SHA-256 `d11af569e42a1baa1650d20ad61d12e41af4fead4aa7964a01f93b08b53ab074`), then copy
`<directory>/data` to the resource directory; `icc-multi-ink/data.sha256` pins every file, which the test checks,
and the output is the same on every run.

## 12-bit JPEG vectors

The 12-bit JPEG tests of `smalt-image` read vectors kept with the tests (`image/src/test/resources`): the
`cjpeg -precision 12` files in `jpeg/cjpeg12/` with the MD5 of `djpeg -dct int -scale 1/N` for each
(`jpeg/djpeg12-md5.csv`), the MD5 of `jpegtran` transforms of some of them, crop extension, `-wipe`, `-drop`,
`-arithmetic` and restart rows included (`jpeg/jpegtran12-md5.csv`), a Motion-JPEG AVI muxed by ffmpeg
(`jpeg/mjpeg12.avi`), and JPEG-compressed 12-bit TIFF files (`tiff/jpeg12/`) with the MD5 of the samples libtiff
decodes from them (`tiff/jpeg12.csv`). `bash
tools/testdata/jpeg12/make-vectors.sh <testorig12.jpg> <checkout>` regenerates them all from libjpeg-turbo's
testorig12.jpg (`ljt-testorig12.jpg` in `vectors.tsv`) and a synthetic pattern, with libjpeg-turbo 3.1.3,
libtiff 4.7.1, ffmpeg 7.1 and Python 3; the output is deterministic and `cjpeg12.sha256` and `jpeg12.sha256`
pin the files. The TIFF files are written by `tiff12.py` from strips and tiles coded by `cjpeg`, because
libtiff 4.7.1 itself writes 12-bit JPEG strips that decode to the wrong samples; libtiff also drops the last
sample of a decoded row with an odd number of samples, so the odd-width file is checked against djpeg strip
by strip instead.

## JPEG encoder mode vectors

`JpegEncoderModesTest` of `smalt-image` checks the encoder's coding modes against MD5 sums kept with the test
(`image/src/test/resources/com/github/auties00/smalt/image/jpeg/encoder/`). `cjpeg-cases.tsv` lists cjpeg runs
(input, switches, MD5) over libjpeg-turbo's test images (`ljt-testorig.ppm`, `ljt-testorig.pgm`,
`ljt-monkey16.ppm`, `ljt-monkey16.pgm`, `ljt-test1.icc` and `ljt-test.scan` in `vectors.tsv`) and the
quantization tables and scan scripts next to it (self-made: `tables2.txt` and `tables3.txt` hold seeded random
values, the `.scan` files hand-written scripts); `python -I tools/testdata/jpegenc/cjpeg-record.py <cjpeg>
<testimages> cjpeg-cases.tsv` records the MD5 column with libjpeg-turbo 3.1.3's cjpeg, and the test checks the
recorded value against a live cjpeg wherever one is installed. Ten of the cases are libjpeg-turbo's own CMake bit
tests, whose MD5 sums the recording reproduces. `turbojpeg-md5.csv` holds the MD5 of the CMYK, YCCK and JFIF
density files of the TurboJPEG API (which cjpeg cannot write) for the synthetic pattern of
`tools/testdata/jpegenc/turbojpeg-record.py`, recorded with `python -I turbojpeg-record.py <libturbojpeg>
turbojpeg-md5.csv` against libjpeg-turbo 3.1.3 (the MSYS2 UCRT64 build on Windows x64).

## Synthetic TrueType font

The subtitle rendering tests of `smalt-core` and `smalt-it` (`TrueTypeFontTest`, `SubtitleRendererTest`,
`VideoOverlayTest`, `SubtitleFontOracleTest`, the burn-in tests) and the seed of `FontFuzzTest` use
`core/src/test/resources/com/github/auties00/smalt/subtitle/smalt-test.ttf`, a font made from scratch with glyphs of
known outlines and areas (the em square, a triangle, a circle of off-curve points only, a ring, composites placed by
offsets, scales and matched points), format 4 and 12 `cmap` subtables and a `name` table. `python
tools/testdata/fonts/make-test-font.py <output.ttf>` regenerates it deterministically; `TrueTypeFontTest` pins its
SHA-256, and `smalt-it` and the fuzz seed hold copies. `python tools/testdata/fonts/make-ass-fonts.py <smalt-test.ttf>
<output.ass>` writes the hosted `smalt-ass-embedded-fonts.ass` of `AssEmbeddedFontsTest`: an ASS script that embeds
the font and two truncations of it in its `[Fonts]` section, encoded as the SSA v4.00+ specification (Appendix B)
describes, plus an entry the encoding cannot produce.

## Lossless Motion-JPEG vectors

`MjpegLosslessTest` of `smalt-image` reads AVI and Matroska files of two frames coded by ffmpeg's lossless JPEG
encoder (`image/src/test/resources/com/github/auties00/smalt/image/jpeg/mjpeg/`: 4:2:0, 4:2:2 and 4:4:4 Y'CbCr
with predictors 1 to 3, and RGB and RGBA through its reversible color transform), with the MD5 of the frames they
were coded from (`jpeg/mjpeg-md5.csv`). `bash tools/testdata/mjpeg/make-vectors.sh <checkout>` regenerates them
with ffmpeg 7.1, used as a black-box encoder, from its `testsrc2` pattern; the output is deterministic and
`jpeg/mjpeg.sha256` pins the files.

## 32-bit ALAC vectors

`AlacIntegerOutputTest` of `smalt-audio` reads the CAF files of Apple's reference ALAC encoder, the only encoder of
32-bit ALAC (`audio/src/test/resources/com/github/auties00/smalt/audio/alac/apple/`: 32-bit stereo and mono, each
ending with a partial frame), with the MD5 of the samples they were coded from (`apple/apple-md5.csv`, interleaved
32-bit little-endian). `python -I tools/testdata/alac-oracle/make-vectors.py <alacconvert> <checkout>` regenerates
them: alacconvert is the converter of github.com/macosforge/alac (Apache License 2.0) at commit c38887c, built from
source with gcc and g++ as the script describes; the script encodes deterministic 32-bit WAV files, checks that
alacconvert, and ffmpeg when it is on PATH, decode the CAF back to the source, and `apple.sha256` pins the files.

## TIFF YCbCr data-unit vectors

`TiffYCbCrTest` of `smalt-image` reads interleaved subsampled YCbCr files (8 and 16 bits; 2x1, 2x2, 4x2 and 4x4
subsampling) whose data units libtiff compressed with LZW or Deflate and its horizontal predictor
(`image/src/test/resources/com/github/auties00/smalt/image/tiff/ycbcr/<name>.tif`), each next to the same
samples uncompressed without a predictor (`<name>.raw.tif`), and checks that both decode alike.
`bash tools/testdata/tiff-ycbcr/make-vectors.sh <checkout>` builds `smalt-ycbcrvectors.c` against libtiff 4.7.1
(libtiff licence, used as a black-box writer; an MSYS2 UCRT64 shell on Windows, or gcc and libtiff on Linux and
macOS) and writes them from a seeded pattern; the output is deterministic and `tiff/ycbcr.sha256` pins it.

## TIFF multi-ink vectors

`TiffInksTest` of `smalt-image` reads two separated TIFF files of named inks (`InkSet` 2): five 8-bit inks with
a version 4 `5CLR` profile, and six 16-bit inks plus an alpha sample in separate planes, with the predictor, and a
version 2 `6CLR` profile (`image/src/test/resources/com/github/auties00/smalt/image/tiff/inks/`), and compares
their sRGB rendering with the conversion Little CMS makes from the same profiles (`.ref.rgb`, `.ref.rgba`).
`bash tools/testdata/tiff-inks/make-vectors.sh <lcms2 source directory> <checkout>` builds
`smalt-inkvectors.c` with Little CMS 2.17 (MIT, compiled from its release tarball) and libtiff 4.7.1, both as
black boxes, writes the profiles, the files and the references from a seeded pattern, and pins them in
`tiff/inks.sha256`; the output is deterministic for those versions.

## TIFF GeoTIFF and COG vectors

`TiffGeoTiffTest` and `TiffPyramidTest` of `smalt-image` read GeoTIFF files of GDAL's autotest data (MIT, hosted as
`tiff-gdal-*.tif` in the images area: projected, geographic, GeoTIFF 1.1, user-defined keys with doubles, every
GeoKey, ground control points, a transformation matrix, overviews, and two COG golden files). The test compares the
georeferencing Smalt reads with `tiff-gdal-geotiff-references.json`, which `python -I
tools/testdata/tiff-geotiff/make-references.py <output.json> <vector.tif>...` writes from the same files with
tifffile 2026.10.15 (BSD-3-Clause, a black-box reader): the key directory version, the model tags and every GeoKey
with its value, exactly.

## Lossless JPEG vectors

`LosslessVariantsTest` of `smalt-image` decodes the lossless streams of the ITU-T T.83 | ISO/IEC 10918-2
compliance data (`itu-t83-data-files.zip` of `vectors.tsv`: O1 and O2 Huffman, P1 and P2 arithmetic, with
subsampled interleaved and one-scan-per-component frames) against the reference samples of the same archive, and
B2 with the tables of B1, a baseline frame of 255 components. The archive is (c) ITU and ISO/IEC 1994 and comes
with a disclaimer and no license, so it is hosted test data and never committed to the repository.
`image/src/test/resources/com/github/auties00/smalt/image/jpeg/lossless/variants/` holds small vectors of the
other variants (arithmetic coding, several scans, five components, a `cjpeg -lossless -scans` file of
libjpeg-turbo 3.1.3), pinned in `variants.sha256`; the test class `LosslessVectorWriter` writes them, from the
test encoder and the test DCT writer and with `cjpeg` on `PATH`, when run with
`-Dsmalt.jpeg.writeLosslessVectors=<directory>` (`-Dtest=LosslessVectorWriter`), and the output is deterministic.

## IJG jpegtran 9f vectors

libjpeg-turbo reads no scan of a component after the fourth, so `JpegTransformComponentsTest` of `smalt-image`
checks the lossless transforms of frames of five to seven components against IJG libjpeg 9f, whose `jpegtran`
transforms them (in progressive output only). `image/src/test/resources/com/github/auties00/smalt/image/jpeg/ijg9f/`
holds the sources (baseline frames written by `tools/testdata/jpeg-ijg9f/sources.py` with the encoder of
`tools/fuzz/make-jpeg-component-seeds.py`, with sampling factors up to 3), the `jpegtran` outputs of the cases in
`cases.tsv`, and `ijg9f.sha256`, which pins every file and which the test checks. `bash
tools/testdata/jpeg-ijg9f/make-vectors.sh <jpeg-9f source directory> <checkout>` builds `jpegtran` with gcc from the
IJG release `jpegsrc.v9f.tar.gz` (IJG license; SHA-256
`04705c110cb2469caa79fb71fba3d7bf834914706e9641a4589485c1f832565b`) and regenerates them; the output is
deterministic.

## JPEG XL feature vectors

`JxlFeaturesTest` and the internal JPEG XL tests of `smalt-image` read small files with a preview frame, spot
color channels (RGB and gray, XYB and not), progressive passes, a gray XYB image with a parametric gray ICC
profile, `jhgm` gain map and `jumb` boxes (plain and in `brob` boxes) and animations with a `jxli` frame index
(`image/src/test/resources/com/github/auties00/smalt/image/jxl/features/`), each next to djxl's decode of it
(16-bit PNG, or float32 NumPy arrays for the previews). `python -I tools/testdata/jxl-features/make-vectors.py
<cjxl/djxl directory> <that directory>` writes them with libjxl 0.11.2's cjxl and djxl (BSD-3-Clause, the
release builds of `oracles.tsv`, black boxes) from ffmpeg 7.1's `mandelbrot` and `testsrc2` sources; since libjxl
cannot write a preview frame or a spot color channel, the script splices the image headers of cjxl's files and
checks each splice against djxl. `features.sha256` pins every file.

## AV1 super-resolution vectors

`Av1SuperresTest` of `smalt-video` decodes short IVF streams coded by libaom's aomenc with super-resolution
(fixed, random and quantizer-threshold denominators, with loop restoration, tiles and film grain, at 8, 10 and 12
bits in 4:2:0, 4:2:2, 4:4:4 and monochrome) and with random frame resizing
(`video/src/test/resources/com/github/auties00/smalt/video/av1/superres/`), which no small conformance vector
covers. `python -I tools/testdata/av1-superres/make-vectors.py <that directory>` codes them with aomenc and
records the SHA-256 of each stream and of aomdec's raw output in `superres.tsv` (aomenc and aomdec 3.15.2, the
MSYS2 UCRT64 package `mingw-w64-ucrt-x86_64-aom` 3.15.2-1, BSD-2-Clause, used as black boxes, on `PATH`); with
aomdec on `PATH` the test also compares with it directly.

## AV1 YCgCo-Re and YCgCo-Ro vectors

`Av1YcgcoRTest` of `smalt-video` decodes short IVF streams in the YCgCo-Re and YCgCo-Ro matrices (lossless 4:4:4 at
10 and 12 bits in both ranges, lossless monochrome, lossy 4:2:0 and 4:2:2) in the default 8-bit mode and requires the
R'G'B' of the synthetic source frames, quantized once to 8 bits
(`video/src/test/resources/com/github/auties00/smalt/video/av1/ycgcor/`). `python -I
tools/testdata/av1-ycgco-r/make-vectors.py <that directory>` computes the frames, applies the integer YCgCo-R
transform of ITU-T H.273, codes them with ffmpeg 7.1's libaom-av1 encoder (libaom, BSD-2-Clause; both black boxes),
sets the color description with ffmpeg's `av1_metadata` bitstream filter, writes a one-frame AVIF copy of each
lossless 4:4:4 stream (ffmpeg's avif muxer, stream copy), which the test decodes with Smalt's AVIF decoder and, for
the full-range 10-bit YCgCo-Re one (the only YCgCo-R PNG output libavif 1.3.0 allows at 8 bits), libavif's avifdec, and
records the SHA-256 of every file in `ycgcor.tsv`.

## AV1 scalability, Annex B and large scale tile references

`Av1LayersTest` of `smalt-video` decodes the libaom scalability vectors (`av1-1-b8-22-svc-*`, from `vectors.tsv`)
at every operating point and with and without every spatial layer, against the size and MD5 of every frame
aomdec writes for the same settings (`video/src/test/resources/com/github/auties00/smalt/video/av1/layers/layers.tsv`,
written by `python -I tools/testdata/av1-layers/make-references.py <aomdec> <vectors> <that directory>`).
`Av1AnnexBTest` decodes short streams libaom's aomenc wrote in the length-delimited format of Annex B
(`.../av1/annexb/`, `python -I tools/testdata/av1-annexb/make-vectors.py <libaom build> <that directory>`, which
records the SHA-256 of each stream and of `aomdec --annexb --rawvideo` in `annexb.tsv`). `Av1LargeScaleTileTest`
decodes light fields coded with libaom's light field examples (`.../av1/lightfield/`,
`python -I tools/testdata/av1-lightfield/make-vectors.py <libaom build> <that directory>`, which checks that
`lightfield_tile_list_decoder` and `lightfield_decoder` agree and records the SHA-256 of the tile list decoder's
output in `lightfield.tsv`). All three use libaom 3.13.1 (BSD-2-Clause, the v3.13.1 tag built with CMake, MSYS2
UCRT64 gcc and nasm, with its examples) as a black box; the streams and references are kept with the tests.

## HEVC decoded picture hash vectors

`HevcPictureHashTest` of `smalt-mpeg` verifies the MD5, CRC and checksum SEI messages of short streams coded by the
HM reference encoder on pictures several coding tree block rows tall
(`mpeg/src/test/resources/com/github/auties00/smalt/video/hevc/hash/`; x265 restarts its chroma CRC at each row,
so its CRC streams can only be one row tall). `python -I tools/testdata/hevc-hash/make-vectors.py <HM source tree>
<that directory>` codes them with HM-18.0 (BSD-3-Clause, built with CMake as a black box), fails unless HM's
decoder verifies every hash, and records the SHA-256 of each stream and of HM's decoded output in `hash.tsv`.

## HEVC recovery point and field vectors

`HevcRandomAccessTest` and `HevcFieldTest` of `smalt-mpeg` decode short streams with MD5 picture hashes
(`mpeg/src/test/resources/com/github/auties00/smalt/video/hevc/random/`): HM-18.0 random access and low delay P
streams whose intra pictures are trailing I pictures carrying recovery point SEI messages (`DecodingRefreshType`
3), HM field coded streams (top and bottom field first, 8 and 10 bits, fields cropped by a conformance window),
x265 field coded streams (ffmpeg 7.1's libx265 4.0, with and without B pictures) and an HM progressive stream with
picture timing messages. `python -I tools/testdata/hevc-random-access/make-vectors.py <HM source tree> <that
directory>` codes them from ffmpeg's `testsrc2` pattern (interlaced with `tinterlace` for the fields), fails
unless HM's decoder verifies every hash and, for the fields, unless ffmpeg's decode woven two by two holds the
same frames as HM's output, and records in `vectors.tsv` the SHA-256 of each stream and of HM's output, the
picture order counts in decoding order and the MD5 of every output frame. HM's encoder output is deterministic;
x265's depends on its version.

## HEVC screen content coding and separate color plane vectors

`HevcSccConformanceTest` of `smalt-mpeg` decodes, next to the JCT-VC screen content coding conformance streams
(`hevc-scc-*.zip` in `vectors.tsv`, hosted, not committed, because their licence is unstated), short streams the HM-SCM reference
encoder coded from ffmpeg's `testsrc` pattern (`mpeg/src/test/resources/com/github/auties00/smalt/video/hevc/scc/`):
all intra and low delay 4:4:4 at 8 bits with palette mode (predictor initializers in the SPS and the PPS), intra
block copy, the adaptive color transform, adaptive motion vector resolution, wavefronts and tiles; random access
4:2:0 at 10 bits; low delay monochrome at 8 bits and 4:2:2 at 10 bits with palettes small enough to need escape
samples; lossless 4:4:4, lossless and lossy coding units mixed, and 8-bit luma with 10-bit chroma.
`python -I tools/testdata/hevc-scc/make-vectors.py <HM bin> <HM cfg> <that directory>` codes them
with HM-16.21+SCM-8.8 (the `HM-SCC-extensions` branch of HM, BSD-3-Clause, built with CMake as a black box), fails
unless HM's decoder verifies every MD5 picture hash, and records the SHA-256 of each stream and of HM's output and
the MD5 of every output frame in `scc.tsv`.

`HevcSeparatePlanesTest` decodes 4:4:4 streams coded with `separate_colour_plane_flag`
(`mpeg/src/test/resources/com/github/auties00/smalt/video/hevc/planes/`), which no encoder writes:
`python -I tools/testdata/hevc-separate-planes/make-vectors.py <HM bin> <HM cfg> <that directory>` codes each plane
of a `testsrc2` clip as a monochrome stream with one HM configuration (low delay B with wavefronts, random access at
10 bits with temporal motion vector prediction, one intra picture), checks that HM's decoder verifies their picture
hashes, and splices the three streams into one: the SPS rewritten to 4:4:4 with separate planes, each slice segment
header given its `colour_plane_id` (the planes one after the other or interleaved, later planes starting with or
without `first_slice_segment_in_pic_flag`), the slice data copied, and an MD5 picture hash SEI message of the three
planes as HM decodes them appended to each access unit. The monochrome streams are kept too, and `vectors.tsv`
there records the SHA-256 of each stream and of the expected output and the MD5 of every frame.

`MpegDecoderBehaviorTest` runs both sets through the I/O behavior harness: its `HevcSamples` packs each stream into
an MP4 file in memory (one `hvc1` sample per access unit, cut after each picture hash SEI message, presentation
times in output order) and the intra separate-plane picture into an HEIC item, and compares the decodes with the
golden dumps under `mpeg/src/test/resources/dumps/hevc/` and `dumps/heif-items/planes/`.

## H.264 Extended profile vectors

`H264ExtendedProfileTest` of `smalt-mpeg` decodes short Extended profile streams with slice data partitions,
SP slices (switching ones included) and SI slices
(`mpeg/src/test/resources/com/github/auties00/smalt/video/h264/extended/`), which the JVT conformance suite lacks
apart from the SP streams SP1_BT_A and sp2_bt_b. Most are coded by the JM 19.1 reference encoder (ISO/IEC and
ITU-T reference software, run as a black box) and their expected frame hashes are the output of the JM decoder,
both built from the jvet/JM sources after `python -I tools/testdata/h264-extended/patch-jm.py <JM source tree>`,
which fixes the MinGW build and the decoder's departures from ITU-T H.264 8.6, 8.3.1.1 and 7.3.5.1 (its docstring
lists them; with them fixed, the decoder reproduces the reference YUV of SP1_BT_A and sp2_bt_b, which the unpatched
one does not). `python -I tools/testdata/h264-extended/make-vectors.py <JM bin directory> <JM cfg directory>
<output directory>` makes the inputs from ffmpeg's `testsrc2` pattern and writes every JM stream, the rows of
`streams.tsv` and `frames.tsv`; the JM encoder's output is deterministic, so the streams' SHA-256 checksums are
reproduced. The JM encoder never writes SI macroblocks, so `python -I
tools/testdata/h264-extended/make-si-streams.py <output directory>` writes two small streams with SI macroblocks bit
by bit and computes their expected frames with its own model of the standard's SI decoding, with which the patched
JM decoder agrees where it applies. `streams.tsv` records how each stream was made and which of them the encoder's
own reconstruction also matches.

## HEVC multi-layer vectors

`HevcMultilayerConformanceTest` of `smalt-mpeg` decodes the JCT-VC SHVC and JCT-3V MV-HEVC conformance streams
(`hevc-shvc-*.zip` and `hevc-mvhevc-*.zip` in `vectors.tsv`, hosted, not committed, because their licence is unstated) and compares
every output layer set with the archive's output picture log, or each layer's whole output with its MD5.
`HevcMultilayerVectorTest` decodes short streams the SHM reference encoder of the scalable and multiview extensions
coded from ffmpeg's `testsrc` pattern (`mpeg/src/test/resources/com/github/auties00/smalt/video/hevc/multilayer/`):
spatial scalability at 2x (low delay) and 1.5x (random access with a CRA picture), quality scalability from an 8-bit
base to a 10-bit enhancement, two MV-HEVC views (which ffmpeg's MV-HEVC decoder must decode to the same pictures),
an alpha auxiliary layer with an alpha channel information SEI message, and a 2x enhancement over an external AVC
base layer coded by x264. `python -I tools/testdata/hevc-multilayer/make-vectors.py <SHM bin> <SHM cfg> <that
directory>` codes them with SHM-12.4 (BSD-3-Clause, compiled with g++ as a black box), fails unless SHM's decoder
verifies every MD5 picture hash of every layer and decodes the encoder's reconstruction, and records the SHA-256 of
each stream and the MD5 of every output frame of each layer in `multilayer.tsv`.

`HeicMultilayerTest` decodes the layered `lhv1` items of Nokia's multilayer001, 004 (an AVC base item referenced
with `exbl`) and 005 (MV-HEVC with a layer selector) conformance files, whose expected pictures
`python -I tools/testdata/hevc-multilayer/make-references.py <TAppDecoder> <directory of the files>` prints: the
item's `lhvC` parameter sets and data turned into an Annex B stream, decoded by SHM with the item's target output
layer set (with ffmpeg's decode of the AVC base item as SHM's external base layer pictures, and ffmpeg's MV-HEVC
decoder cross-checking the views). It also builds `lhv1` items around the first access unit of the SHM streams above.
`HevcAppleAlphaTest` runs on macOS only: avconvert's `PresetHEVCHighestQualityWithAlpha` codes an ffmpeg-made ProRes
4444 clip with alpha, and the test keeps the result in `target/media-fixtures/apple-hevc-alpha.mov`.

## HEVC 3D vectors

`Hevc3dConformanceTest` of `smalt-mpeg` decodes the JCT-3V 3D-HEVC conformance streams (`hevc-3dhevc-*.zip` in
`vectors.tsv`, hosted, not committed, because their licence is unstated) and compares the MD5 of every output picture of every
layer with `mpeg/src/test/resources/com/github/auties00/smalt/video/hevc/threeD/frame-md5.txt`, which `python -I
tools/testdata/hevc-3d/frame-md5.py` writes from the output of the 3D-HEVC reference decoder HTM-16.3 (BSD-3-Clause,
compiled with `HEVC_EXT=2` and run as a black box), and each layer's whole output with the MD5 the archive ships.
`Hevc3dVectorTest` decodes five short streams HTM-16.3's encoder coded from a synthetic scene (two texture views
with their depth views; three with the texture tools, two with the depth tools as well):
`python -I tools/testdata/hevc-3d/make-vectors.py <TAppEncoder> <TAppDecoder> <HTM cfg> <that threeD directory>` codes them, fails unless HTM's decoder verifies every MD5 picture hash of every layer, and
records the SHA-256 of each stream and the MD5 of every output frame of each layer in `threeD/vectors.tsv`.

## H.264 auxiliary alpha vectors

`H264AuxiliaryAlphaTest` of `smalt-mpeg` decodes streams whose access units carry alpha auxiliary coded pictures
(`nal_unit_type` 19, `mpeg/src/test/resources/com/github/auties00/smalt/video/h264/auxiliary/`), next to the
`alphaconformanceG` conformance stream. The JM reference encoder cannot code auxiliary pictures, so `python -I
tools/testdata/h264-aux/make-vectors.py <JM bin directory> <JM cfg directory> <output directory>` assembles each
stream from two JM 19.1 encodes made with the same parameters (its docstring explains how), checks that the JM
decoder reproduces each encoder's reconstruction, and writes the rows of `streams.tsv` and `frames.tsv`: per
frame the MD5 of the primary picture as the JM decoder outputs it and the MD5 of its alpha plane. The inputs are
synthetic and the JM encoder is deterministic, so the streams' SHA-256 checksums are reproduced.

## H.264 multiview and scalable conformance oracles

The multiview (MVC) and scalable (SVC) conformance streams of ITU-T H.264.1 (`h264-MVC-*` in `vectors.tsv`, and the
archive sets `h264-SVC-*` of `archives.tsv`) are checked by `H264MvcConformanceTest` and `H264SvcConformanceTest` of
`smalt-mpeg`. The MVC streams ship without decoded views, so the expected MD5 of each view is the output of JM 19.1
(`ldecod -p DecodeAllLayers=1`) for the two-view streams and of JMVC 8.5 (`H264AVCDecoderLibTestStatic <stream>
<out> <views>`) for the others; the two agree on every view they both decode. Each SVC zip holds the sub-bitstream
of every layer the stream defines and its reference decoding, whose MD5 the test pins; the archive set of each zip
holds only its sub-bitstreams, and the pinned MD5s were taken by streaming each reference decoding out of the
zip with HTTP range requests. Where the reference decoding predates the deblocking rule of the Scalable Baseline
profile for macroblocks with transform coefficients from the reference layer (ITU-T H.264 F.8.7.4.3, the
`profile_idc` 83 condition), which changes a few samples by a few levels, the pinned MD5 is that of the JSVM 9.19.15
decoder, which applies the rule, and the test marks it. The `.txt` description of a few layers lists the wrong frame
size, frame count or temporal level, so the operating points come from the sub-bitstreams themselves (their highest
DQId and `temporal_id`); the full stream of SVCBMST-1 is a copy of its second layer, so the test decodes the
sub-bitstream of the highest layer to select the others; and three layers of SVCHMTS-1 keep their quality layers in
some temporal levels only, which no target layer and temporal level select, so only their own sub-bitstreams are
decoded. Every reference decoder is ITU-T and ISO/IEC reference software, built from source (JM from jvet/JM, JMVC
8.5 and JSVM 9.19.15 from the ITU-T JVT site, with `g++ -DMSYS_WIN32` and the library defines of their projects) and
run as a black box.

## H.264 multiview with depth and 3D-AVC conformance oracles

The frame-compatible stereo (MFC, MFCD), multiview with depth (MVCD) and 3D-AVC streams of ITU-T H.264.1
(02/2016) (archive sets `h264-MFC-2016`, `h264-MFCD-2016`, `h264-MVCD-2016` and `h264-3DAVC-2016` of
`archives.tsv`) are checked by `H264DepthConformanceTest` and `H264Avc3dConformanceTest` of `smalt-mpeg` against
the md5 file of each stream. Where that file is wrong, the pinned MD5 is the output of the 3DV-ATM 14.0 decoder
of ITU-T H.264.2 (02/2016) (`ldecod -d decoder.cfg -p NormalizeDepth=0 -p PostDilation=0 -p InputFile=<stream>`,
built from source with MinGW: the POSIX branch, `O_BINARY` and `-fcommon`), and the tests mark it: MVDIV-1 view 6
and MVPCT-2 view 5 were made without the rule of ITU-T H.264 G.8.4 that makes `colZeroFlag` 0 for an inter-view
reference (3DV-ATM patched to follow it), the md5 file of MVDDR-4 lists depth view 5 in place of depth view 4,
the depth views of MVDCT-4 were hashed after the decoder's optional depth normalization and dilation
(`NormalizeDepth=1`, `PostDilation=1`, non-normative output processing), and the md5 file of MVDCT-10 holds
another decoding of view 4, texture and depth, than 3DV-ATM 14.0 produces. 3DV-ATM reproduces every other md5 of
the 3D-AVC and MVCD suites, MVDDR-1_r2 and MVDDR-2_r2 (3D-AVC NAL units without the 3D-AVC tools) included.
`H264Avc3dSyntaxTest` decodes `mpeg/src/test/resources/com/github/auties00/smalt/video/h264/avc3d/syntax.264`, which
`python -I tools/testdata/h264-3davc/make-stream.py <stream> [<fuzz seed>]` writes from scratch (pinned in the
`streams.tsv` beside it, and the seed of the `h264Layers` fuzz target): two views of 32x16 samples with a texture
and a depth view each, I_PCM base view components and skipped other view components, every slice header prediction
source and a depth parameter set with a non-linear depth representation, so every expected sample follows from
the coded ones. 3DV-ATM stops on CAVLC 3D-AVC streams, so this stream has no reference decoding.
`make-stream.py --high-bit-depth-texture` writes `syntax-high-bit-depth-texture.264`, the same stream with 10-bit
texture views whose P slices set `dmvp_flag`, which the Enhanced Multiview Depth High profile forbids; the test
expects those views dropped as malformed and the base view and depth views decoded as before.
`H264Avc3dEncodedTest` decodes the `atm-*.264` streams beside it, which `tools/testdata/h264-3davc/atm-streams.sh
<3DV-ATM 14.0 tree> <work directory>` codes with the 3DV-ATM 14.0 encoder (built from source with MinGW, its
user data SEI UUID made constant by `atm-encoder-fix.py`, so the bytes are reproducible) from the synthetic
two-view sequences of `atm-inputs.py` (128x96 texture, 64x48 depth, rectangles moving at a disparity that follows
their depth) and the configurations of `atm-configs.py`, pinned in the same `streams.tsv`: depth-range-based
weighted prediction of P depth slices with a depth range per view and of P and B depth slices with a depth
parameter set per access unit, depth-based motion vector prediction in CAVLC slices in depth-first and
texture-first coding, and every texture tool of CABAC slices in texture-first coding. A second encoder build,
patched by `atm-encoder-cavlc.py`, codes the texture tools in CAVLC slices with the syntax of ITU-T H.264
I.7.3.4.1 and I.7.3.6 (`mb_skip_type_flag`, `mb_direct_type_flag`, `mb_alc_flag` and `bvsp_flag_lX` as `u(1)`),
which the unpatched encoder crashes on: it restricts the mode decision to what that syntax carries (one skip type
per P skip run, no adaptive luminance compensation skip, no block-based view synthesis prediction without a coded
reference index) and, with `ATM_VSP_BIAS=n` in the environment, divides the rate-distortion cost of view synthesis
predictions by n, since the synthetic depth does not give the textures' disparities and the encoder would
otherwise almost never choose them. `atm-cavlc-tools-texture-first` (n = 8) and `atm-cavlc-tools` (n = 24,
depth-first) code every CAVLC tool flag, both values of each in the first, and `atm-tools-monochrome` (n = 8)
every CABAC tool on 4:0:0 textures (its luma-only reconstructions hashed with 4:2:0 chroma planes of 128, as the
3DV-ATM decoder writes them). The expected MD5 of each view is that of the encoder's reconstruction, which the
3DV-ATM 14.0 decoder reproduces for the CABAC streams; the decoder stops on the CAVLC ones. `atm-tools-texture-first`,
`atm-drwp-b`, `atm-cavlc-tools-texture-first` and `atm-tools-monochrome` are also seeds of the `h264Layers` fuzz
target.

## H.264 scalable vectors

`H264SvcStreamsTest` of `smalt-mpeg` decodes six small scalable streams coded by the JSVM 9.19.15 reference
encoder (`mpeg/src/test/resources/com/github/auties00/smalt/video/h264/svc/`): coarse-grain quality scalability
over three temporal layers of hierarchical P pictures, medium-grain quality scalability with hierarchical B
pictures, CABAC and key pictures that store reference base pictures, three spatial layers (dyadic CAVLC, then
1.5 times larger with CABAC), and three interlaced streams of macroblock-adaptive frames: quality scalability over
an interlaced base, dyadic spatial scalability between two interlaced layers, and an interlaced layer over a
progressive base. Field pictures are left out: with field pictures in a scalable layer the JSVM encoder writes
access units whose layer representations its own decoder rejects. `python -I tools/testdata/h264-svc/make-vectors.py <JSVM bin directory> <JSVM data
directory> <output directory>` codes them from a synthetic scene drawn at each layer's size, extracts the
sub-bitstream of every layer with JSVM's BitStreamExtractor (built without optimization, which the MinGW build
needs to run) and records in `streams.tsv` the SHA-256 of each stream and, per layer, its DQId, highest
`temporal_id`, frame count and the MD5 of the JSVM decoder's output. The JSVM encoder is deterministic, so the
streams' checksums are reproduced. The streams are also the seeds of the scalable fuzz target.

`H264SvcWrapperTest` runs the field and macroblock-adaptive codings of the AVC conformance streams
(`h264-AVCv1-*` and `h264-FRExt-*` of `vectors.tsv`) through the scalable decoding process: the test wraps each
stream into a scalable stream whose base layer is the AVC stream, with a prefix NAL unit before every base layer
slice, a subset sequence parameter set per sequence parameter set and a skipped quality refinement slice
(`quality_id` 1) over every slice, and decodes its highest layer. With transform coefficient level prediction
(`seq_tcoeff_level_prediction_flag` 1) the refinement reconstructs the base layer's own decoding, so the output
must match the stream's reference decoding, except in streams whose macroblocks change the quantization parameter:
there the refinement rescales the base layer's levels from each macroblock's quantization parameter to that of
its slice, and the expected MD5 is the JSVM decoder's decoding of the wrapped stream. Without level prediction
the refinement predicts its intra macroblocks as Intra_Base macroblocks, and the expected MD5 of the
macroblock-adaptive streams is the JSVM decoder's decoding of the wrapped stream (the JSVM decoder stops with a
failed assertion on the wrapped streams of field pictures, which are therefore checked with level prediction only).

## Opus oracle

`OpusEncoderGoldenTest` and `OpusMultistreamGoldenTest` compare the SHA-256 of the Opus encoder's packets and
final ranges with those of libopus 1.5.2, whose float build without SIMD Smalt's encoder matches packet for
packet. `opus-oracle/` regenerates those hashes: `python -I tools/testdata/opus-oracle/build.py <dir>` (with gcc,
from an MSYS2 UCRT64 shell on Windows) downloads libopus 1.5.2 (pinned by SHA-256) and compiles it with
`msenc.c`, a harness that drives `opus_encoder_create` or `opus_multistream_surround_encoder_create` with the
tests' controls and silence padding; `python -I tools/testdata/opus-oracle/goldens.py
<cache>/opus/opus_testvectors-rfc8251 <dir>/msenc.exe <dir>/io` writes the inputs (`gen.py` builds
them from the RFC 8251 vectors with the tests' integer operations) and prints one golden line per
configuration. Its `check_` lines reproduce goldens of `OpusEncoderGoldenTest`, which validates the build; its
`p` lines, coded with `opus_projection_ambisonics_encoder_create` and decoded with the projection decoder, are
the goldens of `OpusProjectionGoldenTest`.

`build.py` also compiles `msdec.c`, which decodes a bitstream with the libopus multistream or projection
decoder while dropping packets by a fixed rule, concealing them or rebuilding them from the next packet's
in-band FEC: `python -I tools/testdata/opus-oracle/traces.py <cache>/opus/opus_testvectors-rfc8251 <dir>
<dir>/io` prints the goldens of `OpusPacketLossGoldenTest`. `python -I tools/testdata/opus-oracle/downmix.py
<cache>/opus/opus_testvectors-rfc8251 <dir> <dir>/io` downloads libogg 1.3.5 and opusfile 0.12 (pinned by
SHA-256), compiles `ofdown.c`, which muxes libopus packets into Ogg with libogg and decodes them with
opusfile's `op_read_float_stereo`, and prints the goldens of `OpusDownmixTest`.

The neural extensions of libopus 1.5 (deep PLC, DRED, OSCE) have their own build: `build.py` compiles libopus a second
time, with the DRED files of libopus 1.6.1 (the standardized DRED, payload version 12) in place of 1.5.2's, with
`ENABLE_DEEP_PLC`, `ENABLE_DRED` and `ENABLE_OSCE` and the sources of `lpcnet_sources.mk`, its `dnn/` files
without the x86 SIMD macros so that `vec.h` selects the generic C code Smalt ports, and links it with `dnn.c` and
`dnnunit.c`. `dnn.c enc` encodes with a DRED duration (the controls of `msenc.c` plus the DRED frames) and `dnn.c dec`
decodes at a complexity while dropping packets by `msdec.c`'s rule, concealing them, rebuilding the last one from
in-band FEC, or rebuilding them from the DRED of the next packet as `opus_demo` does (`opus_dred_parse`,
`opus_decoder_dred_decode`); `python -I tools/testdata/opus-oracle/dnn_goldens.py
<cache>/opus/opus_testvectors-rfc8251 <dir> <dir>/dnn` prints the goldens of `OpusDnnGoldenTest` (traces below
complexity 5 come from `msdec.c`, the build without the extensions). `dnnunit.c` runs each neural block (the
activations, the LPCNet features, the Burg cepstrum, FARGAN, the deep PLC, the RDOVAE decoder, LACE and NoLACE) on
deterministic inputs and writes `dnnunit <file>`, the self-generated `dnn-units.bin` of `OpusDnnUnitTest`
(`audio/src/test/resources/.../opus/internal/dnn`, pinned by its `.sha256` file there).


## Vorbis oracle

`VorbisEncoderTest` and `VorbisBitrateManagementTest` compare the SHA-256 of the Vorbis encoder's
identification and setup headers and packets with those of libvorbis 1.3.7, which Smalt's encoder matches
packet for packet at a quality and in every bitrate managed mode. `vorbis-oracle/` regenerates those hashes:
`python -I tools/testdata/vorbis-oracle/build.py <dir>` (with gcc, from an MSYS2 UCRT64 shell on Windows)
downloads libvorbis 1.3.7, libogg 1.3.5 and the fdlibm 5.3 sources of netlib (pinned by SHA-256) and compiles
libvorbis with `vbm.c`, a harness that feeds it in 1024-sample chunks through `vorbis_encode_setup_vbr`, the
same followed by `OV_ECTL_RATEMANAGE2_SET`, or `vorbis_encode_setup_managed`. The build drops the `rint` that
libvorbis's `os.h` defines on Windows (it rounds exact halves up, which is the only difference between a Windows
libvorbis and Smalt), and links the libvorbis calls of `sin`, `cos`, `atan`, `exp`, `log` and `pow` to fdlibm,
the library of `StrictMath`. `python -I tools/testdata/vorbis-oracle/goldens.py <dir>/vbm.exe <dir>/io` writes
the inputs with `Signals.java` (the tests' signals, computed with `StrictMath`; it needs a JDK) and prints the
`CsvSource` rows of both tests.

## libxaac

`python -I tools/testdata/libxaac.py <work directory>` (with CMake, Ninja and gcc; on Windows from an MSYS2 UCRT64
shell) downloads libxaac (Apache-2.0) at commit `2fbadd57bca46693b7a077bcf1513131106d960c` (pinned by SHA-256) and
builds its `xaacdec` and `xaacenc` test applications, which the USAC tests use as black boxes: `UsacConformanceTest`
checks two places of a conformance stream's reference against `xaacdec`'s decode (its javadoc gives the command), and
the USAC concealment streams below are `xaacenc` encodes.

`python -I tools/testdata/libxaac.py <work directory> --encoder <directory>` copies `xaacenc`, with the
`impd_drc_config_params.txt` its `-drc:1` reads from its working directory, into the directory.
`FuzzSeedWriter.usac` (`smalt-mpeg`, `-Dsmalt.fuzz.xaacenc=<directory>/xaacenc`) writes the USAC fuzz seeds of the AAC
target with it, and fails when the DRC seed's configuration is missing or the encoder's metadata does not describe
its whole stream. The nightly opt-in job builds the encoder this way, caches it under `~/.smalt/xaacenc` (keyed by
the script), and runs the seed writer with it.

## USAC time-warped filterbank oracle

No ISO/IEC 23003-3 conformance stream uses the time-warped MDCT (`tw_mdct`), so `TimeWarpedSynthesisTest`
(`smalt-mpeg`) compares Smalt's time-warped filterbank with the reference software's, bit for bit, over
pseudo-random window sequences, window shapes, warp ratios and transform outputs that the test rebuilds from a
xorshift32 generator; `tw-lpd-<length>.f32` add the transitions to and from synthetic linear prediction domain
frames (`usac_past_tw`, the time-warped branch of `usac_td2buffer`, the placement `decoder_LPD_end` makes and the
`FrameWasTd` and `ApplyFac` branches of `fd2buffer`), with every frequency domain to linear prediction domain
transition and back. The reference outputs are committed (`mpeg/src/test/resources/.../usac/tw-1024.f32`,
`tw-768.f32`, `tw-lpd-1024.f32` and `tw-lpd-768.f32`, pinned by `tw.sha256` next to them); `python -I
tools/testdata/usac-tw-oracle.py <work directory> <output directory>` (with gcc; on Windows from an MSYS2 UCRT64
shell) rewrites them: it downloads the reference software (pinned by SHA-256), builds its `usac_tw_tools.c`,
`usac_calcWindow.c` and `vector_ops.c` against the stand-in headers of `usac-tw-oracle/shim` with the frontend
`usac-tw-oracle/twref.c` (which holds the copied reference functions, documents the generator and the two
statements it changes from the reference: the clearing under a frame that starts with TCX and the end of a long
FAC signal, which the reference's time-warped branch leaves out where its plain branch does not) and runs it. The
committed files were written with mingw-w64 gcc 15.2 on Windows x64. `TimeWarpedLpdTransitionTest` also checks the
whole core decoder on streams it writes itself (`UsacTestStream`, with an arithmetic coder mirroring the
decoder's): without warp data, the time-warped decode of a stream with every transition equals its plain decode
half a frame later.

## USAC concealment streams

`UsacConcealmentTest` (`smalt-mpeg`) loses and damages access units of eight USAC streams of the libxaac encoder
(`mpeg/src/test/resources/com/github/auties00/smalt/audio/aac/usac/<name>.raw` with `<name>.meta`, the input format
of libxaac's test applications): the frequency domain coder in mono, in stereo with complex prediction and with
768-sample frames and eSBR at 8:3, the linear prediction domain coder at 16 kHz, the switched coder with eSBR and
with predictive vector coding, MPEG Surround 2-1-2, and MPEG-D DRC. `python -I
tools/testdata/usac-concealment/make-vectors.py <xaacenc> <checkout> --drc-params
<libxaac>/test/encoder/impd_drc_config_params.txt` encodes them from a deterministic synthetic signal with an audio
pre-roll every second (`-rap:1000`), so that each holds independent access units after the first, and pins them in
`usac/usac.sha256`; xaacenc is libxaac's encoder test application at commit 2fbadd57 (Apache-2.0), built by
`libxaac.py` above, and the committed files were written by a mingw-w64 gcc 15.2 build on Windows x64. libxaac's
own decoder is not used as an oracle: with `-err_conceal:1` its output lags by two frames, a single lost frame is
left out and two lost in a row bring about 45 frames of full-scale noise.

## Conformance suites read from archive sets

- Argon AV1 coverage streams (AOMedia, version 2.1.1, licence unstated: used for testing only): 25 archive sets
  `argon-av1-<group>` (area `open-video`) for `Av1ArgonTest` (`smalt-video`, JUnit tag
  `argon`, excluded unless `-Dsmalt.test.excludedGroups=none -Dgroups=argon`; `-Dsmalt.test.argon=<groups>` picks
  groups). Each stream must decode to its `md5_ref` (aomdec's raw output), to `md5_no_film_grain` without film
  grain, and to the reference of every operating point its sequence header declares; the error groups must decode
  or fail with a `MediaException`; the streams of the six large scale tile groups are decoded as their reference
  command, libaom's `lightfield_tile_list_decoder`, does, and their tiles must have the reference MD5. The
  nightly runs the groups in eight shards with a 12 GB heap.
- DASH-IF livesim-content (Apache-2.0): 16 sets `dash-livesim-<presentation>-<representation>`, initialization
  segment and the first eight media segments, with the `_data.json.gz` segment lists in `vectors.tsv`, for
  `DashTestVectorsTest` (`smalt-core`).

## MPEG file format conformance

`FileFormatConformanceTest` (`smalt-core`) demuxes the 170 files of MPEGGroup/FileFormatConformance (commit
`767a5bcb`) and compares every track with the GPAC box dump the repository publishes with each file
(`mpegff-<file>_gpac.json`: sample sizes, decoding durations, composition offsets, sync samples) and with
ffprobe; the files ffmpeg reads otherwise than the dump are listed with the deviation, those it cannot read are
compared with the dump only, and the files with compressed boxes (`!mov`, `!mof`, `!six`, `!ssx`) are compared
with ffprobe's reading of a copy whose compressed boxes are decompressed. The dumps are hosted with the files, so
that every pull request compares the files with both parsers.

## Encryption fixtures

The Common Encryption and SAMPLE-AES tests compare Smalt's output with Shaka Packager (BSD 3-Clause, the v3.9.3
release binary) run as a black box, through committed golden files made by the scripts of `cenc/`:

- `make-seeds.sh` writes the encrypted seeds of the demuxer fuzz targets (ffmpeg's and Shaka Packager's cenc,
  cbc1, cens, cbcs and WebM encryption of small synthetic clips);
- `make-sample-aes-golden.sh` encrypts a lossless sliced H.264 clip (emulation prevention bytes, short slices, a
  last block of exactly 16 bytes) with AAC, AC-3 and E-AC-3 tracks to SAMPLE-AES transport streams and lists every
  slice and audio frame with `sample-aes-units.py`; the input and the listing are in
  `core/src/test/resources/.../container/ts/sample-aes` (`SampleAesEncryptionTest` pins the input's SHA-256, since
  ffmpeg's encoders are not reproducible across versions);
- `make-video-golden.sh` remuxes VP9 and AV1 conformance vectors of `vectors.tsv` to MP4, encrypts them clear, with
  cenc and with cbcs, and lists every sample, initialization vector and subsample map with `cenc-samples.py` into
  `core/src/test/resources/.../container/mp4/cenc-video` (`CencVideoGoldenTest`);
- `make-fuzz-packets.py` writes the seeds of `EncryptionFuzzTest.encryptedMux` from small H.264, HEVC, VP9, AV1 and
  MPEG-4 Part 2 clips.

`HlsSampleAesStreamTest` compares the decryption of a presentation made by another packager with ffmpeg's: the first
four segments of the lowest H.264 variant of Unified Streaming's public SAMPLE-AES demo, third-party content that is
hosted, never committed (the vectors `usp-tears-of-steel-sample-aes-{variant.m3u8,aes.key,s1.ts,...,s4.ts}`).
`python -I tools/testdata/sample-aes-stream.py [<directory>]` copies its key and segments (pinned by SHA-256) into the
directory (default `<cache>/sample-aes-stream`) and writes `local.m3u8` and ffmpeg's `ffmpeg-clear.ts`; `-Dsmalt.test.sampleAesStream=<directory>` enables
the test, which the nightly opt-in job runs.

## HEVC reference software

`oracles.py install` builds `TAppDecoder`, the decoder of the HEVC reference software HM 18.0 (BSD 3-Clause, the
JVET GitLab archive of the `HM-18.0` tag, pinned by SHA-256), as `smalt-hmdec` on every platform with CMake, without
HM's warnings-as-errors (newer compilers than HM's own CI warn where it does not) and, off x86, without its
`-msse4.1` flag; neither touches the decoder's integer arithmetic. `HevcEncoderRangeExtensionTest` decodes the HEVC
encoder's Main 4:2:2 10, Main 4:4:4 and Main 4:4:4 10 streams and its lossless streams with it (`-d 0` writes the
native bit depth), requires every MD5 decoded picture hash SEI message to verify and its output to equal Smalt's
decode and, for lossless streams, the source.

## giflib encoder oracle

`gif-oracle/smalt-gifenc.c` writes a one-image GIF from raw indices with giflib 5.2.2's encoder (MIT, compiled into
the program by `oracles.py install`), the oracle of `GifLzwEncoderTest`'s live comparison.

## ALAC encoder oracle

`alac-oracle/smalt-alacenc.cpp` encodes raw interleaved samples with the encoder of Apple's ALAC library
(github.com/macosforge/alac at its last commit, c38887c; Apache-2.0, compiled into the program with g++ by
`oracles.py install`, with `TARGET_RT_LITTLE_ENDIAN` defined, since its byte-order helpers recognize only x86) and
writes the magic cookie and the packets, the oracle of `AlacEncoderOracleTest`'s byte-for-byte comparison.

## AAC height extension oracle

`aac-height-oracle.py` builds AAC configurations with a program config element height extension and silent frames by
hand and reports what a libfdk-aac decoder binary does with them, through its C entry points and never its source or
headers (the library is not permissive; the script records the package and its SHA-256). The hex configurations of
`AacHeightExtensionTest` are its output. `--seed` writes the `valid-lc-pce-height.bin` seed of `MpegFuzzTest.aac`.
ffmpeg 7.1 ignores the extension.

The ISO/IEC 14496-26 streams that carry the extension are `al22_chCfg0PCE_*` and `al_sbr_gen_*_7.1TopPCE`, whose
`AudioSpecificConfig` ends in the same `ac 04 2f` comment as a fixture of `AacHeightExtensionTest`; `al22_chCfg14_*`
and `al_sbr_gen_*_7.1Top` signal the same channels through configuration 14. The archive sets
`mpeg4audio-aac-height-*` hold them with their reference waveforms, for `AacHeightConformanceTest`.

## Adding a vector

1. Fetch the file from its source yourself and add it to its area: `python tools/testdata/testdata.py add AREA FILE
   SOURCE [--name N]` (with a `licences.tsv` note when the source is new), choosing a name unique across suites.
2. Read it in the test with `Conformance.vector(name)`.
3. `pack` and `push` the area and commit `vectors.tsv`, `licences.tsv` and the new digest in `artifacts.tsv`
   (see [Changing the data](#changing-the-data)).

## Generated vectors

Files built from tools (never from upstream test data), listed with `testdata.py add`. Each entry gives the
tool, its version and the exact command.

### Matroska codec identifiers, Kate and TagBinary (containers)

`smalt-mkvcodec-*.mkv` hold the codec identifiers of the Matroska registry that FFmpeg 8.0.1 writes (`A_MLP`,
`A_TTA1`, `A_REAL/14_4`) or MKVToolNix 102.0 writes from FFmpeg's RealMedia and its own USF input (`V_REAL/RV10`,
`V_REAL/RV20` with `A_REAL/LPCJ`, `S_TEXT/USF`), and `smalt-mkvcodec-tagbinary.mkv` carries global and track
`TagBinary` values that mkvmerge wrote from `tags.xml` and `track-tags.xml`. `smalt-kate-*.ogg` are Kate streams
libkate 0.4.1's `kateenc` encoded from `sample.srt` (overlapping events) and from libkate's example `granule.kate`
(granule rate 25, granule shift 30), and `smalt-kate-*.mkv` their `S_KATE` remuxes by mkvmerge.
`matroska-codecs/make-vectors.sh` holds the commands; its inputs are in the same directory.

### pygif references the curation deduplicated (images)

`gif-pygif-animation.0.rgba`, `gif-pygif-max-width.rgba`, `gif-pygif-missing-pixels.rgba` and `gif-pygif-empty.xmp`
are files the pygif suite's `.conf` files name (`GifConformanceTest`) whose bytes the curation hosted only under
another name (`animation-fill.0.rgba`, `max-height.rgba`, `animation-erase.0.rgba`, `empty.icc`). The three `.rgba`
files are rebuilt with the suite's own generator, `make-test-suite` of pygif at commit
`741b282047e0dde112e5ac2df0c7f8f923cb5df6` (`https://github.com/robert-ancell/pygif`), run with CPython 3.12 and
pypng 0.20220715.0 in an empty directory whose only inputs are the hosted `gif-pygif-test.xmp` and
`gif-pygif-sRGB.icc`:

```
mkdir -p work/test-suite && cd work
cp <pygif>/make-test-suite . && cp -r <pygif>/src/gif gif && touch test-suite/TESTS
cp <vectors>/gif-pygif-test.xmp test-suite/test.xmp && cp <vectors>/gif-pygif-sRGB.icc test-suite/sRGB.icc
PYTHONPATH=. python make-test-suite
```

Every `.gif` and `.rgba` it writes equals the hosted file of the same name byte for byte (and each `.conf` too, but
for CRLF line ends on Windows), which checks the run. `empty.xmp` is not written by the generator: it is the XMP
payload `make-test-suite` embeds in `xmp-data-empty.gif` (`write_xmp_data_extension('')`), a 0-byte file.

### Sintel Blu-ray cut (mpeg-video)

`bluray-sintel-cut-index.bdmv`, `bluray-sintel-cut-MovieObject.bdmv`, `bluray-sintel-cut-00000.mpls`,
`bluray-sintel-cut-00000.clpi` and `bluray-sintel-cut-00000.m2ts` are the cut of the hosted Sintel Blu-ray disc image
(`h264-blender-Sintel-Bluray.iso`, UDF 2.50) its curation row planned: the BDMV navigation files of the main title
and the first 30 MiB (5120 aligned units of 6144 bytes) of the main clip, extracted with 7-Zip 24.03 (x64):

```
7z e -y h264-blender-Sintel-Bluray.iso BDMV/index.bdmv BDMV/MovieObject.bdmv BDMV/PLAYLIST/00000.mpls BDMV/CLIPINF/00000.clpi
7z e -so h264-blender-Sintel-Bluray.iso BDMV/STREAM/00000.m2ts | head -c 31457280 > 00000-30MB.m2ts
```

The cut clip holds the BD H.264 High@4.1 1920x1080 video, the AC-3 audio and the PGS subtitle streams in 192-byte
BDAV transport packets.

### MPEG-2.5 12 kHz stereo stream (mpeg-audio)

`mpeg25-12000-stereo.mp3` is MPEG-2.5 Layer III at 12 kHz, joint stereo, 24 kbit/s CBR (no real 12 kHz or stereo
MPEG-2.5 file was found), two sines of 440 and 660 Hz for 4 s, coded by LAME 3.100 through ffmpeg 7.1 (gyan.dev
essentials build); `-bitexact` keeps the encoder version out of the ID3v2 tag, so the command reproduces the bytes:

```
ffmpeg -f lavfi -i "sine=f=440:sample_rate=12000:d=4" -f lavfi -i "sine=f=660:sample_rate=12000:d=4" \
  -filter_complex amerge=inputs=2 -c:a libmp3lame -b:a 24k -bitexact mpeg25-12000-stereo.mp3
```

`Mp3ConformanceTest` compares its decode with ffmpeg's `mp3float`.

### Scale cases generated at run time (core)

The `gen-*` scale cases of `out/missing.tsv` are not hosted: `ScaleContainersTest` (core) builds them on every run,
from no input but a frame ffmpeg encodes, and deletes what it saves. Files past 4 GiB are mostly zero payload, held as
their nonzero 64 KiB pages (`SparseMedia`) and saved as sparse files under `Conformance.cache("scale")` (the
`StandardOpenOption.SPARSE` holes take no disk space) for ffprobe:

- `gen-mp4-co64-over4gib.mov`, `gen-rf64-over4gib.wav`, `gen-matroska-over4gib.mkv`: Smalt's `Mp4Muxer`
  (QuickTime brand), `WavMuxer` (RF64 automatic) and `MatroskaMuxer` writing 760 one-second
  packets of 7.1 192 kHz `PCM_S32LE` (6 144 000 bytes each, 4.67 GB), each marked with its index at its start and
  end; the QuickTime file is then retagged by `TagEditor` into a second sparse file.
- `gen-caf-over4gib.caf`: `CafMuxer` writing 4 400 ALAC packets of 1 MiB plus 0 to 6 bytes (a 24-byte
  `ALACSpecificConfig`, 4096 frames, 16 bits, 2 channels, 44.1 kHz), so that the `pakt` table counts 4 400 packets.
- `gen-ts-over4gib.ts`: every transport packet has a header, so this one is a full file in `Conformance.cache("scale")`,
  kept between runs: `TsMuxer` writing a 1080p H.264 IDR frame encoded by ffmpeg 7.1 (`ffmpeg -f lavfi -i
  testsrc2=size=1920x1080:rate=25,noise=alls=60:allf=t -frames:v 1 -c:v libx264 -qp 0 -pix_fmt yuv420p
  h264-idr-1080p.mp4`) once every 3600 ticks until past 4 GiB plus 200 frames.
- `gen-mp4-over1m-frames.mp4`, `gen-matroska-over1m-frames.mkv`: the muxers writing 1 100 000 AAC frames of 4 bytes
  (an AAC-LC stereo 48 kHz `AudioSpecificConfig`, the frame index in the payload).
- `gen-matroska-64-tracks.mkv`, `gen-mp4-64-tracks.mp4`: 64 AAC tracks of 20 three-byte frames each.
- `gen-ts-16-programs.ts`: ffmpeg 7.1, one 1 s MP2 sine per program: `ffmpeg -f lavfi -i
  sine=frequency=F:sample_rate=48000:duration=1` for F = 200, 250, ... 950, `-map N:a` for each, `-c:a mp2`, `-program
  program_num=N+1:st=N` for each, `-f mpegts`.

### C2PA vectors (images)

`c2pa-c2patool-input.*`, `c2pa-c2patool-signed.*` and `c2pa-c2patool-signed-large.*` (JPEG, PNG, WebP, GIF, TIFF,
HEIC, AVIF and JPEG XL), with the `.json` reports of the signed files, are written by
`python -I tools/testdata/c2pa/make-vectors.py <c2patool> <ffmpeg> <cjxl> <heif-enc> <out>` with c2patool 0.27.23
(the C2PA reference implementation's command line tool, release `c2patool-v0.27.23` of c2pa-rs), ffmpeg 8.0.1
(MSYS2 UCRT64), cjxl 0.11.2 and heif-enc 1.21.2 (MSYS2 UCRT64): the script's docstring gives the manifest and the
commands. `c2pa-rs-CA.jpg` and `c2pa-rs-CACA.jpg` are c2pa-rs test fixtures at commit
`adf4d6f21be3e0b89679b1a496aea7924bbe5ba4`; their `.json` reports are `c2patool c2pa-rs-CA.jpg -d` and
`c2patool c2pa-rs-CACA.jpg -d` with the same c2patool.
