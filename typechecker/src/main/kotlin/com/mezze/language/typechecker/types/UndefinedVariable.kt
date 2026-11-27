package com.mezze.language.typechecker.types

import com.mezze.language.ast.ModulePath
import com.mezze.language.parsedast.Loc

/** A name nothing defines, where it was written. */
data class UndefinedVariable(
    val name: String,
    val loc: Loc?,
    val qualifier: ModulePath? = null,
    val isQualified: Boolean = false
)
