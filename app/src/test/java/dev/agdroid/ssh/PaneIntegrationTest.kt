package dev.agdroid.ssh

import com.termux.terminal.RemotePty
import dev.agdroid.core.CatalogEndpoint
import dev.agdroid.core.CatalogPane
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Терминал панели против настоящего sshd с подставным zmx attach (docs/protocol/01 §3). */
class PaneIntegrationTest {
    private val mac = FakeMac()
    private val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
    private val pane = CatalogPane(
        "11111111-1111-1111-1111-111111111111", "agterm-11111111111111111111111111111111",
        CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
    )
    private var controller: PaneController? = null

    @After fun tearDown() { controller?.close(); Thread.sleep(200); mac.close() }

    /** Вместо эмулятора: копит вывод и, как эмулятор, вынимает отчёты о роли из OSC 2. */
    private inner class Screen(val c: PaneController) : RemotePty.Sink {
        val text = StringBuffer()
        val exits = CopyOnWriteArrayList<Int>()
        val grids = CopyOnWriteArrayList<String>()
        override fun onGrid(columns: Int, rows: Int) { grids += "${columns}x$rows" }
        private val osc = Regex("\u001b]2;zmx-role;([^\u001b]*)\u001b\\\\")
        override fun onBytes(data: ByteArray, count: Int) {
            val chunk = String(data, 0, count, Charsets.UTF_8)
            text.append(osc.replace(chunk) { c.onRoleReport(it.groupValues[1]); "" })
        }
        override fun onExit(code: Int) { exits += code }
    }

    private fun open(agent: Boolean = true, deadline: Long = 10_000, keepHostSize: Boolean = false): Pair<PaneController, Screen> {
        val c = PaneController(
            { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            pane, agent, openDeadlineMs = deadline, redrawDelayMs = 100, backoffMs = { 100 }, keepHostSize = { keepHostSize },
        )
        controller = c
        val screen = Screen(c)
        c.start(50, 26, screen)
        return c to screen
    }

    private fun waitFor(seconds: Long = 5, what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + seconds * 1000
        while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(30) }
        throw AssertionError("не дождались: $what")
    }

