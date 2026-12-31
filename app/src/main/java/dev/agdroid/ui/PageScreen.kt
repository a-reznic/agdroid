package dev.agdroid.ui

import androidx.compose.runtime.rememberUpdatedState

import android.annotation.SuppressLint
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.agdroid.core.PageBridge
import kotlin.concurrent.thread
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.agdroid.R
import dev.agdroid.core.MarkdownPage
import dev.agdroid.core.PageOrigin
import dev.agdroid.core.PageSource
import dev.agdroid.core.PageTheme
import dev.agdroid.core.PresentationPage
import dev.agdroid.ssh.PageLink
import dev.agdroid.ssh.PageServeClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import androidx.compose.foundation.layout.aspectRatio
import java.io.ByteArrayInputStream
import java.util.Base64
import java.util.UUID

/**
 * Цвета страницы (04 §5.1): темы приложения, а у страницы над терминалом — темы мака, если он её прислал.
 * [sidebar] — боковая панель мака или список сессий телефона; свой фон страницы его не меняет.
 */
data class PageColors(val background: String, val foreground: String, val dark: Boolean, val palette: List<String> = PageTheme.palette(dark),
                      val sidebar: String = background) {
    fun css(styled: Boolean) = PageTheme.css(background, foreground, dark, palette, styled, sidebar)
}

/** Тема терминала мака для страниц над ним (iOS `TerminalScreen.pageTheme`); у прочих страниц — null. */
val LocalHostLook = androidx.compose.runtime.compositionLocalOf<dev.agdroid.core.HostLook?> { null }

/** Без этого AndroidView даёт WRAP_CONTENT, а WebView считает тогда `vh` страницы нулём: `height: 100vh` схлопывается. */
internal fun fillParent() = android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)

