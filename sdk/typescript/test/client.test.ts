/** LeaseClient against a node:http fake server. */
import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { LeaseClient, LeaseServerError } from "../src/index.js";
import { FakeServer, refusedUrl } from "./helpers.js";

let server: FakeServer;
let client: LeaseClient;

beforeEach(async () => {
  server = await FakeServer.start();
  client = new LeaseClient({ serverUrl: `${server.url}/`, timeoutMs: 500, headers: { "user-agent": "unit-test" } });
});
afterEach(() => server.close());

describe("LeaseClient.requestLease", () => {
  it("posts the trimmed key and maps 200 to Issued", async () => {
    server.reply({ status: 200, json: { lease: "a.b.c", expires_at: "2027-01-30T00:00:00Z" } });
    expect(await client.requestLease("  KEY-1\n")).toEqual({ kind: "issued", status: 200, lease: "a.b.c", expiresAt: "2027-01-30T00:00:00Z" });
    expect(server.requests[0]).toMatchObject({ method: "POST", url: "/v1/lease", body: { key: "KEY-1" } });
    expect(server.requests[0]?.headers["content-type"]).toBe("application/json");
    expect(server.requests[0]?.headers["user-agent"]).toBe("unit-test");
  });

  it("sends offline: true only when asked", async () => {
    server.reply({ status: 200, json: { lease: "a.b.c" } });
    expect(await client.requestLease("KEY-1", true)).toEqual({ kind: "issued", status: 200, lease: "a.b.c" });
    expect(server.requests[0]?.body).toEqual({ key: "KEY-1", offline: true });
  });

  it("200 without a lease → Unavailable", async () => {
    server.reply({ status: 200, json: { nope: 1 } });
    expect(await client.requestLease("K")).toMatchObject({ kind: "unavailable", status: 200 });
    server.reply({ status: 200, text: "not json" });
    expect(await client.requestLease("K")).toMatchObject({ kind: "unavailable", status: 200 });
  });

  it("400 → Rejected with the error code", async () => {
    server.reply({ status: 400, json: { error: "unknown_prefix" } });
    expect(await client.requestLease("K")).toEqual({ kind: "rejected", status: 400, error: "unknown_prefix" });
  });

  it("403 → NoAccess", async () => {
    server.reply({ status: 403, json: { error: "no_access" } });
    expect(await client.requestLease("K")).toEqual({ kind: "no_access", status: 403, error: "no_access" });
  });

  it("429 with a non-JSON body → Unavailable", async () => {
    server.reply({ status: 429, text: "Too Many Requests" });
    expect(await client.requestLease("K")).toEqual({ kind: "unavailable", status: 429 });
  });

  it("500 and 502 → Unavailable with the error code", async () => {
    server.reply({ status: 500, json: { error: "internal" } });
    expect(await client.requestLease("K")).toEqual({ kind: "unavailable", status: 500, error: "internal" });
    server.reply({ status: 502, json: { error: "upstream" } });
    expect(await client.requestLease("K")).toEqual({ kind: "unavailable", status: 502, error: "upstream" });
  });

  it("another status → Unavailable", async () => {
    server.reply({ status: 404, json: { error: "not_found" } });
    expect(await client.requestLease("K")).toMatchObject({ kind: "unavailable", status: 404 });
  });

  it("a timeout → Unavailable, within the timeout", async () => {
    server.reply("timeout");
    const started = Date.now();
    const answer = await client.requestLease("K", false, { timeoutMs: 200 });
    expect(answer.kind).toBe("unavailable");
    expect(answer).not.toHaveProperty("status");
    expect(Date.now() - started).toBeLessThan(2000);
  });

  it("a refused connection → Unavailable", async () => {
    const refused = new LeaseClient({ serverUrl: await refusedUrl() });
    const answer = await refused.requestLease("K");
    expect(answer.kind).toBe("unavailable");
    expect(answer).toHaveProperty("cause");
  });

  it("an aborted request → Unavailable", async () => {
    server.reply("timeout");
    const controller = new AbortController();
    setTimeout(() => controller.abort(), 50);
    expect((await client.requestLease("K", false, { signal: controller.signal })).kind).toBe("unavailable");
  });

  it("uses an injected fetch", async () => {
    const calls: string[] = [];
    const injected = new LeaseClient({
      serverUrl: "https://license.example.com",
      fetch: async (url, init) => {
        calls.push(`${init.method} ${url} ${init.body}`);
        return { status: 403, text: async () => '{"error":"no_access"}' };
      },
    });
    expect((await injected.requestLease("K")).kind).toBe("no_access");
    expect(calls).toEqual(['POST https://license.example.com/v1/lease {"key":"K"}']);
  });

  it("refuses a server URL that is not http(s)", () => {
    expect(() => new LeaseClient({ serverUrl: "ftp://x" })).toThrow(TypeError);
    expect(() => new LeaseClient({ serverUrl: "not a url" })).toThrow(TypeError);
  });
});

describe("LeaseClient.getInfo", () => {
  it("returns the server's settings", async () => {
    const info = { env: "sandbox", portal_url: null, offline_prefixes: ["X-"], page: { title: "t", lede: "l", file_name: "f" }, products: {} };
    server.reply({ status: 200, json: info });
    expect(await client.getInfo()).toEqual(info);
    expect(server.requests[0]).toMatchObject({ method: "GET", url: "/v1/info" });
  });

  it("throws LeaseServerError on other answers", async () => {
    server.reply({ status: 500, json: { error: "internal" } });
    await expect(client.getInfo()).rejects.toMatchObject({ name: "LeaseServerError", status: 500 });
    server.reply("timeout");
    await expect(client.getInfo({ timeoutMs: 100 })).rejects.toBeInstanceOf(LeaseServerError);
  });
});
