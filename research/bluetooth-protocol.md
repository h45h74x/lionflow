# Car Bluetooth protocol (CEA)

Source: Bluetooth HCI logs and app logs from one car.
**Result.** The car sends trip data over classic Bluetooth RFCOMM as plain JSON. The link uses no application encryption. In all observed sessions, the car sent data only after `session.open` with a PSA-signed token.

| Car head unit | Value |
|---|---|
| Model | `NAC_DEVICE_WAVE_4_2_3` |
| CEA version | `1.0.6` |
| Bluetooth link | classic RFCOMM |
| RFCOMM role | client (the phone is the server) |

## 1. Proven facts

### 1.1 Transport

- The **phone is the RFCOMM server**. The car is the client.
- The phone registers an SDP record with name `CEA` and UUID `9c551414-03eb-11e7-93ae-92361f002671`.
- The car queries this UUID about every 10 s while it has no CEA link. When it finds the record, it connects (SABM).

### 1.2 Framing

Both directions use this frame:

```
A5 | length (2 bytes, big-endian) | UTF-8 JSON (length bytes) | checksum (1 byte, XOR of all JSON bytes)
```

- One message can span many RFCOMM frames. Read the stream, not the frames.
- The protocol uses no byte escaping.

### 1.3 Message envelope

```json
{"id":"00000000-0000-0000-0000-000000000000",
 "ver":"1.0.6",
 "srcid":"cea://<client package name>@000000000000:0",
 "dstid":"cea://00000000000000000000@000000000000:0",
 "sessionKey":"00000000-0000-0000-0000-000000000000",
 "timestamp":"2000-01-01T00:00:00.000Z",
 "sessioncmd":"<session messages only>",
 "payload":{"type":"GET|SET|SUBSCRIBE","query":[{"<signal>":""}]}}
```

- `dstid` format: `cea://<UIN>@<car address>:<n>`. `UIN` is the head unit ID (20 hex digits). The car assigns the connection number `<n>`.
- A reply has the same `id`, `payload.type` `REPLY`, `payload.status` and `payload.result`. `result` has the same shape as `query`.
- An event has `payload.type` `NOTIFY` and the `id` of the `SUBSCRIBE`.

### 1.4 Connection sequence

1. If the phone has a stored session key, it sends `session.newconnection` and `GET CEA.Protocol.SupportedVersions` with the old key and old `<n>`. The car answers `505`, or it accepts the key and answers `Opened`. After `Opened`, the phone sends no token.
2. The phone sends `GET CEA.Protocol.SupportedVersions` to `cea://<car name>@<car address>:0` with an all-zero key. The `srcid` of the reply gives the UIN and `<n>`.
3. The phone sends `GET CEA.VehicleData.Configuration.UIN`. The reply holds `CarData` (base64 JSON with `uin`, `KeyCarPosition`, `timestamp`) and `CarData_signature` (base64 S/MIME, certificate issued to this UIN).
4. The phone sends `session.open` with `SET CEA.Permission.List` = `{token, token_signature}`. The car answers `Opened` and a new `sessionKey`.
5. With the new key, the phone sends `GET CEA.Configuration.VIN`, `GET CEA.Configuration.Privacy`, `SET CEA.SmartApps.activate` = 1 and `SUBSCRIBE CEA.SmartApps.CurrentTrip`. Then it runs the trip loop.
6. When idle, the phone sends `GET CEA.Protocol.SupportedVersions` every 7 s as keep-alive.
7. The phone ends with `session.close`. The car answers `Closed`. The car can also send `Closed` without a request (message `id` all `F`).

### 1.5 Trip loop

1. `GET CEA.SmartApps.TripCount`. Stop if the count is 0.
2. `GET CEA.SmartApps.StoredTrip`.
3. `SET CEA.SmartApps.AckTrip` = `<TripNumber>`.
4. Go to step 1.

At the end of a drive, `CurrentTrip` sends a `NOTIFY` with the same trip object. Then it sends a `NOTIFY` with `null`.

Trip fields (prefix `CEA.`). Units and meanings are inferences.

