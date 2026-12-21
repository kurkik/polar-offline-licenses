//! Talks to the server: `POST /v1/lease` and `GET /v1/info` (spec/openapi.yaml).
//!
//! HTTP goes through a [`Transport`]. With the default `client` feature, [`LeaseClient::new`] uses
//! [`UreqTransport`] (ureq with rustls; it honours `HTTPS_PROXY`, `HTTP_PROXY`, `ALL_PROXY` and `NO_PROXY`). To use
//! another blocking HTTP library, implement [`Transport`]. In async code, either run the client on a blocking thread,
//! or send [`lease_request`] with your own client and read the answer with [`LeaseResponse::from_http`].

use std::collections::BTreeMap;
use std::fmt;
use std::sync::Arc;
use std::time::Duration;

use serde::Deserialize;

/// The most of a response body the client reads.
pub const MAX_BODY_BYTES: u64 = 64 * 1024;

/// An HTTP request the client wants sent.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub struct HttpRequest {
    /// `GET` or `POST`.
    pub method: &'static str,
    /// The full URL.
    pub url: String,
    /// The `Content-Type` of the body, if there is one.
    pub content_type: Option<&'static str>,
    /// The body; empty for `GET`.
    pub body: Vec<u8>,
}

/// An HTTP response, whatever its status.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HttpResponse {
    /// The status code.
    pub status: u16,
    /// The body, at most [`MAX_BODY_BYTES`] of it.
    pub body: Vec<u8>,
}

/// What went wrong when no HTTP response came back.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[non_exhaustive]
pub enum TransportErrorKind {
    /// The timeout passed.
    Timeout,
    /// No connection: refused, unreachable, DNS failure, TLS failure.
    Connect,
    /// Anything else.
    Other,
}

/// No HTTP response came back.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TransportError {
    /// What kind of failure.
    pub kind: TransportErrorKind,
    /// A description, for logs and `licence status`.
    pub message: String,
}

impl TransportError {
    /// An error of `kind` described by `message`.
    pub fn new(kind: TransportErrorKind, message: impl Into<String>) -> TransportError {
        TransportError { kind, message: message.into() }
    }
}

impl fmt::Display for TransportError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for TransportError {}

/// Sends HTTP requests for the client. Implement it to use your own HTTP library or proxy settings.
///
/// Return `Ok` for every HTTP response, whatever its status; `Err` only when no response came back. Give up after
/// `timeout` in all.
pub trait Transport: Send + Sync {
    /// Sends `request`, waiting at most `timeout`.
    fn send(&self, request: &HttpRequest, timeout: Duration) -> Result<HttpResponse, TransportError>;
}

impl<T: Transport + ?Sized> Transport for Arc<T> {
    fn send(&self, request: &HttpRequest, timeout: Duration) -> Result<HttpResponse, TransportError> {
        (**self).send(request, timeout)
    }
}

impl<T: Transport + ?Sized> Transport for Box<T> {
    fn send(&self, request: &HttpRequest, timeout: Duration) -> Result<HttpResponse, TransportError> {
        (**self).send(request, timeout)
    }
}

/// The server's answer to a lease request, sorted as docs/validating.md § What a product does with each answer.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum LeaseResponse {
    /// `200`: a lease. Run the check on it before storing it.
    Issued {
        /// The lease, a compact JWS.
        lease: String,
        /// The lease's `exp` as RFC 3339, for display, when the server sent it.
        expires_at: Option<String>,
    },
    /// `403 no_access`: the key no longer grants the product. Delete the cached lease.
    NoAccess,
    /// `400`: not a key the server knows (`unknown_prefix`, also a product with no offline keys when `offline` is
    /// true), or a malformed request (`malformed`). Refuse the key; keep any cached lease.
    Rejected {
        /// The server's `error` code, or empty when the body had none.
        error: String,
    },
    /// `429`, `5xx`, a timeout, no network, a `200` without a lease, any other status. Keep the cached lease and
    /// retry at the next renewal.
    Unavailable {
        /// The HTTP status, when there was a response.
        status: Option<u16>,
        /// What happened, for logs and `licence status`.
        message: String,
    },
}

