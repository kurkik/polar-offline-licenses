/**
 * Integration tests against a deployed sandbox server (sdk/TESTING.md). Run with `npm run test:integration` after
 * loading the keys: `set -a; . ~/.config/polar-offline-licenses/sandbox-it.env; set +a`. A test whose key is missing
 * is skipped, never failed. The suite makes at most 11 requests; the server allows 20 a minute.
 */
import { afterAll, describe, expect, it } from "vitest";
import { Deployments, LeaseClient, Verifier, holderText, type FetchLike } from "../src/index.js";
import { LeaseCache, Licensing, MemoryKeyStore, type LicensingConfig } from "../src/node/index.js";
import { tempDir } from "./helpers.js";

const env = process.env;
// Defaults: the built-in sandbox deployment. Set POL_IT_* only to test another deployment.
const SANDBOX = Deployments.get("sandbox");
const SERVER_URL = env.POL_IT_SERVER_URL || SANDBOX.serverUrl;
const ENV = env.POL_IT_ENV || SANDBOX.env;
const PUBLIC_KEYS: Readonly<Record<string, string>> = env.POL_IT_PUBLIC_KEYS
  ? Object.fromEntries(
      env.POL_IT_PUBLIC_KEYS.split(",").map((pair) => {
        const at = pair.indexOf(":");
        return [pair.slice(0, at).trim(), pair.slice(at + 1).trim()];
      }),
    )
  : SANDBOX.publicKeys;
const ACCEPTED = (env.POL_IT_ACCEPTED || "all,review").split(",").map((p) => p.trim());
const key = (name: string) => env[`POL_IT_KEY_${name}`]?.trim() || undefined;

const DAY = 86_400;
const MASKED_EMAIL = /^\S•••@\S+\.\S+$/;

let requests = 0;
const counting: FetchLike = async (url, init) => {
  requests++;
  return fetch(url, init);
};
const offlineOnly: FetchLike = async () => {
  throw new Error("the network is blocked in this test");
};

const client = new LeaseClient({ serverUrl: SERVER_URL, fetch: counting, timeoutMs: 20_000 });
const verifier = new Verifier({ publicKeys: PUBLIC_KEYS, env: ENV, acceptedProducts: ACCEPTED });

async function licensing(overrides: Partial<LicensingConfig>): Promise<Licensing> {
  return new Licensing({
    publicKeys: PUBLIC_KEYS,
    env: ENV,
    acceptedProducts: ACCEPTED,
    serverUrl: SERVER_URL,
    namespace: "it",
    cacheDir: await tempDir(),
    variables: {},
    fetch: counting,
    firstFetchTimeoutMs: 20_000,
    renewTimeoutMs: 20_000,
    ...overrides,
  });
}

/** Shared between tests: the active key's offline key and online lease. */
let activeOffline: string | undefined;
let activeOnline: string | undefined;

afterAll(() => {
  console.info(`integration suite: ${requests} requests to ${SERVER_URL}`);
  expect(requests).toBeLessThanOrEqual(12);
});

describe("no license", () => {
  it("a made-up key with a known prefix: 403, nothing stored, refused", async () => {
    const store = new MemoryKeyStore();
    const l = await licensing({ keyStore: store });
    const result = await l.set("KURKIK-REVIEW-00000000-0000-4000-8000-000000000000");
    expect(result).toMatchObject({ stored: false, kind: "license_key", reason: "no_access" });
    expect(await store.read()).toEqual([]);
    expect(await l.check()).toEqual({ licensed: false, skipped: [] });
  });

  it("a key with an unknown prefix: 400 unknown_prefix", async () => {
    expect(await client.requestLease("NOPE-1")).toEqual({ kind: "rejected", status: 400, error: "unknown_prefix" });
  });
});

describe.skipIf(!key("ACTIVE"))("license active, offline key active", () => {
  it("an online lease is issued, cached and passes the check", async () => {
    const l = await licensing({ licenseKeyEnv: ["IT_KEY"], variables: { IT_KEY: key("ACTIVE") } });
    const status = await l.check();
    expect(status).toMatchObject({ licensed: true, kind: "license_key" });
    if (!status.licensed) return;
    expect(status.lease.holder.emailMasked).toMatch(MASKED_EMAIL);
    expect(status.holderText).toBe(holderText(status.lease.holder));
    expect((await l.describeCache(key("ACTIVE") as string)).lastResult).toBe("issued");
    activeOnline = status.token;
  });

  it("an offline key is issued and passes the check", async () => {
    const answer = await client.requestLease(key("ACTIVE") as string, true);
    expect(answer.kind).toBe("issued");
    if (answer.kind !== "issued") return;
    const result = await verifier.verify(answer.lease);
    expect(result.valid).toBe(true);
    activeOffline = answer.lease;
  });

  it("the offline key passes again with the network blocked", async () => {
    const l = await licensing({ fetch: offlineOnly, leaseEnv: ["IT_LEASE"], variables: { IT_LEASE: activeOffline } });
    expect(await l.check()).toMatchObject({ licensed: true, kind: "offline_key", source: { type: "lease_env" } });
  });
});

