// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.search

import com.google.re2j.Pattern
import com.google.re2j.PatternSyntaxException
import dev.muntedcrocodile.filexplorer.editor.SearchPatternException
import dev.muntedcrocodile.filexplorer.editor.SearchTimeoutException
import java.util.BitSet

/**
 * Compiles the user's name and content patterns with RE2/J, never java.util.regex: Android runs that
 * in native code, which nothing can interrupt. RE2/J takes time linear in the text and reads it
 * through the CharSequence, so a [Guard] can stop it. Failures are [SearchPatternException]s.
 */
internal object Patterns {
    /** Most RE2/J instructions in one pattern. Each char of text costs up to one step per instruction. */
    const val MAX_PROGRAM = 4_000

    /** Upper bound on the length, and on what the repeat counts may expand to, checked before compiling. */
    private const val MAX_EXPANSION = 50_000L

    /** Most groups in one pattern. RE2/J recurses into nested ones. */
    private const val MAX_GROUPS = 500

    const val TOO_LARGE = "This pattern is too large. Use fewer groups or smaller repeat counts."
    const val NEEDS_MATCH_CASE = "This pattern can't ignore case. Turn on Match case."
    const val NEEDS_NO_FLAG = "This pattern can't ignore case. Turn on Match case and remove (?i)."

    private const val UNSUPPORTED = " (lookaround and backreferences aren't supported)"
    private val unsupported = Regex("""\(\?<?[=!]""")
    private val counted = Regex("""\{(\d+)(?:,(\d*))?\}""")
    private val ignoresCase = Regex("""\(\?[a-zA-Z-]*i""")
    private val oneWay = 0x1C80..0x1C88

    /**
     * The Unicode categories of `\w`, close to what Android's means. RE2/J's tables are from Unicode 6.0
     * (2010); chars that are newer have no category at all, so `\W` can't be a list of categories.
     */
    private val wordCategories = listOf("L", "M", "Nd", "Nl", "Pc")
    private val word = wordCategories.joinToString("") { "\\p{$it}" }

    /** The user's regex [text]. In the editor, `^` and `$` also match at each line, and it can ask for a [wholeWord]. */
    fun compile(text: String, caseSensitive: Boolean, multiline: Boolean = false, wholeWord: Boolean = false): Pattern {
        if (text.count { it == '(' } > MAX_GROUPS) throw SearchPatternException(TOO_LARGE)
        checkExpansion(text)
        val flag = ignoresCase.containsMatchIn(text)
        if (flag || !caseSensitive) checkFolding(text, if (flag) NEEDS_NO_FLAG else NEEDS_MATCH_CASE)
        val body = translate(text)
        val pattern = build(if (wholeWord) "\\b(?:$body)\\b" else body, caseSensitive, multiline)
        if (pattern.programSize() > MAX_PROGRAM) throw SearchPatternException(TOO_LARGE)
        return pattern
    }

    /**
     * [text], which [compile] accepted, followed by one more char. On the start of a longer line it
     * finds exactly the matches that end before the last char, and `$` and `\b` see that char
     * instead of a false end.
     */
    fun compileBeforeCut(text: String, caseSensitive: Boolean): Pattern {
        val inner = translate(text)
        return try { build("(?:$inner)(?s:.)", caseSensitive) } catch (_: SearchPatternException) {
            build("(?:$inner\\E)(?s:.)", caseSensitive) // an unclosed \Q
        }
    }

