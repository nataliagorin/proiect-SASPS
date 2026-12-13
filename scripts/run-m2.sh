#!/usr/bin/env bash
# Runs the M2 measurement campaign (docs/experiments.md) on every variant and writes everything to results/m2/.
#
#   scripts/run-m2.sh                     full campaign, several hours: run it overnight
#   scripts/run-m2.sh --compact           every scenario, smaller: about 1.5 hours
#   scripts/run-m2.sh --quick             few transfers, 1 repetition: checks the pipeline in ~20 minutes
#   scripts/run-m2.sh --variants "V2 V4"  only some variants
#   scripts/run-m2.sh --scenarios "baseline outage"
#   scripts/run-m2.sh --skip-build --skip-plots --keep    reuse the jar, no charts, append to results/m2
#
# Scenarios: baseline, contention, pool, latency, outage, crash. Every variant runs in its own JVM with only its
# own recovery switched on (docs/contracts.md, "Recuperarea"); the benchmark refuses any other combination.
# latency and outage go through Toxiproxy (docker-compose.chaos.yml, profile chaos); crash kills the load JVM
# with kill -9 and measures the variant's recovery in a second JVM (results/m2/recovery.csv).
# Without --keep, a previous results/m2 is moved to results/m2.<timestamp>/.
# Exits 1 if any run broke the acceptance gate or failed; the other runs still go on.
#
# Measure on a laptop on mains power, with other applications closed.
set -euo pipefail

cd "$(dirname "$0")/.."

ALL_SCENARIOS="baseline contention pool latency outage crash"
SCENARIOS="$ALL_SCENARIOS"
VARIANTS="V1 V2 V3 V4"
QUICK=false
COMPACT=false
SKIP_BUILD=false
SKIP_PLOTS=false
KEEP=false
RESULTS_DIR=results/m2
HEAP="${BENCHMARK_HEAP:-2g}"

while [[ $# -gt 0 ]]; do
    case "$1" in
        --quick) QUICK=true ;;
        --compact) COMPACT=true ;;
        --skip-build) SKIP_BUILD=true ;;
        --skip-plots) SKIP_PLOTS=true ;;
        --keep) KEEP=true ;;
        --scenarios) SCENARIOS="$2"; shift ;;
        --variants) VARIANTS="$2"; shift ;;
        -h|--help) sed -n '2,20p' "$0"; exit 0 ;;
        *) echo "Unknown option: $1 (see --help)" >&2; exit 2 ;;
    esac
    shift
done

for scenario in $SCENARIOS; do
    [[ " $ALL_SCENARIOS " == *" $scenario "* ]] || { echo "Unknown scenario: $scenario" >&2; exit 2; }
done
for variant in $VARIANTS; do
    [[ " V1 V2 V3 V4 " == *" $variant "* ]] || { echo "Unknown variant: $variant" >&2; exit 2; }
done

log() { printf '\n\033[1m== %s\033[0m\n' "$*"; }

# --- Environment ---------------------------------------------------------------------------------------------------

JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"
JAVA_MAJOR=$("$JAVA" -XshowSettings:properties -version 2>&1 | awk -F'= ' '/java.specification.version/ {print $2}')
if [[ "${JAVA_MAJOR:-0}" -lt 25 ]]; then
    echo "JDK 25 is required, found ${JAVA_MAJOR:-none} ($JAVA). Set JAVA_HOME, e.g." >&2
    echo "  export JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64" >&2
    exit 1
fi

GIT_SHA=$(git rev-parse --short HEAD)
if ! git diff --quiet HEAD -- src pom.xml; then
    GIT_SHA="$GIT_SHA-dirty"
fi
DOCKER_VERSION=$(docker version --format '{{.Server.Version}}' 2>/dev/null || echo unknown)

# CONTENTION_TRANSFERS stays small: under contention V4 waits on cross-bank locks and runs ~10x slower.
if $QUICK; then
    TRANSFERS=1000; WARMUP=100; REPETITIONS=1; SLOW_TRANSFERS=200; OUTAGE_TRANSFERS=1500; LATENCY_REPS=1; CRASH_REPS=1
    CONTENTION_TRANSFERS=1000; RATES=0.0,0.1,0.3; THREADS=1,8,16
elif $COMPACT; then
    TRANSFERS=3000; WARMUP=100; REPETITIONS=2; SLOW_TRANSFERS=300; OUTAGE_TRANSFERS=3000; LATENCY_REPS=1; CRASH_REPS=2
    CONTENTION_TRANSFERS=1000; RATES=0.0,0.1,0.2,0.3; THREADS=1,4,8,16
