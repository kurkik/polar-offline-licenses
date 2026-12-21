//! The licensing layer: docs/validating.md § Where keys come from, § When a product goes online, § Caching.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant};

use common::*;
use polar_offline_licenses::cache::{CacheEntry, LeaseCache};
use polar_offline_licenses::licensing::Renewal;
use polar_offline_licenses::{
    FileKeyStore, HttpRequest, HttpResponse, KeyKind, KeyStore, LastResult, LeaseClient, Licensing, LicensingConfig,
    ManualClock, MemoryKeyStore, Problem, Reason, SetKeyError, Source, Stored, Transport, TransportError,
    TransportErrorKind, VerifierConfig,
};
use serde_json::json;

mod common;

const KEY: &str = "EX-REVIEW-0F1E2D3C-0000-4000-8000-00000000CAFE";
const KEY2: &str = "EX-ALL-11111111-0000-4000-8000-000000000002";

struct Setup {
    licensing: Licensing,
    transport: Scripted,
    clock: Arc<ManualClock>,
    store: Arc<MemoryKeyStore>,
    dir: PathBuf,
}

impl Setup {
    fn cache(&self) -> LeaseCache {
        LeaseCache::new(&self.dir, "review")
    }

    fn entry(&self, key: &str) -> Option<CacheEntry> {
        self.cache().load(key)
    }

    fn put(&self, key: &str, lease: Option<String>, attempted: i64) {
        self.cache()
            .store(key, &CacheEntry { lease, renewal_attempted_at: attempted, last_result: Some(LastResult::Issued) })
            .unwrap();
    }

    fn idle(&self) {
        assert!(self.licensing.await_idle(Duration::from_secs(5)), "background renewal still running");
    }
}

impl Drop for Setup {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.dir);
    }
}

fn config(dir: &Path, env: HashMap<String, String>, verifier: VerifierConfig) -> LicensingConfig {
    LicensingConfig::new(verifier, "https://license.example.test", "review", dir)
        .with_lease_vars(["EX_REVIEW_LICENSE_LEASE", "EX_LICENSE_LEASE"])
        .with_lease_file_vars(["EX_REVIEW_LICENSE_LEASE_FILE", "EX_LICENSE_LEASE_FILE"])
        .with_key_vars(["EX_REVIEW_LICENSE_KEY", "EX_LICENSE_KEY"])
        .with_key_prefixes(["EX-REVIEW-", "EX-ALL-"])
        .with_env(move |name| env.get(name).cloned())
}

fn setup(env: &[(&str, &str)], stored: &[&str], replies: Vec<Reply>) -> Setup {
    let dir = temp_dir("licensing");
    let env: HashMap<String, String> = env.iter().map(|(k, v)| (k.to_string(), v.to_string())).collect();
    let transport = Scripted::new(replies);
    let clock = Arc::new(ManualClock::new(NOW));
    let store = Arc::new(MemoryKeyStore::with_keys(stored.iter().copied()));
    let licensing = Licensing::builder(config(&dir, env, verifier_config()))
        .client(LeaseClient::with_transport("https://license.example.test", transport.clone()))
        .clock(clock.clone())
        .key_store(store.clone())
        .build()
        .unwrap();
    Setup { licensing, transport, clock, store, dir }
}

fn ok(token: &str) -> Reply {
    Reply::Http(200, lease_body(token))
}