    /**
     * The user's regex [text] for RE2/J, whose `\w`, `\d`, `\W` and `\D` only know ASCII: here they cover
     * all letters and digits. `\s` and `\b` stay ASCII-only. Refuses what RE2/J accepts but would read
     * differently than java.util.regex.
     */
    fun translate(text: String): String {
        fun refuse(why: String): Nothing = throw SearchPatternException("Invalid pattern: $why")
        fun isOctal(at: Int) = text.getOrElse(at) { ' ' } in '0'..'7'
        val sb = StringBuilder()
        var inClass = false
        var classAt = 0 // where the current class starts in sb
        val pieces = ArrayList<String>() // what the current class has before and between its \W
        var i = 0
        while (i < text.length) {
            val from = i
            var replaced: String? = null
            when {
                !inClass && text.startsWith("\\Q", i) -> {
                    val end = text.indexOf("\\E", i + 2)
                    i = if (end < 0) text.length else end + 2
                }
                text[i] == '\\' -> {
                    i = minOf(text.length, i + 2)
                    when (text.getOrElse(from + 1) { ' ' }) {
                        'w' -> replaced = if (inClass) word else "[$word]"
                        'W' -> if (inClass) {
                            pieces += sb.substring(classAt)
                            sb.setLength(classAt)
                            replaced = ""
                        } else replaced = "[^$word]"
                        'd' -> replaced = "\\p{Nd}"
                        'D' -> replaced = "\\P{Nd}"
                        // RE2/J reads \10 as an octal char.
                        in '1'..'9' -> refuse("invalid escape sequence$UNSUPPORTED")
                        // Java reads up to three digits after the 0, RE2/J two.
                        '0' -> if (isOctal(from + 2) && text[from + 2] <= '3' && isOctal(from + 3) && isOctal(from + 4)) {
                            refuse("\\0 with three digits isn't supported")
                        }
                        'v' -> refuse("\\v isn't supported")
                        'b' -> if (!inClass && text.startsWith("{g}", i)) refuse("\\b{g} isn't supported")
                    }
                }
                !inClass && text[i] == '[' -> {
                    inClass = true
                    classAt = sb.length
                    i++
                    if (text.startsWith("^", i)) i++
                    if (text.startsWith("]", i)) i++ // a literal, as the first char
                }
                !inClass -> {
                    // Java's Unicode classes; RE2/J swaps greedy and reluctant.
                    if (text.startsWith("(?", i) && 'U' in text.substring(i + 2).takeWhile { it.isLetter() || it == '-' }) {
                        refuse("(?U) isn't supported")
                    }
                    i++
                }
                text.startsWith("&&", i) -> refuse("&& inside [ ] isn't supported")
                text[i] == '[' -> {
                    val end = if (text.startsWith("[:", i)) text.indexOf(":]", i + 2) else -1
                    if (end < 0) refuse("[ inside [ ] isn't supported. Write \\[ for the character.")
                    i = end + 2
                }
                text[i] == ']' -> {
                    inClass = false
                    i++
                    if (pieces.isNotEmpty()) {
                        pieces += sb.substring(classAt) + "]"
                        sb.setLength(classAt)
                        replaced = classWithNotWord(pieces)
                        pieces.clear()
                    }
                }
                else -> i++
            }
            if (replaced != null) sb.append(replaced) else sb.append(text, from, i)
        }
        return if (inClass) text else sb.toString() // RE2/J reports the unclosed class
    }

    /**
     * A class with a `\W` between each two [pieces]. Brackets can only hold the opposite of one category,
     * so `[a\W]` becomes `[a]|\W`, and `[^a\W]` becomes the letters except a, or the marks except a, and so on.
     * RE2/J merges these into one class. A category takes the place of `\W`, so that `[a\W-z]` gets no range.
     */
    private fun classWithNotWord(pieces: List<String>): String =
        if (pieces[0].startsWith("[^")) wordCategories.joinToString("|", "(?:", ")") { pieces.joinToString("\\P{$it}") }
        else "(?:" + pieces.joinToString("\\p{Z}") + "|[^$word])"

    /** Runs compiling or matching, both of which recurse once per nested or optional part. */
    inline fun <T> bounded(block: () -> T): T =
        try { block() } catch (_: StackOverflowError) { throw SearchPatternException(TOO_LARGE) }

    private fun build(text: String, caseSensitive: Boolean, multiline: Boolean = false): Pattern = bounded {
        val flags = (if (caseSensitive) 0 else Pattern.CASE_INSENSITIVE) or (if (multiline) Pattern.MULTILINE else 0)
        try { Pattern.compile(text, flags) } catch (e: PatternSyntaxException) {
            throw SearchPatternException("Invalid pattern: ${e.description}" + if (unsupported.containsMatchIn(text)) UNSUPPORTED else "")
        }
    }

