#!/usr/bin/env bash
# Stage 2 matrix runner: field-gap probing, Ext/SideTable selection, ZGC safety and microbench.
set -u

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT="$(cd "$ROOT/.." && pwd)"
JDK25="${JDK25:-/usr/lib/jvm/java-25-openjdk}"
JDK27="${JDK27:-/usr/lib/jvm/java-27-openjdk}"
BUILD="$ROOT/build"
LOGS="$ROOT/logs"
CP="$BUILD/classes:$PROJECT/build/classes/java/main"
PADDED_OBJECTS="${PADDED_OBJECTS:-100}"
VERIFY_OBJECTS="${VERIFY_OBJECTS:-10}"
G1_OBJECTS="${G1_OBJECTS:-80}"

mkdir -p "$LOGS" "$BUILD/classes" "$BUILD/agent-classes"

echo "== Compiling project main classes (shadow package) =="
JAVA_HOME="$JDK25" "$PROJECT/gradlew" -p "$PROJECT" -q compileJava \
    > "$LOGS/stage2-compile-project.log" 2>&1 || {
        echo "Project compile failed"; tail -60 "$LOGS/stage2-compile-project.log"; exit 1;
    }

echo "== Compiling Stage 2 PoC =="
rm -rf "$BUILD/classes" "$BUILD/agent-classes"
mkdir -p "$BUILD/classes" "$BUILD/agent-classes"
find "$ROOT/src" -name '*.java' ! -name 'PocAgent.java' > "$BUILD/stage2-sources.txt"
"$JDK25/bin/javac" --add-exports java.base/jdk.internal.misc=ALL-UNNAMED \
    -cp "$CP" -d "$BUILD/classes" @"$BUILD/stage2-sources.txt" \
    > "$LOGS/stage2-compile-poc.log" 2>&1 || {
        echo "PoC compile failed"; tail -80 "$LOGS/stage2-compile-poc.log"; exit 1;
    }
"$JDK25/bin/javac" -d "$BUILD/agent-classes" "$ROOT/src/poc/PocAgent.java" \
    > "$LOGS/stage2-compile-agent.log" 2>&1 || { echo "Agent compile failed"; exit 1; }
printf 'Manifest-Version: 1.0\nPremain-Class: poc.PocAgent\n\n' > "$BUILD/MANIFEST.MF"
"$JDK25/bin/jar" cfm "$BUILD/poc-agent.jar" "$BUILD/MANIFEST.MF" -C "$BUILD/agent-classes" . \
    || { echo "Agent jar failed"; exit 1; }

COMMON_ARGS=( "-javaagent:$BUILD/poc-agent.jar" "--add-exports" "java.base/jdk.internal.misc=ALL-UNNAMED" )
G1_FLAGS=( "-XX:+UseG1GC" "-Xmx256m" )
ZGC_FLAGS=( "-XX:+UseZGC" "-Xmx256m" "-XX:ZCollectionInterval=0.05" "-XX:ZCollectionIntervalMinor=0.05" )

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

# ---------- 1. Probe matrix ----------
echo "== Stage 2 probe matrix =="
PROBE_TSV="$LOGS/stage2-probe.tsv"
PADDED_TSV="$LOGS/stage2-probe-padded32.tsv"
printf 'jdk\thead_mode\tgc\tshape\ttarget_size\tshadow_size\tmax_field_end\ttail_slack\tref_size\text_offset\text_size\toverlaps\tsame_size\tother_fields_same\tin_slack\tcompact\treason\n' > "$PROBE_TSV"
printf 'jdk\thead_mode\tgc\tshape\ttarget_size\tshadow_size\tmax_field_end\ttail_slack\tref_size\text_offset\text_size\toverlaps\tsame_size\tother_fields_same\tin_slack\tcompact\treason\n' > "$PADDED_TSV"

