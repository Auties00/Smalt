# Smalt

Smalt is a pure-Java (Java 26) media library: image, audio and video codecs, containers, pixel and sample
processing, voice processing and camera/screen capture, with no native code for coding. It started as
Cobalt's `cobalt-media` module and is consumed by Cobalt (`../Cobalt1`), which builds it in its reactor with
`mvn -Plocal-smalt`. Smalt never references Cobalt or WhatsApp; WhatsApp-specific recipes stay in Cobalt.

## Build

- Maven, Java 26 only (the incubating Vector API is not binary compatible across JDK feature releases).
- `mvn install -DskipTests` from the root; tests per module, one at a time (memory):
  `mvn -f <module>/pom.xml test`. `-Dsmalt.test.forks=N` (or `0.5C`) runs a module's suite in N test JVMs side
  by side, as CI does with two (`it` and `capture` always use one), so a test helper that several test classes
  share writes its files under the test kit's `Scratch.directory` (one per fork) or through `Scratch.share`,
  never into a fixed path of `target` that another fork writes too.
- Modules: `build` (`smalt-build`: metadata, plugin versions and the sign profile, inherited by
  `smalt-parent` and `smalt-bom`), `bom`, `core`, `image`, `audio`, `video`, `mpeg`, `capture`,
  `desktop`, `aot`, `it` (JIT guard and cross-artifact tests, not published), `kernel-lint` (the kernel lint and
  the `@throws` doclet, build tools of this repository, not published). Parent of the code modules:
  `smalt-parent` (the root `pom.xml`), which also gives every module JUnit and JMH for its tests.
- The test kit (`Oracle`, `Fixtures`, `Conformance`, `Skip`, `Quality`, `Tolerance`, `Ieee1180`, `Dumps`, `Scratch`,
  `HeifBuilder`, `Bytes`, `Packets`, `Codecs` (one call on a codec, then polls until `null` into a consumer),
  `ScriptedVideoDecoder` (a fake that keeps the decoder contract), `Throwing` (functional interfaces that may throw),
  `Caches` (a map filled by a loader that may throw a checked exception), `CopiedState` (a `copyFrom` copies every
  field), `Truncation` (a truncated input is rejected
  with `MediaException.Malformed` or `EOFException`), and the helpers in `testkit.audio`, `testkit.image`,
  `testkit.container`, `testkit.io`, `testkit.fuzz` and `testkit.validate`) lives in core's `src/test/java` under
  `testkit` and reaches the other modules through core's test jar (`smalt-core` with `<type>test-jar</type>`, test
  scope), which holds only `testkit/**`; core's own tests read `java.xml` (the DASH validator's schema) through
  `--add-reads` in its pom.
- Every differential or conformance comparison declares its tolerance with `Tolerance` (exact, off by one, absolute,
  RMS, PSNR, SNR, ISO/IEC 11172-4, `opus_compare`; core's `ToleranceTest` enforces it for the `*DifferentialTest` and
  `*ConformanceTest` classes), and written files go through the container
  validators of `testkit.validate` (ISOBMFF, CMAF, Matroska, MPEG-TS, HLS, DASH, plus MP4Box, mkvalidator and TSDuck
  where installed): `Oracle.assertDecodesCleanly` and core's `MuxSupport` run them, and a new muxer's tests do too.
  `it`'s `ReferenceDecodeTest` and `ReferenceImageDecodeTest` decode every encoder's output with a reference decoder;
  a new encoder declares its reference there.
- Every demuxer, reader and image decoder runs through the I/O behavior harnesses (`DemuxerAsserts`, `ReaderAsserts`,
  `ImageDecoderAsserts`) with golden dumps under each module's `src/test/resources/dumps`
  (`-Dsmalt.test.updateDumps=true` rewrites them); a truncated or mutated input may be rejected with a `MediaException`
  or, where a read reaches the end of the source, with `EOFException`, and robustness tests accept both (no other
  exception, no `UncheckedIOException`: test helpers declare `IOException`); a new container or codec adds its inputs as
  the `testkit.io` package documentation describes, over samples made by `tools/testdata/behavior` and pinned in its
  `samples.tsv`.
- `tools/codegen`: the generators of the VP9, AV1 and transposition vector kernels and of the Vorbis setup data
  (edit the generator or its template, never the generated file; `python tools/codegen/check.py` fails when a
  generated file differs from its generator's output); `tools/lint`: the comment lint (section 11 of
  Documentation); `tools/notices`: the third-party notices; `tools/testdata`: the test vector manifests and
  oracle scripts; `tools/fuzz`: the fuzzing runner. Every decoder, demuxer and parser has a Jazzer `@FuzzTest`
  target in its module's `fuzz` test package (the contract, under which only `MediaException` and
  `IOException` may escape, and the workflow are in `tools/fuzz/README.md`); a new
  one gets a target with `valid-*` seeds, and a crash a fuzzer finds gets its input saved under
  `src/test/resources/fuzz-regressions`, which every build replays.
- `tools/bench`: the benchmarks CI runs (`benchmarks.tsv`, `bench.py`, `.github/workflows/bench.yml`), base and
  head built side by side in one job: the pull-request gate on the bytes allocated per operation (a change that
  allocates more on purpose carries the `allocation-accepted` label) and the weekly A/B timing. A new hot path joins
  `it`'s `JitWorkload` and the `hot-paths` row.
- Tests run at the JVM's default thread stack size (no `-Xss`): a parser bounds its recursion instead. The `it` module's
  `hostile` package checks decompression bombs (allocation metered), cyclic offsets and deep nesting (on a 256 KiB
  stack) through every entry point, and its `property` package lossless round trips, mux/demux packet identity, tag
  edits, seek against linear decode and thread-count invariance; `DecoderPullContractTest` holds every registered
  decoder to the decode and poll contract (the drained rule, output valid until the next call, packets not read after
  their output, exact concealment counts) on the streams of `Catalog`; a new codec or container joins their tables. The
  `*InterruptContractTest` classes hold every registered decoder and encoder, the still image, animation and page
  codecs, the readers and the methods over memory to the interrupt contract: an interrupt at each unit check in turn
  (`ParallelBands.interruptAt`) and from another thread at random moments (`testkit.io.TimedInterrupts`: the answer
  within a bound, the status cleared by the throw or kept by a call that completed, no worker thread left running), with
  the output of an uninterrupted run afterwards. `-Dsmalt.interrupts.report=<file>` writes the worst time to an answer
  of each codec. `ExceptionModelTest` reads every artifact's class files (desktop and aot stay off `it`'s test class
  path and reach it through `smalt.it.classFiles`) and holds them to the exception model: public throwables only in
  `...exception` packages, abstract sealed with subclasses and final without, none extending `RuntimeException` or
  `Error`, the approved cases of `MediaException` and `CaptureException`, no exported method declaring `Exception` or
  `Throwable` (but `TrainingRound.run`) or a leaf of `MediaException.Unsupported`, no codec method taking a
  `java.util.function` callback, no in-memory entry point declaring `IOException`, every in-memory form of an operation
  that takes a transport declaring `InterruptedException` (sniffers excepted), and every codec call of an exported codec
  implementation declaring it while no constructor or factory of a codec does. CI runs the fuzz replays and these tests
  in a 256 MiB heap (`-Dsmalt.test.jvmArgs=-Xmx256m`). `-Pcoverage` (JaCoCo, `tools/coverage`), the weekly soak test and `-Pjcstress`
  (`it/src/jcstress`) complete it.
