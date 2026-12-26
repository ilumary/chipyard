#!/usr/bin/env bash
# Builds and runs NUMA benchmarks on the benchmark setups, many simulations at once.
#
#   scripts/run-bench.sh [options] BENCH...
#
#   BENCH    benchmark names, as given to add_numa_bench in tests/CMakeLists.txt
#   -s LIST  setups to run, comma-separated (default: single,numa)
#   -j N     simulations running at the same time (default: 32)
#   -b N     parallel jobs for each build (default: 32)
#   -c N     cycle limit per simulation (default: 100000000; Chipyard's own default is 10000000)
#   -t       with the instruction trace (+verbose) on every setup: much slower, large files
#   -n       no build: run the simulators and binaries as they are
#   -o DIR   where logs and results go (default: bench-results/<date>-<time> in Chipyard)
#
# Steps:
#   1. builds the benchmark binaries (<bench>.single.riscv, <bench>.numa.riscv)
#   2. builds the simulator of every setup: the first alone, because it may have to rebuild
#      Chipyard's Scala jar, then the others in parallel
#   3. runs every benchmark on every setup, at most -j at a time
# Prints one line per run. Errors (of builds or runs) are shown with the relevant log lines;
# the exit code is 0 only if everything passed. Run it inside the nix develop shell.
#
# Output in the results directory:
#   <bench>.<setup>.log   the run's output: the program's printf, [BENCH] records, errors
#   <bench>.<setup>.out   only for verbose runs (-t, *-log setups): everything the RTL prints,
#                         i.e. Rocket's instruction trace and, on *-log setups, the [TLX] log
#   <bench>.<setup>.tlx.out  only for *-log setups: the [TLX] records alone, without the prefix,
#                         one JSON object per line (what the visualizer reads)
#   results.jsonl         the [BENCH] records of all runs (each names its bench and setup)
#   build-*.log           build output
#
# RTL printf (instruction trace, [TLX] log) only prints with +verbose (rocket-chip's TestDriver),
# and +verbose always enables both. Normal runs therefore use run-binary-fast (no +verbose,
# fastest); verbose runs use run-binary, which adds +verbose and decodes the trace (spike-dasm).
# Take performance numbers from normal runs; use verbose runs to debug.

set -uo pipefail

# Setups: the simulator config, and which binary runs on it (<bench>.<binary>.riscv).
# Setups compared with each other must run the same binary: a later CXL setup runs the
# "numa" binaries unchanged, e.g. CONFIG[cxl]=BenchCxlConfig, BINARY[cxl]=numa.
# The *-log setups add the TileLink log for the visualizer; they always run verbose, since the
# log is RTL printf ([TLX] lines in <bench>.<setup>.out).
declare -A CONFIG=( [single]=BenchSingleChipConfig [numa]=BenchNumaConfig
                    [single-log]=TLLogBenchSingleChipConfig [numa-log]=TLLogBenchNumaConfig )
declare -A BINARY=( [single]=single [numa]=numa [single-log]=single [numa-log]=numa )
declare -A VERBOSE=( [single-log]=1 [numa-log]=1 )

usage() { sed -n '2,/^$/s/^# \{0,1\}//p' "$0"; exit "${1:-0}"; }

SETUP_LIST=single,numa
PAR=32
BUILD_JOBS=32
CYCLES=100000000
NO_BUILD=0
TRACE=0
OUT=
while getopts "s:j:b:c:tno:h" opt; do
  case $opt in
    s) SETUP_LIST=$OPTARG ;;
    j) PAR=$OPTARG ;;
    b) BUILD_JOBS=$OPTARG ;;
    c) CYCLES=$OPTARG ;;
    t) TRACE=1 ;;
    n) NO_BUILD=1 ;;
    o) OUT=$OPTARG ;;
    h) usage 0 ;;
    *) usage 1 ;;
  esac