impl LeaseResponse {
    /// Sorts an HTTP response to `POST /v1/lease`.
    pub fn from_http(status: u16, body: &[u8]) -> LeaseResponse {
        #[derive(Deserialize)]
        struct Issued {
            lease: String,
            #[serde(default)]
            expires_at: Option<String>,
        }
        #[derive(Deserialize)]
        struct Error {
            error: String,
        }
        match status {
            200 => match serde_json::from_slice::<Issued>(body) {
                Ok(b) if !b.lease.trim().is_empty() => {
                    LeaseResponse::Issued { lease: b.lease.trim().to_string(), expires_at: b.expires_at }
                }
                _ => LeaseResponse::Unavailable { status: Some(200), message: "HTTP 200 without a lease".into() },
            },
            400 => LeaseResponse::Rejected {
                error: serde_json::from_slice::<Error>(body).map(|e| e.error).unwrap_or_default(),
            },
            403 => LeaseResponse::NoAccess,
            other => LeaseResponse::Unavailable { status: Some(other), message: format!("HTTP {other}") },
        }
    }

    /// The answer when no HTTP response came back.
    pub fn from_transport_error(error: &TransportError) -> LeaseResponse {
        LeaseResponse::Unavailable { status: None, message: error.message.clone() }
    }
}

/// The request for a lease for `key` from the server at `server_url`: `POST /v1/lease` with `{"key": …}`, plus
/// `"offline": true` for an offline key (which may last longer). The key is trimmed.
pub fn lease_request(server_url: &str, key: &str, offline: bool) -> HttpRequest {
    let mut body = serde_json::Map::new();
    body.insert("key".into(), key.trim().into());
    if offline {
        body.insert("offline".into(), true.into());
    }
    HttpRequest {
        method: "POST",
        url: format!("{}/v1/lease", server_url.trim_end_matches('/')),
        content_type: Some("application/json"),
        body: serde_json::Value::Object(body).to_string().into_bytes(),
    }
}

/// Public settings of the server, from `GET /v1/info`.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
#[non_exhaustive]
pub struct Info {
    /// The server's environment, such as `production` or `sandbox`.
    pub env: Option<String>,
    /// The Polar customer portal, where customers find their license keys.
    pub portal_url: Option<String>,
    /// Key prefixes that get offline keys.
    #[serde(default)]
    pub offline_prefixes: Vec<String>,
    /// Settings of the offline-key page.
    pub page: InfoPage,
    /// Products by code.
    #[serde(default)]
    pub products: BTreeMap<String, InfoProduct>,
}

/// Settings of the offline-key page.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
#[non_exhaustive]
pub struct InfoPage {
    /// The page's title.
    pub title: String,
    /// The text under the title.
    pub lede: String,
    /// A welcome text.
    #[serde(default)]
    pub welcome: Option<String>,
    /// The placeholder of the key field.
    #[serde(default)]
    pub key_placeholder: Option<String>,
    /// The name of the downloaded offline-key file.
    pub file_name: String,
    /// The environment variable products read an offline key from.
    #[serde(default)]
    pub lease_env: Option<String>,
    /// The environment variable naming a file with the offline key.
    #[serde(default)]
    pub lease_file_env: Option<String>,
    /// How products read the offline key.
    #[serde(default)]
    pub env_reader: Option<String>,
    /// Where the page's source is.
    #[serde(default)]
    pub source_url: Option<String>,
}

/// A product, as `GET /v1/info` describes it.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
#[non_exhaustive]
pub struct InfoProduct {
    /// The product's name.
    pub name: String,
    /// Commands that store an offline key inside the product.
    #[serde(default)]
    pub set_commands: Vec<String>,
}

/// `GET /v1/info` failed.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct InfoError {
    /// The HTTP status, when there was a response.
    pub status: Option<u16>,
    /// What happened.
    pub message: String,
}

impl fmt::Display for InfoError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for InfoError {}

/// Asks a server for leases. Cheap to clone.
#[derive(Clone)]
pub struct LeaseClient {
    server_url: String,
    transport: Arc<dyn Transport>,
    timeout: Duration,
}

