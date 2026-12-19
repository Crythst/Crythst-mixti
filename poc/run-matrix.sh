#!/usr/bin/env bash
# Stage 1 PoC matrix runner.
# Usage: poc/run-matrix.sh
# Override JDK paths with JDK25=/path JDK27=/path.
set -u

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JDK25="${JDK25:-/usr/lib/jvm/java-25-openjdk}"
JDK27="${JDK27:-/usr/lib/jvm/java-27-openjdk}"
BUILD="$ROOT/build"
LOGS="$ROOT/logs"
TSV="$LOGS/matrix-results.tsv"
RUN_TIMEOUT="${RUN_TIMEOUT:-240}"

mkdir -p "$LOGS" "$BUILD/classes" "$BUILD/agent-classes"
rm -rf "$BUILD/classes" "$BUILD/agent-classes" "$BUILD/poc-agent.jar"
mkdir -p "$BUILD/classes" "$BUILD/agent-classes"

echo "== Compiling PoC with $JDK25 =="
find "$ROOT/src" -name '*.java' ! -name 'PocAgent.java' > "$BUILD/sources.txt"
"$JDK25/bin/javac" --add-exports java.base/jdk.internal.misc=ALL-UNNAMED \
    -d "$BUILD/classes" @"$BUILD/sources.txt" > "$LOGS/compile-main.log" 2>&1 || {
        echo "Main compilation failed; see $LOGS/compile-main.log"; tail -80 "$LOGS/compile-main.log"; exit 1;
    }
"$JDK25/bin/javac" -d "$BUILD/agent-classes" "$ROOT/src/poc/PocAgent.java" \
    > "$LOGS/compile-agent.log" 2>&1 || {
        echo "Agent compilation failed; see $LOGS/compile-agent.log"; exit 1;
    }
printf 'Manifest-Version: 1.0\nPremain-Class: poc.PocAgent\n\n' > "$BUILD/MANIFEST.MF"
"$JDK25/bin/jar" cfm "$BUILD/poc-agent.jar" "$BUILD/MANIFEST.MF" -C "$BUILD/agent-classes" . \
    || { echo "Agent jar creation failed"; exit 1; }

echo "== JDK / GC flag preflight =="
preflight_jdk() {
    local label="$1" dir="$2"
    echo "--- $label: $dir"
    "$dir/bin/java" -version > "$LOGS/${label}-version.log" 2>&1 || return 1
    cat "$LOGS/${label}-version.log" | head -3
    "$dir/bin/java" -XX:+PrintFlagsFinal -version > "$LOGS/${label}-flags.log" 2>&1
    grep -E 'UseCompressedClassPointers|UseCompactObjectHeaders|UseCompressedOops' "$LOGS/${label}-flags.log" || true
    "$dir/bin/java" -XX:+UseZGC -XX:+PrintFlagsFinal -version > "$LOGS/${label}-zgc-flags.log" 2>&1
    grep -E 'UseZGC|ZCollectionInterval|ZVerify|ZStress|ZYoungGCThreads|ZOldGCThreads|ZGenerational' \
        "$LOGS/${label}-zgc-flags.log" || true
    if "$dir/bin/java" -XX:-UseCompactObjectHeaders -version > "$LOGS/${label}-noncompact-accepted.log" 2>&1; then
        echo "NONCOMPACT_TOGGLE $label: accepted"
    else
        echo "NONCOMPACT_TOGGLE $label: NOT_ACCEPTED"
    fi
    # Default sun.misc.Unsafe memory access probe (no --sun-misc-unsafe-memory-access).
    "$dir/bin/java" -cp "$BUILD/classes" poc.UnsafeAccessProbe \
        > "$LOGS/${label}-unsafe-probe.log" 2>&1
    local rc=$?
    echo "SUN_MISC_UNSAFE_PROBE $label exit=$rc"
    cat "$LOGS/${label}-unsafe-probe.log" | head -20
}

preflight_jdk JDK25 "$JDK25" || { echo "JDK25 missing"; exit 1; }
preflight_jdk JDK27 "$JDK27" || { echo "JDK27 missing"; exit 1; }

