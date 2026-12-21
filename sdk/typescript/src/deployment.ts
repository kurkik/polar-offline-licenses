import { DEPLOYMENTS_DATA } from "./deployments.js";

/** The names of the deployments built into this SDK version. */
export type DeploymentName = keyof typeof DEPLOYMENTS_DATA.deployments;

/**
 * A server deployment: where leases come from and which keys sign them. Its fields have the names of the
 * `VerifierConfig` and `LicensingConfig` settings, so a deployment can be spread into either.
 */
export interface Deployment {
  /** The server's base URL. */
  readonly serverUrl: string;
  /** The deployment's environment; leases from other environments are rejected. */
  readonly env: string;
  /** The `kid` the server signs with now. */
  readonly kid: string;
  /**
   * Trusted keys: `kid` → raw Ed25519 public key, base64url. Empty when the deployment has no key yet: a verifier with
   * no keys rejects every token with `unknown_key`.
   */
  readonly publicKeys: Readonly<Record<string, string>>;
}

function toDeployment(name: string): Deployment | undefined {
  const all: Readonly<Record<string, unknown>> = DEPLOYMENTS_DATA.deployments;
  if (!Object.hasOwn(all, name)) return undefined;
  const d = all[name] as { server_url: string | null; env: string; kid: string; public_keys: Record<string, string> };
  if (typeof d.server_url !== "string") return undefined;
  return Object.freeze({
    serverUrl: d.server_url,
    env: d.env,
    kid: d.kid,
    publicKeys: Object.freeze({ ...d.public_keys }),
  });
}

/**
 * The deployments this repository runs, built into the SDK from `licensing.config.json` (sdk/README.md § Built-in
 * deployments). A new key reaches products through an SDK release; keys are never fetched at run time. Products with
 * their own deployment pass their own `serverUrl`, `env` and `publicKeys` instead.
 *
 * @example
 * ```ts
 * const verifier = new Verifier({ ...Deployments.get("sandbox"), acceptedProducts: ["all", "review"] });
 * ```
 */
export const Deployments = Object.freeze({
  /**
   * The built-in deployment with this name.
   * @throws TypeError for a name this SDK version doesn't know.
   */
  get(name: DeploymentName): Deployment {
    const deployment = toDeployment(name);
    if (!deployment) throw new TypeError(`no built-in deployment named ${JSON.stringify(name)}`);
    return deployment;
  },

  /** The names of the built-in deployments. */
  names(): readonly DeploymentName[] {
    return Object.freeze(Object.keys(DEPLOYMENTS_DATA.deployments) as DeploymentName[]);
  },
});
