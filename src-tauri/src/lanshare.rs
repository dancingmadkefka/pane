//! Opt-in network share of the usage API, for a phone widget on the home
//! network or a VPN. Off by default. When on, a second listener on
//! 0.0.0.0:<port> serves ONLY `GET /v1/usage` and `GET /v1/usage/{id}` —
//! the same JSON as the loopback API — and every request must carry
//! `Authorization: Bearer <token>`. The token is 32 bytes from the OS RNG,
//! hex-encoded, kept in its own owner-only file next to config.json and
//! never logged. The loopback API (httpapi.rs) is untouched by this.

use std::net::{Ipv4Addr, SocketAddrV4, TcpListener, TcpStream};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock, RwLock};
use std::time::Duration;

use serde_json::{json, Value};

pub(crate) const DEFAULT_PORT: u16 = 6737;
/// The loopback API's port; the network listener may not share it.
const LOOPBACK_API_PORT: u16 = 6736;
const TOKEN_FILE: &str = "lan-share-token";
const TOKEN_BYTES: usize = 32;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct LanShareConfig {
    pub enabled: bool,
    pub port: u16,
}

impl Default for LanShareConfig {
    fn default() -> Self {
        Self { enabled: false, port: DEFAULT_PORT }
    }
}

pub(crate) fn valid_port(port: u64) -> bool {
    (1024..=65535).contains(&port) && port != u64::from(LOOPBACK_API_PORT)
}

/// Reads `cfg.lanShare`. Anything malformed means "off on the default
/// port" — the listener only ever starts on an explicit `enabled: true`.
pub(crate) fn config_from(cfg: &Value) -> LanShareConfig {
    let v = &cfg["lanShare"];
    let port = v["port"]
        .as_u64()
        .filter(|p| valid_port(*p))
        .map_or(DEFAULT_PORT, |p| p as u16);
    LanShareConfig { enabled: v["enabled"].as_bool() == Some(true), port }
}

/// Canonical stored shape for a `lanShare` patch value.
pub(crate) fn sanitize(v: &Value) -> Value {
    let c = config_from(&json!({ "lanShare": v }));
    json!({ "enabled": c.enabled, "port": c.port })
}

// ---------------------------------------------------------------------------
// Request handling (pure, unit-tested)
// ---------------------------------------------------------------------------

/// Constant-time equality for equal-length inputs. The length itself is
/// not secret (every token is 64 hex chars), so a length mismatch returns
/// early; the byte comparison never short-circuits.
pub(crate) fn ct_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (x, y) in a.iter().zip(b) {
        diff |= x ^ y;
    }
    std::hint::black_box(diff) == 0
}

fn authorized(authorization: Option<&str>, expected: Option<&str>) -> bool {
    let (Some(header), Some(expected)) = (authorization, expected) else {
        return false;
    };
    let header = header.trim();
    let Some((scheme, presented)) = header.split_once(' ') else {
        return false;
    };
    scheme.eq_ignore_ascii_case("bearer") && ct_eq(presented.trim().as_bytes(), expected.as_bytes())
}

/// Auth first, so an unauthenticated client learns nothing about routes.
/// Then an explicit allowlist: only the two usage routes reach
/// `httpapi::route`, so a future loopback-only route can never leak here.
pub(crate) fn handle(
    method: &tiny_http::Method,
    url: &str,
    authorization: Option<&str>,
    expected_token: Option<&str>,
) -> (u16, String) {
    if !authorized(authorization, expected_token) {
        return (401, json!({ "error": "unauthorized" }).to_string());
    }
    if *method != tiny_http::Method::Get {
        return (405, json!({ "error": "method_not_allowed" }).to_string());
    }
    let path = url.split('?').next().unwrap_or(url);
    if path == "/v1/usage" || path.starts_with("/v1/usage/") {
        crate::httpapi::route(method, path)
    } else {
        (404, json!({ "error": "not_found" }).to_string())
    }
}

