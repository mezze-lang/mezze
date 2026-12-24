package com.mezze.language.truffleir

import com.mezze.language.typedast.Hash
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encoding.decodeStructure
import kotlinx.serialization.encoding.encodeStructure

/**
 * TruffleIR — minimal serializable representation for execution.
 *
 * No abilities. No generics. Just execution.
 * Optional type annotations (returnType, typeTag) are carried through for
 * later compilation stages but are not required — all default to null.
 * This is what gets serialized to SQLite and read by TruffleCompiler.
 */

@Serializable
enum class SlotKind {
    LONG, DOUBLE, BOOLEAN, OBJECT
}

/**
 * Whether a value can be ordered by the Direct{LessThan,GreaterThan,Le,Ge}
 * nodes, or needs its type's own `Ord` instance.
 *
 * This is a DECISION carried from where the type was known, not a type to be
 * re-derived — [SlotKind] cannot answer it, because `Str` and a record are both
 * OBJECT while only the first is directly comparable.
 *
 * A fused sink that compares values it did not prove [DIRECT] silently
 * substitutes a primitive `<` for the instance the program asked for: a crash
 * for a record or variant, and a WRONG ANSWER for a newtype whose Ord disagrees
 * with the type it wraps. Absent (null) means the compiler could not decide, and
 * callers must treat that exactly like [INSTANCE] — never fuse on a guess.
 */
@Serializable
enum class OrdKind {
    /** long / double / Str / Frac — what the Direct comparison nodes specialize. */
    DIRECT,

    /** Ordering requires the type's `Ord` impl. */
    INSTANCE,
}

/**
 * WHICH COLLECTION A VALUE IS, for the passes that must know how to read it.
 *
 * The same kind of decision as [OrdKind], for the same reason and carried the
 * same way: from where the TYPE was known, never re-derived. [SlotKind] cannot
 * answer it — a Seq, a Set, a Map and a record are all OBJECT.
 *
 * WHAT WENT WRONG WITHOUT IT. `ChainCanonicalizer` had nothing to read, so it
 * asked the native's NAME instead: `name.startsWith("__native_seq_")` was taken
 * to mean "this produces a Seq". The module a native lives in is not its return
 * type — six natives in the seq module hand back a different collection
 * (`to_list`, `to_set`, `to_deque`, `to_sorted_set`, `to_map`, `to_sorted_map`)
 * — so a chain whose source peeled down to one of them was read with `SeqSize`
 * and an indexed `SeqGet`, and
 *
 *     seq::size { xs = set::to_seq { s = seq::to_set { xs = xs } } }
 *
 * threw `UnsupportedSpecializationException … SeqSize_Node … [MezzeSet]` on a
 * two-element seq. A label is for dispatching once; it is not a type.
 *
 * Absent (null) means the compiler could not decide — an unsolved type variable
 * — and a caller must treat that exactly like [OTHER]: never fuse on a guess.
 */
@Serializable
enum class CollectionKind {
    SEQ,
    ITER,
    LIST,
    SET,
    SORTED_SET,
    DEQUE,
    MAP,
    SORTED_MAP,
    BYTES,

    /**
     * A NonEmptyList — known to the chain layer for its PREDICATE SINKS only (`any`, `all`), which it walks
     * through the chunked cursor (SourceIR.RawCursor, 2026-12-23). Its other ops are deliberately not chain
     * ops: a nonemptylist promoted like a set measured 22x worse (ChainCanonicalizer.promoteOpaqueSource).
     */
    NONEMPTYLIST,

    /** Not a collection: an Int, a Str, an Option, a record, a function. */
    OTHER,
    ;

    /**
     * The collections whose elements a fused chain walks one at a time.
     *
     * Excludes MAP and SORTED_MAP, whose callbacks take an ENTRY rather than an
     * element, and BYTES, which fuses only into `BuiltinSumBytes`. This is the
     * question `NativeHofNames.isAnyElementCollection` answered by building six
     * native names and comparing the spelling of each.
     */
    val isElementCollection: Boolean
        get() = this == SEQ || this == ITER || this == LIST ||
            this == SET || this == SORTED_SET || this == DEQUE ||
            this == NONEMPTYLIST   // only its `any` / `all` carry this kind (NativeHofNames)
}

/**
 * WHICH CHAIN OPERATION A NATIVE IS — the companion to [CollectionKind].
 *
 * Together they say what a `__native_…` label MEANT, so the label itself is
 * needed only at emit, to bind the Java method.
 *
 * `ChainCanonicalizer` used to ask this 32 times per node by spelling:
 * `isAnyElementCollection(name, OP_MAP)` builds `__native_seq_map`,
 * `__native_iter_map`, `__native_list_map`, `__native_set_map`,
 * `__native_sorted_set_map` and `__native_deque_map` and compares all six, so
 * one visit could construct and compare nearly two hundred strings to learn
 * what a single resolution already knew.
 *
 * Generated from the OP_ constants in `NativeHofNames`, which stay the one
 * place the spellings live.
 */
@Serializable
enum class NativeOp {
    FOLD, FOLD_LEFT, MAP, FILTER, FOR_EACH, SUM, SUM_VALUES, COUNT,
    ANY, ALL, FIND, REDUCE, TAKE, DROP, RANGE, FROM_SEQ,
    TO_SEQ, TO_LIST, TAKE_WHILE, DROP_WHILE, NONE_MATCH, FIRST, LAST, MIN,
    MAX, MIN_BY, MAX_BY, PARTITION, SCAN, SUM_FLOAT, PRODUCT, PRODUCT_FLOAT,
    FIND_INDEX, UNFOLD, FROM_LIST, ONCE, EMPTY, ENUMERATE, CHAIN, ZIP,
    FLAT_MAP, COUNT_ALL, SIZE,
}

