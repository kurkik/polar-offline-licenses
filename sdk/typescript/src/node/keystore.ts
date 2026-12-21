import { rm } from "node:fs/promises";
import { readIfExists, writeFileAtomic } from "./files.js";

/**
 * Where a product keeps the keys its users give it (`licence set`): offline keys or license keys, in the order they
 * are tried. Products usually implement it over the OS keychain or their settings; the SDK includes
 * {@link MemoryKeyStore} and {@link FileKeyStore}.
 */
export interface KeyStore {
  /** The stored keys, in order; empty when none. */
  read(): Promise<readonly string[]>;
  /** Replaces the stored keys; an empty list removes them all. */
  write(keys: readonly string[]): Promise<void>;
}

/** A {@link KeyStore} in memory, for tests and short-lived processes. */
export class MemoryKeyStore implements KeyStore {
  #keys: string[];

  constructor(keys: readonly string[] = []) {
    this.#keys = [...keys];
  }

  async read(): Promise<readonly string[]> {
    return [...this.#keys];
  }

  async write(keys: readonly string[]): Promise<void> {
    this.#keys = [...keys];
  }
}

/**
 * A {@link KeyStore} in a plain file, one key per line, readable by the user only where the OS supports it. Written
 * atomically; removed when empty. Prefer the OS keychain where the product has one.
 */
export class FileKeyStore implements KeyStore {
  constructor(readonly path: string) {}

  async read(): Promise<readonly string[]> {
    const text = await readIfExists(this.path);
    if (text === undefined) return [];
    return text
      .split(/\r?\n/)
      .map((line) => line.trim())
      .filter((line) => line.length > 0);
  }

  async write(keys: readonly string[]): Promise<void> {
    const lines = keys.map((k) => k.trim()).filter((k) => k.length > 0);
    if (lines.length === 0) {
      await rm(this.path, { force: true });
      return;
    }
    if (lines.some((k) => /\s/.test(k))) throw new TypeError("a key must not contain whitespace");
    await writeFileAtomic(this.path, `${lines.join("\n")}\n`);
  }
}
