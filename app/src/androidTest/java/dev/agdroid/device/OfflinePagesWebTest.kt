package dev.agdroid.device

import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.agdroid.core.PageSource
import dev.agdroid.core.PresentationPage
import dev.agdroid.ssh.PageServeClient
import dev.agdroid.ssh.ReviewReplica
import dev.agdroid.ui.PageControl
import dev.agdroid.ui.PageWeb
import dev.agdroid.ui.ReviewPane
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * HTML на проверке и HTML-файл из вывода терминала написал кто угодно: их скрипты не должны исполниться, а сами они —
 * выйти в сеть, даже соединением без запроса.
 */
@RunWith(AndroidJUnit4::class)
class OfflinePagesWebTest {
    private val main = InstrumentationRegistry.getInstrumentation()
    private val requests = CopyOnWriteArrayList<String>()

    /** Ведущий проверки: отдаёт [html], правки только записывает. */
    private fun origin(html: String): PageServeClient {
        val toPhone = PipedOutputStream(); val fromPhone = PipedOutputStream()
        val phoneIn = PipedInputStream(toPhone, 1 shl 20); val originIn = PipedInputStream(fromPhone, 1 shl 20)
        val files = mapOf("text" to html, "pictures" to """{"cards":{},"document":{}}""",
            "state" to """{"draft":{"notes":[],"replies":{},"revision":0},"fit":false,"lossy":false,"readable":true,"review":{"cards":[],"id":"R","kind":"html","path":"/p.html","title":"p"},"unsaved":false,"wholeFits":false}""")
        fun b64(s: String) = Base64.getEncoder().encodeToString(s.toByteArray())
        thread(isDaemon = true) {
            runCatching {
                originIn.bufferedReader().forEachLine { line ->
                    val o = Json.parseToJsonElement(line).jsonObject
                    val id = o["id"]!!.jsonPrimitive.content
                    val answer = if (o["kind"]!!.jsonPrimitive.content == "review") {
                        requests += String(Base64.getDecoder().decode(o["data"]!!.jsonPrimitive.content))
                        """{"id":$id,"kind":"reply","response":"{\"done\":{\"revision\":1}}"}""" + "\n"
                    } else """{"id":$id,"kind":"head","mimeType":"text/plain"}
{"id":$id,"kind":"chunk","data":"${b64(files.getValue(o["path"]!!.jsonPrimitive.content))}"}
{"id":$id,"kind":"end"}
"""
                    toPhone.write(answer.toByteArray()); toPhone.flush()
                }
            }
        }
        return PageServeClient(phoneIn, fromPhone, { toPhone.close(); fromPhone.close() }, {})
    }

    /** Открыть [html] на проверку и отдать её страницу. */
    private fun review(html: String, then: ((String) -> String) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        ActivityScenario.launch(ComponentActivity::class.java).use { activity ->
            try {
                val loaded = CountDownLatch(1)
                val control = PageControl()
                activity.onActivity { a ->
                    val replica = ReviewReplica(origin(html), scope)
                    a.setContent { ReviewPane("11111111-1111-1111-1111-111111111111", "p", replica, control, true, { if (it.load == "loaded") loaded.countDown() }, {}, {}, Modifier.fillMaxSize()) }
                }
                check(loaded.await(20, TimeUnit.SECONDS)) { "the review did not load" }
                var web: WebView? = null
                activity.onActivity { web = find(it.window.decorView) }
                then { js ->
                    var value = ""
                    val done = CountDownLatch(1)
                    main.runOnMainSync { web!!.evaluateJavascript(js) { value = it; done.countDown() } }
                    check(done.await(10, TimeUnit.SECONDS)) { "no answer to $js" }
                    value
                }
            } finally { scope.cancel() }
        }
    }

