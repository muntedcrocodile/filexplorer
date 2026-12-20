// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import org.xml.sax.helpers.DefaultHandler
import java.io.EOFException
import java.io.IOException
import java.io.InputStreamReader
import java.io.InputStream
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.xml.parsers.SAXParserFactory

/** One `<D:response>` of a PROPFIND multistatus with a successful propstat. */
data class DavResource(
    /** Decoded absolute server path of the resource, without a trailing slash (except "/"). */
    val serverPath: String,
    val collection: Boolean,
    val size: Long?,
    val modified: Long?,
    val etag: String?,
    val contentType: String?,
)

data class DavStatus(val serverPath: String, val code: Int)

object WebDavXml {
    const val PROPFIND_BODY = """<?xml version="1.0" encoding="utf-8"?>
<D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/><D:getcontentlength/><D:getlastmodified/><D:getetag/><D:getcontenttype/></D:prop></D:propfind>"""

    private const val DAV = "DAV:"

    internal const val MAX_BYTES = 4 * 1024 * 1024
    internal const val MAX_ENTRIES = 10_000
    private const val MAX_DEPTH = 48
    private const val MAX_TEXT = 16_384
    private class Limit : IOException("WebDAV listing limit exceeded")

    /**
     * Force a single strict UTF-8 decoder. Reject declarations *before* SAX sees them,
     * even when Android doesn't implement Xerces' disallow-doctype-decl feature.
     */
    private class SafeXml(input: InputStream) : InputStream() {
        private val source = input
        private var remaining = MAX_BYTES
        private val forbidden = "<!DOCTYPE".toByteArray()
        private var matched = 0
        private val one = ByteArray(1)

