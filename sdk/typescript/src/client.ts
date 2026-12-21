/**
 * The smallest part of the Fetch API the client uses. The global `fetch` of Node, Deno, Bun, Workers and browsers fits;
 * tests and products may pass their own.
 */
export type FetchLike = (
  url: string,
  init: {
    method: string;
    headers: Record<string, string>;
    body?: string;
    signal: AbortSignal;
  },
) => Promise<FetchResponseLike>;

/** The part of a Fetch `Response` the client reads. */
export interface FetchResponseLike {
  readonly status: number;
  text(): Promise<string>;
}

/** Settings of a {@link LeaseClient}. */
export interface LeaseClientConfig {
  /** The server's base URL, e.g. `https://license.example.com`. A trailing slash is ignored. */
  readonly serverUrl: string;
  /** How long one request may take, in milliseconds. Default 10 000 (`FIRST_FETCH_TIMEOUT`). */
  readonly timeoutMs?: number;
  /** The fetch function to use. Default: the global `fetch`. */
  readonly fetch?: FetchLike;
  /** Extra request headers, e.g. a `User-Agent` naming the product. */
  readonly headers?: Readonly<Record<string, string>>;
}

/** Options of one request. */
export interface RequestOptions {
  /** Overrides the client's timeout for this request, in milliseconds. */
  readonly timeoutMs?: number;
  /** Aborts the request; the answer is then {@link Unavailable}. */
  readonly signal?: AbortSignal;
}

/** `200`: the key grants its product. Verify `lease` before using it. */
export interface Issued {
  readonly kind: "issued";
  readonly status: 200;
  /** The new lease, a compact JWS. Not yet checked. */
  readonly lease: string;
  /** The lease's `exp` as RFC 3339, for display, when the server sent it. */
  readonly expiresAt?: string;
}

/** `403`: the license key no longer grants the product. A product deletes its cached lease. */
export interface NoAccess {
  readonly kind: "no_access";
  readonly status: 403;
  /** The server's error code, normally `no_access`. */
  readonly error?: string;
}

/** `400`: not a key the server knows (`unknown_prefix`, or no offline keys for it), or a bad request (`malformed`). */
export interface Rejected {
  readonly kind: "rejected";
  readonly status: 400;
  /** The server's error code, e.g. `unknown_prefix` or `malformed`. */
  readonly error?: string;
}

/** Anything else: `429`, `5xx`, another status, a `200` without a lease, a timeout, no network. Keep the cached lease. */
export interface Unavailable {
  readonly kind: "unavailable";
  /** The HTTP status, absent when no answer arrived. */
  readonly status?: number;
  /** The server's error code when it sent one, e.g. `upstream`. */
  readonly error?: string;
  /** What went wrong, for logs: the network error, timeout or a short description. */
  readonly cause?: unknown;
}

/** The server's answer to {@link LeaseClient.requestLease}. Narrow it with `answer.kind`. */
export type LeaseAnswer = Issued | NoAccess | Rejected | Unavailable;

/** Public settings of a server deployment (`GET /v1/info`), as the offline-key page uses them. */
export interface Info {
  readonly env: string | null;
  readonly portal_url: string | null;
  readonly offline_prefixes: readonly string[];
  readonly page: Readonly<Record<string, unknown>> & { readonly title: string; readonly lede: string; readonly file_name: string };
  readonly products: Readonly<Record<string, { readonly name: string; readonly set_commands?: readonly string[] }>>;
  /** Fields added by later server versions. */
  readonly [field: string]: unknown;
}

/** Thrown by {@link LeaseClient.getInfo} when the server gives no usable answer. */
export class LeaseServerError extends Error {
  /** The HTTP status, absent when no answer arrived. */
  readonly status: number | undefined;

  constructor(message: string, status?: number, options?: { cause?: unknown }) {
    super(message, options);
    this.name = "LeaseServerError";
    this.status = status;
  }
}

/** Default request timeout, in milliseconds (`FIRST_FETCH_TIMEOUT`). */
export const DEFAULT_TIMEOUT_MS = 10_000;

const isObject = (x: unknown): x is Record<string, unknown> => typeof x === "object" && x !== null && !Array.isArray(x);

function parse(text: string): unknown {
  try {
    return JSON.parse(text);
  } catch {
    return undefined;
  }
}

