#!/usr/bin/env bash
# Stage 2 adjustment runner: IdMode probe/stress/verify, hash special, side-table bench,
# mode selection logs, load-time reserve agent ZGC stress/verify, and Add-Exports test.
set -u

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT="$(cd "$ROOT/.." && pwd)"
JDK25="${JDK25:-/usr/lib/jvm/java-25-openjdk}"
JDK27="${JDK27:-/usr/lib/jvm/java-27-openjdk}"
BUILD="$ROOT/build"
LOGS="$ROOT/logs"
CP="$BUILD/classes:$PROJECT/build/classes/java/main"
ID_STRESS_OBJECTS="${ID_STRESS_OBJECTS:-80}"
ID_PADDED_OBJECTS="${ID_PADDED_OBJECTS:-50}"
ID_VERIFY_OBJECTS="${ID_VERIFY_OBJECTS:-5}"
RESERVE_STRESS_OBJECTS="${RESERVE_STRESS_OBJECTS:-50}"
RESERVE_VERIFY_OBJECTS="${RESERVE_VERIFY_OBJECTS:-5}"

mkdir -p "$LOGS" "$BUILD/lib" "$BUILD/agent-classes"

echo "== Compiling project main classes =="
JAVA_HOME="$JDK25" "$PROJECT/gradlew" -p "$PROJECT" -q compileJava \
    > "$LOGS/adjust-compile-project.log" 2>&1 || {
        echo "Project compile failed"; tail -60 "$LOGS/adjust-compile-project.log"; exit 1;
    }

echo "== Compiling adjustment PoC and agents =="
rm -rf "$BUILD/classes" "$BUILD/agent-classes"
mkdir -p "$BUILD/classes" "$BUILD/agent-classes" "$BUILD/lib"
find "$ROOT/src" -name '*.java' ! -name 'PocAgent.java' ! -name 'ReserveAgent.java' ! -name 'AddExportsAgent.java' \
    > "$BUILD/adjust-sources.txt"
"$JDK25/bin/javac" --add-exports java.base/jdk.internal.misc=ALL-UNNAMED \
    -cp "$CP" -d "$BUILD/classes" @"$BUILD/adjust-sources.txt" \
    > "$LOGS/adjust-compile-poc.log" 2>&1 || {
        echo "PoC compile failed"; tail -100 "$LOGS/adjust-compile-poc.log"; exit 1;
    }
ASM_JAR="$(find "$HOME/.gradle/caches/modules-2/files-2.1/org.ow2.asm/asm/9.10.1" -name 'asm-9.10.1.jar' | head -1)"
if [ -z "$ASM_JAR" ]; then echo "ASM 9.10.1 jar not found"; exit 1; fi
cp "$ASM_JAR" "$BUILD/lib/asm-9.10.1.jar"
"$JDK25/bin/javac" -cp "$ASM_JAR" -d "$BUILD/agent-classes" \
    "$ROOT/src/poc/PocAgent.java" "$ROOT/src/poc/ReserveAgent.java" "$ROOT/src/poc/AddExportsAgent.java" \
    > "$LOGS/adjust-compile-agents.log" 2>&1 || {
        echo "Agent compile failed"; tail -80 "$LOGS/adjust-compile-agents.log"; exit 1;
    }
printf 'Manifest-Version: 1.0\nPremain-Class: poc.PocAgent\n\n' > "$BUILD/POC.MF"
"$JDK25/bin/jar" cfm "$BUILD/poc-agent.jar" "$BUILD/POC.MF" -C "$BUILD/agent-classes" poc/PocAgent.class
printf 'Manifest-Version: 1.0\nPremain-Class: poc.ReserveAgent\nClass-Path: lib/asm-9.10.1.jar\n\n' > "$BUILD/RESERVE.MF"
"$JDK25/bin/jar" cfm "$BUILD/reserve-agent.jar" "$BUILD/RESERVE.MF" -C "$BUILD/agent-classes" .
printf 'Manifest-Version: 1.0\nPremain-Class: poc.AddExportsAgent\n\n' > "$BUILD/ADDEXPORTS.MF"
"$JDK25/bin/jar" cfm "$BUILD/addexports-agent.jar" "$BUILD/ADDEXPORTS.MF" -C "$BUILD/agent-classes" .