- `tools/harness` (`testkit.harness`): the checks that hold every format to a rule from outside Smalt over a shared
  corpus. They fail for the bugs they find, so the tag `harness` is left out of normal builds:
  `python tools/harness/harness.py run`, and its README on how to write one.
- Tests skip only through the test kit's `Skip`, with a stable reason id (`[family:name] detail`; core's `SkipTest`
  enforces it). CI installs the oracle tools pinned in `tools/testdata/oracles.tsv` (`oracles.py install`), makes a
  missing oracle fail (`SMALT_TEST_REQUIRE_ORACLES`, `-Dsmalt.test.requireOracles=true` locally) and gates the
  skips of every job with `tools/testdata/skip-baseline.tsv` (`skips.py`); see `tools/testdata/README.md`.

The pom `<description>`s are the single source of these descriptions; each module README's tagline agrees with its pom.

| Artifact | JPMS module | Contents |
|---|---|---|
| `smalt-core` | `com.github.auties00.smalt` | The media model, the codec registries, every container, image and audio processing, loudness, subtitles, PCM, tag editing and XMP (`MediaSource`/`MediaSink`, the codec SPI in `spi`, `MediaRuntime`, `metadata`, `audio.loudness`, `subtitle`) |
| `smalt-image` | `...smalt.image` | JPEG (and its lossless transforms), PNG and APNG, GIF, WebP, BMP, TIFF, ICO and JPEG XL, EXIF and image metadata editing, Motion-JPEG, and VP8 (lossy WebP is VP8) |
| `smalt-audio` | `...smalt.audio` | Opus, Vorbis, FLAC, ALAC and MP3, and voice processing |
| `smalt-video` | `...smalt.video` | VP9, AV1 and AVIF |
| `smalt-mpeg` | `...smalt.mpeg` | H.264, HEVC, HEIC, AAC, AMR, AC-3 and E-AC-3, the codecs licensed through patent pools or by Dolby |
| `smalt-capture` | `...smalt.capture` | Camera, screen and microphone capture, and speaker playback |
| `smalt-desktop` | `...smalt.desktop` | ImageIO readers and writers and Java Sound providers for the formats the other artifacts handle |
| `smalt-aot` | `...smalt.aot` | Training workloads for JDK ahead-of-time caches, used only in the training run (`SmaltTraining`, `TrainingOptions`, `TrainingFamily`, `TrainingMode`, `TrainingWorkload`, `TrainingReport`, `TrainingMedia`) |

Every artifact depends only on core (capture also on image; desktop also on `java.desktop`, the only
artifact that may use it; aot on every codec artifact and on capture, whose conversion kernels it runs through
`capture.internal.convert.CaptureTrainingRound`). Codecs are found at run time through the `spi`
providers (`module-info` `provides` plus `META-INF/services`), so core never names a codec. Internal
packages (`internal.*`) are exported only to the artifacts that need them.

## Rules

- **Pure Java.** No native code for coding. FFM only in `capture` (`--enable-native-access`).
- **Vector API behind scalar twins.** Every vector kernel has a bit-identical scalar twin and an equivalence test;
  `internal.simd.Simd` decides availability once per JVM and a kernel family's selector is `Simd.ENABLED ? vector :
  scalar`. On Windows the vector kernels are an opt-in (`-Dsmalt.simd=true`) until JDK-8365196 (vector state lost across
  hardware traps on affected Windows hosts, such as Server 2025; only `-XX:UseAVX=0` avoids it) is fixed; the test
  argLine passes it on every platform, and a test that starts a child JVM for vector kernels passes it too. For the same
  defect the root pom's `windows-x64` profile (OS-activated) runs every Windows x64 test JVM with `-XX:UseAVX=2
  -XX:MaxVectorSize=16` (`smalt.test.cpuArgs`, and `smalt.test.cpuArgList` for the system property: no upper ymm/zmm
  state in C2 code; `-XX:UseAVX=0` would turn FMA off and `Math.fma` into a software path too slow for CI), so Windows
  CI tests the vector kernels at 128 bits; every test that launches `java` adds the test kit's `ChildJvm.cpuArgs()`
  before its own options, so its children run the same way; KernelGuard's `avx3` and `vector-256` scenarios do not run
  on Windows. There is no runtime warm-up: the start-up cost of the Vector API is for an application's AOT cache,
  trained with `smalt-aot`, to remove; a kernel that falls back to the allocating path costs the codec thread directly.
  Every codec and kernel gets a workload in its artifact's `TrainingFamily` (`aot.internal.<Artifact>Workloads`), on
  synthetic content, in the coding modes, thread counts and options that select different kernels; workloads never model
  a particular application. Follow the JIT-robustness rules the kernel lint enforces (`kernel-lint`, run in `it`'s
  verify; rule ids in its `Rule` enum): a vector, mask or shuffle method is called only on a value of known exact class
  (cast through the shape's class constant, `INTS.cast(v)`, and again inside a loop for a value carried into it or
  merged from branches); no method takes or returns a vector, mask or shuffle (pass arrays and offsets); kernels under
  about 2000 bytes of bytecode; no kernel reads its receiver after a vector loop (scalar tails in `static final` fields;
  a Windows AVX-512 HotSpot defect loses references live across a loop's safepoint poll); operators are
  `VectorOperators` constants; scalar operands other than shift counts are broadcast first; no shift by a vector of
  counts; 256-bit or wider species, gathers and scatters only behind `Simd.WIDE` (ARM NEON has 128-bit vectors and no
  gathers, so prefer species that adapt to the width, `Simd.WIDE ? SPECIES_256 : SPECIES_128`); and no exception handler
  and no `throw` in a `Vector*` class outside constructors, class initializers and `KernelSetup` methods
  (`kernel-handler`, `kernel-throw`: the entry point validates before the kernel runs; a `switch` expression over an
  enum compiles to a hidden `throw`, so a kernel writes a `switch` statement with a `default`). A finding is accepted
  only by `internal.simd.KernelLintSuppress` on the method, with a reason, or a row of the shrink-only
  `tools/lint/kernel-baseline.tsv`. forbidden-apis bans, in verify, the Vector API convenience methods and
  `reinterpretAs*` (`tools/lint/forbidden-vector.txt`), `jdk.incubator.vector` outside the `Vector*` classes, the
  transcendental `java.lang.Math` methods (`tools/lint/forbidden-math.txt`: use `StrictMath`, whose results do not
  depend on the CPU), `UncheckedIOException` and `CancellationException` in the main and the test code
  (`tools/lint/forbidden-exceptions.txt`), and `Thread#interrupt()` in the main code outside the classes the root pom's
  `thread-interrupt` execution lists, each with its reason (a new site joins the list only for one of those reasons).
  Each module's `jit.*KernelGuardTest` runs every kernel family (the `Vector*` classes and the equivalence tests that
  call them) in child JVMs (`testkit.jit.KernelGuard`): after a fixed warm-up every kernel entry point must have C2
  code, allocate nothing per call, report no failed vector intrinsic and match the scalar twin, under tiered, C2-only,
  polluted-profile, stress-seed and narrower-width scenarios (`-Dsmalt.jit.scenarios=pr|nightly|<names>`,
  `-Dsmalt.jit.families=<regex>`). A new kernel class needs an equivalence test, or the module's guard test fails; a
  method that only builds tables is marked `internal.simd.KernelSetup` so the guard does not meter it.
