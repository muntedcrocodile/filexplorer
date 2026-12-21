// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.InputStream
import java.net.URI
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.xml.parsers.DocumentBuilderFactory

/** One `<D:response>` of a PROPFIND multistatus with a successful propstat. */
data class DavResource(
    /** Decoded absolute server path of the resource, without a trailing slash (except "/"). */
    val serverPath: String,
    val collection: Boolean,
    val size: Long?,
    val modified: Long?,
    val etag: String?,
    val contentType: String?,
    val encodedPath: String,
)

data class DavStatus(val serverPath: String, val code: Int, val encodedPath: String = serverPath)

object WebDavXml {
    const val PROPFIND_BODY = """<?xml version="1.0" encoding="utf-8"?>
<D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/><D:getcontentlength/><D:getlastmodified/><D:getetag/><D:getcontenttype/></D:prop></D:propfind>"""

    private const val DAV = "DAV:"
    internal const val MAX_BYTES = 4 * 1024 * 1024

    // Android may reject the DOM factory's feature switches. Decode once before
    // parsing so no alternate XML encoding can bypass the declaration check.
    private fun parse(body: InputStream): Element {
        val bytes = body.readNBytes(MAX_BYTES + 1)
        require(bytes.size in 2..MAX_BYTES)
        val encoding = when {
            bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte() -> Charsets.UTF_16BE
            bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte() -> Charsets.UTF_16LE
            bytes[0] == 0.toByte() -> Charsets.UTF_16BE
            bytes[1] == 0.toByte() -> Charsets.UTF_16LE
            else -> Charsets.UTF_8
        }
        val xml = encoding.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
        require('\u0000' !in xml && !xml.contains("<!DOCTYPE", true) && !xml.contains("<!ENTITY", true))
        checkDepth(xml)
        return try {
            factory().newDocumentBuilder().parse(InputSource(xml.reader())).documentElement
        } catch (overflow: StackOverflowError) {
            throw java.io.IOException("WebDAV XML exceeded parser stack", overflow)
        }
    }

    /** Bound recursion before entering the Android DOM builder. Skip only complete XML constructs. */
    private fun checkDepth(xml: String) {
        var i = 0
        var depth = 0
        while (i < xml.length) {
            val start = xml.indexOf('<', i)
            if (start < 0) break
            val terminator = when {
                xml.startsWith("<!--", start) -> "-->"
                xml.startsWith("<![CDATA[", start) -> "]]>"
                xml.startsWith("<?", start) -> "?>"
                else -> null
            }
            if (terminator != null) {
                val end = xml.indexOf(terminator, start + 2)
                require(end >= 0)
                i = end + terminator.length
                continue
            }
            val closing = xml.startsWith("</", start)
            require(!xml.startsWith("<!", start))
            var quote: Char? = null
            i = start + 1
            while (i < xml.length) {
                val c = xml[i]
                require(c != '<')
                if (quote != null) {
                    if (quote == c) quote = null
                } else if (c == '>') break
                else if (c == '"' || c == '\'') quote = c
                i++
            }
            require(i < xml.length)
            if (closing) require(--depth >= 0)
            else {
                require(++depth <= 64) { "WebDAV XML nesting exceeds 64 elements" }
                if (xml[i - 1] == '/') depth--
            }
            i++
        }
        require(depth == 0)
    }

