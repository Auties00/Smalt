"""What a fix changes: compares the reports of the harness, of the structured list and of the unit tests of the unchanged Smalt and of
one with a fix. A change counts as steady only if every run of the one side differs from every run of the other in it.

  judge.py report <folder of the parts> [--page table.md] [--hosted hosted-base.jsonl.gz]
      the table of a round, from what part.py saved of each side. The parts of the check `hosted` run with the fix alone, as they take hours:
      they are compared with two whole rounds of the unchanged Smalt by the same harness, and what differs ran twice on both sides.
"""
import argparse, collections, gzip, json, os, pathlib, re, sys
import xml.etree.ElementTree as ET

Change = collections.namedtuple('Change', 'kind bug check input rule message was')
# NEW: a rule breaks that did not. OTHER: it breaks with another message. EXCUSED: it needs a row of differences.tsv that it did not
# need. LOST: a case, a rule or a judge that ran does not any more. LOOSE: a tool made another file, so no numbers were compared.
# FALSE: a NEW one that false-alarms.tsv names as a fault of the harness of this round.
FINDINGS = ('NEW', 'OTHER', 'EXCUSED', 'LOST', 'LOOSE')


def plain(message):
    """A message without what differs from run to run of the same code: addresses, times of day and the names of scratch folders."""
    message = re.sub(r'0x[0-9a-f]+|\d{4}-\d\d-\d\dT[0-9:.Z]+|fork-\d+|(sound|bare|case)-?-?\d{5,}|harness-clock-\w+', '', message.split('\n')[0])
    # a temporary file is named by a word and a random number
    message = re.sub(r'(?<![A-Za-z0-9])([a-z]+-?)\d{12,}', r'\1', message)
    message = re.sub(r'\b(offset|every byte below) \d+(?![\d.])', r'\1 #', message)
    return re.sub(r'(\.\d{6})\d+', r'\1', message).strip()


def small(row):
    """Only what state() reads of a row, to keep a whole round beside the code."""
    details = row['details']
    return {'check': row['check'], 'input': row['input'], 'verdict': row['verdict'], 'details': {name: details[name] for name in ('broken', 'ran', 'error')
                                                                                               if details.get(name)}}


def base(file):
    """Reads the rounds over the hosted files of the unchanged Smalt that push.sh put beside the code."""
    runs = []
    with gzip.open(file, 'rt', encoding='utf-8') as lines:
        for line in lines:
            number, row = json.loads(line)
            while len(runs) <= number:
                runs.append({})
            runs[number][row['check'], row['input']] = row
    return runs


def reports(paths):
    """Returns the rows of reports of the harness by check and case, and the cases that were planned."""
    rows, planned = {}, set()
    for path in paths:
        for line in pathlib.Path(path).read_text(encoding='utf-8', errors='replace').splitlines():
            try:
                row = json.loads(line)
            except ValueError:
                continue
            if 'planned' in row:
                planned.update((row['check'], case) for case in row['planned'])
            elif 'verdict' in row:
                rows[row['check'], row['input']] = row
    return rows, planned


def known(file):
    """The rows of tools/harness/known.tsv: bug, check, rule, case and message."""
    if not file or not os.path.exists(file):
        return []
    return [[re.compile(field) if index else field for index, field in enumerate(line.split('\t')[:5])] for line in
            pathlib.Path(file).read_text(encoding='utf-8').splitlines() if line and line[0] != '#']


def bug_of(rows, check, case, rule, message):
    return next((bug for bug, c, r, i, m in rows if c.fullmatch(check) and r.fullmatch(rule) and i.fullmatch(case) and m.fullmatch(message)), '-')


NUMBER = re.compile(r'-?\d+(\.\d+)?(E-?\d+)?')


