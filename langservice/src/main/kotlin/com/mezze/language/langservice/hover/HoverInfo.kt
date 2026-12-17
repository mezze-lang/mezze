package com.mezze.language.langservice.hover

import com.mezze.language.ast.*
import com.mezze.language.ast.prettyPrintTypeWithAliases
import com.mezze.language.parsedast.*
import com.mezze.language.typechecker.ImportKind
import com.mezze.language.typechecker.TypeCheckResult
import com.mezze.language.langservice.lookup.TypedAstLookup
import com.mezze.language.langservice.lookup.TypedAstScopeWalker

/**
 * Hover rendering, shared by every front end.
 *
 * This was private to the LSP's MezzeTextDocumentService, so the CLI and the
 * WASM playground could not reach it — the playground had grown a much weaker
 * version that printed a bare type with no alias resolution, no ability
 * specialisation and no doc comments. Same reasoning as TypedAstLookup and
 * JsonDiagnosticFormatter before it (2d0650955): one implementation, not
 * several of differing quality.
 *
 * Genuinely editor-bound behaviour stays in the LSP and arrives through the
 * optional hooks on [Context] — definition links need document URIs, and
 * cross-module docs need the project store. A caller that supplies neither
 * still gets types, ability specialisation and in-file docs.
 *
 * Output is Markdown with \`\`\`mezze fences, which is what LSP hover expects.
 */
object HoverInfo {

    /**
     * How long an operation line may get before it is wrapped at the arrow.
     *
     * The web tooltip is 34rem, roughly 55 monospace characters at the size it
     * renders; editors vary but none of them are generous. Sized to the
     * smallest consumer so a signature is never re-wrapped by whoever displays
     * it, which is what produced breaks in the middle of a type name.
     */
    private const val OP_LINE_BUDGET = 55

    /**
     * Everything hover reads about a document, with no editor types attached.
     *
     * Mirrors the fields of the LSP's DocumentState that hover actually uses;
     * version and diagnostics are absent because hover never touches them.
     */
    data class Context(
        val content: String,
        val typeCheckResult: TypeCheckResult?,
        val typeAliases: Map<String, TypeAliasInfo>,
        val parsedModule: ParsedModule?,
        /**
         * The last result that typechecked, so hover still answers while the
         * buffer is mid-edit and failing. The LSP keeps a per-URI cache; a
         * one-shot caller passes the current result or null.
         */
        val lastSuccessful: TypeCheckResult? = null,
        /** URI of this document, for linking to a definition in the same buffer. */
        val selfUri: String? = null,
        /**
         * Resolve a source path to a linkable URI, or null when unreachable.
         * The LSP turns this into "go to definition"; other callers return null
         * and hover names the symbol without a link.
         */
        val resolveFileUri: ((String) -> String?)? = null,
        /** Doc comment for a name defined in another module, or null. */
        val docFromStore: ((String) -> String?)? = null,
        /**
         * Ability decls from the project store, for ops whose owning ability is
         * not in this file. Empty when the caller has no store.
         */
        val storeAbilityDecls: (() -> List<com.mezze.language.typedast.TypedAbilityDecl>)? = null,
        /**
         * The parsed source of a module of the project by its path (`model`, `util::text`), or null. The checker's
         * loaded modules are the standard library's; an editor can read the project's own.
         */
        val parsedModuleOf: ((String) -> ParsedModule?)? = null,
    )

    /**
     * Markdown for the symbol at a 0-based (line, character), or null.
     *
     * Coordinates are 0-based to match the LSP's Position; Loc and
     * TypedAstLookup are 1-based, and the conversion happens inside.
     */
    fun at(ctx: Context, line: Int, character: Int): String? {
        val base = findHoverInfo(ctx, line, character)
        val text = ctx.content.lines().getOrNull(line) ?: return base
        if (isInsideLineComment(text, character) || isInsideString(text, character)) return base
        val word = extractWordAt(text, character) ?: return base
        val (module, name) = renamedImport(ctx.parsedModule, word) ?: return base
        val result = ctx.typeCheckResult
        // A renamed effect or ability is its declaration, under the name it has here: every row and message says
        // `<Log>`, and nothing else on the page connects that to the `Logger` the reader wrote.
        val declared = result?.importedEffects?.get(word)?.takeIf { it.name == name }?.let { formatEffectHover(it, module) }
            ?: result?.importedAbilities?.get(word)?.takeIf { it.name == name }?.let { formatAbilityHover(it, module) }
            ?: base
            ?: return null
        return "$declared\n\n`$word` — alias of `$module::$name`"
    }

    /** The (module, declared name) a selective import renames to [word] — `use m::{ Name as word }` — or null. */
    private fun renamedImport(module: ParsedModule?, word: String): Pair<String, String>? {
        for (d in module?.decls.orEmpty()) {
            val path = (d as? ParsedUseDecl)?.path ?: (d as? ParsedPubUseDecl)?.path
            val selective = path as? ParsedUsePath.Selective ?: continue
            selective.items.firstOrNull { it.alias == word && it.name != word }?.let { return selective.modulePath.toString() to it.name }
        }
        return null
    }