COMMON=( "-javaagent:$BUILD/poc-agent.jar" "--add-exports" "java.base/jdk.internal.misc=ALL-UNNAMED" )
G1_FLAGS=( "-XX:+UseG1GC" "-Xmx256m" )
ZGC_FLAGS=( "-XX:+UseZGC" "-Xmx256m" "-XX:ZCollectionInterval=0.05" "-XX:ZCollectionIntervalMinor=0.05" )
ZGC_VERIFY_FLAGS=( "-XX:+UnlockDiagnosticVMOptions" "-XX:+ZVerifyForwarding" "-XX:+ZVerifyMarking" "-XX:+ZVerifyObjects" "-XX:+ZVerifyRemembered" "-XX:+ZVerifyRoots" "-XX:+ZStressRelocateInPlace" "-XX:+ZStressFastMediumPageAllocation" )

header_specs=(
    "JDK25|default|$JDK25|"
    "JDK25|compact|$JDK25|-XX:+UseCompactObjectHeaders"
    "JDK27|default-compact|$JDK27|"
    "JDK27|noncompact|$JDK27|-XX:-UseCompactObjectHeaders"
)

stop_severe() {
    echo "STOP_SEVERE $*"; exit 1;
}

# ---------- 1. IdMode probe matrix ----------
echo "== IdMode probe matrix =="
IDPROBE_TSV="$LOGS/adjust-idprobe.tsv"
printf 'jdk\thead_mode\tgc\tshape\ttarget_size\tshadow_size\tmax_field_end\ttail_slack\thandle_offset\thandle_size\tin_slack\tcompact\treason\n' > "$IDPROBE_TSV"
for spec in "${header_specs[@]}"; do
    IFS='|' read -r jdk head dir mode_flags <<< "$spec"
    for gc in G1 ZGC; do
        if [ "$gc" = G1 ]; then gc_flags=("${G1_FLAGS[@]}"); else gc_flags=("${ZGC_FLAGS[@]}"); fi
        mf=(); [ -n "$mode_flags" ] && mf=( $mode_flags )
        log="$LOGS/adjust-idprobe-${jdk}-${head}-${gc}.log"
        if ! "$dir/bin/java" "${COMMON[@]}" "${mf[@]}" "${gc_flags[@]}" -cp "$CP" poc.shapes.IdModeMain probe \
                > "$log" 2>&1; then
            echo "IDPROBE FAILED $jdk $head $gc"; tail -30 "$log"; exit 1;
        fi
        awk -F'\t' -v j="$jdk" -v m="$head" -v g="$gc" 'BEGIN{OFS="\t"}
            $1=="IDPROBE" { print j,m,g,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11 }' "$log" >> "$IDPROBE_TSV"
    done
done

