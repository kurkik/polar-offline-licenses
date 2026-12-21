// GET /healthz: {"ok": true, "env": "<LICENSE_ENV>", "kid": "<KID>"}, or 503 when the deployment cannot sign.
import type { Config } from "@netlify/functions";
import { handle } from "../../src/index";

export default (request: Request) => handle(request, process.env);

export const config: Config = { path: "/healthz", method: ["GET"] };
