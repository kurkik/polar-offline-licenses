//! Built-in deployments: the server URL, environment, current `kid` and public keys of each environment of the
//! polar-offline-licenses deployment this crate ships with.
//!
//! They come from `deployments.json` in the crate, a copy of `sdk/deployments.json` that the repository's
//! `npm run sdk:deployments` generates from `licensing.config.json`, so keys change in one place. A new key reaches
//! products through a new crate version; keys are never fetched at run time. Products running their own deployment
//! pass their own server URL, environment and keys instead.
//!
//! ```
//! use polar_offline_licenses::{Deployments, Verifier};
//!
//! let sandbox = Deployments::get("sandbox").expect("a built-in deployment");
//! let verifier = Verifier::new(sandbox.verifier_config(["all", "review"]))?;
//! # Ok::<(), polar_offline_licenses::ConfigError>(())
//! ```

use std::collections::BTreeMap;
use std::sync::OnceLock;

use serde::Deserialize;

use crate::verify::VerifierConfig;

const JSON: &str = include_str!("../deployments.json");

/// One environment of a deployment.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
#[non_exhaustive]
pub struct Deployment {
    /// Where leases come from, such as `https://license-sandbox.pavelon.dev`; `None` when the environment has no
    /// server configured.
    pub server_url: Option<String>,
    /// The environment leases are issued in (`env` claim), such as `sandbox`.
    pub env: String,
    /// The `kid` the server signs with now.
    pub kid: String,
    /// Every trusted `kid` → raw Ed25519 public key, base64url. Empty while the environment has no key: its verifier
    /// then rejects every token with `unknown_key`.
    pub public_keys: BTreeMap<String, String>,
}

impl Deployment {
    /// A verifier configuration for this environment's keys and `env`, accepting `products`.
    pub fn verifier_config<I, S>(&self, products: I) -> VerifierConfig
    where
        I: IntoIterator<Item = S>,
        S: Into<String>,
    {
        let mut config = VerifierConfig::new(&self.env).with_accepted_products(products);
        for (kid, key) in &self.public_keys {
            config = config.with_public_key(kid, key);
        }
        config
    }
}

#[derive(Deserialize)]
struct File {
    format: u32,
    deployments: BTreeMap<String, Deployment>,
}

/// The built-in deployments, by environment name (`sandbox`, `production`).
#[derive(Debug, Clone, Copy)]
pub struct Deployments;

impl Deployments {
    fn all_parsed() -> &'static BTreeMap<String, Deployment> {
        static PARSED: OnceLock<BTreeMap<String, Deployment>> = OnceLock::new();
        PARSED.get_or_init(|| {
            let file: File = serde_json::from_str(JSON).expect("the built-in deployments.json is valid");
            assert_eq!(file.format, 1, "the built-in deployments.json has format 1");
            file.deployments
        })
    }

    /// The deployment named `name`, such as `sandbox` or `production`.
    pub fn get(name: &str) -> Option<&'static Deployment> {
        Self::all_parsed().get(name)
    }

    /// Every built-in deployment, by name.
    pub fn all() -> &'static BTreeMap<String, Deployment> {
        Self::all_parsed()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::verify::{Reason, Verifier};

    #[test]
    fn sandbox_and_production_are_built_in() {
        let sandbox = Deployments::get("sandbox").unwrap();
        assert_eq!(sandbox.env, "sandbox");
        assert!(sandbox.server_url.as_deref().is_some_and(|u| u.starts_with("https://")));
        assert!(sandbox.public_keys.contains_key(&sandbox.kid), "the current kid is trusted");
        assert!(Verifier::new(sandbox.verifier_config(["all"])).is_ok());
        let production = Deployments::get("production").unwrap();
        assert_eq!(production.env, "production");
        assert!(Deployments::get("staging").is_none());
        assert_eq!(Deployments::all().len(), 2);
    }

    #[test]
    fn an_environment_without_keys_rejects_everything_as_unknown_key() {
        let empty =
            Deployment { server_url: None, env: "production".into(), kid: "none".into(), public_keys: BTreeMap::new() };
        let verifier = Verifier::new(empty.verifier_config(["all"])).unwrap();
        let token = "eyJhbGciOiJFZERTQSIsImtpZCI6Im5vbmUifQ.eyJ2IjoxfQ.c2ln";
        assert_eq!(verifier.verify(token, 0, None).reason(), Some(Reason::UnknownKey));
    }

    #[test]
    fn a_null_server_url_is_read() {
        let d: Deployment =
            serde_json::from_str(r#"{"server_url": null, "env": "e", "kid": "k", "public_keys": {}}"#).unwrap();
        assert_eq!(d.server_url, None);
    }

    #[test]
    fn the_crate_copy_matches_the_repository_file() {
        let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../deployments.json");
        if let Ok(repo) = std::fs::read_to_string(&path) {
            let repo: serde_json::Value = serde_json::from_str(&repo).unwrap();
            let ours: serde_json::Value = serde_json::from_str(JSON).unwrap();
            assert_eq!(ours, repo, "run npm run sdk:deployments at the repository root");
        }
    }
}
