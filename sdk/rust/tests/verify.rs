//! docs/validating.md § Tests: each check step rejects on its own; unknown claims are ignored.

use std::time::Duration;

use base64::Engine;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use common::*;
use polar_offline_licenses::{Reason, Verification, Verifier};
use serde_json::json;

mod common;

fn verifier() -> Verifier {
    Verifier::new(verifier_config()).unwrap()
}

fn reason(token: &str) -> Option<Reason> {
    verifier().verify(token, NOW, None).reason()
}

#[test]
fn a_good_lease_passes() {
    let v = verifier().verify(&sign(&claims()), NOW, None);
    let lease = v.lease().unwrap();
    assert!(v.is_valid());
    assert_eq!(lease.products, ["review"]);
    assert_eq!(lease.basis, "renewing");
    assert_eq!(lease.holder_text(), "Jane D. (j•••@example.com)");
    assert!(lease.has_product("review"));
    assert!(!lease.ends_within(NOW, Duration::from_secs(3 * DAY as u64)));
    assert!(lease.ends_within(NOW, Duration::from_secs(15 * DAY as u64)), "exactly ENDING_SOON before exp");
    assert!(lease.ends_within(NOW, Duration::from_secs(16 * DAY as u64)));
}

#[test]
fn malformed_tokens() {
    for t in ["", "a", "a.b", "a.b.c.d", "..", "a..c", "!!.!!.!!", "a=.b.c"] {
        assert_eq!(reason(t), Some(Reason::Malformed), "{t:?}");
    }
    let good = sign(&claims());
    let parts: Vec<&str> = good.split('.').collect();
    let not_json = URL_SAFE_NO_PAD.encode("not json");
    assert_eq!(reason(&format!("{not_json}.{}.{}", parts[1], parts[2])), Some(Reason::Malformed));
    let array = URL_SAFE_NO_PAD.encode("[]");
    assert_eq!(reason(&format!("{array}.{}.{}", parts[1], parts[2])), Some(Reason::Malformed));
    // Signed, but claims of the wrong type: checked after the signature and the version.
    for f in [
        (|c: &mut serde_json::Value| c["env"] = json!(1)) as fn(&mut serde_json::Value),
        |c| c["lic"] = json!(null),
        |c| c["products"] = json!("review"),
        |c| c["products"] = json!(["review", 1]),
        |c| c["holder"] = json!("Jane"),
        |c| c["holder"]["name"] = json!(5),
        |c| c["holder"]["email_masked"] = json!(null),
        |c| c["basis"] = json!(1),
        |c| c["iat"] = json!("1"),
        |c| c["exp"] = json!(1.5),
        |c| c["exp"] = json!(9_007_199_254_740_992_u64),
        |c| {
            c.as_object_mut().unwrap().remove("holder");
        },
    ] {
        let t = lease(f);
        assert_eq!(reason(&t), Some(Reason::Malformed), "{t}");
    }
}

#[test]
fn wrong_algorithm() {
    for alg in [json!("HS256"), json!("none"), json!("eddsa"), json!(null), json!(1)] {
        let t = sign_with(&SEED, &json!({"alg": alg, "kid": KID}), &claims());
        assert_eq!(reason(&t), Some(Reason::UnsupportedAlgorithm), "{alg}");
    }
    assert_eq!(reason(&sign_with(&SEED, &json!({"kid": KID}), &claims())), Some(Reason::UnsupportedAlgorithm));
}

#[test]
fn unknown_key() {
    assert_eq!(
        reason(&sign_with(&SEED, &json!({"alg": "EdDSA", "kid": "other"}), &claims())),
        Some(Reason::UnknownKey)
    );
    assert_eq!(reason(&sign_with(&SEED, &json!({"alg": "EdDSA"}), &claims())), Some(Reason::UnknownKey));
    assert_eq!(reason(&sign_with(&SEED, &json!({"alg": "EdDSA", "kid": 1}), &claims())), Some(Reason::UnknownKey));
}

#[test]
fn bad_signature() {
    assert_eq!(
        reason(&sign_with(&OTHER_SEED, &json!({"alg": "EdDSA", "kid": KID}), &claims())),
        Some(Reason::BadSignature)
    );
    let good = sign(&claims());
    let parts: Vec<&str> = good.split('.').collect();
    let mut changed = claims();
    changed["products"] = json!(["all"]);
    let swapped = format!("{}.{}.{}", parts[0], URL_SAFE_NO_PAD.encode(changed.to_string()), parts[2]);
    assert_eq!(reason(&swapped), Some(Reason::BadSignature));
    let short = format!("{}.{}.{}", parts[0], parts[1], URL_SAFE_NO_PAD.encode([1u8; 63]));
    assert_eq!(reason(&short), Some(Reason::BadSignature));
    let long = format!("{}.{}.{}", parts[0], parts[1], URL_SAFE_NO_PAD.encode([1u8; 65]));
    assert_eq!(reason(&long), Some(Reason::BadSignature));
}

