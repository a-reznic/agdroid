package dev.agdroid.device

import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.agdroid.core.PageSource
import dev.agdroid.core.PresentationPage
import dev.agdroid.ssh.PageServeClient
import dev.agdroid.ui.PageWeb
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Страницы, HTML которых собирает само приложение, видны в настоящем WebView: он спрашивает перехватчик и о них, и
 * отказ оставлял белый экран, а страница считалась загруженной.
 */
@RunWith(AndroidJUnit4::class)
class OwnPagesWebTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val red = Color.rgb(200, 30, 30)

    private fun shows(source: PageSource, files: Map<String, Pair<String, ByteArray>>) {
        rule.setContent {
            PageWeb(PresentationPage("11111111-1111-1111-1111-111111111111", "T", "x", source),
                { path -> files.getValue(path).let { PageServeClient.Response(it.first, it.second) } }, Modifier.fillMaxSize())
        }
        rule.waitUntil(15_000) { seesRed() }
    }

    /** Просто спать нельзя: без обращения к правилу экран стоит. */
    private fun live(ms: Long) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { rule.waitForIdle(); Thread.sleep(50) }
    }

    private fun seesRed(): Boolean {
        val b = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return false
        return (0 until b.height step 20).any { b.getPixel(b.width / 2, it) == red }
    }

    private val picture = java.io.ByteArrayOutputStream().also {
        android.graphics.Bitmap.createBitmap(900, 900, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(red) }
            .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
    }.toByteArray()

    @Test fun aPicture() = shows(PageSource.Image("/n/p.png", null, null), mapOf("/n/p.png" to ("image/png" to picture)))

    // 33 МБ: телефон отказывал в картинке, которую мак отдаёт (до 64 МБ)
    @Test fun aPictureOver32Megabytes() = shows(PageSource.Image("/n/p.png", null, null),
        mapOf("/n/p.png" to ("image/png" to picture + ByteArray(33 shl 20))))

    // фон самой страницы закрашивал только её текст, ниже оставался цвет темы
    @Test fun aPagesOwnBackgroundFillsTheScreen() {
        rule.setContent {
            PageWeb(PresentationPage("11111111-1111-1111-1111-111111111111", "T", "x", PageSource.File("/n/a.html", null)),
                { PageServeClient.Response("text/html", "<body style='background:rgb(200,30,30)'>x".toByteArray()) }, Modifier.fillMaxSize())
        }
        rule.waitUntil(15_000) {
            InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()?.let { it.getPixel(it.width / 2, it.height * 3 / 4) == red } == true
        }
    }

    // `100vh` был нулём, и страница на весь экран оставалась пустой
    @Test fun aPageAsTallAsTheScreen() = shows(PageSource.File("/n/a.html", null),
        mapOf("/n/a.html" to ("text/html" to "<div style='background:rgb(200,30,30);height:100vh'></div>".toByteArray())))

    @Test fun markdownWithAPicture() = shows(PageSource.Markdown("/n/r.md"),
        mapOf("/n/r.md" to ("text/markdown" to "# Hi\n\n![](p.png)".toByteArray()), "/n/p.png" to ("image/png" to picture)))

    @Test fun anHtmlDocument() = shows(PageSource.Document("/n/d.html"),
        mapOf("/n/d.html" to ("text/html" to "<div style='background:rgb(200,30,30);height:600px'></div>".toByteArray())))

    // файла нет: WebView сообщал об отказе, потом о начале показа, и ошибка сменялась белым экраном
    @Test fun aRefusedPageKeepsItsErrorUntilReloaded() {
        var there = false
        rule.setContent {
            PageWeb(PresentationPage("11111111-1111-1111-1111-111111111111", "T", "x", PageSource.File("/n/a.html", null)),
                { if (there) PageServeClient.Response("text/html", "<div style='background:rgb(200,30,30);height:600px'></div>".toByteArray()) else throw PageServeClient.Failed("no such file") },
                Modifier.fillMaxSize())
        }
        val error = hasTestTag("page-error")
        rule.waitUntil(15_000) { rule.onAllNodes(error).fetchSemanticsNodes().isNotEmpty() }
        live(1_500) // всё, что WebView ещё скажет об этой загрузке
        rule.onNode(error).assertExists()
        there = true
        rule.onNodeWithText(InstrumentationRegistry.getInstrumentation().targetContext.getString(dev.agdroid.R.string.page_reload)).performClick()
        rule.waitUntil(15_000) { rule.onAllNodes(error).fetchSemanticsNodes().isEmpty() }
    }

    @Test fun aPdf() = shows(PageSource.Pdf("/n/d.pdf"), mapOf("/n/d.pdf" to ("application/pdf" to pdf())))

    // тема мака пришла или сменилась при открытой странице: и переменные agterm, и выбор светлых стилей самой страницей
    private fun turnsRed(css: String, from: String, to: String) {
        var look by androidx.compose.runtime.mutableStateOf(dev.agdroid.core.HostLook(background = from))
        rule.setContent {
            androidx.compose.runtime.CompositionLocalProvider(dev.agdroid.ui.LocalHostLook provides look) {
                PageWeb(PresentationPage("11111111-1111-1111-1111-111111111111", "T", "x", PageSource.File("/n/a.html", null)),
                    { PageServeClient.Response("text/html", "<style>$css</style><div style='height:600px'></div>".toByteArray()) }, Modifier.fillMaxSize())
            }
        }
        live(1_500) // первая тема показана
        org.junit.Assert.assertFalse(seesRed())
        look = dev.agdroid.core.HostLook(background = to)
        rule.waitUntil(15_000) { seesRed() }
    }

    @Test fun aPageFollowsTheMacsTheme() = turnsRed("div{background:var(--agterm-background)}", "#102030", "#c81e1e")

    @Test fun aPageUsesItsLightStylesUnderALightMacTheme() =
        turnsRed("div{background:#000}@media(prefers-color-scheme:light){div{background:rgb(200,30,30)}}", "#102030", "#ffffff")

    // файл, который система не читает, — ошибка на странице; после замены на маке «Обновить» показывает новый
    @Test fun aBrokenPdfSaysSoAndReloads() {
        var body = "%PDF-1.7 broken".toByteArray()
        rule.setContent { PageWeb(PresentationPage("11111111-1111-1111-1111-111111111111", "T", "x", PageSource.Pdf("/n/d.pdf")),
            { PageServeClient.Response("application/pdf", body) }, Modifier.fillMaxSize()) }
        rule.waitUntil(15_000) { rule.onAllNodes(hasTestTag("page-error")).fetchSemanticsNodes().isNotEmpty() }
        body = pdf()
        rule.onNodeWithText(InstrumentationRegistry.getInstrumentation().targetContext.getString(dev.agdroid.R.string.page_reload)).performClick()
        rule.waitUntil(15_000) { seesRed() }
    }

    private fun pdf() = java.io.ByteArrayOutputStream().also { out ->
        val d = android.graphics.pdf.PdfDocument()
        val p = d.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(300, 400, 1).create())
        p.canvas.drawColor(red)
        d.finishPage(p); d.writeTo(out); d.close()
    }.toByteArray()
}
