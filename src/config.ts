/**
 * Configuration: licensing.config.json holds one block of settings per environment; a deployment picks one with the
 * LICENSE_ENV variable, a variable of the same name overrides any setting, and two secrets come only from variables.
 */
import file from "../licensing.config.json";

export interface ProductEntry {
  /** Product code put in the lease's `products` claim, e.g. all, review, cli. */
  product: string;
  /** Polar license-key benefit id of that product in this environment. */
  benefit_id: string;
}

/** One environment's block in licensing.config.json. */
export interface EnvironmentSettings {
  POLAR_API: string;
  POLAR_ORG_ID: string;
  POLAR_VERSION: string;
  PORTAL_URL?: string;
  LEASE_TTL?: string;
  PAST_DUE_TTL?: string;
  OFFLINE_TTL_MONTHLY?: string;
  OFFLINE_TTL_YEARLY?: string;
  /** Where this deployment is served, for products and the SDKs' built-in deployments. Not used by the server. */
  SERVER_URL?: string;
  KID: string;
  /**
   * kid -> raw Ed25519 public key (base64url) that products trust: the current key (KID) and, during a rotation, the
   * next one. The single place public keys are kept: scripts/sdk-deployments.mjs copies them into the SDKs.
   */
  PUBLIC_KEYS?: Record<string, string>;
  /** Key prefix -> product code + license-key benefit id. */
  PRODUCTS: Record<string, ProductEntry>;
  /** Comma-separated product codes an offline key is issued for. */
  OFFLINE_PRODUCTS?: string;
}

/** What the offline-key page shows, from licensing.config.json. */
export interface PageSettings {
  title: string;
  lede: string;
  welcome?: string;
  key_placeholder?: string;
  file_name: string;
  lease_env?: string;
  lease_file_env?: string;
  env_reader?: string;
  /** Link to the source and docs, shown in the footer. */
  source_url?: string;
  /** Who runs this page, shown in the footer. */
  operator?: string;
  /** Contact address, shown in the footer. */
  contact_email?: string;
  /** The operator's terms of use and privacy policy, linked in the footer. */
  terms_url?: string;
  privacy_url?: string;
}

export interface ProductSettings {
  name: string;
  /** Commands that store an offline key inside a product, e.g. "kurkik licence set". */
  set_commands?: string[];
}

export interface ConfigFile {
  lease_typ?: string;
  page: PageSettings;
  products: Record<string, ProductSettings>;
  environments: Record<string, EnvironmentSettings>;
}

/** The process environment of the function (Netlify site variables). Every field is optional. */
export interface Env extends Partial<Omit<EnvironmentSettings, "PRODUCTS" | "PUBLIC_KEYS">> {
  /** Picks the block in licensing.config.json, e.g. sandbox or production. */
  LICENSE_ENV?: string;
  /** Same as LICENSE_ENV; kept for tests. */
  ENV?: string;
  /** Key prefix -> product entry: an object, or the same as a JSON string. */
  PRODUCTS?: Record<string, ProductEntry> | string;
  /** kid -> public key: an object, or the same as a JSON string. */
  PUBLIC_KEYS?: Record<string, string> | string;
  /** Secret: Polar organization token with benefits:read and subscriptions:read. */
  POLAR_READ_TOKEN?: string;
  /** Secret: Ed25519 private key, base64 or base64url PKCS#8 DER. */
  SIGNING_KEY?: string;
}

export interface Config {
  env: string;
  polarApi: string;
  polarOrgId: string;
  polarVersion: string;
  portalUrl: string | null;
  leaseTtl: number;
  pastDueTtl: number;
  offlineMonthlyTtl: number;
  offlineYearlyTtl: number;
  /** Longest prefix first, so a longer prefix wins over a shorter one it starts with. */
  products: Array<[prefix: string, entry: ProductEntry]>;
  offlineProducts: Set<string>;
  kid: string;
  /** kid -> raw Ed25519 public key, base64url. Always has an entry for `kid`. */
  publicKeys: Record<string, string>;
  leaseTyp: string;
  polarReadToken: string;
  signingKey: string;
}

export class ConfigError extends Error {}

export const CONFIG_FILE: ConfigFile = file as ConfigFile;

const DAY = 86_400;
const UNITS: Record<string, number> = { s: 1, m: 60, h: 3_600, d: DAY };

