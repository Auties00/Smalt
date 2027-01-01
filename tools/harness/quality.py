#!/usr/bin/env python3
"""Shows what the last run of the quality check measured, and records it; see README.md."""

import argparse
import collections
import json
import pathlib
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]

RESULTS = ROOT / "target" / "harness" / "results.jsonl"

RECORDED = ROOT / "tools" / "harness" / "quality.tsv"

# What the comparison of a curve with its recorded, rounded points may differ by
ROUNDING = 0.02

# The measures the table shows: larger is worse, zero is as good as the reference
COLUMNS = {
    "video": ["gap.psnr", "gap.ssim", "gap.yuv"],
    "still": ["gap.psnr", "gap.ssimulacra2"],
    "bitrate": ["part", "unspent"],
    "audio": ["gap.nmr", "gap.spectrum", "gap.disturbed", "gap.echo", "level", "level.rate", "bandwidth.less"],
    "lossless": ["larger"],
}


def results(paths):
    rows = {}
    for path in paths or [RESULTS]:
        if not path.is_file():
            sys.exit(f"no {path}: run tools/harness/harness.py run --check quality first")
        with open(path, encoding="utf-8") as lines:
            rows.update((row["input"], row) for row in map(json.loads, lines) if row.get("check") == "quality"
                        and "verdict" in row)
    return list(rows.values())


def table(rows):
    """Prints a table in Markdown for each operation: a line for each encoder, a column for each kind of content."""
    groups = collections.defaultdict(dict)
    for row in rows:
        operation, name = row["input"].split(":", 1)
        encoder, content = name.rsplit("/", 1)
        groups[operation].setdefault(encoder, {})[content] = row
    for operation, measures in COLUMNS.items():
        encoders = groups.get(operation, {})
        for measure in measures if encoders else []:
            contents = list(dict.fromkeys(content for cases in encoders.values() for content in cases))
            print(f"\n**{operation}, {measure}**\n")
            print("| Encoder | " + " | ".join(contents) + " | Mean | Limit in force |")
            print("|---" * (len(contents) + 3) + "|")
            for encoder, cases in sorted(encoders.items()):
                values = {content: row["details"]["measures"].get(measure) for content, row in cases.items()}
                known = [value for value in values.values() if value is not None]
                limits = {row["details"]["measures"].get(measure + ".limit") for row in cases.values()} - {None}
                print(f"| {encoder} | " + " | ".join(cell(values.get(content)) for content in contents)
                      + f" | {cell(sum(known) / len(known) if known else None)}"
                      + f" | {', '.join(f'{limit:g}' for limit in sorted(limits))} |")


def cell(value):
    return "-" if value is None else f"{value:+.2f}" if abs(value) < 10 else f"{value:+.0f}"


def record(rows, accept):
    """Writes the curves of the last run to the recorded ones. A curve that got worse needs --accept-loss."""
    header = [line for line in RECORDED.read_text(encoding="utf-8").splitlines() if line.startswith("#")]
    recorded = dict(line.split("\t", 1) for line in RECORDED.read_text(encoding="utf-8").splitlines()
                    if line and not line.startswith("#"))
    # any loss, also one the rules allow: many small ones would add up
    lost = [row["input"] for row in rows if any(name.startswith("loss.") and not name.endswith((".limit", ".approved"))
                                                and value > ROUNDING
                                                for name, value in row["details"]["measures"].items())]
    if lost and not accept:
        sys.exit("worse than recorded: " + ", ".join(lost) + "\n--accept-loss records them all the same")
    changed = 0
    for row in rows:
        measures = row["details"]["measures"]
        if "points" not in measures or row["verdict"] == "error":
            continue
        gaps = " ".join(f"{measures['gap.' + metric]:+.2f}" for metric in measures["metrics"])
        dip = f"{max(0, measures['dips'][0]):.4g}" if "dips" in measures else "-"
        points = " ".join(":".join(f"{value:.10g}" for value in point) for point in measures["points"])
        line = "\t".join([",".join(measures["metrics"]), gaps, points, dip])
        changed += recorded.get(row["input"]) != line
        recorded[row["input"]] = line
    with open(RECORDED, "w", encoding="utf-8", newline="\n") as out:
        out.writelines(line + "\n" for line in header)
        out.writelines(f"{case}\t{line}\n" for case, line in sorted(recorded.items()))
    print(f"{changed} rows changed in {RECORDED}")


def main():
    # a console or a file of another encoding, as on Windows, must neither end the run nor lose a letter
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("table", help="print the gaps to the reference encoders of the last run")
    recorder = commands.add_parser("record", help="record the curves of the last run")
    recorder.add_argument("--accept-loss", action="store_true", help="record curves that are worse, too")
    for command in commands.choices.values():
        command.add_argument("results", nargs="*", type=pathlib.Path,
                             help="the results of several shards; those of the last run by default")
    arguments = parser.parse_args()
    if arguments.command == "table":
        table(results(arguments.results))
    else:
        record(results(arguments.results), arguments.accept_loss)


if __name__ == "__main__":
    main()
