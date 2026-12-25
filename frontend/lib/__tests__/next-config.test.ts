import {describe, expect, it} from "vitest";
import {resolve} from "node:path";
import nextConfig from "../../next.config";

describe("next config", () => {
    it("pins the standalone and turbopack root to the frontend directory", () => {
        const frontendRoot = resolve(__dirname, "../..");
        expect(nextConfig.outputFileTracingRoot).toBe(frontendRoot);
        expect(nextConfig.turbopack?.root).toBe(frontendRoot);
    });
});
