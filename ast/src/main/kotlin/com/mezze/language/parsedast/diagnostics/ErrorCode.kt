package com.mezze.language.parsedast.diagnostics

/**
 * Stable identifier for every distinct error produced by the Mezze compiler.
 *
 * Categories:
 * - `P0xxx` parser (lex + syntax)
 * - `T0xxx` typechecker (constraints, inference, mismatches)
 * - `V0xxx` validator (abilities, effects, patterns, bindings)
 * - `M0xxx` module loader (resolution, imports)
 * - `I0xxx` internal compiler errors (never-should-fire)
 *
 * Codes are STATIC — once assigned, never reused or renumbered. Old entries
 * stay even if the error is removed (deprecated, not deleted). New entries
 * are appended.
 *
 * The bridge value [UNCATEGORIZED] exists ONLY during the Phase B migration.
 * Once every site has a real code, this value is deleted from the enum.
 * Linting / CI should fail builds that introduce new `UNCATEGORIZED` uses
 * after migration is complete.
 */
enum class ErrorCode {
    /**
     * Bridge value for sites that haven't been migrated to a real code yet.
     * Reading a diagnostic with this code means: the site exists, the error
     * fires, but we haven't yet assigned a specific code. Tracked in the
     * Phase B migration.
     */
    UNCATEGORIZED,

    // ─── Parser: lexical (P00xx) ─────────────────────────────────────────
    P0001_UNTERMINATED_STRING,
    P0002_UNEXPECTED_CHARACTER,

    // ─── Parser: syntax (P01xx) ──────────────────────────────────────────
    P0101_EXPECTED_TOKEN,
    P0102_EMPTY_LAMBDA_PARAMS,
    P0103_MIXED_TYPED_UNTYPED_PARAMS,
    P0104_SPREAD_NOT_AT_START,
    P0105_LOWERCASE_CONSTRUCTOR,
    P0106_NOT_CONSTRAINED_LAMBDA,
    P0107_INVALID_FRACTION_LITERAL,
    P0108_EMPTY_PARENTHESES,
    P0109_REFUTABLE_PATTERN_IN_LET,
    P0110_EMPTY_INTERPOLATION,
    P0111_INVALID_VARIANT_SYNTAX,
    P0112_DO_BLOCK_LAST_STATEMENT_IS_LET,
    P0113_DO_BLOCK_LAST_STATEMENT_NEEDS_EXPR,
    P0114_DO_BLOCK_EMPTY,
    P0115_PIPE_MISSING_PLACEHOLDER,
    P0116_PIPE_MULTIPLE_PLACEHOLDERS,
    P0117_RECORD_FIELD_MISSING_TYPE,
    P0118_NAMED_ARGS_REQUIRED,    // function / constructor called with positional args or ()
    P0119_ABILITY_LEVEL_CONSTRAINT, // `ability A for 'a with B 'a` or `where 'a: B` — put it on a method instead
    P0120_WITH_AFTER_ARROW, // `{p} -> Ret with C 'a` — `with` must come BEFORE the arrow
    P0121_LAMBDA_BODY_BARE_LET, // `{p} -> let x = ...` — wrap in `do` to use let-bindings (#221)
    P0122_MATCH_NEEDS_IS, // `match x { case ... }` or `match x case ...` — Mezze uses `match x is` + indented arms
    P0123_LAMBDA_INLINE_RETURN_TYPE, // `{ p } -> Ret do body` — return-type annotation must go on the binding, not inline
    P0124_PIPE_PLACEHOLDER_AS_RECEIVER, // `x |> @.method {}` — `@` may be an argument value, not a method/field receiver
    P0125_INTEGER_LITERAL_OUT_OF_RANGE, // `9223372036854775808` — literal exceeds the 64-bit integer range
    P0126_DECL_NAME_ON_NEW_LINE, // `let\nname` / `type\nName` — the name must be on the same line as the declaration keyword
    P0127_HAVING_NEEDS_BINDING, // `having Int` — must bind a type variable: `having 'elem = Int`
    P0128_INVALID_LET_BINDING_TARGET, // `let 3 = x` — a let binds a name, `_`, or a `{ … }` destructuring pattern, not a literal/expression
    P0129_RECORD_FIELD_USES_EQUALS, // `{ a: 1 }` in value position — record LITERAL fields bind with `=` (`{ a = 1 }`); `:` annotates a type
    P0130_PIPE_MISSING_RHS, // `a |>` with nothing (or nothing valid) after it — the pipe needs a right-hand expression
    P0131_NESTING_TOO_DEEP, // `((((((…))))))` — expression/type nesting exceeds the depth limit (guards against a parser stack overflow)
    P0132_PARSER_LIMIT_EXCEEDED, // the parser hit its deterministic work budget on this input (pathological or malformed source) — a clean bail-out instead of ever hanging
    P0133_TWO_EFFECT_ROWS, // `-> A -> B <E> <F>` — a second trailing row with no arrow of its own; parenthesise the returned function
    P0134_LET_NAME_UPPERCASE, // `let Max = 1` — an uppercase name is a constructor, so a use site would read it as a variant
    P0135_DO_BLOCK_INCONSISTENT_INDENT, // statements in a `do` block must all start at the same column; this one is indented differently
    P0137_EFFECT_ROW_MARKER_ORDER, // `<*, ...>` — the `*` marker comes LAST in a row, after the names and after `...`, so the canonical spelling is `<..., *>`. Both markers may co-occur; only the order is fixed, and it is the order the printer emits
    P0136_MALFORMED_QUOTE, // a quote `( … ) or a splice ~x / ~( … ) that is not well formed, or `~` outside a quote
    P0138_OR_PATTERN_NESTED, // `Some { val = Red | Pink }` — `|` separates whole ARM alternatives, so write `Some { val = Red } | Some { val = Pink }`
    P0139_NOT_MEZZE_SYNTAX, // `not x`, `return x`, a tuple `(a, b)`, a positional field `t.0` — another language's spelling; the message names Mezze's own
    P0140_UNCLOSED_DELIMITER, // a `(`, `[` or `{` still open where its declaration ends — the next declaration (or the end of the file) came before its closer
    P0141_TOO_MANY_PARSE_ERRORS, // a file with more syntax errors than one report shows: the rest of the file was not read

