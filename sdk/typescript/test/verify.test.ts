/** docs/validating.md § Tests: each check step rejects on its own; unknown claims are ignored. */
import { beforeAll, describe, expect, it } from "vitest";
import { Verifier, holderText, looksLikeOfflineKey, type VerifyResult } from "../src/index.js";
import { decodeBase64Url } from "../src/base64url.js";
import { DAY, NOW, makeSigner, type Signer } from "./helpers.js";

let signer: Signer;
let other: Signer;
let verifier: Verifier;

beforeAll(async () => {
  signer = await makeSigner("unit-1");
  other = await makeSigner("unit-2");
  verifier = new Verifier({ publicKeys: { [signer.kid]: signer.publicKey }, env: "test", acceptedProducts: ["all", "review"] });
});

const reason = (r: VerifyResult) => (r.valid ? "valid" : r.reason);

describe("Verifier: each step rejects on its own", () => {
  it("accepts a regular lease", async () => {
    const r = await verifier.verify(await signer.sign(), NOW, NOW - DAY);
    expect(r.valid).toBe(true);
    if (r.valid) expect(holderText(r.lease.holder)).toBe("Jane D. (j•••@example.com)");
  });

  it("wrong alg → unsupported_algorithm", async () => {
    expect(reason(await verifier.verify(await signer.sign({}, { alg: "ES256" }), NOW))).toBe("unsupported_algorithm");
  });

  it("unknown kid → unknown_key", async () => {
    expect(reason(await verifier.verify(await other.sign(), NOW))).toBe("unknown_key");
  });

  it("signature by another key under a trusted kid → bad_signature", async () => {
    expect(reason(await verifier.verify(await other.sign({}, { kid: signer.kid }), NOW))).toBe("bad_signature");
  });

  it("v ≠ 1 → unsupported_version", async () => {
    expect(reason(await verifier.verify(await signer.sign({ v: 2 }), NOW))).toBe("unsupported_version");
  });

  it("another env → wrong_environment, with the lease", async () => {
    const r = await verifier.verify(await signer.sign({ env: "production" }), NOW);
    expect(r).toMatchObject({ valid: false, reason: "wrong_environment", lease: { env: "production" } });
  });

  it("no accepted product → no_accepted_product", async () => {
    expect(reason(await verifier.verify(await signer.sign({ products: ["cli"] }), NOW))).toBe("no_accepted_product");
  });

  it("iat too far ahead → issued_in_future", async () => {
    expect(reason(await verifier.verify(await signer.sign({ iat: NOW + 301 }), NOW))).toBe("issued_in_future");
    expect(reason(await verifier.verify(await signer.sign({ iat: NOW + 300 }), NOW))).toBe("valid");
  });

  it("clock set back → clock_set_back", async () => {
    const token = await signer.sign();
    expect(reason(await verifier.verify(token, NOW, NOW + 301))).toBe("clock_set_back");
    expect(reason(await verifier.verify(token, NOW, NOW + 300))).toBe("valid");
  });

  it("expired → expired, with the lease", async () => {
    const r = await verifier.verify(await signer.sign({ exp: NOW }), NOW);
    expect(r).toMatchObject({ valid: false, reason: "expired", lease: { exp: NOW } });
  });

  it("unknown claims and header fields are ignored and kept in claims", async () => {
    const r = await verifier.verify(await signer.sign({ extra: { a: 1 } }, { x: true, typ: "anything" }), NOW);
    expect(r.valid).toBe(true);
    if (r.valid) expect(r.lease.claims.extra).toEqual({ a: 1 });
  });

  it("never throws on garbage", async () => {
    for (const token of ["", ".", "..", "a.b.c", "😀.😀.😀", "a".repeat(10_000), "eyJ9.eyJ9.AAAA"]) {
      expect((await verifier.verify(token, NOW)).valid).toBe(false);
    }
  });

  it("uses the system clock by default", async () => {
    const now = Math.floor(Date.now() / 1000);
    expect(reason(await verifier.verify(await signer.sign({ iat: now - 10, exp: now + 100 })))).toBe("valid");
  });
});

describe("Verifier configuration", () => {
  it("refuses a public key that is not 32 bytes", () => {
    expect(() => new Verifier({ publicKeys: { k: "AAAA" }, env: "test", acceptedProducts: [] })).toThrow(TypeError);
    expect(() => new Verifier({ publicKeys: { k: "not base64!" }, env: "test", acceptedProducts: [] })).toThrow(TypeError);
  });

  it("refuses a negative clock skew", () => {
    expect(() => new Verifier({ publicKeys: {}, env: "test", acceptedProducts: [], clockSkewSeconds: -1 })).toThrow(TypeError);
  });

  it("honours a custom clock skew", async () => {
    const strict = new Verifier({ publicKeys: { [signer.kid]: signer.publicKey }, env: "test", acceptedProducts: ["all"], clockSkewSeconds: 0 });
    expect(reason(await strict.verify(await signer.sign({ iat: NOW + 1 }), NOW))).toBe("issued_in_future");
  });
});

describe("helpers", () => {
  it("looksLikeOfflineKey", () => {
    expect(looksLikeOfflineKey(" a.b.c\n")).toBe(true);
    expect(looksLikeOfflineKey("KURKIK-REVIEW-0000")).toBe(false);
    expect(looksLikeOfflineKey("a.b")).toBe(false);
    expect(looksLikeOfflineKey("a..c")).toBe(false);
  });

  it("decodeBase64Url matches Node's decoder", () => {
    for (let n = 0; n < 70; n++) {
      const bytes = crypto.getRandomValues(new Uint8Array(n));
      const text = Buffer.from(bytes).toString("base64url");
      if (n === 0) expect(decodeBase64Url(text)).toBeUndefined();
      else expect(decodeBase64Url(text)).toEqual(new Uint8Array(bytes));
    }
    expect(decodeBase64Url("AAAAA")).toBeUndefined(); // 4n + 1
    expect(decodeBase64Url("AA==")).toBeUndefined();
    expect(decodeBase64Url("A+/A")).toBeUndefined();
  });
});