impl fmt::Debug for LeaseClient {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("LeaseClient").field("server_url", &self.server_url).field("timeout", &self.timeout).finish()
    }
}

impl LeaseClient {
    /// The default timeout of a request: 10 seconds, the `FIRST_FETCH_TIMEOUT` of docs/validating.md.
    pub const DEFAULT_TIMEOUT: Duration = Duration::from_secs(10);

    /// A client for the server at `server_url` (such as `https://license.example.com`), over [`UreqTransport`].
    #[cfg(feature = "client")]
    pub fn new(server_url: impl Into<String>) -> LeaseClient {
        LeaseClient::with_transport(server_url, UreqTransport::new())
    }

    /// A client for the server at `server_url` that sends requests through `transport`.
    pub fn with_transport(server_url: impl Into<String>, transport: impl Transport + 'static) -> LeaseClient {
        LeaseClient {
            server_url: server_url.into().trim_end_matches('/').to_string(),
            transport: Arc::new(transport),
            timeout: Self::DEFAULT_TIMEOUT,
        }
    }

    /// Sets the timeout of each request.
    pub fn with_timeout(mut self, timeout: Duration) -> LeaseClient {
        self.timeout = timeout;
        self
    }

    /// The server's URL, without a trailing slash.
    pub fn server_url(&self) -> &str {
        &self.server_url
    }

    /// The timeout of each request.
    pub fn timeout(&self) -> Duration {
        self.timeout
    }

    /// Asks for a lease for the license key `key`; `offline` asks for an offline key, which may last longer. Never
    /// fails: no answer is [`LeaseResponse::Unavailable`].
    pub fn request_lease(&self, key: &str, offline: bool) -> LeaseResponse {
        self.request_lease_within(key, offline, self.timeout)
    }

    /// As [`request_lease`](Self::request_lease), waiting at most `timeout`.
    pub fn request_lease_within(&self, key: &str, offline: bool, timeout: Duration) -> LeaseResponse {
        let request = lease_request(&self.server_url, key, offline);
        match self.transport.send(&request, timeout) {
            Ok(response) => LeaseResponse::from_http(response.status, &response.body),
            Err(error) => LeaseResponse::from_transport_error(&error),
        }
    }

    /// Reads the server's public settings.
    pub fn info(&self) -> Result<Info, InfoError> {
        let request = HttpRequest {
            method: "GET",
            url: format!("{}/v1/info", self.server_url),
            content_type: None,
            body: Vec::new(),
        };
        let response =
            self.transport.send(&request, self.timeout).map_err(|e| InfoError { status: None, message: e.message })?;
        if response.status != 200 {
            return Err(InfoError { status: Some(response.status), message: format!("HTTP {}", response.status) });
        }
        serde_json::from_slice(&response.body)
            .map_err(|e| InfoError { status: Some(200), message: format!("not the expected JSON: {e}") })
    }
}

#[cfg(feature = "client")]
pub use ureq_transport::UreqTransport;

#[cfg(feature = "client")]
mod ureq_transport {
    use std::time::Duration;

    use super::{HttpRequest, HttpResponse, MAX_BODY_BYTES, Transport, TransportError, TransportErrorKind};

    /// The default [`Transport`]: `ureq` with `rustls` and the Mozilla root certificates. Reads proxy settings from
    /// `HTTPS_PROXY`, `HTTP_PROXY`, `ALL_PROXY` and `NO_PROXY`.
    #[derive(Debug, Clone)]
    pub struct UreqTransport {
        agent: ureq::Agent,
    }

    impl Default for UreqTransport {
        fn default() -> Self {
            Self::new()
        }
    }

    impl UreqTransport {
        /// A transport with its own connection pool.
        pub fn new() -> UreqTransport {
            let agent = ureq::Agent::config_builder()
                .http_status_as_error(false)
                .user_agent(concat!("polar-offline-licenses-rust/", env!("CARGO_PKG_VERSION")))
                .build()
                .new_agent();
            UreqTransport { agent }
        }

        /// A transport using `agent`, for your own TLS, proxy or pool settings. Set `http_status_as_error(false)` on
        /// it, so every status comes back as a response.
        pub fn with_agent(agent: ureq::Agent) -> UreqTransport {
            UreqTransport { agent }
        }
    }

