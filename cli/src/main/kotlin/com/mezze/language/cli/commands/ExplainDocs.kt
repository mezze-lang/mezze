package com.mezze.language.cli.commands

import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.display

/**
 * Long-form documentation for `mez --explain CODE`: one doc per error code
 * ([EXPLAIN_DOCS], in ExplainDocsText.kt), each with a small program that
 * reports the code and its fixed version — both checked by ExplainDocsTest.
 */
object ExplainDocs {
    fun lookup(code: String): String? = EXPLAIN_DOCS[code.uppercase()]
    fun hasDoc(code: ErrorCode): Boolean = code.display() in EXPLAIN_DOCS

    /** Every documented code with its title: `T0201` to what its docs' `# T0201: …` heading says. */
    fun titles(): List<Pair<String, String>> = EXPLAIN_DOCS.entries.sortedBy { it.key }.map { (code, doc) ->
        code to doc.lineSequence().first().removePrefix("#").trim().removePrefix("$code:").trim()
    }
}
