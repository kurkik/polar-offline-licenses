/** How the server answers /v1/lease and builds the lease (docs/issuing.md, docs/offline-key-format.md). */
import { ConfigError, type Config, type ProductEntry } from "./config";
import { expiryFor, latest, type Basis } from "./expiry";
import { publicKeyOf, signJws, signingKey } from "./jws";
import { getSubscription, listGrants, validateKey } from "./polar";

export const MAX_KEY_LENGTH = 200;

export type LeaseOutcome =
  | { status: 200; body: { lease: string; expires_at: string } }
  | { status: 400; body: { error: "unknown_prefix" | "malformed" } }
  | { status: 403; body: { error: "no_access" } };

export interface LeasePayload {
  v: 1;
  env: string;
  lic: string;
  products: string[];
  holder: { name?: string; email_masked?: string };
  basis: Basis;
  iat: number;
  exp: number;
}

/** First character of the local part, "•••", "@", the full domain. Null when there is no usable address. */
export function maskEmail(email: string | null | undefined): string | null {
  if (!email) return null;
  const at = email.lastIndexOf("@");
  if (at <= 0 || at === email.length - 1) return null;
  const first = Array.from(email.slice(0, at))[0]!;
  return `${first}•••@${email.slice(at + 1)}`;
}

/** Key prefix -> product. A key is "<PREFIX>-<rest>"; the longest configured prefix that matches wins. */
export function productFor(cfg: Config, key: string): ProductEntry | null {
  for (const [prefix, entry] of cfg.products) if (key.startsWith(`${prefix}-`)) return entry;
  return null;
}

export interface LeaseRequest {
  key: string;
  /** An offline key: longer caps (OFFLINE_TTL_MONTHLY, OFFLINE_TTL_YEARLY), only for OFFLINE_PRODUCTS. */
  offline: boolean;
}

/**
 * The request body, or null when it is not `{"key": "<non-empty string without spaces>"}` with an optional boolean
 * `offline`.
 */
export function readRequest(body: unknown): LeaseRequest | null {
  if (!body || typeof body !== "object" || Array.isArray(body)) return null;
  const { key, offline } = body as { key?: unknown; offline?: unknown };
  if (typeof key !== "string") return null;
  if (offline !== undefined && typeof offline !== "boolean") return null;
  const k = key.trim();
  if (k.length === 0 || k.length > MAX_KEY_LENGTH || /\s/.test(k)) return null;
  return { key: k, offline: offline === true };
}

/**
 * SIGNING_KEY must be the private half of PUBLIC_KEYS[KID]. Otherwise every lease would fail in every product, so the
 * server refuses to sign (500) instead; /healthz reports it.
 */
export async function checkSigningKey(cfg: Config): Promise<void> {
  if ((await publicKeyOf(cfg.signingKey)) !== cfg.publicKeys[cfg.kid])
    throw new ConfigError(`SIGNING_KEY is not the private key of PUBLIC_KEYS.${cfg.kid}`);
}

export async function issueLease(cfg: Config, key: string, now: number, offline = false): Promise<LeaseOutcome> {
  await checkSigningKey(cfg);

  // 1. Prefix -> product -> benefit id. Offline keys only for OFFLINE_PRODUCTS.
  const entry = productFor(cfg, key);
  if (!entry) return { status: 400, body: { error: "unknown_prefix" } };
  if (offline && !cfg.offlineProducts.has(entry.product)) return { status: 400, body: { error: "unknown_prefix" } };

  // 2. Polar validates the key against our organization and the product's benefit.
  const validated = await validateKey(cfg, key, entry.benefit_id);
  if (validated === "malformed") return { status: 400, body: { error: "malformed" } };
  if (validated === "no_access") return { status: 403, body: { error: "no_access" } };

  // 3. The customer's live grants of that benefit, each with its subscription.
  const grants = await listGrants(cfg, validated.customer_id, entry.benefit_id);
  const ttl = { leaseTtl: cfg.leaseTtl, pastDueTtl: cfg.pastDueTtl, offlineMonthlyTtl: cfg.offlineMonthlyTtl, offlineYearlyTtl: cfg.offlineYearlyTtl };
  const expiries = await Promise.all(
    grants.map(async (g) => {
      if (!g.subscription_id) return expiryFor(null, now, ttl, offline); // manual grant
      const sub = await getSubscription(cfg, g.subscription_id);
      return sub ? expiryFor(sub, now, ttl, offline) : null;
    }),
  );

  // 4. The grant that ends latest decides. No grant that still gives access -> no lease.
  const best = latest(expiries);
  if (!best) return { status: 403, body: { error: "no_access" } };

  // 5. Sign.
  const holder: LeasePayload["holder"] = {};
  const name = validated.customer.name?.trim();
  if (name) holder.name = name;
  const masked = maskEmail(validated.customer.email);
  if (masked) holder.email_masked = masked;

  const payload: LeasePayload = {
    v: 1,
    env: cfg.env,
    lic: validated.id,
    products: [entry.product],
    holder,
    basis: best.basis,
    iat: now,
    exp: best.exp,
  };
  const lease = await signJws({ alg: "EdDSA", typ: cfg.leaseTyp, kid: cfg.kid }, { ...payload }, await signingKey(cfg.signingKey));
  return { status: 200, body: { lease, expires_at: new Date(best.exp * 1000).toISOString().replace(".000Z", "Z") } };
}
