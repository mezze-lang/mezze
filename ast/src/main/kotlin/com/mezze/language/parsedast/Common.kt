package com.mezze.language.parsedast

import kotlinx.serialization.Serializable

/**
 * The token that separates segments in a module path: `a::b::c`.
 * Defined here, in the AST module, so every layer (parser, typechecker,
 * codebase, lsp) speaks the same separator without hardcoded literals.
 */
const val MODULE_PATH_SEPARATOR = "::"

/**
 * The root namespace for the standard library. Modules whose path starts
 * with `STDLIB_NAMESPACE_PREFIX` (= "std::") are stdlib, never user code.
 */
const val STDLIB_NAMESPACE = "std"
const val STDLIB_NAMESPACE_PREFIX = "$STDLIB_NAMESPACE$MODULE_PATH_SEPARATOR"

/**
 * Module path segments — e.g., std::collections::list = ["std", "collections", "list"]
 */
@Serializable
data class ParsedModulePath(
    val segments: List<String>
) {
    val shortName: String get() = segments.last()
    override fun toString(): String = segments.joinToString(MODULE_PATH_SEPARATOR)
}

/**
 * Qualified reference to an effect, ability, performer, or type.
 *
 * Examples:
 * - `Console` → localName="Console", qualifier=null
 * - `log::Console` → localName="Console", qualifier=["log"]
 * - `std::effects::log::Console` → localName="Console", qualifier=["std","effects","log"]
 */
@Serializable
data class ParsedQualifiedRef(
    val localName: String,
    val qualifier: ParsedModulePath? = null,
    val loc: Loc
) {
    val isQualified: Boolean get() = qualifier != null
    override fun toString(): String =
        if (qualifier != null) "$qualifier::$localName" else localName
}

/**
 * Import path.
 */
@Serializable
sealed interface ParsedUsePath {
    val loc: Loc
    /** One per module-path segment, in order; empty when not known (a synthesised or quoted `use`). */
    val segmentLocs: List<Loc>

    /** Simple module import: `use std::int` */
    @Serializable
    data class Module(
        val path: ParsedModulePath,
        override val loc: Loc,
        /** Where each of [path]'s segments is written, when parsed from source: what an import error points at. */
        override val segmentLocs: List<Loc> = emptyList(),
    ) : ParsedUsePath

    /** Selective import: `use std::int::{add, multiply as mul}` */
    @Serializable
    data class Selective(
        val modulePath: ParsedModulePath,
        val items: List<ParsedImportItem>,
        override val loc: Loc,
        /** Where each of [modulePath]'s segments is written, when parsed from source. */
        override val segmentLocs: List<Loc> = emptyList(),
    ) : ParsedUsePath
}

/**
 * An item in a selective import.
 *
 * Examples:
 * - `add` → name="add", alias=null
 * - `multiply as mul` → name="multiply", alias="mul"
 */
@Serializable
data class ParsedImportItem(
    val name: String,
    val alias: String? = null,
    val loc: Loc
)

/**
 * String interpolation part — literal text or expression.
 */
@Serializable
sealed interface ParsedStringPart {
    @Serializable
    data class Literal(val value: String) : ParsedStringPart

    @Serializable
    data class Interpolation(val expr: ParsedExpr) : ParsedStringPart
}

/**
 * Seq element — regular or spread.
 */
@Serializable
sealed interface ParsedSeqElement {
    @Serializable
    data class Regular(val expr: ParsedExpr) : ParsedSeqElement

    @Serializable
    data class Spread(val expr: ParsedExpr, val loc: Loc) : ParsedSeqElement
}

/**
 * Record literal entry — field (with optional punning) or spread.
 */
@Serializable
sealed interface ParsedRecordEntry {
    /**
     * Field entry: `x = expr` or just `x` (punning, value=null).
     */
    @Serializable
    data class Field(
        val name: String,
        val value: ParsedExpr?,
        val loc: Loc,
        // Comments preserved for the formatter on multi-line records. Hash-excluded.
        val leadingComments: List<ParsedComment> = emptyList(),
        val trailingComment: ParsedComment? = null,
    ) : ParsedRecordEntry

    /**
     * Spread entry: `...expr`
     */
    @Serializable
    data class Spread(
        val expr: ParsedExpr,
        val loc: Loc,
        val leadingComments: List<ParsedComment> = emptyList(),
        val trailingComment: ParsedComment? = null,
    ) : ParsedRecordEntry
}

/**
 * Handler reference in a perform expression.
 *
 * Examples:
 * - `perform Console in ...` → performer=Console, params=null
 * - `perform SeededRandom {seed = 42} in ...` → performer=SeededRandom, params={seed=42}
 * - `perform log::Console in ...` → performer=log::Console, params=null
 */
@Serializable
data class ParsedPerformHandler(
    val performer: ParsedQualifiedRef,
    val params: ParsedRecordLit? = null
)

/**
 * Lambda parameter forms.
 */
@Serializable
sealed interface ParsedLambdaParams {
    /**
     * Typed parameters: `{ x: Int, y: Str }`
     */
    @Serializable
    data class Typed(val fields: List<ParsedRecordTypeEntry>) : ParsedLambdaParams

    /**
     * Untyped parameters: `{ x, y }` or `{ x, y, ... }`
     *
     * `nameLocs` carries per-name source locations. Older serialized
     * forms / hand-built ASTs may leave it empty — consumers that need
     * positions must tolerate `nameLocs.size != names.size` and fall
     * back to the lambda's own `loc`. Populated by the parser; used by
     * TypedAstBuilder to give each TypedParam its own narrow loc so
     * hover/go-to-definition land on the right param token.
     */
    @Serializable
    data class Untyped(
        val names: List<String>,
        val isOpen: Boolean = false,
        val nameLocs: List<Loc> = emptyList()
    ) : ParsedLambdaParams
}

/**
 * Ability constraint on a function.
 *
 * Examples:
 * - `with Eq 'a` → abilityName="Eq", typeArgs=['a]
 * - `with Container 'c having 'item = Int` → abilityName="Container", typeArgs=['c], associatedTypeBindings={'item: Int}
 */
@Serializable
data class ParsedFnAbilityConstraint(
    val abilityName: String,
    val typeArgs: List<ParsedTypeAnnotation> = emptyList(),
    val associatedTypeBindings: Map<String, ParsedTypeAnnotation> = emptyMap(),
    val loc: Loc
)

// `ParsedAbilityDep` and `ParsedAbilityConstraint` used to model
// ability-level constraints (`ability A for 'a with B 'a` and
// `ability A for 'a where 'a: B`). Both are forbidden in Mezze —
// constraints belong on individual operations via the per-method
// `with` clause inside the ability body. The parser now rejects
// these surface forms with P0119_ABILITY_LEVEL_CONSTRAINT and the
// AST nodes were removed in audit task #212.

/**
 * Performer parameter.
 *
 * Example: in `impl FileSystem for FileLogger { path: Str }`, path is a param.
 */
@Serializable
data class ParsedPerformerParam(
    val name: String,
    val type: ParsedTypeAnnotation,
    val loc: Loc
)
