# MyPeugeot decompile (research)

Goal: learn how MyPeugeot reads trips, mileage and fuel over Bluetooth from cars without connected services (for example a 2020 Peugeot 208 II), so LionFlow can do the same.

**Legal basis.** EU Directive 2009/24/EC, Art. 6 allows decompiling a program to get the information needed for interoperability with an independently created program, when that information is not otherwise available. Nothing from MyPeugeot is redistributed: the APK and all decompiled output stay local in `input/` and `out/`, which `.gitignore` excludes. This repo is public, so never commit them, and never paste decompiled code or embedded keys into tracked files.

## Prerequisites

- Docker
- About 1 GB of free disk space and 4 GB of free RAM
- The MyPeugeot `.apkm` bundle (from APKMirror) placed in `input/`

## Run

```
./decompile.sh                      # uses the single .apkm in input/
./decompile.sh path/to/other.apkm
MEM=6g CPUS=4 ./decompile.sh        # raise the resource caps
```

It works from any directory and is idempotent: every run deletes `out/` and rebuilds it. A full run takes about 15 minutes with the default caps.

**Resource limits.** Every container runs with `--memory`/`--memory-swap` set to `MEM` (default `4g`), `--cpus` set to `CPUS` (default `2`), `--pids-limit 512`, and Java capped at 75% of the container memory. jadx uses `CPUS` threads. An uncapped jadx run once took down a 16 GB laptop. With the defaults, jadx peaks at about 3.2 GB. If jadx is killed for lack of memory (exit 137 or `OutOfMemoryError` in `out/jadx.log`), the script stops with an error. Retry with `MEM=6g`.

## Output

| Path | What |
|---|---|
| `out/apks/` | The unzipped bundle: `base.apk`, ABI and density splits, `info.json` |
| `out/jadx/sources/` | Java sources from jadx (`resources/` next to it) |
| `out/jadx.log` | jadx log. The last line gives the error count (about 220 methods; this is normal) |
| `out/jadx-perdex/classesN/sources/` | A second jadx pass, one dex at a time. Look here when a class is missing above |
| `out/apktool/` | Decoded `AndroidManifest.xml`, `res/` (strings in `res/values*/strings.xml`), `assets/`, raw `classes*.dex` |
| `out/apktool.log` | apktool warnings (unresolved drawables that live in the density splits; harmless) |
| `out/native/arm64-v8a/` | Native libs from the arm64 split |

jadx runs with `--deobf`, which renames only short or invalid obfuscated names. Each renamed class keeps its original name in a `renamed from:` comment. Known jadx 1.5.7 gap: on the whole APK it silently skips about 900 classes (for example `com.psa.bouser.mym.impl.service.BOUserService`, the car-list API). This happens with or without `--use-source-name-as-class-name-alias` or `--no-inline-methods`. When one dex file is decompiled at a time, those classes come out fine, so the script also writes `out/jadx-perdex/`. That tree is complete, but types that cross dex files are weaker there. `grep -r` over both trees.

## Tool versions

Pinned in `Dockerfile` with SHA-256 checksums of the GitHub release files:

- Base image: `eclipse-temurin:21-jdk-noble`
- jadx 1.5.7 (`jadx-1.5.7.zip`)
- apktool 3.0.3 (`apktool_3.0.3.jar`)

## Tech stack

Native Android app in Kotlin and Java, so all the logic is in the dex and jadx covers it. There is no Flutter (`libapp.so`/`libflutter.so`), no React Native bundle and no .NET assemblies. The only native libraries are ML Kit barcode scanning (`libbarhopper_v3.so`) and CameraX helpers. No extra tool is needed.

## Updating to a new MyPeugeot version

1. Download the new `.apkm` and replace the old one in `input/` (keep only one there).
2. To update the tools, change `JADX_VERSION`/`APKTOOL_VERSION` and their `*_SHA256` values in `Dockerfile`. The checksums are the `digest` values on the GitHub release assets.
3. Run `./decompile.sh`, then check the paths below again, since obfuscated names (`C1234a`) change between builds.

## Where to look

All paths are under `out/jadx/sources/`.

