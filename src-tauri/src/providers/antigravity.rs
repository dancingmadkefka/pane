//! Antigravity (Google's AI IDE). Mirrors the Mac app's three-step strategy:
//! 1. Talk to the IDE's local language server (found by scanning processes
//!    for `language_server*` / `agy` started with Antigravity flags).
//! 2. Fall back to Google's Cloud Code API with the OAuth token Antigravity
//!    keeps in Windows Credential Manager (`gemini:antigravity`).
//! 3. Report honestly when neither works.

use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::Mutex;
use std::time::Duration;

use serde_json::{json, Value};

use super::{Metric, Snapshot};

const ID: &str = "antigravity";
const NAME: &str = "Antigravity";

const LS_SERVICE: &str = "exa.language_server_pb.LanguageServerService";
const CLOUD_BASES: [&str; 2] = [
    "https://daily-cloudcode-pa.googleapis.com",
    "https://cloudcode-pa.googleapis.com",
];
// Installed-app OAuth client — intentionally public, same values the IDE ships.
const GOOGLE_CLIENT_ID: &str =
    "1071006060591-tmhssin2h21lcre235vtolojh4g403ep.apps.googleusercontent.com";
const GOOGLE_CLIENT_SECRET: &str = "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";

/// Process discovery spawns PowerShell and netstat. When no Antigravity IDE
/// server was found, skip the scan for a while instead of repeating it on
/// every poll; the cloud path returns the same numbers meanwhile.
static NO_SERVER_UNTIL_MS: AtomicI64 = AtomicI64::new(0);
const NO_SERVER_TTL_MS: i64 = 5 * 60 * 1000;

/// Quotas move slowly (5 h and weekly windows), so a successful cloud read
/// is reused for a few minutes instead of calling Google every poll.
static CLOUD_CACHE: Mutex<Option<(i64, Snapshot)>> = Mutex::new(None);
const CLOUD_TTL_MS: i64 = 3 * 60 * 1000;

pub async fn snapshot() -> Snapshot {
    let servers = if now_ms() < NO_SERVER_UNTIL_MS.load(Ordering::Relaxed) {
        Vec::new()
    } else {
        // Process discovery + netstat are blocking child-process calls.
        let found = tauri::async_runtime::spawn_blocking(discover_language_servers)
            .await
            .unwrap_or_default();
        if found.is_empty() {
            NO_SERVER_UNTIL_MS.store(now_ms() + NO_SERVER_TTL_MS, Ordering::Relaxed);
        }
        found
    };

    for server in &servers {
        if let Some(snap) = try_language_server(server).await {
            return snap;
        }
    }

    if let Some((at, snap)) = CLOUD_CACHE.lock().ok().and_then(|g| g.clone()) {
        if now_ms() - at < CLOUD_TTL_MS {
            return snap;
        }
    }

    match try_cloud().await {
        CloudResult::Ok(snap) => {
            if let Ok(mut guard) = CLOUD_CACHE.lock() {
                *guard = Some((now_ms(), snap.clone()));
            }
            snap
        }
        CloudResult::SchemaChanged => Snapshot::error(
            ID,
            NAME,
            "Antigravity quota format changed; Pane could not read any limits.".into(),
        ),
        CloudResult::AuthExpired => Snapshot::error(
            ID,
            NAME,
            "Antigravity sign-in expired. Open Antigravity to refresh it.".into(),
        ),
        CloudResult::Unavailable => Snapshot::error(
            ID,
            NAME,
            "Antigravity usage is temporarily unavailable. Try again shortly.".into(),
        ),
        CloudResult::NoCredentials => {
            if installed() {
                Snapshot::no_credentials(ID, NAME, "Start Antigravity once and try again.")
            } else {
                Snapshot::no_credentials(ID, NAME, "Antigravity not found on this PC.")
            }
        }
    }
}

fn installed() -> bool {
    let mut candidates = Vec::new();
    if let Ok(appdata) = std::env::var("APPDATA") {
        candidates.push(std::path::PathBuf::from(appdata).join("Antigravity"));
    }
    if let Ok(local) = std::env::var("LOCALAPPDATA") {
        candidates.push(std::path::PathBuf::from(local).join("Programs").join("Antigravity"));
    }
    if let Some(home) = dirs::home_dir() {
        candidates.push(home.join(".antigravity"));
    }
    candidates.iter().any(|p| p.exists())
}