    // ─── Typechecker: type mismatches (T02xx) ────────────────────────────
    T0201_TYPE_MISMATCH,
    T0202_RECORD_MISSING_FIELDS,
    T0203_RECORD_EXTRA_FIELDS,
    T0204_VARIANT_CONSTRUCTOR_ARITY,
    T0205_FIELD_NOT_FOUND,
    T0206_METHOD_NOT_FOUND,
    T0207_INFINITE_TYPE,
    T0208_LITERAL_PATTERN_ON_VARIANT,
    T0209_ABILITY_AS_VALUE,
    T0210_ANNOTATION_VS_BODY_MISMATCH,
    T0211_CALLBACK_PARAM_NAMES_MISMATCH, // `f = { acc, i } -> ...` where sig wants `{ acc, x }` — lambda param names ARE record destructuring, must match the caller's field names
    T0212_NOT_A_NEWTYPE, // `Foo.(x)` where Foo isn't a newtype (ability, effect, variant, record, primitive, or unknown)
    T0213_UNKNOWN_TYPE, // an uppercase type name in a type position resolves to no declaration/builtin (e.g. `{ val: Gadget }` with no `type Gadget`)
    T0214_TYPECHECK_LIMIT_EXCEEDED,
    T0215_AMBIGUOUS_ABILITY_TYPE, // an ability method whose type is decided by neither the parameters nor the result — no call site can pin it, so it could never dispatch // the typechecker hit an internal recursion/work limit on this program (pathological or malformed) — a clean bail-out instead of ever crashing/hanging
    T0220_RECORD_MULTIPLE_SPREADS, // `{ ...p, ...q }` — a record may spread at most ONE source. A spread carries its source's NAME and its open tail (spec 11.8/11.9), so two sources have no single answer for either, and a union of their fields adds fields to each — which a spread may not do. `{ ...p }` alone is the identity and is fine
    T0216_AMBIGUOUS_DISPATCH, // two same-priority impls apply to this call and the receiver's type does not choose between them
    T0219_EFFECT_ROW_IN_TYPE_ALIAS, // `type Gen 'a = {} -> 'a <Sample>` or `<...>` — a type/newtype naming a function type may carry NO effect row. An alias names a SHAPE; what a given function performs belongs on the signature that uses it. Sound either way, but a NAMED effect is invisible at the use site (`{} -> Gen Str <Other>` shows one row where there are two) and an OPEN row silently widens every use to accept any effectful function. A record FIELD holding an effectful callback is unaffected
    T0217_FOREIGN_HANDLE_NOT_STRUCTURAL, // a polyglot foreign handle bound to a structural type (`Result`, a record, a variant, a function, a primitive) — the #22 laundering gate. A KIND violation, so it is settled the moment it is raised: no later pinning of the surrounding type vars can make it legal, which is why the impl-body suppression must not treat it as provisional (S-18)
    T0218_UNTYPED_NATIVE, // a `__native_*` call whose type no declaration fixes — part of it is only what its use makes of it, or nothing at all; give the native a typed wrapper (`let f: T = { … } -> __native_f { … }`) or call it from an operation whose signature says its type

