// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Static checks of the shipped fish startup file. terminal/tools/fish_sync_host_test.py runs it in a
 * real fish. That needs FileXplorer's patch, so there is no fallback to an installed fish:
 * FX_HOST_FISH names the folder that "build_fish.py --host" wrote.
 */
class FishIntegrationAssetTest {
    private val text = File("src/main/assets/" + FishIntegration.CONFIG_ASSET).readText()

    @Test fun neverInjectsIntoTheTerminal() {
        assertTrue("builtin cd -- \"\$_fx_target\"" in text)
        assertTrue("commandline --input-idle; or return 1" in text)
        for (forbidden in listOf("commandline -r", "commandline -i", "-f execute", "TIOCSTI")) assertFalse(forbidden, forbidden in text)
    }

    @Test fun usesTheNamesThatTheAppSets() {
        assertTrue(FishIntegration.SYNC_ENV in text)
        assertTrue(FishIntegration.REQUESTS_ENV in text)
        assertTrue(FishIntegration.ATUIN_ENV in text)
    }

    @Test fun hostFishProtocol() {
        val folder = System.getenv("FX_HOST_FISH")
        assumeTrue("FX_HOST_FISH is not set", folder != null)
        val dir = Files.createTempDirectory("fx-fish").toFile()
        try {
            runProbe(dir, 600, "python3", "tools/fish_sync_host_test.py", "--fish", "$folder/fish", *if (File("$folder/atuin").isFile) arrayOf("--atuin", "$folder/atuin") else emptyArray())
        } finally {
            check(dir.deleteRecursively())
        }
    }
}
