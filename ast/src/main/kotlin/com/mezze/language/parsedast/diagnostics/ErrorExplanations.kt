package com.mezze.language.parsedast.diagnostics

fun ErrorCode.explain(): String = when (this) {
    ErrorCode.UNCATEGORIZED ->
        "This error has not yet been assigned a specific code. " +
        "It will be categorized in a future release."

    ErrorCode.P0001_UNTERMINATED_STRING ->
        "A string literal was opened with a quote but never closed. " +
        "Check for a missing closing quote, or an unescaped quote inside the string."

    ErrorCode.P0002_UNEXPECTED_CHARACTER ->
        "The parser encountered a character that is not valid in this position. " +
        "Check for typos, unsupported operators, or encoding issues."

    ErrorCode.P0101_EXPECTED_TOKEN ->
        "The parser expected a specific token (like a closing bracket, comma, or keyword) " +
        "but found something else. Check the surrounding syntax."

    ErrorCode.P0102_EMPTY_LAMBDA_PARAMS ->
        "Lambda parameters cannot be empty. Use `{} -> body` for a unit lambda, " +
        "or provide at least one parameter: `{x} -> body`."

    ErrorCode.P0103_MIXED_TYPED_UNTYPED_PARAMS ->
        "All lambda parameters must either have type annotations or none. " +
        "You cannot mix `{x: Int, y}` — either annotate all or annotate none."

    ErrorCode.P0104_SPREAD_NOT_AT_START ->
        "The spread operator `...record` must appear at the start of a record literal, " +
        "before any explicit field assignments."

    ErrorCode.P0105_LOWERCASE_CONSTRUCTOR ->
        "Variant constructors must start with an uppercase letter. " +
        "Use `Ok` instead of `ok`, `Some` instead of `some`."

    ErrorCode.P0106_NOT_CONSTRAINED_LAMBDA ->
        "This expression is not a valid constrained lambda. " +
        "Check that the `with` clause is properly formed."

    ErrorCode.P0107_INVALID_FRACTION_LITERAL ->
        "The fraction literal is malformed. Fractions use the syntax `1/3` " +
        "where both parts are integer literals."

    ErrorCode.P0108_EMPTY_PARENTHESES ->
        "Empty parentheses `()` are not valid in Mezze. " +
        "For a unit value, use `{}`. For grouping, the parentheses must contain an expression."

    ErrorCode.P0109_REFUTABLE_PATTERN_IN_LET ->
        "This pattern may not match all values and cannot be used in a `let` binding. " +
        "Use `match` for patterns that might fail."

    ErrorCode.P0110_EMPTY_INTERPOLATION ->
        "String interpolation `\\()` must contain an expression. " +
        "Use `\"value is \\(expr)\"` with a non-empty expression."

    ErrorCode.P0111_INVALID_VARIANT_SYNTAX ->
        "Variant type syntax is invalid. Use `type T = | A, B { val: Int }, C |` — " +
        "pipe-delimited, comma-separated constructors."

    ErrorCode.P0112_DO_BLOCK_LAST_STATEMENT_IS_LET ->
        "A `do` block cannot end with a `let` binding. " +
        "The last statement must be an expression that produces the block's value."

    ErrorCode.P0113_DO_BLOCK_LAST_STATEMENT_NEEDS_EXPR ->
        "The last statement in a `do` block must be an expression. " +
        "It determines the block's return value."

    ErrorCode.P0114_DO_BLOCK_EMPTY ->
        "A `do` block cannot be empty. It must contain at least one expression."

    ErrorCode.P0115_PIPE_MISSING_PLACEHOLDER ->
        "A pipe expression `|>` requires a `@` placeholder in the right-hand side " +
        "to mark where the piped value goes: `x |> f { arg = @ }`."

    ErrorCode.P0116_PIPE_MULTIPLE_PLACEHOLDERS ->
        "A pipe expression can only have one `@` placeholder. " +
        "Bind the value first if you need it in multiple positions."

    ErrorCode.P0124_PIPE_PLACEHOLDER_AS_RECEIVER ->
        "`@` in a pipe may be an argument value (`x |> f { arg = @ }`) but not a " +
        "method or field receiver. Write `x.method {}` directly, or pipe into a " +
        "function that takes the value."

    ErrorCode.P0125_INTEGER_LITERAL_OUT_OF_RANGE ->
        "An integer literal is larger than a 64-bit integer can hold " +
        "(max 9223372036854775807, min -9223372036854775808)."

    ErrorCode.P0126_DECL_NAME_ON_NEW_LINE ->
        "A declaration's name must be on the same line as its keyword " +
        "(`let name …`, `type Name …`, `pub let …`). A keyword left alone " +
        "on a line is almost always a typo that would silently absorb the " +
        "next line."

    ErrorCode.P0117_RECORD_FIELD_MISSING_TYPE ->
        "Record type fields must have type annotations: `{ name: Str, age: Int }`."

    ErrorCode.P0118_NAMED_ARGS_REQUIRED ->
        "Mezze uses named arguments for all function calls. " +
        "Use `f { x = 1, y = 2 }` instead of `f(1, 2)`."

    ErrorCode.P0119_ABILITY_LEVEL_CONSTRAINT ->
        "Ability-level constraints like `ability A for 'a with B 'a` are not allowed. " +
        "Put constraints on individual methods instead."

    ErrorCode.P0120_WITH_AFTER_ARROW ->
        "The `with` clause for ability constraints must come before the `->` arrow. " +
        "Use `{x} with Show 'a -> body` not `{x} -> body with Show 'a`."

    ErrorCode.P0137_EFFECT_ROW_MARKER_ORDER ->
        "An effect row reads in one order: the effect NAMES first, then `...` for the open " +
        "tail, then `*` for \"performed and handled here\". So `<..., *>`, `<Tick, ...>`, " +
        "`<Tick, ..., *>` and `<Tick, *>` are all spellings; `<*, ...>` is the same row " +
        "written backwards. The order is fixed so that a row has ONE spelling, and it is " +
        "the order the compiler prints — which matters because a type you are shown has to " +
        "be a type you can write back."

    ErrorCode.P0133_TWO_EFFECT_ROWS ->
        "A function type has ONE effect row, written after its return type. In " +
        "`{} -> {} -> Int <A> <B>` the second row has no arrow of its own to belong to. " +
        "If the RETURNED function performs one effect and the outer function another, " +
        "parenthesise the inner type: `{} -> ({} -> Int <A>) <B>`."

    ErrorCode.P0134_LET_NAME_UPPERCASE ->
        "A `let` name must start with a lowercase letter. Names starting with an uppercase " +
        "letter are constructors (`Some`, `Circle`), so `let Max = 100` could never be used: " +
        "`n > Max` would read `Max` as a variant. Write `let max = 100`."

    ErrorCode.P0135_DO_BLOCK_INCONSISTENT_INDENT ->
        "Every statement in a `do` block must start at the same column. This line is " +
        "indented differently from the block's first statement — line them all up."

    ErrorCode.P0136_MALFORMED_QUOTE ->
        "A quote is a backtick and parentheses, `` `(a + ~b) ``: Mezze code that is a " +
        "`std::syntax` value instead of being run. Inside it, `~x` splices the value of `x` " +
        "and `~( … )` the value of an expression; `...~xs` splices a list into a sequence or " +
        "a record. `~` means nothing outside a quote, and quotes do not nest."

    ErrorCode.P0140_UNCLOSED_DELIMITER ->
        "A `(`, `[` or `{` is opened and never closed: the declaration it is in ends — " +
        "at the next declaration starting in column 1, or at the end of the file — while " +
        "it is still open. The error points at the bracket that is still open; add its " +
        "closer (`)`, `]` or `}`) where the expression it starts should end.\n"

    ErrorCode.P0141_TOO_MANY_PARSE_ERRORS ->
        "The file has more syntax errors than one report lists. The parser stopped " +
        "reading after the last one shown; fix those and check again to see the rest.\n"

    ErrorCode.P0139_NOT_MEZZE_SYNTAX ->
        "This is another language's spelling of something Mezze writes differently.\n\n" +
        "- There is no `not` operator: negate a Bool with its method, `b.not {}` " +
        "(`(a == b).not {}` for an expression).\n" +
        "- There is no `return`: a function's result is the value of its body, and a " +
        "`do` block's result is its last expression.\n" +
        "- There are no tuples: group values in a record, `{ a = 1, b = 2 }`, and read " +
        "a field by its name, `r.a` — never by position (`t.0`).\n"

    ErrorCode.P0138_OR_PATTERN_NESTED ->

        "`|` separates the ALTERNATIVES OF AN ARM, so it belongs between whole " +

            "patterns and not inside one. `Some { val = Red | Pink }` is written " +

            "`Some { val = Red } | Some { val = Pink }`.\n\n" +

            "Each alternative is a pattern in its own right, which is what lets it " +

            "carry its own guard (`Some { val = Red } if n > 0 | …`) and bind its own " +

            "variables. A `|` nested inside a payload could do neither, and would " +

            "read as part of the field's value rather than as a choice of arm."

    ErrorCode.V1001_MACRO_NOT_FOUND ->
        "`name!( … )` calls the macro `name`, which must be imported from another module " +
        "(`use lib::{ name }`, or written `lib::name!( … )`). A macro cannot be declared in the " +
        "module that uses it: it runs while that module is compiled, before it exists."

    ErrorCode.V1002_NOT_A_MACRO ->
        "A macro is a function of type `{ input: MacroInput } -> Expansion` (`std::macro`), with " +
        "no effects: it runs whenever its caller is compiled, the editor included, so it must " +
        "not touch the world. This name is something else."

    ErrorCode.V1003_MACRO_FAILED ->
        "The macro ran and failed — it raised an error, or returned something that is not " +
        "code. This is a problem in the macro, reported here because this is the call that " +
        "made it run."

    ErrorCode.V1004_MACRO_INPUT_ERROR ->
        "The macro read its input and reported a mistake in it, at the place it points to."

    ErrorCode.P0121_LAMBDA_BODY_BARE_LET ->
        "A lambda body cannot start with a bare `let`. " +
        "Wrap the body in a `do` block: `{x} -> do let y = ...; y`."

    ErrorCode.P0122_MATCH_NEEDS_IS ->
        "Mezze uses `match expr is` followed by indented arms. " +
        "Not `match expr { ... }` or `match expr case ...`."

    ErrorCode.P0123_LAMBDA_INLINE_RETURN_TYPE ->
        "Return type annotations go on the binding, not inline in the lambda. " +
        "Use `let f: {Int} -> Int = {x} -> x` not `{x} -> Int do x`."

    ErrorCode.P0127_HAVING_NEEDS_BINDING ->
        "The `having` keyword in a `with` constraint requires a type variable binding: " +
        "`having 'elem = Int`, not `having Int`. The type variable must match " +
        "the one declared in the ability's `having` clause."

    ErrorCode.P0131_NESTING_TOO_DEEP ->
        "The expression or type is nested more deeply than the parser allows. This " +
        "is almost always runaway or unbalanced brackets (`(`/`[`/`{`), or machine- " +
        "generated code. Real code rarely nests more than a handful of levels — " +
        "check your brackets, or break the expression into named `let` bindings. " +
        "The limit exists so deep input fails with THIS message instead of crashing " +
        "the compiler with a stack overflow."

    ErrorCode.P0132_PARSER_LIMIT_EXCEEDED ->
        "The parser did far more work on this input than any valid program requires " +
        "and stopped rather than risk running forever. This almost always means the " +
        "source is malformed or pathological — unbalanced or unterminated brackets/" +
        "quotes, or a runaway generated construct — near the reported position. The " +
        "limit is a safety backstop: the parser is guaranteed to terminate with THIS " +
        "error instead of ever hanging the compiler, editor, or playground."

    ErrorCode.P0130_PIPE_MISSING_RHS ->
        "The `|>` pipe operator needs an expression on its right to pipe the value " +
        "INTO — usually a function call with `@` marking where the piped value goes: " +
        "`x |> f { arg = @ }`. There was nothing valid after the `|>`."

    ErrorCode.P0129_RECORD_FIELD_USES_EQUALS ->
        "In a record LITERAL (a value), fields bind with `=`: `{ a = 1, b = 2 }`. " +
        "A `:` there is a type annotation, which only belongs in a type position " +
        "(`let r: { a: Int } = ...`). Use `=` for the value, or `{ a }` to pun a " +
        "same-named binding into the field."

    ErrorCode.P0128_INVALID_LET_BINDING_TARGET ->
        "The thing between `let` and `=` must be a binding target: a name " +
        "(`let x = ...`), a wildcard to discard the value (`let _ = ...`), or a " +
        "`{ ... }` record-destructuring pattern (`let { x, y } = ...`). A literal or " +
        "expression like `3` can't be bound — name it instead."

    ErrorCode.T0201_TYPE_MISMATCH ->
        "Two types that should be the same are different. This is the most common type error. " +
        "Check that the argument types match the function's parameter types, " +
        "or that both branches of a conditional have the same type."

    ErrorCode.T0202_RECORD_MISSING_FIELDS ->
        "A record value is missing fields that the expected type requires. " +
        "Add the missing fields to the record literal."

    ErrorCode.T0220_RECORD_MULTIPLE_SPREADS ->
        "A record may spread at most one source.\n\n" +
        "A spread carries its source's NAME and its open tail, so `{ ...p, ...q }` has no " +
        "single answer for either: which name does the result wear, and whose unknown fields " +
        "does it carry? A union of their fields would also ADD fields to each source, which a " +
        "spread may not do.\n\n" +
        "`{ ...p }` alone is fine and is the identity. To combine two records, name the fields " +
        "you want from each."

    ErrorCode.T0203_RECORD_EXTRA_FIELDS ->
        "A record value has fields that are not in the expected type. " +
        "Remove the extra fields, or use an open record type with `...row`."

    ErrorCode.T0204_VARIANT_CONSTRUCTOR_ARITY ->
        "A variant constructor was called with the wrong payload. " +
        "Check if the constructor expects data or not."

    ErrorCode.T0205_FIELD_NOT_FOUND ->
        "Attempted to access a field that doesn't exist on this record type. " +
        "Check the field name for typos, or verify the record has this field."

    ErrorCode.T0206_METHOD_NOT_FOUND ->
        "No method with this name was found for the given type. " +
        "Check that the ability providing this method is in scope."

    ErrorCode.T0207_INFINITE_TYPE ->
        "Type inference produced a cyclic type (e.g., 'a = List 'a). " +
        "This usually means a recursive function needs a type annotation."

    ErrorCode.T0208_LITERAL_PATTERN_ON_VARIANT ->
        "A literal value (like a number or string) was used as a pattern " +
        "where a variant constructor was expected."

    ErrorCode.T0209_ABILITY_AS_VALUE ->
        "An ability name was used as a value, but abilities are not values. " +
        "Use the ability's methods directly, or call a function with the appropriate constraint."

    ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH ->
        "The type annotation on a binding doesn't match the inferred type of the body. " +
        "Either fix the annotation or the implementation."

    ErrorCode.T0211_CALLBACK_PARAM_NAMES_MISMATCH ->
        "A callback lambda's parameter names don't match the record field names the caller passes. " +
        "In Mezze, lambda parameter lists ARE record destructuring — writing `{ acc, i } -> body` " +
        "means \"extract fields `acc` and `i` from the argument record\". If the caller passes a " +
        "record with fields `{ acc, x }`, the lambda must destructure those exact field names: " +
        "`{ acc, x } -> body`. Rename the parameters to match, or (when supported) alias with " +
        "`{ acc, x: myLocal } -> ...`."

    ErrorCode.T0212_NOT_A_NEWTYPE ->
        "The `.(...)` construction/destructuring syntax is only for newtypes. " +
        "The name on the left resolved to something else — an ability, effect, variant, record, " +
        "primitive, or was undefined. Use the syntax appropriate to that kind, or import/declare " +
        "a newtype with that name."

    ErrorCode.T0213_UNKNOWN_TYPE ->
        "An uppercase name in a type position resolves to no declaration, import, or builtin. " +
        "Declare it (`type X = ...` / `newtype X = ...`), import it (`use mod::{X}`), or fix the spelling."

    ErrorCode.T0219_EFFECT_ROW_IN_TYPE_ALIAS ->
        "A `type` or `newtype` that names a function type may carry no effect row: " +
        "`type Gen 'a = {} -> 'a` is fine, `{} -> 'a <Sample>` and `{} -> 'a <...>` are " +
        "not. The alias names a SHAPE, and what a particular function of that shape " +
        "performs belongs on the signature that uses it, where a reader can see it. " +
        "A NAMED effect in the alias is invisible at the use site — `{} -> Gen Str " +
        "<Other>` shows one row where there are two — and it cannot be moved to the use " +
        "site inside a type, because a row needs an arrow to own it and `Gen Str` is not one. " +
        "At a binding it can be written after the name: `let f : Gen Str <Other> = …` puts the " +
        "row on the arrow the name stands for. An " +
        "OPEN row hides no particular effect but widens every use of the name to accept " +
        "any effectful function, which is a permissive default better written out than " +
        "left behind a name. Neither is unsound; both are unreadable. A record FIELD " +
        "holding an effectful callback is unaffected: the arrow is the field's, not the " +
        "alias's, and that is how routing and `select` are written."

    ErrorCode.T0214_TYPECHECK_LIMIT_EXCEEDED ->
        "The typechecker recursed further than any real program requires and stopped " +
        "rather than risk overflowing the stack or running away. This almost always " +
        "means a pathological or malformed type — a deeply nested or mutually/self- " +
        "referential shape that expands without bound. Simplify the type, break it into " +
        "named aliases, or check for an unintended recursive definition. The limit is a " +
        "safety backstop: the checker is guaranteed to stop with THIS error instead of " +
        "ever crashing or hanging the compiler, editor, or playground."

    ErrorCode.T0215_AMBIGUOUS_ABILITY_TYPE ->
        "An ability method was called, but which impl to use is decided by a type " +
        "that appears in neither the function's parameters nor its result. Nothing at " +
        "a call site can pin that type down, so the method could never be dispatched. " +
        "This most often happens with a method that dispatches on what it RETURNS — " +
        " and friends — where the target type has to be written somewhere. " +
        "Annotate the binding or the function's return type to say which type you " +
        "mean, and the call resolves."

    ErrorCode.T0301_UNBOUND_TYPE_VAR ->
        "A type variable in an annotation is not bound by any parameter. " +
        "All type variables must appear in the function's parameter types."

    ErrorCode.T0302_CANNOT_APPLY_NON_FUNCTION ->
        "Attempted to call something that is not a function. " +
        "Check that the expression before `{ ... }` is a function."

    ErrorCode.T0303_OPEN_RECORD_FIELD_MISSING ->
        "Reading a field an open record's type does not list. A `...` written in a record type " +
        "is fields that exist but that you cannot see: in a parameter, the function cannot see " +
        "the caller's other fields; in a return type or a value's annotation " +
        "(`-> { name: Str, ... }`, `let v: { name: Str, ... } = ...`), the user cannot see the " +
        "maker's. Read only the fields the type lists, list the field in the type, or, to give a " +
        "caller its own fields back, name the row in both places: " +
        "`{ r: { name: Str, ...'r } } -> { name: Str, ...'r }`."

    ErrorCode.T0304_DUPLICATE_RECORD_FIELD ->
        "A record literal lists the same field name more than once, e.g. `{ a = 1, a = 2 }`. " +
        "Each field must appear at most once. Remove the duplicate or rename it."

    ErrorCode.T0305_DUPLICATE_LAMBDA_PARAM ->
        "A lambda lists the same parameter name more than once, e.g. `{ x, x } -> x`. " +
        "Each parameter must have a distinct name."

    ErrorCode.T0306_SHADOWED_BINDING_IN_SCOPE ->
        "A `let` reuses a name that is already bound in the same function scope — " +
        "either the enclosing lambda's parameter, or a name bound earlier in the same " +
        "do-block (e.g. `{x} -> do { let x = 1; ... }`). This silently overwrites the " +
        "earlier binding, which is almost always a mistake. Rename one of them. " +
        "(Shadowing an OUTER/nested-scope name, like a top-level `let` or a name from " +
        "an enclosing function, is still allowed.)"

    ErrorCode.V0401_ABILITY_NOT_DEFINED ->
        "Referenced an ability that doesn't exist. " +
        "Check the ability name and that it's imported."

    ErrorCode.V0402_ABILITY_NOT_SATISFIED ->
        "A required ability constraint is not satisfied. " +
        "An implementation of the ability for the given type must be in scope."

    ErrorCode.V0403_DUPLICATE_ABILITY_DECL ->
        "An ability with this name is already declared. " +
        "Each ability name must be unique within its module."

    ErrorCode.V0404_IMPL_MISSING_METHOD ->
        "An ability implementation is missing a required method. " +
        "All methods declared in the ability must be implemented."

    ErrorCode.V0405_IMPL_EXTRA_METHOD ->
        "An ability implementation defines a method that is not part of the ability declaration."

    ErrorCode.V0406_ORPHAN_INSTANCE ->
        "An ability implementation must be defined in the same module as either " +
        "the ability or the type it's implemented for (orphan rule)."

    ErrorCode.V0407_OVERLAPPING_INSTANCE ->
        "Multiple implementations of the same ability for the same type. " +
        "Only one implementation per ability-type pair is allowed."

    ErrorCode.V0408_NO_IMPLEMENTATION ->
        "No implementation found for a required ability. " +
        "Provide an `impl` block or import one."

    ErrorCode.V0409_ABILITY_USED_AS_VALUE ->
        "An ability name was used where a value is expected. " +
        "Abilities are type-level constructs, not runtime values."

    ErrorCode.V0410_ABILITY_LEVEL_CONSTRAINT_FORBIDDEN ->
        "Ability-level constraints are not supported. " +
        "Put constraints on individual methods instead."

    ErrorCode.V0411_POLYMORPHIC_EFFECT_IN_ABILITY_OP ->
        "Ability operations cannot declare polymorphic effects. " +
        "Effect types in ability methods must be concrete."

    ErrorCode.V0412_PERFORMED_MARKER_IN_ABILITY_OP ->
        "Ability operations cannot use `perform` markers."

    ErrorCode.V0413_MISSING_ASSOCIATED_TYPE_BINDING ->
        "An ability implementation is missing a required associated type binding."

    ErrorCode.V0414_EXTRA_ASSOCIATED_TYPE_BINDING ->
        "An ability implementation provides an associated type binding that is not declared in the ability."

    ErrorCode.V0415_IMPL_OP_MUST_BE_LAMBDA ->
        "Ability implementation operations must be lambdas (function values)."

    ErrorCode.V0416_ABILITY_OP_RECORD_PARAM_REQUIRED ->
        "Ability operations must take a record parameter, not positional arguments."

    ErrorCode.V0417_TYPE_VAR_FORBIDDEN_IN_CONCRETE_IMPL ->
        "A concrete ability implementation cannot use type variables. " +
        "The implementation type must be fully concrete."

    ErrorCode.V0418_INHERENT_IMPL_ON_UNDEFINED_TYPE ->
        "An inherent impl block references a type that is not defined in this module."

    ErrorCode.V0419_IMPL_METHOD_FIELD_CONFLICT ->
        "An impl method name conflicts with a record field of the same name."

    ErrorCode.V0420_ABILITY_METHOD_SHADOWS_BUILTIN_OPERATOR ->
        "An ability impl declares a method that the target type already resolves through a " +
        "more-authoritative provider, so the impl's method could never run. Either the name " +
        "is a built-in operator (add, sub, mul, div, mod, eq, neq, lt, le, gt, ge, and, or) — " +
        "which a call compiles to directly, bypassing the impl — or the type already has an " +
        "inherent method of that name (e.g. neg/not on Int/Bool). Rename the ability method."

    ErrorCode.V0421_IMPL_EFFECT_MISMATCH ->
        "An ability impl operation's effects don't match the ability's declared effect contract. " +
        "If the ability op declares a concrete effect like `<Storage>`, every impl must carry exactly that effect. " +
        "If the ability op is pure (no effect annotation), every impl must also be pure. " +
        "If the ability op uses `<E, ...>`, the impl must include E but may add others. " +
        "Only `<...>` (fully polymorphic) allows the impl to choose freely."

    ErrorCode.V0423_IMPL_OP_UNKNOWN_PARAM ->
        "An ability impl operation binds a parameter name the ability does not declare. " +
        "Arguments in Mezze are records matched by NAME, so a parameter the ability never " +
        "declares is never supplied: the body binds a field that does not arrive, and the " +
        "operation becomes a partial application instead of returning its declared type. " +
        "Rename the parameter to the one the ability declares (e.g. `Eq.eq` takes `{ it, r }`)."

    ErrorCode.V0424_RECEIVERLESS_OP_METHOD_CALL ->
        "An ability operation that declares no `it` parameter was called with method " +
        "syntax. `it` IS the receiver, so an operation without it has nowhere for a " +
        "receiver to land: the value before the dot would be evaluated, used only to " +
        "choose the implementation, and then discarded — a type annotation smuggled into " +
        "value position. Call it qualified instead (`Ability.op { … }`), where the type " +
        "the call PRODUCES chooses the implementation, as `NumZero.zero {}` does. If the " +
        "operation should take a receiver, declare it: `op: { it: 'a, … } -> …`."

    ErrorCode.V0501_EFFECT_NOT_HANDLED ->
        "A performed effect is not handled. Nothing above an entry point can handle it, " +
        "so it would leak at run time as a suspended value instead of a result. Wrap the " +
        "code that performs it in `perform <Performer> in …` with a performer for that effect."

    ErrorCode.V0502_TOP_LEVEL_PERFORM ->
        "Effects cannot be performed at the top level of a module. " +
        "Perform must occur inside a function whose effect is declared or handled."

    ErrorCode.V0504_HERMETIC_EFFECT_CONFLICT ->
        "A hermetic function (pure) cannot perform effects. " +
        "Remove the effect or mark the function as effectful."

    ErrorCode.V0505_EFFECT_NOT_DEFINED ->
        "Referenced an effect that doesn't exist. " +
        "Check the effect name and that it's imported."

    ErrorCode.V0506_SCOPED_EFFECT_INIT_FINALIZE_REQUIRED ->
        "A scoped effect requires both `init` and `finalize` handlers."

    ErrorCode.V0507_HANDLER_DUPLICATE ->
        "Duplicate handler for the same effect operation. " +
        "Each operation can only be handled once per `handle` block."

    ErrorCode.V0508_HANDLER_ON_PURE_EXPR ->
        "A handle block wraps an expression that doesn't perform any effects. " +
        "The handler is unnecessary."

    ErrorCode.V0509_HANDLER_EFFECT_MISMATCH ->
        "The handler handles an effect that the body doesn't perform."

    ErrorCode.V0503_HANDLER_BINDING_NOT_IN_TAIL_POSITION ->
        "`cont.resume` and `cont.abort` must be the last thing an effect operation's " +
        "body does, and neither they nor `cont` itself can be stored or passed as " +
        "values: the runtime holds the continuation, a handler never does. " +
        "`cont.resume { val = X }` hands X back as the operation's result (falling off " +
        "the body with X does the same), while `cont.abort { val = X }` ends the whole " +
        "`perform` block. So work placed after `cont.resume` runs BEFORE the resumed " +
        "computation, a second one replaces the first value instead of running the " +
        "body again, and anything after `cont.abort` is unreachable. Compute what you " +
        "need first and finish with a single call. One per `match` or `if` arm is " +
        "fine — each arm is its own tail. `cont.park` is not restricted: it is an " +
        "ordinary call that returns a `ParkOutcome`."

    ErrorCode.V0510_HANDLER_UNNECESSARY ->
        "This handler can never fire: the `perform` body performs no effect. " +
        "Move the effectful call inside the body, or remove the `perform`."

    ErrorCode.V0601_NON_EXHAUSTIVE_MATCH ->
        "This match expression doesn't cover all possible cases. " +
        "Add missing patterns or a wildcard `_` catch-all arm."

    ErrorCode.V0602_NON_EXHAUSTIVE_RECORD_PATTERN ->
        "A record pattern doesn't bind all fields of the record type. " +
        "Add the missing field patterns or use `...` to ignore remaining fields."

    ErrorCode.V0603_UNREACHABLE_PATTERN ->
        "This match arm can never be reached because a previous arm already covers " +
        "all the same cases. Consider removing it."

    ErrorCode.V0604_CONSTRUCTOR_NO_PAYLOAD ->
        "This variant constructor was used with a payload in a pattern, " +
        "but it was declared without one."

    ErrorCode.V0605_OR_PATTERN_BINDS_DIFFERENT_VARS ->
        "Both sides of an or-pattern (`A | B`) must bind the same set of variables."

    ErrorCode.V0606_NON_LINEAR_PATTERN ->
        "A pattern may not bind the same variable name twice (`A { x = n, y = n }`). " +
        "Each binding must be distinct — the two occurrences could have different types. " +
        "Use `_` for a value you want to ignore."

    ErrorCode.V0701_DUPLICATE_DECLARATION ->
        "A binding with this name already exists in this scope. " +
        "Choose a different name or shadow intentionally with a nested scope."

    ErrorCode.V0702_UNDEFINED_VARIABLE ->
        "Referenced a variable or function that is not defined. " +
        "Check the name for typos, or add a `use` import."

    ErrorCode.V0703_UNKNOWN_FIELD ->
        "Referenced a field name that doesn't exist on the given record type."

    ErrorCode.V0704_UNKNOWN_CONSTRUCTOR ->
        "Referenced a variant constructor that doesn't exist. " +
        "Check the name and that the type is imported."

    ErrorCode.V0705_TYPE_ARITY_MISMATCH ->

        "A type constructor was applied with the wrong number of type arguments.\n\n" +

            "`Option` takes one, `Result` takes two, `Int` takes none, and a type " +

            "you declare takes as many as it writes parameters. The count has to " +

            "match exactly — a missing argument is NOT inferred.\n\n" +

            "Both directions matter, and neither is harmless:\n\n" +

            "  Option Int Str   the surplus argument is kept, not dropped, so this\n" +
            "                   is a type that unifies with neither `Option Int`\n" +
            "                   nor `Option Int Bool` — a typo silently becomes a\n" +
            "                   new, incompatible type instead of an error\n\n" +

            "  Option           the parameter is left FREE, so each use site can\n" +
            "                   settle it differently and nothing ties them\n" +
            "                   together\n\n" +

            "  Int Str          `Int` takes nothing; the application itself is the\n" +
            "                   mistake, so write `Int`\n\n" +

            "To leave an argument genuinely open, name a type VARIABLE for it — " +

            "`Option 'a` — which says the parameter is yours to choose and keeps " +

            "it one type throughout."

    ErrorCode.V0422_INHERENT_METHOD_SHADOWS_DERIVED_OP ->

        "An inherent method took the name of an operation the compiler DERIVES " +

            "for every type.\n\n" +

            "Two abilities are derived for everything: `Inspect` (`to_dbg`) and " +

            "`Hash` (`hash`). They are in scope whether or not you import them, " +

            "so an inherent method of the same name does not add a method — it " +

            "REPLACES the derived one, and does so silently:\n\n" +

            "  newtype Secret = Int\n" +
            "  Secret.(7).to_dbg {}                      # Secret.(7)\n\n" +

            "  impl Secret where { to_dbg = { it: Secret } -> \"<hidden>\" }\n" +
            "  Secret.(7).to_dbg {}                      # <hidden>\n\n" +

            "Nothing reported that the second one had displaced a compiler-derived " +

            "op, which is why it is refused now. Rename the method.\n\n" +

            "Implementing the ABILITY is not the way round it: `impl Inspect for " +

            "Secret` is refused by V0407, because the derived impl already " +

            "provides it. So `to_dbg` and `hash` render what the compiler decides, " +

            "for every type, and that is deliberate — a newtype's `to_dbg` shows " +

            "its payload because opacity here means TYPE ABSTRACTION (no code may " +

            "depend on the representation) rather than secrecy."

    ErrorCode.V0713_TYPE_ALIAS_OF_NAMED_TYPE ->

        "ONE SHAPE, ONE NAME — so that inference has exactly one answer.\n\n" +

            "  type Person = { name: Str, age: Int }\n" +
            "  let x = { name = \"Ada\", age = 32 }      # infers Person\n\n" +

            "That works only because the shape has exactly ONE name. A second " +

            "name for the same thing turns adoption into a choice, and a choice " +

            "is what inference cannot make on your behalf. So a `type` may name a " +

            "shape that has NONE, and may never rename something already named.\n\n" +

            "REFUSED — already named:\n\n" +

            "  type UserId = Int                      a primitive has a name\n" +
            "  type Ids    = [Int]                     built only from builtins\n" +
            "  type N      = Nat                       a newtype is already distinct\n" +
            "  type P2     = P                         a second name for P\n" +
            "  type Res    = Result Response Error     an applied name keeps its\n" +
            "                                          identity through an alias\n\n" +

            "ACCEPTED — naming something nameless:\n\n" +

            "  type Person  = { name: Str, age: Int }  a record declaration\n" +
            "  type Colour  = | R, G, B |              a variant declaration\n" +
            "  type Handler = { req: Req } -> Resp     a function type has no\n" +
            "                                          identity of its own\n" +
            "  type Rows    = [Row]                    a collection of YOUR type\n\n" +

            "`newtype` is the construct for a distinct type, and it costs one " +

            "line. Unlike a `type`, its name SURVIVES: it appears in inference, " +

            "in error messages and in your module's public signature, and it can " +

            "carry impls. A `type` that merely renames is erased before any of " +

            "that happens — `type UserId = Int` never reaches a signature, a " +

            "diagnostic or a hover, so it is a comment the compiler spell-checks.\n\n" +

            "The two accepted odd ones out, for the record. A FUNCTION type is " +

            "genuinely nameless, so an alias gives it a first name — though the " +

            "name still does not survive, which is why V0706 refuses an impl on " +

            "one. A SEQ alias's name is dropped too, so it cannot create a second " +

            "identity for anything; it is allowed when the element is a type you " +

            "declared, because naming a collection of your own things says " +

            "something, and refused when it is builtins all the way down."


    ErrorCode.V0425_EQ_WITHOUT_HASH ->
        "A type writes its own `Eq` but not a `Hash`. A hash container buckets by `hash` and " +
        "compares by `eq`, so a custom equality left with the derived structural hash lets two " +
        "equal values hash apart and both be kept. Write an `impl Hash` that agrees with the `Eq`."

    ErrorCode.V0515_HANDLER_TYPE_MISMATCH ->
        "A performer binds its effect's associated type (`having 'error = Small`) to a type that " +
        "does not cover what the handled body throws. Widen the binding, or use a performer whose " +
        "binding covers every value thrown."

    ErrorCode.V0715_IMPL_TARGET_NOT_A_TYPE ->
        "An ability impl is for something that is not a declared type: a misspelt type name, a bare " +
        "tag, or an inline shape. `impl Ability for Name` attaches the methods to the type called " +
        "`Name`, so name a type declared with `type` or `newtype`."

    ErrorCode.V0714_OPEN_ROW_NOT_CARRIED ->
        "An open effect row is not carried where it would have to be. A `<...>` written in a " +
        "signature stands for whatever its CALLER chooses, so a function that performs what " +
        "two different such rows stand for has no one row to carry both, and a scheduler " +
        "hook that calls a function whose row is left open runs outside the code that " +
        "installed its handlers, where nothing handles what that row may hold. Leave the " +
        "inner function unannotated so its row is inferred, pass the outer callback to it " +
        "as an argument, or give the function a closed row. (A record's open row is " +
        "carried: a spread of `{ name: Str, ...'r }` is `{ name: Str, ...'r }`.)"
    ErrorCode.V0712_NOT_A_TYPE_NAME ->

        "An ability or an effect was written where a type belongs. Types, " +

            "abilities and effects are SEPARATE NAMESPACES, so a name declared in " +

            "one does not stand in for another.\n\n" +

            "An ability names what a type can DO, so it goes in a constraint and " +

            "leaves the type a variable:\n\n" +

            "  { it: Eq } -> Int            no — `Eq` is not a type\n" +
            "  { it: 'a } -> Int with Eq 'a yes — any 'a that has `Eq`\n\n" +

            "An effect names what a function PERFORMS, so it goes in the effect " +

            "row:\n\n" +

            "  { v: Log } -> Int            no — `Log` is not a type\n" +
            "  { } -> Int <Log>             yes — performs `Log`\n\n" +

            "There is no way to write \"some value whose type has this ability\" as " +

            "a type on its own. That would need a boxed existential — Rust's " +

            "`dyn Trait` — and the language has no such form, which is why naming " +

            "the ability is refused rather than reinterpreted."

    ErrorCode.V0706_TRANSPARENT_ALIAS_IMPL ->

        "A `type` is a SPELLING, not a new type. It is transparent everywhere, " +

            "so `type Id = Int` lets any `Int` be passed where an `Id` is asked " +

            "for, and back again — it enforces nothing.\n\n" +

            "It also cannot carry an impl. An impl needs its target to keep an " +

            "IDENTITY that a receiver can be matched against. A record or variant " +

            "type keeps one; a primitive, a sequence and a function type have " +
            "nowhere to record it, so the alias " +

            "name never reaches dispatch and the impl would be silently dead.\n\n" +

            "`newtype Id = Int` is the distinct type: nominal, opaque, erased at " +

            "runtime, and it carries impls. Or write `Int` directly where a plain " +

            "integer is what is meant."

    ErrorCode.V0707_CONSTRUCTOR_MUST_BE_UPPERCASE ->
        "Variant constructors must start with an uppercase letter."

    ErrorCode.V0708_SPREAD_ONLY_RECORD_FORBIDDEN ->
        "A record literal with only a spread and no explicit fields is not allowed."

    ErrorCode.V0709_CIRCULAR_TYPE_DEPENDENCY ->
        "Types form a circular dependency. " +
        "Break the cycle by introducing an indirection (e.g., via a type parameter)."

    ErrorCode.V0711_UNINHABITED_TYPE ->

        "The type is recursive with no BASE CASE, so no value of it can ever " +

            "be built: every value would need another value of the same type " +

            "inside it, forever.\n\n" +

            "Recursion needs somewhere to STOP. A variant stops at an arm that " +

            "does not recurse; a record stops by making the recursive field " +

            "optional or a sequence, since both can be empty:\n\n" +

            "    type Tree = | Leaf, Node { l: Tree, r: Tree } |\n" +

            "    type Node = { n: Int, next: Option Node }\n" +

            "    type Tree = { kids: [Tree] }\n\n" +

            "Refused at the DECLARATION because the alternative is worse: the " +

            "type checks fine and the error arrives at construction, as a " +

            "mismatch about the innermost value rather than about the type."

    ErrorCode.V0710_TOP_LEVEL_EXPRESSION ->
        "The top level of a program is for DECLARATIONS — `let`, `type`, `effect`, " +
        "`ability`, `impl`, `use`. A bare expression here (like a call `f { ... }`) " +
        "has nothing to run it, so it never executes. Put it inside a function and " +
        "make that your entry point: `let main = {} -> ...`. (A bare expression is " +
        "fine in the REPL, where it IS the thing being evaluated — this only applies " +
        "to a program.)"

    ErrorCode.T0401_UNKNOWN_OPERATOR ->
        "This operator is not recognized. Check that it's a valid Mezze operator."

    ErrorCode.T0402_PIPE_PLACEHOLDER_MISUSE ->
        "The `_` placeholder can only be used in a pipe expression's right-hand side."

    ErrorCode.M0801_MODULE_NOT_FOUND ->
        "The imported module could not be found on the module search path. " +
        "Check the module path and that the file exists."

    ErrorCode.M0802_CIRCULAR_DEPENDENCY ->
        "Modules form a circular import chain. " +
        "Break the cycle by restructuring the modules."

    ErrorCode.M0803_NOT_EXPORTED ->
        "The imported name is not exported by the module. " +
        "Check that the binding is declared `pub` in the source module."

    ErrorCode.M0804_MODULE_HAS_ERRORS ->
        "Something this module needs from an imported module failed there. A declaration of that module " +
        "that did not parse or check — a value, a type, an ability, an effect, an impl, a performer — is " +
        "missing until it is fixed, and so is every declaration of it that uses one (a function whose type " +
        "names a failed type, an impl for it, a performer of a failed effect). Importing one, or calling an " +
        "operation a failed impl would give, is this error, which says where the fault is: fix it there. " +
        "The rest of the module is imported as usual. When the module fails as a whole — it is in an import " +
        "cycle, or its fault is in a `use` or belongs to no one declaration — nothing of it is imported, and " +
        "the error at the `use` says why."

    ErrorCode.M0805_AMBIGUOUS_MODULE ->
        "A module path resolved to more than one source — e.g. a local file and a " +
        "dependency, or a name that matches both. A path must name exactly one " +
        "module. Rename one of them, or disambiguate with `use … as`."

    ErrorCode.V0801_COMPTIME_MISUSE ->
        "`comptime` must be applied directly at a call site — it is not a value. " +
        "Its whole mechanism is that the call site is replaced by the result it " +
        "computes, so there is nothing to pass around, partially apply, or store. " +
        "Write `comptime { eval = {} -> ... }` at the point where you want the " +
        "value. The name is also reserved, so it cannot be redeclared."

    ErrorCode.V0802_COMPTIME_NOT_CLOSED ->
        "The `eval` thunk captures a value that will not exist until the program " +
        "runs, but `comptime` evaluates while the program is still being compiled. " +
        "Anything reachable from an enclosing function's parameters or locals is a " +
        "run-time value. Top-level functions and values are fine. Either move the " +
        "computation out to the top level, or do it at run time instead."

    ErrorCode.V0803_COMPTIME_NOT_PERFORMED ->
        "`comptime`'s `eval` slot is declared `<*>`: the body performs effects " +
        "and handles them itself, so that nothing escapes into the compiled " +
        "program. A body that performs nothing does not meet that — and it is " +
        "not the same as being pure, since a pure body and a fully-discharged " +
        "one leave the same empty residual row. Say which you mean: perform the " +
        "effects the computation needs, or discharge `NoOp` if it needs none."

    ErrorCode.V0804_COMPTIME_EVAL_FAILED ->
        "Evaluating a `comptime` block failed while compiling. Either the body " +
        "raised — the trace shows where — or it called `compile_error` " +
        "deliberately. Note that a `Result` is DATA, not a failure: returning " +
        "`Err { ... }` embeds the error value and does not stop the build. Only a " +
        "crash or an explicit `compile_error` does."

    ErrorCode.V0901_STRUCTURAL_VALIDATION ->
        "A structural validation check failed. " +
        "This is a catch-all for miscellaneous validation errors."

    ErrorCode.T0216_AMBIGUOUS_DISPATCH ->
        "Two implementations apply to this call with the same priority, and the " +
        "receiver's type does not say which one to use. Make the receiver's type " +
        "specific enough to choose, or remove the overlapping implementation."

    ErrorCode.T0217_FOREIGN_HANDLE_NOT_STRUCTURAL ->
        "A polyglot foreign handle is an opaque reference into the guest language, " +
        "not a Mezze structure, so it cannot be used where a `Result`, a record, a " +
        "variant, a function or a primitive is required. A producer — `eval_raw`, or " +
        "a member operation like `read_member` — yields the bare error-carrying " +
        "handle, so declaring the operation `-> Result <Lang>Foreign InteropError` " +
        "and returning it directly would make the declaration a lie: a caller's " +
        "`match … is Ok/Err` would then find no variant tag at runtime. Cross the " +
        "boundary explicitly first — `std::polyglot::core::lift` turns the handle " +
        "into a real `Result`, and a coercion such as `.as_int{}` or `.str{}` turns " +
        "it into a concrete primitive `Result`."

    ErrorCode.T0218_UNTYPED_NATIVE ->
        "A native runs host code the type checker cannot see, so its type must be " +
        "written down: a typed wrapper `let f: { … } -> T = { … } -> __native_f { … }` " +
        "that passes its parameters straight through, or an operation whose declared " +
        "signature is the native's. A native typed only by how its result is used — " +
        "a field read off it, a value dropped as a statement — has a type nothing " +
        "checks against what the host returns."

    ErrorCode.V0511_SCOPED_HANDLER_ESCAPES ->
        "A `perform` over a SCOPED performer yielded a function. A scoped performer " +
        "declares `initialize_scope`, and the matching `finalize_scope` tears its " +
        "`scope` down when the block exits — `PooledHttpClient` closes its connection " +
        "pool there. A function returned out of the block carries these handlers, so " +
        "calling it afterwards runs the performer's operations against a scope that " +
        "has already been finalized. Call it inside the block, or return its RESULT " +
        "instead of the function. Returning a function from an UNSCOPED `perform` is " +
        "fine: there is no finalizer for it to outlive."

    ErrorCode.V0512_ENTRY_SIGNATURE ->
        "The entry named by Mezze.toml's `entry = \"…\"` must exist and be a function of " +
        "type `{} -> {} <*>`: no parameters, returns `{}`, and handles every effect it performs " +
        "(that last part is V0514). A program's result is what it does, not what it returns."

    ErrorCode.V0514_ENTRY_EFFECT_UNHANDLED ->
        "The entry named by Mezze.toml's `entry = \"…\"` performs an effect it does not handle, " +
        "or has an open effect row that could carry one. The entry is the top of the program: " +
        "there is no caller to handle what it leaves, so it would leak at run time as a suspended " +
        "value instead of a result. Wrap the body in `perform <Performer> in …` with a performer " +
        "for each effect, and give the entry a closed row: `{} -> {} <*>`."

    ErrorCode.V0513_PARK_THROUGH_NATIVE -> """
        A callback that performs an effect a cont-capable performer (one that mentions
        `cont`, such as `CoopAsync`) may PARK on was handed to a native function that
        runs it synchronously — `seq::for_each`, `iter::map`, `seq::fold` and the rest.
        A native frame cannot be suspended through, so a park inside the callback
        would be lost along with the rest of the callback. Until natives are
        resumable (C4 of the continuations design), run the loop in Mezze — a
        `match`, recursion, or `iter` — or keep the callback free of that effect.
        The same program compiles under a performer that never parks (`LoomAsync`).
    """.trimIndent()

    ErrorCode.I0001_UNKNOWN_TYPECHECK_FAILURE ->
        "An unexpected internal error occurred during type checking. " +
        "This is a compiler bug — please report it."

    ErrorCode.I0002_PIPELINE_NO_TYPED_MODULE ->
        "The type checking pipeline did not produce a typed module. " +
        "This is an internal compiler error — please report it."

    ErrorCode.I0003_INTERNAL_EMIT_FAILURE ->
        "Building the typed AST, deriving a codec, or lowering to IR failed for a " +
        "reason that is not a diagnostic about your program. The message names the " +
        "phase and the underlying exception; `--verbose` prints the full trace. " +
        "This is a compiler bug — please report it."

    ErrorCode.I0004_RUNTIME_INVARIANT_VIOLATED ->
        "While running, the program reached a guard that cannot be reached in a " +
        "well-typed program: an operator met an operand of the wrong type, a field " +
        "read met something that is not a record, or a match found no arm. Every " +
        "one of those is ruled out by type checking, so reaching one means the " +
        "typechecker accepted a program it should have refused. The message says " +
        "what was found, in Mezze's own types; `--verbose` prints the internal " +
        "trace. This is a compiler bug, not a mistake in your program — please " +
        "report it with the program that triggered it."
}

fun explainErrorCode(codeStr: String): String? {
    val code = ErrorCode.entries.find { it.display() == codeStr || it.name == codeStr }
        ?: return null
    return """
        |${code.display()} (${code.name})
        |
        |${code.explain()}
    """.trimMargin()
}
