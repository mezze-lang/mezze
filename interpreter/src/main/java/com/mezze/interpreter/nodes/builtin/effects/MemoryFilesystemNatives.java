package com.mezze.interpreter.nodes.builtin.effects;

import com.mezze.interpreter.runtime.NativeTypeMismatchException;

import com.mezze.datastructures.seq.MezzeSeq;
import com.mezze.interpreter.nodes.builtin.io.BytesNatives.MezzeBytes;
import com.mezze.interpreter.values.MezzeRecord;
import com.mezze.interpreter.values.MezzeVariant;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The ops of `effect MemoryDisk`: an in-memory disk for tests (#82), which the
 * seven `Memory*` file performers implement their effects on.
 *
 * Each disk is a ConcurrentHashMap of path → { bytes, modifiedMs }, with
 * directories as a separate map, and lives for one `perform MemoryDisk` block.
 * Streaming handles carry their own position and refer back to the map.
 */
public final class MemoryFilesystemNatives {

    private MemoryFilesystemNatives() {}

    /**
     * File entry: content bytes + last-modified epoch millis, plus the
     * POSIX metadata `FilePermissions` reads and writes and the symlink
     * target `FileSymlinks` reads.
     *
     * The metadata is RECORDED, not ENFORCED: `set_mode` stores what you
     * asked for and nothing here checks it before a read. Enforcement is a
     * real kernel's job; this backend exists so a test can assert that the
     * code set what it meant to set.
     *
     * `symlinkTarget` non-null makes this entry a link rather than a file.
     * Its `bytes` stay empty — reading THROUGH a memfs symlink is not
     * implemented, and `read_bytes` on a link reports FsNotSupported rather
     * than silently returning nothing.
     */
    private static final class Entry {
        volatile byte[] bytes;
        volatile long modifiedMs;
        /** Nine permission bits, in MODE_FIELDS order. Defaults to rw-r--r--. */
        volatile boolean[] mode = {true, true, false, true, false, false, true, false, false};
        volatile String ownerUser = "mezze";
        volatile String ownerGroup = "mezze";
        /** Non-null iff this entry is a symlink; the raw, unresolved target. */
        volatile String symlinkTarget;

        Entry(byte[] bytes) {
            this.bytes = bytes;
            this.modifiedMs = System.currentTimeMillis();
        }
    }

    /**
     * One in-memory disk: what a `perform MemoryDisk in …` block IS.
     *
     * A disk lives exactly as long as its block. `initialize_scope` opens a
     * fresh, empty one and `finalize_scope` clears and drops it, so files
     * written inside one block are gone in the next — two programs, or two
     * tests, never see each other's files. It used to be one hidden store per
     * CONTEXT, which outlived every `perform` that wrote to it.
     *
     * The disk is never a Mezze value (the way `SqliteDb`'s connection is
     * not): it is found through {@link Disks}, so nothing can hold it past
     * the block that opened it.
     */
    private static final class State {
        final ConcurrentHashMap<String, Entry> files = new ConcurrentHashMap<>();
        final ConcurrentHashMap<String, ConcurrentHashMap.KeySetView<String, Boolean>> directories =
            new ConcurrentHashMap<>();
        /** Mock clock, per disk — a test that advances time must not
         *  move another program's clock. */
        final AtomicLong nowMs = new AtomicLong(0);

        /**
         * `FileLock` state: path -> who holds it. Per disk like the rest,
         * so one program's lockfile is invisible to another — which is what
         * the real backend does across processes.
         *
         * A counter rather than a boolean: a shared lock may be held many
         * times at once, and unlocking one holder must not free the others.
         * `exclusive` and a non-zero `shared` are mutually exclusive.
         */
        final ConcurrentHashMap<String, LockState> locks = new ConcurrentHashMap<>();

        /**
         * `FileWatch` state: watch id -> its pending events.
         *
         * This is the one effect whose state the CORE has to know about: a
         * write through FileSystem must enqueue an event for a watcher, so
         * the mutating ops call {@link #notifyWatchers}. The alternative —
         * pollers diffing `modifiedMs` — needs no coupling but cannot tell
         * Created from Deleted and can never report Overflow, so it could
         * not honestly implement WatchEvent.
         */
        final ConcurrentHashMap<Long, Watch> watches = new ConcurrentHashMap<>();
        final AtomicLong nextWatchId = new AtomicLong(1);

        State() {
            directories.put("/", ConcurrentHashMap.newKeySet());
        }

        /** Drop everything, so a handle that somehow outlived the block reads an empty disk. */
        void clear() {
            files.clear();
            directories.clear();
            locks.clear();
            watches.clear();
        }
    }

    /**
     * The open disks of one context — the same two views `DbNatives.DbScopes`
     * keeps for the same reasons.
     *
     *   `entered`  per thread, innermost last: what `perform` nesting means on
     *              the thread that wrote it. A nested `perform MemoryDisk` is
     *              a separate, fresh disk, like a nested `SqliteDb`.
     *
     *   `live`     every open disk, in open order: what a thread that never
     *              ran the `perform` reads — a spawned task on a carrier, or a
     *              server handler on a thread Helidon owns. They inherit the
     *              handler CHAIN, not this thread-local, so with exactly one
     *              disk open that disk is theirs.
     *
     * Per context, because static state crosses Contexts on one Engine.
     */
    private static final class Disks {
        final ThreadLocal<ArrayList<State>> entered = ThreadLocal.withInitial(ArrayList::new);
        final List<State> live = java.util.Collections.synchronizedList(new ArrayList<>());
    }

    @TruffleBoundary
    private static Disks disks() {
        return com.mezze.interpreter.runtime.MezzeContext.get(null)
            .nativeState(Disks.class, Disks::new);
    }

    /**
     * The disk an operation on this thread means: the innermost one this
     * thread entered, else the single open one. With several open and none
     * entered there is no one disk it could mean, and that is reported, not
     * guessed — picking the first would read some other block's files.
     */
    @TruffleBoundary
    private static State state() {
        Disks all = disks();
        ArrayList<State> stack = all.entered.get();
        if (!stack.isEmpty()) return stack.get(stack.size() - 1);
        int n;
        synchronized (all.live) {
            if (all.live.size() == 1) return all.live.get(0);
            n = all.live.size();
        }
        throw new com.mezze.interpreter.values.MezzeGuestException(n == 0
            ? "no MemoryDisk is open here — a memory file operation ran outside "
              + "the `perform MemoryDisk in …` block that holds its files"
            : "this thread did not enter a MemoryDisk, and " + n + " are open, so "
              + "there is no one disk this operation could mean — perform MemoryDisk "
              + "on this thread, or arrange for only one to be open");
    }

    /** `MemoryDisk`'s `initialize_scope`: a fresh, empty disk for this block. */
    @TruffleBoundary
    public static Object diskOpen(MezzeRecord args) {
        State d = new State();
        Disks all = disks();
        all.entered.get().add(d);
        all.live.add(d);
        return MezzeRecord.empty();
    }

    /** `MemoryDisk`'s `finalize_scope`: clear and drop this thread's innermost disk. */
    @TruffleBoundary
    public static Object diskClose(MezzeRecord args) {
        Disks all = disks();
        ArrayList<State> stack = all.entered.get();
        if (stack.isEmpty()) return MezzeRecord.empty();
        State d = stack.remove(stack.size() - 1);
        all.live.remove(d);
        d.clear();
        return MezzeRecord.empty();
    }

    // ==================== Path normalization ====================

    private static String normalize(String path) {
        if (path == null || path.isEmpty()) return "/";
        if (!path.startsWith("/")) path = "/" + path;
        if (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return path;
    }

    private static String parentOf(String path) {
        int i = path.lastIndexOf('/');
        if (i <= 0) return "/";
        return path.substring(0, i);
    }

    private static String basenameOf(String path) {
        int i = path.lastIndexOf('/');
        if (i < 0) return path;
        return path.substring(i + 1);
    }

    private static boolean isFile(State d, String p) { return d.files.containsKey(p); }
    private static boolean isDir(State d, String p)  { return d.directories.containsKey(p); }

    // ==================== FileHandle (in-memory) ====================

    /**
     * Streaming handle for MemoryFileSystem. Reads/writes byte-array pages
     * held by the file's {@link Entry}. Position advances on each op.
     *
     * write handles accumulate bytes in a ByteArrayOutputStream; on
     * close(), the accumulated bytes replace or extend the file.
     * append writes seed the stream from the existing content.
     */
    public static final class MemFileHandle {
        final String path;
        final String mode;               // "Read" | "Write" | "Append"
        int pos;                          // read position
        ByteArrayOutputStream writeBuf;   // null for read handles
        final AtomicBoolean closed = new AtomicBoolean(false);
        /** The disk it was opened on: used after that block ends, it reads a cleared disk. */
        final State disk;

        MemFileHandle(State disk, String path, String mode) {
            this.disk = disk;
            this.path = path;
            this.mode = mode;
        }
    }

    // ==================== Read / Write (whole-file) ====================

    @TruffleBoundary
    public static Object readBytes(MezzeRecord args) {
        State d = state();
        String path = normalize(getString(args, "path"));
        Entry e = d.files.get(path);
        if (e == null) {
            return isDir(d, path) ? errIO(path, "Is a directory") : errNotFound(path);
        }
        return ok(new MezzeBytes(e.bytes));
    }

    /**
     * Whole-file write under one of three modes.
     *
     * `CreateNew` must be ATOMIC against a concurrent writer, because that
     * is the only property it is asked for — it is the lockfile primitive.
     * `putIfAbsent` gives exactly that: of two threads racing for one
     * path, the map decides, and the loser sees the winner's entry rather
     * than overwriting it. A `containsKey` check followed by a `put` would
     * read as correct and race, which is the bug this mode exists to make
     * impossible.
     *
     * `Append` keeps the existing entry's identity and grows its bytes,
     * rather than replacing it, so a handle or a watcher holding the entry
     * sees the appended data.
     */
    @TruffleBoundary
    public static Object writeBytes(MezzeRecord args) {
        State d = state();
        String path = normalize(getString(args, "path"));
        MezzeBytes bytes = getBytes(args, "bytes");
        String parent = parentOf(path);
        if (!isDir(d, parent)) return errNotFound(parent);
        if (isDir(d, path)) return errIO(path, "Is a directory");

        if (variantIs(args, "mode", "CreateNew")) {
            Entry prior = d.files.putIfAbsent(path, new Entry(bytes.getData()));
            if (prior != null) return errAlreadyExists(path);
            d.directories.get(parent).add(basenameOf(path));
            notifyWatchers(d, path, "Created");
            return ok(MezzeRecord.empty());
        }

        if (variantIs(args, "mode", "CreateOrAppend")) {
            // `compute`, not get-then-mutate. O_APPEND on a real file makes
            // each write atomic with respect to the end, so two concurrent
            // appenders both keep their bytes. A read-modify-write here would
            // not: both read the same old array, and whichever assigned last
            // would erase the other's record. That is a backend DIVERGENCE in
            // the worse direction — the program is correct on LocalFileSystem
            // and silently loses data in its own tests.
            //
            // ConcurrentHashMap.compute is atomic per key, which is exactly
            // the granularity O_APPEND gives.
            byte[] add = bytes.getData();
            boolean[] created = { false };
            d.files.compute(path, (k, existing) -> {
                if (existing == null) {
                    created[0] = true;
                    return new Entry(add.clone());
                }
                byte[] grown = new byte[existing.bytes.length + add.length];
                System.arraycopy(existing.bytes, 0, grown, 0, existing.bytes.length);
                System.arraycopy(add, 0, grown, existing.bytes.length, add.length);
                existing.bytes = grown;
                existing.modifiedMs = d.nowMs.get() > 0 ? d.nowMs.get() : System.currentTimeMillis();
                return existing;
            });
            if (created[0]) {
                // Append to a missing file creates it, like O_APPEND|O_CREAT.
                d.directories.get(parent).add(basenameOf(path));
                notifyWatchers(d, path, "Created");
            } else {
                notifyWatchers(d, path, "Modified");
            }
            return ok(MezzeRecord.empty());
        }

        boolean existed = isFile(d, path);
        d.files.put(path, new Entry(bytes.getData()));
        d.directories.get(parent).add(basenameOf(path));
        notifyWatchers(d, path, existed ? "Modified" : "Created");
        return ok(MezzeRecord.empty());
    }

    // ==================== Metadata ====================

    /**
     * `follow_symlinks = False` reports on the LINK rather than its target,
     * which is the only way to see a dangling one.
     *
     * A link inspected without following reports `Other`, matching
     * LocalFileSystem: NOFOLLOW_LINKS attributes are neither a regular
     * file nor a directory there either. Following resolves one hop and
     * reports on the target, or `NotFound` if the target is missing —
     * which is exactly what makes the unfollowed form necessary, since a
     * caller otherwise cannot tell a broken link from no link at all.
     */
    @TruffleBoundary
    public static Object stat(MezzeRecord args) {
        State d = state();
        String path = normalize(getString(args, "path"));
        boolean follow = getBool(args, "follow_symlinks");
        Entry direct = d.files.get(path);
        if (direct != null && direct.symlinkTarget != null) {
            if (!follow) return ok(fileStatRecord("FileOther", 0L, direct.modifiedMs));
            // Follow the whole CHAIN, not one hop: NIO resolves link -> link
            // -> file, so stopping after one would report NotFound here for a
            // path LocalFileSystem reports as a File. Bounded, because a
            // symlink cycle is legal to create and must not hang — NIO raises
            // FileSystemLoopException at its own limit, and this reports the
            // same shape of IO error.
            int hops = 0;
            Entry link = direct;
            while (link != null && link.symlinkTarget != null) {
                if (++hops > 64) {
                    return errIO(path, "Too many levels of symbolic links");
                }
                path = normalize(link.symlinkTarget);
                link = d.files.get(path);
            }
        }
        if (isDir(d, path)) {
            return ok(fileStatRecord("FileDirectory", 0L, 0L));
        }
        Entry e = d.files.get(path);
        if (e == null) {
            return ok(fileStatRecord("FileMissing", 0L, 0L));
        }
        return ok(fileStatRecord("FileRegular", (long) e.bytes.length, e.modifiedMs));
    }

    @TruffleBoundary
    public static Object listWithStat(MezzeRecord args) {
        State d = state();
        String path = normalize(getString(args, "path"));
        var children = d.directories.get(path);
        if (children == null) {
            return isFile(d, path) ? errNotADirectory(path) : errNotFound(path);
        }
        List<Object> entries = new ArrayList<>();
        for (String name : children) {
            String childPath = path.equals("/") ? "/" + name : path + "/" + name;
            Object stat;
            if (isDir(d, childPath)) {
                stat = fileStatRecord("FileDirectory", 0L, 0L);
            } else {
                Entry e = d.files.get(childPath);
                if (e == null) continue;  // race with delete; skip
                stat = fileStatRecord("FileRegular", (long) e.bytes.length, e.modifiedMs);
            }
            entries.add(dirEntryRecord(name, stat));
        }
        return ok(MezzeSeq.fromArray(entries.toArray()));
    }

    // ==================== Structural mutation ====================

    @TruffleBoundary
    public static Object delete(MezzeRecord args) {
        State d = state();
        String path = normalize(getString(args, "path"));
        if (isDir(d, path)) {
            var children = d.directories.get(path);
            if (children != null && !children.isEmpty()) return errNotEmpty(path);
            d.directories.remove(path);
        } else if (isFile(d, path)) {
            d.files.remove(path);
            notifyWatchers(d, path, "Deleted");
        } else {
            return errNotFound(path);
        }
        String parent = parentOf(path);
        var parentChildren = d.directories.get(parent);
        if (parentChildren != null) {
            parentChildren.remove(basenameOf(path));
        }
        return ok(MezzeRecord.empty());
    }

    @TruffleBoundary
    public static Object createDirectory(MezzeRecord args) {
        State d = state();
        String path = normalize(getString(args, "path"));
        if (isDir(d, path) || isFile(d, path)) return errAlreadyExists(path);
        String parent = parentOf(path);
        if (!isDir(d, parent)) return errNotFound(parent);
        d.directories.put(path, ConcurrentHashMap.newKeySet());
        d.directories.get(parent).add(basenameOf(path));
        notifyWatchers(d, path, "Created");
        return ok(MezzeRecord.empty());
    }

    @TruffleBoundary
    public static Object copyFile(MezzeRecord args) {
        State d = state();
        String src = normalize(getString(args, "src"));
        String dest = normalize(getString(args, "dest"));
        Entry srcEntry = d.files.get(src);
        if (srcEntry == null) {
            return isDir(d, src) ? errIO(src, "Is a directory") : errNotFound(src);
        }
        boolean replaceExisting = getBool(args, "replace_existing");
        boolean preserveAttrs = getBool(args, "preserve_attrs");
        boolean follow = getBool(args, "follow_symlinks");
        if (srcEntry.symlinkTarget != null && !follow) {
            // Copy the LINK: a new entry pointing at the same raw target,
            // not the bytes it resolves to.
            if ((isFile(d, dest) || isDir(d, dest)) && !replaceExisting) return errAlreadyExists(dest);
            String linkParent = parentOf(dest);
            if (!isDir(d, linkParent)) return errNotFound(linkParent);
            Entry link = new Entry(new byte[0]);
            link.symlinkTarget = srcEntry.symlinkTarget;
            d.files.put(dest, link);
            d.directories.get(linkParent).add(basenameOf(dest));
            notifyWatchers(d, dest, "Created");
            return ok(MezzeRecord.empty());
        }
        boolean destExisted = isFile(d, dest) || isDir(d, dest);
        if (destExisted && !replaceExisting) return errAlreadyExists(dest);
        String destParent = parentOf(dest);
        if (!isDir(d, destParent)) return errNotFound(destParent);
        // MemoryFileSystem is a byte-array copy — no kernel path, but still
        // faster than deriving read+write because we skip the
        // intermediate MezzeBytes allocation.
        Entry copy = new Entry(srcEntry.bytes.clone());
        // The PERMISSION BITS come across whether or not preserve_attrs was
        // asked for, because that is what the real backend does: NIO's
        // UnixCopyFile creates the target with the source's mode & 0777, and
        // COPY_ATTRIBUTES adds only timestamps and ownership on top. memfs
        // used to reset the mode here, so a copy was executable on
        // LocalFileSystem and not in its own tests — the fourth divergence of
        // this shape, and the one a copy-then-exec script would hit.
        //
        // Cloned, not shared: a later chmod of one file must not silently
        // change the other.
        copy.mode = srcEntry.mode.clone();
        if (preserveAttrs) {
            copy.ownerUser = srcEntry.ownerUser;
            copy.ownerGroup = srcEntry.ownerGroup;
            copy.modifiedMs = srcEntry.modifiedMs;
        }
        d.files.put(dest, copy);
        notifyWatchers(d, dest, destExisted ? "Modified" : "Created");
        d.directories.get(destParent).add(basenameOf(dest));
        return ok(MezzeRecord.empty());
    }

    @TruffleBoundary
    public static Object moveFile(MezzeRecord args) {
        State d = state();
        String src = normalize(getString(args, "src"));
        String dest = normalize(getString(args, "dest"));
        Entry srcEntry = d.files.get(src);
        if (srcEntry == null) {
            return isDir(d, src) ? errIO(src, "Is a directory") : errNotFound(src);
        }
        boolean replaceExisting = getBool(args, "replace_existing");
        // A move here is `put(dest)` then `remove(src)` on a
        // ConcurrentHashMap, and between those two calls the entry is
        // visible at BOTH paths. So this is NOT atomic, and a caller that
        // asked for atomicity is told so rather than handed a guarantee
        // that does not hold — the same honesty the whole capability split
        // exists for. (An earlier comment here claimed the window was
        // unobservable. It is observable: `Async` tasks are real threads.)
        //
        // Making it true would need a lock taken by every op that reads a
        // path, not just by move, which is a cost the common case should not
        // pay for a guarantee almost nothing asks for. If a caller ever
        // needs it, a per-State ReadWriteLock is the shape.
        boolean requireAtomic = getBool(args, "require_atomic");
        if (requireAtomic) {
            return errNotSupported(src, "move_file (atomic; the in-memory backend is not)");
        }
        boolean destExisted = isFile(d, dest) || isDir(d, dest);
        if (destExisted && !replaceExisting) return errAlreadyExists(dest);
        String destParent = parentOf(dest);
        if (!isDir(d, destParent)) return errNotFound(destParent);
        d.files.put(dest, srcEntry);
        d.files.remove(src);
        notifyWatchers(d, dest, destExisted ? "Modified" : "Created");
        notifyWatchers(d, src, "Deleted");
        String srcParent = parentOf(src);
        d.directories.get(srcParent).remove(basenameOf(src));
        d.directories.get(destParent).add(basenameOf(dest));
        return ok(MezzeRecord.empty());
    }

    // ==================== Streaming ====================

    @TruffleBoundary
    public static Object open(MezzeRecord args) {
        State d = state();
        String path = normalize(getString(args, "path"));
        // Resolve the mode to a CANONICAL name by tag, rather than recovering
        // a name from the tag registry — which yields "Unknown(<tag>)" in an
        // AOT image and sent every open down the default arm. The handle
        // carries this string, so it has to be the real one.
        String mode = variantIs(args, "mode", "Read") ? "Read"
                    : variantIs(args, "mode", "Write") ? "Write"
                    : variantIs(args, "mode", "Append") ? "Append"
                    : variantIs(args, "mode", "WriteSync") ? "WriteSync"
                    : null;
        if (mode == null) return errIO(path, "Unrecognised OpenMode");
        MemFileHandle h = new MemFileHandle(d, path, mode);
        switch (mode) {
            case "Read":
                if (!isFile(d, path)) return errNotFound(path);
                h.pos = 0;
                return ok(h);
            case "WriteSync":
                // Same open semantics as Write — truncate-or-create. What
                // differs is write_chunk, which publishes immediately.
            case "Write":
                if (isDir(d, path)) return errIO(path, "Is a directory");
                String parentW = parentOf(path);
                if (!isDir(d, parentW)) return errNotFound(parentW);
                // Truncate NOW, not lazily when close republishes the buffer.
                // OpenMode says "Write — truncate-or-create. Existing content
                // replaced", and LocalFileSystem opens with TRUNCATE_EXISTING, so
                // the file is empty the moment it is open. Deferring it made
                // the two backends disagree: a write_at on a freshly opened
                // Write handle patched the OLD bytes here and an empty file
                // there. Found by a test asserting the same thing of both.
                Entry existingW = d.files.get(path);
                if (existingW != null) {
                    existingW.bytes = new byte[0];
                } else {
                    d.files.put(path, new Entry(new byte[0]));
                    d.directories.get(parentW).add(basenameOf(path));
                    notifyWatchers(d, path, "Created");
                }
                h.writeBuf = new ByteArrayOutputStream();
                return ok(h);
            case "Append":
                if (isDir(d, path)) return errIO(path, "Is a directory");
                String parentA = parentOf(path);
                if (!isDir(d, parentA)) return errNotFound(parentA);
                h.writeBuf = new ByteArrayOutputStream();
                Entry existing = d.files.get(path);
                if (existing != null) {
                    try {
                        h.writeBuf.write(existing.bytes);
                    } catch (Exception e) {
                        return errIO(path, e.getMessage());
                    }
                }
                return ok(h);
            default:
                return errIO(path, "Unknown OpenMode: " + mode);
        }
    }

    @TruffleBoundary
    public static Object readChunk(MezzeRecord args) {
        MemFileHandle h = getMemHandle(args, "handle");
        State d = h.disk;
        long maxBytes = getLong(args, "max_bytes");
        if (h.closed.get()) return errClosedHandle(h.path);
        if (!"Read".equals(h.mode)) return errIO(h.path, "Handle not opened for reading");
        Entry e = d.files.get(h.path);
        if (e == null) return errNotFound(h.path);
        if (h.pos >= e.bytes.length) return ok(new MezzeBytes(new byte[0]));
        int cap = (int) Math.min(maxBytes, e.bytes.length - h.pos);
        byte[] chunk = new byte[cap];
        System.arraycopy(e.bytes, h.pos, chunk, 0, cap);
        h.pos += cap;
        return ok(new MezzeBytes(chunk));
    }

    /** The memfs twin of {@code FilesystemNatives.streamRead}: Bytes or a raised failure, never an Err. */
    @TruffleBoundary
    public static Object streamRead(MezzeRecord args) {
        MemFileHandle h = getMemHandle(args, "handle");
        State d = h.disk;
        long maxBytes = getLong(args, "max_bytes");
        if (h.closed.get()) {
            throw new com.mezze.interpreter.values.MezzeGuestException(
                "streamed file body: handle for " + h.path + " is closed");
        }
        if (!"Read".equals(h.mode)) {
            throw new com.mezze.interpreter.values.MezzeGuestException(
                "streamed file body: " + h.path + " was not opened for reading");
        }
        Entry e = d.files.get(h.path);
        if (e == null) {
            throw new com.mezze.interpreter.values.MezzeGuestException(
                "streamed file body: " + h.path + " no longer exists");
        }
        if (h.pos >= e.bytes.length) return new MezzeBytes(new byte[0]);
        int cap = (int) Math.min(maxBytes, e.bytes.length - h.pos);
        byte[] chunk = new byte[cap];
        System.arraycopy(e.bytes, h.pos, chunk, 0, cap);
        h.pos += cap;
        return new MezzeBytes(chunk);
    }

    @TruffleBoundary
    public static Object writeChunk(MezzeRecord args) {
        MemFileHandle h = getMemHandle(args, "handle");
        State d = h.disk;
        MezzeBytes bytes = getBytes(args, "bytes");
        if (h.closed.get()) return errClosedHandle(h.path);
        if (h.writeBuf == null) return errIO(h.path, "Handle not opened for writing");
        try {
            h.writeBuf.write(bytes.getData());
            if ("WriteSync".equals(h.mode)) {
                // Publish NOW. On LocalFileSystem a SYNC handle has the bytes on
                // the device before write_chunk returns, so another reader sees
                // them; buffering here until close would make the same program
                // read back empty on one backend and full on the other. memfs
                // has no device to force, so visibility is the whole of the
                // durability it can honestly offer — and withholding it would
                // be the divergence, not the honesty.
                Entry published = publishSequential(h);
                if (published == null) return errNotFound(parentOf(h.path));
            }
            return ok(MezzeRecord.empty());
        } catch (Exception e) {
            return errIO(h.path, e.getMessage());
        }
    }

    /**
     * `FileDurability.fsync` — memfs has no storage device, so there is
     * nothing to force. It is NOT a no-op all the same.
     *
     * A write handle buffers into `writeBuf` and only publishes to `files()`
     * on close, so a handle that had been fsynced but not closed would read
     * back as absent here while LocalFileSystem would already show the bytes. That
     * divergence is the exact failure the effect split exists to prevent — a
     * backend quietly meaning something different by the same op — so fsync
     * publishes the buffer. The buffer is kept, so later writes still append
     * and close republishes the whole thing.
     */
    @TruffleBoundary
    public static Object fsync(MezzeRecord args) {
        MemFileHandle h = getMemHandle(args, "handle");
        State d = h.disk;
        if (h.closed.get()) {
            return errClosedHandle(h.path);
        }
        if (h.writeBuf != null) {
            String parent = parentOf(h.path);
            if (!isDir(d, parent)) {
                return errNotFound(parent);
            }
            boolean existedBefore = isFile(d, h.path);
            d.files.put(h.path, new Entry(h.writeBuf.toByteArray()));
            d.directories.get(parent).add(basenameOf(h.path));
            notifyWatchers(d, h.path, existedBefore ? "Modified" : "Created");
        }
        return ok(MezzeRecord.empty());
    }

    /**
     * `FileDurability.fsync_dir` — the directory entries are the map, and the
     * map is already the truth. Nothing to force, but the path must exist:
     * reporting success for a directory that is not there would hide the
     * caller's bug.
     */
    @TruffleBoundary
    public static Object fsyncDir(MezzeRecord args) {
        State d = state();
        String path = getString(args, "path");
        if (!isDir(d, path)) {
            return isFile(d, path) ? errNotADirectory(path) : errNotFound(path);
        }
        return ok(MezzeRecord.empty());
    }

    // ==================== Random access ====================

    /**
     * Positional ops work on the published Entry, not on the write buffer.
     *
     * A memfs write handle accumulates into a ByteArrayOutputStream, which
     * has no random access at all — so `write_at` publishes whatever is
     * pending first and then patches the entry. Without that, the handle's
     * buffer and the entry would be two different versions of the file and
     * a read_at between two write_chunks would see the wrong one. LocalFileSystem
     * has no buffer (write_chunk goes straight to the channel), so this is
     * what keeps the two backends meaning the same thing.
     */
    /**
     * Publish the pending buffer WITHOUT handing authority to the Entry.
     *
     * `publishAndGet` nulls `writeBuf` on purpose — a positional op has taken
     * over, so `close` must not republish the sequential bytes over the top.
     * A `WriteSync` handle needs the opposite: it is still sequential and
     * still accumulating, so the buffer has to survive. Nulling it here made
     * the second `write_chunk` fail with "Handle not opened for writing",
     * which a caller writing `write_chunk {...}` as a bare statement never sees — the file
     * just quietly held the first record only.
     *
     * Idempotent: the buffer holds everything written so far and the Entry
     * takes a full replacement, so publishing twice is publishing once.
     */
    @TruffleBoundary
    private static Entry publishSequential(MemFileHandle h) {
        State d = h.disk;
        if (h.writeBuf == null) return d.files.get(h.path);
        String parent = parentOf(h.path);
        if (!isDir(d, parent)) return null;
        byte[] pending = h.writeBuf.toByteArray();
        Entry cur = d.files.get(h.path);
        if (cur == null) {
            cur = new Entry(pending);
            d.files.put(h.path, cur);
            d.directories.get(parent).add(basenameOf(h.path));
            notifyWatchers(d, h.path, "Created");
        } else {
            cur.bytes = pending;
            notifyWatchers(d, h.path, "Modified");
        }
        return cur;
    }

    private static Entry publishAndGet(MemFileHandle h) {
        State d = h.disk;
        if (h.writeBuf != null) {
            String parent = parentOf(h.path);
            if (isDir(d, parent)) {
                Entry cur = d.files.get(h.path);
                byte[] pending = h.writeBuf.toByteArray();
                if (cur == null) {
                    cur = new Entry(pending);
                    d.files.put(h.path, cur);
                    d.directories.get(parent).add(basenameOf(h.path));
                    notifyWatchers(d, h.path, "Created");
                } else if (pending.length > 0) {
                    cur.bytes = pending;
                    notifyWatchers(d, h.path, "Modified");
                }
                // Hand authority to the Entry: a positional op has touched
                // it, so `close` must NOT republish the sequential buffer
                // over the top. Mixing the two on one handle is ambiguous,
                // and "positional wins" is the rule — otherwise close would
                // silently undo every write_at.
                h.writeBuf = null;
                return cur;
            }
        }
        return d.files.get(h.path);
    }

    @TruffleBoundary
    public static Object readAt(MezzeRecord args) {
        MemFileHandle h = getMemHandle(args, "handle");
        State d = h.disk;
        long offset = getLong(args, "offset");
        long maxBytes = getLong(args, "max_bytes");
        if (h.closed.get()) return errClosedHandle(h.path);
        if (!"Read".equals(h.mode)) return errIO(h.path, "handle not opened for reading");
        if (offset < 0) return errIO(h.path, "negative offset: " + offset);
        Entry e = d.files.get(h.path);
        if (e == null) return errNotFound(h.path);
        byte[] src = e.bytes;
        if (offset >= src.length) return ok(new MezzeBytes(new byte[0]));
        int cap = (int) Math.min(maxBytes, src.length - offset);
        byte[] out = new byte[cap];
        System.arraycopy(src, (int) offset, out, 0, cap);
        return ok(new MezzeBytes(out));
    }

    @TruffleBoundary
    public static Object writeAt(MezzeRecord args) {
        MemFileHandle h = getMemHandle(args, "handle");
        State d = h.disk;
        long offset = getLong(args, "offset");
        MezzeBytes bytes = getBytes(args, "bytes");
        if (h.closed.get()) return errClosedHandle(h.path);
        if ("Read".equals(h.mode)) return errIO(h.path, "handle not opened for writing");
        if (offset < 0) return errIO(h.path, "negative offset: " + offset);
        Entry e = publishAndGet(h);
        if (e == null) return errNotFound(parentOf(h.path));
        byte[] data = bytes.getData();
        byte[] cur = e.bytes;
        int end = (int) offset + data.length;
        if (end > cur.length) {
            // Writing past the end extends, and the gap is zero-filled —
            // the in-memory equivalent of a sparse hole.
            byte[] grown = new byte[end];
            System.arraycopy(cur, 0, grown, 0, cur.length);
            cur = grown;
        }
        System.arraycopy(data, 0, cur, (int) offset, data.length);
        e.bytes = cur;
        notifyWatchers(d, h.path, "Modified");
        return ok(MezzeRecord.empty());
    }

    /** Seeking past the end is legal and does not extend — same as LocalFileSystem. */
    @TruffleBoundary
    public static Object seek(MezzeRecord args) {
        MemFileHandle h = getMemHandle(args, "handle");
        State d = h.disk;
        long offset = getLong(args, "offset");
        if (h.closed.get()) return errClosedHandle(h.path);
        if (offset < 0) return errIO(h.path, "negative offset: " + offset);
        if (offset > Integer.MAX_VALUE) return errIO(h.path, "offset too large for MemoryFileSystem");
        h.pos = (int) offset;
        return ok(MezzeRecord.empty());
    }

    /** Cut to `size`. Does NOT grow a short file, matching FileChannel. */
    @TruffleBoundary
    public static Object truncate(MezzeRecord args) {
        MemFileHandle h = getMemHandle(args, "handle");
        State d = h.disk;
        long size = getLong(args, "size");
        if (h.closed.get()) return errClosedHandle(h.path);
        if ("Read".equals(h.mode)) return errIO(h.path, "handle not opened for writing");
        if (size < 0) return errIO(h.path, "negative size: " + size);
        Entry e = publishAndGet(h);
        if (e == null) return errNotFound(h.path);
        byte[] cur = e.bytes;
        if (size < cur.length) {
            byte[] cut = new byte[(int) size];
            System.arraycopy(cur, 0, cut, 0, (int) size);
            e.bytes = cut;
            notifyWatchers(d, h.path, "Modified");
        }
        return ok(MezzeRecord.empty());
    }

    // ==================== Watching ====================

    /**
     * One registered watch and its pending events.
     *
     * Bounded, like inotify's queue: past {@link #CAP} the events are
     * dropped and a single `Overflow` is delivered instead. Reporting
     * Overflow is the honest answer — a watcher that silently lost events
     * would have the caller believe it saw everything, and the usual
     * recovery (rescan the tree) is only available if it is told.
     */
    static final class Watch {
        static final int CAP = 1024;
        final String root;
        final boolean recursive;
        final java.util.concurrent.ConcurrentLinkedQueue<String[]> events =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
        volatile boolean overflowed;

        Watch(String root, boolean recursive) {
            this.root = root;
            this.recursive = recursive;
        }
    }

    /** Opaque watch handle: the id, and the disk whose state holds the watch. */
    public static final class MemWatchHandle {
        final long id;
        final State disk;
        MemWatchHandle(State disk, long id) { this.disk = disk; this.id = id; }
    }

    /**
     * Called by every mutating op. This is the coupling the design accepted:
     * the core must tell the watchers, because the alternative (pollers
     * diffing modifiedMs) cannot distinguish Created from Deleted.
     *
     * A non-recursive watch sees its DIRECT children only, which is what
     * inotify without IN_ONLYDIR recursion gives you.
     */
    private static void notifyWatchers(State d, String path, String kind) {
        ConcurrentHashMap<Long, Watch> ws = d.watches;
        if (ws.isEmpty()) return;  // the overwhelmingly common case
        for (Watch w : ws.values()) {
            boolean under = w.recursive
                ? path.equals(w.root) || path.startsWith(w.root.endsWith("/") ? w.root : w.root + "/")
                : w.root.equals(parentOf(path));
            if (!under) continue;
            if (w.events.size() >= Watch.CAP) {
                w.overflowed = true;
                continue;
            }
            w.events.add(new String[]{kind, path});
        }
    }

    @TruffleBoundary
    public static Object watch(MezzeRecord args) {
        State d = state();
        String path = getString(args, "path");
        boolean recursive = getBool(args, "recursive");
        if (!isDir(d, path)) {
            return isFile(d, path) ? errNotADirectory(path) : errNotFound(path);
        }
        long id = d.nextWatchId.getAndIncrement();
        d.watches.put(id, new Watch(path, recursive));
        return ok(new MemWatchHandle(d, id));
    }

    /**
     * Drain the queue. `timeout_ms` is accepted and ignored: there is no
     * other thread to wait for in a single context, so blocking could only
     * delay the caller for nothing. An empty Seq means "nothing happened",
     * which is a normal answer for a poll.
     */
    @TruffleBoundary
    public static Object poll(MezzeRecord args) {
        MemWatchHandle h = getMemWatchHandle(args, "handle");
        State d = h.disk;
        Watch w = d.watches.get(h.id);
        if (w == null) return errIO("<watch>", "watch handle is not registered");
        java.util.List<Object> out = new java.util.ArrayList<>();
        if (w.overflowed) {
            w.overflowed = false;
            w.events.clear();
            out.add(watchEvent("Overflow", null));
            return ok(MezzeSeq.fromArray(out.toArray()));
        }
        String[] ev;
        while ((ev = w.events.poll()) != null) {
            out.add(watchEvent(ev[0], ev[1]));
        }
        return ok(MezzeSeq.fromArray(out.toArray()));
    }

    @TruffleBoundary
    public static Object unwatch(MezzeRecord args) {
        MemWatchHandle h = getMemWatchHandle(args, "handle");
        State d = h.disk;
        d.watches.remove(h.id);
        return ok(MezzeRecord.empty());
    }

    private static MezzeVariant watchEvent(String kind, String path) {
        int tag = MezzeVariant.TagRegistry.getGlobal().getOrCreateTag(kind);
        if (path == null) {
            // Overflow carries no path — there is no single path it is about.
            return MezzeVariant.noPayload(MezzeVariant.TagRegistry.getGlobal(), tag);
        }
        MezzeRecord payload = MezzeRecord.fromFields(new String[]{"path"}, new Object[]{path});
        return MezzeVariant.singlePayload(MezzeVariant.TagRegistry.getGlobal(), tag, payload);
    }

    // ==================== Symlinks ====================

    private static final String[] MODE_FIELDS = {
        "owner_read", "owner_write", "owner_exec",
        "group_read", "group_write", "group_exec",
        "other_read", "other_write", "other_exec",
    };
    private static final String[] OWNER_FIELDS = {"user", "group"};

    @TruffleBoundary
    public static Object createSymlink(MezzeRecord args) {
        State d = state();
        String link = getString(args, "link");
        String target = getString(args, "target");
        if (isFile(d, link) || isDir(d, link)) return errAlreadyExists(link);
        String parent = parentOf(link);
        if (!isDir(d, parent)) return errNotFound(parent);
        // The target is NOT required to exist: a dangling symlink is legal,
        // and staging one is how a blue/green swap works.
        Entry e = new Entry(new byte[0]);
        e.symlinkTarget = target;
        d.files.put(link, e);
        d.directories.get(parent).add(basenameOf(link));
        notifyWatchers(d, link, "Created");
        return ok(MezzeRecord.empty());
    }

    @TruffleBoundary
    public static Object createHardlink(MezzeRecord args) {
        State d = state();
        String link = getString(args, "link");
        String target = getString(args, "target");
        if (isFile(d, link) || isDir(d, link)) return errAlreadyExists(link);
        Entry src = d.files.get(target);
        // Unlike a symlink, a hard link needs a real target: there is no
        // inode to give a second name to otherwise.
        if (src == null) return errNotFound(target);
        if (src.symlinkTarget != null) return errNotSupported(target, "create_hardlink to a symlink");
        String parent = parentOf(link);
        if (!isDir(d, parent)) return errNotFound(parent);
        // The SAME Entry under both names — that is what a hard link is, and
        // it means a later write through one name is visible through the
        // other, as on a real filesystem.
        d.files.put(link, src);
        d.directories.get(parent).add(basenameOf(link));
        notifyWatchers(d, link, "Created");
        return ok(MezzeRecord.empty());
    }

    @TruffleBoundary
    public static Object readSymlink(MezzeRecord args) {
        State d = state();
        String path = getString(args, "path");
        Entry e = d.files.get(path);
        if (e == null) return errNotFound(path);
        if (e.symlinkTarget == null) return errIO(path, "not a symbolic link");
        return ok(e.symlinkTarget);
    }

    @TruffleBoundary
    public static Object isSymlink(MezzeRecord args) {
        State d = state();
        String path = getString(args, "path");
        Entry e = d.files.get(path);
        if (e == null) {
            // A directory is not a symlink; a missing path is an error, which
            // is what distinguishes "no" from "not there".
            return isDir(d, path) ? ok(false) : errNotFound(path);
        }
        return ok(e.symlinkTarget != null);
    }

    // ==================== Permissions / metadata ====================

    @TruffleBoundary
    public static Object getMode(MezzeRecord args) {
        State d = state();
        String path = getString(args, "path");
        Entry e = d.files.get(path);
        if (e == null) return isDir(d, path) ? ok(defaultDirMode()) : errNotFound(path);
        Object[] vals = new Object[9];
        boolean[] m = e.mode;
        for (int i = 0; i < 9; i++) vals[i] = m[i];
        return ok(MezzeRecord.fromFields(MODE_FIELDS, vals));
    }

    @TruffleBoundary
    public static Object setMode(MezzeRecord args) {
        State d = state();
        String path = getString(args, "path");
        MezzeRecord mode = getRecord(args, "mode");
        Entry e = d.files.get(path);
        if (e == null) return errNotFound(path);
        boolean[] m = new boolean[9];
        for (int i = 0; i < 9; i++) m[i] = getBool(mode, MODE_FIELDS[i]);
        e.mode = m;
        return ok(MezzeRecord.empty());
    }

    @TruffleBoundary
    public static Object getOwner(MezzeRecord args) {
        State d = state();
        String path = getString(args, "path");
        Entry e = d.files.get(path);
        if (e == null) return errNotFound(path);
        return ok(MezzeRecord.fromFields(OWNER_FIELDS,
            new Object[]{e.ownerUser, e.ownerGroup}));
    }

    @TruffleBoundary
    public static Object setOwner(MezzeRecord args) {
        State d = state();
        String path = getString(args, "path");
        MezzeRecord owner = getRecord(args, "owner");
        Entry e = d.files.get(path);
        if (e == null) return errNotFound(path);
        e.ownerUser = getString(owner, "user");
        e.ownerGroup = getString(owner, "group");
        return ok(MezzeRecord.empty());
    }

    @TruffleBoundary
    public static Object setModified(MezzeRecord args) {
        State d = state();
        String path = getString(args, "path");
        long millis = getLong(args, "millis");
        Entry e = d.files.get(path);
        if (e == null) return errNotFound(path);
        e.modifiedMs = millis;
        return ok(MezzeRecord.empty());
    }

    /**
     * memfs paths are already canonical — there is no `..`, no `.` and no
     * mount table — so resolution is only about symlinks. One hop is
     * followed repeatedly with a bound, because a symlink cycle is a thing
     * a test should be able to create without hanging the suite.
     */
    @TruffleBoundary
    public static Object realPath(MezzeRecord args) {
        State d = state();
        String path = getString(args, "path");
        boolean follow = getBool(args, "follow_symlinks");
        String cur = path;
        if (follow) {
            for (int hops = 0; hops < 40; hops++) {
                Entry e = d.files.get(cur);
                if (e == null || e.symlinkTarget == null) break;
                cur = e.symlinkTarget;
                if (hops == 39) return errIO(path, "too many symbolic links");
            }
        }
        if (!isFile(d, cur) && !isDir(d, cur)) return errNotFound(cur);
        return ok(cur);
    }

    private static MezzeRecord defaultDirMode() {
        Object[] vals = {true, true, true, true, false, true, true, false, true};
        return MezzeRecord.fromFields(MODE_FIELDS, vals);
    }

    // ==================== Locking ====================

    /** Holders of one path's lock. Guarded by synchronizing on the instance. */
    static final class LockState {
        boolean exclusive;
        int shared;
    }

    /**
     * An acquired memfs lock. Carries what `unlock` needs to undo exactly
     * this acquisition — releasing a shared lock must decrement, not clear.
     */
    public static final class MemLockHandle {
        final String path;
        final boolean shared;
        final AtomicBoolean released = new AtomicBoolean(false);
        final State disk;

        MemLockHandle(State disk, String path, boolean shared) {
            this.disk = disk;
            this.path = path;
            this.shared = shared;
        }
    }

    /**
     * `FileLock.lock` — contention is REAL here, not simulated.
     *
     * memfs could have reported success unconditionally, since one program
     * rarely contends with itself. It does not, because then a test could
     * never show that a lock excludes anyone, and "locking works" would be
     * untestable without a second process. Shared locks stack; an exclusive
     * lock excludes everything; `blocking` is rejected rather than parked,
     * since a blocking wait inside a single-context memfs can only deadlock —
     * there is no other holder to release it.
     */
    @TruffleBoundary
    public static Object lock(MezzeRecord args) {
        State d = state();
        String path = getString(args, "path");
        boolean shared = variantIs(args, "kind", "Shared");
        boolean blocking = getBool(args, "blocking");
        LockState st = d.locks.computeIfAbsent(path, p -> new LockState());
        synchronized (st) {
            boolean free = shared ? !st.exclusive : (!st.exclusive && st.shared == 0);
            if (!free) {
                if (blocking) {
                    // Parking here would hang forever: the only holder is this
                    // same context, and it is the thread asking.
                    return errIO(path, "lock is held and blocking would deadlock in MemoryFileSystem");
                }
                return errPermissionDenied(path, "lock (already held)");
            }
            if (shared) st.shared++; else st.exclusive = true;
        }
        return ok(new MemLockHandle(d, path, shared));
    }

    /** `FileLock.unlock` — idempotent; decrements a shared hold. */
    @TruffleBoundary
    public static Object unlock(MezzeRecord args) {
        MemLockHandle h = getMemLockHandle(args, "handle");
        State d = h.disk;
        if (!h.released.compareAndSet(false, true)) {
            return ok(MezzeRecord.empty());
        }
        LockState st = d.locks.get(h.path);
        if (st != null) {
            synchronized (st) {
                if (h.shared) {
                    if (st.shared > 0) st.shared--;
                } else {
                    st.exclusive = false;
                }
            }
        }
        return ok(MezzeRecord.empty());
    }

    @TruffleBoundary
    public static Object close(MezzeRecord args) {
        MemFileHandle h = getMemHandle(args, "handle");
        State d = h.disk;
        if (!h.closed.compareAndSet(false, true)) {
            return ok(MezzeRecord.empty());  // idempotent
        }
        if (h.writeBuf != null) {
            byte[] finalBytes = h.writeBuf.toByteArray();
            String parent = parentOf(h.path);
            if (isDir(d, parent)) {
                d.files.put(h.path, new Entry(finalBytes));
                d.directories.get(parent).add(basenameOf(h.path));
            }
        }
        return ok(MezzeRecord.empty());
    }

    // ==================== Record helpers ====================

    private static final String[] FILE_STAT_FIELDS = {"kind", "size", "modified"};
    private static final String[] DIR_ENTRY_FIELDS = {"name", "stat"};

    private static MezzeRecord fileStatRecord(String kind, long size, long modifiedMs) {
        int tag = MezzeVariant.TagRegistry.getGlobal().getOrCreateTag(kind);
        Object kindVariant = MezzeVariant.noPayload(MezzeVariant.TagRegistry.getGlobal(), tag);
        return MezzeRecord.fromFields(FILE_STAT_FIELDS, new Object[]{kindVariant, size, modifiedMs});
    }

    private static MezzeRecord dirEntryRecord(String name, Object stat) {
        return MezzeRecord.fromFields(DIR_ENTRY_FIELDS, new Object[]{name, stat});
    }

    // ==================== Result / FsError helpers ====================

    private static MezzeVariant ok(Object value) { return MezzeVariant.ok(value); }

    private static MezzeVariant errNotFound(String path) {
        return err("FsNotFound", new String[]{"path"}, new Object[]{path});
    }

    private static MezzeVariant errAlreadyExists(String path) {
        return err("FsAlreadyExists", new String[]{"path"}, new Object[]{path});
    }

    private static MezzeVariant errNotEmpty(String path) {
        return err("FsNotEmpty", new String[]{"path"}, new Object[]{path});
    }

    private static MezzeVariant errNotADirectory(String path) {
        return err("FsNotADirectory", new String[]{"path"}, new Object[]{path});
    }

    /** Lock contention surfaces as PermissionDenied — see the note on
     *  `lock` for why FsError does not grow an FsLockHeld variant. */
    private static MezzeVariant errPermissionDenied(String path, String operation) {
        return err("FsPermissionDenied",
                   new String[]{"path", "operation"},
                   new Object[]{path, operation});
    }

    private static MezzeVariant errNotSupported(String path, String operation) {
        return err("FsNotSupported",
                   new String[]{"path", "operation"},
                   new Object[]{path, operation});
    }

    private static MezzeVariant errIO(String path, String message) {
        return err("FsIOError",
            new String[]{"path", "message"},
            new Object[]{path, message != null ? message : "Unknown error"});
    }

    private static MezzeVariant errClosedHandle(String path) {
        return err("FsClosedHandle", new String[]{"path"}, new Object[]{path});
    }

    private static MezzeVariant err(String constructor, String[] fields, Object[] values) {
        MezzeRecord payload = MezzeRecord.fromFields(fields, values);
        int tag = MezzeVariant.TagRegistry.getGlobal().getOrCreateTag(constructor);
        MezzeVariant errorVariant = MezzeVariant.singlePayload(
            MezzeVariant.TagRegistry.getGlobal(), tag, payload);
        return MezzeVariant.err(errorVariant);
    }

    // ==================== Field helpers ====================

    private static String getString(MezzeRecord r, String name) {
        int i = r.getFieldIndex(name);
        if (i < 0) throw new NativeTypeMismatchException("Missing field '" + name + "'");
        Object v = r.getField(i);
        if (v instanceof String s) return s;
        throw new NativeTypeMismatchException("Expected String for field '" + name + "'");
    }

    private static long getLong(MezzeRecord r, String name) {
        int i = r.getFieldIndex(name);
        if (i < 0) throw new NativeTypeMismatchException("Missing field '" + name + "'");
        Object v = r.getField(i);
        if (v instanceof Long l) return l;
        if (v instanceof Integer x) return x;
        throw new NativeTypeMismatchException("Expected Int for field '" + name + "'");
    }

    private static MezzeBytes getBytes(MezzeRecord r, String name) {
        int i = r.getFieldIndex(name);
        if (i < 0) throw new NativeTypeMismatchException("Missing field '" + name + "'");
        Object v = r.getField(i);
        if (v instanceof MezzeBytes b) return b;
        throw new NativeTypeMismatchException("Expected Bytes for field '" + name + "'");
    }

    private static MemFileHandle getMemHandle(MezzeRecord r, String name) {
        int i = r.getFieldIndex(name);
        if (i < 0) throw new NativeTypeMismatchException("Missing field '" + name + "'");
        Object v = r.getField(i);
        if (v instanceof MemFileHandle h) return h;
        throw new NativeTypeMismatchException("Expected MemFileHandle for field '" + name + "'");
    }

    private static MemLockHandle getMemLockHandle(MezzeRecord r, String name) {
        int index = r.getFieldIndex(name);
        if (index < 0) throw new NativeTypeMismatchException("Missing field '" + name + "'");
        Object val = r.getField(index);
        if (val instanceof MemLockHandle h) return h;
        throw new NativeTypeMismatchException("Expected LockHandle for field '" + name + "'");
    }

    private static MemWatchHandle getMemWatchHandle(MezzeRecord r, String name) {
        int index = r.getFieldIndex(name);
        if (index < 0) throw new NativeTypeMismatchException("Missing field '" + name + "'");
        Object val = r.getField(index);
        if (val instanceof MemWatchHandle h) return h;
        throw new NativeTypeMismatchException("Expected WatchHandle for field '" + name + "'");
    }

    private static boolean getBool(MezzeRecord r, String name) {
        int index = r.getFieldIndex(name);
        if (index < 0) throw new NativeTypeMismatchException("Missing field '" + name + "'");
        Object val = r.getField(index);
        if (val instanceof Boolean b) return b;
        throw new NativeTypeMismatchException("Expected Bool for field '" + name + "'");
    }

    private static MezzeRecord getRecord(MezzeRecord r, String name) {
        int index = r.getFieldIndex(name);
        if (index < 0) throw new NativeTypeMismatchException("Missing field '" + name + "'");
        Object val = r.getField(index);
        if (val instanceof MezzeRecord rec) return rec;
        throw new NativeTypeMismatchException("Expected record for field '" + name + "'");
    }


    /**
     * True iff the variant in field `name` is the constructor `ctor`.
     *
     * Compares TAGS. The obvious version — `getConstructorName()` then
     * `equals` — looks identical and is not: it reverse-looks-up the tag in
     * the registry and yields "Unknown(<tag>)" when the constructor was never
     * registered there. In an AOT image the stdlib's constructors are not, so
     * every switch over a recovered name fell to its default: a `write_bytes`
     * asked to append silently truncated, and a Shared lock came out
     * exclusive. Both tags are the same name-hash, so comparing them needs no
     * registry round-trip and cannot fail that way.
     */
    @TruffleBoundary
    private static boolean variantIs(MezzeRecord r, String name, String ctor) {
        int index = r.getFieldIndex(name);
        if (index < 0) throw new NativeTypeMismatchException("Missing field '" + name + "'");
        Object val = r.getField(index);
        if (val instanceof MezzeVariant v) {
            return v.getTag() == MezzeVariant.TagRegistry.getGlobal().getOrCreateTag(ctor);
        }
        throw new NativeTypeMismatchException("Expected variant for field '" + name + "'");
    }

    // No `getVariantTag` here any more. It returned
    // `getConstructorName()`, which reverse-looks-up the tag in the
    // registry and yields "Unknown(<tag>)" when the constructor was never
    // registered — which is every stdlib constructor in an AOT image. Use
    // `variantIs`, which compares tags. Deleted rather than left unused,
    // because the next caller would reach for it by name.
}