run_probe() {
    local tsv="$1" jdk_label="$2" java_dir="$3" mode_label="$4" mode_flags="$5"
    local gc_label="$6" gc_flags="$7" extra_flags="$8"
    local -a cmd=( "$java_dir/bin/java" "${COMMON_ARGS[@]}" )
    local -a mf gf ef
    # shellcheck disable=SC2206
    mf=( $mode_flags ); gf=( $gc_flags ); ef=( $extra_flags )
    cmd+=( "${mf[@]}" "${gf[@]}" "${ef[@]}" -cp "$CP" poc.shapes.Stage2Main probe )
    local out
    out="$("${cmd[@]}" 2>"$LOGS/stage2-probe-${jdk_label}-${mode_label}-${gc_label}${extra_flags:+__padded}.err")" || {
        echo "PROBE FAILED $jdk_label $mode_label $gc_label $extra_flags"; return 1;
    }
    printf '%s\n' "$out" | awk -F'\t' -v j="$jdk_label" -v m="$mode_label" -v g="$gc_label" \
        'BEGIN{OFS="\t"} $1=="PROBE" { print j,m,g,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13,$14,$15 }' >> "$tsv"
}

for spec in "JDK25:$JDK25:" "JDK25:$JDK25:-XX:+UseCompactObjectHeaders" "JDK27:$JDK27:" "JDK27:$JDK27:-XX:-UseCompactObjectHeaders"; do
    jdk_label="${spec%%:*}"; rest="${spec#*:}"; dir="${rest%%:*}"; mode_flags="${rest#*:}"
    if [ "$jdk_label" = "JDK25" ]; then
        if [ -n "$mode_flags" ]; then mode_label="compact"; else mode_label="default"; fi
    else
        if [ -n "$mode_flags" ]; then mode_label="noncompact"; else mode_label="default-compact"; fi
    fi
    run_probe "$PROBE_TSV" "$jdk_label" "$dir" "$mode_label" "$mode_flags" "default-G1" "${G1_FLAGS[*]}" "" || exit 1
    run_probe "$PROBE_TSV" "$jdk_label" "$dir" "$mode_label" "$mode_flags" "ZGC" "${ZGC_FLAGS[*]}" "" || exit 1
    run_probe "$PADDED_TSV" "$jdk_label" "$dir" "$mode_label" "$mode_flags" "ZGC-padded32" "${ZGC_FLAGS[*]}" "-XX:ObjectAlignmentInBytes=32" || exit 1
done

# ---------- 2. Safety runs ----------
echo "== Stage 2 safety: G1 default alignment =="
run_safety() {
    local name="$1" java_dir="$2" mode_flags="$3" gc_flags="$4" objects="$5" extra_flags="$6"
    local -a cmd=( "$java_dir/bin/java" "${COMMON_ARGS[@]}" )
    local -a mf gf ef
    # shellcheck disable=SC2206
    mf=( $mode_flags ); gf=( $gc_flags ); ef=( $extra_flags )
    cmd+=( "${mf[@]}" "${gf[@]}" "${ef[@]}" "-XX:ErrorFile=$LOGS/stage2-${name}-hs_err_pid%p.log"
        -cp "$CP" poc.shapes.Stage2Main safety "$objects" )
    printf '%s\n' "${cmd[@]}" > "$LOGS/stage2-${name}.command"
    local log="$LOGS/stage2-${name}.log"
    if ! "${cmd[@]}" > "$log" 2>&1; then
        echo "SAFETY FAILED/CRASHED: $name (see $log)"; exit 1;
    fi
    if grep -q 'SEVERE_DEFECT\|Exception in thread' "$log"; then
        echo "SAFETY SEVERE: $name (see $log)"; exit 1;
    fi
    if ! grep -q '^STAGE2_SAFETY_PASS' "$log"; then
        echo "SAFETY INCOMPLETE: $name (see $log)"; exit 1;
    fi
    echo "SAFETY_OK $name $(grep -c '^SAFETY_STRESS' "$log") stress_rounds $(grep -c '^SAFETY_FALLBACK' "$log") fallbacks"
}

