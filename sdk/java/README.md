# polar-offline-licenses for Java

Checks offline keys (leases) issued by a [polar-offline-licenses](../../README.md) server, and keeps the leases of
Polar.sh license keys cached and renewed. It implements [docs/validating.md](../../docs/validating.md) and passes the
shared [test vectors](../testdata/README.md).

> **Status: `1.0.0-SNAPSHOT`, not published yet.** Build it locally with `./mvnw install` until `1.0.0` is on Maven
> Central.

- Java 17 or newer, a named module (`io.github.kurkik.offlinelicenses`); also works on the class path.
- No runtime dependencies: Ed25519 and HTTP come from the JDK.
- Products, variable names and the cache directory are settings. Public keys, environment and server URL are
  settings too, with the deployments this repository runs built in: `Deployments.get("sandbox")`,
  `Deployments.get("production")`.

```xml
<dependency>
  <groupId>io.github.kurkik</groupId>
  <artifactId>polar-offline-licenses</artifactId>
  <version>1.0.0-SNAPSHOT</version>
</dependency>
```

## Three layers

| Layer | Types | Network | Disk |
|---|---|---|---|
| verify | `Deployments`, `Deployment`, `Verifier`, `VerifierConfig`, `VerificationResult` (`Valid` / `Invalid`), `Reason`, `Lease`, `Holder`, `HolderLine` | no | no |
| client | `LeaseClient` (`requestLease` → `LeaseResponse`: `Issued` / `NoAccess` / `Rejected` / `Unavailable`; `info()`), `HttpTransport` | yes | no |
| licensing | `Licensing`, `LicensingConfig`, `LicenseStatus`, `KeyStore` (`InMemoryKeyStore`, `FileKeyStore`), `LeaseCache`, `LastSeen` | yes | yes |

Use only what you need. A product that only accepts offline keys needs only *verify*.

## Quick start: offline keys only

```java
import io.github.kurkik.offlinelicenses.*;
import java.time.Instant;

// The built-in deployment: its environment and public keys (from licensing.config.json).
Verifier verifier = new Verifier(Deployments.get("sandbox").verifierConfig("all", "review"));
// Your own deployment instead:
// VerifierConfig.builder().publicKey("acme-2027-01", "<raw key, base64url>").environment("production")
//         .acceptedProducts("all", "review").build();

VerificationResult result = verifier.verify(System.getenv("ACME_LICENSE_LEASE"), Instant.now());
if (result instanceof VerificationResult.Valid valid) {
    System.err.println("Licensed to " + valid.lease().holderText());
} else if (result instanceof VerificationResult.Invalid invalid) {
    System.err.println("Offline key refused: " + invalid.reason());   // e.g. expired, wrong_environment
}
```

`verify` never throws for bad input; the first failing step of the check gives the `Reason`. To catch a clock set back,
pass the last time a check passed as the third argument (`LastSeen` keeps it in a file).

## Quick start: license keys with licensing

`Licensing` finds the key (offline key in a variable, in a file named by a variable, license key in a variable, then
the key store), keeps each license key's lease in the cache, renews it in the background once a day, and records
`last_seen`.

```java
import io.github.kurkik.offlinelicenses.*;
import java.time.ZoneId;

LicensingConfig config = LicensingConfig.builder()
        .deployment(Deployments.get("sandbox"), "all", "review")    // server URL + verifier
        .namespace("review")                                        // lease-review-<sha256>.json
        .cacheDirectory(LeaseCache.defaultDirectory("acme", "ACME_CACHE"))
        .environmentPrefixes("ACME_REVIEW", "ACME")                 // ACME_REVIEW_LICENSE_LEASE, …, ACME_LICENSE_KEY
        .keyPrefixes("ACME-ALL-", "ACME-REVIEW-")
        .build();

try (Licensing licensing = Licensing.builder(config).keyStore(myKeychainStore).build()) {
    LicenseStatus status = licensing.check();      // waits ≤ 10 s only when a license key has no usable lease
    if (!status.unlocks("all", "review")) {
        status.skipped().forEach(s -> System.err.println(s.source() + ": " + s.detail()));
        System.exit(3);
    }
    System.err.println(HolderLine.format(status.lease().orElseThrow(), "Acme Review", ZoneId.systemDefault()));
    // … run the command …
    licensing.awaitIdle(LicensingConfig.DEFAULT_EXIT_WAIT);   // let a background renewal finish, at most 2 s
}
```

