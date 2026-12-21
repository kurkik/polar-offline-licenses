//! Finds a product's key, keeps its lease cached and renewed, and says whether the product is licensed.
//!
//! Implements docs/validating.md: sources in order (offline key in a variable, a file named by a variable, a license
//! key in a variable, then the [`KeyStore`]); the lease cache and `last_seen` ([`crate::cache`]); one renewal per
//! `RENEW_INTERVAL`, recorded before the request; a synchronous fetch of at most `FIRST_FETCH_TIMEOUT` when no lease
//! is usable; renewal in the background otherwise. Only a `403` deletes a cached lease.
//!
//! ```no_run
//! use polar_offline_licenses::{FileKeyStore, Licensing, LicensingConfig, VerifierConfig};
//! use polar_offline_licenses::cache::default_cache_dir;
//!
//! let config = LicensingConfig::new(
//!     VerifierConfig::new("production")
//!         .with_public_key("production-2027-01", "<raw Ed25519 public key, base64url>")
//!         .with_accepted_products(["all", "review"]),
//!     "https://license.example.com",
//!     "review",
//!     default_cache_dir(Some("EXAMPLE_CACHE"), "example-review").expect("a home directory"),
//! )
//! .with_lease_vars(["EXAMPLE_REVIEW_LICENSE_LEASE", "EXAMPLE_LICENSE_LEASE"])
//! .with_lease_file_vars(["EXAMPLE_REVIEW_LICENSE_LEASE_FILE", "EXAMPLE_LICENSE_LEASE_FILE"])
//! .with_key_vars(["EXAMPLE_REVIEW_LICENSE_KEY", "EXAMPLE_LICENSE_KEY"])
//! .with_key_prefixes(["EXAMPLE-REVIEW-", "EXAMPLE-ALL-"]);
//! let licensing = Licensing::builder(config).key_store(FileKeyStore::new("/path/to/keys")).build()?;
//! match licensing.check() {
//!     Ok(license) => eprintln!("Licensed to {}", license.lease.holder_text()),
//!     Err(refusal) => eprintln!("not licensed: {refusal}"),
//! }
//! licensing.wait_before_exit();
//! # Ok::<(), polar_offline_licenses::ConfigError>(())
//! ```

use std::fmt;
use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Condvar, Mutex, PoisonError};
use std::time::{Duration, Instant};

use crate::cache::{CacheEntry, LastResult, LastSeen, LeaseCache, write_atomic};
use crate::client::{LeaseClient, LeaseResponse};
use crate::time::unix_now;
use crate::verify::{ConfigError, Lease, Reason, Verification, Verifier, VerifierConfig, looks_like_offline_key};

/// Reads an environment variable; `None` when it is not set.
pub type EnvReader = Arc<dyn Fn(&str) -> Option<String> + Send + Sync>;

/// Everything [`Licensing`] needs to know about a product. Durations default to docs/validating.md's values.
#[derive(Clone)]
#[non_exhaustive]
pub struct LicensingConfig {
    /// Public keys, environment and products.
    pub verifier: VerifierConfig,
    /// Where leases come from, such as `https://license.example.com`.
    pub server_url: String,
    /// Keeps this product's cache files apart from other products' in a shared directory, such as `review`.
    pub namespace: String,
    /// Where lease files and `last-seen-<namespace>` live; see [`crate::cache::default_cache_dir`].
    pub cache_dir: PathBuf,
    /// Variables holding an offline key, product-specific first.
    pub lease_vars: Vec<String>,
    /// Variables naming a file that holds an offline key, product-specific first.
    pub lease_file_vars: Vec<String>,
    /// Variables holding a license key, product-specific first.
    pub key_vars: Vec<String>,
    /// License key prefixes this product accepts, such as `EXAMPLE-REVIEW-`; others are refused before any request.
    /// Empty accepts every key and leaves it to the server.
    pub key_prefixes: Vec<String>,
    /// How often a license key's lease is renewed. Default 1 day.
    pub renew_interval: Duration,
    /// How long a check waits for the server when it has no usable lease. Default 10 seconds.
    pub first_fetch_timeout: Duration,
    /// How long a background renewal waits for the server. Default 30 seconds.
    pub renewal_timeout: Duration,
    /// An offline key at most this long before its `exp` "ends soon". Default 3 days.
    pub ending_soon: Duration,
    /// How long [`Licensing::wait_before_exit`] waits for a background renewal. Default 2 seconds.
    pub exit_wait: Duration,
    /// Reads environment variables; [`std::env::var`] by default. Replace it in tests.
    pub env: EnvReader,
}

impl fmt::Debug for LicensingConfig {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("LicensingConfig")
            .field("verifier", &self.verifier)
            .field("server_url", &self.server_url)
            .field("namespace", &self.namespace)
            .field("cache_dir", &self.cache_dir)
            .field("lease_vars", &self.lease_vars)
            .field("lease_file_vars", &self.lease_file_vars)
            .field("key_vars", &self.key_vars)
            .field("key_prefixes", &self.key_prefixes)
            .field("renew_interval", &self.renew_interval)
            .field("first_fetch_timeout", &self.first_fetch_timeout)
            .field("renewal_timeout", &self.renewal_timeout)
            .field("ending_soon", &self.ending_soon)
            .field("exit_wait", &self.exit_wait)
            .finish_non_exhaustive()
    }
}

