# Fuzzing

Smalt fuzzes every decoder, demuxer, parser and metadata reader with
[Jazzer](https://github.com/CodeIntelligenceTesting/jazzer) (Apache-2.0), the coverage-guided fuzzer for the JVM
built on LLVM's libFuzzer. A fuzz target is a JUnit `@FuzzTest` method taking a `byte[]`; Jazzer instruments the
`com.github.auties00.smalt` classes and mutates inputs toward new coverage.

## The contract

A target hands its input to one Smalt entry point through `FuzzRun.step` (testkit `testkit.fuzz`, in core's test
jar). Only two checked exceptions may escape a decoder, demuxer or parser: a `MediaException`, for content that is
malformed, unsupported or over a limit (a `CaptureException` for the protocol parsers of `capture`), and an
`IOException`, which over a target's in-memory input is the `EOFException` of a read that runs past its end. Both
reject the input and the run goes on. Anything else escaping the target is a finding: an unchecked exception, an
`AssertionError` from a check of the output ([below](#what-the-targets-check)), `OutOfMemoryError` or `StackOverflowError`. No target is interrupted, so an
`InterruptedException` escaping one is a finding too.

Nothing in Smalt catches a runtime exception or an `Error` to report it as a media failure: explicit validation
of what the input declares is the only source of `MediaException.Malformed`, so an `IllegalArgumentException`, an
`IllegalStateException` or an exception the virtual machine raises escapes the target as itself and is a finding.
A deliberate implicit bounds check is a narrow local catch at the statement that raises it; so that such a catch
does not hide a bug elsewhere, `Fuzz.check` also turns a rejection back into a finding when the `MediaException`'s
cause chain holds an `Error`, an `IndexOutOfBoundsException`, a `NegativeArraySizeException`, a
`NullPointerException`, a `ClassCastException`, an `ArrayStoreException`, a buffer underflow or overflow, a
`NoSuchElementException`, a `ConcurrentModificationException`, an `UnsupportedOperationException` or a division by
zero.
An unchecked exception that Smalt documents for an input of that kind, such as the transcode of a file without audio
into a WAV file, is accepted only through `FuzzRun.accept` and a row of core's test resource
`fuzz-differences.tsv`, which gives the reason and whether the owner approved it; every run of `fuzz.py` names the rows
not approved yet.

Targets decode under `Fuzz.LIMITS` (8192 pixels per side, 1 megapixel, 32 frames, 16 channels, 64 MiB per
allocation), those of containers with 16384 frames instead of 32 (`Fuzz.FILE_LIMITS`), and cap the packets, frames
and pages they read, so every input finishes in bounded memory and time; an input slower than the per-input timeout
(25 seconds) is a finding too.

While fuzzing, a target that would decode one input several ways (an image at full and reduced size, as an
animation and as pages) runs one of those ways, chosen by a hash of the input
(`FuzzRun.sampled`); the replay tests run all of them.

## What the targets check

The shared drivers check what every input that Smalt accepts must hold, valid or not:

- every sample of an audio buffer is finite, in every audio target and in the output of a transcode;
- the samples of a picture of 9 to 15 bits are in the range of its depth;
- a demuxer that reads a file to its end gives the same packets after a seek, from the packet it restarts at on, in the
  order of the file, and the whole sequence after a seek before the first packet. Where its key frames are in order, a
  track restarts at the last one at or before the time;
- the same file read once as a stream of unknown length gives the same packets, unless the demuxer refuses to open the
  stream as `Unsupported`. Files above 64 KiB are also read with a memory budget of 64 KiB, with and without a spill file, and
  transport streams above it with a probe of 64 KiB, so that the code for files past the default thresholds (16 MiB and
  8 MiB) runs;
- a remuxed file holds the packets of its input, with their bytes and key frames;
- a tag written is read back.

A failure of one of these is a finding, never a rejected input.

## Input sizes and seeds

`targets.tsv` gives the largest input of every target, with the reason: the size of a realistic input of its format.
Without it libFuzzer stops at 4096 bytes or the largest seed. A new target needs a row.

The seeds are the committed ones, a few kilobytes each, and up to 48 hosted vectors per target that fit its limit,
spread evenly over their sizes. Targets without a list of vectors in `fuzz.py` (`SEED_EXTENSIONS`, `SEED_CODECS`), such as those of captions, encrypted
packets, presentations and capture messages, start from the committed seeds alone; `fuzz.py seeds` prints the count. `fuzz.py seeds` takes the vectors from `SMALT_TESTDATA` (or `~/.smalt/testdata`) and warns when
there are none.

## Where things are

| What | Where |
|---|---|
| Targets | `<module>/src/test/java/.../fuzz/*FuzzTest.java`, in core, image, audio, video, mpeg, capture and desktop |
| Shared drivers | `core/src/test/java/.../testkit/fuzz`: `Fuzz`, `FuzzRun`, `FuzzMedia` (image, video, audio, demuxer and tag drivers), `FuzzPackets` (the input format of the packet decoder targets) |
| Seeds | `<module>/src/test/resources/<package>/<Class>Inputs/<method>/`, where Jazzer looks for them |
| Input limits | `tools/fuzz/targets.tsv` |
| Accepted exceptions and differences | `core/src/test/resources/fuzz-differences.tsv` |
| Saved findings | `<module>/src/test/resources/fuzz-regressions/<Class>/<method>/` |
| Replay tests | `<module>/src/test/java/.../fuzz/FuzzRegressionTest.java` |
| Seed writers | `<module>/src/test/java/.../fuzz/FuzzSeedWriter.java` |
| Runner | `tools/fuzz/fuzz.py` |
| ClusterFuzzLite | `.clusterfuzzlite/`, `.github/workflows/cflite_pr.yml` and `cflite_batch.yml` |

Every build runs each module's `FuzzRegressionTest`, which replays every seed and every saved finding through its
target as a plain test, without Jazzer's agent, under a 60-second deadline. A seed named `valid-*` must be
accepted by every step of its target and produce output, and every target must have one, so a target that
silently rejects everything fails the build.

Packet decoder targets read the `FuzzPackets` format: a header (an options byte, the stream fields, the codec
configuration) followed by packets, the parts separated by the marker `FUZZ-TAG`, so that a mutation of one
packet leaves the others intact. The transparent video targets (`vp8Alpha`, `vp9Alpha`) also split each packet into
its color frame and its alpha frame at the marker `FUZZ-ALP`. `fuzz.py` hands libFuzzer a dictionary holding both
markers for these targets.

## Running the fuzzers

`fuzz.py` needs Java 26 (`JAVA_HOME`), Maven and Python 3. It compiles the fuzzed modules and runs Jazzer's
standalone driver on each module's test class path, which holds the module's own classes and every Smalt module it
depends on, built from this tree.

```
python tools/fuzz/fuzz.py list                          # the targets, as module:Class.method
python tools/fuzz/fuzz.py run core:DemuxerFuzzTest.mp4 --time 600
python tools/fuzz/fuzz.py budget --time 60 --select image,core:DemuxerFuzzTest.mp4
python tools/fuzz/fuzz.py budget --time 60 --select shard=0/4
```

`run` and `budget` build first (`--no-build` skips it) and gather extra seeds (`--no-seeds` skips it): the
committed seeds, the saved findings, and the matching vectors of the hosted test data (`SMALT_TESTDATA`, pulled as
`tools/testdata/README.md` describes), with the packets of every container track
converted to `FuzzPackets` seeds of at most 32 packets. Each target keeps its corpus, its log and its findings
under `target/fuzz/smalt_<module>_<Class>_<method>/`; `budget` prints one line per target and exits with 1 when
one found something, tried no new input, or did not finish. libFuzzer's `slow-unit-*` files record inputs slower than 10
seconds and are reported but are not findings.

`--time` counts from the end of the replay of the corpus, which `budget` reports apart (`replay=12s/883`): a slow decoder
with a large corpus still gets its whole time for new inputs. `--keep-going N` goes on after a finding until N with
different stack traces are found; a timeout always ends the run of its target. `--report FILE` writes
the start-up, the replay, the new inputs and the size of the corpus of each target as a table.

A target can also be fuzzed through JUnit, which Jazzer's JUnit integration does when `JAZZER_FUZZ` is set; turn
the hooks on (the build turns them off so the other tests of the JVM run uninstrumented) and bound the run. Jazzer
then keeps its corpus in `<module>/.cifuzz-corpus/` and writes findings to the module directory, both ignored by
git:

```
JAZZER_FUZZ=1 mvn -pl core -am test -Dtest=DemuxerFuzzTest#mp4 -Djazzer.hooks=true -Djazzer.max_duration=10m -Dsurefire.failIfNoSpecifiedTests=false
```

## Reproducing and saving a finding

A finding is an input file: `crash-*`, `timeout-*` or `oom-*` under `target/fuzz/<target>/findings/` locally, or
in the artifacts of a ClusterFuzzLite run (the `crash-*` and `timeout-*` files of the failed job's artifact, named in its log).

1. Reproduce it: `python tools/fuzz/fuzz.py reproduce image:ImageFuzzTest.jpeg crash-1234` runs the input once and
   prints the exception and its stack trace.
2. Shrink it: `python tools/fuzz/fuzz.py minimize image:ImageFuzzTest.jpeg crash-1234` writes the smallest input that
   still fails to `target/fuzz/<target>/minimized/`.
3. Save it: `python tools/fuzz/fuzz.py save image:ImageFuzzTest.jpeg target/fuzz/smalt_image_ImageFuzzTest_jpeg/minimized/crash-1234 --name truncated-huffman-table.jpg`
   copies it to `fuzz-regressions`, where every build replays it. Give it a name that says what it exercises.
4. Fix the code so that explicit validation rejects the input with a `MediaException` (or it decodes), add a focused
   unit test next to the code, and run the module's `FuzzRegressionTest`. Never catch the runtime exception the input
   raised to relabel it: `Fuzz.check` turns such a rejection back into a finding.

## Seeds

Committed seeds are small: a few kilobytes where the format allows it, and at most a few hundred kilobytes. The `FuzzSeedWriter` test of each module writes them, from ffmpeg-made files,
committed test vectors, the hosted test data (vectors listed in `tools/testdata/vectors.tsv`) and Smalt's own
writers; it runs only with `-Dsmalt.fuzz.writeSeeds=true`:

```
mvn -pl image -am test -Dtest=FuzzSeedWriter -Dsmalt.fuzz.writeSeeds=true -Dsurefire.failIfNoSpecifiedTests=false
```

The demuxer seeds of codecs that Smalt reads out of a container and never writes (VC-1, VVC, JPEG XS, and GSM, MACE
and iLBC in CAF) have no writer: their files are kept as they are.

The MP4 tag seeds of track keyed metadata, fragmented timecode tracks and compressed movie fragments
(`valid-track-keyed.mov`, `valid-timecode-fragmented.mp4`, `valid-compressed-fragments.mp4`) are written by
`make-mp4-tag-seeds.py`, from ffmpeg-made files with the boxes added by the script.

The JPEG transform seeds of frames that no libjpeg-turbo tool writes (`two-components-12-blocks.jpg`, with an
MCU too large for one interleaved scan, and `six-components.jpg`) are written by
`make-jpeg-component-seeds.py`.

## ClusterFuzzLite

`.clusterfuzzlite/Dockerfile` builds on OSS-Fuzz's JVM image, adds the Java 26 JDK and Maven, and
`.clusterfuzzlite/build.sh` runs `fuzz.py build`, `fuzz.py seeds` and `fuzz.py package --out $OUT`, which lays out one
launcher per target with its input limit, the bundled JDK, the class paths, the seed corpus zips and the dictionaries.
The container has no hosted test data of its own: the workflows pull it on the runner and `fuzz.py vectors` copies the
vectors the seeds are made from into the workspace, which the container shares. `cflite_pr.yml` fuzzes every pull
request that touches code for 30 minutes shared by the targets; `cflite_batch.yml` fuzzes every night for three and a
half hours, which grows the corpus the pull request runs start from, and then prunes it. Both hand the build container
the Maven repository of the test jobs (`.github/actions/maven-cache`) and the runner's Maven, which filled it: an
older Maven would ask Maven Central for every file of it again (`.github/scripts/cflite-maven.sh`). A crash or a
timeout (`REPORT_TIMEOUTS`, which ClusterFuzzLite leaves off by default) fails the job. ClusterFuzzLite counts the
replay of the corpus as fuzzing time, so a slow target may try no new input in its share; `fuzz.py budget` does not.
Download the artifact and follow [Reproducing and saving a finding](#reproducing-and-saving-a-finding).

`fuzz.py summary` names the findings of a fuzzing run (target, exception, where, input) on its page. The job "open
fuzzing findings" of every CI run (`.github/scripts/fuzz-findings.sh`) repeats those of the newest batch run and of
the last four nightly shards as warnings, until their inputs are saved or a fuzzing run no longer finds them.

## Notes

- Jazzer 0.30.0 instruments Java 26 class files (its shaded ASM reads them) and runs on JDK 26 with the incubating
  Vector API; the JVM needs `-XX:+EnableDynamicAgentLoading`, which the test argLine and `fuzz.py` pass.
- Targets run at the JVM's default thread stack size, so that recursion an input controls overflows while fuzzing
  as it would in an application. The nightly workflow fuzzes a quarter of the targets in turn with
  `fuzz.py budget --memory 256`, and CI replays every seed and finding in a 256 MiB heap, so that an allocation the
  limits do not bound fails as an `OutOfMemoryError` instead of passing on a large runner.
- jazzer-junit is built against an older JUnit; the poms exclude its JUnit dependencies so the build's JUnit wins,
  and add `junit-platform-launcher`, which the standalone driver needs to run `@FuzzTest` methods.
- Instrumented code runs several times slower than plain code. On a desktop the video and image decoders run a few
  hundred to a few thousand inputs per second, the parsers tens of thousands to millions; the ICC target, which
  evaluates whole transform pipelines, runs tens.
  The JPEG XL image target runs about one input per second: its valid seeds are 1024x1024 conformance images,
  each decoded several ways, and no JPEG XL encoder is at hand to make smaller ones.
