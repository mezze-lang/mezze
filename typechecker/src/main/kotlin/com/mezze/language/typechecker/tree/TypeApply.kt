package com.mezze.language.typechecker.tree

import com.mezze.language.ast.MezzeType

/** What a tree's types are read through as the tree is built: the solve's answers, or nothing for types already final. */
fun interface TypeApply {
    fun apply(type: MezzeType): MezzeType

    companion object {
        val IDENTITY = TypeApply { it }
    }
}
