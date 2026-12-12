#!/usr/bin/env bash
# bench/scripts/ab.sh — the in-process kernel harness, and the A/B that makes a
# compile-time change believable.
#
# `scripts/run.sh` is the cross-language instrument: whole-process user-cpu,
# Mezze against C/Java/Node/Python. This is the other one — per-kernel, in
# process, picoseconds per iteration, with a control beside every number.
#
# ── THE CONTRACT A CASE MUST MEET ───────────────────────────────────────────
#
#   ./.build/<case> <kernel> <n>
#
# prints one line per timed repetition:
#
#   <name>  <number> ps/<unit>  sum=<checksum>
#
# where <unit> is iter, op or elem. All three are in use across bench/cases and
# this script reads any of them, because reading only `ps/iter` scored FAIL on
# eight of the twelve cases while their checksums came through fine -- which is
# the likeliest reason so many benched ops never got a number. The unit is
# REPORTED in the column head rather than normalised: `elem` is per element and
# the other two are per operation, so a table that called them all one thing
# would be the same mistake one layer up.
#
# and EVERY kernel in the case computes the SAME checksum, so a kernel that got
# fast by dropping work shows up as a different number instead of a better one.
# Kernel 1 is the control by convention.
#
# ── WHY IT IS SHAPED LIKE THIS ──────────────────────────────────────────────
# Each rule below is here because its absence produced a wrong number that
# looked publishable. They are not stylistic.
#
#  1. ONE KERNEL PER PROCESS. Fifteen kernels in one JVM is a compiler lottery:
#     the same binary gave one kernel 215, 7097 and 7474 ps on three runs.
#
#  2. MIN of several, never mean or median. The minimum is the run least
#     disturbed by the rest of the machine; a mean reports the disturbance.
#
#  3. ONE CLI, TWO BUILDS — never two CLIs, and never the INSTALLED one. A
#     compile-time pass is read by `mez build`, so its A/B is two BUILDS from
#     one compiler, selected by the pass's own kill switch. Measuring one build
#     while believing it is the other is how two wrong claims reached PERF-LOG;
#     both times the CLI had not been rebuilt after the source changed.
#
#     The third time, this script was already correct and was BYPASSED: a case
#     was built by typing `mez build` in its own directory, which takes
#     `~/.mezze/bin/mez` — three days old, without the passes being measured.
#     The same kernel read 3 378 ps built that way and 449 ps built here. So
#     `one` and `run` now REFUSE a build this script did not make, rather than
#     trusting a `.build` of unknown provenance; `ab.sh build1 <case>` makes
#     one in place.
#
#  4. THE CONTROL IS PART OF THE RESULT. If kernel 1 moves between the columns,
#     the machine was busy and nothing else in the table means anything. A
#     saturated box once drifted a control from 227 to 712 ps — three times the
#     effect being measured. This script prints the control's drift and says so.
#
#  5. GC COUNTS, because they do not care about CPU contention. "Young
#     collections equal to the control's" is the only allocation evidence that
#     survives a loaded machine, and it is how the record work was verified at
#     all.
#
#  6. A TIER CONTROL IS THE CASE'S JOB. A kernel that leaves the fused
#     tail-loop tier must be compared against another kernel that also left it,
#     or the tier gap is charged to whatever the kernel was testing. That
#     mistake turned a ~0.38 ns effect operation into a published "5x".
#
#  7. PROVE THE TWO ARMS DIFFER BY MEASURING A ROW THAT MUST MOVE. `build`'s
#     ENV reaches `mez build` of the CASE, and that is NOT where a STDLIB
#     function's body is lowered — so for a change to how a stdlib `pub let`
#     emits, the "off" copy comes out IDENTICAL to "on" and the table looks
#     like a null result instead of a broken experiment. Measured: a change
#     worth 16.7x on `buffer::size` read 416 "off" against 421 "on" through
#     this mode, and 417 against 418 when the switch was set for the Gradle
#     build that writes the stdlib snapshot instead. The emitter gate itself
#     was fine the whole time — an in-process route assertion failed correctly
#     with it off.
#
#     AND DO NOT VERIFY THE ARMS BY COUNTING CLASS REFERENCES IN THE JAR. The
#     operation's class ships in the bundled interpreter whether the guest
#     bytecode uses it or not, so `InlineContainerIsEmpty` appeared 39 times in
#     both arms of the broken A/B. That check works for an arm built WITHOUT
#     the operation (which is how seq/list/bytes was verified) and says nothing
#     about an arm where only the emitter's choice changed.
#
#     What does work for a stdlib-body change: build a binary BEFORE the change
#     and one after, keep both, and interleave them — plus an in-process route
#     assertion for the mechanism, since the two together pin cause and size
#     where neither does alone.
#
#  8. PROVE THE MECHANISM EXISTS BEFORE BUILDING THE FIX — AND DO NOT LET THE
#     ISOLATION DESTROY IT. Two failures in one day, from one item.
#
#     Measured: `LongTrieMapStorage.walk` boxes a key per entry that a value sum
#     discards. Built the key-free walk; this script said 1.02x, young
#     collections 8 -> 7, and I wrote it up as refuted. A probe run ALONE agreed:
#     0.0 bytes/elem on both routes. Both were artefacts.
#
#     The same probe inside the full `:datastructures:test` reported 24.0
#     bytes/elem -- one `java.lang.Long` per entry. It is CALL-SITE POLYMORPHISM:
#     with one lambda at the walk's `consumer.accept` C2 inlines and
#     scalar-replaces the box; with many it cannot. Proven inside one process by
#     polluting the site with eight distinct lambda classes and timing across the
#     boundary:
#
#       call site fresh      forEach 3 587 ps/elem   0.0 bytes/elem
#                      sumLongValues 3 099            0.0
#                      flat Object[]   883            0.0
#       after pollution      forEach 7 744 ps/elem  24.0 bytes/elem
#                      sumLongValues 2 948            0.0
#                      flat Object[]   975            0.0
#
#     Both controls hold across the boundary, which is rule 4 applied to a
#     boundary instead of two columns. So the change is 1.16x monomorphic and
#     2.74x megamorphic.
#
#     AND RULE 1 IS WHY THIS SCRIPT COULD NOT SEE IT. One kernel per process is
#     here so kernels cannot perturb each other; it also means a bench binary
#     reaches ONE of the ten operations sharing `MapStorage.forEach`, so the
#     harness makes a megamorphic call site monomorphic and hides a real
#     allocation. THIS SCRIPT IS NOT EVIDENCE ABOUT A SHARED JAVA CALL SITE.
#     When the thing under test is a walk several operations share, pollute the
#     site in a JVM probe and report both regimes.
#
#     Rule 5 says GC counts are the allocation evidence that survives a loaded
#     machine. The sharper form: a counter (`getCurrentThreadAllocatedBytes`) in
#     a JVM holding only the data structure, since a GC count is a quotient of
#     allocation and heap size and 8 -> 7 measures neither. See
#     `SumValuesWalkProbe` and PERF-LOG item 5.
#
#  9. THIS SCRIPT MEASURES THE JVM, AND THE PROJECT'S RULE SAYS MEASURE NATIVE.
#     `build_one` runs `mez build`, which produces a JAR and a launcher that
#     starts a JVM — every number this harness has ever printed is JVM-JIT, not
#     SVM. The standing rule is the opposite: "always benchmark with the native
#     binary, not JVM JIT or interpreter mode — native (SVM JIT) is the
#     production target and JVM mode has different JIT characteristics".
#
#     IT IS NOT A SMALL DIFFERENCE. `bench/cases/recsplit`, the same kernels,
#     converged on both targets:
#
#                                    JVM      SVM    net of control
#       arity control .............. 417      513          —
#       carried, EXPLICIT record ... 422    1 987     5 / 1 470
#       carried, SPREAD ........... 3 081    8 082   2 664 / 7 569
#
#     A loop-carried record is FREE on the JVM and costs ~1 470 ps on SVM,
#     because C2 scalarises it and SVM's escape analysis does not. A conclusion
#     drawn from the JVM column ("carrying a record costs nothing") is false on
#     the target that ships, and one was published from this harness before
#     anybody checked — see PERF-LOG item 5d.
#
#     `mez build --native` costs ~1m20s for a bench case and writes
#     `.build/<case>-native` beside the JVM launcher, so this is cheap to do
#     properly. Until this script grows a native mode, a row measured here is a
#     JVM row and the ledger should say so.
#
# ── USAGE ───────────────────────────────────────────────────────────────────
#
#   ab.sh build  <case> <ENV=value>    two builds from one CLI; ENV disables
#                                      the pass under test in the "off" copy
#   ab.sh build1 <case>                one build, in the case dir, stamped
#   ab.sh run    <case> <kernel>...    measure, one process per kernel
#   ab.sh one    <case> <kernel>...    no A/B — just the current build
#
#   N=20000000 REPS=5 ab.sh run recordcost 1 2 4
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WORK="${AB_WORK:-/tmp/mezze-ab}"
N="${N:-20000000}"
REPS="${REPS:-5}"
# Per-INVOCATION wall cap. Without one, a kernel that does not converge at the
# chosen N takes the whole job down with it: an 11-kernel run once spent 1500s
# and reported three numbers.
RUNT="${RUNT:-120}"

