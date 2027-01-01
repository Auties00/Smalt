"""The table of what the structured inputs compared: which property, by which judge, for each kind of input."""
import collections
import fnmatch
import json
import re
from pathlib import Path

HERE = Path(__file__).resolve().parent
RULES = HERE / 'structured-table.tsv'

# the properties that each operation has a result for; an offset only a file of pictures and sound
OPERATIONS = {
    'file': ('samples', 'length', 'start', 'offset', 'order', 'tags'),
    'play': ('samples', 'length', 'start', 'offset'),
    'seek': ('samples', 'length', 'start', 'offset', 'order'),
    'seek again': ('samples', 'length', 'start', 'offset', 'order'),
    'copy from': ('samples', 'length', 'start', 'offset', 'order', 'tags'),
    'copy into': ('samples', 'length', 'start', 'offset', 'order', 'tags'),
    'edit': ('samples', 'order', 'tags'),
    'once': ('samples', 'length', 'offset', 'order', 'tags'),
}
PICTURES = {'H264', 'HEVC', 'VP8', 'VP9', 'AV1'}


def rules():
    lines = [line.split('\t') for line in RULES.read_text(encoding='utf-8').splitlines() if line and line[0] != '#']
    wrong = [line for line in lines if len(line) != 8]
    if wrong:
        raise SystemExit(f'{RULES.name}: not 8 columns: {wrong[0]}')
    return [tuple(re.compile(part) for part in line[:4]) + tuple(line[4:]) for line in lines]


def subjects(tracks):
    """Names what each track of a file is: the first of its kind, alone or beside the other kind, or a second one."""
    names = []
    kinds = ['pictures' if track in PICTURES else 'sound' for track in tracks]
    for rank, kind in enumerate(kinds):
        other = 'sound' if kind == 'pictures' else 'pictures'
        names.append(f'second {kind}' if kind in kinds[:rank] else f'{kind} beside {other}' if other in kinds
                     else f'{kind} alone')
    return names


def covered(which, codec, rule, tracks):
    """Returns the tracks that a rule has looked at, by their place in the file."""
    kinds = ['pictures' if track in PICTURES else 'sound' for track in tracks]
    first = [rank for rank, kind in enumerate(kinds) if kind not in kinds[:rank]]
    if which == 'all':
        return list(range(len(tracks)))
    if which == 'first':
        return first
    if which == 'rule':
        # such as start.second-sound or ffmpeg.pictures
        name = re.search(r'(second-)?(sound|pictures)', rule)
        same = [rank for rank, kind in enumerate(kinds) if kind == name[2]]
        return same[1:2] if name[1] else same[:1]
    if which == 'second':
        # the second of each kind that has one
        return [rank for rank, kind in enumerate(kinds) if kinds[:rank].count(kind) == 1]
    if which == 'named':
        which = 'pictures' if rule.startswith('video.') else 'sound'
    if which in ('sound', 'pictures'):
        return [rank for rank in first if kinds[rank] == which]
    # the step names one codec, and may look at the first track of a kind only
    return [rank for rank, track in enumerate(tracks) if track.lower() == codec and (which == 'kind' or rank in first)]


def values(facts, container, codec, again):
    """Returns the kinds of input that a track of a file stands for; again says that a copy has the same container."""
    seconds = facts['seconds']
    kinds = {'codec': f'{codec} in {container}', 'length': 'up to 12 s' if seconds <= 12 else 'over 12 s',
             'damage': facts['damage']}
    # every other file of an input was made by Smalt; of two in the same container the line does not say which it was
    writer = facts['writer'] if container == name_of(facts['container']) else 'smalt'
    return kinds if again and writer != 'smalt' else kinds | {'writer': f'{container} by {writer}'}


def name_of(container):
    return container.lower().replace('_', '-')


def target(step):
    """Returns the container that a step copies into, or None."""
    if step == 'mp4':
        return 'mp4'
    return next((step.removeprefix(before) for before in ('remux-to-', 'reader-of-', 'ffmpeg-of-', 'tags-of-', 'second-pictures-to-')
                 if step.startswith(before)), None)


