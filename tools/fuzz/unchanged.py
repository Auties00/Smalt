"""What the unchanged Smalt does with each description of the structured list: its failures, each as often as it fails, and how
much was looked at. A run is compared with that input by input (fuzz.py batch --expect), so that a known bug in an input that
did not have it, one that says something else, and a check that no longer runs are findings too."""
import collections
import gzip
import re

Change = collections.namedtuple('Change', 'kind bug signature message was')

# NEW: a failure of no known bug. HERE: of a known one that this input did not have, or not so often. OTHER: it says something
# else now. LOST: a check, a rule or a judge that does not run any more. GONE: no longer fails, which is no finding
FINDINGS = ('NEW', 'HERE', 'OTHER', 'LOST')
# the random seeks follow from the bytes of a file, and how many packets each of them meets
SLACK = 2


def first_line(message):
    return (message.splitlines() or [''])[0].replace('\t', ' ')


def says(message, same):
    """Returns what two messages are compared by, as Structured.says does: where ffmpeg or mkvmerge made another file than
    before, all but the numbers; else the numbers too, but for the digits of a measured one behind the sixth."""
    if same:
        return re.sub(r'(\.\d{6})\d+', r'\1', message.strip())
    return re.sub(r'-?\d+(\.\d+)?(E-?\d+)?', '#', message.strip())


def made(row):
    """The hash of what other programs made for a description before Smalt wrote anything; None where Smalt alone made it."""
    return row.get('facts', {}).get('made')


def is_race(signature):
    """Whether a failure is one of several threads, which comes and goes."""
    return '/threads/' in signature


def taken(row, races=()):
    """Returns what is kept of a result of the unchanged Smalt."""
    return {'made': made(row), 'counts': [row.get(name, 0) for name in ('steps', 'rules', 'looked')],
            'skips': sorted(set(row.get('skips', []))), 'compared': sorted({line.replace('\t', ' ') for line in row.get('compared', [])}),
            'races': sorted({*races, *(failure['signature'] for failure in row.get('failures', []) if is_race(failure['signature']))}),
            'failures': sorted((failure['bug'], failure['signature'], first_line(failure['message']))
                               for failure in row.get('failures', []))}


def write(file, rows, others=()):
    """Writes the results of a run of the unchanged Smalt. Of the others only the failures of several threads count: an input in
    which one was seen may have it again."""
    seen = collections.defaultdict(set)
    for run in others:
        for text, row in run.items():
            seen[text].update(failure['signature'] for failure in row.get('failures', []) if is_race(failure['signature']))
    kept = {text: taken(row, seen[text]) for text, row in sorted(rows.items())}
    names = sorted({name for one in kept.values() for name in one['compared']})
    number = {name: index for index, name in enumerate(names)}
    with open(file, 'wb') as raw, gzip.GzipFile(fileobj=raw, mode='wb', mtime=0, filename='') as out:
        def line(*fields):
            out.write('\t'.join(map(str, fields)).encode() + b'\n')
        for index, name in enumerate(names):
            line('#compared', index, name)
        for text, one in kept.items():
            line(text, '', 'counts', *one['counts'])
            line(text, '', 'compared', *(number[name] for name in one['compared']))
            if one['made']:
                line(text, '', 'made', one['made'])
            for skip in one['skips']:
                line(text, '', 'skip', skip.replace('\t', ' '))
            for race in one['races']:
                line(text, '', 'race', race)
            for failure in one['failures']:
                line(text, *failure)


def read(file):
    """Returns what write() kept, by description."""
    names, kept = {}, {}
    with gzip.open(file, 'rt', encoding='utf-8', newline='\n') as lines:
        for line in lines:
            text, *fields = line.rstrip('\n').split('\t')
            if text == '#compared':
                names[fields[0]] = fields[1]
                continue
            one = kept.setdefault(text, {'made': None, 'counts': [0, 0, 0], 'skips': [], 'compared': [], 'races': [], 'failures': []})
            if fields[0]:
                one['failures'].append(tuple(fields))
            elif fields[1] == 'counts':
                one['counts'] = [int(field) for field in fields[2:]]
            elif fields[1] == 'compared':
                one['compared'] = [names[field] for field in fields[2:]]
            elif fields[1] == 'made':
                one['made'] = fields[2]
            else:
                one[{'skip': 'skips', 'race': 'races'}[fields[1]]].append(fields[2])
    return kept


def is_loose(before, row):
    """Whether the numbers of an input are not compared, as other programs made another file of it."""
    return before['made'] != made(row)


def changes(before, row):
    """Returns every change of an input against the unchanged Smalt, each failure counted as often as it comes."""
    same = not is_loose(before, row)
    found = []
    old, new = collections.defaultdict(list), collections.defaultdict(list)
    for bug, signature, message in before['failures']:
        old[signature].append((bug, message))
    for failure in row.get('failures', []):
        new[failure['signature']].append((failure['bug'], first_line(failure['message'])))
    for signature in sorted({*old, *new}):
        if is_race(signature):
            # what it says differs from run to run; that it is there at all is bound to the input
            found += [Change('NEW' if bug == 'NEW' else 'HERE', bug, signature, message, None) for bug, message in new[signature]
                      if bug == 'NEW' or signature not in before['races'] and signature not in old]
            continue
        left = list(old[signature])
        more = []
        for bug, message in new[signature]:
            at = next((index for index, one in enumerate(left) if says(one[1], same) == says(message, same)
                       and (one[0] == 'NEW' or bug != 'NEW')), None)
            if at is None:
                more.append((bug, message))
            else:
                left.pop(at)
        for bug, message in more:
            was = left.pop(0)[1] if left else None
            found.append(Change('NEW' if bug == 'NEW' else 'HERE' if was is None else 'OTHER', bug, signature, message, was))
        found += [Change('GONE', bug, signature, message, None) for bug, message in left]
    found += [Change('LOST', '-', 'skipped', skip, None) for skip in row.get('skips', []) if skip not in before['skips']]
    now = taken(row)
    found += [Change('LOST', '-', 'compared', name, None) for name in before['compared'] if name not in set(now['compared'])]
    for name, was, count in zip(('steps', 'rules', 'looked'), before['counts'], now['counts']):
        if count < was - (SLACK if name == 'looked' and not same else 0):
            found.append(Change('LOST', '-', name, f'{count}', f'{was}'))
    return found


def compare(expected, rows):
    """Compares the results of a run. Returns the findings and what no longer fails, each with its description, and the
    descriptions whose numbers were not compared."""
    findings, gone, loose = [], [], []
    for text, row in rows.items():
        before = expected.get(text)
        if before is None:
            findings.append((text, Change('NEW', '-', 'not compared', 'the list of the unchanged Smalt does not have this input', None)))
            continue
        if is_loose(before, row):
            loose.append(text)
        for change in changes(before, row):
            (findings if change.kind in FINDINGS else gone).append((text, change))
    return findings, gone, loose


def told(text, change):
    """Returns a change as lines of a report."""
    return (f'{change.kind:5} {change.bug} {change.signature}\n         {text}\n         ' + (f'now: {change.message}\n         was: {change.was}'
            if change.was is not None else change.message))
