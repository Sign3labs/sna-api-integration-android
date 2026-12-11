# API map — which call goes where

The SNA flow has **two kinds of APIs**. Only the second kind is telco and app-only.

```
device ──POST /auth/v1/sna/initiate──▶ Sign3 backend ──▶ { requestId, link }
   │                                                          │
   └──GET link (over cellular)──▶ 302 chain ──▶ [TELCO] carrier SNA gateway
                                                    │  (subscriber proven by mobile-data IP)
   ◀────────────────────────────────────────────────┘
   └──GET /auth/v1/sna/status?requestId=…──▶ Sign3 backend ──▶ SUCCESS / FAILED / EXPIRED
```

## 1. Sign3 backend APIs — NOT telco (server-callable)

Base: `https://intelligence.sign3.in` · Auth: HTTP Basic (`Authorization: Basic base64(user:secret)`)

| # | Call | Method / path | Caller |
|---|------|---------------|--------|
| 1 | Initiate SNA | `POST /auth/v1/sna/initiate` | Server (preferred) or app |
| 2 | SNA status poll | `GET /auth/v1/sna/status?requestId=<id>` | Server (preferred) or app |

- Body (initiate): `phoneNumber`, `mcc`, `mnc`, `expiry`, `correlationId`, `remoteAddress`, `metadata`.
- Returns `requestId`, `link`, `status`, `operator`, `phoneDetail`, `simDetail`.
- Nothing here needs the SIM. Keeping these server-side stops the secret from shipping in the APK.

## 2. Telco APIs — APP-ONLY, cellular only

| # | Call | Method / host | Caller |
|---|------|---------------|--------|
| 3 | SNA link (redirector) | `GET https://sna.otpless.app/sna/continue/<requestId>` | App |
| 4 | Carrier SNA gateway (after 302) | `GET http://<carrier host>/...` | **App only** |

Carrier hosts allowed in cleartext (`res/xml/network_security_config.xml`):

| Host | Operator |
|------|----------|
| `80.in.safr.sekuramobile.com` | Airtel — SAFR / Sekura gateway |
| `api-csp.airtel.in`, `v4-api-csp.airtel.in` | Airtel — CSP |
| `partnerapi.jio.com` | Jio — partner API |
| `in-vil.ipification.com` | Vi — IPification |

**Why app-only:** the carrier authenticates the subscriber from the **source IP of the mobile-data
connection**. A server (or a Wi-Fi request) has a different IP, so the gateway either fails or
attaches the wrong subscriber. These endpoints are also plaintext HTTP and are reached only by
following the redirect from `link` — there is no fixed carrier URL to call, the operator picks it.

Practical rules:

- Call 1, 2 from your backend. Never embed the Basic secret in a shipped app.
- Call 4 from the device with Wi-Fi off, through `fetchOverCellular` (or `postOverCellular`), which
  binds the socket to the cellular interface. Do not proxy it.
- The `link` is short-lived and single-use; fetch it once, do not retry the redirect chain from a server.

## Local (non-HTTP) APIs — device only by definition

`isMobileDataOn`, `getDataSimDetail`, cellular network binding: `ConnectivityManager` /
`TelephonyManager`. No network host, no alternative.

## SDK surface in this repo

| SDK method | Hits |
|------------|------|
| `postOverCellular(INITIATE_URL, AUTH_HEADERS, payload)` | #1 (backend; app-side here for the demo) |
| `fetchOverCellular(link)` | #3 → #4 (telco chain, cellular-pinned) |
| `fetchOverCellular(STATUS_URL?requestId=…)` | #2 (backend) |
| `isMobileDataOn()`, `getDataSimDetail()` | local SIM/telephony |