def fill(rows, table=None):
    """Returns the cells that were filled, each with its judges and how often, and the rules that no line knows."""
    table = table or rules()
    cells = collections.defaultdict(collections.Counter)
    unknown = collections.Counter()
    refused = collections.Counter()
    for row in rows:
        facts = row.get('facts') or {}
        if 'tracks' not in facts:
            continue
        again = any(target(line.split('\t')[0]) == name_of(facts['container']) for line in row.get('compared', []))
        for line in row.get('compared', []):
            step, form, rule, tools = line.split('\t')
            container, _, codecs = form.partition('/')
            if step == 'refused':
                refused[form, rule] += 1
                continue
            found = next((known for known in table if known[0].fullmatch(step) and known[1].fullmatch(rule)
                          and known[2].fullmatch(container) and known[3].fullmatch(codecs)), None)
            if found is None:
                unknown[step, rule] += 1
                continue
            operation, properties, which, judge = found[4:]
            if operation == '-':
                continue
            judge = next((name for name in judge.split('|') if name == 'own' or name in tools.split('+')), judge)
            if judge != 'own' and judge not in tools.split('+'):
                # the tool cannot read the file, which the run has counted as a skip
                continue
            # a copy has the first track of each kind, and its steps name the tracks it was made of or its own
            tracks = facts['tracks'] if len(codecs.split('+')) < 2 else [name.upper() for name in codecs.split('+')]
            names = subjects(tracks)
            # the lines of a copy name the file that was copied, those of one that is played the copy itself
            sides = [(operation, container)] if operation != 'copy' else [('copy into', container)] \
                if step in ('play-copy', 'start-of-copy') else [('copy from', container), ('copy into', target(step))]
            for rank in covered(which, codecs, rule, tracks):
                for side, held in sides:
                    for kind, value in values(facts, held, tracks[rank], again).items():
                        for part in properties.split(','):
                            if part != 'offset' or 'beside' in names[rank]:
                                cells[kind, value, names[rank], side, part][judge] += 1
    return cells, unknown, refused


def possible(containers):
    """Returns every cell that an input could fill, by what the containers hold."""
    kinds = collections.defaultdict(set)
    for name, holds in containers.items():
        name = name_of(name)
        sound, pictures = holds['audio'], holds['video']
        for own, other, codecs, others in (('sound', 'pictures', sound, pictures), ('pictures', 'sound', pictures, sound)):
            if not codecs:
                continue
            named = [f'{own} alone']
            if holds['timed']:
                named += [f'second {own}'] + ([f'{own} beside {other}'] if others else [])
            for subject in named:
                for codec in codecs:
                    kinds['codec', f'{codec} in {name}'].add(subject)
                writers = [writer for writer in ('smalt', 'ffmpeg', 'mkvmerge')
                           if writer == 'smalt' or (name != 'amr' if writer == 'ffmpeg' else name in ('matroska', 'webm'))]
                for kind, some in (('writer', [f'{name} by {writer}' for writer in writers]),
                                   ('length', ('up to 12 s', 'over 12 s')), ('damage', ('none', 'cut', 'flip'))):
                    for value in some:
                        kinds[kind, value].add(subject)
    return {(kind, value, subject, operation, part) for (kind, value), named in kinds.items() for subject in named
            for operation, parts in OPERATIONS.items() for part in parts if part != 'offset' or 'beside' in subject}


def read(files):
    rows, containers = [], {}
    for file in files:
        for line in Path(file).read_text(encoding='utf-8').splitlines():
            row = json.loads(line)
            containers.update(row.get('containers', {}))
            if 'input' in row:
                rows.append(row)
    return rows, containers


def state(judges):
    return '+'.join(sorted(name for name in judges if name != 'own')) or ('own' if judges else 'empty')


LIMITS = HERE / 'structured-limits.tsv'
CELLS = HERE / 'structured-cells.tsv'
REFUSALS = HERE / 'structured-refusals.tsv'
# the fine cells, and those that have to be filled: any input of a track, a codec, a container, or a codec in a container
FINE = ('writer', 'codec', 'length', 'damage')
COARSE = ('any track', 'any codec', 'any container', 'pair')
KINDS = COARSE + FINE
# a codec in a container is played, sought and copied with its samples compared; the rest is asked of either alone
PAIRED = {(operation, 'samples') for operation in ('play', 'seek', 'copy from', 'copy into')}
# what a row of the limits can make of a cell without an outside judge
MARKS = ('enough', 'check', 'none', 'limit')


def coarse(cell):
    """Returns the coarse cells that a fine one belongs to."""
    kind, value, subject, operation, part = cell
    if kind != 'codec':
        return []
    codec, container = value.split(' in ')
    cells = [('any track', 'any', subject, operation, part), ('any codec', codec, 'any', operation, part),
             ('any container', container, 'any', operation, part)]
    return cells + [('pair', value, 'any', operation, part)] if (operation, part) in PAIRED else cells


