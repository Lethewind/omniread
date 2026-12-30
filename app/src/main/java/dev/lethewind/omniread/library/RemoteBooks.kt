package dev.lethewind.omniread.library

import dev.lethewind.omniread.Book
import dev.lethewind.omniread.Entry
import dev.lethewind.omniread.Protocol
import dev.lethewind.omniread.Source
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val MAX_CATALOG_BYTES = 2L * 1024 * 1024
private const val MAX_REDIRECTS = 5

internal fun HttpUrl.sameOrigin(other: HttpUrl) =
    scheme == other.scheme && host == other.host && port == other.port

internal fun HttpUrl.link(href: String): HttpUrl? {
    val target = resolve(href.trim()) ?: return null
    if (target.username.isNotEmpty() || target.password.isNotEmpty()) return null
    return target.newBuilder().fragment(null).build()
}

internal object RemoteBooks {
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.MINUTES)
        .build()

    private val properties = """
        <d:propfind xmlns:d="DAV:">
          <d:prop><d:displayname/><d:resourcetype/><d:getcontenttype/></d:prop>
        </d:propfind>
    """.trimIndent().toRequestBody("application/xml; charset=utf-8".toMediaType())

    fun browse(source: Source, url: String, auth: String?): List<Entry> {
        val dav = source.protocol == Protocol.WEBDAV
        return request(source, url, auth, dav) { base, body ->
            val bytes = ByteArrayOutputStream()
            body.byteStream().copyChecked(bytes, MAX_CATALOG_BYTES, body.contentLength())
            val charset = body.contentType()?.charset() ?: Charsets.UTF_8
            Catalog(base).parse(source.protocol, bytes.toString(charset.name()).removePrefix("\uFEFF"))
        }
    }

    fun download(
        source: Source, entry: Entry, auth: String?, store: BookStore, notice: (String) -> Unit = {},
    ): Book {
        require(!entry.directory) { "请选择一本书" }
        return request(source, entry.url, auth, false) { url, body ->
            val title = entry.title.ifBlank { url.pathSegments.last() }.bookTitle()
            store.importBooks(notice) {
                add(title, pack = url.pathSegments.last().isPackName()) { output ->
                    body.byteStream().copyChecked(output, MAX_BOOK_BYTES, body.contentLength())
                }
            }.single()
        }
    }

    private fun <T> request(
        source: Source,
        url: String,
        auth: String?,
        dav: Boolean,
        consume: (HttpUrl, ResponseBody) -> T,
    ): T {
        val origin = requireNotNull(source.url.toHttpUrlOrNull()) { "书源地址无效" }
        require(origin.username.isEmpty() && origin.password.isEmpty()) { "请单独填写认证信息" }
        var target = requireNotNull(origin.link(url)) { "链接无效" }
        var authorization = auth?.takeIf { it.isNotBlank() }
        require(authorization.orEmpty().all { it in ' '..'~' || it == '\t' }) { "认证头无效" }
        repeat(MAX_REDIRECTS + 1) {
            checkInterrupted()
            // A feed link can already point off-site before the first HTTP redirect.
            if (!origin.sameOrigin(target)) authorization = null
            val request = Request.Builder().url(target).apply {
                authorization?.let { header("Authorization", it) }
                if (dav) {
                    method("PROPFIND", properties)
                    header("Depth", "1")
                }
            }.build()
            client.newCall(request).execute().use { response ->
                if (response.isRedirect) {
                    val location = response.header("Location") ?: throw IOException("缺少重定向地址")
                    target = target.link(location) ?: throw IOException("重定向地址无效")
                } else {
                    if (response.code != 200 && !(dav && response.code == 207)) {
                        throw IOException("书源请求失败（" + response.code + "）")
                    }
                    val body = response.body ?: throw IOException("书源响应为空")
                    return consume(target, body)
                }
            }
        }
        throw IOException("书源重定向次数过多")
    }
}
