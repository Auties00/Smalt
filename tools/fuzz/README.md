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
(`FuzzRun.sampled`); the replay tests run all of them, and fail if one was left out. A run says which it was:

| Run | Checks of a file |
|---|---|
| `run`, `budget` and the run of every commit, byte targets | one way of several for a new input; the run ends with a line that calls it reduced |
| the same, structured targets | all; the page lists each check with the number of inputs it ran on |
| `describe`, `batch` | all; both list the checks, and `batch` fails if a hash left one out |
| the replay of a build | all |
| `reproduce`, byte targets | the way the fuzzer took, which the same bytes choose again |

A check that fails does not end those of the structured targets: each failure is one of its own (`Fuzz.all`). A file of
more than 4 MB is not given to these checks, and the counts say so.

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
| Structured targets | `it/src/test/java/.../harness/structured`, `tools/fuzz/structured-known.tsv` |
| The run of every commit | `.github/workflows/fuzz.yml`, `tools/fuzz/pipeline.py`, `tools/fuzz/times.tsv` |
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
one found something, tried no new input, or did not finish. `SMALT_FUZZ_WORK` names another directory than
`target/fuzz`, for a second run at the same time. libFuzzer's `slow-unit-*` files record inputs slower than 10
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

## Structured targets

The targets of `it`'s `StructuredFuzzTest` change a description, not a file: which tracks, codecs, options, lengths,
times, tags and layout a file has, who writes it (Smalt, ffmpeg or mkvmerge), and what is then done with it. The harness
makes the file, runs the operations and states the rules of the checks of [the test harness](../harness/README.md),
from the same classes. Every description is a valid file by construction, or names the part it damages.

| Target | An input is | Rules |
|---|---|---|
| `media` | a file of one or two tracks, and up to five operations, each on what the last one left: read, open in some way, random programs, seek, cost, play, edit tags, strip the place, remux, remux to MP4, transcode, package | `FuzzMedia`, `FuzzRemux`, the checks `cost`, `join`, `ways`, `extremes`, the mux and package property tests |
| `writer` | what an application hands to an encoder, or to an audio, video or animation writer: any length, any time | `extremes` |
| `picture` | a still, an animation, an album or an icon in some width, opened and read in some way | `FuzzMedia`, `ways` |
| `damage` | a stream that starts late or loses, cuts, damages or swaps a packet: any picture, or any packet of the first two thirds of a sound, so that its recovery is heard | `join` |

- **Bytes.** Each choice is one byte (`Domain`, `Field`), and any bytes are a description: a value the others leave no
  room for is replaced. So libFuzzer's changes of a byte are changes of one choice, and its coverage guides them, as in
  every other target; only Smalt's own classes are counted. Inserting or removing a byte moves the choices behind it,
  which makes a distant description rather than an invalid one.
- **Judges.** Smalt's own invariants, and the comparisons of Smalt with itself, are stated for every input. The rules
  that compare with the answer of a tool, and those that come after them in the same step, need that answer. ffprobe, ffmpeg, MP4Box, HM and the others
  are asked about one input in 16, about every input that reached code no earlier one of the run did (from Jazzer's
  counters, `NewCode`), and about every input that broke a rule. A run no tool answered in fails.
- **Copies.** What a remux, a package or a transcode copies is compared packet by packet, in the form the containers share
  (`MuxDemuxIdentityTest.changed`): coded slices without delimiters and repeated parameter sets, AV1 units without
  delimiters, PCM as samples, everything else byte for byte, and the parameter sets on their own. The size and the rotation
  of the pictures, the rate and the channels of a sound, what the codec configuration declares, and the distances of the times
  (`MuxDemuxIdentityTest.moved`) have to stay too. This needs no tool and is stated for every input.
- **Damage.** A file that still plays to its end can still seek, by reading through where its index is broken: it says so
  if it did before (`damaged-seeks`), and a seek to the first, the middle and the last packet that the damage left whole
  gives that packet and all that plays after it.