else
    TRANSFERS=10000; WARMUP=200; REPETITIONS=3; SLOW_TRANSFERS=1000; OUTAGE_TRANSFERS=3000; LATENCY_REPS=2; CRASH_REPS=3
    CONTENTION_TRANSFERS=3000; RATES=0.0,0.05,0.1,0.2,0.3; THREADS=1,2,4,8,16
fi

# --- Databases, Toxiproxy and build --------------------------------------------------------------------------------

log "Starting the bank databases and Toxiproxy"
docker compose -f docker-compose.yml -f docker-compose.chaos.yml up -d --wait
curl -sf -X POST localhost:8474/reset >/dev/null

if ! $SKIP_BUILD; then
    log "Building the application (tests run in the regular build)"
    ./mvnw -B -q -DskipTests package
fi
JAR=$(ls target/saga-transfer-*.jar | grep -v plain | head -n 1)

if [[ -d "$RESULTS_DIR" ]] && ! $KEEP; then
    ARCHIVE="$RESULTS_DIR.$(date +%Y%m%d-%H%M%S)"
    log "Moving the previous $RESULTS_DIR/ to $ARCHIVE/"
    mv "$RESULTS_DIR" "$ARCHIVE"
fi
mkdir -p "$RESULTS_DIR/logs"

# --- Runs ----------------------------------------------------------------------------------------------------------

FAILED=0

# Only the measured variant's recovery is on; the benchmark checks it at startup.
recovery_flags() {
    local on="$1"
    echo "--app.recovery.enabled=$([[ $on == V1 ]] && echo true || echo false)" \
         "--app.orchestration.recovery.enabled=$([[ $on == V2 ]] && echo true || echo false)" \
         "--app.choreography.replay.enabled=$([[ $on == V3 ]] && echo true || echo false)" \
         "--app.twophase.recovery.enabled=$([[ $on == V4 ]] && echo true || echo false)"
}

# jvm_args <variant> <profiles>: the arguments shared by every benchmark JVM.
# Never repeat an --app.benchmark.* argument afterwards: Spring would merge both values into a list.
jvm_args() {
    local variant="$1" profiles="$2"
    echo "-Xms$HEAP -Xmx$HEAP -XX:+AlwaysPreTouch -jar $JAR --spring.profiles.active=$profiles" \
         "--app.benchmark.variants=$variant --app.benchmark.output-dir=$RESULTS_DIR" \
         "--app.benchmark.git-sha=$GIT_SHA --app.benchmark.docker-version=$DOCKER_VERSION" \
         "$(recovery_flags "$variant")"
}

# benchmark <log-name> <variant> <profiles> <extra Spring arguments...>
# TRANSFERS_OVERRIDE / WARMUP_OVERRIDE / REPS change those settings for one call.
benchmark() {
    local name="$1" variant="$2" profiles="$3"; shift 3
    log "$name · $variant"
    set +e
    # shellcheck disable=SC2046
    "$JAVA" $(jvm_args "$variant" "$profiles") \
        --app.benchmark.transfers="${TRANSFERS_OVERRIDE:-$TRANSFERS}" \
        --app.benchmark.warmup-transfers="${WARMUP_OVERRIDE:-$WARMUP}" \
        --app.benchmark.repetitions="${REPS:-$REPETITIONS}" \
        "$@" 2>&1 | tee "$RESULTS_DIR/logs/$name-$variant.log" | grep --line-buffered -E 'BenchmarkCampaign|Exception'
    local codes=("${PIPESTATUS[@]}")
    set -e
    if [[ "${codes[0]}" -ne 0 ]]; then
        echo "$name on $variant failed (exit ${codes[0]}); see $RESULTS_DIR/logs/$name-$variant.log" >&2
        FAILED=1
    fi
    curl -sf -X POST localhost:8474/reset >/dev/null || true
}

# crash <variant> <repetition>: load JVM killed with kill -9 mid-run, then the variant's recovery in a new JVM.
crash() {
    local variant="$1" rep="$2" logfile="$RESULTS_DIR/logs/crash-$variant-rep$rep"
    log "crash · $variant · repetition $rep"
    # shellcheck disable=SC2046
    "$JAVA" $(jvm_args "$variant" benchmark) --app.benchmark.scenario=crash \
        --app.benchmark.transfers=1000000 --app.benchmark.warmup-transfers=0 --app.benchmark.repetitions=1 \
        --app.benchmark.failure-rates=0.1 --app.benchmark.threads=8 > "$logfile-load.log" 2>&1 &
    local pid=$!
    # Wait for the load to start, let it run a few seconds, then kill without any shutdown.
    for _ in $(seq 1 120); do
        grep -q 'BenchmarkCampaign.*runs,' "$logfile-load.log" && break
        sleep 0.5
    done
    sleep "${CRASH_AFTER_S:-5}"
    kill -9 "$pid" 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
    set +e
    # shellcheck disable=SC2046
    "$JAVA" $(jvm_args "$variant" benchmark) --app.benchmark.scenario=crash --app.benchmark.mode=recovery-only \
        > "$logfile-recovery.log" 2>&1
    local code=$?
    set -e
    grep -E 'RecoveryCheck' "$logfile-recovery.log" | sed -E 's/^.*RecoveryCheck *: //' || true
    if [[ $code -ne 0 ]]; then
        echo "crash recovery on $variant failed (exit $code); see $logfile-recovery.log" >&2
        FAILED=1
    fi
}

