#!/usr/bin/env node
// Creates (or repairs) the Polar SANDBOX customers and license keys that the SDK integration tests use, and writes
// their keys to a local env file outside the repository. Safe to run again: fixtures are found by external_id.
//
//   read -rs POLAR_SANDBOX_TOKEN && export POLAR_SANDBOX_TOKEN
//   node sdk/testdata/sandbox-fixtures.mjs --email you@example.com \
//     [--trial-product <recurring product id whose trial needs no card>] [--config licensing.config.json] \
//     [--env sandbox] [--out ~/.config/polar-offline-licenses/sandbox-it.env] [--prefix pol-it]
//
// Why --email must be a member of your sandbox organization
//   Every Polar customer needs an email address. The sandbox delivers customer-facing mail (receipts, trial and
//   renewal notices) only to members of the organization, and it accepts sub-addresses:
//   https://polar.sh/docs/integrate/sandbox#limitations (members: sandbox.polar.sh → Settings → Members).
//   So each test customer gets a sub-address of that member's email, e.g. you+pol-it-active@example.com: unique per
//   customer, and anything the sandbox sends lands in a mailbox you read instead of bouncing. The address is only sent
//   to the Polar API; this script does not write it anywhere. POL_IT_EMAIL works instead of --email.
//
// Token: an organization access token created in the sandbox (https://polar.sh/docs/integrate/oat), with scopes
//   customers:write, subscriptions:write, products:read, benefits:write, license_keys:write.
//   An organization token acts for its own organization only, so requests carry no organization_id; the script checks
//   that the config's benefits belong to that organization before changing anything.
//   Only sandbox-api.polar.sh is accepted, so production is never touched.
//
// What it does in Polar, per fixture (sdk/TESTING.md lists them):
//   - creates the customer, or finds it by external_id: https://polar.sh/docs/api-reference/2027-01/customers/create-customer
//   - grants the license-key benefit by hand, without an order (a manual grant lasts until revoked):
//     https://polar.sh/docs/features/benefits/introduction#grant-or-revoke-a-benefit-manually
//   - or, for the trial, subscribes the customer to a product whose trial needs no payment method (no order, no email
//     from the API call): https://polar.sh/docs/api-reference/2027-01/subscriptions/create-subscription
//   - sets the key's status (granted, disabled, revoked): https://polar.sh/docs/features/benefits/license-keys
//
// Output: fixture names and states only. License keys go to --out (mode 600), never to stdout. A fixture that fails
// keeps the key the file already had.
import { existsSync, readFileSync, writeFileSync, mkdirSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { homedir } from "node:os";

const args = process.argv.slice(2);
const arg = (name, fallback) => {
  const i = args.indexOf(`--${name}`);
  return i >= 0 ? args[i + 1] : fallback;
};
const home = (p) => (p.startsWith("~/") ? resolve(homedir(), p.slice(2)) : resolve(p));

const token = process.env.POLAR_SANDBOX_TOKEN;
if (!token) fail("set POLAR_SANDBOX_TOKEN to an organization access token created in the sandbox");
const config = JSON.parse(readFileSync(home(arg("config", "licensing.config.json")), "utf8"));
const env = config.environments?.[arg("env", "sandbox")];
if (!env) fail(`no environment "${arg("env", "sandbox")}" in the config`);
const api = env.POLAR_API.replace(/\/$/, "");
if (new URL(api).host !== "sandbox-api.polar.sh") fail(`refusing ${api}: this script only works on sandbox-api.polar.sh`);
const out = home(arg("out", "~/.config/polar-offline-licenses/sandbox-it.env"));
const email = arg("email", process.env.POL_IT_EMAIL);
const at = email?.lastIndexOf("@") ?? -1;
if (!email || at <= 0 || at === email.length - 1 || /\s/.test(email))
  fail("set --email (or POL_IT_EMAIL) to the email of a member of your sandbox organization, e.g. you@example.com");
const [local, domain] = [email.slice(0, at).split("+")[0], email.slice(at + 1)];
const fixtureEmail = (externalId) => `${local}+${externalId}@${domain}`;
const prefix = arg("prefix", "pol-it");
const trialProduct = arg("trial-product");

/** product code -> benefit id, from the config's PRODUCTS. */
const benefits = Object.fromEntries(Object.values(env.PRODUCTS).map((p) => [p.product, p.benefit_id]));

// Each fixture: a customer, how it gets its license key, and the state the key must end in.
// Product codes come from the config: edit this list for your own products.
const FIXTURES = [
  { id: "active", product: "all", status: "granted", why: "license active: online and offline leases are issued" },
  { id: "cli-only", product: "cli", status: "granted", why: "issued, but rejected by an SDK that accepts only all/review" },
  { id: "asyncapi", product: "asyncapi", status: "granted", why: "online lease only: not an offline product" },
  { id: "ended", product: "review", status: "disabled", why: "license ended: 403, the cached lease is deleted" },
  { id: "revoked", product: "review", status: "revoked", why: "license revoked (refund): 403, the cached lease is deleted" },
  { id: "trial", trial: true, status: "granted", why: "trial subscription: lease basis is trial" },
];

function fail(message) {
  console.error(`sandbox-fixtures: ${message}`);
  process.exit(1);
}

async function polar(method, path, body) {
  const res = await fetch(`${api}${path}`, {
    method,
    headers: {
      authorization: `Bearer ${token}`,
      accept: "application/json",
      "polar-version": env.POLAR_VERSION,
      ...(body ? { "content-type": "application/json" } : {}),
    },
    body: body ? JSON.stringify(body) : undefined,
  });
  if (res.status === 404 && method === "GET") return null;
  const text = await res.text();
  if (!res.ok) throw new Error(`${method} ${path.split("?")[0]} -> ${res.status} ${text.slice(0, 300)}`);
  return text ? JSON.parse(text) : null;
}

/** The token's organization must own the config's benefits; otherwise nothing is changed. */
async function checkOrganization() {
  for (const [product, id] of Object.entries(benefits)) {
    const benefit = await polar("GET", `/v1/benefits/${id}`);
    if (!benefit) fail(`benefit ${id} (${product}) is not in the token's organization: is this the right sandbox token and config?`);
    if (benefit.type !== "license_keys") fail(`benefit ${id} (${product}) is a ${benefit.type} benefit, not license_keys`);
  }
}

async function customer(fx) {
  const externalId = `${prefix}-${fx.id}`;
  const wanted = fixtureEmail(externalId);
  const found = await polar("GET", `/v1/customers/external/${encodeURIComponent(externalId)}`);
  if (found) {
    if ((found.email ?? "").toLowerCase() === wanted.toLowerCase()) return found;
    return polar("PATCH", `/v1/customers/${found.id}`, { email: wanted });
  }
  return polar("POST", "/v1/customers/", { email: wanted, name: `Test ${fx.id}`, external_id: externalId });
}

async function keysOf(customerId, benefitId) {
  const keys = [];
  for (let page = 1; ; page++) {
    const r = await polar("GET", `/v1/license-keys/?benefit_id=${benefitId}&limit=100&page=${page}`);
    keys.push(...r.items.filter((k) => k.customer_id === customerId));
    if (page >= r.pagination.max_page) return keys;
  }
}

/** The customer's key for the benefit; a granted one first (an ended trial leaves its old key behind). */
async function waitForKey(customerId, benefitId) {
  for (let i = 0; i < 20; i++) {
    const keys = await keysOf(customerId, benefitId);
    const key = keys.find((k) => k.status === "granted") ?? keys[0];
    if (key) return key;
    await new Promise((r) => setTimeout(r, 1500));
  }
  throw new Error("no license key appeared within 30 s");
}

async function grantManually(c, benefitId) {
  const grants = await polar("GET", `/v1/benefit-grants/?customer_id=${c.id}&benefit_id=${benefitId}&limit=100`);
  if (!grants.items.some((g) => g.is_granted)) await polar("POST", "/v1/benefit-grants/", { customer_id: c.id, benefit_id: benefitId });
}

async function trialBenefit(c) {
  if (!trialProduct) return null;
  const product = await polar("GET", `/v1/products/${trialProduct}`);
  if (!product) throw new Error(`product ${trialProduct} is not in the token's organization`);
  const benefit = product.benefits.find((b) => b.type === "license_keys");
  if (!benefit) throw new Error("the trial product has no license_keys benefit");
  const subs = await polar("GET", `/v1/subscriptions/?customer_id=${c.id}&product_id=${trialProduct}&active=true&limit=100`);
  if (!subs.items.length) await polar("POST", "/v1/subscriptions/", { customer_id: c.id, product_id: trialProduct });
  return benefit.id;
}

/** KEY=value lines already in the output file, kept for fixtures that fail this time. */
function previous() {
  if (!existsSync(out)) return {};
  return Object.fromEntries(
    readFileSync(out, "utf8").split("\n").filter((l) => /^POL_IT_KEY_[A-Z_]+=/.test(l)).map((l) => [l.slice(0, l.indexOf("=")), l.slice(l.indexOf("=") + 1)]),
  );
}

await checkOrganization();
const keys = previous();
let changed = 0;
for (const fx of FIXTURES) {
  const name = `POL_IT_KEY_${fx.id.toUpperCase().replace(/-/g, "_")}`;
  try {
    const c = await customer(fx);
    const benefitId = fx.trial ? await trialBenefit(c) : benefits[fx.product];
    if (!benefitId) {
      console.log(`- ${fx.id}: skipped (${fx.trial ? "no --trial-product" : `no product "${fx.product}" in the config`})`);
      continue;
    }
    if (!fx.trial) await grantManually(c, benefitId);
    let key = await waitForKey(c.id, benefitId);
    // A trial's key belongs to its subscription and stays granted; manual fixtures are switched to their target state.
    if (key.status !== fx.status) key = await polar("PATCH", `/v1/license-keys/${key.id}`, { status: fx.status });
    keys[name] = key.key;
    changed++;
    console.log(`- ${fx.id}: ${key.status} (${fx.why})`);
  } catch (e) {
    console.log(`- ${fx.id}: FAILED ${e.message}${keys[name] ? " (previous key kept)" : ""}`);
    process.exitCode = 1;
  }
}
if (changed === 0 && Object.keys(keys).length === 0) {
  console.log(`no keys: ${out} not written`);
} else {
  const lines = [
    "# Written by sdk/testdata/sandbox-fixtures.mjs. Sandbox license keys for the SDK integration tests. Keep private.",
    `# ${new Date().toISOString()}`,
    ...Object.entries(keys).sort().map(([k, v]) => `${k}=${v}`),
  ];
  mkdirSync(dirname(out), { recursive: true, mode: 0o700 });
  writeFileSync(out, lines.join("\n") + "\n", { mode: 0o600 });
  console.log(`keys written to ${out}`);
}