def state(row, loose={}):
    """What a case said: the broken rules with their messages, the excused ones, and how often each rule ran by which judges. Of the
    loose rules, which say something else from run to run of the same code, the numbers are left out, or, where that is not enough, all but that it breaks."""
    broken, excused = collections.defaultdict(collections.Counter), collections.Counter()
    for one in row['details'].get('broken', []):
        if one.get('difference') and row['verdict'] != 'error':
            excused[one['rule'], one['difference']] += 1
        else:
            message = plain(one['message'])
            broken[one['rule']][{None: message, 'numbers': NUMBER.sub('#', message)}.get(loose.get(one['rule']), 'it breaks, each time in other words')] += 1
    if row['verdict'] == 'error':
        broken['error'][plain(row['details'].get('error', ''))] += 1
    ran = {rule: (int(text.split(' ')[0]), set(filter(None, text.partition(' ')[2].split('+')))) for rule, text in row['details'].get('ran', {}).items()}
    return broken, excused, ran


def changes(before, after, bugs=(), loose={}):
    """Returns what a case says differently with the fix. Either row may be missing."""
    row = before or after
    at = (row['check'], row['input'])
    if not after:
        return [Change('LOST', '-', *at, 'case', 'the case did not end, or is not planned any more', before['verdict'])]
    found = []
    was, excuses, rules = state(before, loose) if before else ({}, {}, {})
    now, excused, ran = state(after, loose)
    if before and after['verdict'] == 'skip' and before['verdict'] != 'skip':
        return [Change('LOST', '-', *at, 'case', plain(after['details'].get('error', 'skipped')), before['verdict'])]
    if before and before['verdict'] == 'skip' and after['verdict'] != 'skip':
        rules, was, excuses = {}, {}, {}
    for rule in sorted({*was, *now}):
        left, more = was.get(rule, collections.Counter()) - now.get(rule, collections.Counter()), now.get(rule, collections.Counter()) - was.get(
            rule, collections.Counter())
        left, more = sorted(left.elements()), sorted(more.elements())
        for index, message in enumerate(more):
            old = left[index] if index < len(left) else None
            found.append(Change('NEW' if old is None else 'OTHER', bug_of(bugs, *at, rule, message), *at, rule, message, old))
        found += [Change('GONE', bug_of(bugs, *at, rule, message), *at, rule, message, message) for message in left[len(more):]]
    for (rule, row), count in sorted(excused.items()):
        if count > excuses.get((rule, row), 0):
            found.append(Change('EXCUSED', row, *at, rule, f'{count} times', f'{excuses.get((rule, row), 0)} times'))
    for rule, (count, judges) in sorted(rules.items()):
        less, without = ran.get(rule, (0, set()))
        if less < count or judges - without:
            found.append(Change('LOST', '-', *at, rule, f'{less} times, by {"+".join(sorted(without)) or "no tool"}', f'{count} times, by {"+".join(sorted(judges)) or "no tool"}'))
    return found


def compared(befores, afters, bugs=()):
    """Compares the runs of both sides, each a dictionary of rows. Returns the steady changes and the ones that a repetition did not show."""
    steady, once = [], []
    for at in sorted({key for run in (befores[0], afters[0]) for key in run}):
        olds, news = [run[at] for run in befores if at in run], [run[at] for run in afters if at in run]
        loose = {}
        for how in ('numbers', 'words'):
            for side in (olds, news):
                said = [state(row, loose)[0] for row in side]
                loose |= {rule: how for one in said for rule in one if any(rule in other and other[rule] != one[rule] for other in said)}
        pairs = [changes(old, new, bugs, loose) for old in olds or [None] for new in news or [None]]
        # what it says may differ each time; that it is there has to be so in all
        keys = [collections.Counter((change.kind, change.rule) for change in pair) for pair in pairs]
        everywhere = keys[0]
        for other in keys[1:]:
            everywhere = everywhere & other
        left = collections.Counter(everywhere)
        for change in pairs[0]:
            if left[change.kind, change.rule] > 0:
                left[change.kind, change.rule] -= 1
                steady.append(change)
            else:
                once.append(change)
        for pair in pairs[1:]:
            seen = {(change.kind, change.check, change.input, change.rule) for change in steady + once}
            once += [change for change in pair if (change.kind, change.check, change.input, change.rule) not in seen]
    return steady, once


