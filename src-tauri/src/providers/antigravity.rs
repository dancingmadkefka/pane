//! Antigravity (Google's AI IDE). Mirrors the Mac app's three-step strategy:
//! 1. Talk to the IDE's local language server (found by scanning processes
//!    for `language_server*` / `agy` started with Antigravity flags).
//! 2. Fall back to Google's remote quota summary, then Cloud Code, with the OAuth token Antigravity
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

/// The last local endpoint that answered, tried before rediscovering so a
/// running IDE costs one loopback call per poll instead of a process scan.
static LAST_ENDPOINT: Mutex<Option<Endpoint>> = Mutex::new(None);

pub async fn snapshot() -> Snapshot {
    // Hub sessions change on every launch. Check before the legacy discovery
    // cooldown and cloud cache, and never cache the hub credential or port.
    if let Ok(Some(hub)) = tauri::async_runtime::spawn_blocking(discover_hub).await {
        if let Some(snap) = try_endpoint(&hub).await {
            return snap;
        }
    }
    let cached = LAST_ENDPOINT.lock().ok().and_then(|g| g.clone());
    if let Some(ep) = cached {
        if let Some(snap) = try_endpoint(&ep).await {
            return snap;
        }
        if let Ok(mut g) = LAST_ENDPOINT.lock() {
            *g = None;
        }
    }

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

fn loopback_listeners(netstat: &str) -> impl Iterator<Item = (u16, u32)> + '_ {
    netstat.lines().filter_map(|line| {
        let mut fields = line.split_whitespace();
        if fields.next()? != "TCP" {
            return None;
        }
        let port = fields.next()?.strip_prefix("127.0.0.1:")?.parse().ok()?;
        fields.next()?;
        if fields.next()? != "LISTENING" {
            return None;
        }
        Some((port, fields.next()?.parse().ok()?))
    })
}

fn is_antigravity_hub(pid: u32) -> bool {
    use windows::Win32::Foundation::CloseHandle;
    use windows::Win32::System::Threading::{
        OpenProcess, QueryFullProcessImageNameW, PROCESS_NAME_WIN32,
        PROCESS_QUERY_LIMITED_INFORMATION,
    };
    let mut path = [0u16; 1024];
    let mut len = path.len() as u32;
    // SAFETY: the handle is owned here, the buffer holds len UTF-16 units,
    // and the query finishes before the handle is closed.
    unsafe {
        let Ok(handle) = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid) else {
            return false;
        };
        let result = QueryFullProcessImageNameW(
            handle, PROCESS_NAME_WIN32, windows_core::PWSTR(path.as_mut_ptr()), &mut len,
        );
        let _ = CloseHandle(handle);
        if result.is_err() {
            return false;
        }
    }
    let Some(local) = dirs::data_local_dir() else { return false };
    let expected = local.join(r"Programs\Antigravity\resources\bin\language_server.exe");
    String::from_utf16_lossy(&path[..len as usize]).eq_ignore_ascii_case(&expected.to_string_lossy())
}

fn hub_endpoint(record: &Value, port: u16, pid: u32) -> Option<Endpoint> {
    if port == 0 || pid == 0 || record.get("pid")?.as_u64()? != u64::from(pid)
        || record.get("httpPort")?.as_u64()? != u64::from(port)
    {
        return None;
    }
    let csrf = record.get("csrfToken")?.as_str()?.trim();
    if csrf.is_empty() {
        return None;
    }
    Some(Endpoint { scheme: "http", port, csrf: csrf.to_owned() })
}