# The DEV CLI from this worktree, never whatever is installed — an installed
# `mez` is stale the moment the compiler changes, and `MEZZE_HOME=` forces the
# dev runtime for the same reason.
MEZ="${MEZ:-$ROOT/cli/build/install/mez/bin/mez}"
if [ ! -x "$MEZ" ]; then
  echo "no dev CLI at $MEZ — run: ./gradlew :cli:installDist :cli:installRuntime" >&2
  exit 1
fi

mode="${1:-}"; case_name="${2:-}"
[ -z "$mode" ] || [ -z "$case_name" ] && { sed -n '2,60p' "$0"; exit 2; }
shift 2
CASE_DIR="$ROOT/bench/cases/$case_name"
[ -d "$CASE_DIR" ] || { echo "no such case: $case_name" >&2; exit 1; }

# The binary `mez build` produces is named from Mezze.toml's [[app]], which is
# not always the directory name.
binary_in() {
  local d="$1" b
  # `sed -n 1p` and not `head -1`: head EXITS after the first line, so under
  # `pipefail` the writer takes SIGPIPE and the pipeline reports 141 (see
  # scripts/lint-shell.sh, whose self-test measures exactly that). sed without
  # `q` drains stdin, so the status stays 0.
  #
  # AB_NATIVE=1 selects `<case>-native`, the AOT binary, over the JVM launcher.
  # AND THE JVM BRANCH HAS TO EXCLUDE IT TOO, along with the `native-stubs`
  # DIRECTORY `--native` leaves behind: both sort before the launcher, so a
  # plain "first entry that is not a jar" picked a directory as the binary the
  # moment a case had ever been built natively.
  if [ "${AB_NATIVE:-0}" = 1 ]; then
    b="$(ls "$d/.build" 2>/dev/null | grep -E -- '-native$' | sed -n '1p')"
  else
    b="$(ls "$d/.build" 2>/dev/null | grep -vE '\.(jar|jsa|bat)$|-native$|^native-stubs$' | sed -n '1p')"
  fi
  [ -n "$b" ] && [ -f "$d/.build/$b" ] && echo "$d/.build/$b"
}

