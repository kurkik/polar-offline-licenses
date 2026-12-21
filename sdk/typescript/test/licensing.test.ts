/** Licensing (polar-offline-licenses/node) with a fake server, a temporary cache directory and a test clock. */
import { readFile, readdir, stat, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { afterEach, beforeAll, beforeEach, describe, expect, it } from "vitest";
import {
  FileKeyStore,
  LastSeen,
  LeaseCache,
  Licensing,
  MemoryKeyStore,
  defaultStateDir,
  type LicensingConfig,
} from "../src/node/index.js";
import { DAY, FakeServer, NOW, TestClock, makeSigner, refusedUrl, tempDir, type Signer } from "./helpers.js";

const KEY = "TEST-ALL-0000-1111";
const KEY2 = "TEST-ALL-2222-3333";

let signer: Signer;
let server: FakeServer;
let dir: string;
let clock: TestClock;

beforeAll(async () => {
  signer = await makeSigner("unit-1");
});
beforeEach(async () => {
  server = await FakeServer.start();
  dir = await tempDir();
  clock = new TestClock();
});
afterEach(() => server.close());

function licensing(overrides: Partial<LicensingConfig> = {}): Licensing {
  return new Licensing({
    publicKeys: { [signer.kid]: signer.publicKey },
    env: "test",
    acceptedProducts: ["all", "review"],
    serverUrl: server.url,
    namespace: "unit",
    cacheDir: dir,
    clock,
    variables: {},
    firstFetchTimeoutMs: 500,
    renewTimeoutMs: 500,
    ...overrides,
  });
}

/** A fresh lease from the fake server, issued at the clock's time. */
const issue = () => async () => ({
  status: 200,
  json: { lease: await signer.sign({ iat: clock.seconds, exp: clock.seconds + 15 * DAY }) },
});

async function file(key: string) {
  try {
    return JSON.parse(await readFile(new LeaseCache(dir, "unit").path(key), "utf8"));
  } catch {
    return undefined;
  }
}

async function seedCache(key: string, entry: Record<string, unknown>) {
  await writeFile(new LeaseCache(dir, "unit").path(key), JSON.stringify({ format: 1, ...entry }));
}

describe("source order", () => {
  it("tries offline keys, lease files, license keys, then the key store", async () => {
    const offline = await signer.sign({ products: ["all"], lic: "env" });
    const fromFile = await signer.sign({ lic: "file" });
    const path = join(dir, "offline.key");
    await writeFile(path, `${fromFile}\n`);
    server.reply(issue());

    const variables: Record<string, string> = {
      P_LEASE: offline,
      SHARED_LEASE: await signer.sign({ lic: "shared" }),
      P_LEASE_FILE: path,
      P_KEY: KEY,
    };
    const config = {
      leaseEnv: ["P_LEASE", "SHARED_LEASE"],
      leaseFileEnv: ["P_LEASE_FILE"],
      licenseKeyEnv: ["P_KEY"],
      keyStore: new MemoryKeyStore([KEY2]),
    };
    const check = async () => licensing({ ...config, variables }).check();

    expect(await check()).toMatchObject({ licensed: true, source: { type: "lease_env", name: "P_LEASE" }, lease: { lic: "env" } });
    delete variables.P_LEASE;
    expect(await check()).toMatchObject({ source: { type: "lease_env", name: "SHARED_LEASE" }, lease: { lic: "shared" } });
    delete variables.SHARED_LEASE;
    expect(await check()).toMatchObject({ source: { type: "lease_file_env", name: "P_LEASE_FILE", path }, lease: { lic: "file" } });
    delete variables.P_LEASE_FILE;
    expect(await check()).toMatchObject({ source: { type: "license_key_env", name: "P_KEY" }, kind: "license_key" });
    delete variables.P_KEY;
    expect(await check()).toMatchObject({ source: { type: "key_store", index: 0 }, kind: "license_key" });
    expect(server.requests.map((r) => (r.body as { key: string }).key)).toEqual([KEY, KEY2]);
  });

  it("a product-specific variable wins over the shared one", async () => {
    const l = licensing({
      leaseEnv: ["PRODUCT_LEASE", "SHARED_LEASE"],
      variables: { SHARED_LEASE: await signer.sign({ lic: "shared" }), PRODUCT_LEASE: await signer.sign({ lic: "product" }) },
    });
    expect(await l.check()).toMatchObject({ licensed: true, lease: { lic: "product" } });
  });

  it("skips an invalid offline key, says why, and falls through to the next source", async () => {
    const l = licensing({
      leaseEnv: ["A", "B"],
      leaseFileEnv: ["F"],
      variables: { A: await signer.sign({ exp: NOW - 1 }), F: join(dir, "missing"), B: await signer.sign({ lic: "good" }) },
    });
    const status = await l.check();
    expect(status).toMatchObject({ licensed: true, source: { name: "B" }, lease: { lic: "good" } });
    expect(status.skipped).toEqual([
      expect.objectContaining({ source: { type: "lease_env", name: "A" }, kind: "offline_key", reason: "expired", lease: expect.objectContaining({ exp: NOW - 1 }) }),
    ]);
  });

  it("an unreadable lease file is skipped", async () => {
    const l = licensing({ leaseFileEnv: ["F"], variables: { F: join(dir, "missing") } });
    expect(await l.check()).toEqual({
      licensed: false,
      skipped: [{ source: { type: "lease_file_env", name: "F", path: join(dir, "missing") }, kind: "offline_key", reason: "unreadable" }],
    });
  });

  it("empty variables are ignored; no key at all is unlicensed with nothing skipped", async () => {
    expect(await licensing({ leaseEnv: ["A"], licenseKeyEnv: ["K"], variables: { A: "  ", K: "" } }).check()).toEqual({ licensed: false, skipped: [] });
    expect(server.requests).toHaveLength(0);
  });

  it("a stored offline key is checked like one from a variable", async () => {
    const l = licensing({ keyStore: new MemoryKeyStore([await signer.sign()]) });
    expect(await l.check()).toMatchObject({ licensed: true, kind: "offline_key", source: { type: "key_store", index: 0 } });
  });
});

describe("offline keys", () => {
  it("never use the network", async () => {
    const l = licensing({ serverUrl: await refusedUrl(), leaseEnv: ["L"], variables: { L: await signer.sign({ exp: NOW - 1 }) } });
    expect(await l.check()).toMatchObject({ licensed: false, skipped: [{ reason: "expired" }] });
    expect(await readdir(dir)).toEqual([]);
  });

  it("report ending soon within ENDING_SOON of exp", async () => {
    const token = await signer.sign({ exp: NOW + 3 * DAY });
    const l = licensing({ leaseEnv: ["L"], variables: { L: token } });
    expect(await l.check()).toMatchObject({ licensed: true, endsSoon: true, holderText: "Jane D. (j•••@example.com)" });
    clock.seconds = NOW - 1;
    expect(await l.check()).toMatchObject({ licensed: true, endsSoon: false });
  });

  it("are refused when the clock was set back below last-seen", async () => {
    await new LastSeen(dir, "unit").record(NOW + DAY);
    const l = licensing({ leaseEnv: ["L"], variables: { L: await signer.sign() } });
    expect(await l.check()).toMatchObject({ licensed: false, skipped: [{ reason: "clock_set_back" }] });
  });
});

describe("last-seen", () => {
  it("is recorded after a passing check, at most hourly, never backwards", async () => {
    const l = licensing({ leaseEnv: ["L"], variables: { L: await signer.sign() } });
    const lastSeen = new LastSeen(dir, "unit");
    await l.check();
    expect(await readFile(lastSeen.path, "utf8")).toBe(`${NOW}\n`);
    clock.advance(3599);
    await l.check();
    expect(await lastSeen.read()).toBe(NOW);
    clock.advance(1);
    await l.check();
    expect(await lastSeen.read()).toBe(NOW + 3600);
    clock.seconds = NOW + 3600 - 200; // within CLOCK_SKEW: still passes, not written back
    expect((await l.check()).licensed).toBe(true);
    expect(await lastSeen.read()).toBe(NOW + 3600);
  });

  it("is not recorded when the check fails", async () => {
    const l = licensing({ leaseEnv: ["L"], variables: { L: await signer.sign({ exp: NOW }) } });
    await l.check();
    expect(await new LastSeen(dir, "unit").read()).toBeNull();
  });
});

describe("license keys", () => {
  it("without a lease: asks the server, caches the lease, records the attempt", async () => {
    server.reply(issue());
    const l = licensing({ licenseKeyEnv: ["K"], variables: { K: `  ${KEY}\n` } });
    const status = await l.check();
    expect(status).toMatchObject({ licensed: true, kind: "license_key", endsSoon: false });
    expect(server.requests[0]?.body).toEqual({ key: KEY });
    expect(await file(KEY)).toEqual({ format: 1, lease: status.licensed && status.token, renewal_attempted_at: NOW, last_result: "issued" });
    expect(l.cacheFile(KEY)).toBe(join(dir, `lease-unit-${new LeaseCache(dir, "unit").sha256Hex(KEY)}.json`));
  });

  it("with a valid lease: no request, and no wait even when the server hangs", async () => {
    server.reply("timeout");
    await seedCache(KEY, { lease: await signer.sign(), renewal_attempted_at: NOW - 60, last_result: "issued" });
    const l = licensing({ licenseKeyEnv: ["K"], variables: { K: KEY }, firstFetchTimeoutMs: 5000 });
    const started = Date.now();
    expect((await l.check()).licensed).toBe(true);
    expect(Date.now() - started).toBeLessThan(1000);
    expect(server.requests).toHaveLength(0);
  });

  it("renews in the background once RENEW_INTERVAL has passed, recording the attempt first", async () => {
    server.reply("timeout");
    await seedCache(KEY, { lease: await signer.sign(), renewal_attempted_at: NOW - DAY, last_result: "issued" });
    const l = licensing({ licenseKeyEnv: ["K"], variables: { K: KEY }, renewTimeoutMs: 5000 });
    const started = Date.now();
    expect((await l.check()).licensed).toBe(true);
    expect(Date.now() - started).toBeLessThan(1000);
    expect(l.busy).toBe(true);
    expect((await file(KEY)).renewal_attempted_at).toBe(NOW); // written before the server answered
    expect(await l.awaitIdle(100)).toBe(false);
    await server.close();
    expect(await l.awaitIdle(5000)).toBe(true);
    expect(await file(KEY)).toMatchObject({ renewal_attempted_at: NOW, last_result: "unavailable" });
  });

  it("at most one renewal per RENEW_INTERVAL, even when it fails", async () => {
    server.reply({ status: 500, json: { error: "internal" } });
    const lease = await signer.sign({ exp: NOW + 15 * DAY });
    await seedCache(KEY, { lease, renewal_attempted_at: 0, last_result: "issued" });
    const l = licensing({ licenseKeyEnv: ["K"], variables: { K: KEY } });
    for (let i = 0; i < 5; i++) {
      expect((await l.check()).licensed).toBe(true);
      await l.awaitIdle();
      clock.advance(3600);
    }
    expect(server.requests).toHaveLength(1);
    clock.seconds = NOW + DAY;
    await l.check();
    await l.awaitIdle();
    expect(server.requests).toHaveLength(2);
    expect(await file(KEY)).toEqual({ format: 1, lease, renewal_attempted_at: NOW + DAY, last_result: "unavailable" });
  });

  it("does not renew twice at once", async () => {
    server.reply("timeout");
    await seedCache(KEY, { lease: await signer.sign(), renewal_attempted_at: 0 });
    const a = licensing({ licenseKeyEnv: ["K"], variables: { K: KEY } });
    await Promise.all([a.check(), a.check(), a.check()]);
    await a.awaitIdle(1000);
    expect(server.requests.length).toBe(1);
  });

  describe("renewal answers", () => {
    const renewWith = async (reply: Parameters<FakeServer["reply"]>[0], serverUrl?: string) => {
      server.reply(reply);
      const lease = await signer.sign({ lic: "old" });
      await seedCache(KEY, { lease, renewal_attempted_at: NOW - DAY, last_result: "issued", extra: "dropped" });
      const l = licensing({ licenseKeyEnv: ["K"], variables: { K: KEY }, ...(serverUrl ? { serverUrl } : {}) });
      expect((await l.check()).licensed).toBe(true);
      await l.awaitIdle(5000);
      return { lease, after: await file(KEY), l };
    };

    it("200 that passes the check replaces the lease", async () => {
      server.reply(async () => ({ status: 200, json: { lease: await signer.sign({ lic: "new" }) } }));
      const { after, l } = await renewWith(async () => ({ status: 200, json: { lease: await signer.sign({ lic: "new" }) } }));
      expect(after).toMatchObject({ renewal_attempted_at: NOW, last_result: "issued" });
      expect(after).not.toHaveProperty("extra");
      expect(await l.check()).toMatchObject({ licensed: true, lease: { lic: "new" } });
    });

    it("200 that fails the check keeps the lease", async () => {
      const { lease, after } = await renewWith(async () => ({ status: 200, json: { lease: await signer.sign({ env: "production" }) } }));
      expect(after).toEqual({ format: 1, lease, renewal_attempted_at: NOW, last_result: "issued" });
    });

    it("200 without a lease keeps the lease", async () => {
      const { lease, after } = await renewWith({ status: 200, json: {} });
      expect(after).toEqual({ format: 1, lease, renewal_attempted_at: NOW, last_result: "unavailable" });
    });

    it("403 deletes the lease", async () => {
      const { after, l } = await renewWith({ status: 403, json: { error: "no_access" } });
      expect(after).toEqual({ format: 1, renewal_attempted_at: NOW, last_result: "no_access" });
      // The next check has no lease: it asks again and stays unlicensed.
      expect(await l.check()).toEqual({
        licensed: false,
        skipped: [{ source: { type: "license_key_env", name: "K" }, kind: "license_key", reason: "no_access", error: "no_access" }],
      });
    });

    for (const [name, reply, result] of [
      ["400", { status: 400, json: { error: "unknown_prefix" } }, "rejected"],
      ["429", { status: 429, text: "slow down" }, "unavailable"],
      ["500", { status: 500, json: { error: "internal" } }, "unavailable"],
      ["502", { status: 502, json: { error: "upstream" } }, "unavailable"],
      ["a timeout", "timeout", "unavailable"],
    ] as const) {
      it(`${name} keeps the lease`, async () => {
        const { lease, after } = await renewWith(reply);
        expect(after).toEqual({ format: 1, lease, renewal_attempted_at: NOW, last_result: result });
      });
    }

    it("no network keeps the lease", async () => {
      const { lease, after } = await renewWith({ status: 500 }, await refusedUrl());
      expect(after).toEqual({ format: 1, lease, renewal_attempted_at: NOW, last_result: "unavailable" });
    });
  });

  it("an expired lease is renewed before the operation; 403 then deletes it", async () => {
    server.reply({ status: 403, json: { error: "no_access" } });
    const expired = await signer.sign({ exp: NOW - 1 });
    await seedCache(KEY, { lease: expired, renewal_attempted_at: NOW - 60, last_result: "issued" });
    const l = licensing({ licenseKeyEnv: ["K"], variables: { K: KEY } });
    const status = await l.check();
    expect(status).toMatchObject({ licensed: false, skipped: [{ reason: "no_access", cachedReason: "expired", lease: { exp: NOW - 1 } }] });
    expect(await file(KEY)).toEqual({ format: 1, renewal_attempted_at: NOW, last_result: "no_access" });
  });

  it("an expired lease and no network: unlicensed, the lease kept, waiting at most FIRST_FETCH_TIMEOUT", async () => {
    server.reply("timeout");
    const expired = await signer.sign({ exp: NOW - 1 });
    await seedCache(KEY, { lease: expired, renewal_attempted_at: NOW - 60, last_result: "issued" });
    const l = licensing({ licenseKeyEnv: ["K"], variables: { K: KEY }, firstFetchTimeoutMs: 200 });
    const started = Date.now();
    expect(await l.check()).toMatchObject({ licensed: false, skipped: [{ reason: "unavailable", cachedReason: "expired" }] });
    expect(Date.now() - started).toBeLessThan(2000);
    expect(await file(KEY)).toEqual({ format: 1, lease: expired, renewal_attempted_at: NOW, last_result: "unavailable" });
  });

  it("a license key with a prefix the product doesn't accept is skipped without a request", async () => {
    const l = licensing({ licenseKeyPrefixes: ["OTHER-"], licenseKeyEnv: ["K"], variables: { K: KEY } });
    expect(await l.check()).toMatchObject({ licensed: false, skipped: [{ reason: "unknown_prefix" }] });
    expect(server.requests).toHaveLength(0);
  });

  it("a lease file that isn't valid JSON is treated as absent and replaced", async () => {
    await writeFile(new LeaseCache(dir, "unit").path(KEY), "{not json");
    server.reply(issue());
    const l = licensing({ licenseKeyEnv: ["K"], variables: { K: KEY } });
    expect((await l.check()).licensed).toBe(true);
    expect(await file(KEY)).toMatchObject({ format: 1, last_result: "issued" });
  });

  it("a lease edited by hand is checked, not trusted", async () => {
    await seedCache(KEY, { lease: await signer.sign({ env: "production" }), renewal_attempted_at: NOW });
    server.reply({ status: 500 });
    const l = licensing({ licenseKeyEnv: ["K"], variables: { K: KEY } });
    expect(await l.check()).toMatchObject({ licensed: false, skipped: [{ reason: "unavailable", cachedReason: "wrong_environment" }] });
  });
});

describe("set, clear, describe", () => {
  it("stores a valid offline key without the network", async () => {
    const store = new MemoryKeyStore();
    const l = licensing({ keyStore: store, serverUrl: await refusedUrl() });
    const token = await signer.sign();
    expect(await l.set(`${token}\n`)).toMatchObject({ stored: true, kind: "offline_key", token });
    expect(await store.read()).toEqual([token]);
  });

  it("does not store an offline key that fails the check", async () => {
    const store = new MemoryKeyStore();
    const l = licensing({ keyStore: store });
    expect(await l.set(await signer.sign({ exp: NOW }))).toMatchObject({ stored: false, kind: "offline_key", reason: "expired" });
    expect(await store.read()).toEqual([]);
  });

  it("stores a license key the server grants, with its lease cached", async () => {
    server.reply(issue());
    const store = new MemoryKeyStore(["OLD"]);
    const l = licensing({ keyStore: store });
    expect(await l.set(KEY)).toMatchObject({ stored: true, kind: "license_key" });
    expect(await store.read()).toEqual([KEY]);
    expect(await file(KEY)).toMatchObject({ last_result: "issued", renewal_attempted_at: NOW });
    expect(server.requests).toHaveLength(1);
    // The next check uses the cache.
    expect((await l.check()).licensed).toBe(true);
    expect(server.requests).toHaveLength(1);
  });

  it("can add a key instead of replacing", async () => {
    server.reply(issue());
    const store = new MemoryKeyStore([KEY2]);
    await licensing({ keyStore: store }).set(KEY, { replace: false });
    expect(await store.read()).toEqual([KEY2, KEY]);
  });

  for (const [name, reply, reason] of [
    ["403", { status: 403, json: { error: "no_access" } }, "no_access"],
    ["400", { status: 400, json: { error: "unknown_prefix" } }, "rejected"],
    ["500", { status: 500, json: { error: "internal" } }, "unavailable"],
  ] as const) {
    it(`stores nothing when the server answers ${name}`, async () => {
      server.reply(reply);
      const store = new MemoryKeyStore();
      expect(await licensing({ keyStore: store }).set(KEY)).toMatchObject({ stored: false, kind: "license_key", reason });
      expect(await store.read()).toEqual([]);
      expect(await readdir(dir)).toEqual([]);
    });
  }

  it("stores nothing when the issued lease fails the check", async () => {
    server.reply(async () => ({ status: 200, json: { lease: await signer.sign({ products: ["cli"] }) } }));
    const store = new MemoryKeyStore();
    expect(await licensing({ keyStore: store }).set(KEY)).toMatchObject({ stored: false, reason: "no_accepted_product" });
    expect(await store.read()).toEqual([]);
  });

  it("refuses a license key with an unknown prefix without asking", async () => {
    const l = licensing({ keyStore: new MemoryKeyStore(), licenseKeyPrefixes: ["NOPE-"] });
    expect(await l.set(KEY)).toEqual({ stored: false, kind: "license_key", reason: "unknown_prefix" });
    expect(server.requests).toHaveLength(0);
  });

  it("needs a key store", async () => {
    await expect(licensing().set(KEY)).rejects.toThrow(/keyStore/);
  });

  it("clear removes the stored keys and their cached leases", async () => {
    server.reply(issue());
    const store = new MemoryKeyStore();
    const l = licensing({ keyStore: store });
    await l.set(KEY);
    expect(await file(KEY)).toBeDefined();
    await l.clear();
    expect(await store.read()).toEqual([]);
    expect(await file(KEY)).toBeUndefined();
  });

  it("describe lists every source without the network or changing files", async () => {
    const lease = await signer.sign();
    await seedCache(KEY, { lease, renewal_attempted_at: 0, last_result: "issued" });
    const l = licensing({
      serverUrl: await refusedUrl(),
      leaseEnv: ["L"],
      leaseFileEnv: ["F"],
      licenseKeyEnv: ["K", "K2"],
      variables: { L: await signer.sign({ exp: NOW - 5 }), F: join(dir, "missing"), K: KEY, K2: KEY2 },
    });
    const before = await file(KEY);
    const d = await l.describe();
    expect(d).toMatchObject({ cacheDir: dir, lastSeenPath: join(dir, "last-seen-unit"), lastSeen: null });
    expect(d.sources).toEqual([
      expect.objectContaining({ kind: "offline_key", result: expect.objectContaining({ valid: false, reason: "expired" }) }),
      expect.objectContaining({ kind: "offline_key", unreadable: true }),
      expect.objectContaining({
        kind: "license_key",
        cache: expect.objectContaining({ path: l.cacheFile(KEY), exists: true, renewalAttemptedAt: 0, lastResult: "issued" }),
        result: expect.objectContaining({ valid: true }),
      }),
      expect.objectContaining({ kind: "license_key", cache: { path: l.cacheFile(KEY2), exists: false } }),
    ]);
    expect(await file(KEY)).toEqual(before);
  });
});

describe("cache files", () => {
  it("are written atomically, readable by the user only, with no temporary files left", async () => {
    const cache = new LeaseCache(join(dir, "nested"), "unit");
    await cache.write(KEY, { lease: "a.b.c", renewalAttemptedAt: 1, lastResult: "issued" });
    await cache.write(KEY, { lease: "d.e.f", renewalAttemptedAt: 2, lastResult: "issued" });
    expect(await readdir(join(dir, "nested"))).toEqual([cache.fileName(KEY)]);
    if (process.platform !== "win32") expect((await stat(cache.path(KEY))).mode & 0o777).toBe(0o600);
    expect(await cache.read(KEY)).toEqual({ lease: "d.e.f", renewalAttemptedAt: 2, lastResult: "issued" });
  });

  it("ignore unknown fields and fields of the wrong type; another format reads as absent", async () => {
    const cache = new LeaseCache(dir, "unit");
    await seedCache(KEY, { lease: 5, renewal_attempted_at: "x", last_result: "weird", other: 1 });
    expect(await cache.read(KEY)).toEqual({ renewalAttemptedAt: 0 });
    await writeFile(cache.path(KEY), JSON.stringify({ format: 2, lease: "a.b.c" }));
    expect(await cache.read(KEY)).toBeUndefined();
    await writeFile(cache.path(KEY), "[]");
    expect(await cache.read(KEY)).toBeUndefined();
  });

  it("last-seen ignores a file that isn't a Unix time", async () => {
    const lastSeen = new LastSeen(dir, "unit");
    await writeFile(lastSeen.path, "yesterday\n");
    expect(await lastSeen.read()).toBeNull();
  });
});

describe("cache directory", () => {
  const base = { publicKeys: {}, env: "test", acceptedProducts: [], serverUrl: "https://x.example", namespace: "unit" };

  it("uses cacheDir, then the override variable, then the state directory", () => {
    expect(new Licensing({ ...base, cacheDir: dir, cacheDirEnv: "C", variables: { C: "/other" } }).cacheDir).toBe(dir);
    expect(new Licensing({ ...base, appName: "app", cacheDirEnv: "C", variables: { C: dir } }).cacheDir).toBe(dir);
    expect(new Licensing({ ...base, appName: "app", cacheDirEnv: "C", variables: { XDG_STATE_HOME: "/xdg" } }).cacheDir).toBe(
      defaultStateDir("app", { env: { XDG_STATE_HOME: "/xdg" } }),
    );
    expect(() => new Licensing(base)).toThrow(/appName/);
  });

  it("follows each OS's convention", () => {
    expect(defaultStateDir("app", { platform: "darwin", home: "/h", env: {} })).toBe("/h/Library/Application Support/app");
    expect(defaultStateDir("app", { platform: "linux", home: "/h", env: {} })).toBe("/h/.local/state/app");
    expect(defaultStateDir("app", { platform: "linux", home: "/h", env: { XDG_STATE_HOME: "/s" } })).toBe("/s/app");
    expect(defaultStateDir("app", { platform: "win32", home: "/h", env: { LOCALAPPDATA: "/l" } })).toBe(join("/l", "app"));
  });

  it("refuses a namespace with a path separator", () => {
    expect(() => new Licensing({ ...base, cacheDir: dir, namespace: "../x" })).toThrow(TypeError);
  });
});

describe("FileKeyStore", () => {
  it("keeps one key per line, readable by the user only, and is removed when empty", async () => {
    const store = new FileKeyStore(join(dir, "keys"));
    expect(await store.read()).toEqual([]);
    await store.write([" A ", "", "B"]);
    expect(await readFile(join(dir, "keys"), "utf8")).toBe("A\nB\n");
    if (process.platform !== "win32") expect((await stat(join(dir, "keys"))).mode & 0o777).toBe(0o600);
    expect(await store.read()).toEqual(["A", "B"]);
    await store.write([]);
    expect(await readdir(dir)).toEqual([]);
    await expect(store.write(["A B"])).rejects.toThrow(TypeError);
  });
});
