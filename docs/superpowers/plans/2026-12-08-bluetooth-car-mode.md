# Bluetooth Car Mode Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let a car without connected services be added as a "Bluetooth only" car that shows locally stored data, never calls the servers, and survives sign-out as locked data.

**Architecture:** All new code lives in `no.lionflow.app.bluetooth` (plus one new asset `l10n-bluetooth.tsv`). Upstream files get minimal, marked HOOK edits that ask `CarSources.forVin(vin)`; it returns a source for a Bluetooth car and `null` for any other car (`null` = do what the code does today). The Bluetooth protocol (`BtSync` implementation) is out of scope here (Phase 3).

**Tech Stack:** Kotlin, Jetpack Compose, WorkManager, JUnit4 + org.json + Robolectric (already in `Android/app/build.gradle.kts`), Android Gradle project in `Android/`.

**Spec:** `docs/superpowers/specs/2026-12-08-bluetooth-car-mode-design.md` (read it and `CLAUDE.md` first).

## Paths and conventions

- `MAIN/` = `Android/app/src/main/java/no/lionflow/app/`. `TEST/` = `Android/app/src/test/java/no/lionflow/app/`. `ASSETS/` = `Android/app/src/main/assets/`.
- **New package:** `MAIN/bluetooth/`. Tests for it: `TEST/bluetooth/`.
- **HOOK** = an edit to any file outside `MAIN/bluetooth/` and `ASSETS/l10n-bluetooth.tsv`. Every HOOK carries a one-line comment `// HOOK(bluetooth): <why>`, and stays as short as it can (ideally one to three lines that call into the package). No refactors of upstream code.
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
- Phase 1: the widget, watch and Android Auto see no car while a Bluetooth car is selected (via the `StellantisApi` cache/`pick()` hook) and must not show errors. Phase 2 adds one hook per surface; they show "Last sync: …" in place of "Updated …" and offer no commands.

## Review Focus

Failure modes the spec implies; the test that pins each is in the task named.

1. An account with no online car and no Bluetooth car, opened twice: the second `refresh()` makes no request and shows no toast (Task 2, 3). After a new sign-in, the car list is fetched again (Task 2).
2. The same VIN in the server list and in `BtCarStore`: one car, connection setting wins (Task 7).
3. Sign out while a Bluetooth car is selected: the car is locked, not shown, and `selectedVin` falls back to a visible car without error (Task 7, 15).
4. `loadUserInfo()` fails at sign-in, so there is no customer ID: Bluetooth cars stay locked with the reason shown, nothing is deleted (Task 4, 15).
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
- Modify (HOOK, upstream fix): `MAIN/api/StellantisApi.kt` (`vehicles()` at ~line 333, `currentVehicle()` at ~394, constants at ~line 580)
- Test: `TEST/api/NoCarsTest.kt` (create)

**Interfaces:**
- Produces: `StellantisApi.currentVehicle(): Vehicle?` returns `null` without any request when the last car-list answer for this profile was "no vehicle" (`ApiException.noData`). Produces `K_NOCARS = "no_cars"` stored per profile (via `secure`), cleared on any successful `vehicles()` answer and on a new sign-in.

- [ ] **Step 1: Write failing tests in `NoCarsTest`.** Use the same way existing tests build a `StellantisApi` (grep `TEST/` for `StellantisApi(`; if none, use Robolectric with `RuntimeEnvironment.getApplication()` and a fake `Http`/OkHttp `MockWebServer`-free approach: test the flag through `secure` only). Tests: `noDataAnswerSetsFlag`, `currentVehicleSkipsFetchWhenFlagSet` (asserts no request is made), `successfulListClearsFlag`, `flagIsPerProfile`.
- [ ] **Step 2: Run** `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.api.NoCarsTest'`. Expected: FAIL (flag missing).
- [ ] **Step 3: Implement.** In `vehicles()`: on `ApiException` with `noData`, `secure.put(K_NOCARS, "1")` then rethrow; after a successful list, `secure.put(K_NOCARS, null)`. In `currentVehicle()`: `cachedVehicle() ?: if (secure.get(K_NOCARS) != null) null else pick(vehicles())`. Clear `K_NOCARS` where sign-in stores tokens (the function that `tokenRequest` ends in, so a new sign-in refetches). The "Reload cars" action in the app (`AppViewModel.reloadVehicles`) calls `vehicles()` directly, so it still refetches. Comment each line with `// HOOK`-free plain wording (this is a plain upstream fix, no "bluetooth").
- [ ] **Step 4: Run the same command.** Expected: PASS. Also `$GRADLE :app:assembleDebug`.
- [ ] **Step 5: Commit** on branch `fix/no-online-car-refetch`: subject "No more 'no vehicle found' errors for accounts without an online car", body in plain user language.