@Serializable(with = SourceInfoSerializer::class)
data class SourceInfo(
    val fileIndex: Int,
    val startLine: Int,
    val startCol: Int,
    val endLine: Int,
    val endCol: Int
)

/**
 * [SourceInfo] as its five fields — or, inside [com.mezze.language.ast.Positions],
 * as nothing, the fields going beside the function: where a node sits in its
 * file is no part of what the function is.
 */
object SourceInfoSerializer : KSerializer<SourceInfo> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("com.mezze.language.truffleir.SourceInfo") {
        element<Int>("fileIndex")
        element<Int>("startLine")
        element<Int>("startCol")
        element<Int>("endLine")
        element<Int>("endCol")
    }

    override fun serialize(encoder: Encoder, value: SourceInfo) {
        val aside = com.mezze.language.ast.Positions.writing.get()
        if (aside != null) {
            aside.int(value.fileIndex)
            aside.int(value.startLine); aside.int(value.startCol)
            aside.int(value.endLine); aside.int(value.endCol)
            encoder.encodeStructure(descriptor) {}
            return
        }
        encoder.encodeStructure(descriptor) {
            encodeIntElement(descriptor, 0, value.fileIndex)
            encodeIntElement(descriptor, 1, value.startLine)
            encodeIntElement(descriptor, 2, value.startCol)
            encodeIntElement(descriptor, 3, value.endLine)
            encodeIntElement(descriptor, 4, value.endCol)
        }
    }

    override fun deserialize(decoder: Decoder): SourceInfo {
        val aside = com.mezze.language.ast.Positions.reading.get()
        if (aside != null) {
            decoder.decodeStructure(descriptor) {
                val i = decodeElementIndex(descriptor)
                check(i == CompositeDecoder.DECODE_DONE) { "a source position written aside carries element $i inline" }
            }
            return SourceInfo(aside.int(), aside.int(), aside.int(), aside.int(), aside.int())
        }
        var fileIndex = 0
        var startLine = 0; var startCol = 0; var endLine = 0; var endCol = 0
        decoder.decodeStructure(descriptor) {
            while (true) {
                when (val i = decodeElementIndex(descriptor)) {
                    0 -> fileIndex = decodeIntElement(descriptor, 0)
                    1 -> startLine = decodeIntElement(descriptor, 1)
                    2 -> startCol = decodeIntElement(descriptor, 2)
                    3 -> endLine = decodeIntElement(descriptor, 3)
                    4 -> endCol = decodeIntElement(descriptor, 4)
                    CompositeDecoder.DECODE_DONE -> break
                    else -> error("unexpected SourceInfo element $i")
                }
            }
        }
        return SourceInfo(fileIndex, startLine, startCol, endLine, endCol)
    }
}

/** A function's source file — beside the function inside [com.mezze.language.ast.Positions], like its positions. */
object SourceFileSerializer : KSerializer<String> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("com.mezze.language.truffleir.SourceFile", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: String) {
        val aside = com.mezze.language.ast.Positions.writing.get()
        if (aside != null) { aside.file(value); encoder.encodeString("") }
        else encoder.encodeString(value)
    }

    override fun deserialize(decoder: Decoder): String {
        val written = decoder.decodeString()
        val aside = com.mezze.language.ast.Positions.reading.get() ?: return written
        return aside.file()
    }
}

@Serializable
data class FileTable(
    val files: List<String>
)


/**
 * A body's SHAPE — what it computes — with the parts that only say where it came
 * from removed.
 *
 * `NodeIR` equality includes `SourceInfo`, so two emissions of the same code at
 * different lines compare unequal while being the same function. Anything asking
 * "are these the same body?" means this, not raw equality: `NewtypeErasureIRTest`
 * had already written it privately, and the dedupe-collision check was comparing
 * raw bodies and counting line numbers as semantic differences.
 *
 * Rendered rather than structural: `NodeIR` is a wide sealed hierarchy and a
 * hand-written walk would silently stop covering it as nodes are added, which is
 * the failure mode this is meant to catch.
 */
fun NodeIR.shapeKey(): String = toString()
    .replace(Regex("SourceInfo\\([^)]*\\)"), "SRC")
    .replace(Regex("contentHash=[0-9a-f]+\\.\\.\\.,\\s*"), "")

/**
 * A whole function's shape: its body PLUS the interface that body is compiled
 * against. Two functions with identical bodies but different capture or parameter
 * lists are different functions — a dedupe keyed on the body alone would keep one
 * and silently discard the other.
 *
 * `name` and `qualifiedName` are excluded on purpose: they are labels, and the
 * same function reached by two names is still one function.
 */
fun FunctionIR.shapeKey(): String =
    "$paramNames|$paramSlots|$captureNames|$captureSlots|$localSlots|${body.shapeKey()}"

@Serializable
data class FunctionIR(
    val hash: Hash,
    @Serializable(with = com.mezze.language.ast.DeclNameSerializer::class)
    val name: String,
    @Serializable(with = com.mezze.language.ast.DeclNameSerializer::class)
    val qualifiedName: String,
    val paramSlots: List<SlotKind>,
    val paramNames: List<String>,
    val localSlots: List<SlotKind>,
    val localNames: List<String>,
    val captureSlots: List<SlotKind>,
    val captureNames: List<String>,
    val body: NodeIR,
    @Serializable(with = SourceFileSerializer::class)
    val sourceFile: String,
    val sourceSection: SourceInfo,
    /** Optional return type descriptor, populated when type info is available from Resolver */
    /** C4: the body may suspend — a perform op, a call whose callee may, a native
     *  with an effectful callback, or a nested lambda that may. A function value
     *  handed to a native as a callback is routed to the native's resumable path
     *  by this flag; a pure callback costs nothing. */
    val maySuspend: Boolean = false,
    val returnType: String? = null,
    /** How this function's RESULT can be ordered — see [OrdKind]. Decided by the
     *  compiler, where the solved type is in hand, so a consumer never has to
     *  reconstruct it. Null when undecidable; treat as [OrdKind.INSTANCE]. */
    val returnOrd: OrdKind? = null,
    /** A function declared by a top-level `let` — as against an extracted lambda, an
     *  impl member (which the runtime dispatches to by hash, with a record) or a
     *  specialisation. Set at the one place such a declaration is lowered; it is what
     *  lets `ParamScalarizer` consider it when the program's roots are known. */
    val topLevelLet: Boolean = false,
)