done
shift $((OPTIND - 1))
BENCHES=("$@")
(( ${#BENCHES[@]} > 0 )) || { echo "no benchmarks given" >&2; usage 1; }

IFS=, read -r -a SETUPS <<< "$SETUP_LIST"
for s in "${SETUPS[@]}"; do
  [[ -v CONFIG[$s] ]] || { echo "unknown setup '$s' (known: ${!CONFIG[*]})" >&2; exit 1; }
done

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
SIMDIR=$ROOT/sims/verilator
TESTDIR=$ROOT/tests
BUILDDIR=$TESTDIR/build
[ -d "$SIMDIR" ] || { echo "not in a Chipyard checkout: $SIMDIR missing" >&2; exit 1; }
OUT=${OUT:-$ROOT/bench-results/$(date +%Y%m%d-%H%M%S)}
mkdir -p "$OUT"
OUT=$(cd "$OUT" && pwd)

# Ctrl-C stops everything this script started, simulators included.
trap 'trap - INT TERM; echo; echo "interrupted"; kill 0; exit 130' INT TERM

fmt_time() { printf '%dm%02ds' $(( $1 / 60 )) $(( $1 % 60 )); }

# Waits until no process has the file open any more (Linux /proc), at most 60 s.
wait_closed() {
  local f i
  f=$(readlink -f "$1")
  for (( i = 0; i < 120; i++ )); do
    # by output, not exit status: find also fails on /proc entries it may not read
    [ -n "$(find /proc/[0-9]*/fd -maxdepth 1 -lname "$f" -print -quit 2>/dev/null)" ] || return 0
    sleep 0.5
  done
}

# The lines of a log that explain a failure, else its end.
show_error() {
  local log=$1 hits
  hits=$(grep -a -E -i '\*\*\* FAILED|assert|%Error|error|"result":"fail"|not found|No rule|timeout' "$log" | tail -n 15)
  if [ -n "$hits" ]; then
    printf '%s\n' "$hits" | sed 's/^/    /'
  else
    tail -n 20 "$log" | sed 's/^/    /'
  fi
  echo "    full log: $log"
}

# ---- 1. + 2. build ---------------------------------------------------------------------------

build_config() {
  local c=$1 log=$OUT/build-$1.log t0=$SECONDS
  if make -C "$SIMDIR" --no-print-directory CONFIG="$c" -j"$BUILD_JOBS" > "$log" 2>&1; then
    echo "built  $c ($(fmt_time $(( SECONDS - t0 ))))"
  else
    echo "FAIL   building $c"
    show_error "$log"
    return 1
  fi
}

if (( ! NO_BUILD )); then
  targets=()
  for b in "${BENCHES[@]}"; do
    for s in "${SETUPS[@]}"; do targets+=("$b.${BINARY[$s]}"); done
  done
  mapfile -t targets < <(printf '%s\n' "${targets[@]}" | sort -u)
  log=$OUT/build-binaries.log
  : > "$log"
  if [ ! -f "$BUILDDIR/CMakeCache.txt" ]; then
    cmake -S "$TESTDIR" -B "$BUILDDIR" >> "$log" 2>&1 || { echo "FAIL   configuring tests/build"; show_error "$log"; exit 1; }
  fi
  if cmake --build "$BUILDDIR" -j "$BUILD_JOBS" --target "${targets[@]}" >> "$log" 2>&1; then
    echo "built  binaries: ${targets[*]}"
  else
    echo "FAIL   building binaries"
    show_error "$log"
    exit 1
  fi

  configs=()
  for s in "${SETUPS[@]}"; do configs+=("${CONFIG[$s]}"); done
  mapfile -t configs < <(printf '%s\n' "${configs[@]}" | awk '!seen[$0]++')
  build_config "${configs[0]}" || exit 1
  pids=()
  for c in "${configs[@]:1}"; do build_config "$c" & pids+=($!); done
  build_failed=0
  for p in "${pids[@]}"; do wait "$p" || build_failed=1; done
  (( build_failed )) && exit 1
fi

# ---- 3. run ----------------------------------------------------------------------------------

run_one() {
  local b=$1 s=$2
  local cfg=${CONFIG[$s]} bin=$BUILDDIR/$b.${BINARY[$s]}.riscv log=$OUT/$b.$s.log
  local t0=$SECONDS ok=1 target=run-binary-fast
  (( TRACE )) || [[ -v VERBOSE[$s] ]] && target=run-binary
  if [ ! -f "$bin" ]; then
    echo "binary not found: $bin" > "$log"
    ok=0
  elif ! make -C "$SIMDIR" --no-print-directory CONFIG="$cfg" BREAK_SIM_PREREQ=1 LOADMEM=1 \
         TIMEOUT_CYCLES="$CYCLES" BINARY="$bin" "$target" > "$log" 2>&1; then
    ok=0
  elif ! grep -a -q '"result":"pass"' "$log"; then
    echo "no passing [BENCH] result record in the output" >> "$log"
    ok=0
  fi
  if [ "$target" = run-binary ]; then  # run-binary writes the RTL output next to the simulator
    local rtl=$SIMDIR/output/chipyard.harness.TestHarness.$cfg/$b.${BINARY[$s]}.out
    if [ -f "$rtl" ]; then
      mv "$rtl" "$OUT/$b.$s.out"          # mv, not cp: spike-dasm may still be writing it
      wait_closed "$OUT/$b.$s.out"        # so wait until it has closed the file
      sed -n 's/^\[TLX\] //p' "$OUT/$b.$s.out" > "$OUT/$b.$s.tlx.out"
      [ -s "$OUT/$b.$s.tlx.out" ] || rm -f "$OUT/$b.$s.tlx.out"   # config without the TileLink log
    fi
  fi
  local t
  t=$(fmt_time $(( SECONDS - t0 )))
  if (( ok )); then
    printf 'PASS   %-28s %-8s %s\n' "$b" "$s" "$t"
    echo pass > "$OUT/$b.$s.status"
  else
    printf 'FAIL   %-28s %-8s %s\n' "$b" "$s" "$t"
    echo fail > "$OUT/$b.$s.status"
  fi
}

runs=$(( ${#BENCHES[@]} * ${#SETUPS[@]} ))
echo "running $runs simulations, up to $PAR at a time, logs in $OUT"
active=0
for b in "${BENCHES[@]}"; do
  for s in "${SETUPS[@]}"; do
    if (( active >= PAR )); then wait -n; active=$(( active - 1 )); fi
    rm -f "$OUT/$b.$s.status"
    run_one "$b" "$s" &
    active=$(( active + 1 ))
  done
done
wait

# ---- summary ---------------------------------------------------------------------------------

: > "$OUT/results.jsonl"
failed=()
for b in "${BENCHES[@]}"; do
  for s in "${SETUPS[@]}"; do
    grep -a -o '\[BENCH\] {.*}' "$OUT/$b.$s.log" 2>/dev/null | sed 's/^\[BENCH\] //' >> "$OUT/results.jsonl"
    [ "$(cat "$OUT/$b.$s.status" 2>/dev/null)" = pass ] || failed+=("$b $s")
  done
done

if (( ${#failed[@]} == 0 )); then
  echo "all $runs runs passed; results: $OUT/results.jsonl"
  exit 0
fi
echo
echo "${#failed[@]} of $runs runs failed:"
for f in "${failed[@]}"; do
  read -r b s <<< "$f"
  echo "== $b on $s (${CONFIG[$s]})"
  show_error "$OUT/$b.$s.log"
done
exit 1