### Task 3: `refresh()` and the other callers stay quiet when there is no car

**Files:**
- Modify (upstream fix): `MAIN/ui/AppViewModel.kt` (`refresh()`, ~lines 709-725: the `?: throw IllegalStateException("No car on this account")`), `MAIN/car/CarHub.kt` (`refresh()` ~147, `loadTrips()` ~253), `MAIN/api/RemoteControl.kt` (~487, already `?: return true`, only verify)
- Test: none new (Task 2 covers the logic; this task is call-site only)

**Interfaces:**
- Consumes: Task 2's `currentVehicle()` returning `null` with no request.
- Produces: no toast, no `remote.addLog("refresh failed …")`, `refreshing=false` after `refresh()` finds no car.

- [ ] **Step 1:** In `AppViewModel.refresh()`, replace the throw with a quiet exit: `val cached = _ui.value.vehicle ?: api.currentVehicle() ?: run { _ui.update { it.copy(refreshing = false) }; return@launch }`. Same for `loadTrips()` callers that fetch the car list (grep `api.currentVehicle()` in `MAIN/ui/` and `MAIN/car/`; each must return quietly on `null`). `CarHub.refresh()` already only sets `diag`; make sure it shows no `say(...)` toast.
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
    fun lockedFor(signedIn: Boolean, customerId: String?): List<BtCar>   // all() minus visibleFor(...)
    fun setFeatures(vin: String, features: Set<BtFeature>)
    fun saveSnapshot(vin: String, statusJson: String?, tripsJson: String?, atMillis: Long)
    fun snapshot(vin: String): BtSnapshot?
}
```
Store data as one JSON string per key (`"car:<vin>"`, `"snap:<vin>"`) via `org.json`. Add `class MemoryBtStorage : BtStorage` in `TEST/bluetooth/` (test-only).

- [ ] **Step 1: Write failing tests** in `BtCarStoreTest`: `addThenAllReturnsIt`, `sameVinReplaces`, `removeDeletesCarAndSnapshot`, `removeLeavesOtherCars`, `visibleOnlyForMatchingCustomerId`, `lockedWhenSignedOut` (signedIn=false -> `visibleFor` is empty, `lockedFor` has the car), `lockedWhenCustomerIdNull` (Review Focus 4: signedIn=true, customerId=null -> locked, `all()` still has it), `survivesSignOut` (a second `BtCarStore` over the same storage still reads the car), `snapshotRoundTrip`, `featuresPersist`.
- [ ] **Step 2: Run** `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.bluetooth.BtCarStoreTest'`. Expected: FAIL (compile error, classes missing).
- [ ] **Step 3: Implement** the signatures above in the two files.
- [ ] **Step 4: Run again.** Expected: PASS.
- [ ] **Step 5: Commit** "Bluetooth cars: stored car data (not used yet)".

### Task 5: Encrypted storage in its own file

**Files:**
- Create: `MAIN/bluetooth/SecureBtStorage.kt`
- Modify: none

**Interfaces:**
- Consumes: `BtStorage` (Task 4); `no.lionflow.app.data.SecureStore(context, file: String)` (its `file` parameter gives a separate encrypted prefs file; read `MAIN/data/SecureStore.kt` for `get`/`put`/key listing).
- Produces: `class SecureBtStorage(ctx: Context) : BtStorage` wrapping `SecureStore(ctx, "lf_bluetooth")`. `keys()` lists stored keys (add a small `keys()` to the wrapper using the prefs file name if `SecureStore` has none; if `SecureStore` needs a new method that is a HOOK, prefer instead tracking an index key `"_keys"` inside the wrapper and touch nothing upstream).