// ---------------------------------------------------------------------------
// Token
// ---------------------------------------------------------------------------

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn new_token() -> Result<String, String> {
    let mut buf = [0u8; TOKEN_BYTES];
    getrandom::getrandom(&mut buf).map_err(|e| format!("OS random source failed: {e}"))?;
    Ok(hex(&buf))
}

fn well_formed(token: &str) -> bool {
    token.len() == TOKEN_BYTES * 2 && token.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

// ---------------------------------------------------------------------------
// Listener lifecycle
// ---------------------------------------------------------------------------

struct Running {
    port: u16,
    server: Arc<tiny_http::Server>,
    thread: std::thread::JoinHandle<()>,
    /// Cleared when the serve loop ends on its own (tiny_http's accept
    /// thread gives up after an accept error), so status stops claiming
    /// "listening" and the next apply rebinds.
    alive: Arc<AtomicBool>,
}

impl Running {
    fn is_alive(&self) -> bool {
        self.alive.load(Ordering::Acquire)
    }
}

#[derive(Default)]
struct State {
    want: LanShareConfig,
    running: Option<Running>,
    error: Option<String>,
}

pub(crate) struct LanShare {
    dir: PathBuf,
    bind_host: Ipv4Addr,
    /// The only token the listener accepts. Rotation swaps it here, so the
    /// old one stops working on the very next request.
    token: Arc<RwLock<Option<String>>>,
    state: Mutex<State>,
}

pub(crate) fn global() -> &'static LanShare {
    static SHARE: OnceLock<LanShare> = OnceLock::new();
    SHARE.get_or_init(|| LanShare::new(crate::providers::config_dir(), Ipv4Addr::UNSPECIFIED))
}

impl LanShare {
    fn new(dir: PathBuf, bind_host: Ipv4Addr) -> Self {
        Self {
            dir,
            bind_host,
            token: Arc::new(RwLock::new(None)),
            state: Mutex::new(State::default()),
        }
    }

    fn token_path(&self) -> PathBuf {
        self.dir.join(TOKEN_FILE)
    }

    fn write_token(&self, token: &str) -> Result<(), String> {
        crate::providers::onenewapi::store::atomic_write(&self.token_path(), token)
            .map_err(|e| format!("save network token: {e}"))
    }

    /// Loads the token file, creating it on first use (or replacing a
    /// damaged one — a phone holding garbage could not authenticate anyway).
    fn ensure_token(&self) -> Result<(), String> {
        let mut slot = self.token.write().unwrap_or_else(|e| e.into_inner());
        if slot.is_some() {
            return Ok(());
        }
        let stored = std::fs::read_to_string(self.token_path())
            .ok()
            .map(|raw| raw.trim().to_string())
            .filter(|t| well_formed(t));
        let token = match stored {
            Some(t) => t,
            None => {
                let t = new_token()?;
                self.write_token(&t)?;
                t
            }
        };
        *slot = Some(token);
        Ok(())
    }

    /// New token on disk first, then in memory. If the file write fails the
    /// old token stays in force everywhere, rather than coming back from
    /// disk after a restart.
    pub(crate) fn rotate_token(&self) -> Result<(), String> {
        let mut slot = self.token.write().unwrap_or_else(|e| e.into_inner());
        let token = new_token()?;
        self.write_token(&token)?;
        *slot = Some(token);
        Ok(())
    }

    /// For the Copy-token action only (goes straight to the clipboard).
    pub(crate) fn current_token(&self) -> Result<String, String> {
        self.ensure_token()?;
        self.token
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
            .ok_or_else(|| "no network token".to_string())
    }

    fn has_token(&self) -> bool {
        self.token.read().map(|t| t.is_some()).unwrap_or(false)
            || std::fs::read_to_string(self.token_path()).is_ok_and(|raw| well_formed(raw.trim()))
    }

