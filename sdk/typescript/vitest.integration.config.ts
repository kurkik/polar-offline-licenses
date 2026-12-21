import { defineConfig } from "vitest/config";

export default defineConfig({
  test: {
    include: ["test/**/*.it.test.ts"],
    testTimeout: 30_000,
    // One file, run in order: the suite stays under the server's rate limit.
    fileParallelism: false,
  },
});