for spec in "JDK25:$JDK25:" "JDK25:$JDK25:-XX:+UseCompactObjectHeaders" "JDK27:$JDK27:" "JDK27:$JDK27:-XX:-UseCompactObjectHeaders"; do
    jdk_label="${spec%%:*}"; rest="${spec#*:}"; dir="${rest%%:*}"; mode_flags="${rest#*:}"
    if [ "$jdk_label" = "JDK25" ]; then
        if [ -n "$mode_flags" ]; then mode_label="compact"; else mode_label="default"; fi
    else
        if [ -n "$mode_flags" ]; then mode_label="noncompact"; else mode_label="default-compact"; fi
    fi
    run_safety "safety-${jdk_label}-${mode_label}-G1" "$dir" "$mode_flags" "${G1_FLAGS[*]}" "$G1_OBJECTS" "" || exit 1
    run_safety "safety-${jdk_label}-${mode_label}-ZGC-defaultalign" "$dir" "$mode_flags" "${ZGC_FLAGS[*]}" 5 "" || exit 1
    run_safety "safety-${jdk_label}-${mode_label}-ZGC-padded32" "$dir" "$mode_flags" "${ZGC_FLAGS[*]}" "$PADDED_OBJECTS" "-XX:ObjectAlignmentInBytes=32" || exit 1

    verify_flags="$(zverify_flags "$dir")"
    stress_flags=""
    if has_bool_flag "$dir" "ZStressRelocateInPlace"; then stress_flags="$stress_flags -XX:+ZStressRelocateInPlace"; fi
    if has_bool_flag "$dir" "ZStressFastMediumPageAllocation"; then stress_flags="$stress_flags -XX:+ZStressFastMediumPageAllocation"; fi
    verify_extra="-XX:+UnlockDiagnosticVMOptions -XX:ObjectAlignmentInBytes=32 $verify_flags $stress_flags"
    run_safety "safety-${jdk_label}-${mode_label}-ZGC-verify" "$dir" "$mode_flags" "${ZGC_FLAGS[*]}" "$VERIFY_OBJECTS" "$verify_extra" || exit 1
done

# ---------- 3. Microbenchmarks ----------
echo "== Stage 2 microbenchmarks =="
BENCH_TSV="$LOGS/stage2-bench.tsv"
printf 'jdk\tgc\tkind\tthreads\tops\tmedian_ns_per_op\trounds_ns_per_op\n' > "$BENCH_TSV"
run_bench() {
    local name="$1" java_dir="$2" gc_label="$3" gc_flags="$4" extra_flags="$5"
    local -a cmd=( "$java_dir/bin/java" "--add-exports" "java.base/jdk.internal.misc=ALL-UNNAMED" )
    local -a gf ef
    # shellcheck disable=SC2206
    gf=( $gc_flags ); ef=( $extra_flags )
    cmd+=( "${gf[@]}" "${ef[@]}" -cp "$CP" poc.shapes.Stage2Bench )
    printf '%s\n' "${cmd[@]}" > "$LOGS/stage2-bench-${name}.command"
    local log="$LOGS/stage2-bench-${name}.log"
    "${cmd[@]}" > "$log" 2>&1 || { echo "BENCH FAILED $name"; tail -40 "$log"; exit 1; }
    # With -XX:+PrintInlining, VM output can interleave with benchmark stdout on the same
    # physical line; extract the BENCH record from anywhere on the line.
    grep -ao 'BENCH|kind=[^|]*|threads=[^|]*|ops=[^|]*|medianNsPerOp=[^|]*|roundsNsPerOp=[^\r\n]*' "$log" \
        | awk -F'|' -v j="$name" -v g="$gc_label" 'BEGIN{OFS="\t"} {
        kind=""; th=""; ops=""; med=""; raw="";
        for (i=2;i<=NF;i++) { split($i, kv, "="); if (kv[1]=="kind") kind=kv[2]; else if (kv[1]=="threads") th=kv[2]; else if (kv[1]=="ops") ops=kv[2]; else if (kv[1]=="medianNsPerOp") med=kv[2]; else if (kv[1]=="roundsNsPerOp") raw=kv[2]; }
        print j,g,kind,th,ops,med,raw;
    }' >> "$BENCH_TSV"
}

run_bench "JDK25-G1" "$JDK25" "G1" "${G1_FLAGS[*]}" ""
run_bench "JDK27-G1" "$JDK27" "G1" "${G1_FLAGS[*]}" ""
run_bench "JDK25-ZGC" "$JDK25" "ZGC" "${ZGC_FLAGS[*]}" ""
run_bench "JDK27-ZGC" "$JDK27" "ZGC" "${ZGC_FLAGS[*]}" ""
# Inlining log for the JDK27 default run.
run_bench "JDK27-G1-inlining" "$JDK27" "G1-inlining" "${G1_FLAGS[*]}" "-XX:+UnlockDiagnosticVMOptions -XX:+PrintCompilation -XX:+PrintInlining"

echo "== Stage 2 complete =="
cat "$PROBE_TSV"
echo "---- safety logs ----"
grep -hE '^(SAFETY_|SELECT|STAGE2_SAFETY)' "$LOGS"/stage2-safety-*.log | tail -80
echo "---- bench ----"
cat "$BENCH_TSV"
