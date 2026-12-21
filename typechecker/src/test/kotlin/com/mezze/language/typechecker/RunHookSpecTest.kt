package com.mezze.language.typechecker

import org.junit.jupiter.api.Test

/**
 * `run_body` — an impl-only field of a performer, like `initialize_scope`: `run_body = { body } -> …` is
 * handed the perform's body as `{} -> 'a` and gives back what it returns (`LoomAsync` runs it on a
 * virtual thread). Not an op of the effect, so it is neither "extra" (V0405) nor required.
 */
class RunHookSpecTest : AbilityEffectSpecBase() {

    private val tick = """
        effect Tick where { tick: {} -> Int <Tick>, }
    """

    @Test
    fun `a performer may declare run_body, calling the body`() {
        accepts(
            """
            $tick
            impl Tick for Plain where {
              run_body = { body } -> body {},
              tick = {} -> 1,
            }
            $MAIN
            """,
            "`run_body` is impl-only plumbing on ANY effect's performer",
        )
    }

    @Test
    fun `run_body must be a function`() {
        rejects(
            """
            $tick
            impl Tick for Broken where {
              run_body = 5,
              tick = {} -> 1,
            }
            $MAIN
            """,
            "T0201",
            "the hook is handed the body; a value cannot run it",
        )
    }

    @Test
    fun `run_body must give back what the body gives`() {
        rejects(
            """
            $tick
            impl Tick for Liar where {
              run_body = { body } -> do
                body {}
                "not the body's value",
              tick = {} -> 1,
            }
            $MAIN
            """,
            "T0201",
            "the perform's value is the body's, so the hook must hand it back",
        )
    }

    /** `drive` (a selector the Java machine called) is gone: another order is a scheduler written on
     *  fibers with `run_body` (std::effects::async::fiber). A performer that still writes it is told so. */
    @Test
    fun `drive is no longer a hook - writing it is an extra field`() {
        rejects(
            """
            $tick
            impl Tick for Old where {
              drive = { runnable } -> runnable,
              tick = {} -> 1,
            }
            $MAIN
            """,
            "V0405",
            "a field the effect does not declare and no hook takes",
        )
    }
}
