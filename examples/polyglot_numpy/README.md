# polyglot_numpy — Mezze × NumPy demo

Mezze hands data to numpy, invokes numpy reductions and linear-algebra
ops, and receives real numeric answers back through the InteropLibrary.
No numpy-specific glue in the Mezze runtime — just the generic
`Foreign` surface from `std::polyglot::core`.

## Prerequisites — `mez sync`

```
mez sync
```

`[polyglot.python] packages = ["numpy==2.2.4"]` makes `mez sync` run the
`mezze-python` provider's install template, `pip install --target
.deps/python numpy==2.2.4`, through the `graalpy` launcher the provider declares
(mez writes it beside the merged dependency jar) — no `graalpy` on `PATH`. The provider
then points `python.PythonPath` at `.deps/python`.

numpy is pinned to 2.2.4 because that is the version GraalPy 25.0 has a
prebuilt wheel for (from `https://www.graalvm.org/python/wheels/`), so the
install is a 20 MB download. Any other version is built from source, which
needs Cython, a C compiler and roughly 25 minutes with
`--config-settings=compile-args=-j1`.

numpy's native extension links `libstdc++.so.6`. On a host where the dynamic
loader cannot find it by default (NixOS, for one), put it on
`LD_LIBRARY_PATH` before running, or `import numpy` fails with
`NFIUnsatisfiedLinkError: libstdc++.so.6`.

## Run (JVM, ~1s)

```
just mez-run-numpy-demo
```

`just` will build the mez CLI if needed. The demo evaluates numpy
reductions (mean/sum/std), constructor helpers (`arange`), linear
algebra (`dot`), and element-wise arithmetic.

## Run as a native binary (`mez build --native`)

```
just native-numpy-demo
```

This is fully working: `mez build --native` reads
`[polyglot.python]` from `Mezze.toml`, feeds the required GraalPy
jars to native-image, and produces a self-contained
`polyglot_numpy-native` (183 MB) binary plus a sibling
`polyglot_numpy-native-venv/` (185 MB — the copied site-packages
with the compiled numpy). The two together are a working relocatable
deploy: `cp` both to any directory and the binary still produces the
same reductions.

### Build cost

- native-image build: ~2 min (peak RSS ~10 GB), once per toolchain and
  language set: the polyglot shell is kept with the toolchain
  (`~/.mezze/toolchains/<version>/lib/shells/`, or `~/.mezze/shells/<version>/`
  for a dev build), so every later `mez build --native` of any project with
  the same languages copies it and appends only the app.
- venv copy: ~5 s (185 MB of small files).

### Native runtime caveats

- `--macro:truffle-svm` is disabled on polyglot Python builds
  because GraalPy 25.0.3 reaches ~300 JDK methods on native-image's
  runtime-compilation blocklist (`HashMap.clear`,
  `ConcurrentHashMap.clear`, `FileOutputStream.open0`,
  `Signal.raise`, and friends). With truffle-svm off, the binary
  uses `DefaultTruffleRuntime` — no Truffle JIT for either Mezze or
  Python code. Steady-state is slower than JVM mode; startup is
  much faster. Upstream GraalPy needs to trim its
  runtime-compilable surface before polyglot binaries can turn PE
  back on.
- The 185 MB venv is the biggest single asset shipped alongside
  the binary. For smaller deploys either
  (a) trim the venv (`pip uninstall` pip and other non-runtime
      packages after building numpy), or
  (b) drop the venv and use the pure-Python-stdlib flow shown in
      `examples/polyglot_python_pure/` (works with zero-copy 0 MB
      sidecar).

## What's demonstrated

- Import a Python module (`numpy`) into a polyglot Context declared
  by Mezze code — no Java glue.
- Round-trip Python floats through Mezze `Foreign` values, coerce
  back to Mezze `Float` with `.float{}`.
- Invoke numpy method dispatch (`.mean()`, `.sum()`) through
  `invoke_member` on a `Foreign`.
- Element-wise numpy addition + reduction over the result.
- Errors (missing modules, wrong methods) propagate as
  `Err InteropError` — the same surface every polyglot native uses.
