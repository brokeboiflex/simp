import type { Stores } from "../abstractions.js";
import { requireDeviceAccess, requireServer } from "../auth.js";
import { badRequest, HttpError, notFound } from "../errors.js";
import { MAX_MMS_BYTES } from "../mms.js";
import type { Sender } from "../sender.js";
import { canonicalId, isUuid } from "../utils.js";

const DEFAULT_JSON_BODY_LIMIT = Math.ceil(MAX_MMS_BYTES / 3) * 4 + 131072;
/** Tight 64 KiB JSON body limit for small control/admin routes (devices, enrollments, commands, events, webhooks, sms-status). */
export const MAX_SMALL_JSON_BODY_BYTES = 64 * 1024;
/** 256 KiB JSON body limit for medium routes (128 KiB command results + JSON framing, text-only bulk SMS batches). */
export const MAX_MEDIUM_JSON_BODY_BYTES = 256 * 1024;

export async function readJsonBody(
  req: Request,
  limit = DEFAULT_JSON_BODY_LIMIT,
): Promise<any> {
  const rawCl = req.headers.get("content-length");
  if (rawCl !== null) {
    const trimmed = rawCl.trim();
    if (trimmed.length > 0) {
      if (!/^\d+$/.test(trimmed)) {
        throw badRequest("Invalid Content-Length");
      }
      const parsedLen = Number(trimmed);
      if (!Number.isSafeInteger(parsedLen) || parsedLen > limit) {
        throw new HttpError(413, "Request body too large");
      }
    }
  }
  if (!req.body) {
    throw new SyntaxError("Unexpected end of JSON input");
  }
  const reader = req.body.getReader();
  const chunks: Uint8Array[] = [];
  let total = 0;
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      total += value.byteLength;
      if (total > limit) {
        await reader.cancel().catch(() => {});
        throw new HttpError(413, "Request body too large");
      }
      chunks.push(value);
    }
  } finally {
    try {
      reader.releaseLock();
    } catch {
      // Ignore release errors after cancel.
    }
  }
  return JSON.parse(Buffer.concat(chunks, total).toString("utf8"));
}