@Serializable
sealed interface NodeIR {
    val src: SourceInfo
}

// Literals
@Serializable data class LongLitIR(val value: Long, override val src: SourceInfo) : NodeIR
@Serializable data class DoubleLitIR(val value: Double, override val src: SourceInfo) : NodeIR
@Serializable data class BoolLitIR(val value: Boolean, override val src: SourceInfo) : NodeIR
@Serializable data class StringLitIR(val value: String, override val src: SourceInfo) : NodeIR
@Serializable data class InterpolatedStringIR(val parts: List<StringPartIR>, override val src: SourceInfo) : NodeIR
@Serializable data class UnitLitIR(override val src: SourceInfo) : NodeIR
@Serializable data class CharLitIR(val value: Char, override val src: SourceInfo) : NodeIR
@Serializable data class FracLitIR(val numerator: Long, val denominator: Long, override val src: SourceInfo) : NodeIR

@Serializable
sealed interface StringPartIR {
    @Serializable data class Lit(val value: String) : StringPartIR
    @Serializable data class Expr(val node: NodeIR) : StringPartIR
}

// Variables
@Serializable data class ReadLocalIR(val slot: Int, val kind: SlotKind, override val src: SourceInfo, val typeTag: String? = null) : NodeIR
@Serializable data class WriteLocalIR(val slot: Int, val kind: SlotKind, val value: NodeIR, override val src: SourceInfo) : NodeIR
@Serializable data class ReadCaptureIR(val index: Int, val kind: SlotKind, override val src: SourceInfo) : NodeIR
@Serializable data class ReadArgIR(val index: Int, val kind: SlotKind, override val src: SourceInfo, val typeTag: String? = null) : NodeIR
/** Read a top-level definition from the global registry by content hash. Auto-evaluates thunks. */
@Serializable data class ReadGlobalByHashIR(val hash: Hash, override val src: SourceInfo) : NodeIR
/** Read a function from the global registry by content hash WITHOUT auto-evaluating thunks.
 *  Used for dictionary passing where we need the raw MezzeFunction, not its return value. */
@Serializable data class ReadGlobalFnByHashIR(val hash: Hash, override val src: SourceInfo) : NodeIR
/**
 * Reference to a name contributed by the effect-handler runtime inside an
 * op handler body. The set of names is fixed: `scope`, `resume`, `abort`.
 *
 *  - `scope`  — the value `initialize_scope` returned for the surrounding
 *    perform. One value per perform; lives on the MezzeContext.
 *  - `resume` — handle to drive body forward for *this* op invocation.
 *  - `abort`  — handle to terminate the perform with a value.
 *
 *  `resume` and `abort` are per-op-invocation: nested op calls each get
 *  fresh handles. They live on the current fiber's effect-handle stack.
 */
@Serializable data class EffectBindingIR(val name: String, override val src: SourceInfo) : NodeIR

// Calls
/** Direct call to a known function hash.
 *  Two ABIs:
 *    - record (isScalarABI = false): args has exactly 1 element — the MezzeRecord. Receiver
 *      unpacks fields by name and supports partial application detection at runtime.
 *    - scalar (isScalarABI = true): args[i] is the value for the callee's paramNames[i],
 *      in callee-param order. No record allocation. Only emitted when the typechecker
 *      can prove the call is fully-applied (no partial, no spread). */
@Serializable data class CallDirectIR(
    val targetHash: Hash,
    val args: List<NodeIR>,
    val isTailCall: Boolean,
    override val src: SourceInfo,
    val typeTag: String? = null,
    val isScalarABI: Boolean = false,
    /**
     * Non-null iff this call is a `comptime` block: the static shape its result
     * must be rebuilt against, computed from the solved, PRE-ERASURE type.
     *
     * Carried on the node rather than in a side table because the reduction pass
     * runs in the RUNTIME, which for `mez dev` / `exec` is a different process
     * and receives nothing but serialized IR. A side table keyed by source span
     * works in-process and silently does nothing across that boundary — which is
     * every path a user actually builds with.
     *
     * It also makes the site self-identifying: a call carrying a shape IS a
     * comptime call, so the pass needs no hash to recognise one.
     */
    val comptimeShape: PrintType? = null,
    /**
     * C1 of continuations-and-swappable-async: the callee's solved effect row
     * names an effect or has an open tail, so this call MAY suspend and the
     * lowering must propagate a suspension through it. A `<*>`-only callee
     * handles its own effects and cannot suspend outward. Set by the compiler
     * from the type; carried ON the node (the lowering runs in another process
     * for `mez dev`/`exec` and receives nothing but serialized IR). Defaulted, so
     * every existing serialized node reads back unchanged.
     */
    val maySuspend: Boolean = false,
) : NodeIR
/** Direct call to a known function hash with INCOMPLETE args (partial application).
 *  Returns a curried closure capturing partialFields; subsequent calls fill in
 *  remaining params. Field names matter — runtime matches them against callee paramNames. */
