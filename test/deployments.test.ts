/** The public keys live in licensing.config.json only; sdk/deployments.json and the SDKs' copies must match it. */
import { existsSync, readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
// @ts-expect-error: plain JavaScript script without type declarations
import { expectedFiles } from "../scripts/sdk-deployments.mjs";
import { CONFIG_FILE } from "../src/config";

const root = new URL("../", import.meta.url);

describe("built-in deployments", () => {
  for (const f of expectedFiles() as Array<{ path: string; content: string }>) {
    it(`${f.path} matches licensing.config.json (run \`npm run sdk:deployments\`)`, () => {
      const url = new URL(f.path, root);
      expect(existsSync(url)).toBe(true);
      expect(readFileSync(url, "utf8")).toBe(f.content);
    });
  }

  it("every environment's KID is one of its PUBLIC_KEYS, and keys are raw 32-byte Ed25519 keys", () => {
    for (const [name, e] of Object.entries(CONFIG_FILE.environments)) {
      for (const [kid, x] of Object.entries(e.PUBLIC_KEYS ?? {})) {
        expect(Buffer.from(x, "base64url").length, `${name} ${kid}`).toBe(32);
        expect(x, `${name} ${kid}`).toMatch(/^[A-Za-z0-9_-]{43}$/);
      }
      // An environment may have no key yet; every one that has keys must name one of them as KID.
      if (Object.keys(e.PUBLIC_KEYS ?? {}).length > 0) expect(Object.keys(e.PUBLIC_KEYS!)).toContain(e.KID);
    }
  });
});
