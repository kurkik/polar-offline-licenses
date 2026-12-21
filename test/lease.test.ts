import { afterEach, beforeAll, describe, expect, it, vi } from "vitest";
import { handle } from "../src/index";
import { base64url } from "../src/jws";
import { maskEmail } from "../src/lease";
import { BENEFITS, DAY, NOW, decode, iso, keypair, leaseRequest, makeEnv, mockPolar, sub, verify, type PolarWorld } from "./helpers";

let keys: Awaited<ReturnType<typeof keypair>>;
beforeAll(async () => {
  keys = await keypair();
});
afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

const TTL = 15 * DAY;

async function lease(world: PolarWorld, key = "KURKIK-REVIEW-0F1E2D3C", envExtra = {}) {
  const seen = mockPolar(world);
  const res = await handle(leaseRequest({ key }), makeEnv(keys.signingKey, envExtra), NOW);
  const body = (await res.json()) as { lease?: string; expires_at?: string; error?: string };
  return { res, body, seen, payload: body.lease ? decode(body.lease).payload : undefined };
}

/** One grant with one subscription. */
const oneSub = (s: ReturnType<typeof sub>): PolarWorld => ({ grants: [{ subscription_id: s.id }], subscriptions: { [s.id]: s } });

describe("expiry table ", () => {
  it("active, renewing: now + LEASE_TTL, basis renewing", async () => {
    const { res, payload, body } = await lease(oneSub(sub({ status: "active" })));
    expect(res.status).toBe(200);
    expect(payload).toMatchObject({ exp: NOW + TTL, basis: "renewing", iat: NOW });
    expect(body.expires_at).toBe(iso(NOW + TTL).replace(".000Z", "Z"));
  });

  it("active with cancel_at_period_end: min(now + TTL, current_period_end)", async () => {
    const { payload } = await lease(oneSub(sub({ cancel_at_period_end: true, current_period_end: iso(NOW + 4 * DAY) })));
    expect(payload).toMatchObject({ exp: NOW + 4 * DAY, basis: "period_end" });
  });

  it("active with cancel_at_period_end, period ending after TTL: capped at now + TTL", async () => {
    const { payload } = await lease(oneSub(sub({ cancel_at_period_end: true, current_period_end: iso(NOW + 200 * DAY) })));
    expect(payload).toMatchObject({ exp: NOW + TTL, basis: "period_end" });
  });

  it("active with pause_at_period_end: period_end", async () => {
    const { payload } = await lease(oneSub(sub({ pause_at_period_end: true, current_period_end: iso(NOW + 6 * DAY) })));
    expect(payload).toMatchObject({ exp: NOW + 6 * DAY, basis: "period_end" });
  });

  it("active with ends_at: ends_at wins over current_period_end", async () => {
    const { payload } = await lease(oneSub(sub({ ends_at: iso(NOW + 2 * DAY), current_period_end: iso(NOW + 9 * DAY) })));
    expect(payload).toMatchObject({ exp: NOW + 2 * DAY, basis: "period_end" });
  });

  it("trialing: min(now + TTL, trial_end)", async () => {
    const { payload } = await lease(oneSub(sub({ status: "trialing", trial_end: iso(NOW + 10 * DAY) })));
    expect(payload).toMatchObject({ exp: NOW + 10 * DAY, basis: "trial" });
  });

  it("trialing, trial ending after TTL: capped at now + TTL", async () => {
    const { payload } = await lease(oneSub(sub({ status: "trialing", trial_end: iso(NOW + 30 * DAY) })));
    expect(payload).toMatchObject({ exp: NOW + TTL, basis: "trial" });
  });

  it("past_due: now + PAST_DUE_TTL", async () => {
    const { payload } = await lease(oneSub(sub({ status: "past_due" })));
    expect(payload).toMatchObject({ exp: NOW + 3 * DAY, basis: "past_due" });
  });

  it("past_due with PAST_DUE_TTL above LEASE_TTL: capped at now + LEASE_TTL", async () => {
    const { payload } = await lease(oneSub(sub({ status: "past_due" })), undefined, { LEASE_TTL: "2d", PAST_DUE_TTL: "5d" });
    expect(payload).toMatchObject({ exp: NOW + 2 * DAY, basis: "past_due" });
  });

  it("no subscription (manual grant): now + LEASE_TTL, basis manual", async () => {
    const { res, payload, seen } = await lease({ grants: [{ subscription_id: null }] });
    expect(res.status).toBe(200);
    expect(payload).toMatchObject({ exp: NOW + TTL, basis: "manual" });
    expect(seen.some((r) => r.url.includes("/v1/subscriptions/"))).toBe(false);
  });

  it("revoked / refunded / disputed: Polar's validate 404s -> 403 no_access, no further calls", async () => {
    const { res, body, seen } = await lease({ validate: { status: 404 } });
    expect(res.status).toBe(403);
    expect(body).toEqual({ error: "no_access" });
    expect(seen).toHaveLength(1);
  });

  it.each(["canceled", "unpaid", "paused", "incomplete", "incomplete_expired", "trial_ended"])(
    "subscription %s gives no lease -> 403 no_access",
    async (status) => {
      const { res, body } = await lease(oneSub(sub({ status })));
      expect(res.status).toBe(403);
      expect(body).toEqual({ error: "no_access" });
    },
  );

  it("a period end already past gives no lease", async () => {
    const { res } = await lease(oneSub(sub({ cancel_at_period_end: true, current_period_end: iso(NOW - 1) })));
    expect(res.status).toBe(403);
  });

  it("validate succeeds but no live grant -> 403 no_access", async () => {
    const { res, body } = await lease({ grants: [] });
    expect(res.status).toBe(403);
    expect(body).toEqual({ error: "no_access" });
  });

  it("a grant whose subscription Polar no longer has is ignored", async () => {
    const { res } = await lease({ grants: [{ subscription_id: "gone" }], subscriptions: {} });
    expect(res.status).toBe(403);
  });

  it("durations accept hours and plain seconds", async () => {
    const { payload } = await lease(oneSub(sub({})), undefined, { LEASE_TTL: "36h" });
    expect(payload!.exp).toBe(NOW + 36 * 3600);
    const again = await lease(oneSub(sub({})), undefined, { LEASE_TTL: "600" });
    expect(again.payload!.exp).toBe(NOW + 600);
  });
});