    impl Transport for UreqTransport {
        fn send(&self, request: &HttpRequest, timeout: Duration) -> Result<HttpResponse, TransportError> {
            let result = match request.method {
                "POST" => {
                    let mut builder = self
                        .agent
                        .post(&request.url)
                        .config()
                        .timeout_global(Some(timeout))
                        .http_status_as_error(false)
                        .build();
                    if let Some(content_type) = request.content_type {
                        builder = builder.header("Content-Type", content_type);
                    }
                    builder.send(&request.body[..])
                }
                _ => self
                    .agent
                    .get(&request.url)
                    .config()
                    .timeout_global(Some(timeout))
                    .http_status_as_error(false)
                    .build()
                    .call(),
            };
            let mut response = result.map_err(|e| error(&request.url, e))?;
            let status = response.status().as_u16();
            let body = response
                .body_mut()
                .with_config()
                .limit(MAX_BODY_BYTES)
                .read_to_vec()
                .map_err(|e| error(&request.url, e))?;
            Ok(HttpResponse { status, body })
        }
    }

    fn error(url: &str, e: ureq::Error) -> TransportError {
        let kind = match &e {
            ureq::Error::Timeout(_) => TransportErrorKind::Timeout,
            ureq::Error::Io(io) if io.kind() == std::io::ErrorKind::TimedOut => TransportErrorKind::Timeout,
            ureq::Error::ConnectionFailed | ureq::Error::HostNotFound | ureq::Error::Tls(_) => {
                TransportErrorKind::Connect
            }
            ureq::Error::Io(io)
                if matches!(
                    io.kind(),
                    std::io::ErrorKind::ConnectionRefused
                        | std::io::ErrorKind::ConnectionReset
                        | std::io::ErrorKind::NotConnected
                ) =>
            {
                TransportErrorKind::Connect
            }
            _ => TransportErrorKind::Other,
        };
        TransportError::new(kind, format!("{url}: {e}"))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn requests_trim_the_key_and_add_offline_only_when_asked() {
        let r = lease_request("https://example.test/", " K-1\n", false);
        assert_eq!(r.method, "POST");
        assert_eq!(r.url, "https://example.test/v1/lease");
        assert_eq!(r.content_type, Some("application/json"));
        assert_eq!(String::from_utf8(r.body).unwrap(), r#"{"key":"K-1"}"#);
        let r = lease_request("https://example.test", "K-1", true);
        assert_eq!(
            serde_json::from_slice::<serde_json::Value>(&r.body).unwrap(),
            serde_json::json!({"key": "K-1", "offline": true})
        );
    }

    #[test]
    fn answers_are_sorted() {
        assert_eq!(
            LeaseResponse::from_http(200, br#"{"lease":" a.b.c\n","expires_at":"2027-01-16T00:00:00Z"}"#),
            LeaseResponse::Issued { lease: "a.b.c".into(), expires_at: Some("2027-01-16T00:00:00Z".into()) }
        );
        assert!(matches!(LeaseResponse::from_http(200, b"{}"), LeaseResponse::Unavailable { status: Some(200), .. }));
        assert!(matches!(
            LeaseResponse::from_http(200, br#"{"lease":""}"#),
            LeaseResponse::Unavailable { status: Some(200), .. }
        ));
        assert_eq!(
            LeaseResponse::from_http(400, br#"{"error":"unknown_prefix"}"#),
            LeaseResponse::Rejected { error: "unknown_prefix".into() }
        );
        assert_eq!(LeaseResponse::from_http(400, b"<html>"), LeaseResponse::Rejected { error: String::new() });
        assert_eq!(LeaseResponse::from_http(403, br#"{"error":"no_access"}"#), LeaseResponse::NoAccess);
        assert_eq!(LeaseResponse::from_http(403, b""), LeaseResponse::NoAccess);
        for status in [301, 404, 405, 429, 500, 502, 503] {
            assert_eq!(
                LeaseResponse::from_http(status, br#"{"error":"upstream"}"#),
                LeaseResponse::Unavailable { status: Some(status), message: format!("HTTP {status}") }
            );
        }
    }
}
