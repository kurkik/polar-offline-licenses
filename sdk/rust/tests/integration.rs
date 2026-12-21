//! Integration tests against a deployed sandbox server (sdk/TESTING.md). Built only with `--features integration`.
//!
//! Settings come from `POL_IT_*` variables. A test whose `POL_IT_KEY_*` is not set prints that it is skipped and
//! passes. The whole file makes at most 11 requests (the server allows 20 a minute per address).

use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::OnceLock;
use std::time::Duration;

use polar_offline_licenses::cache::{CacheEntry, LeaseCache};
use polar_offline_licenses::{
    Deployment, Deployments, HttpRequest, HttpResponse, KeyKind, LastResult, LeaseClient, LeaseResponse, License,
    Licensing, LicensingConfig, ManualClock, Problem, Reason, SetKeyError, Transport, TransportError,
    TransportErrorKind, Verification, Verifier, VerifierConfig,
};

const MADE_UP_KEY: &str = "KURKIK-REVIEW-00000000-0000-4000-8000-000000000000";
const DAY: i64 = 86_400;

fn var(name: &str) -> Option<String> {
    std::env::var(name).ok().map(|v| v.trim().to_string()).filter(|v| !v.is_empty())
}

/// The defaults: the built-in sandbox deployment (sdk/deployments.json).
fn sandbox() -> &'static Deployment {
    Deployments::get("sandbox").expect("a built-in sandbox deployment")
}

fn server() -> String {
    var("POL_IT_SERVER_URL").unwrap_or_else(|| sandbox().server_url.clone().expect("the sandbox has a server URL"))
}

fn verifier_config_accepting(products: &[String]) -> VerifierConfig {
    let mut config = VerifierConfig::new(var("POL_IT_ENV").unwrap_or_else(|| sandbox().env.clone()))
        .with_accepted_products(products.iter().cloned());
    match var("POL_IT_PUBLIC_KEYS") {
        Some(keys) => {
            for pair in keys.split(',') {
                let (kid, key) = pair.trim().split_once(':').expect("POL_IT_PUBLIC_KEYS: kid:key,kid:key");
                config = config.with_public_key(kid, key);
            }
        }
        None => {
            for (kid, key) in &sandbox().public_keys {
                config = config.with_public_key(kid, key);
            }
        }
    }
    config
}

fn accepted() -> Vec<String> {
    var("POL_IT_ACCEPTED").unwrap_or_else(|| "all,review".into()).split(',').map(|s| s.trim().to_string()).collect()
}

fn verifier() -> Verifier {
    Verifier::new(verifier_config_accepting(&accepted())).unwrap()
}

fn key(name: &str) -> Option<String> {
    let key = var(name);
    if key.is_none() {
        eprintln!("skipped: {name} is not set (sdk/TESTING.md)");
    }
    key
}