# ---------- 2. IdMode hash special (compact headers, G1/ZGC) ----------
echo "== IdMode hash special =="
run_id_checked() {
    local name="$1" dir="$2" mode_flags="$3" gc_flags="$4" extra_flags="$5" mode="$6" objects="$7"
    local -a mf gf ef
    mf=( $mode_flags ); gf=( $gc_flags ); ef=( $extra_flags )
    local log="$LOGS/adjust-${name}.log"
    if ! "$dir/bin/java" "${COMMON[@]}" "${mf[@]}" "${gf[@]}" "${ef[@]}" \
            -cp "$CP" poc.shapes.IdModeMain "$mode" "$objects" > "$log" 2>&1; then
        echo "IDMODE FAILED/CRASHED $name (see $log)"; tail -40 "$log"; stop_severe "$name";
    fi
    if grep -q 'SEVERE_DEFECT\|Exception in thread' "$log"; then
        echo "IDMODE SEVERE $name (see $log)"; tail -40 "$log"; stop_severe "$name";
    fi
    echo "IDMODE_OK $name $(grep -E 'ID_HASH_PASS|IDMODE_STRESS_PASS|ID_CLEANER' "$log" | tail -1)"
}
for jdk in JDK25 JDK27; do
    if [ "$jdk" = JDK25 ]; then dir="$JDK25"; compact_flag="-XX:+UseCompactObjectHeaders"; else dir="$JDK27"; compact_flag=""; fi
    run_id_checked "idhash-${jdk}-compact-G1" "$dir" "$compact_flag" "${G1_FLAGS[*]}" "" hash 0
    run_id_checked "idhash-${jdk}-compact-ZGC" "$dir" "$compact_flag" "${ZGC_FLAGS[*]}" \
        "-XX:+UnlockDiagnosticVMOptions -XX:+ZVerifyForwarding -XX:+ZVerifyMarking -XX:+ZVerifyObjects -XX:+ZVerifyRemembered -XX:+ZVerifyRoots" hash 0
done

# ---------- 3. IdMode Cleaner tests ----------
echo "== IdMode Cleaner =="
run_id_checked "idcleaner-JDK25-compact-G1" "$JDK25" "-XX:+UseCompactObjectHeaders" "${G1_FLAGS[*]}" "" cleaner 0
run_id_checked "idcleaner-JDK27-compact-ZGC" "$JDK27" "" "${ZGC_FLAGS[*]}" "" cleaner 0

# ---------- 4. IdMode stress + ZGC stress/VVerify ----------
echo "== IdMode stress matrix =="
for spec in "${header_specs[@]}"; do
    IFS='|' read -r jdk head dir mode_flags <<< "$spec"
    run_id_checked "idstress-${jdk}-${head}-G1" "$dir" "$mode_flags" "${G1_FLAGS[*]}" "" stress "$ID_STRESS_OBJECTS"
done
for spec in "${header_specs[@]}"; do
    IFS='|' read -r jdk head dir mode_flags <<< "$spec"
    run_id_checked "idstress-${jdk}-${head}-ZGC" "$dir" "$mode_flags" "${ZGC_FLAGS[*]}" "" stress "$ID_STRESS_OBJECTS"
done
for spec in "${header_specs[@]}"; do
    IFS='|' read -r jdk head dir mode_flags <<< "$spec"
    run_id_checked "idstress-${jdk}-${head}-ZGC-padded32" "$dir" "$mode_flags" "${ZGC_FLAGS[*]}" \
        "-XX:ObjectAlignmentInBytes=32" stress "$ID_PADDED_OBJECTS"
done
for spec in "${header_specs[@]}"; do
    IFS='|' read -r jdk head dir mode_flags <<< "$spec"
    run_id_checked "idverify-${jdk}-${head}-ZGC" "$dir" "$mode_flags" "${ZGC_FLAGS[*]}" \
        "${ZGC_VERIFY_FLAGS[*]}" stress "$ID_VERIFY_OBJECTS"
done
for spec in "${header_specs[@]}"; do
    IFS='|' read -r jdk head dir mode_flags <<< "$spec"
    run_id_checked "idverify-${jdk}-${head}-ZGC-padded32" "$dir" "$mode_flags" "${ZGC_FLAGS[*]}" \
        "-XX:ObjectAlignmentInBytes=32 ${ZGC_VERIFY_FLAGS[*]}" stress "$ID_VERIFY_OBJECTS"
done

