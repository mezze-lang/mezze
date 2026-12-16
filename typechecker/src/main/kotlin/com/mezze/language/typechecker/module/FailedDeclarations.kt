package com.mezze.language.typechecker.module

import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.ParsedDecl
import com.mezze.language.parsedast.ParsedLetDecl
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.parsedast.ParsedTopLevelExpr
import com.mezze.language.parsedast.extractBindings
import com.mezze.language.typechecker.TypeChecker

/**
 * Which of a module's declarations failed to check, read off its own errors: each error is its enclosing
 * top-level declaration's, and a declaration that uses one that failed (directly or through others) is
 * as good as failed — what it was checked against was a value of any type.
 *
 * Only `let`s, and the module's own expressions, are told apart this way: an error anywhere else (a
 * type, an impl, a performer, a `use`), or one that names no place in the module's file, or a
 * declaration other than a `let` that uses a failed one, and the module failed as a whole ([of] is null).
 */
class FailedDeclarations private constructor(
    /** By name, each failed `let` binding: where its (first) error is, and the failed name it uses when it is not its own. */
    val names: Map<String, Unparsed>,
    /** Where each failed declaration is: what the module is checked again without (as read, or with its names resolved). */
    val at: Set<Loc>,
) {
    /** [module] without the declarations that failed. */
    fun without(module: ParsedModule): ParsedModule = module.copy(decls = module.decls.filter { it.loc !in at })

    companion object {
        /** Of an error, metadata key: the [Unparsed] it is the use of (`lib::two`, which a module imported whole does not have). */
        const val UNAVAILABLE = "unavailable"

        /**
         * [module]'s declarations that failed, by its own [errors], and [imported]: the names it imports that the
         * module it imports them from does not have (by the name they are imported as), each with why.
         */
        fun of(
            module: ParsedModule,
            errors: List<TypeChecker.TypeCheckError>,
            imported: Map<String, Unparsed> = emptyMap(),
        ): FailedDeclarations? {
            val decls = module.decls
            val failed: MutableSet<ParsedDecl> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
            val names = LinkedHashMap<String, Unparsed>()
            for (e in errors) {
                val loc = e.loc ?: return null
                val d = decls.firstOrNull { within(loc, it.loc) } ?: return null
                // The use of a name another module does not have: why that name is missing is why this is.
                val why = e.metadata[UNAVAILABLE] as? Unparsed ?: Unparsed(loc, typeError = true)
                when (d) {
                    is ParsedLetDecl -> for (n in bindings(d)) names.putIfAbsent(n, why)
                    is ParsedTopLevelExpr -> Unit
                    else -> return null
                }
                failed += d
            }
            // What uses a failed name fails with it, named after the declaration at the root, with its error.
            fun rootOf(name: String): Unparsed? =
                names[name]?.let { it.copy(dependsOn = it.dependsOn ?: name) } ?: imported[name]
            var changed = true
            while (changed) {
                changed = false
                for (d in decls) {
                    if (d in failed) continue
                    val root = uses(d)?.firstNotNullOfOrNull { rootOf(it) } ?: continue
                    when (d) {
                        is ParsedLetDecl -> for (n in bindings(d)) names.putIfAbsent(n, root)
                        is ParsedTopLevelExpr -> Unit
                        else -> return null
                    }
                    failed += d
                    changed = true
                }
            }
            if (failed.isEmpty()) return null
            return FailedDeclarations(names, failed.mapTo(HashSet()) { it.loc })
        }

        private fun bindings(d: ParsedLetDecl): List<String> =
            if (d.isSimpleBinding) listOf(d.variableName) else d.pattern.extractBindings()

        /** The names [d] uses, as the checker orders declarations by them; null for a declaration whose uses are not read here. */
        private fun uses(d: ParsedDecl): Set<String>? {
            val out = HashSet<String>()
            when (d) {
                is ParsedLetDecl -> com.mezze.language.typechecker.core.references(d.value, emptySet()) { out += it }
                is ParsedTopLevelExpr -> com.mezze.language.typechecker.core.references(d.expression, emptySet()) { out += it }
                is com.mezze.language.parsedast.ParsedImplAbilityDecl ->
                    for (op in d.operations) com.mezze.language.typechecker.core.references(op.implementation, emptySet()) { out += it }
                is com.mezze.language.parsedast.ParsedPerformerDecl ->
                    for (op in d.operations) com.mezze.language.typechecker.core.references(op.implementation, d.params.mapTo(HashSet()) { it.name }) { out += it }
                else -> return null
            }
            return out
        }

        /** Whether [at] is inside [decl], in the same file. */
        private fun within(at: Loc, decl: Loc): Boolean {
            if (at.file != decl.file) return false
            val starts = at.startLine > decl.startLine || (at.startLine == decl.startLine && at.startCol >= decl.startCol)
            val ends = at.startLine < decl.endLine || (at.startLine == decl.endLine && at.startCol <= decl.endCol)
            return starts && ends
        }
    }
}
