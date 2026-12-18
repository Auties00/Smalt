#!/usr/bin/env bash
# Hands the build container of ClusterFuzzLite, which shares the workspace, the Maven repository that
# .github/actions/maven-cache restored and the Maven installation of the runner, which .clusterfuzzlite/build.sh then
# uses in place of the image's own.
#
# The installation goes along because the repository records, for every file, the repository it came from, in a form
# that changes with Maven's resolver: since resolver 2.0.23 (Maven 3.10) the key is the repository id and a hash of
# its URL ("central-<hash>"), where the resolver 1.9 of Maven 3.9 reads only the id. A Maven older than the one that
# filled the repository finds every file "cached from a remote repository ID that is unavailable" and asks Maven
# Central for each again, which answers 429 (too many requests) before the build ends. The runner's Maven filled it
# (fill-maven-cache.sh), so the same Maven reads it.
#
# Usage: cflite-maven.sh, from the root of the workspace.
set -euo pipefail
if [ -d ~/.m2/repository ]; then
  mv ~/.m2/repository maven-repository
fi
mvn_path=$(command -v mvn || true)
if [ -n "$mvn_path" ]; then
  maven_home=$(dirname "$(dirname "$(readlink -f "$mvn_path")")")
  cp -RL "$maven_home" maven-home
  echo "handed the Maven of $maven_home to the build container"
fi
