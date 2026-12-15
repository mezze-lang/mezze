<!-- Prose, not generated: this surface's work is not a list of
     operations. PERF-LOG.md has the full story of each line. -->

# Variants

**Where it stands**: a variant that is constructed and immediately consumed is
not built, and the ones that survive are 48 bytes instead of 64.

## Landed

| | |
|---|---|
| a variant built as its own match's scrutinee is not built | **7.9x** |
| binding a variant to a name before matching it | **5.9x** and every allocation |
| an `if` between the construction and the match | **2.8x** and every allocation |
| `MezzeVariant` is 48 bytes instead of 64 | 19% less on single-field variants |

The three elision rows are one family: the allocation survives exactly as long
as something stands between the constructor and the `match`. A name costs 5.9x,
a branch costs 2.8x, and neither is visible in the source.

## Open

- **Variant tag dispatch under AOT** has its own machinery (`just aot-parity`)
  and no perf row: nothing compares a tag dispatch on the JVM against the
  native image.
- ~~Multi-field variants have no coverage~~ **MEASURED 2026-12-15 — the missing
  fusion is worth 7%, so there is nothing to build.**

  `BytecodeCompiler` fuses two of the three variant shapes: a no-payload variant
  becomes a cached singleton, and a SINGLE-field payload goes to
  `MakeVariantSingleFieldPayload`, which stores the raw value and allocates no
  record at all. A payload with TWO fields falls through to
  `MakeVariantSinglePayload` over a `MakeRecord` — record AND variant allocated.
  Rows 1-6 of `variantcost` are all single-field, so nothing had ever measured
  the unfused shape. Added rows 7 and 8; min of 3, n=2e5, reps=500:

  | row | ps/iter | |
  |---|---|---|
  | 2 record, 1 field | 475 | |
  | 3 variant, 1 field (FUSED) | **446** | the variant BEATS the record |
  | 7 variant, 2 fields (UNFUSED) | **581** | |
  | 8 record, 2 fields | 542 | |

  **Rows 7 and 8 do twice the arithmetic of rows 2 and 3** (`sum=40000200000`
  against `20000100000`), so they are comparable only to each other, not to the
  single-field rows. Read that way: the unfused two-field variant costs **39 ps
  over its own record control, 1.07x.**

  So `MakeVariantMultiFieldPayload` — the obvious next fusion, and the one this
  measurement was taken to justify — would be chasing 7%. ESCAPE ANALYSIS IS
  ALREADY DELETING THE RECORD: two field writes and two reads cost ~550 ps whether
  a variant wraps them or not. The allocation the compiler "fails" to fuse mostly
  does not happen.

  Also worth recording: a custom tag CANNOT share a row with `None`. `Pair {...}
  else None` fails with V0704 "Constructor(s) 'Pair' not found in | None, Some |
  (Option)" — `None` pins the type to `Option`. Row 7 uses `Zero` as its second
  tag instead.

- Nested payloads and variants carrying records still have no
  rows; only the single-field case was measured for the 48-byte change.
- `Option`'s allocation is covered under
  [pattern-matching](pattern-matching.md), where the elision lives.
