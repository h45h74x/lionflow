# Bluetooth-only cars: design

Date: 2026-12-08 · Status: draft for approval · Scope: Android only

## Why

Cars without connected services, such as the owner's 2020 Peugeot 208 II, can't be reached through the Stellantis servers. After sign-in, the servers answer `404 · 40400 "No vehicle found"`, and LionFlow can't be used at all. MyPeugeot still gets trips, odometer, fuel level and service data for these cars, because the car hands them to the phone over Bluetooth. LionFlow should be able to do the same, for each car the user chooses.

This work is kept in its own part of the code, so upstream LionFlow changes merge in without disturbing it, and so it can be offered upstream as one clean pull request.

The work comes in phases. **Phase 0** is a separate upstream fix. **Phase 1** is everything except the other surfaces: the package and its hooks. **Phase 2** adds the widget, the watch and Android Auto. **Phase 3** is the Bluetooth sync itself, after the research.

This design covers the **connection choice per car**, the **Bluetooth car's data on the phone**, and **keeping the account**. The car's Bluetooth protocol is still being researched (`research/mypeugeot/`). It plugs in through one interface defined here (`BtSync`).

## Goals

1. **Choosing the connection is part of adding a car.** When you add a car, you choose **Online** (connected services, as today) or **Bluetooth only**. You see what each connection offers, and for Bluetooth you switch on the features you want. One connection per car.
2. **The app follows the choice.** A Bluetooth car shows only what Bluetooth delivers and you switched on: no remote commands, no remote-control setup, and no electric features on a petrol or diesel car.
3. **No server errors in a Bluetooth car's session.** No status calls, no "Couldn't update", and no 40400 entries in the log for it.
4. **The sign-in is always kept alive**, also when the only car is a Bluetooth car.
5. **Car data belongs to the account** and is deleted only when the user removes it. If the session expires or the user signs out, the data stays on the phone but is **locked**: not shown, with a prompt to sign in. Signing in to the same account unlocks it again.
6. **Mergeable.** Almost all new code lives in `no.lionflow.app.bluetooth`. Upstream files only get small, named hooks.
7. **Phase 2: the widget, the Wear watch and Android Auto show a Bluetooth car.** They show its last-synced status and trips, labelled "Last sync: …", and offer no commands. The owner calls this "really nice to have", so it comes after the rest works.

## Non-goals (for this project)

- The Bluetooth protocol and sync itself. That's the next project, after the research.
- Use without a brand account. A brand account is required.
- Choosing features for online cars. They work exactly as today, and the add-car screen only lists what they offer. *(My call: toggles for online cars would need hooks all over upstream screens.)*
- iPhone.

## Anti-goals (it has failed if…)

- an online car behaves differently from today in any way;
- a Bluetooth car's session shows any server or remote-control error, or polls the servers;
- car data is lost without the user asking for it;
- a routine upstream merge regularly conflicts outside the hook lines.

## Approaches

- **1: own package inside `:app`, behind a few hooks (chosen).** `no.lionflow.app.bluetooth/` holds the add-car flow, the stores, the keep-alive and the future sync. Upstream files get about 8 one- or few-line hooks that ask the package. It can later grow into one shared car-source layer for all kinds of car.
- 2: a separate Gradle module. It would need the shared models moved out of `:app` into a core module first, which is a large upstream diff. Rejected.
- 3: branches spread through `AppViewModel`, the workers and the widget (the earlier "mode A"). It would conflict on every merge. Rejected.

## Design (decided)

### The package: `no.lionflow.app.bluetooth`

| Part | What it does |
|---|---|
| `CarSource` | Small interface: `status(vin)`, `trips(vin)`, `features(vin)`, `lastSync(vin)`. Upstream code asks `CarSources.forVin(vin)`, which returns the Bluetooth source for a Bluetooth car and `null` for any other car. `null` means "do what you do today". |
| `BtFeature` | What Bluetooth can deliver: Trips, Odometer & fuel, Parked position, Service due, Car alerts. A car stores the ones that are switched on. |
| `BtCarStore` | The Bluetooth cars (VIN, name, energy type, paired Bluetooth device address, switched-on features), plus per VIN the last-synced status, trips and sync time. Encrypted with an Android Keystore key, like `SecureStore`, but in **its own file**, so `api.signOut()` → `secure.clear()` never touches it. Every car is owned by the account that was active when it was added, and stores that account's **customer ID** (`api.customerId`, which stays the same across sign-ins), profile ID, brand and country. The brand and country let the locked prompt name the brand and open the right sign-in. |
| `BtSync` | The interface the future protocol code implements. It writes **only** into `BtCarStore`: the status in the Stellantis server's status JSON format (so `parseStatus` reads it unchanged) and trips in the server's trip JSON format (`api.parseTrips`). |
| `KeepAlive` | A periodic WorkManager job (about every 12 h). It renews the sign-in of **every account that owns a Bluetooth car**, not only the active one, through a profile-explicit renewal (hook in `StellantisApi`, below). It never switches the global `secure.profile`, so it can't race with the UI. That keeps CLAUDE.md's rule: save the new token first, one renewal at a time. |
| `AddCarScreen` | The add-car flow (below). |
| `l10n-bluetooth.tsv` | This package's translations, all 11 languages, in its own file so upstream edits to `l10n.tsv` never conflict. *(My call.)* |

