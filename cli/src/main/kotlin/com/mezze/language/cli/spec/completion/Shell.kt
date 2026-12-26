package com.mezze.language.cli.spec.completion

/**
 * A shell mez completes for: the script it sources once, how it splits the words it hands over, and how it
 * wants the candidates back. Every script asks the same way —
 * `COMPLETE=<shell> MEZ_COMPLETE_INDEX=<i> mez -- <words after mez>` — and reads one candidate a line, and
 * a [Marker] line when the shell is to add file names of its own.
 */
enum class Shell(val id: String) {

    ZSH("zsh") {
        override fun line(c: Candidate) = c.value.replace(":", "\\:") + if (c.help.isEmpty()) "" else ":" + c.help
        override val script = """
            #compdef mez
            # mez's tab completion for zsh. In ~/.zshrc: eval "${'$'}(COMPLETE=zsh mez)"
            _mez() {
              local -a reply values opts joined
              local line files
              reply=("${'$'}{(@f)${'$'}(MEZ_COMPLETE_INDEX=${'$'}((CURRENT - 2)) COMPLETE=zsh ${'$'}{words[1]} -- "${'$'}{(@)words[2,-1]}" 2>/dev/null)}")
              for line in ${'$'}reply; do
                case ${'$'}line in
                  "${Marker.FILES_MZ}") files=mz ;;
                  "${Marker.FILES}") files=any ;;
                  "${Marker.DIRS}") files=dirs ;;
                  # `--count=`: the value follows with no space between.
                  -*=|-*=:*) joined+=("${'$'}line") ;;
                  -?*) opts+=("${'$'}line") ;;
                  ?*) values+=("${'$'}line") ;;
                esac
              done
              (( ${'$'}#values )) && _describe -t values value values
              case ${'$'}files in
                mz) _files -g '*.mz' ;;
                any) _files ;;
                dirs) _files -/ ;;
              esac
              # -O: options, offered before a `-` is typed too (zsh's prefix-needed would hold them back).
              (( ${'$'}#opts )) && _describe -O option opts
              (( ${'$'}#joined )) && _describe -O option joined -S ''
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
              local cur="${'$'}{COMP_WORDS[COMP_CWORD]}" IFS=${'$'}'\n' line files=
              local -a candidates=()
              [[ ${'$'}cur == "=" ]] && cur=""
              while IFS= read -r line; do
                case "${'$'}line" in
                  "${Marker.FILES_MZ}") files=mz ;;
                  "${Marker.FILES}") files=any ;;
                  "${Marker.DIRS}") files=dirs ;;
                  ?*) candidates+=("${'$'}line") ;;
                esac
              done < <(MEZ_COMPLETE_INDEX=${'$'}((COMP_CWORD - 1)) COMPLETE=bash "${'$'}{COMP_WORDS[0]}" -- "${'$'}{COMP_WORDS[@]:1}" 2>/dev/null)
              COMPREPLY=(${'$'}(compgen -W "${'$'}{candidates[*]}" -- "${'$'}cur"))
              # Hidden directories (.mez, .build) only once a `.` is typed.
              local hidden='.*'
              [[ ${'$'}cur == .* || ${'$'}cur == */.* ]] && hidden=
              case ${'$'}files in
                mz) COMPREPLY+=(${'$'}(compgen -d -X "${'$'}hidden" -- "${'$'}cur") ${'$'}(compgen -f -X '!*.mz' -- "${'$'}cur")) ;;
                any) COMPREPLY+=(${'$'}(compgen -f -X "${'$'}hidden" -- "${'$'}cur")) ;;
                dirs) COMPREPLY+=(${'$'}(compgen -d -X "${'$'}hidden" -- "${'$'}cur")) ;;
              esac
              if type compopt >/dev/null 2>&1; then
                # File names: a `/` after a directory, names quoted as files are.
                [[ -n ${'$'}files ]] && compopt -o filenames
                # `--count=`: the value follows with no space between.
                [[ ${'$'}{#COMPREPLY[@]} -eq 1 && ${'$'}{COMPREPLY[0]} == *= ]] && compopt -o nospace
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
                set -l files
                for line in (env MEZ_COMPLETE_INDEX=(math (count ${'$'}tokens) - 2) COMPLETE=fish ${'$'}tokens[1] -- ${'$'}tokens[2..-1] 2>/dev/null)
                    switch "${'$'}line"
                        case "${Marker.FILES_MZ}"
                            set files mz
                        case "${Marker.FILES}"
                            set files any
                        case "${Marker.DIRS}"
                            set files dirs
                        case '*'
                            printf '%s\n' "${'$'}line"
                    end
                end
                switch "${'$'}files"
                    case mz
                        __fish_complete_suffix .mz
                    case any
                        __fish_complete_path "${'$'}cur"
                    case dirs
                        __fish_complete_directories "${'$'}cur"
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

    /** [answer] as the shell's script reads it: a [Marker] line when the shell adds file names, then a line a candidate. */
    fun lines(answer: Answer, request: Request): List<String> =
        listOfNotNull(answer.files?.let(Marker::of)) + answer.candidates.map { c ->
            line(if (request.afterEquals) c.copy(value = c.value.substringAfter('=')) else c)
        }

    companion object {
        fun named(id: String): Shell? = entries.firstOrNull { it.id == id }
    }
}

/** The line that asks the shell to add file names: any, `.mz` files, or directories. */
internal object Marker {
    const val FILES_MZ = "__files__ mz"
    const val FILES = "__files__"
    const val DIRS = "__dirs__"

    fun of(files: Answer.Files): String = when (files) {
        Answer.Files.MZ -> FILES_MZ
        Answer.Files.ANY -> FILES
        Answer.Files.DIRS -> DIRS
    }
}
