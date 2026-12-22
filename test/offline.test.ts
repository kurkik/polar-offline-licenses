import { afterEach, beforeAll, describe, expect, it, vi } from "vitest";
import { config as healthzConfig } from "../netlify/functions/healthz.mts";
import { config as infoConfig } from "../netlify/functions/info.mts";
import leaseFunction, { config as leaseConfig } from "../netlify/functions/lease.mts";
import { loadConfig } from "../src/config";
import { handle } from "../src/index";
import { DAY, NOW, decode, iso, keypair, leaseRequest, makeEnv, mockPolar, sub, type PolarWorld } from "./helpers";

let keys: Awaited<ReturnType<typeof keypair>>;
beforeAll(async () => {
  keys = await keypair();
});
afterEach(() => {
  vi.unstubAllGlobals();
  vi.unstubAllEnvs();
});

const oneSub = (s: ReturnType<typeof sub>): PolarWorld => ({ grants: [{ subscription_id: s.id }], subscriptions: { [s.id]: s } });

async function offline(world: PolarWorld, key = "KURKIK-CLI-0F1E2D3C", extra = {}) {
  const seen = mockPolar(world);
  const res = await handle(leaseRequest({ key, offline: true }), makeEnv(keys.signingKey, extra), NOW);
  const body = (await res.json()) as { lease?: string; expires_at?: string; error?: string };
  return { res, body, seen, payload: body.lease ? decode(body.lease).payload : undefined };
}

