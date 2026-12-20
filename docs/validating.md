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
| `PUBLIC_KEYS` | `kid -> raw Ed25519 public key` per environment | which signatures are accepted; at least the current and the next key ship, so the server can rotate |
| `ENV` | `production`, or `sandbox` in sandbox builds | a lease from another environment is rejected |
| `ACCEPTED_PRODUCTS` | CLI: `all, cli`; Review: `all, review`; plugin: `all, asyncapi, review, cli` | a lease must name at least one |
| `CLOCK_SKEW` | 5 minutes | tolerance for `iat` in the future and for the clock-rollback check |
| `RENEW_INTERVAL` | 1 day | how often a product with a license key renews online |
| `FIRST_FETCH_TIMEOUT` | 10 seconds | how long a run waits when it has no usable lease at all |
| `ENDING_SOON` | 3 days | an offline key closer than this to `exp` is mentioned on the holder line |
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

## Tests a product implementation should have

- Each check step rejects on its own: wrong `alg`, unknown `kid`, bad signature, `v` ≠ 1, another `env`, no accepted
  product, `iat` too far ahead, clock set back, expired.
- Unknown claims are ignored.
- Source order, product-specific before shared, and a skipped invalid offline key falls through to the next source.
- `403` deletes the cached lease; `400`, `429`, `5xx`, a timeout and no network keep it.
- At most one renewal per `RENEW_INTERVAL`, even when it fails.
- No command waits on the network when a valid lease is cached.
