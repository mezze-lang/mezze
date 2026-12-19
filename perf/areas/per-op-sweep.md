# The per-operation sweep

`perf/README.md` says how many stdlib operations have a number. On 2026-12-19 that was
167 of 1 474 — and nearly every cliff found by hand that week came from a shape nobody
had benched. So operations are now benched mechanically.

`scripts/gen-opbench.py <module>` reads every `pub let` signature of a collection
module, synthesises an argument for each field from its TYPE, consumes the result by
its type so the work cannot be removed, and emits `bench/cases/<module>ops` — one kernel
per operation plus kernel 0, the walk floor (a real fold). What it cannot synthesise is
listed in the case's `SKIPPED.txt`, never dropped silently.

Rows are ps per ELEMENT of an n-element Int input. Two rules learned the hard way:

- **A kernel with few repetitions is not warm.** At `20000 100` the walk floor read
  4 972 ps/elem; at `200 10000` it reads 148. Repetitions are sized per kernel so a
  timed pass runs about a second; a large-size row is recorded only where it ran >= 0.2 s.
- **An O(1) operation's row is its cost per CALL divided by n.** Read `size` at 7 904
  ps/elem over 200 elements as 1.6 µs a call.

## seq (2026-12-19): 122 of 124 operations

Walk floor 148 ps/elem at 200 elements, 244 at 20 000. `map` 128, `sum` 741, `filter`
812, `fold` 237.

| at 20 000 elements | ps/elem | x floor |
|---|---|---|
| `to_sorted_map` | 280 780 | 1 151x |
| `to_map` | 103 113 | 423x |
| `to_set` | 81 967 | 336x |
| `group_by` | 61 876 | 254x |
| `group_consecutive_by` | 40 992 | 168x |
| `dedup_by` | 31 621 | 130x |
| `group_consecutive` | 27 456 | 113x |
| `flat_map` | 26 080 | 107x |
| `sort_by_key` | 22 808 | 93x |
| `dedup` | 22 144 | 91x |
| `zip_with` | 21 372 | 88x |
| `to_sorted_set` | 19 312 | 79x |
| `replace_all` | 19 153 | 78x |
| `equals` / `starts_with` / `ends_with` | ~16 300 | 67x |
| `is_sorted_by` | 15 786 | 65x |
| `unzip` | 15 346 | 63x |
| `compare` | 15 241 | 62x |

**Classes, not yet fixed:**

1. **Element comparison through a generic callback.** `equals`, `compare`,
   `starts_with`, `ends_with`, `dedup`, `contains`, `replace`, `split`, `is_sorted`,
   `binary_search`, `max` / `min`, `sort_by` hand `{ a, b } -> a == b` (or `<`) to a
   `*_with_eq` / `*_with_cmp` native, which calls it per element: 8-28 ns where a
   primitive compare is under one. A fast path CANNOT be keyed on "the storage is long":
   newtypes are erased at runtime and may carry their own `Eq` / `Ord`. It has to be
   keyed on which implementation the callback is.
2. **Conversions that hash every element:** `to_map`, `to_set`, `to_sorted_map`,
   `group_by`, `distinct`, `unique` — and these grow ~2x from 200 to 20 000 elements.
3. **A callback stage with no sink** (`flat_map`, `zip_with`, `fill_with`, `scan`,
   `zip_with_index`): a bare stage call is not a chain, so the native calls the callback
   per element.
4. **Oddities to verify by hand before believing:** `size` at 1.6 µs a call (an O(1)
   operation); `any` and `find` at 3-4 µs a call where `all`, `none` and `find_index`
   with the same predicate are 15-19 ns; `reduce` at 16.8 ns/elem against `fold`'s 0.24.

**Generator artefacts, to fix:** `permutations` did not finish even at 200 elements and
`combinations` / `cartesian_product` / `subsequences` are combinatorial — they need a
tiny input, not n. Early-exit operations (`all`, `none`, `any`, `find`) are measured with
a predicate that decides at the first element; they need a full-scan variant too.
`equal_range` (a record of two Ints) and `join` (`[Str]`) have no kernel.
