#!/usr/bin/env node
// Generates an Ed25519 lease-signing keypair.
//
//   npm run keygen -- --kid sandbox-2026-12 [--out ~/.config/polar-offline-licenses/sandbox-2026-12.private]
//
// Private key: base64 PKCS#8 DER, the value of the SIGNING_KEY secret (a Netlify variable marked secret).
// With --out it is written to that file (mode 600) and not printed; without it, it goes to stdout.
// Public key: what each client build embeds as `kid -> key`: the raw 32-byte Ed25519 public key in base64url
// (the "x" of its JWK, RFC 8037), plus the same key as a JWK and as PEM for clients that prefer those.
import { generateKeyPairSync } from "node:crypto";
import { mkdirSync, writeFileSync, existsSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { homedir } from "node:os";

const args = process.argv.slice(2);
const arg = (name) => {
  const i = args.indexOf(`--${name}`);
  return i >= 0 ? args[i + 1] : undefined;
};
const kid = arg("kid");
if (!kid || !/^[A-Za-z0-9._-]+$/.test(kid)) {
  console.error("usage: npm run keygen -- --kid <key id, e.g. sandbox-2026-12> [--out <file>]");
  process.exit(2);
}
let out = arg("out");
if (out?.startsWith("~/")) out = resolve(homedir(), out.slice(2));

const { publicKey, privateKey } = generateKeyPairSync("ed25519");
const pkcs8 = privateKey.export({ format: "der", type: "pkcs8" }).toString("base64");
const jwk = publicKey.export({ format: "jwk" });
const pem = publicKey.export({ format: "pem", type: "spki" }).trim();

if (out) {
  if (existsSync(out)) {
    console.error(`refusing to overwrite ${out}`);
    process.exit(1);
  }
  mkdirSync(dirname(out), { recursive: true, mode: 0o700 });
  writeFileSync(out, pkcs8 + "\n", { mode: 0o600 });
  console.log(`private key (SIGNING_KEY): written to ${out}`);
} else {
  console.log(`private key (SIGNING_KEY, keep secret):\n${pkcs8}\n`);
}
console.log(`kid: ${kid}`);
console.log(`public key (raw Ed25519, base64url): ${jwk.x}`);
console.log(`public JWK: ${JSON.stringify({ kty: "OKP", crv: "Ed25519", kid, x: jwk.x })}`);
console.log(pem);
