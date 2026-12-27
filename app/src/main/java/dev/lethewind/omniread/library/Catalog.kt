package dev.lethewind.omniread.library

import android.text.Html
import android.text.style.URLSpan
import dev.lethewind.omniread.Entry
import dev.lethewind.omniread.Protocol
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

private fun xmlRoot(text: String, expected: String): Element {
    // Parse the same decoded string we checked. No document types or external entities.
    require(!text.contains("<!DOCTYPE", ignoreCase = true)) { "不支持带文档类型声明的目录" }
    val factory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        isExpandEntityReferences = false
    }
    val root = factory.newDocumentBuilder().parse(InputSource(StringReader(text))).documentElement
    require(root.localName == expected) { "目录格式无效" }
    return root
}

private fun Element.children(name: String): Sequence<Element> = sequence {
    var node = firstChild
    while (node != null) {
        if (node is Element && node.localName == name) yield(node)
        node = node.nextSibling
    }
}

private fun Element.text(name: String) = children(name).firstOrNull()?.textContent?.trim().orEmpty()

private fun Element.base(parent: HttpUrl): HttpUrl {
    val relative = getAttributeNS("http://www.w3.org/XML/1998/namespace", "base")
    return if (relative.isNullOrBlank()) parent else requireNotNull(parent.link(relative))
}

private fun JsonObject.objects(key: String) = (get(key) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.content.orEmpty()

internal class Catalog(private val base: HttpUrl) {
    private val entries = linkedMapOf<HttpUrl, Entry>()

    fun parse(protocol: Protocol, body: String): List<Entry> {
        when (protocol) {
            Protocol.HTTP -> html(body)
            Protocol.WEBDAV -> webDav(xmlRoot(body, "multistatus"))
            Protocol.OPDS -> if (body.trimStart().startsWith('{')) {
                opdsJson(Json.parseToJsonElement(body).jsonObject)
            } else {
                atom(xmlRoot(body, "feed"))
            }
        }
        return entries.values.sortedWith(
            compareByDescending<Entry> { it.directory }.thenBy(naturalOrder) { it.title }
        )
    }

    private fun add(url: HttpUrl, label: String, directory: Boolean) {
        if (url == base) return
        val name = url.pathSegments.lastOrNull { it.isNotEmpty() }.orEmpty()
        val title = label.trim().trimEnd('/').ifBlank { name }
        if (title.isEmpty()) return
        entries.putIfAbsent(url, Entry(title.take(256), url.toString(), directory))
        require(entries.size <= 5_000) { "目录条目过多" }
    }

    private fun fileLink(url: HttpUrl, label: String, collection: Boolean, type: String = "") {
        val path = url.encodedPath.trimEnd('/')
        if (url.sameOrigin(base)) {
            val here = base.encodedPath.trimEnd('/')
            if (path == here || path == here.substringBeforeLast('/')) return
        }
        val name = url.pathSegments.lastOrNull { it.isNotEmpty() } ?: return
        if (name.isHiddenName()) return
        if (collection || name.isBookName() || label.isBookName() || type.isBookMime()) {
            add(url, label, collection)
        }
    }

    private fun html(body: String) {
        val document = Html.fromHtml(body, Html.FROM_HTML_MODE_COMPACT)
        val text = document.toString()
        for (span in document.getSpans(0, document.length, URLSpan::class.java)) {
            val href = span.url.trim()
            if (href.isEmpty() || href.startsWith('#') || href.startsWith('?')) continue
            val url = base.link(href) ?: continue
            val title = text.substring(document.getSpanStart(span), document.getSpanEnd(span))
            fileLink(url, title, url.encodedPath.endsWith('/'))
        }
    }

    private fun webDav(root: Element) {
        val folder = if (base.encodedPath.endsWith('/')) base else base.newBuilder().addPathSegment("").build()
        for (response in root.children("response")) {
            val href = response.text("href")
            if (href.isBlank() || !response.success()) continue
            val url = folder.link(href) ?: continue
            val stats = response.children("propstat").toList()
            val properties = stats.filter { it.success() }.flatMap { it.children("prop") }
            if (stats.isNotEmpty() && properties.isEmpty()) continue
            val name = properties.firstNotNullOfOrNull { it.text("displayname").ifEmpty { null } }.orEmpty()
            val type = properties.firstNotNullOfOrNull { it.text("getcontenttype").ifEmpty { null } }.orEmpty()
            val collection = url.encodedPath.endsWith('/') || properties.any {
                it.children("resourcetype").any { resource -> resource.children("collection").any() }
            }
            fileLink(url, name, collection, type.substringBefore(';').lowercase())
        }
    }

    private fun Element.success(): Boolean {
        val status = text("status")
        return status.isEmpty() || status.substringAfter(' ').startsWith('2')
    }

    private data class Link(val url: HttpUrl, val rel: String, val type: String) {
        val navigation get() = type == "application/atom+xml" || type == "application/opds+json" ||
            rel == "subsection" || rel == "collection"
        val acquisition get() = rel.contains("/acquisition") || rel == "acquisition"
        val supported get() = type.isBookMime() || url.pathSegments.last().isBookName()
    }

    private fun publication(title: String, links: List<Link>) {
        val file = links.firstOrNull { it.acquisition && it.supported }
            ?: links.firstOrNull { it.acquisition && it.type in setOf("", "application/octet-stream") }
            ?: links.firstOrNull { it.supported && (it.rel.isBlank() || it.rel == "alternate") }
        if (file != null) {
            add(file.url, title, false)
        } else {
            links.firstOrNull { it.navigation }?.let { add(it.url, title, true) }
        }
    }

    private fun atom(root: Element) {
        val feed = root.base(base)
        root.links(feed).filter { it.rel == "next" }.forEach { add(it.url, "下一页", true) }
        for (entry in root.children("entry")) {
            publication(entry.text("title"), entry.links(entry.base(feed)))
        }
    }

    private fun Element.links(parent: HttpUrl): List<Link> = children("link").mapNotNull {
        val href = it.getAttribute("href")
        if (href.isNullOrBlank()) return@mapNotNull null
        val url = it.base(parent).link(href) ?: return@mapNotNull null
        val type = it.getAttribute("type").orEmpty().substringBefore(';').trim().lowercase()
        Link(url, it.getAttribute("rel").orEmpty(), type)
    }.toList()

    private fun opdsJson(feed: JsonObject) {
        for (section in listOf(feed) + feed.objects("groups")) {
            for (nav in section.objects("navigation")) {
                val url = base.link(nav.string("href")) ?: continue
                add(url, nav.string("title"), true)
            }
            for (book in section.objects("publications")) {
                val title = (book["metadata"] as? JsonObject)?.string("title").orEmpty()
                publication(title, book.links())
            }
            section.links().filter { it.rel == "next" }.forEach { add(it.url, "下一页", true) }
        }
    }

    private fun JsonObject.links(): List<Link> = buildList {
        for (link in objects("links")) {
            val href = link.string("href")
            if (href.isBlank()) continue
            val url = base.link(href) ?: continue
            val type = link.string("type").substringBefore(';').trim().lowercase()
            val relations = link["rel"] as? JsonArray
            if (relations.isNullOrEmpty()) {
                add(Link(url, link.string("rel"), type))
            } else {
                for (rel in relations.filterIsInstance<JsonPrimitive>()) add(Link(url, rel.content, type))
            }
        }
    }
}
