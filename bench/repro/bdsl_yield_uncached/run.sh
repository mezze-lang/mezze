#!/usr/bin/env bash
# Standalone Truffle 25.0.3 reproducer: boxing elimination x yield x the uncached interpreter.
#
# A 30-line bytecode-DSL loop (long locals, a yield per iteration), Mezze's @GenerateBytecode flags.
# Measured 2026-12-20, GraalVM CE 25.0.2 JDK, 2M yields, warm:
#   no boxing elimination                          ~12 ns/yield
#   boxing elimination, uncached interpreter on    ~228 ns/yield  (deopt cycle, "Deopt taken too many times")
#   boxing elimination, uncached interpreter off   ~9 ns/yield
#   boxing elimination, uncached on, threshold 0 on the yielding root (-Dthr0=1)   ~9 ns/yield
#
# Cause (generated transitionToCached): when a root moves uncached -> cached it re-tags the locals of
# the frame that is EXECUTING, not the frames of continuations SUSPENDED in it. A resumed suspended
# frame then quickens its first loads against ILLEGAL tags -> LOAD_LOCAL$GENERIC, while its stores
# quicken to STORE_LOCAL$LONG; every compiled generic load of a long slot transfers to the
# interpreter (FrameWithoutBoxing.unsafeVerifyIndexedGetUnexpected) until Graal gives up.
#
# usage: bench/repro/bdsl_yield_uncached/run.sh [be|nobe] [-Dthr0=1]
set -eu
HERE="$(cd "$(dirname "$0")" && pwd)"; OUT="$HERE/build"
G=~/.gradle/caches/modules-2/files-2.1
J(){ find $G/org.graalvm.* -name "$1-25.0.3.jar" | head -1; }
CP=$(J truffle-api):$(J polyglot):$(J collections):$(J nativeimage):$(J word):$(J graal-sdk)
RCP=$CP:$(J truffle-runtime):$(J truffle-compiler):$(J jniutils):$OUT
mkdir -p "$OUT"
javac -nowarn -d "$OUT" -cp "$CP" -processorpath "$(J truffle-dsl-processor):$(J truffle-api)" "$HERE"/src/repro/*.java
javac -d "$OUT" -cp "$RCP" "$HERE"/bsrc/Bench.java
MODE=${1:-be}; shift || true
MEZZE_JAVA_OPTS=x exec bash "$HERE/../../capped.sh" -t 120 -m 3G bdsl-yield-$MODE -- java -Xmx1g "$@" -cp "$RCP" Bench "$MODE" 2000000 8
