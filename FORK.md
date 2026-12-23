# About this fork

This fork of [Pane](https://github.com/ItsJazii/pane) is run as a read-only usage monitor. Its changes fall into three groups: it never writes to other tools' credentials, it covers a few more providers and account setups, and it adds a reworked tray and a phone widget. The upstream README still describes the app; this file lists only what differs.

## Read-only credentials

Pane reads the login files that Codex, Claude and Cursor keep, but it never refreshes, rotates or rewrites them. Refreshing an OAuth token from a background poller can invalidate the copy the real client holds, which signs the user out of that tool. The refresh paths from upstream are still in the source, disconnected and marked `#[allow(dead_code)]` with the reason. When a token expires, signing in again in that tool fixes the card.

Antigravity is the one exception. It may refresh its Google access token, but the result goes only into Pane's own `antigravity-token.json`, and the client's login is never changed. The reasons and limits are in the comment above `refresh_google_token`.

The auto-updater is disabled, so a stock release can't replace a build that has these changes.

## Provider changes

- **Antigravity 2.x.** Pane reads the quota windows from the running Antigravity hub. It finds the hub by matching a loopback listener to the installed language server and its session record. Session records are never logged or copied, and the session header is sent only to that local port. With Antigravity closed, Pane reads `GET https://aicode.googleapis.com/v1alpha/remote:getUserQuotaSummary` with the existing Google login. A good result is reused for three minutes. If that call fails, Pane falls back to the older Cloud Code summary and per-model quota, which can leave Gemini out. Disabled windows show as Inactive. Buckets Pane doesn't recognise appear under their group and window names. Offline coverage: `cargo test --lib antigravity`. The fixtures come from real responses with identifiers removed.
- **Several Codex logins.** Extra Codex homes are checked newest-token-first before duplicate accounts are merged, so a fresh login replaces a stale one. When several logins share one sessions or archive folder, that folder is scanned once. Its trend and spend show as shared, and per-account capacity estimates are hidden because a shared log can't say which account did the work. Live limits still come from each account.
- **OpenRouter.** Shows the balance left. A rejected key waits 15 minutes before the next try, and saving a new key in Pane clears that wait.
- **Background polling.** The hidden tray keeps polling even if the webview never loads. Each poll checks when the last pass finished, so a manual refresh and a scheduled poll don't fetch twice.

## Tray

The 426 × 652 tray uses `src/rack.css` on top of the base styles. The navigation rail shows provider icons in card order and numbers repeated accounts. Click a percentage to switch the bars and pace markers between used and remaining. Click a reset time to switch between the exact time and a countdown. The spend chart cycles between cost, tokens and cost per million tokens.

## Forecasts

Upstream projects from the average since the last reset, so one busy evening can predict an empty quota for days. This fork keeps five days of readings in `%APPDATA%\Pane\usage_history.json` and measures the pace over the last 6 hours, 24 hours and 3 days (`src-tauri/src/pace.rs`). **Settings → Forecast from** picks one, or the old average.

**Smart**, the default, uses 3 days, 24 hours or 6 hours depending on how far off the reset is. An account with no usage in the last six hours shows as idle. Five-hour windows use the last hour. Usage before a reset still counts towards the pace. Until there is enough history, the average is used and marked `(avg)`.

The "Will Run Out" and "Cutting It Close" notifications wait while the recent pace says the quota will last. The phone widget gets the same rates from the API.

Claude config folders signed in to the same account as `~/.claude` count towards that card's spend and weekly capacity. Local logs are also scanned every 30 minutes while the tray is hidden.

## Network access and phone widget

**Settings → Share usage on local network** is off by default. When on, Pane serves the same read-only usage JSON on a second port (6737 by default) and requires a bearer token. See [docs/local-http-api.md](docs/local-http-api.md). [`phone/`](phone/README.md) has an Android home-screen widget that reads it.

## Building

```sh
npm ci --ignore-scripts
npm run build                      # writes dist/, which the release build embeds
cd src-tauri && cargo build --release
```

Build with the default `custom-protocol` feature so the interface is embedded. Run `cargo test --lib` for the offline suite. Ignored tests such as `live_probe` call real services with whatever logins are present.
