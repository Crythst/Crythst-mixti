#!/usr/bin/env bash
# Stage 3 runner: tailSlack=0 control, LiveInstanceSource containers/skip stats/idempotence,
# concurrent swap stress, in-flight method behavior, and >=30 minute soak.
set -u

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT="$(cd "$ROOT/.." && pwd)"
JDK25="${JDK25:-/usr/lib/jvm/java-25-openjdk}"
JDK27="${JDK27:-/usr/lib/jvm/java-27-openjdk}"
BUILD="$ROOT/build"
LOGS="$ROOT/logs"
CP="$BUILD/classes:$PROJECT/build/classes/java/main"
STAGE3_SOAK_SECONDS="${STAGE3_SOAK_SECONDS:-1800}"
STAGE3_SOAK_BATCH="${STAGE3_SOAK_BATCH:-100}"
STAGE3_SOAK_ACTIVE_BATCHES="${STAGE3_SOAK_ACTIVE_BATCHES:-5}"
STAGE3_SOAK_SLEEP_MS="${STAGE3_SOAK_SLEEP_MS:-500}"
STAGE3_CONC_MS="${STAGE3_CONC_MS:-12000}"
STAGE3_CONC_OBJECTS="${STAGE3_CONC_OBJECTS:-600}"
STAGE3_CONC_WORKERS="${STAGE3_CONC_WORKERS:-8}"
STAGE3_INFLIGHT_ATTEMPTS="${STAGE3_INFLIGHT_ATTEMPTS:-50}"
STAGE3_SKIP_SOAK="${STAGE3_SKIP_SOAK:-0}"

mkdir -p "$LOGS" "$BUILD/classes" "$BUILD/agent-classes"
echo "== Compiling project main classes =="
JAVA_HOME="$JDK25" "$PROJECT/gradlew" -p "$PROJECT" -q compileJava \
    > "$LOGS/stage3-compile-project.log" 2>&1 || {
        echo "Project compile failed"; tail -60 "$LOGS/stage3-compile-project.log"; exit 1;
    }
echo "== Compiling Stage 3 PoC =="
rm -rf "$BUILD/classes" "$BUILD/agent-classes"
mkdir -p "$BUILD/classes" "$BUILD/agent-classes"
find "$ROOT/src" -name '*.java' ! -name 'PocAgent.java' ! -name 'ReserveAgent.java' ! -name 'AddExportsAgent.java' \
    > "$BUILD/stage3-sources.txt"
"$JDK25/bin/javac" --add-exports java.base/jdk.internal.misc=ALL-UNNAMED \
    -cp "$CP" -d "$BUILD/classes" @"$BUILD/stage3-sources.txt" \
    > "$LOGS/stage3-compile-poc.log" 2>&1 || {
        echo "PoC compile failed"; tail -100 "$LOGS/stage3-compile-poc.log"; exit 1;
    }
"$JDK25/bin/javac" -d "$BUILD/agent-classes" "$ROOT/src/poc/PocAgent.java" \
    > "$LOGS/stage3-compile-agent.log" 2>&1 || { echo "Agent compile failed"; exit 1; }
printf 'Manifest-Version: 1.0\nPremain-Class: poc.PocAgent\n\n' > "$BUILD/STAGE3_POC.MF"
"$JDK25/bin/jar" cfm "$BUILD/poc-agent.jar" "$BUILD/STAGE3_POC.MF" -C "$BUILD/agent-classes" poc/PocAgent.class

COMMON=( "-javaagent:$BUILD/poc-agent.jar" "--add-exports" "java.base/jdk.internal.misc=ALL-UNNAMED" )
G1_FLAGS=( "-XX:+UseG1GC" "-Xmx256m" )
G1_CONTROL_FLAGS=( "-XX:+UseG1GC" "-Xmx256m" "-XX:InitialTenuringThreshold=15" "-XX:MaxTenuringThreshold=15" "-XX:TargetSurvivorRatio=100" )
ZGC_FLAGS=( "-XX:+UseZGC" "-Xmx256m" "-XX:ZCollectionInterval=0.05" "-XX:ZCollectionIntervalMinor=0.05" )

stop_severe() {
    echo "STOP_SEVERE $*"; exit 1;
}

