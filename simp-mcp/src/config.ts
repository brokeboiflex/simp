/**
 * Loads and validates environment configuration for simp-mcp.
 *
 * The MCP server is "the backend", so it owns a single set of Firebase
 * credentials (service account JSON) and a single server secret. AI agents
 * that connect to it act on its behalf.
 */

import { readFileSync } from "node:fs";
import { resolve } from "node:path";

export interface FirebaseServiceAccount {
  project_id: string;
  client_email: string;
  private_key: string;
  [key: string]: unknown;
}

export interface AppConfig {
  firebase: {
    /** Absent when Application Default Credentials are used instead. */
    serviceAccount: FirebaseServiceAccount | undefined;
    projectId: string;
    databaseId: string | undefined;
  };
  serverSecret: string;
  defaultSimNumber: number | undefined;
  webhookDeliveryIntervalMs: number;
}

function readEnv(name: string): string | undefined {
  const value = process.env[name];
  if (value && value.trim().length > 0) return value.trim();
  return undefined;
}

function requireEnv(name: string): string {
  const value = readEnv(name);
  if (!value) {
    throw new Error(
      `Missing required env var ${name}. See simp-mcp/.env.example.`,
    );
  }
  return value;
}

function loadServiceAccount(path: string): FirebaseServiceAccount {
  const absolute = resolve(path);
  let raw: string;
  try {
    raw = readFileSync(absolute, "utf8");
  } catch (err) {
    throw new Error(
      `Could not read FIREBASE_SERVICE_ACCOUNT_PATH=${absolute}: ${(err as Error).message}`,
    );
  }
  let parsed: unknown;
  try {
    parsed = JSON.parse(raw);
  } catch (err) {
    throw new Error(
      `FIREBASE_SERVICE_ACCOUNT_PATH=${absolute} is not valid JSON: ${(err as Error).message}`,
    );
  }
  const sa = parsed as Partial<FirebaseServiceAccount>;
  if (!sa.project_id || !sa.client_email || !sa.private_key) {
    throw new Error(
      `Service account JSON at ${absolute} is missing project_id, client_email, or private_key.`,
    );
  }
  // The JSON file ships `\n` literals inside the key string; real newlines
  // are required for both Firestore auth and FCM JWT signing.
  sa.private_key = sa.private_key.replace(/\\n/g, "\n");
  return sa as FirebaseServiceAccount;
}

export function loadConfig(): AppConfig {
  // A service account file wins. Without one, firebase-admin and the SDK's FCM
  // client resolve Application Default Credentials themselves, as the
  // PostgreSQL host does; ADC carries no project, so it must be named.
  const path = readEnv("FIREBASE_SERVICE_ACCOUNT_PATH");
  const serviceAccount = path ? loadServiceAccount(path) : undefined;
  const projectId =
    serviceAccount?.project_id ?? readEnv("FIREBASE_PROJECT_ID");
  if (!projectId) {
    throw new Error(
      "Set FIREBASE_SERVICE_ACCOUNT_PATH, or FIREBASE_PROJECT_ID with Application Default Credentials. See simp-mcp/.env.example.",
    );
  }
  return {
    firebase: {
      serviceAccount,
      projectId,
      databaseId: readEnv("FIRESTORE_DATABASE_ID") || undefined,
    },
    serverSecret: requireEnv("SERVER_SECRET"),
    defaultSimNumber: readEnv("DEFAULT_SIM_NUMBER")
      ? Number(readEnv("DEFAULT_SIM_NUMBER"))
      : undefined,
    webhookDeliveryIntervalMs: readEnv("WEBHOOK_DELIVERY_INTERVAL_MS")
      ? Number(readEnv("WEBHOOK_DELIVERY_INTERVAL_MS"))
      : 5_000,
  };
}