# Which compiler this is. The CLI's own jars are version-named, so the ast jar's
# basename identifies the build that produced them without stamping anything.
cli_id() {
  basename "$(ls "$(dirname "$MEZ")/../lib/"ast-*.jar 2>/dev/null | sed -n '1p')" 2>/dev/null \
    || echo unknown
}

build_one() { # dir  [ENV=value ...]
  local d="$1"; shift
  rm -rf "$d/.build" "$d/.mez"
  # AB_NATIVE=1 also produces the AOT binary (~1m20s a case). Rule 9: the
  # project's standing rule is to measure SVM, not the JVM.
  local nat=""; [ "${AB_NATIVE:-0}" = 1 ] && nat="--native"
  # `env -u MEZZE_HOME` (upstream) rather than `MEZZE_HOME=`: the first UNSETS
  # it, the second sets it to empty, and a launcher that tests for presence
  # behaves differently. Kept with the native flag — both sides were right
  # about different things.
  # shellcheck disable=SC2086 -- $nat is one optional flag, deliberately unquoted
  ( cd "$d" && env -u MEZZE_HOME "$@" "$MEZ" build $nat >/dev/null 2>&1 ) || return 1
  # The stamp is the whole point of rule 3: a `.build` without one was made by
  # some other compiler and its numbers are about that compiler, not this tree.
  printf '%s\n' "$(cli_id)" > "$d/.build/.ab-cli"
}

