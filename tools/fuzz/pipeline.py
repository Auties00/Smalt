#!/usr/bin/env python3
"""The parts of the fuzzing run of every commit (.github/workflows/fuzz.yml) that are not fuzzing: which machine fuzzes
which target, the corpus one run leaves to the next, and whether every target was fuzzed.

Commands:
  plan --out FILE [--jobs J] [--time S] [--limit MINUTES] [--times FILE]...
        spreads every target over as few machines as finish within the limit, each fuzzing J targets at a time, and
        writes the plan. The time of a target is what the last run measured, else what times.tsv holds
  unpack --corpus DIR --plan FILE --shard NAME
        puts the corpus of the targets of a shard where fuzz.py looks for it, and writes the list of them for --select
  collect --plan FILE --shard NAME --out DIR
        gathers what a shard leaves behind: the corpus, the measurements, the findings and the logs
  fetch --out DIR
        puts together what the earlier runs left (the artifacts fuzz-corpus-<attempt> of the default branch). Every corpus
        names those it was made from; all that no other one was made from are taken, so that of two runs at the same
        time neither is lost, whichever ends first. Needs gh, GITHUB_REPOSITORY and GH_TOKEN with actions: read
  merge --previous DIR --shards DIR --plan FILE --out DIR
        makes the corpus of the next run: of a target that was pruned, what the pruning kept; of one whose shard failed,
        what there was and what was found
  verify --plan FILE --shards DIR
        fails unless every target of the plan was fuzzed for its whole time and found nothing, and says so on the page
"""
import argparse
import csv
import hashlib
import io
import json
import math
import os
import re
import shutil
import subprocess
import sys
import tarfile
import zipfile
from pathlib import Path

import fuzz

TIMES_FILE = Path(__file__).resolve().parent / 'times.tsv'
# The minutes a machine needs before it fuzzes and after it: the tools, the test data, the build, the upload.
OVERHEAD_MINUTES = 25
# What a target takes beside its measured times: writing its report and, where it found something, shrinking it.
MARGIN_SECONDS = 60
# The times of a target nothing was measured of: more than nine in ten take.
UNKNOWN = {'startup': 60.0, 'replay': 180.0, 'prune': 240.0}
# GitHub ends a job after six hours.
LONGEST_MINUTES = 350


def read_times(files):
    """Returns the seconds of start-up, replay and pruning by target; a later file wins over an earlier one."""
    times = {}
    for file in files:
        if Path(file).is_file():
            with open(file, encoding='utf-8', newline='') as source:
                rows = csv.DictReader((line for line in source if not line.startswith('#')), delimiter='\t')
                for row in rows:
                    times[row['target']] = {name: float(row.get(name) or UNKNOWN[name]) for name in UNKNOWN}
    return times


def seconds(target, times, duration):
    return duration + MARGIN_SECONDS + sum(times.get(target, UNKNOWN).values())


def spread(targets, times, duration, lanes):
    """Returns the targets of each lane, the longest first, each given to the lane with the least so far."""
    chosen = [[] for _ in range(lanes)]
    loads = [0.0] * lanes
    for target in sorted(targets, key=lambda name: (-seconds(name, times, duration), name)):
        lane = loads.index(min(loads))
        chosen[lane].append(target)
        loads[lane] += seconds(target, times, duration)
    return chosen, loads


def plan(targets, times, duration, jobs, limit):
    """Returns the shards, as few as keep each within the limit in minutes."""
    if not targets:
        sys.exit('no target to plan')
    if duration <= 0:
        sys.exit(f'{duration} s are no time to fuzz')
    longest = max(seconds(target, times, duration) for target in targets)
    room = (limit - OVERHEAD_MINUTES) * 60
    if longest > room:
        sys.exit(f'a target takes {longest / 60:.0f} minutes, more than the limit leaves')
    machines = max(1, math.ceil(sum(seconds(t, times, duration) for t in targets) / room / jobs))
    while True:
        lanes, loads = spread(targets, times, duration, machines * jobs)
        if max(loads) <= room:
            break
        machines += 1
    # the longest lanes together with the shortest would not change the time of a run, so they stay in order
    shards = []
    for machine in range(machines):
        own = [target for index in range(machine * jobs, machine * jobs + jobs) for target in lanes[index]]
        own.sort(key=lambda name: (-seconds(name, times, duration), name))
        minutes = max(loads[machine * jobs:machine * jobs + jobs]) / 60 + OVERHEAD_MINUTES
        shards.append({'name': f'{machine + 1:02}', 'minutes': round(minutes), 'targets': own,
                       'structured': any(name.startswith(fuzz.STRUCTURED + ':') for name in own)})
    return {'time': duration, 'jobs': jobs, 'shards': shards}