# ---------- 5. Side-table microbenchmark ----------
echo "== Side-table microbenchmark =="
SIDEBENCH_TSV="$LOGS/adjust-sidebench.tsv"
printf 'jdk\tgc\tstrategy\tthreads\tops\tmedian_ns_per_op\trounds_ns_per_op\n' > "$SIDEBENCH_TSV"
run_sidebench() {
    local name="$1" dir="$2" gc_label="$3" gc_flags="$4"
    local log="$LOGS/adjust-sidebench-${name}.log"
    if ! "$dir/bin/java" --add-exports java.base/jdk.internal.misc=ALL-UNNAMED $gc_flags \
            -cp "$CP" poc.shapes.SideBenchMain > "$log" 2>&1; then
        echo "SIDEBENCH FAILED $name"; tail -40 "$log"; exit 1;
    fi
    grep -ao 'SIDEBENCH|strategy=[^|]*|threads=[^|]*|ops=[^|]*|medianNsPerOp=[^|]*|roundsNsPerOp=[^\r\n]*' "$log" \
        | awk -F'|' -v j="$name" -v g="$gc_label" 'BEGIN{OFS="\t"} {
            strategy=""; threads=""; ops=""; med=""; rounds="";
            for (i=2;i<=NF;i++) { split($i,kv,"="); if (kv[1]=="strategy") strategy=kv[2]; else if (kv[1]=="threads") threads=kv[2]; else if (kv[1]=="ops") ops=kv[2]; else if (kv[1]=="medianNsPerOp") med=kv[2]; else if (kv[1]=="roundsNsPerOp") rounds=kv[2]; }
            print j,g,strategy,threads,ops,med,rounds;
        }' >> "$SIDEBENCH_TSV"
}
run_sidebench "JDK25-G1" "$JDK25" "G1" "${G1_FLAGS[*]}"
run_sidebench "JDK27-G1" "$JDK27" "G1" "${G1_FLAGS[*]}"
run_sidebench "JDK25-ZGC" "$JDK25" "ZGC" "${ZGC_FLAGS[*]}"
run_sidebench "JDK27-ZGC" "$JDK27" "ZGC" "${ZGC_FLAGS[*]}"

# ---------- 5b. FastSideTable functional parity ----------
echo "== FastSideTable parity =="
for spec in "JDK25|$JDK25" "JDK27|$JDK27"; do
    IFS='|' read -r label dir <<< "$spec"
    log="$LOGS/adjust-fastparity-${label}.log"
    if ! "$dir/bin/java" -cp "$CP" poc.shapes.FastSideTableParityMain > "$log" 2>&1; then
        echo "FASTPARITY FAILED $label"; tail -30 "$log"; exit 1;
    fi
    grep -q '^FASTSIDETABLE_PARITY_PASS' "$log" || { echo "FASTPARITY missing PASS $label"; exit 1; }
    echo "FASTPARITY_OK $label"
done

# ---------- 6. Mode selection logs ----------
echo "== Mode selection logs =="
"$JDK25/bin/java" "${COMMON[@]}" -XX:+UseCompactObjectHeaders "${G1_FLAGS[@]}" -cp "$CP" \
    poc.shapes.ModeSelectMain id > "$LOGS/adjust-mode-id.log" 2>&1 || stop_severe "mode-id"
grep -q 'selected=fast-side-table' "$LOGS/adjust-mode-id.log" || stop_severe "mode-id-selected"
grep -q 'id=experimental-disabled' "$LOGS/adjust-mode-id.log" || stop_severe "mode-id-experimental-notice"
"$JDK27/bin/java" "${COMMON[@]}" "${G1_FLAGS[@]}" -cp "$CP" \
    poc.shapes.ModeSelectMain fallback > "$LOGS/adjust-mode-fallback.log" 2>&1 || stop_severe "mode-fallback"
grep -q 'selected=fast-side-table' "$LOGS/adjust-mode-fallback.log" || stop_severe "mode-fallback-selected"
"$JDK27/bin/java" -javaagent:"$BUILD/reserve-agent.jar" --add-exports java.base/jdk.internal.misc=ALL-UNNAMED \
    "${G1_FLAGS[@]}" -cp "$CP" poc.shapes.ModeSelectMain direct > "$LOGS/adjust-mode-direct.log" 2>&1 || stop_severe "mode-direct"
