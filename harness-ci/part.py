"""One part of the round that judges a fix. part.py plan prints the parts of plan.json; part.py run runs the one in the variable PART,
part.py live <arguments> the live check. HEAD holds the code with the fix, HEAD^ the unchanged Smalt with the same harness: each part runs
both on the same machine, one after the other, and then what differs twice more on both sides."""
import glob, json, os, pathlib, re, shutil, subprocess, sys, time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import judge

ROOT = pathlib.Path(__file__).resolve().parents[1]
SIDES = {'before': ROOT.parent / 'before', 'after': ROOT}
OUT = ROOT / 'harness-out'
START = time.time()
# so many cases that differ are run once more; more are no noise, and the report names them without a repetition
REPEATED = 60
STATUS = {}


def say(**values):
    STATUS.update(values, seconds=round(time.time() - START))
    OUT.mkdir(exist_ok=True)
    (OUT / 'status.json').write_text(json.dumps(STATUS, indent=1))
    print(values, flush=True)


def fail(error):
    say(error=error)
    sys.exit(error)


def bounded(command, folder, log, limit, **options):
    log.parent.mkdir(parents=True, exist_ok=True)
    with open(log, 'w') as out:
        process = subprocess.Popen(command, cwd=folder, stdout=out, stderr=subprocess.STDOUT, start_new_session=os.name != 'nt', **options)
        try:
            return process.wait(max(1, limit))
        except subprocess.TimeoutExpired:
            subprocess.run(['taskkill', '/F', '/T', '/PID', str(process.pid)]) if os.name == 'nt' else os.killpg(process.pid, 9)
            return 'time limit'


def prepare():
    if not SIDES['before'].exists():
        subprocess.run(['git', 'worktree', 'add', '--detach', str(SIDES['before']), 'HEAD^'], cwd=ROOT, check=True)
    # nothing but the code under test may be another: the harness, its tables and the saved results are those of both sides
    names = subprocess.run(['git', 'diff', '--name-only', 'HEAD^', 'HEAD'], cwd=ROOT, check=True, capture_output=True, text=True).stdout.split('\n')
    say(changed=[name for name in names if name])


WIDTH = """public class Width { public static void main(String[] a) { System.out.println(com.github.auties00.smalt.internal.simd.Simd.preferredBits()); } }
"""


def mode(part):
    """Sets the width of the vectors for every JVM of this part, and ends the part if Smalt does not use it. Returns the arguments for Maven."""
    wanted = part.get('mode') or {}
    if wanted:
        # every JVM of the run says at its end what it used
        (OUT / 'width').mkdir(exist_ok=True)
        jar, classes = OUT.parent / 'harness-out-width.jar', OUT / 'width-classes'
        subprocess.run(['javac', '-d', str(classes), str(ROOT / 'harness-ci/WidthAgent.java')], check=True)
        (classes / 'm.txt').write_text('Premain-Class: WidthAgent\n')
        subprocess.run(['jar', 'cfm', str(jar), str(classes / 'm.txt'), '-C', str(classes), '.'], check=True)
        os.environ['JAVA_TOOL_OPTIONS'] = ' '.join([*wanted['jvm'], f'-javaagent:{jar}={OUT}/width'])
    file = OUT / 'Width.java'
    file.write_text(WIDTH)
    for side in SIDES:
        said = subprocess.run(['java', '--add-modules', 'jdk.incubator.vector', '-cp', str(SIDES[side] / 'core/target/classes'), str(file)], capture_output=True, text=True)
        bits = int(said.stdout.strip() or -1)
        say(**{f'bits-{side}': bits})
        if wanted and bits != wanted['bits']:
            fail(f'the vectors of {side} have {bits} bits and not {wanted["bits"]}: {said.stderr[-300:]}')
    return ['--', *wanted['maven']] if wanted.get('maven') else []


def used(part, name):
    """Ends the part if a JVM that ran the cases of a mode used another width than the one asked for, or if none said it."""
    if not part.get('mode'):
        return
    said = [path.read_text().split(' ', 1) for path in (OUT / 'width').glob('*.txt')]
    ran = [int(bits) for bits, command in said if 'surefire' in command or 'StructuredTool' in command]
    say(**{f'width-after-{name}': {str(bits): ran.count(bits) for bits in set(ran)}})
    for path in (OUT / 'width').glob('*.txt'):
        path.unlink()
    if not ran or set(ran) != {part['mode']['bits']}:
        fail(f'{name}: the JVMs that ran the cases used {sorted(set(ran))} bits and not {part["mode"]["bits"]}')


