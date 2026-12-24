// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import org.junit.Assert.*
import org.junit.Test

class WebDavLimitsTest {
    private val header = "<multistatus xmlns=\"DAV:\">"
    private val footer = "</multistatus>"
    private val response = "<response><href>/x</href><propstat><prop><resourcetype/></prop>" +
        "<status>HTTP/1.1 200 OK</status></propstat></response>"
    private val url = "https://host/"

    @Test fun utf8AndUtf16WithOrWithoutBomAreBoundedAndFilteredBeforeSax() {
        val mutation = "<response><href>/x</href><status>HTTP/1.1 204 OK</status></response>"
        for (charset in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE)) {
            for (bom in listOf("", "\uFEFF")) {
                val encoding = if (bom.isNotEmpty() && charset != Charsets.UTF_8) "UTF-16" else charset.name()
                val declaration = "$bom<?xml version=\"1.0\" encoding=\"$encoding\"?>"
                fun xml(content: String, doctype: String = "") =
                    (declaration + doctype + header + content + footer).toByteArray(charset).inputStream()
                assertEquals("/x", WebDavXml.parseMultistatus(xml(response), url).single().serverPath)
                assertEquals(204, WebDavXml.parseMutationStatus(xml(mutation), url).single().code)
                val forbidden = "<!DOCTYPE multistatus>"
                assertThrows(IllegalArgumentException::class.java) { WebDavXml.listing(xml(response, forbidden), url) }
                assertThrows(IllegalArgumentException::class.java) {
                    WebDavXml.parseMutationStatus(xml(mutation, forbidden), url)
                }
            }
        }
    }

    @Test fun utf16ByteLimitPreservesCompletedEntriesButNeverConfirmsAMutation() {
        val mutation = "<response><href>/x</href><status>HTTP/1.1 204 OK</status></response>"
        val padding = "<!--" + "x".repeat(WebDavXml.MAX_BYTES / 2) + "-->"
        for (charset in listOf(Charsets.UTF_16LE, Charsets.UTF_16BE)) {
            fun xml(entry: String) = ("\uFEFF" + header + entry + padding + footer).byteInputStream(charset)
            val result = WebDavXml.listing(xml(response), url)
            assertFalse(result.complete)
            assertEquals("/x", result.resources.single().serverPath)
            assertThrows(IllegalArgumentException::class.java) { WebDavXml.parseMutationStatus(xml(mutation), url) }
        }
    }

    @Test fun childElementsInScalarFieldsExcludeMalformedResourcesAndMarkTheListingPartial() {
        val child = "<x xmlns='urn:other'/>"
        val bad = listOf(
            response.replace("<href>", "<href>/wrong$child"),
            response.replace("<status>", "<status>HTTP/1.1 403 Forbidden$child"),
        ) + listOf("getetag", "getcontentlength", "getlastmodified", "getcontenttype").map { field ->
            response.replace("</prop>", "<$field>wrong${child}123</$field></prop>")
        }
        for (entry in bad) {
            val xml = header + entry + response.replace("/x", "/valid") + footer
            val listing = WebDavXml.listing(xml.byteInputStream(), url)
            assertFalse(listing.complete)
            assertEquals("/valid", listing.resources.single().serverPath)
            assertThrows(IllegalArgumentException::class.java) {
                WebDavXml.parseMultistatus(xml.byteInputStream(), url, requireComplete = true)
            }
        }
    }

    @Test fun nestedHrefOrStatusCannotConfirmAMutationEvenAfterAValidResult() {
        val ok = "<response><href>/x</href><status>HTTP/1.1 204 OK</status></response>"
        for (entry in listOf(ok.replace("<href>", "<href>/wrong<child/>"),
            ok.replace("<status>", "<status>HTTP/1.1 423 Locked<child/>"))) {
            val xml = header + ok + entry + footer
            assertThrows(IllegalArgumentException::class.java) {
                WebDavXml.parseMutationStatus(xml.byteInputStream(), url)
            }
        }
    }

    @Test fun boundedEnumerationReturnsPartialAndStrictConsumersFailClosed() {
        val xml = header + response.repeat(WebDavXml.MAX_ENTRIES + 1) + footer
        val result = WebDavXml.listing(xml.byteInputStream(), url)
        assertFalse(result.complete)
        assertEquals(WebDavXml.MAX_ENTRIES, result.resources.size)
        assertThrows(IllegalArgumentException::class.java) {
            WebDavXml.parseMultistatus(xml.byteInputStream(), url, requireComplete = true)
        }
    }

    @Test fun decodedByteDepthAndFieldLimitsReportPartial() {
        for (extra in listOf("<!--" + "x".repeat(WebDavXml.MAX_BYTES) + "-->",
            "<x>".repeat(50) + "</x>".repeat(50), "<x>" + "a".repeat(20_000) + "</x>")) {
            val result = WebDavXml.listing((header + response + extra + footer).byteInputStream(), url)
            assertFalse(result.complete)
            assertEquals("/x", result.resources.single().serverPath)
        }
    }

    @Test fun truncatedXmlDoesNotPromoteAnIncompleteListingToSuccess() {
        val xml = header + response + "<response>"
        val result = WebDavXml.listing(xml.byteInputStream(), url)
        assertFalse(result.complete)
        assertEquals("/x", result.resources.single().serverPath)
        assertThrows(IllegalArgumentException::class.java) { WebDavXml.parseMultistatus(xml.byteInputStream(), url) }
    }

    @Test fun doctypeRejectedAcrossReadBoundariesEvenWithoutEntities() {
        val xml = "<!DOCTYPE multistatus>" + header + footer
        val stream = object : java.io.ByteArrayInputStream(xml.toByteArray()) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(1, len))
        }
        assertThrows(Exception::class.java) { WebDavXml.listing(stream, url) }
    }
}
