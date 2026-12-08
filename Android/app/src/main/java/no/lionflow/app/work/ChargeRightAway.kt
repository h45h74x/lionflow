package no.lionflow.app.work

import no.lionflow.app.LionFlowApp
import no.lionflow.app.api.CommandResult
import no.lionflow.app.model.ChargePower
import no.lionflow.app.model.VehicleStatus

/**
 * "Always charge right away": the car can turn its own scheduled start back on (it is kept in the car, or set in
 * the brand's app), and then a plugged-in car waits for that time. LionFlow then turns it off, once each time the
 * car is plugged in (see ChargePower.rightAwayDue). Not together with LionFlow's own charging times.
 */
object ChargeRightAway {
    @Volatile private var sending = false

    /** Called on every status check. Returns a short message when it acted, else null. */
    suspend fun check(app: LionFlowApp, st: VehicleStatus): String? {
        val s = app.settings.value
        if (!s.chargeRightAway || s.chargeWindowOn || !app.remote.isSetUp || sending || st.energyType == "Fuel") return null
        if (!ChargePower.rightAwayDue(st, if (s.chargeLimitOn) s.chargeLimitPct else null)) return null
        sending = true
        try {
            ChargePower.rightAwayTried()
            val r = app.remote.charging(true, st.nextDelayedHour ?: 23, st.nextDelayedMinute ?: 0)
            app.remote.addLog("always charge right away: the car was plugged in and waiting → ${if (r is CommandResult.Failed) r.reason else "sent"}")
            return if (r is CommandResult.Failed) null else "Charging started: the car was waiting for its scheduled start."
        } finally { sending = false }
    }
}
