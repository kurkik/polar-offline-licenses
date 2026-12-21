import { vi } from "vitest";
import { createPrivateKey, createPublicKey } from "node:crypto";
import type { Env } from "../src/config";
import { base64url, fromBase64 } from "../src/jws";
import type { Subscription } from "../src/polar";

export const NOW = 1_765_929_600; // 2025-12-17T00:00:00Z
export const DAY = 86_400;
export const BENEFITS = { all: "b-all", asyncapi: "b-asyncapi", review: "b-review", cli: "b-cli" };

export async function keypair() {
  const kp = (await crypto.subtle.generateKey({ name: "Ed25519" }, true, ["sign", "verify"])) as CryptoKeyPair;
  const pkcs8 = new Uint8Array((await crypto.subtle.exportKey("pkcs8", kp.privateKey)) as ArrayBuffer);
  const raw = new Uint8Array((await crypto.subtle.exportKey("raw", kp.publicKey)) as ArrayBuffer);
  return { signingKey: btoa(String.fromCharCode(...pkcs8)), publicKeyB64url: base64url(raw) };
}

/** Raw public key (base64url) of a base64 PKCS#8 private key; "" when it isn't one. */
export function publicKeyOf(pkcs8Base64: string): string {
  try {
    const key = createPrivateKey({ key: Buffer.from(pkcs8Base64, "base64"), format: "der", type: "pkcs8" });
    return createPublicKey(key).export({ format: "jwk" }).x ?? "";
  } catch {
    return "";
  }
}

export function makeEnv(signingKey: string, extra: Partial<Env> = {}): Env {
  return {
    ENV: "sandbox",
    POLAR_API: "https://polar.test",
    POLAR_ORG_ID: "org-1",
    POLAR_VERSION: "2027-01",
    LEASE_TTL: "15d",
    PAST_DUE_TTL: "3d",
    KID: "test-kid",
    PUBLIC_KEYS: { "test-kid": publicKeyOf(signingKey) },
    PRODUCTS: {
      "KURKIK-ALL": { product: "all", benefit_id: BENEFITS.all },
      ASYNCAPI: { product: "asyncapi", benefit_id: BENEFITS.asyncapi },
      "KURKIK-REVIEW": { product: "review", benefit_id: BENEFITS.review },
      "KURKIK-CLI": { product: "cli", benefit_id: BENEFITS.cli },
    },
    POLAR_READ_TOKEN: "polar_oat_test",
    SIGNING_KEY: signingKey,
    ...extra,
  };
}

export function sub(over: Partial<Subscription>): Subscription {
  return {
    id: "sub-1",
    status: "active",
    current_period_end: iso(NOW + 20 * DAY),
    trial_end: null,
    cancel_at_period_end: false,
    pause_at_period_end: false,
    ends_at: null,
    ...over,
  };
}

export const iso = (unix: number) => new Date(unix * 1000).toISOString();

export interface PolarWorld {
  validate?: { status: number; body?: unknown };
  customer?: { name?: string | null; email?: string | null };
  grants?: Array<{ subscription_id: string | null; benefit_id?: string; is_granted?: boolean }>;
  grantsStatus?: number;
  subscriptions?: Record<string, Subscription | { status: number }>;
}

export interface Recorded {
  method: string;
  url: string;
  headers: Headers;
  body: unknown;
}

/** Stubs global fetch with a fake Polar. Returns the requests it saw. */
export function mockPolar(world: PolarWorld): Recorded[] {
  const seen: Recorded[] = [];
  vi.stubGlobal("fetch", async (input: string, init: RequestInit = {}) => {
    const url = new URL(input);
    const headers = new Headers(init.headers);
    const body = init.body ? JSON.parse(String(init.body)) : undefined;
    seen.push({ method: init.method ?? "GET", url: input, headers, body });
    const json = (status: number, b: unknown) => new Response(JSON.stringify(b), { status, headers: { "Content-Type": "application/json" } });

    if (url.pathname === "/v1/customer-portal/license-keys/validate") {
      if (world.validate) return json(world.validate.status, world.validate.body ?? { error: "ResourceNotFound", detail: "Not found" });
      return json(200, {
        id: "lk-1",
        customer_id: "cus-1",
        customer: { name: "Jane D.", email: "jane@example.com", ...world.customer },
        benefit_id: body.benefit_id,
        key: body.key,
        status: "granted",
      });
    }
    if (url.pathname === "/v1/benefit-grants/") {
      if (world.grantsStatus) return json(world.grantsStatus, { error: "x" });
      const benefit = url.searchParams.get("benefit_id")!;
      const items = (world.grants ?? []).map((g, i) => ({
        id: `g-${i}`,
        is_granted: g.is_granted ?? true,
        is_revoked: false,
        benefit_id: g.benefit_id ?? benefit,
        customer_id: "cus-1",
        subscription_id: g.subscription_id,
      }));
      return json(200, { items, pagination: { total_count: items.length, max_page: 1 } });
    }
    const m = /^\/v1\/subscriptions\/(.+)$/.exec(url.pathname);
    if (m) {
      const s = world.subscriptions?.[m[1]!];
      if (!s) return json(404, { error: "ResourceNotFound", detail: "Not found" });
      if ("status" in s && typeof s.status === "number") return json(s.status, { error: "x" });
      return json(200, s);
    }
    return json(404, { detail: "Not Found" });
  });
  return seen;
}

export function leaseRequest(body: unknown, headers: Record<string, string> = {}): Request {
  return new Request("https://license.test/v1/lease", {
    method: "POST",
    headers: { "Content-Type": "application/json", ...headers },
    body: typeof body === "string" ? body : JSON.stringify(body),
  });
}

export function decode(jws: string) {
  const [h, p, s] = jws.split(".");
  const text = (part: string) => new TextDecoder().decode(fromBase64(part));
  return { header: JSON.parse(text(h!)), payload: JSON.parse(text(p!)), signature: fromBase64(s!), input: `${h}.${p}` };
}

export async function verify(jws: string, publicKeyB64url: string): Promise<boolean> {
  const { signature, input } = decode(jws);
  const key = await crypto.subtle.importKey("raw", fromBase64(publicKeyB64url), { name: "Ed25519" }, false, ["verify"]);
  return crypto.subtle.verify({ name: "Ed25519" }, key, signature, new TextEncoder().encode(input));
}
