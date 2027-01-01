"""One part of a round. part.py plan prints the parts of harness-ci/plan.json; part.py run runs the one in the variable PART."""
import glob, hashlib, json, os, pathlib, re, shutil, subprocess, sys, time

ROOT = pathlib.Path(__file__).resolve().parents[1]
OUT = ROOT / 'harness-out'
MODULES = ['core', 'image', 'audio', 'video', 'mpeg', 'capture', 'desktop', 'aot']


def classes():
    """Returns a hash of the main classes, to see that they stay the same during the run."""
    digest = hashlib.sha256()
    for module in MODULES:
        directory = ROOT / module / 'target' / 'classes'
        for file in sorted(path for path in directory.rglob('*') if path.is_file()):
            digest.update(file.relative_to(directory).as_posix().encode() + file.read_bytes())
    return digest.hexdigest()


def main():
    if sys.argv[1] == 'plan':
        parts = json.loads((ROOT / 'harness-ci/plan.json').read_text())['parts']
        assert len({part['id'] for part in parts}) == len(parts) <= 256
        print('parts=' + json.dumps([part for part in parts if not part.get('live')]))
        print('lives=' + json.dumps([part for part in parts if part.get('live')]))
        return
    part = json.loads(os.environ['PART'])
    OUT.mkdir()
    start = time.time()
    status = {'part': part, 'java': subprocess.run(['java', '-version'], capture_output=True, text=True).stderr.splitlines()[-1]}

    if pathlib.Path('/proc/cpuinfo').exists():
        # a coder that takes another way on another processor gives another file
        status['processor'] = re.search('model name.*: (.*)', pathlib.Path('/proc/cpuinfo').read_text())[1]

    def say(**values):
        status.update(values, seconds=round(time.time() - start))
        (OUT / 'status.json').write_text(json.dumps(status, indent=1))
        print(values, flush=True)

    if (ROOT / 'oracle-versions.tsv').exists():
        # the tools that judged, by their own word
        shutil.copy(ROOT / 'oracle-versions.tsv', OUT)
    for file, old, new in part.get('plant', []):
        # a planted bug, in the files of this machine alone: what the harness says of it is the result
        path = ROOT / file
        text = path.read_text(encoding='utf-8')
        assert text.count(old) == 1, (file, text.count(old))
        path.write_text(text.replace(old, new), encoding='utf-8')
    build = [shutil.which('mvn'), '-B', '-ntp', '-q', '-Pharness', 'test-compile']
    for attempt in range(3):
        with open(OUT / 'build.log', 'w') as log:
            code = subprocess.run(build, cwd=ROOT, stdout=log, stderr=subprocess.STDOUT).returncode
        if not code:
            break
        time.sleep(60)
    say(build=code)
    if code:
        print((OUT / 'build.log').read_text()[-3000:])
        sys.exit(1)
    if part.get('pinned'):
        # the tools that tools/testdata/oracles.tsv pins and CI uses, not those of this round
        os.environ['PATH'] = os.pathsep.join(entry for entry in os.environ['PATH'].split(os.pathsep)
                                             if not entry.endswith(('/harness-tools/bin', '/names')))
        say(ffmpeg=shutil.which('ffmpeg'), version=subprocess.run(['ffmpeg', '-version'], capture_output=True, text=True).stdout[:60])
    if part.get('direct'):
        # ffmpeg itself, without the launcher that gives it the whole path of a DASH manifest
        os.environ['PATH'] = str(pathlib.Path.home() / 'harness-tools/bin') + os.pathsep + os.environ['PATH']
        say(ffmpeg=shutil.which('ffmpeg'))
    before = classes()
    say(classes=before)
    # ends in time for the upload of what is there
    limit = part.get('minutes', 150) * 60
    if part.get('classes'):
        # the record of the lines only fits the classes of this build
        subprocess.run(['tar', 'czf', str(OUT / 'classes.tgz')] + [f'{module}/target/classes' for module in MODULES], cwd=ROOT, check=True)
    codes = {}
    for number, run in enumerate(part['runs']):
        name = f"{number}-{run['check']}"
        code = listed(run, limit, name) if run['check'] == 'list' else bounded(['bash', f"harness-ci/{run['script']}"], limit,
                OUT / f'{name}.log') if run['check'] == 'script' else checked(run, limit, name)
        # the next run of harness.py deletes the reports of this one
        for path in ROOT.glob('*/target/harness/*.jsonl'):
            shutil.copy(path, OUT / f'{name}-{path.parents[2].name}-{path.name}')
        codes[name] = code
        say(exits=codes)
    if part.get('keep'):
        # files that the tools of this machine made, to look at elsewhere
        for path in sorted((ROOT / 'target/harness-corpus').glob(part['keep'])):
            shutil.copy(path, OUT / f'corpus-{path.name}')
    if pathlib.Path('/tmp/chrome.log').exists():
        shutil.copy('/tmp/chrome.log', OUT / 'chrome.log')
    say(same=classes() == before)
    if not status['same']:
        sys.exit('the classes changed during the run')


def bounded(command, limit, log, **options):
    with open(log, 'w') as out:
        process = subprocess.Popen(command, cwd=ROOT, stdout=out, stderr=subprocess.STDOUT, start_new_session=os.name != 'nt', **options)
        try:
            return process.wait(limit)
        except subprocess.TimeoutExpired:
            subprocess.run(['taskkill', '/F', '/T', '/PID', str(process.pid)]) if os.name == 'nt' else os.killpg(process.pid, 9)
            return 'time limit'


def checked(part, limit, name):
    command = [sys.executable, 'tools/harness/harness.py', 'run', '--check', part['check']]
    if part.get('shard'):
        command += ['--shard', part['shard']]
    if part.get('case'):
        command += ['--case', part['case']]
    recorder = pathlib.Path.home() / 'recorder.jar'
    if part.get('record') and recorder.exists():
        command += ['--', f'-Dsmalt.test.jvmArgs=-javaagent:{recorder}=destfile={OUT}/lines.exec,append=true,includes=com.github.auties00.smalt.*']
    return bounded(command, limit, OUT / f'{name}.log')


def others():
    """Returns the saved descriptions of pictures and writers, which the list of media does not hold."""
    return ['|'.join(line for line in path.read_text(encoding='utf-8').splitlines() if line and line[0] != '#')
            for kind in ('picture', 'writer') for path in sorted((ROOT / 'it/src/test/resources/fuzz-regressions/StructuredFuzzTest'
                                                                  / kind).glob('*.txt'))]


def listed(part, limit, name):
    sys.path.insert(0, str(ROOT / 'tools/fuzz'))
    import fuzz
    k, n = map(int, part.get('shard', '0/1').split('/'))
    lines = part.get('lines') or (others() if part.get('saved') else fuzz.whole_list())
    (OUT / f'{name}.lst').write_text(''.join(line + '\n' for line in lines[k::n]), encoding='utf-8')
    subprocess.run([sys.executable, 'tools/fuzz/fuzz.py', 'build', '--online', '--select', 'it:StructuredFuzzTest'], cwd=ROOT, check=True)
    code = bounded([sys.executable, 'tools/fuzz/fuzz.py', 'batch', str(OUT / f'{name}.lst'), '--known', '--jobs', str(part.get('jobs', 4)),
                    '--time', str(limit), '--out', str(OUT / f'{name}.jsonl')], limit + 120, OUT / f'{name}.log')
    return code


main()