# Refuse a build this script did not make, or one made by a different compiler.
require_stamp() { # dir
  local d="$1" stamp want
  want="$(cli_id)"
  stamp="$(cat "$d/.build/.ab-cli" 2>/dev/null || true)"
  if [ -z "$stamp" ]; then
    cat >&2 <<EOF
$case_name has no ab.sh stamp — its .build was made by some other compiler,
most likely the installed \`mez\` on PATH, which is stale the moment this tree
changes. Rule 3. Build it here first:

    bench/scripts/ab.sh build1 $case_name

EOF
    exit 1
  fi
  if [ "$stamp" != "$want" ]; then
    echo "$case_name was built by $stamp but this CLI is $want — rebuild: ab.sh build1 $case_name" >&2
    exit 1
  fi
}

if [ "$mode" = "build1" ]; then
  build_one "$CASE_DIR" || { echo "build FAILED" >&2; exit 1; }
  echo "built $case_name with $(cli_id)"
  exit 0
fi

if [ "$mode" = "build" ]; then
  kill_switch="${1:-}"
  [ -z "$kill_switch" ] && { echo "build needs the pass's kill switch, e.g. MEZZE_SIZE_SINK=0" >&2; exit 2; }
  rm -rf "$WORK/$case_name"; mkdir -p "$WORK/$case_name"
  for v in off on; do cp -r "$CASE_DIR" "$WORK/$case_name/$v"; done
  build_one "$WORK/$case_name/off" "$kill_switch" || { echo "build off FAILED" >&2; exit 1; }
  build_one "$WORK/$case_name/on"                  || { echo "build on FAILED" >&2; exit 1; }
  echo "built $case_name: off($kill_switch) / on"
  exit 0
fi

# min ps/iter over REPS runs, each in its OWN process
best() { # binary kernel
  local bin="$1" k="$2" b=99999999999 ps
  for _ in $(seq "$REPS"); do
    ps=$(timeout "$RUNT" "$bin" "$k" "$N" 2>/dev/null |
         grep -oE '[0-9]+ ps/(iter|elem|op)' | grep -oE '^[0-9]+' | sort -n | sed -n '1p')
    [ -n "$ps" ] && [ "$ps" -lt "$b" ] && b="$ps"
  done
  [ "$b" = 99999999999 ] && echo FAIL || echo "$b"
}
# GC counts come from `-Xlog:gc`, which a native binary does not take — and
# rule 5 leans on them, so this says `n/a` rather than silently printing 0 and
# letting a reader take it for "nothing allocated".
gcs() {
  if [ "${AB_NATIVE:-0}" = 1 ]; then echo "n/a"; return 0; fi
  MEZZE_JAVA_OPTS="-Xlog:gc" timeout "$RUNT" "$1" "$2" "$N" 2>&1 | grep -cE "Pause Young"
}
sum() { timeout "$RUNT" "$1" "$2" "$N" 2>/dev/null | grep -oE 'sum=-?[0-9]+' | sed -n '1p'; }
# Which unit this case prints, so the column head states it instead of assuming.
unit() { timeout "$RUNT" "$1" "$2" 1000 2>/dev/null | grep -oE 'ps/(iter|elem|op)' | sed -n '1p'; }
label() { "$1" "$2" 1000 2>/dev/null | sed -n '1p' | sed -E 's/  +[0-9]+ ps.*//' | cut -c1-22; }

if [ "$mode" = "one" ]; then
  bin="$(binary_in "$CASE_DIR")"
  [ -z "$bin" ] && { echo "$case_name is not built — run: ab.sh build1 $case_name" >&2; exit 1; }
  require_stamp "$CASE_DIR"
  u="$(unit "$bin" "$1")"; u="${u:-ps/?}"
  echo "# $case_name  N=$N  REPS=$REPS  (single build, target=$([ "${AB_NATIVE:-0}" = 1 ] && echo SVM-native || echo JVM))"
  printf '%-24s %10s %8s   %s\n' kernel "$u" young_gc checksum
  for k in "$@"; do
    printf '%-24s %10s %8s   %s\n' "$(label "$bin" "$k")" "$(best "$bin" "$k")" "$(gcs "$bin" "$k")" "$(sum "$bin" "$k")"
  done
  exit 0
fi

off="$(binary_in "$WORK/$case_name/off")"; on="$(binary_in "$WORK/$case_name/on")"
[ -z "$off" ] || [ -z "$on" ] && { echo "run ab.sh build $case_name <KILL=0> first" >&2; exit 1; }

u="$(unit "$on" "$1")"; u="${u:-ps/?}"
echo "# $case_name  N=$N  REPS=$REPS  min of REPS, one process per kernel ($u, target=$([ "${AB_NATIVE:-0}" = 1 ] && echo SVM-native || echo JVM))"
printf '%-22s %10s %10s %8s   %6s %6s   %s\n' kernel off on change gc_off gc_on checksum
ctrl_off=""; ctrl_on=""
for k in "$@"; do
  o="$(best "$off" "$k")"; n="$(best "$on" "$k")"
  [ -z "$ctrl_off" ] && { ctrl_off="$o"; ctrl_on="$n"; }
  so="$(sum "$off" "$k")"; sn="$(sum "$on" "$k")"
  ck=$([ "$so" = "$sn" ] && echo "$so" || echo "MISMATCH $so vs $sn")
  ch=$(awk -v a="$o" -v b="$n" 'BEGIN{ if (b+0>0 && a+0>0) printf "%.2fx", a/b; else print "-" }')
  printf '%-22s %10s %10s %8s   %6s %6s   %s\n' \
    "k$k $(label "$on" "$k")" "$o" "$n" "$ch" "$(gcs "$off" "$k")" "$(gcs "$on" "$k")" "$ck"
done

# Rule 4: the control decides whether any of the above is readable.
awk -v a="$ctrl_off" -v b="$ctrl_on" 'BEGIN{
  if (a+0<=0 || b+0<=0) exit
  d = (a>b ? a/b : b/a)
  if (d > 1.15) printf "\n!! CONTROL MOVED %.2fx (%s vs %s) — the machine was busy; treat every\n   number above as unreadable and measure again when it is quiet.\n", d, a, b
  else printf "\ncontrol steady (%s vs %s) — the columns are comparable.\n", a, b
}'
