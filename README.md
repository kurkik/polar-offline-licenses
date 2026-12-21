# Polar.sh offline license generator

Offline licenses for license keys sold through [Polar.sh](https://polar.sh).

Easy to connect to your Polar.sh account: no database, no servers to run, no customer data stored.

A customer buys your product on Polar.sh and gets a license key. They paste it into a small page, and the server asks
Polar.sh whether the key is still paid for. It then returns a signed **offline key** that your product checks without
a network: in CI, in containers, on air-gapped machines. Products that can reach the internet use the same server to
renew in the background.

[Kurkik](https://license.pavelon.dev) uses it for Kurkik CLI and Kurkik Review; its configuration is the example in
this repository.

## Why so simple

In the age of AI there is no guarantee that an offline license check won't be cracked, so this project doesn't try
to make one uncrackable. It relies on **public shaming** instead: every offline key carries the buyer's name and
masked email, and the product shows them (`Licensed to Jane D. (j•••@example.com)`). Whoever uses someone else's key
uses the product under that person's name.

So there are no activations, device limits or machine fingerprints. One key is meant for one person and works on any
of that person's machines.

## How it works

```mermaid
sequenceDiagram
    autonumber
    actor C as Customer
    participant P as Polar.sh
    participant W as Offline-key page
    participant S as License server (Netlify Function)
    participant K as Your product

    C->>P: buys a product
    P-->>C: license key, plus a note pointing to the offline-key page
    C->>W: pastes the license key
    W->>S: POST /v1/lease {"key", "offline": true}
    S->>P: is this key valid for this product? until when is it paid?
    P-->>S: key, customer, subscription
    S-->>W: offline key: Ed25519-signed, holder name and masked email, expiry
    C->>K: environment variable, file, or "<product> licence set <offline key>"
    Note over K: checks the signature and expiry locally,<br/>shows "Licensed to …"
```

- **Issuing**, with every Polar.sh call, the expiry rules and what personal data passes through:
  [docs/issuing.md](docs/issuing.md).
- **Checking**, the one design CLI, Review and the JetBrains plugin share, including when they go back online:
  [docs/validating.md](docs/validating.md).
- **The offline key format** (a compact JWS): [docs/offline-key-format.md](docs/offline-key-format.md).
- **The API**: [spec/openapi.yaml](spec/openapi.yaml) (OpenAPI 3.1), and the Polar.sh integration as an
  [Arazzo](https://spec.openapis.org/arazzo/latest.html) workflow:
  [spec/issue-offline-key.arazzo.yaml](spec/issue-offline-key.arazzo.yaml), against
  [Polar's OpenAPI document](https://api.polar.sh/openapi.json).

## How long an offline key lasts

| Subscription | Offline key valid until |
|---|---|
| yearly, renewing or ending | 90 days from now, or the end of the paid period if sooner |
| monthly, renewing or ending | 15 days from now, or the end of the paid period if sooner |
| trial | 15 days, or the trial's end if sooner |
| payment overdue | 3 days |
| one-time purchase or manual grant | 15 days |

All of these are settings. Before the date, the customer gets a fresh key from the same page. Products that store the
license key itself renew online by themselves: [docs/validating.md](docs/validating.md).

## Use it for your own products

1. Polar.sh: a license-key benefit per product, each with its own key prefix, and an organization token that can only
   read benefits and subscriptions.
2. `licensing.config.json`: your organization, your prefixes and benefit ids, and the page's wording:
   [docs/configuration.md](docs/configuration.md).
3. `npm run keygen` for a signing key, then deploy to Netlify: [docs/deploying.md](docs/deploying.md).
4. Your product: embed the public key and check offline keys as [docs/validating.md](docs/validating.md) describes,
   with one of the [SDKs](sdk/README.md) (Java, Kotlin, TypeScript, Rust) or your own code.

## Compared with licensing services

Facts below are from each service's own website, read in December 2026. Check there for current details.

| | This project | [LicenseSeat](https://licenseseat.com/) | [Keylight](https://keylight.dev) | [Keygen](https://keygen.sh/) |
|---|---|---|---|---|
| What it is | a small server for license keys you sell on Polar.sh | licensing server for games, plugins and apps | licensing between your payment provider and your app | licensing and distribution API |
| Offline check | Ed25519-signed offline key | Ed25519-signed licenses, offline and air-gapped activation | Ed25519-signed licenses, short-lived device tokens refreshed online | signed license files (Ed25519 by default, also ECDSA, RSA and others), air-gapped activation |
| Against sharing | holder's name shown in the product | device limits, machine locking | active-device limits | machine limits, fingerprinted machine files |
| Polar.sh | the only source of truth: reads keys and subscriptions directly | Polar among its webhook sources, with a Polar guide | Polar named among supported providers | not mentioned |
| Hosting | your Netlify site | hosted | hosted | hosted, or self-hosted (Keygen CE free, EE paid) |
| Source | Apache-2.0 | SDKs on GitHub; server not stated | not stated | Fair Core License ("Fair Source") |
| Stores customer data | no: Polar.sh stays the only store | not stated | not stated | yes (cloud); self-hosted needs Postgres and Redis |
| Price | your Netlify plan | free tier, paid plans from $9/month | free tier, paid plans from $19/month | free dev tier, paid tiers |

Choose a licensing service when you need device limits, activations, entitlements or several payment providers. This
project fits when Polar.sh is your store, and showing the buyer's name is enough deterrent for you.

## Repository

| Path | What |
|---|---|
| `licensing.config.json` | everything a deployment needs except its two secrets |
| `public/` | the offline-key page: no framework, no third-party scripts, stores nothing |
| `netlify/functions/` | `POST /v1/lease` (rate-limited), `GET /v1/info`, `GET /healthz` |
| `src/` | request handling, Polar.sh calls, expiry rules, Ed25519 signing |
| `scripts/keygen.mjs` | generates a signing key pair |
| `spec/` | OpenAPI and Arazzo descriptions |
| `test/` | vitest, Polar.sh mocked |
| `sdk/` | client libraries for Java, Kotlin, TypeScript and Rust, with shared test data: [sdk/README.md](sdk/README.md) |

```bash
npm install
```

```bash
npm test
```

```bash
npm run typecheck
```

```bash
npm run lint:spec
```

Run the page and the functions locally at http://localhost:8888 (needs a signing key and a Polar token):

```bash
LICENSE_ENV=sandbox POLAR_READ_TOKEN=… SIGNING_KEY="$(cat ~/.config/polar-offline-licenses/sandbox-2027-01.private)" npx netlify dev --offline
```

TypeScript stays on 5.x: Netlify's function bundler needs TypeScript's JavaScript API, which TypeScript 7 dropped.

## Security

How to report a vulnerability: [SECURITY.md](SECURITY.md). What the server stores (nothing) and what passes through
it: [docs/issuing.md](docs/issuing.md#what-the-server-stores-and-what-passes-through-it).

## License

[Apache-2.0](LICENSE).
