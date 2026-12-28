# Configuration

Everything except two secrets lives in [`licensing.config.json`](../licensing.config.json). It is Kurkik's
configuration; replace it with yours. None of it is secret: Polar organization and benefit ids only say which
organization and benefit a license key must belong to.

## Polar.sh

1. **A license-key benefit per product** (Benefits → Create → License Keys), each with its own **key prefix**, for
   example `ACME-PRO`. A key looks like `ACME-PRO-3F2A…`, and the prefix is how the server knows which benefit to ask
   Polar about. Leave expiry, activations and usage limits off: the server decides how long an offline key lasts.
2. **Attach each benefit to the products** (monthly and yearly prices) that should unlock it. One benefit can unlock
   several products, and one product can carry several benefits (a bundle).
3. **An organization access token** (Settings → Developers) with only `benefits:read` and `subscriptions:read`. That
   is `POLAR_READ_TOKEN`. Validating a key needs no token at all.
4. Optional, for customers: a **Custom benefit** named for example "Offline key", attached to the same products. Its
   note appears on the confirmation page, in the confirmation email and in the customer portal:

   > Need to work offline or in CI? Get an offline key at https://license.example.com: paste the license key above
   > and press **Issue**. Lost your license key? It's in your portal: https://polar.sh/acme/portal

5. Optional: set each checkout link's **Success URL** to `https://license.example.com/?welcome`. The page then thanks
   the customer and asks for the key.

Do the same in the Polar.sh sandbox (sandbox.polar.sh) for a sandbox environment: ids differ between the two.

## licensing.config.json

```jsonc
{
  "lease_typ": "acme-lease+jwt",          // JWS "typ"; informational
  "page": {                                // what the offline-key page shows (served as GET /v1/info)
    "title": "Acme offline keys",
    "lede": "Get an offline key for Acme Pro from the license key you bought on polar.sh.",
    "welcome": "Thanks for buying Acme Pro.",  // shown for /?welcome
    "key_placeholder": "ACME-PRO-…",
    "file_name": "acme-offline-key.txt",    // name of the downloaded file
    "lease_env": "ACME_LICENSE_LEASE",      // optional: variable your product reads an offline key from
    "lease_file_env": "ACME_LICENSE_LEASE_FILE", // optional: variable naming a file with an offline key
    "env_reader": "Acme Pro",               // optional: "read by …" after the variable
    "source_url": "https://github.com/…",  // optional: footer link to the source
    "operator": "Run by Acme Ltd.",         // optional: who runs the page, shown in the footer
    "contact_email": "support@acme.example", // optional: footer contact
    "terms_url": "https://…/terms",         // optional: footer link to your terms
    "privacy_url": "https://…/privacy"      // optional: your privacy policy, linked by the form and in the footer
  },
  "products": {                            // by product code: display name, and commands that store an offline key
    "pro": { "name": "Acme Pro", "set_commands": ["acme license set"] }
  },
  "environments": {                        // one block per LICENSE_ENV value
    "production": {
      "POLAR_API": "https://api.polar.sh",
      "POLAR_ORG_ID": "<organization id>",
      "POLAR_VERSION": "2027-01",
      "PORTAL_URL": "https://polar.sh/acme/portal",
      "LEASE_TTL": "15d",
      "PAST_DUE_TTL": "3d",
      "OFFLINE_TTL_MONTHLY": "15d",
      "OFFLINE_TTL_YEARLY": "90d",
      "SERVER_URL": "https://license.acme.example",
      "KID": "production-2027-01",
      "PUBLIC_KEYS": { "production-2027-01": "<raw Ed25519 public key, base64url>" },
      "PRODUCTS": {
        "ACME-PRO": { "product": "pro", "benefit_id": "<license-key benefit id>" }
      },
      "OFFLINE_PRODUCTS": "pro"
    }
  }
}
```

| Setting | Meaning |
|---|---|
| `POLAR_API` | `https://api.polar.sh`, or `https://sandbox-api.polar.sh` |
| `POLAR_ORG_ID` | your organization's id |
| `POLAR_VERSION` | the `Polar-Version` header sent on every call |
| `PORTAL_URL` | your customer portal, linked from the page; optional |
| `LEASE_TTL`, `PAST_DUE_TTL`, `OFFLINE_TTL_MONTHLY`, `OFFLINE_TTL_YEARLY` | expiry rules ([issuing.md](issuing.md#expiry)); durations take `s`, `m`, `h`, `d` or plain seconds |
| `SERVER_URL` | where this deployment is served; copied into the SDKs, not used by the server |
| `KID` | id of the current signing key; products look up the public key by it |
| `PUBLIC_KEYS` | `kid` → raw Ed25519 public key (base64url) that products trust: the current key and, during a rotation, the next. Must contain `KID`. The only place public keys are kept: `npm run sdk:deployments` copies them into the SDKs |
| `PRODUCTS` | key prefix → product code (goes into the lease) and the benefit id to validate against; the longest matching prefix wins |
| `OFFLINE_PRODUCTS` | product codes that get offline keys, comma-separated; all products when left out |

A deployment picks its block with the site variable `LICENSE_ENV`. A site variable with the same name as a setting
overrides it (`PRODUCTS` and `PUBLIC_KEYS` as JSON), which is handy for a quick change without a commit.

**Polar API version**: `POLAR_VERSION` is a date-based version. Polar retires old versions on a published schedule, and
a retired one makes Polar answer a bare 404. The server reports that as `502 upstream`, so products keep their leases,
but no new key can be issued until `POLAR_VERSION` moves forward. The current version is in
[Polar's OpenAPI document](https://api.polar.sh/openapi.json) and its API changelog.

## Secrets

Two Netlify site variables, marked secret:

| Variable | Value |
|---|---|
| `POLAR_READ_TOKEN` | the organization token from step 3 |
| `SIGNING_KEY` | the private key from `npm run keygen` ([offline-key-format.md](offline-key-format.md#signing-keys)) |

The private key file `npm run keygen` writes is the only copy outside Netlify: a secret variable can't be read back.
Keep it in your password manager.
