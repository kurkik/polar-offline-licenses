/**
 * polar-offline-licenses/node: licensing for Node.js products. Finds keys in order, caches leases of license keys in
 * files shared by every polar-offline-licenses SDK, renews them in the background, and records last-seen.
 *
 * Everything from the core entry is re-exported, so a Node product needs only this import.
 *
 * @packageDocumentation
 */
export * from "../index.js";
export {
  LAST_SEEN_WRITE_INTERVAL_SECONDS,
  LastSeen,
  LeaseCache,
  defaultStateDir,
  type CacheEntry,
  type LastResult,
  type StateDirOptions,
} from "./files.js";
export { FileKeyStore, MemoryKeyStore, type KeyStore } from "./keystore.js";
export {
  DEFAULT_ENDING_SOON_SECONDS,
  DEFAULT_EXIT_WAIT_MS,
  DEFAULT_FIRST_FETCH_TIMEOUT_MS,
  DEFAULT_RENEW_INTERVAL_SECONDS,
  DEFAULT_RENEW_TIMEOUT_MS,
  Licensing,
  type CacheDescription,
  type Clock,
  type KeyKind,
  type LicenseStatus,
  type Licensed,
  type LicensingConfig,
  type LicensingDescription,
  type SetResult,
  type SkipReason,
  type Skipped,
  type Source,
  type SourceDescription,
  type Unlicensed,
} from "./licensing.js";
