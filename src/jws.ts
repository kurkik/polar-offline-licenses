/** Compact JWS (RFC 7515) with Ed25519 (RFC 8037), over WebCrypto. */

export function base64url(bytes: Uint8Array): string {
  let s = "";
  for (const b of bytes) s += String.fromCharCode(b);
  return btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

export function fromBase64(text: string): Uint8Array<ArrayBuffer> {
  const b64 = text.trim().replace(/-/g, "+").replace(/_/g, "/");
  const bin = atob(b64 + "=".repeat((4 - (b64.length % 4)) % 4));
  return Uint8Array.from(bin, (c) => c.charCodeAt(0));
}

const encoder = new TextEncoder();

let cached: { source: string; key: Promise<CryptoKey> } | undefined;

/** Imports the base64 PKCS#8 private key once per isolate. */
export function signingKey(pkcs8Base64: string): Promise<CryptoKey> {
  if (cached?.source !== pkcs8Base64) {
    const key = crypto.subtle.importKey("pkcs8", fromBase64(pkcs8Base64), { name: "Ed25519" }, false, ["sign"]);
    key.catch(() => (cached = undefined));
    cached = { source: pkcs8Base64, key };
  }
  return cached.key;
}

export async function signJws(header: Record<string, unknown>, payload: Record<string, unknown>, key: CryptoKey): Promise<string> {
  const input = `${base64url(encoder.encode(JSON.stringify(header)))}.${base64url(encoder.encode(JSON.stringify(payload)))}`;
  const sig = new Uint8Array(await crypto.subtle.sign({ name: "Ed25519" }, key, encoder.encode(input)));
  return `${input}.${base64url(sig)}`;
}

let derived: { source: string; x: Promise<string> } | undefined;

/** The raw public key (base64url, the JWK `x`) of a base64 PKCS#8 Ed25519 private key, once per isolate. */
export function publicKeyOf(pkcs8Base64: string): Promise<string> {
  if (derived?.source !== pkcs8Base64) {
    const x = crypto.subtle
      .importKey("pkcs8", fromBase64(pkcs8Base64), { name: "Ed25519" }, true, ["sign"])
      .then((k) => crypto.subtle.exportKey("jwk", k))
      .then((jwk) => jwk.x!);
    x.catch(() => (derived = undefined));
    derived = { source: pkcs8Base64, x };
  }
  return derived.x;
}
