package dev.agdroid.ui

import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.termux.terminal.KeyHandler
import com.termux.terminal.RemotePty
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.time.Duration

/**
 * Прокрутка истории в активной сессии: новый вывод (спиннер, потоковый текст) не сбрасывает вид вниз,
 * а держит на тех же строках, как на iPhone (libghostty-vt / TerminalScreen.swift); вниз возвращает только ввод.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w400dp-h800dp-mdpi")
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class TerminalScrollTest {
    private lateinit var sink: RemotePty.Sink
    private val sent = StringBuilder()

    @Suppress("UNCHECKED_CAST")
    private fun <T> stub(type: Class<T>, onCall: (String) -> Unit = {}): T =
        Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, m, args ->
            onCall(m.name)
            when (m.returnType) {
                Integer.TYPE -> 0
                java.lang.Boolean.TYPE -> false
                java.lang.Float.TYPE -> args!![0]
                else -> null
            }
        } as T

    private fun terminal(transcriptRows: Int = 500): TerminalView {
        val pty = object : RemotePty {
            override fun start(columns: Int, rows: Int, s: RemotePty.Sink) { sink = s }
            override fun write(data: ByteArray, offset: Int, count: Int) { sent.append(String(data, offset, count)) }
            override fun resize(columns: Int, rows: Int) {}
            override fun close() {}
        }
        val activity = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val view = TerminalView(activity, null)
        activity.setContentView(view)
        view.setTextSize(20)
        view.setTerminalViewClient(stub(TerminalViewClient::class.java))
        val sessionClient = stub(TerminalSessionClient::class.java) { if (it == "onTextChanged") view.onScreenUpdated() }
        view.attachSession(TerminalSession(pty, transcriptRows, sessionClient))
        view.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 400, 800)
        return view
    }

    private fun emit(text: String) {
        val bytes = text.toByteArray()
        sink.onBytes(bytes, bytes.size)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun dragDown(view: TerminalView, dy: Float = 300f, ms: Long = 300L) {
        val t0 = SystemClock.uptimeMillis()
        view.dispatchTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 200f, 100f, 0))
        for (i in 1..10) {
            val t = t0 + ms * i / 10
            view.dispatchTouchEvent(MotionEvent.obtain(t0, t, MotionEvent.ACTION_MOVE, 200f, 100f + dy * i / 10, 0))
        }
        view.dispatchTouchEvent(MotionEvent.obtain(t0, t0 + ms, MotionEvent.ACTION_UP, 200f, 100f + dy, 0))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
    }

    private fun topLineText(view: TerminalView): String =
        view.mEmulator.screen.getSelectedText(0, view.topRow, view.mEmulator.mColumns, view.topRow, false).trim()

    @Test fun liveOutputKeepsScrolledHistoryPinnedToTheSameLines() {
        val view = terminal()
        emit((1..120).joinToString("\r\n") { "line $it" })
        dragDown(view, dy = 300f, ms = 400L)
        val beforeRow = view.topRow
        assertTrue("expected scrolled up, got $beforeRow", beforeRow < -5)
        val pinned = topLineText(view)

        // спиннер / таймер обновляет текущую строку без прокрутки истории
        emit("\rspinner 1s")
        assertEquals(beforeRow, view.topRow)
        assertEquals(pinned, topLineText(view))

        // потоковый вывод дописывает новые строки: вид держит те же строки истории
        emit((1..5).joinToString("") { "\r\nstream $it" })
        assertEquals(beforeRow - 5, view.topRow)
        assertEquals(pinned, topLineText(view))
    }

    @Test fun aGlideIntoHistorySurvivesLiveOutput() {
        val view = terminal()
        emit((1..200).joinToString("\r\n") { "line $it" })
        val t0 = SystemClock.uptimeMillis()
        view.dispatchTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 200f, 150f, 0))
        for (i in 1..10) view.dispatchTouchEvent(MotionEvent.obtain(t0, t0 + 8L * i, MotionEvent.ACTION_MOVE, 200f, 150f + 40f * i, 0))
        view.dispatchTouchEvent(MotionEvent.obtain(t0, t0 + 80L, MotionEvent.ACTION_UP, 200f, 550f, 0))
        // вывод приходит прямо во время скольжения
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        emit("\rspinner 2s\r\nmore output")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1000))
        assertTrue("expected glide to stay scrolled up, got ${view.topRow}", view.topRow < -10)
    }

    @Test fun typingReturnsScrolledHistoryToBottomWhileShiftPageUpDoesNot() {
        val view = terminal()
        emit((1..120).joinToString("\r\n") { "line $it" })
        dragDown(view)
        assertTrue(view.topRow < 0)

        view.inputCodePoint('a'.code, false, false)
        assertEquals(0, view.topRow)
        assertEquals("a", sent.toString())

        dragDown(view)
        val up = view.topRow
        assertTrue(up < 0)
        view.handleKeyCode(KeyEvent.KEYCODE_PAGE_UP, KeyHandler.KEYMOD_SHIFT)
        assertTrue("Shift+PageUp should scroll further up", view.topRow < up)

        view.handleKeyCode(KeyEvent.KEYCODE_ENTER, 0)
        assertEquals(0, view.topRow)
    }

    // Claude Code стирает историю и печатает её заново одним куском: закреплённый вид улетал к самой старой строке
    @Test fun aHistoryPrintedAnewShowsItsEnd() {
        val view = terminal()
        emit((1..120).joinToString("\r\n") { "line $it" })
        dragDown(view)
        assertTrue(view.topRow < 0)
        emit("\u001b[2J\u001b[3J\u001b[H" + (1..200).joinToString("\r\n") { "again $it" })
        assertEquals(0, view.topRow)
    }

    @Test fun atBottomStaysAtBottomAsOutputArrives() {
        val view = terminal()
        emit((1..120).joinToString("\r\n") { "line $it" })
        assertEquals(0, view.topRow)
        emit("\r\nlatest line")
        assertEquals(0, view.topRow)
    }

    @Test fun alternateScreenAndHistoryCapClampScrollOffset() {
        val view = terminal(transcriptRows = 100)
        emit((1..150).joinToString("\r\n") { "line $it" })
        // прокручиваем в самый верх буфера
        val maxHistory = view.mEmulator.screen.activeTranscriptRows
        view.topRow = -maxHistory
        emit((1..10).joinToString("") { "\r\noverflow $it" })
        assertEquals(-view.mEmulator.screen.activeTranscriptRows, view.topRow)

        // переход на альтернативный экран сбрасывает прокрутку к 0
        emit("\u001b[?1049h\u001b[2J\u001b[Halt")
        assertEquals(0, view.topRow)
    }
}
