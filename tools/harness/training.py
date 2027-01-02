#!/usr/bin/env python3
"""Writes tools/harness/training.tsv from reports of --check training.

Usage: training.py REPORT.jsonl...

An answer of Smalt to a workload gets its value only when every one of its kinds was shown to be right by an outside tool in the same
run (the measure "proven" of output-files). All others are written as open, with what they are. The reports have to hold output and
output-files of the same families. Rows of workloads that are not in the reports stay as they are, and a row whose proof was added by
hand ("by hand:") keeps its value while the answer is the same.
"""
import json
import pathlib
import sys

TABLE = pathlib.Path(__file__).resolve().parent / 'training.tsv'


def read(reports):
    answers, kinds, proven, unlike = {}, {}, {}, set()
    for report in reports:
        for line in open(report, encoding='utf-8'):
            case = json.loads(line)
            if 'input' not in case or not case['input'].startswith('output'):
                continue
            measures = case['details'].get('measures', {})
            proven.update(measures.get('proven', {}))
            for name, value in measures.items():
                if name.startswith('answers.'):
                    places = answers.setdefault(name[8:], {})
                    # an answer that is another one on another machine is no answer to hold Smalt to
                    unlike.update((name[8:], place) for place, answer in value.items() if places.setdefault(place, answer) != answer)
                elif name.startswith('kinds.'):
                    kinds[name[6:]] = value
    return answers, kinds, proven, unlike


def rows(answers, kinds, proven, unlike, old):
    for workload, places in sorted(answers.items()):
        for place, answer in sorted(places.items()):
            if (workload, place) in unlike:
                yield workload, place, 'open', 'it differs from machine to machine'
                continue
            before = old.get((workload, place))
            if before and before[1].startswith('by hand:') and before[0] == answer:
                yield workload, place, answer, before[1]
                continue
            found = kinds.get(workload, {}).get(place, 'many').split()
            if found and all(kind in proven for kind in found):
                yield workload, place, answer, '; '.join(sorted({proven[kind] for kind in found}))
            else:
                yield workload, place, 'open', 'nothing outside Smalt was asked about it'


def main(reports):
    lines = TABLE.read_text(encoding='utf-8').splitlines()
    head = [line for line in lines if line.startswith('#')]
    old = {}
    for line in lines:
        if line and not line.startswith('#'):
            workload, place, answer, proof = line.split('\t')
            old[workload, place] = (answer, proof)
    answers, kinds, proven, unlike = read(reports)
    table = {key: value for key, value in old.items() if key[0] not in answers}
    for workload, place, answer, proof in rows(answers, kinds, proven, unlike, old):
        table[workload, place] = (answer, proof)
    TABLE.write_text('\n'.join(head + ['\t'.join(key + value) for key, value in sorted(table.items())]) + '\n', encoding='utf-8',
                     newline='\n')
    shown = sum(value[0] != 'open' for value in table.values())
    print(f'{len(table)} answers, {shown} shown to be right, {len(table) - shown} open')


if __name__ == '__main__':
    main(sys.argv[1:])
