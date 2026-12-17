#!/usr/bin/env bash
# Runs PolyglotBaseline — the HOST comparand for interop, i.e. what the same
# crossing costs when Java drives it instead of Mezze.
#
#   bash bench/java/run_polyglot.sh <kernel 1-7> <n>
#
# CLASSPATH: GraalJS is NOT in the gradle cache; `mez sync` fetches it per-case, so
# its jars are taken from bench/cases/polyglot_interop/.build/lib. truffle-runtime
# comes from the gradle cache and is REQUIRED — without the optimizing runtime
# Truffle falls back to an interpreter with no JIT, which would hand the baseline a
# loss it has not earned and make our layer look good by comparison.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
JSLIB="$HERE/../cases/polyglot_interop/.build/lib"
G="$HOME/.gradle/caches/modules-2/files-2.1"
CP="$HERE"
for j in "$JSLIB"/*.jar; do CP="$CP:$j"; done
# GraalPy for the python rows. The maven jars alone do not bring the language up
# (`python-language` without its resource wiring leaves Context.eval("python") throwing,
# which the kernel reports as sum=-1); the jar `mez build` assembles for the python case
# has the working set, and it is the SAME GraalPy the guest side measures.
PYLIB="$HERE/../cases/polyglot_python/.build/lib"
for j in "$PYLIB"/*.jar; do [ -f "$j" ] && CP="$CP:$j"; done
# GraalPy, for the python PROTOCOL rows (8, 9). mezze's python interop had no host
# comparand at all; these jars are what `mez sync` resolved for the mezze-python
# provider, so the host and the guest measure the SAME GraalPy build.
for m in org.graalvm.python/python-language org.graalvm.python/python-resources; do
  for j in $(find "$G/$m" -name '*.jar' 2>/dev/null | grep -vE 'sources|javadoc' | head -1); do CP="$CP:$j"; done
done
# truffle-runtime + truffle-compiler are not bundled with the app (they live in the
# app jar), so add them from the cache.
# org.graalvm.polyglot is NOT a platform module in GraalVM 25 — the polyglot API moved
# out of the JDK into its own maven artifact, so `Context` must come from the cache or
# javac cannot see it at all.
for m in org.graalvm.polyglot/polyglot org.graalvm.truffle/truffle-api org.graalvm.truffle/truffle-runtime org.graalvm.truffle/truffle-compiler org.graalvm.sdk/collections org.graalvm.sdk/word org.graalvm.sdk/nativeimage; do
  for j in $(find "$G/$m" -name '*.jar' 2>/dev/null | grep -vE 'sources|javadoc' | head -1); do CP="$CP:$j"; done
done
OPTS="$(bash "$HERE/run.sh" --opts) -Djava.lang.invoke.MethodHandle.CUSTOMIZE_THRESHOLD=-1 --enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow --add-modules=jdk.internal.vm.ci"
if [ "${1:-}" = "--cp" ]; then printf '%s\n' "$CP"; exit 0; fi
[ -f "$HERE/PolyglotBaseline.class" ] || (cd "$HERE" && "${JAVAC:-javac}" -cp "$CP" PolyglotBaseline.java)
exec "${JAVA:-java}" $OPTS -cp "$CP" PolyglotBaseline "$@"