@Serializable data class PartialApplyDirectIR(val targetHash: Hash, val partialFields: List<FieldIR>, val isTailCall: Boolean, override val src: SourceInfo, val typeTag: String? = null) : NodeIR
@Serializable data class CallLocalIR(val slot: Int, val arg: NodeIR, val isTailCall: Boolean, override val src: SourceInfo, val maySuspend: Boolean = false) : NodeIR
/**
 * Call into a built-in native operation.
 *
 * Two coexisting shapes during DSL migration:
 *
 *  - **Legacy record ABI** (default): `arg` is a single `MakeRecordIR` (or
 *    similar) and `args`/`argKinds` are empty. The interpreter routes to
 *    `NativeDispatch` (HashMap-keyed handler) or the DS-Wire peephole.
 *    Field names matter and are decoded at runtime by `getDouble(r, "l")`-
 *    style accessors.
 *
 *  - **Scalar ABI** (new, via `NativeRegistry`): `args` is non-empty,
 *    one entry per declared `Param`, in the registry's canonical order.
 *    `argKinds[i]` is the static kind for `args[i]`. `arg` is a dummy
 *    `UnitLitIR` slot that is never executed — kept only because the
 *    NodeIR shape is currently embedded in many places that assume one
 *    arg-tree. After full migration we'll remove `arg`.
 *
 * Use `isScalarABI`/`argKinds.isNotEmpty()` to discriminate.
 */
@Serializable data class CallNativeIR(
    val name: String,
    val arg: NodeIR,
    override val src: SourceInfo,
    val args: List<NodeIR> = emptyList(),
    val argKinds: List<SlotKind> = emptyList(),
    /** True when the native handler is side-effect-free. Carried on the IR
     *  so the compiler can inline across serialization boundaries (the
     *  interpreter module is not on the CLI classpath, so NativeSignatures
     *  is empty during `mez build` — this flag preserves the info). */
    /** C4: an argument is a function value, so a callback may suspend INSIDE the
     *  native; the site gets the propagation wrapper (one type test per call). */
    val maySuspend: Boolean = false,
    val isPure: Boolean = false,
    /** When set, `maybeCollapseInlineOp` can convert this node into an
     *  `InlineBinaryOpIR` without querying NativeSignatures. */
    val inlineOp: InlineOp? = null,
    /**
     * WHICH COLLECTION THIS CALL RETURNS, decided by the typechecker from the
     * call's solved type and carried here — see [CollectionKind] for what
     * reading the native's NAME instead cost. Null when the type was not
     * solved; a caller must then treat it as [CollectionKind.OTHER] rather than
     * guess from the spelling.
     */
    val producesKind: CollectionKind? = null,
    /**
     * WHICH COLLECTION'S MODULE this native belongs to — the collection its
     * source argument is — resolved once from the label where the label was
     * resolved. Null for a native that belongs to no collection.
     */
    val ownerKind: CollectionKind? = null,
    /**
     * WHICH CHAIN OPERATION this native is, or null when it is not one of
     * them. See [NativeOp]: nothing downstream should ask [name] what this
     * node does.
     */
    val opKind: NativeOp? = null,
    /**
     * What the call's answer must look like: its checked result type as a
     * [PrintType], built where the call is lowered. Read only by the runtime's
     * contract mode (`-Dmezze.nativeContract`), which holds the host's answer to
     * it — the type checker proves Mezze uses a native as declared, this is what
     * proves the handler answers so. Null where the type was not solved.
     */
    val contract: PrintType? = null,
    /**
     * A scalar-ABI call of a ZERO-parameter native (`datetime::utc {}`). Scalar-ness is
     * otherwise read off [argKinds], which is empty for such a native, so without this flag
     * every zero-parameter native ran on the record ABI — a MezzeRecord per call behind
     * CallNativeRecord — whatever its declaration said (B-24: `__native_zone_utc` per element
     * in 16 datetime kernels, found by the record-ABI census 2026-12-20).
     */
    val scalarNoArgs: Boolean = false,
) : NodeIR {
    val isScalarABI: Boolean get() = argKinds.isNotEmpty() || scalarNoArgs
}
/** Indirect call — evaluate function expression, then invoke */
@Serializable data class CallIndirectIR(val function: NodeIR, val arg: NodeIR, val isTailCall: Boolean, override val src: SourceInfo, val maySuspend: Boolean = false) : NodeIR
/**
 * Type-driven Inspect (`x.to_dbg {}` / `x.to_str {}`), #394. The auto-derived
 * Inspect ability has no impl body, so the typechecker lowers a call directly
 * to this node, baking the receiver's static shape ([printType]) as a
 * compile-time constant. The interpreter's printer walks (value, printType) in
 * lockstep — the only way to render Nat vs Int, Frac, Newtype (erased), and
 * single-char Str-as-Char, which are indistinguishable from the runtime value
 * alone. [dbgStyle] true = to_dbg (quotes strings/chars), false = to_str.
 */
@Serializable data class InspectIR(val value: NodeIR, val dbgStyle: Boolean, val printType: PrintType, override val src: SourceInfo) : NodeIR
/** Indirect call with positional scalar args — eliminates per-call MezzeRecord
 *  allocation for HOF callback invocations (e.g. `f {x = n}` inside `map`).
 *
 *  Emitted by the typechecker only when:
 *    - arg expr is a MakeRecordIR with exactly 1 field (no spread, no missing)
 *    - typecheck guaranteed the single field name matches the callee's single
 *      param name (so positional binding at index 0 is correct)
 *
 *  argFieldNames mirrors args 1:1 — needed for the receiver's fallback path
 *  (build a single-field MezzeRecord) when the cached callee turns out to want
 *  a record (e.g. partial application). The fast path doesn't read names. */
@Serializable data class CallIndirectScalarIR(val function: NodeIR, val args: List<NodeIR>, val argFieldNames: List<String>, val isTailCall: Boolean, override val src: SourceInfo, val maySuspend: Boolean = false) : NodeIR

/** Dictionary-or-dynamic ability method dispatch.
 *  Reads a dict param from the frame: if it holds a MezzeFunction, call it directly.
 *  No runtime dispatch — the typechecker resolved everything statically. */