- [ ] **Step 1:** Implement the wrapper. Ensure no call path from `StellantisApi.signOut()` reaches it (the file name differs, so `secure.clear()` cannot).
- [ ] **Step 2: Run** `$GRADLE :app:assembleDebug`. Expected: BUILD SUCCESSFUL. (Keystore cannot run in JVM tests; Task 19 checks it on a device.)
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
object CarSources {
    fun init(store: BtCarStore, selectedVin: () -> String?, customerId: () -> String?, signedIn: () -> Boolean,
             blank: (BtCar) -> org.json.JSONObject)
    fun forVin(vin: String?): CarSource?   // null unless vin is a Bluetooth car that is visible (store.visibleFor)
    fun selected(): CarSource?             // forVin(selectedVin())
    fun store(): BtCarStore
}
```
`blank` is injected so tests do not need `StellantisApi`; production passes `{ car -> api.blankStatus(vehicleFor(car)) }` (Task 10).

- [ ] **Step 1: Tests:** `forVinNullForOnlineCar`, `forVinNullForNullVin`, `forVinNullWhenLocked`, `statusJsonIsBlankBeforeFirstSync` (blank lambda called with the car), `statusJsonIsSnapshotAfterSync`, `tripsEmptyWhenTripsFeatureOff`, `lastSyncNullBeforeSync`.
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
- Modify (HOOK): `MAIN/ui/Caps.kt` (`tab()` and `battery()`/`climate()`/`lockState()`)
- Test: `TEST/bluetooth/BtCapsTest.kt`

**Interfaces:**
- Consumes: `CarSources.selected()` (Task 6), `Tab` enum (`Home, Charging, Map, Climate, Service, Trips, Settings, Reports`, in `MAIN/ui/AppViewModel.kt`).
- Produces:
```kotlin
object BtCaps {
    fun tabAllowed(tab: Tab, car: BtCar): Boolean
    // Home, Settings: true. Charging: energy is Electric or Hybrid. Map: ParkedPosition on.
    // Climate: false (remote command). Service: ServiceDue on. Trips: Trips on. Reports: Trips on.
    fun commandsAllowed(car: BtCar): Boolean = false
    fun lockControls(car: BtCar): Boolean = false   // no lock/unlock buttons
}
```

- [ ] **Step 1: Tests:** `petrolCarHasNoChargingTab`, `electricCarHasChargingTab`, `climateAlwaysOff`, `mapFollowsParkedPositionFeature`, `serviceFollowsServiceDue`, `tripsFollowsTripsFeature`, `homeAndSettingsAlwaysOn`, `commandsNeverAllowed`.
- [ ] **Step 2: Run** `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.bluetooth.BtCapsTest'`. Expected: FAIL.
- [ ] **Step 3: Implement `BtCaps`.** HOOK in `Caps.tab`: first line `CarSources.selected()?.let { return BtCaps.tabAllowed(tab, it.car) }`, so an online car falls through unchanged. Also gate `lockState` and `climate` the same way (`CarSources.selected() != null -> false`).
- [ ] **Step 4: Run, then** `$GRADLE :app:assembleDebug`. Expected: PASS, BUILD SUCCESSFUL.
- [ ] **Step 5: Commit.**

### Task 9: `StellantisApi` hooks: cache/`pick()` and renewal

**Files:**
- Modify (HOOK): `MAIN/api/StellantisApi.kt` (`cachedVehiclesOf` ~378, `pick` ~392, add a renewal wrapper next to `refreshOauth` ~250)
- Test: covered by `BtVehiclesTest` (Task 7); compile check here

**Interfaces:**
- Consumes: `BtVehicles.excludeBluetooth`, `BtVehicles.pick`, `CarSources.store()`.
- Produces: `suspend fun renewProfile(profile: String)` on `StellantisApi`.