// ---------------------------------------------------------------------------
// Language-server discovery
// ---------------------------------------------------------------------------

struct LanguageServer {
    ports: Vec<u16>,
    extension_port: Option<u16>,
    csrf_token: String,
}

/// Runs a console command without flashing a window.
fn run_hidden(program: &str, args: &[&str]) -> Option<String> {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    let out = std::process::Command::new(program)
        .args(args)
        .creation_flags(CREATE_NO_WINDOW)
        .output()
        .ok()?;
    Some(String::from_utf8_lossy(&out.stdout).into_owned())
}

/// `--flag value` or `--flag=value` from a whitespace-tokenized command line.
fn flag_value(tokens: &[&str], flag: &str) -> Option<String> {
    for (i, t) in tokens.iter().enumerate() {
        if let Some(v) = t.strip_prefix(&format!("{flag}=")) {
            return Some(v.trim_matches('"').to_string());
        }
        if *t == flag {
            return tokens.get(i + 1).map(|v| v.trim_matches('"').to_string());
        }
    }
    None
}

fn discover_language_servers() -> Vec<LanguageServer> {
    let script = "Get-CimInstance Win32_Process | Where-Object { $_.Name -match '^(language_server|agy)' } | Select-Object ProcessId, Name, CommandLine | ConvertTo-Json -Compress";
    let raw = match run_hidden("powershell", &["-NoProfile", "-NonInteractive", "-Command", script])
    {
        Some(r) if !r.trim().is_empty() => r,
        _ => return Vec::new(),
    };
    let parsed: Value = match serde_json::from_str(raw.trim()) {
        Ok(v) => v,
        Err(_) => return Vec::new(),
    };
    let procs: Vec<Value> = match parsed {
        Value::Array(a) => a,
        obj @ Value::Object(_) => vec![obj],
        _ => Vec::new(),
    };

    // netstat once, shared across processes: pid -> listening loopback ports.
    let netstat = run_hidden("netstat", &["-ano", "-p", "TCP"]).unwrap_or_default();

    let mut found = Vec::new();
    for p in procs {
        let cmdline = p.get("CommandLine").and_then(Value::as_str).unwrap_or("");
        let pid = p.get("ProcessId").and_then(Value::as_u64).unwrap_or(0) as u32;
        if cmdline.is_empty() || pid == 0 {
            continue;
        }
        let tokens: Vec<&str> = cmdline.split_whitespace().collect();

        // Only Antigravity's own language server — Windsurf ships the same
        // binary with a different --ide_name.
        let ide_name = flag_value(&tokens, "--ide_name")
            .or_else(|| flag_value(&tokens, "--override_ide_name"))
            .unwrap_or_default()
            .to_lowercase();
        let app_data = flag_value(&tokens, "--app_data_dir").unwrap_or_default().to_lowercase();
        let is_antigravity = ide_name == "antigravity"
            || ide_name == "antigravity-ide"
            || app_data.contains("antigravity");
        if !is_antigravity {
            continue;
        }

        let csrf_token = flag_value(&tokens, "--csrf_token").unwrap_or_default();
        let extension_port = flag_value(&tokens, "--extension_server_port")
            .and_then(|v| v.parse::<u16>().ok());

        let mut ports: Vec<u16> = netstat
            .lines()
            .filter(|line| line.contains("LISTENING") && line.trim().ends_with(&pid.to_string()))
            .filter_map(|line| {
                let local = line.split_whitespace().nth(1)?;
                let (addr, port) = local.rsplit_once(':')?;
                if addr == "127.0.0.1" || addr == "0.0.0.0" {
                    port.parse::<u16>().ok()
                } else {
                    None
                }
            })
            .collect();
        ports.sort_unstable();
        ports.dedup();

        if csrf_token.is_empty() || (ports.is_empty() && extension_port.is_none()) {
            continue;
        }
        found.push(LanguageServer { ports, extension_port, csrf_token });
    }
    found
}

// ---------------------------------------------------------------------------
// Language-server RPC
// ---------------------------------------------------------------------------

