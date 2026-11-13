import { drizzle } from "drizzle-orm/postgres-js";
import postgres from "postgres";
import { createStores, createStateStore } from "@brokeboiflex/simp/adapters/drizzle";
import { createGateway, MAX_REQUEST_BODY_BYTES } from "./gateway";
function required(name: string) { const v = process.env[name]; if (!v) throw new Error(`${name} is required; see server/.env.example`); return v; }
const client = postgres(required("DATABASE_URL"), { max: 10 });
const db = drizzle(client);
const gateway = createGateway({ stores: createStores(db), state: createStateStore(db), serverSecret: required("SERVER_SECRET"),
  fcm: { projectId: required("FIREBASE_PROJECT_ID"), clientEmail: process.env.FIREBASE_CLIENT_EMAIL, privateKey: process.env.FIREBASE_PRIVATE_KEY } });
const cert = process.env.TLS_CERT_PATH; const key = process.env.TLS_KEY_PATH;
if (!!cert !== !!key) throw new Error("TLS_CERT_PATH and TLS_KEY_PATH must be set together");
const server = Bun.serve({ hostname: process.env.HOST ?? "127.0.0.1", port: Number(process.env.PORT ?? 3000), maxRequestBodySize: MAX_REQUEST_BODY_BYTES,
  fetch: gateway.fetch, websocket: gateway.websocket, ...(cert && key ? { tls: { cert: Bun.file(cert), key: Bun.file(key) } } : {}) });
const stopWebhooks = gateway.sender.startWebhookDelivery();
console.log(`SIMP listening on ${server.url}`);
async function stop() { stopWebhooks(); gateway.stop(); await server.stop(true); await client.end(); }
process.on("SIGINT", () => { void stop(); }); process.on("SIGTERM", () => { void stop(); });
