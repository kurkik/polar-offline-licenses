/** Every case of ../testdata/vectors.json, read at test time (no copy). */
import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import { REASONS, Verifier, holderText, type Lease } from "../src/index.js";
import { LeaseCache, LastSeen } from "../src/node/index.js";
import { mkdtemp, readFile, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";

const vectors = JSON.parse(readFileSync(new URL("../../testdata/vectors.json", import.meta.url), "utf8"));

/** The lease as the payload's JSON, the shape the vectors use. */
function asClaims(lease: Lease) {
  return lease.claims;
}

describe("vectors.json", () => {
  it("lists the reasons in the SDK's order", () => {
    expect([...REASONS]).toEqual(vectors.reasons);
  });

  for (const c of vectors.verify) {
    it(`verify: ${c.name}`, async () => {
      const verifier = new Verifier({
        publicKeys: vectors.public_keys,
        env: c.env,
        acceptedProducts: c.accepted_products,
        clockSkewSeconds: vectors.clock_skew_seconds,
      });
      const result = await verifier.verify(c.token, c.now, c.last_seen);
      if (c.expected.valid) {
        expect(result.valid, result.valid ? "" : result.reason).toBe(true);
        if (!result.valid) return;
        expect(asClaims(result.lease)).toEqual(c.expected.lease);
        expect(holderText(result.lease.holder)).toBe(c.expected.holder_text);
        expect(result.token).toBe(c.token.trim());
        // Typed fields agree with the claims.
        const { holder } = c.expected.lease;
        expect(result.lease.holder).toEqual({
          ...(holder.name !== undefined ? { name: holder.name } : {}),
          ...(holder.email_masked !== undefined ? { emailMasked: holder.email_masked } : {}),
        });
        expect(result.lease.exp).toBe(c.expected.lease.exp);
        expect(result.lease.products).toEqual(c.expected.lease.products);
      } else {
        expect(result).toMatchObject({ valid: false, reason: c.expected.reason });
      }
    });
  }

  for (const [i, c] of vectors.holder_line.cases.entries()) {
    it(`holder text #${i}: ${JSON.stringify(c.text)}`, () => {
      const h = c.holder;
      expect(
        holderText({
          ...(h.name !== undefined ? { name: h.name } : {}),
          ...(h.email_masked !== undefined ? { emailMasked: h.email_masked } : {}),
        }),
      ).toBe(c.text);
    });
  }

  describe("cache", () => {
    const cache = vectors.cache;

    it("names the lease file after the SHA-256 of the trimmed key", () => {
      const lc = new LeaseCache("/x", cache.namespace);
      expect(lc.sha256Hex(cache.key)).toBe(cache.sha256_hex);
      expect(lc.fileName(cache.key)).toBe(cache.file_name);
      expect(lc.path(cache.key)).toBe(join("/x", cache.file_name));
    });

    it("reads the shared lease file", async () => {
      const dir = await mkdtemp(join(tmpdir(), "pol-vectors-"));
      await writeFile(join(dir, cache.file_name), JSON.stringify(cache.file_content));
      const entry = await new LeaseCache(dir, cache.namespace).read(cache.key);
      expect(entry).toEqual({
        lease: cache.file_content.lease,
        renewalAttemptedAt: cache.file_content.renewal_attempted_at,
        lastResult: cache.file_content.last_result,
      });
    });

    it("writes the same lease file", async () => {
      const dir = await mkdtemp(join(tmpdir(), "pol-vectors-"));
      await new LeaseCache(dir, cache.namespace).write(cache.key, {
        lease: cache.file_content.lease,
        renewalAttemptedAt: cache.file_content.renewal_attempted_at,
        lastResult: cache.file_content.last_result,
      });
      expect(JSON.parse(await readFile(join(dir, cache.file_name), "utf8"))).toEqual(cache.file_content);
    });

    it("reads and writes the shared last-seen file", async () => {
      const dir = await mkdtemp(join(tmpdir(), "pol-vectors-"));
      const lastSeen = new LastSeen(dir, cache.namespace);
      expect(lastSeen.path).toBe(join(dir, cache.last_seen_file_name));
      await writeFile(lastSeen.path, cache.last_seen_file_content);
      expect(await lastSeen.read()).toBe(Number(cache.last_seen_file_content.trim()));

      const other = await mkdtemp(join(tmpdir(), "pol-vectors-"));
      await new LastSeen(other, cache.namespace).record(Number(cache.last_seen_file_content.trim()));
      expect(await readFile(join(other, cache.last_seen_file_name), "utf8")).toBe(cache.last_seen_file_content);
    });
  });
});
