package dev.agdroid.ui

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.termux.view.TerminalView

/**
 * Прячет повтор переписки (iOS `TerminalScreen.Hold`, agterm #1422): agy и подобные печатают весь разговор заново, когда
 * меняется размер терминала, а мак при подключении присылает историю панели. Эмулятор принимает всё сразу, но на экране
 * остаётся прежняя картинка, пока текст не перестанет прокручиваться. Отметки «повтор кончился» нет ни у мака, ни у
 * программ, поэтому ждём тишину. Только главный поток.
 *
 * Переподключение пишет на свой экран ([com.termux.terminal.TerminalSession.receiving]), а прежний текст остаётся живым:
 * его листают и копируют, пока новый не придёт (iOS `TerminalScreen.prepare`, agterm #1476).
 * [repair] — нужен новый attach: программа вышла с альтернативного экрана, на котором панель открылась.
 */
class ReplayHold(private val repair: () -> Unit = {}, private val view: () -> TerminalView?) : TerminalView.HoldListener {
    private val handler = Handler(Looper.getMainLooper())

    /** Новое подключение ещё не показано: экран пишет «открываю» полосой сверху. */
    var opening by mutableStateOf(false)
        private set
    private var held = false
    /** Роль у нового подключения ещё не названа: история впереди. */
    private var awaited = false
    /** После замершей картинки уже был вывод: экран может быть стёрт или напечатан наполовину, снимать его поздно. */
    private var fed = false
    /** Текст панели уже показывали: при переподключении остаётся он, а не пустой экран. */
    private var shown = false
    private var rows = 0
    private val release = Runnable { settled() }
    private val limit = Runnable { finish() }
    /** Подключились на альтернативном экране: истории под ним мак не прислал. */
    private var alternate = false
    private var repaired = false
    private var settling = false
    private var limited = false

    /** Началось новое подключение: ждём, пока придёт история панели. */
    fun opened() {
        stop()
        awaited = true
        opening = true
        alternate = false
        session()?.dropped()
        held = !shown
        if (held) view()?.holdPicture(true) else view()?.showLive()
    }

    /** Связь пропала. */
    fun dropped() {
        repaired = false
        opened()
    }

    /** Панель закончилась или не открылась: остаются последние слова. */
    fun closed() {
        if (shown && (awaited || !arrived())) { stop(); opening = false } else finish()
    }

    private fun session() = view()?.currentSession

    /** Новому подключению уже есть что показать. */
    private fun arrived() = session()?.receiving()?.isBlank == false

    /** Мак назвал роль: байты до этого ничего не говорят об истории, она может опоздать. */
    fun attached() {
        if (awaited && !opening) opened()
        awaited = false
        if (opening) settleLater()
    }

    /** Телефон попросил программу напечатать экран заново: новым размером или Ctrl+L. */
    fun reprint() {
        val v = view() ?: return
        if (opening) { if (settling) settleLater(); return }
        if (!held) {
            // на альтернативном экране ничего не прокручивается, а выделение держится за живые строки
            if (v.mEmulator?.isAlternateBufferActive != false || v.isSelectingText) return
        }
        if (!held || !fed) {
            held = true
            fed = false
            v.holdPicture(false)
        }
        handler.removeCallbacks(release)
        settling = false
        limitLater()
    }

    /** Эмулятор принял вывод; до [TerminalView.onScreenUpdated], который сбрасывает счётчик прокрутки. */
    fun output() {
        val emulator = session()?.receiving() ?: return
        val now = emulator.screen.activeTranscriptRows
        // история из 5000 строк больше не растёт, поэтому считаем и сами прокрутки
        val scrolled = now != rows || !emulator.isAlternateBufferActive && emulator.scrollCounter > 0
        rows = now
        fed = true
        if (opening) {
            emulator.clearScrollCounter() // скрытому экрану его больше некому сбросить
            if (awaited) return
            // пустой экран не сменил прежнего текста: тишину считаем от первых слов
            if (scrolled || !settling && arrived()) settleLater()
            return
        }
        if (alternate && !emulator.isAlternateBufferActive) {
            alternate = false
            if (!repaired) { repaired = true; repair() }
        }
        if (!held) return
        if (emulator.isAlternateBufferActive) return finish()
        limitLater()
        // ответ программы на новый размер — через всю сеть, поэтому тишину считаем от первого вывода
        if (scrolled || !settling) settleLater()
    }

    /** Человек действует: показать живой текст сразу. Нового подключения это не торопит, пока показать нечего. */
    fun release() {
        if (opening && shown && (awaited || !arrived())) return
        finish()
    }

    private fun settled() {
        settling = false
        if (opening && shown && !arrived()) return // текст ещё в пути; дольше двух секунд не ждём
        finish()
    }

    private fun finish() {
        stop()
        if (!held && !opening) return
        if (opening) {
            session()?.adopt()
            alternate = view()?.mEmulator?.isAlternateBufferActive == true
        }
        held = false
        opening = false
        shown = shown || fed
        view()?.showLive()
    }

    /** Экран закрыли. */
    fun stop() {
        handler.removeCallbacks(release)
        handler.removeCallbacks(limit)
        settling = false
        limited = false
    }

    override fun onResized() = reprint()

    override fun onUserAction() = release()

    private fun settleLater() {
        handler.removeCallbacks(release)
        handler.postDelayed(release, SETTLE_MS)
        settling = true
        limitLater()
    }

    private fun limitLater() {
        if (limited) return
        limited = true
        handler.postDelayed(limit, LIMIT_MS)
    }

    companion object {
        /** agy молчит 150 мс между новым размером и повтором. */
        const val SETTLE_MS = 300L
        const val LIMIT_MS = 2000L
    }
}
