package no.lionflow.app.model

/** What the car itself said about its locks when it answered, straight from the car and not from the server's copy. */
data class DoorReport(val vin: String, val locked: Boolean, val at: Long)

/**
 * When "Car left unlocked" may be shown.
 *
 * The server keeps the last thing it heard about the locks, and locking as you walk away is often only reported when
 * the car wakes again. The time of the whole report says nothing about that: it moves on with every new battery level,
 * while the locks in the same report can be hours old. So only the locks' own time counts here ([LockHold.doorsAt]).
 */
data class UnlockedAlert(
    /** When LionFlow first saw the car parked and unlocked; 0 = it isn't. */
    val since: Long = 0L,
    /** The time of that first "unlocked" from the car. */
    val report: Long = 0L,
    /** The car has been asked about its locks since then. */
    val asked: Boolean = false,
    val warned: Boolean = false,
) {
    /** The next state after reading [st]. [drove]: the car has driven since the last check, so it starts over. */
    fun next(st: VehicleStatus, now: Long, drove: Boolean): UnlockedAlert = when {
        !parkedUnlocked(st) -> UnlockedAlert()
        since <= 0L || drove -> UnlockedAlert(since = now, report = LockHold.reportedAt(st) ?: now)
        report <= 0L -> copy(report = LockHold.reportedAt(st) ?: now)
        else -> this
    }

    /** Parked and unlocked for over 10 minutes, as far as LionFlow knows, and not warned about yet. */
    fun due(now: Long): Boolean = since > 0L && !warned && now - since > WAIT_MS

    /**
     * The car reported its locks again, 10 minutes or more after the first time, and still says unlocked. A car that
     * leaves out the locks' own time can only be judged by the whole report; [strict] doesn't settle for that.
     */
    fun confirmed(st: VehicleStatus, strict: Boolean): Boolean {
        if (!parkedUnlocked(st)) return false
        val at = LockHold.doorsAt(st) ?: (if (strict) null else st.updatedAtMillis) ?: return false
        return at - report >= WAIT_MS
    }

    /**
     * The car answered that it is locked. The server can go on saying "unlocked" for hours: then the car isn't asked
     * over and over, and only a newer report about the locks counts.
     */
    fun lockedAfterAll(st: VehicleStatus, now: Long): UnlockedAlert =
        if (parkedUnlocked(st)) copy(report = maxOf(report, now), asked = true) else UnlockedAlert()

    enum class Answer { LOCKED, UNLOCKED, NONE }

    companion object {
        const val WAIT_MS = 10 * 60_000L

        fun parkedUnlocked(st: VehicleStatus) = st.locked == false && st.ignition == "Stop" && !st.moving

        /**
         * What the car answered after it was asked at [askedAt]. Anything older than that is no answer. If the server
         * and the car itself disagree, "locked" wins: better no warning than a wrong one.
         */
        fun answer(st: VehicleStatus, direct: DoorReport?, askedAt: Long): Answer {
            val fresh = askedAt - LockHold.SETTLE_MS
            val own = direct?.takeIf { it.at >= fresh }?.locked
            return when {
                !parkedUnlocked(st) || own == true -> Answer.LOCKED
                own == false || (LockHold.reportedAt(st) ?: 0L) >= fresh -> Answer.UNLOCKED
                else -> Answer.NONE
            }
        }

        /** The locks in a message the car sends by itself: 1 = locked, 3 = unlocked, others are steps in between. */
        fun doorReport(message: org.json.JSONObject): DoorReport? {
            val vin = message.optString("vin").ifBlank { return null }
            val at = VehicleStatus.parseIso(message.optString("date")) ?: return null
            return when (message.optJSONObject("doors_state")?.optInt("doors_locking_state", -1)) {
                1 -> DoorReport(vin, true, at)
                3 -> DoorReport(vin, false, at)
                else -> null
            }
        }
    }
}
