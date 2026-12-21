//! The check: is a token a lease this product accepts right now? No network, no disk.
//!
//! Implements docs/validating.md § The check. The first step that fails gives the [`Reason`]; the order is fixed and
//! shared by every SDK.

use std::collections::BTreeMap;
use std::fmt;
use std::time::Duration;

use base64::Engine;
use base64::alphabet::URL_SAFE;
use base64::engine::{DecodePaddingMode, GeneralPurpose, GeneralPurposeConfig};
use ed25519_dalek::{Signature, VerifyingKey};
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};

/// base64url without padding. Trailing bits are allowed, as JavaScript's and Java's decoders allow them.
const B64: GeneralPurpose = GeneralPurpose::new(
    &URL_SAFE,
    GeneralPurposeConfig::new()
        .with_encode_padding(false)
        .with_decode_padding_mode(DecodePaddingMode::RequireNone)
        .with_decode_allow_trailing_bits(true),
);

/// The largest integer JSON readers in every SDK agree on (2^53 − 1).
const MAX_SAFE_INTEGER: i64 = (1 << 53) - 1;

/// Why a token was refused: the first step of the check that failed, in the order the steps run.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub enum Reason {
    /// Not three non-empty unpadded base64url parts; header or payload not a JSON object; a claim of the wrong type.
    Malformed,
    /// The header's `alg` is not `EdDSA`.
    UnsupportedAlgorithm,
    /// No `kid`, or one that is not among the trusted public keys.
    UnknownKey,
    /// The signature does not verify, including one that is not 64 bytes.
    BadSignature,
    /// `v` is not the number `1`.
    UnsupportedVersion,
    /// `env` differs from this product's environment.
    WrongEnvironment,
    /// None of the lease's products is accepted by this product.
    NoAcceptedProduct,
    /// `iat` is more than the clock skew ahead of now.
    IssuedInFuture,
    /// Now is more than the clock skew before the last time the check passed here.
    ClockSetBack,
    /// Now is at or after `exp`.
    Expired,
}

impl Reason {
    /// Every reason, in the order the check's steps run.
    pub const ALL: [Reason; 10] = [
        Reason::Malformed,
        Reason::UnsupportedAlgorithm,
        Reason::UnknownKey,
        Reason::BadSignature,
        Reason::UnsupportedVersion,
        Reason::WrongEnvironment,
        Reason::NoAcceptedProduct,
        Reason::IssuedInFuture,
        Reason::ClockSetBack,
        Reason::Expired,
    ];

    /// The code shared by every SDK, such as `no_accepted_product`.
    pub fn code(self) -> &'static str {
        match self {
            Reason::Malformed => "malformed",
            Reason::UnsupportedAlgorithm => "unsupported_algorithm",
            Reason::UnknownKey => "unknown_key",
            Reason::BadSignature => "bad_signature",
            Reason::UnsupportedVersion => "unsupported_version",
            Reason::WrongEnvironment => "wrong_environment",
            Reason::NoAcceptedProduct => "no_accepted_product",
            Reason::IssuedInFuture => "issued_in_future",
            Reason::ClockSetBack => "clock_set_back",
            Reason::Expired => "expired",
        }
    }

    /// The reason for a code, or `None` for an unknown code.
    pub fn from_code(code: &str) -> Option<Reason> {
        Reason::ALL.into_iter().find(|r| r.code() == code)
    }

    /// A short English explanation, for messages.
    pub fn description(self) -> &'static str {
        match self {
            Reason::Malformed => "not a valid offline key",
            Reason::UnsupportedAlgorithm => "signed with an unsupported algorithm",
            Reason::UnknownKey => "signed with a key this product does not know",
            Reason::BadSignature => "the signature is not valid",
            Reason::UnsupportedVersion => "a format version this product cannot read",
            Reason::WrongEnvironment => "issued for another environment",
            Reason::NoAcceptedProduct => "not for this product",
            Reason::IssuedInFuture => "issued in the future; check this machine's clock",
            Reason::ClockSetBack => "this machine's clock is earlier than when the license was last checked here",
            Reason::Expired => "expired",
        }
    }
}

impl fmt::Display for Reason {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.code())
    }
}

