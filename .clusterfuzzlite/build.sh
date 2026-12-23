#!/bin/bash -eu
# Builds Smalt's fuzz targets into $OUT for ClusterFuzzLite (tools/fuzz/README.md): one launcher per @FuzzTest
# method, the bundled Java 26 JDK, the module class paths, seed corpus zips and dictionaries.
export JAVA_HOME="$SMALT_JDK"
# The workflows leave the Maven repository of the test jobs in the workspace, which this container shares, and the
# runner's Maven that filled it (.github/scripts/cflite-maven.sh): Maven then downloads only what that repository
# lacks. An older Maven would take every file of it for one of another repository and download it again.
if [ -d /github/workspace/maven-home ]; then
  SMALT_MAVEN=/github/workspace/maven-home
fi
export PATH="$JAVA_HOME/bin:$SMALT_MAVEN/bin:$PATH"
if [ -d /github/workspace/maven-repository ]; then
  export MAVEN_ARGS="-Dmaven.repo.local=/github/workspace/maven-repository"
fi
python3 tools/fuzz/fuzz.py build --online
# The vectors of the hosted test data add seeds of realistic sizes to the committed ones. The workflows leave those the
# seeds are made from in the workspace (fuzz.py vectors); a build without them starts from the committed seeds alone and
# says so.
if [ -d /github/workspace/fuzz-testdata ]; then
  export SMALT_TESTDATA=/github/workspace/fuzz-testdata
fi
python3 tools/fuzz/fuzz.py seeds
python3 tools/fuzz/fuzz.py package --no-build --out "$OUT"