fn discover_hub() -> Option<Endpoint> {
    // Antigravity leaves old hub_<httpPort>.json files behind. Start from
    // live listeners and require the exact owner, port and executable.
    let dir = dirs::home_dir()?.join(".gemini/antigravity/daemon");
    if !dir.is_dir() {
        return None;
    }
    let netstat = run_hidden("netstat", &["-ano", "-p", "TCP"])?;
    let candidates = loopback_listeners(&netstat).filter_map(|(port, pid)| {
        let path = dir.join(format!("hub_{port}.json"));
        let meta = path.metadata().ok()?;
        if !meta.is_file() || meta.len() > 16384 || !is_antigravity_hub(pid) {
            return None;
        }
        let record: Value = serde_json::from_slice(&std::fs::read(path).ok()?).ok()?;
        Some((meta.modified().ok()?, hub_endpoint(&record, port, pid)?))
    });
    candidates.max_by_key(|(modified, _)| *modified).map(|(_, endpoint)| endpoint)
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
        let name = p.get("Name").and_then(Value::as_str).unwrap_or("").to_lowercase();

        // Retain the older agy and command-line discovery paths.
        let is_agy = name.starts_with("agy");

        // Only Antigravity's own language server — Windsurf ships the same
        // binary with a different --ide_name.
        let ide_name = flag_value(&tokens, "--ide_name")
            .or_else(|| flag_value(&tokens, "--override_ide_name"))
            .unwrap_or_default()
            .to_lowercase();
        let app_data = flag_value(&tokens, "--app_data_dir").unwrap_or_default().to_lowercase();
        let is_antigravity = is_agy
            || ide_name == "antigravity"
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
            .filter(|line| line.contains("LISTENING") && line.split_whitespace().last().and_then(|s| s.parse::<u32>().ok()) == Some(pid))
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

        if (csrf_token.is_empty() && !is_agy) || (ports.is_empty() && extension_port.is_none()) {
            continue;
        }
        found.push(LanguageServer { ports, extension_port, csrf_token });
    }
    // agy first: its summary carries both quota groups.
    found.sort_by_key(|s| !s.csrf_token.is_empty());
    found
}

// ---------------------------------------------------------------------------
// Language-server RPC
// ---------------------------------------------------------------------------

/// The LS uses a self-signed cert on loopback; this client is only ever
/// pointed at 127.0.0.1. A legit server never redirects (a redirect would
/// carry the csrf header cross-origin) and plaintext loopback must never
/// ride a proxy.
fn ls_client() -> Option<reqwest::Client> {
    reqwest::Client::builder()
        .danger_accept_invalid_certs(true)
        .redirect(reqwest::redirect::Policy::none())
        .no_proxy()
        .timeout(Duration::from_secs(10))
        .build()
        .ok()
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
    let mut req = ls_client()?
        .post(&url)
        .header("Content-Type", "application/json")
        .header("Connect-Protocol-Version", "1");
    if !csrf.is_empty() {
        req = req.header("x-codeium-csrf-token", csrf);
    }
    let resp = req.json(&body).send().await.ok()?;
    if !resp.status().is_success() {
        return None;
    }
    resp.json::<Value>().await.ok()
}

#[derive(Clone)]
struct Endpoint {
    scheme: &'static str,
    port: u16,
    csrf: String,
}

async fn try_language_server(server: &LanguageServer) -> Option<Snapshot> {
    let mut attempts: Vec<Endpoint> = Vec::new();
    for scheme in ["https", "http"] {
        for port in &server.ports {
            attempts.push(Endpoint { scheme, port: *port, csrf: server.csrf_token.clone() });
        }
    }
    if let Some(ext) = server.extension_port {
        attempts.push(Endpoint { scheme: "http", port: ext, csrf: server.csrf_token.clone() });
    }

    for ep in attempts {
        if let Some(snap) = try_endpoint(&ep).await {
            if let Ok(mut g) = LAST_ENDPOINT.lock() {
                *g = Some(ep);
            }
            return Some(snap);
        }
    }
    None
}

