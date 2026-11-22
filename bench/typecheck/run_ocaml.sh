#!/usr/bin/env bash
# run_ocaml.sh — the OCaml yardstick: same shape as run.sh's project. Needs `ocamlc` (e.g. `nix shell nixpkgs#ocaml -c ./run_ocaml.sh`).
# Prints, as the median of 5 runs: the sum of the `typing` times `ocamlc -c -dtimings` reports per file (in dependency order,
# 1 ms resolution per file), and the wall time of one `ocamlc -c` over all files.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
dir=$(mktemp -d); trap 'rm -rf "${dir:?}"' EXIT
python3 "$here/gen_ocaml.py" "$dir" 100 96 10
cd "$dir"
files=$(for i in $(seq 0 99); do echo m$i.ml; done; echo app.ml)
lines=$(cat $files | wc -l)
echo "ocaml $(ocamlc -version); $(echo $files | wc -w) files, $lines lines"
median() { printf '%s\n' "$@" | sort -n | sed -n 3p; }
ty=(); wl=()
for r in 1 2 3 4 5; do
  rm -f *.cm* *.o
  t=0
  for f in $files; do
    ms=$(ocamlc -w -a -c -dtimings "$f" 2>&1 | awk '/ typing$/ { sub("s", "", $1); printf "%d", $1 * 1000 + 0.5 }')
    t=$((t + ms))
  done
  ty+=("$t")
  rm -f *.cm* *.o
  s=$(date +%s%N); ocamlc -w -a -c $files; wl+=($(( ($(date +%s%N) - s) / 1000000 )))
done
tm=$(median "${ty[@]}"); wm=$(median "${wl[@]}")
echo "typing only (sum of -dtimings typing):  median ${tm} ms  runs ${ty[*]}  => $((lines * 1000 / tm)) lines/s"
echo "whole ocamlc -c (one invocation, wall): median ${wm} ms  runs ${wl[*]}  => $((lines * 1000 / wm)) lines/s"