    @Test fun claimsLeadAndTypes() {
        val (c, screen) = open()
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }
        assertTrue(mac.attaches[0].contains("'ZMX_MANAGED_CLAIM=1'"))
        assertEquals("50x26", mac.attachSizes[0])
        // отчёт о роли не попал на экран; Live наступает ещё до того, как экран возьмёт этот же кусок
        waitFor(what = "hello") { screen.text.toString() == "hello" }
        // агенту после захвата уходит Ctrl+L
        assertEquals(0x0c, mac.attachInput.poll(3, TimeUnit.SECONDS))
        c.write("ls".toByteArray(), 0, 2)
        assertEquals('l'.code, mac.attachInput.poll(3, TimeUnit.SECONDS))
        assertEquals('s'.code, mac.attachInput.poll(3, TimeUnit.SECONDS))
        c.resize(60, 30)
        waitFor(what = "window-change") { mac.attachSizes.contains("60x30") }
    }

    // отказ ключу: одна попытка и причина на экране, а не стук раз в две секунды до блокировки
    @Test fun aRefusedKeyIsOfferedOnceUntilTakenBack() {
        mac.allowed.clear()
        val (c, _) = open()
        waitFor(what = "Failed") { c.state.value is PaneController.Phase.Failed }
        assertEquals(PaneController.Phase.Failed(dev.agdroid.core.UiText.of(dev.agdroid.R.string.key_refused)), c.state.value)
        assertTrue("попыток входа: ${mac.authAttempts.get()}", mac.authAttempts.get() <= 1)
        mac.allowed += ecOpenSsh(phone)
        c.takeBack()
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live && c.presenceOk }
    }

    // сеть пропала молча: терминал показывал «на связи», а ввод уходил в никуда
    @Test(timeout = 30_000) fun aSilentMacShowsReconnecting() {
        val up = java.util.concurrent.atomic.AtomicBoolean(true)
        val c = PaneController(
            { if (!up.get()) throw java.io.IOException("no route"); HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            pane, agent = false, presenceEveryMs = 200, backoffMs = { 100 }, probeMs = 1_000,
        ).also { controller = it }
        c.start(50, 26, Screen(c))
        waitFor(what = "Live") { c.typable }
        up.set(false); mac.mute = { true }
        waitFor(seconds = 15, what = "Reconnecting") { c.state.value is PaneController.Phase.Reconnecting }
        up.set(true); mac.mute = { false }
        waitFor(what = "снова Live") { c.typable }
    }

    @Test fun followerCannotType() {
        mac.attachRole = "follower"
        val (c, _) = open(agent = false)
        waitFor(what = "TakenBack") { c.state.value == PaneController.Phase.TakenBack }
        c.write("x".toByteArray(), 0, 1)
        assertEquals(null, mac.attachInput.poll(500, TimeUnit.MILLISECONDS))
        // «Забрать» — новый attach с захватом
        mac.attachRole = "leader"
        c.takeBack()
        waitFor(what = "второй attach") { mac.attaches.size == 2 }
        assertTrue(mac.attaches[1].contains("'ZMX_MANAGED_CLAIM=1'"))
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }
    }

    @Test fun dropReconnectsWithReclaim() {
        val (c, _) = open(agent = false)
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }
        val firstNonce = Regex("'ZMX_MANAGED=([0-9a-f]+)'").find(mac.attaches[0])!!.groupValues[1]
        mac.attachDrop!!()
        try { waitFor(what = "переподключение") { mac.attaches.size == 2 } } catch (e: AssertionError) { throw AssertionError("state=${c.state.value} attaches=${mac.attaches.size}") }
        // без claim, но с возвратом лидерства своим прошлым nonce
        assertFalse(mac.attaches[1].contains("ZMX_MANAGED_CLAIM"))
        assertTrue(mac.attaches[1].contains("'ZMX_MANAGED_RECLAIM=$firstNonce'"))
        waitFor(what = "Live снова") { c.state.value == PaneController.Phase.Live }
    }

    // мак взял панель и вернул раньше, чем пришёл отчёт об уходе: лишний Ctrl+L печатал агенту весь разговор ещё раз
    @Test fun aLeadRegainedUnnoticedIsToldWithoutARedraw() {
        val (c, _) = open()
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }
        assertEquals(0x0c, mac.attachInput.poll(3, TimeUnit.SECONDS))
        var regained = 0
        c.onRegained = { regained++ }
        val nonce = Regex("'ZMX_MANAGED=([0-9a-f]+)'").find(mac.attaches[0])!!.groupValues[1]
        c.onRoleReport("$nonce:leader:4000000000")
        assertEquals(1, regained)
        assertEquals(null, mac.attachInput.poll(500, TimeUnit.MILLISECONDS)) // перерисовка здесь через 100 мс
    }

    // история после vim: новый attach не отнимает панель, если её тем временем взял мак
    @Test fun repairAttachesAgainWithoutAClaim() {
        val (c, _) = open(agent = false)
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }
        val nonce = Regex("'ZMX_MANAGED=([0-9a-f]+)'").find(mac.attaches[0])!!.groupValues[1]
        c.repair()
        waitFor(what = "второй attach") { mac.attaches.size == 2 }
        assertFalse(mac.attaches[1].contains("ZMX_MANAGED_CLAIM"))
        assertTrue(mac.attaches[1].contains("'ZMX_MANAGED_RECLAIM=$nonce'"))
        waitFor(what = "Live снова") { c.typable }
    }

    @Test fun exitMeansGone() {
        val (c, screen) = open(agent = false)
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }
        mac.attachExit!!(0)
        waitFor(what = "Gone") { c.state.value is PaneController.Phase.Gone }
        waitFor(what = "конец для эмулятора") { screen.exits.isNotEmpty() }
        assertEquals(1, mac.attaches.size)
    }

    @Test fun noRoleReportFailsByDeadline() {
        mac.attachRole = "nonsense"
        val (c, _) = open(agent = false, deadline = 500)
        waitFor(what = "Failed") { c.state.value is PaneController.Phase.Failed }
    }

    @Test fun closingRedrawsAgentOnMac() {
        val (c, _) = open(agent = true)
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }
        c.close()
        waitFor(what = "Ctrl+L маку") { mac.typed.contains("\u000c") }
        assertTrue(mac.commands.single { it.contains("' 'type' '") }.contains("'ZMX_DIR=/Users/me/zmx'"))
        // аренду снимаем после перерисовки, до закрытия соединения
        waitFor(what = "снятие аренды") { mac.presences.any { it.contains("--close") } }
        assertTrue(mac.commands.indexOfFirst { it.contains("' 'type' '") } < mac.commands.indexOfFirst { it.contains("--close") })
    }

    @Test fun claudeStartedLaterStillGetsRedraw() {
        // в каталоге при открытии агента не было, а на маке уже claude
        mac.foreground = "claude"
        val (c, _) = open(agent = false)
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }
        assertEquals(0x0c, mac.attachInput.poll(3, TimeUnit.SECONDS))
        c.close()
        waitFor(what = "Ctrl+L маку") { mac.typed.contains("\u000c") }
    }

    @Test fun plainShellGetsNoCtrlL() {
        val (c, _) = open(agent = false)
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }
        assertEquals(null, mac.attachInput.poll(1, TimeUnit.SECONDS))
        c.close()
        Thread.sleep(2500)
        assertTrue(mac.typed.isEmpty())
    }

    @Test fun presenceComesBeforeAttachAndIsClosedOnLeave() {
        val (c, _) = open(agent = false)
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }
        val order = mac.commands.map { if (it.contains("question presence")) "presence" else if (it.contains("' 'attach' '")) "attach" else "" }.filter { it.isNotEmpty() }
        assertEquals(listOf("presence", "attach"), order.take(2))
        assertTrue(mac.presences[0].contains("--pane-id '\\''11111111-1111-1111-1111-111111111111'\\''"))
        val viewer = Regex("--viewer '\\\\''([0-9a-f-]+)").find(mac.presences[0])!!.groupValues[1]
        c.close()
        waitFor(what = "снятие аренды") { mac.presences.any { it.contains("--close") } }
        assertTrue("тот же viewer при снятии", mac.presences.last().contains(viewer))
    }

    @Test fun presenceIsRenewed() {
        val c = PaneController(
            { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            pane, false, redrawDelayMs = 100, presenceEveryMs = 300, backoffMs = { 100 },
        )
        controller = c
        c.start(50, 26, Screen(c))
        waitFor(what = "три продления") { mac.presences.size >= 3 }
    }

    @Test fun inputWaitsForPresence() {
        // мак отказал в аренде: терминал виден, но ввод не уходит
        mac.presenceReply = """{"ok":false,"error":"no such pane"}"""
        val (c, _) = open(agent = false)
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }
        assertFalse(c.presenceOk)
        c.write("x".toByteArray(), 0, 1)
        assertEquals(null, mac.attachInput.poll(500, TimeUnit.MILLISECONDS))
        // мак согласился — ввод пошёл
        mac.presenceReply = """{"ok":true}"""
        waitFor(what = "аренда") { c.presenceOk }
        c.write("y".toByteArray(), 0, 1)
        assertEquals('y'.code, mac.attachInput.poll(3, TimeUnit.SECONDS))
    }

    // «Сохранять текущий размер»: attach в размере панели на маке, и размер телефона маку не уходит — иначе панель
    // на маке сжалась бы под телефон, ради чего настройка и есть
    @Test fun keptHostSizeAttachesAtTheMacSizeAndHoldsBackPhoneResizes() {
        val (c, screen) = open(keepHostSize = true)
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }
        assertEquals("142x56", mac.attachSizes[0])
        assertEquals(listOf("142x56"), screen.grids.toList())
        c.resize(50, 26)
        c.write("x".toByteArray(), 0, 1) // после resize в той же очереди: дошёл ввод — дошёл бы и resize
        while (mac.attachInput.poll(3, TimeUnit.SECONDS).let { it != null && it != 'x'.code }) {}
        assertEquals(listOf("142x56"), mac.attachSizes.toList())
    }

    @Test fun unreadHostSizeWaitsThenOpensAtPhoneSize() {
        mac.screenReply = null
        val (c, screen) = open(keepHostSize = true)
        waitFor(what = "SizeUnread") { c.state.value == PaneController.Phase.SizeUnread }
        assertTrue("без attach, пока не выбрали", mac.attaches.isEmpty())
        c.openAtPhoneSize()
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }
        assertEquals("50x26", mac.attachSizes[0])
        assertTrue(mac.attaches[0].contains("'ZMX_MANAGED_CLAIM=1'"))
        assertTrue(screen.grids.isEmpty())
    }

    // мак раз не ответил на проверку: живой терминал рвался и открывался заново
    @Test fun oneMissedProbeKeepsTheTerminal() {
        val c = PaneController(
            { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            pane, agent = false, presenceEveryMs = 200, backoffMs = { 100 }, probeMs = 500,
        ).also { controller = it }
        c.start(50, 26, Screen(c))
        waitFor(what = "Live") { c.typable }
        val missed = java.util.concurrent.atomic.AtomicBoolean()
        mac.mute = { it.contains("version --json") && missed.compareAndSet(false, true) }
        waitFor(what = "проверка без ответа") { missed.get() && !c.presenceOk }
        waitFor(what = "ввод снова открыт") { c.typable }
        assertEquals(1, mac.attaches.size)
    }

    // телефон в кармане держал размер панели и её вопросы, пока приложение не закроют
    @Test fun theBackgroundLeavesThePaneAndTheReturnAsksForItBack() {
        val (c, _) = open(agent = false)
        waitFor(what = "Live") { c.typable }
        val nonce = Regex("'ZMX_MANAGED=([0-9a-f]+)'").find(mac.attaches[0])!!.groupValues[1]
        c.pause()
        waitFor(what = "ни одного соединения") { mac.connections == 0 }
        assertTrue(mac.presences.last().contains("--close"))
        Thread.sleep(500) // дольше повтора после обрыва (100 мс)
        assertEquals(1, mac.attaches.size)
        c.resume()
        waitFor(what = "второй attach") { mac.attaches.size == 2 }
        assertFalse(mac.attaches[1].contains("ZMX_MANAGED_CLAIM"))
        assertTrue(mac.attaches[1].contains("'ZMX_MANAGED_RECLAIM=$nonce'"))
        waitFor(what = "ввод открыт") { c.typable }
    }

    // пока телефон лежал, панель взяли на маке: возврат в приложение её не отнимает
    @Test fun theReturnDoesNotTakeAPaneTheMacWasLeading() {
        mac.attachRole = "follower"
        val (c, _) = open(agent = false)
        waitFor(what = "TakenBack") { c.state.value == PaneController.Phase.TakenBack }
        c.pause(); c.resume()
        waitFor(what = "второй attach") { mac.attaches.size == 2 }
        assertFalse(mac.attaches[1].contains("ZMX_MANAGED_CLAIM") || mac.attaches[1].contains("ZMX_MANAGED_RECLAIM"))
    }
}
