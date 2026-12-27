package dev.lethewind.omniread.library

import dev.lethewind.omniread.Entry
import dev.lethewind.omniread.Protocol
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CatalogTest {
    private val base = "https://example.org/shelf/".toHttpUrl()

    @Test
    fun htmlResolvesRelativeNamesFiltersParentsAndSortsDirectoriesFirst() {
        val entries = Catalog(base).parse(Protocol.HTTP, """
            <a href="../">Parent</a> <a href="?C=N">Name</a>
            <a href="ep10.cbz">EP10.cbz</a> <a href='ep2.cbz'>EP2.cbz</a>
            <a href="./ep2.cbz#top">duplicate</a>
            <a href="/B%20C/">B &amp; C/</a> <a href="memo.txt">memo.txt</a>
            <a href="javascript:void(0)">bad.pdf</a>
            <a href="picture.PNG?a=1&amp;b=2">picture.PNG</a>
        """.trimIndent())
        assertEquals(listOf(
            Entry("B & C", "https://example.org/B%20C/", true),
            Entry("EP2.cbz", "https://example.org/shelf/ep2.cbz", false),
            Entry("EP10.cbz", "https://example.org/shelf/ep10.cbz", false),
            Entry("picture.PNG", "https://example.org/shelf/picture.PNG?a=1&b=2", false),
        ), entries)
    }

    @Test
    fun davUsesSuccessfulPropertiesAndSkipsTheCollectionItself() {
        val entries = Catalog(base).parse(Protocol.WEBDAV, """
            <D:multistatus xmlns:D="DAV:">
              <D:response><D:href>/shelf</D:href></D:response>
              <D:response><D:href>sub</D:href><D:propstat>
                <D:prop><D:displayname>子目录</D:displayname>
                  <D:resourcetype><D:collection/></D:resourcetype>
                </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
              </D:response>
              <D:response><D:href>/shelf/%E6%98%9F%202.PDF</D:href></D:response>
              <D:response><D:href>/shelf/gone.cbz</D:href><D:propstat>
                <D:prop/><D:status>HTTP/1.1 404 Not Found</D:status>
              </D:propstat></D:response>
            </D:multistatus>
        """.trimIndent())
        assertEquals(listOf(
            Entry("子目录", "https://example.org/shelf/sub", true),
            Entry("星 2.PDF", "https://example.org/shelf/%E6%98%9F%202.PDF", false),
        ), entries)
    }

    @Test
    fun atomChoosesSupportedAcquisitionOverCoverAndFollowsFeedBase() {
        val entries = Catalog(base).parse(Protocol.OPDS, """
            <feed xmlns="http://www.w3.org/2005/Atom" xml:base="../catalog/">
              <link rel="next" href="?page=2"/>
              <entry><title>合集</title><link type="application/atom+xml;profile=opds-catalog" href="kids"/></entry>
              <entry xml:base="books/"><title>书 &amp; 刊</title>
                <link rel="http://opds-spec.org/image" href="cover.jpg" type="image/jpeg"/>
                <link rel="http://opds-spec.org/acquisition" href="1.epub" type="application/epub+zip"/>
                <link rel="http://opds-spec.org/acquisition/open-access" href="get?id=1" type="application/pdf"/>
              </entry>
            </feed>
        """.trimIndent())
        assertEquals(setOf(
            Entry("合集", "https://example.org/catalog/kids", true),
            Entry("下一页", "https://example.org/catalog/?page=2", true),
            Entry("书 & 刊", "https://example.org/catalog/books/get?id=1", false),
        ), entries.toSet())
    }

    @Test
    fun opdsJsonHandlesGroupedPublicationsAndNavigation() {
        val entries = Catalog(base).parse(Protocol.OPDS, """
            {"navigation":[{"title":"分区","href":"s"}],
             "groups":[{"publications":[{"metadata":{"title":"合刊"},"links":[
               {"href":"book","type":"application/zip","rel":["http://opds-spec.org/acquisition"]}
             ]}]}]}
        """.trimIndent())
        assertEquals(listOf(
            Entry("分区", "https://example.org/shelf/s", true),
            Entry("合刊", "https://example.org/shelf/book", false),
        ), entries)
    }

    @Test
    fun opdsFollowsNextAndAcquisitionInAnyRelationPosition() {
        val entries = Catalog(base).parse(Protocol.OPDS, """
            {"links":[{"rel":["alternate","next"],"href":"?page=2"}],
             "groups":[{"links":[{"rel":"next","href":"group?cursor=2"}],
               "publications":[{"metadata":{"title":"第二卷"},"links":[
                 {"rel":["related","http://opds-spec.org/acquisition"],"type":"application/zip","href":"item"}
               ]}]}]}
        """.trimIndent())
        assertEquals(setOf(
            Entry("下一页", "https://example.org/shelf/?page=2", true),
            Entry("下一页", "https://example.org/shelf/group?cursor=2", true),
            Entry("第二卷", "https://example.org/shelf/item", false),
        ), entries.toSet())
    }

    @Test
    fun rejectsDeclarationsAndWrongCatalogRoots() {
        assertThrows(IllegalArgumentException::class.java) {
            Catalog(base).parse(Protocol.OPDS, """<!DOCTYPE feed [<!ENTITY title "bad">]><feed/>""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            Catalog(base).parse(Protocol.WEBDAV, "<feed/>")
        }
    }

    @Test
    fun pageNumbersCanExceedLongAndHaveZeroPadding() {
        val names = listOf("p100000000000000000000.jpg", "p10.jpg", "P02.jpg", "p2.jpg", "p1.jpg")
        assertEquals(
            listOf("p1.jpg", "p2.jpg", "P02.jpg", "p10.jpg", "p100000000000000000000.jpg"),
            names.sortedWith(naturalOrder),
        )
    }
}