describe("several grants", () => {
  it("the latest-ending grant wins", async () => {
    const world: PolarWorld = {
      grants: [{ subscription_id: "a" }, { subscription_id: "b" }, { subscription_id: "c" }],
      subscriptions: {
        a: sub({ id: "a", status: "past_due" }),
        b: sub({ id: "b", status: "trialing", trial_end: iso(NOW + 9 * DAY) }),
        c: sub({ id: "c", cancel_at_period_end: true, current_period_end: iso(NOW + 5 * DAY) }),
      },
    };
    const { payload } = await lease(world);
    expect(payload).toMatchObject({ exp: NOW + 9 * DAY, basis: "trial" });
  });

  it("a manual grant beats an ending subscription", async () => {
    const world: PolarWorld = {
      grants: [{ subscription_id: "a" }, { subscription_id: null }],
      subscriptions: { a: sub({ id: "a", cancel_at_period_end: true, current_period_end: iso(NOW + 1 * DAY) }) },
    };
    const { payload } = await lease(world);
    expect(payload).toMatchObject({ exp: NOW + TTL, basis: "manual" });
  });

  it("a dead subscription does not hide a live one", async () => {
    const world: PolarWorld = {
      grants: [{ subscription_id: "a" }, { subscription_id: "b" }],
      subscriptions: { a: sub({ id: "a", status: "canceled" }), b: sub({ id: "b", status: "past_due" }) },
    };
    const { payload } = await lease(world);
    expect(payload).toMatchObject({ basis: "past_due" });
  });

  it("grants of another benefit or not granted are ignored", async () => {
    const world: PolarWorld = {
      grants: [
        { subscription_id: null, benefit_id: BENEFITS.cli },
        { subscription_id: null, is_granted: false },
      ],
    };
    const { res } = await lease(world);
    expect(res.status).toBe(403);
  });
});

describe("Polar requests", () => {
  it("validate: no token, Polar-Version, key + organization_id + benefit_id of the prefix", async () => {
    const { seen } = await lease({ grants: [{ subscription_id: null }] }, "KURKIK-CLI-ABCD");
    const v = seen[0]!;
    expect(v.method).toBe("POST");
    expect(v.url).toBe("https://polar.test/v1/customer-portal/license-keys/validate");
    expect(v.headers.get("Authorization")).toBeNull();
    expect(v.headers.get("Polar-Version")).toBe("2027-01");
    expect(v.body).toEqual({ key: "KURKIK-CLI-ABCD", organization_id: "org-1", benefit_id: BENEFITS.cli });
  });

  it("grants and subscriptions: read token, filters, Polar-Version", async () => {
    const { seen } = await lease(oneSub(sub({ id: "sub-9" })), "KURKIK-ALL-1234");
    const g = new URL(seen[1]!.url);
    expect(g.pathname).toBe("/v1/benefit-grants/");
    expect(Object.fromEntries(g.searchParams)).toMatchObject({ customer_id: "cus-1", benefit_id: BENEFITS.all, is_granted: "true" });
    expect(seen[1]!.headers.get("Authorization")).toBe("Bearer polar_oat_test");
    expect(seen[2]!.url).toBe("https://polar.test/v1/subscriptions/sub-9");
    expect(seen[2]!.headers.get("Authorization")).toBe("Bearer polar_oat_test");
    expect(seen[2]!.headers.get("Polar-Version")).toBe("2027-01");
  });
});

