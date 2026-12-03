package com.mezze.language.typechecker.core

import com.mezze.language.ast.TypeVar
import com.mezze.language.ast.TypeIdentity
import com.mezze.language.ast.RowVar
import com.mezze.language.ast.MezzeType
import com.mezze.language.typedast.*

/** A typed module as indented text, one node per line with its type: for reading what a core produced. */
object TreeDump {
    fun of(m: TypedModule, norm: (MezzeType) -> MezzeType = { it }): String {
        val sb = StringBuilder()
        sb.append("module ").append(m.path).append(" hash=").append(m.hash).append('\n')
        for (i in m.imports) sb.append("  import ").append(i.localName).append(" = ").append(i.originalName).append(' ').append(i.declHash).append(" : ").append(TypeText.of(i.type)).append('\n')
        for ((k, e) in m.exports) sb.append("  export ").append(k).append(' ').append(e.kind).append(' ').append(e.hash).append(" : ").append(TypeText.of(norm(e.type))).append('\n')
        for (d in m.decls) when (d) {
            is TypedLetDecl -> {
                sb.append("  let ").append(d.name).append(' ').append(d.hash).append(" pub=").append(d.isPublic)
                    .append(" params=").append(d.typeParams.map { it.name })
                    .append(" scheme=").append(d.scheme.typeParams.map { it.name }).append(' ')
                    .append(d.scheme.abilityConstraints.map { "${it.abilityHash}${it.typeArgs.map { a -> TypeText.of(norm(a)) }}" })
                    .append(" : ").append(TypeText.of(norm(d.scheme.type))).append('\n')
                expr(d.value, sb, 2, norm)
            }
            is TypedTypeDecl -> sb.append("  type ").append(d.name).append(' ').append(d.typeParams.map { it.name }).append(" = ").append(d.definition).append('\n')
        }
        for (d in m.abilityImpls) {
            sb.append("  impl ").append(d.abilityHash).append(' ').append(d.targetTypes.map { TypeText.of(it) }).append('\n')
            for ((k, v) in d.operations) { sb.append("    op ").append(k).append('\n'); expr(v, sb, 3, norm) }
        }
        for (d in m.performerDecls) {
            sb.append("  performer ").append(d.name).append('\n')
            for ((k, v) in d.operations) { sb.append("    op ").append(k).append('\n'); expr(v, sb, 3, norm) }
        }
        return sb.toString()
    }

    private fun line(sb: StringBuilder, depth: Int, text: String) {
        repeat(depth) { sb.append("  ") }
        sb.append(text).append('\n')
    }