    /**
     * RE2/J limits each count to 1000 but not their product. A count can only multiply others when it
     * follows a group, or an empty `\Q\E`, which hides that it repeats a repeat.
     */
    private fun checkExpansion(text: String) {
        var single = 1L
        var size = text.length.toLong()
        if (size > MAX_EXPANSION) throw SearchPatternException(TOO_LARGE) // compiling takes time quadratic in the length
        for (m in counted.findAll(text)) {
            // Larger counts are not repeats: RE2/J refuses them.
            val count = m.groupValues.drop(1).mapNotNull { it.toLongOrNull() }.maxOrNull()?.takeIf { it in 2..1000 } ?: continue
            val at = m.range.first
            if (text.startsWith(")", at - 1) || text.startsWith("\\E", at - 2)) size *= count else single = maxOf(single, count)
            if (size * single > MAX_EXPANSION) throw SearchPatternException(TOO_LARGE)
        }
    }

    /** [checkFolding] for plain text, where `-` and `\x` mean nothing special. */
    fun checkPlainFolding(text: String) {
        if (text.any { it.code in oneWay }) throw SearchPatternException(NEEDS_MATCH_CASE)
    }

    /**
     * Refuses a pattern that RE2/J 1.8 would never finish compiling when it ignores case. It follows
     * the case variants of every pattern letter and class range until it is back at the start, and
     * these letters have a variant that does not lead back. Lets some harmless patterns fail too, such
     * as one with these letters quoted as escapes. The smoke test checks that Android has no others.
     */
    private fun checkFolding(text: String, message: String) {
        val chars = ArrayList<Int>() // -1 for a - that may form a range
        var i = 0
        while (i < text.length) {
            val brace = if (text.startsWith("\\x{", i)) text.indexOf('}', i) else -1
            val hex = when {
                brace > 0 -> text.substring(i + 3, brace)
                text.startsWith("\\x", i) -> text.substring(i + 2, minOf(text.length, i + 4))
                else -> null
            }?.toIntOrNull(16)
            when {
                hex != null -> { chars += hex; i = if (brace > 0) brace + 1 else minOf(text.length, i + 4) }
                text[i] == '-' -> { chars += -1; i++ }
                else -> {
                    if (text[i] == '\\' && i + 1 < text.length) i++
                    val c = text.codePointAt(i)
                    chars += c
                    i += Character.charCount(c)
                }
            }
        }
        val endless = chars.any { it in oneWay } || (1 until chars.size - 1).any { k ->
            val low = if (chars[k - 1] < 0) '-'.code else chars[k - 1]
            val high = if (chars[k + 1] < 0) '-'.code else chars[k + 1]
            chars[k] < 0 && low <= oneWay.last && high >= oneWay.first
        }
        if (endless) throw SearchPatternException(message)
    }

    /**
     * A glob for whole names: `*`, `?`, `[a-z]` and `[!a-z]`. Classes follow java.util.regex rules
     * (`&&` between two sets intersects them, `[` is an error), as this search always has. Case is folded here,
     * not by RE2/J, which hangs on some letters and does not match i with İ or ı.
     */
    fun compileGlob(glob: String, caseSensitive: Boolean): Pattern = build(globToRegex(glob, caseSensitive), caseSensitive = true)

    fun globToRegex(glob: String, caseSensitive: Boolean): String {
        // What java.util.regex excludes from a dot.
        val any = "[^\\n\\r\\x{85}\\x{2028}\\x{2029}]"
        val sb = StringBuilder()
        var i = 0
        while (i < glob.length) {
            val c = glob.codePointAt(i)
            val end = if (c == '['.code) glob.indexOf(']', i + 1) else -1
            if (end > i + 1) {
                appendSet(sb, classSet(glob.substring(i + 1, end), caseSensitive))
                i = end + 1
                continue
            }
            when (c) {
                '*'.code -> sb.append(any).append('*')
                '?'.code -> sb.append(any)
                else -> appendSet(sb, BitSet().apply { addChar(c, caseSensitive) })
            }
            i += Character.charCount(c)
        }
        return sb.toString()
    }