### Hooks in upstream files

| File | Hook |
|---|---|
| `ui/AppViewModel.kt`: car list | Shown list = server cars + `BtCarStore` cars for the signed-in customer ID. The same VIN on both shows as one car, and its connection setting decides. |
| `ui/AppViewModel.kt`: selected car | Selecting or restoring a Bluetooth car works although it isn't in the server's cached list. |
| `ui/AppViewModel.kt`: `refresh()` / `loadTrips()` | If `CarSources.forVin(vin)` isn't `null`, read from it. No network call. |
| `ui/AppViewModel.kt`: after sign-in | Phase `Ready` without `SetupRemote` when the account only has Bluetooth cars. A 40400 car list opens the add-car flow instead of the "no car available" toast. |
| `ui/Caps.kt` | Each rule also asks the source: commands are off for Bluetooth cars, and features that are switched off are hidden. Before the first sync, the status is `api.blankStatus(v)` built from the chosen energy type, so a petrol car never shows a Charging tab. |
| Car list UI | An "Add a car" entry opens `AddCarScreen`. It's also on the empty car screen. |
| `ui/l10n/L10n.kt` | Also loads `l10n-bluetooth.tsv`. |
| `api/StellantisApi.kt`: cache and `pick()` | `cachedVehiclesOf()` leaves out the VINs `BtCarStore` marks as Bluetooth, and `pick()` returns `null` when the selected VIN is a Bluetooth car, instead of falling back to the first car. Then a server-listed car that was switched to Bluetooth, and a mixed account with the Bluetooth car selected, are invisible to every upstream worker, the widget, the watch and Android Auto: no polling, and no charge actions on the wrong car. |
| `api/StellantisApi.kt`: renewal | A way to renew a given profile's token without switching the active profile, used by `KeepAlive`. |
| `ui/AppViewModel.kt`: `garage()` | Bluetooth cars of all signed-in accounts appear in the car list and can be switched to, like server cars. |
| `ui/AppViewModel.kt`: `signOut()` | An account that owns Bluetooth cars keeps its entry in `settings.accounts()` (without tokens), so its cars can show as locked. |
| Sign-in screen | When locked Bluetooth cars exist, it says "Your Bluetooth car is kept. Sign in to <brand> to see it again." |
| `LionFlowApp.kt` | Schedules `KeepAlive`. |

**Phase 1:** upstream workers, the widget, the watch and Android Auto need no hook of their own. Because of the `StellantisApi` cache/`pick()` hook, they see no car while a Bluetooth car is selected, even in an account that also has an online car. The builder checks that each one stays silent, rather than showing an error.

### Hooks for Phase 2: the widget, the watch and Android Auto

One small hook per surface. When the selected car (`api.selectedVin`) is a Bluetooth car, the surface asks `CarSources.forVin(vin)` and reads the snapshot from it: status, last sync and, where the surface shows them, trips. No server call. Where the surface says "Updated …", it says "Last sync: …" instead (the sync time of the snapshot, not the time of the refresh). It offers no commands. Before the first sync it shows what the Phase 1 snapshot shows: the blank status, and "Last sync: never".