/// The LS uses a self-signed cert on loopback; this client is only ever
/// pointed at 127.0.0.1. A legit server never redirects (a redirect would
/// carry the csrf header cross-origin) and plaintext loopback must never
/// ride a proxy.
fn ls_client() -> reqwest::Client {
    reqwest::Client::builder()
        .danger_accept_invalid_certs(true)
        .redirect(reqwest::redirect::Policy::none())
        .no_proxy()
        .timeout(Duration::from_secs(10))
        .build()
        .unwrap_or_else(|_| super::http())
}

async fn ls_call(scheme: &str, port: u16, csrf: &str, method: &str) -> Option<Value> {
    let url = format!("{scheme}://127.0.0.1:{port}/{LS_SERVICE}/{method}");
    let body = json!({
        "metadata": {
            "ideName": "antigravity",
            "extensionName": "antigravity",
            "ideVersion": "unknown",
            "locale": "en",
        }
    });
    let resp = ls_client()
        .post(&url)
        .header("Content-Type", "application/json")
        .header("Connect-Protocol-Version", "1")
        .header("x-codeium-csrf-token", csrf)
        .json(&body)
        .send()
        .await
        .ok()?;
    if !resp.status().is_success() {
        return None;
    }
    resp.json::<Value>().await.ok()
}

async fn try_language_server(server: &LanguageServer) -> Option<Snapshot> {
    let mut attempts: Vec<(String, u16)> = Vec::new();
    for scheme in ["https", "http"] {
        for port in &server.ports {
            attempts.push((scheme.to_string(), *port));
        }
    }
    if let Some(ext) = server.extension_port {
        attempts.push(("http".into(), ext));
    }

    for (scheme, port) in attempts {
        // Authoritative endpoint first: merged pools + weekly windows.
        if let Some(doc) =
            ls_call(&scheme, port, &server.csrf_token, "RetrieveUserQuotaSummary").await
        {
            let payload = doc.get("response").unwrap_or(&doc);
            let mut metrics = parse_quota_buckets(payload);
            if !metrics.is_empty() {
                let status = ls_call(&scheme, port, &server.csrf_token, "GetUserStatus").await;
                // The summary now lists only the Claude/GPT group; Gemini
                // allowances live in the per-model configs.
                if !has_gemini_row(&metrics) {
                    if let Some(doc) = &status {
                        let entries = model_config_entries(doc);
                        metrics = with_gemini_rows(metrics, gemini_rows(&entries));
                    }
                }
                let plan = status.as_ref().and_then(extract_plan);
                return Some(Snapshot::ok(ID, NAME, plan, metrics));
            }
        }
        // Legacy: per-model configs pooled into Session/Claude.
        if let Some(doc) = ls_call(&scheme, port, &server.csrf_token, "GetUserStatus").await {
            let metrics = parse_model_configs(&doc);
            if !metrics.is_empty() {
                let plan = extract_plan(&doc);
                return Some(Snapshot::ok(ID, NAME, plan, metrics));
            }
        }
    }
    None
}

// ---------------------------------------------------------------------------
// Cloud Code fallback (works while the IDE is closed)
// ---------------------------------------------------------------------------

enum CloudResult {
    Ok(Snapshot),
    SchemaChanged,
    AuthExpired,
    Unavailable,
    NoCredentials,
}

struct StoredToken {
    access_token: String,
    refresh_token: Option<String>,
    expires_at_ms: Option<i64>,
}

/// Antigravity stores its Google OAuth token via go-keyring:
/// `go-keyring-base64:<base64 of {"token":{access_token,refresh_token,expiry}}>`.
fn load_stored_token() -> Option<StoredToken> {
    let json_text = super::credential_string("gemini:antigravity")?;
    let doc: Value = serde_json::from_str(json_text.trim()).ok()?;
    let token = doc.get("token").unwrap_or(&doc);
    let access = token.get("access_token").and_then(Value::as_str)?.to_string();
    let refresh = token.get("refresh_token").and_then(Value::as_str).map(str::to_string);
    let expires_at_ms = token
        .get("expiry")
        .and_then(Value::as_str)
        .and_then(|s| chrono::DateTime::parse_from_rfc3339(s).ok())
        .map(|d| d.timestamp_millis());
    Some(StoredToken { access_token: access, refresh_token: refresh, expires_at_ms })
}

fn cached_token_path() -> std::path::PathBuf {
    super::config_dir().join("antigravity-token.json")
}