### Bluetooth transport (classic RFCOMM, not BLE)

- `com/inetpsa/cd2/careasyapps/kernel/transport/bluetooth/BluetoothConnectionManager.java`: starts discovery. It opens RFCOMM server sockets (the phone listens and the head unit connects to it) and has a client mode as a fallback.
- `.../bluetooth/ConnectionServerThread.java`: `listenUsingRfcommWithServiceRecord` plus `accept()`, with service names "CEA" and "SmartApp".
- `.../bluetooth/ConnectionClientThread.java`: `createRfcommSocketToServiceRecord`, which tries a list of UUIDs in turn.
- `.../bluetooth/BluetoothConstants.java`: all SPP service UUIDs. `ALTRAN_DEFAULT` is used for SmartApp, `CEA_DEFAULT` for CEA, plus one UUID per brand for CEA (`CEA_PEUGEOT`, `_1` to `_3` in V1, and the `22e0` to `22e4` family in V2).
- `.../bluetooth/ListeningProtocols.java`, `TransportState.java`, `HeadsetProfileCallback.java`: which protocol to listen for, the connection state, and the trigger from the HFP connection.
- `.../kernel/transport/TransportFactory.java`, `p070ip/IPTransportManager.java`: picks the transport (Bluetooth or IP over Wi-Fi).
- The BLE code in the APK belongs to other features (`com/dquid/sdk`, `com/Dunasys`, `io/flic`) and is not the trip link.

### Protocol 1: "SmartApp" / Altran (older head units RCC, SMEG, NAC, AIO): trips, mileage, fuel

- `com/inetpsa/cd2/altranwrapper/AltranWrapperManager.java`: entry point. Handles authentication, activation and the trip stream.
- `com/inetpsa/cd2/altranwrapper/AltranMessageManager.java`: frames, encrypts and decrypts messages.
- `com/inetpsa/cd2/altranwrapper/models/AltranMsg.java`: the message envelope. It derives its keys from the VIN.
- `.../models/altranmsgtypes/AuthenticationRequestMessage.java` / `AuthenticationResponseMessage.java`: challenge and response. The car sends a challenge plus flags (activated, pending trips, head-unit type), and the phone returns the challenge encrypted with the authentication key.
- `.../altranmsgtypes/ActivationMessage.java` / `ActivationAcknowledgementMessage.java`: a local "activation" sent over Bluetooth. It switches on trip recording and position recording, or clears trips.
- `.../altranmsgtypes/TripDataMessage.java`: trip record parser. Fields include trip number, start and end date, start and end mileage, start and end GPS position and altitude, consumption, fuel level, fuel range, maintenance days and distance, and other-energy level and range.
- `.../altranmsgtypes/TripDataAcknowledgementMessage.java`: acknowledges a trip so the car drops it.
- `.../altrandatatypes/AltranHeadUnitType.java`: head-unit codes (RCC, SMEG, NAC, AIO_NAC, AIO_RCC).
- `com/inetpsa/cd2/altranwrapper/tools/CryptoHelper.java`: AES-128-ECB with no padding. It derives the authentication key and the message key from the VIN plus two fixed 16-byte secrets in `com/inetpsa/cd2/altranwrapper/tools/Constants.java` (`Crypto.AUTHENTICATION_SECRET`, `MESSAGE_SECRET`). **No server-issued key is used.**
- `com/inetpsa/cd2/careasyapps/devices/Altran/AltranDevice.java`: the device wrapper around the RFCOMM socket.

### Protocol 2: CEA (newer head units NAC/RCC/RCE/AIO/Harman/Visteon): JSON signals

