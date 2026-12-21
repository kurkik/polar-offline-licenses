//! Helpers shared by the test files: a test signer, a scripted transport and a fake HTTP server.
#![allow(dead_code)]

use std::collections::VecDeque;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::path::PathBuf;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use base64::Engine;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use ed25519_dalek::{Signer, SigningKey};
use polar_offline_licenses::{
    HttpRequest, HttpResponse, Transport, TransportError, TransportErrorKind, VerifierConfig,
};
use serde_json::{Value, json};

/// A test-only seed. Never trust its public key outside these tests.
pub const SEED: [u8; 32] = [7; 32];
pub const OTHER_SEED: [u8; 32] = [9; 32];
pub const KID: &str = "unit-1";
pub const ENV: &str = "test";
/// 2027-01-01T00:00:00Z.
pub const NOW: i64 = 1_798_761_600;
pub const DAY: i64 = 86_400;

pub fn public_key(seed: &[u8; 32]) -> String {
    URL_SAFE_NO_PAD.encode(SigningKey::from_bytes(seed).verifying_key().to_bytes())
}

pub fn verifier_config() -> VerifierConfig {
    VerifierConfig::new(ENV).with_public_key(KID, public_key(&SEED)).with_accepted_products(["all", "review"])
}

pub fn claims() -> Value {
    json!({
        "v": 1, "env": ENV, "lic": "00000000-0000-4000-8000-000000000001", "products": ["review"],
        "holder": {"name": "Jane D.", "email_masked": "j•••@example.com"},
        "basis": "renewing", "iat": NOW - 3600, "exp": NOW + 15 * DAY
    })
}

pub fn sign_with(seed: &[u8; 32], header: &Value, payload: &Value) -> String {
    let input =
        format!("{}.{}", URL_SAFE_NO_PAD.encode(header.to_string()), URL_SAFE_NO_PAD.encode(payload.to_string()));
    let sig = SigningKey::from_bytes(seed).sign(input.as_bytes());
    format!("{input}.{}", URL_SAFE_NO_PAD.encode(sig.to_bytes()))
}

pub fn sign(payload: &Value) -> String {
    sign_with(&SEED, &json!({"alg": "EdDSA", "typ": "offline-lease+jwt", "kid": KID}), payload)
}

/// A lease for `claims()` changed by `f`.
pub fn lease(f: impl FnOnce(&mut Value)) -> String {
    let mut c = claims();
    f(&mut c);
    sign(&c)
}

/// A valid lease expiring at `exp`.
pub fn lease_until(exp: i64) -> String {
    lease(|c| c["exp"] = json!(exp))
}

pub fn temp_dir(name: &str) -> PathBuf {
    static COUNTER: AtomicUsize = AtomicUsize::new(0);
    let stamp = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
    let n = COUNTER.fetch_add(1, Ordering::SeqCst);
    let dir = std::env::temp_dir().join(format!("pol-rust-{name}-{}-{stamp}-{n}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

pub fn lease_body(token: &str) -> String {
    json!({"lease": token, "expires_at": "2027-01-16T00:00:00Z"}).to_string()
}

/// What the scripted transport answers.
#[derive(Clone, Debug)]
pub enum Reply {
    Http(u16, String),
    Fail(TransportErrorKind),
    /// Waits this long, then answers 500: shows whether a caller waited.
    Slow(Duration),
}

/// A [`Transport`] that answers from a script and records requests. Panics when the script is exhausted.
#[derive(Clone, Default)]
pub struct Scripted {
    replies: Arc<Mutex<VecDeque<Reply>>>,
    pub requests: Arc<Mutex<Vec<(String, String, Value)>>>,
}

impl Scripted {
    pub fn new(replies: impl IntoIterator<Item = Reply>) -> Scripted {
        Scripted { replies: Arc::new(Mutex::new(replies.into_iter().collect())), requests: Default::default() }
    }

    pub fn push(&self, reply: Reply) {
        self.replies.lock().unwrap().push_back(reply);
    }

    pub fn count(&self) -> usize {
        self.requests.lock().unwrap().len()
    }

    pub fn left(&self) -> usize {
        self.replies.lock().unwrap().len()
    }
}

impl Transport for Scripted {
    fn send(&self, request: &HttpRequest, _timeout: Duration) -> Result<HttpResponse, TransportError> {
        let body = serde_json::from_slice(&request.body).unwrap_or(Value::Null);
        self.requests.lock().unwrap().push((request.method.to_string(), request.url.clone(), body));
        let reply = self.replies.lock().unwrap().pop_front().expect("an unexpected request");
        match reply {
            Reply::Http(status, body) => Ok(HttpResponse { status, body: body.into_bytes() }),
            Reply::Fail(kind) => Err(TransportError::new(kind, "scripted failure")),
            Reply::Slow(d) => {
                std::thread::sleep(d);
                Ok(HttpResponse { status: 500, body: Vec::new() })
            }
        }
    }
}

/// What the fake server does with one connection.
#[derive(Clone, Debug)]
pub enum Serve {
    /// Answers with this status and JSON body.
    Answer(u16, String),
    /// Reads the request and never answers (until the test ends).
    Hang,
}

/// A local HTTP/1.1 server on 127.0.0.1 that handles one connection per scripted step and records each request's
/// first line and body.
pub struct FakeServer {
    pub url: String,
    pub requests: Arc<Mutex<Vec<(String, String)>>>,
}

impl FakeServer {
    pub fn start(script: Vec<Serve>) -> FakeServer {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}", listener.local_addr().unwrap());
        let requests = Arc::new(Mutex::new(Vec::new()));
        let seen = requests.clone();
        std::thread::spawn(move || {
            let mut hung = Vec::new();
            for step in script {
                let Ok((stream, _)) = listener.accept() else { return };
                let (line, body) = read_request(&stream);
                seen.lock().unwrap().push((line, body));
                match step {
                    Serve::Answer(status, body) => {
                        let mut stream = stream;
                        let _ = write!(
                            stream,
                            "HTTP/1.1 {status} X\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                            body.len()
                        );
                    }
                    Serve::Hang => hung.push(stream),
                }
            }
            std::thread::sleep(Duration::from_secs(30));
            drop(hung);
        });
        FakeServer { url, requests }
    }

    pub fn count(&self) -> usize {
        self.requests.lock().unwrap().len()
    }
}

fn read_request(stream: &TcpStream) -> (String, String) {
    let mut reader = BufReader::new(stream.try_clone().unwrap());
    let mut line = String::new();
    reader.read_line(&mut line).unwrap();
    let mut length = 0;
    loop {
        let mut h = String::new();
        if reader.read_line(&mut h).unwrap() == 0 || h.trim().is_empty() {
            break;
        }
        if let Some((k, v)) = h.split_once(':') {
            if k.eq_ignore_ascii_case("content-length") {
                length = v.trim().parse().unwrap();
            }
        }
    }
    let mut buf = vec![0; length];
    reader.read_exact(&mut buf).unwrap();
    (line.trim().to_string(), String::from_utf8(buf).unwrap())
}

/// A URL where nothing listens.
pub fn refused_url() -> String {
    let port = TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port();
    format!("http://127.0.0.1:{port}")
}