    /// Starts, stops, or rebinds the listener to match `want`. Idempotent:
    /// an unchanged running config is left alone. A bind failure is kept as
    /// the status error; the app carries on.
    pub(crate) fn apply(&self, want: LanShareConfig) {
        let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
        state.want = want;
        if let Some(running) = state.running.take() {
            if want.enabled && running.port == want.port && running.is_alive() {
                state.running = Some(running);
                return;
            }
            self.stop(running);
        }
        state.error = None;
        if !want.enabled {
            return;
        }
        match self.ensure_token().and_then(|_| self.start(want.port)) {
            Ok(running) => {
                eprintln!("[pane] network share: listening on port {}", want.port);
                state.running = Some(running);
            }
            Err(e) => {
                eprintln!("[pane] network share: {e}");
                state.error = Some(e);
            }
        }
    }

    fn start(&self, port: u16) -> Result<Running, String> {
        let addr = SocketAddrV4::new(self.bind_host, port);
        // A listener stopped a moment ago may still be releasing the port.
        let mut attempt = 0;
        let listener = loop {
            match TcpListener::bind(addr) {
                Ok(l) => break l,
                Err(e) if e.kind() == std::io::ErrorKind::AddrInUse && attempt < 5 => {
                    attempt += 1;
                    std::thread::sleep(Duration::from_millis(100));
                }
                Err(e) => return Err(format!("port {port} unavailable ({e})")),
            }
        };
        let server = tiny_http::Server::from_listener(listener, None)
            .map_err(|e| format!("port {port} unavailable ({e})"))?;
        let server = Arc::new(server);
        let serving = server.clone();
        let token = self.token.clone();
        let alive = Arc::new(AtomicBool::new(true));
        let serving_alive = alive.clone();
        let thread = std::thread::spawn(move || {
            serve(&serving, &token);
            serving_alive.store(false, Ordering::Release);
        });
        Ok(Running { port, server, thread, alive })
    }

    fn stop(&self, running: Running) {
        running.server.unblock();
        let _ = running.thread.join();
        // Last reference: Drop closes the server. tiny_http then wakes its
        // accept thread by connecting to the bound address, which fails for
        // 0.0.0.0 on Windows — so wake it over loopback too, or the port
        // would stay held until the next inbound connection.
        drop(running.server);
        let wake_host = if self.bind_host.is_unspecified() { Ipv4Addr::LOCALHOST } else { self.bind_host };
        let _ = TcpStream::connect_timeout(
            &SocketAddrV4::new(wake_host, running.port).into(),
            Duration::from_millis(250),
        );
    }

    /// Settings view. Never includes the token itself.
    pub(crate) fn status(&self) -> Value {
        let state = self.state.lock().unwrap_or_else(|e| e.into_inner());
        let port = state.want.port;
        let listening = state.running.as_ref().is_some_and(Running::is_alive);
        let error = if state.running.is_some() && !listening {
            Some("the listener stopped unexpectedly; turn sharing off and on again".to_string())
        } else {
            state.error.clone()
        };
        let urls: Vec<Value> = if listening {
            local_ipv4s()
                .into_iter()
                .map(|(ip, iface)| json!({ "url": format!("http://{ip}:{port}/v1/usage"), "iface": iface }))
                .collect()
        } else {
            vec![]
        };
        json!({
            "enabled": state.want.enabled,
            "port": port,
            "listening": listening,
            "error": error,
            "hasToken": self.has_token(),
            "urls": urls,
        })
    }
}

fn header<'a>(request: &'a tiny_http::Request, name: &'static str) -> Option<&'a str> {
    request
        .headers()
        .iter()
        .find(|h| h.field.equiv(name))
        .map(|h| h.value.as_str())
}