def build(side):
    for attempt in range(3):
        code = bounded([shutil.which('mvn'), '-B', '-ntp', '-q', '-Pharness', 'test-compile'], SIDES[side], OUT / f'build-{side}.log', 3600)
        if not code:
            return
        time.sleep(60)
    print((OUT / f'build-{side}.log').read_text()[-3000:])
    fail(f'{side} does not build')


def checked(run, side, number, left, case=None, extra=()):
    """Runs a check on one side, keeps its reports and returns its rows."""
    command = [sys.executable, 'tools/harness/harness.py', 'run', '--check', run['check']]
    if run.get('shard') and not case:
        command += ['--shard', run['shard']]
    if case or run.get('case'):
        command += ['--case', case or run['case']]
    folder = OUT / side / f'run-{run["check"]}-{number}'
    code = bounded([*command, *extra], SIDES[side], folder / 'log.txt', left)
    for path in SIDES[side].glob('*/target/harness/*.jsonl'):
        shutil.copy(path, folder / f'{path.parents[2].name}-{path.name}')
    for path in SIDES[side].glob('*/target/harness/pictures/*') if number == 0 else []:
        (folder / 'pictures').mkdir(exist_ok=True)
        shutil.copy(path, folder / 'pictures')
    say(**{f'{side}-{run["check"]}-{number}': code})
    if code == 'time limit':
        fail(f'{side} {run["check"]} ran out of time')
    return judge.reports(sorted(folder.glob('*.jsonl')))[0]


def harness(run, end, extra=()):
    befores, afters = [checked(run, 'before', 0, end - time.time(), extra=extra)], [checked(run, 'after', 0, end - time.time(), extra=extra)]
    for number in (1, 2):
        steady, _ = judge.compared(befores, afters)
        cases = judge.to_repeat(steady)
        say(**{f'differ-{run["check"]}-{number - 1}': len(cases)})
        if not cases or end - time.time() < 900:
            break
        pattern = '^(' + '|'.join(re.escape(case) for case in cases[:REPEATED]) + ')$'
        befores.append(checked(run, 'before', number, end - time.time(), pattern, extra))
        afters.append(checked(run, 'after', number, end - time.time(), pattern, extra))


def listed(end, other=None):
    """The whole structured list on both sides, and every input that differs from the saved results once more alone."""
    sys.path.insert(0, str(SIDES['before'] / 'tools/fuzz'))
    import fuzz, unchanged
    (OUT / 'fuzz').mkdir(parents=True, exist_ok=True)
    # the judge is the unchanged side: its rows name the bugs, and its saved results say what was
    for name in ('structured-failures.tsv.gz', 'structured-known.tsv', 'unchanged.py'):
        shutil.copy(SIDES['before'] / 'tools/fuzz' / name, OUT / 'fuzz')
    def batch(side, lines, name):
        file = OUT / f'{name}.lst'
        file.write_text(''.join(line + '\n' for line in lines), encoding='utf-8')
        code = bounded([sys.executable, 'tools/fuzz/fuzz.py', 'batch', str(file), '--known', '--jobs', '4' if len(lines) > 40 else '1', '--time', str(int(end - time.time())),
                        '--out', str(OUT / f'{name}.jsonl')], SIDES[side], OUT / f'{name}.log', end - time.time())
        say(**{name: code})
        return {row['input']: row for row in map(json.loads, filter(str.strip, (OUT / f'{name}.jsonl').read_text(encoding='utf-8').splitlines())) if 'input' in row}
    saved = unchanged.read(fuzz.EXPECTED)
    if other:
        (OUT / 'fuzz/mode').write_text(other['name'])
    for side in SIDES:
        subprocess.run([sys.executable, 'tools/fuzz/fuzz.py', 'build', '--online', '--select', 'it:StructuredFuzzTest'], cwd=SIDES[side], check=True)
        rows = batch(side, list(saved), f'{side}-list')
    if other:
        # in another mode the unchanged Smalt on this machine says what was
        first = {row['input']: row for row in map(json.loads, filter(str.strip, (OUT / 'before-list.jsonl').read_text(encoding='utf-8').splitlines())) if 'input' in row}
        saved = judge.taken(unchanged, saved, first)
    worse = list(dict.fromkeys(text for text, _ in unchanged.compare(saved, rows)[0]))
    say(worse=len(worse))
    if worse and len(worse) <= 300:
        batch('after', worse, 'after-list-again')
    # what the unchanged Smalt says now, to be saved anew where it differs from before
    unchanged.write(OUT / 'fuzz/saved-anew.tsv.gz', {row['input']: row for row in map(json.loads, filter(str.strip, (OUT / 'before-list.jsonl').read_text(
        encoding='utf-8').splitlines())) if 'input' in row})