def shard(plan_file, name):
    chosen = [entry for entry in json.loads(Path(plan_file).read_text(encoding='utf-8'))['shards']
              if entry['name'] == name]
    if not chosen:
        sys.exit(f'the plan has no shard {name}')
    return chosen[0]


def by_name():
    return {target.name: target for target in fuzz.discover()}


def pack(directory, archive):
    with tarfile.open(archive, 'w:gz', compresslevel=6) as tar:
        for path in sorted(Path(directory).rglob('*')):
            if path.is_file():
                tar.add(path, path.relative_to(directory).as_posix())


def unpack(corpus, plan_file, name):
    entry, targets = shard(plan_file, name), by_name()
    archive = Path(corpus) / 'corpus.tar.gz' if corpus else None
    slugs = {targets[target].slug: targets[target] for target in entry['targets']}
    count = 0
    for target in slugs.values():
        (target.work / 'corpus').mkdir(parents=True, exist_ok=True)
    if archive and archive.is_file():
        with tarfile.open(archive) as tar:
            for member in tar:
                parts = member.name.split('/')
                if member.isfile() and len(parts) == 2 and parts[0] in slugs and '..' not in parts:
                    target = slugs[parts[0]]
                    if member.size <= target.max_len:
                        (target.work / 'corpus' / Path(parts[1]).name).write_bytes(tar.extractfile(member).read())
                        count += 1
    else:
        print('::warning title=Fuzzing::no corpus of an earlier run: every target starts from its seeds')
    selection = fuzz.WORK / 'shard.txt'
    selection.write_text('\n'.join(entry['targets']) + '\n', encoding='utf-8')
    print(f'{count} inputs for {len(slugs)} targets')


def collect(plan_file, name, out):
    entry, targets, out = shard(plan_file, name), by_name(), Path(out)
    corpora = out / 'corpora'
    for target in (targets[name] for name in entry['targets']):
        source = target.work / 'corpus'
        if source.is_dir():
            shutil.copytree(source, corpora / target.slug)
        for part in ('findings', 'descriptions', 'structured'):
            if (target.work / part).is_dir() and any((target.work / part).iterdir()):
                shutil.copytree(target.work / part, out / 'results' / target.slug / part)
        for log in ('fuzz.log', 'shrink.log', 'pruned'):
            if (target.work / log).is_file():
                (out / 'results' / target.slug).mkdir(parents=True, exist_ok=True)
                shutil.copyfile(target.work / log, out / 'results' / target.slug / log)
    corpora.mkdir(parents=True, exist_ok=True)
    pack(corpora, out / 'corpus.tar.gz')
    shutil.rmtree(corpora)
    if (fuzz.WORK / 'report.tsv').is_file():
        shutil.copyfile(fuzz.WORK / 'report.tsv', out / 'report.tsv')


def rows(shards):
    """Returns the measurements of all shards by target."""
    found = {}
    for file in sorted(Path(shards).glob('*/report.tsv')):
        with open(file, encoding='utf-8', newline='') as source:
            for row in csv.DictReader(source, delimiter='\t'):
                found[row['target']] = row
    return found


def add(archive, out, wanted):
    """Adds the inputs of the wanted targets of an archive under the names of their contents, so that none is lost."""
    if not Path(archive).is_file():
        return 0
    added = 0
    with tarfile.open(archive) as tar:
        for member in tar:
            parts = member.name.split('/')
            if member.isfile() and len(parts) == 2 and wanted(parts[0]):
                data = tar.extractfile(member).read()
                target = Path(out) / parts[0] / hashlib.sha1(data).hexdigest()
                target.parent.mkdir(parents=True, exist_ok=True)
                if not target.is_file():
                    target.write_bytes(data)
                    added += 1
    return added


def left_behind():
    """Returns the corpora of the default branch that GitHub still has, the newest first, as (id, run). Only runs of that
    branch count, so that nothing a pull request or another branch made is ever taken. A run that found something left a
    corpus too; one that was canceled did not."""
    repository, branch = os.environ['GITHUB_REPOSITORY'], os.environ.get('DEFAULT_BRANCH') or 'master'
    lines = subprocess.run(['gh', 'api', '--paginate', f'repos/{repository}/actions/artifacts?per_page=100', '--jq',
                            '.artifacts[] | select(.expired | not) | select(.workflow_run.head_repository_id =='
                            ' .workflow_run.repository_id) | [.created_at, .id, .workflow_run.id, .name,'
                            ' .workflow_run.head_branch] | @tsv'], check=True, capture_output=True, text=True).stdout
    found = [line.split('\t') for line in lines.splitlines()]
    return [(row[1], row[2]) for row in sorted(found, reverse=True)
            if re.fullmatch(r'fuzz-corpus-\d+', row[3]) and row[4] == branch]


