// POST /v1/lease. Netlify blocks a client IP after 20 requests a minute (429) before this code runs.
import type { Config } from "@netlify/functions";
import { handle } from "../../src/index";

export default (request: Request) => handle(request, process.env);

export const config: Config = {
  path: "/v1/lease",
  method: ["POST"],
  rateLimit: { windowLimit: 20, windowSize: 60, aggregateBy: ["ip", "domain"] },
};
