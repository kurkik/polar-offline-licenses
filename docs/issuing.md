# How an offline key is issued

The server answers `POST /v1/lease` ([spec/openapi.yaml](../spec/openapi.yaml)). It makes three kinds of Polar.sh call
([spec/issue-offline-key.arazzo.yaml](../spec/issue-offline-key.arazzo.yaml)), works out how long the answer may be
trusted, and signs it. Example values below are made up.

"Lease" and "offline key" are the same thing: a signed token with an expiry. A product renewing in the background asks
for a regular lease. The offline-key page asks with `"offline": true`, which may make it last longer.

## The request, step by step

```mermaid
sequenceDiagram
    autonumber
    participant C as Page or product
    participant N as Netlify (rate limit)
    participant S as License server
    participant V as Polar validate (no token)
    participant G as Polar benefit grants (read token)
    participant U as Polar subscriptions (read token)

    C->>N: POST /v1/lease<br/>{"key": "KURKIK-REVIEW-3F2A…", "offline": true}
    alt over 20 requests a minute from this IP
        N-->>C: 429
    end
    N->>S: the request

    alt body is not {"key": "<string>"} with an optional boolean "offline",<br/>or the key is empty, over 200 characters, or contains spaces
        S-->>C: 400 {"error": "malformed"}
    end
    Note over S: prefix -> product -> benefit id (PRODUCTS)<br/>KURKIK-REVIEW -> review -> a4834269-…
    alt no prefix matches, or "offline" for a product not in OFFLINE_PRODUCTS
        S-->>C: 400 {"error": "unknown_prefix"}
    end

    S->>V: POST /v1/customer-portal/license-keys/validate<br/>{"key", "organization_id", "benefit_id"}
    alt unknown, revoked (refund, dispute), disabled, other organization or benefit
        V-->>S: 404 {"error": "ResourceNotFound"}
        S-->>C: 403 {"error": "no_access"}
    end
    V-->>S: 200 {"id": "lk_9c1e…", "customer_id": "cus_51ab…",<br/>"customer": {"name": "Jane D.", "email": "jane@example.com"}}

    S->>G: GET /v1/benefit-grants/?customer_id=cus_51ab…&is_granted=true
    G-->>S: grants, kept: this benefit, granted, not revoked

    loop each kept grant with a subscription
        S->>U: GET /v1/subscriptions/sub_77d0…
        U-->>S: {"status": "active", "recurring_interval": "year",<br/>"current_period_end": "2027-11-20T10:00:00Z", …}
    end

    Note over S: expiry of each grant (table below), the latest wins
    alt no grant gives access
        S-->>C: 403 {"error": "no_access"}
    end
    Note over S: sign with Ed25519: header {"alg": "EdDSA", "typ", "kid"},<br/>payload {"v": 1, "env", "lic", "products", "holder", "basis", "iat", "exp"}
    S-->>C: 200 {"lease": "eyJhbGciOiJFZERTQSIs…", "expires_at": "2027-03-19T15:22:00Z"}
```

Other failures: Polar answering 5xx, 429 or 401, a bare 404 without `ResourceNotFound` (a retired `Polar-Version`), a
422 about anything but the key (our own configuration), or no answer in 10 seconds. All of them become
**502 `{"error": "upstream"}`**. A missing secret or a broken configuration becomes **500 `{"error": "internal"}`**.
Products treat both like a network failure and keep the lease they have. They are never told `no_access` because of
a problem on our side.

## Expiry

`now` is the server's clock. The settings are per environment in `licensing.config.json`.

| Setting | Default | Used for |
|---|---|---|
| `LEASE_TTL` | `15d` | every lease's upper bound |
| `PAST_DUE_TTL` | `3d` | a subscription whose payment failed |
| `OFFLINE_TTL_MONTHLY` | `15d` | offline keys, subscriptions that aren't yearly |
| `OFFLINE_TTL_YEARLY` | `90d` | offline keys, yearly subscriptions |

