package dev.agdroid.ui

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.WrapText
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.UnfoldLess
import androidx.compose.material.icons.filled.UnfoldMore
import androidx.compose.material.icons.filled.ViewColumn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.TextButton
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.VerticalAlignBottom
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.agdroid.R
import dev.agdroid.core.DiffPage
import dev.agdroid.core.JsonLines
import dev.agdroid.core.LogReport
import dev.agdroid.core.LogTail
import dev.agdroid.core.PageSource
import dev.agdroid.core.PresentationPage
import dev.agdroid.core.TextPage
import dev.agdroid.core.TextState
import dev.agdroid.ssh.PageServeClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * Текстовая и лог-страница (04 §5.7): поиск, перенос строк, у лога — слежение за концом файла.
 * Те же действия приходят с мака (`agtermctl session overlay search|wrap|follow`) и отвечаются `page.result` (§3.3.7).
 * Все вызовы — с главного потока.
 */
class TextController(log: Boolean, follow: Boolean, seed: dev.agdroid.core.TextSeed? = null, path: String = "",
                     /** Изменения одного файла папки: без шапки патча, с номерами строк самого файла (agterm `data-diff="file"`). */
                     private val ofFile: Boolean = false) {
    /** diff — шаги по изменениям и файлам; JSON Lines — раскладка записей. Только у статичной страницы, лог всегда как есть. */
    val isDiff = ofFile || !log && TextPage.isDiff(path)
    val isJsonLines = !ofFile && !log && TextPage.isJsonLines(path)
    /** CSV или TSV открывается колонками, как у мака; состояние, присланное маком, главнее. */
    val isTable = !ofFile && !log && TextPage.isTable(path)
    private val tsv = TextPage.isTsv(path)
    private val grammar = if (log || isDiff) null else TextPage.grammar(path)
    internal val highlights = isDiff || grammar != null
    val expandable = isJsonLines || isTable
    private val _state = MutableStateFlow(TextState(following = if (log) follow else null, log = if (log) LogReport() else null,
        expand = when { isTable -> true; isJsonLines -> false; else -> null })
        .let { seed?.state(it) ?: it })
    val state: StateFlow<TextState> = _state
    val isLog = log
    private var raw: String? = null
    private var sections: List<DiffPage.Section> = emptyList()
    internal var web: WebView? = null
    internal var ready = CompletableDeferred<Unit>()
    /** Пользователь или мак сменил состояние — экран сообщает маку `page.state`. */
    var onChange: (TextState) -> Unit = {}
    /** Мак открыл поиск — экрану показать поле. */
    val searchOpen = MutableStateFlow(_state.value.query != null)

    private fun set(f: (TextState) -> TextState) { val n = f(_state.value); if (n != _state.value) { _state.value = n; onChange(n) } }

    internal suspend fun js(expr: String): String? {
        ready.await()
        val w = web ?: return null
        val answer = CompletableDeferred<String?>()
        waiting += answer
        try { w.evaluateJavascript(expr) { answer.complete(it) }; return answer.await() } finally { waiting -= answer }
    }

    private val waiting = mutableSetOf<CompletableDeferred<String?>>()

    /** WebView больше нет: ответов от него не будет, а команда мака ждала бы вечно. Кто ждал загрузки, дождётся новой страницы. */
    internal fun lost(view: WebView) {
        if (web !== view) return
        web = null
        if (ready.isCompleted) ready = CompletableDeferred()
        waiting.toList().forEach { it.complete(null) }
    }

    private fun pair(r: String?): Pair<Int, Int> {
        val a = r?.let { runCatching { Json.parseToJsonElement(it) as JsonArray }.getOrNull() }
        return ((a?.getOrNull(0) as? JsonPrimitive)?.intOrNull ?: 0) to ((a?.getOrNull(1) as? JsonPrimitive)?.intOrNull ?: 0)
    }

    suspend fun search(query: String) {
        val q = query.take(TextState.MAX_QUERY)
        if (q.isEmpty()) { closeSearch(); return }
        searchOpen.value = true
        val (cur, n) = pair(js("agSearch(${Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(q))})"))
        set { it.copy(query = q, revision = if (it.query == q) it.revision else it.revision + 1, matches = n, current = cur.takeIf { n > 0 }) }
    }

    suspend fun closeSearch() {
        searchOpen.value = false
        js("agSearch('')")
        set { if (it.query == null) it else it.copy(query = null, revision = it.revision + 1, matches = null, current = null) }
    }

    /** Следующее/предыдущее совпадение; null — запроса нет. */
    suspend fun step(forward: Boolean): Pair<Int, Int>? {
        if (_state.value.query == null) return null
        val (cur, n) = pair(js("agStep($forward)"))
        set { it.copy(matches = n, current = cur.takeIf { n > 0 }) }
        return cur to n
    }

    suspend fun setWrap(value: Boolean) { js("agWrap($value)"); set { it.copy(wrap = value) } }

    suspend fun setFollowing(value: Boolean) {
        if (!isLog) return
        set { it.copy(following = value) }
        js("agFollow($value)")
    }

    internal fun scrolled(atBottom: Boolean) { if (isLog && _state.value.following != atBottom) set { it.copy(following = atBottom) } }
    internal fun report(r: LogReport) = set { it.copy(log = r) }

    /** Текст после замены (новый хвост): совпадения пересчитаны страницей. */
    internal suspend fun show(text: String) {
        raw = text
        var shown = text
        val laid = _state.value.expand == true
        if (isJsonLines && laid) shown = JsonLines.format(text, TextPage.MAX_BYTES).text
        if (isTable && laid) shown = dev.agdroid.core.DelimitedText.format(text, tsv, TextPage.MAX_TABLE_BYTES).text
        if (isTable) js("agTable($laid)")
        if (isDiff) {
            // цвета, с которыми дифф сохранили, прячут «+» и «−» в начале строк; свои цвета здесь важнее
            shown = DiffPage.stripEscapes(shown.replace("\r\n", "\n").replace('\r', '\n'))
            var lines = shown.split('\n')
            var kinds = DiffPage.kinds(lines)
            sections = DiffPage.sections(shown)
            // файл, сменивший тип, git печатает двумя: тогда с шапками, иначе их не различить
            val single = ofFile && sections.size == 1
            if (single) {
                val first = kinds.indexOfFirst { it != 'h' }.coerceAtLeast(0)
                lines = lines.drop(first); kinds = kinds.copyOfRange(first, kinds.size); shown = lines.joinToString("\n")
                sections = listOf(sections[0].copy(line = 0))
            }
            val blocks = DiffPage.blocks(kinds)
            js("agDiff(${str(String(kinds))},${Json.encodeToString(blocks.map { listOf(it[0], it[1]) })},${Json.encodeToString(sections.map { it.line })},${Json.encodeToString(sections.map { TextPage.grammar(it.path) })},$single)")
            set { st -> st.copy(changes = TextState.Changes(blocks.size, st.changes?.current?.takeIf { it <= blocks.size && ofFile } ?: 0),
                files = sections.firstOrNull()?.takeIf { !single }?.let { TextState.Files(sections.size, 1, it.path) }) }
        }
        val (cur, n) = pair(js("agUpdate(${str(shown)},${Json.encodeToString(grammar)},${!isLog && !laid})"))
        if (_state.value.query != null) set { it.copy(matches = n, current = cur.takeIf { n > 0 }) }
    }

    private fun str(v: String) = Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(v))

    /** Разложить или собрать записи JSON Lines: страница перерисовывается, поиск пересчитывается. */
    suspend fun setExpand(value: Boolean) {
        if (!expandable) return
        set { it.copy(expand = value) }
        raw?.let { show(it) }
        _state.value.query?.let { search(it) }
    }

    /** Следующее/предыдущее изменение diff: (текущее с 1, всего); null — изменений нет. */
    suspend fun stepChange(forward: Boolean): TextState.Changes? {
        val total = _state.value.changes?.count ?: 0
        if (!isDiff || total == 0) return null
        val r = js("agChange($forward)")
        val a = r?.let { runCatching { Json.parseToJsonElement(it) as JsonArray }.getOrNull() }
        val cur = (a?.getOrNull(0) as? JsonPrimitive)?.intOrNull ?: return null
        val file = (a.getOrNull(1) as? JsonPrimitive)?.intOrNull ?: 0
        val ch = TextState.Changes(total, cur)
        set { it.copy(changes = ch, files = fileState(file) ?: it.files) }
        return ch
    }

    /** Перейти к файлу патча: номер с 1 или путь, как в списке; null — такого нет. */
    suspend fun goFile(target: String): TextState.Files? {
        val index = if (target.isNotEmpty() && target.all { it.isDigit() }) target.toIntOrNull()?.minus(1) ?: -1
            else sections.indexOfFirst { it.path == target }
        if (index !in sections.indices) return null
        js("agFile($index)")
        val f = fileState(index + 1)
        set { it.copy(files = f) }
        return f
    }

    private fun fileState(n: Int) = sections.getOrNull(n - 1)?.let { TextState.Files(sections.size, n, it.path) }
    val fileList: List<String> get() = sections.map { it.path }
}

