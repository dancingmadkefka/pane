# Local HTTP API

Pane serves your usage as JSON so your own scripts, widgets, and overlays
can read it.

Sub2API cards use `GET /v1/usage/sub2api@<key-id>` and are also included
in the collection. Each key stays independent even if its wallet or
subscription values match another key. Every entry exposes `status` and
`stale` so a restored last-good snapshot cannot pose as a live fetch.
`fetchedAt` is the last successful fetch time (not the publish time).
Sub2API entries additionally expose `error` and `warning`. Progress
entries retain display amounts in `value`/`subtitle` as well as the
percentage. A Rate Limit Resets row is a text line whose `value` is
"N available" and whose `resetsAt` is the soonest expiry; per-credit ids
are never served.

This reads Pane's published snapshots and never initiates a remote usage
request. Disabled or deleted keys return 404 and disappear from the
collection; rotating a secret or changing a site address clears the old
context before publishing again. Renaming preserves the ID and updates
`displayName`. Empty sites have no snapshot. Only display fields are
included: no secret or fragment, origin, Dashboard URL, configuration
object, arbitrary remote error text, or raw response.

```
GET http://127.0.0.1:6736/v1/usage          # all enabled providers
GET http://127.0.0.1:6736/v1/usage/:id      # one provider (e.g. /claude, /onenewapi@<key-id>)
```

Wire format (compatible with the macOS OpenUsage API):

```json
[{
  "providerId": "claude",
  "displayName": "Claude",
  "plan": "Max",
  "fetchedAt": "2026-07-08T01:30:00Z",
  "status": "ok",
  "stale": false,
  "lines": [{
    "type": "progress",
    "label": "Session",
    "used": 22.0,
    "limit": 100,
    "format": { "kind": "percent" },
    "resetsAt": "2026-07-08T04:39:59Z",
    "periodDurationMs": 18000000
  }]
}]
```

### Burn rates

A progress line with a known reset time can carry `burnRates`, the pace Pane
measured from its own recent readings:

```json
"burnRates": {
  "smart": { "span": "24h", "percentPerHour": 0.52, "hours": 23.9, "idle": false },
  "6h":    { "span": "6h",  "percentPerHour": 0.31, "hours": 6.0,  "idle": false },
  "24h":   { "span": "24h", "percentPerHour": 0.52, "hours": 23.9, "idle": false }
}
```

- Keys are `6h`, `24h`, `3d` and `smart`, Pane's own pick; its `span` says what
  it picked. Windows of six hours or less only have `smart`, measured over the
  last hour (`1h`).
- A key is missing until Pane has history for at least half of that span.
  `hours` is the time actually covered.
- `idle` means usage moved by less than 0.25% over the span.
- On a restored (`stale`) entry the rates end at the last live reading.

## Security posture

- **Loopback only.** Binds `127.0.0.1` — nothing on your network can
  reach it. (The separate, token-protected listener described in
  [Network access](#network-access-opt-in) is off unless you turn it on.)
- **Usage numbers only.** Snapshots of what the dashboard shows — never
  credentials, tokens, or keys. One/New API entries use the full snapshot
  id (`onenewapi@<key-id>`) as `providerId` and the card title as
  `displayName`; dashboard URL, origin, site id, and secrets are omitted.
- **No CORS headers.** Unlike the macOS app (which sends
  `Access-Control-Allow-Origin: *` and documents that any web page can
  read your usage), Pane sends no CORS headers — so browsers block web
  pages from reading this API. PowerShell, curl, Rainmeter, and native
  apps are unaffected; CORS only constrains browsers.
- **Loopback Host headers only.** Requests whose `Host` header isn't a
  loopback spelling (`127.0.0.1`, `localhost`, or `[::1]`, with or
  without `:6736`) get `403 {"error": "forbidden_host"}`. This blocks
  DNS rebinding — a malicious page pointing its own hostname at
  127.0.0.1 to sidestep the browser's cross-origin rules. Plain
  scripts are unaffected (curl and PowerShell send a loopback Host
  automatically; a missing Host header is also fine), but if you call
  the API through a hosts-file alias or a proxy that rewrites Host,
  use one of the loopback spellings instead.
- **No authentication.** Any program running as your Windows user can
  read this API — that is what makes zero-config widgets and scripts
  possible, and it is a deliberate trade-off. What such a program gets is
  usage percentages and reset times; your credentials are never served.
  (A local process that could steal anything meaningful could also read
  the CLIs' credential files directly — the API adds no new exposure.)
- If port 6736 is already taken, the API is silently unavailable for that
  session; everything else works normally.

## Network access (opt-in)

For a phone widget on your home network or VPN, Pane can serve the same
JSON to other devices. It is **off by default**. Turn it on in
Settings -> Network -> "Share usage on local network" (port `6737` by
default; any port from 1024 to 65535 except 6736). Changes take effect
immediately; no restart is needed.

```
GET http://<this PC's address>:6737/v1/usage
GET http://<this PC's address>:6737/v1/usage/:id
Authorization: Bearer <token>
```

Settings lists one URL for each IPv4 address on this PC (Wi-Fi, Ethernet,
Tailscale, and so on). "Copy token" puts the token on the clipboard, and
"New token" replaces it.

- **Bearer token required.** Every request needs
  `Authorization: Bearer <token>`. Pane compares the token in constant time.
  A missing or wrong token gets `401 {"error": "unauthorized"}` before any
  routing, so an unauthenticated client cannot discover the routes. A token
  in the query string is not accepted.
- **Two routes only.** Pane accepts only `GET /v1/usage` and
  `GET /v1/usage/:id`. Any other method returns `405`, and any other path
  returns `404`. The response is the same JSON as the loopback API.
- **The token.** It is 32 random bytes from the operating system,
  hex-encoded (64 characters). It lives in `%APPDATA%\Pane\lan-share-token`,
  which only your Windows user and SYSTEM can read. It is never stored in
  `config.json`, written to logs, or sent to the Pane window, because
  "Copy token" copies it from the Rust side. Pane creates it the first time
  you turn sharing on. "New token" makes the old token stop working on the
  next request.
- **Plain HTTP.** There is no TLS. Anyone who can watch your network traffic
  can read the usage numbers and the token. Use this only on a network you
  trust or over a VPN such as Tailscale. Do not forward the port to the
  internet.
- **No CORS headers.** As with the loopback API, browsers block cross-origin
  reads. The `Host` header is not checked, because the bearer token is the
  guard.
- **Firewall.** The first time you turn sharing on, Windows may ask whether
  Pane can accept connections. Allow it on private networks only.
- **Port in use.** If the port is taken, Settings shows the error and the
  rest of Pane keeps working. Choose another port, or free the port and
  toggle sharing again.
- The loopback API on `127.0.0.1:6736` works the same whether this setting
  is on or off.
