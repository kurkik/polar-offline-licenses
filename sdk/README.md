# SDKs

Libraries that check offline keys and keep leases for products that use this server. They implement
[docs/validating.md](../docs/validating.md), and nothing in them is specific to Kurkik: public keys, environment,
products, server URL, variable names and the cache directory are all settings.

> **Status: in development, `1.0.0-SNAPSHOT`.** Nothing is published yet. `1.0.0` comes when all four pass their
> unit and integration tests.

| SDK | For | Minimum | Runtime dependencies | Package (from 1.0.0) | Guide |
|---|---|---|---|---|---|
| Java | JVM apps, Spring Boot 4 | Java 17 | none | Maven Central `io.github.kurkik:polar-offline-licenses` | [java/](java/README.md) |
| Kotlin | Kotlin/JVM apps | Kotlin 2.2, Java 17 | the Java SDK, kotlin-stdlib | Maven Central `io.github.kurkik:polar-offline-licenses-kotlin` | [kotlin/](kotlin/README.md) |
| TypeScript | Node.js, Deno, Bun, Workers, browsers | Node 22, TypeScript 5.0 | none | npm `polar-offline-licenses` | [typescript/](typescript/README.md) |
| Rust | CLIs and services | Rust 1.85 | `ed25519-dalek`, `base64`, `serde`, `serde_json`, `sha2`; `ureq` with the default `client` feature | crates.io `polar-offline-licenses` | [rust/](rust/README.md) |

## What each SDK contains

| Layer | Does | Network | Disk |
|---|---|---|---|
| verify | checks an offline key or lease: format, signature, version, environment, products, time; returns the lease or the [reason](../docs/validating.md#the-check) | no | no |
| client | asks the server for a lease: `POST /v1/lease`, and reads `GET /v1/info` | yes | no |
| licensing | finds keys in order, caches leases, renews them in the background, records `last_seen` | yes | yes |

Use only the layer you need. A product that only accepts offline keys needs only *verify*.

Not included, because they differ per product and would add dependencies: storing keys in the OS keychain, commands
such as `licence set`, exit codes, which features a product unlocks. *licensing* takes a key store you implement; the
SDKs include an in-memory and a plain-file one.

## Same names in every SDK

| Concept | Name | Notes |
|---|---|---|
| settings | `VerifierConfig`, `LicensingConfig` | public keys (`kid` → raw Ed25519 key, base64url), env, accepted products, durations from docs/validating.md |
| the check | `Verifier.verify(token, now, lastSeen)` | never throws for bad input |
| result | `Valid(lease)` / `Invalid(reason, lease?)` | |
| reasons | `malformed`, `unsupported_algorithm`, `unknown_key`, `bad_signature`, `unsupported_version`, `wrong_environment`, `no_accepted_product`, `issued_in_future`, `clock_set_back`, `expired` | spelled in each language's style |
| lease | `Lease`, `Holder` | claims from [offline-key-format.md](../docs/offline-key-format.md) |
| server | `LeaseClient.requestLease(key, offline)` → `Issued` / `NoAccess` / `Rejected` / `Unavailable` | |
| orchestration | `Licensing`, `KeyStore`, `LeaseCache`, `LastSeen` | |
| holder | `holderText(holder)` | `Jane D. (j•••@example.com)`; products add their name and date around it |

## Shared test data

[testdata/](testdata/README.md): the cases every SDK runs, and the script that sets up sandbox test customers.

- Testing an SDK, or your product with an SDK: [TESTING.md](TESTING.md)
- Releasing: [RELEASING.md](RELEASING.md)

## Contributing

Conventional commits with the SDK as scope: `feat(java-sdk): …`, `fix(rust-sdk): …`, `test(ts-sdk): …`,
`docs(kotlin-sdk): …`. A change to the check goes into docs/validating.md and `testdata/vectors.json` first, then into
all four SDKs.