`licence set` and `licence clear` are `licensing.set(key)` (either kind; a license key is stored only if the server
issues a lease that passes, or if the server can't be reached) and `licensing.clear(key)`. `licence status` can use
`licensing.status()` (no network) and `licensing.describe(key)` (the cache file, its lease, last attempt and result).

Products with several keys (an IDE plugin) call `checkAll()`, which tries every source; `LicenseStatus.products()` is
then the union.

## Built-in deployments

`Deployments.get(name)` returns a `Deployment(serverUrl, env, kid, publicKeys)` read from
`src/main/resources/io/github/kurkik/offlinelicenses/deployments.json`. That file is generated from the repository's
`licensing.config.json` by `npm run sdk:deployments` (repository root), and the root `npm test` fails when it is stale:
never edit it by hand. A new key reaches products through an SDK release; keys are never fetched at run time.
`production` has no key yet: a verifier built from it rejects every lease with `unknown_key`.

## Configuration

| Setting | Where | Default | docs/validating.md |
|---|---|---|---|
| trusted public keys (`kid` → raw Ed25519 key, base64url) | `VerifierConfig.publicKey(s)`, or `Deployment.verifierConfig` | none (every lease `unknown_key`) | `PUBLIC_KEYS` |
| environment | `VerifierConfig.environment`, or the deployment's | required | `ENV` |
| accepted products | `VerifierConfig.acceptedProducts` | required | `ACCEPTED_PRODUCTS` |
| clock skew | `VerifierConfig.clockSkew` | 5 minutes | `CLOCK_SKEW` |
| server | `LicensingConfig.serverUrl`, or `LicensingConfig.Builder.deployment` | required | `SERVER_URL` |
| namespace in cache file names | `LicensingConfig.namespace` | required | Caching → Files |
| cache directory | `LicensingConfig.cacheDirectory`; `LeaseCache.defaultDirectory(app, overrideVariable)` | required | Caching → Files |
| offline key variables (source 1) | `leaseVariables` or `environmentPrefixes` (`P_LICENSE_LEASE`) | none | Where keys come from |
| offline key file variables (source 2) | `leaseFileVariables` or `environmentPrefixes` (`P_LICENSE_LEASE_FILE`) | none | |
| license key variables (source 3) | `keyVariables` or `environmentPrefixes` (`P_LICENSE_KEY`) | none | |
| key store (source 4) | `Licensing.Builder.keyStore` | empty `InMemoryKeyStore` | |
| accepted license key prefixes | `LicensingConfig.keyPrefixes` | none (every key goes to the server) | |
| renewal interval | `LicensingConfig.renewInterval` | 1 day | `RENEW_INTERVAL` |
| first fetch timeout | `LicensingConfig.firstFetchTimeout` | 10 seconds | `FIRST_FETCH_TIMEOUT` |
| ending soon | `LicensingConfig.endingSoon` | 3 days (`exp − now ≤ 3 days`) | `ENDING_SOON` |
| request timeout (renewals, `set`) | `LicensingConfig.requestTimeout` | 30 seconds | |
| exit wait | `licensing.awaitIdle(LicensingConfig.DEFAULT_EXIT_WAIT)` | 2 seconds | |
| clock, environment reader, executor, HTTP transport, last-seen file | `Licensing.Builder` | system UTC clock, `System::getenv`, one daemon thread, `HttpClient` | |

Background renewals run on the executor you give (`Licensing.Builder.executor`), or on one daemon thread that
`close()` stops. To use your platform's HTTP stack (an IDE's proxy settings), implement `HttpTransport`: return every
HTTP answer, throw `IOException` only when there is none.

What the SDK does with the cache files is in [docs/validating.md § Caching](../../docs/validating.md#caching); the
files are the same for every SDK, so products built with different SDKs can share a directory.

## Testing

From this directory, with JDK 17 or newer:

```bash
./mvnw verify
```

runs the unit tests, every case of [`../testdata/vectors.json`](../testdata/vectors.json) (read at test time), and the
licensing tests against a fake server on the JDK's `HttpServer`.

Integration tests call a deployed sandbox server ([TESTING.md](../TESTING.md)); they are skipped when no
`POL_IT_KEY_*` variable is set, and make 11 requests:

```bash
set -a; . ~/.config/polar-offline-licenses/sandbox-it.env; set +a
```

```bash
./mvnw verify -Pintegration
```

The server URL, environment and public keys default to the built-in `sandbox` deployment. `POL_IT_SERVER_URL`,
`POL_IT_ENV`, `POL_IT_PUBLIC_KEYS`, `POL_IT_ACCEPTED` and `POL_IT_UNKNOWN_KEY` (a made-up key with a known prefix)
override them for another deployment.

## Developing

- Layout: everything public is in `io.github.kurkik.offlinelicenses`; `…internal` (JSON, base64url, atomic files) is
  not exported by the module.
- The build compiles with `-Xlint:all -Xdoclint:all/protected -Werror`: every public type and member needs Javadoc.
- Tests run on the class path (`useModulePath=false`) because the fake server uses `jdk.httpserver`.
- Behaviour follows the JavaScript reference verifier in `test/vectors.test.ts`: whitespace is trimmed like
  `String.prototype.trim`, base64url is decoded like Node's `Buffer` (a lone trailing character is dropped), and
  numbers count as integers like `Number.isSafeInteger` (`1.0` is `1`).
- A change to the check goes into docs/validating.md and `testdata/vectors.json` first, then into every SDK.
- Commits: `feat(java-sdk): …`, `fix(java-sdk): …`, `test(java-sdk): …`, `docs(java-sdk): …`, `build(java-sdk): …`.
- Releasing: [RELEASING.md](../RELEASING.md). Check the release build without publishing:

  ```bash
  ./mvnw -Prelease verify
  ```