def download(artifact):
    """Returns the files of an artifact by name."""
    data = subprocess.run(['gh', 'api', f'repos/{os.environ["GITHUB_REPOSITORY"]}/actions/artifacts/{artifact}/zip'],
                          check=True, capture_output=True).stdout
    with zipfile.ZipFile(io.BytesIO(data)) as files:
        return {name: files.read(name) for name in files.namelist()}


def fetch(out):
    """Puts together every corpus no other one was made from. A download that fails ends the run: it would be lost."""
    out = Path(out)
    out.mkdir(parents=True, exist_ok=True)
    corpora = left_behind()
    known, made_from, taken, times, coverage = {artifact for artifact, _ in corpora}, set(), [], {}, {}
    staging = out / 'staging'
    staging.mkdir()
    for artifact, run in corpora:
        # one is older than all that were made from it, and those have been looked at
        if artifact in made_from:
            continue
        files = download(artifact)
        (out / 'one').mkdir()
        for name in ('corpus.tar.gz', 'times.tsv'):
            (out / 'one' / name).write_bytes(files[name])
        add(out / 'one' / 'corpus.tar.gz', staging, lambda slug: re.fullmatch(r'\w[\w.-]*', slug))
        times = read_times([out / 'one' / 'times.tsv']) | times
        coverage = fuzz.usual_coverage(out / 'one' / 'times.tsv') | coverage
        shutil.rmtree(out / 'one')
        made_from |= set(files['made-from.txt'].decode().split()) | {artifact}
        taken.append(f'{artifact} (run {run})')
    pack(staging, out / 'corpus.tar.gz')
    shutil.rmtree(staging)
    write_times(out, times, coverage)
    # one that GitHub no longer has cannot come back
    (out / 'made-from.txt').write_text('\n'.join(sorted(made_from & known)) + '\n', encoding='utf-8')
    if not taken:
        print('::warning title=Fuzzing::no corpus of an earlier run: every target starts from its seeds')
    print(f'{len(taken)} of {len(corpora)} corpora taken: {", ".join(taken)}')


def write_times(out, times, coverage):
    lines = ['\t'.join(['target', *UNKNOWN, 'cov'])]
    lines += ['\t'.join([name, *(f'{times[name][key]:.1f}' for key in UNKNOWN), f'{coverage.get(name, "")}'])
              for name in sorted(times)]
    (Path(out) / 'times.tsv').write_text('\n'.join(lines) + '\n', encoding='utf-8')


def merge(previous, shards, plan_file, out):
    targets, out = by_name(), Path(out)
    staging = out / 'staging'
    staging.mkdir(parents=True)
    # only a target of today: the corpus of one that was removed goes with it
    slugs = {target.slug: target for target in targets.values()}
    pruned = {file.parent.name for file in Path(shards).glob('*/results/*/pruned')}
    # what a pruned corpus left out of the previous one adds nothing, so it is not kept
    kept = add(Path(previous) / 'corpus.tar.gz', staging, lambda slug: slug in slugs and slug not in pruned) \
        if previous else 0
    found = sum(add(archive, staging, lambda slug: slug in slugs)
                for archive in sorted(Path(shards).glob('*/corpus.tar.gz')))
    pack(staging, out / 'corpus.tar.gz')
    shutil.rmtree(staging)
    times = read_times([Path(previous) / 'times.tsv'] if previous else [])
    coverage = fuzz.usual_coverage(Path(previous) / 'times.tsv') if previous else {}
    for name, row in rows(shards).items():
        if float(row['fuzzing']) > 0:
            times[name] = {key: float(row.get(key) or UNKNOWN[key]) for key in UNKNOWN}
        if row['result'] == 'ok':
            coverage[name] = float(row['cov'])
    write_times(out, {name: value for name, value in times.items() if name in targets}, coverage)
    names = Path(previous) / 'made-from.txt' if previous else None
    (out / 'made-from.txt').write_text(names.read_text(encoding='utf-8') if names and names.is_file() else '',
                                       encoding='utf-8')
    size = (out / 'corpus.tar.gz').stat().st_size
    print(f'corpus: {found} inputs of this run, {kept} kept for targets that were not pruned,'
          f' {size / 1e6:.0f} MB')


