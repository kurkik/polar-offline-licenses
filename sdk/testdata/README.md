# Test data shared by the SDKs

| File | What |
|---|---|
| `vectors.json` | the cases every SDK's verifier must pass, plus the holder text and cache file name cases |
| `generate.ts` | builds `vectors.json`: `node sdk/testdata/generate.ts` (Node 22.18 or newer) |
| `sandbox-fixtures.mjs` | creates the Polar sandbox customers for the integration tests ([TESTING.md](../TESTING.md)) |

## vectors.json

- `public_keys`: trusted `kid` → raw Ed25519 public key (base64url). **Test-only keys.** Their private seeds are in
  `generate.ts` on purpose, so anyone can rebuild the file. No product may trust `test-1` or `test-2`.
- `verify[]`: each case gives every input, so no defaults are needed:
  `token`, `now`, `last_seen` (or `null`), `env`, `accepted_products`, and `expected`:
  - `{ "valid": true, "lease": { …all claims… }, "holder_text": "…" }`
  - `{ "valid": false, "reason": "…" }`, one of `reasons`.
- `clock_skew_seconds`: 300 for every case.
- `holder_line.cases[]`: holder → holder text.
- `cache`: a key with surrounding whitespace, its SHA-256, the lease file name and content, and the last-seen file.

`npm test` at the repository root fails when `vectors.json` is out of date, and checks every case against a reference
verifier written from docs/validating.md (`test/vectors.test.ts`).

To add a case: add it to `generate.ts`, run the generator, run `npm test`, then make every SDK pass it.
