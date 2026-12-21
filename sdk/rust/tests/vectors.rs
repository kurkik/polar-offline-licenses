//! Every case of `sdk/testdata/vectors.json`, read at test time (no copy).

use std::path::PathBuf;

use polar_offline_licenses::cache::{CacheEntry, LastSeen, LeaseCache, key_hash, last_seen_file_name, lease_file_name};
use polar_offline_licenses::{Holder, LastResult, Reason, Verification, Verifier, VerifierConfig, holder_text};
use serde_json::Value;

mod common;

fn vectors() -> Value {
    let path = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../testdata/vectors.json");
    let text = std::fs::read_to_string(&path).unwrap_or_else(|e| panic!("{}: {e}", path.display()));
    serde_json::from_str(&text).unwrap()
}

fn strings(v: &Value) -> Vec<String> {
    v.as_array().unwrap().iter().map(|s| s.as_str().unwrap().to_string()).collect()
}

#[test]
fn the_file_has_the_expected_format() {
    let v = vectors();
    assert_eq!(v["format"], 1);
    let reasons: Vec<String> = strings(&v["reasons"]);
    let ours: Vec<String> = Reason::ALL.iter().map(|r| r.code().to_string()).collect();
    assert_eq!(reasons, ours, "the reasons and their order");
}

#[test]
fn every_verify_case() {
    let v = vectors();
    let skew = std::time::Duration::from_secs(v["clock_skew_seconds"].as_u64().unwrap());
    let cases = v["verify"].as_array().unwrap();
    assert!(cases.len() >= 49, "{} cases", cases.len());
    let mut failures = Vec::new();
    for case in cases {
        let name = case["name"].as_str().unwrap();
        let mut config = VerifierConfig::new(case["env"].as_str().unwrap())
            .with_accepted_products(strings(&case["accepted_products"]))
            .with_clock_skew(skew);
        for (kid, key) in v["public_keys"].as_object().unwrap() {
            config = config.with_public_key(kid, key.as_str().unwrap());
        }
        let verifier = Verifier::new(config).unwrap();
        let result =
            verifier.verify(case["token"].as_str().unwrap(), case["now"].as_i64().unwrap(), case["last_seen"].as_i64());
        let expected = &case["expected"];
        let ok = match (&result, expected["valid"].as_bool().unwrap()) {
            (Verification::Valid(lease), true) => {
                serde_json::to_value(lease).unwrap() == expected["lease"]
                    && lease.holder_text() == expected["holder_text"].as_str().unwrap()
            }
            (Verification::Invalid { reason, .. }, false) => reason.code() == expected["reason"].as_str().unwrap(),
            _ => false,
        };
        if !ok {
            failures.push(format!("{name}: got {result:?}, expected {expected}"));
        }
    }
    assert!(failures.is_empty(), "{} failing cases:\n{}", failures.len(), failures.join("\n"));
}

#[test]
fn every_holder_line_case() {
    let v = vectors();
    for case in v["holder_line"]["cases"].as_array().unwrap() {
        let holder: Holder = serde_json::from_value(case["holder"].clone()).unwrap();
        assert_eq!(holder_text(&holder), case["text"].as_str().unwrap(), "{}", case["holder"]);
        assert_eq!(holder.text(), case["text"].as_str().unwrap());
    }
}

#[test]
fn the_cache_case_names_and_reads_the_files() {
    let v = vectors();
    let c = &v["cache"];
    let ns = c["namespace"].as_str().unwrap();
    let key = c["key"].as_str().unwrap();
    assert_eq!(key_hash(key), c["sha256_hex"].as_str().unwrap());
    assert_eq!(lease_file_name(ns, key), c["file_name"].as_str().unwrap());
    assert_eq!(last_seen_file_name(ns), c["last_seen_file_name"].as_str().unwrap());

    // The documented file, as another SDK would write it, is read by this one.
    let dir = common::temp_dir("vector-cache");
    std::fs::write(dir.join(c["file_name"].as_str().unwrap()), c["file_content"].to_string()).unwrap();
    std::fs::write(dir.join(c["last_seen_file_name"].as_str().unwrap()), c["last_seen_file_content"].as_str().unwrap())
        .unwrap();
    let cache = LeaseCache::new(&dir, ns);
    let entry = cache.load(key).expect("the vector's lease file");
    let content = &c["file_content"];
    assert_eq!(entry.lease.as_deref(), content["lease"].as_str());
    assert_eq!(entry.renewal_attempted_at, content["renewal_attempted_at"].as_i64().unwrap());
    assert_eq!(entry.last_result, Some(LastResult::Issued));
    let seen = LastSeen::new(&dir, ns).get().unwrap();
    assert_eq!(seen.to_string(), c["last_seen_file_content"].as_str().unwrap().trim());

    // And what this SDK writes is the same JSON.
    let written: Value = serde_json::from_str(&entry.to_json()).unwrap();
    assert_eq!(&written, content);
    assert_eq!(CacheEntry::from_json(&entry.to_json()), Some(entry.clone()));

    // The cached lease passes the check with the vectors' keys at the last-seen time.
    let mut config = VerifierConfig::new("test").with_accepted_products(["all", "review"]);
    for (kid, k) in v["public_keys"].as_object().unwrap() {
        config = config.with_public_key(kid, k.as_str().unwrap());
    }
    let verifier = Verifier::new(config).unwrap();
    assert!(verifier.verify(entry.lease.as_deref().unwrap(), seen, Some(seen)).is_valid());
    std::fs::remove_dir_all(&dir).unwrap();
}
