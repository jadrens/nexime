import { useIsolatedEnvironment } from "./isolated_environment";
import { test } from "bun:test";
import { runCoreVerification } from "./verify_core";

useIsolatedEnvironment();

test("Nexime Core E2E Verification", async () => {
  await runCoreVerification(true);
}, 25000);