- **Correctness first.** Normative decoders stay bit-exact (conformance suites); encoders keep their output
  byte-identical unless a change is measured to be quality-neutral or better.
- **Performance claims need JMH A/B** in the same session (3+ forks) against a frozen baseline
  (`tools/bench/bench.py ab` runs one, forks interleaved; on CI's shared runners it resolves only changes of 15 to 25%
  or more).
- **Licensing.** Port only from permissive sources; never read or port GPL/LGPL code (FFmpeg, x264, x265, libde265).
  Name the source of every port in a `/* Ports ... */` header above `package` (section 5 of Documentation), and record
  it in `tools/notices` when its license requires attribution in copies (see its README); thank every project Smalt
  learns from in the README's Acknowledgments.
- **Measuring.** Effects under about 5% need a quiet machine. On Windows, read thread CPU time from the
  cycle counter, not `getCurrentThreadCpuTime` (15.6 ms ticks). Run ffmpeg's `psnr` and `ssim` filters in
  separate single-threaded runs. JFR misattributes Vector API time to neighboring instructions: confirm a
  hot spot by disabling it before optimizing it. `-Djdk.incubator.vector.VECTOR_ACCESS_OOB_CHECK=0` is an
  upper-bound experiment only, never shipped.
- **Threads.** Codecs parallelize on the single bounded pool `internal.task.ParallelBands`
  (`smalt.threads`); never start ad-hoc threads. A band, task or action declares its checked exceptions as the type
  parameter of its interface (`Band<X>`, `Task<T, X>`, `Action<X>`, and `InputBand<X, Y>`/`InputAction<X, Y>`
  (`runInput`, `startInput`) for work that reads an `internal.io.Input` whose read and wait failures are `X` and
  `Y`), and the first failure in index order reaches the caller as itself. Codec work stops when its call is
  interrupted: it runs on the interruptible forms (`runInterruptibly`, `pipelineInterruptibly`,
  `invokeAllInterruptibly`, `startInterruptibly`, `runInput`, `startInput`) and calls `ParallelBands.checkStop()` at
  the boundary of every unit of work (row, tile, band, picture, audio block), in its drivers, never in a `Vector*`
  kernel; the calling thread's interrupt requests the stop of the whole call, the workers stop at their next unit,
  every worker is joined, and the join throws `InterruptedException` with the status clear. Pure processing (image
  operations, color transforms, resampling, loudness over samples) uses the plain forms and never stops. A wait for
  the module's own workers is uninterruptible (`internal.task.Uninterruptible`): it never throws for an interrupt,
  and for interruptible work it turns the interrupt into the stop request; so is a wait for a thread or a latch
  inside a release or a computation that cannot report an interrupt (`Uninterruptible.join`, `await`), never a
  hand-written loop over `InterruptedException`. A wavefront runs its participants through
  `internal.task.Wavefronts`: a failing or stopped participant aborts it with the wavefront's own checked stackless
  signal (`Aborted`), every participant is joined, and the report is a bug, else the stop, else an `AssertionError`;
  a path that runs rows without a wavefront catches that signal as an `AssertionError`, because nothing can abort it.
  `close()` never throws `InterruptedException`: it asks the codec's work to stop and waits for it uninterruptibly.
  Another thread stops the codec work of a thread without interrupting it through a `ParallelBands.StopSignal` that
  the thread heeds (`ParallelBands.heed`): every check and wait of the module answers it as it answers an interrupt,
  once (`TranscodeJob.cancel()`). A wait of a driver polls `ParallelBands.stopRequested()` and never reads the
  interrupt status itself. A wait outside the module that no signal reaches (a read or write of a job's source or
  sink) goes through `transcode.JobIo`: the request ends it before it starts (`ParallelBands.deliver`), or
  interrupts it once, and the interrupt is taken back before the call returns (`Cancellation.leaveIo`); nothing else
  interrupts another thread to stop it.
- **Limits.** Every size, count and nesting level an input declares is checked against the `MediaLimits` passed down
  to the parser, with `internal.limits.LimitChecks`, before the allocation, the list or the recursion it drives:
  `checkAllocation` for bytes, `checkEntries` for the entries of a structure, `checkDepth` for nesting. Going past a
  limit is `MediaException.LimitExceeded`; only a maximum the format's own specification sets is `Malformed`, and the
  constant's comment names the specification. A structure that can multiply the work of one entry (an item built from
  others, a composite glyph) counts the total across the recursion, and a bound that must be tighter than the limit is
  derived from it, never a fixed constant. An entry point without a `MediaLimits` parameter uses the default limits
  and has an overload that takes them.
