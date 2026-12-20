// GET /healthz: {"ok": true, "env": "<LICENSE_ENV>"}.
import type { Config } from "@netlify/functions";
import { handle } from "../../src/index";

export default (request: Request) => handle(request, process.env);

export const config: Config = { path: "/healthz", method: ["GET"] };