fn temp_dir(name: &str) -> PathBuf {
    let stamp = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos();
    let dir = std::env::temp_dir().join(format!("pol-rust-it-{name}-{}-{stamp}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

/// A transport that fails every request: "the network is blocked".
struct NoNetwork;

impl Transport for NoNetwork {
    fn send(&self, request: &HttpRequest, _: Duration) -> Result<HttpResponse, TransportError> {
        panic!("no request may be made, but one went to {}", request.url);
    }
}

struct Product {
    licensing: Licensing,
    dir: PathBuf,
}

impl Drop for Product {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.dir);
    }
}

/// A product reading its key from `EX_LICENSE_KEY` and its offline key from `EX_LICENSE_LEASE`.
fn product(name: &str, env: &[(&str, &str)], client: LeaseClient, clock: Option<i64>) -> Product {
    let dir = temp_dir(name);
    let env: HashMap<String, String> = env.iter().map(|(k, v)| (k.to_string(), v.to_string())).collect();
    let config = LicensingConfig::new(verifier_config_accepting(&accepted()), server(), "it", &dir)
        .with_lease_vars(["EX_LICENSE_LEASE"])
        .with_key_vars(["EX_LICENSE_KEY"])
        .with_env(move |n| env.get(n).cloned());
    let mut builder = Licensing::builder(config).client(client);
    if let Some(now) = clock {
        builder = builder.clock(ManualClock::new(now));
    }
    Product { licensing: builder.build().unwrap(), dir }
}

fn assert_masked_email(license_text: &str) {
    let email = license_text.rsplit('(').next().unwrap().trim_end_matches(')');
    let (local, domain) = email.split_once('@').unwrap_or_else(|| panic!("no masked email in {license_text:?}"));
    let mut chars = local.chars();
    assert!(chars.next().is_some() && chars.as_str() == "•••", "{email}");
    assert!(domain.contains('.'), "{email}");
}

/// The active key's online lease, fetched once through Licensing (1 request), shared by the tests that need a
/// valid lease. `None` without `POL_IT_KEY_ACTIVE`.
fn active_online() -> Option<&'static (License, String)> {
    static ONCE: OnceLock<Option<(License, String)>> = OnceLock::new();
    ONCE.get_or_init(|| {
        let key = key("POL_IT_KEY_ACTIVE")?;
        let p = product("active-online", &[("EX_LICENSE_KEY", &key)], LeaseClient::new(server()), None);
        let license = p.licensing.check().unwrap_or_else(|r| panic!("active key refused: {r}"));
        let entry = p.licensing.cache().load(&key).expect("the lease is cached");
        assert_eq!(entry.last_result, Some(LastResult::Issued));
        assert_eq!(entry.lease.as_deref(), Some(license.token.as_str()));
        Some((license, key))
    })
    .as_ref()
}

// No license: 2 requests.

#[test]
fn no_license() {
    let p = product("none", &[], LeaseClient::new(server()), None);
    assert_eq!(p.licensing.set_key(MADE_UP_KEY), Err(SetKeyError::NoAccess));
    assert!(p.licensing.key_store().load().unwrap().is_empty(), "nothing stored");
    assert!(!p.licensing.cache_file(MADE_UP_KEY).exists());
    assert!(p.licensing.check().unwrap_err().no_key());
    assert_eq!(
        LeaseClient::new(server()).request_lease("NOPE-1", false),
        LeaseResponse::Rejected { error: "unknown_prefix".into() }
    );
}

// License active, offline key active: 1 + 2 requests.

#[test]
fn license_active_online() {
    let Some((license, _)) = active_online() else { return };
    assert_eq!(license.kind, KeyKind::LicenseKey);
    assert_masked_email(&license.holder_text());
    assert!(license.lease.exp > license.lease.iat);
}

#[test]
fn offline_key_active_then_renewed() {
    let Some(key) = key("POL_IT_KEY_ACTIVE") else { return };
    let client = LeaseClient::new(server());
    let LeaseResponse::Issued { lease: offline, .. } = client.request_lease(&key, true) else {
        panic!("no offline key issued");
    };
    let lease = verifier().verify(&offline, polar_offline_licenses::unix_now(), None).into_result().unwrap();
    assert_masked_email(&lease.holder_text());

    // Passes with the network blocked.
    let blocked = || LeaseClient::with_transport(server(), NoNetwork);
    let p = product("offline", &[("EX_LICENSE_LEASE", &offline)], blocked(), None);
    let license = p.licensing.check().unwrap();
    assert_eq!(license.kind, KeyKind::OfflineKey);
    assert!(!license.ends_soon);

    // At exp + 1 s: expired, and the product says when.
    let p = product("offline-expired", &[("EX_LICENSE_LEASE", &offline)], blocked(), Some(lease.exp + 1));
    let refusal = p.licensing.check().unwrap_err();
    assert!(matches!(refusal.skipped[0].problem, Problem::Invalid { reason: Reason::Expired, .. }));
    assert!(refusal.to_string().contains(&format!("expired on {}", polar_offline_licenses::utc_date(lease.exp))));

    // Three days before exp: valid, ends soon.
    let p = product("offline-soon", &[("EX_LICENSE_LEASE", &offline)], blocked(), Some(lease.exp - 3 * DAY));
    assert!(p.licensing.check().unwrap().ends_soon);

    // last_seen a day ahead: clock_set_back.
    let now = polar_offline_licenses::unix_now();
    let v = verifier().verify(&offline, now, Some(now + DAY));
    assert_eq!(v.reason(), Some(Reason::ClockSetBack));

    // Asking again gives a new valid key.
    let LeaseResponse::Issued { lease: again, .. } = client.request_lease(&key, true) else {
        panic!("no second offline key issued");
    };
    assert!(verifier().verify(&again, polar_offline_licenses::unix_now(), None).is_valid());
}