impl LicensingConfig {
    /// `RENEW_INTERVAL`: 1 day.
    pub const DEFAULT_RENEW_INTERVAL: Duration = Duration::from_secs(24 * 60 * 60);
    /// `FIRST_FETCH_TIMEOUT`: 10 seconds.
    pub const DEFAULT_FIRST_FETCH_TIMEOUT: Duration = Duration::from_secs(10);
    /// Timeout of a background renewal: 30 seconds.
    pub const DEFAULT_RENEWAL_TIMEOUT: Duration = Duration::from_secs(30);
    /// `ENDING_SOON`: 3 days.
    pub const DEFAULT_ENDING_SOON: Duration = Duration::from_secs(3 * 24 * 60 * 60);
    /// How long a CLI waits at exit for a background renewal: 2 seconds.
    pub const DEFAULT_EXIT_WAIT: Duration = Duration::from_secs(2);

    /// A configuration with no variables and no key prefixes yet, and the default durations.
    pub fn new(
        verifier: VerifierConfig,
        server_url: impl Into<String>,
        namespace: impl Into<String>,
        cache_dir: impl Into<PathBuf>,
    ) -> LicensingConfig {
        LicensingConfig {
            verifier,
            server_url: server_url.into(),
            namespace: namespace.into(),
            cache_dir: cache_dir.into(),
            lease_vars: Vec::new(),
            lease_file_vars: Vec::new(),
            key_vars: Vec::new(),
            key_prefixes: Vec::new(),
            renew_interval: Self::DEFAULT_RENEW_INTERVAL,
            first_fetch_timeout: Self::DEFAULT_FIRST_FETCH_TIMEOUT,
            renewal_timeout: Self::DEFAULT_RENEWAL_TIMEOUT,
            ending_soon: Self::DEFAULT_ENDING_SOON,
            exit_wait: Self::DEFAULT_EXIT_WAIT,
            env: Arc::new(|name| std::env::var(name).ok()),
        }
    }

    /// Sets the variables holding an offline key, product-specific first.
    pub fn with_lease_vars<I: IntoIterator<Item = S>, S: Into<String>>(mut self, vars: I) -> Self {
        self.lease_vars = vars.into_iter().map(Into::into).collect();
        self
    }

    /// Sets the variables naming a file with an offline key, product-specific first.
    pub fn with_lease_file_vars<I: IntoIterator<Item = S>, S: Into<String>>(mut self, vars: I) -> Self {
        self.lease_file_vars = vars.into_iter().map(Into::into).collect();
        self
    }

    /// Sets the variables holding a license key, product-specific first.
    pub fn with_key_vars<I: IntoIterator<Item = S>, S: Into<String>>(mut self, vars: I) -> Self {
        self.key_vars = vars.into_iter().map(Into::into).collect();
        self
    }

    /// Sets the license key prefixes this product accepts.
    pub fn with_key_prefixes<I: IntoIterator<Item = S>, S: Into<String>>(mut self, prefixes: I) -> Self {
        self.key_prefixes = prefixes.into_iter().map(Into::into).collect();
        self
    }

    /// Sets `RENEW_INTERVAL`.
    pub fn with_renew_interval(mut self, interval: Duration) -> Self {
        self.renew_interval = interval;
        self
    }

    /// Sets `FIRST_FETCH_TIMEOUT`.
    pub fn with_first_fetch_timeout(mut self, timeout: Duration) -> Self {
        self.first_fetch_timeout = timeout;
        self
    }

    /// Sets the timeout of a background renewal.
    pub fn with_renewal_timeout(mut self, timeout: Duration) -> Self {
        self.renewal_timeout = timeout;
        self
    }

    /// Sets `ENDING_SOON`.
    pub fn with_ending_soon(mut self, ending_soon: Duration) -> Self {
        self.ending_soon = ending_soon;
        self
    }

    /// Sets how long [`Licensing::wait_before_exit`] waits.
    pub fn with_exit_wait(mut self, exit_wait: Duration) -> Self {
        self.exit_wait = exit_wait;
        self
    }

    /// Reads environment variables with `env` instead of the process environment.
    pub fn with_env(mut self, env: impl Fn(&str) -> Option<String> + Send + Sync + 'static) -> Self {
        self.env = Arc::new(env);
        self
    }
}

/// The time, as Unix seconds. Inject one in tests to move time.
pub trait Clock: Send + Sync {
    /// Now, Unix seconds.
    fn now(&self) -> i64;
}

/// The system clock.
#[derive(Debug, Clone, Copy, Default)]
pub struct SystemClock;

impl Clock for SystemClock {
    fn now(&self) -> i64 {
        unix_now()
    }
}

/// A clock that only moves when told to: for tests.
#[derive(Debug, Default)]
pub struct ManualClock(AtomicI64);

impl ManualClock {
    /// A clock showing `now`.
    pub fn new(now: i64) -> ManualClock {
        ManualClock(AtomicI64::new(now))
    }