async fn try_endpoint(ep: &Endpoint) -> Option<Snapshot> {
    let (scheme, port, csrf) = (ep.scheme, ep.port, ep.csrf.as_str());
    // Authoritative endpoint first: merged pools + weekly windows.
    if let Some(doc) = ls_call(scheme, port, csrf, "RetrieveUserQuotaSummary").await {
        let payload = doc.get("response").unwrap_or(&doc);
        let mut metrics = parse_quota_buckets(payload);
        if !metrics.is_empty() {
            let status = ls_call(scheme, port, csrf, "GetUserStatus").await;
            // Some servers list only the Claude/GPT group; Gemini
            // allowances then come from the per-model configs.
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
    // Legacy: per-model configs pooled into Gemini/Claude.
    if let Some(doc) = ls_call(scheme, port, csrf, "GetUserStatus").await {
        let metrics = parse_model_configs(&doc);
        if !metrics.is_empty() {
            let plan = extract_plan(&doc);
            return Some(Snapshot::ok(ID, NAME, plan, metrics));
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

// Google's remote Antigravity summary wraps the same response as the hub.
// The older Cloud Code summary can omit both Gemini windows.
fn remote_summary(doc: &Value) -> Option<Vec<Metric>> {
    let payload = doc.pointer("/summary/response")?;
    let rows = parse_quota_buckets(payload);
    rows.iter().any(|row| row.label == "Gemini Weekly").then_some(rows)
}

async fn remote_quota(access_token: &str) -> Option<Vec<Metric>> {
    let mut resp = super::http_no_redirect()
        .get("https://aicode.googleapis.com/v1alpha/remote:getUserQuotaSummary")
        .bearer_auth(access_token)
        .header("Accept", "application/json")
        .header("User-Agent", "antigravity")
        .timeout(Duration::from_secs(6))
        .send().await.ok()?
        .error_for_status().ok()?;
    let body = super::read_body_bounded(&mut resp, 1024 * 1024, "Antigravity quota").await.ok()?;
    let doc: Value = serde_json::from_slice(&body).ok()?;
    remote_summary(&doc)
}

async fn cloud_snapshot(access_token: &str) -> Result<CloudRead, bool> {
    // A failure of the optional remote API alone must never trigger token refresh.
    let metrics = if let Some(rows) = remote_quota(access_token).await {
        rows
    } else if let Some(doc) = cloud_call(access_token, "/v1internal:retrieveUserQuotaSummary").await? {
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
        metrics
    } else {
        return Ok(CloudRead::NoData);
    };
    let plan = match cloud_call(access_token, "/v1internal:loadCodeAssist").await {
        Ok(Some(d)) => d
            .get("paidTier")
            .or_else(|| d.get("currentTier"))
            .and_then(|t| t.get("name"))
            .and_then(Value::as_str)
            .map(format_plan),
        _ => None,
    };
    Ok(CloudRead::Snap(Snapshot::ok(ID, NAME, plan, metrics)))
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
        // Same groups and order as Antigravity's own usage panel.
        "gemini-weekly" => Some(("Gemini Weekly", ONE_WEEK_MS, 0)),
        "gemini-5h" => Some(("Gemini 5h", FIVE_HOURS_MS, 1)),
        "3p-weekly" => Some(("Claude & GPT Weekly", ONE_WEEK_MS, 2)),
        "3p-5h" => Some(("Claude & GPT 5h", FIVE_HOURS_MS, 3)),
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
            // A disabled 5h bucket can report 100% remaining while the
            // weekly limit blocks all use. Never present it as available.
            if bucket.get("disabled").and_then(Value::as_bool) == Some(true) {
                rows.push((order, Metric::text(&label, "Inactive".into())));
                continue;
            }
            // The label already names the group.
            rows.push((
                order,
                Metric::progress(&label, used, None).with_reset(resets_at, period_ms),
            ));
        }
    }
    rows.sort_by_key(|(order, _)| *order);
    rows.into_iter().map(|(_, m)| m).collect()
}

/// Legacy shape: per-model quotas pooled into Gemini and Claude & GPT 5 h
/// rows, keeping each pool's worst remaining fraction.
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
    for (idx, label) in [(0, "Gemini 5h"), (1, "Claude & GPT 5h")] {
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
    metrics.iter().any(|m| m.label.starts_with("Gemini"))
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
/// "Gemini 5h" row (the per-model quota resets with the 5 h window; the
/// weekly figure is only in the IDE's summary). If readings differ, each
/// distinct model gets its own row.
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
        return vec![row("Gemini 5h", Some(detail), first)];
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

/// Gemini rows lead, matching Antigravity's panel.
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
    // Antigravity 2.38 `agy` host, captured 2026-12-06; same shape as the panel.
    const AGY_SUMMARY: &str = include_str!("../../tests/fixtures/antigravity/agy_quota_summary.json");

    #[test]
    fn remote_quota_unwraps_hub_response_and_rejects_missing_weekly_data() {
        let hub: Value = serde_json::from_str(AGY_SUMMARY).unwrap();
        let remote = json!({"summary":hub});
        let rows = remote_summary(&remote).unwrap();
        assert_eq!(rows.len(), 4);
        assert_eq!(rows[0].label, "Gemini Weekly");
        assert_eq!(rows[0].period_ms, Some(ONE_WEEK_MS));
        assert_eq!(rows[1].label, "Gemini 5h");
        assert!(remote_summary(&json!({"summary":{}})).is_none());
        let third_party: Value = serde_json::from_str(SUMMARY).unwrap();
        assert!(remote_summary(&json!({"summary":{"response":third_party}})).is_none());
    }

    #[test]
    #[ignore]
    fn live_cloud_quota_without_local_discovery() {
        let CloudResult::Ok(snap) = tauri::async_runtime::block_on(try_cloud()) else {
            panic!("No live Antigravity cloud snapshot");
        };
        for label in ["Gemini Weekly", "Gemini 5h", "Claude & GPT Weekly", "Claude & GPT 5h"] {
            assert!(snap.metrics.iter().any(|m| m.label == label), "Missing {label}");
        }
    }

    #[test]
    fn hub_requires_matching_live_loopback_owner_and_session() {
        let lines = "TCP 127.0.0.1:3456 0.0.0.0:0 LISTENING 1234\n\
                     TCP 0.0.0.0:3456 0.0.0.0:0 LISTENING 234\n\
                     TCP 127.0.0.1:1234 127.0.0.1:3456 ESTABLISHED 234";
        assert_eq!(loopback_listeners(lines).collect::<Vec<_>>(), [(3456, 1234)]);
        let mut record = json!({"pid":1234,"httpPort":3456,"csrfToken":"test"});
        assert!(hub_endpoint(&record, 3456, 1234).is_some());
        assert!(hub_endpoint(&record, 3456, 234).is_none());
        assert!(hub_endpoint(&record, 4567, 1234).is_none());
        record["csrfToken"] = json!("");
        assert!(hub_endpoint(&record, 3456, 1234).is_none());
    }

    #[test]
    fn exhausted_week_does_not_advertise_an_available_five_hour_window() {
        let doc = json!({"groups":[{"buckets":[
            {"bucketId":"gemini-weekly","remainingFraction":0,"resetTime":"2026-12-13T02:32:52Z"},
            {"bucketId":"gemini-5h","remainingFraction":1,"disabled":true}
        ]}]});
        let rows = parse_quota_buckets(&doc);
        assert_eq!(rows[0].used_percent, Some(100.0));
        assert!(rows[0].resets_at.is_some());
        assert_eq!(rows[1].label, "Gemini 5h");
        assert_eq!(rows[1].value.as_deref(), Some("Inactive"));
        assert!(rows[1].used_percent.is_none());
    }

    #[test]
    fn real_summary_gives_claude_rows_with_pool_name() {
        let doc: Value = serde_json::from_str(SUMMARY).unwrap();
        let rows = parse_quota_buckets(&doc);
        let labels: Vec<&str> = rows.iter().map(|m| m.label.as_str()).collect();
        assert_eq!(labels, ["Claude & GPT Weekly", "Claude & GPT 5h"]);
        assert_eq!(rows[0].period_ms, Some(ONE_WEEK_MS));
        assert_eq!(rows[1].period_ms, Some(FIVE_HOURS_MS));
    }

    #[test]
    fn agy_summary_matches_antigravity_panel() {
        let doc: Value = serde_json::from_str(AGY_SUMMARY).unwrap();
        let rows = parse_quota_buckets(doc.get("response").unwrap());
        let labels: Vec<&str> = rows.iter().map(|m| m.label.as_str()).collect();
        assert_eq!(labels, ["Gemini Weekly", "Gemini 5h", "Claude & GPT Weekly", "Claude & GPT 5h"]);
        assert!(has_gemini_row(&rows));
        // Fixture holds 85 % / 92 % / 50 % / 100 % left.
        let left: Vec<i64> =
            rows.iter().map(|m| (100.0 - m.used_percent.unwrap()).round() as i64).collect();
        assert_eq!(left, [85, 92, 50, 100]);
        assert_eq!(rows[0].period_ms, Some(ONE_WEEK_MS));
        assert!(rows[0].resets_at.is_some());
        assert!(rows[3].resets_at.is_none());
    }

    #[test]
    fn real_models_collapse_to_one_gemini_row() {
        let doc: Value = serde_json::from_str(MODELS).unwrap();
        let rows = gemini_rows(&available_model_entries(&doc));
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].label, "Gemini 5h");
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
        assert_eq!(rows[0].label, "Gemini 5h");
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