grep -q 'selected=direct-field' "$LOGS/adjust-mode-direct.log" || stop_severe "mode-direct-selected"

# ---------- 7. Load-time reserved $mixti_ext field under ZGC ----------
echo "== Load-time reserve ZGC stress/verify =="
run_reserve() {
    local name="$1" dir="$2" mode_flags="$3" extra_flags="$4" objects="$5"
    local -a mf ef
    mf=( $mode_flags ); ef=( $extra_flags )
    local log="$LOGS/adjust-${name}.log"
    if ! "$dir/bin/java" -javaagent:"$BUILD/reserve-agent.jar" \
            --add-exports java.base/jdk.internal.misc=ALL-UNNAMED "${mf[@]}" "${ZGC_FLAGS[@]}" \
            "${ef[@]}" -cp "$CP" poc.shapes.ReserveMain "$objects" > "$log" 2>&1; then
        echo "RESERVE FAILED/CRASHED $name (see $log)"; tail -40 "$log"; stop_severe "$name";
    fi
    if grep -q 'SEVERE_DEFECT\|Exception in thread' "$log"; then
        echo "RESERVE SEVERE $name (see $log)"; tail -40 "$log"; stop_severe "$name";
    fi
    grep -q '^RESERVE_PASS' "$log" || stop_severe "reserve-incomplete-$name"
    echo "RESERVE_OK $name $(grep -c '^RESERVE_STRESS' "$log") stress_rounds"
}
for spec in "${header_specs[@]}"; do
    IFS='|' read -r jdk head dir mode_flags <<< "$spec"
    run_reserve "reserve-${jdk}-${head}-stress" "$dir" "$mode_flags" "" "$RESERVE_STRESS_OBJECTS"
done
for spec in "${header_specs[@]}"; do
    IFS='|' read -r jdk head dir mode_flags <<< "$spec"
    run_reserve "reserve-${jdk}-${head}-verify" "$dir" "$mode_flags" "${ZGC_VERIFY_FLAGS[*]}" "$RESERVE_VERIFY_OBJECTS"
done

# ---------- 8. Add-Exports without startup --add-exports ----------
echo "== Add-Exports redefineModule test =="
for spec in "JDK25|$JDK25" "JDK27|$JDK27"; do
    IFS='|' read -r label dir <<< "$spec"
    log="$LOGS/adjust-addexports-${label}-probe.log"
    if ! "$dir/bin/java" -javaagent:"$BUILD/addexports-agent.jar" -cp "$CP" poc.AddExportsProbe \
            > "$log" 2>&1; then
        echo "ADDEXPORTS FAILED $label"; tail -40 "$log"; exit 1;
    fi
    grep -q 'ADDEXPORTS_PROBE_OK' "$log" || { echo "ADDEXPORTS missing OK $label"; exit 1; }
    log2="$LOGS/adjust-addexports-${label}-idprobe.log"
    if ! "$dir/bin/java" -javaagent:"$BUILD/addexports-agent.jar" -javaagent:"$BUILD/poc-agent.jar" \
            "${G1_FLAGS[@]}" -cp "$CP" poc.shapes.IdModeMain probe > "$log2" 2>&1; then
        echo "ADDEXPORTS POc FAILED $label"; tail -40 "$log2"; exit 1;
    fi
    grep -q '^IDPROBE' "$log2" || { echo "ADDEXPORTS POc missing probe $label"; exit 1; }
    echo "ADDEXPORTS_OK $label probe=$(grep -c '^IDPROBE' "$log2")"
done

echo "== Adjustments complete =="
echo "idprobe=$(($(wc -l < "$IDPROBE_TSV") - 1)) sidebench=$(($(wc -l < "$SIDEBENCH_TSV") - 1))"
