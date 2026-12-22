package no.lionflow.app.bluetooth

import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CeaTokensTest {
    private val day = 24 * 3600_000L
    private var now = 1_000_000L
    private val car = BtCar("TESTVIN0000000001", "c", BtEnergy.Petrol, "00:11:22:33:44:55", emptySet(), "cust", "", "peugeot", "NO")
    private val store = BtCarStore(MemoryBtStorage()).also { it.add(car) }
    private var fetched = 0
    private var offline = false
    private var signedIn = true
    private var errors = mutableListOf<Exception?>()

    private fun answer(name: String) = JSONObject()
        .put("token", Base64.getEncoder().encodeToString("""{"expires_in":604800,"n":"$name"}""".toByteArray()))
        .put("token_signature", "sig-$name")

    private val tokens = CeaTokens(
        store, { _, _ -> if (offline) throw IOException("offline"); answer("${++fetched}") },
        eligible = { signedIn }, onError = { _, e -> errors += e }, now = { now },
    )

    private fun get(rejected: Boolean = false) = runBlocking { tokens.tokenFor(car, "data", rejected)?.getString("token_signature") }

    @Test fun fetchedOnceThenRenewedWhenUnderFourDaysRemain() {
        assertEquals("sig-1", get())
        now += 3 * day - 1
        assertEquals("sig-1", get())
        now += 2
        assertEquals("sig-2", get())
        assertEquals(2, fetched)
    }

    @Test fun offlineKeepsAValidTokenAndDropsAnExpiredOne() {
        get()
        offline = true
        now += 6 * day
        assertEquals("sig-1", get())
        now += 2 * day
        assertNull(get())
        assertEquals("the failure is reported", 2, errors.count { it is IOException })
    }

    @Test fun serverIsNotAskedAgainRightAway() {
        offline = true
        assertNull(get())
        offline = false
        now += 1000
        assertNull(get())
        now += CeaTokens.RETRY_AFTER_MS
        assertEquals("sig-1", get())
    }

    @Test fun refusedTokenIsNotReused() {
        get()
        now += CeaTokens.RETRY_AFTER_MS
        offline = true
        assertNull(get(rejected = true))
    }

    @Test fun nothingStoredAfterSignOut() {
        signedIn = false
        assertNull(get())
        assertNull(store.token(car.vin))
    }

    @Test fun cachedTokenIsNotHandedOutAfterSignOut() {
        get()
        signedIn = false
        assertNull(get())
    }

    @Test fun signOutAndRemovalDeleteTheToken() {
        get()
        store.forgetTokens("other")
        assertEquals(false, store.token(car.vin) == null)
        store.forgetTokens(car.profileId)
        assertNull(store.token(car.vin))
        store.saveToken(car.vin, "x")
        store.remove(car.vin)
        assertNull(store.token(car.vin))
    }
}