    // ─── Typechecker: inference & binding (T03xx) ────────────────────────
    T0301_UNBOUND_TYPE_VAR,
    T0302_CANNOT_APPLY_NON_FUNCTION,
    T0303_OPEN_RECORD_FIELD_MISSING,
    T0304_DUPLICATE_RECORD_FIELD, // `{ a = 1, a = 2 }` — a field name appears more than once
    T0305_DUPLICATE_LAMBDA_PARAM, // `{ x, x } -> x` — a lambda parameter name appears more than once
    T0306_SHADOWED_BINDING_IN_SCOPE, // `{x} -> do { let x = 1; ... }` — a `let` reuses a name already bound in the same function scope

    // ─── Validator: abilities (V04xx) ────────────────────────────────────
    V0401_ABILITY_NOT_DEFINED,
    V0402_ABILITY_NOT_SATISFIED,
    V0403_DUPLICATE_ABILITY_DECL,
    V0404_IMPL_MISSING_METHOD,
    V0405_IMPL_EXTRA_METHOD,
    V0406_ORPHAN_INSTANCE,
    V0407_OVERLAPPING_INSTANCE,
    V0408_NO_IMPLEMENTATION,
    V0409_ABILITY_USED_AS_VALUE,
    V0410_ABILITY_LEVEL_CONSTRAINT_FORBIDDEN,
    V0411_POLYMORPHIC_EFFECT_IN_ABILITY_OP,
    V0412_PERFORMED_MARKER_IN_ABILITY_OP,
    V0413_MISSING_ASSOCIATED_TYPE_BINDING,
    V0414_EXTRA_ASSOCIATED_TYPE_BINDING,
    V0415_IMPL_OP_MUST_BE_LAMBDA,
    V0416_ABILITY_OP_RECORD_PARAM_REQUIRED,
    V0417_TYPE_VAR_FORBIDDEN_IN_CONCRETE_IMPL,
    V0418_INHERENT_IMPL_ON_UNDEFINED_TYPE,
    V0419_IMPL_METHOD_FIELD_CONFLICT,
    V0420_ABILITY_METHOD_SHADOWS_BUILTIN_OPERATOR,
    V0421_IMPL_EFFECT_MISMATCH, // impl op effects don't satisfy the ability op's effect contract
    V0422_INHERENT_METHOD_SHADOWS_DERIVED_OP, // `impl Secret where { to_dbg = … }` — an inherent method named after an op of an ability derived for EVERY type (Inspect, Hash), which it would silently displace
    // Renumbered from V0422 when `integration/all-three` merged feat/perf-obsession:
    // both branches minted V0422 independently, for different rules. The one above
    // was already in origin/main, so it kept the number and this one moved.
    V0423_IMPL_OP_UNKNOWN_PARAM, // impl op binds a parameter name the ability op does not declare
    V0425_EQ_WITHOUT_HASH, // a hand-written `Eq` with no hand-written `Hash` beside it: equal values would hash apart
    V0424_RECEIVERLESS_OP_METHOD_CALL, // `x.op {…}` where the ability op declares no `it`: the receiver would only pick the impl and then be discarded