- **Codecs are pulled.** `decode(Packet)` submits and `poll()` produces the next output into one recycled buffer,
  valid until the next call; a decoder keeps the drained rule with `internal.codec.PendingOutput` (`requireDrained`
  before it takes a packet, `take` at the start of every poll), produces each block at its poll so that the failure of
  block k surfaces at the k-th poll, and reports damage in `VideoFrame.damaged()`. An encoder completes owned packets
  into an `ArrayDeque` that `poll()` empties. No codec method takes a callback, and the decode and poll path of an
  audio decoder allocates nothing once warm. A call that ends with `InterruptedException` had no effect, and the same
  call made again gives the output of an uninterrupted run, bit for bit. A decoder keeps the packet due and resumes at
  the unit it stopped before (decoding a picture on the calling thread advances row by row from a cursor kept in its
  state), or runs the packet again from a snapshot; an encoder takes a checkpoint of its queue, rate control,
  references and adaptive state before a picture and puts it back on any failure, and takes the frame only after its
  last check. The checkpoint is made once and copied into, since an encoder takes it 30 times a second for hours: a state
  object has a `copyFrom` next to its fields, held to every field by the test kit's `CopiedState`, a queue goes through
  `internal.codec.SavedElements`, and a wavefront's owner keeps its `Wavefronts.Team`.
  `encode()` and each `poll()` after `finish()` code one picture, so that `finish()` resumes: the packets
  complete stay queued. A new unit of work is also a new interrupt point of `InterruptedVideoEncoder` and of `it`'s
  `*InterruptContractTest` classes, which find the points themselves with `ParallelBands.interruptAt(int)`.
- **Throws clauses.** A public or SPI method declares its media failures in its `throws` clause: the root
  `MediaException` when it reads encoded input (decode, poll, demux, seek, probe, parse, a decoder or demuxer
  constructor), otherwise the top-level categories its operation can produce (`Images.encode`:
  `Malformed, Unsupported, LimitExceeded, CapacityExceeded`), never `Unsupported.MissingProvider` or
  `Unsupported.Feature`. An override declares the clause of the method it overrides. What a caller gives an encoder is
  judged the same way: a picture that has no coded form (ink separations, a matrix without fixed-point coefficients) is
  `Unsupported`, a frame or file beyond what the format or an array holds `CapacityExceeded`, a damaged color profile of
  the options `Malformed` (an overload without options does not declare it), never an `IllegalArgumentException` with a
  `MediaException` as its cause. A failed encoder call has no effect, as an interrupted one; a held picture whose frame
  does not fit its format is dropped, so that the stream goes on (`VideoEncoder`). Capture methods declare
  `CaptureException`. Internal methods declare what they throw. A muxer reports what it reads from a track's configuration or a packet's bytes as a
  `MediaException`, never an `IllegalArgumentException`: corrupt bytes `Malformed`, what the container cannot express
  `Unsupported`, what does not fit its fields `CapacityExceeded`; `IllegalArgumentException` stays for the caller's own
  mistakes (an undeclared track, a missing configuration, timestamps that decrease or are missing).
- **No net.** Explicit validation is the only source of `MediaException.Malformed`: a parser checks every position,
  length, index and count it reads before it uses it (`internal.limits.Guards.checkRange`/`checkIndex`, the
  `LimitChecks` of the "**Limits.**" bullet, explicit depth counters). Nothing catches `RuntimeException`, an
  `IndexOutOfBoundsException`, `OutOfMemoryError` or `StackOverflowError` to relabel it; a deliberate implicit bounds
  check is a narrow catch of the exact JDK exception at the statement that raises it. Code that tolerates damaged
  optional data catches `MediaException` (and `EOFException` where it reads past the end), never `RuntimeException`.
  Private control-flow signals are checked stackless exceptions (`super(message, null, false, false)`, or an
  `IOException` subclass with `fillInStackTrace` overridden when a sink refuses a write), caught in the class or
  package that throws them. Functional interfaces on failing paths are Smalt's own, with exact clauses
  (`internal.io.IoSupplier<T, X>`, `IoFunction<T, R, X>`, `internal.function.CheckedSupplier`, `CheckedFunction`,
  `CheckedConsumer<..., X>`); `java.util.function` types take only bodies that cannot fail.