def verify(plan_file, shards):
    """Returns the lines of the page and whether the run is clean."""
    planned = json.loads(Path(plan_file).read_text(encoding='utf-8'))
    measured, clean, bad = rows(shards), True, []
    names = [target for entry in planned['shards'] for target in entry['targets']]
    if not names or not planned['time'] > 0:
        bad.append(('the plan', 'it holds no target or no time: nothing was fuzzed'))
    missing = sorted(set(by_name()) - set(names))
    if planned.get('selected'):
        # a trial by hand of some targets; a push always plans every one
        missing = []
    for name in missing:
        bad.append((name, 'not in the plan'))
    for name in names:
        row = measured.get(name)
        if row is None:
            bad.append((name, 'not fuzzed: its machine failed or was canceled'))
        elif row['result'] != 'ok':
            bad.append((name, row['result']))
        # so that a time that is no number is not enough either
        elif not planned['time'] <= float(row['fuzzing']) < math.inf:
            bad.append((name, f'fuzzed for {float(row["fuzzing"]):.0f} of {planned["time"]} s'))
    hours = sum(float(row['fuzzing']) for row in measured.values()) / 3600
    replay = sum(float(row['replay']) for row in measured.values()) / 3600
    lines = [f'### Fuzzing: {len(set(names) - {name for name, _ in bad})} of {len(names)} targets clean', '',
             f'{hours:.1f} hours of new inputs, after {replay:.1f} hours of replay that do not count,'
             f' on {len(planned["shards"])} machines.', '']
    if planned.get('selected'):
        lines += [f'A trial of {len(names)} of the {len(by_name())} targets.', '']
    if bad:
        clean = False
        lines += ['| Target | Result |', '|---|---|'] + [f'| `{name}` | {fuzz.plain(result)} |'
                                                         for name, result in bad] + ['']
    return lines, clean


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest='command', required=True)
    p = commands.add_parser('plan')
    p.add_argument('--out', required=True)
    p.add_argument('--jobs', type=int, default=2)
    p.add_argument('--time', type=int, default=1800)
    p.add_argument('--limit', type=int, default=270)
    p.add_argument('--times', action='append', default=[])
    p.add_argument('--select')
    p = commands.add_parser('unpack')
    p.add_argument('--corpus')
    p.add_argument('--plan', required=True)
    p.add_argument('--shard', required=True)
    p = commands.add_parser('collect')
    p.add_argument('--plan', required=True)
    p.add_argument('--shard', required=True)
    p.add_argument('--out', required=True)
    p = commands.add_parser('fetch')
    p.add_argument('--out', required=True)
    p = commands.add_parser('merge')
    p.add_argument('--previous')
    p.add_argument('--shards', required=True)
    p.add_argument('--plan', required=True)
    p.add_argument('--out', required=True)
    p = commands.add_parser('verify')
    p.add_argument('--plan', required=True)
    p.add_argument('--shards', required=True)
    args = parser.parse_args()
    if args.command == 'plan':
        if args.limit > LONGEST_MINUTES:
            sys.exit(f'GitHub ends a job after 360 minutes: the limit is at most {LONGEST_MINUTES}')
        targets = [target.name for target in fuzz.select(fuzz.discover(), args.select, True)]
        result = plan(targets, read_times([TIMES_FILE, *args.times]), args.time, args.jobs, args.limit)
        result['selected'] = bool(args.select)
        Path(args.out).write_text(json.dumps(result, indent=1), encoding='utf-8')
        for entry in result['shards']:
            print(f'{entry["name"]}: {len(entry["targets"])} targets, {entry["minutes"]} minutes'
                  + (', with the outside tools' if entry['structured'] else ''))
        print(f'{len(targets)} targets, {sum(entry["minutes"] for entry in result["shards"]) / 60:.1f} machine-hours')
        if os.environ.get('GITHUB_OUTPUT'):
            matrix = [{key: entry[key] for key in ('name', 'structured')} for entry in result['shards']]
            with open(os.environ['GITHUB_OUTPUT'], 'a', encoding='utf-8') as out:
                out.write(f'shards={json.dumps(matrix)}\n')
    elif args.command == 'unpack':
        fuzz.WORK.mkdir(parents=True, exist_ok=True)
        unpack(args.corpus, args.plan, args.shard)
    elif args.command == 'collect':
        collect(args.plan, args.shard, args.out)
    elif args.command == 'fetch':
        fetch(args.out)
    elif args.command == 'merge':
        merge(args.previous, args.shards, args.plan, args.out)
    elif args.command == 'verify':
        lines, clean = verify(args.plan, args.shards)
        print('\n'.join(lines))
        if os.environ.get('GITHUB_STEP_SUMMARY'):
            with open(os.environ['GITHUB_STEP_SUMMARY'], 'a', encoding='utf-8') as out:
                out.write('\n'.join(lines) + '\n')
        sys.exit(0 if clean else 1)


if __name__ == '__main__':
    main()