    /// Sets the time.
    pub fn set(&self, now: i64) {
        self.0.store(now, Ordering::SeqCst);
    }

    /// Moves the time forward by `by`.
    pub fn advance(&self, by: Duration) {
        self.0.fetch_add(i64::try_from(by.as_secs()).unwrap_or(i64::MAX), Ordering::SeqCst);
    }
}

impl Clock for ManualClock {
    fn now(&self) -> i64 {
        self.0.load(Ordering::SeqCst)
    }
}

impl<T: Clock + ?Sized> Clock for Arc<T> {
    fn now(&self) -> i64 {
        (**self).now()
    }
}

/// Where a product keeps the keys its users stored (`licence set`): offline keys or license keys, in order.
///
/// Products usually implement it over the OS keychain or their settings; this crate has [`MemoryKeyStore`] and
/// [`FileKeyStore`].
pub trait KeyStore: Send + Sync {
    /// The stored keys, in the order they are tried. Empty when none is stored.
    fn load(&self) -> io::Result<Vec<String>>;
    /// Replaces the stored keys with `keys`. An empty list removes them all.
    fn save(&self, keys: &[String]) -> io::Result<()>;
}

impl<T: KeyStore + ?Sized> KeyStore for Arc<T> {
    fn load(&self) -> io::Result<Vec<String>> {
        (**self).load()
    }
    fn save(&self, keys: &[String]) -> io::Result<()> {
        (**self).save(keys)
    }
}

/// Keys kept in memory only.
#[derive(Debug, Default)]
pub struct MemoryKeyStore(Mutex<Vec<String>>);

impl MemoryKeyStore {
    /// An empty store.
    pub fn new() -> MemoryKeyStore {
        MemoryKeyStore::default()
    }

    /// A store holding `keys`.
    pub fn with_keys<I: IntoIterator<Item = S>, S: Into<String>>(keys: I) -> MemoryKeyStore {
        MemoryKeyStore(Mutex::new(keys.into_iter().map(Into::into).collect()))
    }
}

impl KeyStore for MemoryKeyStore {
    fn load(&self) -> io::Result<Vec<String>> {
        Ok(self.0.lock().unwrap_or_else(PoisonError::into_inner).clone())
    }
    fn save(&self, keys: &[String]) -> io::Result<()> {
        *self.0.lock().unwrap_or_else(PoisonError::into_inner) = keys.to_vec();
        Ok(())
    }
}

/// Keys in a plain file, one per line, readable by the user only where the OS supports it. Not encrypted: prefer the
/// OS keychain in products.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FileKeyStore {
    path: PathBuf,
}

impl FileKeyStore {
    /// A store in the file at `path`, created on the first save.
    pub fn new(path: impl Into<PathBuf>) -> FileKeyStore {
        FileKeyStore { path: path.into() }
    }

    /// The file's path.
    pub fn path(&self) -> &Path {
        &self.path
    }
}

impl KeyStore for FileKeyStore {
    fn load(&self) -> io::Result<Vec<String>> {
        match fs::read_to_string(&self.path) {
            Ok(text) => Ok(text.lines().map(str::trim).filter(|l| !l.is_empty()).map(str::to_string).collect()),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(Vec::new()),
            Err(e) => Err(e),
        }
    }

    fn save(&self, keys: &[String]) -> io::Result<()> {
        if keys.is_empty() {
            return match fs::remove_file(&self.path) {
                Err(e) if e.kind() != io::ErrorKind::NotFound => Err(e),
                _ => Ok(()),
            };
        }
        let mut text = keys.iter().map(|k| k.trim()).collect::<Vec<_>>().join("\n");
        text.push('\n');
        write_atomic(&self.path, text.as_bytes())
    }
}

/// Where a key came from.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Source {
    /// An offline key in an environment variable.
    LeaseVar {
        /// The variable's name.
        name: String,
    },
    /// An offline key in a file named by an environment variable.
    LeaseFileVar {
        /// The variable's name.
        name: String,
        /// The file it names.
        path: PathBuf,
    },
    /// A license key in an environment variable.
    KeyVar {
        /// The variable's name.
        name: String,
    },
    /// A key in the [`KeyStore`].
    KeyStore {
        /// Its position among the stored keys, from 0.
        index: usize,
    },
}

impl fmt::Display for Source {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Source::LeaseVar { name } => write!(f, "offline key in {name}"),
            Source::LeaseFileVar { name, path } => write!(f, "offline key file {} (from {name})", path.display()),
            Source::KeyVar { name } => write!(f, "license key in {name}"),
            Source::KeyStore { index } => write!(f, "stored key {}", index + 1),
        }
    }
}

/// The kind of key a license came from.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum KeyKind {
    /// An offline key: never renewed; the customer gets a new one from the page.
    OfflineKey,
    /// A license key: its lease is cached and renewed online.
    LicenseKey,
}

