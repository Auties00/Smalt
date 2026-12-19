#!/usr/bin/env bash
# Downloads the test outcomes that "skips.py cover --evidence" reads. For a CI run (nightly, the default): those of
# every completed nightly and capture run of the same commit, whatever jobs it was dispatched with, and those of the
# newest completed full nightly of the branch (else of master). For a nightly (ci): those of the most recent CI run
# that ran to its end (succeeded or failed, not cancelled) on the same commit, else on the nearest ancestor commit that
# has one, plus the finished jobs of a CI run of the same commit that still runs; a newer push cancels the CI run of a
# commit, and a cancelled run uploads no outcomes for the jobs it stopped. A run that failed elsewhere still counts: an
# outcome row records a test that passed. Each run used is named in an "evidence:" line.
#
# Usage: skip-evidence.sh <directory> <commit> <branch> [nightly|ci]
# Needs GH_TOKEN with actions: read.
set -uo pipefail
DIRECTORY="$1"; COMMIT="$2"; BRANCH="$3"; SOURCE="${4:-nightly}"
mkdir -p "$DIRECTORY"

# Lists the newest runs of a workflow, by the given filter.
runs() { gh run list -R "$GITHUB_REPOSITORY" --workflow "$1" --limit "$2" "${@:3}" --json databaseId --jq '.[].databaseId' 2>/dev/null || true; }

# Downloads the outcomes of a run into a directory of its own; fails when it has none. A download that stopped halfway
# leaves nothing behind, so that a part of a run never stands in for the whole.
fetch() {
  [ -d "$DIRECTORY/$1" ] && return 0
  for _ in 1 2 3; do
    if gh run download "$1" -R "$GITHUB_REPOSITORY" --pattern "$ARTIFACTS" --dir "$DIRECTORY/$1" \
        && [ -n "$(find "$DIRECTORY/$1" -name 'outcomes-*.tsv')" ]; then
      return 0
    fi
    rm -rf "${DIRECTORY:?}/$1"
    sleep 5
  done
  echo "::warning::no outcomes downloaded from run $1"
  return 1
}

# CI uploads the outcomes of a job with its skip report.
if [ "$SOURCE" = ci ]; then
  ARTIFACTS='skips-*'
  # A CI run of this commit that still runs, or was cancelled, counts with the jobs it finished.
  for run in $(gh run list -R "$GITHUB_REPOSITORY" --workflow ci.yml --commit "$COMMIT" --limit 5 \
      --json databaseId,conclusion --jq '.[] | select(.conclusion != "success" and .conclusion != "failure")
      | .databaseId' 2>/dev/null | tr -d '\r' || true); do
    if fetch "$run"; then echo "evidence: the finished jobs of CI run $run of this commit, unfinished or cancelled"; fi
  done
  # The commit and its ancestors, nearest first, and the CI runs that ran to their end, newest first.
  ancestors=$(gh api "repos/$GITHUB_REPOSITORY/commits?sha=$COMMIT&per_page=100" --jq '.[].sha' 2>/dev/null \
    | tr -d '\r' || true)
  [ -n "$ancestors" ] || ancestors="$COMMIT"
  completed=$(gh run list -R "$GITHUB_REPOSITORY" --workflow ci.yml --status completed --limit 300 \
    --json databaseId,headSha,conclusion \
    --jq '.[] | select(.conclusion == "success" or .conclusion == "failure") | "\(.headSha) \(.databaseId)"' \
    2>/dev/null | tr -d '\r' || true)
  distance=0
  for sha in $ancestors; do
    for run in $(awk -v sha="$sha" '$1 == sha {print $2}' <<<"$completed"); do
      if fetch "$run"; then
        if [ "$distance" -eq 0 ]; then
          echo "evidence: completed CI run $run of this commit ($sha)"
        else
          echo "evidence: completed CI run $run of $sha, the nearest ancestor commit with one ($distance commits back)"
        fi
        break 2
      fi
    done
    distance=$((distance + 1))
  done
  find "$DIRECTORY" -name 'outcomes-*.tsv' | sed 's/^/evidence: /'
  exit 0
fi

ARTIFACTS='outcomes-*'
for workflow in nightly.yml capture.yml; do
  for run in $(runs "$workflow" 10 --status completed --commit "$COMMIT"); do
    if fetch "$run"; then echo "evidence: $workflow run $run of this commit"; fi
  done
done

# A nightly dispatched for some of its jobs does not stand in for a full one, which uploads the outcomes of the full
# conformance tier.
for branch in "$BRANCH" master; do
  for run in $(runs nightly.yml 10 --status completed --branch "$branch"); do
    if gh api "repos/$GITHUB_REPOSITORY/actions/runs/$run/artifacts?per_page=100" --jq '.artifacts[].name' 2>/dev/null \
        | tr -d '\r' | grep -qx outcomes-linux-x64-vector-full && fetch "$run"; then
      echo "evidence: full nightly run $run of $branch"
      break 2
    fi
  done
done
find "$DIRECTORY" -name 'outcomes-*.tsv' | sed 's/^/evidence: /'
