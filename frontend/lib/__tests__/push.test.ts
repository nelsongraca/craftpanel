import {describe, expect, it} from "vitest";
import {urlBase64ToUint8Array} from "../push";

describe("urlBase64ToUint8Array", () => {
    it("decodes URL-safe base64 without padding", () => {
        expect(Array.from(urlBase64ToUint8Array("AQID"))).toEqual([1, 2, 3]);
        // "_-8" is the URL-safe form of "+/8".
        expect(Array.from(urlBase64ToUint8Array("_-8"))).toEqual([0xff, 0xef]);
    });

    it("decodes a 65-byte VAPID public key", () => {
        const key = "BGgL7I82SAQM78oyGwaJdrQFhVfZqL9h4Y18BLtgJQ-9pSGXwxqAWQudqmcv41RcWgk1ssUeItv4-8khxbhYveM";
        expect(urlBase64ToUint8Array(key)).toHaveLength(65);
    });
});
