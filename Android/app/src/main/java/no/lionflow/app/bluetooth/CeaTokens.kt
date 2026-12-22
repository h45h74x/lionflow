package no.lionflow.app.bluetooth

import java.util.Base64
import kotlin.coroutines.cancellation.CancellationException
import org.json.JSONObject

/**
 * The car's permission token, per car, in the Bluetooth cars' encrypted store. A new one is fetched when less than
 * [RENEW_BEFORE_MS] remain; while that isn't possible (no network), the stored one is used as long as it is valid.
 */
class CeaTokens(
    private val store: BtCarStore,
    private val fetch: suspend (BtCar, carData: String) -> JSONObject,
    /** False once the account is signed out: a token that arrives after that is not stored. */
    private val eligible: (BtCar) -> Boolean,
    private val onError: (BtCar, Exception?) -> Unit = { _, _ -> },
    private val now: () -> Long = System::currentTimeMillis,
) {
    // The car reconnects every few seconds after a failure: the server is not asked that often.
    private val lastTry = HashMap<String, Long>()

    suspend fun tokenFor(car: BtCar, carData: String, rejected: Boolean): JSONObject? {
        if (store.get(car.vin) == null || !eligible(car)) {
            CeaLog.add("token: none, the car is removed or its account is signed out")
            return null
        }
        val cached = store.token(car.vin)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val left = (cached?.optLong("expiresAt") ?: 0L) - now()
        val state = when {
            cached == null -> "none stored"
            left <= 0 -> "stored one expired"
            else -> "stored one valid for ${left / 3600_000} h"
        } + if (rejected) ", refused by the car" else ""
        if (!rejected && left > RENEW_BEFORE_MS) return wire(cached!!).also { CeaLog.add("token: $state, used") }
        val fallback = if (!rejected && left > 0) wire(cached!!) else null
        val tried = lastTry[car.vin]
        if (tried != null && now() - tried < RETRY_AFTER_MS) {
            CeaLog.add("token: asked less than 5 minutes ago, not again" + if (fallback != null) ", stored one used" else "")
            return fallback
        }
        lastTry[car.vin] = now()
        CeaLog.add("token: $state, fetching a new one")
        return try {
            val fresh = fetch(car, carData)
            val saved = JSONObject()
                .put("token", fresh.getString("token")).put("token_signature", fresh.getString("token_signature"))
                .put("expiresAt", now() + lifetimeMs(fresh.getString("token")))
            if (!store.saveTokenIf(car.vin, saved.toString()) { eligible(car) }) {
                CeaLog.add("token: fetched, not stored (car removed or signed out meanwhile)")
                return null
            }
            CeaLog.add("token: fetched and stored")
            onError(car, null)
            wire(saved)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CeaLog.add("token: fetch failed: ${CeaLog.error(e)}" + if (fallback != null) ", stored one used" else "")
            onError(car, e)
            fallback.takeIf { eligible(car) }
        }
    }

    /** Exactly the two fields the car gets, as the server sent them. */
    private fun wire(o: JSONObject) = JSONObject().put("token", o.getString("token")).put("token_signature", o.getString("token_signature"))

    private fun lifetimeMs(token: String): Long =
        JSONObject(String(Base64.getDecoder().decode(token.filterNot(Char::isWhitespace)), Charsets.UTF_8)).getLong("expires_in") * 1000

    companion object {
        const val RENEW_BEFORE_MS = 4 * 24 * 3600_000L
        const val RETRY_AFTER_MS = 5 * 60_000L
    }
}