- **Length.** Smalt plays a sound to the sample as long as the file states, where it does so exactly: the last granule
  position of Vorbis and Opus in Ogg, the sample table, the fragments and the edit list of the MP4 family, the packet table
  of CAF, the trims of Opus in a transport stream (`StatedLength`, which uses neither Smalt nor ffmpeg). Elsewhere it plays
  as long as ffmpeg (`plain.length`), less the codec delay a Matroska file states, which ffmpeg plays for all codecs but Opus.
  ffmpeg itself is held to what the file states (`plain.ffmpeg-longer`, `plain.ffmpeg-shorter`); where it deviates, a row
  of `tools/harness/differences.tsv` for the check `ways` says so. It is told to leave the edit of an MP4 file alone, and the
  harness cuts the sound there itself, where ffmpeg misreads the edit: a clock that is not the sampling rate (GPAC reads it
  as Smalt does), AC-3 and E-AC-3 in fragments, and a sound shorter than a packet, of which it plays nothing. Where another
  program wrote a file that does not say its end, what was coded is right.
- **What Smalt wrote.** A file by Smalt of Opus, FLAC, ALAC or PCM, and Vorbis in Ogg, plays exactly the samples that were
  coded (`plain.coded`), also where ffmpeg and Smalt agree: both follow what the file says, and Smalt may have said it
  wrong. Not held to it here: Vorbis in Matroska (H158), and AAC, MP3, AC-3, E-AC-3 and AMR, whose encoder in this check is
  not told where the sound ends; `AudioWriterReaderTest` judges those. A copy that is played is judged as `play-copy`, apart
  from the file it was made of.
- **Which containers can say it.** The exact end of coded sound is demanded in the MP4 family, fragments included, CAF, Ogg,
  Matroska and an MP3 file with a LAME tag. WAV, ADTS, AMR files and transport streams have no field that a player follows,
  so every sample of the packets is played; the same holds for an MP3 file of a sound that starts at its first sample, as a
  LAME tag cannot leave out less than 529. Those fail the rule `audio.whole-packets` (`whole-packets` for the audio writer),
  which `differences.tsv` lists for each container with its reason, and any other length there is a bug.
- **Why a copy has another length.** A message ends with what the harness computed as the cause: the copy ends at the length
  that the original rounds (H156), where its last packet begins (H55), without a padding (H94) or a tag (H174), with the
  padding taken off once more (H166), as long as all blocks or packets of an original whose end was cut twice (H153), with rounded times (H173), or cut between its packets (H23). A known row asks for
  those words and the figures, so another wrong length in the same place is new. In the same way a message says that a
  seek fails while a track has nothing left after the point before the damage, that the pictures only Smalt shows are all
  wrong and unmarked, and that a time is the most that its composition offset holds.
- **E-AC-3 and AMR-WB in CAF.** ffmpeg, GPAC and mkvmerge do not know them there. ffmpeg is given the packets of the data
  chunk as a plain file, and the packet table says where the sound starts and ends.
- **A length that is not read.** Where a file may state its length in a way `StatedLength` does not read (several edits, a
  chained Ogg stream), the sound is held to ffmpeg only, and the case ends as a skip that says so (`requireRead`). An empty
  edit at the start is read: it only delays the sound.
  GPAC is no judge of the length of Opus in MP4 with a single edit: it takes the delay of 312 samples off twice, in files
  by ffmpeg and by MP4Box too (43,788 of 44,100).
- **Vorbis one block late.** The first block of Vorbis lies before time zero, a time Matroska and WebM have no place for, so
  Smalt writes the whole file one short block later. The owner accepted that on 2026-12-27 (H168, row
  `reader-vorbis-one-block-late` of `tools/harness/differences.tsv`), within limits that the step `late-block` states:
  exactly one short block of that stream, every other track moved as much, no sample lost, and a further copy no later. Only
  a file that keeps all four is expected to be late by the other rules; every other one fails.
- **Where a track starts.** With times of its own (`times`), a sound starts where it was written, or earlier by the priming
  its track declares, and nowhere else (`TrackRules.lead`). For Vorbis in Ogg, where ffprobe can give a packet the time
  of another, the decoded sample counts of each packet decide (`Reading.joined`).
