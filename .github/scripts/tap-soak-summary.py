"""Summarizes the log of CoreAudioTapSoakLiveTest (SMALT_TEST_TAP_SOAK_LOG) as Markdown: per session kind, the tap
reports, the failed ones (best window under 0.999) and the failed sessions, the distribution of the signal's onset in
the tap's stream and of the first sound after the aggregate started (from the callback trace), and a row per failed
report with its onset, silent blocks, overruns, underruns and trace.

Usage: tap-soak-summary.py <log>... (several logs are summed, the shards of a variant)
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
}
BUCKETS = [(100, '<0.1 s'), (500, '0.1-0.5 s'), (1000, '0.5-1 s'), (2250, '1-2.25 s'), (float('inf'), '>2.25 s')]


def parse(report):
    values = {'label': report.split(' of ', 1)[0]}
    for name, pattern in FIELDS.items():
        match = pattern.search(report)
        if match:
            values[name] = match.groups() if len(match.groups()) > 1 else match.group(1)
    values['silence'] = 'no signal in' in report
    return values


def bucket(milliseconds):
    for limit, name in BUCKETS:
        if milliseconds < limit:
            return name
    return BUCKETS[-1][1]


def main(paths):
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
    errors = [o for o in outcomes if o[1] == 'failed' and 'correlation' not in o[2]]
    if errors:
        print('### Other failures')
        print()
        for kind, _, message in errors[:40]:
            print('- %s: %s' % (kind, message[:300]))


if __name__ == '__main__':
    main(sys.argv[1:])