# ---------- 0. Control tailSlack=0 compact: hash -> move -> no-field swap -> move ----------
echo "== Stage 3 control tailSlack=0 =="
run_control() {
    local label="$1" dir="$2" mode_flags="$3" gc_flags="$4"
    local -a mf gf
    mf=( $mode_flags ); gf=( $gc_flags )
    local log="$LOGS/stage3-control-${label}.log"
    printf '%s\n' "$dir/bin/java" "${COMMON[@]}" "${mf[@]}" "${gf[@]}" -cp "$CP" poc.stage3.ControlTailZeroMain \
        > "$LOGS/stage3-control-${label}.command"
    if ! "$dir/bin/java" "${COMMON[@]}" "${mf[@]}" "${gf[@]}" -cp "$CP" poc.stage3.ControlTailZeroMain \
            > "$log" 2>&1; then
        echo "CONTROL FAILED/CRASHED $label (see $log)"; tail -50 "$log"; stop_severe "$label";
    fi
    if grep -q 'SEVERE_DEFECT\|Exception in thread' "$log"; then
        echo "CONTROL SEVERE $label (see $log)"; tail -50 "$log"; stop_severe "$label";
    fi
    grep -q '^CONTROL_DONE' "$log" || stop_severe "control-incomplete-$label"
    echo "CONTROL_OK $label passes=$(grep -c '^CONTROL_PASS' "$log")"
}
run_control "JDK25-compact-G1" "$JDK25" "-XX:+UseCompactObjectHeaders" "${G1_CONTROL_FLAGS[*]}"
run_control "JDK25-compact-ZGC" "$JDK25" "-XX:+UseCompactObjectHeaders" "${ZGC_FLAGS[*]}"
run_control "JDK27-compact-G1" "$JDK27" "" "${G1_CONTROL_FLAGS[*]}"
run_control "JDK27-compact-ZGC" "$JDK27" "" "${ZGC_FLAGS[*]}"

# Config matrix for per-process Stage 3 tests.
# name|dir|mode_flags|gc_flags
CONFIGS=(
    "JDK27-compact-ZGC|$JDK27||${ZGC_FLAGS[*]}"
    "JDK27-noncompact-G1|$JDK27|-XX:-UseCompactObjectHeaders|${G1_FLAGS[*]}"
    "JDK25-default-ZGC|$JDK25||${ZGC_FLAGS[*]}"
)

# ---------- 1. LiveInstanceSource/container/skip stats/idempotence ----------
echo "== Stage 3 sources/containers =="
run_sources() {
    local label="$1" dir="$2" mode_flags="$3" gc_flags="$4"
    local -a mf gf
    mf=( $mode_flags ); gf=( $gc_flags )
    local log="$LOGS/stage3-sources-${label}.log"
    if ! "$dir/bin/java" "${COMMON[@]}" "${mf[@]}" "${gf[@]}" -cp "$CP" poc.stage3.Stage3SourcesMain \
            > "$log" 2>&1; then
        echo "SOURCES FAILED/CRASHED $label (see $log)"; tail -60 "$log"; stop_severe "sources-$label";
    fi
    if grep -q 'SEVERE_DEFECT\|Exception in thread' "$log"; then
        echo "SOURCES SEVERE $label (see $log)"; tail -60 "$log"; stop_severe "sources-$label";
    fi
    grep -q '^STAGE3_SOURCES_PASS' "$log" || stop_severe "sources-incomplete-$label"
    echo "SOURCES_OK $label $(grep '^SWAP_TOTAL ' "$log" | tail -1)"
}
for spec in "${CONFIGS[@]}"; do
    IFS='|' read -r name dir mode_flags gc_flags <<< "$spec"
    run_sources "$name" "$dir" "$mode_flags" "$gc_flags"
done