- **The end in Matroska.** One rule (`StatedLength.last`): all samples of all packets, less CodecDelay, less the
  DiscardPadding of the last block where it has one, and then nothing else; without one, less what its packet holds beyond
  the BlockDuration, where that is more than a tick of the file; else nothing. The segment length, the tag DURATION and a
  difference of a tick or less are rounded and cut nothing. A duration beside a padding says the same once more. So
  following the duration is right in H165 (AC-3 by ffmpeg, which has no padding there and whose coder states an end 256
  samples too early) and wrong in H153 and H166 (Opus by mkvmerge, MP3 by ffmpeg, which have both). Only an end that a
  duration alone states is accepted to a tick, 45 samples at 44.1 kHz, and a loss of up to that at the very end is not
  seen there; every other end counts to the sample.
- **Very short Opus.** ffmpeg plays the delay as sound where a whole Opus sound is one Matroska block with a padding, and
  plays nothing of an MP4 whose edit is not longer than the 312 samples it leaves out; GPAC plays such an MP4 right. There
  the harness counts the samples from the file (`StatedLength.brief`), and ffmpeg only gives their values.
- **Coded or copied.** ffmpeg and mkvmerge copy packets into most files. With the layout `coded`, ffmpeg codes the one track
  into the Matroska file itself, and so states the delay and the padding of the coder, which a copy has lost.
- **The second reader.** The rules of `--check reader` (`tools/harness/README.md`) hold for these files too
  (`SecondReader`): a file with the usual times is read back by ffprobe and ffmpeg, field by field and packet by packet, and
  a remux has to keep what ffmpeg's own copy keeps. A warning of a tool is excused only where that check excuses it.
- **Judges that disagree.** ffprobe and MP4Box are compared with each other too. Where they differ no rule of Smalt is
  broken, but one of them is wrong, so the page of a run lists it.
- **Hollow inputs.** An input counts as run only if a rule compared a result with a judge or a stated value, or a check of
  the files did (`Trial.looked`). Reaching the end proves nothing (`CaseRun.reached`). Any other input is a skip with its
  reason, `input:not-judged` or that of the tool that could not make the file: `batch` counts it as skipped, `describe` says
  HOLLOW and exits with 1, the replay aborts it, and the page of a guided run gives their number beside the inputs.
- **Signatures.** A failure is named by its step, its rule, the container, the codec and what is special about the file,
  without numbers: `remux-to-matroska/sound-length/matroska/aac/plain`. Every step of an input is run, whatever failed
  before it. An operation that has nothing to do on the file it finds, a seek in a short sound, runs no step; the page of
  a run counts these.
- **Known bugs.** `structured-known.tsv` lists the signatures of bugs that are not fixed yet. They do not end a run, and
  every run lists them with how often it met them; they never pass. A row names its step, its rule and what its
  failures say, so that another bug in the same place is new: `structured-beside.tsv` has, for every row, what Smalt
  said there with a bug planted, and a test holds every line of it to be new. The lines under "by hand" are made up, because
  no planted bug has reached their place: they show that the row is narrow, not that a run would see another bug. Those are rows of H5 (`edit-rest`),
  H27 (`remux-to` times), H55 (`play-copy`), H56 (DASH of FLAC), H94, H97, H139 (swapped, interlaced), H154 and H167 (the
  refused seek and stream), H158 and H164. A row needs a saved description (`StructuredTool record`
  writes one for each row from descriptions that fail), so that the build says when one of the failures is gone, and its row goes too.
- **A failure has to come twice.** A new failure is run a second time, and one that does not come again fails by itself as
  `again/not-repeatable`. Only a known failure of decoding with several threads (H14) may stay away the second time.
- **Findings.** A finding names every new failure of its input, in a run, in the replay and in a batch alike. `budget` and `run` shrink every finding to the plainest description that fails by the same step, rule
  and format, and that no known bug explains either, and write it as text to `target/fuzz/<target>/descriptions/`. Save it with `fuzz.py save`: every build
  replays it (`FuzzRegressionTest` in `it`), fails for a new failure and skips, with the reason `input:known-bug`,
  while it meets known ones alone.

