package com.mezze.interpreter.runtime;

import com.mezze.datastructures.deque.MezzeDeque;
import com.mezze.datastructures.list.MezzeList;
import com.mezze.datastructures.map.MezzeMap;
import com.mezze.datastructures.seq.MezzeSeq;
import com.mezze.datastructures.set.MezzeSet;
import com.mezze.datastructures.sorted.MezzeSortedMap;
import com.mezze.datastructures.sorted.MezzeSortedSet;
import com.mezze.interpreter.nodes.builtin.collections.NonEmptyListNatives;
import com.mezze.interpreter.nodes.builtin.io.BytesNatives;
import com.mezze.interpreter.values.MezzeFunction;
import com.mezze.interpreter.values.MezzeRecord;
import com.mezze.interpreter.values.MezzeSuspend;
import com.mezze.interpreter.values.MezzeVariant;
import com.mezze.language.truffleir.PrintType;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The runtime half of a native's contract: what the host hands back is what the
 * native's declared Mezze type says.
 *
 * The type checker proves Mezze code uses a native as its declared type says
 * (T0218: every native has one); nothing proves the Java handler answers that.
 * Under {@code -Dmezze.nativeContract=fail} (or {@code report}) every native call
 * of a function the bytecode compiler compiles becomes
 * {@code __native_contract { value = <the call>, name, shape }}
 * ({@link NativeContractRewrite}): whatever form the compiler gives the call —
 * dispatched, scalar or one of its inlined fast paths — its answer is held to the
 * call's checked result type, which the lowering carried as a {@link PrintType}
 * on the node, and the native is recorded as called. Off (the default), nothing
 * is rewritten and nothing is paid.
 *
 * Under {@code -Dmezze.nativeContract.dir} each JVM writes, as it exits, the
 * natives it called and every contract broken: the build compares the union of
 * the called sets against the checked-in list of natives no test calls.
 */
public final class NativeContract {
    private NativeContract() {}

    private static final String MODE = System.getProperty("mezze.nativeContract", "");
    /** Whether native calls are held to their contract at all. Read once. */
    public static final boolean ENABLED = MODE.equals("fail") || MODE.equals("report");
    private static final boolean FAIL = MODE.equals("fail");

    private static final Set<String> CALLED = ConcurrentHashMap.newKeySet();
    private static final Set<String> VIOLATIONS = ConcurrentHashMap.newKeySet();
    /** Natives a fused chain stands for: the build replaced their calls, so their handlers did not run. */
    private static final Set<String> REPLACED = ConcurrentHashMap.newKeySet();
    private static final List<PrintType> SHAPES = new CopyOnWriteArrayList<>();
    private static final Map<PrintType, Integer> SHAPE_IDS = new ConcurrentHashMap<>();
    /** Natives whose broken contract is known and written down ({@code -Dmezze.nativeContract.known}): recorded, not thrown. */
    private static final Set<String> KNOWN = known();

    private static Set<String> known() {
        String path = System.getProperty("mezze.nativeContract.known");
        if (path == null) return Set.of();
        try {
            Set<String> out = new java.util.HashSet<>();
            for (String line : Files.readAllLines(Path.of(path))) {
                String t = line.strip();
                if (!t.isEmpty() && !t.startsWith("#")) out.add(t.split("\\s+")[0]);
            }
            return out;
        } catch (IOException e) {
            return Set.of();
        }
    }

    static {
        if (ENABLED) {
            String dir = System.getProperty("mezze.nativeContract.dir");
            if (dir != null) Runtime.getRuntime().addShutdownHook(new Thread(() -> write(Path.of(dir))));
        }
    }

    /** A native's answer broke its declared type. */
    public static final class Violation extends RuntimeException {
        public Violation(String message) { super(message); }
    }

    /** The number the rewritten call passes for [shape]; -1 for no shape. */
    public static synchronized long idOf(PrintType shape) {
        if (shape == null) return -1;
        return SHAPE_IDS.computeIfAbsent(shape, s -> { SHAPES.add(s); return SHAPES.size() - 1; });
    }

