// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import org.junit.Assert.*
import org.junit.Assume
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CancellationException

class HighlightSessionTest {
    @Test fun failureDisablesGrammarAndResetsStateOnce() {
        var calls = 0
        var warnings = 0
        val session = HighlightSession({ _, _ -> calls++; throw ExceptionInInitializerError() }) { warnings++ }
        repeat(100) {
            val line = session.line("/*", 1)
            assertEquals(0, line.endState)
            assertTrue(line.tokens.isEmpty())
        }
        assertEquals(1, calls)
        assertEquals(1, warnings)
    }

    @Test fun fatalAndCancellationFailuresEscape() {
        for (error in listOf(OutOfMemoryError(), StackOverflowError(), CancellationException())) {
            val session = HighlightSession({ _, _ -> throw error }) { fail("Unexpected fallback") }
            assertSame(error, assertThrows(error.javaClass) { session.line("", 0) })
        }
    }

    // Android Pattern uses ICU. Run the native compiler installed on Linux build hosts via
    // Python's standard library, so an incompatible pattern fails the regular JVM suite.
    @Test fun allGrammarPatternsCompileWithIcu() {
        val script = """
            import ctypes as c, ctypes.util, sys, re
            name = ctypes.util.find_library('icui18n')
            if not name: sys.exit(77)
            try: icu = c.CDLL(name)
            except OSError: sys.exit(77)
            version = re.search(r'[0-9]+', name.split('icui18n')[-1])
            def function(name):
                if hasattr(icu, name): return getattr(icu, name)
                return getattr(icu, name + '_' + version.group())
            compile = function('uregex_open')
            compile.restype = c.c_void_p
            close = function('uregex_close')
            close.argtypes = [c.c_void_p]
            for pattern in sys.argv[1:]:
                status = c.c_int32()
                data = pattern.encode('utf-16-le' if sys.byteorder == 'little' else 'utf-16-be')
                handle = compile(data, len(data)//2, 0, None, c.byref(status))
                if status.value > 0 or not handle:
                    sys.exit(f'ICU error {status.value} compiling {pattern}')
                close(handle)
        """.trimIndent()
        val ci = System.getenv("CI").equals("true", ignoreCase = true)
        val process = try {
            ProcessBuilder(listOf("python3", "-c", script) + SyntaxPattern.entries.map { it.source })
                .redirectErrorStream(true).start()
        } catch (e: IOException) {
            if (!ci) Assume.assumeNoException("python3 is required for ICU tests", e)
            throw e
        }
        val message = process.inputStream.bufferedReader().readText()
        val result = process.waitFor()
        if (result == 77 && !ci) Assume.assumeTrue("libicui18n is missing", false)
        assertEquals(if (result == 77) "libicui18n is required on CI" else message, 0, result)
    }
}