function errorCode(body: unknown): { error?: string } {
  return isObject(body) && typeof body.error === "string" ? { error: body.error } : {};
}

/**
 * Talks to a polar-offline-licenses server: `POST /v1/lease` and `GET /v1/info`. Needs only `fetch`; runs anywhere.
 *
 * @example
 * ```ts
 * const client = new LeaseClient({ serverUrl: "https://license.example.com" });
 * const answer = await client.requestLease(licenseKey);
 * if (answer.kind === "issued") { const result = await verifier.verify(answer.lease); … }
 * ```
 */
export class LeaseClient {
  readonly #base: string;
  readonly #timeoutMs: number;
  readonly #fetch: FetchLike | undefined;
  readonly #headers: Readonly<Record<string, string>>;

  /** @throws TypeError when `serverUrl` is not an absolute http(s) URL. */
  constructor(config: LeaseClientConfig) {
    const url = new URL(config.serverUrl);
    if (url.protocol !== "https:" && url.protocol !== "http:") throw new TypeError("serverUrl must be http(s)");
    this.#base = config.serverUrl.replace(/\/+$/, "");
    this.#timeoutMs = config.timeoutMs ?? DEFAULT_TIMEOUT_MS;
    this.#fetch = config.fetch;
    this.#headers = config.headers ?? {};
  }

  /** The server's base URL, without a trailing slash. */
  get serverUrl(): string {
    return this.#base;
  }

  /**
   * Asks the server for a lease. Never throws: network errors and timeouts are {@link Unavailable}.
   *
   * @param key the Polar license key; surrounding whitespace is trimmed.
   * @param offline `true` asks for an offline key, which may last longer (only for the server's offline products).
   */
  async requestLease(key: string, offline = false, options: RequestOptions = {}): Promise<LeaseAnswer> {
    const body: Record<string, unknown> = { key: key.trim() };
    if (offline) body.offline = true;
    let status: number;
    let text: string;
    try {
      ({ status, text } = await this.#send("POST", "/v1/lease", JSON.stringify(body), options));
    } catch (cause) {
      return { kind: "unavailable", cause };
    }
    const json = parse(text);
    switch (status) {
      case 200:
        if (isObject(json) && typeof json.lease === "string" && json.lease.length > 0) {
          return typeof json.expires_at === "string"
            ? { kind: "issued", status, lease: json.lease, expiresAt: json.expires_at }
            : { kind: "issued", status, lease: json.lease };
        }
        return { kind: "unavailable", status, cause: "200 without a lease" };
      case 400:
        return { kind: "rejected", status, ...errorCode(json) };
      case 403:
        return { kind: "no_access", status, ...errorCode(json) };
      default:
        return { kind: "unavailable", status, ...errorCode(json) };
    }
  }

  /**
   * Reads the server's public settings.
   * @throws LeaseServerError on a network error, a timeout, a status other than 200 or a body that isn't a JSON object.
   */
  async getInfo(options: RequestOptions = {}): Promise<Info> {
    let answer: { status: number; text: string };
    try {
      answer = await this.#send("GET", "/v1/info", undefined, options);
    } catch (cause) {
      throw new LeaseServerError("server unavailable", undefined, { cause });
    }
    const json = parse(answer.text);
    if (answer.status !== 200 || !isObject(json)) {
      throw new LeaseServerError(`GET /v1/info answered ${answer.status}`, answer.status);
    }
    return json as Info;
  }

  async #send(method: string, path: string, body: string | undefined, options: RequestOptions) {
    const doFetch: FetchLike = this.#fetch ?? (globalThis.fetch as unknown as FetchLike);
    const timeout = AbortSignal.timeout(options.timeoutMs ?? this.#timeoutMs);
    const signal = options.signal ? AbortSignal.any([timeout, options.signal]) : timeout;
    const headers: Record<string, string> = { accept: "application/json", ...this.#headers };
    const init: Parameters<FetchLike>[1] = { method, headers, signal };
    if (body !== undefined) {
      headers["content-type"] = "application/json";
      init.body = body;
    }
    const response = await doFetch(`${this.#base}${path}`, init);
    // The timeout covers the body too: reading it races the signal.
    const text = await new Promise<string>((resolve, reject) => {
      if (signal.aborted) return reject(signal.reason);
      signal.addEventListener("abort", () => reject(signal.reason), { once: true });
      response.text().then(resolve, reject);
    });
    return { status: response.status, text };
  }
}
