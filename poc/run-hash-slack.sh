#!/usr/bin/env bash
# Compact-header identityHashCode / hash-expansion vs 4-byte slack supplement.
set -u

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT="$(cd "$ROOT/.." && pwd)"
JDK25="${JDK25:-/usr/lib/jvm/java-25-openjdk}"
JDK27="${JDK27:-/usr/lib/jvm/java-27-openjdk}"
BUILD="$ROOT/build"
LOGS="$ROOT/logs"
CP="$BUILD/classes:$PROJECT/build/classes/java/main"

mkdir -p "$LOGS" "$BUILD/classes" "$BUILD/agent-classes"
echo "== Compiling project main classes =="
JAVA_HOME="$JDK25" "$PROJECT/gradlew" -p "$PROJECT" -q compileJava \
    > "$LOGS/hashslack-compile-project.log" 2>&1 || {
        echo "Project compile failed"; tail -60 "$LOGS/hashslack-compile-project.log"; exit 1;
    }
echo "== Compiling PoC =="
find "$ROOT/src" -name '*.java' ! -name 'PocAgent.java' ! -name 'ReserveAgent.java' ! -name 'AddExportsAgent.java' \
    > "$BUILD/hashslack-sources.txt"
"$JDK25/bin/javac" --add-exports java.base/jdk.internal.misc=ALL-UNNAMED \
    -cp "$CP" -d "$BUILD/classes" @"$BUILD/hashslack-sources.txt" \
    > "$LOGS/hashslack-compile-poc.log" 2>&1 || {
        echo "PoC compile failed"; tail -80 "$LOGS/hashslack-compile-poc.log"; exit 1;
    }
"$JDK25/bin/javac" -d "$BUILD/agent-classes" "$ROOT/src/poc/PocAgent.java" \
    > "$LOGS/hashslack-compile-agent.log" 2>&1 || { echo "Agent compile failed"; exit 1; }
printf 'Manifest-Version: 1.0\nPremain-Class: poc.PocAgent\n\n' > "$BUILD/HASH_POC.MF"
"$JDK25/bin/jar" cfm "$BUILD/poc-agent.jar" "$BUILD/HASH_POC.MF" -C "$BUILD/agent-classes" poc/PocAgent.class

G1_FLAGS=( "-XX:+UseG1GC" "-Xmx256m" "-XX:InitialTenuringThreshold=15" "-XX:MaxTenuringThreshold=15" "-XX:TargetSurvivorRatio=100" )
ZGC_FLAGS=( "-XX:+UseZGC" "-Xmx256m" "-XX:ZCollectionInterval=0.05" "-XX:ZCollectionIntervalMinor=0.05" )
COMPACT_HEAD_FLAG=( "-XX:+UseCompactObjectHeaders" )

run_case() {
    local label="$1" dir="$2" head_mode="$3" gc_label="$4"
    shift 4
    local -a flags=( "$@" )
    local log="$LOGS/hashslack-${label}.log"
    local gclog="$LOGS/hashslack-${label}-gc.log"
    local -a cmd=( "$dir/bin/java" "-javaagent:$BUILD/poc-agent.jar"
        "--add-exports" "java.base/jdk.internal.misc=ALL-UNNAMED" )
    if [ "$head_mode" = compact25 ]; then
        cmd+=( "${COMPACT_HEAD_FLAG[@]}" )
    fi
    # default compact for JDK27 has no mode flag
    cmd+=( "${flags[@]}" "-Xlog:gc:file=$gclog" -cp "$CP" poc.shapes.HashSlackMain )
    printf '%s\n' "${cmd[@]}" > "$LOGS/hashslack-${label}.command"
    if ! "${cmd[@]}" > "$log" 2>&1; then
        echo "HASHSLACK FAILED/CRASHED $label (see $log)"; tail -60 "$log"; exit 1;
    fi
    if grep -q 'SEVERE_DEFECT\|Exception in thread' "$log"; then
        echo "HASHSLACK SEVERE $label (see $log)"; tail -60 "$log"; exit 1;
    fi
    grep -q '^HASHSLACK_DONE' "$log" || { echo "HASHSLACK INCOMPLETE $label"; exit 1; }
    echo "HASHSLACK_OK $label $(grep '^HASHSLACK_DONE' "$log") unsafeFlags=$(grep -c '^HASHSLACK_FLAG' "$log")"
}

run_case "JDK25-compact-G1" "$JDK25" compact25 G1 "${G1_FLAGS[@]}"
run_case "JDK25-compact-ZGC" "$JDK25" compact25 ZGC "${ZGC_FLAGS[@]}"
run_case "JDK27-compact-G1" "$JDK27" compact27 G1 "${G1_FLAGS[@]}"
run_case "JDK27-compact-ZGC" "$JDK27" compact27 ZGC "${ZGC_FLAGS[@]}"

echo "== Hash/slack supplement complete =="
