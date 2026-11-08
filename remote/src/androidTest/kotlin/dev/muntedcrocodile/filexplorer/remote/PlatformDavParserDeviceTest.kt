package dev.muntedcrocodile.filexplorer.remote

import android.test.InstrumentationTestCase
import dev.muntedcrocodile.filexplorer.core.FailureCode

/** Compile-only here. Execute later to verify the actual Android SAX/Expat lexical handler. */
@Suppress("DEPRECATION")
class PlatformDavParserDeviceTest : InstrumentationTestCase() {
    fun testNormalNamespaceDocumentAndRefusedDoctype() {
        val valid = "<d:multistatus xmlns:d=\"DAV:\"><d:response><d:href>/a%20b</d:href><d:propstat><d:prop><d:resourcetype/></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"
        var received = 0
        DavXml.parse(valid.byteInputStream(), 4096, 10) { assertEquals("/a%20b", it.href); received++ }
        assertEquals(1, received)
        for (prefix in listOf("<!DOCTYPE x SYSTEM 'file:///never-read'>", "<!DOCTYPE x [<!ENTITY x 'expand'>]>")) {
            try { DavXml.parse((prefix + valid).byteInputStream(), 4096, 10) { fail("DTD must be refused") }; fail("DOCTYPE accepted") }
            catch (e: WebDavIoException) { assertEquals(FailureCode.IO, e.failure.code) }
        }
    }
}
