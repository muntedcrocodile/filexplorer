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
    fun parseMultistatus(body: InputStream, requestUrl: String): List<DavResource> {
        val doc = factory().newDocumentBuilder().parse(body)
        val root = doc.documentElement ?: return emptyList()
        val base = URI(requestUrl)
        return children(root, "response").mapNotNull { resp ->
            val href = child(resp, "href")?.textContent?.trim() ?: return@mapNotNull null
            var props: Element? = null
            for (ps in children(resp, "propstat")) {
                val status = child(ps, "status")?.textContent ?: ""
                if (statusCode(status) in 200..299) { props = child(ps, "prop"); break }
            }
            val p = props ?: return@mapNotNull null
            val collection = child(p, "resourcetype")?.let { child(it, "collection") != null } ?: false
            DavResource(
                serverPath = hrefToPath(href, base),
                collection = collection,
                size = child(p, "getcontentlength")?.textContent?.trim()?.toLongOrNull(),
                modified = child(p, "getlastmodified")?.textContent?.trim()?.let(::parseHttpDate),
                etag = child(p, "getetag")?.textContent?.trim()?.takeIf { it.isNotEmpty() },
                contentType = child(p, "getcontenttype")?.textContent?.trim()?.takeIf { it.isNotEmpty() },
            )
        }
    }

    private fun statusCode(statusLine: String): Int =
        statusLine.trim().split(' ').getOrNull(1)?.toIntOrNull() ?: 0

    /** Resolves an href (absolute URL or path, percent-encoded) to a decoded server path. */
    fun hrefToPath(href: String, base: URI): String {
        val resolved = base.resolve(URI(encodeLoose(href)))
        val decoded = resolved.path ?: "/"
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
