package no.lionflow.app.bluetooth

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** What the car link and the imports did since the app started; kept in memory only. */
object BtSession {
    data class State(val connectedVin: String? = null, val imported: Set<Pair<String, String>> = emptySet()) {
        fun isConnected(vin: String?) = vin != null && vin == connectedVin
        fun importedCount(vin: String) = imported.count { it.first == vin }
    }

    private val _state = MutableStateFlow(State())
    val state = _state.asStateFlow()

    fun connected(vin: String) = _state.update { it.copy(connectedVin = vin) }
    fun disconnected(vin: String) = _state.update { if (it.connectedVin == vin) it.copy(connectedVin = null) else it }

    /** [ids] are trips that were not stored before; one already counted stays counted once. */
    fun imported(vin: String, ids: Collection<String>) = _state.update { s -> s.copy(imported = s.imported + ids.map { vin to it }) }

    internal fun reset() { _state.value = State() }
}