fn load_cached_refresh() -> Option<(String, i64)> {
    let doc: Value =
        serde_json::from_str(&std::fs::read_to_string(cached_token_path()).ok()?).ok()?;
    Some((
        doc.get("accessToken")?.as_str()?.to_string(),
        doc.get("expiresAtMs")?.as_i64()?,
    ))
}

fn save_cached_refresh(access_token: &str, expires_at_ms: i64) {
    let _ = std::fs::create_dir_all(super::config_dir());
    let _ = std::fs::write(
        cached_token_path(),
        json!({ "accessToken": access_token, "expiresAtMs": expires_at_ms }).to_string(),
    );
}

fn now_ms() -> i64 {
    chrono::Utc::now().timestamp_millis()
}

enum Refresh {
    Refreshed(String, i64),
    AuthFailed,
    Unavailable,
}

/// Deliberate exception to Pane's "never refresh another client's
/// credentials" rule, kept because Antigravity's access token lasts only an
/// hour and the IDE is rarely open. It is safe here because (a) Google's
/// refresh grant does not rotate the refresh token, so the IDE's stored login
/// keeps working; (b) the new access token goes only to Pane's own
/// `antigravity-token.json`, never back into Credential Manager; and (c) any
/// `refresh_token` in the response is ignored. Do not change (b) or (c).
async fn refresh_google_token(refresh_token: &str) -> Refresh {
    let form = [
        ("client_id", GOOGLE_CLIENT_ID),
        ("client_secret", GOOGLE_CLIENT_SECRET),
        ("refresh_token", refresh_token),
        ("grant_type", "refresh_token"),
    ];
    let resp = match super::http()
        .post("https://oauth2.googleapis.com/token")
        .form(&form)
        .send()
        .await
    {
        Ok(r) => r,
        Err(_) => return Refresh::Unavailable,
    };
    let status = resp.status();
    if status.is_success() {
        if let Ok(doc) = resp.json::<Value>().await {
            if let Some(access) = doc.get("access_token").and_then(Value::as_str) {
                let expires_in = doc.get("expires_in").and_then(Value::as_i64).unwrap_or(3600);
                return Refresh::Refreshed(access.to_string(), now_ms() + expires_in * 1000);
            }
        }
        Refresh::Unavailable
    } else if status.as_u16() == 408 || status.as_u16() == 429 {
        Refresh::Unavailable
    } else if status.is_client_error() {
        Refresh::AuthFailed
    } else {
        Refresh::Unavailable
    }
}

async fn cloud_call(access_token: &str, path: &str) -> Result<Option<Value>, bool> {
    // Ok(Some(doc)) = 2xx; Ok(None) = non-auth failure; Err(true) = 401/403.
    for base in CLOUD_BASES {
        let resp = super::http()
            .post(format!("{base}{path}"))
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .header("Authorization", format!("Bearer {access_token}"))
            .header("User-Agent", "antigravity")
            .json(&json!({}))
            .send()
            .await;
        match resp {
            Ok(r) if r.status().is_success() => return Ok(r.json::<Value>().await.ok()),
            Ok(r) if matches!(r.status().as_u16(), 401 | 403) => return Err(true),
            _ => continue,
        }
    }
    Ok(None)
}

enum CloudRead {
    Snap(Snapshot),
    /// The response listed quota buckets but none could be read.
    SchemaChanged,
    NoData,
}

async fn cloud_snapshot(access_token: &str) -> Result<CloudRead, bool> {
    let doc = cloud_call(access_token, "/v1internal:retrieveUserQuotaSummary").await?;
    if let Some(doc) = doc {
        let mut metrics = parse_quota_buckets(&doc);
        if metrics.is_empty() {
            return Ok(if count_buckets(&doc) > 0 {
                CloudRead::SchemaChanged
            } else {
                CloudRead::NoData
            });
        }
        if !has_gemini_row(&metrics) {
            if let Ok(Some(models)) =
                cloud_call(access_token, "/v1internal:fetchAvailableModels").await
            {
                let entries = available_model_entries(&models);
                metrics = with_gemini_rows(metrics, gemini_rows(&entries));
            }
        }
        let plan = match cloud_call(access_token, "/v1internal:loadCodeAssist").await {
            Ok(Some(d)) => d
                .get("paidTier")
                .or_else(|| d.get("currentTier"))
                .and_then(|t| t.get("name"))
                .and_then(Value::as_str)
                .map(format_plan),
            _ => None,
        };
        return Ok(CloudRead::Snap(Snapshot::ok(ID, NAME, plan, metrics)));
    }
    Ok(CloudRead::NoData)
}

