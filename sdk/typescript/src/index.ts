/**
 * polar-offline-licenses: check offline keys (leases) from a polar-offline-licenses server, and ask it for new ones.
 *
 * This entry runs in any runtime with `fetch` and WebCrypto Ed25519 (Node 22.13+, Deno, Bun, Workers, current
 * browsers). Caching, last-seen and key sources are in `polar-offline-licenses/node`.
 *
 * @packageDocumentation
 */
export {
  DEFAULT_CLOCK_SKEW_SECONDS,
  REASONS,
  Verifier,
  holderText,
  looksLikeOfflineKey,
  unixNow,
  type Holder,
  type Invalid,
  type Lease,
  type Reason,
  type Valid,
  type VerifierConfig,
  type VerifyResult,
} from "./verify.js";
export {
  DEFAULT_TIMEOUT_MS,
  LeaseClient,
  LeaseServerError,
  type FetchLike,
  type FetchResponseLike,
  type Info,
  type Issued,
  type LeaseAnswer,
  type LeaseClientConfig,
  type NoAccess,
  type Rejected,
  type RequestOptions,
  type Unavailable,
} from "./client.js";
export { Deployments, type Deployment, type DeploymentName } from "./deployment.js";
