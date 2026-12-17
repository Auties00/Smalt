#!/usr/bin/env bash
# Names, on the page of a CI run, the findings of the latest fuzzing runs of master whose inputs this commit does not
# replay: those of the newest finished batch run (cflite_batch.yml), and those of the last four nightlies, which fuzz
# a quarter of the targets each in a small heap. They are warnings: a finding may be fixed already by a commit that
# no fuzzing run has seen. A batch run that failed without a finding fuzzed nothing, or not everything, and is named too.
#
# Usage: fuzz-findings.sh <directory>
# Needs GH_TOKEN with actions: read.
set -uo pipefail
DIRECTORY="$1"
mkdir -p "$DIRECTORY/batch" "$DIRECTORY/nightly"

batch=$(gh run list -R "$GITHUB_REPOSITORY" --workflow cflite_batch.yml --branch master --status completed --limit 10 \
  --json databaseId,conclusion,headSha,createdAt,url \
  --jq '[.[] | select(.conclusion == "success" or .conclusion == "failure")][0]
        | select(. != null) | "\(.databaseId) \(.conclusion) \(.headSha[0:9]) \(.createdAt[0:10]) \(.url)"' | tr -d '\r')
if [ -z "$batch" ]; then
  echo "::warning title=Fuzzing::no finished batch fuzzing run found"
else
  read -r id conclusion commit date url <<< "$batch"
  echo "batch fuzzing run $url ($conclusion, $date, $commit)"
  if gh run download "$id" -R "$GITHUB_REPOSITORY" --pattern 'crashes-*' --dir "$DIRECTORY/batch"; then
    python3 tools/fuzz/fuzz.py summary "$DIRECTORY/batch" --unsaved --level warning \
      --title "Findings of the batch fuzzing run of $date ($commit) that no test replays"
  elif [ "$conclusion" = failure ]; then
    echo "::warning title=Fuzzing::the batch fuzzing run of $date ($commit) failed without a finding: $url"
  fi
fi

for id in $(gh run list -R "$GITHUB_REPOSITORY" --workflow nightly.yml --branch master --status completed --limit 4 \
    --json databaseId --jq '.[].databaseId' | tr -d '\r'); do
  gh run download "$id" -R "$GITHUB_REPOSITORY" --name fuzz-small-heap-findings --dir "$DIRECTORY/nightly/$id" \
    2> /dev/null || true
done
python3 tools/fuzz/fuzz.py summary "$DIRECTORY/nightly" --unsaved --level warning \
  --title "Findings of the last four nightly fuzz shards that no test replays"
