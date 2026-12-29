package dev.agdroid.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.MotionEvent
import android.view.View.MeasureSpec
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.termux.terminal.RemotePty
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.lang.reflect.Proxy
import java.time.Duration

/**
 * agy стирает экран и печатает весь разговор заново через 150 мс после нового размера: при открытии сессии и клавиатуры
 * он пролистывался на глазах (agterm #1422). Смотрим на то, что нарисовано, а не на флаги.
 */
@RunWith(AndroidJUnit4::class)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class ReplayHoldTest {
    private lateinit var sink: RemotePty.Sink
    private val sent = StringBuilder()
    private val pty = object : RemotePty {
        override fun start(columns: Int, rows: Int, s: RemotePty.Sink) { sink = s }
        override fun write(data: ByteArray, offset: Int, count: Int) { sent.append(String(data, offset, count)) }
        override fun resize(columns: Int, rows: Int) {}
        override fun close() {}
    }
    private val view = TerminalView(ApplicationProvider.getApplicationContext(), null)
    private var repairs = 0
    private val hold = ReplayHold(repair = { repairs++ }) { view }

    private inline fun <reified T> client(crossinline on: (String) -> Unit = {}) = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(T::class.java)) { _, m, _ ->
        on(m.name)
        when (m.returnType) { Integer.TYPE -> 0; java.lang.Boolean.TYPE -> false; java.lang.Float.TYPE -> 1f; else -> null }
    } as T

    private fun height(px: Int) {
        view.measure(MeasureSpec.makeMeasureSpec(400, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(px, MeasureSpec.EXACTLY))
        view.layout(0, 0, 400, px)
    }

    private fun pass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun print(text: String) { text.toByteArray().let { sink.onBytes(it, it.size) }; shadowOf(Looper.getMainLooper()).idle() }

    private fun conversation(lines: Int, word: String = "line") = "\u001b[2J\u001b[3J\u001b[H" + (1..lines).joinToString("\r\n") { "$word $it" }

    private fun drawn(): Bitmap = Bitmap.createBitmap(400, 800, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }

    private val nothing: Bitmap = Bitmap.createBitmap(400, 800, Bitmap.Config.ARGB_8888)

    /** Панель подключилась, и её история показана. */
    private fun open() {
        view.setTerminalViewClient(client<TerminalViewClient>())
        view.setTextSize(20)
        view.setHoldListener(hold)
        val session = TerminalSession(pty, 5000, client<TerminalSessionClient> { if (it == "onTextChanged") { hold.output(); view.onScreenUpdated() } })
        session.setAttachListener { hold.opened() }
        view.attachSession(session)
        height(800)
        attach()
    }

    private fun attach() { sink = sink.onAttach(); shadowOf(Looper.getMainLooper()).idle() }

    private fun text() = view.mEmulator.screen.transcriptText

    private fun touch(action: Int, y: Float) = MotionEvent.obtain(0, android.os.SystemClock.uptimeMillis(), action, 100f, y, 0).let { view.dispatchTouchEvent(it); it.recycle() }

    private fun live() { open(); hold.attached(); print(conversation(100)); pass(ReplayHold.SETTLE_MS); assertFalse(hold.opening) }

    @Test fun anOpeningPaneShowsOnceItsHistoryStopsScrolling() {
        open()
        print("\u001b[2J\u001b[H")
        pass(1000) // роль ещё не названа: история может опоздать
        assertTrue(hold.opening)
        hold.attached()
        print(conversation(100))
        pass(200)
        print(conversation(80)) // программа печатает всё заново под размер телефона
        pass(200)
        assertTrue(drawn().sameAs(nothing))
        pass(100)
        assertFalse(hold.opening)
        assertFalse(drawn().sameAs(nothing))
    }

    @Test fun aResizedPaneKeepsItsPictureWhileTheProgramPrintsAgain() {
        live()
        height(400)
        val still = drawn()
        pass(1000) // ответ программы идёт через медленную сеть
        print("\u001b[2J\u001b[3J\u001b[H")
        assertTrue(drawn().sameAs(still))
        pass(150)
        print(conversation(100, "again"))
        pass(200)
        assertTrue(drawn().sameAs(still))
        pass(100)
        assertFalse(drawn().sameAs(still))
    }

    @Test fun outputThatNeverStopsStillShowsInTwoSeconds() {
        live()
        height(400)
        val still = drawn()
        repeat(19) { print("\r\nmore $it"); pass(100) }
        assertTrue(drawn().sameAs(still))
        pass(100)
        assertFalse(drawn().sameAs(still))
    }

    @Test fun aTouchShowsTheLiveTextAtOnce() {
        live()
        height(400)
        val still = drawn()
        print(conversation(100, "again"))
        assertTrue(drawn().sameAs(still))
        MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 10f, 10f, 0).let { view.onTouchEvent(it); it.recycle() }
        assertFalse(drawn().sameAs(still))
    }

    // agterm #1476: при обрыве историю нельзя было дочитать — новое подключение стирало экран ещё до текста
    @Test fun aLostConnectionLeavesTheHistoryReadableUntilTheNewTextIsIn() {
        live()
        hold.dropped()
        repeat(2) { // первая попытка обрывается, не назвав роли
            attach()
            print("\u001b[2J\u001b[3J\u001b[H")
            touch(MotionEvent.ACTION_DOWN, 100f)
            for (y in 150..500 step 50) touch(MotionEvent.ACTION_MOVE, y.toFloat())
            touch(MotionEvent.ACTION_UP, 500f)
            pass(3000)
            assertTrue(view.topRow < 0)
            assertTrue(text().contains("line 100"))
        }
        hold.attached()
        pass(1000) // роль уже есть, текст ещё в пути
        assertTrue(text().contains("line 100"))
        print((1..60).joinToString("\r\n") { "again $it" })
        pass(ReplayHold.SETTLE_MS)
        assertFalse(hold.opening)
        assertFalse(text().contains("line"))
        assertTrue(text().contains("again 60"))
        org.junit.Assert.assertEquals(0, view.topRow)
    }

    // связь замерла сразу после роли: экран уже показали пустым, а текста так и не было
    @Test fun anAttachThatNeverDrewGivesTheTextBack() {
        live()
        hold.dropped(); attach(); hold.attached()
        pass(ReplayHold.LIMIT_MS)
        assertFalse(text().contains("line 100"))
        hold.dropped()
        assertTrue(text().contains("line 100"))
    }

    // палец листал старый текст, когда пришёл новый: остаток жеста ушёл бы программе стрелками
    @Test fun aDragOnTheOldTextDoesNotReachTheNewProgram() {
        live()
        hold.dropped(); attach()
        touch(MotionEvent.ACTION_DOWN, 100f)
        touch(MotionEvent.ACTION_MOVE, 200f)
        hold.attached()
        print("\u001b[?1049h\u001b[2J\u001b[Hless")
        pass(ReplayHold.SETTLE_MS)
        assertTrue(text().contains("less"))
        sent.setLength(0)
        for (y in 250..600 step 50) touch(MotionEvent.ACTION_MOVE, y.toFloat())
        touch(MotionEvent.ACTION_UP, 600f)
        pass(1000)
        org.junit.Assert.assertEquals("", sent.toString())
    }

    // снимок альтернативного экрана не несёт истории под ним: после vim терминал остался бы пустым
    @Test fun leavingAFullScreenProgramThePaneOpenedInAsksForTheHistoryOnce() {
        live()
        hold.dropped(); attach(); hold.attached()
        print("\u001b[?1049h\u001b[2J\u001b[Hvim")
        pass(ReplayHold.SETTLE_MS)
        org.junit.Assert.assertEquals(0, repairs)
        print("\u001b[?1049l")
        print("$ ")
        org.junit.Assert.assertEquals(1, repairs)
    }

    /** Полноэкранная программа перерисовывается на месте: замершая картинка только задержала бы её. */
    @Test fun aFullScreenProgramIsNeverHeld() {
        live()
        print("\u001b[?1049h\u001b[2J\u001b[Hbefore")
        height(400)
        val before = drawn()
        print("\u001b[2J\u001b[Hafter")
        assertFalse(drawn().sameAs(before))
    }
}
