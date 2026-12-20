// GET /v1/info: what the offline-key page shows (title, products, portal link), from licensing.config.json.
import type { Config } from "@netlify/functions";
import { handle } from "../../src/index";

export default (request: Request) => handle(request, process.env);

export const config: Config = { path: "/v1/info", method: ["GET"] };
