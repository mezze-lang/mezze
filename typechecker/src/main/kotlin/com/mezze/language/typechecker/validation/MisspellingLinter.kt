package com.mezze.language.typechecker.validation

import com.mezze.language.ast.BuiltinTypes
import com.mezze.language.parsedast.*
import com.mezze.language.parsedast.diagnostics.FixHint
import com.mezze.language.parsedast.diagnostics.WarningCode
import com.mezze.language.typechecker.util.StringDistance

/**
 * Misspellings the language ACCEPTS, so nothing else reports them:
 *
 *  - [WarningCode.W0701_LIKELY_MISSPELLED_TAG] — a tag nobody declared makes a new variant, so `let c = Gren`
 *    beside `type C = | Red, Green |` is `| Gren |`, and `Greeen -> …` is an arm for a tag that never comes.
 *    Warned when the tag is written ONCE and is one typo from a constructor the module declares, imports, or
 *    writes more than once: a tag meant as new is written where it is made AND where it is matched.
 *  - [WarningCode.W0702_LOWERCASE_TYPE_NAME] — `{ b: bool }` is a type variable named `bool`, accepted as
 *    "anything". Warned only for the lowercase spelling of a real type (`int`, `bool`, `string`, …).
 *
 * Purely syntactic, like the other text lints: what is in scope comes from the module and its imports.
 */
object MisspellingLinter {

    data class Finding(val message: String, val loc: Loc, val code: WarningCode, val fixHints: List<FixHint> = emptyList())

    fun lint(module: ParsedModule, importedTypes: Collection<ParsedTypeDecl> = emptyList(), importedNames: Set<String> = emptySet()): List<Finding> =
        misspelledTags(module, importedTypes, importedNames) + lowercaseTypeNames(module)

    // ── tags ──────────────────────────────────────────────────────────────

    private fun misspelledTags(module: ParsedModule, importedTypes: Collection<ParsedTypeDecl>, importedNames: Set<String>): List<Finding> {
        val declared = LinkedHashSet<String>()
        // Names that are not tags though they are capitalised: a type, an ability, an effect, a performer.
        val notTags = HashSet<String>(importedNames)
        fun declare(d: ParsedTypeDecl) {
            notTags += d.name
            when (val def = d.definition) {
                is ParsedVariantDef -> def.constructors.forEach { declared += it.name }
                is ParsedNewtypeDef -> declared += def.constructor
                else -> {}
            }
        }
        declared += BuiltinTypes.reservedConstructorOwner.keys
        for (d in module.decls) when (d) {
            is ParsedTypeDecl -> declare(d)
            is ParsedAbilityDecl -> notTags += d.name
            is ParsedEffectDecl -> notTags += d.name
            is ParsedPerformerDecl -> notTags += d.performerName
            else -> {}
        }
        importedTypes.forEach(::declare)

        val written = LinkedHashMap<String, MutableList<Loc>>()
        // Where each tag is matched (an arm) and where it is made (a value).
        val matched = HashSet<String>()
        val made = HashSet<String>()
        fun tag(name: String, loc: Loc) {
            if (name.isEmpty() || !name[0].isUpperCase()) return
            written.getOrPut(name) { ArrayList(2) } += loc
        }
        fun pattern(p: ParsedPattern?) {
            when (p) {
                is ParsedConstructorPattern -> { tag(p.constructor, p.loc); matched += p.constructor; pattern(p.payload) }
                is ParsedNewtypePattern -> pattern(p.inner)
                is ParsedRecordPattern -> p.entries.forEach { pattern(it.pattern) }
                is ParsedSeqPattern -> p.elements.forEach(::pattern)
                else -> {}
            }
        }
        fun expr(e: ParsedExpr) {
            when (e) {
                is ParsedVariantConstruct -> { tag(e.constructor, e.loc); made += e.constructor }
                is ParsedIdentifier -> if (!e.isQualified) { tag(e.localName, e.loc); made += e.localName }
                is ParsedMatch -> for (c in e.cases) {
                    c.patterns.forEach(::pattern)
                    c.ifLetBindings.forEach { pattern(it.pattern) }
                }
                is ParsedDo -> for (s in e.statements) if (s is ParsedStatement.Let) pattern(s.pattern)
                is ParsedMemberAccess -> {
                    // `Audit.record`, `Point.origin`: the receiver names a declaration, not a tag.
                    val r = e.receiver
                    if (r is ParsedVariantConstruct && r.value == null) notTags += r.constructor
                    if (r is ParsedIdentifier && !r.isQualified) notTags += r.localName
                }
                // A quote's code is the expansion's, written where it is spliced.
                is ParsedQuote, is ParsedMacroCall -> return
                else -> {}
            }
            e.forEachChild(::expr)
        }
        for (d in module.decls) {
            if (d is ParsedLetDecl) pattern(d.pattern)
            d.forEachExpr(::expr)
        }

        val usedTwice = written.filter { it.value.size >= 2 }.keys
        val candidates = (declared + usedTwice).toList()
        val out = ArrayList<Finding>()
        for ((name, locs) in written) {
            if (locs.size != 1 || name.length < 3 || name in declared || name in notTags) continue
            // Also an arm for a tag never made, beside a tag made and never matched: the arm can never fire and
            // the value is never matched — the arm's spelling is the likely mistake.
            // Said of the arm, which is the one that silently never runs.
            val unpaired = if (name in matched && name !in made) made.filter { it !in matched } else emptyList()
            val meant = StringDistance.closeNames(name, (candidates + unpaired).distinct().filter { it != name && it !in notTags }, maxResults = 1)
                .firstOrNull() ?: continue
            val loc = locs[0]
            val how = if (meant in declared) "a declared constructor" else "a tag written elsewhere in this module"
            out += Finding(
                message = "`$name` is not a declared constructor — did you mean `$meant` ($how)? " +
                    "As written, `$name` is a new tag of its own.",
                loc = loc,
                code = WarningCode.W0701_LIKELY_MISSPELLED_TAG,
                fixHints = listOf(FixHint.Suggestion(Loc(loc.file, loc.startLine, loc.startCol, loc.startLine, loc.startCol + name.length - 1), meant, "did you mean `$meant`?")),
            )
        }
        return out
    }

