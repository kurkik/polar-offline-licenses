import { decodeBase64Url } from "./base64url.js";

/**
 * Why a token failed the check. The first failing step of docs/validating.md § The check gives the reason; the codes
 * are the same in every polar-offline-licenses SDK.
 */
export type Reason =
  | "malformed"
  | "unsupported_algorithm"
  | "unknown_key"
  | "bad_signature"
  | "unsupported_version"
  | "wrong_environment"
  | "no_accepted_product"
  | "issued_in_future"
  | "clock_set_back"
  | "expired";

/** Every {@link Reason}, in the order the check tests them. */
export const REASONS: readonly Reason[] = Object.freeze([
  "malformed",
  "unsupported_algorithm",
  "unknown_key",
  "bad_signature",
  "unsupported_version",
  "wrong_environment",
  "no_accepted_product",
  "issued_in_future",
  "clock_set_back",
  "expired",
]);

/** Who a lease belongs to, as the server put it in the `holder` claim. Products show it so a shared key is visible. */
export interface Holder {
  /** Polar's customer name; absent when the customer has none. */
  readonly name?: string;
  /** The masked email, e.g. `j•••@example.com` (claim `email_masked`). */
  readonly emailMasked?: string;
}

/**
 * The claims of a lease (an offline key) that passed the signature and type checks. Times are Unix seconds, by the
 * server's clock. See docs/offline-key-format.md.
 */
export interface Lease {
  /** Format version, always `1`. */
  readonly v: 1;
  /** The server deployment's environment, e.g. `production` or `sandbox`. */
  readonly env: string;
  /** Polar's id of the license key (never the key itself). */
  readonly lic: string;
  /** Product codes the lease unlocks. */
  readonly products: readonly string[];
  /** Who the lease belongs to. */
  readonly holder: Holder;
  /** Why `exp` is what it is: `renewing`, `period_end`, `trial`, `past_due`, `manual`, or a value added later. */
  readonly basis: string;
  /** Issued at, Unix seconds. */
  readonly iat: number;
  /** Not valid at or after this time, Unix seconds. */
  readonly exp: number;
  /** Every claim of the payload as sent, including ones this SDK doesn't know. */
  readonly claims: Readonly<Record<string, unknown>>;
}

/** The token passed the check. */
export interface Valid {
  readonly valid: true;
  /** The lease's claims. */
  readonly lease: Lease;
  /** The token as checked: trimmed of surrounding whitespace. */
  readonly token: string;
}

/** The token failed the check. */
export interface Invalid {
  readonly valid: false;
  /** The first step that failed. */
  readonly reason: Reason;
  /**
   * The lease's claims when the signature and claim types were fine and a later step failed (`wrong_environment` and
   * after), e.g. to say when an expired key ended. Absent otherwise.
   */
  readonly lease?: Lease;
}

/** The outcome of {@link Verifier.verify}. Narrow it with `result.valid`. */
export type VerifyResult = Valid | Invalid;

/** Settings of a {@link Verifier}. All are product settings; nothing is built in. */
export interface VerifierConfig {
  /**
   * Trusted signing keys: `kid` → raw 32-byte Ed25519 public key, base64url (the JWK `x` value). Ship the current and
   * the next key so the server can rotate.
   */
  readonly publicKeys: Readonly<Record<string, string>>;
  /** The only environment accepted, e.g. `production`, or `sandbox` in sandbox builds. */
  readonly env: string;
  /** A lease must name at least one of these products. */
  readonly acceptedProducts: readonly string[];
  /** Tolerance for `iat` in the future and for the clock-rollback check, in seconds. Default 300 (5 minutes). */
  readonly clockSkewSeconds?: number;
}

/** Default `CLOCK_SKEW`, in seconds. */
export const DEFAULT_CLOCK_SKEW_SECONDS = 300;

/** The holder as one line of text: `name (email_masked)`, whichever of the two exists, or an empty string. */
export function holderText(holder: Holder): string {
  const { name, emailMasked } = holder;
  if (name && emailMasked) return `${name} (${emailMasked})`;
  return name || emailMasked || "";
}

/**
 * Whether a token has the shape of an offline key: three non-empty base64url parts separated by dots. Anything else
 * given to a product is a license key. Does not check the token.
 */
export function looksLikeOfflineKey(value: string): boolean {
  return /^[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+$/.test(value.trim());
}

/** The current time in Unix seconds. */
export function unixNow(): number {
  return Math.floor(Date.now() / 1000);
}

type Json = Record<string, unknown>;

const isObject = (x: unknown): x is Json => typeof x === "object" && x !== null && !Array.isArray(x);
const isInt = (x: unknown): x is number => typeof x === "number" && Number.isSafeInteger(x);
const isOptionalString = (x: unknown) => x === undefined || typeof x === "string";

function parseJson(bytes: Uint8Array): unknown {
  try {
    return JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(bytes));
  } catch {
    return undefined;
  }
}

