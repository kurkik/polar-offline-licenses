/**
 * Builds sdk/testdata/vectors.json: the cases every SDK must pass (docs/validating.md, "The check").
 *
 *   node sdk/testdata/generate.ts          # rewrites vectors.json
 *
 * The signing keys below are TEST ONLY. Their seeds are public on purpose (SHA-256 of a fixed text), so anyone can
 * regenerate the file and check it. No product may ever trust kid "test-1" or "test-2" outside its tests.
 * Ed25519 is deterministic, so the same inputs always give the same file; test/vectors.test.ts fails when it is stale.
 */
import { createHash } from "node:crypto";
import { base64url, signJws } from "../../src/jws.ts";

const PKCS8_PREFIX = "302e020100300506032b657004220420";

/** The order of the check: the first step that fails decides the reason. */
export const REASONS = [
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
] as const;
type Reason = (typeof REASONS)[number];

const SEEDS = {
  "test-1": "polar-offline-licenses test-1 (public, test only)",
  "test-2": "polar-offline-licenses test-2 (public, test only)",
  // Not trusted by the vectors: signs tokens that must fail with unknown_key or bad_signature.
  "test-x": "polar-offline-licenses test-x (public, test only)",
} as const;
type Kid = keyof typeof SEEDS;

const NOW = 1_798_761_600; // 2027-01-01T00:00:00Z
const DAY = 86_400;
const SKEW = 300;
const ENV = "test";
const ACCEPTED = ["all", "review"];

const encoder = new TextEncoder();

async function keys() {
  const out = {} as Record<Kid, { privateKey: CryptoKey; x: string }>;
  for (const kid of Object.keys(SEEDS) as Kid[]) {
    const seed = createHash("sha256").update(SEEDS[kid]).digest();
    const pkcs8 = Buffer.concat([Buffer.from(PKCS8_PREFIX, "hex"), seed]);
    const privateKey = await crypto.subtle.importKey("pkcs8", pkcs8, { name: "Ed25519" }, true, ["sign"]);
    const jwk = await crypto.subtle.exportKey("jwk", privateKey);
    out[kid] = { privateKey, x: jwk.x! };
  }
  return out;
}

type Keys = Awaited<ReturnType<typeof keys>>;

function claims(extra: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    v: 1,
    env: ENV,
    lic: "00000000-0000-4000-8000-000000000001",
    products: ["all"],
    holder: { name: "Jane D.", email_masked: "j•••@example.com" },
    basis: "renewing",
    iat: NOW - 3600,
    exp: NOW + 15 * DAY,
    ...extra,
  };
}

function header(kid: string | undefined, extra: Record<string, unknown> = {}): Record<string, unknown> {
  const h: Record<string, unknown> = { alg: "EdDSA", typ: "offline-lease+jwt" };
  if (kid !== undefined) h.kid = kid;
  return { ...h, ...extra };
}

/** Signs exact base64url parts, for payloads that are not JSON. */
async function signParts(h: string, p: string, key: CryptoKey): Promise<string> {
  const sig = new Uint8Array(await crypto.subtle.sign({ name: "Ed25519" }, key, encoder.encode(`${h}.${p}`)));
  return `${h}.${p}.${base64url(sig)}`;
}

const b64 = (value: unknown) => base64url(encoder.encode(typeof value === "string" ? value : JSON.stringify(value)));

function holderText(holder: { name?: string; email_masked?: string }): string {
  if (holder.name && holder.email_masked) return `${holder.name} (${holder.email_masked})`;
  return holder.name ?? holder.email_masked ?? "";
}

interface Case {
  name: string;
  description: string;
  token: string;
  now: number;
  last_seen: number | null;
  env: string;
  accepted_products: string[];
  expected: { valid: true; lease: Record<string, unknown>; holder_text: string } | { valid: false; reason: Reason };
}

