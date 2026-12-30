package dev.agdroid.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agdroid.core.CatalogSession
import dev.agdroid.ssh.CatalogStream
import dev.agdroid.core.SessionRow
import dev.agdroid.ssh.FakeMac
import dev.agdroid.ssh.HostCheck
import dev.agdroid.ssh.HostConnection
import dev.agdroid.ssh.PageLink
import dev.agdroid.ssh.ecKeyPair
import dev.agdroid.ssh.ecOpenSsh
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Экран страницы против FakeMac (WebView в Robolectric ничего не рисует: проверяем обвязку). */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "ru")
class PageScreenTest {
    @get:Rule val rule = createComposeRule()
    private val mac = FakeMac()
    private val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
    private var backs = 0

    @After fun tearDown() { mac.close() }

    private fun show() {
        val link = PageLink({ HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) }, "S", retryBaseMs = 50)
        rule.setContent { MaterialTheme(colorScheme = darkColorScheme()) { PageScreen("Отчёт", "mac", link, onBack = { backs++ }) } }
    }

    private fun page(source: String, nav: Boolean = true) =
        """{"ok":true,"result":{"companionPage":{"identity":"report.html","javascript":false,"navigation":$nav,"page":"P","source":$source,"token":"T"}}}"""

    private fun waitTag(tag: String) = rule.waitUntil(5000) { rule.onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }

    @Test fun urlPageShowsWebWithNavigationAndIdentity() {
        mac.pageAttachReply = page("""{"url":{"_0":"https://example.com/"}}""")
        show()
        waitTag("page-web")
        rule.onNodeWithTag("page-nav").assertExists()
        rule.onNodeWithText("mac · report.html").assertExists()
        rule.onNodeWithText("Отчёт").assertExists()
    }

    // система убивает процесс страницы, когда не хватает памяти; без ответа приложения она закрыла бы и его
    // память кончалась на большом PDF, и закрывалось всё приложение
    @Test fun aPdfThatDoesNotFitInMemoryIsAnErrorOfThePage() {
        rule.setContent {
            MaterialTheme { PageWeb(dev.agdroid.core.PresentationPage("P", "T", "x", dev.agdroid.core.PageSource.Pdf("/n/d.pdf")), { throw OutOfMemoryError("big") }) }
        }
        waitTag("page-error")
    }

    @Test fun aKilledPageProcessOffersReloadInsteadOfClosingTheApp() {
        mac.pageAttachReply = page("""{"url":{"_0":"https://example.com/"}}""")
        val link = PageLink({ HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) }, "S", retryBaseMs = 50)
        lateinit var root: android.view.View
        rule.setContent { root = androidx.compose.ui.platform.LocalView.current; MaterialTheme(colorScheme = darkColorScheme()) { PageScreen("Отчёт", "mac", link, onBack = { backs++ }) } }
        fun web(v: android.view.View = root): android.webkit.WebView? = v as? android.webkit.WebView
            ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { web(g.getChildAt(it)) } }
        waitTag("page-web")
        val first = web()!!
        rule.runOnUiThread { assertTrue(org.robolectric.Shadows.shadowOf(first).webViewClient.onRenderProcessGone(first, null)) }
        waitTag("page-error")
        rule.onNodeWithText("Обновить").performClick()
        waitTag("page-web")
        assertTrue(web() !== first)
    }

    // текст, который сам роняет движок, открывался бы заново без конца
    @Test fun aTextPageThatKeepsKillingItsProcessStopsReopening() {
        var root: android.view.View? = null
        fun web(v: android.view.View? = root): android.webkit.WebView? = v as? android.webkit.WebView
            ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { web(g.getChildAt(it)) } }
        val source = dev.agdroid.core.PageSource.of(kotlinx.serialization.json.Json.parseToJsonElement("""{"text":{"path":"/tmp/a.txt"}}""") as kotlinx.serialization.json.JsonObject)
        val shown = dev.agdroid.core.PresentationPage(page = "P", token = "T", identity = "a.txt", source = source!!)
        val loads = mutableListOf<String>()
        rule.setContent { root = androidx.compose.ui.platform.LocalView.current; MaterialTheme {
            TextPageView(shown, { throw java.io.IOException("off") }, null, androidx.compose.runtime.remember { TextController(log = false, follow = false, path = "/tmp/a.txt") }, onLoad = { l, _ -> loads += l.load })
        } }
        fun kill() { val w = web()!!; rule.runOnUiThread { assertTrue(org.robolectric.Shadows.shadowOf(w).webViewClient.onRenderProcessGone(w, null)) }; rule.waitForIdle() }
        val first = web()
        kill()
        assertTrue(web() != null && web() !== first)
        kill()
        assertEquals(null, web())
        assertEquals("failed", loads.last())
    }

    // форма со страницы уходила на чужой сервер мимо проверки ссылок, а скрипт мог без конца спрашивать «открыть в браузере?»
    @Test fun aPageCannotPostElsewhereAndAsksToLeaveOnlyAfterATap() {
        mac.pageAttachReply = page("""{"url":{"_0":"https://example.com/"}}""")
        val link = PageLink({ HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) }, "S", retryBaseMs = 50)
        lateinit var root: android.view.View
        rule.setContent { root = androidx.compose.ui.platform.LocalView.current; MaterialTheme(colorScheme = darkColorScheme()) { PageScreen("Отчёт", "mac", link, onBack = {}) } }
        fun web(v: android.view.View = root): android.webkit.WebView? = v as? android.webkit.WebView
            ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { web(g.getChildAt(it)) } }
        fun request(url: String, main: Boolean = true, tap: Boolean = false) = object : android.webkit.WebResourceRequest {
            override fun getUrl() = android.net.Uri.parse(url)
            override fun isForMainFrame() = main
            override fun isRedirect() = false
            override fun hasGesture() = tap
            override fun getMethod() = "POST"
            override fun getRequestHeaders() = emptyMap<String, String>()
        }
        waitTag("page-web")
        val w = web()!!
        val client = org.robolectric.Shadows.shadowOf(w).webViewClient
        assertEquals(204, client.shouldInterceptRequest(w, request("https://evil.example/collect"))?.statusCode)
        assertEquals(null, client.shouldInterceptRequest(w, request("https://example.com/form")))
        assertEquals(null, client.shouldInterceptRequest(w, request("https://cdn.example/lib.js", main = false)))
        rule.runOnUiThread { assertTrue(client.shouldOverrideUrlLoading(w, request("https://other.example/"))) }
        rule.waitForIdle()
        rule.onNodeWithText("https://other.example/").assertDoesNotExist()
        rule.runOnUiThread { assertTrue(client.shouldOverrideUrlLoading(w, request("https://other.example/", tap = true))) }
        rule.onNodeWithText("https://other.example/").assertExists()
    }

    // целую страницу возврат связи не трогает (в ней может быть набранная форма), а ту, до которой дошло не всё, грузит снова
    @Test fun aReturnedLinkReloadsOnlyAPageThatMissedAFile() {
        fun offer(token: String) { mac.pageTokens += token; mac.pageAttachReply = page("""{"file":{"path":"/p/i.html"}}""").replace("\"T\"", "\"$token\"") }
        mac.pageFiles["/p/i.html"] = "text/html" to "ok".toByteArray()
        offer("T1")
        val link = PageLink({ HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) }, "S", retryBaseMs = 50)
        lateinit var root: android.view.View
        rule.setContent { root = androidx.compose.ui.platform.LocalView.current; MaterialTheme(colorScheme = darkColorScheme()) { PageScreen("Отчёт", "mac", link, onBack = {}) } }
        fun web(v: android.view.View = root): android.webkit.WebView? = v as? android.webkit.WebView
            ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { web(g.getChildAt(it)) } }
        waitTag("page-web")
        val shadow = org.robolectric.Shadows.shadowOf(web()!!)
        fun drop(next: String, meanwhile: () -> Unit) {
            rule.waitUntil(5000) { rule.waitForIdle(); mac.pageServeDrop != null }
            val drop = mac.pageServeDrop!!
            mac.pageServeDrop = null
            mac.pageAttachReply = "" // мак пока не отвечает
            drop()
            waitTag("page-banner")
            meanwhile()
            offer(next)
            rule.waitUntil(5000) { rule.waitForIdle(); link.state.value is PageLink.Phase.Live && mac.pageServeDrop != null }
            rule.waitForIdle()
        }
        drop("T2") {}
        assertEquals(0, shadow.reloadInvocations)
        drop("T3") { runCatching { link.fetch("/p/a.css", timeoutMs = 1) } }
        assertEquals(1, shadow.reloadInvocations)
    }

    // смена темы перезагружала страницу-ссылку: набранная в ней форма пропадала
    @Test fun aNewThemeDoesNotReloadALink() {
        lateinit var root: android.view.View
        var look by androidx.compose.runtime.mutableStateOf(dev.agdroid.core.HostLook(background = "#102030"))
        rule.setContent { root = androidx.compose.ui.platform.LocalView.current
            androidx.compose.runtime.CompositionLocalProvider(LocalHostLook provides look) {
                PageWeb(dev.agdroid.core.PresentationPage("P", "T", "x", dev.agdroid.core.PageSource.Url("https://example.com/")), { error("no files") }) } }
        fun web(v: android.view.View = root): android.webkit.WebView? = v as? android.webkit.WebView
            ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { web(g.getChildAt(it)) } }
        rule.waitForIdle()
        val shadow = org.robolectric.Shadows.shadowOf(web()!!)
        assertEquals("https://example.com/", shadow.lastLoadedUrl)
        rule.runOnUiThread { web()!!.loadUrl("https://example.com/form") } // человек ушёл дальше
        look = dev.agdroid.core.HostLook(background = "#ffffff")
        rule.waitForIdle()
        assertEquals("https://example.com/form", shadow.lastLoadedUrl)
    }

    // ползунок цвета боковой панели на маке шлёт тему за темой: страница перезагружалась бы и теряла набранное
    @Test fun aNewSidebarTintDoesNotReloadAPage() {
        lateinit var root: android.view.View
        var look by androidx.compose.runtime.mutableStateOf(dev.agdroid.core.HostLook(background = "#102030", sidebarBackground = "#112233"))
        rule.setContent { root = androidx.compose.ui.platform.LocalView.current
            androidx.compose.runtime.CompositionLocalProvider(LocalHostLook provides look) {
                PageWeb(dev.agdroid.core.PresentationPage("P", "T", "x", dev.agdroid.core.PageSource.File("/p/a.html", null)), { error("no files") }) } }
        fun web(v: android.view.View = root): android.webkit.WebView? = v as? android.webkit.WebView
            ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { web(g.getChildAt(it)) } }
        rule.waitForIdle()
        val shadow = org.robolectric.Shadows.shadowOf(web()!!)
        rule.runOnUiThread { web()!!.loadUrl("https://example.com/form") } // метка: новая загрузка страницы её сменит
        look = look.copy(sidebarBackground = "#445566")
        rule.waitForIdle()
        assertEquals("https://example.com/form", shadow.lastLoadedUrl)
        look = look.copy(background = "#ffffff")
        rule.waitForIdle()
        org.junit.Assert.assertNotEquals("https://example.com/form", shadow.lastLoadedUrl)
    }

    @Test fun noNavigationBarWhenPageHasNone() {
        mac.pageAttachReply = page("""{"url":{"_0":"https://example.com/"}}""", nav = false)
        show()
        waitTag("page-web")
        rule.onNodeWithTag("page-nav").assertDoesNotExist()
    }

    @Test fun refusalShowsReasonAndBack() {
        mac.pageAttachReply = """{"ok":false,"error":"a page on this Mac's loopback cannot be shown on another Mac"}"""
        show()
        waitTag("page-message")
        rule.onNodeWithText("Эта страница на localhost хоста: открывается только там").assertExists()
        rule.onNodeWithText("Назад").performClick()
        assertEquals(1, backs)
    }

    @Test fun closedOnMacSaysSo() {
        mac.pageAttachReply = """{"ok":false,"error":"no such session: S"}"""
        show()
        waitTag("page-message")
        rule.onNodeWithText("«Отчёт» закрыта на mac").assertExists()
    }

    @Test fun unsupportedKindSaysOpenOnMac() {
        mac.pageAttachReply = page("""{"forwarded":{"port":5173}}""")
        show()
        waitTag("page-message")
        rule.onNodeWithText("Такую страницу телефон пока показать не может (forwarded). Откройте её на хосте.").assertExists()
    }

    @Test fun silentMacShowsReconnectingBanner() {
        mac.pageAttachReply = ""
        show()
        waitTag("page-banner")
        rule.onNodeWithText("Переподключаюсь: хост не ответил", substring = true).assertExists()
    }

    @Test fun pageRowInListOpens() {
        val pageRow = CatalogSession("PG", "Отчёт", page = Json.parseToJsonElement("""{"kind":"file","identity":"report.html"}""").jsonObject)
        val opened = mutableListOf<String>()
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                SessionsScreen("mac", CatalogStream.State(CatalogStream.Status.Live, listOf(SessionRow.Header("W"), SessionRow.Item(pageRow, "W", "W", 0)), fresh = true),
                    onOpen = { opened += it.session.id }, onRetry = {}, onForget = {})
            }
        }
        rule.onNodeWithTag("session:PG").assertIsEnabled().performClick()
        assertEquals(listOf("PG"), opened)
        assertTrue(pageRow.isPage && !pageRow.openable)
    }

    @Test fun themeIsInjectedFirstAndViewportAdded() {
        val out = injectTheme("<html><head><title>x</title></head><body/></html>", ":where(html){}")
        assertTrue(out.startsWith("<html><head><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"><style id=\"agterm-theme\">:where(html){}</style><script>$FILE_GUARD</script><title>"))
        val withViewport = injectTheme("<meta name=viewport content=x><p>hi", "c")
        assertEquals("<style id=\"agterm-theme\">c</style><script>$FILE_GUARD</script><meta name=viewport content=x><p>hi", withViewport)
        // page.accept: страница не получает файлы ни кликом по input, ни броском, ни вставкой
        listOf("type==='file'", "'drop'", "'paste'").forEach { assertTrue(it, it in FILE_GUARD) }
    }

    // тег перед doctype включает режим совместимости, а тег внутри <header> — уже в теле: страница выглядит не как на маке
    @Test fun themeNeverComesBeforeTheDoctypeNorInsideTheBody() {
        assertTrue(injectTheme("\n<!DOCTYPE html>\n<title>x</title><p>hi", "c").startsWith("\n<!DOCTYPE html><meta name=\"viewport\""))
        assertTrue(injectTheme("<!doctype html><body><header>x</header>", "c").startsWith("<!doctype html><meta name=\"viewport\""))
    }

    // страница двигается и сама — загрузкой, якорем, сменой своего размера, когда панели уходят; панели слушают только палец,
    // иначе картинка открывалась без панелей, а длинная страница дёргала их туда-сюда
    @Test fun onlyAScrollByTheFingerHidesTheBarsAndOnlyOnceItIsLifted() {
        val bars = mutableListOf<Boolean>()
        var root: android.view.View? = null
        val page = dev.agdroid.core.PresentationPage("P", "T", "report.html", dev.agdroid.core.PageSource.Url("https://example.com/"))
        rule.setContent {
            root = androidx.compose.ui.platform.LocalView.current
            MaterialTheme(colorScheme = darkColorScheme()) { PageWeb(page, { error("no fetch") }, onBars = { bars += it }) }
        }
        fun find(v: android.view.View): android.webkit.WebView? = v as? android.webkit.WebView
            ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        rule.waitForIdle()
        val w: android.webkit.WebView = find(root!!.rootView)!!
        rule.runOnIdle { w.scrollTo(0, 400) }
        assertEquals(emptyList<Boolean>(), bars)
        rule.runOnIdle {
            val t = android.os.SystemClock.uptimeMillis()
            w.dispatchTouchEvent(android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_DOWN, 10f, 300f, 0))
            w.scrollTo(0, 800)
        }
        // под пальцем страница размер не меняет: WebView сбросил бы прокрутку, и панели прыгали бы туда-сюда
        assertEquals(emptyList<Boolean>(), bars)
        rule.runOnIdle {
            val t = android.os.SystemClock.uptimeMillis()
            w.dispatchTouchEvent(android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_UP, 10f, 100f, 0))
        }
        assertEquals(listOf(true), bars)
    }

    // системное «назад» над страницей с историей листает её, а не уходит к списку (iOS #1399); пустая история
    // и страница панели «назад» не берут: у панели оно ушло бы невидимой странице под списком
    @Test fun backGoesBackInAPageWithHistory() {
        var left = 0
        var root: android.view.View? = null
        var dispatcher: androidx.activity.OnBackPressedDispatcher? = null
        val page = dev.agdroid.core.PresentationPage("P", "T", "report.html", dev.agdroid.core.PageSource.Url("https://example.com/"))
        rule.setContent {
            root = androidx.compose.ui.platform.LocalView.current
            dispatcher = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            androidx.activity.compose.BackHandler { left++ }
            MaterialTheme(colorScheme = darkColorScheme()) { PageWeb(page, { error("no fetch") }, takesBack = true) }
        }
        fun find(v: android.view.View): android.webkit.WebView? = v as? android.webkit.WebView
            ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        rule.waitForIdle()
        val w = find(root!!.rootView)!!
        val shadow = org.robolectric.Shadows.shadowOf(w)
        rule.runOnIdle { dispatcher!!.onBackPressed() }
        assertEquals("без истории «назад» уходит со страницы", 1, left)
        rule.runOnIdle { shadow.setCanGoBack(true); shadow.webViewClient.doUpdateVisitedHistory(w, "https://example.com/#card", false) }
        rule.runOnIdle { dispatcher!!.onBackPressed() }
        assertEquals("с историей — листает её", 1 to 1, left to shadow.goBackInvocations)
    }

    @Test fun aPanelPageLeavesBackToTheList() {
        var left = 0
        var root: android.view.View? = null
        var dispatcher: androidx.activity.OnBackPressedDispatcher? = null
        val page = dev.agdroid.core.PresentationPage("P", "T", "report.html", dev.agdroid.core.PageSource.Url("https://example.com/"))
        rule.setContent {
            root = androidx.compose.ui.platform.LocalView.current
            dispatcher = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            androidx.activity.compose.BackHandler { left++ }
            MaterialTheme(colorScheme = darkColorScheme()) { PageWeb(page, { error("no fetch") }, takesBack = false) }
        }
        fun find(v: android.view.View): android.webkit.WebView? = v as? android.webkit.WebView
            ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        rule.waitForIdle()
        val w = find(root!!.rootView)!!
        val shadow = org.robolectric.Shadows.shadowOf(w)
        rule.runOnIdle { shadow.setCanGoBack(true); shadow.webViewClient.doUpdateVisitedHistory(w, "https://example.com/#card", false) }
        rule.runOnIdle { dispatcher!!.onBackPressed() }
        assertEquals(1 to 0, left to shadow.goBackInvocations)
    }
}