/// Why a source gave no license.
#[derive(Debug, Clone, PartialEq)]
pub enum Problem {
    /// An offline key, a lease the server sent, or a cached lease that is not re-fetched (`clock_set_back`) failed
    /// the check.
    Invalid {
        /// The first step that failed.
        reason: Reason,
        /// The claims, when the signature verified: for "expired on …" messages.
        lease: Option<Box<Lease>>,
    },
    /// A file named by a variable, or the key store, could not be read.
    Unreadable {
        /// The error.
        message: String,
    },
    /// A license key whose prefix this product does not accept.
    UnacceptedPrefix,
    /// The server answered `403`: the key no longer grants the product. Its cached lease was deleted.
    NoAccess,
    /// The server answered `400`: not a key it knows.
    Rejected {
        /// The server's `error` code.
        error: String,
    },
    /// No usable cached lease, and the server could not be asked (`429`, `5xx`, timeout, no network).
    Unavailable {
        /// What happened.
        message: String,
    },
}

impl fmt::Display for Problem {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Problem::Invalid { reason: Reason::Expired, lease: Some(lease) } => {
                write!(f, "expired on {}", crate::time::utc_date(lease.exp))
            }
            Problem::Invalid { reason, .. } => f.write_str(reason.description()),
            Problem::Unreadable { message } => write!(f, "can't be read: {message}"),
            Problem::UnacceptedPrefix => f.write_str("not a key for this product"),
            Problem::NoAccess => f.write_str("the license no longer grants this product"),
            Problem::Rejected { error } if error.is_empty() => f.write_str("the server does not know this key"),
            Problem::Rejected { error } => write!(f, "the server does not know this key ({error})"),
            Problem::Unavailable { message } => {
                write!(f, "no usable lease, and the server could not be reached: {message}")
            }
        }
    }
}

/// A source that was tried and gave no license.
#[derive(Debug, Clone, PartialEq)]
pub struct Skipped {
    /// Where the key came from.
    pub source: Source,
    /// Why it gave no license.
    pub problem: Problem,
    /// For a license key: the check's result on the cached lease, when there was one and it wasn't usable.
    pub cached: Option<Box<Verification>>,
}

impl fmt::Display for Skipped {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{}: {}", self.source, self.problem)
    }
}

/// The product is licensed.
#[derive(Debug, Clone, PartialEq)]
#[non_exhaustive]
pub struct License {
    /// The lease that passed the check.
    pub lease: Lease,
    /// The lease as a compact JWS (the offline key, or the cached lease of a license key).
    pub token: String,
    /// Where the key came from.
    pub source: Source,
    /// An offline key or a license key.
    pub kind: KeyKind,
    /// Whether this is an offline key within `ENDING_SOON` of its `exp` (at most that long before it). A license
    /// key's lease is renewed instead, so it is never "ending soon".
    pub ends_soon: bool,
    /// Whether a background renewal was started by this check.
    pub renewal_started: bool,
    /// Sources tried before this one, and why they gave no license.
    pub skipped: Vec<Skipped>,
}

impl License {
    /// The holder text, such as `Jane D. (j•••@example.com)`.
    pub fn holder_text(&self) -> String {
        self.lease.holder_text()
    }
}

/// The product is not licensed.
#[derive(Debug, Clone, PartialEq)]
pub struct Refusal {
    /// Every source that was tried, in order, and why it gave no license. Empty when no key is configured at all.
    pub skipped: Vec<Skipped>,
}

impl Refusal {
    /// Whether no key was found anywhere.
    pub fn no_key(&self) -> bool {
        self.skipped.is_empty()
    }
}

impl fmt::Display for Refusal {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        if self.skipped.is_empty() {
            return f.write_str("no license key or offline key is configured");
        }
        let parts: Vec<String> = self.skipped.iter().map(ToString::to_string).collect();
        f.write_str(&parts.join("; "))
    }
}

impl std::error::Error for Refusal {}

/// What a renewal did.
#[derive(Debug, Clone, PartialEq)]
pub enum Renewal {
    /// `200` and the lease passed the check: it replaced the cached one.
    Renewed(Lease),
    /// `200`, but the lease failed the check: the cached one was kept.
    Invalid {
        /// The first step that failed.
        reason: Reason,
        /// The new lease's claims, when the signature verified.
        lease: Option<Box<Lease>>,
    },
    /// `403`: the cached lease was deleted.
    NoAccess,
    /// `400`: the cached lease was kept.
    Rejected {
        /// The server's `error` code.
        error: String,
    },
    /// No useful answer: the cached lease was kept.
    Unavailable {
        /// What happened.
        message: String,
    },
}

/// A license key accepted by [`Licensing::set_key`] or [`Licensing::add_key`].
#[derive(Debug, Clone, PartialEq)]
pub enum Stored {
    /// An offline key that passed the check.
    OfflineKey(Lease),
    /// A license key whose lease the server issued and that passed the check; the lease is cached.
    LicenseKey(Lease),
    /// A license key stored while the server could not be reached; its lease is fetched at the next check.
    LicenseKeyPending {
        /// What happened.
        message: String,
    },
}

/// Why [`Licensing::set_key`] stored nothing.
#[derive(Debug, Clone, PartialEq)]
pub enum SetKeyError {
    /// The text is empty.
    Empty,
    /// The offline key, or the lease the server sent for the license key, failed the check.
    Invalid {
        /// The first step that failed.
        reason: Reason,
        /// The claims, when the signature verified.
        lease: Option<Box<Lease>>,
    },
    /// A license key whose prefix this product does not accept.
    UnacceptedPrefix,
    /// `403`: the key does not grant the product.
    NoAccess,
    /// `400`: the server does not know the key.
    Rejected {
        /// The server's `error` code.
        error: String,
    },
    /// The key store failed.
    Store(String),
}