@Serializable data class DictMethodCallIR(
    val dictSlot: Int,   // Frame slot holding the resolved impl function
    val arg: NodeIR,     // Argument record (with receiver injected as "it")
    override val src: SourceInfo,
    val maySuspend: Boolean = false,   // C1 — see CallDirectIR.maySuspend
) : NodeIR

/** Inline binary operator — compiles to DirectAddNode/DirectSubtractNode etc. */
@Serializable data class InlineBinaryOpIR(val op: InlineOp, val left: NodeIR, val right: NodeIR, override val src: SourceInfo) : NodeIR

@Serializable
enum class InlineOp {
    ADD, SUB, MUL, DIV, MOD,
    EQ, NEQ, LT, LE, GT, GE,
    AND, OR,
    NEG, NOT  // Unary ops — rightIR is unused
}

/** Specialized call to a built-in operation (Map.get, Set.contains, Seq.map, etc.).
 *  Bypasses native dispatch + @TruffleBoundary cliff — the typechecker recognizes
 *  the call shape and emits this directly, which TruffleCompiler maps to a
 *  pre-built specialized Truffle node (MapGetNode, SetContainsNode, etc.). */
@Serializable data class SpecializedCallIR(
    val op: SpecializedOp,
    val args: List<NodeIR>,
    override val src: SourceInfo
) : NodeIR

@Serializable
enum class SpecializedOp {
    // Map (Phase 1 — proof of concept)
    MAP_GET, MAP_CONTAINS_KEY,

    // Set
    SET_CONTAINS,

    // Record field access
    RECORD_FIELD_GET, RECORD_FIELD_GET_LONG,

    // Seq access
    SEQ_GET, SEQ_GET_DOUBLE, SEQ_LENGTH, SEQ_APPEND_LONG, SEQ_APPEND_DOUBLE,
    SEQ_TAKE, SEQ_DROP, SEQ_COPY, SEQ_FILL,

    // Seq HOFs
    SEQ_MAP, SEQ_MAP_LONG, SEQ_MAP_DOUBLE,
    SEQ_FILTER, SEQ_FILTER_LONG, SEQ_FILTER_DOUBLE,
    SEQ_FOLD, SEQ_FOLD_LONG, SEQ_FOLD_DOUBLE,
    SEQ_REDUCE_LONG, SEQ_REDUCE_DOUBLE,
    SEQ_SCAN_LONG, SEQ_SCAN_DOUBLE,

    // Seq numeric
    SEQ_SUM, SEQ_SUM_LONG_SIMD, SEQ_SUM_DOUBLE, SEQ_SUM_DOUBLE_SIMD,
    SEQ_PRODUCT_LONG, SEQ_PRODUCT_DOUBLE,
    SEQ_MIN_LONG, SEQ_MIN_DOUBLE, SEQ_MAX_LONG, SEQ_MAX_DOUBLE,
    SEQ_DOT_PRODUCT, SEQ_COUNT, SEQ_COUNT_LONG,

    // Seq predicates/search
    SEQ_ANY_LONG, SEQ_ANY_DOUBLE, SEQ_ALL_LONG, SEQ_ALL_DOUBLE,
    SEQ_FIND_LONG, SEQ_FIND_DOUBLE,
    SEQ_CONTAINS_LONG, SEQ_CONTAINS_DOUBLE,
    SEQ_INDEX_OF, SEQ_INDEX_OF_DOUBLE,

    // Seq partition/group/zip/sort
    SEQ_PARTITION_LONG, SEQ_PARTITION_DOUBLE,
    SEQ_GROUP_BY,
    SEQ_ZIP, SEQ_ZIP_WITH_LONG, SEQ_ZIP_WITH_DOUBLE,
    SEQ_SORT, SEQ_REVERSE_LONG, SEQ_REVERSE_DOUBLE,
    SEQ_FLAT_MAP_LONG, SEQ_FLAT_MAP_DOUBLE,
    SEQ_RANGE_LONG, SEQ_CONCAT,

    // List
    LIST_CONS, LIST_CONS_DOUBLE, LIST_HEAD, LIST_HEAD_DOUBLE,

    // String
    STRING_CONCAT_BATCH, STRING_JOIN, STRING_SPLIT, STRING_PRIMITIVE,

    // Extra primitive ops not in InlineOp
    INT_BITWISE, INT_COMPARE_CHAIN,
    FLOAT_MATH, FLOAT_SQRT, FLOAT_FMA, FLOAT_ABS,
    BOOL_XOR,

    // Conversion + IO
    CONVERSION, FILE_READ
}

// Records
@Serializable data class MakeRecordIR(val fields: List<FieldIR>, override val src: SourceInfo, val typeTag: String? = null) : NodeIR
@Serializable data class FieldIR(val name: String, val value: NodeIR)
@Serializable data class ReadFieldIR(val record: NodeIR, val fieldName: String, val fieldIndex: Int, override val src: SourceInfo) : NodeIR
@Serializable data class RecordUpdateIR(val record: NodeIR, val updates: List<FieldIR>, override val src: SourceInfo) : NodeIR

// Variants
@Serializable data class MakeVariantIR(val tag: Int, val tagName: String, val payload: NodeIR?, override val src: SourceInfo, val typeTag: String? = null) : NodeIR
@Serializable data class MatchIR(val scrutinee: NodeIR, val cases: List<CaseIR>, override val src: SourceInfo) : NodeIR
@Serializable data class CaseIR(
    val pattern: PatternIR,
    val bindings: List<BindingIR>,
    val guard: NodeIR?,
    val body: NodeIR,
    val src: SourceInfo,
    val ifLetBindings: List<IfLetBindingIR> = emptyList()
)
@Serializable data class BindingIR(val slot: Int, val kind: SlotKind)

/** IR for if-let guard bindings in match cases */
@Serializable data class IfLetBindingIR(
    val expr: NodeIR,
    val pattern: PatternIR,
    val fieldNames: List<String>,
    val fieldSlots: List<Int>,
    val src: SourceInfo
)

