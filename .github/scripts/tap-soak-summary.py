"""Summarizes the log of CoreAudioTapSoakLiveTest (SMALT_TEST_TAP_SOAK_LOG) as Markdown: per session kind, the tap
reports, the failed ones (best window under 0.999) and the failed sessions, the distribution of the signal's onset in
the tap's stream and of the first sound after the aggregate started (from the callback trace), and a row per failed
report with its onset, silent blocks, overruns, underruns and trace.

It also measures recovery, from the report's blocks of 10 ms that hold the exact signal: a report fails recovery when
the stream has no exact signal, when the exact signal starts later than the start allowance, or when a run of blocks
after the first exact one is not exact for longer than the bound. The start allowance is the bound, but 1.2 s for the
tap opened on an idle device, whose stream starts when the device does and gets the exact signal after the HAL starts
the tap (0.6 to 1 s into the stream in the soaks of 8a4b2deac), and for the tap across a rate change, whose device
reconfigures early in the stream (exact signal up to 1.15 s in).

Usage: tap-soak-summary.py [--bound MS] [--idle MS] [--rate MS] <log>... (several logs are summed, the shards of a
variant)
"""
import re
import sys

NUMBER = r'(-?[0-9.]+(?:E-?[0-9]+)?)'
FIELDS = {
    'correlation': re.compile(r'correlation ' + NUMBER + ', rms'),
    'rms': re.compile(r', rms ' + NUMBER + ';'),
    'onset': re.compile(r'signal from ([0-9]+) ms of the stream'),
    'silent': re.compile(r'([0-9]+) silent 10 ms blocks after it'),
    'off': re.compile(r'([0-9]+) blocks of signal off'),
    'read': re.compile(r'read in ([0-9]+) ms'),
    'taken': re.compile(r'took ([0-9]+) ms of audio'),
    'overruns': re.compile(r'tap overruns ([0-9]+) before the reads and ([0-9]+) during'),
    'underruns': re.compile(r'playback underruns ([0-9]+) before and ([0-9]+) during'),
    'sound': re.compile(r'first sound in callback [0-9]+, ' + NUMBER + ' ms after the start'),
    'first': re.compile(r'first callback ' + NUMBER + ' ms after the start'),
    'gap': re.compile(r'longest gap ' + NUMBER + ' ms'),
    'jumps': re.compile(r'([0-9]+) sample time jumps'),
    'aggregate': re.compile(r'tap trace \(aggregate ([a-z-]+)'),
    'exact': re.compile(r'exact signal from ([0-9]+) ms of the stream'),
    'longest': re.compile(r'longest break ([0-9]+) ms'),
    'longestAt': re.compile(r'longest break [0-9]+ ms at ([0-9]+) ms'),
    'breaks': re.compile(r'([0-9]+) breaks, [0-9]+ ms broken in all'),
    'asked': re.compile(r'of which a tap asked for ([0-9]+) during the reads'),
    'stalls': re.compile(r'([0-9]+) rebuilds after a stall'),
    'rebuilds': re.compile(r'([0-9]+) after a rate change, ([0-9]+) after zero tails'),
    'placeheld': re.compile(r'([0-9]+) ran with a placeholder'),
}
BREAKS = [(50, '<=50 ms'), (100, '<=100 ms'), (200, '<=200 ms'), (500, '<=500 ms'), (1000, '<=1 s'),
          (float('inf'), '>1 s')]
START = {'tap opened idle': 'idle', 'tap across a rate change': 'rate'}
BUCKETS = [(100, '<0.1 s'), (500, '0.1-0.5 s'), (1000, '0.5-1 s'), (2250, '1-2.25 s'), (float('inf'), '>2.25 s')]


def parse(report):
    values = {'label': report.split(' of ', 1)[0]}
    for name, pattern in FIELDS.items():
        match = pattern.search(report)
        if match:
            values[name] = match.groups() if len(match.groups()) > 1 else match.group(1)
    values['silence'] = 'no signal in' in report
    values['inexact'] = 'no exact signal in' in report
    values['toEnd'] = ' to the end,' in report
    return values


def unrecovered(r, limits):
    """Returns why a report fails recovery, or None."""
    if 'exact' not in r:
        return 'no exact signal' if r['inexact'] else None
    allowance = limits[START.get(r['label'], 'bound')]
    if int(r['exact']) > allowance:
        return 'exact signal from %s ms' % r['exact']
    if int(r.get('longest', 0)) > limits['bound']:
        return 'break of %s ms at %s ms%s' % (r['longest'], r.get('longestAt', '?'), ' to the end' if r['toEnd'] else '')
    return None


def bucket(milliseconds):
    for limit, name in BUCKETS:
        if milliseconds < limit:
            return name
    return BUCKETS[-1][1]


