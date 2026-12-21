#!/usr/bin/env node
// Copies each environment's server URL, environment name, current kid and trusted public keys from
// licensing.config.json into the SDKs, so products get them from the SDK and no other place keeps a copy.
//
//   npm run sdk:deployments
//
// Writes sdk/deployments.json and the copy inside each SDK that exists (an SDK package can only ship files inside its
// own directory). `npm test` fails when any of them differs from licensing.config.json.
import { existsSync, readFileSync, writeFileSync } from "node:fs";
import { dirname } from "node:path";
import { fileURLToPath } from "node:url";

const root = new URL("../", import.meta.url);

/** Where each SDK keeps its copy, and how. The SDK's directory must exist for its copy to be written. */
export const COPIES = [
  { sdk: "sdk/java", path: "sdk/java/src/main/resources/io/github/kurkik/offlinelicenses/deployments.json", kind: "json" },
  { sdk: "sdk/rust", path: "sdk/rust/deployments.json", kind: "json" },
  { sdk: "sdk/typescript", path: "sdk/typescript/src/deployments.ts", kind: "ts" },
];

export function deployments(config) {
  const out = {};
  for (const [name, e] of Object.entries(config.environments)) {
    out[name] = { server_url: e.SERVER_URL ?? null, env: name, kid: e.KID, public_keys: e.PUBLIC_KEYS ?? {} };
  }
  return {
    $comment: "Generated from licensing.config.json by scripts/sdk-deployments.mjs. Do not edit: change licensing.config.json and run npm run sdk:deployments.",
    format: 1,
    deployments: out,
  };
}

export function render(data, kind) {
  const json = JSON.stringify(data, null, 2);
  if (kind === "json") return json + "\n";
  return `// Generated from licensing.config.json by scripts/sdk-deployments.mjs. Do not edit.\n` +
    `/** Built-in deployments: server URL, environment, current kid and trusted public keys. */\n` +
    `export const DEPLOYMENTS_DATA = ${json} as const;\n`;
}

/** Every file with its expected content: sdk/deployments.json and the copies of SDKs that exist. */
export function expectedFiles() {
  const config = JSON.parse(readFileSync(new URL("licensing.config.json", root), "utf8"));
  const data = deployments(config);
  const files = [{ path: "sdk/deployments.json", content: render(data, "json") }];
  for (const c of COPIES) if (existsSync(new URL(c.sdk, root))) files.push({ path: c.path, content: render(data, c.kind) });
  return files;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  const { mkdirSync } = await import("node:fs");
  for (const f of expectedFiles()) {
    const target = fileURLToPath(new URL(f.path, root));
    mkdirSync(dirname(target), { recursive: true });
    writeFileSync(target, f.content);
    console.log(`wrote ${f.path}`);
  }
}
