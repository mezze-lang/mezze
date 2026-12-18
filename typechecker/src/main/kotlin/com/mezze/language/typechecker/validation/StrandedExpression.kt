package com.mezze.language.typechecker.validation

import com.mezze.language.parsedast.*

/**
 * Why an expression ended up alone at the top level (V0710), when the declaration before it says so.
 *
 * Almost no one writes a bare top-level expression on purpose: it is the tail of the line before, cut off by a
 * rule they did not know. Each case here names that rule and the fix, in place of "a bare expression isn't valid".
 */
sealed interface StrandedExpression {
    val message: String
    val hint: String

    /** `xs[0]`: Mezze has no `[ ]` indexing, so `[0]` is a new list after `let y = xs`. */
    data class Index(val receiver: String, val index: String) : StrandedExpression {
        override val message get() = "`$receiver[$index]` is not indexing: Mezze has no `[ ]` index, so `[$index]` is read as a new list, alone at the top level"
        override val hint get() = "get an element with `$receiver.get { i = $index }`, which gives an `Option` (`None` when out of range)"
    }

    /** `let x = add` with `{ a = 1, b = 2 }` on the next line: a call's record must start on the function's line. */
    data class CallRecordOnNextLine(val function: String) : StrandedExpression {
        override val message get() = "This record is not passed to `$function`: it starts a new line, and a call's record must begin on the same line as the function"
        override val hint get() = "move the `{` up to the end of the line before: `$function { … }`"
    }

    /** `perform Console in` (or `{} ->`) followed by several lines without `do`: only the first belongs to it. */
    data class MissingDo(val opener: String, val binding: String) : StrandedExpression {
        override val message get() = "This line is not part of `$binding`: after `$opener`, only one expression belongs to it unless the lines are in a `do` block"
        override val hint get() = "write `$opener do` and indent the lines under it"
    }

    companion object {
        fun cause(expr: ParsedExpr, before: ParsedDecl?): StrandedExpression? {
            val prev = before as? ParsedLetDecl ?: return null
            val value = prev.value
            val sameLine = prev.loc.endLine == expr.loc.startLine || value.loc.endLine == expr.loc.startLine
            // `let y = xs[0]`
            if (expr is ParsedSeqLit && expr.elements.size == 1 && sameLine) {
                val receiver = (value as? ParsedIdentifier)?.takeIf { !it.isQualified }?.localName
                    ?: (value as? ParsedMemberAccess)?.member
                val index = (expr.elements[0] as? ParsedSeqElement.Regular)?.expr?.let(::simpleText)
                if (receiver != null && index != null) return Index(receiver, index)
            }
            if (expr.loc.startCol <= 1 || sameLine) return null
            // `let x = add` / `  { a = 1, b = 2 }`
            if (expr is ParsedRecordLit) {
                val fn = rightmostName(value)
                if (fn != null) return CallRecordOnNextLine(fn)
            }
            // `let main = {} -> perform Console in` / `  a` / `  b`: the lambda's body took only the first line.
            val name = (prev.pattern as? ParsedVariablePattern)?.name ?: return null
            val lambda = value as? ParsedLambda ?: return null
            return when (val body = lambda.body) {
                is ParsedDo -> null
                is ParsedPerform -> if (body.body is ParsedDo) null
                    else MissingDo("perform ${body.handlers.joinToString(", ") { it.performer.localName }} in", name)
                else -> MissingDo("${paramsText(lambda.params)} ->", name)
            }
        }

        private fun simpleText(e: ParsedExpr): String? = when (e) {
            is ParsedIntLit -> e.value.toString()
            is ParsedIdentifier -> if (e.isQualified) null else e.localName
            else -> null
        }

        /** The name a value ends with, when it ends with a bare name a record could have been passed to. */
        private fun rightmostName(e: ParsedExpr): String? = when (e) {
            is ParsedIdentifier -> e.localName
            is ParsedMemberAccess -> (e.receiver as? ParsedIdentifier)?.let { "${it.localName}.${e.member}" } ?: e.member
            is ParsedLambda -> rightmostName(e.body)
            is ParsedPerform -> rightmostName(e.body)
            else -> null
        }

        private fun paramsText(p: ParsedLambdaParams): String = when (p) {
            is ParsedLambdaParams.Typed -> if (p.fields.isEmpty()) "{}" else "{ ${p.fields.joinToString(", ") { it.name }} }"
            is ParsedLambdaParams.Untyped -> if (p.names.isEmpty()) "{}" else "{ ${p.names.joinToString(", ")} }"
        }
    }
}
