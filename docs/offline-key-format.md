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

Kurkik's public keys:

| Environment | kid | Public key (raw, base64url) |
|---|---|---|
| sandbox | `sandbox-2026-12` | `fP4HGLM7kPVKxx-8PbmNnYBRxe1cAliYpGGaKPWcREQ` |
| production | not generated yet | |

**Rotation**: generate the next key pair and ship its public key in product builds next to the current one. Once
those builds are out, switch `KID` and `SIGNING_KEY` on the server. Keys already issued stay valid until their `exp`,
because products still know the old public key.

## Checking one by hand

```bash
node -e '
const [h, p, s] = process.argv[1].split(".");
const pub = crypto.subtle.importKey("raw", Buffer.from(process.argv[2], "base64url"), {name: "Ed25519"}, false, ["verify"]);
pub.then(k => crypto.subtle.verify({name: "Ed25519"}, k, Buffer.from(s, "base64url"), Buffer.from(h + "." + p)))
  .then(ok => console.log(ok, JSON.parse(Buffer.from(p, "base64url"))));
' "$OFFLINE_KEY" fP4HGLM7kPVKxx-8PbmNnYBRxe1cAliYpGGaKPWcREQ
```