def units(side, end):
    """All unit tests of all modules on one side; the failed classes run once more."""
    # by its path: Windows would look for a bash in its own folder first, and find the one of WSL
    shell = shutil.which('bash')
    forks = os.environ.get('SMALT_TEST_FORKS', '').split()
    code = bounded([shell, '.github/scripts/mvn-tests.sh', 'verify', *forks, '-Dsmalt.test.simd=true'], SIDES[side], OUT / f'unit-{side}.log', end - time.time())
    say(**{f'unit-{side}': code})
    def keep(name):
        for path in SIDES[side].glob('*/target/surefire-reports/TEST-*.xml'):
            target = OUT / side / name / path.parents[2].name
            target.mkdir(parents=True, exist_ok=True)
            shutil.copy(path, target)
            path.unlink()
    keep('unit')
    if code == 'time limit':
        fail(f'the unit tests of {side} ran out of time')
    if not (OUT / side / 'unit').exists():
        fail(f'no unit test of {side} ran')
    failed = sorted({key[1].split('.')[-1].split('$')[0] for key, said in judge.tests(OUT / side / 'unit').items() if said[0] == 'fail'})
    if failed and len(failed) <= 60 and side == 'after':
        bounded([shell, '.github/scripts/mvn-tests.sh', 'test', '-Dsmalt.test.simd=true', '-Dtest=' + ','.join(failed), '-Dsurefire.failIfNoSpecifiedTests=false'], SIDES[side],
                OUT / 'unit-again.log', end - time.time())
        keep('unit-again')


def main():
    if sys.argv[1] == 'plan':
        parts = json.loads((ROOT / 'harness-ci/plan.json').read_text())['parts']
        assert len({part['id'] for part in parts}) == len(parts) <= 256
        for name in ('parts', 'units', 'lives', 'hosted'):
            print(f'{name}=' + json.dumps([part for part in parts if part.get('kind', 'parts') == name]))
        return
    part = json.loads(os.environ['PART'])
    end = START + part.get('minutes', 320) * 60
    say(part=part)
    prepare()
    (OUT / 'known.tsv').write_bytes((SIDES['before'] / 'tools/harness/known.tsv').read_bytes())
    if (ROOT / 'oracle-versions.tsv').exists():
        shutil.copy(ROOT / 'oracle-versions.tsv', OUT)
    if pathlib.Path('/proc/cpuinfo').exists():
        say(processor=re.search('model name.*: (.*)', pathlib.Path('/proc/cpuinfo').read_text())[1])
    if part.get('kind') == 'units':
        units(part['side'], end)
    elif sys.argv[1] == 'live':
        harness({'check': 'live'}, end, sys.argv[2:])
    else:
        if part.get('pinned'):
            # the tools that tools/testdata/oracles.tsv pins and CI uses, not those of this round
            os.environ['PATH'] = os.pathsep.join(entry for entry in os.environ['PATH'].split(os.pathsep) if not entry.endswith(('/harness-tools/bin', '/names')))
        for side in SIDES:
            build(side)
        extra = mode(part)
        for run in part['runs']:
            # the long films and books need more than a test JVM has
            more = extra or ['--', '-Dsmalt.test.jvmArgs=-Xmx6g'] if run['check'] == 'hosted' else extra
            listed(end, part.get('mode')) if run['check'] == 'list' else harness(run, end, more)
            used(part, run['check'])
    say(done=True)


if __name__ == '__main__':
    main()
