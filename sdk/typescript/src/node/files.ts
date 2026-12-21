import { createHash, randomBytes } from "node:crypto";
import { mkdir, readFile, rename, rm, writeFile } from "node:fs/promises";
import { homedir } from "node:os";
import { dirname, join } from "node:path";

/**
 * Writes a file atomically: a temporary file in the same directory, then a rename, so a crash never leaves half a
 * file. The file is readable by the user only where the OS supports it; missing directories are created (mode 700).
 * @internal
 */
export async function writeFileAtomic(path: string, content: string): Promise<void> {
  const dir = dirname(path);
  await mkdir(dir, { recursive: true, mode: 0o700 });
  const temp = join(dir, `.${randomBytes(6).toString("hex")}.tmp`);
  try {
    await writeFile(temp, content, { mode: 0o600, flag: "wx" });
    await rename(temp, path);
  } catch (error) {
    await rm(temp, { force: true });
    throw error;
  }
}

/** Reads a file, or `undefined` when it doesn't exist. Other errors are thrown. @internal */
export async function readIfExists(path: string): Promise<string | undefined> {
  try {
    return await readFile(path, "utf8");
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code === "ENOENT") return undefined;
    throw error;
  }
}

/** Where a product keeps its state when no override is set, per docs/validating.md § Caching. */
export interface StateDirOptions {
  /** Default `process.platform`. */
  readonly platform?: NodeJS.Platform;
  /** Default `process.env`. */
  readonly env?: Readonly<Record<string, string | undefined>>;
  /** Default `os.homedir()`. */
  readonly home?: string;
}

/**
 * The product's state directory: macOS `~/Library/Application Support/<app>`, Windows `%LOCALAPPDATA%\<app>`,
 * elsewhere `$XDG_STATE_HOME/<app>` (default `~/.local/state/<app>`).
 */
export function defaultStateDir(appName: string, options: StateDirOptions = {}): string {
  const platform = options.platform ?? process.platform;
  const env = options.env ?? process.env;
  const home = options.home ?? homedir();
  const nonEmpty = (x: string | undefined) => (x && x.trim() ? x : undefined);
  if (platform === "darwin") return join(home, "Library", "Application Support", appName);
  if (platform === "win32") return join(nonEmpty(env.LOCALAPPDATA) ?? join(home, "AppData", "Local"), appName);
  return join(nonEmpty(env.XDG_STATE_HOME) ?? join(home, ".local", "state"), appName);
}

/** What the last renewal of a license key's lease got: `200`, `403`, `400`, or anything else. */
export type LastResult = "issued" | "no_access" | "rejected" | "unavailable";

const LAST_RESULTS: ReadonlySet<string> = new Set(["issued", "no_access", "rejected", "unavailable"]);

/** The content of one lease file. */
export interface CacheEntry {
  /** The cached lease, a compact JWS; absent after a `403`. Check it before use: the file may have been edited. */
  readonly lease?: string;
  /** When the last renewal was attempted (recorded before the request), Unix seconds; `0` means "renew now". */
  readonly renewalAttemptedAt: number;
  /** The last renewal's answer, when known. */
  readonly lastResult?: LastResult;
}

/**
 * The lease files of one product: `lease-<namespace>-<sha256>.json` in the cache directory, the same files every
 * polar-offline-licenses SDK reads and writes (docs/validating.md § Caching).
 */
export class LeaseCache {
  /**
   * @param dir the cache directory.
   * @param namespace the product's namespace, e.g. `review`, so products sharing a directory keep apart.
   */
  constructor(
    readonly dir: string,
    readonly namespace: string,
  ) {}

  /** The lowercase hex SHA-256 of the license key after trimming surrounding whitespace. */
  sha256Hex(licenseKey: string): string {
    return createHash("sha256").update(licenseKey.trim(), "utf8").digest("hex");
  }

  /** `lease-<namespace>-<sha256>.json`. */
  fileName(licenseKey: string): string {
    return `lease-${this.namespace}-${this.sha256Hex(licenseKey)}.json`;
  }

  /** The full path of the key's lease file. */
  path(licenseKey: string): string {
    return join(this.dir, this.fileName(licenseKey));
  }

  /**
   * Reads the key's lease file. A missing file, one that isn't a JSON object, or one with another `format` reads as
   * `undefined`; fields of the wrong type are ignored, and so are unknown fields.
   */
  async read(licenseKey: string): Promise<CacheEntry | undefined> {
    const text = await readIfExists(this.path(licenseKey));
    if (text === undefined) return undefined;
    let json: unknown;
    try {
      json = JSON.parse(text);
    } catch {
      return undefined;
    }
    if (typeof json !== "object" || json === null || Array.isArray(json)) return undefined;
    const o = json as Record<string, unknown>;
    if (o.format !== 1) return undefined;
    const at = o.renewal_attempted_at;
    const entry: { lease?: string; renewalAttemptedAt: number; lastResult?: LastResult } = {
      renewalAttemptedAt: typeof at === "number" && Number.isSafeInteger(at) ? at : 0,
    };
    if (typeof o.lease === "string" && o.lease.trim()) entry.lease = o.lease.trim();
    if (typeof o.last_result === "string" && LAST_RESULTS.has(o.last_result)) entry.lastResult = o.last_result as LastResult;
    return entry;
  }

  /** Replaces the key's lease file atomically. Unknown fields of the old file are dropped. */
  async write(licenseKey: string, entry: CacheEntry): Promise<void> {
    const json: Record<string, unknown> = { format: 1 };
    if (entry.lease !== undefined) json.lease = entry.lease;
    json.renewal_attempted_at = entry.renewalAttemptedAt;
    if (entry.lastResult !== undefined) json.last_result = entry.lastResult;
    await writeFileAtomic(this.path(licenseKey), `${JSON.stringify(json)}\n`);
  }

  /** Deletes the key's lease file, if any. */
  async delete(licenseKey: string): Promise<void> {
    await rm(this.path(licenseKey), { force: true });
  }
}

/** Seconds between two writes of the last-seen file. */
export const LAST_SEEN_WRITE_INTERVAL_SECONDS = 3600;

/**
 * The last-seen file `last-seen-<namespace>`: one line, the latest time the check passed, Unix seconds. Setting the
 * clock back to keep an expired key alive fails the check against it (`clock_set_back`).
 */
export class LastSeen {
  /** The file's full path. */
  readonly path: string;

  constructor(dir: string, namespace: string) {
    this.path = join(dir, `last-seen-${namespace}`);
  }

  /** The recorded time, or `null` when the file is missing or doesn't hold a Unix time. */
  async read(): Promise<number | null> {
    const text = await readIfExists(this.path).catch(() => undefined);
    if (text === undefined || !/^\s*\d+\s*$/.test(text)) return null;
    const value = Number(text.trim());
    return Number.isSafeInteger(value) ? value : null;
  }

  /**
   * Records that a check passed at `now`, keeping the maximum of the stored time and `now`. Writes at most once an
   * hour: nothing is written while `now` is less than an hour after the stored time.
   *
   * @returns whether the file was written.
   */
  async record(now: number): Promise<boolean> {
    const stored = await this.read();
    if (stored !== null && now < stored + LAST_SEEN_WRITE_INTERVAL_SECONDS) return false;
    await writeFileAtomic(this.path, `${now}\n`);
    return true;
  }
}