    // ── lowercase type names ──────────────────────────────────────────────

    private val PRIMITIVE = setOf("Int", "Str", "Bool", "Float", "Char")

    private fun lowercaseTypeNames(module: ParsedModule): List<Finding> {
        val out = ArrayList<Finding>()
        fun ann(a: ParsedTypeAnnotation?) {
            if (a == null) return
            for (t in a.selfAndDescendants()) {
                val name = when (t) {
                    is ParsedNamedType -> t.name
                    is ParsedTypeApp -> t.constructor
                    else -> continue
                }
                if (name.startsWith("'") || name.isEmpty() || !name[0].isLowerCase()) continue
                val mezze = ForeignNames.typeFor(name)?.takeIf { it in PRIMITIVE } ?: continue
                out += Finding(
                    message = "`$name` here is a type variable, so it accepts any type — did you mean `$mezze`?",
                    loc = t.loc,
                    code = WarningCode.W0702_LOWERCASE_TYPE_NAME,
                    fixHints = listOf(FixHint.Suggestion(t.loc, mezze, "write the type `$mezze`")),
                )
            }
        }
        fun expr(e: ParsedExpr) {
            when (e) {
                is ParsedLambda -> {
                    (e.params as? ParsedLambdaParams.Typed)?.fields?.forEach { ann(it.type) }
                    ann(e.returnType)
                }
                is ParsedDo -> for (s in e.statements) if (s is ParsedStatement.Let) ann(s.typeAnnotation)
                is ParsedQuote, is ParsedMacroCall -> return
                else -> {}
            }
            e.forEachChild(::expr)
        }
        for (d in module.decls) {
            when (d) {
                is ParsedLetDecl -> ann(d.typeAnnotation)
                is ParsedTypeDecl -> when (val def = d.definition) {
                    is ParsedRecordDef -> def.fields.forEach { ann(it.type) }
                    is ParsedVariantDef -> def.constructors.forEach { ann(it.dataType) }
                    is ParsedNewtypeDef -> ann(def.wrappedType)
                    is ParsedTypeAliasDef -> ann(def.aliasedType)
                }
                is ParsedAbilityDecl -> d.operations.forEach { ann(it.paramType); ann(it.returnType) }
                is ParsedEffectDecl -> d.operations.forEach { ann(it.paramType); ann(it.returnType) }
                else -> {}
            }
            d.forEachExpr(::expr)
        }
        return out
    }
}
