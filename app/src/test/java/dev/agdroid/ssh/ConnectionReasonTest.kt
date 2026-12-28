package dev.agdroid.ssh

import dev.agdroid.R
import dev.agdroid.core.UiText
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.ServerSocket

/** Причина обрыва доходит до человека словами, а не текстом ssh-библиотеки «There was a problem while connecting…». */
class ConnectionReasonTest {
    private fun reason(host: String, port: Int): UiText {
        val key = HostConnection.Auth.Key(ecKeyPair())
        return UiText.from(runCatching { HostConnection.open(host, port, "me", HostCheck.Pinned("x"), key) }.exceptionOrNull()!!)
    }

    @Test fun aFailedDialSaysWhy() {
        assertEquals(UiText.of(R.string.net_refused), reason("127.0.0.1", ServerSocket(0).use { it.localPort }))
        assertEquals(UiText.of(R.string.net_unknown_host), reason("no-such-host.invalid", 22))
        ServerSocket(0).use { server ->
            Thread { runCatching { server.accept().close() } }.start()
            assertEquals(UiText.of(R.string.net_lost), reason("127.0.0.1", server.localPort))
        }
    }

    /** Android кладёт любую причину в ConnectException и называет её кодом. */
    @Test fun androidNamesTheReasonByItsCode() {
        fun android(code: String) = UiText.from(IOException("There was a problem while connecting to h:22",
            ConnectException("failed to connect to /192.0.2.1 (port 22) after 10000ms: isConnected failed: $code")))
        assertEquals(UiText.of(R.string.net_refused), android("ECONNREFUSED (Connection refused)"))
        assertEquals(UiText.of(R.string.net_no_route), android("EHOSTUNREACH (No route to host)"))
        assertEquals(UiText.of(R.string.net_no_route), android("ENETUNREACH (Network is unreachable)"))
        assertEquals(UiText.of(R.string.net_timeout), android("ETIMEDOUT (Connection timed out)"))
    }
}