printf 'jdk\tmode\texec\tgc\tresult\trc\trun_id\treason\tflags\n' > "$TSV"

record_row() {
    local jdk="$1" mode="$2" exec_name="$3" gc="$4" result="$5" rc="$6"
    local run_id="$7" reason="$8" flags="$9"
    reason="$(printf '%s' "$reason" | tr '\t\r\n' '   ' | cut -c1-220)"
    flags="$(printf '%s' "$flags" | tr '\t\r\n' '   ' | cut -c1-400)"
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
        "$jdk" "$mode" "$exec_name" "$gc" "$result" "$rc" "$run_id" "$reason" "$flags" >> "$TSV"
    printf 'RESULT|%s|%s|%s|%s|%s|rc=%s|%s\n' \
        "$jdk" "$mode" "$exec_name" "$gc" "$result" "$rc" "$reason"
}

run_one() {
    local jdk_label="$1" java_dir="$2" mode_label="$3" mode_flags="$4"
    local exec_label="$5" exec_flag="$6" gc_label="$7" gc_flags="$8" tag="${9:-}"
    local run_id="${jdk_label}__${mode_label}__${exec_label}__${gc_label}${tag}"
    local run_dir="$LOGS/$run_id"
    rm -rf "$run_dir"
    mkdir -p "$run_dir"

    local -a cmd=( "$java_dir/bin/java" "-javaagent:$BUILD/poc-agent.jar"
        "--add-exports" "java.base/jdk.internal.misc=ALL-UNNAMED"
        "-XX:ErrorFile=$run_dir/hs_err_pid%p.log" )
    local -a mf ef gf
    # Intentional word splitting of JVM option groups.
    # shellcheck disable=SC2206
    mf=( $mode_flags ); ef=( $exec_flag ); gf=( $gc_flags )
    cmd+=( "${mf[@]}" "${ef[@]}" "${gf[@]}" -cp "$BUILD/classes" poc.PocMain )

    printf '%s\n' "${cmd[@]}" > "$run_dir/command.txt"
    ( cd "$run_dir" && timeout "$RUN_TIMEOUT" "${cmd[@]}" > stdout.log 2> stderr.log )
    local rc=$?
    local result reason flags
    flags="$(printf '%s ' "${mode_flags}" "${exec_flag}" "${gc_flags}" | sed 's/  */ /g; s/^ //; s/ $//')"
    if [ "$rc" -eq 0 ] && grep -q '^POC_PASS' "$run_dir/stdout.log"; then
        result="PASS"
        reason="$(grep '^POC_PASS' "$run_dir/stdout.log" | head -1 | cut -c1-180)"
    else
        local hs_err
        hs_err="$(find "$run_dir" -maxdepth 1 -name 'hs_err_pid*.log' | head -1)"
        if [ -n "$hs_err" ]; then
            {
                echo "=== $hs_err";
                grep -A25 'Problematic frame' "$hs_err" | head -40;
                grep -A25 'Java frames:' "$hs_err" | head -30;
            } > "$run_dir/hs_err_excerpt.txt"
            result="CRASH"
            reason="hs_err=$(basename "$hs_err") $(grep -m1 -A3 'Problematic frame' "$hs_err" | tr '\n' ' ' | cut -c1-120)"
        elif [ "$rc" -eq 124 ] || [ "$rc" -eq 137 ]; then
            result="TIMEOUT"
            reason="timeout after ${RUN_TIMEOUT}s"
        elif [ "$rc" -ge 128 ]; then
            result="CRASH"
            reason="signal/exit rc=$rc $(head -3 "$run_dir/stderr.log" | tr '\n' ' ' | cut -c1-120)"
        else
            result="FAIL"
            reason="$(grep -m1 -E 'AssertionError|Exception|Error|POC_' "$run_dir/stderr.log" "$run_dir/stdout.log" | head -1 | tr '\n' ' ' | cut -c1-180)"
            [ -n "$reason" ] || reason="exit rc=$rc"
        fi
    fi
    record_row "$jdk_label" "$mode_label" "$exec_label" "$gc_label" "$result" "$rc" "$run_id" "$reason" "$flags"
}