@Serializable
sealed interface PatternIR {
    @Serializable data class Variant(val tag: Int, val tagName: String, val fieldNames: List<String>, val fieldSlots: List<Int>) : PatternIR
    @Serializable data class Literal(val value: NodeIR) : PatternIR
    @Serializable data class Wildcard(val slot: Int = -1) : PatternIR
    @Serializable data class Record(val fieldNames: List<String>, val fieldSlots: List<Int>, val isOpen: Boolean) : PatternIR
    /**
     * Seq pattern: matches arrays by length and binds elements to slots.
     * `hasRest` is the open-vs-fixed flag: true for `[x, ...rest]` and `[x, ...]`
     * (matches length >= elementSlots.size), false for `[x, y]` (== size).
     * `restSlot >= 0` names a slot to bind the dropped tail into; restSlot == -1
     * with hasRest == true is an unnamed `...` (open, but the tail is not bound).
     */
    @Serializable data class Seq(
        val elementSlots: List<Int>,
        val restSlot: Int = -1,
        val hasRest: Boolean = restSlot >= 0,
        /** The last [suffixCount] slots are read from the END (`[first, ..., last]`). */
        val suffixCount: Int = 0,
    ) : PatternIR
    /** String interpolation pattern: partTypes 0=literal, 1=capture; literals has string for literal parts; captureSlots has frame slots for captures */
    @Serializable data class StringInterp(val partTypes: List<Int>, val literals: List<String?>, val captureSlots: List<Int>) : PatternIR
}

// Sequences
@Serializable data class MakeSeqIR(val elements: List<SeqElementIR>, override val src: SourceInfo) : NodeIR
@Serializable sealed interface SeqElementIR {
    @Serializable data class Regular(val node: NodeIR) : SeqElementIR
    @Serializable data class Spread(val node: NodeIR) : SeqElementIR
}
@Serializable data class SeqGetIR(val seq: NodeIR, val index: NodeIR, override val src: SourceInfo) : NodeIR

// Control flow
@Serializable data class IfIR(val cond: NodeIR, val thenBr: NodeIR, val elseBr: NodeIR, override val src: SourceInfo) : NodeIR
@Serializable data class BlockIR(val stmts: List<StmtIR>, val result: NodeIR, override val src: SourceInfo) : NodeIR
@Serializable sealed interface StmtIR {
    @Serializable data class Let(val slot: Int, val kind: SlotKind, val name: String, val contentHash: Hash, val value: NodeIR, val src: SourceInfo) : StmtIR
    @Serializable data class Expr(val node: NodeIR, val src: SourceInfo) : StmtIR
}

// Closures
@Serializable data class MakeLambdaIR(val functionHash: Hash, val captures: List<CaptureIR>, override val src: SourceInfo, val typeTag: String? = null) : NodeIR
@Serializable data class CaptureIR(val slot: Int, val kind: SlotKind)

// #446 Iter fusion — canonical form
/**
 * Canonical iter-chain node produced by [ChainCanonicalizer].
 *
 * Rewrites every fusable iter chain (module-level or ability-method
 * spelling; scalar-ABI or record-ABI; with or without let aliasing,
 * wrapper inlining, from_seq layer, iter::sum sink) to this single IR
 * node so the BDSL fusion peel can match ONE shape instead of ~16
 * permutations.
 *
 * Semantics: evaluate `source`, then iterate; per element apply each
 * [StageIR] in order; `sink` consumes elements and produces a value.
 *
 * See docs/iter-canonicalizer-design.md. Feature-gated behind the
 * canonicalizer emit path — if the pass never produces an FusedChainIR,
 * downstream consumers only need the exhaustive-`when` case at their
 * traversal sites (no runtime paths reached).
 */
@Serializable data class FusedChainIR(
    val source: SourceIR,
    val stages: List<StageIR>,
    val sink: SinkIR,
    override val src: SourceInfo,
    /** Original IR node before canonicalization. When the BDSL emitter
     *  can't classify the fused chain (e.g. non-trivial fold body or
     *  complex predicate), it falls back to emitting this node instead
     *  of crashing. Null only for legacy serialized data. */
    val fallback: NodeIR? = null,
) : NodeIR

/** Where the iterator's elements come from. */
@Serializable
sealed interface SourceIR {
    /** `__native_seq_range { start, end }` — counted loop over start..end. */
    @Serializable data class RangeSeq(val start: NodeIR, val end: NodeIR) : SourceIR
    /** `__native_seq_range_step { start, end, step }` — strided counted loop. */
    @Serializable data class RangeStepSeq(val start: NodeIR, val end: NodeIR, val step: NodeIR) : SourceIR
    /** Any expression evaluating to a materialized Seq at runtime. Uses
     *  SeqSize/SeqGet indexed loop in the emit. */
    @Serializable data class RawSeq(val xs: NodeIR) : SourceIR
    /** Any expression evaluating to a materialized List at runtime. The
     *  emit path converts to Object[] via list.toArray() then iterates
     *  by index — same indexed loop as RawSeq but with a toArray() step. */
    @Serializable data class RawList(val xs: NodeIR) : SourceIR
    /**
     * Any expression evaluating to a `Bytes` at runtime.
     *
     * Reaches exactly ONE destination: the `BuiltinSumBytes` primitive sum. It
     * is deliberately NOT routed into the generic fused loop — measured, that
     * was SLOWER than `BytesNatives.fold`, because a bare fold has nothing to
     * eliminate and the generic loop pays a boxed accumulator and a
     * bounds-checked read for the privilege. Bytes earns fusion only where
     * fusion can delete the guest callback entirely.
     */
    @Serializable data class RawBytes(val xs: NodeIR) : SourceIR
    /**
     * Any expression evaluating to a collection with no in-place walk of its own here (deque, set,
     * sorted set — anything Iterable at runtime). The fused loop pulls its elements through a CHUNKED
     * CURSOR (CursorOpen / CursorHasNext / CursorNext): a boundary refill of a small buffer, so the
     * sink's callbacks stay inlined in the compiled loop and an early exit wastes at most one chunk.
     * That is why it may serve a short-circuiting sink, which the `to_seq` promotion (a whole copy up
     * front) may not. 2026-12-23.
     */
    @Serializable data class RawCursor(val xs: NodeIR, val pairs: Boolean = false) : SourceIR
    /** Fall-through — canonicalizer refuses to fuse (unknown expression,
     *  descriptor we couldn't peel through). Peel MUST reject on Opaque
     *  and let ability-dispatch handle it. */
    @Serializable data class Opaque(val expr: NodeIR) : SourceIR
}

