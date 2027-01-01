#!/bin/bash
# Runs the DASH-IF conformance checker (https://github.com/Dash-Industry-Forum/DASH-IF-Conformance, release 3.1.0, a black
# box) on a manifest in a directory and prints its report: dashif.sh <directory> <manifest> <module>...
#
# DASHIF_HOME is its unpacked release, set up once with `composer install --no-dev`, a copy of .env.example as .env,
# `php artisan key:generate` and `php artisan migrate`. It needs PHP 8.4, Java and MP4Box on PATH, and a system whose
# file names may hold a colon: on Windows, run it in WSL.
set -e
directory=$1; manifest=$2; shift 2
case $directory in [A-Za-z]:*) directory=$(wslpath -u "$directory");; esac
port=$((20000 + RANDOM % 20000))
# it keeps what it downloaded and found between runs, and would answer with that: a fresh store for each run. Its
# downloads are jobs of a queue, which by default waits for a worker that nobody started
export LARAVEL_STORAGE_PATH=$(mktemp -d) CACHE_STORE=array NO_COLOR=1 QUEUE_CONNECTION=sync
requests=$LARAVEL_STORAGE_PATH/requests.log
python3 -I -m http.server $port --bind 127.0.0.1 --directory "$directory" >/dev/null 2>"$requests" & server=$!
trap 'kill $server; rm -rf "$LARAVEL_STORAGE_PATH"' EXIT
mkdir -p "$LARAVEL_STORAGE_PATH"/framework/{cache/data,sessions,views} "$LARAVEL_STORAGE_PATH"/{logs,app}
for i in $(seq 50); do (exec 3<>/dev/tcp/127.0.0.1/$port) 2>/dev/null && break; sleep 0.1; done
cd "$DASHIF_HOME"
# the framework it is made with gives each tool a minute, too little for MP4Box on a busy machine; the caller has a limit
sed -i 's/public \$timeout = 60;/public $timeout = 900;/' vendor/laravel/framework/src/Illuminate/Process/PendingProcess.php
php artisan app:analyze-manifest --no-interaction "http://127.0.0.1:$port/$manifest" "$@"
# a checker that did not read the media has nothing to say about it: it must have asked for a segment of each
# representation of sound and pictures, whose names differ in what stands before their last number
python3 -I - "$directory/$manifest" "$requests" <<'END' >&2
import re, sys
from xml.etree import ElementTree
root = ElementTree.parse(sys.argv[1]).getroot()
tag = lambda element: element.tag.split('}')[-1]
wanted, starts = set(), []
for period in root:
    for group in period:
        if tag(group) != 'AdaptationSet':
            continue
        for each in group.iter():
            if each.get('initialization'):
                starts.append(re.sub(r'\\\$.*?\\\$', '.*', re.escape(each.get('initialization'))))
            if tag(each) == 'Representation':
                if (each.get('mimeType') or group.get('mimeType') or '').startswith(('video/', 'audio/')):
                    wanted.add(each.get('id'))
read = set()
for name in re.findall(r'"GET /(\S+\.(?:mp4|m4s|webm)) [^"]*" 20[06]', open(sys.argv[2]).read()):
    if not any(re.fullmatch('(.*/)?' + start, name) for start in starts):
        read.add(re.sub(r'\d+(\D*)$', r'\1', name) if starts else name)
if not wanted or len(read) < len(wanted):
    sys.exit(f'the checker read segments of {len(read)} of {len(wanted)} representations: {sorted(read)}')
END
