//! Check offline keys (leases) issued by a [polar-offline-licenses] server, and keep them renewed.
//!
//! An offline key is a compact JWS signed with Ed25519 that a server makes from a [Polar](https://polar.sh) license
//! key. Products check it on every licensed operation, with no network. This crate implements
//! [docs/validating.md] in three layers; use only the one you need:
//!
//! | Layer | Module | Does | Network | Disk |
//! |---|---|---|---|---|
//! | verify | [`verify`] | the check: format, signature, version, environment, products, time | no | no |
//! | client | [`client`] | `POST /v1/lease` and `GET /v1/info` | yes | no |
//! | licensing | [`licensing`], [`cache`] | finds keys in order, caches leases, renews them in the background, records `last_seen` | yes | yes |
//!
//! Nothing here is specific to one product: public keys, environment, products, server URL, variable names and the
//! cache directory are all settings. [`Deployments`] has the built-in ones of this repository's own deployment.
//!
//! # Checking an offline key
//!
//! ```
//! use polar_offline_licenses::{Deployments, Verification, Verifier, VerifierConfig};
//!
//! // A built-in deployment's keys and environment...
//! let sandbox = Deployments::get("sandbox").expect("built in");
//! let verifier = Verifier::new(sandbox.verifier_config(["all", "review"]))?;
//! // ...or your own.
//! let _own = VerifierConfig::new("production")
//!     .with_public_key("production-2027-01", "<raw Ed25519 public key, base64url>")
//!     .with_accepted_products(["all", "review"]);
//! match verifier.verify("not.a.key", polar_offline_licenses::unix_now(), None) {
//!     Verification::Valid(lease) => println!("Licensed to {}", lease.holder_text()),
//!     Verification::Invalid { reason, .. } => println!("refused: {reason}"),
//! }
//! # Ok::<(), polar_offline_licenses::ConfigError>(())
//! ```
//!
//! # Features
//!
//! - `client` (default): [`UreqTransport`], the default HTTP transport, using `ureq` with
//!   `rustls`. Without it, give [`LeaseClient`] your own [`Transport`].
//! - `integration`: builds the integration tests against a sandbox server (`sdk/TESTING.md` in the repository).
//!
//! [polar-offline-licenses]: https://github.com/kurkik/polar-offline-licenses
//! [docs/validating.md]: https://github.com/kurkik/polar-offline-licenses/blob/master/docs/validating.md

#![forbid(unsafe_code)]
#![warn(missing_docs)]

pub mod cache;
pub mod client;
pub mod deployments;
pub mod licensing;
mod time;
pub mod verify;

pub use cache::{CacheEntry, LastResult, LastSeen, LeaseCache};
#[cfg(feature = "client")]
pub use client::UreqTransport;
pub use client::{
    HttpRequest, HttpResponse, Info, InfoError, LeaseClient, LeaseResponse, Transport, TransportError,
    TransportErrorKind, lease_request,
};
pub use deployments::{Deployment, Deployments};
pub use licensing::{
    CacheReport, Clock, FileKeyStore, KeyKind, KeyStore, License, Licensing, LicensingBuilder, LicensingConfig,
    ManualClock, MemoryKeyStore, Problem, Refusal, Renewal, SetKeyError, Skipped, Source, Stored, SystemClock,
};
pub use time::{unix_now, utc_date};
pub use verify::{
    ConfigError, Holder, Lease, Reason, Verification, Verifier, VerifierConfig, holder_text, looks_like_offline_key,
};
