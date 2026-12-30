package dev.agdroid.device

import android.view.View
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Таблица в проверке документа: верстает её только настоящий WebView. */
@RunWith(AndroidJUnit4::class)
class ReviewTableWebTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private fun asset(name: String) = ins.targetContext.assets.open(name).bufferedReader().use { it.readText() }

    // значок заметки занимал в Chromium ячейку, и строка съезжала на столбец; слова широкой таблицы рвались на буквы
    @Test fun aNotedRowOfAWideTableStaysInItsColumnsAndItsWordsWhole() {
        val row = { tag: String, id: String -> "<tr $tag>" + (1..10).joinToString("") { "<td id='$id$it'>implementation</td>" } + "</tr>" }
        val html = "<meta name='viewport' content='width=device-width'><style>${asset("markdown/page.css")}\n${asset("review/review.css")}</style>" +
            "<body data-format='markdown'><div id='sheet'><table>${row("", "a")}${row("data-noted='note'", "b")}</table></div>"
        val done = CountDownLatch(1)
        var got = ""
        ins.runOnMainSync {
            WebView(ins.targetContext).apply {
                settings.javaScriptEnabled = true
                measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY))
                layout(0, 0, 1080, 1920)
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String?) = view.evaluateJavascript(
                        "(()=>{const at=id=>document.getElementById(id).getBoundingClientRect();const words=document.createRange();" +
                            "words.selectNodeContents(document.getElementById('a1'));return{a:at('a2').left,b:at('b2').left,lines:words.getClientRects().length," +
                            "page:document.documentElement.scrollWidth,room:innerWidth}})()") { got = it; done.countDown() }
                }
                loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
            }
        }
        assertTrue("страница не загрузилась", done.await(15, TimeUnit.SECONDS))
        val at = JSONObject(got)
        assertTrue("нет ширины: $got", at.getInt("room") > 0)
        assertEquals(got, at.getDouble("a"), at.getDouble("b"), 0.5)
        assertEquals("слово разорвано: $got", 1, at.getInt("lines"))
        assertTrue("листается вся страница: $got", at.getInt("page") <= at.getInt("room"))
    }
}