#[test]
fn unsupported_version() {
    for v in [json!(2), json!("1"), json!(0), json!(null)] {
        assert_eq!(reason(&lease(|c| c["v"] = v.clone())), Some(Reason::UnsupportedVersion), "{v}");
    }
    assert_eq!(
        reason(&lease(|c| {
            c.as_object_mut().unwrap().remove("v");
        })),
        Some(Reason::UnsupportedVersion)
    );
    // v is checked before the other claims' types.
    assert_eq!(
        reason(&lease(|c| {
            c["v"] = json!(2);
            c["exp"] = json!("soon");
        })),
        Some(Reason::UnsupportedVersion)
    );
    assert!(reason(&lease(|c| c["v"] = json!(1.0))).is_none());
}

#[test]
fn wrong_environment() {
    let t = lease(|c| c["env"] = json!("production"));
    let v = verifier().verify(&t, NOW, None);
    assert_eq!(v.reason(), Some(Reason::WrongEnvironment));
    assert_eq!(v.lease().unwrap().env, "production", "the claims come with the reason");
}

#[test]
fn no_accepted_product() {
    assert_eq!(reason(&lease(|c| c["products"] = json!(["cli", "asyncapi"]))), Some(Reason::NoAcceptedProduct));
    assert_eq!(reason(&lease(|c| c["products"] = json!([]))), Some(Reason::NoAcceptedProduct));
    assert_eq!(reason(&lease(|c| c["products"] = json!(["cli", "all"]))), None);
}

#[test]
fn issued_in_future() {
    assert_eq!(reason(&lease(|c| c["iat"] = json!(NOW + 300))), None);
    assert_eq!(reason(&lease(|c| c["iat"] = json!(NOW + 301))), Some(Reason::IssuedInFuture));
}

#[test]
fn clock_set_back() {
    let t = sign(&claims());
    assert!(verifier().verify(&t, NOW, Some(NOW + 300)).is_valid());
    assert_eq!(verifier().verify(&t, NOW, Some(NOW + 301)).reason(), Some(Reason::ClockSetBack));
    // Before expiry in the order.
    let expired = lease_until(NOW - 1);
    assert_eq!(verifier().verify(&expired, NOW, Some(NOW + DAY)).reason(), Some(Reason::ClockSetBack));
}

#[test]
fn expired() {
    assert!(verifier().verify(&lease_until(NOW + 1), NOW, None).is_valid());
    let v = verifier().verify(&lease_until(NOW), NOW, None);
    assert_eq!(v.reason(), Some(Reason::Expired));
    assert_eq!(v.lease().unwrap().exp, NOW);
    assert_eq!(v.into_result(), Err(Reason::Expired));
}

#[test]
fn unknown_claims_and_header_fields_are_ignored_and_kept() {
    let mut c = claims();
    c["seats"] = json!(5);
    c["basis"] = json!("some_future_basis");
    let t = sign_with(&SEED, &json!({"alg": "EdDSA", "kid": KID, "typ": "anything", "x": [1]}), &c);
    let lease = verifier().verify(&t, NOW, None).into_result().unwrap();
    assert_eq!(lease.other.get("seats"), Some(&json!(5)));
    assert_eq!(lease.basis, "some_future_basis");
    assert_eq!(serde_json::to_value(&lease).unwrap(), c);
}

#[test]
fn surrounding_whitespace_is_trimmed() {
    assert!(verifier().verify(&format!(" \t{}\r\n", sign(&claims())), NOW, None).is_valid());
}

#[test]
fn rotation_accepts_either_key() {
    let v = Verifier::new(verifier_config().with_public_key("unit-2", public_key(&OTHER_SEED))).unwrap();
    let t = sign_with(&OTHER_SEED, &json!({"alg": "EdDSA", "kid": "unit-2"}), &claims());
    assert!(v.verify(&t, NOW, None).is_valid());
    assert!(v.verify(&sign(&claims()), NOW, None).is_valid());
}

#[test]
fn garbage_never_panics() {
    let v = verifier();
    for t in ["\u{0}", "é.é.é", "a.b.c", "....", &"A".repeat(10_000), "eyJ9.eyJ9.eyJ9"] {
        assert!(matches!(v.verify(t, NOW, None), Verification::Invalid { .. }));
    }
}
