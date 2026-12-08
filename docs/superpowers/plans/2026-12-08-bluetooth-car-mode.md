# Bluetooth Car Mode Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let a car without connected services be added as a "Bluetooth only" car that shows locally stored data, never calls the servers, and survives sign-out as locked data.

**Architecture:** All new code lives in `no.lionflow.app.bluetooth` (plus one new asset `l10n-bluetooth.tsv`). Upstream files get minimal, marked HOOK edits that ask `CarSources.forVin(vin)`; it returns a source for a Bluetooth car and `null` for any other car (`null` = do what the code does today). The Bluetooth protocol (`BtSync` implementation) is out of scope here (Phase 3).

**Tech Stack:** Kotlin, Jetpack Compose, WorkManager, JUnit4 + org.json + Robolectric (already in `Android/app/build.gradle.kts`), Android Gradle project in `Android/`.

**Spec:** `docs/superpowers/specs/2026-12-08-bluetooth-car-mode-design.md` (read it and `CLAUDE.md` first).

## Prototype slice (2026-12-08)

Today's target is an installable debug prototype: a Bluetooth car is added, shown from stored data, and filled by a MyPeugeot SQLite import. Run these tasks in this order (each is self-contained):

1. T1 (build environment), T2, T3 (Phase 0, own branch `fix/no-online-car-refetch`), then merge it into `feature/bluetooth-cars`.
2. T4, T5, T6, T7, T8, T9, T10 (T4-T10 in order).
3. T12 (translations), T13 (car list and `addBluetoothCar`), T14 (`refresh()`/`loadTrips()`).
4. T15a: only the add-car state (`UiState.addCar`) and the 40400 -> add-car hop (part of T15).
5. T16 (`AddCarModel`), T17 (`AddCarScreen`).
6. T18a: only "Remove car and its data" (part of T18; no lock UI).
7. T-IMPORT (to be added): MyPeugeot SQLite import. It must write through `BtCarStore.add` / `saveSnapshot` and produce status/trip JSON in the server formats; it uses `AppViewModel.addBluetoothCar` (T13) to refresh the list.

Deferred past the prototype: T11 (KeepAlive, with its own renewal design), T15b (customer-ID retry, locked reason, `signOut()` keeps the account), T18b (locked rows, sign-in message), T19, Phase 2 (T20-T25), Phase 3.

Known prototype limits: no keep-alive (the sign-in can go stale, the car then locks until the next sign-in), no locked row in the car list, no lock UI, and while a Bluetooth car is selected the widget, watch and Android Auto may show their empty state (Phase 2 fixes that).

## Paths and conventions

- `MAIN/` = `Android/app/src/main/java/no/lionflow/app/`. `TEST/` = `Android/app/src/test/java/no/lionflow/app/`. `ASSETS/` = `Android/app/src/main/assets/`.
- **New package:** `MAIN/bluetooth/`. Tests for it: `TEST/bluetooth/`.
- **HOOK** = an edit to any file outside `MAIN/bluetooth/` and `ASSETS/l10n-bluetooth.tsv`, except the Phase 0 upstream fixes (Tasks 2-3), which are plain fixes in plain wording, carry no "bluetooth" text and are not hooks. Every HOOK carries a one-line comment `// HOOK(bluetooth): <why>`, and stays as short as it can (ideally one to three lines that call into the package). No refactors of upstream code.
- Do not touch `research/`, `iOS/`, `ASSETS/l10n.tsv`.
- Verification runs through `$GRADLE`, defined in Task 1. `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.bluetooth.*'` is the unit-test command; `$GRADLE :app:assembleDebug :wear:assembleDebug` is the build command.
- Commits: Phase 0 goes on its own branch off `main` (`fix/no-online-car-refetch`), so it can be an upstream PR. Phases 1 to 3 go on `feature/bluetooth-cars`. A push to `main` publishes a release and the commit message becomes the public release notes, so write commit messages as plain, user-facing notes. Never push to `main` from this plan.

## Global Constraints

- Android only. No iOS change. No new Gradle dependency.
- Online cars behave exactly as today (anti-goal). Every hook returns "do what you do today" when `CarSources.forVin(vin) == null`.
- A Bluetooth car's session makes no server call: no status, trips, maintenance or alerts calls, no "Couldn't update" toast, no 40400 log entry.
- Car data is deleted only when the user removes the car. Sign-out (`api.signOut()` -> `secure.clear()`) must never touch `BtCarStore`. When signed out or the session expired, data stays but is locked (not shown).
- Ownership key is the account's **customer ID** (`api.customerId`); "locked" depends on being signed in, not on whether a customer ID is stored (`forgetSignIn` keeps the customer ID).
- Token rule (CLAUDE.md): persist the new refresh token first, one renewal at a time. `KeepAlive` must never switch the global `secure.profile`.
- New user-visible strings: English text in code, translated through `tr(...)`; each needs a row in `ASSETS/l10n-bluetooth.tsv` with all 11 languages, columns `en fr de es nb nl fi da pt pl it` (tab separated, same header line as `l10n.tsv`). Texts with values use `{0}` templates.
- Bluetooth permissions follow `RouteService.hasBluetooth` (`MAIN/route/`).
- Phase 1: the widget, watch and Android Auto see no car while a Bluetooth car is selected (via the `StellantisApi` cache/`pick()` hook) and make no server call. They may show their empty state meanwhile (widget "Open LionFlow to finish setup", watch "No car on this account"); Phase 2 fixes that with one hook per surface, which shows "Last sync: …" in place of "Updated …" and offers no commands.
- `CarSources.forVin(vin)` is visibility-based (signed in and customer ID matches). Every hook that asks "is this a Bluetooth car" uses `CarSources.forVin(vin) != null`, never `store.isBluetooth`, so a locked car or another account's car is treated like an online car.

## Review Focus

Failure modes the spec implies; the test that pins each is in the task named.

1. An account with no online car and no Bluetooth car, opened twice: the second `refresh()` makes no request and shows no toast (Task 2, 3). After a new sign-in, the car list is fetched again (Task 2).
2. The same VIN in the server list and in `BtCarStore`: one car, connection setting wins (Task 7).
3. Sign out while a Bluetooth car is selected: the car is locked, not shown, and `pick()` falls back to a visible car without error (Task 7, 9; the locked row is Task 18b).
4. `loadUserInfo()` fails at sign-in, so there is no customer ID: Bluetooth cars stay locked with the reason shown, nothing is deleted (Task 4, 15b).
5. `KeepAlive` with two accounts where one refresh token is already dead: the other account is still renewed, no car data is deleted, the dead one just locks (Task 11).

---

## Phase 0: separate upstream fix (own branch `fix/no-online-car-refetch`, no Bluetooth code)

### Task 1: Build and test environment (no repo files)

**Files:** none in the repo. Create `~/lionflow-build/Dockerfile` outside the repo.

This machine has no `gradle`, no `ANDROID_HOME`, and JDK 25 (not 17). Docker 29 is installed, no Gradle image pulled. An uncapped container crashed this laptop, so every run is capped.

- [ ] **Step 1: Write `~/lionflow-build/Dockerfile`**

`FROM gradle:8.11.1-jdk17` (after `docker pull`, pin by digest: `docker inspect --format '{{index .RepoDigests 0}}' gradle:8.11.1-jdk17`, and use `FROM <that digest>`). Install `unzip`, download Google's `commandlinetools-linux-*_latest.zip` to `/opt/android/cmdline-tools/latest`, set `ENV ANDROID_HOME=/opt/android`, then `yes | sdkmanager --licenses` and `sdkmanager "platforms;android-36" "build-tools;35.0.0" "platform-tools"` (compileSdk is 36 in `app` and `wear`). Create the SDK dir writable by uid 1000.

