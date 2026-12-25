package com.mezze.language.cli.commands

import java.io.File

/**
 * `mez exec [--app <name> | script.mz]` — one-shot execution.
 *
 * Two modes:
 *
 * 1. **Project mode** — `Mezze.toml` present in cwd. Same fast execution
 *    path as `mez dev` (JIT-on Truffle, in-process), but exits after a
 *    single run instead of starting the file watcher. No `dist/` output.
 *    App selection, as for every command:
 *      - default: first `[[app]]` entry in `Mezze.toml`
 *      - `mez exec --app foo` or `mez exec --app=foo`
 *    A bare word is never an app: `mez exec foo` says to write `--app foo`.
 *
 * 2. **Standalone script mode** (#276) — positional is a path to a
 *    `.mz` file. Runs that file directly with no project setup: entry
 *    `main`, module name derived from the file stem. Works from any
 *    directory, including with an absolute path. Skips manifest loading
 *    entirely.
 *
 * The project-mode path forwards to `DevCommand` with `--no-watch`.
 * Standalone-script mode calls `WireRunner.execOnce` directly since
 * `DevCommand` requires a `Mezze.toml`.
 *
 * #213, #276
 */
class ExecCommand {

    fun execute(args: List<String>, currentDir: File = File(System.getProperty("user.dir"))) {
        // Split user-program arguments off at `--`. Everything before is
        // mez/dev flags; everything after is forwarded verbatim into the
        // user program's `Environment.process_args`. Mirrors the conventional
        // shape of `cargo run -- foo bar`, `npm run script -- --flag`.
        val sepIdx = args.indexOf("--")
        val mezArgs = if (sepIdx >= 0) args.subList(0, sepIdx) else args
        val userArgs = if (sepIdx >= 0) args.subList(sepIdx + 1, args.size) else emptyList()

        // (`--app web` reaches here as `--app=web`: ConfigFlags joins it, so a bare word is never its value.)
        val positional = mezArgs.firstOrNull { !it.startsWith("-") }

        // Standalone-script mode: the positional is an existing .mz file, resolved against cwd. It wins over
        // project mode even inside a project — an explicit script path is an explicit intent to run that file.
        // A positional is only ever a file: an app is picked with `--app`, as for every other command.
        if (positional != null) {
            val scriptFile = resolveScript(positional, currentDir)
                ?: throw com.mezze.language.cli.config.ConfigError(listOf(notAScript(positional, mezArgs)))
            runStandalone(scriptFile, mezArgs, userArgs)
            return
        }

        // Project mode: forward to DevCommand.
        val forwarded = mezArgs + "--no-watch"

        DevCommand().execute(forwarded, currentDir, appArgs = userArgs)
    }

    /**
     * Why [arg] is not a script `mez exec` can run, headed by the command line as typed: an app's name (the
     * old `mez exec <app>`) points at `--app`; anything else, at the file it should have been, or the apps.
     */
    private fun notAScript(arg: String, mezArgs: List<String>): com.mezze.language.cli.config.ConfigProblem {
        val apps = com.mezze.language.cli.config.ActiveConfig.current?.apps.orEmpty().map { it.name.value }
        val typed = (listOf("mez", "exec") + mezArgs).joinToString(" ")
        val (message, fix) = when {
            arg in apps ->
                "`$arg` is an app: `mez exec` runs a script file, and picks an app with `--app`" to
                    "run `mez exec --app $arg`"
            arg.endsWith(".mz") ->
                "there is no file `$arg`" to
                    "check the path; it is read from the directory you run `mez exec` in"
            else ->
                "`$arg` is not a .mz file" to
                    ("run `mez exec <file.mz>` for a script, or `mez exec --app <name>` for an app" +
                        if (apps.isEmpty()) "" else " (apps: ${apps.joinToString(", ")})")
        }
        return com.mezze.language.cli.config.ConfigProblem(
            key = typed, source = com.mezze.language.cli.config.Source.Default, value = null,
            message = message, fix = fix,
        )
    }

    /** Return the file iff [arg] names an existing `.mz` file we can run
     *  as a standalone script. Absolute paths pass through unchanged;
     *  bare paths resolve against [currentDir]. */
    private fun resolveScript(arg: String, currentDir: File): File? {
        if (!arg.endsWith(".mz")) return null
        val f = if (File(arg).isAbsolute) File(arg) else File(currentDir, arg)
        return if (f.isFile) f.canonicalFile else null
    }

    private fun runStandalone(scriptFile: File, mezArgs: List<String>, userArgs: List<String>) {
        val devFlags = mezArgs.filter {
            it in DevCommand.DEV_FLAGS_BOOLEAN
                || it.startsWith("--insight=")
                || it.startsWith("--dap=")
        }
        // Synthesize project fields: file stem as module path + app name, `entry`
        // always `main` (a standalone script can't declare otherwise). For the
        // project root — where `.mez/` lives — reuse the enclosing project if the
        // script sits inside one (walk up to its Mezze.toml), so we don't scatter a
        // second `.mez/` next to the file; otherwise the script's own dir.
        val scriptParent = scriptFile.parentFile ?: File(".")
        val projectDir = ProjectRoot.discover(scriptParent) ?: scriptParent
        val stem = scriptFile.nameWithoutExtension
        val exit = WireRunner.execOnce(
            currentDir = projectDir,
            appFile = scriptFile,
            entryName = "main",
            modulePath = stem,
            appName = stem,
            devFlags = devFlags,
            appArgs = userArgs,
        )
        kotlin.system.exitProcess(exit)
    }
}
