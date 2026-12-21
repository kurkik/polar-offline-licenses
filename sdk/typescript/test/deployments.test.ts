/** Built-in deployments: generated from licensing.config.json, read through Deployments.get. */
import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import { Deployments, Verifier } from "../src/index.js";
import { NOW, makeSigner } from "./helpers.js";

const shared = JSON.parse(readFileSync(new URL("../../deployments.json", import.meta.url), "utf8"));

describe("Deployments", () => {
  it("matches sdk/deployments.json (run `npm run sdk:deployments` at the repository root)", () => {
    expect([...Deployments.names()].sort()).toEqual(Object.keys(shared.deployments).sort());
    for (const name of Deployments.names()) {
      const d = shared.deployments[name];
      expect(Deployments.get(name)).toEqual({ serverUrl: d.server_url, env: d.env, kid: d.kid, publicKeys: d.public_keys });
    }
  });

  it("gives sandbox and production", () => {
    expect(Deployments.get("sandbox")).toMatchObject({ env: "sandbox", serverUrl: expect.stringMatching(/^https:\/\//) });
    expect(Deployments.get("production")).toMatchObject({ env: "production" });
  });

  it("every key of a deployment is a key a Verifier accepts, and the current kid is one of them when there are keys", () => {
    for (const name of Deployments.names()) {
      const d = Deployments.get(name);
      expect(() => new Verifier({ ...d, acceptedProducts: ["all"] })).not.toThrow();
      if (Object.keys(d.publicKeys).length > 0) expect(Object.keys(d.publicKeys)).toContain(d.kid);
    }
  });

  it("a deployment without keys rejects everything with unknown_key", async () => {
    const signer = await makeSigner("production-x");
    const verifier = new Verifier({ ...Deployments.get("production"), publicKeys: {}, acceptedProducts: ["all"] });
    expect(await verifier.verify(await signer.sign({ env: "production" }), NOW)).toEqual({ valid: false, reason: "unknown_key" });
  });

  it("refuses an unknown name and can't be changed", () => {
    expect(() => Deployments.get("staging" as "sandbox")).toThrow(TypeError);
    expect(() => Deployments.get("__proto__" as "sandbox")).toThrow(TypeError);
    const d = Deployments.get("sandbox");
    expect(Object.isFrozen(d) && Object.isFrozen(d.publicKeys)).toBe(true);
    expect(Deployments.get("sandbox")).not.toBe(d);
  });
});
