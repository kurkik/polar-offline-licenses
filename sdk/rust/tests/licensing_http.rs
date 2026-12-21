//! Licensing over real HTTP (ureq) against the local fake server.
#![cfg(feature = "client")]

use std::time::{Duration, Instant};

use common::*;
use polar_offline_licenses::{LastResult, Licensing, LicensingConfig, ManualClock, Problem};

mod common;

const KEY: &str = "EX-REVIEW-0F1E2D3C-0000-4000-8000-00000000CAFE";

fn licensing(server: &str, dir: &std::path::Path, first_fetch: Duration) -> Licensing {
    let config = LicensingConfig::new(verifier_config(), server, "review", dir)
        .with_key_vars(["EX_LICENSE_KEY"])
        .with_first_fetch_timeout(first_fetch)
        .with_env(|name| (name == "EX_LICENSE_KEY").then(|| KEY.to_string()));
    Licensing::builder(config).clock(ManualClock::new(NOW)).build().unwrap()
}

#[test]
fn first_fetch_then_cached_then_403() {
    let token = sign(&claims());
    let server = FakeServer::start(vec![
        Serve::Answer(200, lease_body(&token)),
        Serve::Answer(403, r#"{"error":"no_access"}"#.into()),
    ]);
    let dir = temp_dir("http");
    let l = licensing(&server.url, &dir, Duration::from_secs(5));
    assert_eq!(l.check().unwrap().token, token);
    assert_eq!(server.count(), 1);
    assert!(!l.check().unwrap().renewal_started, "cached, renewed today");
    assert_eq!(server.count(), 1);
    assert_eq!(l.renew(KEY), polar_offline_licenses::Renewal::NoAccess);
    assert_eq!(l.cache().load(KEY).unwrap().last_result, Some(LastResult::NoAccess));
    assert_eq!(l.cache().load(KEY).unwrap().lease, None);
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn the_first_fetch_waits_at_most_its_timeout() {
    let server = FakeServer::start(vec![Serve::Hang]);
    let dir = temp_dir("http-timeout");
    let l = licensing(&server.url, &dir, Duration::from_millis(300));
    let started = Instant::now();
    let refusal = l.check().unwrap_err();
    assert!(started.elapsed() < Duration::from_secs(3), "{:?}", started.elapsed());
    assert!(matches!(refusal.skipped[0].problem, Problem::Unavailable { .. }));
    assert_eq!(l.cache().load(KEY).unwrap().last_result, Some(LastResult::Unavailable));
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn no_server_keeps_the_product_unlicensed_without_a_lease() {
    let dir = temp_dir("http-refused");
    let l = licensing(&refused_url(), &dir, Duration::from_secs(2));
    assert!(matches!(l.check().unwrap_err().skipped[0].problem, Problem::Unavailable { .. }));
    std::fs::remove_dir_all(dir).unwrap();
}
