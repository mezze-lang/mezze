package com.mezze.language.typechecker.validation

import com.mezze.language.parsedast.ParsedRecordType
import com.mezze.language.parsedast.ParsedTypeAnnotation
import com.mezze.language.typechecker.util.StringDistance

/**
 * An impl's operations against the ones its ability or effect declares.
 *
 * A misspelt operation is ONE mistake, though it leaves a declared operation missing and an undeclared one
 * extra: each extra operation that reads as a misspelling of a missing one is paired with it ([misspelt]), and
 * reported once, at the misspelling, as "did you mean". Only what is left unpaired is missing or extra.
 */
internal class ImplOpSpelling(declared: Collection<String>, implemented: Collection<String>, ignoredExtras: Set<String> = emptySet()) {
    /** Each misspelt operation (as written) to the declared one it was meant as. */
    val misspelt: Map<String, String>
    val missing: List<String>
    val extra: List<String>

    init {
        val miss = declared.filter { it !in implemented }.toMutableList()
        val ext = implemented.filter { it !in declared && it !in ignoredExtras }
        val paired = LinkedHashMap<String, String>()
        for (e in ext) {
            val meant = StringDistance.closeNames(e, miss, maxResults = 1).firstOrNull() ?: continue
            paired[e] = meant
            miss.remove(meant)
        }
        misspelt = paired
        missing = miss
        extra = ext.filter { it !in paired }
    }

    companion object {
        /** An operation as a definition to paste: `record = { msg } -> …`, its parameters as the declaration names them. */
        fun template(name: String, paramType: ParsedTypeAnnotation?): String {
            val params = (paramType as? ParsedRecordType)?.entries?.map { it.name }
            val record = when {
                params == null -> "{ … }"
                params.isEmpty() -> "{}"
                else -> "{ ${params.joinToString(", ")} }"
            }
            return "$name = $record -> …"
        }
    }
}
