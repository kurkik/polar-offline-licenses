/**
 * sdk/testdata/vectors.json is up to date, and a reference verifier written from docs/validating.md agrees with every
 * expected result. The reference verifier is deliberately plain: SDKs may compare their code with it.
 */
import { readFileSync } from "node:fs";
import { createHash } from "node:crypto";
import { describe, expect, it } from "vitest";
import { buildVectors } from "../sdk/testdata/generate.ts";

const file = JSON.parse(readFileSync(new URL("../sdk/testdata/vectors.json", import.meta.url), "utf8"));

const PART = /^[A-Za-z0-9_-]+$/;

function decode(part: string): Uint8Array<ArrayBuffer> | null {
  if (!PART.test(part)) return null;
  return Uint8Array.from(Buffer.from(part, "base64url"));
}

function json(bytes: Uint8Array): unknown {
  try {
    return JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(bytes));
  } catch {
    return undefined;
  }
}

const isObject = (x: unknown): x is Record<string, unknown> => typeof x === "object" && x !== null && !Array.isArray(x);
const isInt = (x: unknown): x is number => typeof x === "number" && Number.isSafeInteger(x);

interface Input {
  token: string;
  now: number;
  last_seen: number | null;
  env: string;
  accepted_products: string[];
}

async function verify(input: Input, keys: Record<string, string>, skew: number) {
  const parts = input.token.trim().split(".");
  if (parts.length !== 3 || parts.some((p) => p.length === 0)) return { valid: false, reason: "malformed" };
  const [h, p, s] = parts.map(decode);
  if (!h || !p || !s) return { valid: false, reason: "malformed" };
  const header = json(h);
  if (!isObject(header)) return { valid: false, reason: "malformed" };
  if (header.alg !== "EdDSA") return { valid: false, reason: "unsupported_algorithm" };
  const x = typeof header.kid === "string" && Object.hasOwn(keys, header.kid) ? keys[header.kid] : undefined;
  if (!x) return { valid: false, reason: "unknown_key" };
  const key = await crypto.subtle.importKey("raw", Buffer.from(x, "base64url"), { name: "Ed25519" }, false, ["verify"]);
  const signed = new TextEncoder().encode(`${parts[0]}.${parts[1]}`);
  const good = s.length === 64 && (await crypto.subtle.verify({ name: "Ed25519" }, key, s, signed));
  if (!good) return { valid: false, reason: "bad_signature" };
  const lease = json(p);
  if (!isObject(lease)) return { valid: false, reason: "malformed" };
  if (lease.v !== 1) return { valid: false, reason: "unsupported_version" };
  const holder = lease.holder;
  const typesOk =
    typeof lease.env === "string" &&
    typeof lease.lic === "string" &&
    Array.isArray(lease.products) &&
    lease.products.every((x) => typeof x === "string") &&
    isObject(holder) &&
    (holder.name === undefined || typeof holder.name === "string") &&
    (holder.email_masked === undefined || typeof holder.email_masked === "string") &&
    typeof lease.basis === "string" &&
    isInt(lease.iat) &&
    isInt(lease.exp);
  if (!typesOk) return { valid: false, reason: "malformed" };
  if (lease.env !== input.env) return { valid: false, reason: "wrong_environment" };
  if (!(lease.products as string[]).some((x) => input.accepted_products.includes(x))) return { valid: false, reason: "no_accepted_product" };
  if ((lease.iat as number) > input.now + skew) return { valid: false, reason: "issued_in_future" };
  if (input.last_seen !== null && input.now < input.last_seen - skew) return { valid: false, reason: "clock_set_back" };
  if (input.now >= (lease.exp as number)) return { valid: false, reason: "expired" };
  const hd = holder as { name?: string; email_masked?: string };
  const holder_text = hd.name && hd.email_masked ? `${hd.name} (${hd.email_masked})` : (hd.name ?? hd.email_masked ?? "");
  return { valid: true, lease, holder_text };
}

describe("sdk/testdata/vectors.json", () => {
  it("is what generate.ts produces (run `node sdk/testdata/generate.ts`)", async () => {
    expect(JSON.parse(JSON.stringify(await buildVectors()))).toEqual(file);
  });

  it("has unique case names and covers every reason", () => {
    const names = file.verify.map((c: { name: string }) => c.name);
    expect(new Set(names).size).toBe(names.length);
    const reasons = new Set(file.verify.filter((c: any) => !c.expected.valid).map((c: any) => c.expected.reason));
    expect([...reasons].sort()).toEqual([...file.reasons].sort());
  });

  for (const c of file.verify) {
    it(`reference verifier: ${c.name}`, async () => {
      expect(await verify(c, file.public_keys, file.clock_skew_seconds)).toEqual(c.expected);
    });
  }

  it("cache file name is lease-<namespace>-<sha256 of the trimmed key>.json", () => {
    const hex = createHash("sha256").update(file.cache.key.trim()).digest("hex");
    expect(file.cache.sha256_hex).toBe(hex);
    expect(file.cache.file_name).toBe(`lease-${file.cache.namespace}-${hex}.json`);
  });
});