    /** {@code __native_contract { value, name, shape, site }}: [value] held to shape number [shape], the native [name] recorded as called; [site] is the function it is called in. */
    @TruffleBoundary
    public static Object check(MezzeRecord args) {
        Object value = args.getField("value");
        String name = (String) args.getField("name");
        long id = (Long) args.getField("shape");
        CALLED.add(name);
        // A suspension is not the native's answer: that comes when it resumes.
        if (id < 0 || value instanceof MezzeSuspend) return value;
        PrintType shape = SHAPES.get((int) id);
        String why = mismatch(value, shape, Map.of(), 0);
        if (why != null) {
            String site = (String) args.getField("site");
            VIOLATIONS.add(name + "\t" + site + "\t" + shape + "\t" + why);
            if (FAIL && !KNOWN.contains(name)) throw new Violation("native '" + name + "' in " + site + " answered outside its declared type: " + why + " (declared " + shape + ")");
        }
        return value;
    }

    /**
     * {@code __native_contract_fused { value, name, shape, site, replaced }}: a chain the build fused
     * ({@link NativeContractRewrite}). Its answer is held to the type of the call it replaced
     * (native [name], when that call was one); the natives in [replaced] — comma-separated — are
     * recorded as REPLACED, not called: their work was done, their handlers never ran.
     */
    @TruffleBoundary
    public static Object checkFused(MezzeRecord args) {
        Object value = args.getField("value");
        String name = (String) args.getField("name");
        long id = (Long) args.getField("shape");
        for (String n : ((String) args.getField("replaced")).split(",")) if (!n.isEmpty()) REPLACED.add(n);
        if (id < 0 || value instanceof MezzeSuspend) return value;
        String why = mismatch(value, SHAPES.get((int) id), Map.of(), 0);
        if (why != null) {
            String site = (String) args.getField("site");
            VIOLATIONS.add(name + "\t" + site + " (fused)\t" + SHAPES.get((int) id) + "\t" + why);
            if (FAIL && !KNOWN.contains(name)) throw new Violation("the fused chain for native '" + name + "' in " + site + " answered outside its declared type: " + why + " (declared " + SHAPES.get((int) id) + ")");
        }
        return value;
    }

    /** [name]'s handler ran: a route that never passes {@code __native_contract} (an interpreted body, a bridge) still counts it as called. */
    @TruffleBoundary
    public static void ran(String name) { CALLED.add(name); }

    /** The natives called so far in this JVM. */
    public static Set<String> called() { return Set.copyOf(CALLED); }

    /** The natives fused chains stood for so far in this JVM. */
    public static Set<String> replaced() { return Set.copyOf(REPLACED); }

    /** The contracts broken so far in this JVM, one line each. */
    public static Set<String> violations() { return Set.copyOf(VIOLATIONS); }

    private static void write(Path dir) {
        try {
            Files.createDirectories(dir);
            String id = ProcessHandle.current().pid() + "-" + System.nanoTime();
            Files.write(dir.resolve("called-" + id + ".txt"), new ArrayList<>(CALLED));
            Files.write(dir.resolve("replaced-" + id + ".txt"), new ArrayList<>(REPLACED));
            if (!VIOLATIONS.isEmpty()) Files.write(dir.resolve("violations-" + id + ".txt"), new ArrayList<>(VIOLATIONS));
        } catch (IOException e) {
            System.err.println("[mezze] native contract: could not write under " + dir + ": " + e);
        }
    }

