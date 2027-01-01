#!/usr/bin/env sh
# Runs a Gecko benchmark or the crash test against the engine directly (no HTTP).
#
#   sh bench/run.sh WriteBenchmark suite
#   sh bench/run.sh WriteBenchmark throughput threads=8 sync=200
#   sh bench/run.sh WriteBenchmark latency threads=8 sync=200 rate=50000
#   sh bench/run.sh CrashTest iterations=50 compaction=off
#
# Data goes to target/bench-data or target/crash-data, which must be on a real disk
# (not tmpfs). Results are appended to target/bench-results/*.jsonl.
# Override JVM options with JAVA_OPTS (default: fixed 4 GB heap, G1).
set -e
cd "$(dirname "$0")/.."
sh ./mvnw -q test-compile dependency:build-classpath \
    -Dmdep.outputFile=target/bench.classpath -Dmdep.includeScope=test
CP="target/test-classes:target/classes:$(cat target/bench.classpath)"
MAIN="$1"
shift
exec java ${JAVA_OPTS:--Xms4g -Xmx4g -XX:+UseG1GC} -cp "$CP" "com.bhav.gecko.bench.$MAIN" "$@"
