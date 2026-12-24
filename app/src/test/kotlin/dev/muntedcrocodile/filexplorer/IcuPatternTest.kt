// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer

import dev.muntedcrocodile.filexplorer.editor.SyntaxPattern
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test

/**
 * Android's Pattern uses ICU, which rejects some patterns that the desktop JDK accepts. Runs the
 * native compiler installed on Linux build hosts via Python's standard library, so an incompatible
 * pattern fails the regular JVM suite.
 */
internal fun assertCompileWithIcu(patterns: Collection<String>) {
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
        ProcessBuilder(listOf("python3", "-c", script) + patterns)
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

class IcuPatternTest {
    /** Every pattern written in the main sources. */
    private val listed = File("src/androidTest/assets/fixed-patterns.txt").readLines()

    @Test fun fixedPatternsCompileWithIcu() = assertCompileWithIcu(listed)

    /** Keeps the list complete by reading the pattern literals out of the main sources. */
    @Test fun listMatchesTheSources() {
        val call = Regex("""\b(?:Regex|Pattern\.compile|toRegex|toPattern)\(\s*""")
        // These take a regex in Java; Kotlin's own versions take plain text or a Regex.
        val javaCall = Regex("""\.(?:replaceAll|replaceFirst|matches|split)\(\s*""")
        val raw = Regex("\"\"\"(.*?)\"\"\"(?!\")", RegexOption.DOT_MATCHES_ALL)
        val plain = Regex("\"((?:[^\"\\\\$]|\\\\.)*)\"")
        val found = sortedSetOf<String>()
        val built = sortedSetOf<String>()
        for (root in listOf("src/main", "../terminal/src/main")) {
            assertTrue(root, File(root).isDirectory)
            for (file in File(root).walk().filter { it.extension in setOf("kt", "java") }) {
                val source = file.readText()
                for (match in call.findAll(source) + if (file.extension == "java") javaCall.findAll(source) else emptySequence()) {
                    val at = match.range.last + 1
                    val literal = raw.matchAt(source, at) ?: plain.matchAt(source, at)
                    val whole = literal != null && source.substring(literal.range.last + 1).trimStart().first() in "),"
                    // \r, \n and \u001B mean the same to the regex compiler, and keep each pattern on one line.
                    if (whole && literal!!.value.startsWith("\"\"\"")) found += literal.groupValues[1]
                    else if (whole) found += literal!!.groupValues[1].replace(Regex("""\\(["$\\])"""), "$1")
                    else built += "${file.name}: " + source.substring(at).takeWhile { it !in ",)\n" }
                }
            }
        }
        // Not one literal: the grammars, covered below, and the user's own, which RE2/J runs.
        assertEquals(setOf("Patterns.kt: text", "Syntax.kt: source", "TextSearch.kt: body"), built)
        found += SyntaxPattern.entries.map { it.source }
        assertEquals(found.joinToString("\n"), listed.sorted().joinToString("\n"))
    }
}