/** "15d", "36h", "90m", "3600s" or "3600" (seconds) -> seconds. */
export function parseDuration(value: string | undefined, fallback: number, name: string): number {
  if (value === undefined || value.trim() === "") return fallback;
  const m = /^(\d+)\s*([smhd]?)$/.exec(value.trim());
  if (!m || !m[1]) throw new ConfigError(`${name} is not a duration: ${value}`);
  const n = Number(m[1]) * UNITS[m[2] || "s"]!;
  if (n <= 0) throw new ConfigError(`${name} must be positive`);
  return n;
}

/** The environment name: LICENSE_ENV, else ENV. */
export function environmentName(env: Env): string | undefined {
  return env.LICENSE_ENV || env.ENV || undefined;
}

/** The portal link of the named environment, without needing the secrets (for the public /v1/info). */
export function portalUrl(env: Env, file: ConfigFile = CONFIG_FILE): string | null {
  const name = environmentName(env);
  return env.PORTAL_URL ?? (name ? file.environments[name]?.PORTAL_URL : undefined) ?? null;
}

export function loadConfig(env: Env, file: ConfigFile = CONFIG_FILE): Config {
  const name = environmentName(env);
  if (!name) throw new ConfigError("LICENSE_ENV is not set");
  const base: Partial<EnvironmentSettings> = file.environments[name] ?? {};
  const pick = <K extends keyof EnvironmentSettings & keyof Env>(k: K) => env[k] ?? base[k];

  const required = { POLAR_API: pick("POLAR_API"), POLAR_ORG_ID: pick("POLAR_ORG_ID"), POLAR_VERSION: pick("POLAR_VERSION"), KID: pick("KID") };
  for (const [k, v] of Object.entries(required)) if (!v || typeof v !== "string") throw new ConfigError(`${k} is not set`);
  if (!env.POLAR_READ_TOKEN) throw new ConfigError("POLAR_READ_TOKEN is not set");
  if (!env.SIGNING_KEY) throw new ConfigError("SIGNING_KEY is not set");

  const rawProducts = pick("PRODUCTS");
  const raw = typeof rawProducts === "string" ? (JSON.parse(rawProducts) as Record<string, ProductEntry>) : rawProducts;
  if (!raw || typeof raw !== "object") throw new ConfigError("PRODUCTS is not set");
  const products = Object.entries(raw)
    .map(([prefix, e]): [string, ProductEntry] => {
      if (!e?.product || !e?.benefit_id) throw new ConfigError(`PRODUCTS.${prefix} needs product and benefit_id`);
      return [prefix, { product: e.product, benefit_id: e.benefit_id }];
    })
    .sort((a, b) => b[0].length - a[0].length);
  const rawKeys = pick("PUBLIC_KEYS");
  const publicKeys = (typeof rawKeys === "string" ? JSON.parse(rawKeys) : rawKeys ?? {}) as Record<string, string>;
  if (typeof publicKeys[required.KID as string] !== "string")
    throw new ConfigError(`PUBLIC_KEYS has no public key for KID ${required.KID as string}`);
  // Without OFFLINE_PRODUCTS every configured product gets offline keys.
  const offline = (pick("OFFLINE_PRODUCTS") as string | undefined) ?? products.map(([, e]) => e.product).join(",");

  return {
    env: name,
    polarApi: (required.POLAR_API as string).replace(/\/+$/, ""),
    polarOrgId: required.POLAR_ORG_ID as string,
    polarVersion: required.POLAR_VERSION as string,
    portalUrl: (pick("PORTAL_URL") as string | undefined) ?? null,
    leaseTtl: parseDuration(pick("LEASE_TTL") as string | undefined, 15 * DAY, "LEASE_TTL"),
    pastDueTtl: parseDuration(pick("PAST_DUE_TTL") as string | undefined, 3 * DAY, "PAST_DUE_TTL"),
    offlineMonthlyTtl: parseDuration(pick("OFFLINE_TTL_MONTHLY") as string | undefined, 15 * DAY, "OFFLINE_TTL_MONTHLY"),
    offlineYearlyTtl: parseDuration(pick("OFFLINE_TTL_YEARLY") as string | undefined, 90 * DAY, "OFFLINE_TTL_YEARLY"),
    products,
    offlineProducts: new Set(offline.split(",").map((s) => s.trim()).filter(Boolean)),
    kid: required.KID as string,
    publicKeys,
    leaseTyp: file.lease_typ || "offline-lease+jwt",
    polarReadToken: env.POLAR_READ_TOKEN,
    signingKey: env.SIGNING_KEY,
  };
}