def unjudged(befores, afters):
    """The cases that ended in an error, or were skipped, in every run of both sides: they are alike and say nothing, so they are counted apart."""
    found = []
    for at in sorted(befores[0].keys() & afters[0].keys()):
        rows = [run[at] for run in (*befores, *afters) if at in run]
        for verdict, kind in (('error', 'NOT JUDGED'), ('skip', 'SKIPPED')):
            if all(row['verdict'] == verdict for row in rows):
                found.append(Change(kind, '-', *at, 'case', plain(rows[-1]['details'].get('error', '')), None))
    return found


def told_apart(changes, file=pathlib.Path(__file__).with_name('false-alarms.tsv')):
    """Returns the changes, a NEW one that is a known fault of this harness as FALSE."""
    rows = [[re.compile(field) for field in line.split('\t')[:4]] for line in file.read_text(encoding='utf-8').splitlines() if line and line[0] != '#'] if file.exists() else []
    return [change._replace(kind='FALSE') if change.kind in ('NEW', 'OTHER') and any(c.fullmatch(change.check) and i.fullmatch(change.input) and r.fullmatch(change.rule)
            and m.fullmatch(change.message) for c, i, r, m in rows) else change for change in changes]


def to_repeat(steady):
    """The cases that differ, those with a finding before those where only something is gone."""
    return list(dict.fromkeys(change.input for change in sorted(steady, key=lambda change: change.kind == 'GONE')))


def tests(folder):
    """Returns the unit tests of surefire's reports: module, class and name, each with pass, skip or the message of its failure."""
    results = {}
    for path in sorted(pathlib.Path(folder).rglob('TEST-*.xml')):
        module = next((part for part in path.relative_to(folder).parts), '')
        for case in ET.parse(path).getroot().iter('testcase'):
            key = (module, case.get('classname') or '', case.get('name') or '')
            failure = next((child for child in case if child.tag in ('failure', 'error')), None)
            skipped = case.find('skipped')
            said = ('fail', (failure.get('message') or failure.get('type') or (failure.text or ''))) if failure is not None else (
                'skip', skipped.get('message') or '') if skipped is not None else ('pass', '')
            # a test run more than once under a name fails if one of them does
            if key not in results or said[0] == 'fail':
                results[key] = said
    return results


def unit_changes(before, after, again=None):
    """Compares unit tests; again holds the results of the failed classes that ran once more with the fix, of which one that passes counts as unsteady."""
    found, once = [], []
    for key in sorted({*before, *after}):
        old, new = before.get(key), after.get(key)
        module, name, case = key
        def change(kind, message, was):
            return Change(kind, '-', 'unit', f'{module}:{name}', case, plain(message), was)
        if new and new[0] == 'fail' and (not old or old[0] != 'fail'):
            (once if again and again.get(key, new)[0] == 'pass' else found).append(change('NEW', new[1], old[0] if old else 'no such test'))
        elif old and old[0] == 'fail' and new and new[0] == 'pass':
            found.append(change('GONE', old[1], 'fail'))
        elif old and (not new or new[0] == 'skip' != old[0]):
            found.append(change('LOST', f'skipped: {new[1]}' if new else 'the test is gone', old[0]))
        elif new and (new[0] == 'skip') != (bool(old) and old[0] == 'skip'):
            # a skip on one side only is a finding, whichever side it is
            found.append(change('OTHER', *((f'skipped: {new[1]}', 'no such test') if new[0] == 'skip' else (new[0], f'skipped: {old[1]}'))))
    return found, once


