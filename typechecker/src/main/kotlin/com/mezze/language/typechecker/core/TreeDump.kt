package com.mezze.language.typechecker.core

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