/** One stage in the pipeline. Applied per-element in list order. */
@Serializable
sealed interface StageIR {
    @Serializable data class Map(val f: MakeLambdaIR) : StageIR
    @Serializable data class Filter(val p: MakeLambdaIR) : StageIR
    @Serializable data class Take(val n: NodeIR) : StageIR
    @Serializable data class Drop(val n: NodeIR) : StageIR
    /** Keep elements while predicate holds, then stop. */
    @Serializable data class TakeWhile(val p: MakeLambdaIR) : StageIR
    /** Skip elements while predicate holds, then keep the rest. */
    @Serializable data class DropWhile(val p: MakeLambdaIR) : StageIR
    /**
     * Attach each element's position, as `iter::enumerate` does.
     *
     * Carries nothing: the index is the loop's own counter, and the `{i, val}`
     * RECORD the stage nominally produces is never built. Downstream lambdas
     * read it as `x.val` and `x.i`, which the emitter resolves to the element
     * and the counter — records are syntax, and this is where one disappears.
     *
     * Before this existed a chain containing `.enumerate{}` could not be peeled
     * at all: the source classified Opaque, nothing fused, and a record was
     * allocated per element. Measured at 124247 ps/elem against 93 for the
     * shapes that fuse.
     */
    @Serializable data object Enumerate : StageIR

    /**
     * Advance a SECOND source in lockstep, as `iter::zip` does, stopping at the
     * shorter.
     *
     * Carries the second source and nothing else: the `{fst, snd}` RECORD the
     * stage nominally produces is never built, the same way [Enumerate]'s
     * `{i, val}` is not. Downstream lambdas read it as `x.fst` and `x.snd`,
     * which the emitter resolves to the loop's element local and a second
     * element local loaded beside it.
     *
     * WHY A STAGE AND NOT A SOURCE. Every [SourceIR] carries ONE source and the
     * loop driver is built around that. `chain` also has two and is handled by
     * a REWRITE — `fold(chain(a,b))` is `fold(b, fold(a))`, two ordinary
     * single-source folds in sequence. That does not work here, because zip
     * advances both sources in LOCKSTEP and there is no sequencing one after
     * the other.
     *
     * The second source is a bare [SourceIR] with no stages of its own:
     * `zip(a, map(f, b))` would need b's pipeline threaded through the same
     * loop, which the peel declines so the chain falls back.
     */
    @Serializable data class Zip(val second: SourceIR) : StageIR

    /**
     * Replace each element with the elements of a SECOND source derived from
     * it, as `iter::flat_map` does.
     *
     * THE ONLY STAGE THAT IS NOT ONE-IN-ONE-OUT. Every other stage either keeps
     * an element, drops it, or replaces it; this one produces MANY, so the
     * stages after it and the sink run inside an INNER LOOP. That is why it was
     * never built beside the others, and it is why [inner] is a whole
     * [SourceIR] rather than an expression: the emitter drives it with the same
     * counted loop it would drive a top-level source with.
     *
     * [inner]'s expressions READ THE LAMBDA'S PARAMETER, which is the outer
     * element — `{ x } -> iter::range { start = x, end = x + 10 }` classifies as
     * `RangeSeq(ReadLocal(x), x + 10)`. The emitter binds that parameter's slot
     * to the loop's element local before evaluating the bounds, the same way
     * [Map]'s tree tier binds its own.
     *
     * MEASURED BEFORE BUILDING: 14 703 ps/elem unfused against 1 258 for the
     * same computation written as a fold whose folder is a fold — the shape a
     * fused flat_map emits, so that is the ceiling RUNNING and not an estimate.
     * 11.7x. Both arms return 5 000 040 000 000, which is what says the ceiling
     * arm does the subject's work rather than less of it. The flat floor is 57,
     * and it is UNREACHABLE here: a nested shape costs 22x a flat loop because
     * a million outer elements each set up an inner one. The table's headline
     * "213.9x vs floor" overstated the prize by that factor.
     */
    @Serializable data class FlatMap(val f: MakeLambdaIR, val inner: SourceIR) : StageIR
}

