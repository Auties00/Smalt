"""One part of a round over the hosted files, one set or some after the other in the order of plan.json. part.py plan prints the parts of plan.json; part.py run runs the one in the
variable PART: all cases of its shard, and once more those that were left when a test machine ended or stood still."""
import json, os, pathlib, re, shutil, subprocess, sys, time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import judge, part as both

ROOT = pathlib.Path(__file__).resolve().parents[1]
OUT = ROOT / 'harness-out'
# a case that says nothing for so long hangs: the longest film has 43000 pictures of 4K, which two decoders show once
QUIET = 75 * 60
ROUNDS = 8


def reports():
    return sorted(ROOT.glob('*/target/harness/hosted-*.jsonl'))


def read(paths):
    """Returns the cases that were planned and those that ended, in the order of the report."""
    planned, ended = [], {}
    for path in paths:
        for line in path.read_text(encoding='utf-8', errors='replace').splitlines():
            try:
                row = json.loads(line)
            except ValueError:
                continue
            if 'planned' in row:
                planned.append(row['planned'])
            elif 'verdict' in row:
                ended[row['input']] = row['verdict']
    return planned, ended


def stop(process):
    try:
        os.killpg(process.pid, 9)
    except ProcessLookupError:
        pass
    process.wait()


def once(part, number, pattern, end, record=True):
    """Runs the check; returns its exit, or why it was stopped."""
    command = [sys.executable, 'tools/harness/harness.py', 'run', '--check', 'hosted', '--shard', part['shard']]
    if pattern:
        command += ['--case', pattern]
    options = '-Xmx6g'
    recorder = pathlib.Path.home() / 'recorder.jar'
    if record and recorder.exists():
        options += f' -javaagent:{recorder}=destfile={OUT}/lines.exec,append=true,includes=com.github.auties00.smalt.*'
    command += ['--', '-Dsmalt.test.jvmArgs=' + options]
    with open(OUT / f'{number}.log', 'w') as log:
        process = subprocess.Popen(command, cwd=ROOT, stdout=log, stderr=subprocess.STDOUT, start_new_session=True)
        size, since = -1, time.time()
        while process.poll() is None:
            time.sleep(10)
            now = sum(path.stat().st_size for path in reports())
            if now != size:
                size, since = now, time.time()
            if time.time() > end:
                stop(process)
                return 'time limit'
            # the build and the first listing come before the first line
            if size > 0 and time.time() - since > QUIET:
                stop(process)
                return 'stood still'
        return process.returncode


def main():
    part = json.loads(os.environ['PART'])
    OUT.mkdir()
    start = time.time()
    end = start + part.get('minutes', 285) * 60
    status = {'part': part, 'rounds': []}

    def say(**values):
        status.update(values, seconds=round(time.time() - start))
        (OUT / 'status.json').write_text(json.dumps(status, indent=1))

    for attempt in range(3):
        with open(OUT / 'build.log', 'w') as log:
            code = subprocess.run([shutil.which('mvn'), '-B', '-ntp', '-q', '-Pharness', 'test-compile'], cwd=ROOT, stdout=log,
                                  stderr=subprocess.STDOUT).returncode
        if not code:
            break
        time.sleep(60)
    say(build=code)
    if code:
        print((OUT / 'build.log').read_text()[-3000:])
        sys.exit(1)
    if part.get('classes'):
        # the record of the lines only fits the classes of this build
        subprocess.run(
            ['tar', 'czf', str(OUT / 'classes.tgz')] + [f'{module}/target/classes' for module in
                                                        ('core', 'image', 'audio', 'video', 'mpeg', 'capture', 'desktop', 'aot')],
            cwd=ROOT, check=True)
    pattern, tried, left = part.get('case'), {}, None
    for number in range(ROUNDS):
        # the second of two equal runs goes without the record of the lines
        code = once(part, number, pattern, end, record=not part.get('unrecorded'))
        for path in reports():
            # the next run of harness.py deletes the reports of this one
            shutil.copy(path, OUT / f'{number}-{path.parents[2].name}-{path.name}')
        planned, ended = read(sorted(OUT.glob('*.jsonl')))
        first = [case for cases in planned for case in cases]
        left = [case for case in dict.fromkeys(first) if case not in ended]
        status['rounds'].append({'exit': code, 'ended': len(ended), 'left': len(left), 'seconds': round(time.time() - start)})
        say(left=left[:200])
        print(status['rounds'][-1], flush=True)
        if not left or code == 'time limit' or end - time.time() < 600:
            break
        # the first case left of each list was running when the machine ended: it gets one more try
        for cases in planned:
            running = next((case for case in cases if case not in ended), None)
            if running:
                tried[running] = tried.get(running, 0) + 1
        again = [case for case in left if tried.get(case, 0) < 3]
        if not again:
            break
        # one argument may not grow without end: what does not fit comes in the next round
        pattern, length = [], 0
        for case in again:
            length += len(case) * 2
            if length < 60000:
                pattern.append(re.escape(case).replace('\\-', '-').replace('\\ ', ' '))
        pattern = '^(' + '|'.join(pattern) + ')$'
    if part.get('plain'):
        # the same cases on the same machine without the record of the lines: what the record costs
        began = time.time()
        code = once(part, 'plain', part.get('case'), end, record=False)
        (OUT / 'plain').mkdir()
        for path in reports():
            shutil.copy(path, OUT / 'plain' / f'{path.parents[2].name}-{path.name}')
        say(plain={'exit': code, 'seconds': round(time.time() - began)})
    # what differs from both rounds of the unchanged Smalt runs twice more on both sides, on this machine
    after, planned = judge.reports(sorted(OUT.glob('*.jsonl')))
    befores = [{at: run[at] for at in run if at in planned} for run in judge.base(ROOT / 'harness-ci/hosted-base.jsonl.gz')]
    differ = judge.to_repeat(judge.compared(befores, [after])[0])
    say(differ=len(differ), cases=differ[:200])
    if differ:
        both.prepare()
        both.STATUS.update(status)
        both.build('before')
        cases = '^(' + '|'.join(re.escape(case) for case in differ[:both.REPEATED]) + ')$'
        for number in (1, 2):
            for side in ('before', 'after'):
                if end + 3000 - time.time() > 600:
                    both.checked({'check': 'hosted'}, side, number, end + 3000 - time.time(), cases, ('--', '-Dsmalt.test.jvmArgs=-Xmx6g'))
        status.update(both.STATUS)
    say(done=True)


if __name__ == '__main__':
    main()