    // ─── Validator: effects (V05xx) ──────────────────────────────────────
    V0501_EFFECT_NOT_HANDLED,
    V0502_TOP_LEVEL_PERFORM,
    // `resume`/`abort` outside tail position, or used as a value. Its own code
    // rather than V0504's: that one is about an op DECLARING the effect it
    // implements, a different mistake with different advice.
    V0503_HANDLER_BINDING_NOT_IN_TAIL_POSITION,
    V0504_HERMETIC_EFFECT_CONFLICT,
    V0505_EFFECT_NOT_DEFINED,
    V0506_SCOPED_EFFECT_INIT_FINALIZE_REQUIRED,
    V0507_HANDLER_DUPLICATE,
    V0508_HANDLER_ON_PURE_EXPR,
    V0509_HANDLER_EFFECT_MISMATCH,
    V0510_HANDLER_UNNECESSARY,
    /** A handler-bound function escapes a SCOPED `perform`. The performer
     *  declares `initialize_scope`, so `finalize_scope` tears its `scope` down
     *  when the block exits — and the escaped function's ops would then run
     *  against a finalized scope. */
    V0511_SCOPED_HANDLER_ESCAPES,
    /** The manifest's entry is missing, not a function, takes parameters, or returns non-`{}`. */
    V0512_ENTRY_SIGNATURE,
    V0513_PARK_THROUGH_NATIVE, // a callback that may park is handed to a native that cannot be suspended through
    /** The manifest's entry leaves an effect unhandled — a concrete one on its row, or an open row that could
     *  carry any. The entry is the top of the program: there is no caller to handle what it leaves. */
    V0514_ENTRY_EFFECT_UNHANDLED,
    V0515_HANDLER_TYPE_MISMATCH, // a performer's `having` type does not cover what the handled body throws (`| A, B |` for a body that also throws `C`)

    // ─── Validator: patterns (V06xx) ─────────────────────────────────────
    V0601_NON_EXHAUSTIVE_MATCH,
    V0602_NON_EXHAUSTIVE_RECORD_PATTERN,
    V0603_UNREACHABLE_PATTERN,
    V0604_CONSTRUCTOR_NO_PAYLOAD,
    V0605_OR_PATTERN_BINDS_DIFFERENT_VARS,
    V0606_NON_LINEAR_PATTERN,

    // ─── Validator: bindings (V07xx) ─────────────────────────────────────
    V0701_DUPLICATE_DECLARATION,
    V0702_UNDEFINED_VARIABLE,
    V0703_UNKNOWN_FIELD,
    V0704_UNKNOWN_CONSTRUCTOR,
    V0705_TYPE_ARITY_MISMATCH,
    V0706_TRANSPARENT_ALIAS_IMPL, // `impl Norm for Id` where `type Id = Int` (or `[Int]`, or a function type) — the alias name cannot reach dispatch, so the impl would be dead; implement for the underlying type, or use a `newtype`
    V0707_CONSTRUCTOR_MUST_BE_UPPERCASE,
    V0708_SPREAD_ONLY_RECORD_FORBIDDEN,
    V0709_CIRCULAR_TYPE_DEPENDENCY,
    V0711_UNINHABITED_TYPE, // `type Endless = { next: Endless }` — recursion with no base case; no value of it can be built
    V0710_TOP_LEVEL_EXPRESSION, // a bare expression at the top level of a program (only decls allowed); fine in the REPL
    V0712_NOT_A_TYPE_NAME, // `{ x: Eq }` or `type X = Tick` — an ability or effect name in a type position; they are separate namespaces
    V0713_TYPE_ALIAS_OF_NAMED_TYPE,
    // A row is never carried forward: `...` is a lower bound on what a CALLER may
    // pass, and nothing names the extra fields, so a RESULT cannot promise them.
    V0714_OPEN_ROW_NOT_CARRIED, // `type UserId = Int` — a second name for something already named; one shape has one name, so inference has one answer. `newtype` for a distinct type
    V0715_IMPL_TARGET_NOT_A_TYPE, // `impl Describe for Pots` / `impl Describe for Red` / `impl Describe for { x: Int }` — an ability impl goes on a declared type's name