    private fun factory(): DocumentBuilderFactory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        isExpandEntityReferences = false
        runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
    }

    private fun children(e: Element, local: String): List<Element> {
        val out = ArrayList<Element>()
        var n: Node? = e.firstChild
        while (n != null) {
            if (n is Element && n.namespaceURI == DAV && (n.localName ?: n.nodeName.substringAfter(':')) == local) out.add(n)
            n = n.nextSibling
        }
        return out
    }

    private fun child(e: Element, local: String) = children(e, local).firstOrNull()

    /** Parses a 207 Multi-Status body. [requestUrl] resolves relative hrefs. */
    fun parseMultistatus(body: InputStream, requestUrl: String, requireComplete: Boolean = false): List<DavResource> {
        val root = parse(body)
        require(root.namespaceURI == DAV && root.localName == "multistatus")
        val base = URI(requestUrl)
        return children(root, "response").mapNotNull { resp ->
            val href = children(resp, "href").singleOrNull()?.textContent?.trim()
            val props = children(resp, "propstat").mapNotNull { ps ->
                val status = statusCode(child(ps, "status")?.textContent.orEmpty())
                if (status in 200..299) child(ps, "prop") else null
            }
            // A failure response must not be mistaken for evidence of an empty collection.
            if (href.isNullOrEmpty() || props.isEmpty() || child(resp, "status") != null) {
                require(!requireComplete) { "Incomplete WebDAV response" }
                return@mapNotNull null
            }
            fun property(name: String) = props.firstNotNullOfOrNull { child(it, name) }
            val type = property("resourcetype") ?: throw IllegalArgumentException("Missing WebDAV resource type")
            val collection = child(type, "collection") != null
            val resolved = resolveHref(href, base)
            DavResource(
                serverPath = trimSlash(resolved.path),
                encodedPath = resolved.rawPath,
                collection = collection,
                size = property("getcontentlength")?.textContent?.trim()?.toLongOrNull(),
                modified = property("getlastmodified")?.textContent?.trim()?.let(::parseHttpDate),
                etag = property("getetag")?.textContent?.trim()?.takeIf { it.isNotEmpty() },
                contentType = property("getcontenttype")?.textContent?.trim()?.takeIf { it.isNotEmpty() },
            )
        }
    }

    /** Mutations use response/status, distinct from the property-level successes of PROPFIND. */
    fun parseMutationStatus(body: InputStream, requestUrl: String): List<DavStatus> {
        val root = parse(body)
        require(root.namespaceURI == DAV && root.localName == "multistatus")
        val base = URI(requestUrl)
        return children(root, "response").flatMap { response ->
            val code = statusCode(children(response, "status").single().textContent)
            require(code in 200..599 && code != 207 && children(response, "propstat").isEmpty())
            children(response, "href").also { require(it.isNotEmpty()) }.map {
                val href = it.textContent.trim()
                require(href.isNotEmpty())
                val resolved = resolveHref(href, base)
                DavStatus(trimSlash(resolved.path), code, resolved.rawPath)
            }
        }.also { require(it.isNotEmpty()) }
    }

    private fun statusCode(statusLine: String): Int =
        Regex("""HTTP/\d+(?:\.\d+)?\s+(\d{3})(?:\s+.*)?""").matchEntire(statusLine.trim())
            ?.groupValues?.get(1)?.toIntOrNull() ?: 0

    /** Resolves an href (absolute URL or path, percent-encoded) to a decoded server path. */
    fun hrefToPath(href: String, base: URI): String = trimSlash(resolveHref(href, base).path)

    private fun resolveHref(href: String, base: URI): URI {
        val resolved = URI(base.resolve(URI(encodeLoose(href))).toASCIIString())
        fun port(uri: URI) = if (uri.port == -1 && uri.scheme.equals("https", true)) 443 else uri.port
        require(resolved.scheme.equals(base.scheme, true) && resolved.host.equals(base.host, true) &&
            port(resolved) == port(base) && resolved.userInfo == null && resolved.query == null && resolved.fragment == null)
        require(!resolved.rawPath.contains("%2f", ignoreCase = true))
        val decoded = resolved.path ?: "/"
        require(decoded.split('/').none { it == "." || it == ".." })
        return resolved
    }

    private val escape = Regex("%[0-9A-Fa-f]{2}")
    private const val UNRESERVED = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-._~"

    /** Decoding reserved octets can change URI identity, even on the same origin. */
    fun samePath(a: String, b: String, collection: Boolean): Boolean {
        fun canonical(path: String): String {
            val raw = if (collection) path.removeSuffix("/") else path
            return escape.replace(raw) {
                val ch = it.value.substring(1).toInt(16).toChar()
                if (ch in UNRESERVED) ch.toString() else it.value.uppercase(Locale.ROOT)
            }
        }
        return canonical(a) == canonical(b)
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
