# Offline key format

An offline key (a lease) is a compact JWS ([RFC 7515](https://www.rfc-editor.org/rfc/rfc7515)) signed with Ed25519
([RFC 8037](https://www.rfc-editor.org/rfc/rfc8037)): `<header>.<payload>.<signature>`, each part base64url without
padding. The schemas are `LeaseHeader` and `Lease` in [spec/openapi.yaml](../spec/openapi.yaml).

## Header

```json
{ "alg": "EdDSA", "typ": "kurkik-lease+jwt", "kid": "production-2027-01" }
```

- `alg`: always `EdDSA`. Products reject anything else.
- `typ`: `lease_typ` from `licensing.config.json` (default `offline-lease+jwt`). Informational; products don't check it.
- `kid`: which signing key. Products embed `kid -> public key` and reject unknown ids.

## Payload

```json
{
  "v": 1,
  "env": "production",
  "lic": "6a1c5b3e-…",
  "products": ["review"],
  "holder": { "name": "Jane D.", "email_masked": "j•••@example.com" },
  "basis": "renewing",
  "iat": 1772366400,
  "exp": 1774972800
}
```

| Claim | Meaning |
|---|---|
| `v` | format version, `1` |
| `env` | the deployment's `LICENSE_ENV`; a product accepts only its own build's environment, so a sandbox key never unlocks a release build |
| `lic` | Polar's id of the license key, never the key itself |
| `products` | product codes the key's prefix maps to |
| `holder.name` | Polar `customer.name`; omitted when empty |
| `holder.email_masked` | first character of the email's local part, `•••`, `@`, the full domain |
| `basis` | why `exp` is what it is: `renewing`, `period_end`, `trial`, `past_due`, `manual` ([issuing.md](issuing.md#expiry)) |
| `iat`, `exp` | issued at and expiry, Unix seconds, by the server's clock |

Products ignore claims they don't know, so new claims can be added without breaking released versions.

## Signing keys

```bash
npm run keygen -- --kid production-2027-01 --out ~/.config/polar-offline-licenses/production-2027-01.private
```

writes the private key (base64 PKCS#8 DER, the `SIGNING_KEY` secret) to that file with mode 600. It prints the public
key three ways: raw 32 bytes in base64url (the JWK `x` value, what products embed), as a JWK, and as PEM.

Public keys live in one place: `PUBLIC_KEYS` of each environment in
[licensing.config.json](../licensing.config.json). `npm run sdk:deployments` copies them into
[sdk/deployments.json](../sdk/deployments.json) and into every SDK, which ship them as built-in deployments, so products
take them from the SDK version they use. `npm test` fails when a copy differs.

Kurkik's keys today:

| Environment | kid | Public key (raw, base64url) |
|---|---|---|
| sandbox | `sandbox-2027-01` | `tllk55xPXXQ1YKkvanv3amRvvKWEhlonClEams_hTkQ` |
| production | `production-2027-01` | `n1IA3RiN2XwxiijDh3tNDcQbJQ4Zy_OEQxGPg-4vBrc` |

**Rotation**:

1. Generate the next key pair and add its public key to `PUBLIC_KEYS` next to the current one (`KID` unchanged).
2. `npm run sdk:deployments`, release the SDKs, and release products built with them.
3. Once those builds are out, set `KID` to the new key and `SIGNING_KEY` to its private key, and deploy. `/healthz`
   confirms they match.
4. After the old key's last leases have expired (`OFFLINE_TTL_YEARLY`, 90 days), remove it from `PUBLIC_KEYS` in a
   later release.

Keys already issued stay valid until their `exp`, because products still know the old public key.

## Checking one by hand

```bash
node -e '
const [h, p, s] = process.argv[1].split(".");
const pub = crypto.subtle.importKey("raw", Buffer.from(process.argv[2], "base64url"), {name: "Ed25519"}, false, ["verify"]);
pub.then(k => crypto.subtle.verify({name: "Ed25519"}, k, Buffer.from(s, "base64url"), Buffer.from(h + "." + p)))
  .then(ok => console.log(ok, JSON.parse(Buffer.from(p, "base64url"))));
' "$OFFLINE_KEY" tllk55xPXXQ1YKkvanv3amRvvKWEhlonClEams_hTkQ
```
