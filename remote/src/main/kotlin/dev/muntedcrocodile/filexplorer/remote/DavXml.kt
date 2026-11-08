package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import org.xml.sax.*
import org.xml.sax.ext.DefaultHandler2
import java.io.FilterInputStream
import java.io.InputStream
import javax.xml.parsers.SAXParserFactory

internal data class DavProperty(val text: String, val collection: Boolean = false, val idHrefs: Int = 0)
internal data class DavResponse(val href: String, val status: Int?, val properties: Map<String, DavProperty>)

/** SAX parser with no DTD/entity resolver access, bounded input/tree/text, response-at-a-time delivery. */
internal object DavXml {
    private const val DAV = "DAV:"
    private data class Name(val uri: String, val local: String)
    private val wanted = setOf("resourcetype", "getcontentlength", "getlastmodified", "getetag", "creationdate", "resource-id")
    private fun invalid(): Nothing = davReject(FailureCode.IO, "Malformed or unsafe DAV multistatus XML")
    internal fun status(text: String): Int {
        val match = Regex("HTTP/1\\.[01] ([1-5][0-9]{2})(?: .*)?").matchEntire(text.trim()) ?: invalid()
        return match.groupValues[1].toInt()
    }
    fun parse(input: InputStream, maxBytes: Long, maxResponses: Int, emit: (DavResponse) -> Unit) {
        var read = 0L
        val bounded = object : FilterInputStream(input) {
            override fun read(): Int = super.read().also { if (it >= 0 && ++read > maxBytes) invalid() }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                return `in`.read(b, off, minOf(len.toLong(), maxBytes - read + 1).coerceAtLeast(1).toInt())
                    .also { if (it > 0) { read += it; if (read > maxBytes) invalid() } }
            }
            override fun skip(n: Long): Long { invalid() }
        }
        val handler = object : DefaultHandler2() {
            private val path = ArrayList<Name>()
            private var count = 0
            private var href: String? = null
            private var responseStatus: Int? = null
            private var properties = linkedMapOf<String, DavProperty>()
            private var group: MutableMap<String, DavProperty>? = null
            private var groupStatus: Int? = null
            private var property: String? = null
            private var collection = false
            private var idHrefs = 0
            private val text = StringBuilder()
            private var field: String? = null
            private var rootSeen = false
            private var ended = false
            override fun startDTD(name: String?, publicId: String?, systemId: String?) { invalid() }
            override fun resolveEntity(publicId: String?, systemId: String?): InputSource { invalid() }
            override fun resolveEntity(name: String?, publicId: String?, baseURI: String?, systemId: String?): InputSource { invalid() }
            override fun skippedEntity(name: String?) { invalid() }
            override fun startEntity(name: String?) { if (name !in setOf("amp", "lt", "gt", "apos", "quot")) invalid() }
            override fun error(e: SAXParseException?) { invalid() }
            override fun fatalError(e: SAXParseException?) { invalid() }
            override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
                if (ended || path.size >= 40 || attributes.length > 64) invalid()
                path.add(Name(uri, localName))
                if (path.size == 1) {
                    if (rootSeen || path[0] != Name(DAV, "multistatus")) invalid()
                    rootSeen = true
                }
                if (uri == DAV && localName == "response") {
                    if (path.size != 2 || ++count > maxResponses) invalid()
                    href = null; responseStatus = null; properties = linkedMapOf()
                }
                if (path.size == 3 && uri == DAV && path[1].local == "response") when (localName) {
                    "href" -> { if (href != null) invalid(); field = "href"; text.setLength(0) }
                    "status" -> { if (responseStatus != null) invalid(); field = "response-status"; text.setLength(0) }
                    "propstat" -> { if (group != null) invalid(); group = linkedMapOf(); groupStatus = null }
                }
                if (path.size == 4 && uri == DAV && localName == "status" && path[2] == Name(DAV, "propstat")) {
                    if (groupStatus != null) invalid()
                    field = "group-status"; text.setLength(0)
                }
                if (path.size == 5 && path[2] == Name(DAV, "propstat") && path[3] == Name(DAV, "prop") && uri == DAV && localName in wanted) {
                    if (group?.containsKey(localName) != false) invalid()
                    property = localName; field = "property"; text.setLength(0); collection = false; idHrefs = 0
                }
                if (path.size == 6 && uri == DAV) {
                    if (property == "resourcetype" && localName == "collection") collection = true
                    if (property == "resource-id" && localName == "href") idHrefs++
                }
                if (field in setOf("href", "response-status", "group-status") && path.size > if (field == "group-status") 4 else 3) invalid()
            }
            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (field != null) {
                    if (text.length + length > 65536) invalid()
                    text.append(ch, start, length)
                }
            }
            override fun endElement(uri: String, localName: String, qName: String) {
                if (path.lastOrNull() != Name(uri, localName)) invalid()
                if (path.size == 3 && uri == DAV) when (field) {
                    "href" -> { href = text.toString(); field = null }
                    "response-status" -> { responseStatus = status(text.toString()); field = null }
                }
                if (path.size == 4 && field == "group-status") { groupStatus = status(text.toString()); field = null }
                if (path.size == 5 && property != null) {
                    group!![property!!] = DavProperty(text.toString().trim(), collection, idHrefs)
                    property = null; field = null
                }
                if (path.size == 3 && path.last() == Name(DAV, "propstat")) {
                    val code = groupStatus ?: invalid()
                    if (code in 200..299) group!!.forEach { (key, value) ->
                        if (key == "resource-id" && value.idHrefs != 1) invalid()
                        if (properties.containsKey(key) && properties[key] != value) invalid()
                        properties[key] = value
                    }
                    group = null; groupStatus = null
                }
                if (path.size == 2 && path.last() == Name(DAV, "response")) {
                    if (group != null) invalid()
                    emit(DavResponse(href ?: invalid(), responseStatus, properties.toMap()))
                }
                if (path.size == 1) ended = true
                path.removeAt(path.lastIndex)
            }
            override fun endDocument() { if (!rootSeen || !ended || path.isNotEmpty()) invalid() }
        }
        val reader = SAXParserFactory.newInstance().apply { isNamespaceAware = true; isValidating = false }.newSAXParser().xmlReader
        // These SAX features are mandatory and supported by Android's ExpatReader as false.
        reader.setFeature("http://xml.org/sax/features/external-general-entities", false)
        reader.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        // Expat doesn't recognize Xerces' feature. Mandatory lexical startDTD rejection provides
        // the same fail-closed policy there, before any internal subset/entity expansion.
        try { reader.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        catch (_: SAXNotRecognizedException) { }
        catch (_: SAXNotSupportedException) { }
        reader.setProperty("http://xml.org/sax/properties/lexical-handler", handler)
        reader.contentHandler = handler; reader.entityResolver = handler; reader.dtdHandler = handler; reader.errorHandler = handler
        try { reader.parse(InputSource(bounded)) }
        catch (e: WebDavIoException) { throw e }
        catch (_: SAXException) { invalid() }
    }
}
