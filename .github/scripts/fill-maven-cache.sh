#!/usr/bin/env bash
# Resolves into the local Maven repository every plugin and dependency the workflows use, so that no job asks Maven
# Central for one (which answers 429, too many requests, when many jobs do). The "maven" job of oracle-tools.yml runs
# it and saves the repository for .github/actions/maven-cache. Maven resolves much of a plugin only when its goal runs,
# so each profile's goals run, without the work they exist for where they have a switch for it. A workflow that uses
# another profile or a plugin by its coordinates adds it here.
#
# Usage: fill-maven-cache.sh [<maven arguments>], from the root of the repository.
set -euo pipefail
# The ${common[@]+...} form: the bash 3.2 of macOS takes an empty array for an unset variable.
run() { echo "::group::mvn $*"; mvn -B -ntp ${common[@]+"${common[@]}"} "$@"; echo "::endgroup::"; }
common=("$@")
# The builds and their tests, surefire's JUnit provider included, which Maven resolves only when a test runs; with the
# agent and the reports of the coverage profile, which adds to the plain build and changes nothing of it.
run -Pcoverage verify -Dtest=SkipTest -Dsurefire.failIfNoSpecifiedTests=false
# soak.yml
run -Pjcstress -pl it -am verify -DskipTests -Dexec.skip=true
# The javadoc job of ci.yml, and release.yml up to the deploy phase, whose plugins are resolved and not run.
run -Pjavadoc-check compile javadoc:javadoc-no-fork -DskipTests
run -Prelease -pl '!it' verify -DskipTests -Dgpg.skip=true
run -Prelease,api-compat -pl '!it' org.apache.maven.plugins:maven-dependency-plugin:3.9.0:resolve-plugins
run org.codehaus.mojo:versions-maven-plugin:2.19.1:help -N
# tools/bench/bench.py and tools/fuzz/fuzz.py
run test-compile org.apache.maven.plugins:maven-dependency-plugin:3.9.0:build-classpath \
  -Dmdep.outputFile=target/maven-cache-classpath.txt
# The early-access job of nightly.yml, where the JDK's version activates the profile.
run -Pnewer-jdk test-compile