/**
 * HTML текстовой страницы: стиль и скрипт из `assets/text`, подсветка кода — highlight.js markdown-страниц, если нужна.
 * Без `minimum-scale` длинная строка увеличивает `innerHeight`, и скрипт считает видимым то, что под экраном.
 */
fun textPageHtml(css: String, highlight: Boolean, asset: (String) -> String): String =
    """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1, minimum-scale=1">
<style id="agterm-theme">$css</style><style>${asset("text/page.css")}</style></head><body><pre id="t"></pre>
<script>${if (highlight) asset("markdown/highlight-11.11.1.min.js") else ""}</script><script>${asset("text/page.js")}</script></body></html>"""

/**
 * Текстовая страница: файл целиком или, у лога, хвост раз в секунду, пока страница следит за концом и видна ([active]).
 * [tail] — чтение хвоста через канал (null — не лог).
 */
@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
@Composable
fun TextPageView(
    page: PresentationPage,
    fetch: (String) -> PageServeClient.Response,
    tail: ((kotlinx.serialization.json.JsonObject?) -> PageServeClient.LogRead?)?,
    controller: TextController,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    /** Выросло — прочитать файл заново, не теряя места. */
    revision: Int = 0,
    onLoad: (WebLoad, String?) -> Unit = { _, _ -> },
) {
    val src = page.source as PageSource.Text
    val colors = pageColors(page.backgroundColor)
    val state by controller.state.collectAsState()
    val searchOpen by controller.searchOpen.collectAsState()
    val scope = rememberCoroutineScope()
    var loadedOnce by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    // система убила процесс страницы (память): создаём WebView заново и показываем текст ещё раз
    var generation by remember { mutableStateOf(0) }
    var goneAt by remember { mutableStateOf(-10_000L) }
    var dead by remember { mutableStateOf(false) }
    val stopped = stringResource(R.string.page_stopped)
    val binary = stringResource(R.string.text_binary)

    Column(modifier.fillMaxSize()) {
        TextTools(controller, state, searchOpen, onSearch = { scope.launch { controller.search(it) } },
            onOpenSearch = { controller.searchOpen.value = true })
        Box(Modifier.weight(1f).fillMaxWidth().background(Color(android.graphics.Color.parseColor(colors.background)))) {
            if (!dead) androidx.compose.runtime.key(generation) { AndroidView(modifier = Modifier.fillMaxSize().testTag("page-text"), factory = { c ->
                WebView(c).apply {
                    layoutParams = fillParent()
                    settings.javaScriptEnabled = true
                    settings.blockNetworkLoads = true
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    runCatching { settings.isAlgorithmicDarkeningAllowed = false }
                    setBackgroundColor(android.graphics.Color.parseColor(colors.background))
                    val main = Handler(Looper.getMainLooper())
                    addJavascriptInterface(object {
                        @JavascriptInterface fun scrolled(at: Boolean) { main.post { controller.scrolled(at) } }
                    }, "Agdroid")
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String?) { controller.ready.complete(Unit) }
                        // без ответа true система закрывает всё приложение
                        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail?): Boolean {
                            if (controller.web === view) {
                                controller.lost(view)
                                val now = android.os.SystemClock.elapsedRealtime()
                                // упал сразу после прошлого раза: эта страница роняет его сама, по кругу не открываем
                                if (now - goneAt < 10_000) { dead = true; error = stopped; onLoad(WebLoad("failed", error = stopped), src.path) }
                                else { goneAt = now; loadedOnce = false; generation++ }
                            }
                            return true
                        }
                    }
                    if (controller.ready.isCompleted) controller.ready = CompletableDeferred()
                    controller.web = this
                    loadDataWithBaseURL("https://text.agterm-page.invalid/", textPageHtml(colors.css(styled = true), controller.highlights) { n -> c.assets.open(n).bufferedReader().use { it.readText() } }, "text/html", "utf-8", null)
                }
            }, onRelease = { controller.lost(it); it.destroy() }) }
            error?.let { Text(it, Modifier.align(Alignment.Center).padding(24.dp), color = MaterialTheme.colorScheme.error) }
        }
    }

    // тема сменилась при открытой странице
    LaunchedEffect(controller, colors, generation) {
        controller.js("agTheme(${Json.encodeToString(colors.css(styled = true))})")
        controller.web?.setBackgroundColor(android.graphics.Color.parseColor(colors.background))
    }
    // начальные перенос и слежение
    LaunchedEffect(controller, generation) {
        controller.js("agWrap(${state.wrap})")
        if (controller.isLog) controller.js("agFollow(${state.following == true})")
    }
    // после перезагрузки страница новая: вернуть поиск
    LaunchedEffect(controller, loadedOnce, generation) { state.query?.let { if (loadedOnce || tail == null) controller.search(it) } }

    val read by androidx.compose.runtime.rememberUpdatedState(fetch)
    val loaded by androidx.compose.runtime.rememberUpdatedState(onLoad)
    var first by remember(generation) { mutableStateOf(true) }
    if (tail == null) LaunchedEffect(page.page, generation, revision) {
        try {
            val body = withContext(Dispatchers.IO) { read(src.path).body }
            require(body.size <= TextPage.MAX_BYTES) { "text is over 4 MiB" }
            controller.show(requireNotNull(TextPage.validate(body)) { binary })
            error = null
            if (first) src.line?.let { controller.js("agLine($it)") }
            first = false
            loaded(WebLoad("loaded", title = null), src.path)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            error = e.message ?: e.toString(); loaded(WebLoad("failed", error = error), src.path)
        }
    } else {
        val following = state.following == true
        val maxLines = page.textLog?.tail ?: TextPage.DEFAULT_TAIL
        LaunchedEffect(page.page, following && active, generation) {
            var stamp: kotlinx.serialization.json.JsonObject? = null
            var report = state.log ?: LogReport()
            // первый раз читаем всегда; дальше — раз в секунду, пока следим и страница видна
            if (loadedOnce && !(following && active)) return@LaunchedEffect
            while (true) {
                try {
                    val read = withContext(Dispatchers.IO) { tail(stamp) }
                    if (read != null) {
                        stamp = read.stamp
                        val snap = LogTail.snapshot(read.bytes, read.offset, maxLines)
                        report = if (snap == null) report.copy(unreadable = true, waiting = false)
                        else { controller.show(snap.text); LogReport(snap.lines, snap.clipped) }
                        controller.report(report)
                    }
                    if (!loadedOnce) { loadedOnce = true; onLoad(WebLoad("loaded", title = null), src.path) }
                } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) {
                    stamp = null
                    report = report.copy(waiting = true, unreadable = false); controller.report(report)
                    if (!loadedOnce) { loadedOnce = true; onLoad(WebLoad("loaded", title = null), src.path) }
                }
                if (!(following && active)) break
                delay(1000)
            }
        }
    }
}