- [ ] **Step 1:** `cachedVehiclesOf(profile)`: wrap result with `BtVehicles.excludeBluetooth(list) { CarSources.store().isBluetooth(it) }`. `pick(list)`: `= BtVehicles.pick(list, selectedVin) { CarSources.store().isBluetooth(it) }`. Guard both so they behave as today if `CarSources.init` has not run (the store accessor must not throw before init; make `CarSources.store()` return an empty in-memory store then, in Task 6's file if needed).
- [ ] **Step 2:** Add `suspend fun renewProfile(profile: String) = refreshOauth(profile)` (HOOK comment). `refreshOauth` already takes the profile, persists the new token first and holds `tokenLock`; read lines ~245-300 and confirm `tokenRequest(url, prof)` takes `tokenLock`. If it does not, stop and report to the owner (do not change the locking yourself).
- [ ] **Step 3: Run** `$GRADLE :app:assembleDebug :wear:assembleDebug` and `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.*'`. Expected: PASS (existing tests unchanged).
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

### Task 11: `KeepAlive`

**Files:**
- Create: `MAIN/bluetooth/KeepAlive.kt`
- Modify (HOOK): `MAIN/LionFlowApp.kt` (next to the `status-check` scheduling, line ~57)
- Test: `TEST/bluetooth/KeepAliveTest.kt`

**Interfaces:**
- Consumes: `BtCarStore.all()`, `StellantisApi.renewProfile(profile)` (Task 9), `StellantisApi.isSignedInTo(profile)`.
- Produces:
```kotlin
object KeepAlive {
    fun profilesToRenew(cars: List<BtCar>, isSignedIn: (String) -> Boolean): List<String>   // distinct profileId of cars, only signed-in ones
    suspend fun renewAll(profiles: List<String>, renew: suspend (String) -> Unit): Int       // renews each; one failure (any Exception except CancellationException) does not stop the others; returns count renewed; never deletes data
    fun schedule(ctx: Context)   // unique periodic work "bt-keepalive", 12 h, KEEP, constraint NetworkType.CONNECTED
}
class KeepAliveWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params)  // doWork: renewAll(profilesToRenew(...)) with api::renewProfile; always Result.success()
```

- [ ] **Step 1: Tests:** `distinctProfilesOnly`, `skipsProfilesNotSignedIn`, `emptyWhenNoBluetoothCars`, `deadTokenDoesNotStopOthers` (Review Focus 5: first `renew` throws `AuthExpiredException`, second still called, result 1), `neverSwitchesStoreOrDeletes` (the store's `all()` is unchanged after `renewAll`).
- [ ] **Step 2: Run** `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.bluetooth.KeepAliveTest'`. Expected: FAIL.
- [ ] **Step 3: Implement.** HOOK: `no.lionflow.app.bluetooth.KeepAlive.schedule(this)` in `LionFlowApp.onCreate`.
- [ ] **Step 4: Run, then** `$GRADLE :app:assembleDebug`. Expected: PASS.
- [ ] **Step 5: Commit.**

### Task 12: `l10n-bluetooth.tsv` and the `L10n` hook

**Files:**
- Create: `ASSETS/l10n-bluetooth.tsv`
- Modify (HOOK): `MAIN/ui/l10n/L10n.kt` (`load()`, ~line 63)
- Test: `TEST/bluetooth/L10nBluetoothTest.kt`

**Interfaces:**
- Produces: the file has the header line `en<TAB>fr<TAB>de<TAB>es<TAB>nb<TAB>nl<TAB>fi<TAB>da<TAB>pt<TAB>pl<TAB>it` and is loaded into the same lookup as `l10n.tsv`. Later tasks append their strings to it (each task lists its strings).

- [ ] **Step 1: Test** `L10nBluetoothTest` (reads `Android/app/src/main/assets/l10n-bluetooth.tsv` via the working dir that Gradle gives unit tests, `app/`): `headerHasElevenLanguages`, `everyRowHasElevenNonBlankColumns`, `noDuplicateEnglishKeysAgainstL10nTsv` (a duplicate would shadow upstream), `templatePlaceholdersMatchAcrossLanguages` (each row has the same `{n}` set in every column). Start the file with the header only plus one row (`Add a car` in all 11 languages) so the test has data.
- [ ] **Step 2: Run** `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.bluetooth.L10nBluetoothTest'`. Expected: FAIL before the file exists.
- [ ] **Step 3: Implement the HOOK:** make `load()` read `listOf("l10n.tsv", "l10n-bluetooth.tsv")` (a missing second file must not break loading), concatenating the `drop(1)` lines; nothing else changes.
- [ ] **Step 4: Run, then** `$GRADLE :app:assembleDebug`. Expected: PASS.
- [ ] **Step 5: Commit.**

### Task 13: `AppViewModel`: car list, selection, `garage()`

**Files:**
- Modify (HOOK): `MAIN/ui/AppViewModel.kt` (`reloadVehicles()` ~359, the place that stores `_ui.value.vehicles` and restores the selected car, `garage()` ~259)

**Interfaces:**
- Consumes: `BtVehicles.merge`, `BtCarStore.visibleFor`, `CarSources.store()`.

- [ ] **Step 1:** Where the shown list is set (`vehicles = …` after `api.vehicles()` and from the cache), apply `BtVehicles.merge(serverList, store.visibleFor(api.customerId, api.isSignedIn))`. Selecting or restoring a car whose VIN is only in `BtCarStore` must work: where the code looks the VIN up in the cached list, look in the merged list.
- [ ] **Step 2:** `garage()`: for each account in `settings.accounts()`, the account's cars become `BtVehicles.merge(cachedVehiclesOf(a.id), store.visibleFor(<that account's customer id>, api.isSignedInTo(a.id)))`. The customer ID per profile: read it with `secure.get(K_CUSTOMER, a.id)` through a one-line accessor on `StellantisApi` (HOOK) if none exists.
- [ ] **Step 3: Run** `$GRADLE :app:assembleDebug :wear:assembleDebug` and `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.*'`. Expected: PASS.
- [ ] **Step 4: Commit.**

