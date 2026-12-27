package dev.lethewind.omniread.library

import dev.lethewind.omniread.Entry
import dev.lethewind.omniread.Protocol
import dev.lethewind.omniread.Source
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class RemoteBooksTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val library by lazy { BookLibrary(app) }
    private val root get() = File(app.filesDir, "library")
    private val auth = okhttp3.Credentials.basic("reader", UUID.randomUUID().toString())

    private fun server() = MockWebServer().apply { start(InetAddress.getLoopbackAddress(), 0) }

    @Test
    fun followsSameOriginDavRedirectWithDepthAndFullHeader() = runBlocking {
        server().use { host ->
            val source = Source("DAV", host.url("/dav").toString(), Protocol.WEBDAV)
            host.enqueue(MockResponse().setResponseCode(301).addHeader("Location", "/dav/"))
            host.enqueue(MockResponse().setResponseCode(207).setBody("""
                <multistatus xmlns="DAV:">
                  <response><href>/dav/</href></response>
                  <response><href>comic.cbz</href></response>
                </multistatus>
            """.trimIndent()))
            assertEquals(
                listOf(Entry("comic.cbz", host.url("/dav/comic.cbz").toString(), false)),
                library.browse(source, auth = auth),
            )
            repeat(2) {
                val request = host.takeRequest()
                assertEquals("PROPFIND", request.method)
                assertEquals("1", request.getHeader("Depth"))
                assertTrue(request.body.readUtf8().contains("resourcetype"))
                assertTrue(request.getHeader("Authorization") == auth)
            }
        }
    }

    @Test
    fun acquisitionRedirectStripsAuthAndPrivateCopySurvivesShutdown() = runBlocking {
        val comic = archive("10.png" to image(100), "2.png" to image(20))
        val book = server().use { host ->
            server().use { cdn ->
                val source = Source("OPDS", host.url("/feed").toString(), Protocol.OPDS)
                host.enqueue(MockResponse().setBody("""
                    <feed xmlns="http://www.w3.org/2005/Atom"><entry><title>合订本</title>
                      <link href="file" rel="http://opds-spec.org/acquisition" type="application/zip"/>
                    </entry></feed>
                """.trimIndent()))
                host.enqueue(MockResponse().setResponseCode(302).addHeader("Location", cdn.url("/download")))
                cdn.enqueue(MockResponse().setBody(Buffer().write(comic)))
                val entry = library.browse(source, auth = auth).single()
                val saved = library.download(source, entry, auth)
                repeat(2) { assertTrue(host.takeRequest().getHeader("Authorization") == auth) }
                assertNull(cdn.takeRequest().getHeader("Authorization"))
                saved
            }
        }
        assertEquals("合订本", book.title)
        assertTrue(book.file.readBytes().contentEquals(comic))
        val offline = BookLibrary(app)
        assertEquals(book, offline.books().single { it.id == book.id })
        offline.openComic(book).use { assertEquals(20, it.size(0).width) }
        assertFalse(root.walk().filter { it.isFile }.any { it.readText().contains(auth) })
    }

    @Test
    fun offOriginLinksAndUnauthenticatedRequestsSendNoHeader() = runBlocking {
        server().use { host ->
            server().use { other ->
                val source = Source("HTTP", host.url("/").toString(), Protocol.HTTP)
                val url = other.url("/books/")
                host.enqueue(MockResponse().setBody("<a href='$url'>外部</a>"))
                other.enqueue(MockResponse().setBody("<a href='one.png'>one.png</a>"))
                other.enqueue(MockResponse().setBody(Buffer().write(image(32))))
                val directory = library.browse(source).single()
                assertNull(host.takeRequest().getHeader("Authorization"))
                val entry = library.browse(source, directory.url, auth).single()
                library.download(source, entry, auth)
                repeat(2) { assertNull(other.takeRequest().getHeader("Authorization")) }
            }
        }
    }

    @Test
    fun redirectLoopIsBoundedAndRejectedBeforeImport() = runBlocking {
        server().use { host ->
            val source = Source("HTTP", host.url("/").toString(), Protocol.HTTP)
            val entry = Entry("loop", host.url("/loop.cbz").toString(), false)
            repeat(6) {
                host.enqueue(MockResponse().setResponseCode(307).addHeader("Location", "/loop.cbz"))
            }
            host.enqueue(MockResponse().setBody(Buffer().write(image(10))))
            assertTrue(runCatching { library.download(source, entry) }.exceptionOrNull() is IOException)
            assertEquals(6, host.requestCount)
            assertTrue(root.list().orEmpty().isEmpty())
        }
    }

    @Test
    fun failedOversizeAndTruncatedResponsesLeaveNoPartialBook() = runBlocking {
        server().use { host ->
            val source = Source("HTTP", host.url("/").toString(), Protocol.HTTP)
            val entry = Entry("a", host.url("/a.cbz").toString(), false)
            host.enqueue(MockResponse().setResponseCode(401))
            host.enqueue(MockResponse().setChunkedBody("x".repeat(2 * 1024 * 1024 + 1), 8192))
            host.enqueue(MockResponse().setHeader("Content-Length", MAX_BOOK_BYTES + 1))
            host.enqueue(MockResponse().setBody(Buffer().write(image(64))).setSocketPolicy(
                SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY
            ))
            host.enqueue(MockResponse().setBody("<html>Not a book</html>"))
            assertTrue(runCatching { library.browse(source) }.exceptionOrNull() is IOException)
            assertTrue(runCatching { library.browse(source) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { library.download(source, entry) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { library.download(source, entry) }.exceptionOrNull() is IOException)
            assertTrue(runCatching { library.download(source, entry) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(root.list().orEmpty().isEmpty())
        }
    }
}
