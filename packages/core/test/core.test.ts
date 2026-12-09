import { test } from "bun:test";
import { runCoreVerification } from "./verify_core";

test("Nexime Core E2E Verification", async () => {
  await runCoreVerification(true);
}, 25000);
