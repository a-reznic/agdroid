package dev.agdroid.core

import org.junit.Assert.assertEquals
import org.junit.Test

/** Заметка на элементе HTML уходит со строками его исходника: сбой разбора увёл бы её в чужое место (agterm `ReviewHtmlTests`). */
class ReviewHtmlTest {
    private fun lines(page: ReviewHtml) = page.anchors.mapIndexed { i, a ->
        val name = page.text.substringBefore(" data-agterm-anchor=\"$i\"").substringAfterLast('<')
        "$name ${a.first}-${a.tagEnd} ${a.last ?: "-"}"
    }

    @Test fun elementsNameTheirSourceLines() {
        val source = """
            <!doctype html>
            <!-- <p>
            not a tag --><style>a::before { content: "<p>" }
            </style>
            <div title="a > b"
                 class=x>
            <script>if (a < b) document.write("</p><p>")
            </script><p>one
            <p>two</p>
            <br/><template><i>
            </i></template><svg><path d="M0"/><g>
            </g></svg>
            </div>
        """.trimIndent()
        val page = ReviewHtml(source.replace("\n", "\r\n"), "n")
        assertEquals(listOf("style 3-3 4", "div 5-6 13", "script 7-7 8", "p 8-8 -", "p 9-9 9", "br 10-10 -", "svg 11-11 12", "path 11-11 -", "g 11-11 12"), lines(page))
        // кроме меток, в странице ничего не поменялось
        assertEquals(source, page.text.replace(Regex(" data-agterm-anchor=\"\\d+\"|<!--n-\\d+-->"), ""))
    }

    // незакрытые кавычка, комментарий и тег не уводят разбор за конец текста
    @Test fun aPageCutShortIsStillRead() {
        for (cut in listOf("<p>a<", "<p>a</", "<p>a<b", "<p>a<b c", "<p>a<b c=", "<p>a<b c='", "<p>a<!", "<p>a<!--", "<p>a<!-- -", "<p>a<?x", "<p>a<style>b</styl", "<p>a</p"))
            assertEquals(cut, listOf("p 1-1 -"), lines(ReviewHtml(cut, "n")).take(1))
    }
}