def main(arguments):
    limits = {'bound': 200, 'idle': 1200, 'rate': 1200}
    paths = []
    while arguments:
        argument = arguments.pop(0)
        if argument in ('--bound', '--idle', '--rate'):
            limits[argument[2:]] = int(arguments.pop(0))
        else:
            paths.append(argument)
    reports, outcomes = [], []
    for path in paths:
        session = ('?', '?')
        with open(path, encoding='utf-8', errors='replace') as log:
            for line in log:
                parts = line.rstrip('\n').split('\t')
                if parts[0] == 'session' and len(parts) >= 3:
                    session = (parts[1], parts[2])
                elif parts[0] == 'report' and len(parts) >= 2:
                    values = parse(parts[1])
                    values['round'], values['kind'] = session
                    reports.append(values)
                elif parts[0] == 'outcome' and len(parts) >= 4:
                    outcomes.append((parts[2], parts[3], parts[4] if len(parts) > 4 else ''))
    labels = sorted({r['label'] for r in reports})
    print('## Tap soak: %d tap reports, %d sessions' % (len(reports), len(outcomes)))
    print()
    aggregates = sorted({r.get('aggregate', '?') for r in reports})
    print('Aggregate: %s' % ', '.join(aggregates))
    print()
    print('| tap | reports | under 0.999 | rate | onset in stream: ' + ' | '.join(b for _, b in BUCKETS)
          + ' | none | first sound after start: ' + ' | '.join(b for _, b in BUCKETS) + ' |')
    print('|---|---|---|---|' + '---|' * (2 * len(BUCKETS) + 1))
    for label in labels + ['all']:
        rows = [r for r in reports if label == 'all' or r['label'] == label]
        failed = [r for r in rows if float(r.get('correlation', 0)) < 0.999]
        onset = {b: 0 for _, b in BUCKETS}
        none = 0
        sound = {b: 0 for _, b in BUCKETS}
        for r in rows:
            if 'onset' in r:
                onset[bucket(int(r['onset']))] += 1
            else:
                none += 1
            if 'sound' in r:
                sound[bucket(float(r['sound']))] += 1
        print('| %s | %d | %d | %.2f%% | %s | %d | %s |' % (
            label, len(rows), len(failed), 100.0 * len(failed) / max(1, len(rows)),
            ' | '.join(str(onset[b]) for _, b in BUCKETS), none, ' | '.join(str(sound[b]) for _, b in BUCKETS)))
    print()
    kinds = sorted({o[0] for o in outcomes})
    print('| session | runs | failed |')
    print('|---|---|---|')
    for kind in kinds:
        rows = [o for o in outcomes if o[0] == kind]
        print('| %s | %d | %d |' % (kind, len(rows), sum(1 for o in rows if o[1] == 'failed')))
    print()
    failed = [r for r in reports if float(r.get('correlation', 0)) < 0.999]
    if failed:
        print('### Reports under 0.999')
        print()
        print('| round | session | tap | correlation | rms | onset ms | silent blocks | off blocks | read ms | taken ms '
              '| overruns before/during | underruns before/during | first callback ms | first sound ms | longest gap ms '
              '| sample time jumps |')
        print('|' + '---|' * 16)
        for r in failed:
            print('| %s | %s | %s | %.4f | %.4f | %s | %s | %s | %s | %s | %s | %s | %s | %s | %s | %s |' % (
                r['round'], r['kind'], r['label'], float(r.get('correlation', 0)), float(r.get('rms', 0)),
                'none' if r['silence'] else r.get('onset', '?'), r.get('silent', '?'), r.get('off', '?'),
                r.get('read', '?'), r.get('taken', '?'), '/'.join(r.get('overruns', ('?', '?'))),
                '/'.join(r.get('underruns', ('?', '?'))), r.get('first', '?'), r.get('sound', 'none'),
                r.get('gap', '?'), r.get('jumps', '?')))
        print()
    measured = [r for r in reports if 'exact' in r or r['inexact']]
    if measured:
        print('### Recovery: bound %d ms, start allowance %d ms (idle %d ms, rate change %d ms)' % (
            limits['bound'], limits['bound'], limits['idle'], limits['rate']))
        print()
        print('| tap | measured | failed | longest break: ' + ' | '.join(b for _, b in BREAKS)
              + ' | exact signal from (ms): median | max | playback restarts a tap asked for | restarts with a placeholder |')
        print('|---|---|---|' + '---|' * (len(BREAKS) + 4))
        for label in labels + ['all']:
            rows = [r for r in measured if label == 'all' or r['label'] == label]
            if not rows:
                continue
            counts = {b: 0 for _, b in BREAKS}
            for r in rows:
                longest = int(r.get('longest', 0))
                for limit, name in BREAKS:
                    if longest <= limit:
                        counts[name] += 1
                        break
            starts = sorted(int(r['exact']) for r in rows if 'exact' in r)
            print('| %s | %d | %d | %s | %s | %s | %d | %d |' % (
                label, len(rows), sum(1 for r in rows if unrecovered(r, limits)),
                ' | '.join(str(counts[b]) for _, b in BREAKS),
                starts[len(starts) // 2] if starts else '-', starts[-1] if starts else '-',
                sum(int(r.get('asked', 0)) for r in rows), sum(int(r.get('placeheld', 0)) for r in rows)))
        print()
        failing = [(r, unrecovered(r, limits)) for r in measured if unrecovered(r, limits)]
        if failing:
            print('### Reports that did not recover within the bound')
            print()
            print('| round | session | tap | why | correlation | breaks | restarts asked | rebuilds after a stall '
                  '| rebuilds after a rate change / zero tails | sample time jumps | longest gap ms |')
            print('|' + '---|' * 11)
            for r, why in failing:
                print('| %s | %s | %s | %s | %.4f | %s | %s | %s | %s | %s | %s |' % (
                    r['round'], r['kind'], r['label'], why, float(r.get('correlation', 0)), r.get('breaks', '?'),
                    r.get('asked', '?'), r.get('stalls', '?'), '/'.join(r.get('rebuilds', ('?', '?'))),
                    r.get('jumps', '?'), r.get('gap', '?')))
            print()
    errors = [o for o in outcomes if o[1] == 'failed' and 'correlation' not in o[2]]
    if errors:
        print('### Other failures')
        print()
        for kind, _, message in errors[:40]:
            print('- %s: %s' % (kind, message[:300]))


if __name__ == '__main__':
    main(sys.argv[1:])
