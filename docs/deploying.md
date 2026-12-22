# Deploying to Netlify

One Netlify site per environment, for example `license-sandbox.example.com` (`LICENSE_ENV=sandbox`) and
`license.example.com` (`LICENSE_ENV=production`). Run the commands from the repository folder.

## Once

```bash
npm install
```

```bash
npx netlify login
```

## A site

Shown for sandbox; production is the same with its own names, token and key.

1. A signing key, named by the `kid` you will use. In the environment's block of `licensing.config.json`, set `KID`
   to that same name and add the printed raw public key to `PUBLIC_KEYS` under it; then copy it into the SDKs
   ([offline-key-format.md](offline-key-format.md#signing-keys)):

```bash
npm run keygen -- --kid sandbox-2027-01 --out ~/.config/polar-offline-licenses/sandbox-2027-01.private
```

```bash
npm run sdk:deployments
```

   The `kid`, the file name, `KID` and the `PUBLIC_KEYS` entry must all name the same key. The server checks that
   `SIGNING_KEY` is the private half of `PUBLIC_KEYS[KID]` and refuses to sign otherwise (step 5).

2. Create the site and link this folder to it:

```bash
npx netlify sites:create --name acme-license-sandbox
```

```bash
npx netlify link --name acme-license-sandbox
```

3. Site variables. The two secrets are set for the production context, the one `netlify deploy --prod` uses.
   `read -rs` waits for you to paste the Polar token without showing it or keeping it in shell history:

```bash
npx netlify env:set LICENSE_ENV sandbox
```

```bash
read -rs POLAR_TOKEN && npx netlify env:set POLAR_READ_TOKEN "$POLAR_TOKEN" --secret --context production && unset POLAR_TOKEN
```

```bash
npx netlify env:set SIGNING_KEY "$(cat ~/.config/polar-offline-licenses/sandbox-2027-01.private)" --secret --context production
```

4. Deploy:

```bash
npx netlify deploy --prod
```

5. Check it, with the address the deploy printed:

```bash
curl -s https://acme-license-sandbox.netlify.app/healthz
```

   It must answer `{"ok":true,"env":"sandbox","kid":"sandbox-2027-01"}`. `503` with `"problem":"signing_key_mismatch"`
   means `SIGNING_KEY` isn't the key of `PUBLIC_KEYS[KID]`: products would reject every lease, so the server issues
   none. `"problem":"misconfigured"` means a setting or secret is missing; the function log says which.

```bash
curl -s -i -X POST https://acme-license-sandbox.netlify.app/v1/lease -H 'Content-Type: application/json' -d '{"key":"ACME-PRO-00000000-0000-4000-8000-000000000000"}'
```

   A made-up key with a configured prefix **must answer `403 {"error":"no_access"}`**. A 404 there means requests
   aren't reaching the function. Then open the page, paste a real key from a test checkout, and press **Issue**.
   Before any product build points at a production site, issue a key for a real production license key: a wrong
   benefit id would make every key `403 no_access`, and products would delete their leases.

6. Domain: Netlify → Domain management → Add a domain, and add the DNS record it shows at your DNS provider.
   Netlify issues the certificate.

`npx netlify link --name <site>` switches this folder to another site; `npx netlify status` shows which is linked.

## Running locally

```bash
LICENSE_ENV=sandbox POLAR_READ_TOKEN=… SIGNING_KEY="$(cat ~/.config/polar-offline-licenses/sandbox-2027-01.private)" npx netlify dev --offline
```

serves the page and the functions at http://localhost:8888. Netlify's local proxy turns a function's 403 or 404 into
its own 404, because it then looks for a static file; a deployed site returns the function's answer.

## Kurkik's deployment

| Environment | Site | `LICENSE_ENV` | kid |
|---|---|---|---|
| sandbox | https://license-sandbox.pavelon.dev | `sandbox` | `sandbox-2027-01` |
| production | https://license.pavelon.dev | `production` | `production-2027-01` |
