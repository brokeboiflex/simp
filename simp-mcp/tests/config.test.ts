// Credential selection contract (simp-mcp/.env.example): a service-account
// file wins; otherwise FIREBASE_PROJECT_ID with Application Default Credentials.
import { afterEach, expect, test } from "bun:test";
import { mkdtempSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { loadConfig, loadRemoteConfig } from "../src/config";

const saved = { ...process.env };
afterEach(() => {
  process.env = { ...saved };
});
function env(values: Record<string, string | undefined>) {
  process.env = {
    ...saved,
    SERVER_SECRET: "test-secret",
    FIREBASE_SERVICE_ACCOUNT_PATH: undefined,
    FIREBASE_PROJECT_ID: undefined,
    SIMP_MCP_GATEWAY_URL: undefined,
    ...values,
  };
}

test("service-account file supplies project and FCM signing identity", () => {
  const path = join(mkdtempSync(join(tmpdir(), "simp-mcp-")), "sa.json");
  writeFileSync(
    path,
    JSON.stringify({
      project_id: "from-file",
      client_email: "sa@from-file.iam.gserviceaccount.com",
      private_key:
        "-----BEGIN PRIVATE KEY-----\\nX\\n-----END PRIVATE KEY-----\\n",
    }),
  );
  env({ FIREBASE_SERVICE_ACCOUNT_PATH: path, FIREBASE_PROJECT_ID: "ignored" });
  const { firebase } = loadConfig();
  expect(firebase.projectId).toBe("from-file");
  expect(firebase.serviceAccount?.private_key).toContain("\nX\n");
});

test("without a file, FIREBASE_PROJECT_ID selects Application Default Credentials", () => {
  env({ FIREBASE_PROJECT_ID: "adc-project" });
  const { firebase } = loadConfig();
  expect(firebase.serviceAccount).toBeUndefined();
  expect(firebase.projectId).toBe("adc-project");
});

test("neither credential source fails with both options named", () => {
  env({});
  expect(() => loadConfig()).toThrow(
    /FIREBASE_SERVICE_ACCOUNT_PATH, or FIREBASE_PROJECT_ID/,
  );
});

// Wrapper mode (simp-mcp/.env.example): only SIMP_MCP_GATEWAY_URL selects it.
test("SIMP_MCP_GATEWAY_URL wraps that gateway without Firebase credentials", () => {
  env({ SIMP_MCP_GATEWAY_URL: "https://gw.example/api/v1/sender/", DEFAULT_SIM_NUMBER: "2" });
  expect(loadRemoteConfig()).toEqual({
    url: "https://gw.example/api/v1/sender/",
    serverSecret: "test-secret",
    defaultSimNumber: 2,
  });
});

test("the CLI's SIMP_URL alone keeps simp-mcp hosting its own gateway", () => {
  env({ SIMP_URL: "https://gw.example/" });
  expect(loadRemoteConfig()).toBeUndefined();
});