def skips(name, before, after):
    """Says how many unit tests each side skips, by package and by reason."""
    out = []
    for side, results in (('unchanged', before), ('fix', after)):
        skipped = [(key, said[1]) for key, said in results.items() if said[0] == 'skip']
        out.append(f'note: {name}, {side}: {len(skipped)} of {len(results)} unit tests skipped')
        reasons = collections.Counter((f'{key[0]}:{key[1].rpartition(".")[0].rpartition("smalt.")[2]}', NUMBER.sub('#', plain(said)).split('\n')[0][:140] or 'no reason given') for key, said in skipped)
        out += [f'note:   {count} x {where}: {reason}' for (where, reason), count in reasons.most_common(60)]
    return out


def rows_of(file):
    """The rows of structured-known.tsv: number of the line, bug, signature as a pattern and message."""
    def pattern(glob_):
        out, group = '', False
        for char in glob_:
            group = char == '{' or group and char != '}'
            out += '.*' if char == '*' else '(?:' if char == '{' else ')' if char == '}' else '|' if group and char == ',' else re.escape(char)
        return re.compile(out)
    return [(number, *fields[:1], fields[1], pattern(fields[1]), re.compile(fields[2])) for number, fields in (
        (number, line.split('\t')) for number, line in enumerate(pathlib.Path(file).read_text(encoding='utf-8').splitlines(), 1)
        if line and line[0] != '#')]


def gone_rows(rows, before, after):
    """Returns for each row of the known bugs how many failures it named before and names with the fix, where that changed."""
    memo = {}
    def count(results):
        counts = collections.Counter()
        for row in results.values():
            for failure in row.get('failures', []):
                at = failure['signature'], failure['message'].split('\n')[0]
                if at not in memo:
                    memo[at] = next((number for number, _, _, signature, message in rows if signature.fullmatch(at[0]) and message.search(at[1])), None)
                counts[memo[at]] += 1
        return counts
    old, new = count(before), count(after)
    return [(number, bug, signature, old[number], new[number]) for number, bug, signature, _, _ in rows if old[number] != new[number]]


def taken(unchanged, saved, rows):
    """The results of the unchanged Smalt in another mode, in the form of the saved ones, with the races that are known of each input."""
    return {text: unchanged.taken(row, saved[text]['races'] if text in saved else ()) for text, row in rows.items()}


def listing(part):
    """The structured list of a part: both sides against the saved results of the unchanged Smalt. Returns its changes and the rows."""
    sys.path.insert(0, str(part / 'fuzz'))
    import unchanged
    saved = unchanged.read(part / 'fuzz/structured-failures.tsv.gz')
    def read(name):
        file = part / name
        return {row['input']: row for row in map(json.loads, filter(str.strip, file.read_text(encoding='utf-8').splitlines())) if 'input' in row} \
            if file.exists() else {}
    before, after, again = read('before-list.jsonl'), read('after-list.jsonl'), read('after-list-again.jsonl')
    other = (part / 'fuzz/mode').exists()
    if other:
        saved = taken(unchanged, saved, before)
    # a description whose file the harness itself makes anew since it was saved: what the unchanged Smalt does with it on this machine
    # stands in, if it differs in nothing else
    anew = [text for text in unchanged.compare(saved, before)[2] if not unchanged.compare(saved, {text: before[text]})[0]]
    saved.update({text: unchanged.taken(before[text]) for text in anew})
    def found(rows, other):
        worse, gone, loose = unchanged.compare(saved, rows)
        worse = [(text, change) for text, change in worse]
        alone = unchanged.compare(saved, {text: other[text] for text in {text for text, _ in worse} & other.keys()})[0] if other else []
        keys = {(text, change.kind, change.signature) for text, change in alone}
        def told(text, change):
            return Change({'HERE': 'NEW'}.get(change.kind, change.kind), change.bug, 'list', text, change.signature, change.message, change.was)
        steady = [told(*one) for one in worse if one[0] not in other or (one[0], one[1].kind, one[1].signature) in keys]
        once = [told(*one) for one in worse if one[0] in other and (one[0], one[1].kind, one[1].signature) not in keys]
        steady += [told(*one) for one in gone] + [Change('LOOSE', '-', 'list', text, '-', 'a tool made another file', None) for text in loose]
        missing = [Change('LOST', '-', 'list', text, 'case', 'the description did not end', None) for text in saved if text not in rows]
        return steady + missing, once
    control = [] if other else [change for change in found(before, {})[0] if change.kind != 'GONE']
    return found(after, again), control, gone_rows(rows_of(part / 'fuzz/structured-known.tsv'), before, after), anew, (len(saved), len(before), len(after))