for scenario in $SCENARIOS; do
    for variant in $VARIANTS; do
        case "$scenario" in
            baseline)
                # G1-G3, G5, G6: every failure rate x thread count.
                benchmark baseline "$variant" benchmark --app.benchmark.scenario=baseline \
                    --app.benchmark.failure-rates="$RATES" --app.benchmark.threads="$THREADS"
                ;;
            contention)
                # H4: 10 hot accounts, Zipf-weighted.
                TRANSFERS_OVERRIDE=$CONTENTION_TRANSFERS \
                    benchmark contention "$variant" benchmark --app.benchmark.scenario=contention \
                    --app.benchmark.distribution=zipf --app.benchmark.hot-accounts=10 \
                    --app.benchmark.failure-rates=0.0,0.1 --app.benchmark.threads=8,16
                ;;
            pool)
                # G8: the pool size is fixed at startup, so one JVM per size.
                for size in 5 10 20; do
                    benchmark "pool$size" "$variant" benchmark --app.benchmark.scenario=pool \
                        --app.datasource.alpha-bank.hikari.maximum-pool-size="$size" \
                        --app.datasource.beta-bank.hikari.maximum-pool-size="$size" \
                        --app.benchmark.failure-rates=0.0 --app.benchmark.threads=8,16
                done
                ;;
            latency)
                # Sensitivity: every response of Beta Bank delayed; fewer transfers, each one is slow.
                for ms in 50 200 500; do
                    TRANSFERS_OVERRIDE=$SLOW_TRANSFERS WARMUP_OVERRIDE=20 REPS=$LATENCY_REPS \
                        benchmark "latency$ms" "$variant" benchmark,chaos --app.benchmark.scenario="latency$ms" \
                        --app.benchmark.chaos.latency-proxy=beta_bank --app.benchmark.chaos.latency-ms="$ms" \
                        --app.benchmark.failure-rates=0.0 --app.benchmark.threads=8
                done
                ;;
            outage)
                # G7: Beta Bank cut off 2 s into the load, for 10 s.
                TRANSFERS_OVERRIDE=$OUTAGE_TRANSFERS benchmark outage "$variant" benchmark,chaos \
                    --app.benchmark.scenario=outage --app.benchmark.sample-interval-ms=50 \
                    --app.benchmark.chaos.outage-proxy=beta_bank --app.benchmark.chaos.outage-start-ms=2000 \
                    --app.benchmark.chaos.outage-duration-ms=10000 \
                    --app.benchmark.failure-rates=0.0 --app.benchmark.threads=8
                ;;
            crash)
                # H7 (partial): recovery after kill -9.
                for rep in $(seq 1 "$CRASH_REPS"); do
                    crash "$variant" "$rep"
                done
                ;;
        esac
    done
done

# --- Charts and class graphs ---------------------------------------------------------------------------------------

if ! $SKIP_PLOTS && [[ -f "$RESULTS_DIR/runs.csv" ]]; then
    log "Charts, summary and code metrics (G9)"
    .venv/bin/pip --version >/dev/null 2>&1 || python3 -m venv --clear .venv
    .venv/bin/pip install -q -r analysis/requirements.txt
    .venv/bin/python analysis/plot_m2.py --results "$RESULTS_DIR" || FAILED=1
    .venv/bin/python analysis/code_metrics.py --results "$RESULTS_DIR" || FAILED=1
fi
if command -v dot >/dev/null; then
    log "Class graphs G10"
    analysis/deps.sh plain orchestration choreography twophase || FAILED=1
fi

log "Results"
echo "Runs:          $RESULTS_DIR/runs.csv ($(($(wc -l < "$RESULTS_DIR/runs.csv") - 1)) runs)"
if [[ -f "$RESULTS_DIR/recovery.csv" ]]; then
    echo "Crash checks:  $RESULTS_DIR/recovery.csv"
fi
echo "Charts:        $RESULTS_DIR/plots/ (table view: $RESULTS_DIR/summary.md)"
echo "Class graphs:  analysis/graphs/"

if [[ "$FAILED" -ne 0 ]]; then
    echo "At least one run broke the acceptance gate or failed; check the logs above." >&2
    exit 1
fi