- **I/O and interrupts.** A source or sink failure is the `IOException` it is, never wrapped; a method that reads a
  `MediaSource`, writes a `MediaSink` or calls a SAM that does declares `IOException` and `InterruptedException`
  (Smalt's channel sources and sinks report `ClosedByInterruptException` as `InterruptedException`). A sink is
  committed by `finish()`; `close()` only releases, and the writer a sink is given to does neither. Every codec call
  (decode, poll, finish, encode and the codec-specific calls), every still-image encoder and decoder method and
  every in-memory entry point declares `InterruptedException` too, and throws it at the first unit boundary after
  the interrupt, the call having had no effect (the contract is in the codec interfaces and the core module doc).
  Creating a codec declares none: a video decoder constructor takes the parameter sets of the track's configuration
  (the AV1 sequence header and metadata) and reports corrupt ones, and leaves coded pictures it finds there, from the
  first on, to the first poll with output due, which decodes them before the packet;
  only desktop's JDK-SPI implementations turn an interrupt into `InterruptedIOException`. A broken bundled resource
  is an `InternalError`. Tests declare `throws Exception` and pass throwing lambdas through the test kit's `Throwing`.
  A call of a reader (`Demuxer`, `AudioReader`, `VideoReader`, `AnimationReader`, `PageReader`) that ended with
  `InterruptedException` had no effect: made again it returns what an uninterrupted run returns, and any other call
  works as if it had never been made. A reader keeps everything that moves while it reads in one nested state class
  (`internal.io.ReaderState`, with `copyFrom`; queued packets in a `Backlog`) and runs its calls through
  `internal.io.ReaderCalls`: `call` and `run` put the state back on an interrupt, `seek` on every failure and for every
  reader it drives, `move` serves the methods that cannot wait, `apart` keeps what a seek reads ahead into a queue that
  outlives it. `progress()` keeps what no caller can see (a page that was parsed into the queue, a packet of an inner
  reader held back), and what a caller can see of such work (events, date ranges, tracks found) enters the state only
  when the call ends; tables that only grow are cut back in `ReaderState.restored()`; `release` gives bytes of a
  forward-only source back once the call cannot be taken back. A step that changes a parser must not wait after its
  first change: codec work in it runs through `internal.task.Uninterruptible`. Every other field is final, or named with
  a reason in `ReaderStatesTest`, which finds forgotten ones by reflection (`testkit.io.ReaderStates`); `DemuxerAsserts`
  interrupts every sample at each source read and check (`testkit.io.InterruptedReaders.insist`).
  Sources keep the bytes they took when an interrupt ends a read: `MediaSource.of(Path)` opens its file again
  (`internal.io.ReopeningChannel`), and a spill file is read and written uninterruptibly. Only a channel the caller gave
  stays closed. A writer's own temporary file (a muxer spool) is an `internal.io.ScratchFile`, never a plain
  `FileChannel`, which an interrupt would close with the spooled bytes.
  A call of a writer (muxer, `AudioWriter`, `VideoWriter`, `AnimationWriter`, `PageWriter`, `TiffEncoder`,
  `PackageWriter`) that ended with `InterruptedException` had no effect: nothing of it counts as written, and the same
  call or another one may follow; the finished file equals that of an uninterrupted run. A sink write that ends so took
  nothing (the `MediaSink` contract). A writer over a sink writes through `internal.io.CallOutput` (generic code through
  `Output.of(CallOutput)`): `begin()` answers an interrupt before the call changes anything, then nothing waits; a write
  an interrupt stops and the rest of the call are owed, the call returns normally with the status set, and the next call
  hands them over first. `finish(body, undo)` gathers the body's bytes and hands them over at the end, taken back with
  the writer's undo when interrupted. Interruptible work (compression, coding) comes before `begin()`. A writer that
  codes a whole file in memory hands it over in one write and counts as finished only once it is taken. A package owes
  file operations instead (`container.packaging.OwedOutput`): its body is shielded, and the next call makes them first;
  its finish takes a checkpoint of the whole presentation (muxers through `container.internal.MuxerCheckpoints`, streams,
  subtitle decoders through `internal.subtitle.SubtitleCheckpoints`), gathers every operation and commits them with
  `OwedOutput.commit()`: what can be taken back first (created files deleted, appended files cut back), what replaces
  or deletes an earlier file last, completed once begun. A new muxer or stateful component a package drives needs a
  checkpoint that covers what its packets and its finish change.
  A writer that encodes (`AudioWriter`, `VideoWriter`) owes packets: a call hands over what earlier calls owe, then
  encodes as its one interruptible step (an encoder's `encode` has no effect when interrupted; a resampler is restored
  from its twin through `internal.codec.ResamplerStates`); a mux interrupted after that is owed, status set. Its
  `finish()` (decision 21) saves the encoder through `internal.codec.EncoderCheckpoints` and holds the muxer's output
  (`MuxerCheckpoints.hold`, `CallOutput.hold()`: the flush's packets are gathered and written with the muxer's finish
  in one commit), and restores both when interrupted; the packets earlier calls owe are handed over inside the hold, so
  they are taken back with it. So every encoder needs a checkpoint of all a flush changes (look-ahead, held pictures,
  rate control, references, queued packets; whole scratch-free state, restorable more than once, held by
  `testkit.EncoderCheckpointChecks`; a taker may first finish work the encoder defers to its next call, such as a
  pending reconstruction, and leaves counters that only grow, such as wavefront generations and picture identifiers;
  an encoder that is also the engine of an alpha stream saves its whole state, since the stream encodes in the
  finish; a buffer that later frames are kept from only while the per-call slot holds it, such as a reference picture,
  the previous frame's motion vectors or a first-pass analyzer's reconstruction, has its samples copied or is kept
  from reuse while the checkpoint lasts; a checkpoint never changes what the encoder codes, so it does not retain
  pooled pictures whose reuse the search can see, as AV1's stale samples, but records what each pooled picture held
  when first taken; an encoder that reconstructs through a decoder, as the H.264 extended engine, records the decoder
  too, `H264DecoderEngine.hold()`, which copies a frame only when it is reused; the writer releases a checkpoint once
  done with it, after a restore too), and an
  animation writer that lays out its file at the end finishes its encoders under their checkpoints, writes the file
  in one sink call and closes only after it; every muxer a writer can use a whole-state checkpoint (tables that only
  append are zero-filled past the saved count on restore, so the state compares equal); without them the finish is
  taken back only until the muxer took a part of it, then keeps its place.
  A one-shot write (remux, tag edit, transcode) cuts a seekable sink back with `internal.io.SinkRollback` when an
  interrupt ends it, and writes a file named by a `Path` beside it, moved over it once complete. Only an `IOException`
  leaves a writer unusable but for `close()`. `testkit.io.InterruptedWriters.assertAtomic` interrupts every sink call
  of a scenario before, in the middle and after it, repeats the call or makes another, and compares the bytes and, after
  an interrupted `finish()`, the writer's state by reflection (a failure names the changed fields as `Type.field`,
  the form of a scenario's caches); muxers get it in `MuxerInterruptTest`, the image writers
  of a module in `ImageWriterInterruptTest`, one-shots in `OneShotInterruptTest`.
- **Memory has no transport.** Bytes already in memory are an `io.MemoryMediaSource` (what `MediaSource.of(byte[] |
  ByteBuffer | MemorySegment)` returns), whose reads neither fail nor wait. A parser that a source and memory both feed
  is written once, generic over `internal.io.Input<X, Y, E>` (`X` a failed read, `Y` an interrupted wait, `E` an exact
  read past the end): `<X extends Exception, Y extends Exception> T parse(Input<X, Y, ?> in) throws X, <media>, Y`, with
  `SourceReader<X, Y>` for buffered reads and `internal.io.Output<X, Y>` for the writing side; over memory `X` and `Y`
  are `RuntimeException` and a read past the end is `MediaException.Malformed`. Generic code cannot `catch
  (EOFException)`: a parser that tolerates a short input tests what `readAvailable` returned. Every entry point that
  reads its whole input within the call has an in-memory form that never declares `IOException` and declares
  `InterruptedException` (a sniffer that reads a bounded prefix, such as `Containers.detect`, does not): a `byte[]`
  method on a registry (`Images`, `Media.probe`, `TagEditor`, `Containers.detect`), a `MemoryMediaSource` overload on a
  codec class, and the `MemoryMediaSource` methods of the `ImageCodecProvider` SPI, which a provider implements (its
  `MediaSource` methods default to them). Openers of readers that keep reading after they return (demuxers,
  `AudioReader`, `VideoReader`, animation and page readers) have none. Components that stay typed on
  `MediaSource`/`MediaSink` (demuxers, muxers, the tag editors built on them) run under an in-memory entry point at
  exactly one `internal.io.InMemory.run` boundary per entry point (or `Input.throughSource`), which makes `EOFException`
  `Malformed` and any other `IOException` an `AssertionError`, and lets `InterruptedException` through; a format that
  does I/O of its own (HLS, DASH, HEIF data references) is refused from memory with `MediaException.Unsupported` before
  it reaches the boundary. A test of an in-memory form calls it from a helper whose `throws` clause names only
  `MediaException` and `InterruptedException`, compares it with the `MediaSource` form (a source whose static type is
  `MediaSource`, so that the source overload is chosen) and cuts the input short. Every in-memory form, and every method
  that opens or reads a whole source, checks the interrupt status at its start (`InMemory.run` does it for its callers,
  `ParallelBands.checkStop()` elsewhere), so that an interrupted thread gets `InterruptedException` from a source that
  never waits too; `MemoryInterruptContractTest` lists them.
- **Capture failures.** A device failure is a `CaptureException` (`capture.exception`), never a `MediaException`, and
  neither family is the cause of the other. A failed OS call goes through its library's classifier (`Com.failure`,
  `Posix.failure`, `Alsa.failure`, `Pulse.failure`, `CoreAudio.failure`, `NsError.toException`), which turns the codes
  that name a missing, busy or forbidden device into that leaf and keeps the rest as `DeviceFailure(operation, code)`.
  A capture thread hands whatever ended it to its session (`PumpThread.failOpen`, `fail(Throwable)`), which rethrows it
  as its own type; a method that waits for a device or a permission prompt propagates `InterruptedException`.

