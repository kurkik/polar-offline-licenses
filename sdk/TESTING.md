# Testing the SDKs

Four kinds of tests, in every SDK:

| Kind | Needs | Runs |
|---|---|---|
| unit | nothing | always |
| vectors | `testdata/vectors.json` | always |
| fake server | a local HTTP server started by the test | always |
| integration | a deployed sandbox server and sandbox license keys | only when the keys are set; skipped otherwise, never failed |

## Integration tests

They call a real deployment of this server in its sandbox environment, which asks the real Polar sandbox. They cover
four situations:

| Situation | Uses | Expected |
|---|---|---|
| **no license** | a made-up key with a known prefix; a key with an unknown prefix | `403 no_access`: nothing stored, the product is refused. `400 unknown_prefix`: the key is refused |
| **license active, offline key active** | `POL_IT_KEY_ACTIVE` | an online lease and an offline key are issued, both pass the check; the offline key passes again with the network blocked; the holder's masked email has the form `y•••@<domain>` |
| **offline key must be renewed** | the offline key above, with the clock moved | at `exp + 1 s`: `expired`, and the product says to get a new one; 3 days before `exp`: valid, "ends soon"; with `last_seen` a day ahead: `clock_set_back`; asking the server again gives a new valid key |
| **license ended** | `POL_IT_KEY_ENDED`, `POL_IT_KEY_REVOKED` | `403`: the cached lease is deleted at the renewal; an offline key issued before the license ended keeps passing until its `exp` (the [accepted risk](../docs/issuing.md#accepted-risk)) |

And three that check settings:

| Key | Expected |
|---|---|
| `POL_IT_KEY_CLI_ONLY` | the server issues a lease for `cli`; a verifier that accepts only `all, review` rejects it with `no_accepted_product` |
| `POL_IT_KEY_ASYNCAPI` | online lease issued; offline request answered `400 unknown_prefix` (not an offline product) |
| `POL_IT_KEY_TRIAL` | lease `basis` is `trial`, `exp` no later than the trial's end |

The server allows 20 requests a minute per IP address. Each SDK's suite stays well below that; run the suites one after
another, not at the same time.

### Test customers

`testdata/sandbox-fixtures.mjs` creates them in the Polar **sandbox** through the API, and refuses any other Polar host.
No checkout and no card are used:

- each customer's license key comes from a [manual benefit grant](https://polar.sh/docs/features/benefits/introduction#grant-or-revoke-a-benefit-manually),
  which lasts until it is revoked;
- the trial customer is [subscribed through the API](https://polar.sh/docs/api-reference/2027-01/subscriptions/create-subscription)
  to a product whose trial needs no payment method;
- the ended and revoked customers' keys are switched to `disabled` and `revoked`
  ([license key statuses](https://polar.sh/docs/features/benefits/license-keys)).

**Why you give the email of an organization member.** Every Polar customer needs an email address. The sandbox only
delivers customer-facing mail (receipts, trial and renewal notices) to members of your organization, and it accepts
sub-addresses ([Sandbox → Limitations](https://polar.sh/docs/integrate/sandbox#limitations); members are managed in
sandbox.polar.sh → Settings → Members). So every test customer gets a sub-address of a member's email: give
`--email you@example.com` and the customers become `you+pol-it-active@example.com`, `you+pol-it-ended@example.com`,
and so on. Each customer has its own address, and whatever the sandbox sends about them arrives in a mailbox you read
instead of bouncing. The address is only passed to the Polar API: the script writes it nowhere, and it is not in this
repository.

| Customer (`external_id`) | Email (for `--email you@example.com`) | Set up as | Key variable |
|---|---|---|---|
| `pol-it-active` | `you+pol-it-active@example.com` | product `all` granted by hand (never ends) | `POL_IT_KEY_ACTIVE` |
| `pol-it-cli-only` | `you+pol-it-cli-only@example.com` | product `cli` granted by hand | `POL_IT_KEY_CLI_ONLY` |
| `pol-it-asyncapi` | `you+pol-it-asyncapi@example.com` | product `asyncapi` granted by hand | `POL_IT_KEY_ASYNCAPI` |
| `pol-it-ended` | `you+pol-it-ended@example.com` | product `review` granted, then its key **disabled** | `POL_IT_KEY_ENDED` |
| `pol-it-revoked` | `you+pol-it-revoked@example.com` | product `review` granted, then its key **revoked** | `POL_IT_KEY_REVOKED` |
| `pol-it-trial` | `you+pol-it-trial@example.com` | a subscription with a trial that needs no card | `POL_IT_KEY_TRIAL` |

Running the script again repairs what changed and recreates the trial after it ends (14 days for Kurkik's sandbox).

1. In sandbox.polar.sh, create an [organization access token](https://polar.sh/docs/integrate/oat) with
   `customers:write`, `subscriptions:write`, `benefits:write`, `products:read` and `license_keys:write`. Keep it out
   of the repository. The token acts for its own organization only; the script first checks that the benefits in
   `licensing.config.json` belong to it, and stops without changing anything if they don't.
2. Run the script from the repository root. Kurkik's trial product is Kurkik Review monthly in the sandbox:

   ```bash
   read -rs POLAR_SANDBOX_TOKEN && export POLAR_SANDBOX_TOKEN
   ```

   ```bash
   node sdk/testdata/sandbox-fixtures.mjs --email <member email> --trial-product 7bbfbab5-d7a9-4472-b9a5-8c2b12f36299
   ```

   An address that already has a `+tag` is used without it. Running the script again with another address moves the
   existing test customers to the new sub-addresses.

   It prints each fixture's state and writes the keys to `~/.config/polar-offline-licenses/sandbox-it.env`
   (readable only by you). The keys are never printed. A fixture that fails keeps the key the file already had.
3. Load the keys into your shell before running a suite:

   ```bash
   set -a; . ~/.config/polar-offline-licenses/sandbox-it.env; set +a
   ```

### Settings the tests read

| Variable | Default | Secret |
|---|---|---|
| `POL_IT_SERVER_URL` | the built-in `sandbox` deployment's server URL | no |
| `POL_IT_ENV` | `sandbox` | no |
| `POL_IT_PUBLIC_KEYS` | the SDK's built-in `sandbox` deployment (from `licensing.config.json`); set it (`kid:key`, comma-separated) only for another deployment | no |
| `POL_IT_ACCEPTED` | `all,review` | no |
| `POL_IT_KEY_*` | none: the test is skipped | **yes** |

### Running them

| SDK | Command, from its directory |
|---|---|
| Java | `./mvnw verify -Pintegration` |
| Kotlin | `./gradlew integrationTest` |
| TypeScript | `npm run test:integration` |
| Rust | `cargo test --features integration` |

In GitHub Actions the same variables come from repository secrets, and the integration jobs run one at a time.

## Testing your own products

1. Deploy this server for your products in a sandbox environment: [docs/deploying.md](../docs/deploying.md).
2. Edit `FIXTURES` at the top of `testdata/sandbox-fixtures.mjs` to use your product codes from
   `licensing.config.json`, and run it with your sandbox token, `--email` set to a member of your sandbox
   organization, and `--trial-product` (optional).
3. Set `POL_IT_SERVER_URL`, `POL_IT_ENV`, `POL_IT_PUBLIC_KEYS` and `POL_IT_ACCEPTED` to your deployment's values.
4. Run the SDK's integration suite. Then use the same keys to test your product the way your customers will use it.