/// Who the license belongs to. Shown by products, so a shared key is visible.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct Holder {
    /// The customer's name, when Polar has one.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    /// The customer's email, masked: first character of the local part, `•••`, `@`, the full domain.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub email_masked: Option<String>,
}

impl Holder {
    /// The holder text: `name (email_masked)`, or whichever of the two exists, or empty. See [`holder_text`].
    pub fn text(&self) -> String {
        holder_text(self)
    }
}

/// The holder text: `Jane D. (j•••@example.com)`, or whichever of the two exists, or an empty string. Products add
/// their name and the date around it. An empty name or email counts as absent.
pub fn holder_text(holder: &Holder) -> String {
    let name = holder.name.as_deref().filter(|s| !s.is_empty());
    let email = holder.email_masked.as_deref().filter(|s| !s.is_empty());
    match (name, email) {
        (Some(n), Some(e)) => format!("{n} ({e})"),
        (Some(n), None) => n.to_string(),
        (None, Some(e)) => e.to_string(),
        (None, None) => String::new(),
    }
}

/// The claims of a lease (docs/offline-key-format.md). Serializes back to the same JSON, unknown claims included.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Lease {
    /// Format version, always `1` for a lease that passed the check.
    pub v: u32,
    /// The environment the lease was issued in, such as `production` or `sandbox`.
    pub env: String,
    /// Polar's id of the license key (never the key itself).
    pub lic: String,
    /// Product codes the lease unlocks.
    pub products: Vec<String>,
    /// Who the license belongs to.
    pub holder: Holder,
    /// Why `exp` is what it is: `renewing`, `period_end`, `trial`, `past_due`, `manual`, or a newer value.
    pub basis: String,
    /// Issued at, Unix seconds, by the server's clock.
    pub iat: i64,
    /// Not valid at or after this time, Unix seconds.
    pub exp: i64,
    /// Claims this SDK does not know, kept as they were.
    #[serde(flatten)]
    pub other: Map<String, Value>,
}

impl Lease {
    /// The holder text, see [`holder_text`].
    pub fn holder_text(&self) -> String {
        holder_text(&self.holder)
    }

    /// Whether `exp` is at most `within` after `now`: the holder line then says the offline key ends soon.
    pub fn ends_within(&self, now: i64, within: Duration) -> bool {
        self.exp.saturating_sub(now) <= secs(within)
    }

    /// Whether the lease names `product`.
    pub fn has_product(&self, product: &str) -> bool {
        self.products.iter().any(|p| p == product)
    }

    /// Reads the claims from a JSON object, checking every type the check requires. `v` is not checked here.
    fn from_json(map: &Map<String, Value>) -> Option<Lease> {
        let string = |name: &str| map.get(name)?.as_str().map(str::to_string);
        let products = map
            .get("products")?
            .as_array()?
            .iter()
            .map(|p| p.as_str().map(str::to_string))
            .collect::<Option<Vec<_>>>()?;
        let holder = map.get("holder")?.as_object()?;
        let optional = |name: &str| match holder.get(name) {
            None => Some(None),
            Some(v) => v.as_str().map(|s| Some(s.to_string())),
        };
        let holder = Holder { name: optional("name")?, email_masked: optional("email_masked")? };
        let lease = Lease {
            v: 1,
            env: string("env")?,
            lic: string("lic")?,
            products,
            holder,
            basis: string("basis")?,
            iat: integer(map.get("iat")?)?,
            exp: integer(map.get("exp")?)?,
            other: map
                .iter()
                .filter(|(k, _)| !KNOWN_CLAIMS.contains(&k.as_str()))
                .map(|(k, v)| (k.clone(), v.clone()))
                .collect(),
        };
        Some(lease)
    }
}

const KNOWN_CLAIMS: [&str; 8] = ["v", "env", "lic", "products", "holder", "basis", "iat", "exp"];

/// A JSON number that is an integer JavaScript can hold exactly (`Number.isSafeInteger`); `1.0` counts.
fn integer(value: &Value) -> Option<i64> {
    let n = value.as_number()?;
    let i = if let Some(i) = n.as_i64() {
        i
    } else {
        let f = n.as_f64()?;
        if f.fract() != 0.0 || f.abs() > MAX_SAFE_INTEGER as f64 {
            return None;
        }
        f as i64
    };
    (i.abs() <= MAX_SAFE_INTEGER).then_some(i)
}

