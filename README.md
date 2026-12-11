# API Based SNA

Native Android reference client for Sign3's API-based SNA (silent network authentication): a small
SDK for cellular-pinned HTTP and SIM reads, plus a Compose sample app that runs a full SNA login.

`API Based SNA` · module `:app` · `com.sign3.intelligence` · minSdk 24 · compileSdk 35 ·
AGP 8.7.2 · Kotlin 2.0.21 · Compose

## Flow

1. App reads the data SIM (`mcc`, `mnc`, carrier) and checks that cellular data is usable.
2. `POST /auth/v1/sna/initiate` → `requestId` + a short-lived `link`.
3. App opens the `link` with the socket bound to **cellular**. It 302s to the carrier's SNA
   gateway, which identifies the subscriber by mobile-data IP — so this leg cannot run on a server.
4. The carrier redirects back with `result=SUCCESS`.
5. App polls `GET /auth/v1/sna/status?requestId=…` → final verdict + token.

## HLD

### Components

```
Compose sample (sample/MainActivity.kt)
└── Sign3SimUtils (SDK)
    ├── SimUtils / CellularProbe ......... SIM details, mcc/mnc, mobile-data state
    ├── Sign3CellularNetwork ............. binds the process to the cellular network
    └── SnaRepositoryImpl ................ OkHttp + Retrofit
            │
            ├── HTTPS ──▶ Sign3 backend
            │             intelligence.sign3.in
            │             /auth/v1/sna/initiate · /auth/v1/sna/status
            │
            └── HTTP (cellular-bound) ──▶ Carrier SNA gateway
                                          api-csp.airtel.in:8443
```

### Request sequence

```
App ── POST /auth/v1/sna/initiate ─────────────────▶ Sign3 backend
App ◀─ requestId + link ─────────────────────────── Sign3 backend
App ── GET link (cellular-bound) ───────────────────▶ Carrier gateway
App ◀─ 302 → carrier URL ────────────────────────── Carrier gateway
App ── GET carrier URL (cellular-bound) ────────────▶ Carrier gateway
App ◀─ 302 → callback?result=SUCCESS ────────────── Carrier gateway
App ── GET /auth/v1/sna/status?requestId=… ────────▶ Sign3 backend
App ◀─ SUCCESS + token ──────────────────────────── Sign3 backend
```

## Project layout

```
app/src/main/kotlin/com/sign3/intelligence/
├── Sign3SimUtils.kt      # SDK entry point: fetch/post over cellular, SIM reads, clean()
├── api/                  # Retrofit API, DNS policy, telemetry
├── cellular/             # binds the process to the cellular network
├── repo/                 # OkHttp client + request execution
├── sim/                  # SIM details + tiered mobile-data probe
└── sample/               # Compose demo app (not part of the SDK)
docs/                     # API map + captured endpoints
```

## Run it

```bash
cp secrets.properties.example secrets.properties   # fill sna.user / sna.secret
./gradlew installDebug
```

Use a real phone with a SIM and **Wi-Fi off**. Enter a 10-digit number and tap
**Initiate SNA + open link**. Emulators cannot do carrier SNA.

## Integrate the SDK

- Copy the `com.sign3.intelligence` package **except** `sample/`.
- Dependencies: `retrofit 3.0.0`, `converter-scalars 3.0.0`, `okhttp 4.12.0`,
  `kotlinx-coroutines-android 1.8.1`, `androidx.core-ktx 1.13.1`, `androidx.annotation 1.8.2`.
- Permissions: `INTERNET`, `ACCESS_NETWORK_STATE`, `CHANGE_NETWORK_STATE`, plus a
  `network_security_config.xml` that allows cleartext only for the carrier hosts.
- Credentials come from `secrets.properties` → `BuildConfig.SNA_USER` / `SNA_SECRET` (HTTP Basic).
  In production, do `/auth/v1/sna/initiate` on your backend instead of shipping secrets.
- Entry point:

```kotlin
val sim = Sign3SimUtils(context.applicationContext)
if (sim.isMobileDataOn()) {
    sim.fetchOverCellular(link)              // 302 chain to the carrier, over cellular
    sim.postOverCellular(url, headers, body)
}
```

