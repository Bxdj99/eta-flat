package io.github.mangi.eta.agent.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PublicImageSearchTest {

    @Test
    fun parsesBingImageMetadataWithFallbackAndDimensions() {
        val html = """
            <html><body>
              <a class="iusc" m='{"murl":"https://i.pximg.net/img-master/img/123_p0_master1200.jpg","turl":"https://tse1.mm.bing.net/th?id=OIP.abc","t":"初音未来插画","purl":"https://www.pixiv.net/artworks/123"}' mad='{"w":1200,"h":1600}'></a>
              <a class="iusc" m='{"murl":"http://ci.xiaohongshu.com/test.webp","turl":"https://tse2.mm.bing.net/th?id=OIP.def","t":"小猫逛超市","purl":"https://www.xiaohongshu.com/explore/1"}'></a>
            </body></html>
        """.trimIndent()

        val page = PublicImageSearch.parseBingImagesHtml(
            html = html,
            finalUrl = "https://cn.bing.com/images/search?q=miku",
            maxResults = 6,
        )

        assertEquals(PublicImageSearch.PROVIDER_BING, page.provider)
        assertEquals(2, page.results.size)

        val first = page.results[0]
        assertEquals("https://i.pximg.net/img-master/img/123_p0_master1200.jpg", first.url)
        assertEquals("https://tse1.mm.bing.net/th?id=OIP.abc", first.fallbackUrl)
        assertEquals("https://www.pixiv.net/", first.referer)
        assertEquals("pixiv.net", first.sourceSite)
        assertEquals(1200, first.width)
        assertEquals(1600, first.height)
        assertNotNull(first.aspectRatio)
        assertTrue((first.aspectRatio ?: 0f) < 1f)

        val second = page.results[1]
        assertEquals("https://www.xiaohongshu.com/", second.referer)
    }

    @Test
    fun parsesPixivSearchJsonWithAuthorAndBookmarks() {
        val json = """
            {
              "error": false,
              "body": {
                "illustManga": {
                  "data": [
                    {
                      "id": "100001",
                      "title": "Miku - 12th",
                      "userName": "ATDAN-",
                      "bookmarkCount": 83200,
                      "width": 1000,
                      "height": 1400,
                      "url": "https://i.pximg.net/c/250x250_80_a2/img-master/img/2024/100001_p0_square1200.jpg"
                    }
                  ]
                }
              }
            }
        """.trimIndent()

        val page = PublicImageSearch.parsePixivSearchJson(
            rawJson = json,
            searchUrl = "https://www.pixiv.net/ajax/search/artworks/miku",
            maxResults = 6,
        )

        assertEquals(PublicImageSearch.PROVIDER_PIXIV, page.provider)
        assertEquals(1, page.results.size)
        val item = page.results.single()
        assertEquals("https://i.pximg.net/img-master/img/2024/100001_p0_master1200.jpg", item.url)
        assertEquals("https://i.pximg.net/c/250x250_80_a2/img-master/img/2024/100001_p0_square1200.jpg", item.fallbackUrl)
        assertEquals("ATDAN-", item.author)
        assertEquals("♥ 8.3w", item.meta)
        assertEquals("https://www.pixiv.net/", item.referer)
        assertEquals("https://www.pixiv.net/artworks/100001", item.sourceUrl)
    }
}
