# SNA link endpoints (still outside the Sign3 backend)

Captured from a live device run on the Samsung SM-M115F after a successful
with `917303038288` on Airtel. One successful SNA makes **5 HTTP requests total**; **2 of them are
hosted on `sna.otpless.app`**.

## Full chain

| # | Method | URL | Status |
|---|--------|-----|--------|
| 1 | POST | `https://intelligence.sign3.in/auth/v1/sna/initiate` | 200 |
| 2 | GET | `https://sna.otpless.app/sna/continue/34aa176c61504effabafc372cae542c5` | **302** |
| 3 | GET | `http://api-csp.airtel.in:8443/api/network-verify/v2/open/OTPLESS_SO_OL7W6ko21mbaqVoIvIj3?...` | 302 |
| 4 | GET | `https://sna.otpless.app/sna/callback/airtel?state=34aa…&result=SUCCESS&description=success&sub_acc_id=7d15…` | **200** |
| 5 | GET | `https://intelligence.sign3.in/auth/v1/sna/status?requestId=34aa176c…` | 200 |

## `sna.otpless.app` endpoints

### `GET /sna/continue/{requestId}`

The redirector behind the `link` field returned by `/initiate/sna`.

| Situation | Response |
|-----------|----------|
| Fresh session, mobile data | `302`, empty body, `Location: http://api-csp.airtel.in:8443/api/network-verify/v2/open/OTPLESS_SO_<token>?redirect_uri=…&state=…&sub_acc_id=…` |
| Session already completed/expired | `200` `{"status":"OK"}` |
| Unknown / expired id | `404` `{"errorCode":"SP30001","message":"Not found","description":"session not found or expired","request_id":"…"}` |

Request headers are just `Host`, `Connection: Keep-Alive`, `Accept-Encoding: gzip`,
`User-Agent: okhttp/4.12.0` — **no auth, no cookies**.

### `GET /sna/callback/{operator}`

The return leg. The carrier's 302 points here; the app follows it automatically.

- Path operator segment: `airtel` (Jio/Vi would be their own segment, e.g. `/sna/callback/jio`).
- Query: `state` (= `requestId`), `result` (`SUCCESS` / `FAILED` / …), `description`, `sub_acc_id`
  (carrier-side subscriber id, a UUID).
- Response: `200` `{"status":"OK"}`, `application/json`, permissive CORS headers.

## Carrier hop (not the link service)

```
GET http://api-csp.airtel.in:8443/api/network-verify/v2/open/OTPLESS_SO_OL7W6ko21mbaqVoIvIj3
      ?redirect_uri=https%3A%2F%2Fsna.otpless.app%2Fsna%2Fcallback%2Fairtel
      &state=34aa176c61504effabafc372cae542c5
      &sub_acc_id=7d15d165-0241-41a4-a7ac-e1a2505efcb1
```

- `302` back to `https://sna.otpless.app/sna/callback/airtel?...&result=SUCCESS&description=success…`
- Sets a session cookie, rate-limits at 10 req/s.
- `OTPLESS_SO_…` is a token minted by the link provider/carrier — a wrapper cannot fabricate it, and
  the carrier only authenticates the subscriber from the **mobile-data source IP**.

## Legacy endpoints (replaced by Sign3)

| Legacy | Current |
|--------|---------|
| `POST https://user-auth.otpless.app/auth/v1/initiate/sna` | `POST https://intelligence.sign3.in/auth/v1/sna/initiate` |
| `POST https://user-auth.otpless.app/auth/v1/status` | `GET https://intelligence.sign3.in/auth/v1/sna/status?requestId=` |

## If you want to wrap these

- `sna.otpless.app/sna/continue/{id}` is a pure redirector. A Sign3 wrapper can proxy it **only if**
  the link provider does not bind the 302 to the requesting IP — the device must still follow the
  carrier URL over cellular to preserve the subscriber IP. Verified on 2026-12-08: a non-cellular
  request gets `200 {"status":"OK"}`, never the 302 — so a server-side proxy does not work.
- `sna.otpless.app/sna/callback/{operator}` is baked into the carrier request as `redirect_uri` when
  the session is created. The client cannot override it; white-labeling needs the link provider to
  configure a custom link/callback domain for the tenant.
- Pass `state` and `sub_acc_id` through untouched; they are what the link service uses to match the
  callback to your `requestId`.
- Nothing here can be completed server-side: the carrier leg must run on the device.

## Pending wrapper curls

Only these two are not yet behind the Sign3 backend.

### 1. `GET /sna/continue/{requestId}` — the redirector

```bash
curl -sS -D - -o /dev/null -A 'okhttp/4.12.0' \
  'https://sna.otpless.app/sna/continue/<REQUEST_ID>'
```

On a device over cellular this answers:

```
HTTP/2 302
location: http://api-csp.airtel.in:8443/api/network-verify/v2/open/OTPLESS_SO_<token>?redirect_uri=https%3A%2F%2Fsna.otpless.app%2Fsna%2Fcallback%2Fairtel&state=<REQUEST_ID>&sub_acc_id=<uuid>
content-type: text/html; charset=utf-8
```

From a non-cellular IP (laptop/server) the same request returns `200 {"status":"OK"}` instead of the
302 — verified on 2026-12-08 with two fresh `INIT` sessions. **So a server-side wrapper cannot proxy
this endpoint**; the 302 only materialises when the request comes from the subscriber's mobile-data
connection.

### 2. `GET /sna/callback/{operator}` — the return leg

This is not called by the app directly; the carrier's 302 points at it and OkHttp follows it.

```bash
curl -sS 'https://sna.otpless.app/sna/callback/airtel?state=<REQUEST_ID>&result=SUCCESS&description=success&sub_acc_id=<UUID>'
```

```
HTTP/2 200
content-type: application/json; charset=utf-8

{"status":"OK"}
```

Variants seen: completed session → `200 {"status":"OK"}`; unknown id → `404
{"errorCode":"SP30001","message":"Not found","description":"session not found or expired"}`.

Replaying this URL with `result=SUCCESS` marks the session result, so only use it with throwaway
request ids.
