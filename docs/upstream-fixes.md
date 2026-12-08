# Upstream fixes to report

Bugs found in upstream LionFlow (github.com/thocubeat/lionflow) that get reported one by one, each as its own issue or small PR. Line numbers are against this fork at the time of writing (branch `feature/bluetooth-cars`) and are relative to `Android/app/src/main/java/no/lionflow/app/`.

## 1. Car list re-fetched on every refresh when the account has no reachable car

- **Status:** fix planned (Tasks 2-3 of `docs/superpowers/plans/2026-12-08-bluetooth-car-mode.md`, Phase 0, on its own branch `fix/no-online-car-refetch`)
- **Symptom:** An account whose car is not available to third-party apps gets "refresh failed: Peugeot error 404 (not found): No vehicle found · 40400" in the in-app log every few seconds, plus a "Couldn't update" toast.
- **Where:**
  - `api/StellantisApi.kt:394` `currentVehicle() = cachedVehicle() ?: pick(vehicles())`
  - `api/StellantisApi.kt:337` `vehicles()` calls `/user/vehicles`; a 404 throws, so nothing is cached
  - `ui/AppViewModel.kt:720` `refresh()` calls `api.currentVehicle()`; the failure is logged at `:762` ("refresh failed: ...")
  - Triggers of `refresh()`: `ui/screens/MapScreen.kt:194` (every 6th tick), `ui/AppViewModel.kt:797-798` (`refreshSoon`), `:601`, `:632`, `:666`, `:669`, `:769`, `:835`, `:881`
  - Other `currentVehicle()` callers: `car/CarHub.kt:147` and `:253`, `wear/WearService.kt:61` and `:173`, `api/RemoteControl.kt:487` (already tolerant of null)
- **Repro:** Sign in with an account where the server answers `404 · 40400 "No vehicle found"` for `/user/vehicles`. Open the Map tab or pull to refresh. Each `refresh()` sends the car-list request again and logs the error.
- **Cause:** With no car, `cachedVehicle()` is always `null`, so `currentVehicle()` goes to the network every time. Nothing remembers that the last answer was "no vehicle". `refresh()` then turns the `null`/error into a "refresh failed" log line and toast.
- **Proposed fix:** A per-profile "no cars" flag, set when `vehicles()` fails with `ApiException.noData`, cleared only by a successful `vehicles()` answer or a new sign-in (`exchangeCode`, not routine token renewal). `currentVehicle()` returns `null` without a request while the flag is set. `refresh()` and `CarHub` exit quietly on `null` (no toast, no log). "Reload cars" (`reloadVehicles`, which calls `vehicles()` directly) still refetches. Pure helper `NoCars` with a small unit test. Details are in the plan's Tasks 2 and 3.
- **Notes:** `work/StatusWorker.kt:30` uses `cachedVehicle()` only, so the background worker does not itself re-fetch; the spam comes from the foreground callers above. `WearService.kt:61` still answers "No car on this account"; the plan leaves that for Phase 2 (Task 22).

## 2. The MyPeugeot `.myp` trip import reads 0 trips from real export files

- **Status:** found, not yet scheduled
- **Symptom:** Importing a real `.myp` file from the MyPeugeot app finishes with no trips imported.
- **Where:**
  - `model/TripImport.kt:19` routes any text starting with `[` or `{` to `parseMyp`
  - `model/TripImport.kt:32` `secOrMs(o, "startDateTime", "startDate", "start") ?: continue` skips the trip
  - `model/TripImport.kt:46-55` `secOrMs`
  - `model/TripImport.kt:33-35` distance fallback (`distance`, or `endMileage - startMileage`)
  - Caller: `ui/AppViewModel.kt:1316` (an exception or empty result both end up as zero rows)
- **Repro:** Import a file with the real structure (`.superpowers/sdd/2026-12-08-bluetooth-car-mode/sample.myp`, synthetic, 3 trips). `TripImport.parse` returns an empty list.
- **Cause:** `parseMyp` was written against guessed field names. The real export (MyPeugeot 1.56) is `[{vin, trips:[...]}]` where each trip has `start` and `end` as nested objects, not timestamps. Verified in the code: `startDateTime` and `startDate` do not exist, so `secOrMs` moves on to `start`. There `o.opt("start")` is a `JSONObject`, not a `Number`, so `(v as? Number)` is null. `v.toString()` is the object's JSON text, so `toLongOrNull()` is null, and `date(...)` of that text matches no format and returns null. `secOrMs` returns `null`, and `?: continue` (line 32) drops every trip before anything else is read. The remaining names are also wrong: `endMileage` and `startMileage` live inside `start.mileage` and `end.mileage`, and `duration` is `travelTime`. The consumption keys (`electricConsumption` etc.) do not exist, so energy would be 0 even if a trip got through.
- **Proposed fix:** Rewrite `parseMyp` for the real structure; leave the CSV path alone.
  - Start and end time: `start.date` and `end.date`, ISO-8601 UTC strings with `Z`. `date()` already parses them through `OffsetDateTime.parse`.
  - Distance: `distance` in km, with `end.mileage - start.mileage` as the fallback.
  - Duration: `travelTime` in seconds, used when `end.date` is missing.
  - Fuel: `fuelConsumption` is micro-litres (divide by 1e6 for litres); 0 and `Int.MAX_VALUE` mean unknown. The store only has a `kwh` field today, so either keep fuel out of this PR (trips import with 0 energy, as for other thermal cars) or add a field in a follow-up.
  - Optional data per trip: `start`/`end` latitude and longitude (may be missing or 0,0), `fuelLevel` (%), `fuelAutonomy` (km).
  - `source == "MERGED"` parents carry the totals of their `mergedTrips` children. Import the parent only and ignore the children, otherwise distance is counted twice.
  - Skip trips with negative or zero `distance` or `travelTime` (odometer glitches).
  - Stable id: `idPims` is unique per trip (`id` is missing on MERGED parents), so use `"myp-$vin-${idPims}"`.
- **Notes:** The structure is documented in `.superpowers/sdd/2026-12-08-bluetooth-car-mode/myp-format.md` (derived from one real export, no real values recorded). A unit test fixture can be built from the synthetic `sample.myp` next to it (do not copy real data). `model/` has no trip-import test today, so the PR adds `TripImportTest` under `Android/app/src/test/java/no/lionflow/app/model/`. iOS has a port of the same file: change `iOS/Core/` in the same PR and rerun `oracle/build.sh` if a fixture covers it.