fn forbidden() -> Reply {
    Reply::Http(403, r#"{"error":"no_access"}"#.into())
}

// Where keys come from

#[test]
fn no_key_anywhere_is_refused_without_a_request() {
    let s = setup(&[], &[], vec![]);
    let refusal = s.licensing.check().unwrap_err();
    assert!(refusal.no_key());
    assert_eq!(refusal.to_string(), "no license key or offline key is configured");
}

#[test]
fn the_product_specific_variable_wins_over_the_shared_one() {
    let specific = lease(|c| c["lic"] = json!("specific"));
    let shared = lease(|c| c["lic"] = json!("shared"));
    let s = setup(&[("EX_REVIEW_LICENSE_LEASE", &specific), ("EX_LICENSE_LEASE", &shared)], &[], vec![]);
    let license = s.licensing.check().unwrap();
    assert_eq!(license.lease.lic, "specific");
    assert_eq!(license.source, Source::LeaseVar { name: "EX_REVIEW_LICENSE_LEASE".into() });
    assert_eq!(license.kind, KeyKind::OfflineKey);
    assert!(license.skipped.is_empty());
}

#[test]
fn offline_keys_come_before_license_keys_and_make_no_request() {
    let s = setup(&[("EX_LICENSE_LEASE", &sign(&claims())), ("EX_REVIEW_LICENSE_KEY", KEY)], &[KEY2], vec![]);
    assert_eq!(s.licensing.check().unwrap().kind, KeyKind::OfflineKey);
    assert_eq!(s.transport.count(), 0);
    assert!(s.entry(KEY).is_none(), "offline keys aren't cached, and the license key was not used");
}

#[test]
fn an_invalid_offline_key_is_skipped_and_the_next_source_tried() {
    let expired = lease_until(NOW - DAY);
    let other = lease(|c| c["products"] = json!(["cli"]));
    let good = lease(|c| c["lic"] = json!("from-file"));
    let file = temp_dir("lease-file").join("offline.key");
    std::fs::write(&file, format!("{good}\n")).unwrap();
    let s = setup(
        &[
            ("EX_REVIEW_LICENSE_LEASE", &expired),
            ("EX_LICENSE_LEASE", &other),
            ("EX_REVIEW_LICENSE_LEASE_FILE", "/nonexistent/offline.key"),
            ("EX_LICENSE_LEASE_FILE", file.to_str().unwrap()),
        ],
        &[],
        vec![],
    );
    let license = s.licensing.check().unwrap();
    assert_eq!(license.lease.lic, "from-file");
    assert!(matches!(license.source, Source::LeaseFileVar { ref name, .. } if name == "EX_LICENSE_LEASE_FILE"));
    let why: Vec<String> = license.skipped.iter().map(ToString::to_string).collect();
    assert_eq!(why[0], "offline key in EX_REVIEW_LICENSE_LEASE: expired on 2026-12-31");
    assert_eq!(why[1], "offline key in EX_LICENSE_LEASE: not for this product");
    assert!(
        why[2].starts_with(
            "offline key file /nonexistent/offline.key (from EX_REVIEW_LICENSE_LEASE_FILE): can't be read"
        )
    );
    assert!(matches!(license.skipped[0].problem, Problem::Invalid { reason: Reason::Expired, lease: Some(_) }));
}

#[test]
fn every_source_failing_lists_every_reason() {
    let s = setup(
        &[("EX_LICENSE_LEASE", &lease_until(NOW)), ("EX_LICENSE_KEY", "OTHER-1")],
        &[&lease(|c| c["env"] = json!("production"))],
        vec![],
    );
    let refusal = s.licensing.check().unwrap_err();
    let problems: Vec<&Problem> = refusal.skipped.iter().map(|s| &s.problem).collect();
    assert!(matches!(problems[0], Problem::Invalid { reason: Reason::Expired, .. }));
    assert_eq!(problems[1], &Problem::UnacceptedPrefix);
    assert!(matches!(problems[2], Problem::Invalid { reason: Reason::WrongEnvironment, .. }));
    assert_eq!(s.transport.count(), 0);
}

#[test]
fn a_license_key_variable_comes_before_the_key_store() {
    let s = setup(&[("EX_LICENSE_KEY", KEY)], &[KEY2], vec![ok(&sign(&claims()))]);
    let license = s.licensing.check().unwrap();
    assert_eq!(license.source, Source::KeyVar { name: "EX_LICENSE_KEY".into() });
    assert_eq!(s.transport.requests.lock().unwrap()[0].2, json!({"key": KEY}));
}

#[test]
fn stored_keys_are_tried_in_order_and_may_be_offline_keys() {
    let s = setup(&[], &[&lease_until(NOW - 1), &sign(&claims()), KEY], vec![]);
    let license = s.licensing.check().unwrap();
    assert_eq!(license.source, Source::KeyStore { index: 1 });
    assert_eq!(license.skipped.len(), 1);
}

// When a product goes online

#[test]
fn no_cached_lease_fetches_now_and_caches_it() {
    let token = sign(&claims());
    let s = setup(&[("EX_LICENSE_KEY", &format!(" {KEY}\n"))], &[], vec![ok(&token)]);
    let license = s.licensing.check().unwrap();
    assert_eq!(license.kind, KeyKind::LicenseKey);
    assert_eq!(license.token, token);
    assert!(!license.renewal_started);
    assert_eq!(
        s.entry(KEY),
        Some(CacheEntry { lease: Some(token), renewal_attempted_at: NOW, last_result: Some(LastResult::Issued) })
    );
    assert_eq!(s.licensing.last_seen().get(), Some(NOW));
    assert!(s.licensing.cache_file(KEY).ends_with(polar_offline_licenses::cache::lease_file_name("review", KEY)));
}

#[test]
fn a_valid_cached_lease_needs_no_request_until_renewal_is_due() {
    let s = setup(&[("EX_LICENSE_KEY", KEY)], &[], vec![]);
    s.put(KEY, Some(sign(&claims())), NOW - DAY + 1);
    let license = s.licensing.check().unwrap();
    assert!(!license.renewal_started);
    assert_eq!(s.transport.count(), 0);
}

#[test]
fn no_check_waits_on_the_network_when_a_valid_lease_is_cached() {
    let s = setup(&[("EX_LICENSE_KEY", KEY)], &[], vec![Reply::Slow(Duration::from_millis(800))]);
    s.put(KEY, Some(sign(&claims())), NOW - DAY);
    let started = Instant::now();
    let license = s.licensing.check().unwrap();
    assert!(started.elapsed() < Duration::from_millis(400), "waited {:?}", started.elapsed());
    assert!(license.renewal_started);
    // The attempt is on disk before the request is answered.
    assert_eq!(s.entry(KEY).unwrap().renewal_attempted_at, NOW);
    assert!(!s.licensing.await_idle(Duration::from_millis(10)));
    s.idle();
    let entry = s.entry(KEY).unwrap();
    assert_eq!(entry.lease, Some(sign(&claims())), "a failed renewal keeps the lease");
    assert_eq!(entry.last_result, Some(LastResult::Unavailable));
}

#[test]
fn a_renewal_replaces_the_lease() {
    let fresh = lease_until(NOW + 20 * DAY);
    let s = setup(&[("EX_LICENSE_KEY", KEY)], &[], vec![ok(&fresh)]);
    s.put(KEY, Some(sign(&claims())), 0);
    assert!(s.licensing.check().unwrap().renewal_started);
    s.idle();
    assert_eq!(
        s.entry(KEY),
        Some(CacheEntry {
            lease: Some(fresh.clone()),
            renewal_attempted_at: NOW,
            last_result: Some(LastResult::Issued)
        })
    );
    assert_eq!(s.licensing.check().unwrap().token, fresh);
}

#[test]
fn only_403_deletes_the_cached_lease() {
    let keep = [
        (Reply::Http(400, r#"{"error":"unknown_prefix"}"#.into()), LastResult::Rejected),
        (Reply::Http(429, "Too Many Requests".into()), LastResult::Unavailable),
        (Reply::Http(500, r#"{"error":"internal"}"#.into()), LastResult::Unavailable),
        (Reply::Http(502, r#"{"error":"upstream"}"#.into()), LastResult::Unavailable),
        (Reply::Http(200, "{}".into()), LastResult::Unavailable),
        (Reply::Fail(TransportErrorKind::Timeout), LastResult::Unavailable),
        (Reply::Fail(TransportErrorKind::Connect), LastResult::Unavailable),
        (ok(&lease(|c| c["products"] = json!(["cli"]))), LastResult::Issued),
    ];
    for (reply, result) in keep {
        let s = setup(&[("EX_LICENSE_KEY", KEY)], &[], vec![reply.clone()]);
        let cached = sign(&claims());
        s.put(KEY, Some(cached.clone()), 0);
        s.licensing.check().unwrap();
        s.idle();
        let entry = s.entry(KEY).unwrap();
        assert_eq!(entry.lease, Some(cached), "{reply:?}");
        assert_eq!(entry.last_result, Some(result), "{reply:?}");
        assert!(s.licensing.check().is_ok(), "{reply:?}: still licensed");
    }

    let s = setup(&[("EX_LICENSE_KEY", KEY)], &[], vec![forbidden(), forbidden()]);
    s.put(KEY, Some(sign(&claims())), 0);
    assert!(s.licensing.check().is_ok(), "the run that renews still runs");
    s.idle();
    assert_eq!(
        s.entry(KEY),
        Some(CacheEntry { lease: None, renewal_attempted_at: NOW, last_result: Some(LastResult::NoAccess) })
    );
    let refusal = s.licensing.check().unwrap_err();
    assert_eq!(refusal.skipped[0].problem, Problem::NoAccess);
    assert_eq!(s.transport.count(), 2);
}

#[test]
fn at_most_one_renewal_per_interval_even_when_it_fails() {
    let s = setup(
        &[("EX_LICENSE_KEY", KEY)],
        &[],
        vec![Reply::Fail(TransportErrorKind::Connect), Reply::Http(500, "{}".into())],
    );
    s.put(KEY, Some(lease_until(NOW + 15 * DAY)), NOW - 2 * DAY);
    assert!(s.licensing.check().unwrap().renewal_started);
    s.idle();
    for _ in 0..5 {
        s.clock.advance(Duration::from_secs(3 * 3600));
        assert!(!s.licensing.check().unwrap().renewal_started);
    }
    assert_eq!(s.transport.count(), 1);
    s.clock.set(NOW + DAY);
    assert!(s.licensing.check().unwrap().renewal_started);
    s.idle();
    assert_eq!(s.transport.count(), 2);
    assert_eq!(s.entry(KEY).unwrap().renewal_attempted_at, NOW + DAY);
}

#[test]
fn an_expired_cached_lease_is_fetched_again_and_the_reasons_are_kept() {
    let s = setup(&[("EX_LICENSE_KEY", KEY)], &[], vec![Reply::Fail(TransportErrorKind::Timeout)]);
    s.put(KEY, Some(lease_until(NOW - DAY)), NOW - DAY);
    let refusal = s.licensing.check().unwrap_err();
    let skipped = &refusal.skipped[0];
    assert!(matches!(skipped.problem, Problem::Unavailable { .. }));
    assert_eq!(skipped.cached.as_ref().and_then(|v| v.reason()), Some(Reason::Expired));
    let entry = s.entry(KEY).unwrap();
    assert_eq!(entry.renewal_attempted_at, NOW);
    assert_eq!(entry.last_result, Some(LastResult::Unavailable));
    assert!(entry.lease.is_some(), "kept");
}

/// Reads the cache file while the request is in flight.
struct Peek {
    cache: LeaseCache,
    seen: Arc<std::sync::Mutex<Option<CacheEntry>>>,
}

impl Transport for Peek {
    fn send(&self, _: &HttpRequest, _: Duration) -> Result<HttpResponse, TransportError> {
        *self.seen.lock().unwrap() = self.cache.load(KEY);
        Ok(HttpResponse { status: 503, body: Vec::new() })
    }
}

#[test]
fn the_attempt_is_recorded_before_the_request() {
    let dir = temp_dir("peek");
    let seen = Arc::new(std::sync::Mutex::new(None));
    let peek = Peek { cache: LeaseCache::new(&dir, "review"), seen: seen.clone() };
    let env = HashMap::from([("EX_LICENSE_KEY".to_string(), KEY.to_string())]);
    let licensing = Licensing::builder(config(&dir, env, verifier_config()))
        .client(LeaseClient::with_transport("https://license.example.test", peek))
        .clock(ManualClock::new(NOW))
        .build()
        .unwrap();
    assert!(licensing.check().is_err());
    assert_eq!(seen.lock().unwrap().as_ref().map(|e| (e.renewal_attempted_at, e.lease.clone())), Some((NOW, None)));
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn a_cached_lease_refused_for_the_clock_is_not_fetched_again() {
    let s = setup(&[("EX_LICENSE_KEY", KEY)], &[], vec![]);
    s.put(KEY, Some(sign(&claims())), NOW);
    std::fs::write(s.licensing.last_seen().path(), format!("{}\n", NOW + DAY)).unwrap();
    let refusal = s.licensing.check().unwrap_err();
    assert!(matches!(refusal.skipped[0].problem, Problem::Invalid { reason: Reason::ClockSetBack, .. }));
    assert_eq!(s.transport.count(), 0);
}

#[test]
fn a_fetched_lease_failing_the_check_is_not_stored() {
    let old = lease_until(NOW - 10);
    let s = setup(&[("EX_LICENSE_KEY", KEY)], &[], vec![ok(&lease(|c| c["products"] = json!(["cli"])))]);
    s.put(KEY, Some(old.clone()), 0);
    let refusal = s.licensing.check().unwrap_err();
    assert!(matches!(refusal.skipped[0].problem, Problem::Invalid { reason: Reason::NoAcceptedProduct, .. }));
    let entry = s.entry(KEY).unwrap();
    assert_eq!(entry.lease, Some(old));
    assert_eq!(entry.last_result, Some(LastResult::Issued));
}

#[test]
fn a_key_with_another_prefix_is_refused_without_a_request() {
    let s = setup(&[("EX_LICENSE_KEY", "EX-CLI-1")], &[], vec![]);
    assert_eq!(s.licensing.check().unwrap_err().skipped[0].problem, Problem::UnacceptedPrefix);
}

#[test]
fn a_corrupt_cache_file_counts_as_absent() {
    let s = setup(&[("EX_LICENSE_KEY", KEY)], &[], vec![ok(&sign(&claims()))]);
    std::fs::write(s.licensing.cache_file(KEY), "{half a fi").unwrap();
    assert!(s.licensing.check().is_ok());
    assert_eq!(s.entry(KEY).unwrap().last_result, Some(LastResult::Issued));
}

#[test]
fn last_seen_is_recorded_and_stops_a_clock_set_back() {
    let token = sign(&claims());
    let s = setup(&[("EX_LICENSE_LEASE", &token)], &[], vec![]);
    s.licensing.check().unwrap();
    assert_eq!(s.licensing.last_seen().get(), Some(NOW));
    s.clock.set(NOW + 2 * DAY);
    s.licensing.check().unwrap();
    assert_eq!(s.licensing.last_seen().get(), Some(NOW + 2 * DAY));
    s.clock.set(NOW + DAY);
    let refusal = s.licensing.check().unwrap_err();
    assert!(matches!(refusal.skipped[0].problem, Problem::Invalid { reason: Reason::ClockSetBack, .. }));
}

#[test]
fn a_lease_close_to_its_end_ends_soon() {
    let s = setup(&[("EX_LICENSE_LEASE", &lease_until(NOW + 3 * DAY))], &[], vec![]);
    assert!(s.licensing.check().unwrap().ends_soon);
    let s = setup(&[("EX_LICENSE_LEASE", &lease_until(NOW + 3 * DAY + 1))], &[], vec![]);
    assert!(!s.licensing.check().unwrap().ends_soon);
    // A license key's lease is renewed, never "ending soon".
    let s = setup(&[("EX_LICENSE_KEY", KEY)], &[], vec![]);
    s.put(KEY, Some(lease_until(NOW + DAY)), NOW);
    assert!(!s.licensing.check().unwrap().ends_soon);
}

// licence set, clear, status

#[test]
fn setting_an_offline_key_checks_it_and_makes_no_request() {
    let s = setup(&[], &[KEY], vec![]);
    assert!(matches!(s.licensing.set_key(&format!("{}\n", sign(&claims()))), Ok(Stored::OfflineKey(_))));
    assert_eq!(s.store.load().unwrap(), [sign(&claims())]);
    let err = s.licensing.set_key(&lease_until(NOW)).unwrap_err();
    assert!(matches!(err, SetKeyError::Invalid { reason: Reason::Expired, .. }));
    assert_eq!(s.store.load().unwrap(), [sign(&claims())], "nothing stored on refusal");
    assert_eq!(s.licensing.set_key("  "), Err(SetKeyError::Empty));
    assert_eq!(s.transport.count(), 0);
}

#[test]
fn setting_a_license_key_asks_the_server() {
    let token = sign(&claims());
    let s = setup(
        &[],
        &[],
        vec![
            ok(&token),
            forbidden(),
            Reply::Http(400, r#"{"error":"unknown_prefix"}"#.into()),
            ok(&lease(|c| c["products"] = json!(["cli"]))),
            Reply::Fail(TransportErrorKind::Connect),
        ],
    );
    assert!(matches!(s.licensing.set_key(KEY), Ok(Stored::LicenseKey(_))));
    assert_eq!(s.store.load().unwrap(), [KEY]);
    assert_eq!(s.entry(KEY).unwrap().lease, Some(token));

    assert_eq!(s.licensing.set_key(KEY2), Err(SetKeyError::NoAccess));
    assert_eq!(s.licensing.set_key(KEY2), Err(SetKeyError::Rejected { error: "unknown_prefix".into() }));
    assert!(matches!(s.licensing.set_key(KEY2), Err(SetKeyError::Invalid { reason: Reason::NoAcceptedProduct, .. })));
    assert_eq!(s.store.load().unwrap(), [KEY]);
    assert!(s.entry(KEY2).is_none());

    assert!(matches!(s.licensing.set_key(KEY2), Ok(Stored::LicenseKeyPending { .. })));
    assert_eq!(s.store.load().unwrap(), [KEY2]);
    assert!(s.entry(KEY).is_none(), "the replaced key's lease is gone");

    assert_eq!(s.licensing.set_key("EX-CLI-1"), Err(SetKeyError::UnacceptedPrefix));
    assert_eq!(s.transport.left(), 0);
}

#[test]
fn adding_keeps_the_others_and_clear_removes_everything() {
    let s = setup(&[], &[], vec![ok(&sign(&claims())), ok(&sign(&claims()))]);
    s.licensing.add_key(KEY).unwrap();
    s.licensing.add_key(&sign(&claims())).unwrap();
    s.licensing.add_key(KEY2).unwrap();
    assert_eq!(s.store.load().unwrap(), [KEY.to_string(), sign(&claims()), KEY2.to_string()]);
    assert!(s.licensing.remove_key(KEY2).unwrap());
    assert!(!s.licensing.cache_file(KEY2).exists());
    assert!(!s.licensing.remove_key(KEY2).unwrap());
    assert!(s.licensing.cache_file(KEY).exists());
    s.licensing.clear().unwrap();
    assert!(s.store.load().unwrap().is_empty());
    assert!(!s.licensing.cache_file(KEY).exists());
}

#[test]
fn describe_reports_the_cache_file() {
    let s = setup(&[], &[], vec![]);
    let empty = s.licensing.describe(KEY);
    assert_eq!(empty.entry, None);
    assert_eq!(empty.verification, None);
    s.put(KEY, Some(lease_until(NOW - 1)), 42);
    let report = s.licensing.describe(KEY);
    assert_eq!(report.path, s.licensing.cache_file(KEY));
    assert_eq!(report.entry.unwrap().renewal_attempted_at, 42);
    assert_eq!(report.verification.unwrap().reason(), Some(Reason::Expired));
}

#[test]
fn renew_now_renews_whether_or_not_due() {
    let fresh = lease_until(NOW + 30 * DAY);
    let s = setup(&[], &[], vec![ok(&fresh), forbidden()]);
    s.put(KEY, Some(sign(&claims())), NOW);
    assert!(matches!(s.licensing.renew(KEY), Renewal::Renewed(ref l) if l.exp == NOW + 30 * DAY));
    assert_eq!(s.licensing.renew(KEY), Renewal::NoAccess);
    assert_eq!(s.entry(KEY).unwrap().lease, None);
}

#[test]
fn the_file_key_store_keeps_keys_privately() {
    let dir = temp_dir("keystore");
    let store = FileKeyStore::new(dir.join("sub").join("keys"));
    assert!(store.load().unwrap().is_empty());
    store.save(&[KEY.to_string(), " x.y.z ".to_string()]).unwrap();
    assert_eq!(store.load().unwrap(), [KEY, "x.y.z"]);
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        assert_eq!(std::fs::metadata(store.path()).unwrap().permissions().mode() & 0o777, 0o600);
    }
    store.save(&[]).unwrap();
    assert!(!store.path().exists());
    store.save(&[]).unwrap();
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn a_config_that_cannot_work_is_refused() {
    let dir = temp_dir("config");
    let base = || LicensingConfig::new(verifier_config(), "https://x.test", "review", &dir);
    let client = || LeaseClient::with_transport("https://x.test", Scripted::default());
    assert!(Licensing::builder(base()).client(client()).build().is_ok());
    let mut c = base();
    c.namespace = String::new();
    assert!(Licensing::builder(c).client(client()).build().is_err());
    let c = LicensingConfig::new(VerifierConfig::new("test"), "https://x.test", "review", &dir);
    assert!(Licensing::builder(c).client(client()).build().is_err());
    std::fs::remove_dir_all(dir).unwrap();
}

// The shared cache file of sdk/testdata/vectors.json, used by Licensing

#[test]
fn the_vectors_cache_file_is_used_as_written_by_another_sdk() {
    let v: serde_json::Value = serde_json::from_str(
        &std::fs::read_to_string(Path::new(env!("CARGO_MANIFEST_DIR")).join("../testdata/vectors.json")).unwrap(),
    )
    .unwrap();
    let c = &v["cache"];
    let dir = temp_dir("vector-licensing");
    std::fs::write(dir.join(c["file_name"].as_str().unwrap()), c["file_content"].to_string()).unwrap();
    std::fs::write(dir.join(c["last_seen_file_name"].as_str().unwrap()), c["last_seen_file_content"].as_str().unwrap())
        .unwrap();
    let mut verifier = VerifierConfig::new("test").with_accepted_products(["all", "review"]);
    for (kid, key) in v["public_keys"].as_object().unwrap() {
        verifier = verifier.with_public_key(kid, key.as_str().unwrap());
    }
    let key = c["key"].as_str().unwrap().to_string();
    let env = HashMap::from([("EX_LICENSE_KEY".to_string(), key.clone())]);
    let transport = Scripted::new([Reply::Http(503, "{}".into())]);
    let seen: i64 = c["last_seen_file_content"].as_str().unwrap().trim().parse().unwrap();
    let licensing = Licensing::builder(
        config(&dir, env, verifier).with_key_prefixes(Vec::<String>::new()).with_namespace_for_test(c),
    )
    .client(LeaseClient::with_transport("https://x.test", transport.clone()))
    .clock(ManualClock::new(seen))
    .build()
    .unwrap();
    let license = licensing.check().unwrap();
    assert_eq!(license.token, c["file_content"]["lease"].as_str().unwrap());
    // renewal_attempted_at is exactly a day before: due.
    assert!(license.renewal_started);
    assert!(licensing.await_idle(Duration::from_secs(5)));
    let entry = LeaseCache::new(&dir, "review").load(&key).unwrap();
    assert_eq!(entry.last_result, Some(LastResult::Unavailable));
    assert_eq!(entry.lease.as_deref(), c["file_content"]["lease"].as_str());
    std::fs::remove_dir_all(dir).unwrap();
}

trait NamespaceForTest {
    fn with_namespace_for_test(self, cache: &serde_json::Value) -> Self;
}

impl NamespaceForTest for LicensingConfig {
    fn with_namespace_for_test(mut self, cache: &serde_json::Value) -> Self {
        self.namespace = cache["namespace"].as_str().unwrap().to_string();
        self
    }
}
