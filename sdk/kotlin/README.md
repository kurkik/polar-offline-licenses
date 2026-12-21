# polar-offline-licenses for Kotlin

Checks offline keys (leases) issued by a [polar-offline-licenses](../../README.md) server, and keeps the leases of
Polar.sh license keys cached and renewed: an idiomatic Kotlin layer over the [Java SDK](../java/README.md), which
does the work. It adds DSL builders, `kotlin.time` interop and nullable accessors; the types you get back
(`Verifier`, `Lease`, `VerificationResult`, `Licensing`, …) are the Java SDK's, so its documentation applies.

> **Status: `1.0.0-SNAPSHOT`, not published yet.** Until `1.0.0` is on Maven Central, install both SDKs locally
> (below, [Developing](#developing)) and use `mavenLocal()`.

- Kotlin 2.2 or newer, Java 17 or newer (Kotlin/JVM only).
- Runtime dependencies: the Java SDK (`io.github.kurkik:polar-offline-licenses`, same version) and `kotlin-stdlib`.
- Package `io.github.kurkik.offlinelicenses.kotlin`; `Automatic-Module-Name` `io.github.kurkik.offlinelicenses.kotlin`.

```kotlin
dependencies {
    implementation("io.github.kurkik:polar-offline-licenses-kotlin:1.0.0-SNAPSHOT")
}
```

## Quick start: offline keys only

```kotlin
import io.github.kurkik.offlinelicenses.Deployments
import io.github.kurkik.offlinelicenses.VerificationResult
import io.github.kurkik.offlinelicenses.kotlin.*

// The built-in deployment: its environment and public keys (from licensing.config.json).
val verifier = Deployments.get("sandbox").verifier("all", "review")
// Your own deployment instead:
// val verifier = verifier {
//     publicKey("acme-2027-01", "<raw key, base64url>")
//     environment = "production"
//     acceptedProducts("all", "review")
// }

when (val result = verifier.verify(System.getenv("ACME_LICENSE_LEASE").orEmpty())) {
    is VerificationResult.Valid -> System.err.println("Licensed to ${result.lease().holderText()}")
    is VerificationResult.Invalid -> System.err.println("Offline key refused: ${result.reason()}")  // e.g. expired
}
```

`verify(token)` checks against the system clock; the Java SDK's `verify(token, now, lastSeen)` takes your own time
and the last time a check passed (`LastSeen` keeps it in a file), to catch a clock set back. It never throws for bad
input. `result.leaseOrNull()`, `result.reasonOrNull()` and `result.signedLeaseOrNull()` (the lease when its signature
passed, even if it expired) are there when a `when` is more than you need.

## Quick start: license keys with licensing

`Licensing` finds the key (offline key in a variable, in a file named by a variable, license key in a variable, then
the key store), keeps each license key's lease in the cache, renews it in the background once a day, and records
`last_seen`.

```kotlin
import io.github.kurkik.offlinelicenses.Deployments
import io.github.kurkik.offlinelicenses.LicensingConfig
import io.github.kurkik.offlinelicenses.kotlin.*
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds

licensing {
    deployment(Deployments.get("sandbox"), "all", "review")   // server URL + verifier
    namespace = "review"                                      // lease-review-<sha256>.json
    defaultCacheDirectory("acme", "ACME_CACHE")
    environmentPrefixes("ACME_REVIEW", "ACME")                // ACME_REVIEW_LICENSE_LEASE, …, ACME_LICENSE_KEY
    keyPrefixes("ACME-ALL-", "ACME-REVIEW-")
    keyStore = myKeychainStore                                // where `licence set` keeps keys
}.use { licensing ->
    val status = licensing.check()     // waits ≤ 10 s only when a license key has no usable lease
    if ("all" !in status && "review" !in status) {
        status.skipped().forEach { System.err.println("${it.source()}: ${it.detail()}") }
        exitProcess(3)
    }
    System.err.println(status.leaseOrNull()!!.holderLine("Acme Review"))
    // … run the command …
    licensing.awaitIdle(2.seconds)     // let a background renewal finish (LicensingConfig.DEFAULT_EXIT_WAIT)
}
```

`licence set` and `licence clear` are `licensing.set(key)` (a sealed `SetResult`: `Stored`, `StoredWithoutLease`,
`Invalid`, `Rejected`, `NoAccess`) and `licensing.clear(key)`. `licence status` can use `licensing.status()` (no
network) and `licensing.describe(key)`. Products with several keys (an IDE plugin) call `checkAll()`;
`status.products()` is then the union.

The settings alone are a `LicensingConfig`; build one with `licensingConfig { … }` (same block, without the runtime
options), pass it around, and start from it with `licensing(config) { keyStore = … }` or `config.copy { … }`.

## The API

| Kotlin | Gives | Over the Java SDK's |
|---|---|---|
| `verifierConfig { … }`, `verifier { … }`, `VerifierConfig.copy { … }` | `VerifierConfig`, `Verifier` | `VerifierConfig.builder()` |
| `Deployment.verifier(vararg products)` | `Verifier` for a built-in deployment | `Deployment.verifierConfig` |
| `Verifier.verify(token)` | the check by the system clock | `verify(token, now[, lastSeen])` |
| `VerificationResult.leaseOrNull()`, `signedLeaseOrNull()`, `reasonOrNull()`, `onValid { }`, `onInvalid { }` | nullable / chained access | `leaseIfSigned(): Optional` |
| `Lease.timeLeft(now)`, `Lease.endsWithin(now, Duration)`, `Lease.holderLine(name, zone)` | `kotlin.time.Duration`, the holder line | `endsWithin(now, java.time.Duration)`, `HolderLine.format` |
| `LeaseClient("https://…", transport, timeout)`, `LeaseClient.requestLease(key, offline, timeout)` | client with `String` URL and `kotlin.time.Duration` | `LeaseClient(URI, …)` |
| `licensingConfig { … }`, `LicensingConfig.copy { … }` | `LicensingConfig` | `LicensingConfig.builder()` |
| `licensing { … }`, `licensing(config) { … }` | `Licensing` (close it: `use { }`) | `Licensing.builder(config)` |
| `Licensing.awaitIdle(Duration)` | | `awaitIdle(java.time.Duration)` |
| `LicenseStatus.leaseOrNull()`, `licenseOrNull()`, `"review" in status` | | `lease(): Optional`, `unlocks(…)` |
| `RenewalResult.leaseOrNull()`, `LeaseCache.readOrNull(key)`, `LastSeen.readOrNull()` | | `Optional` returns |

Sealed results (`VerificationResult`, `LeaseResponse`, `SetResult`) are the Java SDK's sealed interfaces, so `when`
over them is exhaustive with no `else`. Elsewhere, `Optional` returns become nullable with the standard library's
`getOrNull()` (`Deployments.find(name).getOrNull()`).

**kotlin.time.Instant and Clock.** In Kotlin 2.2 they are experimental, so the overloads that take them are marked
`@ExperimentalTime` and need `@OptIn(ExperimentalTime::class)`: `Verifier.verify(token, now: Instant, lastSeen:
Instant? = null)`, `Clock.asJavaClock()`, and `clock(kotlinClock)` in `licensing { }`. Everything else uses
`java.time.Instant`. Durations are `kotlin.time.Duration` throughout.

**Coroutines.** There are no `suspend` functions: they would need kotlinx-coroutines as a dependency. `check()` waits
at most `firstFetchTimeout` (10 s) and only when a license key has no usable lease; renewals run in the background.
From a coroutine, call it off the main thread: `withContext(Dispatchers.IO) { licensing.check() }`.

**Builders.** The blocks are `@DslMarker`-scoped. Inside `verifierConfig { }` the names `publicKeys`,
`acceptedProducts`, `environment` and `clockSkew` are the builder's; inside `licensing { }` so are `verifier`,
`serverUrl`, `namespace`, `cacheDirectory`, `keyStore`, `clock`, `environment` and the other settings. A property of
your own class with one of these names is shadowed there: qualify it (`this@MyClass.clock`). Lists and maps
(`publicKeys`, `acceptedProducts`, `keyPrefixes`, the variable lists) start empty, or with the current values in
`copy { }`, and each call adds to them; they are mutable collections if you need to remove an entry. A missing
required setting throws `IllegalArgumentException` naming it.

## Configuration

The settings, their defaults and their meaning are the Java SDK's: [Configuration](../java/README.md#configuration).
In the builders:

| Setting | `verifierConfig { }` / `licensing { }` | Default |
|---|---|---|
| public keys, environment | `publicKey(kid, key)`, `publicKeys(map or "kid:key,…")`, `environment = …`, or `deployment(d)` | none (every lease `unknown_key`); environment required |
| accepted products | `acceptedProducts(…)` | required |
| clock skew | `clockSkew = 5.minutes` | 5 minutes |
| verifier and server | `verifier { … }` or `verifier = config`, `serverUrl("https://…")`; or `deployment(d, products…)` | required |
| namespace, cache directory | `namespace = "review"`, `cacheDirectory = path` or `defaultCacheDirectory(app, overrideVariable)` | required |
| variables | `environmentPrefixes(…)`, `leaseVariables(…)`, `leaseFileVariables(…)`, `keyVariables(…)` | none |
| license key prefixes | `keyPrefixes(…)` | none |
| durations | `renewInterval = 1.days`, `firstFetchTimeout = 10.seconds`, `endingSoon = 3.days`, `requestTimeout = 30.seconds` | as shown |
| runtime (`licensing { }` only) | `keyStore`, `clock`, `executor`, `transport`, `client`, `lastSeen`, `environment = { name -> … }` or `environment(map)` | the Java SDK's |

## Testing

From this directory, with JDK 17 or newer, after installing the Java SDK into your local Maven repository:

```bash
(cd ../java && ./mvnw -q install -DskipTests)
```

```bash
./gradlew build
```

runs every case of [`../testdata/vectors.json`](../testdata/vectors.json) (read at test time) through the Kotlin API,
the builder tests (each builder gives what the Java builder gives), the built-in deployments (`production` has no key
yet, so every lease is `unknown_key`), and licensing round trips against a fake server on the JDK's `HttpServer`.

Integration tests call a deployed sandbox server ([TESTING.md](../TESTING.md)); they are skipped when no
`POL_IT_KEY_*` variable is set, and make 11 requests:

```bash
set -a; . ~/.config/polar-offline-licenses/sandbox-it.env; set +a
```

```bash
./gradlew integrationTest
```

The server URL, environment and public keys default to the built-in `sandbox` deployment. `POL_IT_SERVER_URL`,
`POL_IT_ENV`, `POL_IT_PUBLIC_KEYS`, `POL_IT_ACCEPTED` and `POL_IT_UNKNOWN_KEY` override them for another deployment.

## Developing

- Gradle (Kotlin DSL) with the wrapper; Kotlin 2.2 (`apiVersion`/`languageVersion` 2.2, `jvmTarget` 17,
  `-Xjdk-release=17`), `explicitApi()` and warnings as errors: every public declaration needs a visibility and KDoc.
- The Java SDK comes from `mavenLocal()` (only for `io.github.kurkik`) while both are `-SNAPSHOT`. A Gradle composite
  build can't include a Maven project, so after changing `../java`, run `./mvnw -q install -DskipTests` there again.
  The dependency's version is this project's `version` (`gradle.properties`): the SDKs are released together.
- No logic is duplicated: a change to the check goes into docs/validating.md and `testdata/vectors.json` first, then
  into the Java SDK; this one only adapts types.
- Test-only dependencies: `kotlin("test")` (JUnit 5) and `kotlinx-serialization-json` to read the vectors.
- Commits: `feat(kotlin-sdk): …`, `fix(kotlin-sdk): …`, `test(kotlin-sdk): …`, `docs(kotlin-sdk): …`,
  `build(kotlin-sdk): …`.
- Releasing: [RELEASING.md](../RELEASING.md). `./gradlew publish` writes the jar, `-sources.jar`, `-javadoc.jar`
  (Dokka HTML of the KDoc), `.pom` and `.module` with checksums to `build/staging-deploy`, and uploads nothing;
  `jreleaserDeploy` signs and uploads that directory. Check the release without publishing:

  ```bash
  ./gradlew clean publish jreleaserDeploy --dryrun
  ```

  As with the Java SDK, JReleaser's Central deployer signs the staged files itself (gpg, `COMMAND` mode), so the dry
  run needs your gpg key too.
