package com.dc.andagent.tools

import org.junit.Assert.*
import org.junit.Test

class WebSearchToolsTest {
    @Test fun parsesRealBingFixture() {
        val html = javaClass.classLoader!!.getResourceAsStream("bing_fixture.html")!!.bufferedReader().use { it.readText() }
        val results = WebHtml.bing(html, 8)
        assertTrue("parsed ${results.size} results", results.size >= 3)
        results.forEach {
            assertTrue(it.url.startsWith("http"))
            assertTrue(it.title.isNotBlank())
            assertEquals("bing", it.engine)
        }
    }

    @Test fun extractsReadableBody() {
        val html = "<html><head><style>x</style><script>bad()</script></head><body><nav>menu</nav><article><h1>A &amp; B</h1><p>Hello <b>world</b>.</p></article></body></html>"
        val text = WebHtml.readable(html, 100)
        assertTrue(text.contains("A & B"))
        assertTrue(text.contains("Hello world"))
        assertFalse(text.contains("bad()"))
        assertFalse(text.contains("menu"))
    }

    @Test fun unwrapsBingAndDuckDuckGoRedirectUrls() {
        // base64url("https://example.com/a?x=1") = aHR0cHM6Ly9leGFtcGxlLmNvbS9hP3g9MQ
        val bing = "https://www.bing.com/ck/a?!&&p=abc&u=a1aHR0cHM6Ly9leGFtcGxlLmNvbS9hP3g9MQ&ntb=1"
        assertEquals("https://example.com/a?x=1", WebHtml.unwrapRedirect(bing))
        val ddg = "//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com%2Fb&rut=xyz"
        assertEquals("https://example.com/b", WebHtml.unwrapRedirect(ddg))
        assertEquals("https://plain.example/", WebHtml.unwrapRedirect("https://plain.example/"))
    }

    @Test fun parsesBingRssItems() {
        val xml = """<rss><channel><item><title><![CDATA[Result A]]></title><link>https://a.example/1</link><description><![CDATA[Snippet A]]></description></item></channel></rss>"""
        val results = WebHtml.bingRss(xml, 5)
        assertEquals(1, results.size)
        assertEquals("Result A", results[0].title)
        assertEquals("https://a.example/1", results[0].url)
        assertEquals("Snippet A", results[0].snippet)
    }

    @Test fun parsesDuckDuckGoHtmlResults() {
        val html = """
            <div class="result"><h2 class="result__title"><a rel="nofollow" class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fkotlinlang.org%2F">Kotlin</a></h2>
            <a class="result__snippet" href="#">Kotlin language</a></div>
        """.trimIndent()
        val results = WebHtml.ddgHtml(html, 5)
        assertEquals(1, results.size)
        assertEquals("Kotlin", results[0].title)
        assertEquals("https://kotlinlang.org/", results[0].url)
        assertEquals("Kotlin language", results[0].snippet)
    }
}
