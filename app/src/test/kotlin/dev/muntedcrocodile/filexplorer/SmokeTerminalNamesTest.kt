// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer

import dev.muntedcrocodile.filexplorer.terminal.TerminalView
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class SmokeTerminalNamesTest {
    /** The smoke test uses these names only when it fails, so nothing else would notice a rename. */
    @Test fun aFailedSmokeTestCanReadTheTerminal() {
        val rules = File("src/smoke/proguard-rules.pro").readText()
        val smoke = File("src/androidTest/java/dev/muntedcrocodile/filexplorer/MinifiedSmokeTest.java").readText()
        var type: Class<*> = TerminalView::class.java
        for (getter in listOf("getSession", "getEmulator", "getScreen", "getTranscriptText")) {
            assertTrue(getter, "\"$getter\"" in smoke)
            assertTrue(getter, rules.lines().any { " class ${type.name} {" in it && " $getter();" in it })
            type = type.getMethod(getter).returnType
        }
        assertEquals(String::class.java, type)
        // It finds the view by its description.
        val view = File("../terminal/src/main/kotlin/dev/muntedcrocodile/filexplorer/terminal/TerminalView.kt").readText()
        assertTrue("contentDescription = \"Terminal\"" in view)
        assertTrue("\"Terminal\".contentEquals(String.valueOf(view.getContentDescription()))" in smoke)
    }
}