fn serve(server: &tiny_http::Server, token: &RwLock<Option<String>>) {
    for request in server.incoming_requests() {
        let (status, body) = {
            let expected = token.read().unwrap_or_else(|e| e.into_inner());
            handle(
                request.method(),
                request.url(),
                header(&request, "Authorization"),
                expected.as_deref(),
            )
        };
        let mut response = tiny_http::Response::from_string(body).with_status_code(status);
        // No CORS header, same as the loopback API: browsers stay blocked.
        let mut headers = vec![("Content-Type", "application/json"), ("Cache-Control", "no-store")];
        if status == 401 {
            headers.push(("WWW-Authenticate", "Bearer"));
        }
        for (k, v) in headers {
            if let Ok(h) = tiny_http::Header::from_bytes(k.as_bytes(), v.as_bytes()) {
                response.add_header(h);
            }
        }
        let _ = request.respond(response);
    }
}

// ---------------------------------------------------------------------------
// Interface addresses for the phone URLs
// ---------------------------------------------------------------------------

fn shareable_ipv4(ip: Ipv4Addr) -> bool {
    !(ip.is_loopback() || ip.is_link_local() || ip.is_unspecified() || ip.is_multicast() || ip.is_broadcast())
}

/// Every non-loopback IPv4 on an adapter that is up, with the adapter's
/// friendly name (so "Wi-Fi" and "Tailscale" can be told apart).
#[cfg(windows)]
fn local_ipv4s() -> Vec<(Ipv4Addr, String)> {
    use windows::Win32::NetworkManagement::IpHelper::{
        GetAdaptersAddresses, GAA_FLAG_SKIP_ANYCAST, GAA_FLAG_SKIP_DNS_SERVER,
        GAA_FLAG_SKIP_MULTICAST, IP_ADAPTER_ADDRESSES_LH,
    };
    use windows::Win32::NetworkManagement::Ndis::IfOperStatusUp;
    use windows::Win32::Networking::WinSock::{AF_INET, SOCKADDR_IN};

    let flags = GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER;
    let mut size: u32 = 16 * 1024;
    let mut buf: Vec<u64> = Vec::new();
    // ERROR_BUFFER_OVERFLOW (111) updates `size`; retry a few times in case
    // adapters appear between calls.
    let mut ok = false;
    for _ in 0..3 {
        buf = vec![0u64; (size as usize).div_ceil(8)];
        let rc = unsafe {
            GetAdaptersAddresses(
                u32::from(AF_INET.0),
                flags,
                None,
                Some(buf.as_mut_ptr().cast::<IP_ADAPTER_ADDRESSES_LH>()),
                &mut size,
            )
        };
        if rc == 0 {
            ok = true;
            break;
        }
        if rc != 111 {
            return vec![];
        }
    }
    if !ok {
        return vec![];
    }
    let mut out = Vec::new();
    let mut adapter = buf.as_ptr().cast::<IP_ADAPTER_ADDRESSES_LH>();
    unsafe {
        while let Some(a) = adapter.as_ref() {
            if a.OperStatus == IfOperStatusUp {
                let name = a.FriendlyName.to_string().unwrap_or_default();
                let mut unicast = a.FirstUnicastAddress;
                while let Some(u) = unicast.as_ref() {
                    let sa = u.Address.lpSockaddr;
                    if !sa.is_null() && (*sa).sa_family == AF_INET {
                        let sin = &*sa.cast::<SOCKADDR_IN>();
                        let ip = Ipv4Addr::from(u32::from_be(sin.sin_addr.S_un.S_addr));
                        if shareable_ipv4(ip) && !out.iter().any(|(seen, _)| *seen == ip) {
                            out.push((ip, name.clone()));
                        }
                    }
                    unicast = u.Next;
                }
            }
            adapter = a.Next;
        }
    }
    out
}

