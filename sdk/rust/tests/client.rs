//! The client against a local fake server: every kind of answer, a timeout and a refused connection.
#![cfg(feature = "client")]

use std::time::{Duration, Instant};

use common::*;
use polar_offline_licenses::{LeaseClient, LeaseResponse};
use serde_json::{Value, json};

mod common;

fn ask(serve: Serve) -> (LeaseResponse, FakeServer) {
    let server = FakeServer::start(vec![serve]);
    let client = LeaseClient::new(&server.url).with_timeout(Duration::from_secs(5));
    (client.request_lease(" KURKIK-REVIEW-1 ", false), server)
}

#[test]
fn issued_posts_the_trimmed_key() {
    let token = sign(&claims());
    let (r, server) = ask(Serve::Answer(200, lease_body(&token)));
    assert_eq!(r, LeaseResponse::Issued { lease: token, expires_at: Some("2027-01-16T00:00:00Z".into()) });
    let requests = server.requests.lock().unwrap();
    assert_eq!(requests[0].0, "POST /v1/lease HTTP/1.1");
    assert_eq!(serde_json::from_str::<Value>(&requests[0].1).unwrap(), json!({"key": "KURKIK-REVIEW-1"}));
}

#[test]
fn offline_asks_for_an_offline_key() {
    let server = FakeServer::start(vec![Serve::Answer(200, lease_body("a.b.c"))]);
    let r = LeaseClient::new(format!("{}/", server.url)).request_lease("K-1", true);
    assert!(matches!(r, LeaseResponse::Issued { .. }));
    let body = server.requests.lock().unwrap()[0].1.clone();
    assert_eq!(serde_json::from_str::<Value>(&body).unwrap(), json!({"key": "K-1", "offline": true}));
}

#[test]
fn a_200_with_a_lease_failing_the_check_is_still_issued() {
    // The client does not check leases; Licensing does.
    let bad = lease(|c| c["products"] = json!(["cli"]));
    assert!(matches!(ask(Serve::Answer(200, lease_body(&bad))).0, LeaseResponse::Issued { .. }));
}

#[test]
fn a_200_without_a_lease_is_unavailable() {
    for body in ["{}", "not json", r#"{"lease": 5}"#] {
        assert!(
            matches!(ask(Serve::Answer(200, body.into())).0, LeaseResponse::Unavailable { status: Some(200), .. }),
            "{body}"
        );
    }
}

#[test]
fn bad_request_is_rejected() {
    assert_eq!(
        ask(Serve::Answer(400, r#"{"error":"unknown_prefix"}"#.into())).0,
        LeaseResponse::Rejected { error: "unknown_prefix".into() }
    );
}

#[test]
fn forbidden_is_no_access() {
    assert_eq!(ask(Serve::Answer(403, r#"{"error":"no_access"}"#.into())).0, LeaseResponse::NoAccess);
}

#[test]
fn rate_limit_and_server_errors_are_unavailable() {
    for status in [429, 500, 502] {
        assert_eq!(
            ask(Serve::Answer(status, r#"{"error":"upstream"}"#.into())).0,
            LeaseResponse::Unavailable { status: Some(status), message: format!("HTTP {status}") }
        );
    }
}

#[test]
fn a_server_that_never_answers_times_out() {
    let server = FakeServer::start(vec![Serve::Hang]);
    let started = Instant::now();
    let r = LeaseClient::new(&server.url).with_timeout(Duration::from_millis(300)).request_lease("K-1", false);
    assert!(matches!(r, LeaseResponse::Unavailable { status: None, .. }), "{r:?}");
    assert!(started.elapsed() < Duration::from_secs(3), "{:?}", started.elapsed());
}

#[test]
fn a_refused_connection_is_unavailable() {
    let r = LeaseClient::new(refused_url()).request_lease("K-1", false);
    assert!(matches!(r, LeaseResponse::Unavailable { status: None, .. }), "{r:?}");
}

#[test]
fn info_is_read() {
    let body = json!({
        "env": "sandbox", "portal_url": "https://sandbox.polar.sh/x/portal",
        "offline_prefixes": ["KURKIK-ALL", "KURKIK-REVIEW"],
        "page": {"title": "Offline keys", "lede": "Get one", "file_name": "kurkik.lease", "lease_env": "KURKIK_LICENSE_LEASE", "future": 1},
        "products": {"review": {"name": "Kurkik Review", "set_commands": ["kurkikr licence set"]}},
        "later": true
    });
    let server = FakeServer::start(vec![Serve::Answer(200, body.to_string()), Serve::Answer(500, "{}".into())]);
    let client = LeaseClient::new(&server.url);
    let info = client.info().unwrap();
    assert_eq!(info.env.as_deref(), Some("sandbox"));
    assert_eq!(info.offline_prefixes, ["KURKIK-ALL", "KURKIK-REVIEW"]);
    assert_eq!(info.page.lease_env.as_deref(), Some("KURKIK_LICENSE_LEASE"));
    assert_eq!(info.products["review"].name, "Kurkik Review");
    assert_eq!(server.requests.lock().unwrap()[0].0, "GET /v1/info HTTP/1.1");
    assert_eq!(client.info().unwrap_err().status, Some(500));
}
