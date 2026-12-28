package dev.agdroid.e2e

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.agdroid.hosts.HostStore
import dev.agdroid.ui.MainActivity
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

/**
 * E2E проверки документа (#1468, agterm 0.50.0): scripts/e2e.sh открывает её над тестовой сессией с одним вопросом, телефон
 * выбирает второй ответ и отправляет; ответ скрипт читает из `agtermctl review open --wait` (`-e session`).
 */
@RunWith(AndroidJUnit4::class)
class ReviewE2ETest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    private fun webViews(v: View): List<WebView> = (v as? WebView)?.let { listOf(it) }
        ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { webViews(g.getChildAt(it)) } } ?: emptyList()

    /** Повторяет [js] на странице, пока он не вернёт true. Ждём через [rule]: без него Compose в тесте не рисует страницу. */
    private fun onPage(js: String) {
        val answer = AtomicReference<String?>()
        rule.waitUntil(20_000) {
            rule.waitForIdle()
            if (answer.get() == "true") return@waitUntil true
            rule.activity.runOnUiThread {
                webViews(rule.activity.window.decorView).lastOrNull()?.evaluateJavascript(js) { got -> answer.compareAndSet(null, got.takeIf { it == "true" }) }
            }
            Thread.sleep(200)
            false
        }
    }

    @Test fun aQuestionOfAReviewIsAnsweredAndSubmitted() {
        val session = InstrumentationRegistry.getArguments().getString("session")
        assumeTrue("нужен -e session", session != null)
        val host = HostStore(rule.activity).all().firstOrNull()
        assumeTrue("телефон не сопряжён с маком", host != null)
        rule.onNodeWithText(host!!.name).performClick()
        rule.onNodeWithTag("search-toggle").performClick()
        rule.onNodeWithTag("search").performTextInput(session!!)
        val row = hasText(session) and hasClickAction() and !hasSetTextAction()
        rule.waitUntil(20_000) { rule.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
        // список может перестраиваться: жмём, пока не откроется терминал; под страницей его клавиш не видно
        fun there(tag: String) = rule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()
        rule.waitUntil(20_000) {
            if (!there("keybar") && !there("pane-page")) runCatching { rule.onAllNodes(row).onFirst().performClick() }
            there("keybar") || there("pane-page")
        }
        rule.waitUntil(60_000) { there("pane-page") }
        onPage("(() => { const c = document.querySelectorAll('.choice.one'); if (c.length < 2) return false; c[1].click(); return true })()")
        // отправляем, когда мак принял ответ: иначе кнопка ещё считает вопрос открытым
        onPage("(() => { const b = document.querySelector('button.submit, .submit'); if (!b || b.classList.contains('held')) return false; b.click(); return true })()")
        rule.waitUntil(20_000) { rule.onAllNodes(hasTestTag("pane-page")).fetchSemanticsNodes().isEmpty() }
    }
}