- [ ] **Step 2: Build the image and define the runner**

```bash
docker build -t lionflow-gradle ~/lionflow-build
export GRADLE='docker run --rm --memory 4g --cpus 2 -v /home/simon/Userdata/Git/lionflow:/work:z -v lionflow-gradle-home:/home/gradle/.gradle -w /work/Android lionflow-gradle gradle --no-daemon -Dorg.gradle.jvmargs=-Xmx2g'
```

- [ ] **Step 3: Prove it works on the unchanged branch**

Run: `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.model.LockHoldTest'`
Expected: `BUILD SUCCESSFUL`, the test ran. Then `$GRADLE :app:assembleDebug :wear:assembleDebug`: `BUILD SUCCESSFUL`.

- [ ] **Step 4:** If the image cannot be built (no network for the SDK), fall back: push the branch and read the result of `.github/workflows/check.yml` (it runs the same build and `model.*` tests on every non-main push touching `Android/**`). Tell the owner before pushing; do not push without their say-so.

No commit.

### Task 2: Remember "no cars on this account" so the car list is not re-fetched

**Files:**
- Modify (upstream fix, not a hook): `MAIN/api/StellantisApi.kt` (`exchangeCode()` ~line 237, `vehicles()` ~337, `currentVehicle()` ~394, constants ~581)
- Create: `MAIN/api/NoCars.kt`
- Test: `TEST/api/NoCarsTest.kt` (create; the directory `TEST/api/` is new)

**Interfaces:**
- Produces (exact, pure, no Android or HTTP):
```kotlin
object NoCars {
    /** Runs [fetch] unless [flagSet]; returns null without calling it when the account is known to have no cars. */
    suspend fun <T : Any> fetchUnlessEmpty(flagSet: Boolean, fetch: suspend () -> T?): T?
    /** New value of the flag after a car-list attempt. [error] == null means the list came back. true = ApiException with noData; false = success; null = any other error (leave the flag as it is). */
    fun flagAfter(error: Throwable?): Boolean?
}
```
- Produces: `StellantisApi.currentVehicle(): Vehicle?` returns `null` without any request when the last car-list answer for this profile was "no vehicle" (`ApiException.noData`). `K_NOCARS = "no_cars"` is stored per profile in `secure`. It is cleared only by (a) a successful `vehicles()` answer and (b) a new sign-in (`exchangeCode`). Routine token renewal (`refreshOauth`, which also ends in `tokenRequest`) never clears it.

