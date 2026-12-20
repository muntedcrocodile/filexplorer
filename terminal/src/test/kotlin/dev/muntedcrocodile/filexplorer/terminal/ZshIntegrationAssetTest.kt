// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Static checks of the shipped zshrc. The end-to-end behaviour is exercised against a
 * real zsh by terminal/tools/zsh_sync_host_test.py; FX_HOST_ZSH selects a specific host binary.
 */
class ZshIntegrationAssetTest {
    private val asset = File("src/main/assets/" + ZshIntegration.ZSHRC_ASSET)
    private val text get() = asset.readText()

    @Test fun assetExistsAndUsesTheProtocolEnvFlag() {
        assertTrue(asset.isFile)
        assertTrue(text.contains("\${${ZshIntegration.SYNC_ENV}-} == 1"))
    }

    @Test fun neverInjectsIntoTheTerminal() {
        // Requests are applied from ZLE with builtin cd; nothing is pushed into the input.
        assertTrue(text.contains("zle -F -w"))
        assertTrue(text.contains("builtin cd -- \"\$target\""))
        assertTrue(text.contains("\$CONTEXT == start && -z \$BUFFER && -z \$PREBUFFER"))
        for (forbidden in listOf("print -z", "zle -U", "TIOCSTI", "sendkeys")) assertFalse(forbidden, text.contains(forbidden))
    }

    @Test fun historyIsNotPersistedByDefault() {
        assertTrue(text.contains("unset HISTFILE"))
        assertTrue(text.contains("SAVEHIST=0"))
    }

    @Test fun hostZshProtocol() {
        val zsh = System.getenv("FX_HOST_ZSH") ?: "/usr/bin/zsh"
        assumeTrue("host zsh unavailable", File(zsh).canExecute())
        val log = File.createTempFile("fx-zsh", ".log")
        val p = ProcessBuilder("python3", "tools/zsh_sync_host_test.py", "--zsh", zsh)
            .redirectErrorStream(true).redirectOutput(log).start()
        try {
            assertTrue("zsh protocol timeout", p.waitFor(150, TimeUnit.SECONDS))
            assertEquals(log.readText(), 0, p.exitValue())
        } finally {
            if (p.isAlive) p.destroyForcibly()
            log.delete()
        }
    }
}
