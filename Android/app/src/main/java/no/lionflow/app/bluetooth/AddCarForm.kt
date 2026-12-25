package no.lionflow.app.bluetooth

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import no.lionflow.app.ui.AppViewModel
import no.lionflow.app.ui.EMPTY_EXPORT

/**
 * The entries of "Add a car" and the one job on them (reading the export, or importing it). Kept by the view model, so
 * that they outlive the screen. [account] is the open account and its customer. Main thread only.
 */
class AddCarForm(private val vm: AppViewModel, private val account: () -> Pair<String, String?>) {
    /** Null: nothing entered. */
    var entries by mutableStateOf<AddCarState?>(null)
        private set
    private var job: Job? = null
    private var openedFor: Pair<String, String?>? = null
    private var online: Pair<String, List<String>>? = null
    private var forgotten by mutableIntStateOf(0)

    /** [read] once per VIN: the lists are encrypted, and the screen asks at each redraw. */
    fun online(vin: String, read: () -> List<String>): List<String> {
        forgotten // read, so that the screen draws again after forgetOnline
        return (online?.takeIf { it.first == vin } ?: (vin to read()).also { online = it }).second
    }

    fun forgetOnline() {
        online = null
        forgotten++
    }
    val state: AddCarState get() = entries ?: AddCarState(connection = vm.newCarConnection)

    private fun set(s: AddCarState) {
        if (entries == null) openedFor = account()
        entries = s
    }

    fun edit(change: (AddCarState) -> AddCarState) = set(AddCarModel.typed(state, change(state)))

    /** drop() covers this app's own paths; the widget or car screen can change the account without it. */
    private fun sameAccount(): Boolean {
        val (id, customer) = openedFor ?: return true
        val now = account()
        // A customer that can't be read just now is no other account: canAddBtCar refuses that save, the entries stay.
        return id == now.first && (customer == null || now.second == null || customer == now.second)
    }

    /** Forgets the entries. The job stops; an import that has started to store finishes. */
    fun drop() {
        job?.cancel()
        entries = null
        online = null
    }

    /** Reads the picked MyPeugeot export; Save is off until it is done, so that it can't go without the file. */
    fun read(read: () -> String?): Job? {
        if (state.saving) return null
        job?.cancel() // the newer pick wins
        set(state.copy(reading = true))
        return vm.viewModelScope.launch {
            val file = vm.readImport(read)
            if (file == null || file.cars.isEmpty()) {
                set(AddCarModel.unpicked(state))
                vm.toastText(when {
                    file == null || file.rows.isEmpty() && !file.noTrips -> "Couldn't read that file"
                    file.noTrips -> EMPTY_EXPORT
                    else -> "That is not a MyPeugeot export"
                })
            } else set(AddCarModel.picked(state, file))
        }.also { job = it }
    }

    /**
     * Saves the car, then imports the picked file. The screen stays until the import is done; after a failure it keeps
     * the entries, and Save tries again (the car is stored under its VIN, so it is not added twice).
     */
    fun save(): Job? {
        if (!sameAccount()) { vm.closeAddCar(); return null }
        val s = state
        val ready = s.copy(vin = s.vin.trim(), name = s.name.trim())
        if (!vm.canAddBtCar(ready) || !vm.addBluetoothCar(ready)) return null
        val other = AddCarModel.otherCar(ready)
        val file = ready.file
        if (file == null || other != null) {
            if (other != null) vm.toastText("The car was added without the import: the export is for another car.")
            vm.closeAddCar()
            return null
        }
        set(s.copy(saving = true, failed = false))
        return vm.viewModelScope.launch {
            val done = vm.applyImport(file, ready.vin.uppercase())
            ensureActive() // dropped meanwhile: the screen may be a newer one
            if (done) vm.closeAddCar() else set(state.copy(saving = false, failed = true))
        }.also { job = it }
    }
}