impl fmt::Display for SetKeyError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            SetKeyError::Empty => f.write_str("no key given"),
            SetKeyError::Invalid { reason, lease } => Problem::Invalid { reason: *reason, lease: lease.clone() }.fmt(f),
            SetKeyError::UnacceptedPrefix => Problem::UnacceptedPrefix.fmt(f),
            SetKeyError::NoAccess => Problem::NoAccess.fmt(f),
            SetKeyError::Rejected { error } => Problem::Rejected { error: error.clone() }.fmt(f),
            SetKeyError::Store(message) => write!(f, "the key could not be stored: {message}"),
        }
    }
}

impl std::error::Error for SetKeyError {}

/// What the cache holds for one license key: for `licence status`.
#[derive(Debug, Clone, PartialEq)]
pub struct CacheReport {
    /// The lease file's path.
    pub path: PathBuf,
    /// The file's content, when it exists and is readable.
    pub entry: Option<CacheEntry>,
    /// The check's result on the cached lease now, when there is one.
    pub verification: Option<Verification>,
}

/// Builds a [`Licensing`].
pub struct LicensingBuilder {
    config: LicensingConfig,
    store: Option<Arc<dyn KeyStore>>,
    client: Option<LeaseClient>,
    clock: Option<Arc<dyn Clock>>,
}

impl fmt::Debug for LicensingBuilder {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("LicensingBuilder").field("config", &self.config).finish_non_exhaustive()
    }
}

impl LicensingBuilder {
    /// Where stored keys are kept. Default: a [`MemoryKeyStore`].
    pub fn key_store(mut self, store: impl KeyStore + 'static) -> Self {
        self.store = Some(Arc::new(store));
        self
    }

    /// The client that asks for leases. Default: [`LeaseClient::new`] for the configured server (needs the
    /// `client` feature).
    pub fn client(mut self, client: LeaseClient) -> Self {
        self.client = Some(client);
        self
    }

    /// The clock. Default: [`SystemClock`].
    pub fn clock(mut self, clock: impl Clock + 'static) -> Self {
        self.clock = Some(Arc::new(clock));
        self
    }

    /// Checks the configuration and builds.
    pub fn build(self) -> Result<Licensing, ConfigError> {
        let config = self.config;
        let verifier = Verifier::new(config.verifier.clone())?;
        if config.namespace.is_empty() {
            return Err(ConfigError::Missing("namespace"));
        }
        if config.cache_dir.as_os_str().is_empty() {
            return Err(ConfigError::Missing("cache_dir"));
        }
        let client = match self.client {
            Some(client) => client,
            #[cfg(feature = "client")]
            None if !config.server_url.is_empty() => LeaseClient::new(config.server_url.clone()),
            None => return Err(ConfigError::Missing("server_url or client")),
        };
        Ok(Licensing {
            inner: Arc::new(Inner {
                verifier,
                client,
                cache: LeaseCache::new(&config.cache_dir, &config.namespace),
                last_seen: LastSeen::new(&config.cache_dir, &config.namespace),
                store: self.store.unwrap_or_else(|| Arc::new(MemoryKeyStore::new())),
                clock: self.clock.unwrap_or_else(|| Arc::new(SystemClock)),
                renewals: Renewals::default(),
                config,
            }),
        })
    }
}

#[derive(Default)]
struct Renewals {
    running: Mutex<usize>,
    idle: Condvar,
}

struct Inner {
    config: LicensingConfig,
    verifier: Verifier,
    client: LeaseClient,
    cache: LeaseCache,
    last_seen: LastSeen,
    store: Arc<dyn KeyStore>,
    clock: Arc<dyn Clock>,
    renewals: Renewals,
}

/// Decides whether the product is licensed, and keeps license keys' leases renewed. Cheap to clone; clones share
/// their state, including background renewals.
#[derive(Clone)]
pub struct Licensing {
    inner: Arc<Inner>,
}

impl fmt::Debug for Licensing {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Licensing").field("config", &self.inner.config).finish_non_exhaustive()
    }
}

impl Licensing {
    /// Starts building from `config`.
    pub fn builder(config: LicensingConfig) -> LicensingBuilder {
        LicensingBuilder { config, store: None, client: None, clock: None }
    }

    /// The configuration.
    pub fn config(&self) -> &LicensingConfig {
        &self.inner.config
    }

    /// The verifier.
    pub fn verifier(&self) -> &Verifier {
        &self.inner.verifier
    }

    /// The client.
    pub fn client(&self) -> &LeaseClient {
        &self.inner.client
    }

    /// The lease cache.
    pub fn cache(&self) -> &LeaseCache {
        &self.inner.cache
    }

    /// The last-seen record.
    pub fn last_seen(&self) -> &LastSeen {
        &self.inner.last_seen
    }

    /// The key store.
    pub fn key_store(&self) -> &dyn KeyStore {
        &*self.inner.store
    }

