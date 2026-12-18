#!/usr/bin/env bash
# bench/capped.sh [-t SECS] [-m MEM] NAME -- CMD...
#
# THE ONLY WAY TO RUN A BENCH BINARY OR A HOST BASELINE. Wraps the command in
# ~/.claude/hooks/mezze-job.sh, so it runs in a systemd scope with a hard memory cap,
# a hard timeout that kills every descendant, and the one-heavy-job-at-a-time lock.
#
# WHY THIS FILE EXISTS: on 2026-12-17/18 bench runs were started directly from the
# shell. The shared JVM options gave each one 80% of RAM, GraalPy's compiler threads
# took every core, one host row sat for 1h39m, and the user had to kill two processes
# by hand to get the machine back. Defaults here are deliberately small: 6 GB and 5
# minutes. A bench that needs more must say so on its own line, where it can be seen.
set -u
T=300; MEM=6G
while [ $# -gt 0 ]; do
  case "$1" in
    -t) T=$2; shift 2;; -m) MEM=$2; shift 2;;
    --) shift; break;; *) break;;
  esac
done
NAME=${1:?name}; shift; [ "${1:-}" = "--" ] && shift
# Refuse to pile onto a busy machine: a number taken there is void anyway.
LOAD=$(cut -d' ' -f1 /proc/loadavg | cut -d. -f1)
AVAIL=$(awk '/MemAvailable/{print int($2/1048576)}' /proc/meminfo)
if [ "$LOAD" -ge 12 ] || [ "$AVAIL" -lt 6 ]; then
  echo "capped.sh: not starting '$NAME' — load=$LOAD, MemAvailable=${AVAIL}G (need load<12 and >=6G)" >&2
  exit 75
fi
# A Mezze binary started with no MEZZE_JAVA_OPTS gets the launcher's unbounded defaults,
# so the bounded regime is the default here, not something each call must remember.
HERE="$(cd "$(dirname "$0")" && pwd)"
export MEZZE_JAVA_OPTS="${MEZZE_JAVA_OPTS:-$(bash "$HERE/java/run.sh" --opts)}"
exec ~/.claude/hooks/mezze-job.sh -t "$T" -m "$MEM" "bench-$NAME" -- "$@"