async fn try_cloud() -> CloudResult {
    let Some(stored) = load_stored_token() else {
        return CloudResult::NoCredentials;
    };

    // Freshest first: a still-valid cached refresh, then the stored token.
    let mut candidates: Vec<String> = Vec::new();
    if let Some((access, expires)) = load_cached_refresh() {
        if expires - now_ms() > 60_000 {
            candidates.push(access);
        }
    }
    let stored_valid = stored.expires_at_ms.map(|e| e - now_ms() > 60_000).unwrap_or(true);
    if stored_valid {
        candidates.push(stored.access_token.clone());
    }

    let mut auth_failed = false;
    for token in &candidates {
        match cloud_snapshot(token).await {
            Ok(CloudRead::Snap(snap)) => return CloudResult::Ok(snap),
            Ok(CloudRead::SchemaChanged) => return CloudResult::SchemaChanged,
            Ok(CloudRead::NoData) => return CloudResult::Unavailable,
            Err(_) => auth_failed = true,
        }
    }

    // Tokens rejected or expired — refresh and retry once.
    if auth_failed || !stored_valid || candidates.is_empty() {
        let Some(refresh_token) = stored.refresh_token else {
            return if auth_failed { CloudResult::AuthExpired } else { CloudResult::NoCredentials };
        };
        match refresh_google_token(&refresh_token).await {
            Refresh::Refreshed(access, expires_at) => {
                save_cached_refresh(&access, expires_at);
                match cloud_snapshot(&access).await {
                    Ok(CloudRead::Snap(snap)) => CloudResult::Ok(snap),
                    Ok(CloudRead::SchemaChanged) => CloudResult::SchemaChanged,
                    Ok(CloudRead::NoData) => CloudResult::Unavailable,
                    Err(_) => CloudResult::AuthExpired,
                }
            }
            Refresh::AuthFailed => CloudResult::AuthExpired,
            Refresh::Unavailable => CloudResult::Unavailable,
        }
    } else {
        CloudResult::Unavailable
    }
}

// ---------------------------------------------------------------------------
// Response parsing (shared by LS and Cloud Code shapes)
// ---------------------------------------------------------------------------

const FIVE_HOURS_MS: i64 = 5 * 60 * 60 * 1000;
const ONE_WEEK_MS: i64 = 7 * 24 * 60 * 60 * 1000;

fn bucket_label(bucket_id: &str) -> Option<(&'static str, i64, usize)> {
    // label, period, sort order. Known IDs keep short, stable labels.
    match bucket_id {
        "gemini-5h" => Some(("Session", FIVE_HOURS_MS, 0)),
        "gemini-weekly" => Some(("Weekly", ONE_WEEK_MS, 1)),
        "3p-5h" => Some(("Claude", FIVE_HOURS_MS, 2)),
        "3p-weekly" => Some(("Claude Weekly", ONE_WEEK_MS, 3)),
        _ => None,
    }
}

/// `"5h"`, `"weekly"`, `"24h"`, `"7d"`, `"daily"` -> window length.
fn window_period_ms(window: &str) -> Option<i64> {
    let w = window.trim().to_lowercase();
    match w.as_str() {
        "hourly" => return Some(3_600_000),
        "daily" => return Some(24 * 3_600_000),
        "weekly" => return Some(ONE_WEEK_MS),
        "monthly" => return Some(30 * 24 * 3_600_000),
        _ => {}
    }
    let (num, unit) = w.split_at(w.find(|c: char| !c.is_ascii_digit())?);
    let n: i64 = num.parse().ok()?;
    match unit {
        "h" => Some(n * 3_600_000),
        "d" => Some(n * 24 * 3_600_000),
        "w" => Some(n * ONE_WEEK_MS),
        _ => None,
    }
}

fn parse_iso_ms(v: Option<&Value>) -> Option<i64> {
    v.and_then(Value::as_str)
        .and_then(|s| chrono::DateTime::parse_from_rfc3339(s).ok())
        .map(|d| d.timestamp_millis())
}

