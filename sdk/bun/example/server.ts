/**
 * Reference HTTP wiring for anytech-sender using Bun.serve.
 *
 * The SDK core (`src/`) is framework-agnostic. This file is one possible
 * wiring with `Bun.serve` and the Drizzle adapter.
 *
 * Run with: bun example/server.ts
 */

import { drizzle } from "drizzle-orm/postgres-js";
import postgres from "postgres";
import {
  createSender,
  HttpError,
  requireDeviceAccess,
  requireServer,
  toResponse,
} from "../src/index";
import { createStores } from "../adapters/drizzle/index";

const DATABASE_URL = process.env.DATABASE_URL;
const SERVER_SECRET = process.env.SERVER_SECRET ?? "";

if (!DATABASE_URL) {
  console.error("DATABASE_URL is required");
  process.exit(1);
}
if (!SERVER_SECRET) {
  console.error("SERVER_SECRET is required");
  process.exit(1);
}
if (
  !process.env.FIREBASE_PROJECT_ID ||
  !process.env.FIREBASE_CLIENT_EMAIL ||
  !process.env.FIREBASE_PRIVATE_KEY
) {
  console.error(
    "FIREBASE_PROJECT_ID, FIREBASE_CLIENT_EMAIL, FIREBASE_PRIVATE_KEY are required",
  );
  process.exit(1);
}

const client = postgres(DATABASE_URL, { max: 10 });
const db = drizzle(client);
const stores = createStores(db);

const sender = createSender({
  stores,
  serverSecret: SERVER_SECRET,
  fcm: {
    projectId: process.env.FIREBASE_PROJECT_ID!,
    clientEmail: process.env.FIREBASE_CLIENT_EMAIL!,
    privateKey: process.env.FIREBASE_PRIVATE_KEY!.replace(/\\n/g, "\n"),
  },
});

const stopDelivery = sender.startWebhookDelivery();
process.on("SIGTERM", () => {
  stopDelivery();
  client.end();
  process.exit(0);
});

const json = (data: unknown, status = 200) =>
  new Response(JSON.stringify({ data }), {
    status,
    headers: { "Content-Type": "application/json" },
  });

const errorResponse = (err: unknown) => {
  const { status, body } = toResponse(err);
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  });
};

const uuidRe =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;

