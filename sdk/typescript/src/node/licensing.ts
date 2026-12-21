import { readFile } from "node:fs/promises";
import { resolve } from "node:path";
import { LeaseClient, type FetchLike, type LeaseAnswer } from "../client.js";
import {
  Verifier,
  holderText,
  looksLikeOfflineKey,
  type Invalid,
  type Lease,
  type Reason,
  type VerifierConfig,
  type VerifyResult,
} from "../verify.js";
import { LastSeen, LeaseCache, defaultStateDir, type CacheEntry, type LastResult } from "./files.js";
import type { KeyStore } from "./keystore.js";

/** A source of time, in milliseconds since the Unix epoch, like `Date.now()`. Inject one in tests. */
export interface Clock {
  now(): number;
}

/** Default `RENEW_INTERVAL`: 1 day, in seconds. */
export const DEFAULT_RENEW_INTERVAL_SECONDS = 86_400;
/** Default `FIRST_FETCH_TIMEOUT`: 10 seconds, in milliseconds. */
export const DEFAULT_FIRST_FETCH_TIMEOUT_MS = 10_000;
/** Default `ENDING_SOON`: 3 days, in seconds. */
export const DEFAULT_ENDING_SOON_SECONDS = 3 * 86_400;
/** Default wait for a background renewal when the process exits: 2 seconds, in milliseconds. */
export const DEFAULT_EXIT_WAIT_MS = 2_000;
/** Default timeout of a background renewal request, in milliseconds. */
export const DEFAULT_RENEW_TIMEOUT_MS = 30_000;

/**
 * Settings of {@link Licensing}. Every product value is a setting; nothing is built in. Variable lists are tried in
 * order, so put the product-specific variable before the shared one.
 */
export interface LicensingConfig extends VerifierConfig {
  /** The server's base URL, e.g. `https://license.example.com`. */
  readonly serverUrl: string;
  /** Keeps this product's cache files apart from other products' in a shared directory, e.g. `review`. */
  readonly namespace: string;
  /**
   * The application directory name for the default state directory (see {@link defaultStateDir}). Required unless
   * `cacheDir` is set.
   */
  readonly appName?: string;
  /** The cache directory, overriding `cacheDirEnv` and the state directory. */
  readonly cacheDir?: string;
  /** A variable that overrides the cache directory when set, e.g. `KURKIK_CACHE`. */
  readonly cacheDirEnv?: string;
  /** Variables holding an offline key, e.g. `["KURKIK_REVIEW_LICENSE_LEASE", "KURKIK_LICENSE_LEASE"]`. */
  readonly leaseEnv?: readonly string[];
  /** Variables naming a file that holds an offline key, e.g. `["KURKIK_REVIEW_LICENSE_LEASE_FILE", …]`. */
  readonly leaseFileEnv?: readonly string[];
  /** Variables holding a license key, e.g. `["KURKIK_REVIEW_LICENSE_KEY", "KURKIK_LICENSE_KEY"]`. */
  readonly licenseKeyEnv?: readonly string[];
  /** Keys stored by the product (`licence set`), tried after the variables. */
  readonly keyStore?: KeyStore;
  /**
   * License key prefixes the product accepts, e.g. `["KURKIK-ALL-", "KURKIK-REVIEW-"]`. A license key with another
   * prefix is refused without asking the server. Default: any.
   */
  readonly licenseKeyPrefixes?: readonly string[];
  /** `RENEW_INTERVAL` in seconds: how often a cached lease is renewed online. Default 1 day. */
  readonly renewIntervalSeconds?: number;
  /** `FIRST_FETCH_TIMEOUT` in milliseconds: how long a check waits when it has no usable lease. Default 10 s. */
  readonly firstFetchTimeoutMs?: number;
  /** Timeout of a background renewal request, in milliseconds. Default 30 s. */
  readonly renewTimeoutMs?: number;
  /** `ENDING_SOON` in seconds: an offline key this close to `exp` is reported as ending soon. Default 3 days. */
  readonly endingSoonSeconds?: number;
  /** Default wait of {@link Licensing.awaitIdle}, in milliseconds. Default 2 s. */
  readonly exitWaitMs?: number;
  /** The clock. Default `Date`. */
  readonly clock?: Clock;
  /** The environment variables to read sources and `cacheDirEnv` from. Default `process.env`. */
  readonly variables?: Readonly<Record<string, string | undefined>>;
  /** The fetch function for the server. Default: the global `fetch`. */
  readonly fetch?: FetchLike;
  /** Extra request headers, e.g. a `User-Agent` naming the product. */
  readonly headers?: Readonly<Record<string, string>>;
  /** Called with errors of background renewals (e.g. an unwritable cache). Default: ignored. */
  readonly onBackgroundError?: (error: unknown) => void;
}