```
structured media
container MATROSKA
op1.kind remux
# H23 remux-to-matroska/sound-length/matroska/aac/plain
```

`python tools/fuzz/fuzz.py describe <file>` runs such a text once and prints every rule that does not hold. `batch <list>`
runs many, one a line with `|` between the fields, and states how many were planned, ran, were skipped or rejected, never
ended, or gave the same with a planted bug (`--planted`, `--control`). A planted bug that fails by itself (`PLANT FAILED
ITSELF`) is no catch, and the run does not count. It fails when these do not add up; a line that may be
refused, or that a planted bug does not touch, says so after a tab (`refused`, `unchanged: <why>`).
`structured-media.lst` holds the descriptions a review or a measurement once asked for; every run of `fuzz.yml` runs it.

A bug with a number is no excuse for an input that did not have it. `batch --expect` compares every input with what the
unchanged Smalt does in it, `structured-failures.tsv.gz` (`unchanged.py`): every failure, each as often as it comes, and
every rule, each of its judges and how often it ran. `NEW` is a failure of no known bug, `HERE` one of a known bug that
this input did not have, or not so often, `OTHER` one that says something else now, such as another number of samples,
and `LOST` a check, a rule or a judge that does not run any more, or less often (one more is no loss); each of them fails
the run. `EXCUSED` fails it too: a rule that now needs a row of `differences.tsv` which it did not need in this input.
`GONE` is what no longer fails. With a fix the rows go, and `batch <list> --saved --expect --save-expected` takes the run
as it is then.

What ffmpeg or mkvmerge made for a description, before Smalt wrote anything, is known by its hash (`made`). Where it is
the same, or Smalt alone made the input, the numbers of a message must be the same too, up to the sixth decimal and but
for offsets in the file and the counts of bytes beside a share of the file, which every change of a writer moves; where another build or another processor made another
file, only the signature and the words. The run counts these inputs and names each (`LOOSE`): with the pinned tools there
should be none. libopus is built without its detection of the processor for it, and mkvmerge draws its identifiers from a
seed. The seeks to any place of a file follow from the description and not from the bytes, so that they stay where they
are when a fix makes Smalt write another file.

What several threads do differently (H14) comes and goes and says something else each time. It is bound to the inputs in
which some run of the unchanged Smalt showed it; in any other one it is `HERE`. A saved description is replayed by the
same rules.

### What is compared

A rule that never runs on some kind of file looks like one that finds nothing there. So a run of the whole list
(`batch structured-media.lst --saved --table <page>`, or `table <results>` afterwards) writes a table from the rules that
really ran: by operation (the file as written, play, seek, a second seek, copy from, copy into, edit, read once as a
stream) and property (samples, length, start, offset between sound and pictures, order, tags), which tool judged it.

- **Cells that have to be judged:** each operation and property for each kind of track (alone, beside the other kind, the
  second of its kind), for each codec and for each container; and for each codec in each container the samples that are
  played, sought and copied. **Fine cells**, by codec in container, container and writer, length and damage, are counted
  too; an empty one is no failure, as nobody needs all of them.
- **Marks.** A cell names the outside tools that had answered when a rule compared it. Only Smalt's own word (`own`) or
  nothing at all (`empty`) fails the run, unless `structured-limits.tsv` gives the reason: `enough=<operation>:<property>`,
  its own word is enough there, because it is compared with that other cell of the same kind of input, and only as long as an
  outside tool judges that one in the same run; `check`, another check of the harness compares it; `none`, there is nothing
  to compare; `limit`, nobody compares it. A row that no cell needs fails too.
- **Which rule stands for what** is said by `structured-table.tsv`, one line for each rule; a rule without a line fails.
- **Never less.** `structured-cells.tsv` holds what was filled when it was accepted (`table --save`). A cell that is no longer
  filled, or only by Smalt itself, fails the run, and so does a file that is missing or does not hold as many cells as its
  first lines say. `--save` refuses to take cells away, and to write over a file that is missing or damaged;
  with `--smaller` it does, and prints them. Lines taken out by hand together with the number of the first line pass: that shows
  in the review of the change only.
