package no.lionflow.app.api

/** Remembers that an account has no car online, so the car list is not asked for again on every refresh. */
object NoCars {
    /** Runs [fetch] unless [flagSet]; returns null without calling it when the account is known to have no cars, and also when it answers "no data" (other errors propagate). */
    suspend fun <T : Any> fetchUnlessEmpty(flagSet: Boolean, fetch: suspend () -> T?): T? =
        if (flagSet) null else try { fetch() } catch (e: ApiException) { if (e.noData) null else throw e }

    /** New value of the flag after a car-list attempt. [error] == null means the list came back. true = ApiException with noData; false = success; null = any other error (leave the flag as it is). */
    fun flagAfter(error: Throwable?): Boolean? = when {
        error == null -> false
        error is ApiException && error.noData -> true
        else -> null
    }
}
