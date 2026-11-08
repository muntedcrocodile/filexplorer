package dev.muntedcrocodile.filexplorer.search

import com.google.re2j.Pattern
import com.google.re2j.PatternSyntaxException
import dev.muntedcrocodile.filexplorer.core.*

internal class SearchRejected(val failure: Failure) : Exception()
internal fun reject(code: FailureCode, message: String): Nothing = throw SearchRejected(Failure(code, message))
internal fun <T> Outcome<T>.get(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> throw SearchRejected(failure) }
internal class NameMatcher(query: NameQuery) {
    private val literal: String?
    private val compiled: Pattern?
    init {
        val value = when (query) { is NameQuery.Literal -> query.value; is NameQuery.Glob -> query.value; is NameQuery.Regex -> query.value }
        require(value.length <= if (query is NameQuery.Literal) 8192 else 256)
        literal = (query as? NameQuery.Literal)?.value
        compiled = if (literal != null) null else {
            val expression = when (query) {
                is NameQuery.Glob -> glob(query.value)
                is NameQuery.Regex -> query.value.also {
                    if (it.any { c -> c == '{' || c == '}' } || "(?" in it || "\\p" in it || "\\P" in it)
                        reject(FailureCode.UNSUPPORTED, "Filename regex extensions/counting are outside the bounded dialect")
                }
                else -> error("Literal compiler state")
            }
            try { Pattern.compile(expression).also { if (it.programSize() > 1024) reject(FailureCode.UNSUPPORTED, "Filename matcher program exceeds budget") } }
            catch (e: PatternSyntaxException) { reject(FailureCode.INVALID_INPUT, "Invalid or unsupported filename pattern") }
        }
    }
    fun matches(rawName: String): Boolean = literal?.let(rawName::contains) ?: compiled!!.matcher(rawName).matches()
    private fun glob(value: String): String {
        val out = StringBuilder(); var i = 0
        while (i < value.length) {
            when (value[i]) {
                '*' -> { out.append("[\\s\\S]*"); i++ }
                '?' -> { out.append("[\\s\\S]"); i++ }
                '\\' -> {
                    i++; require(i < value.length)
                    val cp = Character.codePointAt(value, i); out.append(Pattern.quote(String(Character.toChars(cp)))); i += Character.charCount(cp)
                }
                '[' -> {
                    i++; out.append('[')
                    if (i < value.length && value[i] == '!') { out.append('^'); i++ }
                    val start = i
                    while (i < value.length && value[i] != ']') {
                        if (value[i] == '[') reject(FailureCode.UNSUPPORTED, "Nested glob character classes unsupported")
                        if (value[i] == '\\') {
                            i++; require(i < value.length)
                            val cp = Character.codePointAt(value, i); out.append("\\x{").append(cp.toString(16)).append('}'); i += Character.charCount(cp)
                        } else { if (value[i] == '^') out.append("\\^") else out.append(value[i]); i++ }
                    }
                    require(i > start && i < value.length); out.append(']'); i++
                }
                else -> { val cp = Character.codePointAt(value, i); out.append(Pattern.quote(String(Character.toChars(cp)))); i += Character.charCount(cp) }
            }
        }
        return out.toString()
    }
}

internal data class FilterResult(val matched: Boolean, val unknown: Boolean, val facts: Set<FilterFact>)
internal fun MetadataFilters.match(metadata: EntryMetadata): FilterResult {
    val checks = mutableListOf<Boolean?>(); val facts = mutableSetOf<FilterFact>()
    fun <T> check(value: Metadata<T>, predicate: (T) -> Boolean) {
        when (value) {
            is Metadata.Reported -> { facts += FilterFact.REPORTED; checks += predicate(value.value) }
            is Metadata.Synthetic -> if (synthetic == SyntheticFilter.USE_RAW_SYNTHETIC) { facts += FilterFact.SYNTHETIC_USED; checks += predicate(value.value) } else checks += null
            is Metadata.Unknown -> checks += null
        }
    }
    types?.let { allowed -> check(metadata.type) { it in allowed } }
    if (minimumBytes != null || maximumBytes != null) check(metadata.sizeBytes) { (minimumBytes == null || it >= minimumBytes) && (maximumBytes == null || it <= maximumBytes) }
    if (modifiedFrom != null || modifiedThrough != null) check(metadata.modified) { (modifiedFrom == null || it >= modifiedFrom) && (modifiedThrough == null || it <= modifiedThrough) }
    fun numeric(principal: Metadata<Principal>): Metadata<Long> = when (principal) {
        is Metadata.Reported -> principal.value.numericId?.let { Metadata.Reported(it) } ?: Metadata.Unknown(UnknownReason.UNRESOLVED)
        is Metadata.Synthetic -> principal.value.numericId?.let { Metadata.Synthetic(it, principal.explanation) } ?: Metadata.Unknown(UnknownReason.UNRESOLVED)
        is Metadata.Unknown -> principal
    }
    ownerId?.let { id -> check(numeric(metadata.owner)) { it == id } }
    groupId?.let { id -> check(numeric(metadata.group)) { it == id } }
    if (false in checks) return FilterResult(false, false, facts)
    if (null in checks) {
        if (unknown == UnknownFilter.INCLUDE_AS_UNKNOWN) facts += FilterFact.UNKNOWN_INCLUDED
        return FilterResult(unknown == UnknownFilter.INCLUDE_AS_UNKNOWN, unknown == UnknownFilter.MARK_INCOMPLETE, facts)
    }
    return FilterResult(true, false, facts)
}