/** Where a key came from. */
export type Source =
  | { readonly type: "lease_env"; readonly name: string }
  | { readonly type: "lease_file_env"; readonly name: string; readonly path: string }
  | { readonly type: "license_key_env"; readonly name: string }
  | { readonly type: "key_store"; readonly index: number };

/** What kind of key a source held. */
export type KeyKind = "offline_key" | "license_key";

/**
 * Why a source was skipped: a {@link Reason} of the check, or
 * - `unreadable`: the file named by the variable can't be read;
 * - `unknown_prefix`: a license key with a prefix not in `licenseKeyPrefixes`;
 * - `no_access`, `rejected`, `unavailable`: a license key without a usable lease, and the server's answer.
 */
export type SkipReason = Reason | "unreadable" | "unknown_prefix" | "no_access" | "rejected" | "unavailable";

/** A source that held a key the product can't use, and why. */
export interface Skipped {
  readonly source: Source;
  readonly kind: KeyKind;
  readonly reason: SkipReason;
  /** The lease's claims when known, e.g. to say when an expired key ended. */
  readonly lease?: Lease;
  /** For a license key: why its cached lease was unusable, when there was one. */
  readonly cachedReason?: Reason;
  /** For a license key: the server's error code, when it sent one. */
  readonly error?: string;
}

/** The product is licensed. Show {@link Licensed.holderText} to the user. */
export interface Licensed {
  readonly licensed: true;
  readonly source: Source;
  readonly kind: KeyKind;
  readonly lease: Lease;
  /** The offline key or lease that passed the check. */
  readonly token: string;
  /** `name (email_masked)`, whichever exists, or empty: see {@link holderText}. */
  readonly holderText: string;
  /** An offline key within `ENDING_SOON` of its `exp`; always `false` for license keys, which renew. */
  readonly endsSoon: boolean;
  /** Sources tried before this one, and why they were skipped. */
  readonly skipped: readonly Skipped[];
}

/** The product is not licensed. */
export interface Unlicensed {
  readonly licensed: false;
  /** Every source that held a key, and why it was skipped; empty when no key was found. */
  readonly skipped: readonly Skipped[];
}

/** The outcome of {@link Licensing.check}. Narrow it with `status.licensed`. */
export type LicenseStatus = Licensed | Unlicensed;

/** The outcome of {@link Licensing.set}. */
export type SetResult =
  | { readonly stored: true; readonly kind: KeyKind; readonly lease: Lease; readonly token: string }
  | {
      readonly stored: false;
      readonly kind: KeyKind;
      readonly reason: Exclude<SkipReason, "unreadable">;
      readonly lease?: Lease;
      readonly error?: string;
    };

/** A license key's lease file, for `licence status`. */
export interface CacheDescription {
  /** The file's path. */
  readonly path: string;
  /** Whether the file exists and is readable as format 1. */
  readonly exists: boolean;
  /** The check of the cached lease, when there is one. */
  readonly result?: VerifyResult;
  /** When the last renewal was attempted, Unix seconds. */
  readonly renewalAttemptedAt?: number;
  /** The last renewal's answer. */
  readonly lastResult?: LastResult;
}

/** One source holding a key, for `licence status`. */
export interface SourceDescription {
  readonly source: Source;
  readonly kind: KeyKind;
  /** The check of the offline key, or of the license key's cached lease; absent when there is no lease to check. */
  readonly result?: VerifyResult;
  /** A license key's lease file. */
  readonly cache?: CacheDescription;
  /** The file named by a `lease_file_env` source couldn't be read. */
  readonly unreadable?: boolean;
}