def report(folder, page=None, hosted=None):
    """Prints the table of a round, and every finding behind it. Returns whether the fix brings nothing new."""
    folder = pathlib.Path(folder)
    lines, details, problems, rows, notes = [], [], [], [], []
    for part in sorted(path for path in folder.iterdir() if path.is_dir()):
        status = json.loads((part / 'status.json').read_text(encoding='utf-8')) if (part / 'status.json').exists() else {}
        if not status.get('done'):
            problems.append(f'{part.name} did not end: {status.get("error", "no status")}')
        bugs = known(part / 'known.tsv')
        if part.name.startswith('hosted-'):
            if not hosted:
                problems.append(f'{part.name}: nothing to compare with, name --hosted')
                continue
            after, planned = reports(sorted(part.glob('*.jsonl')))
            befores = [{at: run[at] for at in run if at in planned} for run in base(hosted)]
            olds, news = ([reports(sorted(run.glob('*.jsonl')))[0] for run in sorted((part / side).glob('run-*'))] if (part / side).exists() else [] for side in ('before', 'after'))
            steady, once = compared([*befores, *olds], [after, *news], bugs)
            steady += [Change('LOST', '-', *at, 'case', 'planned, and never ended', None) for at in sorted(planned - after.keys() - befores[0].keys())]
            steady += unjudged([*befores, *olds], [after, *news])
            lines.append((part.name, 'hosted', len(planned), len(befores[0]), len(after), steady, once))
            continue
        units = part / 'after' / 'unit'
        if (part / 'fuzz').exists():
            (steady, once), control, moved, anew, (planned, old, new) = listing(part)
            notes += [f'note: another coded file than saved, compared with this run of the unchanged Smalt: {text}' for text in anew]
            rows += moved
            lines.append((part.name, 'list', planned, old, new, steady, once))
            problems += [f'the unchanged Smalt differs from its saved results: {change.kind} {change.rule} | {change.input[:150]} | {change.message[:150]}' for change in control]
        if units.exists():
            # the two sides of the unit tests take a machine each
            old = part.parent / part.name.replace('-after', '-before') / 'before' / 'unit'
            if not old.exists():
                problems.append(f'{part.name}: no unit test of the unchanged Smalt')
                continue
            before, after = tests(old), tests(units)
            steady, once = unit_changes(before, after, tests(part / 'after' / 'unit-again') if (part / 'after' / 'unit-again').exists() else None)
            lines.append((part.name, 'unit', len(before), len(before), len(after), steady, once))
            notes += skips(part.name, before, after)
        checks = collections.defaultdict(lambda: {'before': [], 'after': []})
        for side in ('before', 'after'):
            for run in sorted((part / side).glob('run-*')) if (part / side).exists() else []:
                files = sorted(run.glob('*.jsonl'))
                found, planned = reports(files)
                name = run.name.split('-', 2)[1]
                checks[name][side].append((found, planned))
        for check, sides in sorted(checks.items()):
            if not sides['before'] or not sides['after']:
                problems.append(f'{part.name}: {check} has no result of {"the unchanged Smalt" if not sides["before"] else "the fix"}')
                continue
            befores, afters = [run for run, _ in sides['before']], [run for run, _ in sides['after']]
            if part.name == 'control' and hosted:
                # the base is of an earlier commit of the harness: what the unchanged Smalt says now has to be what the base holds
                runs = [{at: run[at] for at in run if at in befores[0]} for run in base(hosted)]
                other, _ = compared(runs, befores[:1], bugs)
                missing = befores[0].keys() - runs[0].keys() - runs[1].keys()
                notes.append(f'note: control of the base: {len(befores[0])} cases, {len(other)} say something else, {len(missing)} are not in it')
                problems += [f'the unchanged Smalt differs from the base: {change.kind} {change.input} {change.rule} | {change.message[:150]}' for change in other]
                problems += [f'the base does not have {at[1]}' for at in sorted(missing)]
            steady, once = compared(befores, afters, bugs)
            planned = sides['after'][0][1]
            steady += [Change('LOST', '-', *at, 'case', 'planned, and never ended on either side', None) for at in sorted(planned - befores[0].keys() - afters[0].keys())]
            steady += unjudged(befores, afters)
            lines.append((part.name, check, len(sides['before'][0][1]), len(befores[0]), len(afters[0]), steady, once))
    lines = [(*line[:5], told_apart(line[5]), line[6]) for line in lines]
    out = ['| Part | Check | Planned | Unchanged | Fix | NEW | OTHER | EXCUSED | LOST | LOOSE | False alarm | NOT JUDGED | Skipped | Gone | Once only |', '|---|---|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|']
    for name, check, planned, old, new, steady, once in lines:
        kinds = collections.Counter(change.kind for change in steady)
        out.append(f'| {name} | {check} | {planned} | {old} | {new} | ' + ' | '.join(str(kinds[kind]) for kind in (*FINDINGS, 'FALSE', 'NOT JUDGED', 'SKIPPED', 'GONE')) + f' | {len(once)} |')
    out.append('')
    if rows:
        out += ['Rows of the known bugs whose failures changed in the list (line of structured-known.tsv, before, with the fix):', '']
        out += [f'- {bug} line {number}: {old} -> {new}{"  GONE" if not new else ""} `{signature[:110]}`' for number, bug, signature, old, new in rows] + ['']
    gone = collections.Counter(change.bug for *_, steady, _ in lines for change in steady if change.kind == 'GONE' and change.bug != '-')
    out += ['Failures gone by bug: ' + (', '.join(f'{bug} {count}' for bug, count in sorted(gone.items())) or 'none'), '']
    blind = collections.Counter((check, NUMBER.sub('#', change.message)[:160]) for _, check, *_, steady, _ in lines for change in steady if change.kind == 'NOT JUDGED')
    out += ['Not judged, as both sides end in the same kind of error, by what it says:', ''] + [f'- {count} x {check}: {message}' for (check, message), count in blind.most_common(40)] + [''] if blind else []
    for name, check, *_, steady, once in lines:
        for change in steady:
            if change.kind in (*FINDINGS, 'FALSE'):
                details.append(f'{change.kind} {change.bug} {name}/{check} {change.rule}\n    {change.input}\n    now: {change.message[:400]}' + (f'\n    was: {change.was[:400]}' if change.was else ''))
        details += [f'ONCE {change.kind} {name}/{check} {change.rule}\n    {change.input}\n    {change.message[:200]}' for change in once]
    out += notes
    out += [f'THE ROUND DOES NOT COUNT: {problem}' for problem in problems]
    text = '\n'.join(out)
    print(text + '\n\n' + '\n'.join(details))
    if page:
        pathlib.Path(page).write_text(text + '\n\n```\n' + '\n'.join(details) + '\n```\n', encoding='utf-8')
    return not problems and not any(change.kind in FINDINGS for *_, steady, _ in lines for change in steady)


if __name__ == '__main__':
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser()
    parser.add_argument('command', choices=['report'])
    parser.add_argument('folder')
    parser.add_argument('--page')
    parser.add_argument('--hosted', help='hosted-base.jsonl.gz')
    arguments = parser.parse_args()
    sys.exit(0 if report(arguments.folder, arguments.page, arguments.hosted) else 1)