function toLease(claims: Json): Lease | undefined {
  const { env, lic, products, holder, basis, iat, exp } = claims;
  if (
    typeof env !== "string" ||
    typeof lic !== "string" ||
    !Array.isArray(products) ||
    !products.every((p) => typeof p === "string") ||
    !isObject(holder) ||
    !isOptionalString(holder.name) ||
    !isOptionalString(holder.email_masked) ||
    typeof basis !== "string" ||
    !isInt(iat) ||
    !isInt(exp)
  ) {
    return undefined;
  }
  const h: { name?: string; emailMasked?: string } = {};
  if (typeof holder.name === "string") h.name = holder.name;
  if (typeof holder.email_masked === "string") h.emailMasked = holder.email_masked;
  return Object.freeze({
    v: 1,
    env,
    lic,
    products: Object.freeze([...(products as string[])]),
    holder: Object.freeze(h),
    basis,
    iat,
    exp,
    claims: Object.freeze(claims),
  });
}

const ED25519 = { name: "Ed25519" } as const;

/**
 * Checks offline keys and leases, with no network and no disk: docs/validating.md § The check. Safe to share; keep one
 * per configuration, since it caches the imported public keys.
 *
 * @example
 * ```ts
 * const verifier = new Verifier({ publicKeys: { "production-2027-01": "…" }, env: "production", acceptedProducts: ["all", "cli"] });
 * const result = await verifier.verify(token);
 * if (result.valid) console.log(`Licensed to ${holderText(result.lease.holder)}`);
 * else console.error(`License refused: ${result.reason}`);
 * ```
 */
export class Verifier {
  readonly #keys: ReadonlyMap<string, Uint8Array<ArrayBuffer>>;
  readonly #imported = new Map<string, Promise<CryptoKey | undefined>>();
  readonly #env: string;
  readonly #accepted: ReadonlySet<string>;
  readonly #skew: number;

  /**
   * @param config the trusted keys, environment and products.
   * @throws TypeError when a public key is not 32 bytes of base64url, or the clock skew is not a non-negative integer.
   */
  constructor(config: VerifierConfig) {
    const keys = new Map<string, Uint8Array<ArrayBuffer>>();
    for (const [kid, x] of Object.entries(config.publicKeys)) {
      const raw = decodeBase64Url(x);
      if (!raw || raw.length !== 32) throw new TypeError(`public key ${kid} is not 32 bytes of unpadded base64url`);
      keys.set(kid, raw);
    }
    const skew = config.clockSkewSeconds ?? DEFAULT_CLOCK_SKEW_SECONDS;
    if (!Number.isSafeInteger(skew) || skew < 0) throw new TypeError("clockSkewSeconds must be a non-negative integer");
    this.#keys = keys;
    this.#env = config.env;
    this.#accepted = new Set(config.acceptedProducts);
    this.#skew = skew;
  }

  /**
   * Runs the check. Never throws for a bad token: every failure is an {@link Invalid} with its reason.
   *
   * @param token an offline key or cached lease; surrounding whitespace is trimmed.
   * @param now the current time in Unix seconds. Default: the system clock.
   * @param lastSeen the latest time a check passed, Unix seconds, or `null` when unknown (see `LastSeen` in
   *   `polar-offline-licenses/node`). Used to detect a clock set back.
   */
  async verify(token: string, now: number = unixNow(), lastSeen: number | null = null): Promise<VerifyResult> {
    const invalid = (reason: Reason, lease?: Lease): Invalid => (lease ? { valid: false, reason, lease } : { valid: false, reason });
    const trimmed = token.trim();
    const parts = trimmed.split(".");
    if (parts.length !== 3) return invalid("malformed");
    const [h, p, s] = parts as [string, string, string];
    const header = decodeBase64Url(h);
    const payload = decodeBase64Url(p);
    const signature = decodeBase64Url(s);
    if (!header || !payload || !signature) return invalid("malformed");

    const head = parseJson(header);
    if (!isObject(head)) return invalid("malformed");
    if (head.alg !== "EdDSA") return invalid("unsupported_algorithm");
    const kid = head.kid;
    if (typeof kid !== "string" || !this.#keys.has(kid)) return invalid("unknown_key");

    if (!(await this.#signatureValid(kid, signature, `${h}.${p}`))) return invalid("bad_signature");

    const claims = parseJson(payload);
    if (!isObject(claims)) return invalid("malformed");
    if (claims.v !== 1) return invalid("unsupported_version");
    const lease = toLease(claims);
    if (!lease) return invalid("malformed");
    if (lease.env !== this.#env) return invalid("wrong_environment", lease);
    if (!lease.products.some((x) => this.#accepted.has(x))) return invalid("no_accepted_product", lease);
    if (lease.iat > now + this.#skew) return invalid("issued_in_future", lease);
    if (lastSeen !== null && now < lastSeen - this.#skew) return invalid("clock_set_back", lease);
    if (now >= lease.exp) return invalid("expired", lease);
    return { valid: true, lease, token: trimmed };
  }

  async #signatureValid(kid: string, signature: Uint8Array<ArrayBuffer>, signed: string): Promise<boolean> {
    if (signature.length !== 64) return false;
    const key = await this.#key(kid);
    if (!key) return false;
    try {
      return await crypto.subtle.verify(ED25519, key, signature, new TextEncoder().encode(signed));
    } catch {
      return false;
    }
  }

  #key(kid: string): Promise<CryptoKey | undefined> {
    let key = this.#imported.get(kid);
    if (!key) {
      const raw = this.#keys.get(kid) as Uint8Array<ArrayBuffer>;
      key = crypto.subtle.importKey("raw", raw, ED25519, false, ["verify"]).then(
        (k) => k,
        () => undefined,
      );
      this.#imported.set(kid, key);
    }
    return key;
  }
}