- [ ] **Step 1: Write failing tests in `NoCarsTest`** (plain JUnit, `kotlinx.coroutines.runBlocking`, no Robolectric, no HTTP): `skipsFetchWhenFlagSet` (a counter lambda is never called, result is `null`), `fetchesWhenFlagClear` (counter is 1, returns the lambda's value), `noDataSetsFlag` (`flagAfter(ApiException(404, "x"))` == true), `noDataByMessageSetsFlag` (`ApiException(0, "40400 No vehicle found")` == true), `successClearsFlag` (`flagAfter(null)` == false), `otherErrorLeavesFlag` (`flagAfter(ApiException(500, "x"))` == null, `flagAfter(java.io.IOException())` == null). Every test asserts on a value; none is allowed to be assert-free. The per-profile behaviour and the `exchangeCode` clearing are covered by the manual check in Task 3, not by a test.
- [ ] **Step 2: Run** `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.api.NoCarsTest'`. Expected: FAIL (compile error, `NoCars` missing).
- [ ] **Step 3: Implement `NoCars`, then the three edits in `StellantisApi`.** (a) `vehicles()` already has `val requestProfile = profile`. Wrap the `authed { … }` result so that the outcome goes through `NoCars.flagAfter`: on `true` write `secure.put(K_NOCARS, "1", requestProfile)`, on `false` write `secure.put(K_NOCARS, null, requestProfile)`, on `null` write nothing; the `ApiException` is rethrown unchanged. Always pass `requestProfile` (the account may change while the request is out; the code already guards `profile != requestProfile` there). (b) `currentVehicle()` becomes `cachedVehicle() ?: NoCars.fetchUnlessEmpty(secure.get(K_NOCARS) != null) { pick(vehicles()) }`. (c) In `exchangeCode()` only (not in `tokenRequest`, which `refreshOauth` shares), after `tokenRequest(url)`: `secure.put(K_NOCARS, null)`, so a new sign-in fetches the car list again. Add `const val K_NOCARS = "no_cars"` beside `K_VEHICLES`. The "Reload cars" action (`AppViewModel.reloadVehicles`) calls `vehicles()` directly, so it still refetches. Comments in plain wording, no word "bluetooth".
- [ ] **Step 4: Run the same command.** Expected: PASS. Also `$GRADLE :app:assembleDebug`.
- [ ] **Step 5: Commit** on branch `fix/no-online-car-refetch`: subject "No more 'no vehicle found' errors for accounts without an online car", body in plain user language.

### Task 3: `refresh()` and the other callers stay quiet when there is no car

**Files:**
- Modify (upstream fix, not a hook): `MAIN/ui/AppViewModel.kt` (`refresh()`, ~lines 709-725: the `?: throw IllegalStateException("No car on this account")`), `MAIN/car/CarHub.kt` (`refresh()` ~147, `loadTrips()` ~253)
- Verify only, no edit: `MAIN/api/RemoteControl.kt:487` (already `?: return true`), `MAIN/wear/WearService.kt:61` (replies "No car on this account" when the car is `null`; deliberately left for Phase 2, Task 22) and `:173` (already inside a `try`)
- Test: none new (Task 2 covers the logic; this task is call-site only)

**Interfaces:**
- Consumes: Task 2's `currentVehicle()` returning `null` with no request.
- Produces: no toast, no `remote.addLog("refresh failed …")`, `refreshing=false` after `refresh()` finds no car.

- [ ] **Step 1:** In `AppViewModel.refresh()`, replace the throw with a quiet exit: `val cached = _ui.value.vehicle ?: api.currentVehicle() ?: run { _ui.update { it.copy(refreshing = false) }; return@launch }`. `AppViewModel.loadTrips()` never calls `currentVehicle()` (it starts with `_ui.value.vehicle ?: return`), so it needs no change. In `CarHub`, `refresh()` (~147) and `loadTrips()` (~253, already `?: return@launch`) must return quietly on `null`; `CarHub.refresh()` already only sets `diag`, make sure it shows no `say(...)` toast for a `null` car. The only callers of `currentVehicle()` are `CarHub` (147, 253), `RemoteControl` (487), `WearService` (61, 173) and `AppViewModel` (720); no other.
- [ ] **Step 2: Run** `$GRADLE :app:assembleDebug :wear:assembleDebug` and `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.*'`. Expected: BUILD SUCCESSFUL, all pass.
- [ ] **Step 3: Manual check** (owner's device or emulator, account with no cars): open the app twice, pull to refresh; the in-app log shows one 40400 line at most, no "Couldn't update" toast.
- [ ] **Step 4: Commit** (same branch): plain note, "Accounts with no online car no longer show a 'Couldn't update' message or keep asking the servers."

---

## Phase 1: the `bluetooth` package and its hooks (branch `feature/bluetooth-cars`)

Merge or rebase the Phase 0 branch first (or start from it) so `currentVehicle()` already has the fix.

### Task 4: `BtCar`, `BtFeature`, `BtStorage`, `BtCarStore` (pure logic)

**Files:**
- Create: `MAIN/bluetooth/BtCar.kt`, `MAIN/bluetooth/BtCarStore.kt`
- Test: `TEST/bluetooth/BtCarStoreTest.kt`

**Interfaces:**
- Produces (exact):
```kotlin
enum class BtFeature { Trips, OdometerFuel, ParkedPosition, ServiceDue, CarAlerts }
enum class BtEnergy(val motorization: String) { Petrol("thermal"), Diesel("thermal"), Electric("electric"), Hybrid("hybrid") }
data class BtCar(val vin: String, val name: String, val energy: BtEnergy, val deviceAddress: String,
                 val features: Set<BtFeature>, val customerId: String?, val profileId: String,
                 val brand: String, val country: String)
data class BtSnapshot(val statusJson: String?, val tripsJson: String?, val syncedAtMillis: Long?)
interface BtStorage { fun get(key: String): String?; fun put(key: String, value: String?); fun keys(): Set<String> }
class BtCarStore(private val storage: BtStorage) {
    fun all(): List<BtCar>
    fun add(car: BtCar)                       // same VIN replaces
    fun remove(vin: String)                   // car + its snapshot; nothing else
    fun isBluetooth(vin: String): Boolean
    fun get(vin: String): BtCar?
    fun visibleFor(customerId: String?, signedIn: Boolean): List<BtCar>  // [] unless signedIn && customerId != null && car.customerId == customerId
    fun lockedFor(customerId: String?, signedIn: Boolean): List<BtCar>   // all() minus visibleFor(...); same argument order as visibleFor
    fun setFeatures(vin: String, features: Set<BtFeature>)
    fun saveSnapshot(vin: String, statusJson: String?, tripsJson: String?, atMillis: Long)
    fun snapshot(vin: String): BtSnapshot?
}
```
Store data as one JSON string per key (`"car:<vin>"`, `"snap:<vin>"`) via `org.json`. Put `BtFeature`, `BtEnergy`, `BtCar`, `BtSnapshot` in `BtCar.kt`; `BtStorage` and `BtCarStore` in `BtCarStore.kt`. Also in `BtCarStore.kt`: `internal class MemoryBtStorage : BtStorage` (a `HashMap`; production uses it only as the not-yet-initialised default in Task 6; tests use it too). `lockedFor` takes the same argument order as `visibleFor`.

- [ ] **Step 1: Write failing tests** in `BtCarStoreTest`: `addThenAllReturnsIt`, `sameVinReplaces`, `removeDeletesCarAndSnapshot`, `removeLeavesOtherCars`, `visibleOnlyForMatchingCustomerId`, `lockedWhenSignedOut` (signedIn=false -> `visibleFor` is empty, `lockedFor` has the car), `lockedWhenCustomerIdNull` (Review Focus 4: signedIn=true, customerId=null -> locked, `all()` still has it), `reopenedStoreReadsSameCars` (a second `BtCarStore` over the same storage reads the car; this tests persistence only, the sign-out guarantee is Task 5's file-name test), `snapshotRoundTrip`, `setFeaturesPersists`. Note in the store: a corrupt `_keys` index is read as empty (`SecureStore.get` returns null on a decrypt error); that is accepted for now.
- [ ] **Step 2: Run** `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.bluetooth.BtCarStoreTest'`. Expected: FAIL (compile error, classes missing).
- [ ] **Step 3: Implement** the signatures above in the two files.
- [ ] **Step 4: Run again.** Expected: PASS.
- [ ] **Step 5: Commit** "Bluetooth cars: stored car data (not used yet)".

### Task 5: Encrypted storage in its own file

**Files:**
- Create: `MAIN/bluetooth/SecureBtStorage.kt`
- Test: `TEST/bluetooth/SecureBtStorageTest.kt`
- Modify: none

**Interfaces:**
- Consumes: `BtStorage` (Task 4); `no.lionflow.app.data.SecureStore(context, file: String)` (its `file` parameter gives a separate encrypted prefs file; read `MAIN/data/SecureStore.kt` for `get`/`put`/key listing).
- Produces: `class SecureBtStorage(ctx: Context) : BtStorage` wrapping `SecureStore(ctx, "lf_bluetooth")`. `keys()` lists stored keys (add a small `keys()` to the wrapper using the prefs file name if `SecureStore` has none; if `SecureStore` needs a new method that is a HOOK, prefer instead tracking an index key `"_keys"` inside the wrapper and touch nothing upstream).

- [ ] **Step 1:** Implement the wrapper. Ensure no call path from `StellantisApi.signOut()` reaches it (the file name differs, so `secure.clear()` cannot).
- [ ] **Step 2: Test** `TEST/bluetooth/SecureBtStorageTest.kt` (plain JUnit; the Keystore cannot run in JVM tests): `fileDiffersFromMainStore` asserts `SecureBtStorage.FILE == "lf_bluetooth"` and `SecureBtStorage.FILE != "lf_secure"` (the file `api.signOut()` -> `secure.clear()` empties). Add `const val FILE` in a `companion object` of `SecureBtStorage` and use it in the `SecureStore(ctx, FILE)` call. The real encryption is checked on a device (Task 19 checklist or the prototype manual run).
- [ ] **Step 2b: Run** `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.bluetooth.SecureBtStorageTest'` then `$GRADLE :app:assembleDebug`. Expected: PASS, BUILD SUCCESSFUL.
- [ ] **Step 3: Commit.**

### Task 6: `CarSource` and `CarSources`

**Files:**
- Create: `MAIN/bluetooth/CarSource.kt`
- Test: `TEST/bluetooth/CarSourcesTest.kt`

**Interfaces:**
- Consumes: `BtCarStore`, `BtCar`, `BtFeature` (Task 4).
- Produces (exact):
```kotlin
interface CarSource {
    fun statusJson(vin: String): org.json.JSONObject       // snapshot status, or the blank status for the car's energy type
    fun tripsJson(vin: String): List<org.json.JSONObject>  // server trip JSON format; empty if Trips is off
    fun features(vin: String): Set<BtFeature>
    fun lastSync(vin: String): Long?                        // null = never
    val car: BtCar
}
/** The one place that turns a source's status JSON into a VehicleStatus; used by Task 14 and Task 20-24. */
fun CarSource.status(parse: (org.json.JSONObject) -> no.lionflow.app.model.VehicleStatus): no.lionflow.app.model.VehicleStatus = parse(statusJson(car.vin))
object CarSources {
    fun init(store: BtCarStore, selectedVin: () -> String?, customerId: () -> String?, signedIn: () -> Boolean,
             blank: (BtCar) -> org.json.JSONObject)
    fun forVin(vin: String?): CarSource?   // null unless vin is a Bluetooth car that is visible (store.visibleFor(customerId(), signedIn()))
    fun selected(): CarSource?             // forVin(selectedVin())
    fun store(): BtCarStore                // before init(): an empty BtCarStore(MemoryBtStorage()); never throws
}
```
`blank` is injected so tests do not need `StellantisApi`; production passes `{ car -> app.api.blankStatus(BtVehicles.toVehicle(car)) }` (Task 10; `BtVehicles` is Task 7, so only the wiring in Task 10 needs it). Before `init`, `forVin`/`selected` return `null` and `store()` is empty: existing Robolectric tests (`CarRealScreensTest.CarApp` overrides `onCreate()` and never runs `BtWiring`) hit the Task 9 hooks and must keep behaving as today.

- [ ] **Step 1: Tests:** `forVinNullForOnlineCar`, `forVinNullForNullVin`, `forVinNullWhenLocked`, `statusJsonIsBlankBeforeFirstSync` (blank lambda called with the car), `statusJsonIsSnapshotAfterSync`, `tripsEmptyWhenTripsFeatureOff`, `lastSyncNullBeforeSync`, `beforeInitStoreIsEmptyAndForVinNull` (a fresh `CarSources` state: `store().all()` empty, `forVin("X")` null, no exception; reset `CarSources` between tests with an `internal fun reset()`).
- [ ] **Step 2: Run** `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.bluetooth.CarSourcesTest'`. Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run.** Expected: PASS.
- [ ] **Step 5: Commit.**

### Task 7: List merge and `pick()` exclusion (pure functions)

**Files:**
- Create: `MAIN/bluetooth/BtVehicles.kt`
- Test: `TEST/bluetooth/BtVehiclesTest.kt`

**Interfaces:**
- Consumes: `no.lionflow.app.api.Vehicle(id, vin, motorization, brand, pictureUrl, maintenanceHref, modelLabel)`, `BtCar`.
- Produces (exact):
```kotlin
object BtVehicles {
    fun toVehicle(car: BtCar): Vehicle                       // id = "bt:<vin>", motorization = car.energy.motorization, brand = car.brand, pictureUrl = null, maintenanceHref = null, modelLabel = car.name
    fun merge(server: List<Vehicle>, bluetooth: List<BtCar>): List<Vehicle>   // server cars whose VIN is Bluetooth are replaced by toVehicle (same VIN = one car, Bluetooth setting wins); extra Bluetooth cars appended
    fun excludeBluetooth(server: List<Vehicle>, isBluetooth: (String) -> Boolean): List<Vehicle>
    fun pick(list: List<Vehicle>, selectedVin: String?, isBluetooth: (String) -> Boolean): Vehicle?   // null if selectedVin is Bluetooth; else the old rule: matching VIN, else first
}
```

- [ ] **Step 1: Tests:** `mergeSameVinShowsOneBluetoothCar` (Review Focus 2), `mergeAppendsBluetoothOnlyCar`, `mergeKeepsOnlineCarsUntouched`, `excludeDropsBluetoothVins`, `pickNullWhenSelectedIsBluetooth`, `pickFallsBackToFirstOtherwise` (equals today's `list.firstOrNull { it.vin == selectedVin } ?: list.firstOrNull()`), `pickNullListIsNull`.
- [ ] **Step 2: Run** `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.bluetooth.BtVehiclesTest'`. Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run.** Expected: PASS.
- [ ] **Step 5: Commit.**

### Task 8: `BtCaps` and the `Caps` hook

**Files:**
- Create: `MAIN/bluetooth/BtCaps.kt`
- Modify (HOOK): `MAIN/ui/Caps.kt` (`tab()`, `fuel()`, `climate()`, `lockState()`; `tab` is an expression-bodied `when` today: make it a block body so the first line can return)
- Test: `TEST/bluetooth/BtCapsTest.kt`

**Interfaces:**
- Consumes: `CarSources.selected()` (Task 6), `Tab` enum (`Home, Charging, Map, Climate, Service, Trips, Settings, Reports`, in `MAIN/ui/AppViewModel.kt`).
- Produces:
```kotlin
object BtCaps {
    fun tabAllowed(tab: Tab, car: BtCar): Boolean
    // Home, Settings: true. Charging: energy is Electric or Hybrid. Map: ParkedPosition on.
    // Climate: false (remote command). Service: ServiceDue on. Trips: Trips on. Reports: Trips on.
    fun fuelAllowed(car: BtCar): Boolean   // OdometerFuel on
}
```
No lock/command helpers: there are no commands for a Bluetooth car, and the `Caps` hook returns `false` for `climate` and `lockState` directly.
`BtFeature.CarAlerts` is stored but has no effect until Phase 3 (nothing shows car alerts from a Bluetooth source yet).

- [ ] **Step 1: Tests:** `petrolCarHasNoChargingTab`, `electricCarHasChargingTab`, `hybridCarHasChargingTab`, `climateTabOff` (for every energy), `mapFollowsParkedPositionFeature`, `serviceFollowsServiceDue`, `tripsFollowsTripsFeature`, `reportsFollowTripsFeature`, `homeAndSettingsAlwaysOn`, `fuelFollowsOdometerFuelFeature`.
- [ ] **Step 2: Run** `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.bluetooth.BtCapsTest'`. Expected: FAIL.
- [ ] **Step 3: Implement `BtCaps`.** HOOKs in `Caps`: `tab(...)`: first line `CarSources.selected()?.let { return BtCaps.tabAllowed(tab, it.car) }` (an online car falls through unchanged). `fuel(st)`: first line `CarSources.selected()?.let { return BtCaps.fuelAllowed(it.car) && st != null && st.energyType != "Electric" }`. `climate(st)` and `lockState(st)`: first line `if (CarSources.selected() != null) return false`. `battery()` is not hooked (Charging is gated by `tab`).
- [ ] **Step 4: Run, then** `$GRADLE :app:assembleDebug`. Expected: PASS, BUILD SUCCESSFUL.
- [ ] **Step 5: Commit.**

### Task 9: `StellantisApi` hooks: cache, `pick()` and `currentVehicle()`

**Files:**
- Modify (HOOK): `MAIN/api/StellantisApi.kt` (`cachedVehiclesOf` ~378, `pick` ~392, `currentVehicle` ~394)
- Test: covered by `BtVehiclesTest` (Task 7); compile check here

**Interfaces:**
- Consumes: `BtVehicles.excludeBluetooth`, `BtVehicles.pick`, `CarSources.forVin`, `CarSources.selected()` (Task 6, which returns an empty store and `null` before init).
- Produces: nothing new. There is no `renewProfile` here: it belongs to the deferred Task 11, to be designed with the token lock there.

- [ ] **Step 1:** `cachedVehiclesOf(profile)`: wrap the result with `BtVehicles.excludeBluetooth(list) { CarSources.forVin(it) != null }`. `pick(list)`: `= BtVehicles.pick(list, selectedVin) { CarSources.forVin(it) != null }`. The predicate is `forVin(...) != null` (visible Bluetooth car), not `store.isBluetooth`: a locked car, or another account's car with the same VIN, then behaves like an online car and `pick()` falls back to the first car (Review Focus 3).
- [ ] **Step 2:** `currentVehicle()`: first line `if (CarSources.selected() != null) return null` (HOOK comment), so a selected Bluetooth car never causes a car-list fetch for any caller (workers, watch, Android Auto, `StatusWorker`); the Task 2 line stays after it. This guard is what keeps the Global Constraint "no server call".
- [ ] **Step 3: Run** `$GRADLE :app:assembleDebug :wear:assembleDebug` and `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.*'`. Expected: PASS (existing tests unchanged; `CarRealScreensTest` never runs `BtWiring`, so these hooks must be no-ops before `CarSources.init`).
- [ ] **Step 4: Commit.**

### Task 10: `BtSync` interface and app wiring

**Files:**
- Create: `MAIN/bluetooth/BtSync.kt`, `MAIN/bluetooth/BtWiring.kt`
- Modify (HOOK): `MAIN/LionFlowApp.kt` (`onCreate`, near line 52)

**Interfaces:**
- Produces (exact; this is the whole Phase 3 contract):
```kotlin
interface BtSync {
    /** Reads the car over Bluetooth and writes ONLY into [store]: status in the Stellantis status JSON (parseStatus reads it unchanged), trips in the server trip JSON (api.parseTrips). */
    suspend fun sync(car: BtCar, store: BtCarStore): Boolean   // true = new data stored
}
object BtWiring { fun init(app: LionFlowApp) }
```
No `BtSync` implementation is added.
- `BtWiring.init` builds `BtCarStore(SecureBtStorage(app))` and calls `CarSources.init(store, { app.api.selectedVin }, { app.api.customerId }, { app.api.isSignedIn }, { car -> app.api.blankStatus(BtVehicles.toVehicle(car)) })`.

- [ ] **Step 1:** Write the two files. HOOK in `LionFlowApp.onCreate`: `no.lionflow.app.bluetooth.BtWiring.init(this)` as the first line after the api and settings exist (before any worker could call `pick()`).
- [ ] **Step 2: Run** `$GRADLE :app:assembleDebug`. Expected: BUILD SUCCESSFUL.
- [ ] **Step 3: Commit.**

### Task 11: `KeepAlive` (DEFERRED past the prototype)

This task now also owns the renewal it needs. `StellantisApi.refreshOauth`/`tokenRequest` do not take `tokenLock` (only `accessToken()` and one other call site wrap them) and `refreshOauth` reads `cfg` from the ACTIVE account's brand and country. A profile-explicit renewal therefore needs a locked, per-profile-config upstream change (CLAUDE.md token rule). Design and get the owner's approval for that first; do not change token locking silently.

**Files:**
- Create: `MAIN/bluetooth/KeepAlive.kt`
- Modify (HOOK): `MAIN/api/StellantisApi.kt` (add `suspend fun renewProfile(profile: String)`, locked and per-profile, as designed above)
- Modify (HOOK): `MAIN/LionFlowApp.kt` (`scheduleBackgroundChecks()` ~line 57, next to the `status-check` scheduling; one call site only)
- Test: `TEST/bluetooth/KeepAliveTest.kt`

**Interfaces:**
- Consumes: `BtCarStore.all()`, `StellantisApi.renewProfile(profile)` (added in this task), `StellantisApi.isSignedInTo(profile)`.
- Produces:
```kotlin
object KeepAlive {
    fun profilesToRenew(cars: List<BtCar>, isSignedIn: (String) -> Boolean): List<String>   // distinct profileId of cars, only signed-in ones
    suspend fun renewAll(profiles: List<String>, renew: suspend (String) -> Unit): Int       // renews each; one failure (any Exception except CancellationException) does not stop the others; returns count renewed; never deletes data
    fun schedule(ctx: Context)   // unique periodic work "bt-keepalive", 12 h, KEEP, constraint NetworkType.CONNECTED
}
class KeepAliveWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params)  // doWork: renewAll(profilesToRenew(...)) with api::renewProfile; always Result.success()
```

- [ ] **Step 1: Tests:** `distinctProfilesOnly`, `skipsProfilesNotSignedIn`, `emptyWhenNoBluetoothCars`, `deadTokenDoesNotStopOthers` (Review Focus 5: first `renew` throws `AuthExpiredException`, second still called, result 1). `renewAll` takes no store, so "never deletes data" is true by signature and needs no test.
- [ ] **Step 2: Run** `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.bluetooth.KeepAliveTest'`. Expected: FAIL.
- [ ] **Step 3: Implement.** HOOK: `no.lionflow.app.bluetooth.KeepAlive.schedule(this)` inside `scheduleBackgroundChecks()` (not also in `onCreate`).
- [ ] **Step 4: Run, then** `$GRADLE :app:assembleDebug`. Expected: PASS.
- [ ] **Step 5: Commit.**

### Task 12: `l10n-bluetooth.tsv` and the `L10n` hook

**Files:**
- Create: `ASSETS/l10n-bluetooth.tsv`
- Modify (HOOK): `MAIN/ui/l10n/L10n.kt` (`load()`, ~line 63)
- Test: `TEST/bluetooth/L10nBluetoothTest.kt`

**Interfaces:**
- Produces: the file has the header line `en<TAB>fr<TAB>de<TAB>es<TAB>nb<TAB>nl<TAB>fi<TAB>da<TAB>pt<TAB>pl<TAB>it` and is loaded into the same lookup as `l10n.tsv`. Later tasks append their strings to it (each task lists its strings).

- [ ] **Step 1: Test** `L10nBluetoothTest` (reads `src/main/assets/l10n-bluetooth.tsv` and `src/main/assets/l10n.tsv`, relative to the working directory Gradle gives unit tests, `Android/app/`): `headerHasElevenLanguages`, `everyRowHasElevenNonBlankColumns`, `noDuplicateEnglishKeysAgainstL10nTsv` (a duplicate would shadow upstream), `noDuplicateEnglishKeysInsideFile`, `templatePlaceholdersMatchAcrossLanguages` (each row has the same `{n}` set in every column). The file starts with the header and these rows (all 11 languages each, no row twice): `Add a car`, `Online (connected services)`, `Bluetooth only`, `Bluetooth gives you:`, `Odometer & fuel`, `Parked position`, `Service due`, `Car alerts`, `Car's Bluetooth`, `VIN`, `Petrol`, `Diesel`, `Hybrid`, `Choose the car's Bluetooth device`, `Allow Bluetooth to pick your car`, `That VIN doesn't look right`, `Sign in first, then add your car`. (`Save`, `Cancel`, `Remove`, `Trips`, `Electric`, `Fuel` already exist in `l10n.tsv`: do not add them.) These are the strings Task 17 uses, so the test has real data.
- [ ] **Step 2: Run** `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.bluetooth.L10nBluetoothTest'`. Expected: FAIL before the file exists.
- [ ] **Step 3: Implement the HOOK:** make `load()` read `listOf("l10n.tsv", "l10n-bluetooth.tsv")` (a missing second file must not break loading), concatenating the `drop(1)` lines; nothing else changes.
- [ ] **Step 4: Run, then** `$GRADLE :app:assembleDebug`. Expected: PASS.
- [ ] **Step 5: Commit.**

### Task 13: `AppViewModel`: car list, selection, `garage()`, `addBluetoothCar`

**Files:**
- Modify (HOOK): `MAIN/ui/AppViewModel.kt` (`reloadVehicles()` ~359, the place that stores `_ui.value.vehicles` and restores the selected car, `garage()` ~259), `MAIN/api/StellantisApi.kt` (one-line accessor `fun customerIdOf(profile: String): String? = secure.get(K_CUSTOMER, profile)` next to `isSignedInTo`, ~line 381)

**Interfaces:**
- Consumes: `BtVehicles.merge`, `BtCarStore.visibleFor`, `CarSources.store()`.
- Produces: `fun addBluetoothCar(car: BtCar)` on `AppViewModel`: `CarSources.store().add(car)`; re-merges `_ui.vehicles` (`BtVehicles.merge(api.cachedVehicles(), store.visibleFor(api.customerId, api.isSignedIn))`); sets `api.selectedVin = car.vin`; sets `_ui.vehicle = BtVehicles.toVehicle(car)` and `photoPath`; then calls `refresh()` (Task 14 makes that read the source). Task 17 and T-IMPORT call this instead of `BtCarStore.add` directly.

- [ ] **Step 1:** Where the shown list is set (`vehicles = …` after `api.vehicles()` and from the cache), apply `BtVehicles.merge(serverList, store.visibleFor(api.customerId, api.isSignedIn))`. Selecting or restoring a car whose VIN is only in `BtCarStore` must work: where the code looks the VIN up in the cached list, look in the merged list.
- [ ] **Step 2:** `garage()`: for each account in `settings.accounts()`, the account's cars become `BtVehicles.merge(cachedVehiclesOf(a.id), store.visibleFor(api.customerIdOf(a.id), api.isSignedInTo(a.id)))`. (`garage()` shows `_ui.value.vehicles` for the active account, so the Step 1 merge covers that one.)
- [ ] **Step 3:** Add `addBluetoothCar` as described above.
- [ ] **Step 4: Run** `$GRADLE :app:assembleDebug :wear:assembleDebug` and `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.*'`. Expected: PASS.
- [ ] **Step 5: Commit.**

### Task 14: `AppViewModel`: `refresh()` and `loadTrips()` read the source

**Files:**
- Modify (HOOK): `MAIN/ui/AppViewModel.kt` (`refresh()` ~709, `loadTrips()` ~1251)

**Interfaces:**
- Consumes: `CarSources.forVin(_ui.value.vehicle?.vin)`, `CarSource.status(parse)` (Task 6), `api.parseStatus(vehicle, json)`, `api.parseTrips(vehicle, list)`.

- [ ] **Step 1:** In `refresh()`, right after the demo branch: `CarSources.forVin(_ui.value.vehicle?.vin)?.let { src -> applyBluetoothStatus(src); return }`. `applyBluetoothStatus` is a `private fun` inside `AppViewModel` (it must reach the private `withTripFuel` ~1061 and `applyHolds` ~784, so it cannot be an outside extension). It sets `status = withTripFuel(applyHolds(src.status { api.parseStatus(vehicle, it) }), _ui.value.trips)`, `lastRefresh = src.lastSync(vin) ?: 0L`, `statusMissing = false`, `refreshing = false`, and `tab` through `Caps.tab`. No network, no `WidgetData.save` (the widget is Phase 2).
- [ ] **Step 2:** In `loadTrips()`, after the demo branch and before `val v = _ui.value.vehicle ?: return`'s coroutine: for a Bluetooth car set `trips = api.parseTrips(vehicle, src.tripsJson(vin))` run through the same `TripEnergy.fill` line as the online path, `tripsLoading = false`, and return.
- [ ] **Step 3: Run** `$GRADLE :app:assembleDebug`. Expected: BUILD SUCCESSFUL. (The manual check with a real Bluetooth car is in Task 17.)
- [ ] **Step 4: Commit.**

### Task 15a: `AppViewModel`: add-car state and the 40400 hop (in the prototype)

**Files:**
- Modify (HOOK): `MAIN/ui/AppViewModel.kt` (`UiState` ~line 53, post sign-in ~lines 408-445, `reloadVehicles()` ~359)

**Interfaces:**
- Produces: `UiState.addCar: Boolean = false`; `fun closeAddCar()` sets it to `false` (Task 17's screen calls it). The "no vehicle" answer (`e.noData`) after sign-in, and in `reloadVehicles()`, sets `addCar = true` instead of the "no car available" toast when `CarSources.store().visibleFor(api.customerId, api.isSignedIn)` is empty; with visible Bluetooth cars it shows neither the toast nor the add-car flow.

- [ ] **Step 1:** Add the field and `closeAddCar()`. In the sign-in path (`none = true` branch) and in `reloadVehicles()` (the `catch … noData` branch), replace the toast with `_ui.update { it.copy(addCar = true) }` under the condition above; leave the toast for every other case unchanged.
- [ ] **Step 2: Run** `$GRADLE :app:assembleDebug`. Expected: BUILD SUCCESSFUL. (`ui.addCar` is consumed by Task 17.)
- [ ] **Step 3: Commit.**

### Task 15b: `AppViewModel`: customer-ID retry and `signOut()` (DEFERRED past the prototype)

**Files:**
- Modify (HOOK): `MAIN/ui/AppViewModel.kt` (post sign-in ~lines 408-445, `signOut()` ~533), `MAIN/data/Settings.kt` only if `accounts()` removal needs it (read `signOut()` first)
- Modify: `ASSETS/l10n-bluetooth.tsv`

**Interfaces:**
- Consumes: `CarSources.store()`, `api.loadUserInfo()`, `UiState.addCar` (Task 15a).
- Produces: after sign-in the phase is `Ready` (not `SetupRemote`) when `visibleFor(...)` is non-empty and the server list is empty; `UiState.btLockedReason: String?`.

- [ ] **Step 1:** After sign-in: if `api.customerId == null`, call `api.loadUserInfo()` once more (retry once); if still null, set `btLockedReason = "No customer ID from the brand: sign in again to see your Bluetooth car."` (Review Focus 4).
- [ ] **Step 2:** `signOut()`: if `store.all().any { it.profileId == profile }`, keep that account's entry in `settings.accounts()` (without tokens) instead of removing it (skip the `saveAccounts(rest)` removal and do not `switchProfile` to nothing); otherwise unchanged. Verify that `pick()` falls back to a visible car without error afterwards (Review Focus 3); add a test in `BtVehiclesTest` if it is not already covered by `pickNullWhenSelectedIsBluetooth`.
- [ ] **Step 3: Strings** for `l10n-bluetooth.tsv`: `No customer ID from the brand: sign in again to see your Bluetooth car.`; `Locked: sign in to {0} to see this car`.
- [ ] **Step 4: Run** `$GRADLE :app:assembleDebug` and `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.*'` (the tsv test must pass). Expected: PASS.
- [ ] **Step 5: Commit.**

### Task 16: `AddCarModel` (pure validation and state)

**Files:**
- Create: `MAIN/bluetooth/AddCarModel.kt`
- Test: `TEST/bluetooth/AddCarModelTest.kt`

**Interfaces:**
- Produces:
```kotlin
enum class Connection { Online, Bluetooth }   // in package no.lionflow.app.bluetooth; import it by full name in UI code to avoid clashes with other `Connection` types
data class AddCarState(val connection: Connection = Connection.Online, val vin: String = "", val energy: BtEnergy = BtEnergy.Petrol,
    val deviceAddress: String? = null, val features: Set<BtFeature> = BtFeature.values().toSet() - BtFeature.CarAlerts,
    val name: String = "")
object AddCarModel {
    fun vinValid(vin: String): Boolean            // 17 chars, A-Z0-9 without I, O, Q (case-insensitive)
    fun canSave(s: AddCarState, signedIn: Boolean, customerId: String?): Boolean   // Bluetooth + valid VIN + device chosen + signedIn + customerId != null (a car saved without a customer ID would be locked for good; the retry is Task 15b)
    fun toCar(s: AddCarState, customerId: String?, profileId: String, brand: String, country: String): BtCar   // VIN upper-cased, name defaults to brand
    fun featureOptions(energy: BtEnergy): List<BtFeature>     // all five for every energy
}
```

- [ ] **Step 1: Tests:** `vinWithIOrQRejected`, `vinWrongLengthRejected`, `lowercaseVinAccepted`, `cannotSaveWithoutDevice`, `cannotSaveWhenSignedOut`, `cannotSaveWithoutCustomerId`, `onlineConnectionNeverSavesABluetoothCar`, `toCarUpperCasesVin`, `defaultFeaturesExcludeCarAlerts` (the design shows Car alerts unchecked by default).
- [ ] **Step 2: Run** `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.bluetooth.AddCarModelTest'`. Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run.** Expected: PASS.
- [ ] **Step 5: Commit.**

### Task 17: `AddCarScreen` and its entry points

**Files:**
- Create: `MAIN/bluetooth/AddCarScreen.kt`
- Modify (HOOK): the car-list screen and the empty car screen under `MAIN/ui/screens/` (find the garage/car list composable with `grep -rn "garage(" MAIN/ui/screens`), `MAIN/ui/Root.kt` (route for `ui.addCar`, from Task 15a)
- Modify: `ASSETS/l10n-bluetooth.tsv` (the strings below are written in Task 12; add here only what is still missing)

**Interfaces:**
- Consumes: `AddCarModel` (Task 16), `AppViewModel.addBluetoothCar(car)` (Task 13), `UiState.addCar` and `closeAddCar()` (Task 15a).
- Produces: `@Composable fun AddCarScreen(vm: AppViewModel, onDone: () -> Unit)`.

- [ ] **Step 1: Strings** (all 11 languages), each once in `l10n-bluetooth.tsv`: `Add a car`, `Online (connected services)`, `Bluetooth only`, `Bluetooth gives you:`, `Odometer & fuel`, `Parked position`, `Service due`, `Car alerts`, `Car's Bluetooth`, `VIN`, `Petrol`, `Diesel`, `Hybrid`, `Choose the car's Bluetooth device`, `Allow Bluetooth to pick your car`, `That VIN doesn't look right`, `Sign in first, then add your car`. Already in `l10n.tsv`, so reuse and do not add: `Save`, `Cancel`, `Remove`, `Trips`, `Electric`, `Fuel`. (Check with a grep before adding; the Task 12 duplicate test fails otherwise.)
- [ ] **Step 2:** Build the screen to match the layout in the design doc ("Adding a car"). Online: a short list of what connected services offer and a button to today's flow. Bluetooth only: feature check boxes, device dropdown from `BluetoothAdapter.bondedDevices` (permission handling copied from `RouteService.hasBluetooth`, `MAIN/route/`, ~line 131), VIN field, energy dropdown. Save is enabled by `AddCarModel.canSave(state, api.isSignedIn, api.customerId)`; saving calls `vm.addBluetoothCar(AddCarModel.toCar(state, api.customerId, api.profile, brand, country))` (the account's brand and country from `settings.accounts()`), which selects the car; then `onDone()`.
- [ ] **Step 3:** HOOK entries: an "Add a car" row at the end of the car list, a button on the empty car screen, and in `Root.kt` the route that shows `AddCarScreen` while `ui.addCar` is true (its `onDone` calls `vm.closeAddCar()`).
- [ ] **Step 4: Run** `$GRADLE :app:assembleDebug` and `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.bluetooth.*'`. Expected: PASS.
- [ ] **Step 5: Manual check** (device): add a Bluetooth petrol car; no Charging tab; no Climate tab; the in-app log has no network entries and the app shows no toast while the car is selected (this is also the check for Task 14).
- [ ] **Step 6: Commit.**

### Task 18a: "Remove car and its data" (in the prototype)

**Files:**
- Create: `MAIN/bluetooth/BtRemoval.kt`
- Modify (HOOK): the car-list screen (a "Remove car and its data" action under car list -> car, with a confirm dialog), `MAIN/ui/AppViewModel.kt` (a `removeBluetoothCar(vin)` method that calls `BtRemoval.remove(store, vin, clearPerVin)`, re-merges `_ui.vehicles`, and falls back through `api.pick`)
- Test: `TEST/bluetooth/BtRemovalTest.kt`
- Modify: `ASSETS/l10n-bluetooth.tsv`

**Interfaces:**
- Produces:
```kotlin
object BtRemoval {
    /** Deletes the car and its snapshot, then calls [clearPerVin] once for the name, photo and trip tags. An unknown VIN does nothing. */
    fun remove(store: BtCarStore, vin: String, clearPerVin: (String) -> Unit)
}
```
`clearPerVin` is wired in the HOOK to the existing per-VIN `Settings` setters for name, photo and trip tags. Read `MAIN/data/Settings.kt` and `MAIN/model/TripTags.kt` first and use what exists; do not add new setters. If a needed setter does not exist, leave that item uncleared and tell the owner.

- [ ] **Step 1: Tests:** `removeCallsClearPerVinOnce`, `removeUnknownVinDoesNothing` (does not call `clearPerVin`). Store-level delete behaviour (`removeDeletesCarAndSnapshot`, `removeLeavesOtherCars`) is already covered in Task 4, do not repeat it.
- [ ] **Step 2: Run** `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.bluetooth.BtRemovalTest'`. Expected: FAIL.
- [ ] **Step 3: Implement** `BtRemoval`, then the HOOKs.
- [ ] **Step 4: Strings:** `Remove car and its data`, `Remove this car and all its data from the phone? This can't be undone.` (`Remove` and `Cancel` already exist in `l10n.tsv`; do not add).
- [ ] **Step 5: Run** `$GRADLE :app:assembleDebug` and the `bluetooth.*` tests. Expected: PASS.
- [ ] **Step 6: Commit.**

### Task 18b: Locked entry and sign-in message (DEFERRED past the prototype)

**Files:**
- Modify (HOOK): the car-list screen (locked rows), the sign-in screen under `MAIN/ui/screens/` (`grep -rn "Sign in" MAIN/ui/screens`)
- Modify: `ASSETS/l10n-bluetooth.tsv`

- [ ] **Step 1:** The car list shows `store.lockedFor(api.customerId, api.isSignedIn)` entries as "Locked: sign in to {0} to see this car" (brand name filled in; tapping opens that brand's sign-in). The sign-in screen, when `lockedFor(...)` is non-empty, shows "Your Bluetooth car is kept. Sign in to {0} to see it again."
- [ ] **Step 2: Strings:** `Your Bluetooth car is kept. Sign in to {0} to see it again.` (`Locked: sign in to {0} to see this car` is added in Task 15b; do not repeat it).
- [ ] **Step 3: Run** `$GRADLE :app:assembleDebug` and the `bluetooth.*` tests. Expected: PASS.
- [ ] **Step 4: Commit.**

### Task 19: Phase 1 acceptance

**Files:**
- Modify (HOOK, optional): `.github/workflows/check.yml` (add a second `--tests 'no.lionflow.app.bluetooth.*'` run so CI covers the new tests; add `.github/workflows/check.yml` to the audit list in Step 2)

- [ ] **Step 1: Run** `$GRADLE :app:assembleDebug :wear:assembleDebug` then `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.model.*' --tests 'no.lionflow.app.bluetooth.*'`. Expected: BUILD SUCCESSFUL.
- [ ] **Step 2: Hook audit:** `git diff main --stat -- . ':!Android/app/src/main/java/no/lionflow/app/bluetooth' ':!Android/app/src/test'` lists only the files named in Tasks 2-3, 8-9, 10-15b, 17-18b; every added upstream hunk has a `HOOK(bluetooth)` comment, except the Phase 0 upstream fixes in Tasks 2-3 (`StellantisApi.kt`, `AppViewModel.kt` `refresh()`, `CarHub.kt`), which are plain fixes by design and exempt from that rule; no hunk rewrites existing lines beyond what the task says.
- [ ] **Step 3: Device checklist** (record the result for the owner): add a Bluetooth car; kill and reopen the app (car stays); sign out (car shows locked, nothing asked, nothing deleted); sign in again (car back); remove the car; widget, watch and Android Auto make no server request while the Bluetooth car is selected (empty state is expected until Phase 2); an online car in the same account behaves as before; the log has no 40400 lines for the Bluetooth car.
- [ ] **Step 4: Commit** the workflow change if made.

---

## Phase 2: widget, Wear watch and Android Auto

Each task adds one hook, reading through `CarSources.forVin(api.selectedVin)`.

### Task 20: "Last sync" text and snapshot helper

**Files:**
- Create: `MAIN/bluetooth/LastSync.kt`
- Test: `TEST/bluetooth/LastSyncTest.kt`
- Modify: `ASSETS/l10n-bluetooth.tsv`

**Interfaces:**
- Produces:
```kotlin
object LastSync {
    fun text(lastSyncMillis: Long?, nowMillis: Long, ago: (Long, Long) -> String): String
    // null -> "Last sync: never"; else "Last sync: " + ago(lastSyncMillis, nowMillis)  (production passes no.lionflow.app.ui.minutesAgo)
    fun status(src: CarSource, parse: (org.json.JSONObject) -> no.lionflow.app.model.VehicleStatus): no.lionflow.app.model.VehicleStatus   // = src.status(parse) from Task 6; Tasks 21-24 call this, none re-implements the parse
}
```
Strings: `Last sync: {0}`, `Last sync: never`, `Not available for a Bluetooth car`.

- [ ] **Step 1: Tests:** `neverWhenNull`, `usesAgoFunction` (stub `ago` returns "5 min ago" -> "Last sync: 5 min ago"), `statusParsesSourceJson`.
- [ ] **Step 2: Run** `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.bluetooth.LastSyncTest'`. Expected: FAIL, then implement, then PASS.
- [ ] **Step 3: Commit.**

### Task 21: Widget hook

**Files:**
- Modify (HOOK): `MAIN/widget/CarWidget.kt` (`WidgetRefreshWorker.doWork()` before `app.api.cachedVehicle()` ~line 268; `WidgetData.save()` ~line 31 signature; `CarWidget.build()` "Updated …" line, ~line 250-255)

**Interfaces:**
- Consumes: `CarSources.forVin`, `LastSync.text`, `LastSync.status`.
- Produces: `WidgetData.save(ctx, st, btSyncMillis: Long? = null)`; the snapshot JSON gets `"btSync"` only when passed.

- [ ] **Step 1:** In `doWork()`, before `cachedVehicle()`: `CarSources.forVin(app.api.selectedVin)?.let { src -> WidgetData.save(ctx, LastSync.status(src, …), src.lastSync(src.car.vin) ?: 0L); return Result.success() }` (with `0L` meaning "never" so the key is still written; `build()` treats `btSync == 0` as never). No `readStatus`, no wake.
- [ ] **Step 2:** In `build()`: where `"Updated ${minutesAgo(carTime, now)}"` is chosen, if the snapshot has `btSync`, use `LastSync.text(...)` instead; skip the "car hasn't reported" warning branch for it.
- [ ] **Step 3: Run** `$GRADLE :app:assembleDebug`. Expected: BUILD SUCCESSFUL. Existing `WidgetData.save` callers compile unchanged (default parameter).
- [ ] **Step 4: Manual check:** widget with a Bluetooth car selected shows its values and "Last sync: …", no "Open LionFlow to finish setup", no error; with an online car selected it reads "Updated …" as before.
- [ ] **Step 5: Commit.**

### Task 22: Watch status hook

**Files:**
- Modify (HOOK): `MAIN/wear/WearService.kt` (`status()` ~line 61; `distances(v)` ~line 145)

- [ ] **Step 1:** In `status()`, before `app.api.currentVehicle()`: for `CarSources.forVin(app.api.selectedVin)`, build `st` from `LastSync.status(...)`, and set the reply's `"updated"` to `LastSync.text(...)` (not `"Updated"` text), `"locked"` to `JSONObject.NULL`. Reuse the rest of the reply code by branching only on where `v`/`st` come from.
- [ ] **Step 2:** For the trips line ("today"/"yesterday"), give `distances` a Bluetooth branch that sums `Trip.parse` of `src.tripsJson(vin)` for the same day windows, with no `allTrips` call.
- [ ] **Step 3: Run** `$GRADLE :app:assembleDebug :wear:assembleDebug`. Expected: BUILD SUCCESSFUL.
- [ ] **Step 4: Commit.**

### Task 23: Watch commands hook

**Files:**
- Modify (HOOK): `MAIN/wear/WearService.kt` (the command handler around lines 150-187, before the `Tracker` is built)

- [ ] **Step 1:** At the top of the handler: if `CarSources.forVin(app.api.selectedVin) != null`, `reply(node, "/lionflow/cmd/reply", JSONObject().put("text", tr("Not available for a Bluetooth car")).put("final", true))` and return. No `app.remote` call.
- [ ] **Step 2: Run** `$GRADLE :app:assembleDebug :wear:assembleDebug`. Expected: BUILD SUCCESSFUL.
- [ ] **Step 3: Commit.**

### Task 24: Android Auto hook

**Files:**
- Modify (HOOK): `MAIN/car/CarHub.kt` (`refresh()` ~137, `loadTrips()` ~246, `actionsAllowed()` ~165, `askCar()` ~378, `updatedLine()` ~393)

- [ ] **Step 1:** `refresh()` and `loadTrips()`: before `app.api.currentVehicle()`, for a Bluetooth car set `_status.value` (via `app.api.parseStatus`), `lastRefresh`, and `_trips.value` from `CarSources`, `refreshing=false`, then return. No `say(...)`.
- [ ] **Step 2:** `actionsAllowed()`: return `"Not available for a Bluetooth car"` for a Bluetooth car, first. `askCar()`: return at once for a Bluetooth car. `updatedLine()`: `LastSync.text(...)` for a Bluetooth car.
- [ ] **Step 3: Run** `$GRADLE :app:assembleDebug` and `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.car.*'` (Robolectric Android Auto screen tests must still pass). Expected: PASS.
- [ ] **Step 4: Commit.**

### Task 25: Phase 2 acceptance

- [ ] **Step 1: Run** `$GRADLE :app:assembleDebug :wear:assembleDebug` then `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.model.*' --tests 'no.lionflow.app.bluetooth.*' --tests 'no.lionflow.app.car.*'`. Expected: BUILD SUCCESSFUL.
- [ ] **Step 2: Hook audit** as in Task 19 Step 2, now including `widget/CarWidget.kt`, `wear/WearService.kt`, `car/CarHub.kt`; each has only the hunks named in Tasks 21-24.
- [ ] **Step 3: Device checklist:** with a Bluetooth car selected, the widget and the watch show the snapshot with "Last sync: …", Android Auto shows the status and trips, and every command reply says "Not available for a Bluetooth car"; no server request is made by any surface (check the in-app log); switching to an online car restores "Updated …" and commands.

---

## Phase 3: `BtSync` implementation (placeholder)

Pending the protocol research in `research/mypeugeot/`. Not planned here. The contract, already declared in Task 10 and not to change: an implementation of `BtSync.sync(car: BtCar, store: BtCarStore): Boolean` that writes only into `BtCarStore.saveSnapshot` (status JSON in the Stellantis server status format, trips JSON in the server trip format) and nothing else.

---

## Counts

Phase 0: 3 tasks (1-3). Phase 1: 16 tasks (4-19; 15 and 18 are each split in two: 15a/15b, 18a/18b). Phase 2: 6 tasks (20-25). Phase 3: placeholder. T-IMPORT is added separately. Total 25 numbered tasks.