def together(cells):
    """Adds to the fine cells the coarse ones, each with the judges of all that belong to it."""
    every = collections.defaultdict(collections.Counter)
    for cell, judges in cells.items():
        for key in [cell, *coarse(cell)]:
            every[key].update(judges)
    return every


def limits():
    """
    Reads what to make of cells that no outside tool fills: a mark, five patterns, one for each part of a cell, and the
    reason. "enough=<operation>:<property>": the word of Smalt is enough there as long as an outside tool judges the named
    cell of the same input, which Smalt compares it with; "check": another check of the harness compares it; "none": there
    is nothing to compare; "limit": nobody compares it.
    """
    lines = [line.split('\t') for line in LIMITS.read_text(encoding='utf-8').splitlines() if line and line[0] != '#']
    wrong = [line for line in lines if len(line) != 7 or not line[6].strip() or not re.fullmatch(
        r'check|none|limit|enough=[a-z ]+:[a-z]+', line[0])]
    if wrong:
        raise SystemExit(f'{LIMITS.name}: not a mark, five patterns and a reason: {wrong[0]}')
    return [(tuple(re.compile(part) for part in line[1:6]), line[6], *(line[0] + '=').split('=')[:2]) for line in lines]


def limit(cell, known, states):
    """
    Returns the first row that says something about a cell. That its own word is enough holds only where there is one, and
    where an outside tool judges what the row names; that there is nothing to compare only where nothing was compared.
    """
    state = states[cell]
    marks = ('enough', 'check', 'limit') if state == 'own' else ('check', 'none', 'limit')
    return next((row for row in known if row[2] in marks and all(part.fullmatch(text) for part, text in zip(row[0], cell))
                 and (row[2] != 'enough' or outside(states.get((*cell[:3], *row[3].split(':')), 'empty')))), None)


def outside(state):
    return state not in ('own', 'empty', *MARKS)


def held(cells):
    """Says how many cells there are of each kind and state, which the saved file states of itself."""
    count = collections.Counter((cell[0], 'own' if state in ('own', 'enough') else 'outside') for cell, state in cells.items())
    return '# holds ' + ', '.join(f'{kind} {state} {number}' for (kind, state), number in sorted(count.items()))


def saved():
    """Reads the cells of the last run that was accepted, and what is wrong with the file."""
    if not CELLS.exists():
        return {}, [f'{CELLS.name} is missing: nothing says what a run has to compare']
    cells = {}
    text = CELLS.read_text(encoding='utf-8').splitlines()
    for line in text:
        if line and line[0] != '#':
            kind, value, subject, operation, *parts = line.split('\t')
            cells.update({(kind, value, subject, operation, part.split('=')[0]): part.split('=')[1] for part in parts})
    states = [line for line in text if line.startswith('# holds')]
    return cells, [] if cells and states == [held(cells)] else [
        f'{CELLS.name} does not hold what it says: {held(cells)}, but {states}; "fuzz.py table --save" writes it']


def weaker(before, now):
    """Whether a cell is compared by less than it was."""
    return now in ('empty', 'none', 'limit', 'check') or before not in ('own', 'enough') and now in ('own', 'enough')


def rank(cell):
    kind, value, subject, operation, part = cell
    return KINDS.index(kind), value, subject, list(OPERATIONS).index(operation), OPERATIONS[operation].index(part)


def lines(states):
    """Returns the cells that something was compared for as the lines of the saved file, those of one operation together."""
    grouped = collections.defaultdict(list)
    for cell in sorted(states, key=rank):
        if states[cell] not in ('empty', 'none', 'limit', 'check'):
            grouped[cell[:4]].append(f'{cell[4]}={states[cell]}')
    return ['\t'.join(cell + tuple(parts)) for cell, parts in grouped.items()]


HEADER = '''# What the whole list of the structured inputs compared when this was accepted, and by which tool ("own": Smalt itself or
# what was written; "enough": the same, and structured-limits.tsv says why that is enough). Written by "fuzz.py table
# --save"; a cell that a later run no longer fills, or fills only with Smalt itself, fails that run.
'''


def save(states, smaller=False):
    """Writes the cells; where fewer are compared than before, only if that is asked for. Returns what goes."""
    gone = [' / '.join(cell) + f': was compared by {before}, now {states.get(cell, "empty")}'
            for cell, before in saved()[0].items() if weaker(before, states.get(cell, 'empty'))]
    wrong = saved()[1]
    if wrong and not smaller:
        raise SystemExit('\n'.join([*wrong, 'nothing tells what would be lost; --save --smaller writes a new one all the same']))
    if gone and not smaller:
        raise SystemExit('\n'.join([*gone, f'{len(gone)} cells would go from {CELLS.name}; --save --smaller takes them away']))
    kept = {cell: state for cell, state in states.items() if state not in ('empty', 'none', 'limit', 'check')}
    CELLS.write_text(HEADER + held(kept) + '\n' + ''.join(f'{line}\n' for line in lines(states)), encoding='utf-8', newline='\n')
    return gone


