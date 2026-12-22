package no.lionflow.app.bluetooth

import java.io.IOException
import kotlinx.coroutines.runBlocking
import no.lionflow.app.api.AuthExpiredException
import org.junit.Assert.assertEquals
import org.junit.Test

class KeepAliveTest {
    private fun car(vin: String, profile: String) =
        BtCar(vin, vin, BtEnergy.Petrol, "00:11:22:33:44:55", emptySet(), "cust-$profile", profile, "peugeot", "NO")
    private val cars = listOf(car("A", "1"), car("B", "1"), car("C", "2"), car("D", "3"))

    @Test fun oneCarPerSignedInCustomer() {
        assertEquals(listOf("A", "D"), KeepAlive.carsToRenew(cars, true) { it.profileId != "2" }.map { it.vin })
    }

    @Test fun rememberMeOffRenewsNothing() {
        assertEquals(emptyList<BtCar>(), KeepAlive.carsToRenew(cars, false) { true })
    }

    @Test fun oneFailureDoesNotStopTheOthersAndOnlyADeadTokenSignsOut() = runBlocking {
        val tried = mutableListOf<String>()
        val out = mutableListOf<String>()
        val n = KeepAlive.renewAll(cars, {
            tried += it.vin
            if (it.vin == "A") throw AuthExpiredException("dead")
            if (it.vin == "B") throw IOException("offline")
        }) { out += it.vin }
        assertEquals(listOf("A", "B", "C", "D"), tried)
        assertEquals(listOf("A"), out)
        assertEquals(2, n)
    }
}