fn secs(d: Duration) -> i64 {
    i64::try_from(d.as_secs()).unwrap_or(i64::MAX)
}

/// The result of the check.
#[derive(Debug, Clone, PartialEq)]
pub enum Verification {
    /// The lease passed every step.
    Valid(Lease),
    /// A step failed.
    Invalid {
        /// The first step that failed.
        reason: Reason,
        /// The claims, when the signature verified and they could be read: for messages such as "expired on …".
        /// Never trust them for anything else.
        lease: Option<Box<Lease>>,
    },
}

impl Verification {
    /// Whether the lease passed the check.
    pub fn is_valid(&self) -> bool {
        matches!(self, Verification::Valid(_))
    }

    /// The reason the check failed, or `None` when it passed.
    pub fn reason(&self) -> Option<Reason> {
        match self {
            Verification::Valid(_) => None,
            Verification::Invalid { reason, .. } => Some(*reason),
        }
    }

    /// The claims: of a valid lease, or of an invalid one whose signature verified.
    pub fn lease(&self) -> Option<&Lease> {
        match self {
            Verification::Valid(lease) => Some(lease),
            Verification::Invalid { lease, .. } => lease.as_deref(),
        }
    }

    /// The valid lease, or the reason it was refused.
    pub fn into_result(self) -> Result<Lease, Reason> {
        match self {
            Verification::Valid(lease) => Ok(lease),
            Verification::Invalid { reason, .. } => Err(reason),
        }
    }

    fn invalid(reason: Reason) -> Verification {
        Verification::Invalid { reason, lease: None }
    }
}

/// What a product trusts: its public keys, environment and products, and the clock skew it tolerates.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub struct VerifierConfig {
    /// `kid` → raw Ed25519 public key, base64url (the JWK `x` value). Ship the current key and the next one.
    pub public_keys: BTreeMap<String, String>,
    /// The environment leases must be issued in, such as `production`, or `sandbox` in sandbox builds.
    pub env: String,
    /// Product codes this product accepts; a lease must name at least one.
    pub accepted_products: Vec<String>,
    /// Tolerance for `iat` in the future and for the clock-rollback check. Default 5 minutes.
    pub clock_skew: Duration,
}

impl VerifierConfig {
    /// The default clock skew: 5 minutes.
    pub const DEFAULT_CLOCK_SKEW: Duration = Duration::from_secs(5 * 60);

    /// A configuration for `env` with no keys and no products yet.
    pub fn new(env: impl Into<String>) -> VerifierConfig {
        VerifierConfig {
            public_keys: BTreeMap::new(),
            env: env.into(),
            accepted_products: Vec::new(),
            clock_skew: Self::DEFAULT_CLOCK_SKEW,
        }
    }

    /// Trusts `public_key` (raw Ed25519, base64url) for signatures whose header names `kid`.
    pub fn with_public_key(mut self, kid: impl Into<String>, public_key: impl Into<String>) -> VerifierConfig {
        self.public_keys.insert(kid.into(), public_key.into());
        self
    }

    /// Adds product codes this product accepts.
    pub fn with_accepted_products<I, S>(mut self, products: I) -> VerifierConfig
    where
        I: IntoIterator<Item = S>,
        S: Into<String>,
    {
        self.accepted_products.extend(products.into_iter().map(Into::into));
        self
    }

    /// Sets the clock skew.
    pub fn with_clock_skew(mut self, clock_skew: Duration) -> VerifierConfig {
        self.clock_skew = clock_skew;
        self
    }
}

/// A configuration that cannot work.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub enum ConfigError {
    /// No public keys, so nothing would ever verify.
    NoPublicKeys,
    /// A public key is not 32 bytes of base64url, or not a valid Ed25519 point.
    InvalidPublicKey {
        /// The key's `kid`.
        kid: String,
    },
    /// No accepted products, so nothing would ever verify.
    NoAcceptedProducts,
    /// A setting is missing or empty.
    Missing(&'static str),
}