## Documentation

A comment states the contract and whatever the signature does not show; it never retells the code in words.
This follows the JDK's own practice (the OpenJDK sources, Oracle's "How to Write Doc Comments"); where a rule
is a house rule, it says so.

### 1. What gets a comment

| Member | Rule |
|---|---|
| Public or protected, in an exported package | Required, with every applicable `@param`, `@return` and `@throws`. |
| Top-level type in any package | Required. For an internal type, one sentence is enough. |
| Package-private, private, or in an `internal` package | Optional, 1-3 lines. Write one only for a unit, range, sentinel, ownership rule, unchecked precondition, invariant or upstream name. |
| Override that keeps the parent contract | None, except carried `@throws` (section 6). |
| `equals`/`hashCode`/`toString` | None, unless the contract is narrowed (equality is not field-wise). |
| Private or enum constructor; backing field of a documented accessor; Builder field; record accessor | None. |
| Exported package | `package-info.java` carrying the policy sentences of section 4. |
| Module | `module-info.java` (section 8). |

### 2. Summary sentence

- One standalone sentence, third person, present tense, ending with a period. It is what the index shows.
- Methods start with a verb phrase ("Decodes", "Returns"). Types, fields and constants start with a noun phrase
  ("A frame of planar YUV samples."). Exception types start "Signals ..." (as `IOException` does). Constructors
  start "Constructs"; factory methods start "Returns" or, when they open a resource, "Creates".
- It adds something beyond the name: "Sets the speed." is not enough; say what the speed trades off.
- Overloads say how they differ ("Decodes into 16-bit samples, soft-clipped into range.").
- A pure accessor uses `{@return ...}`. Never write `Returns X.` followed by `@return X`.
- House rules: write "for example" and "that is", never "e.g." or "i.e." (their period can end the summary
  early); American spelling ("color", "license", "behavior", "canceling") to match the identifiers.

### 3. Body: contract only