def judge(rows, containers, whole=True):
    """
    Returns the state of every cell and what is wrong with them. Of a run of a part of the list ({@code whole} is false)
    an empty cell says nothing, but a rule that no line knows and a refusal that the documentation does not name do.
    """
    cells, unknown, refused = fill(rows)
    cells = together(cells)
    problems = [f'no line of {RULES.name} fits the rule {rule} of the step {step}' for step, rule in sorted(unknown)]
    promised = [line.split('\t')[:2] for line in REFUSALS.read_text(encoding='utf-8').splitlines()
                if line and line[0] != '#']
    problems += [f'{container}: Smalt refuses {what}, which the documentation does not say' for container, what
                 in sorted(refused) if not any(
                 what == other and fnmatch.fnmatchcase(container, form) for form, other in promised)]
    fine = possible(containers)
    every = fine | {key for cell in fine for key in coarse(cell)} | set(cells)
    states = {cell: state(cells.get(cell, {})) for cell in every}
    known, used, compared = limits(), set(), dict(states)
    for cell in sorted(states, key=rank):
        if states[cell] in ('own', 'empty'):
            row = limit(cell, known, compared)
            if row is not None:
                used.add(row[1])
                states[cell] = row[2]
            elif whole and cell[0] in COARSE:
                problems.append(('nothing looks at ' if states[cell] == 'empty' else 'only Smalt itself judges ')
                                + ' / '.join(cell) + f', and {LIMITS.name} does not say why')
    if whole:
        problems += [f'{LIMITS.name}: no cell needs this row: {reason}' for _, reason, *_ in known if reason not in used]
        before_all, wrong = saved()
        problems += wrong
        for cell, before in before_all.items():
            now = states.get(cell, 'empty')
            if weaker(before, now):
                problems.append(' / '.join(cell) + f': was compared by {before}, now {now}')
    return states, problems, refused


def counts(states, kinds):
    """Counts the cells of some kinds: judged by an outside tool, enough, by another check, own, empty, limit, none."""
    return collections.Counter('outside' if outside(name) else name
                               for cell, name in states.items() if cell[0] in kinds)


def page(states, refused):
    """Returns the table as Markdown: for each kind a table of what is compared, by the operation."""
    text = ['# What the structured inputs compare', '']
    for title, kinds in (('Cells that have to be judged', COARSE), ('Fine cells', FINE)):
        count = counts(states, kinds)
        judged = count['outside'] + count['enough'] + count['check']
        text += [f'{title}: {sum(count.values())}. Judged {judged} ({count["outside"]} by an outside tool, {count["enough"]} '
                 f'where the word of Smalt is enough, {count["check"]} by another check), only by Smalt itself {count["own"]}, '
                 f'listed limit {count["limit"]}, empty {count["empty"]}; does not apply {count["none"]}.', '']
    marks = {'empty': '**empty**', 'own': '**own**', 'none': 'n/a'}
    for kind in KINDS:
        text += [f'## By {kind}', '', f'| {kind} | track | ' + ' | '.join(OPERATIONS) + ' |',
                 '|' + '---|' * (len(OPERATIONS) + 2)]
        for value, subject in sorted({cell[1:3] for cell in states if cell[0] == kind}):
            row = []
            for operation, parts in OPERATIONS.items():
                row.append('<br>'.join(f'{part} {marks.get(states[key], states[key])}' for part in parts
                                       if (key := (kind, value, subject, operation, part)) in states))
            text.append(f'| {value} | {subject} | ' + ' | '.join(row) + ' |')
        text.append('')
    text += ['## Why a cell has no outside tool', '', '| mark | kind | value | track | operation | property | reason |',
             '|---|---|---|---|---|---|---|']
    text += [f'| {mark}{" by " + link.replace(":", ", ") if link else ""} | ' + ' | '.join(part.pattern.replace('|', ' or ') for part in parts) + f' | {reason} |'
             for parts, reason, mark, link in limits()]
    text += ['', '## What Smalt refuses as not supported', '', '| container | what | inputs |', '|---|---|---|']
    text += [f'| {container} | {what} | {times} |' for (container, what), times in sorted(refused.items())]
    return '\n'.join(text) + '\n'