/// How many buckets the response lists, readable or not.
fn count_buckets(doc: &Value) -> usize {
    doc.get("groups")
        .and_then(Value::as_array)
        .map(|groups| {
            groups
                .iter()
                .map(|g| g.get("buckets").and_then(Value::as_array).map_or(0, Vec::len))
                .sum()
        })
        .unwrap_or(0)
}

/// Every bucket with a usable `remainingFraction` becomes a row. Known IDs
/// get their fixed label; any other bucket is shown under its group's name
/// and window instead of being dropped, so a new pool appears on the card
/// the day Google adds it.
fn parse_quota_buckets(doc: &Value) -> Vec<Metric> {
    let mut rows: Vec<(usize, Metric)> = Vec::new();
    let mut seen: Vec<String> = Vec::new();
    let groups = doc.get("groups").and_then(Value::as_array).cloned().unwrap_or_default();
    for group in groups {
        let group_name = group.get("displayName").and_then(Value::as_str).unwrap_or("").trim();
        let buckets = group.get("buckets").and_then(Value::as_array).cloned().unwrap_or_default();
        for bucket in buckets {
            let Some(id) = bucket.get("bucketId").and_then(Value::as_str) else { continue };
            if seen.iter().any(|s| s == id) {
                continue;
            }
            let Some(remaining) = bucket.get("remainingFraction").and_then(Value::as_f64) else {
                continue;
            };
            if !remaining.is_finite() {
                continue;
            }
            let window = bucket.get("window").and_then(Value::as_str).unwrap_or("");
            let (label, period_ms, order) = match bucket_label(id) {
                Some((label, period, order)) => (label.to_string(), Some(period), order),
                None => {
                    let name = if group_name.is_empty() { id } else { group_name };
                    let label = if window.is_empty() {
                        name.to_string()
                    } else {
                        format!("{name} {window}")
                    };
                    (label, window_period_ms(window), 100 + rows.len())
                }
            };
            seen.push(id.to_string());
            let used = ((1.0 - remaining) * 100.0).clamp(0.0, 100.0);
            let resets_at = parse_iso_ms(bucket.get("resetTime"));
            // "Claude and GPT models" -> "Claude and GPT": the card's footer is narrow.
            let detail = (!group_name.is_empty())
                .then(|| group_name.trim_end_matches(" models").to_string());
            rows.push((
                order,
                Metric::progress(&label, used, detail).with_reset(resets_at, period_ms),
            ));
        }
    }
    rows.sort_by_key(|(order, _)| *order);
    rows.into_iter().map(|(_, m)| m).collect()
}

/// Legacy shape: per-model quotas pooled into "Session" (Gemini) and
/// "Claude" (everything else), keeping each pool's worst remaining fraction.
fn parse_model_configs(doc: &Value) -> Vec<Metric> {
    let configs = doc
        .pointer("/userStatus/cascadeModelConfigData/clientModelConfigs")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();
    let mut pools: [Option<(f64, Option<i64>)>; 2] = [None, None]; // [gemini, other]
    for cfg in configs {
        let label = cfg.get("label").and_then(Value::as_str).unwrap_or_default();
        let Some(remaining) = cfg.pointer("/quotaInfo/remainingFraction").and_then(Value::as_f64)
        else {
            continue;
        };
        let resets_at = parse_iso_ms(cfg.pointer("/quotaInfo/resetTime"));
        let idx = if label.to_lowercase().contains("gemini") { 0 } else { 1 };
        let worse = match pools[idx] {
            Some((existing, _)) => remaining < existing,
            None => true,
        };
        if worse {
            pools[idx] = Some((remaining, resets_at));
        }
    }
    let mut metrics = Vec::new();
    for (idx, label) in [(0, "Session"), (1, "Claude")] {
        if let Some((remaining, resets_at)) = pools[idx] {
            let used = ((1.0 - remaining) * 100.0).clamp(0.0, 100.0);
            metrics.push(
                Metric::progress(label, used, None).with_reset(resets_at, Some(FIVE_HOURS_MS)),
            );
        }
    }
    metrics
}

/// One model's quota reading: display name, remaining fraction, reset time.
struct ModelQuota {
    name: String,
    remaining: f64,
    resets_at: Option<i64>,
}

fn is_gemini(id_or_name: &str) -> bool {
    id_or_name.to_lowercase().contains("gemini")
}

fn has_gemini_row(metrics: &[Metric]) -> bool {
    metrics.iter().any(|m| m.label == "Session" || m.label.starts_with("Gemini"))
}