Bun.serve({
  port: Number(process.env.PORT ?? 3000),

  async fetch(req) {
    const url = new URL(req.url);
    const parts = url.pathname.split("/").filter(Boolean);
    const method = req.method.toUpperCase();

    try {
      if (url.pathname === "/health") return json({ ok: true });

      // --- Devices ---
      if (parts[0] === "devices" && parts.length === 1) {
        if (method === "POST") {
          const body = (await req.json()) as any;
          const result = await sender.registerDevice(body);
          return json({ ...result.device, apiKey: result.apiKey }, 201);
        }
        if (method === "GET") {
          requireServer(req, SERVER_SECRET);
          return json(await sender.getDevices());
        }
      }

      if (
        parts[0] === "devices" &&
        parts.length === 2 &&
        uuidRe.test(parts[1])
      ) {
        const deviceId = parts[1];
        await requireDeviceAccess(stores.devices, req, deviceId, SERVER_SECRET);
        if (method === "GET") return json(await sender.getDevice(deviceId));
        if (method === "PATCH") {
          const body = (await req.json()) as any;
          return json(await sender.updateDevice(deviceId, body));
        }
      }

      if (
        parts[0] === "devices" &&
        parts[2] === "send-sms" &&
        method === "POST"
      ) {
        const deviceId = parts[1];
        await requireDeviceAccess(stores.devices, req, deviceId, SERVER_SECRET);
        const body = (await req.json()) as any;
        return json(await sender.sendSMS({ deviceId, ...body }));
      }

      if (
        parts[0] === "devices" &&
        parts[2] === "send-bulk-sms" &&
        method === "POST"
      ) {
        const deviceId = parts[1];
        await requireDeviceAccess(stores.devices, req, deviceId, SERVER_SECRET);
        const body = (await req.json()) as any;
        return json(await sender.sendBulkSMS({ deviceId, ...body }));
      }

      if (
        parts[0] === "devices" &&
        parts[2] === "receive-sms" &&
        method === "POST"
      ) {
        const deviceId = parts[1];
        await requireDeviceAccess(stores.devices, req, deviceId, SERVER_SECRET);
        const body = (await req.json()) as any;
        return json(await sender.receiveSMS({ deviceId, ...body }));
      }

      if (
        parts[0] === "devices" &&
        parts[2] === "messages" &&
        method === "GET"
      ) {
        const deviceId = parts[1];
        await requireDeviceAccess(stores.devices, req, deviceId, SERVER_SECRET);
        return json(
          await sender.getMessages(deviceId, {
            type: (url.searchParams.get("type") as any) ?? undefined,
            page: url.searchParams.get("page")
              ? Number(url.searchParams.get("page"))
              : undefined,
            limit: url.searchParams.get("limit")
              ? Number(url.searchParams.get("limit"))
              : undefined,
          }),
        );
      }

      if (
        parts[0] === "devices" &&
        parts[2] === "get-received-sms" &&
        method === "GET"
      ) {
        const deviceId = parts[1];
        await requireDeviceAccess(stores.devices, req, deviceId, SERVER_SECRET);
        return json(
          await sender.getReceivedSMS(deviceId, {
            page: url.searchParams.get("page")
              ? Number(url.searchParams.get("page"))
              : undefined,
            limit: url.searchParams.get("limit")
              ? Number(url.searchParams.get("limit"))
              : undefined,
          }),
        );
      }

      if (
        parts[0] === "devices" &&
        parts[2] === "sms-status" &&
        method === "PATCH"
      ) {
        const deviceId = parts[1];
        await requireDeviceAccess(stores.devices, req, deviceId, SERVER_SECRET);
        const body = (await req.json()) as any;
        return json(await sender.updateSMSStatus({ deviceId, ...body }));
      }

      if (
        parts[0] === "devices" &&
        parts[2] === "sms" &&
        parts.length === 4 &&
        method === "GET"
      ) {
        const deviceId = parts[1];
        const smsId = parts[3];
        await requireDeviceAccess(stores.devices, req, deviceId, SERVER_SECRET);
        return json(await sender.getSMS(deviceId, smsId));
      }

      if (
        parts[0] === "devices" &&
        parts[2] === "sms-batch" &&
        parts.length === 4 &&
        method === "GET"
      ) {
        const deviceId = parts[1];
        const batchId = parts[3];
        await requireDeviceAccess(stores.devices, req, deviceId, SERVER_SECRET);
        return json(await sender.getSmsBatch(deviceId, batchId));
      }

      // --- Stats ---
      if (parts[0] === "stats" && parts.length === 1 && method === "GET") {
        requireServer(req, SERVER_SECRET);
        return json(await sender.getStats());
      }

      // --- Webhooks ---
      if (parts[0] === "webhooks" && parts.length === 1) {
        requireServer(req, SERVER_SECRET);
        if (method === "POST") {
          const body = (await req.json()) as any;
          return json(await sender.createWebhook(body), 201);
        }
        if (method === "GET") return json(await sender.listWebhooks());
      }

      if (
        parts[0] === "webhooks" &&
        parts[1] === "notifications" &&
        method === "GET"
      ) {
        requireServer(req, SERVER_SECRET);
        return json(
          await sender.listNotifications({
            page: url.searchParams.get("page")
              ? Number(url.searchParams.get("page"))
              : undefined,
            limit: url.searchParams.get("limit")
              ? Number(url.searchParams.get("limit"))
              : undefined,
          }),
        );
      }

      if (
        parts[0] === "webhooks" &&
        parts.length === 2 &&
        uuidRe.test(parts[1])
      ) {
        requireServer(req, SERVER_SECRET);
        const id = parts[1];
        if (method === "GET") return json(await sender.getWebhook(id));
        if (method === "PATCH") {
          const body = (await req.json()) as any;
          return json(await sender.updateWebhook(id, body));
        }
      }

      return new Response("Not Found", { status: 404 });
    } catch (err) {
      if (err instanceof HttpError) return errorResponse(err);
      console.error("Unhandled error:", err);
      return errorResponse(err);
    }
  },
});

console.log(
  "anytech-sender listening on http://localhost:" + (process.env.PORT ?? 3000),
);
