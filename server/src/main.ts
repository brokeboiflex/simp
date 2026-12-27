import { readFileSync } from "node:fs";
import { drizzle } from "drizzle-orm/postgres-js";
import {
  createPostgresClient,
  createStores,
  createStateStore,
} from "@brokeboiflex/simp/adapters/drizzle";
import { createGateway, MAX_STREAM_BYTES, serveBun } from "./gateway";

function required(name: string) {
  const v = process.env[name];
  if (!v) throw new Error(`${name} is required; see server/.env.example`);
  return v;
}

export function parseListenPort(raw: string | undefined, fallback = 3000): number {
  if (raw === undefined) return fallback;
  const trimmed = raw.trim();
  if (trimmed.length === 0 || !/^\d+$/.test(trimmed)) {
    throw new Error(`PORT must be an integer from 1 to 65535, got "${raw}"`);
  }
  const port = Number(trimmed);
  if (!Number.isSafeInteger(port) || port < 1 || port > 65535) {
    throw new Error(`PORT must be an integer from 1 to 65535, got "${raw}"`);
  }
  return port;
}

const port = parseListenPort(process.env.PORT);
const cert = process.env.TLS_CERT_PATH?.trim() || undefined;
const key = process.env.TLS_KEY_PATH?.trim() || undefined;
if (!!cert !== !!key) {
  throw new Error("TLS_CERT_PATH and TLS_KEY_PATH must be set together");
}
const tls = cert && key ? { cert: readFileSync(cert), key: readFileSync(key) } : undefined;

const client = createPostgresClient(required("DATABASE_URL"), { max: 10 });
const db = drizzle(client);
const gateway = createGateway({
  stores: createStores(db),
  state: createStateStore(db),
  serverSecret: required("SERVER_SECRET"),
  fcm: {
    projectId: required("FIREBASE_PROJECT_ID"),
    clientEmail: process.env.FIREBASE_CLIENT_EMAIL,
    privateKey: process.env.FIREBASE_PRIVATE_KEY,
  },
});
const server = await serveBun(gateway, {
  hostname: process.env.HOST ?? "127.0.0.1",
  port,
  maxBodyBytes: MAX_STREAM_BYTES,
  ...(tls ? { tls } : {}),
});
const stopWebhooks = gateway.sender.startWebhookDelivery();
console.log(`SIMP listening on ${server.url}`);
let stopping = false;
async function stop() {
  if (stopping) return;
  stopping = true;
  stopWebhooks();
  let gracefulTimer: ReturnType<typeof setTimeout> | undefined;
  await Promise.race([
    server.stop(false),
    new Promise<void>((resolve) => {
      gracefulTimer = setTimeout(resolve, 10_000);
      gracefulTimer.unref?.();
    }),
  ]);
  if (gracefulTimer !== undefined) clearTimeout(gracefulTimer);
  await gateway.drain?.(5_000);
  gateway.stop();
  let forceTimer: ReturnType<typeof setTimeout> | undefined;
  await Promise.race([
    server.stop(true),
    new Promise<void>((resolve) => {
      forceTimer = setTimeout(resolve, 500);
      forceTimer.unref?.();
    }),
  ]);
  if (forceTimer !== undefined) clearTimeout(forceTimer);
  await client.end({ timeout: 5 });
}
function handleShutdownSignal() {
  stop().finally(() => {
    process.exit(0);
  });
}
process.on("SIGINT", handleShutdownSignal);
process.on("SIGTERM", handleShutdownSignal);
