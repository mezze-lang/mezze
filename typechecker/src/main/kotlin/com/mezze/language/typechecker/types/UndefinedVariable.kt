package com.mezze.language.typechecker.types

import com.mezze.language.ast.ModulePath
import com.mezze.language.parsedast.Loc

/** A name nothing defines, where it was written. */
data class UndefinedVariable(
    val name: String,
    val loc: Loc?,
    val qualifier: ModulePath? = null,
    val isQualified: Boolean = false,
    /** Whether it is the function of a call (`return { val = x }`), not a value written alone. */
    val called: Boolean = false,
)
