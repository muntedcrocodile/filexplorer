// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.cert.CertificateFactory
import java.util.Base64

private const val MAX_IMPORT = 256 * 1024

internal fun readCredential(input: InputStream): String {
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer, 0, minOf(buffer.size, MAX_IMPORT + 1 - bytes.size()))
        if (count < 0) break
        require(bytes.size() + count <= MAX_IMPORT) { "The selected file exceeds 256 KiB" }
        bytes.write(buffer, 0, count)
    }
    return bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
}

private const val BEGIN = "-----BEGIN CERTIFICATE-----"
private const val END = "-----END CERTIFICATE-----"

internal const val CERTIFICATE_PROBLEM = "Use only PEM certificates up to 256 KiB. Do not include private keys."

/** Accept only whitespace-separated X.509 certificates, never a general PEM bundle. */
internal fun normalizeCa(text: String): String {
    require(text.length <= MAX_IMPORT)
    val factory = CertificateFactory.getInstance("X.509")
    var index = 0
    val pem = StringBuilder()
    while (index < text.length) {
        if (text[index].isWhitespace()) {
            index++
            continue
        }
        require(text.startsWith(BEGIN, index))
        index += BEGIN.length
        val end = text.indexOf(END, index)
        require(end > index)
        val der = Base64.getDecoder().decode(text.substring(index, end).filterNot(Char::isWhitespace))
        val cert = factory.generateCertificate(der.inputStream())
        require(cert.encoded.contentEquals(der))
        pem.appendLine(BEGIN)
        Base64.getEncoder().encodeToString(cert.encoded).chunked(64).forEach { pem.appendLine(it) }
        pem.appendLine(END)
        require(pem.length <= MAX_IMPORT)
        index = end + END.length
    }
    return pem.toString()
}