### Task 14: `AppViewModel`: `refresh()` and `loadTrips()` read the source

**Files:**
- Modify (HOOK): `MAIN/ui/AppViewModel.kt` (`refresh()` ~709, `loadTrips()` ~1251)

**Interfaces:**
- Consumes: `CarSources.forVin(_ui.value.vehicle?.vin)`, `api.parseStatus(vehicle, json)`, `api.parseTrips(vehicle, list)`.

- [ ] **Step 1:** In `refresh()`, right after the demo branch: `CarSources.forVin(_ui.value.vehicle?.vin)?.let { src -> applyBluetoothStatus(src); return }` where `applyBluetoothStatus` (private, in the package as an extension or a 6-line helper) sets `status = withTripFuel(api.parseStatus(vehicle, src.statusJson(vin)), trips)`, `lastRefresh = src.lastSync(vin) ?: 0L`, `statusMissing = false`, `refreshing = false`, and `tab` through `Caps.tab`. No network, no `WidgetData.save` (the widget is Phase 2).
- [ ] **Step 2:** In `loadTrips()`, after the demo branch: for a Bluetooth car set `trips = api.parseTrips(vehicle, src.tripsJson(vin))` run through the same `TripEnergy.fill` line as the online path, `tripsLoading = false`, and return.
- [ ] **Step 3: Run** `$GRADLE :app:assembleDebug`. Expected: BUILD SUCCESSFUL.
- [ ] **Step 4: Manual check:** with a Bluetooth car added (after Task 17), selecting it shows no network log entry and no toast.
- [ ] **Step 5: Commit.**

### Task 15: `AppViewModel`: after sign-in and `signOut()`

**Files:**
- Modify (HOOK): `MAIN/ui/AppViewModel.kt` (post sign-in ~lines 408-445, `signOut()` ~533), `MAIN/data/Settings.kt` only if `accounts()` removal needs it (read `signOut()` first)

**Interfaces:**
- Consumes: `CarSources.store()`, `api.loadUserInfo()`.
- Produces: after sign-in phase is `Ready` (not `SetupRemote`) when `visibleFor(...)` is non-empty and the server list is empty; a 40400 list with no Bluetooth cars opens the add-car flow (`ui` state `addCar = true`, consumed in Task 17) instead of the "no car available" toast.

