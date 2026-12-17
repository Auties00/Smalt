#!/usr/bin/env bash
# Runs a Maven build whose tests all run: a module whose tests fail does not stop the modules that depend on it, so one
# run shows every failure. The build's failed tests are listed at the end, and then fail the job. Anything else that
# breaks the build (a compile error, a lint, a test JVM that crashed) stops it as usual.
#
# Usage: mvn-tests.sh <maven arguments>, without -B, -ntp and -fae, from the root of the repository. The log of the last
# run stays in $RUNNER_TEMP/mvn-tests.log.
set -uo pipefail
log="${RUNNER_TEMP:-${TMPDIR:-/tmp}}/mvn-tests.log"
since=$(date +%s)
mvn -B -ntp -fae -Dmaven.test.failure.ignore=true "$@" 2>&1 | tee "$log"
status=${PIPESTATUS[0]}
if ! python tools/testdata/skips.py failures --since "$since" --log "$log" && [ "$status" = 0 ]; then
  status=1
fi
exit "$status"
