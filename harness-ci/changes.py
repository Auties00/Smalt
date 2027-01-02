"""Measures what the harness notices: 200 small PLANTED ERRORS in lines that it runs, drawn by a seed and made in the checkout of these jobs alone.
changes.py plant: makes the changes, each behind a switch, and compiles. changes.py base K/N: runs the checks without a change and notes which case runs
which changed line. changes.py try K/N: turns each change on, runs cases that reach it, and repeats what differs beside a run without the change."""
import collections, concurrent.futures, glob, itertools, json, os, pathlib, random, re, signal, subprocess, sys, threading, time

ROOT = pathlib.Path(__file__).resolve().parents[1]
HERE = ROOT / 'harness-ci/changes'
OUT = ROOT / 'harness-out'
MAIN = ['core', 'image', 'audio', 'video', 'mpeg', 'capture', 'desktop', 'aot']
VM = ['-Xmx3g', '--add-modules', 'jdk.incubator.vector,jdk.management', '--enable-native-access=ALL-UNNAMED', '-XX:+EnableDynamicAgentLoading', '-Dsmalt.simd=true']
CHECKS = {'it': ['siblings', 'extremes', 'edits', 'reader', 'ways', 'quality', 'join', 'cost', 'privacy', 'content'],
          'desktop': ['ways', 'edits', 'reader', 'cost', 'content'], 'capture': ['replay']}
# what package 16 added: cases, and rules in cases that were there
NEW_CHECK = {'content'}
NEW_RULE = re.compile(r'content|control-each|image-sequence|^pause|^joined')
NOISE = re.compile(r'allocated|processor|growth|budget|unsteady|\.bytes\b')
REPOSITORY = pathlib.Path.home() / '.m2/repository'


def jars():
    return [str(REPOSITORY / line.strip()) for line in (HERE / 'jars.txt').read_text().splitlines() if line.strip()]


def path(*first):
    return os.pathsep.join([*first, *[str(ROOT / m / 'target/classes') for m in MAIN], *[str(ROOT / m / 'target/test-classes') for m in MAIN + ['it']], *jars()])


def maven():
    for attempt in range(3):
        done = subprocess.run(['mvn', '-B', '-ntp', '-q', '-Pharness', 'test-compile'], cwd=ROOT, capture_output=True, text=True)
        if not done.returncode:
            return
        print(done.stdout[-3000:], flush=True)
    sys.exit('the build failed')


def plant():
    maven()
    missing = [jar for jar in jars() if not os.path.exists(jar)]
    print('missing jars', missing)
    target = ROOT / 'core/src/main/java/com/github/auties00/smalt/mut'
    target.mkdir(parents=True)
    (target / 'M.java').write_text((HERE / 'M.java').read_text())
    module = ROOT / 'core/src/main/java/module-info.java'
    text = module.read_text()
    line = '    exports com.github.auties00.smalt.io;'
    assert text.count(line) == 1
    module.write_text(text.replace(line, line + '\n    exports com.github.auties00.smalt.mut;'))
    work = OUT
    (work / 'sites.tsv').write_text((HERE / 'sites.tsv').read_text())
    number = 0
    for m in ['core', 'mpeg', 'video', 'image', 'audio', 'capture', 'desktop']:
        others = {'core': [], 'desktop': ['core', 'audio', 'image', 'mpeg', 'video']}.get(m, ['core', 'audio', 'image', 'mpeg', 'video', 'capture'])
        done = subprocess.run(['java', '-Xmx3g', str(HERE / 'Mutate.java'), m, str(ROOT), str(number), os.pathsep.join(str(ROOT / o / 'target/classes') for o in others)],
                              cwd=work, capture_output=True, text=True)
        print(done.stdout[-500:], done.stderr[-1500:], flush=True)
        done.check_returncode()
        number = 1 + max([int(l.split('\t')[0]) for f in work.glob('mutants-*.tsv') for l in f.read_text().splitlines()] + [number - 1])
    assert number == 200, number
    subprocess.run('rm -rf x[0-9]*', shell=True, cwd=work, check=True)
    subprocess.run([sys.executable, str(HERE / 'kit.py')], cwd=ROOT, env=dict(os.environ, KIT=str(ROOT)), check=True)
    (ROOT / 'it/src/test/java/com/github/auties00/smalt/harness/structured/ListLoop.java').write_text((HERE / 'ListLoop.java').read_text())
    maven()
    runner = ROOT / 'target/runner'
    runner.mkdir(parents=True, exist_ok=True)
    subprocess.run(['javac', '-nowarn', '-cp', path(), '-d', str(runner), str(HERE / 'Run.java')], check=True)
    diff = subprocess.run(['git', 'diff', '--', '*/src/main'], cwd=ROOT, capture_output=True, text=True).stdout
    (OUT / 'changes.diff').write_text(diff)


