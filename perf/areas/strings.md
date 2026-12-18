<!-- Prose, not generated: this surface's work is not a list of
     operations. PERF-LOG.md has the full story of each line. -->

# Strings

## Landed

| | |
|---|---|
| `split` stopped compiling a regex per call | **1.88x**, with fourteen untouched rows as the control |
| interpolation budgeted 16 characters a slot | a two-character result asked for seventeen |
| interpolation now allocates exactly what the concat it desugars to allocates | |
| case conversion stops reading the host's LOCALE | correctness: `to_upper` and HTTP header lookup were machine-dependent |

## Measured and left alone

An ASCII fast path for case conversion: **tried, measured, reverted.** The gap
is vectorisation, not the branch. `str::create` is 7.9 ns + 33.7 ps/char and
`to_upper`'s 23x is the vectorised copy.

**A second attempt, 2026-12-10: also reverted, and it cleared the first one's
suspect.** The first verdict blamed the loop's data-dependent bail on the first
non-ASCII character for the failure to vectorise, so this one removed it —
accumulate every code unit, test once after the loop, no data-dependent exit.
A/B on one binary and two environments, controls flat:

| row | OFF | ON | |
|---|---|---|---|
| `to_upper` 15 chars | 16 578 | 19 068 | **0.87x** |
| `to_upper` 64 chars | 55 034 | 49 157 | 1.12x |
| `to_upper` 131 chars | 108 412 | 98 915 | 1.10x |
| per character | 792 | 688 | 1.15x |

**The bail was not the blocker.** A branch-free loop over a `char[]` is still
scalar at 688 ps a character — two cycles each — and slower per character than
the branching one, because its reductions are a dependency chain of their own.
What is left is to write the vectors explicitly, over Latin1 BYTES rather than
inflated chars, with the Vector API this build already loads. And the 9.2x
quoted for this on the morning of 2026-12-10 was wrong: it compared a transform
against a bulk `arraycopy`, which is not a rate a transform can reach.

## Open

**Coverage arrived 2026-12-10.** `bench/cases/surface` had been measuring the
string surface since November and none of it had reached `perf/coverage.tsv`,
which is why this section used to say there was almost none. The `str` page now
carries `size` (1126 ps, and the page's floor), `concat`, `contains`,
`to_upper` and `split`, plus `int::to_str` — and the shape they make is
**a fixed cost plus a copy**:

| | fixed | per char |
|---|---|---|
| `concat` | 8 186 ps | 26 ps — vectorised |
| `to_upper` | 4 115 ps | 783 ps — scalar |

Fitted from two lengths each, and the `to_upper` line predicts the independent
64-char row to 0.8%. The model is additive across operations too:
`int::to_str+concat` measures 16 186 where `to_str` 6 801 + `concat`(65) 9 241
= 16 042, 0.9% out. `str::split` is the fixed cost thirteen times over — 161 929
ps for 13 pieces is 12 456 each — so split is not a scan problem, it is
thirteen allocations. `contains` (80 ps/char) and string equality (84) are
already at copy rate.

Still unmeasured: `slice`, `replace`, `trim`, `pad`, `index_of`, `substring`,
`chars`, `lines`, `words`, `glob_match`, the case-style conversions, and the
codec paths. `bench/cases/str_bench` still prints ONE row with no argument
(`str_size`), the same all-rows gap `asyncsurface`, `collfold` and `recordcost`
have.

## Concat is at Java on the JVM launcher (2026-12-18)

`allocsurface` k3 (`str::concat` of two one-character strings, length taken), bounded,
capped, 2e8: **9 839 → 4 392 ps** (second pass 5 558–5 775); Java's honest peer — a
concat that varies per iteration — is 5 898.

`DirectAddNode.addStrings` was a `@TruffleBoundary`. Its own comment had measured the
boundary at 2.0x and kept it for one reason: native-image's blocklist rejects String
concatenation on a runtime-compilable path. That reason does not apply to the JVM
launcher, which is the primary target. The method now takes the boundary only when
`TruffleOptions.AOT` is true and calls `String.concat` inline otherwise; a profile after
the change shows the loop as one compiled unit with the time in the copy itself.

**NATIVE IS UNVERIFIED.** The comment says not to touch this without re-running
`mez build --native`; the box had no idle window for it that day. If the image build
fails naming `String.concat`/`StringConcatHelper`, restore the unconditional
`@TruffleBoundary` on `addStrings`.

NOT MOVED: interpolation, k4, 9 748 ps — a different operation on the same two
characters, now 2.2x the concat it used to equal. Next string row.

## Interpolation: part of the way (2026-12-18)

`allocsurface` k4, `"a$("b")"`, 2e8: **9 748 → 7 521 ps**. `InterpolateString1` now does
the commonest shape — one literal, one value already a Str — as an inline concat on the
JVM, taking `buildInterpolatedString1`'s boundary only otherwise and on native image.

CLOSED the same day: **7 521 → 4 317 ps, equal to concat (4 362).** A profile showed the
same two allocations in both kernels; the difference was that concat's operands are
both CONSTANTS, so length and coder fold, while interpolation's literal was `parts[0]` —
the operand array is constant, its elements are ordinary array loads — and
`String.concat` ran its general path. `InterpolateString1` now reads the literal through
a `@Cached(dimensions = 1)` copy of the same array, whose elements do fold.
Native image unverified, as for concat.

## Native image: the blocklist question is answered (2026-12-18, evening)

`:cli:installNative` (`--parallelism=2`, 8 g heap, 10 G cgroup cap) was run twice.

1. FAILED after `[2/8] Performing analysis` with ONE blocklist violation —
   `ConcurrentHashMap.get` reachable through `PolyglotNatives.executeGeneric`, the
   general half of the `InlineForeignExecute` operation added on 2026-12-17. It had no
   `@TruffleBoundary`. The native build was broken from that commit until this run,
   with every JVM gate green in between.
2. With the boundary added: analysis clean, `[3/8]`–`[6/8] Compiling methods` complete,
   then `OutOfMemoryError: Java heap space` — the known envelope of an 8 g heap on this
   box at `[7/8]`, not a code failure.

WHAT THAT PROVES: none of the changes that removed or narrowed a boundary — the seeded
random natives, string concat and interpolation (both guarded by `TruffleOptions.AOT`),
the two new inline polyglot operations — makes a blocklisted method reachable for
runtime compilation. WHAT IT DOES NOT: no image was produced, so nothing was RUN
natively; `native-server-test` and any native timing are still owed and need a machine
that can give the build its heap.