/** Everything {@link Licensing.describe} knows without the network. */
export interface LicensingDescription {
  readonly cacheDir: string;
  readonly lastSeenPath: string;
  /** The last-seen time, Unix seconds, or `null`. */
  readonly lastSeen: number | null;
  readonly sources: readonly SourceDescription[];
}

type Found = { source: Source; value: string } | { source: Source & { type: "lease_file_env" }; error: unknown };

type LicenseKeyOutcome =
  | { valid: true; lease: Lease; token: string }
  | { valid: false; reason: SkipReason; lease?: Lease; cachedReason?: Reason; error?: string };

/**
 * Finds a product's key, checks it, and keeps the lease of a license key: docs/validating.md. Checks never wait on the
 * network while a valid lease is cached; renewals run in the background at most once per `RENEW_INTERVAL`, and only a
 * `403` removes a cached lease.
 *
 * Sources, in order: offline keys in `leaseEnv`, files named by `leaseFileEnv`, license keys in `licenseKeyEnv`, then
 * the `keyStore`. An offline key that fails the check is skipped and the next source is tried.
 *
 * @example
 * ```ts
 * const licensing = new Licensing({ … });
 * const status = await licensing.check();
 * if (!status.licensed) { … refuse, explain status.skipped … }
 * else console.error(`Licensed to ${status.holderText}`);
 * await licensing.awaitIdle(); // before the process exits
 * ```
 */
export class Licensing {
  /** The verifier built from the configuration. */
  readonly verifier: Verifier;
  /** The client for the server. */
  readonly client: LeaseClient;
  /** The lease files. */
  readonly cache: LeaseCache;
  /** The last-seen file. */
  readonly lastSeen: LastSeen;

  readonly #config: LicensingConfig;
  readonly #env: Readonly<Record<string, string | undefined>>;
  readonly #clock: Clock;
  readonly #renewInterval: number;
  readonly #firstFetchTimeoutMs: number;
  readonly #renewTimeoutMs: number;
  readonly #endingSoon: number;
  readonly #exitWaitMs: number;
  readonly #renewals = new Map<string, Promise<void>>();

  /** @throws TypeError on an invalid setting, e.g. a public key that is not 32 bytes, or neither `cacheDir` nor `appName`. */
  constructor(config: LicensingConfig) {
    this.#config = config;
    this.#env = config.variables ?? process.env;
    this.#clock = config.clock ?? Date;
    this.#renewInterval = config.renewIntervalSeconds ?? DEFAULT_RENEW_INTERVAL_SECONDS;
    this.#firstFetchTimeoutMs = config.firstFetchTimeoutMs ?? DEFAULT_FIRST_FETCH_TIMEOUT_MS;
    this.#renewTimeoutMs = config.renewTimeoutMs ?? DEFAULT_RENEW_TIMEOUT_MS;
    this.#endingSoon = config.endingSoonSeconds ?? DEFAULT_ENDING_SOON_SECONDS;
    this.#exitWaitMs = config.exitWaitMs ?? DEFAULT_EXIT_WAIT_MS;
    if (!config.namespace || /[\\/]/.test(config.namespace)) throw new TypeError("namespace must be a non-empty name");
    this.verifier = new Verifier(config);
    this.client = new LeaseClient({
      serverUrl: config.serverUrl,
      ...(config.fetch ? { fetch: config.fetch } : {}),
      ...(config.headers ? { headers: config.headers } : {}),
    });
    const dir = this.#cacheDir();
    this.cache = new LeaseCache(dir, config.namespace);
    this.lastSeen = new LastSeen(dir, config.namespace);
  }

  /** The cache directory in use. */
  get cacheDir(): string {
    return this.cache.dir;
  }

  /** The path of a license key's lease file. */
  cacheFile(licenseKey: string): string {
    return this.cache.path(licenseKey);
  }