internal fun webTheme(dark: Boolean) = if (dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar

private fun Color.hex() = "#%06x".format(toArgb() and 0xffffff)

@Composable
fun pageColors(backgroundColor: String? = null): PageColors {
    val mode by Appearance.theme
    LocalHostLook.current?.let { look ->
        val host = terminalColors(resolveTheme(mode, isSystemInDarkTheme()), look)
        val bg = PageTheme.hex(backgroundColor) ?: host.getProperty("background")
        val dark = PageTheme.isDark(bg)
        return PageColors(bg, host.getProperty("foreground"), dark,
            PageTheme.palette(dark).mapIndexed { i, own -> look.palette.getOrNull(i)?.let(PageTheme::hex) ?: own },
            PageTheme.hex(look.sidebarBackground) ?: host.getProperty("background"))
    }
    // фон, заданный странице (`--background-color`), и читаемый на нём текст
    PageTheme.hex(backgroundColor)?.let { bg ->
        val dark = PageTheme.isDark(bg)
        return PageColors(bg, (if (dark) Palettes.dark else Palettes.light).onBackground.hex(), dark, sidebar = MaterialTheme.colorScheme.background.hex())
    }
    val dark = resolveTheme(mode, isSystemInDarkTheme()) != ThemeMode.LIGHT
    return PageColors(MaterialTheme.colorScheme.background.hex(), MaterialTheme.colorScheme.onBackground.hex(), dark)
}

/**
 * Страница не получает файлы (как iOS `fileGuardScript`, 04 §5.8): клик по `<input type=file>`, брошенный и вставленный
 * файл гасятся. Поэтому `page.accept` телефон объявляет, а файлы в страницу не идут. Выбора файла у WebView и так нет
 * (нет `onShowFileChooser`), скрипт — второй слой; перетаскивание файлов снаружи режет ещё и `OnDragListener`.
 */
const val FILE_GUARD = """(()=>{const stop=e=>{e.preventDefault();e.stopImmediatePropagation()};
const files=e=>!!e.dataTransfer&&Array.from(e.dataTransfer.types||[]).includes('Files');
addEventListener('click',e=>{if(e.composedPath().some(n=>n instanceof HTMLInputElement&&n.type==='file'))stop(e)},true);
for(const t of['dragenter','dragover'])addEventListener(t,e=>{if(files(e))e.stopImmediatePropagation()},true);
addEventListener('drop',e=>{if(files(e))stop(e)},true);
addEventListener('paste',e=>{const i=e.clipboardData?Array.from(e.clipboardData.items):[];if(i.some(x=>x.kind==='file'))stop(e)},true)})();"""

/** Вставка темы и viewport в HTML-файл страницы: `<style id="agterm-theme">` первым в документе. */
fun injectTheme(html: String, css: String, nonce: String? = null, script: String = "", noScript: Boolean = false, offline: Boolean = false): String {
    val viewport = if (Regex("<meta[^>]+name\\s*=\\s*[\"']?viewport", RegexOption.IGNORE_CASE).containsMatchIn(html)) ""
        else "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
    val n = nonce?.let { " nonce=\"$it\"" }.orEmpty()
    // без --js страница получает политику и первым же тегом: заголовок ответа WebView применяет не во всех версиях
    val rules = if (offline) dev.agdroid.core.OfflinePage.POLICY else if (nonce != null && noScript) dev.agdroid.core.PageBridge.noScriptPolicy(nonce) else null
    val policy = rules?.let { "<meta http-equiv=\"Content-Security-Policy\" content=\"$it\">" }.orEmpty()
    val tag = "$policy$viewport<style id=\"agterm-theme\">$css</style><script$n>$FILE_GUARD</script>" +
        if (script.isNotEmpty()) "<script$n>$script</script>" else ""
    // без <head> — после <!doctype>: тег перед ним включил бы режим совместимости, и страница разметилась бы иначе (iOS `DocumentPage.withPolicy`)
    val at = Regex("<head(\\s[^>]*)?>", RegexOption.IGNORE_CASE).find(html) ?: Regex("^\uFEFF?[\\t\\n\\f\\r ]*<!doctype[^>]*>", RegexOption.IGNORE_CASE).find(html)
    val cut = at?.let { it.range.last + 1 } ?: 0
    return html.substring(0, cut) + tag + html.substring(cut)
}

/** Markdown-страница целиком: `.md` и картинки по каналу, HTML из ассетов (04 §5.4). */
suspend fun buildMarkdown(fetch: (String) -> PageServeClient.Response, path: String, assets: (String) -> String, css: String, links: Boolean = false, root: String? = null): String =
    withContext(Dispatchers.IO) {
        val md = fetch(path).body
        require(md.size <= MarkdownPage.MAX_BYTES) { "markdown is over 4 MiB" }
        val text = md.toString(Charsets.UTF_8)
        var total = 0
        val images = MarkdownPage.imageReferences(text, MarkdownPage.folderOf(path), root ?: MarkdownPage.folderOf(path)).mapNotNull { img ->
            val r = runCatching { fetch(img.path) }.getOrNull() ?: return@mapNotNull null
            if (!r.mimeType.startsWith("image/") || total + r.body.size > MarkdownPage.MAX_IMAGE_BYTES) return@mapNotNull null
            total += r.body.size
            img.reference to "data:${r.mimeType};base64," + Base64.getEncoder().encodeToString(r.body)
        }
        MarkdownPage.html(text, images, assets("markdown/page.css"),
            listOf(assets("markdown/markdown-it-14.1.0.min.js"), assets("markdown/highlight-11.11.1.min.js"), assets("markdown/render.js")),
            UUID.randomUUID().toString().replace("-", ""), css, links)
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PageScreen(title: String, subtitle: String?, link: PageLink, onBack: () -> Unit, actions: @Composable (live: Boolean) -> Unit = {}) {
    val phase by link.state.collectAsState()
    DisposableEffect(link) { link.start(); onDispose { link.close() } }
    val page = when (val p = phase) {
        is PageLink.Phase.Live -> p.page
        is PageLink.Phase.Reconnecting -> p.page
        else -> null
    }
    // прокрутили страницу вниз — панели уходят, вверх — возвращаются
    var barsHidden by remember(page?.page) { mutableStateOf(false) }
    // страница-ссылка уходит с сайта, по которому названа сессия: в шапке — её заголовок и чей сайт сейчас (iOS PageView)
    val web = page?.source is PageSource.Url
    var heading by remember(page?.page) { mutableStateOf<String?>(null) }
    var site by remember(page?.page) { mutableStateOf<String?>(null) }
    // пока связи не было, странице не достались файлы: загружаем её снова (iOS `PanePages.rejoin`)
    var again by remember(link) { mutableStateOf(0) }
    LaunchedEffect(phase) { if (phase is PageLink.Phase.Live && link.takeMissed()) again++ }
    Scaffold(
        topBar = { if (!barsHidden || page == null) {
            TopAppBar(
                title = {
                    Column {
                        Text(dev.agdroid.core.TextSymbols.plain(heading?.takeIf { web } ?: title), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(listOfNotNull(subtitle, site?.takeIf { web } ?: page?.identity).joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
                // свои команды мака, как в iOS PageView; пока страница не на связи, запуск только заменил бы её ошибкой
                actions = { actions(phase is PageLink.Phase.Live) },
            )
        } },
    ) { inner ->
        Column(Modifier.padding(inner).fillMaxSize()) {
            val ctx = LocalContext.current
            when (val p = phase) {
                is PageLink.Phase.Reconnecting -> Banner(stringResource(R.string.phase_reconnecting, p.reason.get(ctx)))
                PageLink.Phase.Gone -> {
                    Message(stringResource(R.string.page_gone, title, subtitle.orEmpty()), action = stringResource(R.string.back), onAction = onBack)
                    return@Column
                }
                is PageLink.Phase.Failed -> {
                    Message(p.reason.get(ctx), action = stringResource(R.string.back), onAction = onBack)
                    return@Column
                }
                else -> {}
            }
            if (page == null) { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }; return@Column }
            if (!PageLink.supported(page.source)) {
                Message(stringResource(R.string.page_unsupported, (page.source as? PageSource.Other)?.kind ?: "review"), action = stringResource(R.string.back), onAction = onBack)
                return@Column
            }
            PageWeb(page, link::fetch, bridge = link::bridge, ownSession = link.session, onBars = { barsHidden = it }, barsHidden = barsHidden,
                again = again, online = phase is PageLink.Phase.Live, onLoad = { load, address ->
                    if (load.load == "loading") heading = null
                    load.title?.let { heading = it }
                    dev.agdroid.core.PageRules.site(address)?.let { site = it }
                })
        }
    }
}

@Composable
private fun Banner(text: String) = Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).testTag("page-banner"),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
    Text(text, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun Message(text: String, action: String, onAction: () -> Unit) =
    Column(Modifier.fillMaxSize().padding(24.dp).testTag("page-message"), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(text, style = MaterialTheme.typography.bodyLarge)
        Button(onClick = onAction, Modifier.padding(top = 16.dp)) { Text(action) }
    }

/** Что WebView сообщает о загрузке: маку уходит в `page.state` страницы панели. */
data class WebLoad(val load: String, val title: String? = null, val error: String? = null, val canGoBack: Boolean = false, val canGoForward: Boolean = false)

/** Управление WebView снаружи (команды мака для страницы панели). */
class PageControl {
    internal var web: WebView? = null
    internal var reloadOriginal: (() -> Unit)? = null
    fun back() = web?.goBack()
    fun forward() = web?.goForward()
    fun reload() { web?.reload() ?: reloadOriginal?.invoke() }
    fun reloadOriginal() = reloadOriginal?.invoke()
}

/** Текстовая страница: экранированный текст, строки с якорями, прокрутка к [line]. */
fun textHtml(text: String, line: Int?, css: String): String {
    val body = text.split('\n').mapIndexed { i, l -> "<span id=\"L${i + 1}\">${MarkdownPage.escaped(l)}</span>" }.joinToString("\n")
    val jump = line?.let { "<script>document.getElementById('L$it')?.scrollIntoView({block:'center'});var e=document.getElementById('L$it');if(e)e.style.background='color-mix(in srgb, var(--agterm-color-3) 30%, transparent)';</script>" } ?: ""
    return "<!doctype html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
        "<style id=\"agterm-theme\">$css</style><style>html{background-color:var(--agterm-background)}body{margin:0;padding:12px}" +
        "pre{margin:0;font:13px/1.45 ui-monospace,monospace;white-space:pre-wrap;overflow-wrap:anywhere}</style></head>" +
        "<body><pre>$body</pre>$jump</body></html>"
}

/** Картинка во всю ширину на фоне темы, по высоте — по центру окна; [src] — data-URI. */
fun imageHtml(src: String, css: String) =
    "<!doctype html><html><head><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"><style id=\"agterm-theme\">$css</style>" +
        "<style>html,body{margin:0;background-color:var(--agterm-background)}img{display:block;width:100%;height:auto}</style></head><body><img src=\"${MarkdownPage.escaped(src)}\">" +
        "<script>function c(){var i=document.images[0];document.body.style.paddingTop=Math.max(0,(innerHeight-i.offsetHeight)/2)+'px'}" +
        "addEventListener('resize',c);document.images[0].addEventListener('load',c);c()</script></body></html>"

internal fun forbidden() = WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))

/** Своя команда page-строки (iOS `PanePages.ownCommand`): null — выполнена, иначе отказ, как его дал бы мак. */
private fun ownCommand(view: WebView, control: PageControl, own: PageBridge.Own): String? = when (own) {
    is PageBridge.Own.Reload -> { if (own.current) view.reload() else control.reloadOriginal(); null }
    is PageBridge.Own.Navigate -> when (own.to) {
        "back" -> if (view.canGoBack()) { view.goBack(); null } else PageBridge.noHistory("back")
        "forward" -> if (view.canGoForward()) { view.goForward(); null } else PageBridge.noHistory("forward")
        "browser", "finder" -> PageBridge.REMOTE_FILE
        else -> PageBridge.NAVIGATION
    }
    is PageBridge.Own.Invalid -> own.error
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun PageWeb(
    page: PresentationPage,
    fetch: (String) -> PageServeClient.Response,
    modifier: Modifier = Modifier,
    showNavigation: Boolean = page.navigation,
    control: PageControl = remember { PageControl() },
    onLoad: (WebLoad, String?) -> Unit = { _, _ -> },
    /** Страница ещё открыта (только скрыта): её куки и вход оставляем до закрытия. */
    stillOpen: () -> Boolean = { false },
    /** Запрос страницы к маку (`bridge`): у `file`-страниц кнопки `data-agterm` и `agterm.request`; null — моста нет. */
    bridge: ((String) -> String)? = null,
    /** Page-строка: свою перезагрузку и навигацию без адреса страница делает здесь (iOS `ownCommandsLocal`), ответ — с этим id. */
    ownSession: String? = null,
    /** Отказ мака на запрос страницы: панель показывает причину поверх страницы ([dev.agdroid.core.Panels.phoneRefusals]). */
    onRefused: ((String) -> Unit)? = null,
    /** Поля не берут клавиатуру, как у панели мака ([dev.agdroid.core.Panels.TEXT_GUARD]). */
    refusesText: Boolean = false,
    /** Страница сама закрылась (`window.close()`): панель закрывают на маке. */
    onClose: (() -> Unit)? = null,
    /** Прятать ли панели вокруг страницы ([dev.agdroid.core.ScrollBars]): по прокрутке, у картинки — по нажатию. */
    onBars: ((Boolean) -> Unit)? = null,
    barsHidden: Boolean = false,
    /** Системное «назад» сначала листает историю страницы (iOS #1399); у страницы панели и скрытой — нет: список и терминал над ней. */
    takesBack: Boolean = true,
    /** Выросло — загрузить показанное заново: пока связи не было, до страницы дошло не всё. */
    again: Int = 0,
    /** Канал страницы жив. Без него «назад» и «обновить» заменили бы страницу ошибкой. */
    online: Boolean = true,
    /** Причина понятнее той, что скажет WebView. */
    failure: String? = null,
    /** Файл папки: картинки markdown берутся со всей папки, а не только рядом. */
    root: String? = null,
) {
    if (page.source is PageSource.Pdf) {
        PdfPages(page.source.path, fetch, modifier, control, onLoad)
        // не создавая заново: прежний документ остаётся на экране, пока грузится новый, и место в нём не теряется
        return LaunchedEffect(again) { if (again > 0) control.reloadOriginal() }
    }
    if (page.source is PageSource.Text) {
        val t = remember(page.page) { TextController(log = false, follow = false, path = page.source.path) }
        return key(again) { TextPageView(page, fetch, null, t, modifier, onLoad = onLoad) }
    }
    val ctx = LocalContext.current
    val colors = pageColors(page.backgroundColor)
    // WebView создаётся один раз, а тема меняется: перехватчик берёт цвета отсюда
    val latest = rememberUpdatedState(colors)
    var themed by remember { mutableStateOf<android.view.ContextThemeWrapper?>(null) }
    var web by remember { mutableStateOf<WebView?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var outside by remember { mutableStateOf<Uri?>(null) }
    // система убила процесс страницы (память): этот WebView больше не годится, «Обновить» создаёт новый
    var gone by remember { mutableStateOf(false) }
    val stopped = stringResource(R.string.page_stopped)
    /** Куда вернуть прокрутку, когда страница собрана заново: loadDataWithBaseURL начинает сверху. */
    var place by remember { mutableStateOf(0) }
    var canBack by remember { mutableStateOf(false) }
    var canForward by remember { mutableStateOf(false) }
    // включён только пока есть куда листать: иначе predictive back показал бы уход со страницы, а не случилось бы ничего
    androidx.activity.compose.BackHandler(enabled = takesBack && canBack) { web?.goBack() }
    val origin = PageOrigin.host(page.page)
    val home = (page.source as? PageSource.Url)?.url
    fun allowed(url: String) = home != null && (page.browse || dev.agdroid.core.PageRules.staysHome(url, home))
    val assets = remember { { name: String -> ctx.assets.open(name).bufferedReader().use { it.readText() } } }
    val document = page.source is PageSource.Document
    val links = page.markdownLinks?.takeIf { page.source is PageSource.Markdown }
    val bridged = bridge != null && PageBridge.bridged(page.source) && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
    val nonce = remember(page.page) { java.util.UUID.randomUUID().toString().replace("-", "") }
    val bridgeScript = remember(page.page) { PageBridge.script(page.javascript, panel = refusesText) + if (refusesText) dev.agdroid.core.Panels.TEXT_GUARD else "" }
    val noScript = bridged && !page.javascript
    /** Документ по ссылке markdown-страницы: только `.md` внутри `root`, собранный как первый; всё прочее — 404. */
    fun linkedMarkdown(path: String, mainFrame: Boolean): WebResourceResponse {
        fun refuse(why: String) = WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(why.toByteArray()))
        val src = (page.source as PageSource.Markdown).path
        val file = if (MarkdownPage.normalize(path) == MarkdownPage.normalize(src)) src else MarkdownPage.linkedDocument(path, links!!.root)
        if (!mainFrame || file == null) return refuse("not a linked markdown file")
        return try {
            val html = kotlinx.coroutines.runBlocking { buildMarkdown(fetch, file, assets, latest.value.css(styled = true), links = true) }
            WebResourceResponse("text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(html.toByteArray()))
        } catch (e: Exception) { refuse(e.message ?: e.toString()) }
    }
    // адрес для мака — логический (путь на маке или URL), не наш выдуманный origin
    fun address(url: String?): String? = when {
        url == null -> null
        Uri.parse(url).host == origin -> Uri.parse(url).path?.takeIf { it.length > 1 } ?: when (val s = page.source) {
            is PageSource.Markdown -> s.path; is PageSource.Text -> s.path; is PageSource.Image -> s.path; is PageSource.Document -> s.path; else -> null }
        else -> url
    }

    val bars = rememberUpdatedState(onBars)
    Column(modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth().background(Color(android.graphics.Color.parseColor(colors.background)))) {
            if (!gone) AndroidView(modifier = Modifier.fillMaxSize().testTag("page-web"), factory = { base ->
                // `prefers-color-scheme` страницы WebView берёт из темы контекста, а тема приложения всегда тёмная
                val c = android.view.ContextThemeWrapper(base, webTheme(colors.dark))
                themed = c
                WebView(c).apply {
                    layoutParams = fillParent()
                    PageProfiles.attach(this, page.page, page.persistent)
                    val scroll = dev.agdroid.core.ScrollBars((24 * c.resources.displayMetrics.density).toInt())
                    var told = false
                    fun tell(hidden: Boolean) { if (hidden != told) { told = hidden; bars.value?.invoke(hidden) } }
                    // считается только прокрутка пальцем и её инерция: загрузка, якорь и смена размера страницы тоже двигают её.
                    // Панели меняются, когда палец отпущен: WebView, которому меняют размер под пальцем, сбрасывает прокрутку,
                    // и панели прыгали бы туда-сюда
                    var touching = false
                    var lifted = Long.MIN_VALUE / 2
                    var lastHeight = -1
                    fun byUser() = touching || android.os.SystemClock.uptimeMillis() - lifted < 1500
                    setOnScrollChangeListener { v, _, y, _, oldY ->
                        val resized = v.height != lastHeight
                        lastHeight = v.height
                        if (bars.value != null && byUser() && !resized) scroll.scrolled(y, y - oldY).let { if (!touching) tell(it) }
                    }
                    // картинку обычно не прокрутить: панели прячет и возвращает нажатие
                    val taps = if (page.source !is PageSource.Image) null else android.view.GestureDetector(c, object : android.view.GestureDetector.SimpleOnGestureListener() {
                        override fun onSingleTapConfirmed(e: android.view.MotionEvent): Boolean { if (bars.value != null) tell(scroll.toggle()); return false }
                    })
                    setOnTouchListener { _, e ->
                        when (e.actionMasked) {
                            android.view.MotionEvent.ACTION_DOWN -> touching = true
                            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                                touching = false; lifted = android.os.SystemClock.uptimeMillis()
                                if (bars.value != null) tell(scroll.hidden)
                            }
                        }
                        taps?.onTouchEvent(e); false
                    }
                    // свой JS у markdown и текста (рендер и прокрутка), у HTML и ссылки — по флагу страницы, у документа — никогда
                    // мосту нужен JavaScript и у страницы без --js: её собственные скрипты держит политика (PageBridge.noScriptPolicy)
                    settings.javaScriptEnabled = !document && (page.javascript || bridged || page.source is PageSource.Markdown || page.source is PageSource.Text || page.source is PageSource.Image)
                    settings.domStorageEnabled = page.javascript && !document
                    settings.blockNetworkLoads = document
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    settings.builtInZoomControls = true // щипок; кнопок «+ −» нет
                    settings.displayZoomControls = false
                    runCatching { settings.isAlgorithmicDarkeningAllowed = false }
                    setBackgroundColor(android.graphics.Color.parseColor(colors.background))
                    // снаружи в страницу тащат только текст: файл (uri, картинка) не принимаем
                    setOnDragListener { _, e ->
                        e.action == android.view.DragEvent.ACTION_DRAG_STARTED && e.clipDescription?.let { d ->
                            (0 until d.mimeTypeCount).any { !d.getMimeType(it).startsWith("text/") }
                        } == true
                    }
                    webViewClient = object : WebViewClient() {
                        /** Об ответе с ошибкой WebView сообщает до начала показа этой же страницы: оно не должно стереть ошибку. */
                        private var refused: String? = null

                        // без ответа true система закрывает всё приложение
                        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail?): Boolean {
                            if (web === view) { web = null; control.web = null; canBack = false; canForward = false; loading = false; error = stopped; gone = true }
                            return true
                        }

                        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                            // так WebView сообщает и о своём loadDataWithBaseURL: ответ здесь оставил бы страницу пустой
                            if (request.url.scheme == "data") return null
                            if (document) return forbidden()
                            // отправку формы (POST) shouldOverrideUrlLoading не видит: чужой адрес останавливаем здесь, а по 204 WebView остаётся на странице
                            if (request.url.host != origin) return if (request.isForMainFrame && !allowed(request.url.toString()))
                                WebResourceResponse("text/plain", "utf-8", 204, "No Content", emptyMap(), ByteArrayInputStream(ByteArray(0))) else null
                            val path = request.url.path ?: return null
                            if (links != null) return linkedMarkdown(path, request.isForMainFrame)
                            return try {
                                val r = fetch(path)
                                val (mime, charset) = r.mimeType.split(";").let { it[0].trim() to it.getOrNull(1)?.substringAfter("charset=")?.trim() }
                                val body = if (mime == "text/html" && request.isForMainFrame)
                                    injectTheme(r.body.toString(Charsets.UTF_8), latest.value.css(styled = true), nonce.takeIf { bridged },
                                        if (bridged) bridgeScript else "", noScript).toByteArray() else r.body
                                val headers = mapOf("Cache-Control" to "no-store") +
                                    if (noScript) mapOf("Content-Security-Policy" to PageBridge.noScriptPolicy(nonce)) else emptyMap()
                                WebResourceResponse(mime, charset ?: if (mime.startsWith("text/")) "utf-8" else null, 200, "OK",
                                    headers, ByteArrayInputStream(body))
                            } catch (e: Exception) {
                                if ((page.source as? PageSource.Image)?.path == path) view.post { // не favicon.ico, его WebView просит сам
                                    error = e.message ?: e.toString(); loading = false
                                    onLoad(WebLoad("failed", error = error), null)
                                }
                                WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream((e.message ?: "").toByteArray()))
                            }
                        }

                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                            val u = request.url
                            if (u.host == origin && links != null) {
                                // чужая или не-.md ссылка под своим хостом: не переходим вовсе
                                val p = u.path.orEmpty()
                                return MarkdownPage.normalize(p) != MarkdownPage.normalize((page.source as PageSource.Markdown).path) &&
                                    MarkdownPage.linkedDocument(p, links.root) == null
                            }
                            if (u.host == origin && !document) return false
                            val isWeb = u.scheme == "http" || u.scheme == "https"
                            // встроенный кадр (карта, видео) может быть с другого сайта, как в iOS
                            if (home != null && isWeb && (!request.isForMainFrame || allowed(u.toString()))) return false
                            // спрашиваем только по нажатию: скрипт страницы мог бы показывать диалог без конца
                            if (isWeb && (request.hasGesture() || request.isRedirect)) outside = u
                            return true
                        }

                        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                            if (url != null && url == refused) return
                            loading = true; error = null
                            onLoad(WebLoad("loading", canGoBack = view.canGoBack(), canGoForward = view.canGoForward()), address(url))
                        }
                        // и pushState одностраничного приложения: страница со списком и карточкой не перезагружается
                        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                            canBack = view.canGoBack(); canForward = view.canGoForward()
                        }
                        override fun onPageFinished(view: WebView, url: String?) {
                            refused = null
                            if (place > 0) { view.scrollTo(view.scrollX, place); place = 0 }
                            loading = false; canBack = view.canGoBack(); canForward = view.canGoForward()
                            // у документа из loadData WebView подставляет в заголовок адрес («about:blank»): это не заголовок
                            // без <title> WebView отдаёт адрес (у своего хоста — без схемы): это не заголовок.
                            // Markdown со ссылками называем текущим файлом, как строку в полосе.
                            val title = view.title?.takeIf { it.isNotBlank() && it != "about:blank" && it != url && it.trimEnd('/') != url.orEmpty().substringAfter("://").trimEnd('/') && !it.startsWith("https://$origin") && !it.startsWith(origin) }
                                ?: if (links != null) address(url)?.substringAfterLast('/') else null
                            if (error == null) onLoad(WebLoad("loaded", title, canGoBack = canBack, canGoForward = canForward), address(url))
                        }
                        override fun onReceivedError(view: WebView, request: WebResourceRequest, e: WebResourceError) {
                            if (request.isForMainFrame) {
                                error = e.description?.toString(); loading = false
                                onLoad(WebLoad("failed", error = error, canGoBack = view.canGoBack(), canGoForward = view.canGoForward()), address(request.url.toString()))
                            }
                        }
                        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, r: WebResourceResponse) {
                            if (request.isForMainFrame && request.url.host == origin) {
                                refused = request.url.toString()
                                error = "${r.statusCode} ${r.reasonPhrase}"; loading = false
                                onLoad(WebLoad("failed", error = error), address(request.url.toString()))
                            }
                        }
                    }
                    if (bridged) WebViewCompat.addWebMessageListener(this, PageBridge.LISTENER, setOf("https://$origin")) { view, message, _, mainFrame, reply ->
                        val o = runCatching { Json.parseToJsonElement(message.data ?: "").jsonObject }.getOrNull() ?: return@addWebMessageListener
                        val id = (o["id"] as? JsonPrimitive)?.intOrNull ?: return@addWebMessageListener
                        // не view.post: у WebView вне окна (страница скрыта) он ждал бы, пока её покажут
                        fun answer(result: JsonElement?, error: String?) = android.os.Handler(android.os.Looper.getMainLooper()).post { reply.postMessage(PageBridge.answer(id, result, error)) }
                        val body = o["body"] as? JsonObject
                        when {
                            !mainFrame -> answer(null, "requests from frames are refused")
                            body == null -> answer(null, "invalid request")
                            ownSession != null && PageBridge.addressesOwnPage(body) -> {
                                val refusal = ownCommand(view, control, PageBridge.own(body))
                                answer(if (refusal == null) buildJsonObject { put("id", ownSession) } else null, refusal)
                            }
                            // запрос уходит как есть: умолчания (окно, сессия) подставляет мак по месту страницы
                            else -> thread(name = "page-bridge", isDaemon = true) {
                                val (result, error) = try { PageBridge.reply(bridge!!(body.toString())) }
                                    catch (e: PageServeClient.Failed) {
                                        val why = e.message ?: "request failed"
                                        onRefused?.let { tell -> android.os.Handler(android.os.Looper.getMainLooper()).post { tell(why) } }
                                        null to why
                                    }
                                    catch (e: Exception) { null to (e.message ?: "request failed") }
                                answer(result, error)
                            }
                        }
                    }
                    if (onClose != null) webChromeClient = object : android.webkit.WebChromeClient() {
                        override fun onCloseWindow(window: WebView?) { onClose() }
                    }
                    web = this
                    control.web = this
                }
            }, onRelease = { it.destroy(); if (!gone && !page.persistent && !stillOpen()) PageProfiles.drop(page.page) })
            if (error != null) {
                Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(24.dp).testTag("page-error"),
                    verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.page_load_failed), style = MaterialTheme.typography.titleMedium)
                    Text(failure ?: error.orEmpty(), Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(onClick = { error = null; control.reloadOriginal() }, Modifier.padding(top = 16.dp)) { Text(stringResource(R.string.page_reload)) }
                }
            } else if (loading) {
                CircularProgressIndicator(Modifier.align(Alignment.Center).testTag("page-loading"))
            }
        }
        if (showNavigation && (page.source !is PageSource.Markdown || links != null) && !barsHidden) {
            BottomAppBar(Modifier.testTag("page-nav")) {
                IconButton(onClick = { web?.goBack() }, enabled = online && canBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.page_back)) }
                IconButton(onClick = { web?.goForward() }, enabled = online && canForward) { Icon(Icons.AutoMirrored.Filled.ArrowForward, stringResource(R.string.page_forward)) }
                IconButton(onClick = { web?.reload() }, enabled = online) { Icon(Icons.Filled.Refresh, stringResource(R.string.page_reload)) }
            }
        }
    }

    // Загрузка: заново только при смене страницы или темы. WebView — только из главного потока:
    // после IO корутина не обязана на него вернуться (E2E это поймал).
    var generation by remember { mutableStateOf(0) }
    control.reloadOriginal = { error = null; gone = false; generation++ }
    LaunchedEffect(again) {
        if (again == 0) return@LaunchedEffect
        place = web?.scrollY ?: 0
        // у файла и связанных .md — то, что открыто сейчас, а не первая страница
        if (web != null && (page.source is PageSource.File || links != null)) { error = null; web?.reload() } else control.reloadOriginal()
    }
    // тема сменилась при открытой странице; скрипт темы страницы-ссылки действует со следующего перехода
    DisposableEffect(web, colors) {
        val w = web
        w?.setBackgroundColor(android.graphics.Color.parseColor(colors.background))
        themed?.setTheme(webTheme(colors.dark))
        w?.dispatchConfigurationChanged(w.resources.configuration) // тему контекста WebView перечитывает только здесь
        val script = if (w != null && home != null && page.javascript && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT))
            WebViewCompat.addDocumentStartJavaScript(w, PageTheme.script(colors.css(styled = false)), setOf("*")) else null
        onDispose { runCatching { script?.remove() } }
    }
    // ссылку из-за темы не перезагружаем: в ней могла быть набранная форма (iOS `HtmlOverlayPage.applyTheme`); остальные —
    // из-за одного цвета боковой панели: на маке его ведут ползунком, страница возьмёт его со следующей загрузкой
    LaunchedEffect(web, page.source, colors.copy(sidebar = "").takeIf { home == null }, generation) {
        val w = web ?: return@LaunchedEffect
        val base = "https://$origin/"
        try {
            when (val s = page.source) {
                is PageSource.Url -> withContext(Dispatchers.Main) { w.loadUrl(s.url) }
                is PageSource.File -> withContext(Dispatchers.Main) { w.loadUrl(PageOrigin.url(page.page, s.path)) }
                is PageSource.Markdown -> if (links != null) {
                    // со ссылками — настоящая навигация: каждый .md собирает перехват, история и «назад» у WebView
                    withContext(Dispatchers.Main) { w.loadUrl(PageOrigin.url(page.page, s.path)) }
                } else {
                    loading = true
                    val html = buildMarkdown(fetch, s.path, assets, colors.css(styled = true), root = root)
                    withContext(Dispatchers.Main) { w.loadDataWithBaseURL(base, html, "text/html", "utf-8", null) }
                }
                is PageSource.Image -> {
                    loading = true
                    // файл отдаёт перехват: в `data:` большая картинка занимала бы память трижды
                    withContext(Dispatchers.Main) { w.loadDataWithBaseURL(base, imageHtml(PageOrigin.url(page.page, s.path), colors.css(styled = false)), "text/html", "utf-8", null) }
                }
                is PageSource.Text -> {
                    loading = true
                    val text = withContext(Dispatchers.IO) { fetch(s.path).body }
                    require(text.size <= MarkdownPage.MAX_BYTES) { "text is over 4 MiB" }
                    val html = textHtml(text.toString(Charsets.UTF_8), s.line, colors.css(styled = true))
                    withContext(Dispatchers.Main) { w.loadDataWithBaseURL(base, html, "text/html", "utf-8", null) }
                }
                is PageSource.Document -> {
                    loading = true
                    val html = withContext(Dispatchers.IO) { fetch(s.path).body }
                    require(html.size <= MarkdownPage.MAX_BYTES) { "document is over 4 MiB" }
                    withContext(Dispatchers.Main) {
                        w.loadDataWithBaseURL(base, injectTheme(dev.agdroid.core.OfflinePage.seal(html.toString(Charsets.UTF_8)), colors.css(styled = true), offline = true), "text/html", "utf-8", null)
                    }
                }
                is PageSource.Pdf, is PageSource.Other, is PageSource.Forwarded, is PageSource.Review, is PageSource.Folder -> {} // проброс приходит сюда уже ссылкой, проверка и папка — не сюда (PaneOverlay)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e // экран ушёл или загрузка перезапущена: не ошибка страницы
        } catch (e: Exception) {
            error = e.message ?: e.toString(); loading = false
            onLoad(WebLoad("failed", error = error), null)
        }
    }

    outside?.let { u -> OutsideLink(u) { outside = null } }
}

/** Ссылка со страницы уходит в браузер только с согласия. */
@Composable
internal fun OutsideLink(link: Uri, onDone: () -> Unit) {
    val ctx = LocalContext.current
    AlertDialog(onDismissRequest = onDone,
        title = { Text(stringResource(R.string.page_open_browser)) }, text = { Text(link.toString()) },
        confirmButton = { TextButton(onClick = { onDone(); runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, link)) } }) { Text(stringResource(R.string.open)) } },
        dismissButton = { TextButton(onClick = onDone) { Text(stringResource(android.R.string.cancel)) } })
}