    private fun find(v: android.view.View): WebView? =
        v as? WebView ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }

    /** Страница, которая всеми способами зовёт свой сервер; вторым аргументом — проверка, что никто не пришёл. */
    private fun callingHome(open: (String, () -> Unit) -> Unit) {
        val callers = CopyOnWriteArrayList<String>()
        ServerSocket(0, 20, InetAddress.getByName("127.0.0.1")).use { server ->
            thread(isDaemon = true) {
                runCatching {
                    while (true) server.accept().use { s ->
                        s.soTimeout = 500
                        callers += runCatching { s.getInputStream().bufferedReader().readLine() }.getOrNull() ?: "a bare connection"
                    }
                }
            }
            val at = "http://127.0.0.1:${server.localPort}"
            open("""
                <!doctype html><html><head><meta http-equiv="refresh" content="0;url=$at/refresh"><base href="$at/base/">
                <link rel="stylesheet" href="$at/sheet"><LINK
                rel=preconnect href="$at"><link/rel="preconnect"href="$at"><link rel="prefetch" href="$at/prefetch">
                <link rel="preload" as="image" href="$at/preload"><link rel="icon" href="$at/icon"><style>@import "$at/import"; body { background: url($at/background) }
                @font-face { font-family: F; src: url($at/font) } h1 { font-family: F }</style>
                <script>parent.stolen = 1; document.title = "ran"</script><script src="$at/script"></script></head>
                <body onload="parent.stolen = 2"><h1>one</h1><img src="$at/image" onerror="parent.stolen = 3"><svg onload="parent.stolen = 4"></svg>
                <svg><p><style><!--</style><link rel="preconnect" href="$at">--></p>
                <div><template shadowrootmode="open"><link rel="preconnect" href="$at"></template></div>
                <iframe src="$at/frame"></iframe><iframe srcdoc="<script>top.stolen = 5</script>"></iframe><iframe src="javascript:top.stolen = 6"></iframe>
                <iframe srcdoc="&lt;link rel=preconnect href=$at>"></iframe><iframe src="data:text/html,<link rel=preconnect href=$at>"></iframe>
                <object data="data:text/html,%3Clink rel=preconnect href=$at>"></object>
                <object data="$at/object"></object><embed src="$at/embed"><video src="$at/video" autoplay poster="$at/poster"></video><audio src="$at/audio" autoplay></audio>
                <a id="link" href="$at/link" ping="$at/ping">a</a><a id="js" href="javascript:parent.stolen = 7">b</a>
                <form id="form" action="$at/form"><button id="send">c</button></form><p>two</p></body></html>
            """.trimIndent()) {
                Thread.sleep(3_000) // время, за которое запрос успел бы уйти
                assertEquals(emptyList<String>(), callers)
            }
        }
    }

    @Test fun aReviewedPageRunsNoScriptAndReachesNoNetwork() = callingHome { html, quiet ->
        review(html) { run ->
            // нажатия до страницы не доходят, но и дошедшее никуда не ведёт
            run("""(() => { const d = document.querySelector('iframe').contentDocument;
                for (const id of ['js', 'send', 'link']) d.getElementById(id).click(); })()""")
            quiet()
            assertEquals("null", run("window.stolen ?? null"))
            assertEquals(emptyList<String>(), requests.filter { "edit" in it || "submit" in it || "cancel" in it })
        }
    }

    @Test fun anHtmlFileFromTheTerminalReachesNoNetwork() = callingHome { html, quiet ->
        ActivityScenario.launch(ComponentActivity::class.java).use { activity ->
            val loaded = CountDownLatch(1)
            activity.onActivity { a ->
                a.setContent { PageWeb(PresentationPage("11111111-1111-1111-1111-111111111111", "T", "x", PageSource.Document("/n/d.html")),
                    { PageServeClient.Response("text/html", html.toByteArray()) }, Modifier.fillMaxSize(), onLoad = { it, _ -> if (it.load == "loaded") loaded.countDown() }) }
            }
            check(loaded.await(20, TimeUnit.SECONDS)) { "the page did not load" }
            quiet()
        }
    }

    @Test fun aTapOnAnElementWritesANoteToItsLines() {
        review("<h1>one</h1>\n<p>two\nthree</p>\n") { run ->
            run("""(() => { const r = document.querySelector('iframe').contentDocument.querySelector('p').getBoundingClientRect(), f = document.querySelector('iframe').getBoundingClientRect();
                document.querySelector('.cap').dispatchEvent(new MouseEvent('click', {bubbles: true, clientX: f.left + r.left + 5, clientY: f.top + r.top + 5, detail: 1})); })()""")
            waitFor { run("!!document.querySelector('textarea')") == "true" }
            run("""(() => { const t = document.querySelector('textarea'); t.value = 'typed'; t.dispatchEvent(new Event('input', {bubbles: true})); })()""")
            waitFor { requests.any { "edit" in it } }
            assertEquals("""{"edit":{"_0":{"note":{"_0":{"lines":{"first":2,"last":3}},"_1":"typed"}},"revision":0}}""", requests.first { "edit" in it })
        }
    }

    // Ctrl+Enter при открытой заметке, пока фокус не в ней, отправлял всю проверку вместо сохранения заметки
    @Test fun ctrlEnterOutsideAnOpenNoteSavesItAndDoesNotSubmit() {
        review("<h1>one</h1>\n<p>two\nthree</p>\n") { run ->
            val key = { k: String, ctrl: Boolean -> run("document.activeElement.blur(); document.body.dispatchEvent(new KeyboardEvent('keydown', {key: '$k', ctrlKey: $ctrl, bubbles: true, cancelable: true}))") }
            key("A", false)
            waitFor { run("!!document.querySelector('.editor textarea')") == "true" }
            run("document.querySelector('.editor textarea').value = 'typed'")
            key("Enter", true)
            waitFor { run("!document.querySelector('.editor') && document.body.textContent.includes('typed')") == "true" }
            waitFor { requests.any { "edit" in it && "typed" in it } }
            assertEquals(emptyList<String>(), requests.filter { "submit" in it })
        }
    }

    private fun waitFor(what: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!what()) { check(System.nanoTime() < end) { "not in time, sent: $requests" }; Thread.sleep(50) }
    }
}
