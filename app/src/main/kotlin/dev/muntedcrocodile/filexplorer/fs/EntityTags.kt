// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.fs

private val STRONG_TAG = Regex(""""[!#-~]*"""")

/** A well-formed strong entity tag (quotes included), or null. */
internal fun strongEntityTag(value: String?): String? =
    value?.takeIf { it.matches(STRONG_TAG) && ']' !in it }

/** The strong form of a well-formed `W/` entity tag, or null. */
internal fun weakEntityTag(value: String?): String? =
    value?.takeIf { it.startsWith("W/") }?.let { strongEntityTag(it.substring(2)) }

/** The tag value without any `W/` prefix, or null when it is not a well-formed entity tag. */
internal fun opaqueEntityTag(value: String?): String? = weakEntityTag(value) ?: strongEntityTag(value)

/**
 * ADR-0013 validator equivalence. Identical validators match. Otherwise the `W/` and strong
 * forms of one validator match only when both looks report the same known size and
 * modification time. Apache serves `W/` for a second after a change, then the strong form.
 */
internal fun sameValidator(
    etag: String?, size: Long?, modified: Long?,
    otherEtag: String?, otherSize: Long?, otherModified: Long?,
): Boolean = etag == otherEtag ||
    (size != null && modified != null && size == otherSize && modified == otherModified &&
        opaqueEntityTag(etag) != null && opaqueEntityTag(etag) == opaqueEntityTag(otherEtag))

/** [sameValidator] for two entries. */
internal fun sameValidator(a: Entry, b: Entry) = sameValidator(a.etag, a.size, a.modified, b.etag, b.size, b.modified)

/** The same for folders. They have no size, so there the same modification time is enough. */
internal fun sameFolderValidator(a: Entry, b: Entry) = a.type == EntryType.DIRECTORY && b.type == EntryType.DIRECTORY &&
    a.modified != null && a.modified == b.modified &&
    opaqueEntityTag(a.etag) != null && opaqueEntityTag(a.etag) == opaqueEntityTag(b.etag)
