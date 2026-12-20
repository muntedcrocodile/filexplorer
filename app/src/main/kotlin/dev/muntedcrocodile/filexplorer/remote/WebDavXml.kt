// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.InputStream
import java.net.URI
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
)

data class DavStatus(val serverPath: String, val code: Int)

object WebDavXml {
    const val PROPFIND_BODY = """<?xml version="1.0" encoding="utf-8"?>
<D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/><D:getcontentlength/><D:getlastmodified/><D:getetag/><D:getcontenttype/></D:prop></D:propfind>"""

    private const val DAV = "DAV:"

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
        val doc = factory().newDocumentBuilder().parse(body)
        val root = doc.documentElement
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
            DavResource(
                serverPath = hrefToPath(href, base),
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
        val root = factory().newDocumentBuilder().parse(body).documentElement
        require(root.namespaceURI == DAV && root.localName == "multistatus")
        val base = URI(requestUrl)
        return children(root, "response").flatMap { response ->
            val code = statusCode(children(response, "status").single().textContent)
            require(code in 200..599 && code != 207 && children(response, "propstat").isEmpty())
            children(response, "href").also { require(it.isNotEmpty()) }.map {
                val href = it.textContent.trim()
                require(href.isNotEmpty())
                DavStatus(hrefToPath(href, base), code)
            }
        }.also { require(it.isNotEmpty()) }
    }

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
