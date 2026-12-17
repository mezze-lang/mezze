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

## `mezze-python` 0.6.1 — a different breakage

The Python provider **compiles fine** against the current compiler, unlike mezze-js.
Its blocker is in the PACKAGE MANIFEST, and `mez sync` reports it exactly:

    ❌ mezze-python: [polyglot.provider].install: unknown token {graalpy}
       — known: {packages}, {dest}, {prefix}, {launcher.<name>}

The install template uses `{graalpy}`, a token the toolchain does not implement, and
the package declares no `[polyglot.provider.launchers.<name>]` section for the token
to resolve against. Sync refuses the package outright — even for a project with no
pip packages, which never runs the template.

Patched here by removing the unused template. The real fix upstream is to declare

    [polyglot.provider.launchers.graalpy]
    main = "<GraalPy launcher main class, from org.graalvm.python:python-launcher>"

and spell the token `{launcher.graalpy}`. The main class is not guessed here.

Two further things GraalPy needs that this does not supply: a `graalpy` binary on
PATH (only for pip packages — the provider's comment says a developer wires PATH to
`interpreter/build/graalpy-venv/venv/bin`, a directory that does not exist here), and
the three `org.graalvm.python` 25.0.3 jars, which are in no local cache.

### `mezze-python`: helper lambdas now go through `Polyglot.eval_helper`

`attr`, `set_attr`, `has_attr` and `method` each evaluated their helper lambda with
`Polyglot.eval_in` on EVERY call — a fresh python function object per attribute read,
441 ns of a 1 107 ns read — under a comment calling it "a cached helper lambda". The
vendored copy uses `Polyglot.eval_helper` (evaluate a pure definition once per context)
for those four. `Python.eval` itself stays on `eval_in`: a user's source must run every
time. Upstream needs the same four-line change and a `min_toolchain` that has the op.
