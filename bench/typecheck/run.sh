#!/usr/bin/env bash
# run.sh [LAUNCHER] — type-checker benchmark: a 101-module, ~32k-line project, median wall time of 3 runs per case,
# and a per-phase breakdown (self times, see phases.py) for the cold 1-thread run and the edit run.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
mez=${1:-$here/../../cli/build/install/mez/bin/mez}
dir=$(mktemp -d); trap 'rm -rf "${dir:?}"' EXIT
python3 "$here/gen.py" "$dir/d100" 100 96 10
cd "$dir/d100"
echo "lines: $(cat src/*.mz | wc -l)"

now() { date +%s%N; }
# wall <ms> of `mez check`, with the environment given as arguments
wall() { local s; s=$(now); env "$@" "$mez" check >/dev/null; echo $(( ($(now) - s) / 1000000 )); }
median() { printf '%s\n' "$@" | sort -n | sed -n 2p; }
cold() { rm -rf .mez; wall "$@"; }

c1=(); for i in 1 2 3; do c1+=("$(cold MEZZE_CHECK_THREADS=1)"); done
cn=(); for i in 1 2 3; do cn+=("$(cold X=1)"); done
cold X=1 >/dev/null
un=(); for i in 1 2 3; do un+=("$(wall X=1)"); done

edit() { # change a literal in a bottom-layer function body; its type stays Int
  local before after; before=$(md5sum src/m3.mz)
  sed -i "s/^pub let f3_3 = .*/pub let f3_3 = { a, b } -> if a > b then a + $1 else b - 3/" src/m3.mz
  after=$(md5sum src/m3.mz)
  [ "$before" != "$after" ] || { echo "edit did not change src/m3.mz" >&2; exit 1; }
}
ed=(); for i in 11 12 13; do edit "$i"; ed+=("$(wall X=1)"); done

echo
echo "case                      median ms   runs"
printf '%-24s %10s   %s\n' "cold, 1 thread" "$(median "${c1[@]}")" "${c1[*]}"
printf '%-24s %10s   %s\n' "cold, default threads" "$(median "${cn[@]}")" "${cn[*]}"
printf '%-24s %10s   %s\n' "unchanged re-run" "$(median "${un[@]}")" "${un[*]}"
printf '%-24s %10s   %s\n' "one body edited" "$(median "${ed[@]}")" "${ed[*]}"

rm -rf .mez; MEZZE_TIMING=1 MEZZE_CHECK_THREADS=1 "$mez" check >/dev/null 2>"$dir/cold.err"
echo; echo "== cold, 1 thread: self time by phase (one extra run with MEZZE_TIMING=1)"
python3 "$here/phases.py" "$dir/cold.err" 15
edit 14; MEZZE_TIMING=1 "$mez" check >/dev/null 2>"$dir/edit.err"
echo; echo "== one body edited: self time by phase"
python3 "$here/phases.py" "$dir/edit.err" 15
