# polar-offline-licenses (Rust)

Check offline keys (leases) issued by a [polar-offline-licenses](https://github.com/kurkik/polar-offline-licenses)
server, and keep them renewed. Implements [docs/validating.md](https://github.com/kurkik/polar-offline-licenses/blob/master/docs/validating.md); the other SDKs
([sdk/](https://github.com/kurkik/polar-offline-licenses/blob/master/sdk/README.md)) behave the same and share the cache files.

> **Status: `1.0.0-SNAPSHOT`, not published.** Rust 1.85 or newer, edition 2024.

```toml
[dependencies]
polar-offline-licenses = { git = "https://github.com/kurkik/polar-offline-licenses" } # until 1.0.0 is on crates.io
```

| Layer | Use it for | Network | Disk |
|---|---|---|---|
| `verify` | checking an offline key: format, signature, version, environment, products, time | no | no |
| `client` | `POST /v1/lease`, `GET /v1/info` | yes | no |
| `licensing` | finding keys in order, caching and renewing leases, `last_seen` | yes | yes |

Nothing is specific to one product: public keys, environment, products, server URL, variable names and the cache
directory are all settings.

## Quick start: offline keys only

A product that only accepts offline keys needs only `verify`. No network, no disk.

```rust
use polar_offline_licenses::{Verification, Verifier, VerifierConfig, unix_now, utc_date};

let verifier = Verifier::new(
    VerifierConfig::new("production")
        .with_public_key("production-2027-01", "<raw Ed25519 public key, base64url>")
        .with_public_key("production-2027-07", "<the next key, for rotation>")
        .with_accepted_products(["all", "review"]),
)?;

let token = std::env::var("EXAMPLE_LICENSE_LEASE").unwrap_or_default();
match verifier.verify(&token, unix_now(), None) {
    Verification::Valid(lease) => eprintln!(
        "Licensed to {} · Example · offline until {}", lease.holder_text(), utc_date(lease.exp)
    ),
    Verification::Invalid { reason, lease } => {
        // reason.code() is one of the shared codes: malformed, unsupported_algorithm, unknown_key, bad_signature,
        // unsupported_version, wrong_environment, no_accepted_product, issued_in_future, clock_set_back, expired.
        match lease {
            Some(l) if reason.code() == "expired" => eprintln!("offline key expired on {}, get a new one", utc_date(l.exp)),
            _ => eprintln!("offline key refused: {}", reason.description()),
        }
    }
}
```

`verify(token, now, last_seen)` never fails or panics on bad input. Pass the last time the check passed as
`last_seen` to catch a clock set back; `cache::LastSeen` keeps it in a file for you.

## Quick start: license keys with licensing

```rust
use polar_offline_licenses::{FileKeyStore, Licensing, LicensingConfig, VerifierConfig};
use polar_offline_licenses::cache::default_cache_dir;

let config = LicensingConfig::new(
    VerifierConfig::new("production")
        .with_public_key("production-2027-01", "<raw Ed25519 public key, base64url>")
        .with_accepted_products(["all", "review"]),
    "https://license.example.com",
    "review",                                                    // cache namespace
    default_cache_dir(Some("EXAMPLE_CACHE"), "example-review").expect("a home directory"),
)
.with_lease_vars(["EXAMPLE_REVIEW_LICENSE_LEASE", "EXAMPLE_LICENSE_LEASE"])
.with_lease_file_vars(["EXAMPLE_REVIEW_LICENSE_LEASE_FILE", "EXAMPLE_LICENSE_LEASE_FILE"])
.with_key_vars(["EXAMPLE_REVIEW_LICENSE_KEY", "EXAMPLE_LICENSE_KEY"])
.with_key_prefixes(["EXAMPLE-REVIEW-", "EXAMPLE-ALL-"]);

let licensing = Licensing::builder(config)
    .key_store(FileKeyStore::new("/path/to/keys")) // or your own KeyStore over the OS keychain
    .build()?;

// `licence set <key>`: an offline key is checked; a license key is sent to the server and its lease cached.
licensing.set_key(&key_from_the_user)?;

// Every licensed operation:
match licensing.check() {
    Ok(license) => {
        let soon = if license.ends_soon { " (ends soon)" } else { "" };
        eprintln!("Licensed to {}{soon}", license.holder_text());
        for skipped in &license.skipped {
            eprintln!("  skipped {skipped}"); // e.g. "offline key in EXAMPLE_LICENSE_LEASE: expired on 2027-03-19"
        }
    }
    Err(refusal) => {
        eprintln!("not licensed: {refusal}");
        std::process::exit(77);
    }
}

// Before a CLI exits: give a background renewal up to 2 s to finish.
licensing.wait_before_exit();
```

What `check()` does, in order (docs/validating.md):

1. an offline key in a lease variable, then in a file named by a lease-file variable (trimmed);
2. a license key in a key variable;
3. the keys in the `KeyStore`, offline keys or license keys, in order.

An offline key that fails the check is skipped and listed in `license.skipped` / `refusal.skipped`. For a license key,
a valid cached lease is used with no network; once `renew_interval` has passed since the last attempt, the attempt is
recorded and the lease renewed on a background thread. With no usable lease, the server is asked now, waiting at most
`first_fetch_timeout`. Only a `403` deletes a cached lease; `400`, `429`, `5xx`, timeouts and no network keep it.

Also on `Licensing`: `add_key`, `remove_key`, `clear` (`licence clear`), `renew` (a "refresh" command), `describe(key)`
and `cache_file(key)` (for `licence status`), `await_idle(timeout)`.

## Built-in deployments

The crate carries the server URL, environment, current `kid` and public keys of this repository's own deployment, in
`deployments.json` (a copy of [sdk/deployments.json](https://github.com/kurkik/polar-offline-licenses/blob/master/sdk/deployments.json),
generated from `licensing.config.json` by `npm run sdk:deployments`):

```rust
use polar_offline_licenses::{Deployments, LicensingConfig, Verifier};

let sandbox = Deployments::get("sandbox").expect("built in"); // or "production"
let verifier = Verifier::new(sandbox.verifier_config(["all", "review"]))?;
let server_url = sandbox.server_url.clone().expect("a server URL");
let config = LicensingConfig::new(sandbox.verifier_config(["all", "review"]), server_url, "review", cache_dir);
```

A `Deployment` has `server_url` (`None` if the environment has none), `env`, `kid` and `public_keys`. An environment with no key yet (empty
`public_keys`) gives a verifier that rejects every token with `unknown_key`. New keys reach products through a new
crate version; keys are never fetched at run time. A product with its own deployment passes its own URL, environment
and keys instead.

## Configuration

| `LicensingConfig` | Default | docs/validating.md |
|---|---|---|
| `verifier` (`VerifierConfig`: `public_keys`, `env`, `accepted_products`, `clock_skew`) | `clock_skew` 5 min | `PUBLIC_KEYS`, `ENV`, `ACCEPTED_PRODUCTS`, `CLOCK_SKEW` |
| `server_url` | | `SERVER_URL` |
| `namespace` | | `<namespace>` of the cache files |
| `cache_dir` | see `cache::default_cache_dir` | `$<PRODUCT>_CACHE`, else the state directory |
| `lease_vars`, `lease_file_vars`, `key_vars` | none | product-specific first, then shared |
| `key_prefixes` | none: any key goes to the server | prefixes the product accepts |
| `renew_interval` | 1 day | `RENEW_INTERVAL` |
| `first_fetch_timeout` | 10 s | `FIRST_FETCH_TIMEOUT` |
| `renewal_timeout` | 30 s | timeout of a background renewal |
| `ending_soon` | 3 days | `ENDING_SOON` |
| `exit_wait` | 2 s | how long `wait_before_exit` waits |
| `env` | `std::env::var` | replace in tests |

`Licensing::builder(config)` also takes `.key_store(…)` (default in memory), `.client(…)` (default `LeaseClient::new`
over ureq) and `.clock(…)` (default `SystemClock`; `ManualClock` for tests).

### Cache files

The same files as every other SDK ([docs/validating.md § Caching](https://github.com/kurkik/polar-offline-licenses/blob/master/docs/validating.md#caching)):
`lease-<namespace>-<sha256 of the trimmed key>.json` with
`{"format":1,"lease":"…","renewal_attempted_at":…,"last_result":"issued"}`, and `last-seen-<namespace>`. Written
atomically, mode 600 on Unix.

## Feature flags

| Feature | Default | Adds |
|---|---|---|
| `client` | yes | `UreqTransport` and `LeaseClient::new`: ureq 3 with rustls and the Mozilla roots; honours `HTTPS_PROXY`, `HTTP_PROXY`, `ALL_PROXY`, `NO_PROXY` |
| `integration` | no | the integration tests against a sandbox server |

Without `client` (`default-features = false`) the crate has no HTTP dependency: implement `Transport` for your HTTP
library and pass it to `LeaseClient::with_transport`.

### Async code

The API is blocking. In async code either run `Licensing::check` on a blocking thread (`spawn_blocking`), or do the
HTTP yourself and reuse the rest:

```rust
let request = polar_offline_licenses::lease_request(server_url, &key, false); // method, url, content type, body
let response = reqwest::Client::new()
    .post(&request.url).header("Content-Type", "application/json").body(request.body)
    .send().await?;
let status = response.status().as_u16();
let answer = polar_offline_licenses::LeaseResponse::from_http(status, &response.bytes().await?);
```

## Testing

From `sdk/rust`:

```bash
cargo test
```

runs the unit tests, every case of [`../testdata/vectors.json`](https://github.com/kurkik/polar-offline-licenses/blob/master/sdk/testdata/README.md) (read at test time), a local
fake server (`std::net::TcpListener`) and the cache tests.

Integration tests call a sandbox server ([sdk/TESTING.md](https://github.com/kurkik/polar-offline-licenses/blob/master/sdk/TESTING.md)). They read `POL_IT_SERVER_URL`,
`POL_IT_ENV`, `POL_IT_PUBLIC_KEYS` (default: the built-in `sandbox` deployment), `POL_IT_ACCEPTED` and the
`POL_IT_KEY_*` license keys; a test whose key is not set is skipped. The suite makes at most 11 requests.

```bash
set -a; . ~/.config/polar-offline-licenses/sandbox-it.env; set +a
```

```bash
cargo test --features integration --test integration
```

## Developing

```bash
cargo fmt --check && cargo clippy --all-targets --all-features -- -D warnings && cargo test
```

```bash
cargo clippy --no-default-features --all-targets -- -D warnings && cargo test --no-default-features
```

- `#![forbid(unsafe_code)]`, and every public item is documented (`#![warn(missing_docs)]`).
- A change to the check goes into docs/validating.md and `sdk/testdata/vectors.json` first, then into every SDK.
- Commits: `feat(rust-sdk): …`, `fix(rust-sdk): …`, `test(rust-sdk): …`.
- Releasing: [sdk/RELEASING.md](https://github.com/kurkik/polar-offline-licenses/blob/master/sdk/RELEASING.md).

## License

Apache-2.0.
