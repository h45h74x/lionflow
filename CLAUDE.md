# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

LionFlow: an unofficial client for Stellantis connected cars (Peugeot, Citroën, DS, Opel, Vauxhall). It talks directly to the Stellantis servers. There is no backend. Two apps live in one repo:

- `Android/`: the reference app (Kotlin, Jetpack Compose). Modules are `:app` (phone, widget, Android Auto in `car/`, Wear bridge) and `:wear` (Wear OS watch app).
- `iOS/`: a Swift port of the Android app, done file by file (iOS 15+, watchOS 9+, SwiftUI, no third-party libraries). See `iOS/README.md`.

## Commands

Android has no Gradle wrapper. Use a system Gradle 8.11.1 with JDK 17, run from `Android/`:

```
gradle :app:assembleDebug :wear:assembleDebug
gradle :app:testDebugUnitTest --tests 'no.lionflow.app.model.*'      # pure logic tests (what CI runs)
gradle :app:testDebugUnitTest --tests 'no.lionflow.app.model.LockHoldTest'   # a single test class
```

iOS, from `iOS/` (needs a Mac):

```
swift test                                   # Core/ logic only, via Package.swift, no simulator
swift test --filter LockHoldTests            # a single test class
LIONFLOW_MQTT_TEST=1 swift test              # also exercises MQTT against a local `mosquitto -p 18830`
brew install xcodegen && xcodegen            # generates LionFlow.xcodeproj from project.yml (the project file is not committed)
KOTLINC=/path/to/kotlinc oracle/build.sh     # regenerate CoreTests/Fixtures/*_expected.json from the Android Kotlin code
```

## Architecture you need to know

**Android is the source of truth and iOS must give the same answers.** `iOS/Core/*.swift` ports the Kotlin files of the same names (`StellantisApi`, `RemoteControl`, `VehicleStatus`, `ChargeLog`, `TripEnergy`, `Reports`, …). `AppModel.swift` ports `ui/AppViewModel.kt`. The iOS tests compare against fixtures produced by running the *Android* code: `iOS/oracle/` extracts the pure Kotlin logic (`prepare.py`), compiles it with `kotlinc` plus `Oracle*.kt`, and writes `iOS/CoreTests/Fixtures/*_expected.json`. When you change Android logic, make the same change in the matching Swift file, rerun `oracle/build.sh`, and review the fixture diff. Fixtures should only change when the Android code did.

**Shared assets.** `Android/app/src/main/assets/` holds `l10n.tsv`, `stellantis_configs.json` (per-brand/country sign-in config) and `charge_prices.json`. The iOS app bundles these same files through `iOS/project.yml`, so editing them affects both apps. `iOS/l10n-ios.tsv` holds only the iOS-only strings.

**Translations are keyed by the English text.** Code writes plain English and the text is translated right before it is shown, through `tr(...)` (`Android/.../ui/l10n/L10n.kt`, `iOS/Core/L10n.swift`). `l10n.tsv` columns are `en fr de es nb nl fi da pt pl it`. Texts with values use `{0}` templates that are matched by regex. After translation, `Brands.apply` swaps "Peugeot"/"MyPeugeot" for the user's brand. A new user-visible string needs a row in the TSV for every language. Data values are never translated.

**Android package layout** (`no.lionflow.app`): `api/` (Stellantis REST, OAuth token refresh, OTP + MQTT remote control), `model/` (pure logic with no Android deps; this is what the JVM unit tests cover), `data/` (encrypted `SecureStore`, `Settings`), `ui/` (Compose screens, `AppViewModel`), `car/` (Android Auto), `work/` (background refresh), `widget/`, `wear/` (phone side of the watch link), `door/` (garage door integrations), `plan/` (EV trip planner), `update/` (self-updater).

**Token handling.** The carmaker rotates the refresh token on every renewal and the old one stops working. The new token must be persisted before anything else, and only one renewal may run at a time. Keep this ordering when you touch auth code on either platform.

## CI and release conventions

- A push to `main` triggers `.github/workflows/build.yml`: a signed release APK and a GitHub release. **The commit message becomes the public release notes** (minus trailer lines), so write the subject and body as plain-language, user-facing notes like the existing history does. A line `[skip play]` skips the Google Play upload.
- Pushes to other branches that touch `Android/**` run `check.yml` (debug build + `model.*` tests).
- `ios.yml` runs on every push: `swift test`, the build, simulator screenshots, and the `UITests/TourTests.swift` walk-through. On `main` it also publishes the `ios-latest` IPA, `source.json` and the TestFlight build.
- iOS demo/screenshot launch args: `-demo electric|hybrid|fuel`, `-brand opel`, `-tab Charging`, `-theme light`, `-lang nb`, `-clean`, `-signedout`. The watch app takes `-preview`.