impl fmt::Display for ConfigError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            ConfigError::NoPublicKeys => f.write_str("no public keys are configured"),
            ConfigError::InvalidPublicKey { kid } => {
                write!(f, "public key {kid} is not a raw Ed25519 key in base64url")
            }
            ConfigError::NoAcceptedProducts => f.write_str("no accepted products are configured"),
            ConfigError::Missing(what) => write!(f, "{what} is not configured"),
        }
    }
}

impl std::error::Error for ConfigError {}

/// Runs the check. Cheap to clone; never touches the network or the disk.
#[derive(Debug, Clone)]
pub struct Verifier {
    keys: BTreeMap<String, VerifyingKey>,
    env: String,
    accepted_products: Vec<String>,
    clock_skew: i64,
}

impl Verifier {
    /// A verifier for `config`; fails when a public key can't be read or nothing could ever verify.
    pub fn new(config: VerifierConfig) -> Result<Verifier, ConfigError> {
        if config.public_keys.is_empty() {
            return Err(ConfigError::NoPublicKeys);
        }
        if config.accepted_products.is_empty() {
            return Err(ConfigError::NoAcceptedProducts);
        }
        let mut keys = BTreeMap::new();
        for (kid, key) in config.public_keys {
            let bytes = decode(key.trim())
                .and_then(|b| <[u8; 32]>::try_from(b).ok())
                .and_then(|b| VerifyingKey::from_bytes(&b).ok());
            match bytes {
                Some(k) => keys.insert(kid, k),
                None => return Err(ConfigError::InvalidPublicKey { kid }),
            };
        }
        Ok(Verifier {
            keys,
            env: config.env,
            accepted_products: config.accepted_products,
            clock_skew: secs(config.clock_skew),
        })
    }

    /// The environment leases must be issued in.
    pub fn env(&self) -> &str {
        &self.env
    }

    /// The product codes this verifier accepts.
    pub fn accepted_products(&self) -> &[String] {
        &self.accepted_products
    }

    /// Checks `token` at `now` (Unix seconds), given the last time the check passed here (`last_seen`), if known.
    ///
    /// Surrounding whitespace is trimmed. Never panics and never fails for bad input: a bad token is
    /// [`Verification::Invalid`]. The signature is checked with `verify_strict` (RFC 8032, no small-order keys or
    /// non-canonical signatures).
    pub fn verify(&self, token: &str, now: i64, last_seen: Option<i64>) -> Verification {
        let token = token.trim();
        let parts: Vec<&str> = token.split('.').collect();
        let [h, p, s] = parts[..] else {
            return Verification::invalid(Reason::Malformed);
        };
        let (Some(header), Some(payload), Some(signature)) = (decode(h), decode(p), decode(s)) else {
            return Verification::invalid(Reason::Malformed);
        };
        let Some(Value::Object(header)) = json(&header) else {
            return Verification::invalid(Reason::Malformed);
        };
        if header.get("alg").and_then(Value::as_str) != Some("EdDSA") {
            return Verification::invalid(Reason::UnsupportedAlgorithm);
        }
        let Some(key) = header.get("kid").and_then(Value::as_str).and_then(|kid| self.keys.get(kid)) else {
            return Verification::invalid(Reason::UnknownKey);
        };
        let Ok(signature) = Signature::from_slice(&signature) else {
            return Verification::invalid(Reason::BadSignature);
        };
        // The signing input is the header and payload exactly as sent (RFC 7515 § 5.2).
        let signing_input = &token.as_bytes()[..h.len() + 1 + p.len()];
        if key.verify_strict(signing_input, &signature).is_err() {
            return Verification::invalid(Reason::BadSignature);
        }
        let Some(Value::Object(claims)) = json(&payload) else {
            return Verification::invalid(Reason::Malformed);
        };
        if claims.get("v").and_then(Value::as_f64) != Some(1.0) {
            return Verification::invalid(Reason::UnsupportedVersion);
        }
        let Some(lease) = Lease::from_json(&claims) else {
            return Verification::invalid(Reason::Malformed);
        };
        let reason = if lease.env != self.env {
            Some(Reason::WrongEnvironment)
        } else if !lease.products.iter().any(|p| self.accepted_products.contains(p)) {
            Some(Reason::NoAcceptedProduct)
        } else if lease.iat > now.saturating_add(self.clock_skew) {
            Some(Reason::IssuedInFuture)
        } else if last_seen.is_some_and(|seen| now < seen.saturating_sub(self.clock_skew)) {
            Some(Reason::ClockSetBack)
        } else if now >= lease.exp {
            Some(Reason::Expired)
        } else {
            None
        };
        match reason {
            None => Verification::Valid(lease),
            Some(reason) => Verification::Invalid { reason, lease: Some(Box::new(lease)) },
        }
    }
}