- **Not supported.** What Smalt refuses for a whole file, by an exception or by a method that says no, is listed with its
  container. `structured-refusals.tsv` has the sentence of the documentation that says so; any other refusal fails
  (`supported/...`). An operation that does nothing has to give its reason (`operation/said`).
- **What a filled cell does not say:** that the rule is tight. For each cell that has to be judged by kind of track, a bug
  was planted that changes just that property in that operation, and it came out as new by a rule of that cell.

The rules that ask outside tools about an operation, next to the checks they share with the rest of the harness:

| Step | States |
|---|---|
| `start`, `start-of-copy` | each track begins where ffprobe finds it, the sound as far from the pictures as ffprobe says and as it was given |
| `duration` | the file, and each copy, lasts as long as ffprobe says |
| `seek-ffmpeg`, `show-ffmpeg` | a seek to a time of ffprobe's gives the sample that ffmpeg plays at that time, and the picture of that time |
| `seek-sound` | after a seek, new or repeated, the sound goes on to the same end as when it is played through |
| `ffmpeg-of-<container>` | ffmpeg plays the same samples and pictures of a copy as of the original, but for one shift, which other rules judge |
| `edit-ffmpeg`, `strip-ffmpeg` | ffmpeg plays the same before and after an edit, and finds the same packets at the same times |
| `played-ffmpeg`, `played-offset`, `played-second` | what Smalt decodes and codes again without loss, every sound of the file, plays as ffmpeg plays the original, and as far from the pictures and from the other sound |
| `coded-<option>-to-<codec>` | what is coded again with loss has the channels it should, by ffprobe too, and is the same sound in Smalt and in ffmpeg: in every channel, the deep one too, in every stretch of 512 samples up to the last one, below 2.8 kHz, at its place, as loud over every stretch of 16,384 samples, and as long; how much a coder may change is a figure of each codec, some more than it changed in 840 sounds (`Heard.java`). Six channels that become fewer are a mix of the front, the centre and the back, the left as loud as the right |
| `second-pictures-to-<container>` | a copy for which the second pictures are chosen has those, as far from the sound as they were |
| `kept`, `kept-ffmpeg` | ffprobe finds the packets of a second sound or of second pictures as they were written, and ffmpeg plays as much of a second sound as of the same sound alone |

What nobody compares:

