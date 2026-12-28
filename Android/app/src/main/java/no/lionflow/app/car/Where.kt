package no.lionflow.app.car

import android.content.Context
import android.location.Geocoder
import android.telephony.TelephonyManager
import java.util.Locale

/** Which country the car is in: from the mobile network the phone is on, else from the car's position. */
object Where {
    @Volatile private var cached: Pair<Long, String?>? = null
    @Volatile private var looking = false

    private fun fromNetwork(ctx: Context): String? = try {
        (ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager)?.networkCountryIso?.uppercase(Locale.ROOT)?.takeIf { it.length == 2 }
    } catch (_: Exception) { null }

    /**
     * The country, as far as it is known right now. Never waits: the mobile network answers at once, and the lookup
     * from the car's position (which can take seconds) is done by [warm] in the background.
     */
    fun country(ctx: Context): String? {
        cached?.let { (t, c) -> if (c != null && System.currentTimeMillis() - t < 10 * 60_000L) return c }
        val cc = fromNetwork(ctx) ?: return cached?.second
        cached = System.currentTimeMillis() to cc
        return cc
    }

    /** Finds the country from the car's position when the mobile network doesn't say; [found] is called on the main thread if that gave one. */
    fun warm(ctx: Context, found: () -> Unit) {
        if (looking || country(ctx) != null) return
        val st = CarHub.status.value
        val la = st?.lat ?: return; val lo = st.lon ?: return
        val app = ctx.applicationContext
        looking = true
        Thread({
            val cc = try {
                @Suppress("DEPRECATION")
                Geocoder(app, Locale.ROOT).getFromLocation(la, lo, 1)?.firstOrNull()?.countryCode?.uppercase(Locale.ROOT)
            } catch (_: Exception) { null }
            if (cc != null) {
                cached = System.currentTimeMillis() to cc
                android.os.Handler(android.os.Looper.getMainLooper()).post { try { found() } catch (_: Exception) { } }
            }
            looking = false
        }, "LionFlowWhere").start()
    }

    fun inNorway(ctx: Context) = country(ctx) == "NO"

    /** The language to listen in: the one chosen in Settings, else the one of the country the car is in (see [Spoken]). */
    fun speechLanguage(ctx: Context): String = no.lionflow.app.nav.NavWords.TAGS[CarHub.app(ctx).settings.value.voiceLanguage]
        ?: Spoken.language(country(ctx), listOf(no.lionflow.app.ui.l10n.L10n.lang, Locale.getDefault().language))
}
