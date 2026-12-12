package com.mezze.language.parsedast

import kotlinx.serialization.Serializable

/**
 * Type annotations — syntax as written by the user, not resolved types.
 *
 * These are converted to MezzeType by the typechecker.
 * No resolvedContentHash, no inferredType, no typechecker artifacts.
 */
@Serializable
sealed interface ParsedTypeAnnotation {
    val loc: Loc
}

/**
 * Simple named type or type variable.
 *
 * Examples:
 * - `Int` → name="Int"
 * - `'a` → name="'a"
 * - `Bool` → name="Bool"
 */
@Serializable
data class ParsedNamedType(
    val name: String,
    override val loc: Loc,
    /**
     * The declaration this name meant where it was WRITTEN, when something stamped it
     * (a declaration's own module, or a compiler-written annotation naming a type it
     * holds by identity). Converted by this, never by the name, so an annotation means
     * the same type in whichever module it is read. Null for a name nobody stamped.
     */
    val resolved: com.mezze.language.typedast.Hash? = null,
    /**
     * The row written after the name at a `let`'s annotation: `let f : Handler <Db> = …`. It is the row of the function type
     * the name stands for, so the name must stand for one. Null everywhere else.
     */
    val effects: ParsedEffectRow? = null,
) : ParsedTypeAnnotation

/**
 * Qualified type reference.
 *
 * Examples:
 * - `codec::Entry` → modulePath=["codec"], typeName="Entry"
 * - `codec::Entry Str Json` → modulePath=["codec"], typeName="Entry", args=[Str, Json]
 */
@Serializable
data class ParsedQualifiedType(
    val modulePath: List<String>,
    val typeName: String,
    val args: List<ParsedTypeAnnotation> = emptyList(),
    override val loc: Loc
) : ParsedTypeAnnotation

/**
 * Type application — generic type applied to arguments.
 *
 * Examples:
 * - `Option Int` → constructor="Option", args=[Int]
 * - `Result Str Error` → constructor="Result", args=[Str, Error]
 * - `Map Str Int` → constructor="Map", args=[Str, Int]
 */
@Serializable
data class ParsedTypeApp(
    val constructor: String,
    val args: List<ParsedTypeAnnotation>,
    override val loc: Loc,
    /** What [constructor] meant where it was written: see [ParsedNamedType.resolved]. */
    val resolved: com.mezze.language.typedast.Hash? = null,
    /** The row written after the application at a `let`'s annotation: see [ParsedNamedType.effects]. */
    val effects: ParsedEffectRow? = null,
) : ParsedTypeAnnotation

/**
 * Record type annotation.
 *
 * Examples:
 * - `{ x: Int, y: Str }` → entries=[x:Int, y:Str], isOpen=false
 * - `{ x: Int, ... }` → entries=[x:Int], isOpen=true
 * - `{ x: Int, ...'r }` → entries=[x:Int], isOpen=true, rowName="'r": the other fields are a row named
 *   `'r`, the same row wherever the signature writes `...'r`
 */
@Serializable
data class ParsedRecordType(
    val entries: List<ParsedRecordTypeEntry>,
    val isOpen: Boolean = false,
    override val loc: Loc,
    val rowName: String? = null,
) : ParsedTypeAnnotation

@Serializable
data class ParsedRecordTypeEntry(
    val name: String,
    val type: ParsedTypeAnnotation,
    val loc: Loc
)

/**
 * Variant type annotation.
 *
 * Examples:
 * - `| Some { val: 'a }, None |` → constructors=[Some{val:'a}, None], isOpen=false
 * - `| Red, Green, Blue |` → constructors=[Red, Green, Blue], isOpen=false
 */
@Serializable
data class ParsedVariantType(
    val constructors: List<ParsedVariantTypeCtor>,
    val isOpen: Boolean = false,
    override val loc: Loc
) : ParsedTypeAnnotation

@Serializable
data class ParsedVariantTypeCtor(
    val name: String,
    val dataType: ParsedTypeAnnotation? = null,
    val loc: Loc
)

/**
 * Function type annotation.
 *
 * Examples:
 * - `{ x: Int } -> Str` → paramType={x:Int}, returnType=Str, effects=null
 * - `{ x: Int } -> Str <FileSystem>` → effects=<FileSystem>
 * - `{ x: 'a } with Eq 'a -> Bool` → abilityConstraints=[Eq 'a]
 *
 * Syntax order: `{ params } with Constraints -> Return <Effects>`. The
 * `with` clause MUST precede the arrow — post-arrow `with` is rejected
 * by the parser (P0120). This keeps the return slot focused on the value
 * type and its effect row, with constraints living adjacent to where
 * type variables are introduced (the param block).
 */
@Serializable
data class ParsedFunctionType(
    val paramType: ParsedTypeAnnotation,
    val returnType: ParsedTypeAnnotation,
    val effects: ParsedEffectRow? = null,
    val abilityConstraints: List<ParsedFnAbilityConstraint> = emptyList(),
    override val loc: Loc
) : ParsedTypeAnnotation

/**
 * Seq type annotation: `[Int]`, `[Str]`
 */
@Serializable
data class ParsedSeqType(
    val elementType: ParsedTypeAnnotation,
    override val loc: Loc
) : ParsedTypeAnnotation

/**
 * Effect row annotation on function types.
 *
 * Examples:
 * - `<FileSystem>` → effects=["FileSystem"], isPolymorphic=false
 * - `<FileSystem, Log>` → effects=["FileSystem","Log"]
 * - `<...>` → isPolymorphic=true
 * - `<*>` → isPerformed=true
 * - `<FileSystem, ...>` → effects=["FileSystem"], isPolymorphic=true
 * - `<Exception having 'error = Str>` → effectAnnotations=[Exception{error:Str}]
 */
@Serializable
data class ParsedEffectRow(
    val effects: List<String> = emptyList(),
    val effectAnnotations: List<ParsedEffectAnnotation> = emptyList(),
    val isPolymorphic: Boolean = false,
    val isPerformed: Boolean = false,
    val loc: Loc,
    /**
     * What each effect name meant WHERE THE ROW WAS WRITTEN, by identity — set
     * when the row is part of a type declaration and its module is stamped
     * (DeclIdentity). A type declaration is expanded wherever it is used, and
     * `type Sampler 'a = {} -> 'a <Sample>` used from another module must still
     * mean the declaring module's `Sample`. Null for a row nobody stamped.
     */
    val resolved: Map<String, com.mezze.language.typedast.Hash>? = null,
) {
    val allEffectNames: Set<String>
        get() = effects.toSet() + effectAnnotations.map { it.name }.toSet()
}

/**
 * Effect annotation with optional associated types.
 *
 * Examples:
 * - `Exception` → name="Exception", associatedTypes={}
 * - `Exception having 'error = Str` → name="Exception", associatedTypes={'error: Str}
 */
@Serializable
data class ParsedEffectAnnotation(
    val name: String,
    val associatedTypes: Map<String, ParsedTypeAnnotation> = emptyMap(),
    val loc: Loc
)