- `com/inetpsa/cd2/careasyapps/kernel/transport/message/CeaTransportMsgV1.java` / `CeaTransportMsgV2.java`: wire framing (start-of-frame byte, fragment flag, JSON or hybrid type, hash, byte escaping).
- `com/inetpsa/cd2/careasyapps/kernel/session/CeaSession.java`, `messages/CeaSessionMsg.java`, `CeaSessionProperties.java`: the session handshake. The session key is a UUID string, all zeros until the head unit assigns one.
- `com/inetpsa/cd2/careasyapps/kernel/storage/CeaStoredSessionCryptoUtils.java`: AES-GCM, used only to store saved sessions on the phone.
- `com/inetpsa/cd2/careasyapps/devices/CeaDeviceType.java`: the list of head units and the signal manager for each.
- `com/inetpsa/cd2/careasyapps/signals/`: signal names and formatters (mileage, fuel, trips and others).
- `com/inetpsa/cd2/careasyapps/certificates/CeaCertificateManager.java`, `DownloaderCertificates.java`, `com/inetpsa/cd2/careasyapps/Config.java`: the phone downloads public PKI certificates and CRLs (`pki.p3cs.com`, `vpki.stellantis.com`, and a per-head-unit cert from `apic-noauth-eu.ssdp.stellantis.com/.../ecu-certificate/v1/certificates/`) and passes them to the head unit when it asks. Nothing here is account-bound.
- `com/inetpsa/cd2/vehicleconnection/`: a higher-level facade over both protocols (`VCProtocol` ALTRAN/CEA, `VCTrip`, `VCSubscribeTripsCallback`, `VCAckTripCallback`, `VCGetCarDataCallback`).
- `com/psa/carprotocol/bta/`: "BTA" (Bluetooth trips). It uploads the trips collected from the car to the backend (`rest/RestAPI.java`).

### Backend for cars without connected services (car list, VIN, BTA uploads)

This is not the Stellantis connected-car API. It is the "MyMarque" middleware, and the car list comes from the user's MyMarque profile.

- Hosts (`out/apktool/res/values/strings.xml`): `HOST_MYMARQUE_PROD` = `https://mw-ap-rp.mym.awsmpsa.com` (v1, `/api/v1/...`) and `HOST_MYMARQUE_PROD_V2` = `https://microservices.mym.awsmpsa.com` (v2, `/me/v1`, `/car/v1`, `/shop/v1`).
- `com/psa/mym/MyMarqueApplication.java`: sets up `BOUserService` with mutual TLS, using a client certificate bundled in the app (`out/apktool/assets/MWPMYMA1.pfx`; the name comes from `certificate_file_name`), plus the user's brand-ID token from a token provider.
- `jadx-perdex/classes4/.../com/psa/bouser/mym/impl/service/BOUserService.java`: the middleware client (missing from `out/jadx`, see above). `ApiCallInterceptor` and `TokenProvider` next to it add the `Token`, `Version` and `Source-Agent` headers.
- `jadx-perdex/classes4/.../com/psa/bouser/mym/rest/RestAPI.java` (v1): `POST /api/v1/user` (profile with cars), `POST /api/v1/user/vehicles` (car list), `.../vehicles/add`, `.../vehicles/{vin}/edit`, `.../{vin}/delete`, `.../{vin}/contracts`, `.../{vin}/contracts/bta`, `GET /api/v1/vehicle/{vin}`, `GET /api/v2/vehicle/immat/{immat}` (look up by number plate).
- `jadx-perdex/classes2/.../com/base/framework/network/BaseRestAPIv2.java` (v2): `GET /me/v1/user`, `POST /me/v1/user/vehicles/add`, `PUT /me/v1/user/vehicles/{vin}/edit`, `GET /car/v1/vehicle/{vin}`, `POST /car/v1/user/vehicles/{vin}/cea`, `GET /shop/v1/contracts/{vin}`.
- `com/psa/carprotocol/bta/rest/RestAPI.java`, `com/base/framework/network/BaseRestAPI.java`: BTA uploads, `POST /api/v1/user/vehicles/{vin}/contracts/bta/{trips,trips/{id},data,alerts,lastposition}`.
- `com/psa/bouser/mym/event/BOListVehiclesSuccessEvent.java`, `com/psa/bouser/mym/pNNNbo/UserCarMergeBO.java` (jadx renames the `bo` package to `p<number>bo`): the car list result.
- Sign-in: `com/inetpsa/pims/basicauthentication/` (OAuth at `idpcvs.<brand>.com/am/oauth2/...`; `RequestFactory.java` then calls `applications/cvs/v4/brandid_token` on `api.groupe-psa.com`).
