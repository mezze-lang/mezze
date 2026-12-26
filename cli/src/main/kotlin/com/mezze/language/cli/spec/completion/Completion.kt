package com.mezze.language.cli.spec.completion

import java.io.File
import java.io.PrintStream

/**
 * Tab completion, answered by mez itself (as `COMPLETE=<shell> cargo` is), so it can offer what only mez
 * knows: the apps in this Mezze.toml, the error codes, the installed toolchains.
 *
 *     eval "$(COMPLETE=zsh mez)"     # once, in ~/.zshrc: the shell's side of it
 *
 * On each TAB that script runs `COMPLETE=zsh MEZ_COMPLETE_INDEX=<i> mez -- <words after mez>`. It goes
 * through the toolchain proxy like any other mez command, so the answers are the active toolchain's.
 */
object Completion {
    const val ENV = "COMPLETE"
    const val INDEX_ENV = "MEZ_COMPLETE_INDEX"

    /**
     * Answers a `COMPLETE=<shell>` invocation: with no words, the shell's script; with `-- <words>`, the
     * candidates. False when [shellId] is no shell mez completes for: then this is an ordinary run.
     */
    fun respond(shellId: String, args: List<String>, env: Map<String, String>, cwd: File, out: PrintStream): Boolean {
        val shell = Shell.named(shellId) ?: return false
        if (args.firstOrNull() != "--") {
            out.print(shell.script())
            return true
        }
        val words = args.drop(1)
        val index = env[INDEX_ENV]?.toIntOrNull() ?: (words.size - 1).coerceAtLeast(0)
        val request = shell.request(words, index)
        // A completion that fails says so on stderr, which the shell scripts send to /dev/null: nothing is offered.
        shell.lines(Completer.complete(request.words, request.index, cwd), request).forEach { out.println(it) }
        return true
    }
}
