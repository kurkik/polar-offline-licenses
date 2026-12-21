// Generated from licensing.config.json by scripts/sdk-deployments.mjs. Do not edit.
/** Built-in deployments: server URL, environment, current kid and trusted public keys. */
export const DEPLOYMENTS_DATA = {
  "$comment": "Generated from licensing.config.json by scripts/sdk-deployments.mjs. Do not edit: change licensing.config.json and run npm run sdk:deployments.",
  "format": 1,
  "deployments": {
    "sandbox": {
      "server_url": "https://license-sandbox.pavelon.dev",
      "env": "sandbox",
      "kid": "sandbox-2027-01",
      "public_keys": {
        "sandbox-2027-01": "tllk55xPXXQ1YKkvanv3amRvvKWEhlonClEams_hTkQ"
      }
    },
    "production": {
      "server_url": "https://license.pavelon.dev",
      "env": "production",
      "kid": "production-REPLACE-ME",
      "public_keys": {}
    }
  }
} as const;