- State what a caller can rely on: results for edge inputs, sentinels, blocking, side effects, ownership and
  buffer lifetime, required caller buffer sizes, idempotence, determinism ("the output does not depend on the
  thread count"), and what is left unspecified. List special cases (`<ul>`, a formula or a `{@snippet}`); do
  not walk through the algorithm.
- Cost: state complexity and cost relative to sibling options ("the most expensive mode", "linear in the track
  length"). Leave out measured numbers: benchmarks, timings, test clips, BD-rate or PSNR deltas.
- Leave out internal buffer sizes, read-ahead windows, cache and scan thresholds, lane layouts, scheduling and
  helper-thread mechanics. If a maintainer needs one, it goes in `@implNote`.
- No history ("started as", "previously", "now handles"), no rejected alternatives, no comparison with other
  encoders, no reference to a consumer of Smalt.
- Another library's behavior never stands in for the rule ("as libtiff does"); state the rule. A type may make
  one verifiable compatibility promise in its body ("Decoded planes are bit-identical to libjpeg-turbo's
  `djpeg -dct int`."). A bit-exactness guarantee is contract, so it goes here, not in `@implNote`.
- An exported doc never links or names an internal or package-private type, and never names an upstream
  function. Upstream function names are allowed on non-exported members only, in parentheses in the summary
  (`({@code silk_noise_shape_quantizer_del_dec})`).
- Do not restate what the member summary table shows. Do document what each case, constant or record component
  means.

### 4. Policy sentences (stated once, never per member)

- **Null** (`java/time/package-info.java`, in every exported `package-info.java`): "Unless otherwise noted,
  passing a null argument to a constructor or method in any class or interface in this package will cause a
  `NullPointerException` to be thrown. The `@param` definition summarizes the null behavior; `@throws
  NullPointerException` is not documented on each method. Methods that take an object and return a boolean
  return `false` for null." Members then document only nullable parameters ("or `{@code null}` for none").
  Write `@throws NullPointerException` only when null is rejected inside a container argument (an array or list
  element) or when a parameter documented as nullable is rejected in some state.
- **Thread safety**, one class-body sentence in a fixed form: "Instances are immutable and thread-safe." /
  "Instances are not thread-safe." / "This class is thread-safe." No reasons in terms of fields. Stateless enums
  say nothing. (`java.time` puts this in `@implSpec`; Smalt keeps it in the body because it is a caller
  guarantee.)
- **Evolution of enums and sealed types:** closed by default; new constants or permitted subtypes come only in a
  major release, so callers may switch exhaustively. A type that may grow in a minor release says so in its
  class doc, in exactly this form: "This enum may gain constants in later releases; a `switch` over it needs a
  `default` branch." (or "This sealed type may gain subtypes ..."). Do not list permitted subtypes in prose
  except to say what each case means.
- **Unchecked internals:** a hot-path internal class says once: "Arguments are not checked; values outside the
  documented ranges give unspecified results."
- **Shared concepts** are defined in one place and linked: the threading model and `smalt.threads` in the core module
  doc and `MediaRuntime`; the Vector API kernel rules in `internal.simd.Simd`; 8-bit narrowing in `ImageOps.toEightBit`;
  the format lists in the module READMEs (`<module>/README.md`, Formats). A class writes one sentence and a link. Long
  matrices and conversion tables go in `package-info` or `doc-files/`.

### 5. Tags

- Order: `@apiNote`, `@implSpec`, `@implNote`, `@param`, `@return`, `@throws`, `@see`. One blank line before the
  first tag. Tag text starts on the tag line; continuation lines are flush with ` * `. No column padding in new
  code; remove existing padding in any paragraph you edit.
- `@apiNote` (public API only): non-normative guidance: when to prefer an alternative, usage examples, the
  rationale for a surprising default, generic interop advice. Never a guarantee, never a versioned third-party
  bug.
- `@implSpec`: the behavior of a method body that subclasses inherit: every `default` method ("The default
  implementation returns `false`.") and every overridable concrete method. Obligations on implementers of an
  abstract method (SPI and kernel interfaces) go in the body as "Implementations must ..." (as
  `Comparable.compareTo` does).
- `@implNote`: starts "This implementation ...". A non-obvious choice a maintainer might otherwise "fix", a
  deliberate divergence from upstream, or a constant's origin ("This implementation rounds at 30/128 where
  libvpx rounds at 48/128, chosen by measurement."). Not a design document; aim for 3 sentences or fewer.
- `@param`: a lowercase noun phrase, no final period, giving the role plus any unit, range, sentinel, ownership
  or in/out rule (`@param bits the field width, from 0 to 32`). "`@param filter the filter`" is banned.
  `@param <T>` on every public generic.
- `@return`: a noun phrase that includes special values (`the frame, valid until the next call, or
  {@code null} once the session is closed`).
- `@throws`: an "if" clause stating the caller-visible condition. House order (the JDK has none): NPE (only as
  section 4 allows), `IllegalArgumentException`, `IllegalStateException`, `IndexOutOfBoundsException`,
  `UnsupportedOperationException`, then `IOException`, the `MediaException` categories (`Malformed`, `Unsupported`,
  `MissingKey`, `LimitExceeded`, `CapacityExceeded`, `TargetUnreachable`), `CaptureException`,
  `InterruptedException`. Public and SPI methods name these categories, never the leaves
  `Unsupported.MissingProvider` and `Unsupported.Feature`. In `capture` the family is `CaptureException` in place of
  `MediaException`: the root, then the leaves worth naming (`DeviceUnavailable`, `DeviceBusy`, `AccessDenied`,
  `Unsupported`, `DeviceFailure`), then `InterruptedException`. Standard sentences:
  `@throws IOException if reading the source fails` (or `writing the sink fails`) and
  `@throws InterruptedException if the thread is interrupted`, for an operation that decodes, encodes or reads a whole
  source, since it also stops while it computes; `... while it waits for the source` (sink, device) only where a wait
  is all an interrupt ends (a muxer, an implementation of `MediaSource` or `MediaSink`, a sniffer, a capture device).
  A clause that declares a family root documents the categories it expects first and the root last, as the general
  condition (`@throws MediaException if the content cannot be handled for another reason`). A comment that documents
  any exception documents every checked exception of the clause, with the type the clause names (an internal method
  that declares `Unsupported.Feature` documents `Unsupported.Feature`); the exported API always does, and so does a
  type variable (`@throws X if reading the input fails`). The condition is an "if" clause (or one with "when",
  "while", "unless", "once" or "always"), `{@inheritDoc}`, or "as" and a link to the member whose conditions apply.
  Never an implementation-tied exception (`ArrayIndexOutOfBoundsException`).
- Licensing is not a tag. A ported file carries a `/* */` header above `package`, which the doclet does not
  render, and an entry in `THIRD-PARTY-NOTICES` shipped in each jar's `META-INF`:
  `/* Ports vo-amrwbenc 0.1.3 (voAMRWBEnc.c). Copyright VisualOn; Apache License 2.0. Modified for Smalt. */`

### 6. Overrides, twins and SPI providers

- Contract unchanged: no comment. Since JDK 21 the doclet inherits a `@throws` only for an exception named in the
  override's own `throws` clause, by exact type. An override of a method documenting `MediaException` subtypes
  therefore writes `/** @throws MediaException.Malformed {@inheritDoc} ... */`, one line per subtype, and nothing
  else.
- Contract gains a fact: `{@inheritDoc}`, then the added sentence or tag.
- Contract diverges (stricter precondition, other null or return semantics): write the comment from scratch.
- Never copy a parent's `@implSpec` or `@implNote`; write a new one only about the overriding implementation.
- Scalar and vector twins: the interface carries the contract; the scalar class doc says it is the reference
  implementation; the vector class doc is one sentence plus links; neither writes per-method docs.
- SPI providers registered with `ServiceLoader`: one sentence plus the `@provides` entry in the module doc. The
  provider interface states the no-argument constructor requirement and whether implementations must be
  thread-safe.

### 7. `{@code}`, `{@link}`, `{@value}`, `{@snippet}`, tables

- `{@code}` for identifiers, keywords and expressions (`{@code null}`, `{@code index < 0}`). Plain text for
  numbers in prose.
- `{@link}` the first useful mention of a name in each comment; later mentions use `{@code}`. Do not link
  `String`, `Object`, boxed primitives or `Math`. Use the simple name when the type is imported; otherwise a
  fully qualified link with a short label. Never add an import only for javadoc. Refer to all overloads as
  `{@code decode}`, or link the primary overload. `{@linkplain Comparable natural ordering}` links a phrase.
- `{@value}` instead of retyping a constant's value.
- `{@snippet}` (never `<pre>`) for usage examples, C struct layouts, bit-field formats and invariants as code.
- Tables: `<table class="striped">` with a `<caption>` and `<th scope="col">` header cells.
- ASCII only. Lines at most 120 characters; when an edit pushes a line over, reflow only the affected lines.

### 8. Modules, records, constants, options, exceptions, generated code

- **Module doc** (`module-info.java`): what the module contains, launch requirements stated once
  (`--add-modules jdk.incubator.vector`, capture's `--enable-native-access`), and `@uses`/`@provides` for the
  codec SPIs.
- **Records:** `@param` per component in the record comment, with unit, range and sentinel. Document a compact
  constructor only for its `@throws`.
- **Enum constants and constants:** one noun phrase carrying the identifying fact (wire code, magic bytes, spec
  name): `JPEG (JFIF, EXIF, Adobe), magic {@code FF D8 FF}.`
- **Options:** options types are immutable and built only through their Builder (no `withX` copy methods). This
  builders-only rule covers configuration types (options, settings, requests); immutable value types (for
  example `ColorInfo`, `Packet`, `SubtitleCue`, `ExifData`, `XmpPacket`, `IptcData`) keep their
  `withX` methods and get no Builder. The accessor is the only place that states a setting's meaning, range and
  default. The class doc is "Holds the settings of a `{@link X}`. Instances are immutable and thread-safe;
  create them with `{@link #builder()}` or a preset such as `{@link #defaults()}`." and does not list the
  settings. `toBuilder()`: "Returns a builder initialized with these options." Builder setter: "Sets the X; see
  `{@link Options#x()}`." with `@param x the value`, `@return this builder`; the Builder class doc states once
  when values are validated, and `build()` carries the validation `@throws` (the one other place a range
  appears).
- **Exceptions** are `Serializable`: they hold no fields beyond `Throwable`'s, or document each with `@serial`.
  The module doc states once that serialized forms are not compatible across releases.
- **Generated code:** generated sources say "Generated from `tools/codegen/<x>`; edit the template." A template that
  emits public types emits section-1-compliant docs, because doclint checks them like hand-written code.

### 9. Inline comments and tests

- Default none. Write one only for a hidden constraint, a numeric-constant origin, a workaround, or a lane or bit
  trick at the statement that performs it. Loop mechanics go at the loop, not in the method doc. A longer
  maintainer note goes in one `/* ... */` block in the class body.
- `// TODO:` marks a missing feature, `// FIXME:` known-wrong behavior. No section dividers.
- Tests use `@DisplayName` and `@Nested`; no javadoc beyond an optional one-paragraph class note.

### 10. Examples

**Public method** (`AudioReader.seek`):
```
Positions the reader so that the next {@link #read()} starts at the sample presented at {@code micros}.

<p>From {@code micros} on, the output equals a decode from the start of the track, except that Opus output is
not sample-exact and AAC noise-substituted bands may differ. A time before zero seeks to the start; a time at or
past the end makes the next {@code read()} return {@code null}.

@implNote This implementation pre-rolls by {@link AudioStreamDecoder.Timing#prerollMicros()} and decodes from
the start of the track when container timestamps are coarser than a sample.
@param micros the presentation time, in microseconds
@throws UnsupportedOperationException if the container cannot seek ({@link #isSeekable()} is {@code false})
@throws IOException if reading the source fails
@throws MediaException.Malformed if the index needed to seek is corrupt
@throws InterruptedException if the thread is interrupted
```

**Options** (`MatroskaMuxerOptions`): accessor and Builder setter.
```
{@return the largest cluster size in bytes, at least 4096; {@link #DEFAULT_MAX_CLUSTER_BYTES} by default}

Sets the largest cluster size; see {@link MatroskaMuxerOptions#maxClusterBytes()}.
@param bytes the value
@return this builder
```

**Internal kernel** (`VectorH264Dsp`, replacing 15 to 25 lines of JIT notes repeated in 22 classes):
```
Implements {@link H264Dsp} with the Vector API; the output equals {@link ScalarH264Dsp} sample for sample.

@implNote This implementation follows the kernel rules of {@link Simd}; vertical edge filters transpose,
filter and write back in separate methods to stay under the JIT node budget.
```

**Override** (`GifAnimationReader.close`):
```
{@inheritDoc}
<p>The source is not closed. May block until a read-ahead already running on a helper thread finishes.
```


### 11. Enforcement

- **Javadoc tool** (`-Pjavadoc-check`, CI job `javadoc`). `mvn -Pjavadoc-check compile javadoc:javadoc-no-fork` runs
  doclint `reference` on every member, private included, and fails on a `{@link}`, `@see`, `@param` or `@throws` that
  does not resolve. `javadoc:javadoc-no-fork@doclint-all` runs doclint `all` (missing comments and tags included) at
  protected visibility; the javadoc tool documents only unqualified-exported packages, so it covers the exported API and
  never the `internal` packages. That run never fails the build: the comment lint gates its warnings with the baseline.
  A third run, bound to `compile` in the profile (`throws-agreement`), runs kernel-lint's `ThrowsDoclet` over every
  module, private members and internal packages included, and fails the build when a `@throws` tag and the `throws`
  clause disagree: a checked exception of the clause without its tag (in the exported API, and in any comment that
  documents an exception), a tag of a checked exception the clause does not declare, or a tag without a condition
  (section 5). The profile first deletes the plugin's record of its previous run, which would otherwise skip a module
  whose sources changed only in content. The sign profile builds the javadoc jars with `all,-missing` and fails on
  errors.
- **Comment lint** (`tools/lint/doclint.py`, CI job `lint`), over every `*/src/main/java` file:
  - `@param x the x` (a parameter described by its own name);
  - a `Returns X.` summary followed by `@return X`;
  - non-ASCII characters in comments;
  - comment lines over 120 characters;
  - an `@implNote` not starting "This implementation";
  - history phrases (`started as`, `now handles`, `originally`, and `previously` as a sentence adverb);
  - `e.g.` and `i.e.` in comments;
  - `<pre>` in comments;
  - a dangling doc comment (one followed by another doc comment);
  - a package named in `tools/notices` with no file carrying a `/* Ports ... */` header;
  - in the code (comments and literals left out), the catches of `InterruptedException` (but not one whose last
    statement rethrows the caught exception: a call that undoes its effects before it reports the interrupt),
    `RuntimeException`, `Throwable` and `Exception` (alternatives of a multi-catch included), and
    `throw new IllegalArgumentException` or `IllegalStateException` in an `internal` package other than
    `internal.check`; their baseline is the audited set of sites after the exception migration, so a new one is
    fixed, not accepted (a computation that declares `InterruptedException` on a path where it cannot be interrupted
    runs through `internal.task.Uninterruptible.call`, `run` or `runAll`; a call that owes what an interrupt stops
    runs the step through `Uninterruptible.attempt`, `attemptAll`, `interruptedDuring`, `interruption` or
    `complete`; a step taken back when the work after it fails is a `try`/`finally` with a completion flag, or
    `internal.io.Undo` as a try-with-resources resource when the take-back can fail and must not hide the failure;
    internal code makes the argument and state failures of a public operation with `Checks.invalidArgument` and
    `invalidState`, and throws `AssertionError` for a state only a bug reaches);
  - with `--javadoc-log <log of the doclint-all run>`, every doclint warning or error of the exported API.
- **Baseline.** `tools/lint/baseline.tsv` lists the accepted findings per rule and file. The lint fails when a file
  has more findings of a rule than the baseline allows; `python tools/lint/doclint.py --update` lowers the counts
  after a fix and refuses to raise any, and CI fails a pull request whose baseline grew (`--shrink-only`). A
  change never adds entries, and a change that edits a file removes that file's entries.
- **javac** (`-Xlint:dangling-doc-comments,exports` in the parent pom) warns about doc comments the doclet would
  drop and about exported API that names a type its module does not export.
- Review only (not mechanically checkable): the summary adds something beyond the name; the body holds only
  contract; first-useful-mention linking; `@implNote` length; tag classification (`@apiNote`, `@implSpec`,
  `@implNote`).