    /** What [v] is, where it is not what [t] says: null when it is. */
    @SuppressWarnings("unchecked")
    static String mismatch(Object v, PrintType t, Map<String, PrintType> defs, int depth) {
        if (depth > 6) return null;
        if (t instanceof PrintType.Recursive rec) {
            Map<String, PrintType> all = new java.util.HashMap<>(defs);
            all.putAll(rec.getDefs());
            return mismatch(v, rec.getRoot(), all, depth);
        }
        if (t instanceof PrintType.Ref ref) {
            PrintType def = defs.get(ref.getName());
            return def == null ? null : mismatch(v, def, defs, depth + 1);
        }
        if (t instanceof PrintType.Dynamic) return null;
        if (t instanceof PrintType.Newtype nt) return mismatch(v, nt.getInner(), defs, depth);
        if (t instanceof PrintType.Function) return v instanceof MezzeFunction ? null : describe(v);
        if (t instanceof PrintType.Frac) {
            return v instanceof MezzeRecord r && r.getFieldCount() == 2 && r.getFieldIndex("numerator") >= 0
                && r.getField("numerator") instanceof Long && r.getField("denominator") instanceof Long ? null : describe(v);
        }
        if (t instanceof PrintType.Scalar sc) {
            boolean ok = switch (sc.getKind()) {
                case Int -> v instanceof Long;
                case Nat -> v instanceof Long n && n >= 0;
                case Float -> v instanceof Double;
                case Str -> v instanceof String;
                case Bool -> v instanceof Boolean;
                case Char -> v instanceof Character || (v instanceof String s && s.codePointCount(0, s.length()) == 1);
                case Bytes -> v instanceof BytesNatives.MezzeBytes;
            };
            return ok ? null : describe(v);
        }
        if (t instanceof PrintType.Record rec) {
            if (!(v instanceof MezzeRecord r)) return describe(v);
            if (r.getFieldCount() != rec.getFields().size()) return describe(v);
            for (PrintType.Field f : rec.getFields()) {
                int at = r.getFieldIndex(f.getName());
                if (at < 0) return describe(v);
                String why = mismatch(r.getField(at), f.getType(), defs, depth + 1);
                if (why != null) return "field " + f.getName() + ": " + why;
            }
            return null;
        }
        if (t instanceof PrintType.Variant var) {
            if (!(v instanceof MezzeVariant x)) return describe(v);
            String ctor = x.getConstructorName();
            for (PrintType.Arm arm : var.getArms()) {
                if (!arm.getConstructor().equals(ctor)) continue;
                if (arm.getPayload() == null) return x.hasPayload() ? describe(v) + " with a payload" : null;
                if (!x.hasPayload()) return describe(v) + " without its payload";
                String why = mismatch(x.getPayloadValue(), arm.getPayload(), defs, depth + 1);
                return why == null ? null : ctor + ": " + why;
            }
            return describe(v) + ", not one of " + var.getArms().stream().map(PrintType.Arm::getConstructor).toList();
        }
        if (t instanceof PrintType.MzSeq s) {
            // A Seq is a MezzeSeq or, for a literal never wrapped, a bare array (NativeDispatch.coerceSeq).
            List<?> items;
            if (v instanceof MezzeSeq<?> q) { items = new ArrayList<>(); for (int i = 0; i < Math.min(3, q.size()); i++) ((List<Object>) items).add(q.get(i)); }
            else if (v instanceof Object[] arr) items = java.util.Arrays.asList(arr).subList(0, Math.min(3, arr.length));
            else return describe(v);
            for (int i = 0; i < items.size(); i++) {
                String why = mismatch(items.get(i), s.getInner(), defs, depth + 1);
                if (why != null) return "element " + i + ": " + why;
            }
            return null;
        }
        // The shape writes an Iter as a List (PrintTypeBuilder): either is the answer for it.
        if (t instanceof PrintType.MzList) return v instanceof MezzeList || v instanceof com.mezze.datastructures.iter.MezzeIter ? null : describe(v);
        if (t instanceof PrintType.MzSet) return v instanceof MezzeSet ? null : describe(v);
        if (t instanceof PrintType.MzSortedSet) return v instanceof MezzeSortedSet ? null : describe(v);
        if (t instanceof PrintType.MzDeque) return v instanceof MezzeDeque ? null : describe(v);
        if (t instanceof PrintType.MzNonEmptyList) return v instanceof NonEmptyListNatives.MezzeNonEmptyList ? null : describe(v);
        if (t instanceof PrintType.MzMap) return v instanceof MezzeMap ? null : describe(v);
        if (t instanceof PrintType.MzSortedMap) return v instanceof MezzeSortedMap<?, ?> ? null : describe(v);
        return null;
    }

    static String describe(Object v) {
        if (v == null) return "null";
        if (v instanceof MezzeRecord r) {
            StringBuilder b = new StringBuilder("a record {");
            for (int i = 0; i < r.getFieldCount(); i++) { if (i > 0) b.append(", "); b.append(r.getFieldName(i)); }
            return b.append('}').toString();
        }
        if (v instanceof MezzeVariant x) return "constructor " + x.getConstructorName();
        String text = String.valueOf(v);
        if (text.length() > 60) text = text.substring(0, 60) + "…";
        return "a " + v.getClass().getSimpleName() + " " + text.lines().findFirst().orElse("");
    }
}
