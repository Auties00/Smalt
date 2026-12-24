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

## What is stable

Other checks build on the package `testkit.harness` in core's tests.

| Stable | May still change |
|---|---|
| `Check.of`, `Check.cases`, `Case`; `CaseRun.expect`, `atMost`, `measure`, `judge`, `judgeJson` | the contents of `Samples` and `Stills`: rows are added, and an id stays once a report has used it |
| `Recipe` and `Corpus.file` | `Meter` and `PacketTable`: methods are added |
| the keys and verdicts of the report, the columns of `differences.tsv` | the text `harness.py` prints |
| the tags `harness` and `harness-<check>`, the `smalt.harness.*` properties | |