| Field | Type / form | Meaning |
|---|---|---|
| `SmartApps.TripNumber` | int | counter |
| `SmartApps.TripStart.Time`, `TripEnd.Time` | ISO string | see section 2 for time zone |
| `SmartApps.TripStart.Mileage`, `TripEnd.Mileage` | string, 1 decimal | odometer, km |
| `SmartApps.TripFuelConsumption` | string | litres |
| `SmartApps.TripStart.GPS.Current`, `TripEnd.GPS.Current` | string: `longitude_position:…,latitude_position:…,altitude_position:…,country:…,postal_code:…,city:…,street:…,number:…,intersection:…` | position and address |
| `SmartApps.TripEnd.Address` | same form, `…_destination` | navigation destination |
| `SmartApps.TripStart.GPS.Quality`, `TripEnd.GPS.Quality` | hex string | not decoded |
| `SmartApps.Privacy` | string | privacy level |
| `VehicleData.Maintenance.FuelLevel` | int | % |
| `VehicleData.Engine.FuelAutonomy` | int | range, km |
| `VehicleData.Maintenance.DaysForNextMaintenance`, `KMBeforeNextMaintenance` | int | service due |
| `VehicleData.Maintenance.MaintenanceExceed` | bool | service overdue |
| `VehicleData.Maintenance.MiscAlerts` | 42-character string | alert bit field |
| `VehicleData.Engine.OtherEnergyAutonomy`, `OtherEnergyLevel`, `OtherEnergyType` | int | second energy source |

### 1.6 Error handling

| Reply | Request |
|---|---|
| `status 505` | `session.newconnection` with a key that the car rejects |
| `status 409` | `SUBSCRIBE CurrentTrip` (probably a subscription exists) |
| `status 200`, `result ApplicativeErrorCode "0003"` | `AckTrip` |
| no reply | the phone retries after 5 to 7 s |

### 1.7 Token

- `token` is base64 JSON with `access_token`, `refresh_token`, `token_type` (`Bearer`), `expires` and `expires_in`.
- `token_signature` is an S/MIME signature from a PSA certificate. **A third-party app cannot create it. The PSA backend must issue it.**
- One token serves many sessions. The phone can cache it per UIN until it expires. The lifetime is some days.

## 2. Inferences (not proven)

- The token request is `POST /car/v1/user/vehicles/{vin}/cea` on `<PSA token host>` (not confirmed). The logs contain no such request.
- The input of the token request is `CarData` and `CarData_signature`.
- That host needs a client certificate (mutual TLS) and a brand-ID token.
- Trip times are **local time with a wrong `Z` suffix**. A trip end differed from the UTC arrival time of its `NOTIFY` by the local offset. Message `timestamp` values are true UTC.
- The car checks the token signature and expiry. We did not test without a valid token.

## 3. What LionFlow needs

1. **Token source (blocker).** Confirm the request and response. Test them with the account of the car owner.
2. Call `listenUsingRfcommWithServiceRecord("CEA", 9c551414-03eb-11e7-93ae-92361f002671)` with `BLUETOOTH_CONNECT`. Start it when the HFP link to the car comes up. Run it in a foreground service.
3. Write a frame codec (section 1.2).
4. Write the session state machine (section 1.4) and the trip loop (section 1.5). Store the session key and `<n>` for reconnects.
5. Map the data to `BtCarStore` status and trip JSON in `BtSync`. Correct the trip time zone. Save a trip **before** you send `AckTrip`.
6. Read the VIN from `CEA.Configuration.VIN`.

Token renewal needs a backend call. Update the specification if it states that a Bluetooth car causes no backend calls.

## 4. Open risks

- **Trip loss.** `AckTrip` removes the trip from the queue in the car. Other clients of the same car then do not get this trip. Do not send `AckTrip` in early tests.
- **UUID collision.** Another app on the phone can register the same UUID. Stop or uninstall that app for tests.
- **Legal and security.** Use of a client certificate or client secret from another app in a public repository needs a decision.
- The token service can reject LionFlow, or change at any time.
- We observed only one car and one head unit type. Other head units use an older, encrypted protocol.
- Not observed: first activation, token request or refresh, other privacy levels, electric or hybrid fields.
