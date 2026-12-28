#!/usr/bin/env bash
# cablebox gate — A2280 (ServerForest) fallback runner.
#
# The real gate (R1) is a cablebox review image in the hub's Docker gate
# system: etc/agent-server-gates.json names an image per project and
# Gates::runLocal runs the project command inside a per-ticket container
# on a Docker host. Until that image exists and is published, this script
# is the same gate run directly on Wellingtonia (Wally's sandbox), so the
# gradle checks exist and are exercised either way.
#
# What it runs, from a clean state:
#   ./gradlew clean
#   ./gradlew :app:testDebugUnitTest :inlineplayer:testDebugUnitTest
#             :app:assembleRelease   :inlineplayer:assembleRelease
# and, when a sibling generator checkout (../cablebox) is present, its
# Perl test suite:  prove tools/t/build-lineup.t
#
# Exit status is 0 only if every step passes. On failure the failing
# gradle tasks and failing unit tests are named in the summary.
# Nothing here deploys to a device; this is a build-machine check only.
# The on-box soak on the test box (192.168.2.16) remains the decisive
# verification for tune behaviour, per the cablebox ticket rules.

set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

export ANDROID_HOME="${ANDROID_HOME:-/opt/android-sdk}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"

LOG="$(mktemp -t cablebox-gate.XXXXXX.log)"
echo "cablebox gate — $ROOT"
echo "ANDROID_HOME=$ANDROID_HOME  log=$LOG"
echo

fail_tasks=()
fail_tests=()
overall=0
t0=$SECONDS

step() { echo; echo "=== $* ==="; }

# --- Channelbox: clean + unit tests + release assemblies -------------------
step "gradlew clean"
./gradlew --console=plain clean >>"$LOG" 2>&1
rc=$?
if [ $rc -ne 0 ]; then
  echo "clean FAILED (exit $rc)"
  overall=1
else
  echo "clean ok ($((SECONDS - t0))s elapsed)"
fi

t1=$SECONDS
step "gradlew unit tests + assembleRelease"
# --no-build-cache: a gate run must execute, not restore. Gradle's build
# cache would otherwise let testDebugUnitTest come back FROM-CACHE on
# unchanged inputs, and the gate would be reporting a remembered result.
./gradlew --console=plain --no-build-cache \
  :app:testDebugUnitTest :inlineplayer:testDebugUnitTest \
  :app:assembleRelease :inlineplayer:assembleRelease >>"$LOG" 2>&1
rc=$?
echo "gradle exit $rc ($((SECONDS - t1))s)"

if [ $rc -ne 0 ]; then
  overall=1
  while IFS= read -r line; do fail_tasks+=("$line"); done < <(
    grep -E '^> Task .* FAILED' "$LOG" | sed 's/^> Task //; s/ FAILED$//' | sort -u)
  [ ${#fail_tasks[@]} -eq 0 ] && fail_tasks+=("(gradle failed before task summary; see log)")
fi

# Unit-test tallies from the JUnit XML reports (present win or lose).
for d in app/build/test-results/testDebugUnitTest inlineplayer/build/test-results/testDebugUnitTest; do
  [ -d "$d" ] || continue
  while IFS= read -r line; do fail_tests+=("$line"); done < <(
    grep -l -E '<(failure|error)' "$d"/*.xml 2>/dev/null | while read -r f; do
      grep -o 'testcase name="[^"]*" classname="[^"]*"' "$f" | head -1
    done)
  counts=$(python3 - "$d" <<'PY'
import glob, sys, xml.etree.ElementTree as ET
t = f = e = s = 0
for p in glob.glob(sys.argv[1] + '/*.xml'):
    r = ET.parse(p).getroot()
    t += int(r.get('tests', 0)); f += int(r.get('failures', 0))
    e += int(r.get('errors', 0)); s += int(r.get('skipped', 0))
print(f"{t} tests, {f} failures, {e} errors, {s} skipped")
PY
)
  echo "$d: $counts"
done

for apk in app/build/outputs/apk/release/app-release.apk \
           inlineplayer/build/outputs/apk/release/inlineplayer-release.apk; do
  if [ -f "$apk" ]; then
    echo "built: $apk ($(stat -c%s "$apk") bytes)"
  else
    echo "MISSING APK: $apk"
    [ $rc -eq 0 ] && overall=1
  fi
done

# --- Generator (cablebox repo) Perl tests, when a sibling checkout exists --
GEN="${CABLEBOX_GENERATOR:-$ROOT/../cablebox}"
if [ -f "$GEN/tools/t/build-lineup.t" ]; then
  t2=$SECONDS
  step "generator: prove tools/t/build-lineup.t ($GEN)"
  if (cd "$GEN" && prove tools/t/build-lineup.t) >>"$LOG" 2>&1; then
    echo "generator tests ok ($((SECONDS - t2))s)"
  else
    echo "generator tests FAILED (see log)"
    fail_tasks+=("generator: prove tools/t/build-lineup.t")
    overall=1
  fi
else
  echo
  echo "generator checkout not found at $GEN — skipped (set CABLEBOX_GENERATOR)"
fi

# --- Verdict -----------------------------------------------------------------
echo
echo "=================================================="
if [ $overall -eq 0 ]; then
  echo "GATE: PASS  (total $((SECONDS - t0))s)"
else
  echo "GATE: FAIL  (total $((SECONDS - t0))s)"
  echo "failing tasks:"
  for t in "${fail_tasks[@]}"; do echo "  - $t"; done
  if [ ${#fail_tests[@]} -gt 0 ]; then
    echo "failing test reports (first testcase per file):"
    for t in "${fail_tests[@]}"; do echo "  - $t"; done
  fi
  echo "full log: $LOG"
fi
exit $overall
