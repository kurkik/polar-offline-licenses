/**
 * POST /v1/lease, GET /v1/info and GET /healthz (openapi.yaml), served by Netlify Functions
 * (netlify/functions). Stateless: no storage, and nothing about a request (body, key, customer) is ever logged.
 * Rate limiting is Netlify's, configured on the lease function.
 */
import { CONFIG_FILE, ConfigError, environmentName, loadConfig, portalUrl, type ConfigFile, type Env } from "./config";
import { checkSigningKey, issueLease, readRequest } from "./lease";
import { UpstreamError } from "./polar";

const MAX_BODY_BYTES = 4096;

function reply(status: number, body: unknown, extra: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json", "Cache-Control": "no-store", ...extra },
  });
}

async function lease(request: Request, env: Env, now: number): Promise<Response> {
  const cfg = loadConfig(env);

  const text = await request.text();
  if (text.length > MAX_BODY_BYTES) return reply(400, { error: "malformed" });
  let body: unknown;
  try {
    body = JSON.parse(text);
  } catch {
    return reply(400, { error: "malformed" });
  }
  const req = readRequest(body);
  if (req === null) return reply(400, { error: "malformed" });

  const outcome = await issueLease(cfg, req.key, now, req.offline);
  return reply(outcome.status, outcome.body);
}

/** What the offline-key page needs: public settings only, never ids, secrets or the Polar API address. */
export function info(env: Env, file: ConfigFile = CONFIG_FILE) {
  const name = environmentName(env) ?? null;
  const settings = name ? file.environments[name] : undefined;
  const offline = (env.OFFLINE_PRODUCTS ?? settings?.OFFLINE_PRODUCTS)?.split(",").map((s) => s.trim()).filter(Boolean);
  const prefixes = Object.entries(settings?.PRODUCTS ?? {})
    .filter(([, e]) => !offline || offline.includes(e.product))
    .map(([prefix]) => prefix);
  const rawKeys = env.PUBLIC_KEYS ?? settings?.PUBLIC_KEYS ?? {};
  const publicKeys = typeof rawKeys === "string" ? (JSON.parse(rawKeys) as Record<string, string>) : rawKeys;
  return {
    env: name,
    portal_url: portalUrl(env, file),
    offline_prefixes: prefixes,
    kid: env.KID ?? settings?.KID ?? null,
    public_keys: publicKeys,
    page: file.page,
    products: file.products,
  };
}

/** Whether this deployment can sign: settings complete and SIGNING_KEY matching PUBLIC_KEYS[KID]. Says why not, never how. */
async function health(env: Env): Promise<Response> {
  const name = environmentName(env) ?? null;
  try {
    const cfg = loadConfig(env);
    await checkSigningKey(cfg);
    return reply(200, { ok: true, env: name, kid: cfg.kid });
  } catch (e) {
    const problem = e instanceof ConfigError && e.message.startsWith("SIGNING_KEY is not") ? "signing_key_mismatch" : "misconfigured";
    console.error(`healthz: ${problem}`);
    return reply(503, { ok: false, env: name, problem });
  }
}

export async function handle(request: Request, env: Env, now = Math.floor(Date.now() / 1000)): Promise<Response> {
  const { pathname } = new URL(request.url);
  try {
    if (pathname === "/v1/lease") {
      if (request.method !== "POST") return reply(405, { error: "method_not_allowed" }, { Allow: "POST" });
      return await lease(request, env, now);
    }
    if (pathname === "/v1/info") {
      if (request.method !== "GET") return reply(405, { error: "method_not_allowed" }, { Allow: "GET" });
      return reply(200, info(env), { "Cache-Control": "public, max-age=300" });
    }
    if (pathname === "/healthz") {
      if (request.method !== "GET" && request.method !== "HEAD") return reply(405, { error: "method_not_allowed" }, { Allow: "GET" });
      return await health(env);
    }
    return reply(404, { error: "not_found" });
  } catch (e) {
    // Only the error class and its fixed message: never the request, the key or Polar's body.
    if (e instanceof UpstreamError) {
      console.error(`upstream: ${e.message}`);
      return reply(502, { error: "upstream" });
    }
    console.error(e instanceof ConfigError ? `config: ${e.message}` : `internal: ${(e as Error)?.name ?? "error"}`);
    return reply(500, { error: "internal" });
  }
}