describe("offline keys: 15 days monthly, 90 days yearly, never past the paid-through date", () => {
  it("yearly renewing, period ending in 200 days: now + 90 days", async () => {
    const { payload, body } = await offline(oneSub(sub({ recurring_interval: "year", current_period_end: iso(NOW + 200 * DAY) })));
    expect(payload).toMatchObject({ exp: NOW + 90 * DAY, basis: "renewing" });
    expect(body.expires_at).toBe(iso(NOW + 90 * DAY).replace(".000Z", "Z"));
  });

  it("yearly renewing, period ending in 40 days: the period end", async () => {
    const { payload } = await offline(oneSub(sub({ recurring_interval: "year", current_period_end: iso(NOW + 40 * DAY) })));
    expect(payload).toMatchObject({ exp: NOW + 40 * DAY, basis: "renewing" });
  });

  it("yearly renewing, renewal in 3 days: never shorter than the regular 15 days", async () => {
    const { payload } = await offline(oneSub(sub({ recurring_interval: "year", current_period_end: iso(NOW + 3 * DAY) })));
    expect(payload).toMatchObject({ exp: NOW + 15 * DAY, basis: "renewing" });
  });

  it("yearly, cancelled at period end in 60 days: the period end", async () => {
    const s = sub({ recurring_interval: "year", cancel_at_period_end: true, current_period_end: iso(NOW + 60 * DAY) });
    const { payload } = await offline(oneSub(s));
    expect(payload).toMatchObject({ exp: NOW + 60 * DAY, basis: "period_end" });
  });

  it("yearly, ends_at in 120 days: capped at 90 days", async () => {
    const s = sub({ recurring_interval: "year", ends_at: iso(NOW + 120 * DAY), current_period_end: iso(NOW + 300 * DAY) });
    const { payload } = await offline(oneSub(s));
    expect(payload).toMatchObject({ exp: NOW + 90 * DAY, basis: "period_end" });
  });

  it("yearly, ending in 5 days: the end, as the regular lease", async () => {
    const s = sub({ recurring_interval: "year", cancel_at_period_end: true, current_period_end: iso(NOW + 5 * DAY) });
    const { payload } = await offline(oneSub(s));
    expect(payload).toMatchObject({ exp: NOW + 5 * DAY, basis: "period_end" });
  });

  it("monthly renewing: 15 days", async () => {
    const { payload } = await offline(oneSub(sub({ recurring_interval: "month", current_period_end: iso(NOW + 25 * DAY) })));
    expect(payload).toMatchObject({ exp: NOW + 15 * DAY, basis: "renewing" });
  });

  it("monthly, cancelled, ending in 9 days: 9 days", async () => {
    const s = sub({ recurring_interval: "month", cancel_at_period_end: true, current_period_end: iso(NOW + 9 * DAY) });
    const { payload } = await offline(oneSub(s));
    expect(payload).toMatchObject({ exp: NOW + 9 * DAY, basis: "period_end" });
  });

  it("trialing (yearly price): at most 15 days, up to the trial end", async () => {
    const s = sub({ status: "trialing", recurring_interval: "year", trial_end: iso(NOW + 14 * DAY), current_period_end: iso(NOW + 14 * DAY) });
    const { payload } = await offline(oneSub(s));
    expect(payload).toMatchObject({ exp: NOW + 14 * DAY, basis: "trial" });
  });

  it("past due (yearly): 3 days", async () => {
    const { payload } = await offline(oneSub(sub({ status: "past_due", recurring_interval: "year" })));
    expect(payload).toMatchObject({ exp: NOW + 3 * DAY, basis: "past_due" });
  });

  it("manual grant: 15 days", async () => {
    const { payload } = await offline({ grants: [{ subscription_id: null }] });
    expect(payload).toMatchObject({ exp: NOW + 15 * DAY, basis: "manual" });
  });

  it("caps come from configuration", async () => {
    const s = sub({ recurring_interval: "year", current_period_end: iso(NOW + 300 * DAY) });
    const { payload } = await offline(oneSub(s), undefined, { OFFLINE_TTL_YEARLY: "30d" });
    expect(payload!.exp).toBe(NOW + 30 * DAY);
  });

  it("without offline, a yearly subscription keeps the regular 15 days", async () => {
    mockPolar(oneSub(sub({ recurring_interval: "year", current_period_end: iso(NOW + 200 * DAY) })));
    const res = await handle(leaseRequest({ key: "KURKIK-CLI-1" }), makeEnv(keys.signingKey), NOW);
    const { lease } = (await res.json()) as { lease: string };
    expect(decode(lease).payload.exp).toBe(NOW + 15 * DAY);
  });

  it("offline false behaves as no offline", async () => {
    mockPolar(oneSub(sub({ recurring_interval: "year", current_period_end: iso(NOW + 200 * DAY) })));
    const res = await handle(leaseRequest({ key: "KURKIK-CLI-1", offline: false }), makeEnv(keys.signingKey), NOW);
    const { lease } = (await res.json()) as { lease: string };
    expect(decode(lease).payload.exp).toBe(NOW + 15 * DAY);
  });

  it.each([["KURKIK-ALL-1", "all"], ["KURKIK-REVIEW-1", "review"], ["KURKIK-CLI-1", "cli"]])("issued for %s", async (key, product) => {
    const { payload } = await offline({ grants: [{ subscription_id: null }] }, key);
    expect(payload!.products).toEqual([product]);
  });

  it("an ASYNCAPI (plugin) key gets no offline key: 400 unknown_prefix, Polar not asked", async () => {
    const { res, body, seen } = await offline({ grants: [{ subscription_id: null }] }, "ASYNCAPI-1");
    expect(res.status).toBe(400);
    expect(body).toEqual({ error: "unknown_prefix" });
    expect(seen).toHaveLength(0);
  });

  it("an ASYNCAPI key still gets a regular lease", async () => {
    mockPolar({ grants: [{ subscription_id: null }] });
    const res = await handle(leaseRequest({ key: "ASYNCAPI-1" }), makeEnv(keys.signingKey), NOW);
    expect(res.status).toBe(200);
  });
});