zgc_flags="-XX:+UseZGC -Xmx256m -XX:ZCollectionInterval=0.05"
g1_flags="-XX:+UseG1GC -Xmx256m"
parallel_flags="-XX:+UseParallelGC -Xmx256m"
serial_flags="-XX:+UseSerialGC -Xmx256m"

zverify_flags() {
    local java_bin="$1/bin/java"
    "$java_bin" -XX:+UnlockDiagnosticVMOptions -XX:+UseZGC -XX:+PrintFlagsFinal -version 2>/dev/null \
        | awk '$1 == "bool" && $2 ~ /^ZVerify/ { print "-XX:+" $2 }' | sort -u | tr '\n' ' '
}

has_bool_flag() {
    local java_bin="$1/bin/java" name="$2"
    "$java_bin" -XX:+UnlockDiagnosticVMOptions -XX:+UseZGC -XX:+PrintFlagsFinal -version 2>/dev/null \
        | grep -q "bool $name "
}

# Run matrix: ZGC first (primary path), then G1 / Parallel / Serial.
for gc in ZGC G1 Parallel Serial; do
    case "$gc" in
        ZGC) gc_flags="$zgc_flags" ;;
        G1) gc_flags="$g1_flags" ;;
        Parallel) gc_flags="$parallel_flags" ;;
        Serial) gc_flags="$serial_flags" ;;
    esac
    for jdk in 25 27; do
        if [ "$jdk" = 25 ]; then dir="$JDK25"; label="JDK25"; else dir="$JDK27"; label="JDK27"; fi
        local_modes=()
        if [ "$jdk" = 25 ]; then
            local_modes=("default" "" "compact" "-XX:+UseCompactObjectHeaders")
        else
            local_modes=("default-compact" "" )
            if "$dir/bin/java" -XX:-UseCompactObjectHeaders -version >/dev/null 2>&1; then
                local_modes+=("noncompact" "-XX:-UseCompactObjectHeaders")
            fi
        fi
        # Iterate modes two at a time.
        for ((mi = 0; mi < ${#local_modes[@]}; mi += 2)); do
            mode_label="${local_modes[$mi]}"
            mode_flags="${local_modes[$((mi + 1))]}"
            for exec_pair in "interpreted|-Xint" "default|" "compiled|-Xcomp"; do
                exec_label="${exec_pair%%|*}"
                exec_flag="${exec_pair#*|}"
                run_one "$label" "$dir" "$mode_label" "$mode_flags" "$exec_label" "$exec_flag" "$gc" "$gc_flags"
            done
        done
    done
    if [ "$gc" = "ZGC" ]; then
        # JDK25 single extra run with compressed class pointers disabled.
        if "$JDK25/bin/java" -XX:-UseCompressedClassPointers -version >/dev/null 2>&1; then
            run_one "JDK25" "$JDK25" "no-compressed-class-ptrs" "-XX:-UseCompressedClassPointers" \
                "default" "" "ZGC" "$zgc_flags" "__once"
        fi
        # Extra round with all available ZVerify* flags (and ZStressRelocateInPlace if present).
        for jdk in 25 27; do
            if [ "$jdk" = 25 ]; then dir="$JDK25"; label="JDK25"; mode_label="default"; mode_flags=""; else dir="$JDK27"; label="JDK27"; mode_label="default-compact"; mode_flags=""; fi
            vf="$(zverify_flags "$dir")"
            sf=""
            if has_bool_flag "$dir" "ZStressRelocateInPlace"; then
                sf="$sf -XX:+ZStressRelocateInPlace"
            fi
            if has_bool_flag "$dir" "ZStressFastMediumPageAllocation"; then
                sf="$sf -XX:+ZStressFastMediumPageAllocation"
            fi
            verify_gc_flags="$zgc_flags -XX:+UnlockDiagnosticVMOptions $vf $sf"
            run_one "$label" "$dir" "$mode_label" "$mode_flags" "default" "" "ZGC_verify" "$verify_gc_flags" "__verify"
        done
    fi
done

echo "== Matrix complete =="
cat "$TSV"