    private fun expr(e: TypedExpr, sb: StringBuilder, depth: Int, norm: (MezzeType) -> MezzeType) {
        val head = when (e) {
            is TypedIntLit -> "Int ${e.value}"
            is TypedNatLit -> "Nat ${e.value}"
            is TypedFloatLit -> "Float ${e.value}"
            is TypedFracLit -> "Frac ${e.numerator}/${e.denominator}"
            is TypedBoolLit -> "Bool ${e.value}"
            is TypedCharLit -> "Char ${e.value}"
            is TypedStringLit -> "Str ${e.parts.map { if (it is TypedStringPart.Literal) it.value else "$()" }}"
            is TypedVar -> "Var ${e.name} ${e.binding}"
            is TypedLambda -> "Lambda params=${e.params.map { "${it.name}: ${TypeText.of(norm(it.type))}" }} captures=${e.captures.map { "${it.name} ${it.source} : ${TypeText.of(norm(it.type))}" }}"
            is TypedCall -> "Call tail=${e.isTailCall} inst=${e.instantiation?.let { i -> "typeArgs=${i.typeArgs.map { TypeText.of(norm(it)) }} impls=${i.abilityImpls.map { "${it.abilityHash}/${it.implHash}/${TypeText.of(norm(it.targetType))}" }}" }}"
            is TypedRecord -> "Record"
            is TypedFieldAccess -> "Field .${e.field} idx=${e.fieldIndex} ability=${e.abilityHash} dispatched=${e.dispatchedAbility}"
            is TypedRecordUpdate -> "RecordUpdate"
            is TypedVariantConstruct -> "Variant ${e.tag}"
            is TypedMatch -> "Match source=${TypeText.of(norm(e.scrutineeSourceType))}"
            is TypedIf -> "If"
            is TypedBlock -> "Block"
            is TypedSeq -> "Seq"
            is TypedPerform -> "Perform ${e.handlers.map { it.performerName }} full=${e.fullyDischarges} captures=${e.capturesIntoResult} thunk=${e.bodyIsThunk}"
            is TypedBuildTime -> "BuildTime"
            is TypedPerformOp -> "PerformOp ${e.effectHash}.${e.operationName}"
            is TypedPipe -> "Pipe"
        }
        line(sb, depth, "$head : ${TypeText.of(norm(e.type))}  @${e.loc.startLine}:${e.loc.startCol}")
        when (e) {
            is TypedRecord -> for (en in e.entries) when (en) {
                is TypedRecordEntry.Field -> { line(sb, depth + 1, "${en.name} ="); expr(en.value, sb, depth + 2, norm) }
                is TypedRecordEntry.Spread -> { line(sb, depth + 1, "..."); expr(en.expr, sb, depth + 2, norm) }
            }
            is TypedMatch -> {
                expr(e.scrutinee, sb, depth + 1, norm)
                for (c in e.cases) {
                    line(sb, depth + 1, "case ${c.patterns.map(::pattern)} bindings=${c.bindings.map { "${it.name}: ${TypeText.of(norm(it.type))}" }}")
                    c.guard?.let { line(sb, depth + 2, "guard"); expr(it, sb, depth + 3, norm) }
                    for (b in c.ifLetBindings) { line(sb, depth + 2, "iflet ${pattern(b.pattern)} ${b.bindingNames}"); expr(b.expr, sb, depth + 3, norm) }
                    expr(c.body, sb, depth + 2, norm)
                }
            }
            is TypedBlock -> {
                for (s in e.statements) when (s) {
                    is TypedStatement.Let -> { line(sb, depth + 1, "let ${s.name} ${s.contentHash} rec=${s.isRecursive} : ${TypeText.of(norm(s.type))}"); expr(s.value, sb, depth + 2, norm) }
                    is TypedStatement.Expr -> expr(s.expr, sb, depth + 1, norm)
                }
                line(sb, depth + 1, "result"); expr(e.result, sb, depth + 2, norm)
            }
            is TypedPerform -> { for (h in e.handlers) h.params?.let { expr(it, sb, depth + 1, norm) }; expr(e.body, sb, depth + 1, norm) }
            else -> e.forEachChild { expr(it, sb, depth + 1, norm) }
        }
    }

    private fun pattern(p: TypedPattern): String = when (p) {
        is TypedVarPattern -> "${p.name}: ${TypeText.of(p.type)}"
        is TypedWildcardPattern -> "_: ${TypeText.of(p.type)}"
        is TypedLiteralPattern -> "lit: ${TypeText.of(p.type)}"
        is TypedVariantPattern -> "${p.tag}(${p.payload?.let(::pattern) ?: ""}): ${TypeText.of(p.type)}"
        is TypedRecordPattern -> "{${p.fields.joinToString { f -> f.name + (f.pattern?.let { " = " + pattern(it) } ?: "") }}${if (p.isOpen) ", ..." else ""}}: ${TypeText.of(p.type)}"
        is TypedSeqPattern -> "[${p.elements.joinToString { pattern(it) }}${p.rest?.let { ", ...$it" } ?: ""}]: ${TypeText.of(p.type)}"
        is TypedStringInterpPattern -> "str${p.parts}"
    }
}

/** A type as text with everything two types can differ in: identities, rows, flags, variable ids. */
object TypeText {
    fun of(t: MezzeType): String = StringBuilder().also { put(t, it, 0) }.toString()

