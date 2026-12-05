package com.mezze.interpreter.stdlib

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * `perform MemoryDisk in …` is the in-memory disk the seven `Memory*` file
 * performers share. Each block is a fresh, empty disk that its finalize clears;
 * there is no hidden per-context store any more, so files never outlive the
 * block that wrote them. (The type error for a memory performer with no disk
 * around it is pinned in the CLI's EntryPointCheckTest, where the entry rule lives.)
 */
class MemoryDiskTest {

    private val head = """
        use std::effects::filesystem::{ MemoryDisk, FileSystem, FileStreaming, MemoryFileSystem, MemoryFileStreaming, MemoryFilePermissions, FilePermissions, read_text_or, write_text, exists }
        use std::collections::bytes
        use std::bool
    """.trimIndent()

    private fun eval(src: String): Any = MezzeTestHelper.run(src)

    @Test
    fun `a file written under one MemoryDisk is gone under the next`() {
        val code = """
            $head
            do
              let wrote = perform MemoryDisk in perform MemoryFileSystem in do
                write_text { path = "/f", text = "first block" }
                read_text_or { path = "/f", def = "missing" }
              let later = perform MemoryDisk in perform MemoryFileSystem in
                read_text_or { path = "/f", def = "missing" }
              "$(wrote)|$(later)"
        """.trimIndent()
        assertEquals("first block|missing", eval(code))
    }

    @Test
    fun `performers under one MemoryDisk share its files`() {
        // Two separate MemoryFileSystem blocks, a MemoryFileStreaming and a
        // MemoryFilePermissions: all one disk, because one MemoryDisk encloses them.
        val code = """
            $head
            perform MemoryDisk in do
              perform MemoryFileSystem in write_text { path = "/shared", text = "one disk" }
              let streamed = perform MemoryFileStreaming in match FileStreaming.open { path = "/shared", mode = Read } is
                Ok { val = h } -> match FileStreaming.read_chunk { handle = h, max_bytes = 64 } is
                  Ok { val = b } -> match bytes::to_str { b = b } is
                    Ok { val = s } -> s
                    Err { ... } -> "utf8"
                  Err { ... } -> "read failed"
                Err { ... } -> "open failed"
              let owner = perform MemoryFilePermissions in match FilePermissions.get_owner { path = "/shared" } is
                Ok { val = o } -> o.user
                Err { ... } -> "no owner"
              let again = perform MemoryFileSystem in read_text_or { path = "/shared", def = "missing" }
              "$(streamed)|$(owner)|$(again)"
        """.trimIndent()
        assertEquals("one disk|mezze|one disk", eval(code))
    }

    @Test
    fun `a nested MemoryDisk is a separate disk`() {
        val code = """
            $head
            perform MemoryDisk in perform MemoryFileSystem in do
              write_text { path = "/outer", text = "o" }
              let inner = perform MemoryDisk in perform MemoryFileSystem in do
                write_text { path = "/inner", text = "i" }
                let sees_outer = match exists { path = "/outer" } is
                  Ok { val } -> bool::to_str { b = val }
                  Err { ... } -> "err"
                "inner sees outer=$(sees_outer)"
              let sees_inner = match exists { path = "/inner" } is
                Ok { val } -> bool::to_str { b = val }
                Err { ... } -> "err"
              "$(inner), outer sees inner=$(sees_inner), outer kept=$(read_text_or { path = "/outer", def = "lost" })"
        """.trimIndent()
        assertEquals("inner sees outer=False, outer sees inner=False, outer kept=o", eval(code))
    }

    /**
     * A handle is bound to the disk it was opened on, so one that escapes its
     * block reads that disk — which finalize has CLEARED. Without the clear it
     * would still read "old"; read through whatever disk is current it would
     * read the second block's "new".
     */
    @Test
    fun `finalize clears the disk`() {
        val code = """
            $head
            do
              let escaped = perform MemoryDisk in perform MemoryFileSystem in perform MemoryFileStreaming in do
                write_text { path = "/f", text = "old" }
                FileStreaming.open { path = "/f", mode = Read }
              perform MemoryDisk in perform MemoryFileSystem in perform MemoryFileStreaming in do
                write_text { path = "/f", text = "new" }
                match escaped is
                  Err { ... } -> "open failed"
                  Ok { val = h } -> match FileStreaming.read_chunk { handle = h, max_bytes = 64 } is
                    Err { error = FsNotFound { ... } } -> "cleared"
                    Err { ... } -> "other error"
                    Ok { val = b } -> match bytes::to_str { b = b } is
                      Ok { val = s } -> s
                      Err { ... } -> "utf8"
        """.trimIndent()
        assertEquals("cleared", eval(code))
    }

    /**
     * A task runs on another thread, which never entered the block; it finds
     * the single open disk. The first block has to have been CLOSED for that to
     * hold — were it still open, there would be two and the task would refuse.
     */
    @Test
    fun `a task spawned inside the block sees its disk`() {
        val code = """
            $head
            use std::effects::async::{ Async, LoomAsync, await }
            use std::result
            perform LoomAsync in do
              perform MemoryDisk in perform MemoryFileSystem in write_text { path = "/x", text = "an earlier block" }
              perform MemoryDisk in perform MemoryFileSystem in do
                write_text { path = "/x", text = "from the block" }
                let p = Async.spawn { f = {} -> do
                  write_text { path = "/y", text = "from the task" }
                  read_text_or { path = "/x", def = "missing" }
                }
                let seen = result::get_or { result = await { p = p }, def = "await failed" }
                "$(seen)|$(read_text_or { path = "/y", def = "missing" })"
        """.trimIndent()
        assertEquals("from the block|from the task", eval(code))
    }
}