| File | Hook |
|---|---|
| `widget/CarWidget.kt`: `WidgetRefreshWorker.doWork()` | Before `app.api.cachedVehicle()` (which is `null` for a Bluetooth car, so today it would show "Open LionFlow to finish setup"): if the selected car is a Bluetooth car, build the status from `CarSources.forVin(vin)` and pass it to `WidgetData.save`. No `readStatus`, no wake. |
| `widget/CarWidget.kt`: `WidgetData.save()` and `CarWidget.build()` | `save` gets the last-sync time as an optional parameter, stored in the snapshot as `"btSync"`. `build()` shows "Last sync: …" where it shows "Updated …" when `btSync` is present. The refresh button and "next car" stay. The widget has no commands. |
| `wear/WearService.kt`: `status()` | Before `app.api.currentVehicle()`: for a Bluetooth car, read the status and last sync from `CarSources`, and send `"updated"` as "Last sync: …". The `distances(v)` call reads trips from `CarSources` instead of the server. Nothing else changes in the reply. |
| `wear/WearService.kt`: the command handler (the `lock`, `unlock`, `lights`, `preheat` branch) | For a Bluetooth car, reply "Not available for a Bluetooth car" and run nothing. |
| `car/CarHub.kt`: `refresh()` and `loadTrips()` | Before `app.api.currentVehicle()`: for a Bluetooth car, set `_status` and `_trips` from `CarSources`, and make no server call. |
| `car/CarHub.kt`: `updatedLine()` and `askCar()` | `updatedLine()` returns "Last sync: …" for a Bluetooth car (today "Car reported …"). `askCar()` returns at once for a Bluetooth car (it only wakes a car through the servers). |
| `car/CarHub.kt`: `actionsAllowed()` | Returns a "Not available for a Bluetooth car" text for a Bluetooth car, so Android Auto's command buttons refuse. |

The Phase 2 hooks sit next to the Phase 1 ones, so the surfaces stay silent in Phase 1 and gain the car in Phase 2 without anything else changing.

### Adding a car

```
Add a car
 ○ Online (connected services)      ● Bluetooth only
   Bluetooth gives you:
   [x] Trips            [x] Odometer & fuel
   [x] Parked position  [x] Service due   [ ] Car alerts
   Car's Bluetooth: [ Peugeot 208 (paired) ▾ ]
   VIN: [ VR3U……………… ]   Fuel: [ Petrol ▾ ]
```

- **Online** lists what connected services offer and leads to today's sign-in or car list.
- **Bluetooth only** needs:
  - a signed-in account;
  - the VIN, filled in automatically if the research shows MyPeugeot's backend provides it, otherwise typed in;
  - the energy type;
  - a paired device, from `BluetoothAdapter.bondedDevices`, with permissions as in `RouteService.hasBluetooth`.
- A car the servers list but can't read (40400 for status, `Http.kt`) stays online unless the user switches it to Bluetooth in the car list.

### Account, locking and removal

- **Signed in:** the Bluetooth cars of that customer ID are shown.
- **Session expired or signed out:** they stay stored but aren't shown. The car list shows "Locked: sign in to <brand> to see this car". After signing in, if the customer ID matches, they're back.
- **Removing:** only the user removes data, under the car list → car → "Remove car and its data". That deletes the car from `BtCarStore` and also clears its per-VIN name, photo and trip tags through the existing setters in `Settings`. Signing out asks nothing and deletes nothing.
- **Locked means not shown.** While locked, the car appears nowhere except as the locked entry, so its other per-VIN data (name, photo, tags) can't be reached either. That data isn't encrypted separately. *(My call.)*
- **Locked depends on being signed in, not on whether a customer ID is stored** (`forgetSignIn` keeps the customer ID). If `loadUserInfo()` fails at sign-in, LionFlow retries it once. If there's still no customer ID, the cars stay locked and the car list says why.
- `KeepAlive` keeps the sign-in from going stale. If the carmaker ends the session anyway, the existing "session expired" flow runs, and the data simply locks.

### Separate upstream fix

When the account has no online car, `refresh()` and its callers keep re-fetching the car list (`api.currentVehicle()`), which fills the log with 40400s. This gets fixed in the shared path, so that no online car means no server call and no toast. It's a small upstream pull request of its own, independent of the package.

## Phase 3 (not designed here)

`BtSync` implementation. It waits for the protocol research in `research/mypeugeot/`. This design only fixes its contract: it writes into `BtCarStore` and nothing else.

## Left to the builder

- Exact names, keys and file formats inside the package, as long as the `CarSource` / `BtSync` / `BtCarStore` boundaries hold.
- How `Vehicle` carries the Bluetooth car, for example a normal `Vehicle` built from `BtCarStore` with `id = "bt:<vin>"`.
- The screen layout and wording, and where exactly "Add a car" sits in the car list.
- `KeepAlive`'s exact interval and constraints.
- Tests: JVM unit tests for `BtCarStore` (survives sign-out, locks by customer ID, merges with the server list) and for the `Caps` rules with switched-off features.

## Open (answered by the research, not blocking)

- Whether MyPeugeot's backend returns the VIN and car list for cars without connected services.
- Whether the car needs a one-time activation involving Stellantis servers.
- Which of the `BtFeature`s the 208 II actually delivers. The list may shrink.