/// Best effort elsewhere: the address of the default route.
#[cfg(not(windows))]
fn local_ipv4s() -> Vec<(Ipv4Addr, String)> {
    let probe = std::net::UdpSocket::bind("0.0.0.0:0")
        .and_then(|s| s.connect("192.0.2.1:9").map(|_| s))
        .and_then(|s| s.local_addr());
    match probe {
        Ok(std::net::SocketAddr::V4(a)) if shareable_ipv4(*a.ip()) => vec![(*a.ip(), String::new())],
        _ => vec![],
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Read, Write};
    use tiny_http::Method;

    const TOKEN_A: &str = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff";
    const TOKEN_B: &str = "ffeeddccbbaa99887766554433221100ffeeddccbbaa99887766554433221100";

    fn bearer(t: &str) -> String {
        format!("Bearer {t}")
    }

    struct TempDir(PathBuf);
    impl TempDir {
        fn new(tag: &str) -> Self {
            static SEQ: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
            let dir = std::env::temp_dir().join(format!(
                "pane-lanshare-{tag}-{}-{}",
                std::process::id(),
                SEQ.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
            ));
            let _ = std::fs::remove_dir_all(&dir);
            std::fs::create_dir_all(&dir).unwrap();
            Self(dir)
        }
    }
    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }

    #[test]
    fn ct_eq_matches_only_identical_bytes() {
        assert!(ct_eq(b"", b""));
        assert!(ct_eq(TOKEN_A.as_bytes(), TOKEN_A.as_bytes()));
        assert!(!ct_eq(TOKEN_A.as_bytes(), TOKEN_B.as_bytes()));
        // Differs only in the last byte, and only in the first byte.
        let mut last = TOKEN_A.as_bytes().to_vec();
        *last.last_mut().unwrap() ^= 1;
        assert!(!ct_eq(TOKEN_A.as_bytes(), &last));
        let mut first = TOKEN_A.as_bytes().to_vec();
        first[0] ^= 0x80;
        assert!(!ct_eq(TOKEN_A.as_bytes(), &first));
        // Prefixes and extensions never match.
        assert!(!ct_eq(&TOKEN_A.as_bytes()[..63], TOKEN_A.as_bytes()));
        assert!(!ct_eq(format!("{TOKEN_A}0").as_bytes(), TOKEN_A.as_bytes()));
    }

    #[test]
    fn requests_without_the_right_bearer_token_get_401() {
        let get = Method::Get;
        for auth in [
            None,
            Some(String::new()),
            Some("Bearer".into()),
            Some("Bearer ".into()),
            Some(bearer(TOKEN_B)),
            Some(bearer(&TOKEN_A[..63])),
            Some(format!("Basic {TOKEN_A}")),
            Some(TOKEN_A.into()),
        ] {
            let (status, body) = handle(&get, "/v1/usage", auth.as_deref(), Some(TOKEN_A));
            assert_eq!(status, 401, "{auth:?} must be refused");
            assert_eq!(body, r#"{"error":"unauthorized"}"#);
        }
        // No token loaded fails closed, even with a well-formed header.
        assert_eq!(handle(&get, "/v1/usage", Some(&bearer(TOKEN_A)), None).0, 401);
        // Unauthenticated clients learn nothing about methods or routes.
        assert_eq!(handle(&Method::Post, "/v1/usage", None, Some(TOKEN_A)).0, 401);
        assert_eq!(handle(&get, "/elsewhere", None, Some(TOKEN_A)).0, 401);
        // A token in the query string is not a credential.
        assert_eq!(handle(&get, &format!("/v1/usage?token={TOKEN_A}"), None, Some(TOKEN_A)).0, 401);
    }

    #[test]
    fn right_token_serves_the_same_json_as_the_loopback_api() {
        let _guard = crate::httpapi::route_test_lock();
        crate::httpapi::publish(&[crate::providers::Snapshot::ok(
            "lanshare@probe",
            "Probe",
            None,
            vec![crate::providers::Metric::progress("Weekly", 25.0, None)],
        )]);
        let auth = bearer(TOKEN_A);
        for path in ["/v1/usage", "/v1/usage/lanshare@probe", "/v1/usage?x=1"] {
            let (status, body) = handle(&Method::Get, path, Some(&auth), Some(TOKEN_A));
            assert_eq!(status, 200, "{path}");
            assert_eq!(body, crate::httpapi::route(&Method::Get, path).1, "{path}");
        }
        // Scheme is case-insensitive; surrounding whitespace is tolerated.
        assert_eq!(handle(&Method::Get, "/v1/usage", Some(&format!("  bearer {TOKEN_A} ")), Some(TOKEN_A)).0, 200);
        assert_eq!(handle(&Method::Get, "/v1/usage/missing", Some(&auth), Some(TOKEN_A)).0, 404);
    }

    #[test]
    fn only_the_two_get_routes_exist() {
        let auth = bearer(TOKEN_A);
        let ok = |m: Method, p: &str| handle(&m, p, Some(&auth), Some(TOKEN_A));
        for method in [Method::Post, Method::Put, Method::Delete, Method::Patch, Method::Head, Method::Options] {
            let (status, body) = ok(method.clone(), "/v1/usage");
            assert_eq!(status, 405, "{method:?}");
            assert_eq!(body, r#"{"error":"method_not_allowed"}"#);
        }
        for path in ["/", "/v1", "/v1/usagex", "/v2/usage", "/v1/config", "/V1/USAGE", "//v1/usage"] {
            let (status, body) = ok(Method::Get, path);
            assert_eq!(status, 404, "{path}");
            assert_eq!(body, r#"{"error":"not_found"}"#);
        }
    }

    #[test]
    fn config_is_off_by_default_and_sanitized() {
        assert_eq!(config_from(&json!({})), LanShareConfig { enabled: false, port: 6737 });
        assert_eq!(config_from(&json!({ "lanShare": { "enabled": "yes", "port": 80 } })),
            LanShareConfig { enabled: false, port: 6737 });
        assert_eq!(config_from(&json!({ "lanShare": { "enabled": true, "port": 6736 } })).port, 6737);
        assert_eq!(config_from(&json!({ "lanShare": { "enabled": true, "port": 8080 } })),
            LanShareConfig { enabled: true, port: 8080 });
        assert_eq!(sanitize(&json!({ "port": 70000, "extra": 1 })), json!({ "enabled": false, "port": 6737 }));
    }

    #[test]
    fn token_is_created_once_hex_and_rotation_replaces_it() {
        let tmp = TempDir::new("token");
        let share = LanShare::new(tmp.0.clone(), Ipv4Addr::LOCALHOST);
        assert!(!share.has_token());
        let first = share.current_token().unwrap();
        assert!(well_formed(&first));
        assert_eq!(std::fs::read_to_string(tmp.0.join(TOKEN_FILE)).unwrap(), first);
        // A fresh instance (an app restart) reads the same token back.
        let restarted = LanShare::new(tmp.0.clone(), Ipv4Addr::LOCALHOST);
        assert_eq!(restarted.current_token().unwrap(), first);

        share.rotate_token().unwrap();
        let second = share.current_token().unwrap();
        assert!(well_formed(&second));
        assert_ne!(first, second);
        assert_eq!(std::fs::read_to_string(tmp.0.join(TOKEN_FILE)).unwrap(), second);
        let expected = share.token.read().unwrap().clone();
        let get = Method::Get;
        assert_eq!(handle(&get, "/v1/usage", Some(&bearer(&first)), expected.as_deref()).0, 401);
        assert_eq!(handle(&get, "/v1/usage", Some(&bearer(&second)), expected.as_deref()).0, 200);
        // A damaged token file is replaced, not trusted.
        std::fs::write(tmp.0.join(TOKEN_FILE), "not-a-token").unwrap();
        let healed = LanShare::new(tmp.0.clone(), Ipv4Addr::LOCALHOST).current_token().unwrap();
        assert!(well_formed(&healed));
    }

    #[test]
    fn status_never_contains_the_token() {
        let tmp = TempDir::new("status");
        let share = LanShare::new(tmp.0.clone(), Ipv4Addr::LOCALHOST);
        let token = share.current_token().unwrap();
        let status = share.status();
        assert_eq!(status["hasToken"], true);
        assert_eq!(status["enabled"], false);
        assert!(!status.to_string().contains(&token));
    }

    /// Socket teardown finishes on tiny_http's own accept thread, which
    /// cannot be joined; poll briefly instead of asserting on a race.
    fn eventually(what: &str, check: impl Fn() -> bool) {
        for _ in 0..100 {
            if check() {
                return;
            }
            std::thread::sleep(Duration::from_millis(20));
        }
        panic!("timed out waiting for: {what}");
    }

    fn free_loopback_port() -> u16 {
        TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port()
    }

    fn raw_get(port: u16, path: &str, auth: Option<&str>) -> String {
        let mut stream = TcpStream::connect(("127.0.0.1", port)).unwrap();
        stream.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
        let auth = auth.map(|a| format!("Authorization: {a}\r\n")).unwrap_or_default();
        write!(stream, "GET {path} HTTP/1.1\r\nHost: phone\r\n{auth}Connection: close\r\n\r\n").unwrap();
        let mut out = String::new();
        let _ = stream.read_to_string(&mut out);
        out
    }

    /// End to end over loopback only (never 0.0.0.0, so no firewall prompt
    /// and nothing leaves the machine): start, rotate, rebind, stop.
    #[test]
    fn listener_starts_rotates_rebinds_and_stops_at_runtime() {
        let _guard = crate::httpapi::route_test_lock();
        let tmp = TempDir::new("listener");
        let share = LanShare::new(tmp.0.clone(), Ipv4Addr::LOCALHOST);
        let port = free_loopback_port();
        share.apply(LanShareConfig { enabled: true, port });
        assert_eq!(share.status()["listening"], true, "{}", share.status());
        let token = share.current_token().unwrap();

        let unauth = raw_get(port, "/v1/usage", None);
        assert!(unauth.starts_with("HTTP/1.1 401"), "{unauth}");
        assert!(unauth.to_ascii_lowercase().contains("www-authenticate: bearer"));
        let ok = raw_get(port, "/v1/usage", Some(&bearer(&token)));
        assert!(ok.starts_with("HTTP/1.1 200"), "{ok}");
        assert!(!ok.to_ascii_lowercase().contains("access-control-allow-origin"));

        share.rotate_token().unwrap();
        assert!(raw_get(port, "/v1/usage", Some(&bearer(&token))).starts_with("HTTP/1.1 401"));
        let rotated = share.current_token().unwrap();
        assert!(raw_get(port, "/v1/usage", Some(&bearer(&rotated))).starts_with("HTTP/1.1 200"));

        // Rebind to another port; the old one is released.
        let next = free_loopback_port();
        share.apply(LanShareConfig { enabled: true, port: next });
        assert!(raw_get(next, "/v1/usage", Some(&bearer(&rotated))).starts_with("HTTP/1.1 200"));
        eventually("old port released after rebind", || TcpListener::bind(("127.0.0.1", port)).is_ok());

        // Off, then on again on the same port.
        share.apply(LanShareConfig { enabled: false, port: next });
        assert_eq!(share.status()["listening"], false);
        // Probe by binding: a refused connect to loopback takes ~2 s on Windows.
        eventually("listener gone after disable", || TcpListener::bind(("127.0.0.1", next)).is_ok());
        share.apply(LanShareConfig { enabled: true, port: next });
        assert_eq!(share.status()["listening"], true);
        share.apply(LanShareConfig { enabled: false, port: next });
    }

    #[test]
    fn bind_failure_is_reported_and_recoverable() {
        let tmp = TempDir::new("bindfail");
        let share = LanShare::new(tmp.0.clone(), Ipv4Addr::LOCALHOST);
        let blocker = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = blocker.local_addr().unwrap().port();
        share.apply(LanShareConfig { enabled: true, port });
        let status = share.status();
        assert_eq!(status["listening"], false);
        assert!(status["error"].as_str().unwrap().contains(&port.to_string()), "{status}");
        drop(blocker);
        share.apply(LanShareConfig { enabled: true, port });
        assert_eq!(share.status()["listening"], true);
        assert_eq!(share.status()["error"], Value::Null);
        share.apply(LanShareConfig::default());
    }
}