/// Cloud Code `fetchAvailableModels`: `{models: {id: {displayName, quotaInfo}}}`.
fn available_model_entries(doc: &Value) -> Vec<ModelQuota> {
    let Some(models) = doc.get("models").and_then(Value::as_object) else {
        return Vec::new();
    };
    let mut out = Vec::new();
    for (id, model) in models {
        let name = model.get("displayName").and_then(Value::as_str).unwrap_or(id);
        if !is_gemini(id) && !is_gemini(name) {
            continue;
        }
        let Some(remaining) = model.pointer("/quotaInfo/remainingFraction").and_then(Value::as_f64)
        else {
            continue;
        };
        out.push(ModelQuota {
            name: name.to_string(),
            remaining,
            resets_at: parse_iso_ms(model.pointer("/quotaInfo/resetTime")),
        });
    }
    out
}

/// Language-server `GetUserStatus` per-model configs (Gemini only).
fn model_config_entries(doc: &Value) -> Vec<ModelQuota> {
    let configs = doc
        .pointer("/userStatus/cascadeModelConfigData/clientModelConfigs")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();
    let mut out = Vec::new();
    for cfg in configs {
        let label = cfg.get("label").and_then(Value::as_str).unwrap_or_default();
        if !is_gemini(label) {
            continue;
        }
        let Some(remaining) = cfg.pointer("/quotaInfo/remainingFraction").and_then(Value::as_f64)
        else {
            continue;
        };
        out.push(ModelQuota {
            name: label.to_string(),
            remaining,
            resets_at: parse_iso_ms(cfg.pointer("/quotaInfo/resetTime")),
        });
    }
    out
}

/// Gemini models normally share one pool, so they collapse to a single
/// "Gemini" row. If readings differ, each distinct model gets its own row.
fn gemini_rows(entries: &[ModelQuota]) -> Vec<Metric> {
    let valid: Vec<&ModelQuota> = entries.iter().filter(|e| e.remaining.is_finite()).collect();
    let Some(first) = valid.first() else { return Vec::new() };
    let same_pool = valid
        .iter()
        .all(|e| (e.remaining - first.remaining).abs() < 1e-6 && e.resets_at == first.resets_at);
    let row = |label: &str, detail: Option<String>, e: &ModelQuota| {
        let used = ((1.0 - e.remaining) * 100.0).clamp(0.0, 100.0);
        Metric::progress(label, used, detail).with_reset(e.resets_at, Some(FIVE_HOURS_MS))
    };
    if same_pool {
        let detail = format!("{} models", valid.len());
        return vec![row("Gemini", Some(detail), first)];
    }
    let mut seen: Vec<&str> = Vec::new();
    let mut rows = Vec::new();
    for e in valid {
        if seen.contains(&e.name.as_str()) {
            continue;
        }
        seen.push(&e.name);
        rows.push(row(&e.name, None, e));
    }
    rows
}

/// Gemini rows lead, matching the old Session-first order.
fn with_gemini_rows(metrics: Vec<Metric>, mut gemini: Vec<Metric>) -> Vec<Metric> {
    gemini.extend(metrics);
    gemini
}

fn format_plan(raw: &str) -> String {
    let stripped = raw.trim().trim_start_matches("Google AI ").trim();
    for tier in ["Ultra", "Pro", "Free"] {
        if stripped.contains(tier) {
            return tier.to_string();
        }
    }
    stripped.to_string()
}

fn extract_plan(doc: &Value) -> Option<String> {
    let raw = doc
        .pointer("/userStatus/userTier/name")
        .or_else(|| doc.pointer("/userStatus/planStatus/planInfo/planName"))
        .and_then(Value::as_str)?;
    Some(format_plan(raw))
}

#[cfg(test)]
mod tests {
    use super::*;

    // Real responses captured 2026-11-23, with bulky/identifying fields removed.
    const SUMMARY: &str = include_str!("../../tests/fixtures/antigravity/retrieve_user_quota_summary.json");
    const MODELS: &str = include_str!("../../tests/fixtures/antigravity/fetch_available_models.json");