/** How elements are combined. */
@Serializable
sealed interface SinkIR {
    /** Left fold with `init` and `f: {acc, x} -> acc'`. */
    @Serializable data class Fold(val init: NodeIR, val f: MakeLambdaIR) : SinkIR
    /** `for_each` — side-effecting; result is unit. */
    @Serializable data class ForEach(val f: MakeLambdaIR) : SinkIR
    /**
     * Sum sink — equivalent to `Fold(LongLit(0), {acc,x} -> acc + x)` but
     * with no folder lambda. Emitted by the canonicalizer when it
     * recognizes `__native_seq_sum { xs = <source> }`. The BDSL emit
     * treats this identically to Fold with an ADD folder over init=0.
     */
    @Serializable data object Sum : SinkIR
    /** Sum over Float elements — init=0.0, op=ADD. Generic fused loop (not FLP). */
    @Serializable data object SumFloat : SinkIR
    /** Product over Int elements — init=1, op=MUL. */
    @Serializable data object Product : SinkIR
    /** Product over Float elements — init=1.0, op=MUL. */
    @Serializable data object ProductFloat : SinkIR
    /** Count — increments a counter per element. Result is Int. */
    @Serializable data object Count : SinkIR
    /** Reduce — fold without init; first element is the initial accumulator. */
    @Serializable data class Reduce(val f: MakeLambdaIR) : SinkIR
    /** Any — short-circuit: return true on first predicate match. */
    @Serializable data class Any(val p: MakeLambdaIR) : SinkIR
    /** All — short-circuit: return false on first predicate failure. */
    @Serializable data class All(val p: MakeLambdaIR) : SinkIR
    /** Find — short-circuit: return Some(x) on first predicate match, None otherwise. */
    @Serializable data class Find(val p: MakeLambdaIR) : SinkIR
    /** FindIndex — short-circuit: return Some(index) on first predicate match, None otherwise. */
    @Serializable data class FindIndex(val p: MakeLambdaIR) : SinkIR
    /** ToSeq — materialize into a Seq (builder pattern). */
    @Serializable data object ToSeq : SinkIR
    /** ToList — materialize into a List (builder pattern). */
    @Serializable data object ToList : SinkIR
    /** None — true when NO element matches. Semantically !any(p). */
    @Serializable data class None(val p: MakeLambdaIR) : SinkIR
    /** First element wrapped in Option. No predicate. */
    @Serializable data object First : SinkIR
    /** Last element wrapped in Option. No predicate. */
    @Serializable data object Last : SinkIR
    /** Min element (by natural Ord) wrapped in Option. */
    @Serializable data object Min : SinkIR
    /** Max element (by natural Ord) wrapped in Option. */
    @Serializable data object Max : SinkIR
    /** Min element by key function, wrapped in Option. */
    @Serializable data class MinBy(val f: MakeLambdaIR) : SinkIR
    /** Max element by key function, wrapped in Option. */
    @Serializable data class MaxBy(val f: MakeLambdaIR) : SinkIR
    /** Partition into {pass, fail} by predicate. */
    @Serializable data class Partition(val p: MakeLambdaIR) : SinkIR
    /** Scan — fold yielding each intermediate accumulator. Returns a Seq/List. */
    @Serializable data class Scan(val init: NodeIR, val f: MakeLambdaIR) : SinkIR
}

// Effects
/**
 * `perform Handler in body`. `staticallyFullyDischarges` is set by the
 * typechecker/compiler to `true` when this Handle discharges every effect
 * present in `body`'s row — i.e. the row-after-this-Handle is empty. Used
 * by the Path E lazy runtime (#336) to choose between eager execution
 * (row empty → run body inline) and deferred capture (row non-empty →
 * build MezzeSuspend). Default false preserves legacy semantics for
 * existing serialized IR and cache blobs.
 */
@Serializable data class HandleIR(
    val body: NodeIR,
    val handlers: List<HandlerBindIR>,
    override val src: SourceInfo,
    val staticallyFullyDischarges: Boolean = false,
    /**
     * S-20: the body EVALUATES TO a function whose own effect row carries one of
     * the handled effects, so the handler has to travel with that function
     * instead of only wrapping the body's evaluation.
     *
     * `perform Console in my_func` does not CALL `my_func`, it produces it. A
     * Handle lowers to push / body / pop, so the handler was already popped by
     * the time the returned function was called: `handled {}` printed nothing
     * while the type said `Log` had been discharged. When this is set, the
     * emitted code binds the installed handler INTO the resulting function value
     * — while the chain is still up — so invoking it later re-installs it.
     *
     * Decided from the body's TYPE, not from what the body performs: the two are
     * independent (a body can perform some handled effects AND return a function
     * carrying others). The push/pop happens either way, so this is additive.
     */
    val capturesIntoResult: Boolean = false,
    /** `body` is a call of a `{} -> …` thunk (a `cont`-capable handler is
     *  present): the boundary drives the thunk root's suspensions. */
    val bodyIsThunk: Boolean = false,
) : NodeIR
@Serializable data class HandlerBindIR(val handlerHash: Hash, val effectHash: Hash, val performerName: String, val params: NodeIR?, val isScoped: Boolean = false, val contCapable: Boolean = false, val hasRunHook: Boolean = false)
/** Effect operation call — runtime dispatch via handler stack.
 *  Can't be CallDirect because the performer isn't known at compile time
 *  (different perform blocks can use different performers).
 */
@Serializable data class PerformOpIR(
    val effectHash: Hash,
    val operationName: String,
    val arg: NodeIR,
    override val src: SourceInfo,
    /**
     * Whether this is a `Comptime.comptime` perform.
     *
     * Separate from [comptimeShape] because a site must be recognisable even when
     * no shape could be computed. A thunk whose body always raises — say it calls
     * `compile_error` — has an unconstrained result type and therefore no shape,
     * yet it is exactly the case that MUST still be evaluated at build, since the
     * failure is the point. Keying recognition on the shape made such a site
     * invisible to the reduction pass and to the did-everything-fold check alike.
     */
    val isComptime: Boolean = false,
    /**
     * Non-null iff a static result shape could be computed: what the result must
     * be rebuilt against, from the solved, PRE-ERASURE type.
     *
     * Only the shape needs carrying — `effectHash` already identifies the site,
     * so unlike a plain call there is nothing to stamp for recognition. The shape
     * itself cannot be recomputed downstream: after emit nothing can tell `Nat`
     * from `Int`, or say which newtype a value came from.
     *
     * On the node rather than in a side table because the reduction pass runs in
     * the RUNTIME, which for `mez dev` / `exec` is a different process that
     * receives nothing but serialized IR. A span-keyed table works in-process and
     * silently does nothing across that boundary.
     */
    val comptimeShape: PrintType? = null,
) : NodeIR