describe("status mapping", () => {
  it.each([
    ["offline not a boolean", { key: "KURKIK-CLI-1", offline: "yes" }],
    ["no JSON", "not json"],
    ["no key", { nokey: 1 }],
    ["key not a string", { key: 42 }],
    ["empty key", { key: "  " }],
    ["key with spaces", { key: "KURKIK-CLI-AB CD" }],
    ["array body", ["KURKIK-CLI-1"]],
    ["key too long", { key: "KURKIK-CLI-" + "A".repeat(300) }],
  ])("400 malformed: %s", async (_name, body) => {
    const seen = mockPolar({});
    const res = await handle(leaseRequest(body), makeEnv(keys.signingKey), NOW);
    expect(res.status).toBe(400);
    expect(await res.json()).toEqual({ error: "malformed" });
    expect(seen).toHaveLength(0);
  });

  it.each(["SOMETHING-ELSE-123", "KURKIK-1234", "KURKIK-CLI", "kurkik-cli-1234", "ASYNCAPIX-1"])("400 unknown_prefix: %s", async (key) => {
    const { res, body, seen } = await lease({}, key);
    expect(res.status).toBe(400);
    expect(body).toEqual({ error: "unknown_prefix" });
    expect(seen).toHaveLength(0);
  });

  it("each prefix maps to its product", async () => {
    for (const [key, product] of [["KURKIK-ALL-1", "all"], ["ASYNCAPI-1", "asyncapi"], ["KURKIK-REVIEW-1", "review"], ["KURKIK-CLI-1", "cli"]]) {
      const { payload } = await lease({ grants: [{ subscription_id: null }] }, key);
      expect(payload!.products).toEqual([product]);
    }
  });

  it("Polar 422 about the key -> 400 malformed", async () => {
    const detail = [{ type: "string_too_long", loc: ["body", "key"], msg: "too long" }];
    const { res, body } = await lease({ validate: { status: 422, body: { error: "RequestValidationError", detail } } });
    expect(res.status).toBe(400);
    expect(body).toEqual({ error: "malformed" });
  });

  it("Polar 422 about our config (benefit_id not a uuid4) -> 502, never 400 or 403", async () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    const detail = [{ type: "uuid_version", loc: ["body", "benefit_id"], msg: "UUID version 4 expected" }];
    const { res } = await lease({ validate: { status: 422, body: { error: "RequestValidationError", detail } } });
    expect(res.status).toBe(502);
  });

  it.each([500, 502, 503, 429, 401])("Polar validate HTTP %i -> 502 upstream", async (status) => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    const { res, body } = await lease({ validate: { status, body: { error: "x" } } });
    expect(res.status).toBe(502);
    expect(body).toEqual({ error: "upstream" });
  });

  it("validate 404 without Polar's error body (a retired Polar-Version answers {detail: \"Not Found\"}) -> 502, never 403", async () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    const { res } = await lease({ validate: { status: 404, body: { detail: "Not Found" } } });
    expect(res.status).toBe(502);
  });

  it("validate 404 with an error other than ResourceNotFound -> 502", async () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    const { res } = await lease({ validate: { status: 404, body: { error: "SomethingElse", detail: "x" } } });
    expect(res.status).toBe(502);
  });

  it("benefit-grants failure -> 502", async () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    const { res } = await lease({ grantsStatus: 500 });
    expect(res.status).toBe(502);
  });

  it("subscription failure -> 502", async () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    const { res } = await lease({ grants: [{ subscription_id: "a" }], subscriptions: { a: { status: 503 } as never } });
    expect(res.status).toBe(502);
  });

  it("network failure -> 502", async () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    vi.stubGlobal("fetch", async () => {
      throw new TypeError("fetch failed");
    });
    const res = await handle(leaseRequest({ key: "KURKIK-CLI-1" }), makeEnv(keys.signingKey), NOW);
    expect(res.status).toBe(502);
  });

  it("missing secret -> 500 internal", async () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    mockPolar({});
    const res = await handle(leaseRequest({ key: "KURKIK-CLI-1" }), makeEnv(keys.signingKey, { POLAR_READ_TOKEN: "" }), NOW);
    expect(res.status).toBe(500);
  });

  it("errors log nothing about the key or the customer", async () => {
    const log = vi.spyOn(console, "error").mockImplementation(() => {});
    await lease({ validate: { status: 500, body: { error: "x" } } }, "KURKIK-CLI-SECRETKEY");
    expect(JSON.stringify(log.mock.calls)).not.toContain("SECRETKEY");
  });

  it("GET /v1/lease -> 405; unknown path -> 404", async () => {
    const env = makeEnv(keys.signingKey);
    expect((await handle(new Request("https://license.test/v1/lease"), env, NOW)).status).toBe(405);
    expect((await handle(new Request("https://license.test/nope"), env, NOW)).status).toBe(404);
  });

  it("GET /healthz", async () => {
    const res = await handle(new Request("https://license.test/healthz"), makeEnv(keys.signingKey, { ENV: "production" }), NOW);
    expect(res.status).toBe(200);
    expect(await res.json()).toEqual({ ok: true, env: "production", kid: "test-kid" });
  });

  it("GET /healthz is 503 when SIGNING_KEY is not the key of PUBLIC_KEYS[KID], and the lease is refused", async () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    const other = await keypair();
    const env = makeEnv(keys.signingKey, { PUBLIC_KEYS: { "test-kid": other.publicKeyB64url } });
    const res = await handle(new Request("https://license.test/healthz"), env, NOW);
    expect(res.status).toBe(503);
    expect(await res.json()).toEqual({ ok: false, env: "sandbox", problem: "signing_key_mismatch" });
    mockPolar({ grants: [{ subscription_id: null }] });
    expect((await handle(leaseRequest({ key: "KURKIK-CLI-1" }), env, NOW)).status).toBe(500);
  });

  it("GET /healthz is 503 when settings are missing, without saying which", async () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    const res = await handle(new Request("https://license.test/healthz"), { LICENSE_ENV: "sandbox" }, NOW);
    expect(res.status).toBe(503);
    expect(await res.json()).toEqual({ ok: false, env: "sandbox", problem: "misconfigured" });
  });
});

