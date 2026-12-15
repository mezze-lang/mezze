package com.mezze.language.typechecker.core

import com.mezze.language.ast.MezzeType
import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.ParsedMatchCase
import com.mezze.language.parsedast.ParsedModulePath
import com.mezze.language.parsedast.ParsedPattern
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typedast.Hash
import com.mezze.language.typedast.TypedExpr

/**
 * An expression as inference leaves it: its shape, what was decided about it,
 * and its type — which may still hold variables. [Resolve] turns it into the
 * typed tree once the module's variables are settled.
 */
sealed class D(val loc: Loc, val ty: MezzeType) {
    /** Nothing was known of this expression's type where it was typed: what is decided there does not see what [ty] comes to later. */
    var open = false
}

class DLit(val node: TypedExpr) : D(node.loc, node.type)
class DStr(val parts: List<Any>, loc: Loc, ty: MezzeType) : D(loc, ty)
class DVar(val name: String, val qualifier: ParsedModulePath?, loc: Loc, ty: MezzeType) : D(loc, ty) {
    /** A native or `crash`: calling it performs nothing the program can see. */
    var native = false
    /** A name nothing defines, reported as such: what is called on it is not a fault of its own. */
    var undefined = false
}

class DParam(val name: String, val loc: Loc, val annotated: MezzeType?, val solved: MezzeType)
class DLambda(val params: List<DParam>, val typed: Boolean, val body: D, loc: Loc, ty: MezzeType) : D(loc, ty)

class DCall(val fn: D, val arg: D, val tail: Boolean, val arrow: MezzeType, loc: Loc, ty: MezzeType) : D(loc, ty)

/** How `recv.m args` was resolved: through an ability, or an inherent method — known at once, or once the receiver was. */
class MethodInfo(
    val ability: AbilityDef?,
    var implHash: Hash?,
    var fnType: MezzeType?,
    var typeArgs: List<MezzeType>,
    val candidates: List<TypingContext.InherentMethodInfo>?,
) {
    /** The field's type, where nothing ever chose the receiver's type and the call reads a field of it instead. */
    var field: MezzeType? = null
}

class DMethod(
    val recv: D, val recvLoc: Loc, val arg: D, val member: String, val memberLoc: Loc, val accessLoc: Loc,
    val info: MethodInfo, val tail: Boolean, loc: Loc, ty: MezzeType,
) : D(loc, ty)

/** `Ability.op { args }` of an operation that takes no receiver: [chooses] is the ability's own parameter, which picks the impl. */
class DStatic(val ability: AbilityDef, val op: String, val opLoc: Loc, val arg: D, val fnType: MezzeType, val chooses: MezzeType, loc: Loc, ty: MezzeType) : D(loc, ty)

class DField(val recv: D, val member: String, loc: Loc, ty: MezzeType) : D(loc, ty)

sealed class DEntry(val loc: Loc)
class DFieldEntry(val name: String, val value: D, val shorthand: Boolean, loc: Loc) : DEntry(loc)
class DSpread(val expr: D, loc: Loc) : DEntry(loc)
class DRecord(val entries: List<DEntry>, loc: Loc, ty: MezzeType) : D(loc, ty)

class DIf(val cond: D, val then: D, val otherwise: D, loc: Loc, ty: MezzeType) : D(loc, ty)

class DIfLet(val pattern: ParsedPattern, val expr: D, val loc: Loc)
/**
 * [altGuards]: a guard per alternative, as the case writes them (`A | B if g -> …`), or empty.
 * [patternTypes]: the type each node of the case's patterns (its if-lets' too) was matched at, by identity.
 */
class DCase(
    val parsed: ParsedMatchCase, val bindings: Map<String, MezzeType>, val guard: D?, val ifLets: List<DIfLet>, val body: D,
    val altGuards: List<D?> = emptyList(), val patternTypes: Map<ParsedPattern, MezzeType> = emptyMap(),
)
class DMatch(val scrutinee: D, val cases: List<DCase>, val bool: Boolean, loc: Loc, ty: MezzeType) : D(loc, ty)

sealed class DStmt(val loc: Loc)
class DLet(val name: String, val annotated: MezzeType?, val value: D, val lambda: Boolean, val solved: MezzeType, loc: Loc) : DStmt(loc)
/** `let { a, b = c } = value`: the record [value] is bound under a name of its own, each field then read off it. */
class DDestructure(val pattern: com.mezze.language.parsedast.ParsedRecordPattern, val annotated: MezzeType?, val value: D, loc: Loc) : DStmt(loc)
class DExprStmt(val expr: D, loc: Loc) : DStmt(loc)
class DBlock(val statements: List<DStmt>, val result: D, loc: Loc, ty: MezzeType) : D(loc, ty)

class DSeq(val elements: List<Pair<Boolean, D>>, loc: Loc, ty: MezzeType) : D(loc, ty)
class DVariant(val tag: String, val payload: D?, loc: Loc, ty: MezzeType) : D(loc, ty)
class DNewtype(val value: D, loc: Loc, ty: MezzeType) : D(loc, ty)

/** `Effect.op { args }`: [declared] is the result the effect's declaration writes for the operation. */
class DEffectOp(val effect: String, val op: String, val arg: D, val declared: com.mezze.language.parsedast.ParsedTypeAnnotation?, loc: Loc, ty: MezzeType) : D(loc, ty)

/** `perform H { params }, … in body`: each handler's params, and whether the body's function row held a handled effect. */
class DPerform(val parsed: com.mezze.language.parsedast.ParsedPerform, val params: List<D?>, val body: D, val captures: Boolean, loc: Loc, ty: MezzeType) : D(loc, ty)

/** What an operation's implementation belongs to: it decides how its lambda is written. */
enum class OpKind { PERFORMER, ABILITY, INHERENT }