// License ended: 1 request each.

fn ended(name: &str, var_name: &str) {
    let Some(key) = key(var_name) else { return };
    let p = product(name, &[("EX_LICENSE_KEY", &key)], LeaseClient::new(server()), None);
    match active_online() {
        Some((license, _)) => {
            // A valid lease cached under this key, due for renewal: still licensed now, deleted by the 403.
            let entry = CacheEntry { lease: Some(license.token.clone()), renewal_attempted_at: 0, last_result: None };
            LeaseCache::new(&p.dir, "it").store(&key, &entry).unwrap();
            assert!(p.licensing.check().unwrap().renewal_started);
            assert!(p.licensing.await_idle(Duration::from_secs(30)));
        }
        None => {
            let entry =
                CacheEntry { lease: Some("cached.lease.here".into()), renewal_attempted_at: 0, last_result: None };
            LeaseCache::new(&p.dir, "it").store(&key, &entry).unwrap();
            assert_eq!(p.licensing.renew(&key), polar_offline_licenses::Renewal::NoAccess);
        }
    }
    let entry = p.licensing.cache().load(&key).unwrap();
    assert_eq!(entry.lease, None, "the 403 deleted the lease");
    assert_eq!(entry.last_result, Some(LastResult::NoAccess));
}

#[test]
fn license_ended() {
    ended("ended", "POL_IT_KEY_ENDED");
}

#[test]
fn license_revoked() {
    ended("revoked", "POL_IT_KEY_REVOKED");
}

// Settings: 1 + 2 + 1 requests.

#[test]
fn cli_only_key_is_not_for_this_product() {
    let Some(key) = key("POL_IT_KEY_CLI_ONLY") else { return };
    let p = product("cli-only", &[], LeaseClient::new(server()), None);
    let err = p.licensing.set_key(&key).unwrap_err();
    let SetKeyError::Invalid { reason: Reason::NoAcceptedProduct, lease: Some(lease) } = err else {
        panic!("expected no_accepted_product, got {err:?}");
    };
    assert!(lease.has_product("cli"), "{:?}", lease.products);
    assert!(p.licensing.key_store().load().unwrap().is_empty());
}

#[test]
fn asyncapi_key_gets_no_offline_key() {
    let Some(key) = key("POL_IT_KEY_ASYNCAPI") else { return };
    let client = LeaseClient::new(server());
    let LeaseResponse::Issued { lease, .. } = client.request_lease(&key, false) else { panic!("no online lease") };
    let asyncapi = Verifier::new(verifier_config_accepting(&["asyncapi".into()])).unwrap();
    assert!(matches!(asyncapi.verify(&lease, polar_offline_licenses::unix_now(), None), Verification::Valid(_)));
    assert_eq!(client.request_lease(&key, true), LeaseResponse::Rejected { error: "unknown_prefix".into() });
}

#[test]
fn trial_key_has_basis_trial() {
    let Some(key) = key("POL_IT_KEY_TRIAL") else { return };
    let LeaseResponse::Issued { lease, .. } = LeaseClient::new(server()).request_lease(&key, false) else {
        panic!("no lease for the trial key")
    };
    let now = polar_offline_licenses::unix_now();
    let lease = verifier().verify(&lease, now, None).into_result().unwrap();
    assert_eq!(lease.basis, "trial");
    assert!(lease.exp <= now + 14 * DAY + 300, "exp {} is past the trial", lease.exp);
}

#[test]
fn the_transport_reports_a_refused_connection() {
    // No request to the sandbox: a closed local port.
    let port = std::net::TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port();
    let err = polar_offline_licenses::UreqTransport::new()
        .send(
            &polar_offline_licenses::lease_request(&format!("http://127.0.0.1:{port}"), "K", false),
            Duration::from_secs(2),
        )
        .unwrap_err();
    assert_eq!(err.kind, TransportErrorKind::Connect, "{err}");
}