# ---------- 2. Concurrency stress ----------
echo "== Stage 3 concurrency =="
run_concurrency() {
    local label="$1" dir="$2" mode_flags="$3" gc_flags="$4"
    local -a mf gf
    mf=( $mode_flags ); gf=( $gc_flags )
    local log="$LOGS/stage3-concurrency-${label}.log"
    if ! "$dir/bin/java" "${COMMON[@]}" "${mf[@]}" "${gf[@]}" -cp "$CP" \
            poc.stage3.Stage3ConcurrencyMain "$STAGE3_CONC_MS" "$STAGE3_CONC_OBJECTS" "$STAGE3_CONC_WORKERS" \
            > "$log" 2>&1; then
        echo "CONCURRENCY FAILED/CRASHED $label (see $log)"; tail -60 "$log"; stop_severe "concurrency-$label";
    fi
    if grep -q 'SEVERE_DEFECT\|Exception in thread' "$log"; then
        echo "CONCURRENCY SEVERE $label (see $log)"; tail -60 "$log"; stop_severe "concurrency-$label";
    fi
    grep -q '^CONCURRENCY_PASS' "$log" || stop_severe "concurrency-incomplete-$label"
    echo "CONCURRENCY_OK $label $(grep '^CONCURRENCY_VERIFY' "$log" | tail -1)"
    echo "  $(grep '^CONCURRENCY_AFTER_STOP' "$log" | tail -1)"
}
for spec in "${CONFIGS[@]}"; do
    IFS='|' read -r name dir mode_flags gc_flags <<< "$spec"
    run_concurrency "$name" "$dir" "$mode_flags" "$gc_flags"
done

# ---------- 3. In-flight method behavior ----------
echo "== Stage 3 in-flight method =="
run_inflight() {
    local label="$1" dir="$2" mode_flags="$3" gc_flags="$4"
    local -a mf gf
    mf=( $mode_flags ); gf=( $gc_flags )
    local log="$LOGS/stage3-inflight-${label}.log"
    if ! "$dir/bin/java" "${COMMON[@]}" "${mf[@]}" "${gf[@]}" -cp "$CP" \
            poc.stage3.Stage3InflightMain "$STAGE3_INFLIGHT_ATTEMPTS" > "$log" 2>&1; then
        echo "INFLIGHT FAILED/CRASHED $label (see $log)"; tail -60 "$log"; stop_severe "inflight-$label";
    fi
    if grep -q 'SEVERE_DEFECT\|Exception in thread' "$log"; then
        echo "INFLIGHT SEVERE $label (see $log)"; tail -60 "$log"; stop_severe "inflight-$label";
    fi
    grep -q '^INFLIGHT_PASS' "$log" || stop_severe "inflight-incomplete-$label"
    echo "INFLIGHT_OK $label $(grep '^INFLIGHT_RESULT' "$log" | tail -1)"
}
for spec in "${CONFIGS[@]}"; do
    IFS='|' read -r name dir mode_flags gc_flags <<< "$spec"
    run_inflight "$name" "$dir" "$mode_flags" "$gc_flags"
done

# ---------- 4. Soak: JDK27 default compact + ZGC ----------
if [ "$STAGE3_SKIP_SOAK" = "1" ]; then
    echo "== Stage 3 soak skipped (STAGE3_SKIP_SOAK=1) =="
else
    echo "== Stage 3 soak (${STAGE3_SOAK_SECONDS}s) =="
    soak_log="$LOGS/stage3-soak.log"
    soak_cmd=( "$JDK27/bin/java" "${COMMON[@]}" "${ZGC_FLAGS[@]}" -cp "$CP"
        poc.stage3.Stage3SoakMain "$STAGE3_SOAK_SECONDS" "$STAGE3_SOAK_BATCH"
        "$STAGE3_SOAK_ACTIVE_BATCHES" "$STAGE3_SOAK_SLEEP_MS" )
    printf '%s\n' "${soak_cmd[@]}" > "$LOGS/stage3-soak.command"
    if ! "${soak_cmd[@]}" > "$soak_log" 2>&1; then
        echo "SOAK FAILED/CRASHED (see $soak_log)"; tail -80 "$soak_log"; stop_severe "soak";
    fi
    if grep -q 'SEVERE_DEFECT\|Exception in thread' "$soak_log"; then
        echo "SOAK SEVERE (see $soak_log)"; tail -80 "$soak_log"; stop_severe "soak";
    fi
    grep -q '^SOAK_PASS' "$soak_log" || stop_severe "soak-incomplete"
    echo "SOAK_OK $(grep '^SOAK_PASS' "$soak_log" | tail -1)"
fi

echo "== Stage 3 complete =="
