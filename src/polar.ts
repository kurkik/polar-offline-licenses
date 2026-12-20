/**
 * The three Polar calls the server makes (docs/issuing.md, arazzo/issue-offline-key.arazzo.yaml). Field names checked
 * against the Polar OpenAPI spec (https://api.polar.sh/openapi.json),
 * API version 2027-01 (sent as the Polar-Version header, configurable as POLAR_VERSION).
 */
import type { Config } from "./config";

/** Polar did not answer in a way we can rely on: the client keeps its lease and retries later (5xx). */
export class UpstreamError extends Error {}

/** Fields of the validate response we use. */
export interface ValidatedKey {
  /** License key id: goes into the lease as `lic`. */
  id: string;
  customer_id: string;
  customer: { name?: string | null; email?: string | null };
}

/** Fields of a benefit grant we use. */
export interface BenefitGrant {
  id: string;
  is_granted: boolean;
  is_revoked?: boolean;
  benefit_id: string;
  subscription_id: string | null;
}

export type SubscriptionStatus =
  | "incomplete"
  | "incomplete_expired"
  | "trialing"
  | "active"
  | "past_due"
  | "canceled"
  | "unpaid"
  | "paused"
  | "trial_ended";

/** Fields of a subscription we use. Times are ISO 8601 date-times. */
export interface Subscription {
  id: string;
  status: SubscriptionStatus | string;
  current_period_end: string | null;
  trial_end: string | null;
  cancel_at_period_end: boolean;
  pause_at_period_end?: boolean;
  ends_at: string | null;
  /** day, week, month or year: decides the offline-key cap. */
  recurring_interval?: string;
}

const TIMEOUT_MS = 10_000;

async function call(cfg: Config, method: "GET" | "POST", path: string, opts: { body?: unknown; auth: boolean }): Promise<Response> {
  const headers: Record<string, string> = { Accept: "application/json", "Polar-Version": cfg.polarVersion };
  if (opts.body !== undefined) headers["Content-Type"] = "application/json";
  if (opts.auth) headers.Authorization = `Bearer ${cfg.polarReadToken}`;
  try {
    return await fetch(cfg.polarApi + path, {
      method,
      headers,
      body: opts.body === undefined ? undefined : JSON.stringify(opts.body),
      signal: AbortSignal.timeout(TIMEOUT_MS),
    });
  } catch {
    throw new UpstreamError(`${method} ${path.split("?")[0]}: network error`);
  }
}

async function json<T>(res: Response, what: string): Promise<T> {
  try {
    return (await res.json()) as T;
  } catch {
    throw new UpstreamError(`${what}: response is not JSON`);
  }
}

/**
 * POST /v1/customer-portal/license-keys/validate, no token.
 * "no_access" when Polar says the key does not grant this benefit: unknown, revoked, disabled, expired, or another
 * organization's or benefit's key (Polar answers 404 for all of these). "malformed" when Polar rejects the request's
 * shape (422) and the complaint is about the key.
 */
export async function validateKey(cfg: Config, key: string, benefitId: string): Promise<ValidatedKey | "no_access" | "malformed"> {
  const res = await call(cfg, "POST", "/v1/customer-portal/license-keys/validate", {
    body: { key, organization_id: cfg.polarOrgId, benefit_id: benefitId },
    auth: false,
  });
  if (res.status === 404) {
    // Polar's "not found" is {"error": "ResourceNotFound", ...}. A bare 404 (a retired Polar-Version, a wrong route)
    // must not make clients delete their leases, so it counts as an upstream failure.
    const body = await res.json().catch(() => null) as { error?: unknown } | null;
    if (body?.error === "ResourceNotFound") return "no_access";
    throw new UpstreamError("validate: 404 without a Polar error body");
  }
  if (res.status === 422) {
    // Only a complaint about the key itself makes the key malformed. Any other field (organization_id, benefit_id)
    // is our configuration: an upstream failure, so clients keep their leases.
    const body = await res.json().catch(() => null) as { detail?: Array<{ loc?: unknown[] }> } | null;
    const aboutKey = Array.isArray(body?.detail) && body.detail.length > 0 && body.detail.every((d) => Array.isArray(d.loc) && d.loc.includes("key"));
    if (aboutKey) return "malformed";
    throw new UpstreamError("validate: 422 not about the key (check POLAR_ORG_ID and PRODUCTS)");
  }
  if (!res.ok) throw new UpstreamError(`validate: HTTP ${res.status}`);
  const v = await json<ValidatedKey>(res, "validate");
  if (!v?.id || !v.customer_id) throw new UpstreamError("validate: id or customer_id missing");
  return { id: v.id, customer_id: v.customer_id, customer: v.customer ?? {} };
}

/** GET /v1/benefit-grants/?customer_id=…&benefit_id=…&is_granted=true, all pages. */
export async function listGrants(cfg: Config, customerId: string, benefitId: string): Promise<BenefitGrant[]> {
  const grants: BenefitGrant[] = [];
  for (let page = 1; page <= 20; page++) {
    const q = new URLSearchParams({ customer_id: customerId, benefit_id: benefitId, is_granted: "true", limit: "100", page: String(page) });
    const res = await call(cfg, "GET", `/v1/benefit-grants/?${q}`, { auth: true });
    if (!res.ok) throw new UpstreamError(`benefit-grants: HTTP ${res.status}`);
    const body = await json<{ items?: BenefitGrant[]; pagination?: { max_page?: number } }>(res, "benefit-grants");
    if (!Array.isArray(body.items)) throw new UpstreamError("benefit-grants: items missing");
    grants.push(...body.items);
    if (page >= (body.pagination?.max_page ?? 1)) break;
  }
  return grants.filter((g) => g.is_granted && !g.is_revoked && g.benefit_id === benefitId);
}

/** GET /v1/subscriptions/{id}. Null when Polar no longer has it (404). */
export async function getSubscription(cfg: Config, id: string): Promise<Subscription | null> {
  const res = await call(cfg, "GET", `/v1/subscriptions/${encodeURIComponent(id)}`, { auth: true });
  if (res.status === 404) return null;
  if (!res.ok) throw new UpstreamError(`subscription: HTTP ${res.status}`);
  return json<Subscription>(res, "subscription");
}