    #[test]
    fn real_summary_gives_claude_rows_with_pool_name() {
        let doc: Value = serde_json::from_str(SUMMARY).unwrap();
        let rows = parse_quota_buckets(&doc);
        let labels: Vec<&str> = rows.iter().map(|m| m.label.as_str()).collect();
        assert_eq!(labels, ["Claude", "Claude Weekly"]);
        assert_eq!(rows[0].period_ms, Some(FIVE_HOURS_MS));
        assert_eq!(rows[1].period_ms, Some(ONE_WEEK_MS));
        assert_eq!(rows[0].detail.as_deref(), Some("Claude and GPT"));
    }

    #[test]
    fn real_models_collapse_to_one_gemini_row() {
        let doc: Value = serde_json::from_str(MODELS).unwrap();
        let rows = gemini_rows(&available_model_entries(&doc));
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].label, "Gemini");
        assert!(rows[0].detail.as_deref().unwrap().ends_with(" models"));
        assert!(rows[0].resets_at.is_some());
    }

    #[test]
    fn unknown_bucket_is_shown_not_dropped() {
        let doc = json!({"groups": [{"displayName": "Imagen models", "buckets": [
            {"bucketId": "img-daily", "window": "daily", "remainingFraction": 0.4, "resetTime": "2026-11-24T00:00:00Z"}
        ]}]});
        let rows = parse_quota_buckets(&doc);
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].label, "Imagen models daily");
        assert_eq!(rows[0].period_ms, Some(24 * 3_600_000));
        assert!((rows[0].used_percent.unwrap() - 60.0).abs() < 1e-6);
    }

    #[test]
    fn unreadable_buckets_count_as_format_change() {
        let doc = json!({"groups": [{"buckets": [{"bucketId": "x", "usage": 3}]}]});
        assert!(parse_quota_buckets(&doc).is_empty());
        assert_eq!(count_buckets(&doc), 1);
        assert_eq!(count_buckets(&json!({})), 0);
    }

    #[test]
    fn window_names_parse() {
        assert_eq!(window_period_ms("5h"), Some(FIVE_HOURS_MS));
        assert_eq!(window_period_ms("weekly"), Some(ONE_WEEK_MS));
        assert_eq!(window_period_ms("7d"), Some(ONE_WEEK_MS));
        assert_eq!(window_period_ms("fortnightly"), None);
        assert_eq!(window_period_ms(""), None);
    }

    #[test]
    fn gemini_models_share_one_row() {
        let doc = json!({"models": {
            "gemini-3.1-flash-lite": {"displayName": "Gemini 3.1 Flash Lite", "quotaInfo": {"remainingFraction": 0.75, "resetTime": "2026-11-23T01:40:38Z"}},
            "gemini-3.5-flash-lite": {"displayName": "Gemini 3.5 Flash Lite", "quotaInfo": {"remainingFraction": 0.75, "resetTime": "2026-11-23T01:40:38Z"}},
            "claude-opus-5-5-medium": {"displayName": "Claude Opus 5.5", "quotaInfo": {"remainingFraction": 1.0}},
        }});
        let rows = gemini_rows(&available_model_entries(&doc));
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].label, "Gemini");
        assert!((rows[0].used_percent.unwrap() - 25.0).abs() < 1e-6);
    }

    #[test]
    fn differing_gemini_pools_get_own_rows() {
        let doc = json!({"models": {
            "gemini-a": {"displayName": "Gemini A", "quotaInfo": {"remainingFraction": 0.5}},
            "gemini-b": {"displayName": "Gemini B", "quotaInfo": {"remainingFraction": 0.9}},
        }});
        let labels: Vec<String> =
            gemini_rows(&available_model_entries(&doc)).into_iter().map(|m| m.label).collect();
        assert_eq!(labels.len(), 2);
    }

    /// Live probe against this machine's real credentials — run manually via
    /// `cargo test --lib antigravity -- --ignored --nocapture`. Prints field
    /// names and numbers only, never token values.
    #[test]
    #[ignore]
    fn live_probe() {
        let snap = tauri::async_runtime::block_on(super::snapshot());
        eprintln!(
            "antigravity: status={} plan={:?} error={:?} metrics={}",
            snap.status,
            snap.plan,
            snap.error,
            snap.metrics.len()
        );
        for m in &snap.metrics {
            eprintln!(
                "  {}: used={:?} resets_at={:?} period={:?}",
                m.label, m.used_percent, m.resets_at, m.period_ms
            );
        }
    }
}