@Composable
internal fun TextTools(c: TextController, s: TextState, searchOpen: Boolean, onSearch: (String) -> Unit, onOpenSearch: () -> Unit) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf(s.query.orEmpty()) }
    // эхо своих же запросов приходит с опозданием и затирало бы набранное: из состояния берём только чужой запрос (мака)
    val sent = remember { mutableSetOf<String>() }
    LaunchedEffect(s.query) { val q = s.query; if (q != null && q != query && q !in sent) query = q }
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onOpenSearch, Modifier.testTag("text-search")) { Icon(Icons.Filled.Search, stringResource(R.string.text_search)) }
            IconToggleButton(s.wrap, { v -> scope.launch { c.setWrap(v) } }, Modifier.testTag("text-wrap")) {
                Icon(Icons.AutoMirrored.Filled.WrapText, stringResource(R.string.text_wrap),
                    tint = if (s.wrap) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (c.expandable) {
                IconToggleButton(s.expand == true, { v -> scope.launch { c.setExpand(v) } }, Modifier.testTag("text-expand")) {
                    Icon(when { c.isTable -> Icons.Filled.ViewColumn; s.expand == true -> Icons.Filled.UnfoldLess; else -> Icons.Filled.UnfoldMore },
                        stringResource(if (c.isTable) R.string.text_columns else R.string.text_expand),
                        tint = if (s.expand == true) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            val ch = s.changes
            if (c.isDiff && ch != null && ch.count > 0) {
                IconButton(onClick = { scope.launch { c.stepChange(false) } }, Modifier.testTag("text-change-prev")) {
                    Icon(Icons.Filled.KeyboardArrowUp, stringResource(R.string.text_change_prev)) }
                IconButton(onClick = { scope.launch { c.stepChange(true) } }, Modifier.testTag("text-change-next")) {
                    Icon(Icons.Filled.KeyboardArrowDown, stringResource(R.string.text_change_next)) }
                Text(if (ch.current == 0) pluralStringResource(R.plurals.text_changes, ch.count, ch.count)
                    else stringResource(R.string.text_change_of, ch.current, ch.count),
                    Modifier.testTag("text-changes"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val log = s.log
            Text(
                when {
                    log == null -> ""
                    log.unreadable -> stringResource(R.string.log_unreadable)
                    log.waiting -> stringResource(R.string.log_waiting)
                    else -> stringResource(R.string.log_lines, log.lines)
                },
                Modifier.weight(1f).padding(start = 4.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val files = s.files
            if (c.isDiff && files != null && files.count > 1) {
                var menu by remember { mutableStateOf(false) }
                Box {
                    TextButton(onClick = { menu = true }, Modifier.widthIn(max = 280.dp).testTag("text-files")) {
                        Icon(Icons.Filled.Description, null, Modifier.size(18.dp))
                        Text(" ${files.current}/${files.count} " + files.path.substringAfterLast('/'), maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium)
                    }
                    DropdownMenu(menu, { menu = false }) {
                        c.fileList.forEachIndexed { i, path ->
                            DropdownMenuItem(text = { Text("${i + 1}. $path", maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                fontWeight = if (i + 1 == files.current) androidx.compose.ui.text.font.FontWeight.Bold else null) },
                                onClick = { menu = false; scope.launch { c.goFile("${i + 1}") } })
                        }
                    }
                }
            }
            if (c.isLog) {
                FilledTonalIconToggleButton(s.following == true, { v -> scope.launch { c.setFollowing(v) } }, Modifier.testTag("text-follow")) {
                    Icon(Icons.Filled.VerticalAlignBottom, stringResource(if (s.following == true) R.string.log_following else R.string.log_paused))
                }
            }
        }
        val focus = remember { androidx.compose.ui.focus.FocusRequester() }
        // открыли поиск — ввод сразу в поле, а не в терминал под страницей
        // поиск, пришедший с переноса страницы, клавиатуру не поднимает: только открытый сейчас
        val openedAtStart = remember { searchOpen }
        LaunchedEffect(searchOpen) { if (searchOpen && !openedAtStart) runCatching { focus.requestFocus() } }
        if (searchOpen) Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(query, { query = it; sent += it; onSearch(it) }, Modifier.weight(1f).focusRequester(focus).testTag("text-query"), singleLine = true,
                placeholder = { Text(stringResource(R.string.text_search)) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
                keyboardActions = KeyboardActions(onSearch = { scope.launch { c.step(true) } }),
                suffix = { s.matches?.let { m -> Text(if (m == 0) "0" else "${s.current ?: 0}/$m", Modifier.testTag("text-matches")) } })
            IconButton(onClick = { scope.launch { c.step(false) } }, enabled = (s.matches ?: 0) > 0) { Icon(Icons.Filled.KeyboardArrowUp, stringResource(R.string.text_prev)) }
            IconButton(onClick = { scope.launch { c.step(true) } }, enabled = (s.matches ?: 0) > 0) { Icon(Icons.Filled.KeyboardArrowDown, stringResource(R.string.text_next)) }
            IconButton(onClick = { query = ""; scope.launch { c.closeSearch() } }) { Icon(Icons.Filled.Close, stringResource(R.string.text_search_close)) }
        }
    }
}

/** Текстовая команда мака (04 §3.3.6) над текстовой страницей; ответ — `page.result`. */
suspend fun TextController?.run(c: dev.agdroid.core.Presentation.PageCommand, isText: Boolean): Triple<Boolean, String?, String?> {
    val t = this
    fun fail(e: String) = Triple(false, null, e)
    if (t == null || !isText) return when (c.action) {
        "follow" -> fail("no log page"); "changes", "files" -> fail("no diff page"); "expand" -> fail("no JSON Lines page")
        else -> fail("no text page")
    }
    return when (c.action) {
        "follow" -> if (!t.isLog) fail("no log page") else {
            val v = TextPage.desired(c.toggle, t.state.value.following == true); t.setFollowing(v)
            Triple(true, if (v) "following" else "paused", null)
        }
        "wrap" -> { val v = TextPage.desired(c.toggle, t.state.value.wrap); t.setWrap(v); Triple(true, if (v) "wrapped" else "unwrapped", null) }
        "search" -> when {
            c.query != null -> { t.search(c.query); Triple(true, null, null) }
            c.step == "close" -> { t.closeSearch(); Triple(true, null, null) }
            c.step == "next" || c.step == "prev" -> t.step(c.step == "next")?.let { (cur, n) -> Triple(true, "$cur of $n", null) }
                ?: fail("no search query: set one first")
            else -> fail("invalid search")
        }
        "expand" -> when {
            t.isLog -> fail("log page: expand works on a static page")
            !t.expandable -> fail("no JSON Lines page")
            else -> { val v = TextPage.desired(c.toggle, t.state.value.expand == true); t.setExpand(v); Triple(true, if (v) "expanded" else "collapsed", null) }
        }
        "changes" -> when {
            !t.isDiff -> fail("no diff page")
            else -> t.stepChange(c.step != "prev")?.let { Triple(true, "${it.current} of ${it.count}", null) } ?: fail("no changes")
        }
        "files" -> when {
            !t.isDiff -> fail("no diff page")
            else -> { val target = c.file.orEmpty(); t.goFile(target)?.let { Triple(true, "${it.current} of ${it.count}: ${it.path}", null) } ?: fail("no file $target") }
        }
        else -> fail("no diff page")
    }
}

