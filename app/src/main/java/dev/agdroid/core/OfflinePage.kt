package dev.agdroid.core

/** HTML, который назвал вывод терминала или прислали на проверку: ни скриптов, ни сети (iOS `DocumentPage`, `DocumentRules`). */
object OfflinePage {
    const val POLICY = "default-src 'none'; img-src data:; style-src 'unsafe-inline'; font-src data:; media-src data:"

    private val TAGS = Regex("<(link|iframe|meta)(?=[\\t\\n\\f\\r />])", RegexOption.IGNORE_CASE)

    /**
     * Подсказки `preconnect` и `dns-prefetch` WebView исполняет мимо политики, `blockNetworkLoads` и перехватчика. Поэтому
     * `link` становится пустым `meta`: свой `rel` не помог бы, предзагрузчик Chromium читает и повторный атрибут. У прочих
     * страница строится по первому из одинаковых, и свой встаёт сразу за именем. Ищем просто по тексту: разбор, разошедшийся
     * с браузерным, пропустил бы тег. Вложенный фрейм пустеет целиком: его текст может быть закодирован.
     */
    fun seal(html: String): String = TAGS.replace(html) { if (it.groupValues[1].equals("iframe", ignoreCase = true)) "<iframe srcdoc=&#32; " else "<meta http-equiv=x " }
}
