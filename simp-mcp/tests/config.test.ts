// Credential selection contract (simp-mcp/.env.example): a service-account
// file wins; otherwise FIREBASE_PROJECT_ID with Application Default Credentials.
import { afterEach, expect, test } from "bun:test";
import { mkdtempSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { loadConfig, loadRemoteConfig, parseListenPort } from "../src/config";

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

test("validates WEBHOOK_DELIVERY_INTERVAL_MS (>= 100), PORT (1..65535), and DEFAULT_SIM_NUMBER (1..8)", () => {
  for (const badInterval of ["0", "-10", "99", "abc", "NaN", "100.5", "   "]) {
    env({
      FIREBASE_PROJECT_ID: "adc-project",
      WEBHOOK_DELIVERY_INTERVAL_MS: badInterval,
    });
    expect(() => loadConfig()).toThrow(/WEBHOOK_DELIVERY_INTERVAL_MS/);
  }
  env({
    FIREBASE_PROJECT_ID: "adc-project",
    WEBHOOK_DELIVERY_INTERVAL_MS: "100",
    DEFAULT_SIM_NUMBER: "8",
  });
  expect(loadConfig().webhookDeliveryIntervalMs).toBe(100);
  expect(loadConfig().defaultSimNumber).toBe(8);

  for (const badSim of ["0", "9", "99", "-1"]) {
    env({
      FIREBASE_PROJECT_ID: "adc-project",
      DEFAULT_SIM_NUMBER: badSim,
    });
    expect(() => loadConfig()).toThrow(/DEFAULT_SIM_NUMBER/);
  }

  expect(parseListenPort(undefined)).toBe(3000);
  expect(parseListenPort("1")).toBe(1);
  expect(parseListenPort("65535")).toBe(65535);
  for (const badPort of ["", "   ", "0", "65536", "-1", "NaN", "3000.5", "abc"]) {
    expect(() => parseListenPort(badPort)).toThrow(/PORT/);
  }
});
