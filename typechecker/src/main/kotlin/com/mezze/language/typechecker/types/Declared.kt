package com.mezze.language.typechecker.types

import com.mezze.language.ast.MagicParams
import com.mezze.language.ast.MezzeType
import com.mezze.language.parsedast.*
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.util.TypeAnnotationConverter

internal fun bodyContainsNativeCall(expr: ParsedExpr): Boolean = when (expr) {
    is ParsedIdentifier -> expr.localName.startsWith(com.mezze.language.ast.MagicParams.NATIVE_PREFIX)
    is ParsedLambda -> bodyContainsNativeCall(expr.body)
    is ParsedFunctionCall -> bodyContainsNativeCall(expr.function)
    is ParsedDo -> bodyContainsNativeCall(expr.result) || expr.statements.any { stmt ->
        when (stmt) {
            is ParsedStatement.Let -> bodyContainsNativeCall(stmt.value)
            is ParsedStatement.Expr -> bodyContainsNativeCall(stmt.expr)
            else -> false
        }
    }
    else -> false
}

/**
 * Fill [out] with `nativeName -> { fields } -> return`, read off each `pub let`
 * that wraps exactly one native call.
 *
 * The wrapper states the native's type: `pub let clamp: { n: Int, min: Int, max:
 * Int } -> Int = { n, min, max } -> __native_int_clamp { n = n, min = min, max =
 * max }` maps each of the native's OWN field names to the declared type of the
 * parameter handed to it. Anything less direct than that — a computed argument, a
 * field the wrapper does not have a parameter for — is skipped, because then the
 * wrapper's type is not the native's.
 */
internal fun collectNativeDeclaredTypes(
    decls: List<ParsedDecl>,
    annotationTypes: Map<ParsedLetDecl, MezzeType>,
    out: MutableMap<String, MezzeType>,
) {
    val conflicting = HashSet<String>()
    for (decl in decls) {
        if (decl !is ParsedLetDecl) continue
        val declType = annotationTypes[decl] as? MezzeType.FunctionType ?: continue
        val wrapperParams = (declType.paramType as? MezzeType.RecordType)?.fields ?: continue
        val lambda = decl.value as? ParsedLambda ?: continue
        val call = lambda.body as? ParsedFunctionCall ?: continue
        val callee = call.function as? ParsedIdentifier ?: continue
        val nativeName = callee.localName
        if (!nativeName.startsWith(MagicParams.NATIVE_PREFIX)) continue
        val args = call.arguments as? ParsedRecordLit ?: continue

        val fields = LinkedHashMap<String, MezzeType>()
        var direct = true
        for (entry in args.entries) {
            val field = entry as? ParsedRecordEntry.Field
            if (field == null) { direct = false; break }
            val passed = field.value as? ParsedIdentifier
            if (passed == null) { direct = false; break }
            val paramType = wrapperParams[passed.localName]
            if (paramType == null) { direct = false; break }
            fields[field.name] = paramType
        }
        if (!direct || fields.isEmpty()) continue

        val nativeType = MezzeType.FunctionType(
            paramType = MezzeType.RecordType(fields),
            returnType = declType.returnType,
        )
        val existing = out[nativeName]
        when {
            nativeName in conflicting -> Unit
            existing == null -> out[nativeName] = nativeType
            existing != nativeType -> { out.remove(nativeName); conflicting.add(nativeName) }
        }
    }
}

/** How a module's written annotations are read against [registry]. */
internal fun constraintConversionConfigFor(registry: DeclarationRegistry): TypeAnnotationConverter.ConversionConfig =
    TypeAnnotationConverter.ConversionConfig(
        resolveTypeHash = { registry.typeDeclarations[it]?.let { d -> d.identity } },
        resolveAbilityHash = { registry.abilityDeclarations[it]?.contentHash },
        validateEffects = { effectRow ->
            TypeAnnotationConverter.validateUnknownEffects(
                effectRow, registry.effectDeclarations.keys
            )
        },
        resolveEffectHashes = { names ->
            names.mapNotNull { name ->
                registry.effectDeclarations[name]?.contentHash?.let { name to it }
            }.toMap()
        },
        honorOpenRowVars = true,
        inlineVariantNaming = true,
        convertEffectAnnotations = true,
        resolveTypeAlias = { name ->
            registry.lookupType(name)?.let { decl ->
                com.mezze.language.typechecker.context.ContextBuilder
                    .aliasedAnnotationForTypeDecl(decl)?.let { ann -> ann to decl.typeParams }
            }
        },
        associatedTypesForEffect = { name ->
            registry.effectDeclarations[name]?.associatedTypes ?: emptyList()
        },
        effectName = { name, stamped, at ->
            com.mezze.language.typechecker.util.EffectNames.declared(name, stamped, at, registry::lookupEffect)
        },
    )

/** How a call's argument is named in a diagnostic: its one field, its first few, or the name passed whole. */
internal fun argumentNameOf(expr: ParsedExpr): String? {
    return when (expr) {
        is ParsedRecordLit -> {
            val fieldNames = expr.entries.mapNotNull { entry ->
                when (entry) {
                    is ParsedRecordEntry.Field -> entry.name
                    else -> null
                }
            }
            when {
                fieldNames.isEmpty() -> null
                fieldNames.size == 1 -> fieldNames.first()
                fieldNames.size <= 3 -> "{${fieldNames.joinToString(", ")}}"
                else -> "{${fieldNames.take(3).joinToString(", ")}, ...}"
            }
        }
        is ParsedIdentifier -> expr.localName
        else -> null
    }
}