  /**
   * Finds a usable key and checks it: run before every licensed operation. Waits on the network only when a license
   * key has no usable lease (up to `FIRST_FETCH_TIMEOUT`). Records last-seen when the check passes, and starts a
   * background renewal of a license key's lease once `RENEW_INTERVAL` has passed since the last attempt.
   */
  async check(): Promise<LicenseStatus> {
    const lastSeen = await this.lastSeen.read();
    const skipped: Skipped[] = [];
    for await (const found of this.#sources()) {
      if ("error" in found) {
        skipped.push({ source: found.source, kind: "offline_key", reason: "unreadable" });
        continue;
      }
      const { source, value } = found;
      if (looksLikeOfflineKey(value)) {
        const now = this.#now();
        const result = await this.verifier.verify(value, now, lastSeen);
        if (result.valid) return this.#licensed(source, "offline_key", result.lease, result.token, now, skipped);
        skipped.push(withLease({ source, kind: "offline_key", reason: result.reason }, result.lease));
        continue;
      }
      const outcome = await this.#fromLicenseKey(value, lastSeen);
      if (outcome.valid) {
        return this.#licensed(source, "license_key", outcome.lease, outcome.token, this.#now(), skipped);
      }
      const { valid: _, ...rest } = outcome;
      skipped.push({ source, kind: "license_key", ...rest });
    }
    return { licensed: false, skipped };
  }

