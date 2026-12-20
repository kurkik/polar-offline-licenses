/** The expiry table and the offline-key caps (docs/issuing.md, "Expiry"). Pure: no I/O. */
import type { Subscription } from "./polar";

export type Basis = "renewing" | "period_end" | "trial" | "past_due" | "manual";

export interface Expiry {
  /** Unix seconds. */
  exp: number;
  basis: Basis;
}

export interface Ttls {
  leaseTtl: number;
  pastDueTtl: number;
  /** Offline-key cap for monthly (and any non-yearly) subscriptions. */
  offlineMonthlyTtl?: number;
  /** Offline-key cap for yearly subscriptions. */
  offlineYearlyTtl?: number;
}

function seconds(iso: string | null | undefined): number | null {
  if (!iso) return null;
  const ms = Date.parse(iso);
  return Number.isNaN(ms) ? null : Math.floor(ms / 1000);
}

/**
 * Expiry granted by one benefit grant. `sub` is the grant's subscription, or null for a grant without one
 * (a manual grant). Returns null when the grant gives no lease: a subscription in any other status
 * (canceled, unpaid, paused, incomplete…), or one whose end is already past.
 */
export function expiryFor(sub: Subscription | null, now: number, ttl: Ttls, offline = false): Expiry | null {
  const regular = regularExpiry(sub, now, ttl);
  return offline ? offlineExpiry(regular, sub, now, ttl) : regular;
}

/**
 * Offline key: a renewing or ending subscription may run up to the offline cap (15 days monthly, 90 days yearly),
 * never past its paid-through date. An offline key is never shorter than the regular lease, so a renewing
 * subscription close to its renewal still gets the regular 15 days. Trials, past-due and manual grants keep the
 * regular expiry.
 */
function offlineExpiry(regular: Expiry | null, sub: Subscription | null, now: number, ttl: Ttls): Expiry | null {
  if (!regular || !sub || (regular.basis !== "renewing" && regular.basis !== "period_end")) return regular;
  const cap = sub.recurring_interval === "year" ? ttl.offlineYearlyTtl : ttl.offlineMonthlyTtl;
  if (!cap) return regular;
  const paidThrough = regular.basis === "period_end" ? (seconds(sub.ends_at) ?? seconds(sub.current_period_end)) : seconds(sub.current_period_end);
  if (paidThrough === null) return regular;
  const exp = Math.min(now + cap, paidThrough);
  return exp > regular.exp ? { exp, basis: regular.basis } : regular;
}

function regularExpiry(sub: Subscription | null, now: number, ttl: Ttls): Expiry | null {
  const full = now + ttl.leaseTtl;
  let result: Expiry | null;
  if (sub === null) {
    result = { exp: full, basis: "manual" };
  } else if (sub.status === "active") {
    if (sub.cancel_at_period_end || sub.pause_at_period_end || sub.ends_at) {
      const end = seconds(sub.ends_at) ?? seconds(sub.current_period_end);
      result = end === null ? null : { exp: Math.min(full, end), basis: "period_end" };
    } else {
      result = { exp: full, basis: "renewing" };
    }
  } else if (sub.status === "trialing") {
    // trial_end is set on every trialing subscription; current_period_end is the same instant, kept as a fallback.
    const end = seconds(sub.trial_end) ?? seconds(sub.current_period_end);
    result = end === null ? null : { exp: Math.min(full, end), basis: "trial" };
  } else if (sub.status === "past_due") {
    result = { exp: Math.min(full, now + ttl.pastDueTtl), basis: "past_due" };
  } else {
    result = null;
  }
  return result && result.exp > now ? result : null;
}

/** The grant that ends latest wins. On a tie the first one listed wins. */
export function latest(expiries: Array<Expiry | null>): Expiry | null {
  let best: Expiry | null = null;
  for (const e of expiries) if (e && (!best || e.exp > best.exp)) best = e;
  return best;
}