counter = itertools.count(1)
lock = threading.Lock()


def jvm(module, tags, limit, **environment):
    """Runs cases in an own JVM; returns their reports and whether the time was up. Every JVM has its own fork number, or two share a directory."""
    with lock:
        fork = next(counter)
    temporary = ROOT / f'target/tmp/{fork}'
    temporary.mkdir(parents=True)
    log = OUT / 'logs' / f'{fork}.txt'
    log.parent.mkdir(exist_ok=True)
    env = {k: v for k, v in os.environ.items() if not k.startswith('SMALT_MUT')}
    env.update(environment)
    with open(log, 'w') as out:
        process = subprocess.Popen(['java', *VM, f'-Dsmalt.test.fork=fork-{fork}', f'-Dsmalt.harness.corpus={ROOT}/target/harness-corpus', f'-Djava.io.tmpdir={temporary}',
                                    '-cp', path() + os.pathsep + str(ROOT / 'target/runner'), 'Run', 'target/test-classes', ','.join('harness-' + t for t in tags)],
                                   cwd=ROOT / module, env=env, stdout=out, stderr=subprocess.STDOUT, start_new_session=True)
        try:
            process.wait(limit)
            late = False
        except subprocess.TimeoutExpired:
            os.killpg(process.pid, signal.SIGKILL)
            process.wait()
            late = True
    rows = {}
    for report in (ROOT / module / 'target/harness').glob(f'*-{process.pid}.jsonl'):
        rows.update(read(report))
        if 'SMALT_MUT_LOG' not in environment:
            report.unlink()
    subprocess.run(['rm', '-rf', str(temporary)])
    return rows, late, process.pid


def read(report):
    rows = {}
    for line in open(report, encoding='utf-8', errors='replace'):
        try:
            row = json.loads(line)
        except ValueError:
            continue
        if 'input' in row:
            rows[row['check'] + '|' + row['input']] = row
    return rows


def structured(mode, *arguments, limit=3000, **environment):
    with lock:
        fork = next(counter)
    temporary = ROOT / f'target/tmp/{fork}'
    temporary.mkdir(parents=True)
    with open(OUT / f'list-{fork}.log', 'w') as out:
        try:
            subprocess.run(['java', *VM, f'-Dsmalt.test.fork=fork-{fork}', f'-Dsmalt.harness.corpus={ROOT}/target/harness-corpus', f'-Djava.io.tmpdir={temporary}', '-cp', path(),
                            'com.github.auties00.smalt.harness.structured.ListLoop', mode, *map(str, arguments)], cwd=ROOT / 'it', env=dict(os.environ, **environment), stdout=out,
                           stderr=subprocess.STDOUT, timeout=limit)
        except subprocess.TimeoutExpired:
            print('the list took too long', flush=True)


def base(k, n):
    (OUT / 'hits').mkdir()
    jobs = [(m, c) for m, checks in CHECKS.items() for c in checks]
    def one(job):
        module, check = job
        start = time.time()
        rows, late, pid = jvm(module, [check], 9000, SMALT_MUT_LOG=str(OUT / 'hits' / f'{module}-{check}'), SMALT_HARNESS_SHARD=f'{k}/{n}')
        for report in (ROOT / module / 'target/harness').glob(f'*-{pid}.jsonl'):
            report.rename(OUT / f'base-{module}-{report.name}')
        print(module, check, len(rows), late, round(time.time() - start), flush=True)
    with concurrent.futures.ThreadPoolExecutor(2) as pool:
        list(pool.map(one, jobs))
    if k == n:
        structured('base', HERE / 'list260.txt', OUT / 'list-base.tsv', limit=7200, SMALT_MUT_LOG=str(OUT / 'hits' / 'list'))