| Grant | Regular lease `exp` | Offline key `exp` | `basis` |
|---|---|---|---|
| subscription `active`, renewing | now + LEASE_TTL | min(now + offline cap, current_period_end), never less than the regular `exp` | `renewing` |
| `active`, but cancelled, pausing or with `ends_at` | min(now + LEASE_TTL, ends_at ?? current_period_end) | min(now + offline cap, ends_at ?? current_period_end), never less than the regular `exp` | `period_end` |
| `trialing` | min(now + LEASE_TTL, trial_end) | same | `trial` |
| `past_due` | min(now + LEASE_TTL, now + PAST_DUE_TTL) | same | `past_due` |
| no subscription (one-time order, manual grant) | now + LEASE_TTL | same | `manual` |
| subscription Polar no longer has (404) | ignored | ignored | |
| `canceled`, `unpaid`, `paused`, `incomplete`, `trial_ended`, or already ended | no lease | no lease | |

The offline cap is `OFFLINE_TTL_YEARLY` when the subscription's `recurring_interval` is `year`, otherwise
`OFFLINE_TTL_MONTHLY`. "Never less than the regular `exp`": a renewing subscription two days before its renewal still
gets 15 days, as a product renewing online would.

A customer with several grants of the same benefit (two subscriptions, say) gets the one that ends latest.

Examples, issued on 1 March:

| Subscription | Offline key until | Why |
|---|---|---|
| yearly, renews 20 November | 30 May | 90-day cap |
| yearly, renews 10 March | 16 March | paid through 10 March, but never less than 15 days |
| yearly, cancelled, ends 1 April | 1 April | end of the paid period |
| monthly, renews 25 March | 16 March | 15-day cap |
| monthly, cancelled, ends 10 March | 10 March | end of the paid period |
| trial ending 8 March | 8 March | trial end |
| payment overdue | 4 March | 3 days |

### Accepted risk

An offline key can't be withdrawn. If a customer gets a refund or a chargeback, or cancels and is refunded, any
offline key they already have works until its `exp`: at most 90 days for a yearly subscription, 15 for a monthly one.
A product renewing online learns about it at its next renewal, usually the same day. Shorter caps reduce this. The
holder's name in every key is what discourages abusing it.

## What the server stores, and what passes through it

| Stored by the server | |
|---|---|
| Databases, blobs, caches | none |
| Request logs | Netlify records that a function ran. The code prints no body, key, IP or customer field; on an error only a fixed message such as `upstream: validate: HTTP 503`. |
| Rate limiter | Netlify counts requests per client IP for 60 seconds. |
| Secrets | `POLAR_READ_TOKEN`, `SIGNING_KEY`, as Netlify variables marked secret |

| Personal data in a request | From | To | Kept |
|---|---|---|---|
| License key | page or product | Polar validate | no; never in the lease, never logged |
| Client IP | Netlify | rate limiter | counted for 60 s |
| Customer id | Polar | the benefit-grants query | no |
| Customer name | Polar | lease `holder.name`, omitted when empty | only in the lease |
| Customer email | Polar | lease `holder.email_masked`: first character, `•••`, `@`, domain | only the masked form, in the lease |
| License key id | Polar | lease `lic` | in the lease |
| Subscription status and dates | Polar | `exp` and `basis` | only `exp` and `basis` |

The page keeps nothing either: no cookies, no local storage, and the license key goes in the request body, never in a
URL. Its settings come from `GET /v1/info`, which carries no ids or secrets.

## The customer's path

```mermaid
sequenceDiagram
    autonumber
    actor C as Customer
    participant P as Polar.sh
    participant W as Offline-key page
    participant K as Product

    C->>P: buys a product
    P-->>C: confirmation page and email: license key,<br/>and a Custom benefit note pointing to the page
    P-->>C: redirect to the checkout's success URL: /?welcome
    C->>W: pastes the license key, presses Issue
    W-->>C: holder, products, valid until,<br/>Copy, Download as file, ready-made commands
    alt where the customer keeps it
        C->>K: an environment variable (CI, containers)
        C->>K: a file, named by an environment variable
        C->>K: "<product> licence set <offline key>"
    end
    Note over C,W: before "valid until": back to the page for a new one
```
