# Vendored, patched polyglot providers

`mezze-js` 0.5.1 as published **does not compile against the current Mezze
compiler**, which is why the three JS bench cases could never be rebuilt — only
their prebuilt Nov-2026 binaries ran, and none of them took part in any sweep.

Two breakages, both diagnosed 2026-12-16:

1. **`let _ = …` (P0128)** at `src/js.mz:95`. One error, seven cascades. Fixed here
   by writing the expression on its own line — a pure syntax change.
2. **`impl Result JsForeign InteropError` (V0406)** at `src/js.mz:238`. Removed here.
   The rule's gate compares the FIRST PATH SEGMENT of the type's owner with the
   current module's, so `std::effects::http` may add inherent methods to `Result`
   and `mezze_js::js` may not. It provided the Result-chaining ergonomic; chaining
   on a bare `JsForeign` is unaffected, which is what the benches use.

## Using it

`.deps/` is gitignored, so each case needs the copy linked in once:

    bash bench/vendor/link.sh

## This is not the fix

The real fix is upstream in `mezze-lang/mezze-js`: keep (1), and convert (2) into an
ability declared by that package plus an impl for the receiver, which the compiler's
own hint names as the legal route. That needs ~24 explicit signatures and changes the
package's public API (users must import the ability), so it is a release, not a
patch. This copy exists so JS interop can be MEASURED meanwhile.