/// Decodes one non-empty part of base64url without padding.
fn decode(part: &str) -> Option<Vec<u8>> {
    if part.is_empty() || !part.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_') {
        return None;
    }
    B64.decode(part).ok()
}

fn json(bytes: &[u8]) -> Option<Value> {
    serde_json::from_slice(bytes).ok()
}

/// Whether `text` has the shape of an offline key (three base64url parts separated by dots) rather than a license
/// key. Says nothing about whether it is valid: run the check for that.
pub fn looks_like_offline_key(text: &str) -> bool {
    let parts: Vec<&str> = text.trim().split('.').collect();
    parts.len() == 3 && parts.iter().all(|p| !p.is_empty() && decode(p).is_some())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reasons_have_the_shared_codes_in_order() {
        let codes: Vec<&str> = Reason::ALL.iter().map(|r| r.code()).collect();
        assert_eq!(
            codes,
            [
                "malformed",
                "unsupported_algorithm",
                "unknown_key",
                "bad_signature",
                "unsupported_version",
                "wrong_environment",
                "no_accepted_product",
                "issued_in_future",
                "clock_set_back",
                "expired"
            ]
        );
        for r in Reason::ALL {
            assert_eq!(Reason::from_code(r.code()), Some(r));
            assert_eq!(r.to_string(), r.code());
        }
        assert_eq!(Reason::from_code("nope"), None);
        let mut sorted = Reason::ALL;
        sorted.sort();
        assert_eq!(sorted, Reason::ALL);
    }

    #[test]
    fn integers_follow_javascript() {
        use serde_json::json;
        assert_eq!(integer(&json!(5)), Some(5));
        assert_eq!(integer(&json!(-5)), Some(-5));
        assert_eq!(integer(&json!(5.0)), Some(5));
        assert_eq!(integer(&json!(5.5)), None);
        assert_eq!(integer(&json!("5")), None);
        assert_eq!(integer(&json!(MAX_SAFE_INTEGER)), Some(MAX_SAFE_INTEGER));
        assert_eq!(integer(&json!(MAX_SAFE_INTEGER + 1)), None);
        assert_eq!(integer(&json!(u64::MAX)), None);
    }

    #[test]
    fn offline_keys_are_told_from_license_keys() {
        assert!(looks_like_offline_key("eyJh.eyJ2.c2ln"));
        assert!(looks_like_offline_key(" eyJh.eyJ2.c2ln\n"));
        assert!(!looks_like_offline_key("KURKIK-REVIEW-0F1E2D3C-0000-4000-8000-00000000CAFE"));
        assert!(!looks_like_offline_key("a.b"));
        assert!(!looks_like_offline_key("a..c"));
        assert!(!looks_like_offline_key("a.b.c="));
    }

    #[test]
    fn config_errors() {
        let base = VerifierConfig::new("test").with_accepted_products(["all"]);
        assert_eq!(Verifier::new(base.clone()).unwrap_err(), ConfigError::NoPublicKeys);
        assert_eq!(
            Verifier::new(base.clone().with_public_key("k", "short")).unwrap_err(),
            ConfigError::InvalidPublicKey { kid: "k".into() }
        );
        assert_eq!(
            Verifier::new(
                VerifierConfig::new("test").with_public_key("k", "r-LCvf-hWNV7BhmW70mggWAnFlWEQt-x_6GWUee-Xsc")
            )
            .unwrap_err(),
            ConfigError::NoAcceptedProducts
        );
        assert!(Verifier::new(base.with_public_key("k", "r-LCvf-hWNV7BhmW70mggWAnFlWEQt-x_6GWUee-Xsc")).is_ok());
    }
}