// Stored credentials that responses never carry: the device key hash signs commands,
// and a webhook signingSecret is write-only (spec/schemas/webhook-subscription.json).
const privateFields = new Set(["apiKeyHash", "signingSecret"]);
export function publicData(data: any): any {
  if (Array.isArray(data)) return data.map(publicData);
  if (data && typeof data === "object" && !(data instanceof Date))
    return Object.fromEntries(Object.entries(data).filter(([k]) => !privateFields.has(k)).map(([k, v]) => [k, publicData(v)]));
  return data;
}
const json = (data: unknown, status = 200) => Response.json({ data: publicData(data) }, { status });
export async function smsRoutes(req: Request, url: URL, parts: string[], sender: Sender, stores: Stores, secret: string): Promise<Response> {
  const method = req.method;
      // --- Devices ---
      if (parts[0] === "devices" && parts.length === 1) {
        if (method === "GET") {
          requireServer(req, secret);
          return json(await sender.getDevices());
        }
      }

      if (
        parts[0] === "devices" &&
        parts.length === 2 &&
        isUuid(parts[1])
      ) {
        const deviceId = parts[1];
        const identity = await requireDeviceAccess(stores.devices, req, deviceId, secret);
        if (method === "GET") {
          const device = await sender.getDevice(deviceId);
          if (!device) throw notFound("Device not found");
          return json(device);
        }
        if (method === "PATCH") {
          const body = await readJsonBody(req, MAX_SMALL_JSON_BODY_BYTES);
          const device = await sender.updateDevice(deviceId, body);
          // An admin disable revokes the key; a phone pausing itself keeps it (spec/auth.md#revocation).
          return json(identity.kind === "server" && body?.enabled === false ? await sender.revokeDevice(deviceId) : device);
        }
      }

      if (
        parts[0] === "devices" &&
        parts[2] === "send-sms" &&
        method === "POST"
      ) {
        const deviceId = parts[1];
        await requireDeviceAccess(stores.devices, req, deviceId, secret);
        const body = await readJsonBody(req, DEFAULT_JSON_BODY_LIMIT);
        return json(await sender.sendSMS({ ...body, deviceId }));
      }

      if (
        parts[0] === "devices" &&
        parts[2] === "send-bulk-sms" &&
        method === "POST"
      ) {
        const deviceId = parts[1];
        await requireDeviceAccess(stores.devices, req, deviceId, secret);
        const body = await readJsonBody(req, MAX_MEDIUM_JSON_BODY_BYTES);
        return json(await sender.sendBulkSMS({ ...body, deviceId }));
      }

      if (
        parts[0] === "devices" &&
        parts[2] === "receive-sms" &&
        method === "POST"
      ) {
        const deviceId = parts[1];
        await requireDeviceAccess(stores.devices, req, deviceId, secret);
        const body = await readJsonBody(req, DEFAULT_JSON_BODY_LIMIT);
        return json(await sender.receiveSMS({ ...body, deviceId }));
      }

      if (
        parts[0] === "devices" &&
        parts[2] === "messages" &&
        method === "GET"
      ) {
        const deviceId = parts[1];
        await requireDeviceAccess(stores.devices, req, deviceId, secret);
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
        await requireDeviceAccess(stores.devices, req, deviceId, secret);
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
        await requireDeviceAccess(stores.devices, req, deviceId, secret);
        const body = await readJsonBody(req, MAX_SMALL_JSON_BODY_BYTES);
        return json(await sender.updateSMSStatus({ ...body, deviceId }));
      }

      if (
        parts[0] === "devices" &&
        parts[2] === "sms" &&
        parts.length === 4 &&
        method === "GET"
      ) {
        const deviceId = parts[1];
        const smsId = parts[3];
        await requireDeviceAccess(stores.devices, req, deviceId, secret);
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
        await requireDeviceAccess(stores.devices, req, deviceId, secret);
        return json(await sender.getSmsBatch(deviceId, batchId));
      }

      if (
        parts[0] === "devices" &&
        parts[2] === "media" &&
        parts.length === 4 &&
        method === "GET"
      ) {
        const deviceId = parts[1];
        const mediaId = parts[3];
        await requireDeviceAccess(stores.devices, req, deviceId, secret);
        return json(await sender.getMedia(deviceId, mediaId));
      }

      // --- Stats ---
      if (parts[0] === "stats" && parts.length === 1 && method === "GET") {
        requireServer(req, secret);
        return json(await sender.getStats());
      }

      // --- Webhooks ---
      if (parts[0] === "webhooks" && parts.length === 1) {
        requireServer(req, secret);
        if (method === "POST") {
          const body = await readJsonBody(req, MAX_SMALL_JSON_BODY_BYTES);
          return json(await sender.createWebhook(body), 201);
        }
        if (method === "GET") return json(await sender.listWebhooks());
      }

      if (
        parts[0] === "webhooks" &&
        parts[1] === "notifications" &&
        method === "GET"
      ) {
        requireServer(req, secret);
        const subscriptionId = canonicalId(url.searchParams.get("webhookSubscriptionId") ?? undefined);
        if (subscriptionId !== undefined && !isUuid(subscriptionId)) throw badRequest("webhookSubscriptionId must be a UUID");
        return json(
          await sender.listNotifications({
            page: url.searchParams.get("page")
              ? Number(url.searchParams.get("page"))
              : undefined,
            limit: url.searchParams.get("limit")
              ? Number(url.searchParams.get("limit"))
              : undefined,
            webhookSubscriptionId: subscriptionId,
            event: url.searchParams.get("event") ?? undefined,
          }),
        );
      }

      if (
        parts[0] === "webhooks" &&
        parts.length === 2 &&
        isUuid(parts[1])
      ) {
        requireServer(req, secret);
        const id = parts[1];
        if (method === "GET") {
          const webhook = await sender.getWebhook(id);
          if (!webhook) throw notFound("Webhook not found");
          return json(webhook);
        }
        if (method === "PATCH") {
          const body = await readJsonBody(req, MAX_SMALL_JSON_BODY_BYTES);
          return json(await sender.updateWebhook(id, body));
        }
      }

  return new Response("Not Found", { status: 404 });
}
