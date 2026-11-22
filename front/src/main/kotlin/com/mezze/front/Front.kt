package com.mezze.front

/**
 * The process's shared front-end tables: one interner and one type table for
 * every thread, so a name or a type is the same int wherever it is met.
 */
object Front {
    val names = Interner()
    val types = TypeTable(names)

    /** The old pipeline's types to and from [types], while it exists. */
    val old = OldTypes(types)
}
