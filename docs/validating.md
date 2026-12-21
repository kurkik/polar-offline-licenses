# How products check offline keys

One design, shared by Kurkik CLI, Kurkik Review and the Kurkik JetBrains plugin, and meant to be copied by any product
that uses this server. Checks are always local; the network is only used to get a new lease, never to decide whether a
command may run right now.

A product is licensed in one of two ways:

- **Offline key**: the customer got it from the offline-key page and gave it to the product. The product never
  contacts the server for it. When it expires, the customer gets a new one from the page.
- **License key**: the product stores the license key itself and keeps a **lease** (the same signed token) in a cache,
  renewing it online in the background.

## Parameters

How long a lease lasts is decided by the server ([issuing.md](issuing.md#expiry)). How a product checks and renews it
is decided by these constants, built into the product:

| Parameter | Kurkik value | Effect |
|---|---|---|
| `PUBLIC_KEYS` | `kid -> raw Ed25519 public key` per environment, from `PUBLIC_KEYS` in `licensing.config.json`, built into the SDKs | which signatures are accepted; at least the current and the next key ship, so the server can rotate |
| `ENV` | `production`, or `sandbox` in sandbox builds | a lease from another environment is rejected |
| `ACCEPTED_PRODUCTS` | CLI: `all, cli`; Review: `all, review`; plugin: `all, asyncapi, review, cli` | a lease must name at least one |
| `CLOCK_SKEW` | 5 minutes | tolerance for `iat` in the future and for the clock-rollback check |
| `RENEW_INTERVAL` | 1 day | how often a product with a license key renews online |
| `FIRST_FETCH_TIMEOUT` | 10 seconds | how long a run waits when it has no usable lease at all |
| `ENDING_SOON` | 3 days | an offline key whose `exp` is within this (now ≥ `exp` − `ENDING_SOON`) is mentioned on the holder line |
| `SERVER_URL` | `https://license.pavelon.dev`, sandbox `https://license-sandbox.pavelon.dev` | where leases come from |

## Where keys come from

Checked in this order. Offline keys come first, so a CI job pinned to an offline key never touches the network.

| # | Source | CLI | Review | Plugin |
|---|---|---|---|---|
| 1 | offline key in an environment variable | `KURKIK_CLI_LICENSE_LEASE`, `KURKIK_LICENSE_LEASE` | `KURKIK_REVIEW_LICENSE_LEASE`, `KURKIK_LICENSE_LEASE` | — |
| 2 | file holding an offline key, named by an environment variable | `KURKIK_CLI_LICENSE_LEASE_FILE`, `KURKIK_LICENSE_LEASE_FILE` | `KURKIK_REVIEW_LICENSE_LEASE_FILE`, `KURKIK_LICENSE_LEASE_FILE` | — |
| 3 | license key in an environment variable (CI with network) | `KURKIK_CLI_LICENSE_KEY`, `KURKIK_LICENSE_KEY` | `KURKIK_REVIEW_LICENSE_KEY`, `KURKIK_LICENSE_KEY` | — |
| 4 | stored by `licence set` (offline key or license key) | OS keychain | OS keychain | Settings, in the IDE's password safe; several keys allowed |

- A product-specific variable wins over the shared one.
- A file's content is trimmed (the page's download ends with a newline).
- `licence set` and the plugin's settings field accept either kind. Three base64url parts separated by dots is an
  offline key; anything else is a license key, whose prefix must be one the product accepts.
- An offline key that fails the check (expired, another environment, another product) is skipped. The product says
  why in `licence status` and on the holder line, then tries the next source.

## The check

Run on every licensed operation, with no network.

```mermaid
flowchart TD
    A[token from a source, or the cached lease of a license key] --> B{three base64url parts,<br/>header alg = EdDSA}
    B -- no --> X[reject]
    B -- yes --> C{kid in PUBLIC_KEYS}
    C -- no --> X
    C -- yes --> D{Ed25519 signature valid}
    D -- no --> X
    D -- yes --> E{v = 1 and env = ENV}
    E -- no --> X
    E -- yes --> F{products ∩ ACCEPTED_PRODUCTS<br/>not empty}
    F -- no --> X
    F -- yes --> G{iat ≤ now + CLOCK_SKEW}
    G -- no --> X
    G -- yes --> H{now ≥ last_seen − CLOCK_SKEW}
    H -- no: clock set back --> X
    H -- yes --> I{now < exp}
    I -- no: expired --> X
    I -- yes --> OK[licensed: record last_seen = max of last_seen and now,<br/>show the holder]
```

`last_seen` is a small file per product (the plugin keeps it in its settings). Setting the clock back to keep an
expired key alive fails at H.

The first step that fails gives the reason. Every SDK reports the same codes, in this order:

| Reason | Step | Means |
|---|---|---|
| `malformed` | B, and after D | not three non-empty unpadded base64url parts; header or payload not a JSON object; a claim of the wrong type (`env`, `lic`, `basis` strings; `products` strings; `holder` an object with optional string `name` and `email_masked`; `iat`, `exp` integers) |
| `unsupported_algorithm` | B | `alg` is not `EdDSA` |
| `unknown_key` | C | no `kid`, or not in `PUBLIC_KEYS` |
| `bad_signature` | D | the signature does not verify, including a signature that is not 64 bytes |
| `unsupported_version` | E | `v` is not the number `1` (checked before the other claims' types) |
| `wrong_environment` | E | `env` differs from `ENV` |
| `no_accepted_product` | F | no product in `ACCEPTED_PRODUCTS` |
| `issued_in_future` | G | `iat` > now + `CLOCK_SKEW` |
| `clock_set_back` | H | now < `last_seen` − `CLOCK_SKEW` |
| `expired` | I | now ≥ `exp` |

Surrounding whitespace is trimmed before the check. `typ` and unknown header fields and claims are ignored. The holder
text is `name (email_masked)`, or whichever of the two exists, or empty. The cases every SDK runs are in
[sdk/testdata/vectors.json](../sdk/testdata/vectors.json).

## When a product goes online

| Trigger | License key | Offline key |
|---|---|---|
| a licensed operation, a valid lease is cached | no request; at most once per `RENEW_INTERVAL`, a background renewal that never delays the operation | never |
| a licensed operation, no usable lease (none, expired, other environment) | request before running, waiting up to `FIRST_FETCH_TIMEOUT` | never; the operation is refused with "offline key expired on …, get a new one at …" |
| `licence set <license key>` | request now; nothing is stored if the server or the check refuses it | |
| `licence set <offline key>` | | no request; stored only if it passes the check |
| the offline key is within `ENDING_SOON` of `exp` | | never; the holder line says "offline key ends on …" |
| CLI exits during a background renewal | waits up to 2 seconds, then leaves it | |

The renewal attempt is recorded before the request is sent, so a product that is offline tries once a day, not on
every run.

What a product does with each answer:

| Answer | Then |
|---|---|
| `200` | verify the new lease (the check above); store it in place of the old one if it passes |
| `403 no_access` | **delete the cached lease now**; the license key no longer grants the product |
| `400 unknown_prefix` or `malformed` | keep the cached lease; `licence set` refuses the key |
| `429`, `5xx`, a timeout, no network, any other status | keep the cached lease; retry at the next renewal |

Only `403` ever takes a license away early. A broken server, a Polar outage or a retired Polar API version never does.

```mermaid
stateDiagram-v2
    [*] --> NoLease: license key stored
    NoLease --> Valid: fetch 200, check passes
    NoLease --> NoLease: fetch fails (network, 5xx, 429)
    Valid --> Valid: daily renewal 200, new exp
    Valid --> Valid: daily renewal fails, lease kept
    Valid --> NoLease: renewal 403, lease deleted
    Valid --> Expired: exp passes without a successful renewal
    Expired --> Valid: fetch 200
    Expired --> NoLease: fetch 403
```

## How server settings and product parameters combine

Each row starts on 1 March, with the server's default settings.

| Situation | License key, online daily | Offline key issued 1 March |
|---|---|---|
| yearly, renewing on 20 November | lease always ends 15 days ahead, renewed daily | valid until 30 May; "ends soon" from 27 May |
| yearly, renewal on 10 March succeeds | as above | valid until 16 March; a new key from the page after 10 March runs to 8 June |
| monthly, renewing on 25 March | lease always ends 15 days ahead | valid until 16 March |
| cancelled, paid until 10 April (monthly) | lease ends 10 April at the latest; renewals after that answer 403 and delete it | valid until 16 March; from the page later, never past 10 April |
| refund or chargeback on 5 March | next renewal (5 or 6 March) answers 403, lease deleted | **keeps working until its `exp`**: the accepted risk ([issuing.md](issuing.md#accepted-risk)) |
| payment fails on 5 March (past due) | renewals give 3-day leases until it is paid or cancelled | issued while past due: 3 days |
| offline for 3 weeks from 2 March | lease from 1 or 2 March ends 16 or 17 March; licensed features stop then until the product is online again | unaffected until its `exp` |
| clock set back a month | rejected: `now` is before `last_seen` | rejected the same way |

Lowering `OFFLINE_TTL_YEARLY` shortens the refund risk but makes yearly customers visit the page more often. Raising
`LEASE_TTL` lets license-key products survive longer outages, and makes a refunded online key work longer if the
product stays offline.

## Showing the holder

This is what discourages sharing, so it is not optional:

- CLI and Review: after each human-readable result, one line on stderr, e.g.
  `Licensed to Jane D. (j•••@example.com) · Kurkik Review · offline until 2027-03-19`. Not written into machine
  output (`--json`, SARIF); a JSON output may carry an optional `license` object instead.
- Terminal UI: the same line in the status bar.
- Plugin: a "Licenses" block in Settings and on its About panel: the holder, the products and the date of each key.
- `licence status`: holder, products, `basis`, valid until, and for each source that was skipped, why.
- The license terms say that the holder's name and masked email are shown in the product.

## Caching

- Leases of license keys are cached one file per key, named by the SHA-256 hex of the key (never the key itself),
  under `$KURKIK_CACHE` if set, else the product's state directory. A CI job that caches that directory calls the
  server once per lease, not once per run.
- Offline keys aren't cached: they are read from their source every run.
- `licence clear` removes the stored key and its cached lease.

### Files

All SDKs read and write the same files, so products built with different SDKs can share a cache directory.

| File | Content |
|---|---|
| `lease-<namespace>-<sha256>.json` | the cached lease of one license key |
| `last-seen-<namespace>` | one line: the latest time the check passed, Unix seconds |

- `<namespace>` is a product setting (Kurkik: `cli`, `review`), so two products sharing a directory keep apart.
- `<sha256>` is the lowercase hex SHA-256 of the license key after trimming surrounding whitespace.
- Directory: the product's override variable (Kurkik: `KURKIK_CACHE`), else its state directory: macOS
  `~/Library/Application Support/<app>`, Windows `%LOCALAPPDATA%\<app>`, elsewhere `$XDG_STATE_HOME/<app>`
  (default `~/.local/state/<app>`).

```json
{ "format": 1, "lease": "<offline key>", "renewal_attempted_at": 1798675200, "last_result": "issued" }
```

| Field | Meaning |
|---|---|
| `format` | `1` |
| `lease` | the lease, a compact JWS; absent after a `403` |
| `renewal_attempted_at` | when the last renewal was attempted (recorded before the request), Unix seconds |
| `last_result` | `issued` (200), `no_access` (403), `rejected` (400), `unavailable` (anything else) |

Writes go to a temporary file in the same directory, then a rename, so a crash never leaves half a file. Files are
created readable by the user only where the OS supports it. Unknown fields are ignored when read and dropped on the
next write. A file that isn't valid JSON is treated as absent and replaced at the next renewal.

### What the SDK does with them

| When | What happens to the lease file |
|---|---|
| a licensed operation, file has a valid lease | read only; renewed in the background once `RENEW_INTERVAL` has passed since `renewal_attempted_at` |
| renewal starts | `renewal_attempted_at` = now, written before the request |
| `200` that passes the check | `lease` replaced, `last_result: issued` |
| `200` that fails the check, `400`, `429`, `5xx`, no network | `lease` kept, `last_result` updated |
| `403` | `lease` removed, `last_result: no_access` |
| `licence clear` | file deleted |

`last-seen-<namespace>` is written after a passing check, at most once an hour.

### Finding, checking and moving them by hand

Find the file for a key:

```bash
printf %s "$LICENSE_KEY" | shasum -a 256
```

```bash
ls "$KURKIK_CACHE"/lease-review-*.json
```

Read the lease's claims (holder, products, `exp`):

```bash
jq -r .lease lease-review-<sha256>.json | cut -d. -f2 | tr '_-' '/+' | base64 -d 2>/dev/null; echo
```

Update it by hand, for example with a fresh offline key from the page: put the new key in `lease`, and set
`renewal_attempted_at` to `0` so the product tries to renew at its next run. The product checks the lease on every
read, so a key that is wrong for it is rejected, not trusted.

Moving to a machine without network access:

- **Simplest:** don't move the cache. Get an offline key from the page and give it to the product through
  `KURKIK_LICENSE_LEASE` or `KURKIK_LICENSE_LEASE_FILE`. It never touches the cache or the network.
- **Copying the cache:** copy `lease-<namespace>-<sha256>.json` and configure the same license key on the target. The
  lease works there until its `exp`. It can't be renewed without network, so it lasts at most `LEASE_TTL` from its
  last renewal; an offline key from the page can last longer.
- Don't copy `last-seen-<namespace>` from a machine whose clock is ahead of the target's: the check would fail with
  `clock_set_back`. Leave it behind; the target writes its own.

## Tests a product implementation should have

- Every case in [sdk/testdata/vectors.json](../sdk/testdata/vectors.json).

- Each check step rejects on its own: wrong `alg`, unknown `kid`, bad signature, `v` ≠ 1, another `env`, no accepted
  product, `iat` too far ahead, clock set back, expired.
- Unknown claims are ignored.
- Source order, product-specific before shared, and a skipped invalid offline key falls through to the next source.
- `403` deletes the cached lease; `400`, `429`, `5xx`, a timeout and no network keep it.
- At most one renewal per `RENEW_INTERVAL`, even when it fails.
- No command waits on the network when a valid lease is cached.