    /**
     * Find hover information at a position.
     * Works even when type checking fails - uses AST for basic info.
     * Returns markdown with syntax highlighting.
     */
    private fun findHoverInfo(state: Context, line0: Int, char0: Int): String? {
        // Get the word at the position
        val lines = state.content.lines()
        if (line0 >= lines.size) return null

        val line = lines[line0]

        // Don't hover inside a comment. `## # Heading` etc. is prose, not code —
        // extracting a "word" there and resolving it as an identifier produced
        // spurious type popups (e.g. `{} <Log>`) over comment text.
        if (isInsideLineComment(line, char0)) return null

        // Hover is about the TOKEN under the cursor: a name, a constructor, a field, a keyword, a literal, an
        // operator, a type. A position that is none of these (punctuation, space) has nothing of its own to show,
        // and a node the lookup finds that is not the token (the `match` around a pattern, the call around an
        // operator, the `let` around its keyword) is not shown in its place: that is how `perform`, `Ok` and a
        // handler's configuration all came to show the enclosing expression's `{}`.
        val word = extractWordAt(line, char0)
        if (word.isNullOrEmpty()) return if (inStringText(line, char0)) null else operatorHover(state, line0, char0)

        if (!isInsideString(line, char0)) {
            // A keyword of an expression (`perform`, `match`, `do`, …) reads as what it does.
            expressionKeywordDoc(word)?.let { return it }
            // Any other keyword (`let`, `type`, `impl`, …) is not a value, and the declaration around it is not it.
            if (word in declarationKeywords) return null
        }
        // A module: a segment of a `use` path, a `use … as` alias, or a qualifier before `::` (`l` in `l::println`).
        if (!inStringText(line, char0)) NameHover.module(state, line0, char0)?.let { return it }
        // Where the token starts, 1-based like a Loc's columns.
        val tokenCol = run {
            var ws = char0.coerceIn(0, line.length)
            while (ws > 0 && isIdentifierChar(line[ws - 1])) ws--
            ws + 1
        }

        val result = state.typeCheckResult

        // Helper to wrap in syntax-highlighted code block
        fun codeBlock(code: String): String = "```mezze\n$code\n```"

        // Impl hover: if the cursor is on the HEADER of an impl decl (the `impl`
        // keyword, the ability/effect name, or the target type) — as opposed to
        // deep in an op body — show which ability/effect it implements, its ops,
        // and a link to the decl. Header = the line the impl's loc starts on.
        run {
            val pm = state.parsedModule ?: return@run
            val lineNo = line0 + 1
            // Header detection is robust to comment-shifted decl locs: the cursor
            // line must be inside the decl's range AND its trimmed text starts
            // with `impl` (the header line), not a `name = …` op-body line.
            val onImplHeaderLine = line.trimStart().startsWith("impl")
            for (decl in pm.decls) {
                if (lineNo < decl.loc.startLine || lineNo > decl.loc.endLine) continue
                when (decl) {
                    is com.mezze.language.parsedast.ParsedImplAbilityDecl -> {
                        if (onImplHeaderLine &&
                            (word == "impl" || word == decl.abilityName ||
                                decl.targetTypes.any { formatTypeAnnotation(it).substringBefore(' ') == word })
                        ) {
                            val abilityDecl = pm.decls.filterIsInstance<ParsedAbilityDecl>()
                                .find { it.name == decl.abilityName }
                                ?: result?.importedAbilities?.get(decl.abilityName)
                            val fromModule = result?.resolvedImports
                                ?.find { it.localName == decl.abilityName && it.kind == ImportKind.ABILITY }
                                ?.modulePath
                            return formatAbilityImplHover(decl, abilityDecl, fromModule)
                        }
                    }
                    is ParsedPerformerDecl -> {
                        if (onImplHeaderLine &&
                            (word == "impl" || word == decl.effect.localName || word == decl.performerName)
                        ) {
                            val effectDecl = pm.decls.filterIsInstance<ParsedEffectDecl>()
                                .find { it.name == decl.effect.localName }
                                ?: result?.importedEffects?.get(decl.effect.localName)
                            val fromModule = result?.resolvedImports
                                ?.find { it.localName == decl.effect.localName && it.kind == ImportKind.EFFECT }
                                ?.modulePath
                            return formatEffectImplHover(decl, effectDecl, fromModule)
                        }
                    }
                    else -> {}
                }
            }
        }

        // Perform-handler hover: the cursor is on the performer name in
        // `perform Console in do …`. Without this, the typed-AST lookup below
        // resolves `Console` as a nullary constructor and shows a bare `{}`
        // type. Instead, show which effect(s) this performer handles and a
        // link to the impl. Gated on the word being immediately preceded by
        // `perform ` on the line (a comma-separated handler list also counts,
        // e.g. `perform A, B in …`).
        run {
            val beforeWord = line.substring(0, char0.coerceIn(0, line.length))
            val atHandlerPos = Regex("\\bperform\\b[^)]*$").containsMatchIn(beforeWord) &&
                !Regex("\\bin\\b").containsMatchIn(beforeWord.substringAfterLast("perform"))
            if (!atHandlerPos) return@run
            val hover = performerHover(state, result, word) ?: return@run
            return hover
        }

        // Qualified effect-op call hover: the cursor is on `Log` or `log` in
        // `Log.log { … }`. The typed-AST lookup below resolves the whole call to
        // its `{}` return type, hiding what the reader wants — the effect and
        // the op's signature. Detect the `<Effect>.<op>` shape textually and:
        //   • on the effect qualifier → the effect decl (name + ops + link),
        //   • on the op name          → that op's signature `op: P -> R <E>`.
        run {
            // Find the word's actual span around the cursor (which may sit in
            // the middle of the word). Then `beforeWord`/`after` are the text
            // strictly before/after the whole word on this line.
            val cur = char0.coerceIn(0, line.length)
            var ws = cur; while (ws > 0 && (line[ws - 1].isLetterOrDigit() || line[ws - 1] == '_')) ws--
            var we = cur; while (we < line.length && (line[we].isLetterOrDigit() || line[we] == '_')) we++
            val beforeWord = line.substring(0, ws)
            val after = line.substring(we)

            // Case A — cursor on the op name: preceded by `<Effect>.` on the line.
            val qualMatch = Regex("([A-Z][A-Za-z0-9_]*)\\.$").find(beforeWord)
            if (qualMatch != null) {
                val effectName = qualMatch.groupValues[1]
                val effectDecl = effectDeclByName(state, result, effectName)
                val op = effectDecl?.operations?.find { it.name == word }
                if (effectDecl != null && op != null) {
                    val row = if (op.effects.isNotEmpty()) " <${op.effects.joinToString(", ")}>" else ""
                    val ty = "${formatTypeAnnotation(op.paramType)} -> ${formatTypeAnnotation(op.returnType)}$row"
                    val link = state.resolveFileUri?.invoke(effectDecl.loc.file)?.let { u ->
                        "\n\nop of effect [`$effectName`]($u#L${effectDecl.loc.startLine},${effectDecl.loc.startCol})"
                    } ?: "\n\nop of effect `$effectName`"
                    return appendDoc("```mezze\n$word: $ty\n```" + link, op.doc, null)
                }
            }

            // Case B — cursor on the qualifier: `word` is a known effect OR
            // ability, immediately followed by `.<op>` on the line → its decl.
            if (Regex("^\\.[a-z_]").containsMatchIn(after)) {
                val effectDecl = effectDeclByName(state, result, word)
                if (effectDecl != null) {
                    val fromModule = result?.resolvedImports
                        ?.find { it.localName == word && it.kind == ImportKind.EFFECT }?.modulePath
                    return formatEffectHover(effectDecl, fromModule)
                }
                val abilityDecl = abilityDeclByName(state, result, word)
                if (abilityDecl != null) {
                    val fromModule = result?.resolvedImports
                        ?.find { it.localName == word && it.kind == ImportKind.ABILITY }?.modulePath
                    return formatAbilityHover(abilityDecl, fromModule)
                }
            }
        }

        // Helper to format type with aliases
        fun formatType(type: MezzeType): String {
            return prettyPrintTypeWithAliases(type, state.typeAliases)
        }

        // A solved type that tells the reader nothing about a value's shape:
        // an unbound inference var, or an open record still empty of fields.
        // These are the cases worth rebuilding from field-access uses.
        fun isUninformative(t: MezzeType): Boolean = when (t) {
            is MezzeType.VarType -> true
            is MezzeType.RecordType -> t.rowVar != null && t.fields.isEmpty()
            else -> false
        }


        // PRIORITY: Use TypedAST position-based lookup for precise hover
        // This finds the exact expression at the cursor position, including
        // subexpressions in lambda bodies, record fields, etc.
        val typedModule = result?.typedModule ?: state.lastSuccessful?.typedModule
        if (typedModule != null) {
            val line = line0 + 1  // LSP is 0-indexed, Loc is 1-indexed
            val col = char0 + 1

            // Cursor ON a match / if-let pattern binder (`val` in `Ok { val }`):
            // findAtPosition returns the enclosing match, so this resolves the
            // binder's OWN type from the scope walker. Only used in the `else`
            // branch below (cursor landed on the container) — a USE of the same
            // name lands on its TypedVar and keeps its precise use-site type.
            fun patternBinderHover(): String? =
                TypedAstScopeWalker.patternBindingAt(typedModule, line, col)
                    ?.takeIf { it.name == word }
                    ?.let { b ->
                        val kindLabel =
                            if (b.kind == TypedAstScopeWalker.ScopeBinding.Kind.IF_LET_BINDING) "if let" else "match"
                        codeBlock("$kindLabel ${b.name} : ${formatType(b.type)}")
                    }

            // An inferred open record (e.g. a `from_json` decode target) carries
            // an unresolved row var as its own solved type — the shape lives in
            // the FIELD ACCESSES that read it, not on the record node. Rebuild it
            // from those uses so the hover shows `{ product: { product_name: Str } }`
            // rather than a bare `'a`. Scans field accesses whose receiver IS
            // `target` (reference identity), recursing so nested reads deepen it.
            //
            // CLOSED: these are exactly the fields the program reads, and a
            // projecting decoder produces exactly those and drops the rest of the
            // reply — so the decoded value HAS exactly this shape, not “at least”.
            // (The stored type can't carry this — a concrete decode-target record
            // breaks the codec derivation and its codegen, so it stays a bare var
            // everywhere the compiler CONSUMES it; this rebuild is display-only.)
            fun reconstructClosedRecord(target: com.mezze.language.typedast.TypedExpr, depth: Int): MezzeType? {
                if (depth > 8) return null
                val fields = LinkedHashMap<String, MezzeType>()
                for (e in TypedAstLookup.allExprs(typedModule)) {
                    if (e is com.mezze.language.typedast.TypedFieldAccess && e.record === target) {
                        val ft = e.type
                        val better = if (isUninformative(ft)) reconstructClosedRecord(e, depth + 1) ?: ft else ft
                        fields.putIfAbsent(e.field, better)
                    }
                }
                if (fields.isEmpty()) return null
                return MezzeType.RecordType(fields = fields, rowVar = null)
            }
            // The type is a value receiver whose real shape we may be able to
            // rebuild: an unbound var, or an open record with nothing concrete in
            // it yet. A record that already lists fields is left as-is.
            fun typeForReceiver(expr: com.mezze.language.typedast.TypedExpr): MezzeType =
                if (isUninformative(expr.type)) reconstructClosedRecord(expr, 0) ?: expr.type else expr.type

            fun startsAtToken(loc: com.mezze.language.parsedast.Loc) = loc.startLine == line && loc.startCol == tokenCol

            when (val lookup = TypedAstLookup.findAtPosition(typedModule, line, col, inImpls = true)) {

                is TypedAstLookup.LookupResult.Expr -> {
                    val expr = lookup.expr
                    val typeStr = formatType(expr.type)
                    val hover: String? = when (expr) {
                        is com.mezze.language.typedast.TypedVar -> if (expr.name != word && !expr.name.endsWith("::$word")) null else {
                            // A parameter or local is itself, whatever ability op shares its name (`ok` is not `Okable.ok`).
                            val local = expr.binding is com.mezze.language.typedast.BindingRef.Local ||
                                expr.binding is com.mezze.language.typedast.BindingRef.Param ||
                                expr.binding is com.mezze.language.typedast.BindingRef.Capture
                            val abilityHover = if (local) null else result?.let { renderAbilityMethodHover(expr.name, it, state, expr.type) }
                            val varTypeStr = formatType(typeForReceiver(expr))
                            // An inherent method (`impl Int where { to_str = … }`) has no ability to
                            // name, so it is named by the type it is on: `Int.to_str`, as an ability's
                            // method reads `Inspect.to_dbg`.
                            val owner = inherentOwner(expr, lookup.parent)
                            val shown = abilityHover ?: codeBlock("${owner?.let { "$it." } ?: ""}${expr.name} : $varTypeStr")
                            val (doc, meta) = resolveDoc(state, result, expr.name)
                            appendDoc(shown, doc, meta)
                        }
                        is com.mezze.language.typedast.TypedFieldAccess -> if (expr.field != word) null else {
                            // A method-in-a-chain accessed as `.eq` keeps a
                            // polymorphic solved type (dispatch not yet a call),
                            // so pass the RECEIVER type too — renderAbilityMethodHover
                            // specializes the generic op by the receiver when the
                            // solved method type is still a var.
                            val abilityHover = result?.let {
                                renderAbilityMethodHover(expr.field, it, state, expr.type, expr.record.type)
                            }
                            abilityHover ?: codeBlock(".${expr.field} : ${formatType(typeForReceiver(expr))}")
                        }
                        // A literal is its own token, with its own type.
                        is com.mezze.language.typedast.TypedIntLit, is com.mezze.language.typedast.TypedNatLit,
                        is com.mezze.language.typedast.TypedFloatLit, is com.mezze.language.typedast.TypedFracLit,
                        is com.mezze.language.typedast.TypedCharLit, is com.mezze.language.typedast.TypedBoolLit,
                        is com.mezze.language.typedast.TypedStringLit -> codeBlock(typeStr)
                        // A constructor applied: the value it makes.
                        is com.mezze.language.typedast.TypedVariantConstruct ->
                            if (expr.tag == word && startsAtToken(expr.loc))
                                codeBlock(constructorSignature(expr.tag, expr.type, expr.payload?.type?.let { " " + formatType(it) } ?: "", typedModule) { formatType(it) })
                            else null
                        is com.mezze.language.typedast.TypedPerformOp ->
                            if (expr.operationName == word) codeBlock("$word : $typeStr") else null
                        // Anything else encloses the token: a pattern's binder or constructor, a record's field name,
                        // or something only its name says (below). Never the enclosing node's own type.
                        else -> patternBinderHover()
                            ?: patternNameHover(typedModule, word, line, col)?.let { (kind, t) -> codeBlock("$kind $word : ${formatType(t)}") }
                            ?: constructorPatternHover(typedModule, word, line, col)
                            ?: fieldLabelHover(expr, word, line, col)
                    }
                    if (hover != null) return hover
                }
                is TypedAstLookup.LookupResult.Binding -> if (lookup.name == word) {
                    // Effect / ability / type decl names: findAtPosition returns
                    // a Binding with a SYNTHETIC fresh VarType (there's no real
                    // value-level type for a decl name), which would render the
                    // meaningless `Log : 'a`. Route to the proper structural
                    // hover instead (`effect Log where { … }`).
                    val effectDeclHit = state.parsedModule?.decls
                        ?.filterIsInstance<ParsedEffectDecl>()?.find { it.name == lookup.name }
                        ?: result?.importedEffects?.get(lookup.name)
                    if (effectDeclHit != null) {
                        val fromModule = result?.resolvedImports
                            ?.find { it.localName == lookup.name && it.kind == ImportKind.EFFECT }?.modulePath
                        return formatEffectHover(effectDeclHit, fromModule)
                    }
                    val abilityDeclHit = state.parsedModule?.decls
                        ?.filterIsInstance<ParsedAbilityDecl>()?.find { it.name == lookup.name }
                        ?: result?.importedAbilities?.get(lookup.name)
                    if (abilityDeclHit != null) {
                        val fromModule = result?.resolvedImports
                            ?.find { it.localName == lookup.name && it.kind == ImportKind.ABILITY }?.modulePath
                        return formatAbilityHover(abilityDeclHit, fromModule)
                    }
                    val typeStr = formatType(lookup.type)
                    val (doc, meta) = resolveDoc(state, result, lookup.name)
                    // A synthetic VarType named after a type decl (e.g. `Log`)
                    // renders as a bare type var — show `type Log` instead.
                    if (lookup.type is MezzeType.VarType) {
                        val matchingDecl = state.parsedModule?.decls?.filterIsInstance<ParsedTypeDecl>()
                            ?.firstOrNull { it.name == lookup.name }
                        if (matchingDecl != null) {
                            // Show the aliased/wrapped type when possible so
                            // `type MyInt = Int` and `newtype UserId = Str`
                            // render usefully instead of a bare `type MyInt`.
                            val header = typeDeclHeader(lookup.name, matchingDecl.typeParams, matchingDecl.definition)
                            return appendDoc(codeBlock(header), doc, meta)
                        }
                    }
                    // A lambda's parameter, found where its name is written, says it is one — as it does from a use.
                    val isParam = TypedAstScopeWalker.bindingsAtPosition(typedModule, line, col).any {
                        it.kind == TypedAstScopeWalker.ScopeBinding.Kind.LAMBDA_PARAM && it.name == lookup.name && it.loc == lookup.loc
                    } || typedModule.decls.any { d ->
                        d is com.mezze.language.typedast.TypedLetDecl &&
                            (d.value as? com.mezze.language.typedast.TypedLambda)?.params?.any { it.loc == lookup.loc && it.name == lookup.name } == true
                    }
                    return appendDoc(codeBlock("${if (isParam) "param " else ""}${lookup.name} : $typeStr"), doc, meta)
                }
                // A declaration around a token that is not its name (a type named in its definition, a
                // constructor it declares): the token's own name says what it is, below.
                is TypedAstLookup.LookupResult.NotFound -> {} // Fall through to word-based lookup
            }

            // A name that is not a value: one reached through a module (`l::Info`, `<l::Log>`), a type variable, a
            // record field or built-in type named in an annotation. None has a typed expression of its own.
            if (!inStringText(lines[line0], char0)) {
                NameHover.qualifiedMember(state, line0, char0)?.let { return it }
                NameHover.typeVariable(state.parsedModule, word, line)?.let { return it }
                NameHover.annotationField(state.parsedModule, word, line, col)?.let { return it }
                NameHover.builtinType(word)?.let { return it }
            }

            // Local-binding hover (#124): when the cursor is on a NAME token —
            // either a let-binding's declared name (`let x = …` ← here), or
            // the param name in `{ x } -> …`, or a use of `x` further down —
            // search the scope at this position for a matching local. If we
            // get a hit, show its type; otherwise fall through to the
            // top-level / import paths below.
            val localScope = TypedAstScopeWalker.bindingsAtPosition(typedModule, line, col)
            // Iterate in reverse so innermost (shadowing) wins.
            val localHit = localScope.asReversed().firstOrNull { it.name == word }
            if (localHit != null) {
                val kindLabel = when (localHit.kind) {
                    TypedAstScopeWalker.ScopeBinding.Kind.LAMBDA_PARAM -> "param"
                    TypedAstScopeWalker.ScopeBinding.Kind.LET_LOCAL -> "let"
                    TypedAstScopeWalker.ScopeBinding.Kind.MATCH_BINDING -> "match"
                    TypedAstScopeWalker.ScopeBinding.Kind.IF_LET_BINDING -> "if let"
                }
                return codeBlock("$kindLabel ${localHit.name} : ${formatType(localHit.type)}")
            }
        }

        // If we have type check result, use it for full type info
        if (result != null) {
            // 1. Look up top-level bindings with inferred types via TypedModule
            val typedBinding = result.typedModule?.decls
                ?.filterIsInstance<com.mezze.language.typedast.TypedLetDecl>()
                ?.find { it.name == word }

            if (typedBinding != null) {
                // Prefer the user's explicit annotation when present: it
                // reflects intent and stays stable when the body has a type
                // error (in which case the inferred scheme is the wrong type).
                val annotated = state.parsedModule?.decls
                    ?.filterIsInstance<ParsedLetDecl>()
                    ?.firstOrNull { it.isSimpleBinding && it.variableName == word }
                    ?.typeAnnotation
                    ?.let {
                        try { com.mezze.language.typechecker.util.TypeAnnotationConverter.convert(it) }
                        catch (_: Exception) { null }
                    }
                val bindingType = annotated ?: typedBinding.scheme.type
                if (bindingType !is MezzeType.VarType || (annotated == null && typedBinding.scheme.abilityConstraints.isNotEmpty())) {
                    val doc = findDocForDecl(state.parsedModule, word)
                    val meta = findMetadataForDecl(state.parsedModule, word)
                    // Surface the scheme's ability constraints (`with Eq 'a`) —
                    // they're part of the signature but the bare type doesn't
                    // show them. Only when we didn't fall back to the annotation
                    // (which already carries any `with` clause verbatim).
                    val constraints = if (annotated == null)
                        renderSchemeConstraints(state, typedBinding.scheme, result.typedModule)
                    else ""
                    return appendDoc(codeBlock("$word : ${formatType(bindingType)}$constraints"), doc, meta)
                }
            }

            // 2. Look up in resolved imports — a type as the one line `mez check` prints for its declaration.
            NameHover.importedType(state, word)?.let { return appendDoc(it, resolveDoc(state, result, word).first) }
            val resolvedImport = result.resolvedImports.find { it.localName == word }
            if (resolvedImport != null) {
                val typeStr = formatType(resolvedImport.type)
                val kindPrefix = when (resolvedImport.kind) {
                    ImportKind.EFFECT -> "effect "
                    ImportKind.ABILITY -> "ability "
                    ImportKind.TYPE -> "type "
                    ImportKind.PERFORMER -> "performer "
                    ImportKind.FUNCTION -> ""
                }
                val fromModule = if (resolvedImport.modulePath.isNotEmpty()) {
                    "\n\n*from* `${resolvedImport.modulePath}`"
                } else ""
                val (doc, meta) = resolveDoc(state, result, word)
                return appendDoc(codeBlock("$kindPrefix$word : $typeStr") + fromModule, doc, meta)
            }
        }

        // Fallback: use parsedModule for basic info (even when type check failed)
        val parsedModule = state.parsedModule

        // 3. Look up type declarations from parsed module
        val typeDecl = parsedModule?.decls?.filterIsInstance<ParsedTypeDecl>()?.find { it.name == word }
        if (typeDecl != null) {
            val header = typeDeclHeader(word, typeDecl.typeParams, typeDecl.definition)
            return appendDoc(codeBlock(header), typeDecl.docComment, typeDecl.metadata)
        }

        // 3b. A constructor a type here declares: the constructor and the type it is a case of.
        parsedModule?.decls?.filterIsInstance<ParsedTypeDecl>()?.firstNotNullOfOrNull { d ->
            (d.definition as? ParsedVariantDef)?.constructors?.find { it.name == word }?.let { c -> d to c }
        }?.let { (d, c) ->
            val payload = c.dataType?.let { " " + formatTypeAnnotation(it) } ?: ""
            val owner = if (d.typeParams.isEmpty()) d.name else "${d.name} ${d.typeParams.joinToString(" ") { "'" + it.trimStart('\'') }}"
            return codeBlock("$word$payload : $owner")
        }

        if (!inStringText(line, char0)) {
            NameHover.builtinType(word)?.let { return it }
            NameHover.typeVariable(parsedModule, word, line0 + 1)?.let { return it }
        }

        // 4-5. Look up ability declarations from parsed module or imports
        // An ability in scope through the prelude (`with Eq 'a`) too, as it is declared.
        val abilityDecl = parsedModule?.decls?.filterIsInstance<ParsedAbilityDecl>()?.find { it.name == word }
            ?: result?.importedAbilities?.get(word)
            ?: word.takeIf { it.firstOrNull()?.isUpperCase() == true }?.let { w ->
                abilityDeclByName(state, result, w)
                    ?: com.mezze.language.typechecker.abilities.BuiltInAbilities.getRawAbilityDeclarations()[w]
            }

        if (abilityDecl != null) {
            val fromModule = result?.resolvedImports
                ?.find { it.localName == word && it.kind == ImportKind.ABILITY }
                ?.modulePath
                ?: stdlibModuleOf(word, com.mezze.language.typechecker.module.ExportedItemType.ABILITY)
            return formatAbilityHover(abilityDecl, fromModule)
        }

        // 5b. Look up effect declarations from parsed module or imports
        val effectDecl = parsedModule?.decls?.filterIsInstance<ParsedEffectDecl>()?.find { it.name == word }
            ?: result?.importedEffects?.get(word)

        if (effectDecl != null) {
            val fromModule = result?.resolvedImports
                ?.find { it.localName == word && it.kind == ImportKind.EFFECT }
                ?.modulePath
            return formatEffectHover(effectDecl, fromModule)
        }

        // 7. Look up let bindings from parsed module
        val letDecl = parsedModule?.decls?.filterIsInstance<ParsedLetDecl>()
            ?.filter { it.isSimpleBinding }
            ?.find { it.variableName == word }

        if (letDecl != null) {
            return appendDoc(codeBlock("let $word = ..."), letDecl.docComment, letDecl.metadata)
        }

        return null
    }


    private fun renderAbilityMethodHover(
        methodName: String,
        result: TypeCheckResult,
        state: Context,
        solvedType: MezzeType? = null,
        receiverType: MezzeType? = null,
        /** The ability the op is known to belong to (an operator's), when several declare one of its name. */
        abilityName: String? = null,
    ): String? {
        fun codeBlock(code: String): String = "```mezze\n$code\n```"

        // At a concrete call site the method's solved type is specialized to the
        // receiver (`to_str : { it: Int } -> Str`), which is far more useful than
        // the ability decl's generic `{ it: 'a } -> Str`. Prefer it whenever the
        // solved type is a fully-resolved FunctionType (no leftover tyvars) — a
        // still-polymorphic type means dispatch wasn't pinned yet, so fall back
        // to the generic decl signature below.
        val solvedArrow = solvedType as? MezzeType.FunctionType
        val specialized = solvedArrow?.takeIf { !typeHasVar(it) }

        // When the method's OWN solved type is still polymorphic (e.g. `.eq` in a
        // chain, accessed before the call pins dispatch), we can still specialize
        // via the RECEIVER if it's concrete — substitute the ability's receiver
        // type param with the receiver in the generic op annotation.
        val concreteReceiver = receiverType
            ?.takeIf { it !is MezzeType.VarType && !typeHasVar(it) }

        // The signature shown is one ARROW, printed whole, so the effect row is
        // printed with it. The row comes from the DECLARATION: an ability op's row
        // is exact and declared (`send: {…} -> … <HttpClient>`), and the call
        // site's solved method type can reach here with that row still unbound —
        // `.send {}` hovered as `{} -> Result Response HttpError`, no row, while
        // the enclosing `let` correctly showed `<HttpClient>`. Specialization
        // (solved or by receiver) decides the param and return; the row is the
        // declared one unless the solved arrow already carries one.
        // The receiver is part of what the reader asks about: `.send` on a request
        // reads `{ it: Request } -> …`, naming what it works on. The call site's
        // solved type has the receiver already applied (`{} -> …`), so the
        // declaration with the receiver substituted is shown whenever that is
        // fully concrete; the solved type is the fallback for an op whose other
        // variables only the call site pins.
        fun shown(declared: MezzeType.FunctionType, receiverTypeParam: String?): String {
            val row = declared.effects?.takeIf { it.effects.isNotEmpty() || it.effectInstances.isNotEmpty() }
            val byReceiver = if (concreteReceiver != null && receiverTypeParam != null) declared.copy(
                paramType = replaceNamedVar(declared.paramType, receiverTypeParam, concreteReceiver),
                returnType = replaceNamedVar(declared.returnType, receiverTypeParam, concreteReceiver),
            ).takeIf { !typeHasVar(it) } else null
            val arrow = when {
                byReceiver != null -> byReceiver
                specialized != null ->
                    if (specialized.effects == null && row != null) specialized.copy(effects = row) else specialized
                else -> declared
            }
            return prettyPrintTypeWithAliases(arrow, state.typeAliases)
        }

        // 1. User-defined / file-level abilities
        val localAbilities = state.parsedModule?.decls?.filterIsInstance<ParsedAbilityDecl>() ?: emptyList()
        val candidates = mutableListOf<Pair<ParsedAbilityDecl, ParsedAbilityOp>>()
        for (ability in result.importedAbilities.values + localAbilities) {
            if (abilityName != null && ability.name != abilityName) continue
            ability.operations.firstOrNull { it.name == methodName }?.let {
                candidates.add(ability to it)
            }
        }
        // 2. Stdlib + transitively-imported abilities — the prelude strips
        // bindings/types/abilities from its returned context, so we have
        // to query the project store for ABILITY decls and look at their
        // operations directly. Same pattern as dot-completion step 4.
        if (candidates.isEmpty()) {
            run {
                try {
                    for (typedAbility in (state.storeAbilityDecls?.invoke() ?: emptyList())) {
                        if (abilityName != null && typedAbility.name != abilityName) continue
                        val typedOp = typedAbility.operations.firstOrNull { it.name == methodName }
                            ?: continue
                        val declared = MezzeType.FunctionType(typedOp.paramType, typedOp.returnType, typedOp.effects)
                        return codeBlock("${typedAbility.name}.${typedOp.name} : ${shown(declared, typedAbility.receiverTypeParam)}")
                    }
                } catch (_: Throwable) { /* store may not be open */ }
            }
        }
        if (candidates.isEmpty()) return null

        // Render the first candidate. If multiple abilities share a method
        // name (rare — e.g. NumAdd.add vs Seq.add), the receiver type at
        // dispatch picks one; we don't have that info here, so just show
        // the first match. Listing all could be a follow-up.
        val (ability, op) = candidates.first()
        // The op as the one arrow it is, through the one annotation converter.
        val declared = try {
            com.mezze.language.typechecker.util.TypeAnnotationConverter.convert(
                com.mezze.language.parsedast.ParsedFunctionType(op.paramType, op.returnType, op.effects, op.abilityConstraints, op.loc),
            ) as? MezzeType.FunctionType
        } catch (_: Exception) { null }
        val bySig = declared?.let { shown(it, ability.receiverTypeParam) }
            ?: "${formatTypeAnnotation(op.paramType)} -> ${formatTypeAnnotation(op.returnType)}"
        val sig = "${ability.name}.${op.name} : $bySig"
        val doc = op.doc?.takeIf { it.isNotBlank() }?.let { "\n\n$it" } ?: ""
        return codeBlock(sig) + doc
    }

    /**
     * A constructor named in a pattern (`Ok { val } -> …`), as what it matches: the constructor with its payload, and the
     * type it is a case of — `Ok { val: Str } : Result Str E`, read off the pattern's own (solved) types, at any depth
     * and in an if-let too.
     */
    /**
     * A name a pattern binds, under the cursor where the pattern writes it (`val` in `Some { val = v }`'s `v`, or the
     * shorthand `{ label }`): `match` or `if let`, and the type the pattern's own (solved) types give it.
     */
    private fun patternNameHover(module: com.mezze.language.typedast.TypedModule, word: String, line: Int, col: Int): Pair<String, MezzeType>? {
        fun on(l: com.mezze.language.parsedast.Loc) =
            l.startLine == line && col >= l.startCol && col < l.startCol + word.length
        fun find(p: com.mezze.language.typedast.TypedPattern?): MezzeType? = when (p) {
            null -> null
            is com.mezze.language.typedast.TypedVarPattern -> if (p.name == word && on(p.loc)) p.type else null
            is com.mezze.language.typedast.TypedVariantPattern -> find(p.payload)
            is com.mezze.language.typedast.TypedRecordPattern -> p.fields.firstNotNullOfOrNull { f ->
                if (f.pattern == null) (p.type as? MezzeType.RecordType)?.fields?.get(f.name)?.takeIf { f.name == word && on(f.loc) }
                else find(f.pattern)
            }
            is com.mezze.language.typedast.TypedSeqPattern -> p.elements.firstNotNullOfOrNull { find(it) }
            else -> null
        }
        for (e in TypedAstLookup.allExprs(module, inImpls = true)) {
            if (e !is com.mezze.language.typedast.TypedMatch) continue
            for (c in e.cases) {
                c.patterns.firstNotNullOfOrNull { find(it) }?.let { return "match" to it }
                c.ifLetBindings.firstNotNullOfOrNull { find(it.pattern) }?.let { return "if let" to it }
            }
        }
        return null
    }

    private fun constructorPatternHover(module: com.mezze.language.typedast.TypedModule, word: String, line: Int, col: Int): String? {
        if (word.firstOrNull()?.isUpperCase() != true) return null
        fun on(p: com.mezze.language.typedast.TypedVariantPattern) =
            p.tag == word && p.loc.startLine == line && col >= p.loc.startCol && col < p.loc.startCol + p.tag.length
        fun find(p: com.mezze.language.typedast.TypedPattern?): com.mezze.language.typedast.TypedVariantPattern? = when (p) {
            null -> null
            is com.mezze.language.typedast.TypedVariantPattern -> if (on(p)) p else find(p.payload)
            is com.mezze.language.typedast.TypedRecordPattern -> p.fields.firstNotNullOfOrNull { find(it.pattern) }
            is com.mezze.language.typedast.TypedSeqPattern -> p.elements.firstNotNullOfOrNull { find(it) }
            else -> null
        }
        for (e in TypedAstLookup.allExprs(module, inImpls = true)) {
            if (e !is com.mezze.language.typedast.TypedMatch) continue
            for (c in e.cases) {
                val p = (c.patterns + c.ifLetBindings.map { it.pattern }).firstNotNullOfOrNull { find(it) } ?: continue
                val written = when (val pl = p.payload) {
                    null -> ""
                    is com.mezze.language.typedast.TypedRecordPattern -> {
                        val fields = (pl.type as? MezzeType.RecordType)?.fields
                        " { " + pl.fields.joinToString(", ") { f ->
                            fields?.get(f.name)?.let { "${f.name}: ${prettyPrintType(it)}" } ?: f.name
                        } + (if (pl.isOpen) ", ..." else "") + " }"
                    }
                    else -> " " + prettyPrintType(pl.type)
                }
                return "```mezze\n${constructorSignature(p.tag, p.type, written, module) { prettyPrintType(it) }}\n```"
            }
        }
        return null
    }

    /**
     * A constructor as its type declares it — `Suspended { reason: Str } : Status` — the same wherever it is written:
     * applied, matched or declared. [written] is the payload as written, for a type that does not list the constructor.
     */
    internal fun constructorSignature(
        tag: String,
        type: MezzeType,
        written: String,
        module: com.mezze.language.typedast.TypedModule? = null,
        print: (MezzeType) -> String,
    ): String {
        fun payloadOf(pl: MezzeType?): String = when (pl) {
            null -> ""
            is MezzeType.RecordType -> " { " + pl.fields.entries.joinToString(", ") { (n, t) -> "$n: ${print(t)}" } +
                (if (pl.rowVar != null) ", ..." else "") + " }"
            else -> " " + print(pl)
        }
        val variant = type as? MezzeType.VariantType
        // A constructor is a tag: applied on its own (`Suspended { … }` before anything asks for a `Status`) the
        // checker types it by its own shape. The one declared type with that constructor is what it is a case of.
        if (variant == null || variant.identity is TypeIdentity.Anonymous) {
            declaredConstructor(tag, module)?.let { (decl, payload) ->
                val owner = if (decl.typeParams.isEmpty()) decl.name else "${decl.name} ${decl.typeParams.joinToString(" ") { "'" + it.name.trimStart('\'') }}"
                return "$tag${payloadOf(payload)} : $owner"
            }
        }
        val payload = if (variant != null && variant.constructors.containsKey(tag)) payloadOf(variant.constructors[tag]) else written
        return "$tag$payload : ${print(type)}"
    }

    /**
     * The one declared type with constructor [tag] among [module] and the modules the checker holds, with the
     * constructor's declared payload — or null when none or several declare it.
     */
    private fun declaredConstructor(
        tag: String,
        module: com.mezze.language.typedast.TypedModule?,
    ): Pair<com.mezze.language.typedast.TypedTypeDecl, MezzeType?>? {
        val modules = listOfNotNull(module) + try {
            com.mezze.language.typechecker.module.ModuleTypeChecker.getAllCachedModules().values.mapNotNull { it.typedModule }
        } catch (_: Exception) { emptyList() }
        val found = LinkedHashMap<com.mezze.language.typedast.Hash, Pair<com.mezze.language.typedast.TypedTypeDecl, MezzeType?>>()
        for (m in modules) for (d in m.decls) {
            if (d !is com.mezze.language.typedast.TypedTypeDecl) continue
            val def = d.definition as? com.mezze.language.typedast.TypedVariantDef ?: continue
            if (def.constructors.containsKey(tag)) found.putIfAbsent(d.hash, d to def.constructors[tag])
        }
        return found.values.singleOrNull()
    }

    /**
     * A field's name where a record is written (`{ name = "a" }`, `r with { n = 1 }`): the field and the type of what
     * it is given. The cursor finds the record, whose own type is not the field's.
     */
    private fun fieldLabelHover(expr: com.mezze.language.typedast.TypedExpr, word: String, line: Int, col: Int): String? {
        val entries = when (expr) {
            is com.mezze.language.typedast.TypedRecord -> expr.entries
            is com.mezze.language.typedast.TypedRecordUpdate -> expr.updates
            else -> return null
        }
        for (en in entries) {
            if (en !is com.mezze.language.typedast.TypedRecordEntry.Field || en.name != word) continue
            val l = en.loc
            val inEntry = (line > l.startLine || (line == l.startLine && col >= l.startCol)) && (line < l.endLine || (line == l.endLine && col <= l.endCol))
            val v = en.value.loc
            val beforeValue = line < v.startLine || (line == v.startLine && col < v.startCol)
            if (inEntry && beforeValue) return "```mezze\n${en.name} : ${prettyPrintType(en.value.type)}\n```"
        }
        return null
    }

    /** Keywords that begin or join a declaration: not a value, and the declaration around them is not what they are. */
    private val declarationKeywords = setOf("let", "type", "newtype", "effect", "impl", "ability", "pub", "for", "where", "with", "use", "having")

    /**
     * An operator under the cursor (`+`, `==`, `&&`, …) as the ability operation it calls, specialised to its operands
     * where the call is typed. Anything else that is not a name (`->`, `=`, `|>`, a bracket) has nothing to show.
     */
    private fun operatorHover(state: Context, line0: Int, char0: Int): String? {
        val text = state.content.lines().getOrNull(line0) ?: return null
        val opChars = "+-*/%=!<>&|"
        var a = char0.coerceIn(0, text.length)
        if (a >= text.length || text[a] !in opChars) {
            // The cursor just after an operator still points at it.
            if (a > 0 && text[a - 1] in opChars) a-- else return null
        }
        var start = a; while (start > 0 && text[start - 1] in opChars) start--
        var end = a; while (end < text.length && text[end] in opChars) end++
        val op = com.mezze.language.ast.OperatorMapping.BINARY_OPERATORS[text.substring(start, end)] ?: return null
        val result = state.typeCheckResult ?: state.lastSuccessful
        val line = line0 + 1
        val col = start + 1
        // The call the operator is: the innermost one over the operator whose operands do not hold it.
        fun holds(loc: com.mezze.language.parsedast.Loc) =
            (line > loc.startLine || (line == loc.startLine && col >= loc.startCol)) && (line < loc.endLine || (line == loc.endLine && col <= loc.endCol))
        val call = result?.typedModule?.let { m ->
            TypedAstLookup.allExprs(m, inImpls = true).filterIsInstance<com.mezze.language.typedast.TypedCall>().filter { c ->
                val fn = c.function
                val named = (fn is com.mezze.language.typedast.TypedFieldAccess && fn.field == op.method) ||
                    (fn is com.mezze.language.typedast.TypedVar && fn.name == op.method)
                val operands = listOfNotNull((fn as? com.mezze.language.typedast.TypedFieldAccess)?.record) +
                    ((c.arg as? com.mezze.language.typedast.TypedRecord)?.entries?.mapNotNull {
                        (it as? com.mezze.language.typedast.TypedRecordEntry.Field)?.value
                    } ?: listOf(c.arg))
                named && holds(c.loc) && operands.none { holds(it.loc) }
            }.minByOrNull { (it.loc.endLine - it.loc.startLine) * 100_000 + (it.loc.endCol - it.loc.startCol) }
        }
        val fn = call?.function
        val receiver = (fn as? com.mezze.language.typedast.TypedFieldAccess)?.record?.type
            ?: ((call?.arg as? com.mezze.language.typedast.TypedRecord)?.entries
                ?.firstOrNull { it is com.mezze.language.typedast.TypedRecordEntry.Field && it.name == "it" }
                as? com.mezze.language.typedast.TypedRecordEntry.Field)?.value?.type
        val shown = result?.let { renderAbilityMethodHover(op.method, it, state, fn?.type, receiver, op.ability.name) }
            ?: "```mezze\n${op.ability.name}.${op.method}\n```"
        return "$shown\n\n`${op.symbol}` is `${op.ability.name}.${op.method}`"
    }

    /** Whether [character] is in a string literal's own text: inside its quotes but not in an interpolation `$(…)`. */
    private fun inStringText(line: String, character: Int): Boolean {
        var inString = false
        var depth = 0
        var i = 0
        while (i < line.length && i < character) {
            val c = line[i]
            when {
                inString && depth == 0 && c == '\\' -> i++
                depth == 0 && c == '"' -> inString = !inString
                inString && depth == 0 && c == '$' && line.getOrNull(i + 1) == '(' -> { depth = 1; i++ }
                depth > 0 && c == '(' -> depth++
                depth > 0 && c == ')' -> depth--
                !inString && c == '#' -> return false
            }
            i++
        }
        return inString && depth == 0
    }

    /**
     * The type an inherent method is called on, by name, or null when [v] is not one. A method call
     * `x.to_str {}` on an inherent impl resolves to a call of the op by its hash, the receiver passed
     * as `it`, written BEFORE the method; a plain call `to_str { it = x }` passes it after.
     */
    private fun inherentOwner(v: com.mezze.language.typedast.TypedVar, parent: com.mezze.language.typedast.TypedExpr?): String? {
        if (v.binding !is com.mezze.language.typedast.BindingRef.ByHash) return null
        val call = parent as? com.mezze.language.typedast.TypedCall ?: return null
        if (call.function !== v) return null
        val recv = (call.arg as? com.mezze.language.typedast.TypedRecord)?.entries
            ?.filterIsInstance<com.mezze.language.typedast.TypedRecordEntry.Field>()?.firstOrNull { it.name == "it" }?.value ?: return null
        val written = recv.loc.startLine < v.loc.startLine || (recv.loc.startLine == v.loc.startLine && recv.loc.startCol < v.loc.startCol)
        if (!written) return null
        return when (val t = recv.type) {
            is MezzeType.TypeApplication -> t.identity.displayNameOrNull() ?: t.constructor
            is MezzeType.RecordType -> t.identity.displayNameOrNull()
            is MezzeType.VariantType -> t.identity.displayNameOrNull()
            is MezzeType.NewtypeType -> t.name
            is MezzeType.VarType -> null
            else -> prettyPrintType(t)
        }
    }

    /** The standard library module that declares [name] as a [kind], when exactly one does. */
    private fun stdlibModuleOf(name: String, kind: com.mezze.language.typechecker.module.ExportedItemType): String? =
        com.mezze.language.typechecker.module.ImportHints.stdlibExporters(name, kind).singleOrNull()

    /** [decl]'s hover, `from` [fromModule]. */
    internal fun effectHover(decl: ParsedEffectDecl, fromModule: String?): String = formatEffectHover(decl, fromModule)

    /** [decl]'s hover, `from` [fromModule]. */
    internal fun abilityHover(decl: ParsedAbilityDecl, fromModule: String?): String = formatAbilityHover(decl, fromModule)

    /**
     * Format hover info for an ability declaration, showing all operations.
     */
    private fun formatAbilityHover(decl: ParsedAbilityDecl, fromModule: String?): String {
        fun codeBlock(code: String): String = "```mezze\n$code\n```"

        // Normalize a type-param token to exactly one leading apostrophe
        // (parser may store it with or without the `'`).
        fun tv(name: String) = "'" + name.trimStart('\'')
        // `typeParams` already includes the receiver (parser appends it), so
        // render `ability Name <extra generics> for 'receiver` without
        // repeating the receiver in both places.
        val receiver = decl.receiverTypeParam
        val generics = decl.typeParams.filter { it.trimStart('\'') != receiver?.trimStart('\'') }
        val genericsStr = if (generics.isNotEmpty()) " " + generics.joinToString(" ") { tv(it) } else ""
        val forClause = receiver?.let { " for ${tv(it)}" } ?: ""
        val header = "ability ${decl.name}$genericsStr$forClause"

        val ops = decl.operations.joinToString("\n") { op ->
            opLine(op.name, formatTypeAnnotation(op.paramType), formatTypeAnnotation(op.returnType), rowSuffix(op.effects))
        }

        val body = if (ops.isNotEmpty()) " where {\n$ops\n}" else ""
        val moduleInfo = if (!fromModule.isNullOrEmpty()) "\n\n*from* `$fromModule`" else ""

        return appendDoc(codeBlock("$header$body") + moduleInfo, decl.docComment, decl.metadata)
    }

    /**
     * Format hover info for an effect declaration, showing all operations.
     */
    private fun formatEffectHover(decl: ParsedEffectDecl, fromModule: String?): String {
        fun codeBlock(code: String): String = "```mezze\n$code\n```"

        val header = "effect ${decl.name}"

        val ops = decl.operations.joinToString("\n") { op ->
            opLine(op.name, formatTypeAnnotation(op.paramType), formatTypeAnnotation(op.returnType), rowSuffix(op.effects))
        }

        val body = if (ops.isNotEmpty()) " where {\n$ops\n}" else ""
        val moduleInfo = if (!fromModule.isNullOrEmpty()) "\n\n*from* `$fromModule`" else ""

        return appendDoc(codeBlock("$header$body") + moduleInfo, decl.docComment, decl.metadata)
    }

    /**
     * Hover for an ability impl (`impl Eq for Int where { … }`). Shows which
     * ability it implements + the target type, each op with its type (the impl's
     * own annotation when present, else the ability decl's op signature so the
     * method's shape is always visible), and a link to where the ability is
     * defined. `abilityDecl` is the resolved `ability` decl (may be null if the
     * ability is imported / unresolved — then op types fall back to the impl's).
     */
    private fun formatAbilityImplHover(
        decl: com.mezze.language.parsedast.ParsedImplAbilityDecl,
        abilityDecl: ParsedAbilityDecl?,
        fromModule: String?,
    ): String {
        fun codeBlock(code: String): String = "```mezze\n$code\n```"
        val abilityName = decl.abilityName ?: "<ability>"
        val targets = decl.targetTypes.joinToString(", ") { formatTypeAnnotation(it) }
        val header = "impl $abilityName" + if (targets.isNotEmpty()) " for $targets" else ""

        // Prefer the ability decl's op signatures (always typed); fall back to the
        // impl op's own annotation.
        val abilityOps = abilityDecl?.operations?.associateBy { it.name } ?: emptyMap()
        val ops = decl.operations.joinToString("\n") { op ->
            val sig = abilityOps[op.name]
            val param = op.paramType ?: sig?.paramType
            val ret = op.returnType ?: sig?.returnType
            if (param != null && ret != null)
                opLine(op.name, formatTypeAnnotation(param), formatTypeAnnotation(ret))
            else "  ${op.name}: …"
        }
        val body = if (ops.isNotEmpty()) " where {\n$ops\n}" else ""
        val link = fromModule?.takeIf { it.isNotEmpty() }
            ?.let { "\n\nability `$abilityName` defined in `$it`" }
            ?: "\n\nimplements ability `$abilityName`"
        return appendDoc(codeBlock("$header$body") + link, decl.docComment, decl.metadata)
    }

    /**
     * One operation line inside an impl hover, wrapped at the arrow when it
     * would otherwise run long.
     *
     * The tooltip is 34rem wide, which is about 55 monospace characters at the
     * size it renders. `request: { req: Request, config: HttpConfig } -> Result
     * Response HttpError` is 76, so it wrapped — and wrapped wherever the line
     * happened to run out, which for a type signature reads as damage. The
     * arrow is the one place a reader already expects a break, so put it there
     * and indent the continuation under the parameter.
     */
    private fun opLine(name: String, param: String, ret: String, row: String = ""): String {
        val oneLine = "  $name: $param -> $ret$row"
        return if (oneLine.length <= OP_LINE_BUDGET) oneLine
        else "  $name: $param\n      -> $ret$row"
    }

    /** An op's declared effect row as the source writes it — ` <A, B>`, ` <A, ...>`
     *  for an open row — or "" for a pure op. The declaration hover used to drop
     *  it, so `send: { it: 'a } -> Result Response HttpError` read as pure where
     *  the source says `<HttpClient>`. */
    private fun rowSuffix(effects: List<String>, polymorphic: Boolean = false): String {
        val parts = effects.distinct() + if (polymorphic) listOf("...") else emptyList()
        return if (parts.isEmpty()) "" else " <" + parts.joinToString(", ") + ">"
    }

    private fun rowSuffix(row: ParsedEffectRow?): String =
        if (row == null) "" else rowSuffix(row.effects + row.effectAnnotations.map { it.name }, row.isPolymorphic)

    /**
     * The `impl <Effect> for <Handler>` line, as written in the source.
     *
     * A handler declaration carries two things the header used to drop, both
     * of which the reader needs at the point they are looking:
     *
     *   `impl HttpClient for MockHttpClient { rules: [MockRule] } where { … }`
     *   `impl Exception for ExceptionToResult having 'error = 'e where { … }`
     *
     * The parameters are what a caller supplies at the `perform` site, so a
     * hover that omits them says nothing about the `{ rules = … }` sitting in
     * the code beside it. The `having` bindings are what give the operation
     * signatures below their meaning — without them the ops mention `'error`
     * with nothing anywhere to say what it is bound to.
     */
    private fun performerHeader(decl: ParsedPerformerDecl, name: String): String {
        val params =
            if (decl.params.isEmpty()) ""
            else decl.params.joinToString(", ", " { ", " }") {
                "${it.name}: ${formatTypeAnnotation(it.type)}"
            }
        val having =
            if (decl.associatedTypeBindings.isEmpty()) ""
            else decl.associatedTypeBindings.entries.joinToString(", ", " having ") {
                // The key may already carry its leading quote depending on
                // where it was parsed; normalise so this never renders `''error`.
                val tv = if (it.key.startsWith("'")) it.key else "'${it.key}"
                "$tv = ${formatTypeAnnotation(it.value)}"
            }
        return "impl ${decl.effect.localName} for $name$params$having"
    }

    /**
     * Hover for an effect impl / performer (`impl State for Counter where { … }`).
     * Same shape as the ability-impl hover but for effects.
     */
    private fun formatEffectImplHover(
        decl: ParsedPerformerDecl,
        effectDecl: ParsedEffectDecl?,
        fromModule: String?,
    ): String {
        fun codeBlock(code: String): String = "```mezze\n$code\n```"
        val effectName = decl.effect.localName
        val header = performerHeader(decl, decl.performerName)

        val effectOps = effectDecl?.operations?.associateBy { it.name } ?: emptyMap()
        // Hide the scope lifecycle hooks — they run automatically, they're not ops.
        val ops = decl.operations
            .filter { !com.mezze.language.ast.ScopedEffectConstants.isScopeHook(it.name) }
            .joinToString("\n") { op ->
            val sig = effectOps[op.name]
            val param = op.paramType ?: sig?.paramType
            val ret = op.returnType ?: sig?.returnType
            if (param != null && ret != null)
                opLine(op.name, formatTypeAnnotation(param), formatTypeAnnotation(ret))
            else "  ${op.name}: …"
        }
        val body = if (ops.isNotEmpty()) " where {\n$ops\n}" else ""
        val link = fromModule?.takeIf { it.isNotEmpty() }
            ?.let { "\n\neffect `$effectName` defined in `$it`" }
            ?: "\n\nimplements effect `$effectName`"
        return appendDoc(codeBlock("$header$body") + link, decl.docComment, decl.metadata)
    }

    private fun performerHover(state: Context, result: TypeCheckResult?, name: String): String? {
        fun codeBlock(code: String): String = "```mezze\n$code\n```"
        val pm = state.parsedModule

        fun effectDeclFor(effectName: String): ParsedEffectDecl? = effectDeclByName(state, result, effectName)

        // Clickable markdown link to the effect decl; falls back to the effect
        // reference in the impl header (`perf.effect.loc`, always in the impl's
        // own source) if the decl has no usable loc.
        fun effectLink(perf: ParsedPerformerDecl): String {
            val effectName = perf.effect.localName
            val localDecl = effectDeclFor(effectName)
            val loc = localDecl?.loc?.takeIf { !it.file.isNullOrEmpty() } ?: perf.effect.loc
            // A locally-declared effect (found in THIS document's parsed module)
            // links to the current document directly — its loc.file may not
            // resolve on disk (unsaved buffer), and resolveExistingFileUri would
            // then drop the link to plain text.
            // "Found" is not "here": an effect another module declares comes back from the checker's effects too,
            // and linking it to this document sent the reader to the wrong file.
            val declaredHere = state.parsedModule?.decls?.any { it is ParsedEffectDecl && it.name == effectName } == true
            val defUri = if (declaredHere) state.selfUri else state.resolveFileUri?.invoke(loc.file)
            if (defUri != null) {
                return "[`$effectName`]($defUri#L${loc.startLine},${loc.startCol})"
            }
            return "`$effectName`"
        }

        // Render one impl as Mezze: `impl <Effect> for <name> where { ops }`.
        // Each op shows `op: Param -> Ret`, preferring the impl's own annotation
        // else the effect decl's op sig (imported impl ops carry null types).
        fun renderImpl(perf: ParsedPerformerDecl): String {
            val effectName = perf.effect.localName
            val sigByName = effectDeclFor(effectName)?.operations?.associateBy { it.name } ?: emptyMap()
            val opLines = perf.operations
                .filter { !com.mezze.language.ast.ScopedEffectConstants.isScopeHook(it.name) }
                .joinToString("\n") { op ->
                val sig = sigByName[op.name]
                val param = op.paramType ?: sig?.paramType
                val ret = op.returnType ?: sig?.returnType
                if (param != null && ret != null)
                    opLine(op.name, formatTypeAnnotation(param), formatTypeAnnotation(ret))
                else "  ${op.name}"
            }
            val header = performerHeader(perf, name)
            return if (opLines.isBlank()) header else "$header where {\n$opLines\n}"
        }

        // Local impls whose target is this name.
        val localImpls = pm?.decls?.filterIsInstance<ParsedPerformerDecl>()
            ?.filter { it.performerName == name } ?: emptyList()
        val perfs = if (localImpls.isNotEmpty()) localImpls
            // Imported performer. Performers live in TypeCheckResult.importedImpls
            // (keyed by name), NOT resolvedImports — the ResolvedImport builder
            // has no PERFORMER case, so a `use …::{ Console }` performer is
            // absent from resolvedImports entirely.
            else result?.importedImpls?.get(name)?.let { listOf(it) } ?: emptyList()
        if (perfs.isEmpty()) return null

        val body = perfs.joinToString("\n\n") { renderImpl(it) }
        val links = perfs
            .distinctBy { it.effect.localName }
            .joinToString("\n") { "handles effect ${effectLink(it)}" }
        return codeBlock(body) + "\n\n$links"
    }

    /**
     * Resolve an effect decl by name, from anywhere it might be reachable:
     * local decls, then by-name + transitively-loaded effects (allEffects),
     * then — for an effect whose ONLY its performer was imported (`Log` behind
     * `use …::{ Console }`, so it's in neither map) — a scan of every parsed
     * module. The last fallback recovers op signatures + decl loc.
     */
    fun effectDeclByName(state: Context, result: TypeCheckResult?, effectName: String): ParsedEffectDecl? =
        state.parsedModule?.decls?.filterIsInstance<ParsedEffectDecl>()?.find { it.name == effectName }
            ?: result?.allEffects?.get(effectName)
            ?: com.mezze.language.typechecker.ModuleResolver.getAllParsedModules().values
                .firstNotNullOfOrNull { m ->
                    m.decls.filterIsInstance<ParsedEffectDecl>().find { it.name == effectName }
                }

    /** Ability-decl analogue of [effectDeclByName] (local → imported → scan). */
    fun abilityDeclByName(state: Context, result: TypeCheckResult?, abilityName: String): ParsedAbilityDecl? =
        state.parsedModule?.decls?.filterIsInstance<ParsedAbilityDecl>()?.find { it.name == abilityName }
            ?: result?.importedAbilities?.get(abilityName)
            ?: com.mezze.language.typechecker.ModuleResolver.getAllParsedModules().values
                .firstNotNullOfOrNull { m ->
                    m.decls.filterIsInstance<ParsedAbilityDecl>().find { it.name == abilityName }
                }

    /**
     * Resolve doc + metadata for `name` at hover time, walking from
     * narrowest to widest scope:
     *
     *   1. The user's own parsed module (local decls).
     *   2. The parsed module the user imported `name` from — looked up in
     *      ModuleTypeChecker's in-memory cache. This honors the *specific*
     *      import source, so same-named symbols across modules (`min` in
     *      std::int vs std::collections::seq) resolve to the right doc,
     *      and modules StdlibPrecompiler never indexed (effects, codec,
     *      etc.) work without a build-time re-walk.
     *   3. The on-disk store, for cold-start lookups when nothing has
     *      been parsed yet.
     */
    private fun resolveDoc(
        state: Context,
        result: TypeCheckResult?,
        name: String
    ): Pair<String?, ParsedMetadata?> {
        // (1) user's file
        findDocForDecl(state.parsedModule, name)?.let { doc ->
            return doc to findMetadataForDecl(state.parsedModule, name)
        }
        // (2) imported module's parsed AST
        val importPath = result?.resolvedImports
            ?.find { it.localName == name }
            ?.modulePath
            ?.takeIf { it.isNotEmpty() }
        if (importPath != null) {
            val parsed = com.mezze.language.typechecker.module.ModuleTypeChecker
                .getAllCachedModules()[importPath]?.parsedModule
            if (parsed != null) {
                findDocForDecl(parsed, name)?.let { doc ->
                    return doc to findMetadataForDecl(parsed, name)
                }
            }
        }
        // (3) on-disk store
        return state.docFromStore?.invoke(name) to null
    }

    /**
     * Append a doc comment and deprecation warning to hover markdown.
     */
    private fun appendDoc(hover: String, doc: String?, metadata: ParsedMetadata? = null): String {
        val parts = mutableListOf(hover)

        // Deprecation warning
        if (metadata?.isDeprecated == true) {
            val deprecation = buildString {
                append("**Deprecated**")
                metadata.since?.let { append(" since $it") }
                metadata.note?.let { append(" — $it") }
            }
            parts.add(deprecation)
        }

        // Doc comment — normalized so multi-block markdown (headings, lists,
        // fenced code, tables) renders correctly in the client's renderer.
        if (!doc.isNullOrBlank()) {
            parts.add(renderDocMarkdown(doc))
        }

        return parts.joinToString("\n\n---\n\n")
    }

    /**
     * Look up the doc comment for a named declaration from the current file's ParsedModule.
     * Returns the doc string or null.
     */
    fun findDocForDecl(parsedModule: ParsedModule?, name: String): String? {
        if (parsedModule == null) return null
        for (decl in parsedModule.decls) {
            val declName = when (decl) {
                is ParsedLetDecl -> if (decl.isSimpleBinding) decl.variableName else null
                is ParsedTypeDecl -> decl.name
                is ParsedAbilityDecl -> decl.name
                is ParsedEffectDecl -> decl.name
                is ParsedPerformerDecl -> decl.performerName
                else -> null
            }
            if (declName == name) return decl.docComment
        }
        return null
    }

    /**
     * Find the metadata for a named declaration from the current file's ParsedModule.
     */
    private fun findMetadataForDecl(parsedModule: ParsedModule?, name: String): ParsedMetadata? {
        if (parsedModule == null) return null
        for (decl in parsedModule.decls) {
            val declName = when (decl) {
                is ParsedLetDecl -> if (decl.isSimpleBinding) decl.variableName else null
                is ParsedTypeDecl -> decl.name
                is ParsedAbilityDecl -> decl.name
                is ParsedEffectDecl -> decl.name
                is ParsedPerformerDecl -> decl.performerName
                else -> null
            }
            if (declName == name) return decl.metadata
        }
        return null
    }

    /**
     * Normalize a `##`-sourced doc comment (stored as `\n`-joined lines) into
     * well-formed markdown. The parser joins doc lines with a single `\n`, but
     * markdown needs a blank line between BLOCK elements — otherwise a heading
     * runs into the following paragraph, a list glues to the text above it, and
     * a fenced code block never opens. We insert `\n\n` at block boundaries
     * while keeping consecutive lines of the SAME block (list items, code-fence
     * interior, table rows, paragraph soft-wraps) together.
     *
     * Client-agnostic: emits standard CommonMark/GFM text, so it renders the
     * same in VS Code (markdown-it), Zed, and any other LSP client.
     */
    fun renderDocMarkdown(doc: String): String {
        val lines = doc.split("\n")
        val out = StringBuilder()
        var inFence = false
        var prevKind: DocLineKind? = null

        for ((i, raw) in lines.withIndex()) {
            val line = raw
            val trimmed = line.trimStart()
            val kind = classifyDocLine(trimmed, inFence)

            // A fence toggles code-block mode; the toggle line itself is FENCE.
            if (trimmed.startsWith("```")) inFence = !inFence

            if (i > 0) {
                // Blank line between two different block kinds, or when either
                // side is a heading/fence/blockquote/table/hr boundary. Runs of
                // the same block kind (LIST↔LIST, TEXT↔TEXT inside a paragraph,
                // CODE↔CODE inside a fence) stay on adjacent lines.
                val needBlank = when {
                    inFence || prevKind == DocLineKind.CODE -> false        // inside a fence: keep verbatim
                    kind == DocLineKind.BLANK || prevKind == DocLineKind.BLANK -> false // author already spaced it
                    kind == prevKind && kind == DocLineKind.LIST -> false   // adjacent list items
                    kind == prevKind && kind == DocLineKind.TABLE -> false  // adjacent table rows
                    kind == prevKind && kind == DocLineKind.TEXT -> false   // paragraph soft-wrap
                    else -> true
                }
                out.append(if (needBlank) "\n\n" else "\n")
            }
            out.append(line)
            prevKind = kind
        }
        return out.toString()
    }

    /**
     * Render a type scheme's ability constraints as a ` with Eq 'a, Ord 'b`
     * suffix (empty string when there are none). Ability names come from the
     * constraint's hash — resolved first against the current typed module's
     * ability decls, then the store's ability index (covers stdlib). A
     * constraint whose ability we can't name is skipped rather than shown as a
     * raw hash.
     */
    private fun renderSchemeConstraints(
        state: Context,
        scheme: com.mezze.language.typedast.TypeScheme,
        typedModule: com.mezze.language.typedast.TypedModule?,
    ): String {
        if (scheme.abilityConstraints.isEmpty()) return ""
        val nameByHash = HashMap<Any, String>()
        typedModule?.abilityDecls?.forEach { nameByHash[it.hash] = it.name }
        try {
            state.storeAbilityDecls?.invoke()?.forEach {
                nameByHash.putIfAbsent(it.hash, it.name)
            }
        } catch (_: Exception) {}

        val rendered = scheme.abilityConstraints.mapNotNull { c ->
            val name = nameByHash[c.abilityHash] ?: return@mapNotNull null
            val args = if (c.typeArgs.isNotEmpty())
                " " + c.typeArgs.joinToString(" ") { prettyPrintType(it) }
            else ""
            "$name$args"
        }
        return if (rendered.isEmpty()) "" else " with ${rendered.joinToString(", ")}"
    }

    /**
     * Replace every VarType named [varName] in [type] with [replacement],
     * recursively. Used to specialize an ability op's generic annotation to a
     * concrete receiver — e.g. `Eq for 'a`'s `eq : { it: 'a, other: 'a } -> Bool`
     * becomes `{ it: Int, other: Int } -> Bool` when the receiver is `Int`.
     */
    private fun replaceNamedVar(type: MezzeType, varName: String, replacement: MezzeType): MezzeType {
        val bare = varName.trimStart('\'')
        if (type is MezzeType.VarType && type.variable.name.trimStart('\'') == bare) return replacement
        return type.transformChildren { replaceNamedVar(it, varName, replacement) }
    }

    /**
     * Specialize an ability op's `param -> return` signature to a concrete
     * receiver [receiver] by substituting the ability's receiver type param.
     * Returns null if the annotation can't be converted (falls back to generic).
     */
    fun specializeAbilityOp(
        op: ParsedAbilityOp,
        receiverTypeParam: String?,
        receiver: MezzeType,
        aliases: Map<String, TypeAliasInfo>,
    ): String? {
        if (receiverTypeParam == null) return null
        return try {
            val conv = com.mezze.language.typechecker.util.TypeAnnotationConverter
            val param = replaceNamedVar(conv.convert(op.paramType), receiverTypeParam, receiver)
            val ret = replaceNamedVar(conv.convert(op.returnType), receiverTypeParam, receiver)
            "${prettyPrintTypeWithAliases(param, aliases)} -> ${prettyPrintTypeWithAliases(ret, aliases)}"
        } catch (_: Exception) { null }
    }

    /** True if [type] still contains any unresolved type variable. */
    private fun typeHasVar(type: MezzeType): Boolean =
        com.mezze.language.ast.collectTypeVarsInOrder(type).isNotEmpty()


    /**
     * Extract the word at a character position in a line.
     */
    fun extractWordAt(line: String, character: Int): String? {
        if (character > line.length) return null

        var start = character
        var end = character

        // Find start of word
        while (start > 0 && isIdentifierChar(line[start - 1])) {
            start--
        }

        // Find end of word
        while (end < line.length && isIdentifierChar(line[end])) {
            end++
        }

        return if (start < end) line.substring(start, end) else null
    }

    /**
     * True if `character` sits at or after the start of a line comment on
     * `line`. Mezze line comments begin with `#` (covering `#`, `##` doc, and
     * `#{ }` metadata). A `#` inside a double-quoted string doesn't start a
     * comment, so we track string state while scanning. Used to suppress hover
     * (and could gate other position features) over comment prose.
     */
    fun isInsideLineComment(line: String, character: Int): Boolean {
        var inString = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '\\' && inString -> { i++ }  // skip escaped char in a string
                c == '"' -> inString = !inString
                c == '#' && !inString -> return character >= i
            }
            i++
        }
        return false
    }

    /** Whether [character] falls inside a string literal on [line] (an interpolation `$(…)` counts as inside). */
    fun isInsideString(line: String, character: Int): Boolean {
        var inString = false
        var i = 0
        while (i < line.length && i < character) {
            val c = line[i]
            when {
                c == '\\' && inString -> { i++ }
                c == '"' -> inString = !inString
                c == '#' && !inString -> return false
            }
            i++
        }
        return inString
    }

    /** What an expression keyword does, worded as the syntax guide words it. Null for any other word. */
    fun expressionKeywordDoc(word: String): String? {
        val (form, what) = when (word) {
            "if", "then", "else" -> "if cond then a else b" to "A conditional: `cond` is a `Bool` (or `if let Pattern = x` matches a pattern); both branches have the same type, the type of the whole `if`."
            "match", "is" -> "match x is\n  Pattern -> result" to "A pattern match: the first arm whose pattern matches `x` gives the result. Every case must be handled (`_ ->` catches the rest)."
            "do" -> "do\n  stmt\n  result" to "A block: statements run in order, and the last expression is the block's value."
            "perform", "in" -> "perform Handler in body" to "Supplies a handler: `body` runs with `Handler` handling the effects it performs. Several handlers are separated by commas."
            else -> return null
        }
        return "```mezze\n$form\n```\n\n$what"
    }

    fun isIdentifierChar(c: Char): Boolean {
        return c.isLetterOrDigit() || c == '_' || c == '\''
    }

    /**
     * Format a ParsedTypeAnnotation to a readable string.
     */
    fun formatTypeAnnotation(type: ParsedTypeAnnotation): String {
        return when (type) {
            is ParsedNamedType -> type.name
            is ParsedRecordType -> {
                if (type.entries.isEmpty()) "{}"
                else "{ ${type.entries.joinToString(", ") { "${it.name}: ${formatTypeAnnotation(it.type)}" }} }"
            }
            is ParsedFunctionType -> {
                val constraints = if (type.abilityConstraints.isNotEmpty()) {
                    " with ${type.abilityConstraints.joinToString(", ") { c ->
                        c.abilityName + if (c.typeArgs.isNotEmpty()) " ${c.typeArgs.joinToString(" ") { formatTypeAnnotation(it) }}" else ""
                    }}"
                } else ""
                "${formatTypeAnnotation(type.paramType)}$constraints -> ${formatTypeAnnotation(type.returnType)}"
            }
            is ParsedTypeApp -> {
                if (type.args.isEmpty()) type.constructor
                else "${type.constructor} ${type.args.joinToString(" ") { formatTypeAnnotation(it) }}"
            }
            is ParsedSeqType -> "[${formatTypeAnnotation(type.elementType)}]"
            is ParsedVariantType -> "| ${type.constructors.joinToString(", ") { it.name }} |"
            is ParsedQualifiedType -> "${type.modulePath}::${type.typeName}"
        }
    }

    private fun classifyDocLine(trimmed: String, inFence: Boolean): DocLineKind = when {
        inFence -> DocLineKind.CODE
        trimmed.isEmpty() -> DocLineKind.BLANK
        trimmed.startsWith("```") -> DocLineKind.FENCE
        trimmed.startsWith("#") -> DocLineKind.HEADING
        trimmed.matches(Regex("""^([-*+]\s|\d+[.)]\s).*""")) -> DocLineKind.LIST
        trimmed.startsWith(">") -> DocLineKind.QUOTE
        trimmed.startsWith("|") -> DocLineKind.TABLE
        trimmed.matches(Regex("""^(-{3,}|\*{3,}|_{3,})$""")) -> DocLineKind.HR
        else -> DocLineKind.TEXT
    }

    private enum class DocLineKind { HEADING, LIST, FENCE, CODE, QUOTE, TABLE, HR, BLANK, TEXT }

    /**
     * A type declaration's header, as it would be written in source.
     *
     * Records and variants used to fall through to a bare `type Money`, which
     * only restates the name the reader is already pointing at. Exhaustive over
     * [ParsedTypeDef] — a new definition kind must decide what to show here.
     */
    /** A type declaration's hover line: [com.mezze.language.ast.TypeDeclText], the line `mez check` prints for it. */
    fun typeDeclHeader(name: String, params: List<String>, def: ParsedTypeDef): String {
        val t = com.mezze.language.ast.TypeDeclText
        val body = when (def) {
            is ParsedRecordDef -> t.record(def.fields.map { it.name to formatTypeAnnotation(it.type) }, def.isOpen)
            is ParsedVariantDef -> t.variant(def.constructors.map { c -> c.name to c.dataType?.let { formatTypeAnnotation(it) } }, def.isOpen)
            is ParsedNewtypeDef -> t.newtype(formatTypeAnnotation(def.wrappedType))
            is ParsedTypeAliasDef -> formatTypeAnnotation(def.aliasedType)
        }
        return t.line(name, params, body)
    }
}
