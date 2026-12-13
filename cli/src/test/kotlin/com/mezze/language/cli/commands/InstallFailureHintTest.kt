package com.mezze.language.cli.commands

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A provider install that fails for a known reason gets a one-line answer,
 * not a bare subprocess tail — and the answer is the PROVIDER's.
 *
 * The install template belongs to the provider package, so mez cannot fix the
 * command; mez knows no language, so it cannot know what the failure means
 * either. nixpkgs' GraalPy ships without pip, so `… -m pip install …` dies "No
 * module named pip": the python provider declares that under
 * `[polyglot.provider.install_hints]`, and mez shows the remedy it declares.
 */
class InstallFailureHintTest {
    private val cmd = SyncCommand()

    /** What mezze-python 0.8 declares. */
    private val pythonHints = linkedMapOf(
        "No module named pip" to "This GraalVM's Python ships without pip (nixpkgs does this). Run `graalpy -m ensurepip` once, then `mez sync` again.",
        "No module named ensurepip" to "This Python has neither pip nor ensurepip — install a Python distribution that bundles pip.",
    )

    @Test fun `a provider's hint for the text in the failure is shown`() {
        val hint = cmd.installFailureHint("/nix/store/x/bin/graalpy: No module named pip\n", pythonHints)
        assertTrue(hint != null && hint.contains("ensurepip"), "got: $hint")
    }

    @Test fun `the first hint whose text appears wins`() {
        val hint = cmd.installFailureHint("No module named ensurepip\n", pythonHints)
        assertTrue(hint != null && hint.contains("bundles pip"), "got: $hint")
    }

    /** An unrecognised failure gets no hint — a guess is worse than the tail. */
    @Test fun `an unknown failure gets no hint`() {
        assertNull(cmd.installFailureHint("error: network unreachable", pythonHints))
    }

    /** mez itself knows no failure: without a provider's hints there is none. */
    @Test fun `with no provider hints there is no hint`() {
        assertNull(cmd.installFailureHint("No module named pip", emptyMap()))
        assertEquals("x", cmd.installFailureHint("boom happened", mapOf("boom" to "x")))
    }
}
