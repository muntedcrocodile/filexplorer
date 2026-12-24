// SPDX-License-Identifier: AGPL-3.0-or-later
package org.apache.commons.compress.archivers.sevenz

import java.io.InputStream

/** Narrow bridge to the pinned Commons Compress codec registry. Decode a bounded encoded
 * header with the same codecs and password format as SevenZFile, before it allocates entries.
 */
internal fun decodeHeaderStream(
    input: InputStream, method: ByteArray, properties: ByteArray, size: Long, password: ByteArray?, memoryKiB: Int,
): InputStream = Coders.addDecoder("archive header", input, size, Coder(method, 1, 1, properties), password, memoryKiB)
