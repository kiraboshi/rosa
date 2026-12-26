package com.mobiinfer.demo.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HtmlTextTest {

    private fun extract(html: String, baseUrl: String? = "https://example.com/posts/1", maxChars: Int = 400_000) =
        HtmlText.extract(html.toByteArray(), baseUrl, maxChars)

    @Test
    fun textKeepsItsStructureAndLinks() {
        val page = extract(
            """
            <html><head><title>  A &amp; B  </title><style>p { color: red }</style></head>
            <body>
              <nav><a href="/">Home</a><a href="/about">About</a></nav>
              <main>
                <h1>Hello&nbsp;World</h1>
                <p>First <b>bold</b> paragraph with a <a href="/rel/path">relative link</a> and an <a href="https://other.org/x">external</a>.</p>
                <script>alert("gotcha")</script>
                <noscript>enable js</noscript>
                <ul><li>One</li><li>Two</li></ul>
                <h2>Code</h2>
                <pre>
def f():
        return 1</pre>
                <table><tr><td>a</td><td>b</td></tr><tr><td>c</td><td>d</td></tr></table>
                <p><a href="https://plain.org/page">https://plain.org/page</a> <a href="https://empty.org"></a>
                   <a href="mailto:x@y.z">mail</a> <a href="#top">top</a> <img alt="Chart" src="c.png"></p>
              </main>
              <footer>© nobody</footer>
            </body></html>
            """.trimIndent(),
        )

        assertEquals("A & B", page.title)
        assertEquals(
            listOf(
                "# Hello World",
                "First bold paragraph with a [relative link](https://example.com/rel/path) and an [external](https://other.org/x).",
                "- One",
                "- Two",
                "## Code",
                "def f():",
                "        return 1",
                "a | b",
                "c | d",
                "https://plain.org/page https://empty.org mail top [Image: Chart]",
            ).joinToString("\n"),
            page.text,
        )
        assertFalse(page.text.contains("gotcha"))
        assertFalse(page.text.contains("About"))
    }

    @Test
    fun aSmallArticleDoesNotHideTheRestOfThePage() {
        val filler = (1..30).joinToString(" ") { "<p>Paragraph number $it of the real content.</p>" }
        val page = extract("<body><article><p>Teaser.</p></article>$filler</body>")

        assertTrue(page.text.contains("Teaser."))
        assertTrue(page.text.contains("Paragraph number 30 of the real content."))
    }

    @Test
    fun outputStopsAtTheCharacterLimit() {
        val html = (1..2000).joinToString("") { "<p>Paragraph $it</p>" }

        val page = extract(html, maxChars = 300)

        assertTrue(page.text.startsWith("Paragraph 1\nParagraph 2\n"))
        assertTrue("length ${page.text.length}", page.text.length <= 300)
        assertFalse(page.text.contains("Paragraph 1999"))
    }

    @Test
    fun theCharsetIsTakenFromThePage() {
        // "café" in ISO-8859-1, declared by a meta tag rather than an HTTP header.
        val html = ("<html><head><meta charset=\"iso-8859-1\"></head><body><p>caf" + 0xE9.toChar() + "</p></body></html>")
            .toByteArray(Charsets.ISO_8859_1)

        assertEquals("café", HtmlText.extract(html, null).text)
    }

    @Test
    fun withoutABaseUrlLinksArePlainText() {
        val page = extract("""<p>See <a href="/docs/intro">the docs</a></p>""", baseUrl = null)

        assertEquals("See the docs", page.text)
    }
}