    /// Now, by the configured clock.
    pub fn now(&self) -> i64 {
        self.inner.clock.now()
    }

    /// Runs the check on `token` now, with the recorded `last_seen`. Records nothing.
    pub fn verify(&self, token: &str) -> Verification {
        self.inner.verifier.verify(token, self.now(), self.inner.last_seen.get())
    }

    /// Is the product licensed? Tries every source in order and returns the first that passes the check.
    ///
    /// Never waits on the network when a license key's cached lease is valid; renews it in the background once
    /// `RENEW_INTERVAL` has passed since the last attempt. With no usable lease, asks the server, waiting at most
    /// `FIRST_FETCH_TIMEOUT`. On success, records `last_seen`.
    pub fn check(&self) -> Result<License, Refusal> {
        let inner = &self.inner;
        let now = inner.clock.now();
        let last_seen = inner.last_seen.get();
        let mut skipped = Vec::new();
        let mut found = None;

        let var = |name: &str| (inner.config.env)(name).map(|v| v.trim().to_string()).filter(|v| !v.is_empty());
        'sources: {
            for name in &inner.config.lease_vars {
                if let Some(token) = var(name) {
                    let source = Source::LeaseVar { name: name.clone() };
                    match self.offline_key(&token, source, now, last_seen) {
                        Ok(license) => {
                            found = Some(license);
                            break 'sources;
                        }
                        Err(s) => skipped.push(s),
                    }
                }
            }
            for name in &inner.config.lease_file_vars {
                if let Some(path) = var(name) {
                    let source = Source::LeaseFileVar { name: name.clone(), path: PathBuf::from(&path) };
                    let result = match fs::read_to_string(&path) {
                        Ok(token) => self.offline_key(&token, source, now, last_seen),
                        Err(e) => Err(Skipped {
                            source,
                            problem: Problem::Unreadable { message: e.to_string() },
                            cached: None,
                        }),
                    };
                    match result {
                        Ok(license) => {
                            found = Some(license);
                            break 'sources;
                        }
                        Err(s) => skipped.push(s),
                    }
                }
            }
            for name in &inner.config.key_vars {
                if let Some(key) = var(name) {
                    match self.license_key(&key, Source::KeyVar { name: name.clone() }, now, last_seen) {
                        Ok(license) => {
                            found = Some(license);
                            break 'sources;
                        }
                        Err(s) => skipped.push(s),
                    }
                }
            }
            let stored = match inner.store.load() {
                Ok(keys) => keys,
                Err(e) => {
                    skipped.push(Skipped {
                        source: Source::KeyStore { index: 0 },
                        problem: Problem::Unreadable { message: e.to_string() },
                        cached: None,
                    });
                    Vec::new()
                }
            };
            for (index, text) in stored.iter().enumerate() {
                let text = text.trim();
                if text.is_empty() {
                    continue;
                }
                let source = Source::KeyStore { index };
                let result = if looks_like_offline_key(text) {
                    self.offline_key(text, source, now, last_seen)
                } else {
                    self.license_key(text, source, now, last_seen)
                };
                match result {
                    Ok(license) => {
                        found = Some(license);
                        break 'sources;
                    }
                    Err(s) => skipped.push(s),
                }
            }
        }

