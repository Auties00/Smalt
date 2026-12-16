#!/usr/bin/env bash
# Downloads the test outcomes that "skips.py cover --evidence" reads for a CI run: those of every completed nightly
# and capture run of the same commit, whatever jobs it was dispatched with, and those of the newest completed full
# nightly of the branch (else of master). A run that failed elsewhere still counts: an outcome row records a test
# that passed.
#
# Usage: skip-evidence.sh <directory> <commit> <branch>
# Needs GH_TOKEN with actions: read.
set -uo pipefail
DIRECTORY="$1"; COMMIT="$2"; BRANCH="$3"
mkdir -p "$DIRECTORY"

# Lists the newest completed runs of a workflow, by the given filter.
runs() { gh run list -R "$GITHUB_REPOSITORY" --workflow "$1" --status completed --limit "$2" "${@:3}" --json databaseId --jq '.[].databaseId' 2>/dev/null || true; }

# Downloads the outcomes of a run into a directory of its own; fails when it has none. A download that stopped halfway
# leaves nothing behind, so that a part of a run never stands in for the whole.
fetch() {
  [ -d "$DIRECTORY/$1" ] && return 0
  for _ in 1 2 3; do
    if gh run download "$1" -R "$GITHUB_REPOSITORY" --pattern 'outcomes-*' --dir "$DIRECTORY/$1" \
        && [ -n "$(find "$DIRECTORY/$1" -name 'outcomes-*.tsv')" ]; then
      return 0
    fi
    rm -rf "${DIRECTORY:?}/$1"
    sleep 5
  done
  echo "::warning::no outcomes downloaded from run $1"
  return 1
}

for workflow in nightly.yml capture.yml; do
  for run in $(runs "$workflow" 10 --commit "$COMMIT"); do
    if fetch "$run"; then echo "evidence: $workflow run $run of this commit"; fi
  done
done

# A nightly dispatched for some of its jobs does not stand in for a full one, which uploads the outcomes of the full
# conformance tier.
for branch in "$BRANCH" master; do
  for run in $(runs nightly.yml 10 --branch "$branch"); do
    if gh api "repos/$GITHUB_REPOSITORY/actions/runs/$run/artifacts?per_page=100" --jq '.artifacts[].name' 2>/dev/null \
        | tr -d '\r' | grep -qx outcomes-linux-x64-vector-full && fetch "$run"; then
      echo "evidence: full nightly run $run of $branch"
      break 2
    fi
  done
done
find "$DIRECTORY" -name 'outcomes-*.tsv' | sed 's/^/evidence: /'
