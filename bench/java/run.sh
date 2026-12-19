#!/usr/bin/env bash
# Runs the Java baseline under a DECLARED regime, so a ratio compares the
# languages rather than their collectors. Several kernels allocate per iteration,
# and SerialGC with NewRatio=1 changes what that costs — measuring Mezze under one
# collector against Java under another is measuring the GC choice and calling it a
# language difference.
#
#   bash bench/java/run.sh <kernel 1-16> <n> [recDepth]
#
# THESE OPTIONS ARE THIS SCRIPT'S OWN CHOICE AND NO LONGER MIRROR THE LAUNCHER.
# Until 2026-12-12 a built app pinned -Xmx4g -XX:+UseSerialGC -XX:NewRatio=1 + CDS
# and this list copied it. a4de907ce removed all of it BY DESIGN — a launcher
# carries no tuning, heap/GC/CDS belong to the app's Mezze.toml `jvm` — so a built
# case now runs G1 on a default heap unless its `jvm` says otherwise. For three
# days this script went on claiming it "matches DEFAULT_OPTS in a built case's
# launcher" while every Mezze row was G1 and every Java row was Serial: the exact
# mistake the paragraph above exists to prevent.
#
# SO THE MEZZE SIDE MUST BE GIVEN THESE EXPLICITLY. Since 2026-12-12
# MEZZE_JAVA_OPTS APPENDS instead of replacing, so it is now safe to do that
# without losing the vector module, the CDS archive or the Bug-78 MethodHandle
# flag that setting it used to cost:
#
#   MEZZE_JAVA_OPTS="$(bash bench/java/run.sh --opts)" ./.build/<case> …
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
JAVA="${JAVA:-$(command -v java)}"
# The regime, in one place so both sides can be given the same string. Truffle's
# own entries (MethodHandle customisation, incubator modules) are deliberately
# absent: they exist for the interpreter, would not affect plain Java, and the
# launcher adds them to the Mezze side anyway. -Xss64m is here because the
# recursion kernels (14-16) run past the ~450-frame depth at which the Mezze peer
# overflows a default stack; it changes nothing for the shallow kernels.
# BOUNDED ON PURPOSE (2026-12-18). This was -XX:MaxRAMPercentage=80 with no limit on
# processors: every bench JVM could take 80% of the machine's RAM and, with a guest
# language loaded, every core for its compiler threads. Two such runs took the box away
# from the user. A fixed 4 GB heap and four processors is the regime now, for BOTH sides
# of every comparison (the Mezze side gets these through `--opts`). Numbers recorded
# before this date were taken in the old regime; re-measure rather than compare across.
OPTS="-Xmx4g -XX:ActiveProcessorCount=4 -XX:+UseSerialGC -XX:NewRatio=1 -Xss64m"
# `--opts` prints the regime and exits, for the MEZZE_JAVA_OPTS line above.
if [ "${1:-}" = "--opts" ]; then printf '%s\n' "$OPTS"; exit 0; fi
[ "$HERE/Baseline.class" -nt "$HERE/Baseline.java" ] || (cd "$HERE" && "${JAVAC:-javac}" Baseline.java)
exec "$JAVA" $OPTS -cp "$HERE" Baseline "$@"