    // ─── Typechecker: misc syntax/desugar (T04xx) ────────────────────────
    T0401_UNKNOWN_OPERATOR,
    T0402_PIPE_PLACEHOLDER_MISUSE,

    // ─── Module loader (M08xx) ───────────────────────────────────────────
    M0801_MODULE_NOT_FOUND,
    M0802_CIRCULAR_DEPENDENCY,
    M0803_NOT_EXPORTED,
    M0804_MODULE_HAS_ERRORS,
    M0805_AMBIGUOUS_MODULE,

    // ─── Validator: comptime (V08xx) ──────────────────────────────────────
    // Grouped by what the author has to DO about it, not one per rule.
    // Two families are deliberately absent because they are reused rather than
    // duplicated: a non-embeddable comptime result reports through the ordinary
    // ability-obligation error (V04xx, including its field-path context), and an
    // effect escaping the thunk reports through the ordinary effect error (V05xx).
    /** `comptime` used as a value: bare reference, partial application, or
     *  redeclared. It must be applied directly at a call site. */
    V0801_COMPTIME_MISUSE,
    /** The `eval` thunk captures a run-time value, which does not exist while
     *  the compiler is running. The thunk must be closed. */
    V0802_COMPTIME_NOT_CLOSED,
    // V0803 is UNUSED pending a decision — see planned_features/content/comptime.md.
    // An annotation is ADOPTED into the inferred row rather than checked against
    // it, so `<*>` on a slot cannot by itself reject a body that performs nothing.
    V0803_COMPTIME_NOT_PERFORMED,
    /** Evaluation failed at build time: the body crashed, or it called
     *  `compile_error`. */
    V0804_COMPTIME_EVAL_FAILED,

    // ─── Validator: macros (V10xx) ────────────────────────────────────────
    /** `name!( … )` names no macro: nothing by that name is imported, or it is
     *  declared in the module that calls it, which is not compiled yet. */
    V1001_MACRO_NOT_FOUND,
    /** The name is a function, but not a macro: its type is not `Macro`, or it
     *  performs an effect. */
    V1002_NOT_A_MACRO,
    /** The macro ran and failed: it raised, or returned code the compiler cannot read. */
    V1003_MACRO_FAILED,
    /** The macro reported a mistake in its input. */
    V1004_MACRO_INPUT_ERROR,

    // ─── Validator: structural (V09xx) ────────────────────────────────────
    V0901_STRUCTURAL_VALIDATION,

    // ─── Internal compiler errors (I00xx) ────────────────────────────────
    I0001_UNKNOWN_TYPECHECK_FAILURE,
    I0002_PIPELINE_NO_TYPED_MODULE,
    I0003_INTERNAL_EMIT_FAILURE,
    /** A runtime guard that is unreachable in a well-typed program was reached:
     *  an operator met an operand of the wrong type, a field read met a
     *  non-record, a match found no arm. Reaching one means the typechecker let
     *  something through, so it is a compiler bug and never user error. */
    I0004_RUNTIME_INVARIANT_VIOLATED,
}

/** Format an [ErrorCode] for display in the error header, e.g. `T0201`. */
fun ErrorCode.display(): String = when (this) {
    ErrorCode.UNCATEGORIZED -> "E0000"  // visible placeholder during migration
    else -> name.substringBefore('_')
}