    private fun id(i: TypeIdentity): String = when (i) {
        is TypeIdentity.Declared -> "@${i.displayName}#${i.hash.hex.take(6)}"
        is TypeIdentity.Builtin -> "@!${i.name}"
        TypeIdentity.Anonymous -> ""
    }

    private fun put(t: MezzeType, sb: StringBuilder, depth: Int) {
        if (depth > 12) { sb.append("…"); return }
        when (t) {
            MezzeType.IntType -> sb.append("Int")
            MezzeType.FloatType -> sb.append("Float")
            MezzeType.StringType -> sb.append("Str")
            MezzeType.FracType -> sb.append("Frac")
            MezzeType.CharType -> sb.append("Char")
            MezzeType.BytesType -> sb.append("Bytes")
            is MezzeType.VarType -> sb.append(t.variable.name).append('#').append(t.variable.id)
            is MezzeType.RecordType -> {
                sb.append('{')
                var first = true
                for ((k, v) in t.fields) { if (!first) sb.append(", "); first = false; sb.append(k).append(": "); put(v, sb, depth + 1) }
                t.rowVar?.let { sb.append(" | ").append(it.name) }
                sb.append('}').append(id(t.identity))
                if (t.typeArgs.isNotEmpty()) args(t.typeArgs, sb, depth)
            }
            is MezzeType.VariantType -> {
                sb.append('|')
                var first = true
                for ((k, v) in t.constructors) { if (!first) sb.append(", "); first = false; sb.append(k); if (v != null) { sb.append(' '); put(v, sb, depth + 1) } }
                t.rowVar?.let { sb.append(" | ").append(it.name) }
                sb.append('|').append(id(t.identity))
                if (t.ascriptionWall) sb.append("!wall")
                if (t.typeArgs.isNotEmpty()) args(t.typeArgs, sb, depth)
            }
            is MezzeType.NewtypeType -> { sb.append("newtype ").append(t.name).append('.').append(t.constructor).append('('); put(t.wrappedType, sb, depth + 1); sb.append(')').append(id(t.identity)) }
            is MezzeType.TypeApplication -> { sb.append(t.constructor).append(id(t.identity)); if (t.args.isNotEmpty()) args(t.args, sb, depth) }
            is MezzeType.FunctionType -> {
                sb.append('('); put(t.paramType, sb, depth + 1); sb.append(" -> "); put(t.returnType, sb, depth + 1)
                t.effects?.let { sb.append(' '); put(it, sb, depth + 1) }
                for (c in t.abilityConstraints) {
                    sb.append(" with ").append(c.abilityName).append(c.abilityHash?.let { "#${it.hex.take(6)}" } ?: "#?")
                    args(c.typeArgs, sb, depth)
                    for ((k, v) in c.associatedTypeBindings) { sb.append(" having ").append(k).append(" = "); put(v, sb, depth + 1) }
                }
                sb.append(')')
            }
            is MezzeType.EffectRow -> {
                sb.append('<').append(t.effects.sorted().joinToString(", "))
                for (i in t.effectInstances.sortedBy { it.name }) {
                    sb.append(", ").append(i.name).append(" having")
                    for ((k, v) in i.associatedTypes) { sb.append(' ').append(k).append(" = "); put(v, sb, depth + 1) }
                }
                if (t.effectHashes.isNotEmpty()) sb.append(" #").append(t.effectHashes.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value.hex.take(6)}" })
                t.rowVar?.let { sb.append(" | ").append(it.name) }
                if (t.performed) sb.append(" *")
                if (t.caughtByAncestor.isNotEmpty()) sb.append(" caught=").append(t.caughtByAncestor.sorted())
                if (t.declaredOnCallback) sb.append(" cb")
                sb.append('>')
            }
        }
    }

    private fun args(a: List<MezzeType>, sb: StringBuilder, depth: Int) {
        sb.append('[')
        for ((i, x) in a.withIndex()) { if (i > 0) sb.append(", "); put(x, sb, depth + 1) }
        sb.append(']')
    }
}