  /**
   * Stores a key the user gives (`licence set`). Three base64url parts is an offline key: stored only if it passes
   * the check, without the network. Anything else is a license key: its prefix is checked, the server is asked now,
   * and the key is stored, with its lease cached, only if the server issues a lease that passes the check.
   *
   * @param value the key; surrounding whitespace is trimmed.
   * @param options `replace: false` adds the key after the stored ones instead of replacing them.
   * @throws Error when no `keyStore` is configured, or the store or cache can't be written.
   */
  async set(value: string, options: { replace?: boolean } = {}): Promise<SetResult> {
    const store = this.#store();
    const key = value.trim();
    const save = async () => {
      const keys = options.replace === false ? (await store.read()).filter((k) => k !== key) : [];
      await store.write([...keys, key]);
    };
    const lastSeen = await this.lastSeen.read();
    if (looksLikeOfflineKey(key)) {
      const result = await this.verifier.verify(key, this.#now(), lastSeen);
      if (!result.valid) return withLease({ stored: false, kind: "offline_key", reason: result.reason }, result.lease);
      await save();
      return { stored: true, kind: "offline_key", lease: result.lease, token: result.token };
    }
    if (!key || !this.#prefixAccepted(key)) return { stored: false, kind: "license_key", reason: "unknown_prefix" };
    const existing = await this.cache.read(key);
    // A refused key leaves no new file behind: only an existing file records the answer.
    const outcome = await this.#renew(key, existing, this.#firstFetchTimeoutMs, lastSeen, existing !== undefined, existing !== undefined);
    if (outcome.valid) {
      await save();
      return { stored: true, kind: "license_key", lease: outcome.lease, token: outcome.token };
    }
    const { valid: _, cachedReason: __, ...rest } = outcome;
    return { stored: false, kind: "license_key", ...(rest as { reason: Exclude<SkipReason, "unreadable"> }) };
  }

  /** Removes the stored keys and the cached leases of stored license keys (`licence clear`). */
  async clear(): Promise<void> {
    const store = this.#store();
    for (const key of await store.read()) {
      if (!looksLikeOfflineKey(key)) await this.cache.delete(key);
    }
    await store.write([]);
  }

  /**
   * Describes every source holding a key, with the check of each offline key and cached lease, without the network
   * and without changing any file: for `licence status`.
   */
  async describe(): Promise<LicensingDescription> {
    const lastSeen = await this.lastSeen.read();
    const now = this.#now();
    const sources: SourceDescription[] = [];
    for await (const found of this.#sources()) {
      if ("error" in found) {
        sources.push({ source: found.source, kind: "offline_key", unreadable: true });
      } else if (looksLikeOfflineKey(found.value)) {
        sources.push({ source: found.source, kind: "offline_key", result: await this.verifier.verify(found.value, now, lastSeen) });
      } else {
        const cache = await this.describeCache(found.value, now, lastSeen);
        sources.push({ source: found.source, kind: "license_key", cache, ...(cache.result ? { result: cache.result } : {}) });
      }
    }
    return { cacheDir: this.cacheDir, lastSeenPath: this.lastSeen.path, lastSeen, sources };
  }

  /** Describes one license key's lease file: path, the check of its lease, last attempt and result. */
  async describeCache(licenseKey: string, now = this.#now(), lastSeen?: number | null): Promise<CacheDescription> {
    const path = this.cache.path(licenseKey);
    const entry = await this.cache.read(licenseKey).catch(() => undefined);
    if (!entry) return { path, exists: false };
    const seen = lastSeen === undefined ? await this.lastSeen.read() : lastSeen;
    return {
      path,
      exists: true,
      renewalAttemptedAt: entry.renewalAttemptedAt,
      ...(entry.lastResult ? { lastResult: entry.lastResult } : {}),
      ...(entry.lease ? { result: await this.verifier.verify(entry.lease, now, seen) } : {}),
    };
  }

  /**
   * Waits for background renewals to finish, at most `timeoutMs` (default `exitWaitMs`, 2 s). Call it before the
   * process exits; renewals still running after that are left.
   *
   * @returns `true` when none is running any more.
   */
  async awaitIdle(timeoutMs: number = this.#exitWaitMs): Promise<boolean> {
    let timer: ReturnType<typeof setTimeout> | undefined;
    const timeout = new Promise<false>((done) => {
      timer = setTimeout(() => done(false), timeoutMs);
    });
    try {
      while (this.#renewals.size > 0) {
        const idle = Promise.allSettled([...this.#renewals.values()]).then(() => true as const);
        if (!(await Promise.race([idle, timeout]))) return false;
      }
      return true;
    } finally {
      clearTimeout(timer);
    }
  }

  /** Whether a background renewal is running. */
  get busy(): boolean {
    return this.#renewals.size > 0;
  }

  // --- internals ---

  #now(): number {
    return Math.floor(this.#clock.now() / 1000);
  }

  #cacheDir(): string {
    const { cacheDir, cacheDirEnv, appName } = this.#config;
    if (cacheDir) return resolve(cacheDir);
    const fromEnv = cacheDirEnv ? this.#env[cacheDirEnv]?.trim() : undefined;
    if (fromEnv) return resolve(fromEnv);
    if (!appName) throw new TypeError("set cacheDir or appName");
    return defaultStateDir(appName, { env: this.#env });
  }

  #store(): KeyStore {
    const store = this.#config.keyStore;
    if (!store) throw new Error("no keyStore configured");
    return store;
  }

  #prefixAccepted(key: string): boolean {
    const prefixes = this.#config.licenseKeyPrefixes;
    return !prefixes || prefixes.some((p) => key.startsWith(p));
  }

  async *#sources(): AsyncGenerator<Found> {
    const env = (name: string) => {
      const value = this.#env[name]?.trim();
      return value ? value : undefined;
    };
    for (const name of this.#config.leaseEnv ?? []) {
      const value = env(name);
      if (value) yield { source: { type: "lease_env", name }, value };
    }
    for (const name of this.#config.leaseFileEnv ?? []) {
      const path = env(name);
      if (!path) continue;
      const source = { type: "lease_file_env", name, path } as const;
      try {
        const value = (await readFile(path, "utf8")).trim();
        if (value) yield { source, value };
      } catch (error) {
        yield { source, error };
      }
    }
    for (const name of this.#config.licenseKeyEnv ?? []) {
      const value = env(name);
      if (value) yield { source: { type: "license_key_env", name }, value };
    }
    const stored = this.#config.keyStore ? await this.#config.keyStore.read() : [];
    for (const [index, raw] of stored.entries()) {
      const value = raw.trim();
      if (value) yield { source: { type: "key_store", index }, value };
    }
  }

  async #licensed(source: Source, kind: KeyKind, lease: Lease, token: string, now: number, skipped: Skipped[]): Promise<Licensed> {
    await this.lastSeen.record(now).catch((error) => this.#config.onBackgroundError?.(error));
    return {
      licensed: true,
      source,
      kind,
      lease,
      token,
      holderText: holderText(lease.holder),
      endsSoon: kind === "offline_key" && lease.exp - now <= this.#endingSoon,
      skipped,
    };
  }

  async #fromLicenseKey(key: string, lastSeen: number | null): Promise<LicenseKeyOutcome> {
    if (!this.#prefixAccepted(key)) return { valid: false, reason: "unknown_prefix" };
    const entry = await this.cache.read(key).catch(() => undefined);
    let cached: Invalid | undefined;
    if (entry?.lease) {
      const now = this.#now();
      const result = await this.verifier.verify(entry.lease, now, lastSeen);
      if (result.valid) {
        if (now - entry.renewalAttemptedAt >= this.#renewInterval) await this.#startRenewal(key, entry, lastSeen);
        return { valid: true, lease: result.lease, token: result.token };
      }
      cached = result;
    }
    // No usable lease: ask now, waiting up to FIRST_FETCH_TIMEOUT.
    const outcome = await this.#renew(key, entry, this.#firstFetchTimeoutMs, lastSeen, true, true);
    if (outcome.valid || !cached) return outcome;
    const lease = outcome.lease ?? cached.lease;
    return { ...outcome, cachedReason: cached.reason, ...(lease ? { lease } : {}) };
  }

  /** Records the attempt now, then renews in the background; never more than one renewal per key at a time. */
  async #startRenewal(key: string, entry: CacheEntry, lastSeen: number | null): Promise<void> {
    const hash = this.cache.sha256Hex(key);
    if (this.#renewals.has(hash)) return;
    const recorded = { ...entry, renewalAttemptedAt: this.#now() };
    let attemptRecorded!: () => void;
    const written = new Promise<void>((done) => (attemptRecorded = done));
    const renewal = (async () => {
      try {
        await this.cache.write(key, recorded);
      } catch (error) {
        // Without the attempt recorded, renewing could repeat on every run: skip it.
        this.#config.onBackgroundError?.(error);
        return;
      } finally {
        attemptRecorded();
      }
      await this.#renew(key, recorded, this.#renewTimeoutMs, lastSeen, false, true);
    })()
      .catch((error: unknown) => this.#config.onBackgroundError?.(error))
      .finally(() => this.#renewals.delete(hash));
    // Registered before any await, so concurrent checks in this process start one renewal.
    this.#renewals.set(hash, renewal);
    await written;
  }

  /**
   * Asks the server for a new lease and updates the key's lease file per docs/validating.md § Caching.
   *
   * @param entry the file's content before; `undefined` when there is no file.
   * @param recordFirst write `renewal_attempted_at` before the request (only when a file exists: a new file is written
   *   once, with the answer).
   * @param recordFailure write the file when the answer is not a valid lease.
   */
  async #renew(
    key: string,
    entry: CacheEntry | undefined,
    timeoutMs: number,
    lastSeen: number | null,
    recordFirst: boolean,
    recordFailure: boolean,
  ): Promise<LicenseKeyOutcome> {
    const attemptedAt = this.#now();
    if (recordFirst && entry) await this.cache.write(key, { ...entry, renewalAttemptedAt: attemptedAt });
    const answer: LeaseAnswer = await this.client.requestLease(key, false, { timeoutMs });
    const write = (next: CacheEntry) => (recordFailure ? this.cache.write(key, next) : Promise.resolve());
    const keep = (lastResult: LastResult) =>
      write({ ...(entry?.lease ? { lease: entry.lease } : {}), renewalAttemptedAt: attemptedAt, lastResult });
    const error = "error" in answer && answer.error ? { error: answer.error } : {};
    switch (answer.kind) {
      case "issued": {
        const result = await this.verifier.verify(answer.lease, this.#now(), lastSeen);
        if (result.valid) {
          await this.cache.write(key, { lease: result.token, renewalAttemptedAt: attemptedAt, lastResult: "issued" });
          return { valid: true, lease: result.lease, token: result.token };
        }
        await keep("issued");
        return withLease({ valid: false, reason: result.reason }, result.lease);
      }
      case "no_access":
        await write({ renewalAttemptedAt: attemptedAt, lastResult: "no_access" });
        return { valid: false, reason: "no_access", ...error };
      case "rejected":
        await keep("rejected");
        return { valid: false, reason: "rejected", ...error };
      case "unavailable":
        await keep("unavailable");
        return { valid: false, reason: "unavailable", ...error };
    }
  }
}

function withLease<T extends object>(value: T, lease: Lease | undefined): T & { lease?: Lease } {
  return lease ? { ...value, lease } : value;
}