- What `VideoReader` shows of AV1 in a transport stream: ffmpeg gives those pictures without their times. The file and copies are compared.
- Opus in WAV is read by no other tool here, nor Opus of more than two channels in CAF ("multichannel Opus in CAF is not
  implemented", ffmpeg 8.0.1). No description asks for the second.
- AAC of configuration 7, 7.1 with two more channels in front: ffmpeg and Chrome play the inner pair as left and right and
  the outer pair at the sides. The standard says what Smalt writes, so nobody here judges the order of these.
- Of what is coded with loss: less than the figures of `Heard.java`, as a coder changes nearly as much.
  - A level, over 16,384 samples or the whole of a shorter sound: 0.2 dB (AC-3, Vorbis), 0.4 dB (AAC), 0.6 dB (Opus, up to
    2,048 samples 1.5 dB) or 1 dB (MP3, up to 4,096 samples 3 dB); of the deep channel 1.5 dB.
  - A change of 512 samples: 0.6 % of their energy, 22 dB below them (AC-3), 1 % (Vorbis, 20 dB), 2 % (AAC, 17 dB), 13 %
    (Opus, 9 dB) or 15 % (MP3, 8 dB; 20 % below 32 kHz, 30 to 75 % in the first two packets, 40 % of a mix of six channels);
    of six channels, mixed or not, below 32 kHz or at another rate 1.5 % (AC-3, Vorbis) and 3 % (AAC), of the deep channel 5 %.
    The first and the last 20 ms of AAC with more than two channels are a rule of their own (`same.<who>-edge`): Smalt changes up to 8 %
    there where a sound ends without a fade, which is known (H212) in the one input where it was measured, channel 5 at the end with 7.9 to 9.2 %, depending on the build of libopus, and not approved.
  - What is lost above 2.8 kHz, and noise there of less than 1 % (AC-3), 3 % (Opus, MP3), 4 % (Vorbis), 6 % (AAC) or, of six
    channels, 13 % of the energy of 512 samples, and any where the rate, the level or the number of channels changes.
  - The length of MP3 and AC-3, whose files hold whole packets, by less than a packet.
  - Of a sound of fewer than 128 coded samples, 3 ms, everything but its length and its channels, also where the file plays more
    of them.
- Of six channels mixed into fewer: how loud a channel comes in, by less than 0.01 of full where no loss is, 0.05 of the
  other codecs, and 0.17 of MP3 (0.35 below 16,384 samples; 0.03 and 0.08 for a channel that does not belong there). The right mix is that of ITU-R BS.775, which `ChannelMixer` names.
  Up to 2,048 samples only the sum of them is compared.
- In a sound of Matroska, WebM, MP4 or MOV that has a pause, Smalt plays it as silence and ffmpeg leaves it out: the pause has to be
  there, at its place, silent and as long as the times say, to 2 ms (`plain.pause`). A seek is compared with what ffmpeg plays and that
  silence in it; behind a pause it is not told whether it is off by less than 2 ms. The pause of a Vorbis sound is not taken out.
- With `play` a difference that is 50 dB below each second of a sound, as two decoders round, however short it is.
- The duration of a file: by up to 1.5 ms beside ffprobe's, in fragments of MP4 by less than a packet of sound where it is
  shorter. In ADTS, AMR, MP3, MPEG-TS, CAF and compressed WAV, where ffprobe guesses it or counts whole packets, by up to 0.1 s
  beside the time of its packets. Those 0.1 s, and the tick by which a file of Matroska with nothing but a duration for its last block may
  end earlier or later, rest on ffprobe alone: no second tool was asked. AAC in WAV and gaps of 2^31 ticks are only compared between ways to read them. Not told is an error of exactly the delay of the codec in Ogg, in fragments
  and in MP4 where a track begins late, as ffprobe counts it there.
- What else is wrong in the first second and a half after a fault of USAC (H17): only the error of all of it is told, not a single sample wrong by 0.1.
- Of pictures after a fault that neither Smalt nor ffmpeg reports: which ones are wrong (`intact.undetectable`).
- After a fault, what lies between it and the pre-roll of the codec. From there on the sound has to be as near to the right one
  as ffmpeg's: a sample within twice its largest error of 50 ms around, 10 ms within 1.5 times, all to the end within 1.2 times.
  AAC, AC-3 and E-AC-3 leave the noise of a decoder free (perceptual noise substitution, dither), so two right decoders differ
  there, and what lies below that difference is not told. By plants in several places, from 1 s after the pre-roll to the end,
  the largest that passed:

  | Codec | Noise, RMS of full scale | Level | One sample |
  |---|---|---|---|
  | AAC, after a packet cut short | 0.005 (-46 dB) | 0.3 dB | 0.04 |
  | AC-3, after a packet cut short | 0.0043 (-47 dB) | 0.2 dB | 0.02 |
  | AC-3, after another fault | 0.002 (-54 dB) | 0.1 dB | 0.02 |
  | E-AC-3 | 0.007 (-43 dB) | 0.45 dB | 0.05 |
  | HE-AAC v2, AMR, Opus | under 0.0003 | under 0.1 dB | under 0.01 |

  Of a noise of 0.1 s in E-AC-3 0.008 (-42 dB) passed. For a second after a damaged packet or one cut short of AMR or Opus ten times
  ffmpeg's error counts, as each decoder fills the gap in its own way: there a sample wrong by 0.1 passes, in speech one of 0.3
  and a hole of 5 ms.
- Two sounds of a file coded again: a shift between them of up to 4 ms, the milliseconds that Matroska rounds to at both ends.
  Before a fault every sample and every picture has to be the same.
- Where MP4 states a picture 2^31 - 1 ticks after its decode time, the most it can (H28): when that picture belongs. Any other
  picture at another time than ffmpeg's comes out as new.
- With four threads after a damaged packet of H.264 or HEVC (H14): what a picture shows that is wrong or missing with one thread
  too, and whether it is marked, up to the point from which the format promises right pictures again, and the loss of the last
  picture. Only what was seen in the inputs of the list is known: such a race comes seldom, so an input may show another form of it for
  the first time in any run, which comes out as new. A picture
  lost, doubled, in another order, wrong before the fault or wrong again after that point comes out as new.
- After VP9 refuses the rest of a packet (H195): which pictures are missing before the refusal closes the reader.
- What a seek costs in FLAC and Ogg FLAC: no description makes such a file of a megabyte. `AudioSeekCostTest` has one of FLAC.
- AAC of 8 kHz (H101): whether the refused bitrate is that of one channel, of two or of six.
- Of the tags of a transport stream only the title: it holds no others but the name of the publisher.
- Of pictures after two packets of HEVC changed places (H2): which ones after the fault are wrong, and which ones
  are shown that ffmpeg leaves out. Where ffmpeg shows some of the wrong ones right, the message names those, and that is new (H210). A wrong one from before the fault, a doubled one or one that only ffmpeg shows comes out as new.
  In NoOutPrior_A_Qualcomm_1, whose packets share times, the order is not told either.
- `AudioReader` and `VideoReader` play the first track of a kind. A second sound is played only by coding it again; second pictures are compared as packets, and a copy for which they are chosen as pictures.
- With `play` alone the first time of the pictures of `VideoReader` is not compared: a constant delay of all of them shows in a seek.
- After a seek, `SeekJoinTest` allows a sample more or less at the end.
- A file that ffprobe does not open is judged by the other tools only, and a time of a track with long ticks may be wrong by less than half a tick.
- A sound of more than about 10 minutes of one channel is not played, and one of more than 65 s is not sought.
- After a seek, Opus and AMR settle for some packets: there a difference of 60 dB below the sound counts, elsewhere one of 100 dB.
- A seek to a time before the sound begins is not judged, and after a seek the packets of a second track are compared by Smalt itself.

`batch --jobs <n>` shares a list between processes, and is as complete as with one: a description without a result fails it.

## The run of every commit

`.github/workflows/fuzz.yml` runs for every push to master, and always does the same: every target, the structured ones
included, for 30 minutes of new inputs. The replay of the corpus does not count.

- **Machines.** `pipeline.py plan` spreads the targets over as few machines as finish within 4.5 hours, two targets at a
  time on each, by the times the last run measured (`times.tsv` for the first one). The plan grows with the targets.
- **Pushes.** One run at a time; the others wait in order, up to 100, and hold no machine. No push cancels a run.
- **Corpus.** Every run on master leaves one, the artifact `fuzz-corpus-<attempt>`, which no other run writes over, and
  which names every corpus it was made from. A run starts from all those that no other one was made from (`pipeline.py
  fetch`): the last one, or both of two runs that were under way at the same time, whichever ended first. Each machine
  prunes the corpus of its targets to the inputs that add coverage, and the job `finish` puts them together. A target
  whose machine failed keeps what it had. GitHub deletes a corpus after 90 days: without a run in that time the
  fuzzing starts from the seeds again.
  A pruning that would leave less than two fifths of 40 or more inputs is not taken, and the run warns: most inputs lose
  their worth at once only when the code they reach is broken. A smaller corpus is not pruned at all.
  Pruning (`--prune`) works on Linux only: on Windows libFuzzer cannot start the processes it merges in, and the corpus
  stays as it is.
- **Findings.** A finding does not stop its target: up to 20 different ones are collected. Each is named on the page of
  the run, and any fails it, as does a target that was not fuzzed for its whole time (`pipeline.py verify`), or whose coverage did
  not grow, unless it is what the last clean run of the target reached (`--usual`).
- **Pull requests** never start it and can leave no corpus. The tests of `ci.yml` replay every seed and saved finding for them.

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
