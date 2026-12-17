#!/usr/bin/env bash
# Link the patched providers into each polyglot case's .deps (gitignored, so this
# has to be re-run on a fresh clone). See README.md for why the patch exists.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
for case_dir in polyglot_interop polyglot_array_read polyglot_seq_crossing; do
    d="$HERE/../cases/$case_dir/.deps/mezze"
    mkdir -p "$d"
    rm -rf "$d/mezze_js-0.5.1"
    cp -r "$HERE/mezze-js" "$d/mezze_js-0.5.1"
    chmod -R u+w "$d/mezze_js-0.5.1"
    echo "linked patched mezze-js into $case_dir"
done
