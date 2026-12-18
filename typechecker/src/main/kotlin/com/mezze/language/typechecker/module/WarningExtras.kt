package com.mezze.language.typechecker.module

import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.diagnostics.FixHint
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A warning's hints and fixes as its kept row holds them ([com.mezze.language.store.WarningRow.extra]), so a warning
 * `mez check` prints from the store says what a freshly checked one says, and an editor offers the same fixes.
 *
 * Only the fixes a warning gives are written ([FixHint.RemoveRange], [FixHint.Rename], [FixHint.Suggestion]); another
 * kind is left out, as a row cannot say what it would mean.
 */
object WarningExtras {
    private val json = Json

    /** [hints] and [fixHints] as one value, or null when there is neither. */
    fun encode(hints: List<String>, fixHints: List<FixHint>): String? {
        val fixes = fixHints.mapNotNull(::fix)
        if (hints.isEmpty() && fixes.isEmpty()) return null
        return JsonObject(buildMap {
            if (hints.isNotEmpty()) put("h", JsonArray(hints.map(::JsonPrimitive)))
            if (fixes.isNotEmpty()) put("f", JsonArray(fixes))
        }).toString()
    }

    /** What [encode] wrote: hints, then fixes; nothing for null or a value it cannot read. */
    fun decode(extra: String?): Pair<List<String>, List<FixHint>> {
        if (extra == null) return emptyList<String>() to emptyList()
        val o = runCatching { json.parseToJsonElement(extra).jsonObject }.getOrNull() ?: return emptyList<String>() to emptyList()
        val hints = o["h"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
        val fixes = o["f"]?.jsonArray?.mapNotNull { e -> runCatching { unfix(e.jsonObject) }.getOrNull() }.orEmpty()
        return hints to fixes
    }

    private fun loc(l: Loc) = JsonArray(listOf(JsonPrimitive(l.file), JsonPrimitive(l.startLine), JsonPrimitive(l.startCol), JsonPrimitive(l.endLine), JsonPrimitive(l.endCol)))

    private fun unloc(a: JsonArray) = Loc(
        a[0].jsonPrimitive.content, a[1].jsonPrimitive.int, a[2].jsonPrimitive.int, a[3].jsonPrimitive.int, a[4].jsonPrimitive.int,
    )

    private fun fix(h: FixHint): JsonObject? = when (h) {
        is FixHint.RemoveRange -> JsonObject(mapOf("k" to JsonPrimitive("remove"), "at" to loc(h.loc), "label" to JsonPrimitive(h.label)))
        is FixHint.Rename -> JsonObject(mapOf("k" to JsonPrimitive("rename"), "at" to loc(h.loc), "to" to JsonArray(h.candidates.map(::JsonPrimitive))))
        is FixHint.Suggestion -> JsonObject(mapOf(
            "k" to JsonPrimitive("suggest"), "at" to loc(h.loc), "m" to JsonPrimitive(h.message),
            "e" to JsonArray(h.edits.map { e -> JsonArray(listOf(loc(e.loc), JsonPrimitive(e.newText), JsonPrimitive(e.at.name))) }),
        ))
        else -> null
    }

    private fun unfix(o: JsonObject): FixHint? {
        val at = unloc(o["at"]!!.jsonArray)
        return when (o["k"]?.jsonPrimitive?.content) {
            "remove" -> FixHint.RemoveRange(at, o["label"]!!.jsonPrimitive.content)
            "rename" -> FixHint.Rename(at, o["to"]!!.jsonArray.map { it.jsonPrimitive.content })
            "suggest" -> FixHint.Suggestion(o["m"]!!.jsonPrimitive.content, o["e"]!!.jsonArray.map { e ->
                val (l, text, p) = e.jsonArray
                FixHint.Edit(unloc(l.jsonArray), text.jsonPrimitive.content, FixHint.Placement.valueOf(p.jsonPrimitive.content))
            })
            else -> null
        }
    }
}
