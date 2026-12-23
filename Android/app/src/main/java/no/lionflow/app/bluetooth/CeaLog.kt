package no.lionflow.app.bluetooth

import java.io.EOFException
import java.io.IOException
import no.lionflow.app.api.ApiException

/**
 * Steps of the car link, written to the app's command & error log so a failure can be located afterwards.
 * Lines are fixed texts, codes and signal names only: never a value from the car, the server or the account.
 */
object CeaLog {
    /** Set by [BtWiring]; replaced in tests. */
    @Volatile var sink: (String) -> Unit = {}
    internal var now: () -> Long = System::currentTimeMillis
    private val last = HashMap<String, Long>()

    /** The car reconnects every few seconds after a failure: a line already written in the last minute is skipped. */
    fun add(line: String) {
        val t = now()
        synchronized(last) {
            last[line]?.let { if (t - it < REPEAT_MS) return }
            last[line] = t
        }
        runCatching { sink("car link: $line") }
        // Debug builds only, so adb logcat / a bugreport shows the link. Lines hold no tokens; a stray VIN is cut to its last 4.
        if (no.lionflow.app.BuildConfig.DEBUG) runCatching { android.util.Log.i("CeaLog", line.replace(VIN) { "*" + it.value.takeLast(4) }) }
    }

    /**
     * Class, and the message only for the few classes whose message is not built from data. Parser and server
     * errors quote what they read, so theirs is left out.
     */
    fun error(e: Throwable): String {
        val name = e.javaClass.simpleName
        if (e is ApiException) return "$name (HTTP ${e.code})"
        val plain = PLAIN.any { it == e.javaClass } || name.startsWith("ForegroundService")
        val message = e.message
        return if (plain && message != null) "$name: ${redact(message)}" else name
    }

    /** A word sent by the car (status, command, signal name), only if it looks like one. */
    fun word(s: String?): String = when {
        s.isNullOrEmpty() -> "-"
        WORD.matches(s) -> s
        else -> "other"
    }

    private fun redact(s: String) = SECRETS.fold(s) { t, r -> r.replace(t, "[..]") }.take(200)

    internal fun reset() = synchronized(last) { last.clear() }

    private val VIN = Regex("\\b[A-HJ-NPR-Z0-9]{17}\\b")
    private const val REPEAT_MS = 60_000L
    private val PLAIN = setOf(
        IOException::class.java, EOFException::class.java, CeaRefused::class.java, SecurityException::class.java,
        IllegalStateException::class.java, java.net.SocketTimeoutException::class.java, java.net.ConnectException::class.java,
    )
    private val WORD = Regex("[0-9]{3}|Opened|Closed|session\\.[a-z]{1,10}|GET|SET|SUBSCRIBE|REPLY|NOTIFY|CEA(\\.[A-Za-z]{1,30}){1,4}")
    /** A second guard: addresses, URLs, e-mails, coordinates, long numbers and anything that looks like a key. */
    private val SECRETS = listOf(
        Regex("\\w+://\\S+"),
        Regex("(?i)\\b([0-9a-f]{2}[:-]){5}[0-9a-f]{2}\\b"),
        Regex("\\S+@\\S+"),
        Regex("-?\\d+\\.\\d+"),
        Regex("\\d{5,}"),
        Regex("(?=[A-Za-z0-9+/=_-]*\\d)[A-Za-z0-9+/=_-]{12,}"),
        Regex("[A-Za-z0-9+/=_-]{32,}"),
    )
}
