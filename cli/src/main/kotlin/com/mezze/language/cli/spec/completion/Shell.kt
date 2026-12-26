package com.mezze.language.cli.spec.completion

/**
 * A shell mez completes for: the script it sources once, how it splits the words it hands over, and how it
 * wants the candidates back. Every script asks the same way —
 * `COMPLETE=<shell> MEZ_COMPLETE_INDEX=<i> mez -- <words after mez>` — and reads one candidate a line, or
 * a [Marker] line that hands file names back to the shell.
 */
enum class Shell(val id: String) {

    ZSH("zsh") {
        override fun line(c: Candidate) = c.value.replace(":", "\\:") + if (c.help.isEmpty()) "" else ":" + c.help
        override val script = """
            #compdef mez
            # mez's tab completion for zsh. In ~/.zshrc: eval "${'$'}(COMPLETE=zsh mez)"
            _mez() {
              local -a reply plain joined
              local line
              reply=("${'$'}{(@f)${'$'}(MEZ_COMPLETE_INDEX=${'$'}((CURRENT - 2)) COMPLETE=zsh ${'$'}{words[1]} -- "${'$'}{(@)words[2,-1]}" 2>/dev/null)}")
              for line in ${'$'}reply; do
                case ${'$'}line in
                  "${Marker.FILES_MZ}") _files -g '*.mz'; return ;;
                  "${Marker.FILES}") _files; return ;;
                  "${Marker.DIRS}") _files -/; return ;;
                  # `--count=`: the value follows with no space between.
                  *=|*=:*) joined+=("${'$'}line") ;;
                  ?*) plain+=("${'$'}line") ;;
                esac
              done
              (( ${'$'}#plain )) && _describe -t mez mez plain
              (( ${'$'}#joined )) && _describe -t mez mez joined -S ''
              return 0
            }
            if (( ! ${'$'}+functions[compdef] )); then autoload -Uz compinit && compinit; fi
            compdef _mez mez
        """
    },

    BASH("bash") {
        override fun line(c: Candidate) = c.value

        /** Bash splits `--app=we` into `--app`, `=`, `we`: join them back, and answer for `we` alone. */
        override fun request(words: List<String>, index: Int): Request {
            val joined = mutableListOf<String>()
            val placeOf = IntArray(words.size)
            val withEquals = mutableSetOf<Int>()
            var i = 0
            while (i < words.size) {
                val last = joined.size - 1
                if (words[i] == "=" && last >= 0 && joined[last].startsWith("--") && last !in withEquals) {
                    joined[last] += "="
                    placeOf[i] = last
                    if (i + 1 < words.size) { joined[last] += words[i + 1]; placeOf[i + 1] = last; i++ }
                    withEquals += last
                } else {
                    placeOf[i] = joined.size
                    joined += words[i]
                }
                i++
            }
            val place = if (index < words.size) placeOf[index] else joined.size
            return Request(joined, place, afterEquals = place in withEquals)
        }

        override val script = """
            # mez's tab completion for bash. In ~/.bashrc: eval "${'$'}(COMPLETE=bash mez)"
            _mez() {
              local cur="${'$'}{COMP_WORDS[COMP_CWORD]}" IFS=${'$'}'\n' out
              [[ ${'$'}cur == "=" ]] && cur=""
              out=${'$'}(MEZ_COMPLETE_INDEX=${'$'}((COMP_CWORD - 1)) COMPLETE=bash "${'$'}{COMP_WORDS[0]}" -- "${'$'}{COMP_WORDS[@]:1}" 2>/dev/null)
              case "${'$'}out" in
                "${Marker.FILES_MZ}") COMPREPLY=(${'$'}(compgen -d -- "${'$'}cur") ${'$'}(compgen -f -X '!*.mz' -- "${'$'}cur")); return ;;
                "${Marker.FILES}") COMPREPLY=(${'$'}(compgen -f -- "${'$'}cur")); return ;;
                "${Marker.DIRS}") COMPREPLY=(${'$'}(compgen -d -- "${'$'}cur")); return ;;
              esac
              COMPREPLY=(${'$'}(compgen -W "${'$'}out" -- "${'$'}cur"))
              # `--count=`: the value follows with no space between.
              if [[ ${'$'}{#COMPREPLY[@]} -eq 1 && ${'$'}{COMPREPLY[0]} == *= ]] && type compopt >/dev/null 2>&1; then
                compopt -o nospace
              fi
            }
            complete -F _mez mez
        """
    },

    FISH("fish") {
        override fun line(c: Candidate) = c.value + if (c.help.isEmpty()) "" else "\t" + c.help
        override val script = """
            # mez's tab completion for fish. In ~/.config/fish/config.fish: COMPLETE=fish mez | source
            function __mez_complete
                set -l cur (commandline -ct)
                set -l tokens (commandline -opc) "${'$'}cur"
                set -l out (env MEZ_COMPLETE_INDEX=(math (count ${'$'}tokens) - 2) COMPLETE=fish ${'$'}tokens[1] -- ${'$'}tokens[2..-1] 2>/dev/null)
                switch "${'$'}out[1]"
                    case "${Marker.FILES_MZ}"
                        __fish_complete_suffix .mz
                    case "${Marker.FILES}"
                        __fish_complete_path "${'$'}cur"
                    case "${Marker.DIRS}"
                        __fish_complete_directories "${'$'}cur"
                    case '*'
                        printf '%s\n' ${'$'}out
                end
            end
            complete -c mez -f -a '(__mez_complete)'
        """
    };

    /** The words to complete and which one, as the shell handed them over. */
    data class Request(val words: List<String>, val index: Int, val afterEquals: Boolean = false)

    /** What the shell sources once (`eval "$(COMPLETE=zsh mez)"`). */
    protected abstract val script: String

    fun script(): String = script.trimIndent() + "\n"

    protected abstract fun line(c: Candidate): String

    open fun request(words: List<String>, index: Int): Request = Request(words, index)

    /** [answer] as the shell's script reads it: one line a candidate, or the one line naming file completion. */
    fun lines(answer: Answer, request: Request): List<String> = when (answer) {
        is Answer.Files -> listOf(if (answer.mzOnly) Marker.FILES_MZ else Marker.FILES)
        Answer.Directories -> listOf(Marker.DIRS)
        is Answer.Candidates -> answer.list.map { c ->
            line(if (request.afterEquals) c.copy(value = c.value.substringAfter('=')) else c)
        }
    }

    companion object {
        fun named(id: String): Shell? = entries.firstOrNull { it.id == id }
    }
}

/** The one line that hands completion back to the shell: file names, .mz files, or directories. */
internal object Marker {
    const val FILES_MZ = "__files__ mz"
    const val FILES = "__files__"
    const val DIRS = "__dirs__"
}