export async function buildVectors() {
  const k: Keys = await keys();
  const sign = (h: Record<string, unknown>, p: Record<string, unknown>, by: Kid = "test-1") => signJws(h, p, k[by].privateKey);
  const cases: Case[] = [];
  const base = { now: NOW, last_seen: null as number | null, env: ENV, accepted_products: ACCEPTED };
  const ok = (name: string, description: string, token: string, lease: Record<string, unknown>, over: Partial<Case> = {}) =>
    cases.push({
      name, description, token, ...base, ...over,
      expected: { valid: true, lease, holder_text: holderText(lease.holder as { name?: string; email_masked?: string }) },
    });
  const no = (name: string, description: string, token: string, reason: Reason, over: Partial<Case> = {}) =>
    cases.push({ name, description, token, ...base, ...over, expected: { valid: false, reason } });

  // Valid
  const basic = claims();
  const basicToken = await sign(header("test-1"), basic);
  ok("valid", "A regular lease for product all", basicToken, basic);
  ok("valid_second_key", "Signed by the second trusted key (rotation)", await sign(header("test-2"), basic, "test-2"), basic);
  const unknownClaims = claims({ future_claim: { nested: [1, 2] }, basis: "some_future_basis" });
  ok("valid_unknown_claims", "Unknown claims, unknown basis and unknown header fields are ignored",
    await sign(header("test-1", { x_future: true }), unknownClaims), unknownClaims);
  ok("valid_other_typ", "typ is informational and not checked", await sign(header("test-1", { typ: "something-else" }), basic), basic);
  const noName = claims({ holder: { email_masked: "j•••@example.com" } });
  ok("valid_holder_without_name", "Holder line falls back to the masked email", await sign(header("test-1"), noName), noName);
  const emptyHolder = claims({ holder: {} });
  ok("valid_empty_holder", "An empty holder gives an empty holder text", await sign(header("test-1"), emptyHolder), emptyHolder);
  const unicode = claims({ holder: { name: "Zoë Łukasiewicz-Ñúñez 李", email_masked: "z•••@例え.jp" } });
  ok("valid_unicode_holder", "Holder text is UTF-8", await sign(header("test-1"), unicode), unicode);
  const iatEdge = claims({ iat: NOW + SKEW });
  ok("valid_iat_at_skew", "iat exactly CLOCK_SKEW ahead is accepted", await sign(header("test-1"), iatEdge), iatEdge);
  ok("valid_last_seen_at_skew", "now exactly CLOCK_SKEW before last_seen is accepted", basicToken, basic, { last_seen: NOW + SKEW });
  ok("valid_last_seen_past", "last_seen in the past", basicToken, basic, { last_seen: NOW - DAY });
  const expEdge = claims({ exp: NOW + 1 });
  ok("valid_one_second_left", "now = exp - 1 is still valid", await sign(header("test-1"), expEdge), expEdge);
  ok("valid_surrounding_whitespace", "Surrounding whitespace (a file ending in a newline) is trimmed", ` \t${basicToken}\r\n`, basic);
  const several = claims({ products: ["cli", "review"] });
  ok("valid_one_product_accepted", "One accepted product is enough", await sign(header("test-1"), several), several, { accepted_products: ["review"] });

  // malformed: the token's structure, before anything else
  no("malformed_empty", "Empty token", "", "malformed");
  no("malformed_two_parts", "Two parts", basicToken.split(".").slice(0, 2).join("."), "malformed");
  no("malformed_four_parts", "Four parts", `${basicToken}.AAAA`, "malformed");
  no("malformed_empty_signature", "Third part empty", basicToken.split(".").slice(0, 2).join(".") + ".", "malformed");
  no("malformed_not_base64url", "A part with characters outside base64url", basicToken.replace(".", ".*"), "malformed");
  no("malformed_padding", "base64url must not be padded", `${b64(header("test-1"))}=.${basicToken.split(".")[1]}.${basicToken.split(".")[2]}`, "malformed");
  no("malformed_header_not_json", "Header is not JSON", `${b64("not json")}.${basicToken.split(".")[1]}.${basicToken.split(".")[2]}`, "malformed");
  no("malformed_header_array", "Header is a JSON array", `${b64(["EdDSA"])}.${basicToken.split(".")[1]}.${basicToken.split(".")[2]}`, "malformed");
  no("malformed_payload_not_json", "Correctly signed, but the payload is not JSON",
    await signParts(b64(header("test-1")), b64("not json"), k["test-1"].privateKey), "malformed");
  no("malformed_exp_string", "Correctly signed, exp is a string", await sign(header("test-1"), claims({ exp: String(NOW + DAY) })), "malformed");
  no("malformed_iat_fraction", "Correctly signed, iat is not an integer", await sign(header("test-1"), claims({ iat: NOW - 0.5 })), "malformed");
  no("malformed_products_not_array", "Correctly signed, products is a string", await sign(header("test-1"), claims({ products: "all" })), "malformed");
  no("malformed_products_item", "Correctly signed, a product is not a string", await sign(header("test-1"), claims({ products: ["all", 1] })), "malformed");
  const missingExp = claims();
  delete missingExp.exp;
  no("malformed_missing_exp", "Correctly signed, exp missing", await sign(header("test-1"), missingExp), "malformed");
  no("malformed_holder_not_object", "Correctly signed, holder is a string", await sign(header("test-1"), claims({ holder: "Jane" })), "malformed");
  no("malformed_holder_name_not_string", "Correctly signed, holder.name is a number", await sign(header("test-1"), claims({ holder: { name: 1 } })), "malformed");

  // unsupported_algorithm
  no("alg_hs256", "alg other than EdDSA, even with a valid Ed25519 signature", await sign(header("test-1", { alg: "HS256" }), basic), "unsupported_algorithm");
  no("alg_none", "alg none", await sign(header("test-1", { alg: "none" }), basic), "unsupported_algorithm");
  const noAlg = header("test-1");
  delete noAlg.alg;
  no("alg_missing", "No alg", await sign(noAlg, basic), "unsupported_algorithm");

  // unknown_key
  no("kid_unknown", "Signed by a key whose kid is not trusted", await sign(header("test-x"), basic, "test-x"), "unknown_key");
  no("kid_missing", "No kid", await sign(header(undefined), basic), "unknown_key");

  // bad_signature
  const [h1, , s1] = basicToken.split(".");
  no("signature_payload_changed", "Payload replaced after signing (exp moved a year)", `${h1}.${b64(claims({ exp: NOW + 365 * DAY }))}.${s1}`, "bad_signature");
  no("signature_other_key", "kid test-1 but signed by another key", await sign(header("test-1"), basic, "test-x"), "bad_signature");
  no("signature_truncated", "Signature shorter than 64 bytes", `${h1}.${basicToken.split(".")[1]}.${s1!.slice(0, 40)}`, "bad_signature");

  // unsupported_version, wrong_environment, no_accepted_product
  no("version_2", "v = 2", await sign(header("test-1"), claims({ v: 2 })), "unsupported_version");
  no("version_string", "v must be the number 1", await sign(header("test-1"), claims({ v: "1" })), "unsupported_version");
  no("env_other", "A lease from another environment", await sign(header("test-1"), claims({ env: "production" })), "wrong_environment");
  no("products_none_accepted", "No accepted product", await sign(header("test-1"), claims({ products: ["asyncapi"] })), "no_accepted_product");
  no("products_empty", "Empty products", await sign(header("test-1"), claims({ products: [] })), "no_accepted_product");

  // time
  no("iat_in_future", "iat one second past CLOCK_SKEW", await sign(header("test-1"), claims({ iat: NOW + SKEW + 1 })), "issued_in_future");
  no("clock_set_back", "now more than CLOCK_SKEW before last_seen", basicToken, "clock_set_back", { last_seen: NOW + SKEW + 1 });
  no("expired_now", "now = exp", await sign(header("test-1"), claims({ exp: NOW })), "expired");
  no("expired_long_ago", "Expired a month ago", await sign(header("test-1"), claims({ iat: NOW - 45 * DAY, exp: NOW - 30 * DAY })), "expired");

  // order: the first failing step wins
  no("order_env_before_expiry", "Other environment and expired: wrong_environment", await sign(header("test-1"), claims({ env: "production", exp: NOW - DAY })), "wrong_environment");
  no("order_signature_before_expiry", "Bad signature and expired: bad_signature",
    `${h1}.${b64(claims({ exp: NOW - DAY }))}.${s1}`, "bad_signature");
  no("order_clock_before_expiry", "Clock set back and expired: clock_set_back", await sign(header("test-1"), claims({ exp: NOW - DAY })), "clock_set_back", { last_seen: NOW + DAY });

  const cacheKey = "KURKIK-REVIEW-0F1E2D3C-0000-4000-8000-00000000CAFE";
  return {
    description:
      "Cases every polar-offline-licenses SDK must pass. TEST-ONLY keys with public seeds: never trust them outside tests. " +
      "Regenerate with `node sdk/testdata/generate.ts`.",
    format: 1,
    clock_skew_seconds: SKEW,
    reasons: REASONS,
    public_keys: { "test-1": k["test-1"].x, "test-2": k["test-2"].x },
    verify: cases,
    holder_line: {
      description: "Holder text for each holder shape; products build their holder line around it.",
      cases: [
        { holder: { name: "Jane D.", email_masked: "j•••@example.com" }, text: "Jane D. (j•••@example.com)" },
        { holder: { email_masked: "j•••@example.com" }, text: "j•••@example.com" },
        { holder: { name: "Jane D." }, text: "Jane D." },
        { holder: {}, text: "" },
      ],
    },
    cache: {
      description: "docs/validating.md, Caching. The key is trimmed before hashing; the file name uses lowercase hex.",
      namespace: "review",
      key: `  ${cacheKey}\n`,
      sha256_hex: createHash("sha256").update(cacheKey).digest("hex"),
      file_name: `lease-review-${createHash("sha256").update(cacheKey).digest("hex")}.json`,
      file_content: { format: 1, lease: basicToken, renewal_attempted_at: NOW - DAY, last_result: "issued" },
      last_seen_file_name: "last-seen-review",
      last_seen_file_content: `${NOW}\n`,
    },
  };
}

if (import.meta.url === `file://${process.argv[1]}`) {
  const { writeFileSync } = await import("node:fs");
  const out = new URL("./vectors.json", import.meta.url);
  writeFileSync(out, JSON.stringify(await buildVectors(), null, 2) + "\n");
  console.log(`wrote ${out.pathname}`);
}
