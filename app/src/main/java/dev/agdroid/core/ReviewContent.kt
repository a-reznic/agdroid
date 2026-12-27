package dev.agdroid.core

/** Текст проверки, каким в нём находят места (agterm `ReviewAnchors.swift`): номера строк исходника, а не строк на экране. */
sealed interface ReviewContent {
    /** [blocks] — markdown и HTML: на пустой строке там нечему быть. */
    class Document(val lines: List<String>, val blocks: Boolean) : ReviewContent
    class Diff(val patch: ReviewPatch) : ReviewContent

    /** Есть ли такое место в тексте. */
    fun holds(anchor: ReviewAnchor): Boolean {
        val lines = anchor.lines
        if (lines != null && (lines.first < 1 || lines.first > lines.last)) return false
        return when (this) {
            is Document -> when {
                anchor.path != null || anchor.side != null -> false
                lines == null -> true
                lines.last > this.lines.size -> false
                else -> !blocks || this.lines.subList(lines.first - 1, lines.last).any { it.isNotBlank() }
            }
            is Diff -> {
                val files = patch.files.filter { it.path == anchor.path }
                if (lines == null) files.isNotEmpty() && anchor.side == null
                else anchor.side != null && files.any { it.holds(lines, anchor.side) }
            }
        }
    }

    /** Правка, какой её запишет черновик; null — такой ведущий не примет. */
    fun check(edit: ReviewEdit, review: Review): ReviewEdit? = when (edit) {
        is ReviewEdit.Note -> edit.takeIf { holds(it.anchor) && !ReviewText.tooLong(it.text) }
        is ReviewEdit.Reply -> review.card(edit.card)?.normalized(edit.reply)?.let { ReviewEdit.Reply(edit.card, it) }
    }

    companion object {
        fun of(text: String, review: Review): ReviewContent = when (review.kind) {
            ReviewKind.DIFF -> Diff(ReviewPatch(text))
            ReviewKind.HTML -> document(text, blocks = true)
            ReviewKind.DOCUMENT -> document(text, blocks = MarkdownPage.isMarkdown(review.path))
        }

        /** Любой перенос кончает строку, последний новой не добавляет. */
        fun document(text: String, blocks: Boolean): Document {
            val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
            return Document(if (lines.size > 1 && lines.last().isEmpty()) lines.dropLast(1) else lines, blocks)
        }
    }
}

/** Патч по файлам и пронумерованным строкам; строки ханка считает его заголовок, а не вид самих строк. */
class ReviewPatch(val text: String) {
    /** [kind] как в [DiffPage.kinds]; номера с 1, 0 — на этой стороне строки нет; [row] — строка патча с 0. */
    class Line(val kind: Char, val old: Int, val new: Int, val row: Int)

    class File(val path: String, val row: Int, val lines: List<Line>) {
        /** Все ли строки [range] есть в патче, подряд. */
        fun holds(range: ReviewLines, side: ReviewSide): Boolean {
            var next = range.first
            for (line in lines) {
                val number = if (side == ReviewSide.OLD) line.old else line.new
                if (number < next) continue
                if (number != next) return false
                if (next++ == range.last) return true
            }
            return false
        }
    }

    val files: List<File>

    init {
        val rows = text.split('\n')
        val kinds = DiffPage.kinds(rows)
        val found = mutableListOf<File>()
        var header = -1
        var lines = mutableListOf<Line>()
        fun close(end: Int) {
            if (header < 0) return
            // путь — из шапки файла: в самих строках может лежать другой патч
            val head = rows.subList(header, (lines.firstOrNull()?.row ?: end).coerceAtMost(header + MAX_HEADER))
            found += File(unmerged(head[0]) ?: DiffPage.sections(head.joinToString("\n")).firstOrNull()?.path.orEmpty(), header, lines)
        }
        var old = 0; var new = 0
        rows.forEachIndexed { i, row ->
            when (val kind = kinds[i]) {
                'h' -> if (row.startsWith("diff ") || row.startsWith(UNMERGED)) {
                    close(i); header = i; lines = mutableListOf()
                } else HUNK.find(row)?.let { old = it.groupValues[1].toIntOrNull() ?: 0; new = it.groupValues[2].toIntOrNull() ?: 0 }
                '\\' -> lines += Line(kind, 0, 0, i)
                else -> lines += Line(kind, if (kind == '+') 0 else old++, if (kind == '-') 0 else new++, i)
            }
        }
        close(rows.size)
        files = found
    }

    private companion object {
        const val UNMERGED = "* Unmerged path "
        const val MAX_HEADER = 64
        val HUNK = Regex("^@@ -(\\d+)(?:,\\d+)? \\+(\\d+)(?:,\\d+)? @@")

        /** Файл с конфликтом слияния: его правки в патч не входят. */
        fun unmerged(row: String): String? {
            if (row.startsWith(UNMERGED)) return row.substring(UNMERGED.length)
            val mark = listOf("diff --cc ", "diff --combined ").firstOrNull(row::startsWith) ?: return null
            return DiffPage.headerPath("--- " + row.substring(mark.length))
        }
    }
}
