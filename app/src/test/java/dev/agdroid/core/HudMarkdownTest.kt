package dev.agdroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Текст HUD пишет программа на маке, рисует его главный поток поверх терминала: любой текст до предела мака не роняет и не вешает экран. */
class HudMarkdownTest {
    private fun rows(source: String, width: Int = 40) = HudMarkdown.rows(HudMarkdown.lines(source), width)
    private fun plain(source: String, width: Int = 40) = rows(source, width).map { row -> row.joinToString("") { it.text } }

    // предел мака на markdown-сообщение (HudSpec.maxMarkdownLength)
    private val max = 4096

    @Test(timeout = 20_000) fun noTextWithinTheMacsLimitHangsOrCrashes() {
        val texts = listOf(">", "> ", "-", "- ", "*", "_", "**", "~~", "`", "```\n", "[", "[a](", "](", "\\", "#", " ", "\t", "\n", "- a\n", "1. ", "|", "é", "日本", "👩‍💻")
            .flatMap { listOf(it.repeat(max / it.length), "x" + it.repeat((max - 2) / it.length) + "x") } +
            listOf("# a" + " ".repeat(max - 4) + "b", "# a" + " #".repeat(max / 2 - 3) + "b", "- - ".repeat(max / 4), "", "```", "> ```", "[a](b", "\r", "[".repeat(max - 4) + "](a)",
                "|".repeat(600) + "\n" + "-|".repeat(600) + "\n" + "x\n".repeat(1100), "|a\n|-\n".repeat(max / 6))
        for (text in texts) for (width in listOf(7, 60)) {
            val layout = HudLayout.nativeLayout(HudSpec(text, markdown = true), 10.0, 20.0, width * 12.0, 600.0)
            assertTrue(layout.rows.all { HudMarkdown.width(it) <= layout.textColumns })
        }
    }

    @Test fun aHeaderKeepsTheHashOfItsLastWord() {
        assertEquals(listOf("Port to C#"), plain("# Port to C#"))
        assertEquals(listOf("Done"), plain("## Done ##"))
    }

    // управляющий символ не доходит до экрана ни из текста, ни из кода
    @Test fun controlCharactersAreNeutralized() {
        assertEquals(listOf("x \uFFFD[31m y"), plain("x \u001b[31m y"))
        assertEquals(listOf("  \uFFFD]0;t\uFFFD"), plain("```\n\u001b]0;t\u0007\n```"))
    }

    // ячейка не должна уехать в чужую колонку: число прочтут не под тем заголовком
    @Test fun aTableKeepsEveryCellUnderItsHeader() {
        assertEquals(listOf(
            "Results", "",
            "┌──────┬──────┬─────┐",
            "│ Name │ Pass │ Bad │",
            "├──────┼──────┼─────┤",
            "│ a|b  │      │ 2   │",
            "│ long │ 10   │     │",
            "└──────┴──────┴─────┘", "",
            "after"),
            plain("Results\n| Name | **Pass** | Bad |\n|:---|:-:|--:|\n| a\\|b | | 2 | extra |\nlong | 10\n\nafter"))
    }

    // текст с `|` без черты под ним — не таблица
    @Test fun aTableWiderThanTextShowsWholeWhereThePanelHasRoom() {
        val cell = "x".repeat(30)
        val spec = HudSpec("| a | b | c |\n|---|---|---|\n| $cell | $cell | END |", markdown = true)
        val rows = HudLayout.nativeLayout(spec, 10.0, 20.0, 1600.0, 1000.0).rows // планшет: 160 знаков в ширину
        assertTrue(rows.any { row -> row.joinToString("") { it.text }.contains("END") })
    }

    @Test fun textWithPipesStaysText() {
        assertEquals(listOf("a | b c | d"), plain("a | b\nc | d"))
    }

    // узкая панель переносит, а не теряет: пропавшее слово в сообщении агента никто не заметит
    @Test fun everyWordSurvivesANarrowPanel() {
        val source = "# Deploy notes\n\nThe **staging api** is *almost* ready in snake_case_name\n\n- first item with a long tail\n  1. nested one\n\n> quoted words here\n\n```\nmake deploy\n```\n\nsee [the docs](https://example.com/d) or 2 * 3 * 4"
        val shown = plain(source, 24)
        assertTrue(shown.toString(), shown.all { HudLayout.cellCount(it) <= 24 })
        val text = shown.joinToString(" ")
        for (word in "Deploy notes staging api almost ready snake_case_name first item long tail nested one quoted words here make deploy the docs 2 * 3 * 4".split(' '))
            assertTrue("$word: $shown", word in text)
    }
}
