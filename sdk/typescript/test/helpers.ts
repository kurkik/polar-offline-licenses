/** Test helpers: a throwaway Ed25519 signer, a fake server on node:http, temporary directories, a settable clock. */
import { createServer, type IncomingMessage, type Server, type ServerResponse } from "node:http";
import { mkdtemp } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import type { AddressInfo } from "node:net";

const b64url = (bytes: Uint8Array | string) => Buffer.from(bytes).toString("base64url");

export const NOW = 1_800_000_000; // Unix seconds, 2027-01-15
export const DAY = 86_400;

/** A signer with a fresh key, for tests only. */
export interface Signer {
  kid: string;
  publicKey: string;
  sign(claims?: Record<string, unknown>, header?: Record<string, unknown>): Promise<string>;
}

export async function makeSigner(kid = "unit-1"): Promise<Signer> {
  const pair = (await crypto.subtle.generateKey({ name: "Ed25519" }, true, ["sign", "verify"])) as CryptoKeyPair;
  const raw = new Uint8Array(await crypto.subtle.exportKey("raw", pair.publicKey));
  return {
    kid,
    publicKey: b64url(raw),
    async sign(claims = {}, header = {}) {
      const h = b64url(JSON.stringify({ alg: "EdDSA", typ: "offline-lease+jwt", kid, ...header }));
      const p = b64url(JSON.stringify({ ...leaseClaims(), ...claims }));
      const s = new Uint8Array(await crypto.subtle.sign({ name: "Ed25519" }, pair.privateKey, new TextEncoder().encode(`${h}.${p}`)));
      return `${h}.${p}.${b64url(s)}`;
    },
  };
}

/** Claims of a regular lease valid at {@link NOW}. */
export function leaseClaims(): Record<string, unknown> {
  return {
    v: 1,
    env: "test",
    lic: "00000000-0000-4000-8000-000000000001",
    products: ["all"],
    holder: { name: "Jane D.", email_masked: "j•••@example.com" },
    basis: "renewing",
    iat: NOW - 3600,
    exp: NOW + 15 * DAY,
  };
}

export async function tempDir(): Promise<string> {
  return mkdtemp(join(tmpdir(), "pol-ts-sdk-"));
}

/** A clock the test moves. Seconds in, milliseconds out (like Date.now). */
export class TestClock {
  constructor(public seconds = NOW) {}
  now() {
    return this.seconds * 1000;
  }
  advance(seconds: number) {
    this.seconds += seconds;
  }
}

export type Reply =
  | { status: number; json?: unknown; text?: string }
  | "timeout"
  | ((body: unknown) => Reply | Promise<Reply>);

export interface RecordedRequest {
  method: string;
  url: string;
  headers: IncomingMessage["headers"];
  body: unknown;
}

/** A fake polar-offline-licenses server. Replies are taken in order; the last one repeats. */
export class FakeServer {
  readonly requests: RecordedRequest[] = [];
  #replies: Reply[] = [{ status: 500, json: { error: "internal" } }];
  #server: Server;
  #hanging = new Set<ServerResponse>();

  private constructor() {
    this.#server = createServer((req, res) => void this.#handle(req, res));
  }

  static async start(): Promise<FakeServer> {
    const fake = new FakeServer();
    await new Promise<void>((done) => fake.#server.listen(0, "127.0.0.1", done));
    return fake;
  }

  get url(): string {
    const { port } = this.#server.address() as AddressInfo;
    return `http://127.0.0.1:${port}`;
  }

  reply(...replies: Reply[]): this {
    this.#replies = replies;
    return this;
  }

  async close(): Promise<void> {
    for (const res of this.#hanging) res.destroy();
    this.#server.closeAllConnections();
    await new Promise<void>((done) => this.#server.close(() => done()));
  }

  async #handle(req: IncomingMessage, res: ServerResponse) {
    const chunks: Buffer[] = [];
    for await (const chunk of req) chunks.push(chunk as Buffer);
    const text = Buffer.concat(chunks).toString("utf8");
    let body: unknown = text;
    try {
      body = text ? JSON.parse(text) : undefined;
    } catch {
      /* keep the text */
    }
    this.requests.push({ method: req.method ?? "", url: req.url ?? "", headers: req.headers, body });
    let reply = this.#replies.length > 1 ? (this.#replies.shift() as Reply) : (this.#replies[0] as Reply);
    while (typeof reply === "function") reply = await reply(body);
    if (reply === "timeout") {
      this.#hanging.add(res);
      return;
    }
    if (reply.json !== undefined) {
      res.writeHead(reply.status, { "content-type": "application/json" });
      res.end(JSON.stringify(reply.json));
    } else {
      res.writeHead(reply.status, { "content-type": "text/plain" });
      res.end(reply.text ?? "");
    }
  }
}

/** A URL where nothing listens: connections are refused. */
export async function refusedUrl(): Promise<string> {
  const server = createServer();
  await new Promise<void>((done) => server.listen(0, "127.0.0.1", done));
  const { port } = server.address() as AddressInfo;
  await new Promise<void>((done) => server.close(() => done()));
  return `http://127.0.0.1:${port}`;
}