def broken(row):
    found = {}
    details = row.get('details', {})
    for b in details.get('broken', []):
        found.setdefault(str(b.get('rule')), []).append(str(b.get('message')))
    if row['verdict'] == 'error':
        found['ERROR'] = [str(details.get('error'))[:200]]
    return found


def differs(before, after):
    """Returns what a case says with a change and not without: rules that were kept before."""
    old = broken(before)
    found = [(rule, messages[0][:200]) for rule, messages in broken(after).items() if rule not in old and not NOISE.search(rule + ' ' + messages[0][:80])]
    if after['verdict'] == 'skip' and before['verdict'] != 'skip':
        found.append(('SKIP', str(after['details'].get('error'))[:200]))
    return found


def attempt(k, n):
    rows, hits, uses = {}, collections.defaultdict(set), collections.defaultdict(set)
    for file in glob.glob(str(ROOT / 'base/**/base-*.jsonl'), recursive=True):
        module = os.path.basename(file).split('-')[1]
        for case, row in read(file).items():
            rows[case] = (module, row)
    listed, listusers = collections.defaultdict(set), collections.defaultdict(set)
    for file in glob.glob(str(ROOT / 'base/**/hits/*'), recursive=True):
        for line in open(file, encoding='utf-8', errors='replace'):
            part = line.rstrip('\n').split('\t')
            if len(part) < 3:
                continue
            if part[2].startswith('list|'):
                (listed if part[0] == 'H' else listusers)[part[1]].add(part[2][5:])
            else:
                (hits if part[0] == 'H' else uses)[part[1]].add(part[2])
    def users(file, seen):
        for where in uses.get(file, ()):
            if where not in seen:
                seen.add(where)
                if where.startswith('corpus|'):
                    yield from users(where[7:], seen)
                elif '|' in where:
                    yield where
    changes = [line.split('\t') for file in glob.glob(str(ROOT / 'planted/**/mutants-*.tsv'), recursive=True) for line in open(file, encoding='utf-8').read().splitlines()]
    changes = sorted((c for c in changes if c[0] != '-1'), key=lambda c: int(c[0]))
    listbase = glob.glob(str(ROOT / 'base/**/list-base.tsv'), recursive=True)[0]
    timed = {line.split('\t')[1]: int(re.search(r'ms=(\d+)', line)[1]) for line in open(listbase, encoding='utf-8')}

    def one(change):
        number, began = change[0], time.time()
        reach, files = set(), set()
        for where in hits.get(number, ()):
            if where.startswith('corpus|'):
                files.add(where[7:])
                reach |= set(users(where[7:], set()))
            elif '|' in where:
                reach.add(where)
        known = {case for case in reach if case in rows and rows[case][1]['verdict'] != 'skip'}
        switch = dict(SMALT_MUT=number, SMALT_MUT_FILES=','.join(sorted(files)))
        result = dict(change=change, reach=len(known), old=None, new=None, ran={'old': 0, 'new': 0}, unsure=[])

        def cases(chosen, module, **environment):
            pattern = '^(?:' + '|'.join(re.sub(r'([.()\[\]{}+*?^$|\\])', r'\\\1', c.split('|', 1)[1]) for c in chosen) + ')$'
            expected = sum(rows[c][1].get('ms', 5000) for c in chosen) / 1000
            return jvm(module, sorted({c.split('|')[0] for c in chosen}), 300 + 8 * expected, SMALT_HARNESS_CASE=pattern, **environment)[:2]

        for kind in ('old', 'new'):
            # the cost of a case is not looked at, only whether it still says the same
            pool = [c for c in known if (c.split('|')[0] in NEW_CHECK or bool(NEW_RULE.search(c.split('|', 1)[1].split(':')[0]))) == (kind == 'new')]
            by = collections.defaultdict(list)
            for c in sorted(pool):
                by[c.split('|')[0]].append(c)
            for group in by.values():
                random.Random(int(number)).shuffle(group)
                group.sort(key=lambda c: (rows[c][1]['verdict'] != 'pass', rows[c][1].get('ms', 0) > 15000))
            order = [c for turn in itertools.zip_longest(*by.values()) for c in turn if c]
            spent = 0
            for size, most in ((6, 60), (15, 150), (40, 240)):
                taken, total = [], 0
                while order and len(taken) < size and total < most:
                    c = order.pop(0)
                    taken.append(c)
                    total += rows[c][1].get('ms', 5000) / 1000
                for module in sorted({rows[c][0] for c in taken}):
                    mine = [c for c in taken if rows[c][0] == module]
                    after, late = cases(mine, module, **switch)
                    result['ran'][kind] += len(after)
                    signs = [(c, *d) for c in after if c in rows for d in differs(rows[c][1], after[c])]
                    lost = [c for c in mine if c not in after]
                    if late and not signs and lost:
                        signs = [(lost[0], 'HANG', 'no end in eight times the time')]
                    if signs:
                        suspects = list(dict.fromkeys(s[0] for s in signs))[:4]
                        again, still = cases(suspects, module, **switch)
                        control, _ = cases(suspects, module)
                        for c, rule, message in signs:
                            if rule == 'HANG':
                                sure = still and c in control
                            else:
                                sure = c in again and c in control and any(d[0] == rule for d in differs(control[c], again[c]))
                            if not sure:
                                result['unsure'].append((c, rule, message))
                                continue
                            slot = 'new' if kind == 'new' or NEW_RULE.search(rule) else 'old'
                            if not result[slot]:
                                result[slot] = (c, rule, message)
                if result[kind]:
                    break
        if not result['old'] and number in listed or any(f in listusers for f in files):
            chosen = set(listed.get(number, ()))
            for f in files:
                chosen |= listusers.get(f, set())
            chosen = sorted((c for c in chosen if c in timed), key=lambda c: (timed[c] > 40000, random.Random(c + number).random()))[:5]
            if chosen and not result['old']:
                plan, after, again = (ROOT / f'target/list-{number}-{x}.tsv' for x in 'pac')
                plan.write_text(f"{number}\t{','.join(chosen)}\t{','.join(sorted(files))}\n")
                structured('mut', plan, HERE / 'list260.txt', after)
                structured('mut', plan, HERE / 'list260.txt', again)
                control = ROOT / f'target/list-{number}-0.tsv'
                plan.write_text(f"-1\t{','.join(chosen)}\t\n")
                structured('mut', plan, HERE / 'list260.txt', control)
                def signs(file):
                    found = {}
                    for line in open(file, encoding='utf-8') if file.exists() else ():
                        a, c, verdict, details = line.rstrip('\n').split('\t', 3)
                        s = {f.split(' :: ')[0] for f in json.loads(details)['f']} if details else set()
                        found[c] = s | ({verdict.split(' ms=')[0]} if not verdict.startswith('ok') else set())
                    return found
                x, y, z = signs(after), signs(again), signs(control)
                result['ran']['list'] = len(x)
                both = [(c, s) for c in x if c in z for s in x[c] & y.get(c, set()) - z[c]]
                if both:
                    result['old'] = ('list|' + both[0][0], 'list', both[0][1][:200])
        result['seconds'] = round(time.time() - began)
        with lock, open(OUT / f'result-{k}.jsonl', 'a') as out:
            out.write(json.dumps(result) + '\n')
        print(number, change[2].split('/')[-1], change[3], 'old' if result['old'] else '-', 'new' if result['new'] else '-', result['reach'], result['ran'], result['seconds'], flush=True)

    mine = changes[k - 1::n]
    with concurrent.futures.ThreadPoolExecutor(2) as pool:
        for done in [pool.submit(one, c) for c in mine]:
            try:
                done.result()
            except Exception as problem:
                print('PROBLEM', repr(problem), flush=True)


OUT.mkdir(exist_ok=True)
if sys.argv[1] == 'plant':
    plant()
else:
    (base if sys.argv[1] == 'base' else attempt)(*map(int, sys.argv[2].split('/')))
