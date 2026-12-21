package com.mezze.language.cli.commands

// The text of every `mez --explain` doc, by code. Each doc's examples are checked by ExplainDocsTest:
// the program under "## Example" reports its code, the one under "## How to fix" checks clean.

internal val EXPLAIN_DOCS: Map<String, String> = mapOf(
    "I0001" to """# I0001: Internal error during type checking

The type checker failed with an unexpected internal error instead of a diagnostic about your program. This is a bug
in the compiler, not a mistake in your code.

## What to do

Please report it, with the smallest program that triggers it and the output of the same command run with
`--verbose`, which prints the full internal trace. Until it is fixed, rewriting the expression the error points at
in a different but equivalent way (for example adding a type annotation, or splitting it into smaller `let`s) often
avoids it.
""",
    "I0002" to """# I0002: Type checking produced no typed module

The type-checking pipeline finished without producing a typed module and without reporting why. This is a bug in
the compiler, not a mistake in your code.

## What to do

Please report it, with the program (or project) that triggers it and the output of the same command run with
`--verbose`, which prints the internal trace. Any other errors reported alongside it are worth fixing first: they
may be what left the pipeline with nothing to return.
""",
    "I0003" to """# I0003: Internal error while building or lowering the program

After type checking succeeded, building the typed program, deriving a codec, or lowering it to the runtime's
form failed for a reason that is not about your program. The message names the phase and the underlying exception.
This is a bug in the compiler, not a mistake in your code.

## What to do

Please report it, with the smallest program that triggers it and the output of the same command run with
`--verbose`, which prints the full trace. Until it is fixed, rewriting the declaration the error points at (for
example adding a type annotation, or splitting a large expression) may avoid it.
""",
    "I0004" to """# I0004: Runtime invariant violated — a bug in Mezze

While running, the program reached a guard that **cannot be reached in a
well-typed program**: an operator met an operand of the wrong type, a
field read met something that is not a record, or a match found no arm.

Type checking rules every one of those out before the program runs. So
reaching one does not mean your program is wrong — it means the
typechecker accepted a program it should have refused.

## Example of what it looks like

```
error[I0004]: cannot multiply a Str and an Int
```

A `Str` arrived where the program's own types say an `Int` is, and the
next arithmetic operation had no case for it.

## What to do

- **Please report it**, with the program that triggered it. That program
  is the valuable part: it is a soundness hole, and a reproducer is what
  lets it be closed.
- `--verbose` prints the internal trace, which names the node that
  failed.
- There is no change to your program that makes this correct. A
  workaround may make the symptom go away — adding an annotation,
  reordering a `let` — but the hole stays open for the next program.

## Why it is reported this way

These failures used to surface as a raw JVM exception
(`java.lang.RuntimeException: Cannot multiply String and Long`): a Java
class name, and JVM type names for values you would call `Str` and
`Int`. The failure is Mezze's, so it is now named in Mezze's terms and
says whose fault it is.
""",
    "M0801" to """# M0801: Module not found

A `use` names a module that does not exist on any search path: the project's sources (`src/`, `lib/`) and the standard library. A module path maps to a file: `use prices::{ tax }` loads `src/prices.mz`, and `use a::b` loads `src/a/b.mz`.

The message points at the first segment that does not exist, lists what its folder holds instead, and suggests the path you probably meant.

## Example

```mezze
# file: src/prices.mz
pub let tax = { n: Int } -> n / 10
```

```mezze
# file: src/main.mz
use price::{ tax }
#   ^^^^^ no module `price` (did you mean `prices`?)

pub let total = 100 + tax { n = 100 }
```

## How to fix

Fix the spelling of the module path, or create the file it names. A type or value is not a module: `use std::option::Option` is `use std::option::{ Option }`. A module from another package needs that package in `Mezze.toml`'s `[dependencies]`, synced with `mez sync`.

```mezze
# file: src/main.mz
use prices::{ tax }

pub let total = 100 + tax { n = 100 }
```
""",
    "M0802" to """# M0802: Circular module dependency

Modules import each other in a loop: `shapes` uses `geometry`, and `geometry` uses `shapes` (possibly through
more modules in between). A module is checked after everything it imports, so a cycle has no order in which it can
be compiled. The message lists the modules in the loop; nothing from a module in the cycle is imported.

## Example

```mezze
# shapes.mz
use geometry::{ area }

pub type Square = { side: Int }

pub let describe = { s: Square } -> area { s }
```

```mezze
# geometry.mz
use shapes::{ Square }
# ^^^ geometry imports shapes, which imports geometry

pub let area = { s: Square } -> s.side * s.side
```

## How to fix

Move what both sides need into one module that imports neither — here, the `Square` type goes to `geometry` —
or into a third module that both import.

```mezze
# shapes.mz
use geometry::{ Square, area }

pub let describe = { s: Square } -> area { s }
```

```mezze
# geometry.mz
pub type Square = { side: Int }

pub let area = { s: Square } -> s.side * s.side
```
""",
    "M0803" to """# M0803: Name is not exported

A `use` imports a name that exists in the target module but is not public. Every name another module may import must be marked `pub` where it is declared; everything else is private to its module.

## Example

```mezze
# file: src/prices.mz
let tax = { n: Int } -> n / 10
# `tax` is not `pub`
```

```mezze
# file: src/main.mz
use prices::{ tax }
#               ^^^ exists in `prices` but is private

pub let total = 100 + tax { n = 100 }
```

## How to fix

Add `pub` in front of the declaration in the module that declares it, or import a public name that gives you what you need.

```mezze
# file: src/prices.mz
pub let tax = { n: Int } -> n / 10
```
""",
    "M0804" to """# M0804: Imported declaration has errors

Something this module imports failed to check in the module that declares it. A declaration that did not parse or
check — a value, type, ability, effect, impl or performer — is missing until it is fixed, and so is every
declaration of that module that depends on it. Importing one of them (or calling an operation a failed impl would
provide) gives this error, which points at the real fault in the other module: fix it there.

The rest of that module is imported as usual, so only what actually failed is reported. When the module fails as a
whole (it is in an import cycle, or its fault is in a `use`), nothing of it is imported and the error at the `use`
says why.

## Example

```mezze
# units.mz
pub let to_cm = { inches: Int } -> inches * "2.54"
# ^^^ the real error: `Int * Str`
```

```mezze
# app.mz
use units::{ to_cm }
# ^^^ M0804: 'to_cm' in module 'units' has a type error — fix it there

let height = {} -> to_cm { inches = 70 }
```

## How to fix

Fix the error in the imported module; the importer needs no change.

```mezze
# units.mz
pub let to_cm = { inches: Int } -> inches * 254 / 100
```

```mezze
# app.mz
use units::{ to_cm }

let height = {} -> to_cm { inches = 70 }
```
""",
    "M0805" to """# M0805: Ambiguous module

A module path must resolve to exactly one source. This one resolves to more than one — for example a local file
that has the same name as a standard-library module, the same file in two source folders, or a local module and a
dependency — and the compiler will not silently pick one. The same code is used when two different declarations
are imported under one name (two modules that each declare an effect `Tick`).

## Example

```mezze
# option.mz (a local module)
pub let or_zero = { v: Option Int } -> match v is
  Some { val } -> val
  None -> 0
```

```mezze
use option::{ or_zero }
# ^^^ `option` is both the local option.mz and the standard library's

let n = {} -> or_zero { v = None }
```

## How to fix

Rename the local module (or one of the colliding files) so the path names one source.

```mezze
# defaults.mz
pub let or_zero = { v: Option Int } -> match v is
  Some { val } -> val
  None -> 0
```

```mezze
use defaults::{ or_zero }

let n = {} -> or_zero { v = None }
```
""",
    "P0001" to """# P0001: Unterminated string

A string literal opened with `"` was never closed before the end of the line or the file.

## Example

```mezze
let greeting = "hello
#              ^ this string has no closing quote
```

## How to fix

Add the missing closing `"`. Watch for a `"` in the middle of the text that ends the string early: write it as `\"`.

```mezze
let greeting = "hello"
```
""",
    "P0002" to """# P0002: A character that is not part of Mezze

The parser met a character (or operator) that Mezze does not use at all, so it cannot tell what you meant. Often it is an operator borrowed from another language, such as `^` for powers, `${'$'}` outside a string, or a stray symbol pasted in from elsewhere.

Mezze's operators are `+ - * / % == != < <= > >= && || |>`. Anything else has to be written as an ordinary function or method call.

## Example

```mezze
let side = 3
let area = side ^ 2
#               ^ `^` is not a Mezze operator
```

## How to fix

Use a Mezze operator or call a function instead. Here, square the number by multiplying it by itself:

```mezze
let side = 3
let area = side * side
```
""",
    "P0101" to """# P0101: Expected token

The parser expected a particular token (like `->`, `=`, `,` or `}`) but found something else. The message names what it expected and what it got.

Common slips: a missing `->` between a lambda's parameters and its body, `=` instead of `==` in a condition, a missing `,` between record fields, or a `//` comment (Mezze comments start with `#`).

## Example

```mezze
let inc = { x: Int } x + 1
#                    ^ expected `->` after the parameters
```

## How to fix

Insert the token the message asks for.

```mezze
let inc = { x: Int } -> x + 1
```
""",
    "P0102" to """# P0102: Empty lambda parameter list (not reported)

This code is reserved for a lambda with an empty parameter list, but the compiler does not report it: `{} -> body` is the normal way to write a lambda that takes nothing, and it is accepted.

A lambda lists its parameters by name between braces, `{ x } -> x + 1`, or has none, `{} -> 1`.
""",
    "P0103" to """# P0103: Mixed typed and untyped lambda parameters (not reported)

This code is reserved for a lambda that annotates some parameters and not others, but the compiler does not report it: a lambda such as `{ x: Int, y } -> x + y` is accepted, and Mezze infers the type of every parameter you leave unannotated.

Annotate whichever parameters you like: all of them (`{ x: Int, y: Int } -> x + y`), some, or none (`{ x, y } -> x + y`).
""",
    "P0104" to """# P0104: A spread must come first in a list literal

In a list (sequence) literal, a spread `...xs` copies every element of another list into the new one. Mezze only allows the spread at the *start* of the literal, before the plain elements: `[...xs, 4, 5]` appends to `xs`.

Putting a plain element before the spread, as in `[1, ...rest]`, is rejected. To put elements in front of an existing list, use a function made for it, such as the `push_front` method.

## Example

```mezze
let rest = [2, 3]
let all = [1, ...rest]
#             ^^^^^^^ the spread has to come before `1`
```

## How to fix

Keep the spread first, or use `push_front` to add an element at the front:

```mezze
let rest = [2, 3]
let all = rest.push_front { x = 1 }
```
""",
    "P0105" to """# P0105: Lowercase variant constructor (not reported)

Variant constructors start with an uppercase letter (`Some`, `None`, `Red`). This code is reserved for a constructor written in lowercase, but the compiler does not report it: a lowercase name is read as an ordinary variable, so `some { val = 1 }` is reported as an undefined variable (`V0702`) instead.

Capitalise the constructor: `Some { val = 1 }`, not `some { val = 1 }`.
""",
    "P0106" to """# P0106: Malformed constrained lambda (not reported)

This code is reserved for a lambda whose `with` constraint clause is not well formed, but the compiler does not report it. A misplaced `with` is reported by other codes: `P0120` when it follows the return type of a function type, `P0127` for a `having` without a type variable, and `P0101` (unexpected token) when it appears somewhere a constraint cannot go, such as inside a lambda.

A constrained function type puts the clause between the parameters and the arrow: `{ it: 'a } with Inspect 'a -> Str`.
""",
    "P0107" to """# P0107: Malformed fraction literal (not reported)

This code is reserved for a badly written fraction literal, but the compiler does not report it: `1/3` is parsed as an ordinary division of two numbers, so any problem with it is reported as a type error, not as a syntax error.
""",
    "P0108" to """# P0108: Empty parentheses (not reported)

This code is reserved for an empty pair of parentheses `()`, but the compiler does not report it under this code: a call written `f()` is reported as `P0118` (Mezze calls take a record, `f {}`), and an empty `()` used as a value is reported as a syntax error without a code.

In Mezze the empty value is the empty record `{}`, and a function with no arguments is called as `f {}`. Parentheses are only for grouping, so they always hold an expression.
""",
    "P0109" to """# P0109: Refutable pattern in `let`

A `let` must bind with a pattern that always matches: a name, or a `{ … }` record destructuring like `let { x, y } = p`. A pattern that can fail, such as a variant constructor (`Some { val }`) or a list pattern, is not allowed there, because there would be nothing to do when the value does not match.

The compiler does not currently report this code: a `let` that starts with a constructor name is reported as P0134 (a binding name must be lowercase), and one that starts with `[` as P0128 (a `let` binds a name or a `{ … }` pattern). The advice is the same either way.

## How to fix

Use `match`, which gives each case its own arm, including the one where the pattern does not match:

```mezze
let opt = Some { val = 1 }
let n = match opt is
  Some { val } -> val
  None -> 0
```
""",
    "P0110" to """# P0110: Empty string interpolation

Inside a string, `${'$'}( … )` inserts the value of an expression: `"hello ${'$'}(name)"`. The parentheses must hold an expression; `${'$'}()` with nothing between them has nothing to insert.

If you wanted a literal `${'$'}()` in the text, escape the dollar sign: `\${'$'}()`.

## Example

```mezze
let name = "Ada"
let greeting = "hello ${'$'}()"
#                     ^^^ nothing to insert here
```

## How to fix

Put the expression you want to show between the parentheses:

```mezze
let name = "Ada"
let greeting = "hello ${'$'}(name)"
```
""",
    "P0111" to """# P0111: Variant constructors go inside one `| … |`

A variant type lists its constructors between a pair of bars, separated by commas: `type Shape = | Circle { r: Int }, Square { side: Int }, Triangle |`. The bars mark the start and end of the whole list; they do not separate one constructor from the next.

Here a constructor name follows the closing `|`, which usually means a `|` was used where a comma belongs.

## Example

```mezze
type Shape = | Circle { r: Int }, Square { side: Int } | Triangle
#                                                        ^^^^^^^^ outside the closing `|`
```

## How to fix

Separate every constructor with a comma and close the list with a single `|` at the end:

```mezze
type Shape = | Circle { r: Int }, Square { side: Int }, Triangle |
```
""",
    "P0112" to """# P0112: A `do` block cannot end with `let`

A `do` block runs its statements in order and its value is the value of the *last* one, which must therefore be an expression. A `let` only gives a name to a value; it produces nothing, so a block that ends with `let b = ...` has no result.

This usually means the final line that uses the names was forgotten, or was indented so that it is no longer part of the block.

## Example

```mezze
let total = do
  let a = 1
  let b = 2
# ^^^^^^^^^ the block ends with a `let`: nothing to return
```

## How to fix

Add the expression the block should produce as its last line:

```mezze
let total = do
  let a = 1
  let b = 2
  a + b
```
""",
    "P0113" to """# P0113: A `do` block cannot end with a destructuring `let`

A `do` block's value is its last statement, so that statement must be an expression. This block ends with a `let` that destructures a record, `let { x, y } = point`, which binds names but produces no value.

(`P0112` is the same mistake with a plain `let name = ...`.)

## Example

```mezze
let point = { x = 1, y = 2 }
let sum = do
  let { x, y } = point
# ^^^^^^^^^^^^^^^^^^^^ the block ends with a `let`
```

## How to fix

Finish the block with the expression you want it to produce:

```mezze
let point = { x = 1, y = 2 }
let sum = do
  let { x, y } = point
  x + y
```
""",
    "P0114" to """# P0114: Empty `do` block

A `do` block must contain at least one expression: its value is the value of its last statement. A `do` with nothing indented under it has no value at all.

## Example

```mezze
let total = do
#           ^^ nothing follows `do`
```

## How to fix

Write the block's statements, indented under the `do`, ending with an expression:

```mezze
let total = do
  1 + 2
```
""",
    "P0115" to """# P0115: A pipe needs an `@` on its right-hand side

The pipe `x |> f { arg = @ }` passes `x` into the expression on the right, and `@` marks exactly where it goes. Mezze calls take named arguments, so the pipe cannot guess which field should receive the value: without an `@`, the piped value would be thrown away.

## Example

```mezze
let double = { n: Int } -> n * 2
let x = 5 |> double {}
#            ^^^^^^^^^ no `@` says where 5 goes
```

## How to fix

Put `@` in the argument that should receive the piped value:

```mezze
let double = { n: Int } -> n * 2
let x = 5 |> double { n = @ }
```
""",
    "P0116" to """# P0116: A pipe can have only one `@`

In `x |> f { a = @ }`, the `@` marks the one place where the piped value goes. Writing `@` twice is rejected, because a pipe is meant to feed a value into one slot; using the same value in two places is clearer with a name.

## Example

```mezze
let add = { a: Int, b: Int } -> a + b
let x = 5 |> add { a = @, b = @ }
#                      ^      ^ two placeholders
```

## How to fix

Give the value a name with `let` and use the name wherever you need it:

```mezze
let add = { a: Int, b: Int } -> a + b
let n = 5
let x = add { a = n, b = n }
```
""",
    "P0117" to """# P0117: A record type field needs a type

In a record *type* (after `type Name =`, or in a type annotation), every field is written `name: Type`. A bare field name tells Mezze the field exists but not what it holds.

(In a record *value* the fields bind with `=` instead: `{ name = "Ada", age = 36 }`.)

## Example

```mezze
type Person = { name, age: Int }
#               ^^^^^ which type does `name` hold?
```

## How to fix

Give the field its type:

```mezze
type Person = { name: Str, age: Int }
```
""",
    "P0118" to """# P0118: Calls take named arguments

Mezze functions are called with one record of named arguments: `f { x = 1, y = 2 }`. Positional calls with `()` and bare arguments (`f x`) are refused, and so is a constructor with a bare value (`Some 42`). Every argument has a name, which keeps call sites readable.

## Example

```mezze
let greet = { msg: Str } -> msg
let s = greet("world")
#            ^ calls use `{ … }`, not `( … )`
```

## How to fix

Pass the arguments as a record, using the parameter names from the function's signature (hover the function to see them). For a constructor: `Some { val = 42 }`.

```mezze
let greet = { msg: Str } -> msg
let s = greet { msg = "world" }
```
""",
    "P0119" to """# P0119: Constraints go on an ability's operations, not on the ability

An ability declares operations for a type `'a`. Mezze does not allow a constraint on the whole ability, like `ability Describe for 'a with Eq 'a`. A constraint describes what a single operation needs from the type, so it is written on that operation.

This keeps each operation's requirements visible where it is used, and lets an ability be implemented for types that only meet some of them.

## Example

```mezze
ability Describe for 'a with Eq 'a where {
#                       ^^^^^^^^^^ a constraint on the whole ability
  describe: { it: 'a } -> Str
}
```

## How to fix

Move the `with` clause onto each operation that needs it, between the parameters and the arrow:

```mezze
ability Describe for 'a where {
  describe: { it: 'a } with Eq 'a -> Str
}
```
""",
    "P0120" to """# P0120: `with` goes before the arrow

In a function type, a constraint clause such as `with Inspect 'a` belongs between the parameters and the `->`: `{ it: 'a } with Inspect 'a -> Str`. Written after the return type, it is in the wrong place, and would read as if it were part of the return type.

## Example

```mezze
let show_it: { it: 'a } -> Str with Inspect 'a = { it } -> it.to_dbg {}
#                              ^^^^^^^^^^^^^^^ after the return type
```

## How to fix

Move the `with` clause to just before the `->`:

```mezze
let show_it: { it: 'a } with Inspect 'a -> Str = { it } -> it.to_dbg {}
```
""",
    "P0121" to """# P0121: A lambda body cannot start with `let`

A lambda's body is a single expression. A `let` is a statement, not an expression, so `{ x } -> let y = x + 1` has no value to return.

To name intermediate values inside a lambda, open a `do` block: its statements can be `let`s, and its last line is the lambda's result.

## Example

```mezze
let f = { x: Int } -> let y = x + 1
#                     ^^^^^ `let` is a statement, not a value
```

## How to fix

Wrap the body in `do`, and end it with the value to return:

```mezze
let f = { x: Int } -> do
  let y = x + 1
  y * 2
```
""",
    "P0122" to """# P0122: `match` is followed by `is`

Mezze writes a match as `match value is`, followed by the arms indented on the lines below, one `pattern -> result` per line. There are no braces around the arms and no `case` keyword.

## Example

```mezze
let describe = { n: Int } -> match n {
#                                    ^ Mezze uses `is`, not `{`
  0 -> "zero"
  _ -> "many"
}
```

## How to fix

Replace the `{` with `is`, drop the closing `}`, and keep the arms indented:

```mezze
let describe = { n: Int } -> match n is
  0 -> "zero"
  _ -> "many"
```
""",
    "P0123" to """# P0123: A lambda cannot declare its return type inline

A lambda is written `{ params } -> body`; there is no place for a return type between the arrow and the body, so `{ x: Int } -> Int do x + 1` is rejected.

Mezze infers the return type, so you can usually just drop it. If you want to state it, annotate the binding with the full function type instead.

## Example

```mezze
let inc = { x: Int } -> Int do x + 1
#                       ^^^^^^ a return type cannot go here
```

## How to fix

Drop the inline type, or put the whole function type on the `let`:

```mezze
let inc: { x: Int } -> Int = { x } -> x + 1
```
""",
    "P0124" to """# P0124: `@` cannot be a method or field receiver

In a pipe, `@` stands for the piped value as an *argument*: `x |> f { arg = @ }`. It cannot be the thing a method is called on or a field is read from, as in `x |> @.size {}`.

There is no need for a pipe here at all: call the method on the value directly.

## Example

```mezze
let n = "hello" |> @.size {}
#                  ^^^^^^ `@` used as a receiver
```

## How to fix

Call the method on the value itself:

```mezze
let n = "hello".size {}
```
""",
    "P0125" to """# P0125: Integer literal too large

An `Int` is a 64-bit signed integer, so it holds values from -9223372036854775808 to 9223372036854775807. A literal outside that range cannot be represented.

If you need bigger numbers, use a type that can hold them (for example a `Float`, accepting its rounding), or keep the value within range.

## Example

```mezze
let big = 9223372036854775808
#         ^^^^^^^^^^^^^^^^^^^ one more than the largest Int
```

## How to fix

Use a value that fits in 64 bits:

```mezze
let big = 9223372036854775807
```
""",
    "P0126" to """# P0126: A declaration's name goes on the same line as its keyword

A declaration keyword (`let`, `type`, `pub let`, ...) and the name it declares must be on the same line. A keyword left alone at the end of a line is almost always a typo, and if it were allowed it would silently take the next line as its declaration.

## Example

```mezze
let
# `let` is alone on its line; the name is on the next one
limit = 10
```

## How to fix

Put the name right after the keyword:

```mezze
let limit = 10
```
""",
    "P0127" to """# P0127: `having` needs a type variable

Some abilities have an associated type, declared with `having`; `Iterable` has `having 'elem`, the type of the elements. In a constraint, you pin that type by naming the variable it belongs to: `with Iterable 'c having 'elem = Int`.

Writing only the type, `having Int`, does not say which of the ability's associated types it is for.

## Example

```mezze
let count: { xs: 'c } with Iterable 'c having Int -> Int = { xs } -> 0
#                                      ^^^^^^^^^^ which associated type is `Int`?
```

## How to fix

Name the ability's associated type variable and bind it with `=`:

```mezze
let count: { xs: 'c } with Iterable 'c having 'elem = Int -> Int = { xs } -> 0
```
""",
    "P0128" to """# P0128: A `let` must bind a name

The left side of `let ... =` is what receives the value: a name (`let x = ...`), `_` to discard the value, or a record pattern that takes it apart (`let { x, y } = point`). A literal such as `3` or another expression cannot receive anything.

If you wanted to check that a value equals something, compare it with `==` or use `match`.

## Example

```mezze
let 3 = 1 + 2
#   ^ a number cannot be bound
```

## How to fix

Give the value a name:

```mezze
let three = 1 + 2
```
""",
    "P0129" to """# P0129: Record values use `=`, not `:`

In a record *value*, each field binds with `=`: `{ x = 1, y = 2 }`. A `:` means "has the type" and belongs in record *types*, like `{ x: Int, y: Int }`.

If a variable already has the field's name, you can pun it: `{ x }` means `{ x = x }`.

## Example

```mezze
let point = { x: 1, y: 2 }
#              ^     ^ these should be `=`
```

## How to fix

Use `=` between each field name and its value:

```mezze
let point = { x = 1, y = 2 }
```
""",
    "P0130" to """# P0130: A pipe needs something on its right

The pipe operator `|>` passes the value on its left into the expression on its right, usually a call with `@` marking where the value goes: `x |> f { arg = @ }`. Here nothing (or nothing valid) follows the `|>`.

## Example

```mezze
let double = { n: Int } -> n * 2
let x = 5 |>
#         ^^ nothing to pipe into
```

## How to fix

Finish the pipe with the call that should receive the value:

```mezze
let double = { n: Int } -> n * 2
let x = 5 |> double { n = @ }
```
""",
    "P0131" to """# P0131: Nesting too deep

The expression, type or pattern is nested more than 4096 levels deep (brackets inside brackets, arrows inside arrows). The parser stops with this error rather than running out of stack and crashing.

Real programs never get close to this limit: it shows up with machine-generated code, or with brackets that were opened in a loop and never closed. A small example would need thousands of `(` in a row, so there is none here.

## How to fix

Check the brackets near the reported position: they are probably unbalanced. If the code is generated, have the generator split the expression into named `let` bindings instead of one deep expression.
""",
    "P0132" to """# P0132: The parser gave up on this input

The parser has a fixed work budget, many times more than any valid program needs (at least 16 million steps, more for long files). If an input exhausts it, the parser stops with this error instead of risking hanging the compiler, the editor or the playground.

You will not see this with ordinary code: it is a safety net for pathological or badly broken input, such as huge runs of unbalanced brackets or unterminated quotes, or runaway generated code. There is no small program that triggers it.

## How to fix

Look near the reported position for unbalanced brackets or quotes, and fix those first. If the source is generated, make the generator emit smaller pieces. If clean, hand-written code hits this limit, that is a compiler bug: please report it with the file.
""",
    "P0133" to """# P0133: A function type has only one effect row

A function type ends with one effect row, after its return type: `{} -> Int <Log>`. In `{} -> {} -> Int <Log> <Tick>` the second row has no arrow of its own to belong to.

When a function returns another function and each one performs its own effects, wrap the *returned* function's type in parentheses so each row sits after its own arrow: `{} -> ({} -> Int <Log>) <Tick>`. The inner function performs `Log`, the outer one performs `Tick`.

## Example

```mezze
effect Log where { log: { msg: Str } -> {} }
effect Tick where { tick: {} -> {} }
let make: {} -> {} -> Int <Log> <Tick> = {} -> do
#                         ^^^^^^^^^^^^ two rows, one arrow
  Tick.tick {}
  {} -> do
    Log.log { msg = "called" }
    1
```

## How to fix

Parenthesise the returned function's type, keeping its row inside the parentheses:

```mezze
effect Log where { log: { msg: Str } -> {} }
effect Tick where { tick: {} -> {} }
let make: {} -> ({} -> Int <Log>) <Tick> = {} -> do
  Tick.tick {}
  {} -> do
    Log.log { msg = "called" }
    1
```
""",
    "P0134" to """# P0134: A `let` name must start with a lowercase letter

Names that start with an uppercase letter are constructors, like `Some`, `None` or `Red`. If `let Max = 100` were allowed, every use of `Max` (as in `n > Max`) would be read as a variant called `Max`, not as your value.

So value names start with a lowercase letter; use `snake_case`.

## Example

```mezze
let Max = 100
#   ^^^ an uppercase name is a constructor
let clamp = { n: Int } -> if n > Max then Max else n
```

## How to fix

Rename the value with a lowercase first letter, and update its uses:

```mezze
let max = 100
let clamp = { n: Int } -> if n > max then max else n
```
""",
    "P0135" to """# P0135: Statements in a `do` block must line up

Mezze uses indentation to tell where a `do` block's statements start and end, so every statement in the block must begin at the same column as the first one. A line indented further (or less) than its neighbours is ambiguous: it could be a continuation of the previous line or a new statement.

## Example

```mezze
let total = do
  let a = 1
    let b = 2
#   ^^^^^ indented further than `let a`
  a + b
```

## How to fix

Line every statement up with the first one:

```mezze
let total = do
  let a = 1
  let b = 2
  a + b
```
""",
    "P0136" to """# P0136: Malformed quote or splice

A quote turns Mezze code into a value instead of running it: a backtick followed by parentheses, `` `(1 + ~n) ``. Inside a quote, `~n` splices in the value of `n` (which must itself be code, such as another quote) and `~( … )` splices in the value of an expression.

This error means the quote is not shaped that way: the backtick is not followed by `(`, the parentheses do not close, a `~` is not followed by a name or `( … )`, or one quote is nested inside another (quotes do not nest).

## Example

```mezze
let n = `(41)
let code = `1 + ~n
#          ^^ the quoted code must be wrapped in `( … )`
```

## How to fix

Wrap the quoted code in parentheses right after the backtick:

```mezze
let n = `(41)
let code = `(1 + ~n)
```
""",
    "P0137" to """# P0137: `*` comes last in an effect row

An effect row is written in a fixed order: the effect names first, then `...` for "and any other effects", then `*` for "performed and handled here". So `<..., *>`, `<Tick, ...>`, `<Tick, ..., *>` and `<Tick, *>` are all valid, and `<*, ...>` is the same row written backwards.

The order is fixed so that every row has one spelling, the same one the compiler prints: a type you are shown is always a type you can write back.

## Example

```mezze
let run: { f: {} -> Int <*, ...> } -> Int <...> = { f } -> f {}
#                       ^^^^^^^^ `*` must come after `...`
```

## How to fix

Write the row in the canonical order:

```mezze
let run: { f: {} -> Int <..., *> } -> Int <...> = { f } -> f {}
```
""",
    "P0138" to """# P0138: `|` goes between whole patterns, not inside one

In a `match`, `|` separates alternative patterns for the same arm: `Red | Pink -> True`. It cannot appear inside a pattern's payload, as in `Some { val = Red | Pink }`.

Each alternative has to be a complete pattern of its own, which is what lets each alternative bind its own variables and carry its own guard.

## Example

```mezze
type Color = | Red, Pink, Blue |
let warm = { c: Option Color } -> match c is
  Some { val = Red | Pink } -> True
#              ^^^^^^^^^^ `|` inside the payload
  _ -> False
```

## How to fix

Spell out each alternative as a full pattern:

```mezze
type Color = | Red, Pink, Blue |
let warm = { c: Option Color } -> match c is
  Some { val = Red } | Some { val = Pink } -> True
  _ -> False
```
""",
    "P0139" to """# P0139: Another language's syntax

This is how another language writes something that Mezze writes differently:

- There is no `not` operator: negate a `Bool` with its method, `b.not {}` (`(a == b).not {}` for an expression).
- There is no `return`: a function's result is the value of its body, and a `do` block's result is its last expression.
- There are no tuples: group values in a record, `{ a = 1, b = 2 }`, and read a field by its name, `r.a`, never by position (`t.0`).

## Example

```mezze
let is_blank = { s: Str } -> s.size {} == 0
let has_text = { s: Str } -> not is_blank { s }
#                            ^^^ there is no `not` operator
```

## How to fix

Use the Mezze spelling, here the `.not {}` method on a `Bool`:

```mezze
let is_blank = { s: Str } -> s.size {} == 0
let has_text = { s: Str } -> (is_blank { s }).not {}
```
""",
    "P0140" to """# P0140: Unclosed bracket

A `(`, `[` or `{` was opened and never closed before its declaration ended, either at the next declaration starting in column 1 or at the end of the file. The error points at the bracket that is still open.

## Example

```mezze
let total = (1 + 2 * 3
#           ^ this `(` is never closed
let half = total / 2
```

## How to fix

Add the closing bracket where the bracketed expression should end:

```mezze
let total = (1 + 2) * 3
let half = total / 2
```
""",
    "P0141" to """# P0141: Too many syntax errors

When a file has more than 50 syntax errors, `mez check` shows the first 50 and then this one, and stops reading the rest of the file. Past that point most errors tend to be knock-on effects of the earlier ones, and a long list would hide the real problems.

There is no small program that shows this: it takes a file with more than 50 syntax errors.

## How to fix

Fix the errors that are listed, starting with the first one, and run `mez check` again to see the rest. Often a single unclosed bracket or misplaced line causes many of them.
""",
    "T0201" to """# T0201: Type mismatch

A value's type does not match the type its context expects: a function argument, a record field, a return value, or one branch of an `if` or `match` against the others.

This is the most common type error. The message names both types: the one that was expected and the one that was found.

Common causes:

- A literal of the wrong kind (`2` where `"2"` is expected, or the other way round).
- Forgetting to wrap a value in a constructor (`5` where `Some { val = 5 }` is expected).
- A polymorphic function whose type variable was already pinned to another type by an earlier use.

## Example

```mezze
let double = { n: Int } -> n * 2
let x = double { n = "two" }
#                    ^^^^^ `n` must be Int, but this is Str
```

## How to fix

Change the value to the type the context expects, or change the parameter's type to match the value. If both sides should work for any type, use a type variable (`'a`) instead of a concrete type.

```mezze
let double = { n: Int } -> n * 2
let x = double { n = 2 }
```
""",
    "T0202" to """# T0202: Record is missing fields

A record literal checked against a closed record type is missing fields that the type requires. A closed record type such as `{ x: Int, y: Int }` lists every field exactly: the value must have all of them.

## Example

```mezze
type Point = { x: Int, y: Int }
let p: Point = { x = 1 }
#              ^^^^^^^^^ missing field `y`
```

## How to fix

Add the missing fields to the literal. If you want a record with only some of the fields, give it a different type, or leave out the annotation.

```mezze
type Point = { x: Int, y: Int }
let p: Point = { x = 1, y = 2 }
```
""",
    "T0203" to """# T0203: Record has extra fields

A record literal checked against a closed record type has fields the type does not list. A closed record type such as `{ x: Int, y: Int }` accepts exactly those fields, no more.

The same code is reported when a call passes a field the function does not take: `dist { x = 1, y = 2, z = 3 }` when `dist` takes `{ x, y }`.

## Example

```mezze
type Point = { x: Int, y: Int }
let p: Point = { x = 1, y = 2, z = 3 }
#                              ^^^^^ extra field `z`
```

## How to fix

Remove the extra fields from the literal, or add them to the type if they belong there.

```mezze
type Point = { x: Int, y: Int }
let p: Point = { x = 1, y = 2 }
```
""",
    "T0204" to """# T0204: Variant constructor has the wrong fields

A variant constructor was given a payload whose fields don't match the ones its declaration lists. A constructor such as `Circle { r: Int }` takes exactly the fields declared for it, by those names.

## Example

```mezze
type Shape = |Circle { r: Int }, Square { s: Int }|
let c = Circle { radius = 5 }
#                ^^^^^^ `Circle` takes `r`, not `radius`
```

## How to fix

Use the field names from the type declaration. If the constructor should take other fields, change the declaration first.

```mezze
type Shape = |Circle { r: Int }, Square { s: Int }|
let c = Circle { r = 5 }
```
""",
    "T0205" to """# T0205: Field not found

A `.field` read names a field the value does not have. The message lists the fields the value does have, and suggests a close match when there is one.

Sometimes the value is not the record you think it is: a variant (match a constructor first to reach its payload), a primitive like `Int` (which has no fields), or a function (call it first, then read the field off the result).

## Example

```mezze
let p = { x = 1, y = 2 }
let z = p.z
#         ^ no field `z` on `{ x: Int, y: Int }`
```

## How to fix

Check the field name for typos, and check that the value has the type you expect.

```mezze
let p = { x = 1, y = 2 }
let z = p.x
```
""",
    "T0206" to """# T0206: Method not found

A `.method { … }` call, or an effect or ability operation like `Audit.record { … }`, names a method that does not exist for the receiver's type. Methods come from an `impl Type where { … }` block or from an ability's `impl Ability for Type`; a method written for one type does not exist on another.

The message says which types the method does exist for, or suggests a close spelling.

## Example

```mezze
type Color = |Red, Green|
type Size = |Small, Large|
impl Color where {
  describe = { it: Color } -> "a color"
}
let s = Small.describe {}
#             ^^^^^^^^ `describe` exists for Color, not for Size
```

## How to fix

Call the method on a value of a type it exists for, or add it for this type with its own `impl` block. If the method comes from an ability, make sure the ability is imported with `use`.

```mezze
type Color = |Red, Green|
type Size = |Small, Large|
impl Color where {
  describe = { it: Color } -> "a color"
}
impl Size where {
  describe = { it: Size } -> "a size"
}
let s = Small.describe {}
```
""",
    "T0207" to """# T0207: Infinite type

Type inference needed a type that contains itself. In the example, `f` is called with a record holding `f`, so the type of `f` would have to be a function taking a record that contains the type of `f`, and so on forever. No type can be written out that way.

Mezze allows recursive types only through a named `type` declaration, which gives the cycle a name to stop at.

## Example

```mezze
let call_self = { f } -> f { f = f }
#                        ^^^^^^^^^^^ `f`'s type would have to contain itself
```

## How to fix

Give the recursive shape a name with a `type` declaration and annotate the parameter with it.

```mezze
type Callback = { run: { me: Callback } -> Int }
let call_self = { cb: Callback } -> cb.run { me = cb }
```
""",
    "T0208" to """# T0208: Literal pattern where a variant constructor was expected

This code was meant for a `match` arm that uses a literal value (a number or a string) to match a value of a
variant type, where only constructors can match.

The current checker does not emit this code: the same mistake is reported as T0201, with the message
"Cannot match variant type ... with a literal pattern". If you see this code, your compiler is older than this
documentation; match variant values by their constructors (`Red -> ...`), or use `_` for the rest.
""",
    "T0209" to """# T0209: An ability, effect or performer used as a value

Abilities, effects and performers are not values. An effect's operation is performed through the EFFECT's
name, `Log.log { ... }`, and a performer such as `Console` handles it where the call runs under
`perform Console in ...`. Calling an operation through the performer's name, `Console.log { ... }`, is
refused.

The same code covers an ability or effect operation read as a value in a way that cannot be turned into a
function.

## Example

```mezze
use std::effects::log::{ Console }
let f = {} -> Console.log { level = Info, msg = "hi" }
# ^^^ `Console` is a performer, not a value
```

## How to fix

Perform the operation through its effect, and install the performer around it with `perform`.

```mezze
use std::effects::log::{ Log, Console }
let f = {} -> perform Console in Log.log { level = Info, msg = "hi" }
```
""",
    "T0210" to """# T0210: Annotation and body disagree

A binding has a type annotation, and its body has a different type. The annotation is the contract: the body must produce exactly that type.

This includes function annotations: `let double: { n: Int } -> Int = { n } -> "x"` is refused because the body returns `Str`.

## Example

```mezze
let n: Int = "hello"
#            ^^^^^^^ annotated as Int but the body is Str
```

## How to fix

Change the body to produce the annotated type, or change the annotation to the body's type. If the annotation is too strict (a concrete type where a type variable is meant), generalise it.

```mezze
let n: Str = "hello"
```
""",
    "T0211" to """# T0211: Callback parameter names don't match

A lambda passed as a callback names parameters that the caller does not pass. In Mezze a function takes one record, and a lambda's parameter list `{ acc, i }` destructures that record by field name. So the names must be the fields the caller passes: here `seq::fold` calls `f` with `{ acc, x }`, and there is no `i`.

The field names come from the function's signature, so the stdlib author's choice (`x`, `acc`, …) is part of the API. The message shows the expected names.

## Example

```mezze
use std::collections::seq
let total = seq::fold { xs = [1, 2, 3], init = 0, f = { acc, i } -> acc + i }
#                                                     ^^^^^^^^^^ `fold` passes `{ acc, x }`, not `{ acc, i }`
```

## How to fix

Rename the lambda's parameters to the field names the caller passes (hover the function, or read the message, to see them).

```mezze
use std::collections::seq
let total = seq::fold { xs = [1, 2, 3], init = 0, f = { acc, x } -> acc + x }
```
""",
    "T0212" to """# T0212: `Name.( ... )` used on something that is not a newtype

The `Name.(value)` syntax wraps a value in a newtype, and the same form in a pattern unwraps it. It works only
for names declared with `newtype`. Here the name is something else: a record or variant type, an ability, an
effect, a primitive, or a name that does not exist.

A record type alias needs no wrapping at all: a record with the right fields already has that type.

## Example

```mezze
type Point = { x: Int, y: Int }
let p = Point.({ x = 1, y = 2 })
# ^^^ `Point` is a record type, not a newtype
```

## How to fix

Build the value the way its kind is built. For a record type, write the record and annotate the binding if you
want the name to show.

```mezze
type Point = { x: Int, y: Int }
let p: Point = { x = 1, y = 2 }
```
""",
    "T0213" to """# T0213: Unknown type name

An uppercase name used as a type must refer to something: a `type` or `newtype` declared in the module, one
brought in with `use`, or a built-in like `Int`, `Str` or `Option`. This name refers to none of them.

The usual causes are a typo, a missing `use`, or a type that was renamed. When a close spelling exists, the
error suggests it.

## Example

```mezze
type Widget = { id: Int }
let make: {} -> Widgit = {} -> { id = 1 }
# ^^^ `Widgit` is not a type; `Widget` is
```

## How to fix

Fix the spelling, declare the type, or import it with `use module::{ Name }`.

```mezze
type Widget = { id: Int }
let make: {} -> Widget = {} -> { id = 1 }
```
""",
    "T0214" to """# T0214: The typechecker hit its depth limit

The typechecker recursed further than any real program needs and stopped instead of risking a stack overflow.
It is a safety backstop: the checker is guaranteed to stop with this error rather than crash or hang the
compiler, editor or playground.

It almost always means a pathological type: a deeply nested or self-referential shape that expands without
bound. Simplify the type, split it into named aliases, or look for an unintended recursive definition. If the
program is ordinary and still hits this, it is a compiler bug: please report it together with the program
(`--verbose` shows the trace).
""",
    "T0215" to """# T0215: Nothing decides which implementation to use

An ability operation with no `it` receiver, like `Blank.blank {}`, chooses its implementation by the type it
PRODUCES. When nothing around the call fixes that type (it is not annotated, returned, or used at a known
type), no implementation can be picked, and no caller could supply one either.

Using the value through something that works for every type, such as `to_dbg`, does not fix it.

## Example

```mezze
ability Blank for 'a where { blank: {} -> 'a }
impl Blank for Int where { blank = {} -> 0 }
let label: {} -> Str = {} -> do
  let start = Blank.blank {}
# ^^^ which type's `blank` is this?
  start.to_dbg {}
```

## How to fix

Say what the call produces, for example with an annotation on the binding.

```mezze
ability Blank for 'a where { blank: {} -> 'a }
impl Blank for Int where { blank = {} -> 0 }
let label: {} -> Str = {} -> do
  let start: Int = Blank.blank {}
  start.to_dbg {}
```
""",
    "T0216" to """# T0216: A call cannot choose between implementations

An ability call picks its implementation from the types involved. Here that choice cannot be made: most often
an operation with no `it` receiver, called as `Ability.op { ... }` on an ability over more than one type. A
receiver-less call chooses its impl by one type alone, and an ability like `Convert 'b for 'a` has two.

The same code is reported when two impls of equal priority both apply and the receiver's type does not decide
between them.

## Example

```mezze
ability Convert 'b for 'a where {
  convert: { v: 'a } -> 'b
}
impl Convert Str for Int where {
  convert = { v } -> "a number"
}
let s: Str = Convert.convert { v = 5 }
# ^^^ nothing says which `'a` this converts from
```

## How to fix

Give the operation an `it` parameter and call it on a value, so the receiver's type chooses the impl.

```mezze
ability Convert 'b for 'a where {
  convert: { it: 'a } -> 'b
}
impl Convert Str for Int where {
  convert = { it } -> "a number"
}
let s: Str = 5.convert {}
```
""",
    "T0217" to """# T0217: A polyglot foreign handle used as a Mezze structure

A foreign handle from a polyglot guest language (Python, JavaScript, ...) is an opaque reference, not a Mezze
`Result`, record, variant, function or primitive. Declaring that something yields such a handle as, say,
`Result ... InteropError` would be a lie the runtime could not keep: a `match ... is Ok/Err` would find no tag.

The current checker does not raise this code. Cross the boundary explicitly instead:
`std::polyglot::core::lift` turns a handle into a real `Result`, and coercions such as `.as_int {}` or
`.str {}` turn it into a concrete value.
""",
    "T0218" to """# T0218: A native call with no declared type

A `__native_*` call runs host code the type checker cannot see, so its type must be written down: a typed
wrapper such as `let structural_hash: { it: 'a } -> Int = { it } -> __native_structural_hash { it = it }` that passes its parameters
straight through, or an operation whose declared signature is the native's. A native typed only by how its
result is used (a field read off it, an operator applied to it) has a type nothing checks against what the
host actually returns.

Natives are available only inside the standard library, so ordinary programs never see this code. If you are
working on the standard library and hit it, add the typed wrapper.
""",
    "T0219" to """# T0219: A type alias for a function carries an effect row

A `type` or `newtype` that names a function type describes a SHAPE, and may not carry an effect row. Which
effects a particular function of that shape performs belongs where the function is used, so a reader sees it
there. An effect hidden in the alias is invisible at the use site, and an open row `<...>` would quietly let
every use accept any effectful function.

A record FIELD holding an effectful callback is different: the arrow belongs to the field, and is allowed.

## Example

```mezze
effect Log where { log: { msg: Str } -> {} }
type Action = {} -> Int <Log>
# ^^^ `<Log>` does not belong in the alias
```

## How to fix

Drop the row from the alias and write it where the alias is used, for example after the name at a binding:
`let tick: Action <Log> = ...`.

```mezze
effect Log where { log: { msg: Str } -> {} }
type Action = {} -> Int
let tick: Action <Log> = {} -> do
  Log.log { msg = "tick" }
  1
```
""",
    "T0220" to """# T0220: A record spreads more than one source

A record may spread at most one other record. A spread `{ ...p, x = 1 }` means "`p`, with these changes": the
result keeps `p`'s type name and any fields of `p` you cannot see. With two sources, `{ ...p, ...q }`, there is
no single answer to whose name the result carries or whose hidden fields it keeps, and merging the two would add
fields to each, which a spread may never do.

`{ ...p }` alone, or one spread plus fields you write out, is fine.

## Example

```mezze
let name = { first = "Ada" }
let age = { years = 36 }
let person = { ...name, ...age }
# ^^^ spreads both `name` and `age`
```

## How to fix

Spread at most one record and write out the fields you want from the other, or build the record from named
fields entirely.

```mezze
let name = { first = "Ada" }
let age = { years = 36 }
let person = { first = name.first, years = age.years }
```
""",
    "T0301" to """# T0301: A type variable no parameter introduces

Every type variable in a `type` declaration must be one of its parameters, written after the name:
`type Pair 'a = ...`. Otherwise nothing says what `'a` is when the type is used. The same rule holds for ability
operations, whose variables must come from the ability, an associated type, or a `with` constraint.

## Example

```mezze
type Pair = { first: 'a, second: 'a }
# ^^^ `'a` is not a parameter of `Pair`
```

## How to fix

Add the variable as a parameter of the type.

```mezze
type Pair 'a = { first: 'a, second: 'a }
```
""",
    "T0302" to """# T0302: Calling something that is not a function

This code describes calling a value that is not a function, such as `5 { x = 1 }`.

The current checker reports that situation as a type mismatch (T0201) instead, so T0302 is not emitted. If you
meet it, check that the expression before `{ ... }` really is a function.
""",
    "T0303" to """# T0303: Reading a field an open record type does not list

A `...` in a record type stands for fields that exist but that you cannot see. In a parameter
`{ person: { name: Str, ... } }`, the function knows only that `name` is there; the caller may pass more, but
which ones is not known, so the function may read only the fields it lists.

## Example

```mezze
let greet = { person: { name: Str, ... } } -> "${'$'}(person.name) from ${'$'}(person.city)"
# ^^^ `city` is not among the fields the type lists
```

## How to fix

List the field in the type (callers must then provide it), or read only the fields that are listed.

```mezze
let greet = { person: { name: Str, city: Str, ... } } -> "${'$'}(person.name) from ${'$'}(person.city)"
```
""",
    "T0304" to """# T0304: A record lists the same field twice

A record literal names each field once. `{ x = 1, y = 2, x = 3 }` gives `x` two values, and there is no
sensible answer to which one the record should hold, so Mezze refuses it instead of quietly keeping the last.

This usually comes from a copy-paste slip or a typo in a field name.

## Example

```mezze
let point = { x = 1, y = 2, x = 3 }
# ^^^ `x` appears twice
```

## How to fix

Remove the duplicate, or rename it to the field you meant.

```mezze
let point = { x = 1, y = 2, z = 3 }
```
""",
    "T0305" to """# T0305: A lambda names the same parameter twice

A lambda's parameter list destructures the record it is called with, field by field, so each name can appear
only once. `{ a, a } -> ...` would read the field `a` twice and bind it to the same name, which is never what
was meant.

Most often the second name was supposed to be a different field.

## Example

```mezze
let add = { a, a } -> a + a
# ^^^ `a` is a parameter twice
```

## How to fix

Give each parameter its own name, matching the fields the caller passes.

```mezze
let add = { a, b } -> a + b
```
""",
    "T0306" to """# T0306: A `let` reuses a name already bound in the same function

Inside one function, a `let` may not take a name that is already bound there: a parameter of the enclosing
lambda, or a name an earlier `let` in the same `do` block introduced. Writing `let n = n * 2` does not update
`n`, it hides the old value behind a new one, and every later use silently sees the new one.

Shadowing a name from an OUTER scope, such as a top-level `let` or a parameter of an enclosing function, is
still allowed. Only a clash within the same function is refused.

## Example

```mezze
let double = { n: Int } -> do
  let n = n * 2
# ^^^ `n` is already the parameter
  n
```

## How to fix

Give the new value its own name.

```mezze
let double = { n: Int } -> do
  let twice = n * 2
  twice
```
""",
    "T0401" to """# T0401: An operator whose standard ability is hidden

Each operator is an operation of a standard ability: `+` is `NumAdd.add`, `==` is `Eq.eq`, and so on. The
prelude brings these into every module. Declaring an ability with the same name in your module hides the
standard one, and then the operator has nothing to call.

## Example

```mezze
ability NumAdd for 'a where {
  plus: { it: 'a, r: 'a } -> 'a
}
# ^^^ this `NumAdd` hides the standard one that `+` uses
let n = 1 + 2
```

## How to fix

Give your ability a name of its own.

```mezze
ability Plus for 'a where {
  plus: { it: 'a, r: 'a } -> 'a
}
let n = 1 + 2
```
""",
    "T0402" to """# T0402: `@` used outside a pipe

`@` stands for the value flowing through a pipe: in `x |> f { arg = @ }` it is `x`. A pipe is rewritten into an
ordinary call before the program is typed, so an `@` that is not on the right-hand side of a `|>` has no value
to stand for.

## Example

```mezze
let n = @ + 1
# ^^^ there is no pipe, so `@` means nothing here
```

## How to fix

Put the expression on the right of a `|>`, or use the value directly instead of `@`.

```mezze
let inc = { x: Int } -> x + 1
let n = 5 |> inc { x = @ }
```
""",
    "V0401" to """# V0401: Ability not defined

A `with Ability 'a` constraint, an `impl Ability for Type` block or an operation's signature names an ability that is not declared in this module and not imported. The message suggests close spellings of abilities that are in scope.

## Example

```mezze
ability Describe for 'a where { describe: { it: 'a } -> Str }
let show: { it: 'a } with Describ 'a -> Str = { it } -> it.describe {}
#                         ^^^^^^^ no ability `Describ` (did you mean `Describe`?)
```

## How to fix

Fix the spelling, declare the ability with `ability Name for 'a where { … }`, or import it from the module that declares it with `use module::{ Name }`.

```mezze
ability Describe for 'a where { describe: { it: 'a } -> Str }
let show: { it: 'a } with Describe 'a -> Str = { it } -> it.describe {}
```
""",
    "V0402" to """# V0402: Ability not implemented for this type

A use needs an ability for a type that has no implementation of it. Here `describe` comes from the `Describe` ability, which is implemented for `Color` but not for `Int`. Operators work the same way: `a > b` needs `Ord` for the type of `a`.

The message lists the types that do have an implementation.

## Example

```mezze
ability Describe for 'a where { describe: { it: 'a } -> Str }
type Color = |Red, Green|
impl Describe for Color where {
  describe = { it } -> "a color"
}
let a = Red.describe {}
let b = 5.describe {}
#       ^ Int does not implement Describe
```

## How to fix

Add an `impl Ability for Type` block for the type (or import the module that has one), or call it on a type that already has the implementation.

```mezze
ability Describe for 'a where { describe: { it: 'a } -> Str }
type Color = |Red, Green|
impl Describe for Color where {
  describe = { it } -> "a color"
}
impl Describe for Int where {
  describe = { it } -> "a number"
}
let a = Red.describe {}
let b = 5.describe {}
```
""",
    "V0403" to """# V0403: An ability is declared twice

Each ability name may be declared only once in a module. Two declarations of the same name would make every
`impl` and every call of it ambiguous about which ability is meant.

This usually happens when a second ability was started by copying the first and its name was never changed.

## Example

```mezze
ability Describe for 'a where { describe: { it: 'a } -> Str }
ability Describe for 'a where { summary: { it: 'a } -> Str }
# ^^^ `Describe` is already declared above
```

## How to fix

Rename one of the abilities, or merge their operations into one declaration.

```mezze
ability Describe for 'a where { describe: { it: 'a } -> Str }
ability Summarize for 'a where { summary: { it: 'a } -> Str }
```
""",
    "V0404" to """# V0404: An impl is missing an operation

An `impl Ability for Type` promises every operation the ability declares. A call of a missing operation would
have nothing to run, so the impl is refused until all of them are there.

## Example

```mezze
type Color = |Red, Green|
ability Describe for 'a where {
  describe: { it: 'a } -> Str,
  short: { it: 'a } -> Str
}
impl Describe for Color where {
  describe = { it } -> "a color"
}
# ^^^ `short` is declared by `Describe` but not implemented
```

## How to fix

Add the missing operation to the impl (or remove it from the ability if no type should need it).

```mezze
type Color = |Red, Green|
ability Describe for 'a where {
  describe: { it: 'a } -> Str,
  short: { it: 'a } -> Str
}
impl Describe for Color where {
  describe = { it } -> "a color",
  short = { it } -> "c"
}
```
""",
    "V0405" to """# V0405: An impl defines an operation the ability does not have

An impl may define only the operations its ability declares. An extra one could never be reached through the
ability, so it is almost always a typo or an operation that was meant for a different ability.

If the method is useful on its own, put it in an inherent impl (`impl Type where { ... }`) instead.

## Example

```mezze
type Color = |Red, Green|
ability Describe for 'a where {
  describe: { it: 'a } -> Str
}
impl Describe for Color where {
  describe = { it } -> "a color",
  short = { it } -> "c"
# ^^^ `Describe` has no operation `short`
}
```

## How to fix

Remove the extra operation, add it to the ability declaration, or move it to an inherent impl.

```mezze
type Color = |Red, Green|
ability Describe for 'a where {
  describe: { it: 'a } -> Str
}
impl Describe for Color where {
  describe = { it } -> "a color"
}
```
""",
    "V0406" to """# V0406: An impl in a module that owns neither the ability nor the type (orphan impl)

An impl must live in the module that declares the ability, or in a module that declares the type it is for.
Otherwise two unrelated modules could each give the same type a different meaning for the same ability, and
which one a program got would depend on what it happened to import.

The same holds for inherent methods: only the module that owns `Int` can add methods to `Int`.

## Example

```mezze
impl Int where {
# ^^^ `Int` belongs to `std::int`, not this module
  double = { it: Int } -> it * 2
}
```

## How to fix

Move the impl to the module that owns the ability or the type, or declare an ability of your own here and
implement it for the type.

```mezze
ability Doubling for 'a where {
  double: { it: 'a } -> 'a
}
impl Doubling for Int where {
  double = { it } -> it * 2
}
```
""",
    "V0407" to """# V0407: The same ability is implemented twice for one type

A type may have only one implementation of a given ability. With two, every call of an operation on that type
would have two candidates and no way to choose.

The same code is reported when you implement an ability the compiler already derives for every type, such as
`Inspect` or `Hash` for a newtype.

## Example

```mezze
type Color = |Red, Green|
ability Describe for 'a where {
  describe: { it: 'a } -> Str
}
impl Describe for Color where {
  describe = { it } -> "a color"
}
impl Describe for Color where {
# ^^^ `Describe` is already implemented for `Color` above
  describe = { it } -> "colour"
}
```

## How to fix

Keep one implementation and delete the other.

```mezze
type Color = |Red, Green|
ability Describe for 'a where {
  describe: { it: 'a } -> Str
}
impl Describe for Color where {
  describe = { it } -> "a color"
}
```
""",
    "V0408" to """# V0408: No implementation for a written constraint

A type annotation asks for an ability at a concrete type, as in `with Describe Int`, and no implementation of that ability for that type is in scope. A constraint written with concrete types is checked as soon as the annotation is read, so it is reported here rather than at a call.

(A constraint over a type variable, `with Describe 'a`, is checked at each call instead, and a missing implementation there is V0402.)

## Example

```mezze
ability Describe for 'a where { describe: { it: 'a } -> Str }
let show: { it: Int } with Describe Int -> Str = { it } -> it.describe {}
#                          ^^^^^^^^^^^^ nothing implements Describe for Int
```

## How to fix

Add the missing `impl Ability for Type` block, or import the module that has it. If the constraint isn't needed, remove it from the annotation.

```mezze
ability Describe for 'a where { describe: { it: 'a } -> Str }
impl Describe for Int where {
  describe = { it } -> "a number"
}
let show: { it: Int } with Describe Int -> Str = { it } -> it.describe {}
```
""",
    "V0409" to """# V0409: An ability used as a value

Abilities are type-level: they say which operations a type supports, and are not values you can store or pass.
Writing an ability's bare name where a value is expected, as in `let c = Eq`, is a mistake; call one of its
operations instead, `x.eq { r = y }` or `Eq.eq { it = x, r = y }`.

The checker raises V0409 only for a variant type whose constructor has a built-in ability's name, and such a
constructor is already refused when it is declared (V0701). A bare ability name in an expression is reported as
V0702 with the message "Ability '...' cannot be used as a value". So V0409 is not reached by any program today.
""",
    "V0410" to """# V0410: A constraint on a whole ability

Constraints belong on individual operations (`op: { it: 'a } with Show 'a -> Str`), not on the ability
(`ability A for 'a with B 'a where ...`).

This code was the typechecker's report for that mistake. The parser now catches both spellings first and
reports P0119 with a worked example, so V0410 is no longer emitted. Move the constraint onto each operation that
needs it.
""",
    "V0411" to """# V0411: A polymorphic effect in an ability operation

This code was meant for ability operations whose effect row is polymorphic in a way an ability cannot express.

Nothing in the current compiler raises it: effect rows on ability operations are checked against impls by V0421
instead, and `<...>` on an operation is allowed (each impl may then choose its effects). If you see V0411, your
compiler is older than this documentation.
""",
    "V0412" to """# V0412: An ability operation carries the performed marker `<*>`

An ability operation's signature says which effects the operation PERFORMS. The `<*>` marker says the opposite,
that effects are already handled, and it only makes sense at a call site under `perform`. In an ability
declaration it has no meaning.

## Example

```mezze
type Color = |Red, Green|
ability Describe for 'a where {
  describe: { it: 'a } -> Str <*>
# ^^^ `<*>` is not allowed in an ability's signature
}
```

## How to fix

Remove `<*>`. If the operation performs effects, name them: `-> Str <Log>`.

```mezze
type Color = |Red, Green|
ability Describe for 'a where {
  describe: { it: 'a } -> Str
}
```
""",
    "V0413" to """# V0413: An impl does not bind the ability's associated type

An ability may declare associated types with `having`, such as `'item` for a container. Every impl must say
what each one is for its type, with `impl Ability for Type having 'item = Int where { ... }`; without it, the
type of every operation that mentions `'item` would be unknown.

## Example

```mezze
ability Container for 'a having 'item where {
  first: { it: 'a } -> 'item
}
type Box = { v: Int }
impl Container for Box where {
# ^^^ `Container` needs `having 'item = ...`
  first = { it } -> it.v
}
```

## How to fix

Add a `having` clause binding every associated type the ability declares.

```mezze
ability Container for 'a having 'item where {
  first: { it: 'a } -> 'item
}
type Box = { v: Int }
impl Container for Box having 'item = Int where {
  first = { it } -> it.v
}
```
""",
    "V0414" to """# V0414: An impl binds an associated type the ability does not declare

A `having` clause on an impl binds the associated types its ability declares, and nothing else. A binding the
ability does not mention is never used by any of its operations, which usually means the impl was written
against a different version of the ability, or the name is misspelled.

## Example

```mezze
type Color = |Red, Green|
ability Describe for 'a where {
  describe: { it: 'a } -> Str
}
impl Describe for Color having 'out = Str where {
# ^^^ `Describe` declares no associated type `'out`
  describe = { it } -> "a color"
}
```

## How to fix

Remove the binding, or add the associated type to the ability declaration with `having`.

```mezze
type Color = |Red, Green|
ability Describe for 'a where {
  describe: { it: 'a } -> Str
}
impl Describe for Color where {
  describe = { it } -> "a color"
}
```
""",
    "V0415" to """# V0415: An impl operation is not a function

Every operation in an impl must be a function, written as a lambda whose parameters match the ability's
signature. A plain value cannot be called with the arguments the ability passes, even when the operation
ignores them.

## Example

```mezze
type Color = |Red, Green|
ability Describe for 'a where {
  describe: { it: 'a } -> Str
}
impl Describe for Color where {
  describe = "a color"
# ^^^ a string, not a function
}
```

## How to fix

Write the operation as a lambda taking the ability's parameters.

```mezze
type Color = |Red, Green|
ability Describe for 'a where {
  describe: { it: 'a } -> Str
}
impl Describe for Color where {
  describe = { it } -> "a color"
}
```
""",
    "V0416" to """# V0416: An ability operation does not take a record of parameters

In Mezze every function takes one record of named parameters, and ability operations are no exception: the
value an operation is called on is the parameter named `it`. A bare type before the arrow, like `'a -> Str`,
has no names to match arguments by, so it is refused.

## Example

```mezze
type Color = |Red, Green|
ability Describe for 'a where {
  describe: 'a -> Str
# ^^^ needs `{ it: 'a }`
}
impl Describe for Color where {
  describe = { it } -> "a color"
}
```

## How to fix

Write the parameters as a record, with the receiver as `it`.

```mezze
type Color = |Red, Green|
ability Describe for 'a where {
  describe: { it: 'a } -> Str
}
impl Describe for Color where {
  describe = { it } -> "a color"
}
```
""",
    "V0417" to """# V0417: An impl's signature uses a type variable the impl does not bind

An impl is for one concrete type, so the signatures written on its operations must use concrete types too
(or variables the impl header or the ability operation itself introduces). A fresh variable like `'b` in
`impl Describe for Color` claims the operation works for any type, which is not what this impl provides.

## Example

```mezze
type Color = |Red, Green|
ability Describe for 'a where {
  describe: { it: 'a } -> Str
}
impl Describe for Color where {
  describe: { it: 'b } -> Str = { it } -> "a color"
# ^^^ `'b` is not bound; this impl is for `Color`
}
```

## How to fix

Replace the type variable with the impl's type, or leave the signature off and let it be inferred from the
ability.

```mezze
type Color = |Red, Green|
ability Describe for 'a where {
  describe: { it: 'a } -> Str
}
impl Describe for Color where {
  describe: { it: Color } -> Str = { it } -> "a color"
}
```
""",
    "V0418" to """# V0418: An inherent impl for a type that does not exist

An inherent impl, `impl Type where { ... }`, adds methods to a type declared in this module. The type named here
is not declared, so there is nothing to attach the methods to. Usually it is a typo, or the `type` declaration
is missing.

## Example

```mezze
impl Gadget where {
# ^^^ no type `Gadget` is declared
  name = { it: Gadget } -> "gadget"
}
```

## How to fix

Declare the type (or fix the name) before implementing methods on it.

```mezze
type Gadget = { id: Int }
impl Gadget where {
  name = { it: Gadget } -> "gadget"
}
```
""",
    "V0419" to """# V0419: A method has the same name as a field of the record

For a record type, `value.name` already reads a field. A method with the same name as a field would make
`value.total` mean two different things, so an impl may not define one.

## Example

```mezze
type Order = { total: Int, tax: Int }
impl Order where {
  total = { it: Order } -> it.total + it.tax
# ^^^ `Order` already has a field `total`
}
```

## How to fix

Rename the method (or the field).

```mezze
type Order = { total: Int, tax: Int }
impl Order where {
  grand_total = { it: Order } -> it.total + it.tax
}
```
""",
    "V0420" to """# V0420: An ability method that could never run

Some method names on a type are already answered by something that takes precedence over an ability impl.
If the type has an inherent method of the same name, `value.total {}` always calls that one; and the names of
the built-in operators (`add`, `sub`, `eq`, `lt`, ...) compile straight to the operator. An impl method with
such a name would be silently shadowed and never run, so it is refused.

## Example

```mezze
type Money = { cents: Int }
impl Money where {
  total = { it: Money } -> it.cents
}
ability Summary for 'a where {
  total: { it: 'a } -> Int
}
impl Summary for Money where {
  total = { it } -> it.cents
# ^^^ `Money` already has an inherent method `total`
}
```

## How to fix

Rename the ability's operation (or the inherent method) so the two do not collide.

```mezze
type Money = { cents: Int }
impl Money where {
  total = { it: Money } -> it.cents
}
ability Summary for 'a where {
  amount: { it: 'a } -> Int
}
impl Summary for Money where {
  amount = { it } -> it.cents
}
```
""",
    "V0421" to """# V0421: An impl performs effects its ability operation does not allow

An ability operation's signature is a contract on effects as well as types. A pure operation (no effect
annotation) promises callers it performs nothing, so every impl of it must be pure too. If the operation
declares `<Log>`, impls must perform exactly that; `<Log, ...>` lets impls add more; only `<...>` lets each impl
choose freely.

Otherwise a caller could run an effect through an ability call that its own signature never mentioned.

## Example

```mezze
use std::effects::log::{ Log }
type Color = |Red, Green|
ability Describe for 'a where {
  describe: { it: 'a } -> Str
}
impl Describe for Color where {
  describe = { it } -> do
    Log.log { level = Info, msg = "describing" }
# ^^^ `describe` is declared pure but this impl performs `Log`
    "a color"
}
```

## How to fix

Declare the effect on the ability operation, or remove the effectful call from the impl.

```mezze
use std::effects::log::{ Log }
type Color = |Red, Green|
ability Describe for 'a where {
  describe: { it: 'a } -> Str <Log>
}
impl Describe for Color where {
  describe = { it } -> do
    Log.log { level = Info, msg = "describing" }
    "a color"
}
```
""",
    "V0422" to """# V0422: An inherent method takes the name of a derived operation

Two abilities are derived for every type: `Inspect` (`to_dbg`) and `Hash` (`hash`). They are always in scope,
so an inherent method with one of those names would not add a method, it would silently replace the derived one,
and the operator and the ability would stop agreeing. That is refused.

Implementing the ability instead does not work either: the derived impl already exists, so that is a duplicate
(V0407). `to_dbg` and `hash` always show what the compiler derives.

## Example

```mezze
newtype Secret = Int
impl Secret where {
  to_dbg = { it: Secret } -> "<hidden>"
# ^^^ `to_dbg` is derived for every type
}
```

## How to fix

Give the method a name of its own.

```mezze
newtype Secret = Int
impl Secret where {
  redacted = { it: Secret } -> "<hidden>"
}
```
""",
    "V0423" to """# V0423: An impl operation binds a parameter the ability does not declare

Arguments in Mezze are records matched by NAME. An impl operation must use the parameter names its ability
declares; a different name is a field that is never passed. The operation would then be partially applied
instead of returning its declared type.

For an operation called on a value, the receiver is always `it`.

## Example

```mezze
type Color = |Red, Green|
ability Describe for 'a where {
  describe: { it: 'a } -> Str
}
impl Describe for Color where {
  describe = { color } -> "a color"
# ^^^ `Describe.describe` takes `it`, not `color`
}
```

## How to fix

Rename the parameter to the one the ability declares.

```mezze
type Color = |Red, Green|
ability Describe for 'a where {
  describe: { it: 'a } -> Str
}
impl Describe for Color where {
  describe = { it } -> "a color"
}
```
""",
    "V0424" to """# V0424: Method-call syntax on an operation that takes no receiver

`value.op {}` passes `value` as the operation's `it` parameter. An operation that declares no `it`, like
`make: {} -> 'a`, has nowhere to put it: the value before the dot would only pick the impl and then be thrown
away, which is a type annotation in disguise.

## Example

```mezze
type Color = |Red, Green|
ability Make for 'a where {
  make: {} -> 'a
}
impl Make for Color where {
  make = {} -> Red
}
let c: Color = Red.make {}
# ^^^ `make` declares no `it`, so `Red` has nowhere to go
```

## How to fix

Call the operation on the ability, `Make.make {}`, and let the expected type choose the impl.

```mezze
type Color = |Red, Green|
ability Make for 'a where {
  make: {} -> 'a
}
impl Make for Color where {
  make = {} -> Red
}
let c: Color = Make.make {}
```
""",
    "V0425" to """# V0425: `Eq` written without a `Hash`

Every type gets a structural `Eq` and `Hash` derived for it, and the two agree. Writing your own `Eq` changes what
"equal" means, but the derived `Hash` still hashes the structure — so two values your `Eq` calls equal can hash
apart, and a `Map` or `Set` keeps both. `Eq` and `Hash` are one decision: write both, or neither.

## Example

```mezze
use std::abilities::compare::{ Eq }
newtype P = Int
impl Eq for P where {
# ^^^ a custom `Eq`, and no `Hash` beside it
  eq = { it, r } -> match it is
    P.(a) -> match r is
      P.(b) -> a % 10 == b % 10,
  neq = { it, r } -> match it is
    P.(a) -> match r is
      P.(b) -> a % 10 != b % 10
}
```

## How to fix

Write a `Hash` whose `hash` agrees with the `Eq`: values that are equal must hash the same.

```mezze
use std::abilities::compare::{ Eq, Hash }
newtype P = Int
impl Eq for P where {
  eq = { it, r } -> match it is
    P.(a) -> match r is
      P.(b) -> a % 10 == b % 10,
  neq = { it, r } -> match it is
    P.(a) -> match r is
      P.(b) -> a % 10 != b % 10
}
impl Hash for P where {
  hash = { it } -> match it is
    P.(a) -> a % 10
}
```
""",
    "V0501" to """# V0501: Effect not handled in a scheduler hook

A performer's `stall_after` hook performs an effect. The hook is called by the task scheduler, outside the code that installed the performer with `perform … in`, so nothing is there to handle the effect. (`on_stall` and `run_body` may perform: what they perform, the perform site handles.)

(An effect left unhandled by a program's entry point is V0514.)

## Example

```mezze
use std::effects::log::{ println }
use std::datetime::{ Duration, duration_seconds }
effect Tick where { tick: {} -> Int <Tick> }
impl Tick for Fair where {
  initialize_scope = {} -> {},
  finalize_scope = {} -> {},
  tick = {} -> 1,
  stall_after = {} -> do
    println { msg = "asked how long a stall is" }
#   ^^^^^^^ performs Log, and nothing handles it where the scheduler calls `stall_after`
    duration_seconds { n = 10 }
}
```

## How to fix

Handle the effect inside the hook with its own `perform <Performer> in …`.

```mezze
use std::effects::log::{ Console, println }
use std::datetime::{ Duration, duration_seconds }
effect Tick where { tick: {} -> Int <Tick> }
impl Tick for Fair where {
  initialize_scope = {} -> {},
  finalize_scope = {} -> {},
  tick = {} -> 1,
  stall_after = {} -> do
    perform Console in println { msg = "asked how long a stall is" }
    duration_seconds { n = 10 }
}
```
""",
    "V0502" to """# V0502: Effect performed at the top level

The top level of a module is for definitions. A top-level `let` is computed when the module loads, and at that moment
there is no `perform` around it to handle an effect, so a top-level value may not perform one.

Calling an effect operation (or a function whose type says it performs an effect) directly in a top-level `let`
is the usual way to hit this. Effectful code has to live inside a function, which runs later, under whatever
`perform` its caller installs.

## Example

```mezze
effect Log where {
  info: { msg: Str } -> {} <Log>
}

let greeting = Log.info { msg = "hello" }
# ^^^ performs `Log` while the module loads
```

## How to fix

Turn the value into a function, and call it from code that handles the effect (your entry point, under
`perform <Performer> in …`).

```mezze
effect Log where {
  info: { msg: Str } -> {} <Log>
}

let greeting = {} -> Log.info { msg = "hello" }
```
""",
    "V0503" to """# V0503: `cont.resume` or `cont.abort` is not the last thing an operation does

Inside a performer's operation, `cont.resume { val = X }` hands `X` back to the code that performed the operation,
and `cont.abort { val = X }` ends the whole `perform` block with `X`. Both must be the LAST thing the operation's
body does, and neither they nor `cont` itself can be stored or passed around as values.

The reason is that `cont.resume` does not jump anywhere: the body carries on after it. Work written after it would
run BEFORE the resumed code, a second `cont.resume` would replace the first value rather than run the rest twice,
and anything after `cont.abort` could never run. Using its result in arithmetic (`cont.resume { … } + 1`) is the
same mistake. One call per `match` or `if` arm is fine — each arm is its own tail. `cont.park` is not restricted.

## Example

```mezze
effect Ask where {
  ask: {} -> Int <Ask>
}

impl Ask for Answer where {
  ask = {} -> cont.resume { val = 1 } + 1
}
# ^^^ the result of `cont.resume` is used as a value
```

## How to fix

Compute the value first, then finish with a single `cont.resume` (or just end the body with the value, which
resumes with it).

```mezze
effect Ask where {
  ask: {} -> Int <Ask>
}

impl Ask for Answer where {
  ask = {} -> cont.resume { val = 1 + 1 }
}
```
""",
    "V0504" to """# V0504: Effect conflict (an operation requires its own effect, or `Mut` mixed with other effects)

A performer HANDLES its effect, so the type written on one of its operations may not list that same effect in its
row. `ask: {} -> Int <Ask>` on a performer of `Ask` says "answering `Ask` performs `Ask`", which would hand the
operation back to be handled again. (The body may still call the effect's operations when it means to — only the
written annotation is refused.)

The same code also covers the hermetic `Mut` effect: a function that performs `Mut` must perform nothing else, and
cannot be passed where a function performing other effects is expected. Handle `Mut` inside the function
(`perform LocalMut in …`), or keep the mutation apart from the other effects.

## Example

```mezze
effect Ask where {
  ask: {} -> Int <Ask>
}

impl Ask for Answer where {
  ask: {} -> Int <Ask> = {} -> 42
}
# ^^^ the operation's annotation says it performs `Ask`, the effect it implements
```

## How to fix

Leave the annotation off (the operation's type comes from the effect declaration), or write a row without the
effect being implemented.

```mezze
effect Ask where {
  ask: {} -> Int <Ask>
}

impl Ask for Answer where {
  ask = {} -> 42
}
```
""",
    "V0505" to """# V0505: Effect not defined

An effect row (`<Log>`), a performer (`impl Log for Console`) or an operation's signature names an effect that is
not declared in this module and not imported. Effects are declared with `effect Name where { … }` and brought in
from other modules with `use module::{ Name }`.

Most often it is a typo, and the error suggests the close spelling. It can also come from an ability imported from
another module whose operation's row names an effect you have not imported here.

## Example

```mezze
effect Log where {
  info: { msg: Str } -> {} <Log>
}

let run: {} -> Int <Logg> = {} -> do
  Log.info { msg = "running" }
  1
# ^^^ `Logg` is not an effect; `Log` is
```

## How to fix

Correct the name, or import the effect from the module that declares it.

```mezze
effect Log where {
  info: { msg: Str } -> {} <Log>
}

let run: {} -> Int <Log> = {} -> do
  Log.info { msg = "running" }
  1
```
""",
    "V0506" to """# V0506: Scope hooks must come in pairs, and take nothing

A performer can be SCOPED: `initialize_scope` runs when its `perform` block is entered and builds the `scope`
value its operations read; `finalize_scope` runs when the block exits and cleans up (closes a connection, a file, a
pool). One without the other makes no sense — a scope that is never torn down leaks, and a teardown with nothing
to tear down has nothing to do — so a performer must declare both or neither.

The two hooks are also called with nothing, so they take no parameters and write no effect row:
`initialize_scope = {} -> …`. What they need comes from the performer's own parameters.

## Example

```mezze
effect Db where {
  query: { sql: Str } -> Str <Db>
}

impl Db for Postgres where {
  initialize_scope = {} -> { conn = 42 },
  query = { sql } -> "result"
}
# ^^^ `initialize_scope` without `finalize_scope`
```

## How to fix

Add the missing hook (or remove the one you do not need).

```mezze
effect Db where {
  query: { sql: Str } -> Str <Db>
}

impl Db for Postgres where {
  initialize_scope = {} -> { conn = 42 },
  finalize_scope = {} -> {},
  query = { sql } -> "result"
}
```
""",
    "V0507" to """# V0507: Two handlers for the same effect

Each effect can be handled by one performer at a time. Listing two performers of the same effect in one `perform`
(`perform Quiet, Loud in …`) leaves it unclear which one should answer, so it is refused.

The same goes for one `perform` directly inside another that installs a performer for the same effect with nothing
in between (`perform Quiet in perform Loud in …`): the inner one takes every operation, so the outer one can never
fire.

## Example

```mezze
effect Log where {
  info: { msg: Str } -> {} <Log>
}

impl Log for Quiet where {
  info = { msg } -> {}
}

impl Log for Loud where {
  info = { msg } -> {}
}

let run = {} -> perform Quiet, Loud in Log.info { msg = "hi" }
# ^^^ both `Quiet` and `Loud` handle `Log`
```

## How to fix

Keep the performer you meant. To let both matter, put the code each should handle between them:
`perform Quiet in do … perform Loud in …`.

```mezze
effect Log where {
  info: { msg: Str } -> {} <Log>
}

impl Log for Quiet where {
  info = { msg } -> {}
}

impl Log for Loud where {
  info = { msg } -> {}
}

let run = {} -> perform Loud in Log.info { msg = "hi" }
```
""",
    "V0508" to """# V0508: Handler on an expression that performs no effects (retired)

This code is reserved and no longer reported. It was meant for a `perform` whose body performs no effect at all, so
its handler could never run.

That situation is now reported as V0510 ("the `perform` body performs no effect — so the handler can never
fire"); see `mez --explain V0510`. If you do see V0508, move the effectful call inside the `perform` body, or remove
the `perform`.
""",
    "V0509" to """# V0509: Handler for an effect the body does not perform (retired)

This code is reserved and no longer reported. It was meant for a `perform` that installs a handler for an effect
its body never performs.

That is no longer an error on its own. When the body performs nothing at all, V0510 reports it; when the body
performs other effects but not this handler's, the handler is simply unused (warning W0401 suggests removing it from
the `perform` list), because an operation goes to whichever handler up the chain does take it.
""",
    "V0510" to """# V0510: Handler can never fire — the `perform` body performs nothing

`perform Handler in body` handles the effects performed INSIDE `body`, and nothing else. When the body performs no
effect at all, the handler can never run, which almost always means the effectful call is somewhere else.

A common way to get here: the call was bound to a variable before the `perform` (`let x = <call>`). By then its
effect has already gone to the enclosing function, and the `perform` never sees it.

## Example

```mezze
effect Log where {
  info: { msg: Str } -> {} <Log>
}

impl Log for Quiet where {
  info = { msg } -> {}
}

let answer = {} -> perform Quiet in 42
# ^^^ the body is just `42`; nothing performs `Log`
```

## How to fix

Move the call that performs the effect into the body (widen it with `do … ` if needed), or remove the `perform`.
If the call cannot move, defer it: `let x = {} -> <call>`, then `perform Quiet in x {}`.

```mezze
effect Log where {
  info: { msg: Str } -> {} <Log>
}

impl Log for Quiet where {
  info = { msg } -> {}
}

let answer = {} -> perform Quiet in do
  Log.info { msg = "computing" }
  42
```
""",
    "V0511" to """# V0511: A function escapes a scoped `perform`

A scoped performer declares `initialize_scope`, and its `finalize_scope` tears the scope down when the `perform`
block exits (closing a connection pool, for example). If the block's result is a FUNCTION, that function carries
the block's handlers with it — so calling it afterwards would run the performer's operations against a scope that
has already been finalized.

The same is refused for a performer whose operations can end the block early with a result of their own (one that
uses `cont.abort`): once the block is over, nothing is left to take what the function performs. Returning a
function from an ordinary, unscoped `perform` is fine.

## Example

```mezze
effect Counter where {
  get: {} -> Int <Counter>
}

impl Counter for Pooled where {
  initialize_scope = {} -> { n = 7 },
  finalize_scope = {} -> {},
  get = {} -> scope.n
}

let read_later = {} -> do
  let f = perform Pooled in {} -> Counter.get {}
  f {}
# ^^^ the `perform Pooled` block yields a function that outlives the scope
```

## How to fix

Call the function inside the block and let only its RESULT leave, or return the function unhandled and install
the performer where it is called.

```mezze
effect Counter where {
  get: {} -> Int <Counter>
}

impl Counter for Pooled where {
  initialize_scope = {} -> { n = 7 },
  finalize_scope = {} -> {},
  get = {} -> scope.n
}

let read_now = {} -> perform Pooled in Counter.get {}
```
""",
    "V0512" to """# V0512: Entry point has the wrong signature

The entry that `Mezze.toml` names (`entry = "main"` under `[[app]]`) must exist and be a function of type `{} -> {} <*>`: it takes no parameters and returns `{}`. The `<*>` means it may perform effects, as long as it handles them itself (otherwise: V0514).

A program's result is what it does, not what it returns. The example's `Mezze.toml` has an `[[app]]` with `path = "src/app.mz"` and `entry = "main"`.

## Example

```mezze
# file: src/app.mz
pub let main = {} -> 6 * 7
#              ^^^^^^^^^^^^^ returns Int, but an entry returns `{}`
```

## How to fix

Make the entry take `{}` and return `{}`; to show a value, print it.

```mezze
# file: src/app.mz
use std::effects::log::{ Console, println }

pub let main = {} -> perform Console in println { msg = (6 * 7).to_str {} }
```
""",
    "V0513" to """# V0513: A callback that may park is handed to a native function (retired)

This code is reserved and not currently reported. It was for a callback that performs an effect a parking performer
(such as `CoopAsync`) may suspend on, handed to a native function that runs it synchronously — `seq::for_each`,
`seq::sort_by`, `iter::map` and the like. A native frame could not be suspended through, so a park inside the
callback would have been lost.

Such programs are now accepted: a park inside a native's callback blocks its carrier thread until the task can go
on, and the native then completes, so the program behaves as written. Nothing needs to change in your code.
""",
    "V0514" to """# V0514: Entry point leaves an effect unhandled

The entry that `Mezze.toml` names (any name, not only `main`) is the top of the program: nothing calls it, so nothing above it can handle an effect. Every effect it performs must be handled inside it, and its row must be closed: `{} -> {} <*>`. `mez check`, `mez build`, `mez dev` and the editor all refuse an entry that leaves one, rather than let it fail at run time with a suspended value.

An open row (`<...>`, or a row variable inferred on it) is refused too: it says the entry leaves "whatever flows through" to a caller, and there is none. The example's `Mezze.toml` has an `[[app]]` with `path = "src/app.mz"` and `entry = "main"`.

## Example

```mezze
# file: src/app.mz
use std::effects::log::{ println }

pub let main = {} -> println { msg = "hi" }
#       ^^^^ performs Log, and nothing handles it
```

## How to fix

Wrap the body in `perform <Performer> in …`, one performer per effect. The message lists the performers it knows for each effect. A function that is not the entry may let its effects flow to its caller; only the entry has to handle them all.

```mezze
# file: src/app.mz
use std::effects::log::{ Console, println }

pub let main = {} -> perform Console in println { msg = "hi" }
```
""",
    "V0515" to """# V0515: A handler's type does not cover what its body throws

A performer of an effect with an associated type fixes that type for everything it handles:
`impl Exception for OnlyTwo having 'error = Small` takes only `Small` errors. When the code run under
`perform OnlyTwo in …` throws a value `Small` does not include, nothing could handle it.

## Example

```mezze
use std::effects::exception::{ Exception }

type Small = | NotFound, Denied |
impl Exception for OnlyTwo having 'error = Small where {
  throw = { error } -> cont.abort { val = 0 }
}
let lookup = { id: Int } -> if id == 0 then Exception.throw { error = NotFound } else Exception.throw { error = Broken }
let run = {} -> perform OnlyTwo in lookup { id = 1 }
# ^^^ `lookup` also throws `Broken`, which `Small` does not include
```

## How to fix

Make the handler's type cover every value thrown — or throw only what it covers.

```mezze
use std::effects::exception::{ Exception }

type Small = | NotFound, Denied, Broken |
impl Exception for OnlyTwo having 'error = Small where {
  throw = { error } -> cont.abort { val = 0 }
}
let lookup = { id: Int } -> if id == 0 then Exception.throw { error = NotFound } else Exception.throw { error = Broken }
let run = {} -> perform OnlyTwo in lookup { id = 1 }
```
""",
    "V0601" to """# V0601: Match is not exhaustive

A `match` does not cover every possible value of what it matches on. Every constructor of a variant (or every possible value of an `Int`, `Str`, …) must have an arm, or there must be a catch-all `_` arm. The message names a missing case.

## Example

```mezze
type Shape = |Circle, Square, Triangle|
let area = { s: Shape } -> match s is
  Circle -> 3.14
  Square -> 1.0
```

## How to fix

Add arms for the missing constructors, or a `_ -> …` arm as a default.

```mezze
type Shape = |Circle, Square, Triangle|
let area = { s: Shape } -> match s is
  Circle -> 3.14
  Square -> 1.0
  Triangle -> 0.5
```
""",
    "V0602" to """# V0602: Record pattern leaves out fields

A record pattern must say what happens to every field of the record it matches. Naming only some of them looks
like it might be a mistake (a forgotten field, or a record that gained one), so the pattern has to either name each
field or end with `...` to say "and I don't care about the rest".

## Example

```mezze
type Point = { x: Int, y: Int }

let first = { p: Point } -> match p is
  { x } -> x
# ^^^ `y` is neither named nor covered by `...`
```

## How to fix

Name the missing field, or add `...` to ignore the fields you leave out.

```mezze
type Point = { x: Int, y: Int }

let first = { p: Point } -> match p is
  { x, ... } -> x
```
""",
    "V0603" to """# V0603: Unreachable pattern

A `match` arm can never run because an earlier arm already matches every value it would. Arms are tried top to bottom, so a catch-all `_` placed first takes everything.

## Example

```mezze
type Color = |Red, Green|
let name = { c: Color } -> match c is
  _ -> "any"
  Red -> "red"
# ^^^ never reached: `_` above already matches everything
```

## How to fix

Put specific patterns before catch-alls, or remove the redundant arm.

```mezze
type Color = |Red, Green|
let name = { c: Color } -> match c is
  Red -> "red"
  _ -> "any"
```
""",
    "V0604" to """# V0604: Constructor has no payload

A variant constructor declared without a payload was given one, either when building a value or in a pattern. `Red` in `type Color = |Red, Green, Blue|` is a plain tag: it carries no fields.

## Example

```mezze
type Color = |Red, Green, Blue|
let c = Red { intensity = 5 }
#           ^^^^^^^^^^^^^^^^^ `Red` takes no payload
```

## How to fix

Use the constructor on its own. If it should carry data, declare a payload for it: `|Red { intensity: Int }, Green, Blue|`.

```mezze
type Color = |Red, Green, Blue|
let c = Red
```
""",
    "V0605" to """# V0605: Or-pattern alternatives bind different names

An or-pattern `A | B -> body` runs the same body whichever alternative matched, so every name the body can use
must be bound by EVERY alternative. If one side binds `n` and the other binds `m`, the body would not know which
names exist.

## Example

```mezze
type Shape = | Circle { r: Int }, Square { side: Int } |

let size = { s: Shape } -> match s is
  Circle { r = n } | Square { side = m } -> n
# ^^^ the left side binds `n`, the right side binds `m`
```

## How to fix

Bind the same names on each side (they must also have the same type), or split the arms.

```mezze
type Shape = | Circle { r: Int }, Square { side: Int } |

let size = { s: Shape } -> match s is
  Circle { r = n } | Square { side = n } -> n
```
""",
    "V0606" to """# V0606: A pattern binds the same name twice

Each name in a pattern introduces a new binding, so a pattern may not use the same name twice. Writing
`{ a = n, b = n }` does NOT mean "a and b are equal" — Mezze has no such pattern — and the two places could even
hold values of different types.

## Example

```mezze
type Pair = { a: Int, b: Int }

let same = { p: Pair } -> match p is
  { a = n, b = n } -> True
  _ -> False
# ^^^ `n` is bound twice in one pattern
```

## How to fix

Give each binding its own name (or `_` for one you do not need), and compare them in the body or in an `if` guard.

```mezze
type Pair = { a: Int, b: Int }

let same = { p: Pair } -> match p is
  { a, b } -> a == b
```
""",
    "V0701" to """# V0701: Duplicate or conflicting declaration

A name, or a shape, is declared in a way that collides with something already declared. Every name in a module has
exactly one meaning, so the second declaration is refused instead of silently replacing or shadowing the first.
The message says which of these it is:

- the same `let`, `type`, `effect`, performer or inherent method declared twice in one scope;
- a name used in two namespaces that must stay apart: a type, an ability and an effect with the same name, a
  variant constructor named like an ability or effect, or a `let` named like a performer or constructor;
- the same constructor in two variant types, a constructor written twice in one group or with two payloads, or a
  constructor or type that redefines a built-in one (`Option`, `Some`, `Ok`, …);
- two record types with the same fields (`type Point = { x: Int, y: Int }` and `type Vec = { x: Int, y: Int }`):
  records are structural, so they would be one shape with two names — use a `newtype` for a distinct type;
- two abilities whose operations share a name, or one ability declaring an operation twice;
- a name reserved by the effect runtime (`cont`, `scope`), or a name imported by `use` and also declared here;
- an ability `impl` whose target is not a named type — an inline record or variant shape, or a bare constructor
  (`impl Describe for Red`). An impl must be attributable to a declared type, so give the shape a name with
  `type` or `newtype` and implement the ability for that name.

## Example

```mezze
let count = 1
let count = 2
# ^^^ `count` is already declared above
```

## How to fix

Rename one of the two (or delete the one you did not mean). Values are immutable, so "updating" a value means
introducing a new name.

```mezze
let count = 1
let total = 2
```

For an impl on an inline shape, name the type first:

```mezze
ability Describe for 'a where {
  describe: { it: 'a } -> Str
}

type User = { name: Str }

impl Describe for User where {
  describe = { it } -> it.name
}
```
""",
    "V0702" to """# V0702: Undefined name

A name was used that is not declared in scope and not imported from another module. It may be a variable, a
function, or the performer named in `perform Name in …`.

The usual causes are a typo (the error suggests close spellings), a missing `use`, or a name that lives in another
module. When another module exports it, the message says which one and the `use` line to write. A function from the
standard library may also be available as a method on its receiver (`xs.sum {}`).

## Example

```mezze
let price = 10

let total = {} -> prise + 1
# ^^^ `prise` is not declared; `price` is
```

## How to fix

Fix the spelling, declare the name with `let`, or import it with `use module::{ name }`.

```mezze
let price = 10

let total = {} -> price + 1
```
""",
    "V0703" to """# V0703: Unknown field (retired)

This code is reserved and no longer reported. A field read or written that the record type does not have is
reported as T0205 ("field not found"), with the fields the record does have and a suggestion for a close spelling;
see `mez --explain T0205`.
""",
    "V0704" to """# V0704: Unknown constructor

A variant constructor was used that the variant type does not have. A declared variant type such as
`type Color = | Red, Green, Blue |` is CLOSED: its values are exactly those constructors, so a pattern or value
naming another one can never belong to it.

The usual causes are a typo, a constructor that was renamed or removed, or one that belongs to a different type.
The message lists the constructors that are available.

## Example

```mezze
type Color = | Red, Green, Blue |

let name = { c: Color } -> match c is
  Red -> "red"
  Green -> "green"
  Purple -> "purple"
# ^^^ `Color` has no constructor `Purple`
```

## How to fix

Use one of the type's constructors, or add the new one to the type's declaration.

```mezze
type Color = | Red, Green, Blue |

let name = { c: Color } -> match c is
  Red -> "red"
  Green -> "green"
  Blue -> "blue"
```
""",
    "V0705" to """# V0705: Wrong number of type arguments

A type was given the wrong number of type arguments. `Option` takes one, `Result` takes two, `Int` takes none, and
a type you declare takes as many parameters as it writes. The count must match exactly.

Neither direction is harmless. A surplus argument is kept, not dropped, so `Option Int Str` becomes a type that
unifies with nothing. A missing one is not inferred: it is left free, and each use could settle it differently. To
leave an argument open on purpose, name a type variable for it: `Option 'a`.

## Example

```mezze
let first: { xs: [Int] } -> Option Int Str = { xs } -> None
# ^^^ `Option` takes 1 type argument, but 2 were given
```

## How to fix

Give the type exactly as many arguments as it declares.

```mezze
let first: { xs: [Int] } -> Option Int = { xs } -> None
```
""",
    "V0706" to """# V0706: Impl on a transparent alias

A `type` is a second SPELLING, not a new type. For a function type, a primitive or a sequence, the alias name is
erased before dispatch ever sees it, so an impl declared for the alias could never be found — it would be silently
dead. (An alias already inherits every impl of the type it spells.)

Record and variant types are different: the `type` name is their only name, so impls on them are fine. (A plain
`type Id = Int` is refused earlier, by V0713.)

## Example

```mezze
ability Describe for 'a where {
  describe: { it: 'a } -> Str
}

type Handler = { req: Str } -> Str

impl Describe for Handler where {
  describe = { it } -> "a handler"
}
# ^^^ `Handler` is just another spelling of a function type
```

## How to fix

Make it a `newtype`, which is a distinct type that keeps its name and can carry impls — or implement the ability
for the underlying type.

```mezze
ability Describe for 'a where {
  describe: { it: 'a } -> Str
}

newtype Handler = { req: Str } -> Str

impl Describe for Handler where {
  describe = { it } -> "a handler"
}
```
""",
    "V0707" to """# V0707: Constructor must start with an uppercase letter

Variant constructor names must start with an uppercase letter. In a pattern, a lowercase name binds a variable, so a lowercase constructor could never be matched. Types, abilities, effects and constructors are always capitalised.

## Example

```mezze
type Answer = |yes, no|
#              ^^^  ^^ must be `Yes`, `No`
```

## How to fix

Capitalise the constructor names.

```mezze
type Answer = |Yes, No|
```
""",
    "V0708" to """# V0708: Spreading something that is not a record

`{ ...r, field = value }` builds a copy of the record `r` with some fields replaced. The value after `...` must
therefore be a record; spreading an `Int`, a `Str`, a list or any other non-record value has nothing to copy.

## Example

```mezze
type Settings = { volume: Int, muted: Bool }

let louder = { s: Settings } -> { ...s.volume, muted = False }
# ^^^ `s.volume` is an `Int`, not a record
```

## How to fix

Spread the record itself, and override the field you want to change.

```mezze
type Settings = { volume: Int, muted: Bool }

let louder = { s: Settings } -> { ...s, volume = s.volume + 1 }
```
""",
    "V0709" to """# V0709: Circular definition

Two or more declarations are defined in terms of each other in a way that never bottoms out.

Most often it is a cycle of type aliases: a `type` is a spelling that is replaced by its definition wherever it is
used, so `type A = B` with `type B = A` would expand forever and stands for nothing. Recursive types are fine when
the recursion goes through a record or variant (`type Tree = { kids: [Tree] }`) — only alias-to-alias loops are
refused.

The same code is used when a performer and a top-level value (or a function that asks an ability of a type its
caller chooses) are defined in terms of each other, so the two cannot be built or checked in any order.

## Example

```mezze
type Celsius = Temperature
type Temperature = Celsius
# ^^^ each alias is defined as the other
```

## How to fix

Give one of them a real definition — a record, a variant, or a builtin type — and drop the alias that only renames
it.

```mezze
type Temperature = { celsius: Float }
```
""",
    "V0710" to """# V0710: Bare expression at the top level

The top level of a program is for DECLARATIONS — `let`, `type`, `effect`, `ability`, `impl`, `use`. A bare
expression there (such as a call `f { … }`) has nothing to run it, so it would never execute.

A bare expression is fine in the REPL, where evaluating it is the point. In a program, put it inside a function and
make that function your entry point.

## Example

```mezze
let add = { a: Int, b: Int } -> a + b

add { a = 1, b = 2 }
# ^^^ a call on its own at the top level
```

## How to fix

Move the expression into a function (for example the entry named in Mezze.toml).

```mezze
let add = { a: Int, b: Int } -> a + b

let main = {} -> add { a = 1, b = 2 }
```
""",
    "V0711" to """# V0711: Recursive type with no base case

The type refers to itself with no way to stop, so no value of it can ever be built: every value would need another
value of the same type inside it, forever.

Recursion needs somewhere to stop. A variant stops at an arm that does not recurse
(`type Tree = | Leaf, Node { l: Tree, r: Tree } |`); a record stops by making the recursive field an `Option` or a
list, since both can be empty. This is refused at the declaration because otherwise the type would check fine and
the error would only show up, confusingly, when you tried to build a value.

## Example

```mezze
type Chain = { value: Int, next: Chain }
# ^^^ every `Chain` must contain another `Chain`
```

## How to fix

Make the recursive field optional (or a list), or add a non-recursive variant.

```mezze
type Chain = { value: Int, next: Option Chain }
```
""",
    "V0712" to """# V0712: An ability or effect used as a type

Types, abilities and effects live in separate namespaces, so an ability name or an effect name cannot stand where
a type is expected.

An ability says what a type can DO, so it goes in a constraint and the type stays a variable:
`{ a: 'a, b: 'a } with Eq 'a -> Bool`. An effect says what a function PERFORMS, so it goes in the effect row:
`{} -> Int <Log>`. There is no type meaning "some value whose type has this ability" (like Rust's `dyn Trait`),
which is why the name is refused rather than reinterpreted.

## Example

```mezze
let twice_equal = { x: Eq } -> x == x
# ^^^ `Eq` is an ability, not a type
```

## How to fix

Leave the parameter unannotated (its `Eq` requirement is inferred), or write a type variable with a `with`
constraint before the arrow.

```mezze
let twice_equal = { x } -> x == x
```
""",
    "V0713" to """# V0713: A `type` that renames something already named

One shape has one name, so that inference has exactly one answer. A record literal `{ name = "Ada", age = 32 }`
infers `Person` only because that shape has a single name; a second name would turn it into a choice the compiler
cannot make for you.

So a `type` may give a name to something nameless — a record, a variant, a function type, or a list of your own
type — but not rename something that already has one: a primitive (`Int`), a list of builtins (`[Int]`), a
newtype, another alias, or an applied type (`Result Response Error`). Such a `type` is only another spelling: it
never appears in a signature, an error or a hover. For a distinct type, use `newtype`: its name survives, and it can
carry impls.

## Example

```mezze
type UserId = Int
# ^^^ `Int` already has a name
```

## How to fix

Use `newtype` for a distinct type, or just write `Int` where a plain integer is meant.

```mezze
newtype UserId = Int
```
""",
    "V0714" to """# V0714: An open effect row is not carried where it has to be

A `<...>` written in a signature stands for whatever effects that function's CALLER chooses. A nested function
that performs what two different such rows stand for — one from an enclosing function's annotation, one from its
own annotated parameter — has no single row that can carry both, so it is refused.

The same code covers a scheduler hook of a performer (`drive`, `stall_after`, `on_stall`) that calls a function
whose row is left open: the scheduler runs the hook outside the code that installed the performer, where nothing
handles what that row may hold.

## Example

```mezze
let total: { first: {} -> Int <...> } -> Int <...> = { first } -> do
  let add_second: { second: {} -> Int <...> } -> Int <...> = { second } -> do
    let sum = {} -> first {} + second {}
    sum {}
  add_second { second = {} -> 2 }
# ^^^ `sum` performs both `first`'s row and `second`'s row
```

## How to fix

Leave the inner function unannotated so its row is inferred, or pass the outer callback to it as an argument (so
both callbacks belong to the same signature).

```mezze
let total: { first: {} -> Int <...> } -> Int <...> = { first } -> do
  let add_second = { second } -> do
    let sum = {} -> first {} + second {}
    sum {}
  add_second { second = {} -> 2 }
```
""",
    "V0715" to """# V0715: An ability impl for something that is not a declared type

`impl Ability for Name` gives the type called `Name` the ability's methods, so `Name` has to be a type the program
declares with `type` or `newtype` (or a builtin such as `Int`, or a type variable `'a` for a blanket impl). A
misspelt type name, a bare tag (`Red`, a member of a group, not a group), or an inline shape (`{ x: Int }`) has
nothing for the impl to attach to.

## Example

```mezze
ability Describe for 'a where {
  describe: { it: 'a } -> Str
}
type Post = { user: Str }
impl Describe for Pots where { describe = { it } -> "a post" }
# ^^^ there is no type `Pots`
```

## How to fix

Name a declared type — here the one that was meant — or declare the type first.

```mezze
ability Describe for 'a where {
  describe: { it: 'a } -> Str
}
type Post = { user: Str }
impl Describe for Post where { describe = { it } -> "a post" }
```
""",
    "V0801" to """# V0801: `comptime` used as a value

`Comptime.comptime { eval = … }` runs its `eval` thunk while the program is being compiled, and the call site is
REPLACED by the value it computes. Because the call itself is what gets replaced, `comptime` must be applied
directly, with its `eval`, where you want the value. It cannot be stored, passed around, or partially applied
(called without `eval`, which would otherwise hand back a function still waiting for it).

## Example

```mezze
use std::comptime::{ Comptime, ComptimeEval }

let p = {} -> perform ComptimeEval in Comptime.comptime {}
# ^^^ called without `eval`: a partial application
```

## How to fix

Call it with the `eval` thunk at the point where you want the result.

```mezze
use std::comptime::{ Comptime, ComptimeEval }
use std::effects::noop::{ noop }

let table_size = {} -> perform ComptimeEval in Comptime.comptime { eval = {} -> do
  noop {}
  64 * 2
}
```
""",
    "V0802" to """# V0802: `comptime` captures a run-time value

The `eval` thunk of `comptime` runs while the program is being compiled. Anything that comes from an enclosing
function — its parameters, or locals computed in its body — does not exist yet at that point, so the thunk must be
CLOSED: it may call top-level functions and read top-level values, but capture nothing else.

`mez check` reports it as `mez build` and `mez dev` do, before anything is evaluated.

## Example

```mezze
use std::comptime::{ Comptime, ComptimeEval }
use std::effects::noop::{ noop }

let scale = { n: Int } -> perform ComptimeEval in Comptime.comptime { eval = {} -> do
  noop {}
  n * 2
}
# ^^^ `n` is a parameter of `scale`: it only exists at run time
```

## How to fix

Compute from constants and top-level functions only — or, if the value depends on run-time input, drop `comptime`
and compute it at run time.

```mezze
use std::comptime::{ Comptime, ComptimeEval }
use std::effects::noop::{ noop }

let double = { n: Int } -> n * 2

let table_size = {} -> perform ComptimeEval in Comptime.comptime { eval = {} -> do
  noop {}
  double { n = 64 }
}
```
""",
    "V0803" to """# V0803: `comptime` body performs nothing (retired)

This code is retired and is never reported; the number will not be reused. It was planned for a `comptime` whose
`eval` thunk performs no effects, since the `eval` slot is declared `<*>` (it performs effects and handles them
itself).

If `mez check` refuses a pure `eval` thunk with a type mismatch like
`expected {} -> Int, but got {} -> Int <*>`, have the body perform and discharge something — `noop {}` from
`std::effects::noop` is the usual way:

```mezze
use std::comptime::{ Comptime, ComptimeEval }
use std::effects::noop::{ noop }

let table_size = {} -> perform ComptimeEval in Comptime.comptime { eval = {} -> do
  noop {}
  64 * 2
}
```
""",
    "V0804" to """# V0804: `comptime` evaluation failed

Evaluating a `comptime` block failed while the program was being built: the `eval` body crashed (the trace shows
where), or it called `compile_error { msg = … }` on purpose to stop the build. `comptime` runs during
`mez build` and `mez dev`, never during `mez check`, so a failing `comptime` passes `check` and fails the build.

A `Result` is data, not a failure: returning `Err { … }` from `eval` embeds that value in the program and does not
stop the build. Only a crash or an explicit `compile_error` does.

## How to fix

Read the message and trace: fix the computation that crashed, or the condition that made it call `compile_error`.
To debug the body, call the same function at run time first — it behaves the same, minus the compile-time timing.
""",
    "V0901" to """# V0901: Structural rule broken

A general check on the shape of a declaration failed; the message says which rule. The common ones:

- a function taken as a parameter (or returned) asks for an ability of its own with `with`. Whoever calls it would
  have no way to pass it an impl, so the constraint belongs on the enclosing function's own signature, or the
  callback should take concrete types;
- an effect declares the same operation twice;
- a performer's associated-type bindings (`having …`) or operations do not match its effect.

## Example

```mezze
let agree: { x: Int, y: Int, same: { a: 'a, b: 'a } with Eq 'a -> Bool } -> Bool = { x, y, same } ->
  same { a = x, b = y }
# ^^^ the callback `same` asks for `Eq` with its own `with`
```

## How to fix

Give the callback the types it is actually used at (or move the `with` onto the outer function's signature, so its
caller supplies the impl).

```mezze
let agree: { x: Int, y: Int, same: { a: Int, b: Int } -> Bool } -> Bool = { x, y, same } ->
  same { a = x, b = y }
```
""",
    "V1001" to """# V1001: Macro not found

`name!( … )` calls the macro `name`, which must be imported from another module: `use lib::{ name }`, or written
`lib::name!( … )`. A macro cannot be declared in the module that uses it — or in a module that imports this one
back — because it runs while this module is being compiled, before that module exists.

## Example

```mezze
let six = {} -> double!(3)
# ^^^ no macro `double` is imported here
```

## How to fix

Import the macro from the module that declares it (here `macros.mz`, which defines
`double: { input: MacroInput } -> Expansion`). If it is declared in this module, move it to a module of its own.

```mezze
use macros::{ double }

let six = {} -> double!(3)
```
""",
    "V1002" to """# V1002: Not a macro

The name after which you wrote `!` is a function, but not a macro. A macro is a function of type
`{ input: MacroInput } -> Expansion` (from `std::macro`) with no effects: it runs whenever its caller is compiled,
the editor included, so it must not touch the world. Anything else — a different parameter, a different result, or
an effect in its row — cannot be called with `!`.

## Example

```mezze
use macros::{ twice }

let six = {} -> twice!(3)
# ^^^ `twice` is `{ x: Int } -> Int`, an ordinary function
```

## How to fix

Call an ordinary function the ordinary way, or give the macro the macro type.

```mezze
use macros::{ twice }

let six = {} -> twice { x = 3 }
```
""",
    "V1003" to """# V1003: Macro failed

The macro ran and failed: it crashed, returned something that is not code, returned declarations where an
expression was needed (or the reverse), expanded to code using names private to its own module, or kept expanding
to further macro calls without end. The problem is in the macro; it is reported at this call because this is the
call that ran it, and the hints show where in the macro it failed.

A well-behaved macro reports bad input with `reject` (which gives V1004 at the right place) instead of crashing.

## Example

```mezze
use macros::{ strict_double }

let six = {} -> strict_double!(3 +)
# ^^^ `strict_double` crashes on input it cannot parse
```

Here `macros.mz` declares `strict_double`, which calls `crash` when `parse_expr` fails.

## How to fix

Fix the macro (report the mistake with `reject` rather than crashing), or call it with input it handles.

```mezze
use macros::{ strict_double }

let six = {} -> strict_double!(3)
```
""",
    "V1004" to """# V1004: Macro reported a mistake in its input

The macro read the text between its parentheses and reported a mistake in it, at the place it points to. The
message is the macro's own; what counts as valid input is up to the macro (for a macro that parses its input as
Mezze, it is an ordinary syntax error).

## Example

```mezze
use macros::{ double }

let seven = {} -> double!(3 +)
# ^^^ `double` expects an expression, and `3 +` is incomplete
```

## How to fix

Correct the input the way the message says.

```mezze
use macros::{ double }

let seven = {} -> double!(3 + 1)
```
""",
)
