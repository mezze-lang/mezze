<!-- Prose, not generated: this surface's work is not a list of
     operations. PERF-LOG.md has the full story of each line. -->

# Dispatch and abilities

**Where it stands**: an ability call costs what a direct call costs (628 ps
against 625). Ability dispatch is not a cost in this language any more — the
cost was always DICTIONARY PASSING, and that is where the work went.

## Landed

| | |
|---|---|
| a chain of operators is monomorphised, no annotation needed | **249x** |
| monomorphise the local lambda nobody could reach | **314x** |
| dictionary passing was 47.5x of the 122x mandelbrot gap | verified against Scala/Kotlin |
| mono fills the residue no call site can supply | 2 833 -> 58 ns/px |
| a known associated output determines the operands | 4x on the un-annotated mandelbrot |
| a specialised recursive fn recursed into its generic self | **45x** |
| a function reference IS its specialisation, not a dictionary wrapper | **8.2x** |
| the dict wrapper HOP is the cost, not its machinery | |
| a record must not survive lowering into an arithmetic call site | |

## Open

- **THE `inst=null` DIAGNOSIS IS WRONG, 2026-12-15 — mono does not decline, and
  the site type carries no variable.** Traced on `defunc` with
  `MEZZE_TYPECHECK_DEBUG_CATEGORIES=Monomorphization`:

  ```
  ref=5e3ef3ca target=apply_fold typeParams=['d9] inst=null
      siteType=FunctionType(param={n: Int, f: ({x: Int} -> Int)}, ret=Int)
  ```

  Every position in that site type is `Int`. And `inst=null` is only the
  INCOMING value — `deriveTransitiveTypeArgs` runs straight after and succeeds:

  ```
  [derive] callee=apply_fold typeParams=['d9] unify=true bindings=['d9] args=[Int]
  [derive] callee=step       typeParams=['x8,'y8,'z8] unify=true args=[Int,Int,Int]
  ```

  So the type arguments ARE resolved to concrete `Int`, a `SpecRequest` IS
  enqueued, and the closure splice DOES run:

  ```
  [splice] decl=apply_fold closureArgs=[f] closureBodies=[f] willSplice=true
  [splice] decl=apply_fold closureArgs=[]  closureBodies=[]  willSplice=false
  ```

  **WHAT IS ACTUALLY OPEN** is therefore narrower and different: `apply_fold`
  gets BOTH a spliced specialisation and a bare one, and the question is which
  one a call site binds to — not whether mono can determine the types. Two years
  of notes on this page blamed seeding for something that resolves correctly.

  The two traces above are permanent and cost nothing when the category is off.

- (superseded) The `inst=null` family: mono declines to instantiate a reference
  whose site type still carries a variable.
- **Ruled out, recorded**: making the solver determine a `having out` from the
  impl when the operands are concrete. It FIRES (22 `NumMul Int Int -> Int` in
  one build) and moved neither cliff. Reverted.