describe("lease format ", () => {
  it("header, payload and a signature that verifies with the public key", async () => {
    const { body } = await lease(oneSub(sub({})), "KURKIK-REVIEW-0F1E2D3C");
    const { header, payload } = decode(body.lease!);
    expect(header).toEqual({ alg: "EdDSA", typ: "kurkik-lease+jwt", kid: "test-kid" });
    expect(payload).toEqual({
      v: 1,
      env: "sandbox",
      lic: "lk-1",
      products: ["review"],
      holder: { name: "Jane D.", email_masked: "j•••@example.com" },
      basis: "renewing",
      iat: NOW,
      exp: NOW + TTL,
    });
    expect(await verify(body.lease!, keys.publicKeyB64url)).toBe(true);
  });

  it("the signature does not verify with another key, nor after tampering", async () => {
    const { body } = await lease(oneSub(sub({})));
    const other = await keypair();
    expect(await verify(body.lease!, other.publicKeyB64url)).toBe(false);
    const [h, p, s] = body.lease!.split(".");
    const forged = base64url(new TextEncoder().encode(JSON.stringify({ ...decode(body.lease!).payload, exp: NOW + 999 * DAY })));
    expect(await verify(`${h}.${forged}.${s}`, keys.publicKeyB64url)).toBe(false);
    expect(p).not.toBe(forged);
  });

  it("the key itself never appears in the lease", async () => {
    const { body } = await lease(oneSub(sub({})), "KURKIK-REVIEW-SECRETKEY");
    expect(JSON.stringify(decode(body.lease!))).not.toContain("SECRETKEY");
  });

  it("holder.name omitted when Polar has no name; email_masked omitted when no email", async () => {
    const { payload } = await lease({ grants: [{ subscription_id: null }], customer: { name: null, email: null } });
    expect(payload!.holder).toEqual({});
  });

  it("the response is not cacheable", async () => {
    const { res } = await lease(oneSub(sub({})));
    expect(res.headers.get("Cache-Control")).toBe("no-store");
  });
});

describe("email masking", () => {
  it.each([
    ["jane@example.com", "j•••@example.com"],
    ["p@gmail.com", "p•••@gmail.com"],
    ["Anna.Smith+tag@mail.example.co.uk", "A•••@mail.example.co.uk"],
    ["élodie@example.fr", "é•••@example.fr"],
    ["😀x@example.com", "😀•••@example.com"],
  ])("%s -> %s", (email, masked) => {
    expect(maskEmail(email)).toBe(masked);
  });

  it.each([null, undefined, "", "no-at-sign", "@example.com", "user@"])("%s -> null", (email) => {
    expect(maskEmail(email as string | null | undefined)).toBeNull();
  });
});