- [ ] **Step 1:** After sign-in: if `api.customerId == null`, call `api.loadUserInfo()` once more (retry once); if still null, set a `ui` field `btLockedReason = "No customer ID from the brand: sign in again to see your Bluetooth car."` (add string to the tsv in Step 3; Review Focus 4). 
- [ ] **Step 2:** `signOut()`: if `store.all().any { it.profileId == profile }`, keep that account's entry in `settings.accounts()` (without tokens) instead of removing it; otherwise unchanged.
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
enum class Connection { Online, Bluetooth }
data class AddCarState(val connection: Connection = Connection.Online, val vin: String = "", val energy: BtEnergy = BtEnergy.Petrol,
    val deviceAddress: String? = null, val features: Set<BtFeature> = BtFeature.values().toSet() - BtFeature.CarAlerts,
    val name: String = "")
object AddCarModel {
    fun vinValid(vin: String): Boolean            // 17 chars, A-Z0-9 without I, O, Q (case-insensitive)
    fun canSave(s: AddCarState, signedIn: Boolean): Boolean   // Bluetooth + valid VIN + device chosen + signedIn
    fun toCar(s: AddCarState, customerId: String?, profileId: String, brand: String, country: String): BtCar   // VIN upper-cased, name defaults to brand
    fun featureOptions(energy: BtEnergy): List<BtFeature>     // all five for every energy
}
```

- [ ] **Step 1: Tests:** `vinWithIOrQRejected`, `vinWrongLengthRejected`, `lowercaseVinAccepted`, `cannotSaveWithoutDevice`, `cannotSaveWhenSignedOut`, `onlineConnectionNeverSavesABluetoothCar`, `toCarUpperCasesVin`, `defaultFeaturesExcludeCarAlerts` (the design shows Car alerts unchecked by default).
- [ ] **Step 2: Run** `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.bluetooth.AddCarModelTest'`. Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run.** Expected: PASS.
- [ ] **Step 5: Commit.**

### Task 17: `AddCarScreen` and its entry points

**Files:**
- Create: `MAIN/bluetooth/AddCarScreen.kt`
- Modify (HOOK): the car-list screen and the empty car screen under `MAIN/ui/screens/` (find the garage/car list composable with `grep -rn "garage(" MAIN/ui/screens`), `MAIN/ui/Root.kt` (route for `ui.addCar` from Task 15)
- Modify: `ASSETS/l10n-bluetooth.tsv`

**Interfaces:**
- Consumes: `AddCarModel`, `BtCarStore.add`, `AppViewModel` ui state `addCar`.
- Produces: `@Composable fun AddCarScreen(vm: AppViewModel, onDone: () -> Unit)`.

- [ ] **Step 1: Strings** to add (all 11 languages): `Add a car`, `Online (connected services)`, `Bluetooth only`, `Bluetooth gives you:`, `Trips`, `Odometer & fuel`, `Parked position`, `Service due`, `Car alerts`, `Car's Bluetooth`, `VIN`, `Fuel`, `Petrol`, `Diesel`, `Electric`, `Hybrid`, `Choose the car's Bluetooth device`, `Allow Bluetooth to pick your car`, `That VIN doesn't look right`, `Sign in first, then add your car`, `Save`. Skip any string that already exists in `l10n.tsv` (the duplicate-key test from Task 12 fails otherwise; reuse the existing one).
- [ ] **Step 2:** Build the screen to match the layout in the design doc ("Adding a car"). Online: a short list of what connected services offer and a button to today's flow. Bluetooth only: feature check boxes, device dropdown from `BluetoothAdapter.bondedDevices` (permission handling copied from `RouteService.hasBluetooth`), VIN field, energy dropdown. Save is enabled by `AddCarModel.canSave`; saving calls `BtCarStore.add(AddCarModel.toCar(...))` with `api.customerId`, `api.profile`, the account's brand and country (from `settings.accounts()`), then selects the car.
- [ ] **Step 3:** HOOK entries: an "Add a car" row at the end of the car list, and a button on the empty car screen, each opening the screen.
- [ ] **Step 4: Run** `$GRADLE :app:assembleDebug` and `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.bluetooth.*'`. Expected: PASS.
- [ ] **Step 5: Manual check** (device): add a Bluetooth petrol car; no Charging tab; no Climate tab; no network entries in the log.
- [ ] **Step 6: Commit.**

