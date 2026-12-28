package dev.agdroid.core

import android.content.Context
import dev.agdroid.R

/**
 * Текст для человека из ядра: строковый ресурс с параметрами (переводится по языку приложения)
 * или готовая строка — то, что прислали мак или сеть. Ядро гоняется в JVM-тестах, поэтому строку
 * разворачивает уже интерфейс ([get]).
 */
data class UiText(val id: Int, val args: List<Any> = emptyList()) {
    /** Для логов и тестов: готовая строка как есть, ресурс — номером с параметрами. */
    override fun toString(): String = if (id == 0) args.firstOrNull()?.toString().orEmpty() else "R#$id$args"

    fun get(c: Context): String = if (id == 0) args.firstOrNull()?.toString().orEmpty()
        else c.getString(id, *args.map { if (it is UiText) it.get(c) else it }.toTypedArray())

    companion object {
        fun raw(s: String) = UiText(0, listOf(s))
        fun of(id: Int, vararg args: Any) = UiText(id, args.toList())
        /** Текст ошибки: свой, если она его знает, причина обрыва словами (iOS `LinkFailure.words`), иначе первая строка message. */
        fun from(e: Throwable): UiText {
            val chain = generateSequence(e) { it.cause }.take(10).toList()
            chain.firstNotNullOfOrNull { (it as? HasUiText)?.text }?.let { return it }
            network(chain)?.let { return of(it) }
            // sshlib прячет причину под общим «There was a problem while connecting…»: берём самую глубокую
            val line = chain.mapNotNull { it.message?.lineSequence()?.firstOrNull { l -> l.isNotBlank() } }.lastOrNull()
                ?: return raw(e.javaClass.simpleName)
            return raw(if (line.length > MAX_REASON) line.take(MAX_REASON) + "…" else line)
        }

        private const val MAX_REASON = 160

        private fun network(chain: List<Throwable>): Int? {
            // Android называет причину кодом внутри ConnectException, JVM — классом или словами
            fun says(vararg words: String) = chain.any { e -> words.any { it in e.message.orEmpty() } }
            return when {
                chain.any { it is java.net.UnknownHostException } -> R.string.net_unknown_host
                says("ECONNREFUSED", "Connection refused") -> R.string.net_refused
                chain.any { it is java.net.SocketTimeoutException } || says("ETIMEDOUT") -> R.string.net_timeout
                chain.any { it is java.net.NoRouteToHostException } || says("EHOSTUNREACH", "ENETUNREACH") -> R.string.net_no_route
                chain.any { it is java.net.SocketException || it is java.io.EOFException } ||
                    says("Premature connection close", "onnection is closed") -> R.string.net_lost
                else -> null
            }
        }
    }
}

/** Ошибка с текстом для человека: интерфейс показывает [text] на языке приложения, а не message. */
interface HasUiText { val text: UiText }
