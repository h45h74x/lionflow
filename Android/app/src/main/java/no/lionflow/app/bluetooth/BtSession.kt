package no.lionflow.app.bluetooth

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** What the car link and the imports did since the app started; kept in memory only. */
object BtSession {
    data class State(
        val connectedVin: String? = null, val imported: Set<Pair<String, String>> = emptySet(),
        val problems: Map<String, String> = emptyMap(),
        val connectedAt: Long? = null, // phone time the current connection opened
    ) {
        fun isConnected(vin: String?) = vin != null && vin == connectedVin
        fun importedCount(vin: String) = imported.count { it.first == vin }
    }

    private val _state = MutableStateFlow(State())
    val state = _state.asStateFlow()

    private val _changed = MutableSharedFlow<String>(extraBufferCapacity = 16)
    /** The VIN of a car whose stored data the car link has just changed; the open app reloads it. */
    val changed = _changed.asSharedFlow()
    fun dataChanged(vin: String) { _changed.tryEmit(vin) }

    /** Also counts as a sync (phone time), so Home's "Updated" moves even when the car sends no new trip. */
    fun connected(vin: String, now: Long = System.currentTimeMillis()) {
        CarSources.store().markSeen(vin, now)
        _state.update { it.copy(connectedVin = vin, connectedAt = now, problems = it.problems - vin) }
        dataChanged(vin)
    }
    /** Why the car link doesn't work (English, shown translated); null clears it. */
    fun problem(vin: String, text: String?) = _state.update { it.copy(problems = if (text == null) it.problems - vin else it.problems + (vin to text)) }
    fun disconnected(vin: String) = _state.update { if (it.connectedVin == vin) it.copy(connectedVin = null, connectedAt = null) else it }

    /** [ids] are trips that were not stored before; one already counted stays counted once. */
    fun imported(vin: String, ids: Collection<String>) = _state.update { s -> s.copy(imported = s.imported + ids.map { vin to it }) }

    /** The car was removed: nothing about it is kept. */
    fun forget(vin: String) {
        disconnected(vin)
        _state.update { s -> s.copy(imported = s.imported.filterNot { it.first.equals(vin, true) }.toSet(), problems = s.problems - vin) }
    }

    internal fun reset() { _state.value = State() }
}