describe("Netlify functions", () => {
  it("lease: POST /v1/lease, rate-limited to 20 a minute per IP", () => {
    expect(leaseConfig).toMatchObject({
      path: "/v1/lease",
      method: ["POST"],
      rateLimit: { windowLimit: 20, windowSize: 60, aggregateBy: ["ip", "domain"] },
    });
  });

  it("healthz: GET /healthz", () => {
    expect(healthzConfig).toMatchObject({ path: "/healthz" });
  });

  it("settings come from licensing.config.json by LICENSE_ENV; only the secrets are site variables", () => {
    const sandbox = loadConfig({ LICENSE_ENV: "sandbox", POLAR_READ_TOKEN: "t", SIGNING_KEY: "k" });
    expect(sandbox).toMatchObject({ env: "sandbox", polarApi: "https://sandbox-api.polar.sh", kid: "sandbox-2027-01", leaseTtl: 15 * DAY, offlineYearlyTtl: 90 * DAY });
    expect(sandbox.publicKeys).toEqual({ "sandbox-2027-01": "tllk55xPXXQ1YKkvanv3amRvvKWEhlonClEams_hTkQ" });
    expect(sandbox.products.find(([p]) => p === "KURKIK-CLI")![1].benefit_id).toBe("697fe6fa-eb53-405a-9ee1-31986819c621");
    // A KID that PUBLIC_KEYS doesn't have refuses to load.
    expect(() => loadConfig({ LICENSE_ENV: "production", KID: "production-missing", POLAR_READ_TOKEN: "t", SIGNING_KEY: "k" })).toThrow(/PUBLIC_KEYS/);
    const production = loadConfig({ LICENSE_ENV: "production", POLAR_READ_TOKEN: "t", SIGNING_KEY: "k" });
    expect(production).toMatchObject({ env: "production", polarApi: "https://api.polar.sh", kid: "production-2027-01" });
    expect(production.publicKeys).toEqual({ "production-2027-01": "n1IA3RiN2XwxiijDh3tNDcQbJQ4Zy_OEQxGPg-4vBrc" });
    expect([...production.offlineProducts]).toEqual(["all", "review", "cli"]);
  });

  it("info: GET /v1/info, public page settings only", async () => {
    expect(infoConfig).toMatchObject({ path: "/v1/info", method: ["GET"] });
    const res = await handle(new Request("https://license.test/v1/info"), { LICENSE_ENV: "sandbox" }, NOW);
    expect(res.status).toBe(200);
    const body = (await res.json()) as Record<string, unknown>;
    expect(body).toMatchObject({ env: "sandbox", portal_url: "https://sandbox.polar.sh/pavel-bodiachevskii-ie/portal", offline_prefixes: ["KURKIK-ALL", "KURKIK-REVIEW", "KURKIK-CLI"] });
    expect(body.page).toMatchObject({ title: "Kurkik offline keys" });
    const text = JSON.stringify(body);
    expect(body).toMatchObject({ kid: "sandbox-2027-01", public_keys: { "sandbox-2027-01": "tllk55xPXXQ1YKkvanv3amRvvKWEhlonClEams_hTkQ" } });
    for (const secretish of ["benefit_id", "POLAR_ORG_ID", "75844dcd", "polar_oat"]) expect(text).not.toContain(secretish);
  });

  it("a config without OFFLINE_PRODUCTS issues offline keys for every product", () => {
    const file = { page: { title: "t", lede: "l", file_name: "f" }, products: {}, environments: { x: { POLAR_API: "a", POLAR_ORG_ID: "o", POLAR_VERSION: "v", KID: "k", PUBLIC_KEYS: { k: "x" }, PRODUCTS: { P: { product: "p", benefit_id: "b" }, Q: { product: "q", benefit_id: "c" } } } } };
    const cfg = loadConfig({ LICENSE_ENV: "x", POLAR_READ_TOKEN: "t", SIGNING_KEY: "k" }, file);
    expect([...cfg.offlineProducts].sort()).toEqual(["p", "q"]);
    expect(cfg.leaseTyp).toBe("offline-lease+jwt");
  });

  it("unknown or missing LICENSE_ENV -> 500 internal", async () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    for (const env of [{ LICENSE_ENV: "staging" }, {}]) {
      const res = await handle(leaseRequest({ key: "KURKIK-CLI-1" }), { ...env, POLAR_READ_TOKEN: "t", SIGNING_KEY: "k" }, NOW);
      expect(res.status).toBe(500);
    }
  });

  it("the lease function reads process.env", async () => {
    vi.stubEnv("LICENSE_ENV", "sandbox");
    vi.stubEnv("POLAR_API", "https://polar.test");
    vi.stubEnv("POLAR_READ_TOKEN", "polar_oat_test");
    vi.stubEnv("SIGNING_KEY", keys.signingKey);
    vi.stubEnv("PUBLIC_KEYS", JSON.stringify({ "sandbox-2027-01": keys.publicKeyB64url }));
    mockPolar({ grants: [{ subscription_id: null }] });
    const res = await leaseFunction(leaseRequest({ key: "KURKIK-CLI-1", offline: true }));
    expect(res.status).toBe(200);
    const { lease } = (await res.json()) as { lease: string };
    expect(decode(lease).header.kid).toBe("sandbox-2027-01");
  });
});