### Task 18: Locked entry, sign-in message, "Remove car and its data"

**Files:**
- Create: `MAIN/bluetooth/BtRemoval.kt`
- Modify (HOOK): the car-list screen (locked rows), the sign-in screen under `MAIN/ui/screens/` (`grep -rn "Sign in" MAIN/ui/screens`), `MAIN/ui/AppViewModel.kt` (a `removeBluetoothCar(vin)` method)
- Test: `TEST/bluetooth/BtRemovalTest.kt`
- Modify: `ASSETS/l10n-bluetooth.tsv`

**Interfaces:**
- Produces:
```kotlin
object BtRemoval {
    /** Deletes the car and its snapshot, then calls [clearPerVin] for the name, photo and trip tags. */
    fun remove(store: BtCarStore, vin: String, clearPerVin: (String) -> Unit)
}
```
`clearPerVin` is wired in the HOOK to the existing `Settings` setters for per-VIN name, photo and trip tags (read `MAIN/data/Settings.kt` and `MAIN/model/TripTags.kt` for their names; do not add new setters).

- [ ] **Step 1: Tests:** `removeDeletesCarAndSnapshot`, `removeCallsClearPerVinOnce`, `removeUnknownVinDoesNothing` (does not call `clearPerVin`), `otherCarsKeptWhenOneRemoved`.
- [ ] **Step 2: Run** `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.bluetooth.BtRemovalTest'`. Expected: FAIL.
- [ ] **Step 3: Implement** `BtRemoval`; then the HOOKs: car list shows `store.lockedFor(...)` entries as "Locked: sign in to {0} to see this car" (brand name filled in, tapping opens that brand's sign-in), and a "Remove car and its data" action under car list -> car with a confirm dialog. Sign-in screen, when `lockedFor(...)` is non-empty: "Your Bluetooth car is kept. Sign in to {0} to see it again."
- [ ] **Step 4: Strings:** `Locked: sign in to {0} to see this car` (already added in Task 15, do not repeat), `Your Bluetooth car is kept. Sign in to {0} to see it again.`, `Remove car and its data`, `Remove this car and all its data from the phone? This can't be undone.`, `Remove`, `Cancel` (skip if it exists in `l10n.tsv`).
- [ ] **Step 5: Run** `$GRADLE :app:assembleDebug` and the `bluetooth.*` tests. Expected: PASS.
- [ ] **Step 6: Commit.**

### Task 19: Phase 1 acceptance

**Files:**
- Modify (HOOK, optional): `.github/workflows/check.yml` (add a second `--tests 'no.lionflow.app.bluetooth.*'` run so CI covers the new tests)

- [ ] **Step 1: Run** `$GRADLE :app:assembleDebug :wear:assembleDebug` then `$GRADLE :app:testDebugUnitTest --tests 'no.lionflow.app.model.*' --tests 'no.lionflow.app.bluetooth.*'`. Expected: BUILD SUCCESSFUL.
- [ ] **Step 2: Hook audit:** `git diff main --stat -- . ':!Android/app/src/main/java/no/lionflow/app/bluetooth' ':!Android/app/src/test'` lists only the files named in Tasks 2-3, 8-9, 10-15, 17-18; every added upstream hunk has a `HOOK(bluetooth)` comment; no hunk rewrites existing lines beyond what the task says.
- [ ] **Step 3: Device checklist** (record the result for the owner): add a Bluetooth car; kill and reopen the app (car stays); sign out (car shows locked, nothing asked, nothing deleted); sign in again (car back); remove the car; widget, watch and Android Auto show nothing and no error while the Bluetooth car is selected; an online car in the same account behaves as before; the log has no 40400 lines for the Bluetooth car.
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
    fun status(src: CarSource, parse: (org.json.JSONObject) -> no.lionflow.app.model.VehicleStatus): no.lionflow.app.model.VehicleStatus   // parse(src.statusJson(vin))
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

Phase 0: 3 tasks (1-3). Phase 1: 16 tasks (4-19). Phase 2: 6 tasks (20-25). Phase 3: placeholder. Total 25 tasks.