    /** The chars matched by the inside of a [class]. */
    private fun classSet(cls: String, caseSensitive: Boolean): BitSet {
        val negated = cls[0] == '!' || cls[0] == '^'
        var i = if (negated) 1 else 0
        if (i == cls.length || '[' in cls) throw SearchPatternException("Invalid pattern: unclosed [ in [$cls]")
        var all = null as BitSet?
        var part = BitSet()
        fun closePart() {
            if (!part.isEmpty) all = all?.apply { and(part) } ?: part
            part = BitSet()
        }
        while (i < cls.length) {
            if (cls.startsWith("&&", i)) { closePart(); i += 2; continue }
            val low = cls.codePointAt(i)
            i += Character.charCount(low)
            if (cls.startsWith("-", i) && i + 1 < cls.length) {
                val high = cls.codePointAt(i + 1)
                if (high < low) throw SearchPatternException("Invalid pattern: range out of order in [$cls]")
                part.set(low, high + 1)
                if (!caseSensitive) for ((fold, chars) in folds) for (c in chars) {
                    if (fold in low..high || Character.toUpperCase(c) in low..high) part.set(c)
                }
                i += 1 + Character.charCount(high)
            } else part.addChar(low, caseSensitive)
        }
        closePart()
        val set = all ?: throw SearchPatternException("Invalid pattern: nothing to match in [$cls]")
        if (negated) set.flip(0, Character.MAX_CODE_POINT + 1)
        return set
    }

    private fun BitSet.addChar(c: Int, caseSensitive: Boolean) {
        set(c)
        if (caseSensitive) return
        set(fold(c)) // ß is not in folds: it has no capital, but ẞ has it as its lower case
        folds[fold(c)]?.forEach { set(it) }
    }

    private fun appendSet(sb: StringBuilder, set: BitSet) {
        if (set.isEmpty) { sb.append("[^\\x{0}-\\x{10ffff}]"); return }
        sb.append('[')
        var low = set.nextSetBit(0)
        while (low >= 0) {
            val next = set.nextClearBit(low)
            sb.append("\\x{").append(low.toString(16)).append('}')
            if (next - 1 > low) sb.append("-\\x{").append((next - 1).toString(16)).append('}')
            low = set.nextSetBit(next)
        }
        sb.append(']')
    }

    /** Java's case-insensitive comparison: two chars are equal when these are. */
    private fun fold(c: Int) = Character.toLowerCase(Character.toUpperCase(c))

    /** Every char that changes with case, by [fold]. No letter above U+1FFFF has one. */
    private val folds: Map<Int, List<Int>> by lazy {
        (0..0x1FFFF).filter { fold(it) != it || Character.toUpperCase(it) != it }.groupBy(::fold)
    }
}

/**
 * Time limit and Stop for the matching in one text. [checkActive] throws to stop it. Looked at
 * before and, through [Checked], inside each match.
 */
internal class Guard(private val budgetNanos: Long = Search.REGEX_BUDGET_NANOS, val checkActive: () -> Unit = {}) {
    private var spent = 0L
    private var deadline = Long.MAX_VALUE
    private var ticks = 0

    /** Only the time in here counts. */
    inline fun <T> timed(block: () -> T): T {
        val start = System.nanoTime()
        val remaining = budgetNanos - spent
        deadline = if (remaining > Long.MAX_VALUE - start) Long.MAX_VALUE else start + remaining
        try { check(); return Patterns.bounded(block) } finally { spent += System.nanoTime() - start; deadline = Long.MAX_VALUE }
    }

    private fun check() {
        checkActive()
        if (System.nanoTime() >= deadline) throw SearchTimeoutException()
    }

    /** For each char read. RE2/J may take [Patterns.MAX_PROGRAM] steps per read. */
    fun tick() { if (++ticks and 63 == 0) check() }
}

/** [text] for a matcher that [guard] can interrupt. */
internal class Checked(private val text: CharSequence, private val guard: Guard) : CharSequence by text {
    override fun get(index: Int): Char {
        guard.tick()
        return text[index]
    }
    override fun toString() = text.toString()
}
