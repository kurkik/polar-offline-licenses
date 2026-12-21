# polar-offline-licenses (TypeScript)

Check offline keys from a [polar-offline-licenses](https://github.com/kurkik/polar-offline-licenses) server, and keep
leases for Polar.sh license keys. Implements [docs/validating.md](../../docs/validating.md); the other SDKs (Java,
Kotlin, Rust) give the same results and share the same cache files.

> **Status: in development, `1.0.0-SNAPSHOT`.** Not published to npm yet.

- Node.js 22.13 or newer (WebCrypto Ed25519 is stable from 22.13.0), Deno, Bun, Cloudflare Workers, current browsers.
- TypeScript 5.0 or newer for the types. ESM only.
- No runtime dependencies: `fetch` and WebCrypto, plus `node:fs` in the `/node` entry.

| Entry | Contents | Runs in |
|---|---|---|
| `polar-offline-licenses` | `Verifier` (the check), `LeaseClient` (the server), `holderText` | any runtime |
| `polar-offline-licenses/node` | everything above, plus `Licensing`, `LeaseCache`, `LastSeen`, `KeyStore` | Node.js (and runtimes with `node:fs`) |

```bash
npm install polar-offline-licenses
```

## Quick start: an offline key, in any runtime

A product that only accepts offline keys needs only the verifier: no network, no disk.

```ts
import { Deployments, Verifier, holderText } from "polar-offline-licenses";

// serverUrl, env and publicKeys of the built-in sandbox deployment; or pass your own
const verifier = new Verifier({ ...Deployments.get("sandbox"), acceptedProducts: ["all", "review"] });

const result = await verifier.verify(offlineKey); // now and last-seen are optional arguments
if (result.valid) {
  console.error(`Licensed to ${holderText(result.lease.holder)} · until ${new Date(result.lease.exp * 1000).toISOString().slice(0, 10)}`);
} else if (result.reason === "expired" && result.lease) {
  console.error(`Offline key expired on ${new Date(result.lease.exp * 1000).toISOString().slice(0, 10)}, get a new one at …`);
} else {
  console.error(`License refused: ${result.reason}`);
}
```

`verify(token, now?, lastSeen?)` never throws for a bad token. The result is a discriminated union: `{ valid: true,
lease, token }` or `{ valid: false, reason, lease? }`. Reasons, in the order the check tests them: `malformed`,
`unsupported_algorithm`, `unknown_key`, `bad_signature`, `unsupported_version`, `wrong_environment`,
`no_accepted_product`, `issued_in_future`, `clock_set_back`, `expired`. `lease` on an invalid result is there from
`wrong_environment` on, so a product can say when a key ended.

`Lease` has the typed claims (`env`, `lic`, `products`, `holder`, `basis`, `iat`, `exp`, Unix seconds) and `claims`,
every claim as sent. `Holder` is `{ name?, emailMasked? }`; `holderText(holder)` gives `Jane D. (j•••@example.com)`.

## Quick start: a license key, with `./node` licensing

`Licensing` finds the key, keeps a cached lease for a license key, renews it in the background once a day, and
records last-seen.

```ts
import { Deployments, FileKeyStore, Licensing } from "polar-offline-licenses/node";

const licensing = new Licensing({
  ...Deployments.get("sandbox"),         // serverUrl, env, publicKeys
  acceptedProducts: ["all", "review"],
  namespace: "review",                  // cache files: lease-review-<sha256>.json, last-seen-review
  appName: "kurkik",                    // state directory, e.g. ~/.local/state/kurkik
  cacheDirEnv: "KURKIK_CACHE",
  leaseEnv: ["KURKIK_REVIEW_LICENSE_LEASE", "KURKIK_LICENSE_LEASE"],
  leaseFileEnv: ["KURKIK_REVIEW_LICENSE_LEASE_FILE", "KURKIK_LICENSE_LEASE_FILE"],
  licenseKeyEnv: ["KURKIK_REVIEW_LICENSE_KEY", "KURKIK_LICENSE_KEY"],
  licenseKeyPrefixes: ["KURKIK-ALL-", "KURKIK-REVIEW-"],
  keyStore: new FileKeyStore(`${process.env.HOME}/.config/kurkik/license`), // or your keychain
});

const status = await licensing.check();   // before every licensed operation
if (!status.licensed) {
  for (const s of status.skipped) console.error(`${JSON.stringify(s.source)}: ${s.reason}`);
  process.exitCode = 3;
} else {
  console.error(`Licensed to ${status.holderText}${status.endsSoon ? " · offline key ends soon" : ""}`);
}
await licensing.awaitIdle();              // before exiting: waits up to 2 s for a background renewal
```

What it does, per docs/validating.md:

- **Sources, in order:** offline keys in `leaseEnv`, files named by `leaseFileEnv` (content trimmed), license keys in
  `licenseKeyEnv`, then each key in the `keyStore`. An offline key that fails the check is skipped, with the reason in
  `status.skipped`, and the next source is tried. Three base64url parts is an offline key; anything else a license key.
- **Offline keys** never touch the network or the cache.
- **License keys:** a valid cached lease is used without waiting. Once `renewIntervalSeconds` (1 day) has passed since
  the last attempt, the attempt is written to the lease file, then the request runs in the background. With no usable
  lease, the check asks the server first and waits up to `firstFetchTimeoutMs` (10 s).
- **Answers:** `200` with a lease that passes the check replaces the cached one; only `403` deletes it; `400`, `429`,
  `5xx`, a timeout or no network keep it.
- **Last-seen** is written after a passing check, at most once an hour, and makes a clock set back fail with
  `clock_set_back`.

Commands of a product map to these methods:

| Product command | Method |
|---|---|
| `licence set <key>` | `await licensing.set(key)`: an offline key is stored if it passes the check (no network); a license key is stored only if the server issues a lease that passes. `{ replace: false }` adds instead of replacing |
| `licence clear` | `await licensing.clear()`: removes stored keys and their lease files |
| `licence status` | `await licensing.describe()`: every source, its check, the lease file's path, last attempt and result; no network, no writes |
| path of a key's lease file | `licensing.cacheFile(licenseKey)` |

## Built-in deployments

`Deployments.get("sandbox")` and `Deployments.get("production")` return `{ serverUrl, env, kid, publicKeys }` of the
deployments this repository runs. They are copied from `licensing.config.json` into `src/deployments.ts` by
`npm run sdk:deployments` at the repository root (never edit that file by hand), so a new key reaches products with an
SDK release; nothing is fetched at run time. The field names match the settings, so a deployment can be spread into
`VerifierConfig` or `LicensingConfig`. Production has no key yet: its `publicKeys` is empty and a verifier built from
it rejects every token with `unknown_key`. Products running their own server pass their own `serverUrl`, `env` and
`publicKeys`.

## Configuration

`VerifierConfig` (core) and `LicensingConfig` (`/node`, extends it). Nothing product-specific is built in.

| Setting | Default | Meaning |
|---|---|---|
| `publicKeys` | required | `kid` → raw Ed25519 public key, base64url. Ship the current and the next key |
| `env` | required | the only environment accepted |
| `acceptedProducts` | required | a lease must name one of these |
| `clockSkewSeconds` | `300` | `CLOCK_SKEW` |
| `serverUrl` | required | the server's base URL |
| `namespace` | required | cache file namespace, so products can share a directory |
| `cacheDir` / `cacheDirEnv` / `appName` | — | cache directory: `cacheDir`, else the variable `cacheDirEnv`, else the state directory of `appName` (macOS `~/Library/Application Support/<app>`, Windows `%LOCALAPPDATA%\<app>`, else `$XDG_STATE_HOME/<app>` or `~/.local/state/<app>`) |
| `leaseEnv`, `leaseFileEnv`, `licenseKeyEnv` | `[]` | variable names, product-specific first |
| `keyStore` | none | a `KeyStore` (`read()`, `write(keys)`); `MemoryKeyStore` and `FileKeyStore` are included |
| `licenseKeyPrefixes` | any | license keys with another prefix are refused without a request |
| `renewIntervalSeconds` | `86400` | `RENEW_INTERVAL` |
| `firstFetchTimeoutMs` | `10000` | `FIRST_FETCH_TIMEOUT` |
| `renewTimeoutMs` | `30000` | timeout of a background renewal |
| `endingSoonSeconds` | `259200` | `ENDING_SOON`: an offline key is ending soon when now ≥ `exp` − this |
| `exitWaitMs` | `2000` | default wait of `awaitIdle()` |
| `clock` | `Date` | `{ now(): number }` in milliseconds; inject one in tests |
| `variables` | `process.env` | where variables are read from |
| `fetch`, `headers` | global `fetch` | the HTTP client and extra headers (e.g. `User-Agent`) |
| `onBackgroundError` | ignored | errors of background renewals, e.g. an unwritable cache |

The lower layers are public too: `LeaseClient` (`requestLease(key, offline)` → `Issued` / `NoAccess` / `Rejected` /
`Unavailable`, and `getInfo()`), `LeaseCache` (read and write `lease-<namespace>-<sha256>.json`), `LastSeen`, and
`defaultStateDir(appName)`.

## Testing

From `sdk/typescript`:

```bash
npm install
```

```bash
npm test
```

Unit tests, every case of [../testdata/vectors.json](../testdata/vectors.json) (read at test time, never copied), a
`node:http` fake server (200, 400, 403, 429, 500, a timeout, a refused connection, 200 without a lease, 200 with a lease
that fails the check) and the cache files.

Integration tests against a sandbox deployment, per [../TESTING.md](../TESTING.md). Server URL, environment and public
keys default to the built-in `sandbox` deployment; set `POL_IT_SERVER_URL`, `POL_IT_ENV` and `POL_IT_PUBLIC_KEYS` only
for another deployment. Tests whose `POL_IT_KEY_*` is missing are skipped; the suite makes at most 12 requests.

```bash
set -a; . ~/.config/polar-offline-licenses/sandbox-it.env; set +a
```

```bash
npm run test:integration
```

## Developing

- `npm run build` compiles `src/` to `dist/` with `tsc` only. `npm run typecheck` also checks that the core entry
  (`src/*.ts`) compiles with the DOM library and no Node types, so it stays runtime-agnostic: only `src/node/` may use
  `node:` modules.
- Times are Unix seconds everywhere except the `Clock` (milliseconds, like `Date.now()`) and timeouts (milliseconds).
- A change to the check goes into docs/validating.md and `../testdata/vectors.json` first, then into all four SDKs.
- `npm pack --dry-run` must list only `dist/`, `README.md`, `LICENSE` and `package.json`. Releasing:
  [../RELEASING.md](../RELEASING.md).
- Commits: `feat(ts-sdk): …`, `test(ts-sdk): …`, `docs(ts-sdk): …`.

## License

Apache-2.0
