#!/usr/bin/env bash
# Stage 4 runner: compile/test with glasew on JDK25 and JDK27.
set -eu
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT="$(cd "$ROOT/.." && pwd)"
JDK25="${JDK25:-/usr/lib/jvm/java-25-openjdk}"
JDK27="${JDK27:-/usr/lib/jvm/java-27-openjdk}"
mkdir -p "$ROOT/logs"
for spec in "JDK25|$JDK25" "JDK27|$JDK27"; do
    IFS='|' read -r label dir <<< "$spec"
    log="$ROOT/logs/stage4-test-${label}.log"
    echo "== glasew test $label =="
    if ! (cd "$PROJECT" && JAVA_HOME="$dir" ./glasew clean test --info --color never) > "$log" 2>&1; then
        echo "STAGE4 TEST FAILED $label (see $log)"; tail -120 "$log"; exit 1;
    fi
    grep -q 'tests successful' "$log" || { echo "missing test summary $label"; exit 1; }
    grep 'tests found\|tests successful\|tests failed\|STAGE4_SESSION\|STAGE4_GETCLASS_WARNING\|newPointRewrite' "$log" | tail -20
done
echo "== Stage 4 tests complete =="