        match found {
            Some(mut license) => {
                // A read-only cache directory must not stop a licensed product.
                let _ = inner.last_seen.record(inner.clock.now().max(now));
                license.ends_soon =
                    license.kind == KeyKind::OfflineKey && license.lease.ends_within(now, inner.config.ending_soon);
                license.skipped = skipped;
                Ok(license)
            }
            None => Err(Refusal { skipped }),
        }
    }

    fn offline_key(&self, token: &str, source: Source, now: i64, last_seen: Option<i64>) -> Result<License, Skipped> {
        match self.inner.verifier.verify(token, now, last_seen) {
            Verification::Valid(lease) => Ok(License {
                lease,
                token: token.trim().to_string(),
                source,
                kind: KeyKind::OfflineKey,
                ends_soon: false,
                renewal_started: false,
                skipped: Vec::new(),
            }),
            Verification::Invalid { reason, lease } => {
                Err(Skipped { source, problem: Problem::Invalid { reason, lease }, cached: None })
            }
        }
    }

    fn key_prefix_accepted(&self, key: &str) -> bool {
        let prefixes = &self.inner.config.key_prefixes;
        prefixes.is_empty() || prefixes.iter().any(|p| key.starts_with(p.as_str()))
    }

    fn license_key(&self, key: &str, source: Source, now: i64, last_seen: Option<i64>) -> Result<License, Skipped> {
        let inner = &self.inner;
        if !self.key_prefix_accepted(key) {
            return Err(Skipped { source, problem: Problem::UnacceptedPrefix, cached: None });
        }
        let entry = inner.cache.load(key).unwrap_or_default();
        let cached = entry.lease.as_deref().map(|token| (token, inner.verifier.verify(token, now, last_seen)));
        let license = |lease: Lease, token: &str, renewal_started: bool| License {
            lease,
            token: token.to_string(),
            source: source.clone(),
            kind: KeyKind::LicenseKey,
            ends_soon: false,
            renewal_started,
            skipped: Vec::new(),
        };
        let cached = match cached {
            Some((token, Verification::Valid(lease))) => {
                let interval = i64::try_from(inner.config.renew_interval.as_secs()).unwrap_or(i64::MAX);
                let due = now.saturating_sub(entry.renewal_attempted_at) >= interval;
                let started = due && self.start_renewal(key, now);
                return Ok(license(lease, token, started));
            }
            Some((_, Verification::Invalid { reason: Reason::ClockSetBack, lease })) => {
                // A fresh lease would fail the same way: don't ask the server.
                return Err(Skipped {
                    source,
                    problem: Problem::Invalid { reason: Reason::ClockSetBack, lease },
                    cached: None,
                });
            }
            Some((_, verification)) => Some(Box::new(verification)),
            None => None,
        };
        self.record_attempt(key, now);
        let skipped = |problem| Skipped { source: source.clone(), problem, cached: cached.clone() };
        match self.request_and_apply(key, inner.config.first_fetch_timeout) {
            (Renewal::Renewed(lease), Some(token)) => Ok(license(lease, &token, false)),
            (Renewal::Renewed(_), None) => unreachable!("a renewed lease comes with its token"),
            (Renewal::Invalid { reason, lease }, _) => Err(skipped(Problem::Invalid { reason, lease })),
            (Renewal::NoAccess, _) => Err(skipped(Problem::NoAccess)),
            (Renewal::Rejected { error }, _) => Err(skipped(Problem::Rejected { error })),
            (Renewal::Unavailable { message }, _) => Err(skipped(Problem::Unavailable { message })),
        }
    }

    /// Writes `renewal_attempted_at = now` before a request, keeping the rest of the file.
    fn record_attempt(&self, key: &str, now: i64) {
        let cache = &self.inner.cache;
        let mut entry = cache.load(key).unwrap_or_default();
        entry.renewal_attempted_at = now;
        let _ = cache.store(key, &entry);
    }

    /// Asks the server and updates the cache with the answer. Returns the new token when the lease was renewed.
    fn request_and_apply(&self, key: &str, timeout: Duration) -> (Renewal, Option<String>) {
        let inner = &self.inner;
        let response = inner.client.request_lease_within(key, false, timeout);
        let mut entry = inner.cache.load(key).unwrap_or_default();
        let (renewal, token) = match response {
            LeaseResponse::Issued { lease: token, .. } => {
                entry.last_result = Some(LastResult::Issued);
                match inner.verifier.verify(&token, inner.clock.now(), inner.last_seen.get()) {
                    Verification::Valid(lease) => {
                        entry.lease = Some(token.clone());
                        (Renewal::Renewed(lease), Some(token))
                    }
                    Verification::Invalid { reason, lease } => (Renewal::Invalid { reason, lease }, None),
                }
            }
            LeaseResponse::NoAccess => {
                entry.lease = None;
                entry.last_result = Some(LastResult::NoAccess);
                (Renewal::NoAccess, None)
            }
            LeaseResponse::Rejected { error } => {
                entry.last_result = Some(LastResult::Rejected);
                (Renewal::Rejected { error }, None)
            }
            LeaseResponse::Unavailable { message, .. } => {
                entry.last_result = Some(LastResult::Unavailable);
                (Renewal::Unavailable { message }, None)
            }
        };
        let _ = inner.cache.store(key, &entry);
        (renewal, token)
    }

    /// Renews `key`'s lease now, whether or not it is due: records the attempt, asks the server (waiting at most
    /// `FIRST_FETCH_TIMEOUT`) and updates the cache. For a "refresh" command.
    pub fn renew(&self, key: &str) -> Renewal {
        let key = key.trim();
        self.record_attempt(key, self.now());
        self.request_and_apply(key, self.inner.config.first_fetch_timeout).0
    }

    /// Records the attempt, then renews on a background thread. Returns whether the thread started.
    fn start_renewal(&self, key: &str, now: i64) -> bool {
        self.record_attempt(key, now);
        let renewals = &self.inner.renewals;
        *renewals.running.lock().unwrap_or_else(PoisonError::into_inner) += 1;
        let this = self.clone();
        let key = key.to_string();
        let spawned = std::thread::Builder::new().name("polar-offline-licenses-renewal".into()).spawn(move || {
            let _ = this.request_and_apply(&key, this.inner.config.renewal_timeout);
            this.renewal_done();
        });
        if spawned.is_err() {
            self.renewal_done();
        }
        spawned.is_ok()
    }

    fn renewal_done(&self) {
        let renewals = &self.inner.renewals;
        let mut running = renewals.running.lock().unwrap_or_else(PoisonError::into_inner);
        *running = running.saturating_sub(1);
        if *running == 0 {
            renewals.idle.notify_all();
        }
    }

    /// Waits until no background renewal is running, at most `timeout`. Returns whether none is running.
    pub fn await_idle(&self, timeout: Duration) -> bool {
        let renewals = &self.inner.renewals;
        let deadline = Instant::now() + timeout;
        let mut running = renewals.running.lock().unwrap_or_else(PoisonError::into_inner);
        while *running > 0 {
            let left = deadline.saturating_duration_since(Instant::now());
            if left.is_zero() {
                return false;
            }
            running = renewals.idle.wait_timeout(running, left).unwrap_or_else(PoisonError::into_inner).0;
        }
        true
    }

    /// Waits for a background renewal at most the configured exit wait (2 seconds by default). Call it before a CLI
    /// exits, so a renewal in flight can finish. Returns whether none is running.
    pub fn wait_before_exit(&self) -> bool {
        self.await_idle(self.inner.config.exit_wait)
    }

    /// Stores `text`, an offline key or a license key, in place of every stored key (`licence set`).
    ///
    /// An offline key is stored only if it passes the check; no request is made. A license key is refused locally
    /// when its prefix isn't accepted, then sent to the server: it is stored with its lease when the server issues a
    /// lease that passes the check, stored without one when the server can't be reached, and not stored when the
    /// server or the check refuses it.
    pub fn set_key(&self, text: &str) -> Result<Stored, SetKeyError> {
        self.store_key(text, true)
    }

    /// As [`set_key`](Self::set_key), but keeps the keys already stored and adds this one after them.
    pub fn add_key(&self, text: &str) -> Result<Stored, SetKeyError> {
        self.store_key(text, false)
    }

    fn store_key(&self, text: &str, replace: bool) -> Result<Stored, SetKeyError> {
        let inner = &self.inner;
        let text = text.trim();
        if text.is_empty() {
            return Err(SetKeyError::Empty);
        }
        let now = inner.clock.now();
        let stored = if looks_like_offline_key(text) {
            match inner.verifier.verify(text, now, inner.last_seen.get()) {
                Verification::Valid(lease) => Stored::OfflineKey(lease),
                Verification::Invalid { reason, lease } => return Err(SetKeyError::Invalid { reason, lease }),
            }
        } else {
            if !self.key_prefix_accepted(text) {
                return Err(SetKeyError::UnacceptedPrefix);
            }
            match inner.client.request_lease_within(text, false, inner.config.first_fetch_timeout) {
                LeaseResponse::Issued { lease: token, .. } => {
                    match inner.verifier.verify(&token, inner.clock.now(), inner.last_seen.get()) {
                        Verification::Valid(lease) => {
                            let entry = CacheEntry {
                                lease: Some(token),
                                renewal_attempted_at: now,
                                last_result: Some(LastResult::Issued),
                            };
                            let _ = inner.cache.store(text, &entry);
                            Stored::LicenseKey(lease)
                        }
                        Verification::Invalid { reason, lease } => {
                            return Err(SetKeyError::Invalid { reason, lease });
                        }
                    }
                }
                LeaseResponse::NoAccess => {
                    let _ = inner.cache.remove(text);
                    return Err(SetKeyError::NoAccess);
                }
                LeaseResponse::Rejected { error } => return Err(SetKeyError::Rejected { error }),
                LeaseResponse::Unavailable { message, .. } => Stored::LicenseKeyPending { message },
            }
        };
        let old = inner.store.load().unwrap_or_default();
        let keys = if replace {
            for key in old.iter().filter(|k| k.trim() != text && !looks_like_offline_key(k)) {
                let _ = inner.cache.remove(key);
            }
            vec![text.to_string()]
        } else {
            let mut keys: Vec<String> = old.into_iter().filter(|k| k.trim() != text).collect();
            keys.push(text.to_string());
            keys
        };
        inner.store.save(&keys).map_err(|e| SetKeyError::Store(e.to_string()))?;
        if matches!(stored, Stored::OfflineKey(_) | Stored::LicenseKey(_)) {
            let _ = inner.last_seen.record(now);
        }
        Ok(stored)
    }

    /// Removes `text` from the stored keys, and its cached lease if it is a license key. Returns whether it was
    /// stored.
    pub fn remove_key(&self, text: &str) -> io::Result<bool> {
        let text = text.trim();
        let keys = self.inner.store.load()?;
        let kept: Vec<String> = keys.iter().filter(|k| k.trim() != text).cloned().collect();
        let found = kept.len() != keys.len();
        if found {
            self.inner.store.save(&kept)?;
        }
        if !looks_like_offline_key(text) {
            self.inner.cache.remove(text)?;
        }
        Ok(found)
    }

    /// Removes every stored key and the cached leases of the license keys among them (`licence clear`).
    pub fn clear(&self) -> io::Result<()> {
        for key in self.inner.store.load()? {
            if !looks_like_offline_key(&key) {
                self.inner.cache.remove(&key)?;
            }
        }
        self.inner.store.save(&[])
    }

    /// The path of the lease file for the license key `key`, whether or not it exists.
    pub fn cache_file(&self, key: &str) -> PathBuf {
        self.inner.cache.path(key)
    }

    /// What the cache holds for the license key `key`: the file, its content, and the check's result on its lease.
    pub fn describe(&self, key: &str) -> CacheReport {
        let entry = self.inner.cache.load(key);
        let verification = entry.as_ref().and_then(|e| e.lease.as_deref()).map(|token| self.verify(token));
        CacheReport { path: self.cache_file(key), entry, verification }
    }
}
