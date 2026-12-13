#!/usr/bin/env bash
# Runs the Java baseline with the SAME JVM options the Mezze launcher uses, so a
# ratio compares the languages rather than their collectors. Three of the four
# kernels allocate per iteration, and SerialGC with NewRatio=1 changes what that
# costs — measuring Mezze under SerialGC against Java under G1 would be measuring
# the GC choice and calling it a language difference.
#
#   bash bench/java/run.sh <kernel 1-4> <n>
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
JAVA="${JAVA:-$(command -v java)}"
# Matches DEFAULT_OPTS in a built case's launcher. The Truffle-specific entries
# there (MethodHandle customisation, incubator modules) are omitted: they exist
# for the interpreter and would not affect plain Java, and including options a
# plain Java program cannot use would be cargo-culting the list.
OPTS="-XX:MaxRAMPercentage=80 -XX:+UseSerialGC -XX:NewRatio=1"
[ -f "$HERE/Baseline.class" ] || (cd "$HERE" && "${JAVAC:-javac}" Baseline.java)
exec "$JAVA" $OPTS -cp "$HERE" Baseline "$@"