describe.skipIf(!key("ACTIVE"))("offline key must be renewed", () => {
  const at = (seconds: number) => ({ now: () => seconds * 1000 });

  it("at exp + 1 s: expired, with the date to tell the user", async () => {
    const exp = decodeExp(activeOffline as string);
    const l = await licensing({ fetch: offlineOnly, clock: at(exp + 1), leaseEnv: ["IT_LEASE"], variables: { IT_LEASE: activeOffline } });
    const status = await l.check();
    expect(status).toMatchObject({ licensed: false, skipped: [{ kind: "offline_key", reason: "expired", lease: { exp } }] });
  });

  it("3 days before exp: valid, ends soon", async () => {
    const exp = decodeExp(activeOffline as string);
    const l = await licensing({ fetch: offlineOnly, clock: at(exp - 3 * DAY), leaseEnv: ["IT_LEASE"], variables: { IT_LEASE: activeOffline } });
    expect(await l.check()).toMatchObject({ licensed: true, endsSoon: true });
  });

  it("with last_seen a day ahead: clock_set_back", async () => {
    const now = Math.floor(Date.now() / 1000);
    expect(await verifier.verify(activeOffline as string, now, now + DAY)).toMatchObject({ valid: false, reason: "clock_set_back" });
  });

  it("asking the server again gives a new valid key", async () => {
    const answer = await client.requestLease(key("ACTIVE") as string, true);
    expect(answer.kind).toBe("issued");
    if (answer.kind === "issued") expect((await verifier.verify(answer.lease)).valid).toBe(true);
  });
});

describe("license ended", () => {
  for (const name of ["ENDED", "REVOKED"]) {
    it.skipIf(!key(name) || !key("ACTIVE"))(`${name}: 403 at the renewal deletes the cached lease`, async () => {
      const k = key(name) as string;
      const l = await licensing({ licenseKeyEnv: ["IT_KEY"], variables: { IT_KEY: k } });
      // A valid lease cached under this key, due for renewal.
      await new LeaseCache(l.cacheDir, "it").write(k, { lease: activeOnline as string, renewalAttemptedAt: 0, lastResult: "issued" });
      expect((await l.check()).licensed).toBe(true); // no wait: the cached lease is used
      expect(await l.awaitIdle(20_000)).toBe(true);
      const cache = await l.describeCache(k);
      expect(cache).toMatchObject({ exists: true, lastResult: "no_access" });
      expect(cache.result).toBeUndefined();
      // The offline key issued before keeps passing until its exp (the accepted risk).
      expect((await verifier.verify(activeOffline as string)).valid).toBe(true);
    });
  }
});

describe("settings", () => {
  it.skipIf(!key("CLI_ONLY"))("CLI_ONLY: issued for cli, rejected locally with no_accepted_product", async () => {
    const answer = await client.requestLease(key("CLI_ONLY") as string);
    expect(answer.kind).toBe("issued");
    if (answer.kind !== "issued") return;
    const strict = new Verifier({ publicKeys: PUBLIC_KEYS, env: ENV, acceptedProducts: ["all", "review"] });
    expect(await strict.verify(answer.lease)).toMatchObject({ valid: false, reason: "no_accepted_product", lease: { products: ["cli"] } });
  });

  it.skipIf(!key("ASYNCAPI"))("ASYNCAPI: online lease issued; offline request 400 unknown_prefix", async () => {
    const online = await client.requestLease(key("ASYNCAPI") as string);
    expect(online.kind).toBe("issued");
    if (online.kind === "issued") {
      const any = new Verifier({ publicKeys: PUBLIC_KEYS, env: ENV, acceptedProducts: ["asyncapi"] });
      expect((await any.verify(online.lease)).valid).toBe(true);
    }
    expect(await client.requestLease(key("ASYNCAPI") as string, true)).toEqual({ kind: "rejected", status: 400, error: "unknown_prefix" });
  });

  it.skipIf(!key("TRIAL"))("TRIAL: basis trial", async () => {
    const answer = await client.requestLease(key("TRIAL") as string);
    expect(answer.kind).toBe("issued");
    if (answer.kind !== "issued") return;
    const result = await verifier.verify(answer.lease);
    expect(result).toMatchObject({ valid: true, lease: { basis: "trial" } });
    // The trial lasts 14 days at most.
    if (result.valid) expect(result.lease.exp).toBeLessThanOrEqual(result.lease.iat + 14 * DAY);
  });
});

function decodeExp(token: string): number {
  const payload = JSON.parse(Buffer.from(token.split(".")[1] as string, "base64url").toString("utf8"));
  return payload.exp as number;
}