        override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            val count = source.read(bytes, offset, minOf(length, remaining + 1))
            if (count <= 0) return count
            if (count > remaining) throw Limit()
            remaining -= count
            for (i in offset until offset + count) {
                val b = bytes[i]
                require(b != 0.toByte())
                matched = when (b) {
                    forbidden[matched] -> matched + 1
                    forbidden[0] -> 1
                    else -> 0
                }
                require(matched != forbidden.size) { "WebDAV document types are forbidden" }
            }
            return count
        }
    }

    internal data class Result(val resources: List<DavResource>, val complete: Boolean)

    private class Handler(val base: URI, val mutation: Boolean) : DefaultHandler() {
        val resources = ArrayList<DavResource>()
        val statuses = ArrayList<DavStatus>()
        var complete = true
        var truncated = false
        private val path = ArrayList<String>()
        private val text = StringBuilder()
        private val hrefs = ArrayList<String>()
        private val props = mutableMapOf<String, String>()
        private val group = mutableMapOf<String, String>()
        private var status: Int? = null
        private var propStatus: Int? = null
        private var hasPropstat = false
        private var responses = 0
        private var links = 0
        private var collection = false
        private val fields = setOf("resourcetype", "getlastmodified", "getcontentlength", "getetag", "getcontenttype")

        override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
            throw SAXException("External entities are forbidden")
        override fun skippedEntity(name: String) = throw SAXException("Unresolved entity")

        override fun startElement(uri: String, local: String, q: String, attributes: Attributes) {
            if (path.size >= MAX_DEPTH) throw Limit()
            path.add(if (uri == DAV) local else "")
            text.setLength(0)
            when (path.size) {
                1 -> require(path[0] == "multistatus")
                2 -> if (path[1] == "response") {
                    if (++responses > MAX_ENTRIES) throw Limit()
                    hrefs.clear()
                    props.clear()
                    status = null
                    hasPropstat = false
                }
                3 -> if (path[2] == "propstat") {
                    group.clear()
                    propStatus = null
                    hasPropstat = true
                }
                5 -> collection = false
                6 -> if (path[4] == "resourcetype" && path[5] == "collection") collection = true
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (text.length + length > MAX_TEXT) throw Limit()
            text.append(ch, start, length)
        }

        override fun endElement(uri: String, local: String, q: String) {
            val name = path.removeAt(path.lastIndex)
            val value = text.toString().trim()
            text.setLength(0)
            if (path.size == 1 && name == "response") finishResponse()
            if (path.getOrNull(1) != "response") return
            when (path.size) {
                2 -> when (name) {
                    "href" -> {
                        if (++links > MAX_ENTRIES) throw Limit()
                        hrefs.add(value)
                    }
                    "status" -> { require(status == null); status = statusCode(value) }
                    "propstat" -> if (propStatus in 200..299) {
                        group.forEach { (key, v) -> props.putIfAbsent(key, v) }
                    }
                }
                3 -> if (path[2] == "propstat" && name == "status") {
                    require(propStatus == null)
                    propStatus = statusCode(value)
                }
                4 -> if (path[2] == "propstat" && path[3] == "prop" && name in fields) {
                    group[name] = if (name == "resourcetype") collection.toString() else value
                }
            }
        }

        private fun finishResponse() {
            if (mutation) {
                val code = requireNotNull(status)
                require(code in 200..599 && code != 207 && !hasPropstat && hrefs.isNotEmpty())
                for (href in hrefs) {
                    require(href.isNotEmpty())
                    statuses.add(DavStatus(hrefToPath(href, base), code))
                }
                return
            }
            val href = hrefs.singleOrNull()
            if (href.isNullOrEmpty() || status != null || "resourcetype" !in props) {
                complete = false
                return
            }
            resources.add(DavResource(hrefToPath(href, base), props["resourcetype"].toBoolean(),
                props["getcontentlength"]?.toLongOrNull(), props["getlastmodified"]?.let(::parseHttpDate),
                props["getetag"]?.ifEmpty { null }, props["getcontenttype"]?.ifEmpty { null }))
        }
    }

    private fun parse(body: InputStream, url: String, mutation: Boolean): Handler {
        val handler = Handler(URI(url), mutation)
        val parser = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser()
        val input = InputSource(InputStreamReader(SafeXml(body), Charsets.UTF_8.newDecoder()))
        try {
            parser.parse(input, handler)
        } catch (e: Exception) {
            val interrupted = (e is EOFException || e is SAXParseException) && handler.resources.isNotEmpty()
            if (mutation || (e !is Limit && !interrupted)) throw e
            handler.complete = false
            handler.truncated = true
        }
        return handler
    }

    internal fun listing(body: InputStream, requestUrl: String): Result {
        val h = parse(body, requestUrl, false)
        return Result(h.resources, h.complete)
    }

    fun parseMultistatus(body: InputStream, requestUrl: String, requireComplete: Boolean = false): List<DavResource> {
        // The legacy list-only API cannot report truncation, so fail closed.
        val result = parse(body, requestUrl, false)
        require(!result.truncated && (!requireComplete || result.complete)) { "Incomplete WebDAV response" }
        return result.resources
    }

    fun parseMutationStatus(body: InputStream, requestUrl: String): List<DavStatus> =
        parse(body, requestUrl, true).statuses.also { require(it.isNotEmpty()) }

    private fun statusCode(statusLine: String): Int =
        Regex("""HTTP/\d+(?:\.\d+)?\s+(\d{3})(?:\s+.*)?""").matchEntire(statusLine.trim())
            ?.groupValues?.get(1)?.toIntOrNull() ?: 0

    /** Resolves an href (absolute URL or path, percent-encoded) to a decoded server path. */
    fun hrefToPath(href: String, base: URI): String {
        val resolved = base.resolve(URI(encodeLoose(href)))
        fun port(uri: URI) = if (uri.port == -1 && uri.scheme.equals("https", true)) 443 else uri.port
        require(resolved.scheme.equals(base.scheme, true) && resolved.host.equals(base.host, true) &&
            port(resolved) == port(base) && resolved.userInfo == null && resolved.query == null && resolved.fragment == null)
        require(!resolved.rawPath.contains("%2f", ignoreCase = true))
        val decoded = resolved.path ?: "/"
        require(decoded.split('/').none { it == "." || it == ".." })
        return trimSlash(decoded)
    }

    /** Some servers send unencoded spaces or other characters in hrefs; encode only what URI rejects. */
    private fun encodeLoose(href: String): String {
        val sb = StringBuilder()
        for (ch in href) {
            when {
                ch == ' ' -> sb.append("%20")
                ch.code < 0x20 || ch.code == 0x7f -> sb.append("%%%02X".format(ch.code))
                ch in "\"<>\\^`{|}" -> sb.append("%%%02X".format(ch.code))
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun trimSlash(p: String): String = if (p.length > 1) p.trimEnd('/').ifEmpty { "/" } else "/"

    private val dateFormats = listOf("EEE, dd MMM yyyy HH:mm:ss zzz", "EEEE, dd-MMM-yy HH:mm:ss zzz", "EEE MMM d HH:mm:ss yyyy", "yyyy-MM-dd'T'HH:mm:ss'Z'")

    fun parseHttpDate(s: String): Long? {
        for (f in dateFormats) {
            val fmt = SimpleDateFormat(f, Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT"); isLenient = false }
            runCatching { return fmt.parse(s)!!.time }
        }
        return null
    }
}
