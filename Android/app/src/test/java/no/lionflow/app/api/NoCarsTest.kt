package no.lionflow.app.api

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoCarsTest {
    @Test fun skipsFetchWhenFlagSet() = runBlocking {
        var calls = 0
        val r = NoCars.fetchUnlessEmpty(true) { calls++; "car" }
        assertEquals(0, calls)
        assertNull(r)
    }

    @Test fun fetchesWhenFlagClear() = runBlocking {
        var calls = 0
        val r = NoCars.fetchUnlessEmpty(false) { calls++; "car" }
        assertEquals(1, calls)
        assertEquals("car", r)
    }

    @Test fun noDataFromFetchGivesNull() = runBlocking {
        assertNull(NoCars.fetchUnlessEmpty<String>(false) { throw ApiException(404, "x") })
    }

    @Test fun otherErrorFromFetchPropagates() {
        try { runBlocking { NoCars.fetchUnlessEmpty<String>(false) { throw ApiException(500, "x") } }; org.junit.Assert.fail() }
        catch (e: ApiException) { assertEquals(500, e.code) }
    }

    @Test fun noDataSetsFlag() = assertEquals(true, NoCars.flagAfter(ApiException(404, "x")))

    @Test fun noDataByMessageSetsFlag() = assertEquals(true, NoCars.flagAfter(ApiException(0, "40400 No vehicle found")))

    @Test fun successClearsFlag() = assertEquals(false, NoCars.flagAfter(null))

    @Test fun otherErrorLeavesFlag() {
        assertNull(NoCars.flagAfter(ApiException(500, "x")))
        assertNull(NoCars.flagAfter(java.io.IOException()))
    }
}
