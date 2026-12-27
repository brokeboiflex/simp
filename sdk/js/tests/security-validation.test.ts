import { describe, expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { PGlite } from "@electric-sql/pglite";
import { drizzle } from "drizzle-orm/pglite";
import { createStores } from "../adapters/drizzle/stores";
import {
  ControlPlane,
  createGateway,
  createWebhook,
  FcmClient,
  hashApiKey,
  HttpError,
  parseSimNumber,
  receiveSMS,
  registerDevice,
  resolveDeviceByApiKey,
  revokeDevice,
  safeEqual,
  sendBulkSMS,
  sendSMS,
  startWebhookDelivery,
  toResponse,
  updateDevice,
  updateSMSStatus,
  updateWebhook,
  validateCommand,
  verifyServerSecret,
  type Device,
  type DeviceStore,
  type Sms,
  type SmsBatch,
  type SmsStore,
  type SocketPeer,
  type WebhookNotification,
  type WebhookStore,
  type WebhookSubscription,
} from "../src";
import { devicesFixture, memoryState } from "./fixtures";

async function expectHttpStatus(fn: () => unknown, status: number) {
  let caught: unknown;
  try {
    await fn();
  } catch (err) {
    caught = err;
  }
  expect(caught).toBeInstanceOf(HttpError);
  expect((caught as HttpError).status).toBe(status);
}

describe("WebSocket auth epoch (wsAuthEpoch)", () => {
  test("revoking a device between authorize() and open() closes peer with 1008 and forwards nothing", async () => {
    const f = devicesFixture();
    const state = memoryState();
    const gateway = createGateway({
      stores: { devices: f.devices, sms: {} as SmsStore, webhooks: {} as WebhookStore },
      state,
      serverSecret: "secret",
      fcm: { projectId: "p", clientEmail: "c", privateKey: "k" },
    });
    try {
      await gateway.control.grant(f.id, ["screen"]);
      const devReq = new Request(`http://localhost/devices/${f.id}/screen/session-1234`, {
        method: "GET",
        headers: { upgrade: "websocket", "x-api-key": f.key },
      });
      const conReq = new Request(`http://localhost/devices/${f.id}/screen/session-1234`, {
        method: "GET",
        headers: { upgrade: "websocket", "x-server-secret": "secret" },
      });
      const devSock = gateway.accept(devReq)!;
      const conSock = gateway.accept(conReq)!;
      expect(await devSock.authorize()).toBeUndefined();
      expect(await conSock.authorize()).toBeUndefined();

      // Admin revokes device AFTER authorize() succeeded but BEFORE open() attaches.
      const revokeRes = await gateway.handle(
        new Request(`http://localhost/devices/${f.id}`, {
          method: "PATCH",
          headers: { "x-server-secret": "secret", "content-type": "application/json" },
          body: JSON.stringify({ enabled: false }),
        }),
      );
      expect(revokeRes.status).toBe(200);

      const closedCodes: Array<{ role: string; code?: number }> = [];
      let forwarded = 0;
      const devPeer: SocketPeer = {
        send: () => {},
        close: (code) => closedCodes.push({ role: "device", code }),
      };
      const conPeer: SocketPeer = {
        send: () => {
          forwarded++;
        },
        close: (code) => closedCodes.push({ role: "consumer", code }),
      };

      devSock.open(devPeer);
      conSock.open(conPeer);
      devSock.message(new Uint8Array([1, 2, 3, 4]));
      await Bun.sleep(20);

      expect(closedCodes).toEqual([
        { role: "device", code: 1008 },
        { role: "consumer", code: 1008 },
      ]);
      expect(forwarded).toBe(0);
    } finally {
      gateway.stop();
    }
  });

  test("revoking a grant mid-authorize rejects the handshake with 403", async () => {
    const f = devicesFixture();
    const state = memoryState();
    let releaseRead!: () => void;
    const readStarted = new Promise<void>((r) => {
      releaseRead = r;
    });
    let unblockRead!: () => void;
    const readGate = new Promise<void>((r) => {
      unblockRead = r;
    });
    let gated = false;
    const slowState = {
      transact: state.transact.bind(state),
      read: async <T,>(key: string, view: (s: Record<string, any>) => T) => {
        if (!gated && key.startsWith("device:")) {
          gated = true;
          releaseRead();
          await readGate;
        }
        return state.read(key, view);
      },
    };
    const gateway = createGateway({
      stores: { devices: f.devices, sms: {} as SmsStore, webhooks: {} as WebhookStore },
      state: slowState,
      serverSecret: "secret",
      fcm: { projectId: "p", clientEmail: "c", privateKey: "k" },
    });
    try {
      await gateway.control.grant(f.id, ["screen"]);
      const sock = gateway.accept(
        new Request(`http://localhost/devices/${f.id}/screen/session-5678`, {
          method: "GET",
          headers: { upgrade: "websocket", "x-server-secret": "secret" },
        }),
      )!;
      const authPromise = sock.authorize();
      await readStarted;
      await gateway.control.grant(f.id, ["sms"]);
      unblockRead();
      const rejected = await authPromise;
      expect(rejected).toBeDefined();
      expect(rejected!.status).toBe(403);
    } finally {
      gateway.stop();
    }
  });
});

describe("Webhooks redirect blocking, validation, and loop isolation", () => {
  test("deliverOne blocks 3xx redirects and isolates a bad signingSecret from healthy subscribers", async () => {
    let targetHits = 0;
    let redirectHits = 0;
    let healthyHits = 0;
    const server = Bun.serve({
      port: 0,
      hostname: "127.0.0.1",
      fetch(req) {
        const url = new URL(req.url);
        if (url.pathname === "/redirect") {
          redirectHits++;
          return new Response(null, {
            status: 302,
            headers: { Location: `http://127.0.0.1:${server.port}/secret-target` },
          });
        }
        if (url.pathname === "/secret-target") {
          targetHits++;
          return new Response("ok", { status: 200 });
        }
        if (url.pathname === "/healthy") {
          healthyHits++;
          return new Response("ok", { status: 200 });
        }
        return new Response("not found", { status: 404 });
      },
    });

    try {
      const subBad = crypto.randomUUID();
      const subRedirect = crypto.randomUUID();
      const subHealthy = crypto.randomUUID();
      const subs = new Map<string, WebhookSubscription>([
        [
          subBad,
          {
            id: subBad,
            isActive: true,
            events: ["message.received"],
            deliveryUrl: `http://127.0.0.1:${server.port}/healthy`,
            signingSecret: "", // corrupt DB row
            successfulDeliveryCount: 0,
            deliveryFailureCount: 0,
            deliveryAttemptCount: 0,
            createdAt: new Date(),
            updatedAt: new Date(),
          },
        ],
        [
          subRedirect,
          {
            id: subRedirect,
            isActive: true,
            events: ["message.received"],
            deliveryUrl: `http://127.0.0.1:${server.port}/redirect`,
            signingSecret: "redir-secret",
            successfulDeliveryCount: 0,
            deliveryFailureCount: 0,
            deliveryAttemptCount: 0,
            createdAt: new Date(),
            updatedAt: new Date(),
          },
        ],
        [
          subHealthy,
          {
            id: subHealthy,
            isActive: true,
            events: ["message.received"],
            deliveryUrl: `http://127.0.0.1:${server.port}/healthy`,
            signingSecret: "good-secret",
            successfulDeliveryCount: 0,
            deliveryFailureCount: 0,
            deliveryAttemptCount: 0,
            createdAt: new Date(),
            updatedAt: new Date(),
          },
        ],
      ]);

      const due: WebhookNotification[] = [subBad, subRedirect, subHealthy].map((subId) => ({
        id: crypto.randomUUID(),
        webhookSubscriptionId: subId,
        event: "message.received",
        payload: { event: "message.received" },
        smsId: null,
        deliveryAttemptCount: 0,
        nextDeliveryAttemptAt: new Date(Date.now() - 1000),
        deliveredAt: null,
        lastDeliveryAttemptAt: null,
        deliveryAttemptAbortedAt: null,
        createdAt: new Date(),
        updatedAt: new Date(),
      }));

      const stats = new Map<string, { ok: number; fail: number }>();
      const updates = new Map<string, any>();
      const store = {
        listDueNotifications: async () =>
          due.filter((n) => n.nextDeliveryAttemptAt && n.nextDeliveryAttemptAt <= new Date()),
        getSubscription: async (id: string) => subs.get(id) ?? null,
        updateNotification: async (id: string, patch: any) => {
          updates.set(id, patch);
          const n = due.find((x) => x.id === id);
          if (n) Object.assign(n, patch);
        },
        incrementSubscriptionDeliveryStats: async (id: string, ok: boolean) => {
          const cur = stats.get(id) ?? { ok: 0, fail: 0 };
          if (ok) cur.ok++;
          else cur.fail++;
          stats.set(id, cur);
        },
      } as unknown as WebhookStore;

      const stop = startWebhookDelivery(store, 15);
      await Bun.sleep(150);
      stop();

      expect(redirectHits).toBe(1);
      expect(targetHits).toBe(0);
      expect(healthyHits).toBe(1);
      expect(stats.get(subBad)).toEqual({ ok: 0, fail: 1 });
      expect(stats.get(subRedirect)).toEqual({ ok: 0, fail: 1 });
      expect(stats.get(subHealthy)).toEqual({ ok: 1, fail: 0 });
      expect(updates.get(due[2]!.id)?.deliveredAt).toBeInstanceOf(Date);
    } finally {
      server.stop(true);
    }
  });

  test("createWebhook and updateWebhook strictly validate all fields", async () => {
    const id = crypto.randomUUID();
    const store = {
      createSubscription: async (input: any) => ({ id, ...input }),
      updateSubscription: async (_id: string, input: any) => ({ id, ...input }),
    } as unknown as WebhookStore;

    const badStrings: unknown[] = [null, "", "   ", 123, true, [], {}, "https://a\0b", "https://a\uD800b"];
    for (const bad of badStrings) {
      await expectHttpStatus(
        () => createWebhook(store, { deliveryUrl: bad as any, signingSecret: "sec", events: ["message.received"] }),
        400,
      );
      await expectHttpStatus(
        () => createWebhook(store, { deliveryUrl: "https://example.com", signingSecret: bad as any, events: ["message.received"] }),
        400,
      );
      await expectHttpStatus(() => updateWebhook(store, id, { deliveryUrl: bad as any }), 400);
      await expectHttpStatus(() => updateWebhook(store, id, { signingSecret: bad as any }), 400);
    }
    await expectHttpStatus(
      () => createWebhook(store, { deliveryUrl: "https://a\r\nb", signingSecret: "sec", events: ["message.received"] }),
      400,
    );
    for (const badEvents of [null, [], [5], ["message.received", null], ["message.received", " "], ["a\0b"], ["a\uD800b"], "message.received"]) {
      await expectHttpStatus(
        () => createWebhook(store, { deliveryUrl: "https://example.com", signingSecret: "sec", events: badEvents as any }),
        400,
      );
      await expectHttpStatus(() => updateWebhook(store, id, { events: badEvents as any }), 400);
    }
    for (const badActive of [null, 5, "", "true", [], {}]) {
      await expectHttpStatus(
        () => createWebhook(store, { deliveryUrl: "https://example.com", signingSecret: "sec", events: ["message.received"], isActive: badActive as any }),
        400,
      );
      await expectHttpStatus(() => updateWebhook(store, id, { isActive: badActive as any }), 400);
    }
  });
});

describe("Strict device, SMS, MMS, Drizzle, query, and route validation", () => {
  test("registerDevice, updateDevice, revokeDevice reject invalid types, NUL, and lone surrogates", async () => {
    const f = devicesFixture();
    for (const badBool of [null, "false", 0, "no", 5, [], {}]) {
      await expectHttpStatus(() => registerDevice(f.devices, { fcmToken: "tok", enabled: badBool as any }), 400);
      await expectHttpStatus(() => updateDevice(f.devices, f.id, { enabled: badBool as any }), 400);
      await expectHttpStatus(() => revokeDevice(f.devices, f.id, { enabled: badBool as any }), 400);
    }
    for (const badTok of [null, "", " ", 5, true, [], {}, "tok\0x", "tok\uD800x"]) {
      await expectHttpStatus(() => registerDevice(f.devices, { fcmToken: badTok as any }), 400);
      if (badTok !== null) {
        await expectHttpStatus(() => updateDevice(f.devices, f.id, { fcmToken: badTok as any }), 400);
      }
    }
    // null fcmToken is allowed on updateDevice per spec/data-model.md
    const cleared = await updateDevice(f.devices, f.id, { fcmToken: null });
    expect(cleared.fcmToken).toBeNull();

    for (const badStr of [5, true, [], {}, "bad\0", "bad\uDC00"]) {
      await expectHttpStatus(() => registerDevice(f.devices, { fcmToken: "tok", model: badStr as any }), 400);
      await expectHttpStatus(() => updateDevice(f.devices, f.id, { brand: badStr as any }), 400);
    }
    for (const badInt of [-1, 1.5, true, "", [], {}, 2147483648]) {
      await expectHttpStatus(() => registerDevice(f.devices, { fcmToken: "tok", appVersionCode: badInt as any }), 400);
      await expectHttpStatus(() => updateDevice(f.devices, f.id, { simCardCount: badInt as any }), 400);
    }
  });

  test("Drizzle adapter enforces revoked-key 409 on devices.update and limit=200 on pagination", async () => {
    const pg = new PGlite();
    try {
      const sqlText = readFileSync(new URL("../schema.sql", import.meta.url), "utf8").replace(
        /^\s*create extension\b[^\n]*;\s*$/gim,
        "",
      );
      await pg.exec(sqlText);
      const stores = createStores(drizzle(pg));

      const created = await stores.devices.create({
        enabled: true,
        fcmToken: "tok",
        apiKeyHash: hashApiKey("sk_0123456789abcdef0123456789abcdef"),
      });
      await stores.devices.update(created.id, { enabled: false, apiKeyHash: null });

      // Direct Drizzle store update with enabled:true must fail atomically with 409 when apiKeyHash is null.
      await expectHttpStatus(() => stores.devices.update(created.id, { enabled: true }), 409);

      // Pagination max limit is 200 for both SMS and webhook notifications.
      const smsPage = await stores.sms.listByDevice(created.id, { limit: 200 });
      expect(smsPage.meta.limit).toBe(200);
      const smsCapped = await stores.sms.listByDevice(created.id, { limit: 500 });
      expect(smsCapped.meta.limit).toBe(200);

      const notifPage = await stores.webhooks.listNotifications({ limit: 200 });
      expect(notifPage.meta.limit).toBe(200);
      const notifCapped = await stores.webhooks.listNotifications({ limit: 500 });
      expect(notifCapped.meta.limit).toBe(200);
    } finally {
      await pg.close();
    }
  }, 20000);

  test("parseSimNumber, SMS/MMS text, metadata, and timestamp validations", async () => {
    expect(parseSimNumber(1)).toBe(1);
    expect(parseSimNumber(" 2 ")).toBe(2);
    expect(parseSimNumber("+1")).toBeUndefined();
    expect(parseSimNumber("1.5")).toBeUndefined();
    expect(parseSimNumber(0)).toBeUndefined();
    expect(parseSimNumber(9)).toBeUndefined();
    for (const badType of [true, false, ["+1"], [" +1 "], {}]) {
      await expectHttpStatus(() => parseSimNumber(badType), 400);
    }

    const f = devicesFixture();
    f.rows.get(f.id)!.fcmToken = "tok";
    const smsRows = new Map<string, Sms>();
    const smsStore = {
      createBatch: async (b: any) => ({ id: crypto.randomUUID(), ...b } as SmsBatch),
      updateBatch: async () => null,
      create: async (s: any) => {
        const row = { id: crypto.randomUUID(), ...s } as Sms;
        smsRows.set(row.id, row);
        return row;
      },
      getById: async (id: string) => smsRows.get(id) ?? null,
      update: async (id: string, p: any) => {
        const r = smsRows.get(id);
        if (!r) return null;
        Object.assign(r, p);
        return r;
      },
      listForBatch: async () => [],
      saveMedia: async (m: any) => ({ id: crypto.randomUUID(), contentType: m.contentType, name: m.name, size: m.data.byteLength }),
    } as unknown as SmsStore;
    const fcm = {
      supportsMms: true,
      sendEach: async (msgs: any[]) => ({
        successCount: msgs.length,
        failureCount: 0,
        responses: msgs.map(() => ({ success: true })),
      }),
    };
    const notify = async () => {};

    // Bad simNumber, metadata, message, recipients, attachment name
    await expectHttpStatus(
      () => sendSMS(f.devices, smsStore, fcm, notify, { deviceId: f.id, message: "hi", recipients: ["+15550001"], simNumber: true as any }),
      400,
    );
    await expectHttpStatus(
      () => sendSMS(f.devices, smsStore, fcm, notify, { deviceId: f.id, message: "hi", recipients: ["+15550001"], simNumber: ["+1"] as any }),
      400,
    );
    await expectHttpStatus(
      () => sendSMS(f.devices, smsStore, fcm, notify, { deviceId: f.id, message: "hi\0", recipients: ["+15550001"] }),
      400,
    );
    await expectHttpStatus(
      () => sendSMS(f.devices, smsStore, fcm, notify, { deviceId: f.id, message: "hi\uD800", recipients: ["+15550001"] }),
      400,
    );
    await expectHttpStatus(
      () => sendSMS(f.devices, smsStore, fcm, notify, { deviceId: f.id, message: "hi", recipients: ["+15550001", 123 as any] }),
      400,
    );
    await expectHttpStatus(
      () => sendSMS(f.devices, smsStore, fcm, notify, { deviceId: f.id, message: "hi", recipients: ["+15550001"], metadata: { nested: ["a\0b"] } }),
      400,
    );
    await expectHttpStatus(
      () => sendSMS(f.devices, smsStore, fcm, notify, { deviceId: f.id, message: "hi", recipients: ["+15550001"], metadata: { bad: "\uD800" } }),
      400,
    );
    await expectHttpStatus(
      () => sendSMS(f.devices, smsStore, fcm, notify, { deviceId: f.id, message: "hi", recipients: ["+15550001"], metadata: { n: Number.NaN } }),
      400,
    );
    await expectHttpStatus(
      () =>
        sendSMS(f.devices, smsStore, fcm, notify, {
          deviceId: f.id,
          recipients: ["+15550001"],
          attachments: [{ contentType: "image/png", name: "bad\uD800.png", data: "AA==" }],
        }),
      400,
    );
    await expectHttpStatus(
      () =>
        sendBulkSMS(f.devices, smsStore, fcm, notify, {
          deviceId: f.id,
          messageTemplate: "tmpl\0",
          messages: [{ message: "hi", recipients: ["+15550001"] }],
        }),
      400,
    );

    // receiveSMS timestamp & text validations
    for (const badMs of [1.5, true, 8.64e15, 253402300800000, -62135596800001]) {
      await expectHttpStatus(
        () => receiveSMS(f.devices, smsStore, notify, { deviceId: f.id, sender: "+1555", message: "ok", receivedAtInMillis: badMs as any }),
        400,
      );
    }
    for (const badAt of [5, -1, 1.5, true, "Jan 1 2026", "20260101", "2026-01-01", "2026-01-01T00:00:00", "2026-02-30T00:00:00Z"]) {
      await expectHttpStatus(
        () => receiveSMS(f.devices, smsStore, notify, { deviceId: f.id, sender: "+1555", message: "ok", receivedAt: badAt as any }),
        400,
      );
    }
    const okRecv = await receiveSMS(f.devices, smsStore, notify, {
      deviceId: f.id,
      sender: "+1555",
      message: "ok",
      receivedAt: "2026-10-29T10:00:00+02:00",
    });
    expect(okRecv.receivedAt?.toISOString()).toBe("2026-10-29T08:00:00.000Z");

    // updateSMSStatus rejects NUL, lone surrogates, and out-of-range/float millis
    const sent = await sendSMS(f.devices, smsStore, fcm, notify, { deviceId: f.id, message: "ok", recipients: ["+15550001"] });
    const smsId = sent.smsIds[0]!;
    await expectHttpStatus(
      () => updateSMSStatus(smsStore, notify, { deviceId: f.id, smsId, status: "sent", sentAtInMillis: 1.5 }),
      400,
    );
    await expectHttpStatus(
      () => updateSMSStatus(smsStore, notify, { deviceId: f.id, smsId, status: "failed", errorMessage: "err\uD800" }),
      400,
    );
  });

  test("gateway routes enforce /health method, query params, and additionalProperties / text validation", async () => {
    const f = devicesFixture();
    const state = memoryState();
    const smsStore = {
      listByDevice: async () => ({ data: [], meta: { page: 1, limit: 50, total: 0, totalPages: 0 } }),
    } as unknown as SmsStore;
    const webhookStore = {
      listNotifications: async () => ({ data: [], meta: { page: 1, limit: 50, total: 0, totalPages: 0 } }),
    } as unknown as WebhookStore;
    const gateway = createGateway({
      stores: { devices: f.devices, sms: smsStore, webhooks: webhookStore },
      state,
      serverSecret: "secret",
      fcm: { projectId: "p", clientEmail: "c", privateKey: "k" },
    });
    try {
      expect((await gateway.handle(new Request("http://localhost/health", { method: "GET" }))).status).toBe(200);
      expect((await gateway.handle(new Request("http://localhost/health", { method: "POST" }))).status).toBe(404);
      expect((await gateway.handle(new Request("http://localhost/health", { method: "HEAD" }))).status).toBe(404);

      for (const bad of ["0", "-1", "abc", "1.5", "1e3", "", "2147483648"]) {
        for (const path of [
          `/devices/${f.id}/messages?page=${encodeURIComponent(bad)}`,
          `/devices/${f.id}/messages?limit=${encodeURIComponent(bad)}`,
          `/devices/${f.id}/get-received-sms?page=${encodeURIComponent(bad)}`,
          `/devices/${f.id}/get-received-sms?limit=${encodeURIComponent(bad)}`,
          `/webhooks/notifications?page=${encodeURIComponent(bad)}`,
          `/webhooks/notifications?limit=${encodeURIComponent(bad)}`,
        ]) {
          const res = await gateway.handle(
            new Request(`http://localhost${path}`, { headers: { "x-server-secret": "secret" } }),
          );
          expect(res.status, path).toBe(400);
        }
      }
      expect(
        (
          await gateway.handle(
            new Request(`http://localhost/devices/${f.id}/messages?type=bogus`, {
              headers: { "x-server-secret": "secret" },
            }),
          )
        ).status,
      ).toBe(400);
      expect(
        (
          await gateway.handle(
            new Request(`http://localhost/webhooks/notifications?event=${encodeURIComponent("a\0b")}`, {
              headers: { "x-server-secret": "secret" },
            }),
          )
        ).status,
      ).toBe(400);

      // additionalProperties on /enrollments and /capabilities
      expect(
        (
          await gateway.handle(
            new Request("http://localhost/enrollments", {
              method: "POST",
              headers: { "x-server-secret": "secret", "content-type": "application/json" },
              body: JSON.stringify({ scopes: ["sms"], extra: 1 }),
            }),
          )
        ).status,
      ).toBe(400);
      expect(
        (
          await gateway.handle(
            new Request(`http://localhost/devices/${f.id}/capabilities`, {
              method: "PATCH",
              headers: { "x-server-secret": "secret", "content-type": "application/json" },
              body: JSON.stringify({ scopes: ["sms"], extra: 1 }),
            }),
          )
        ).status,
      ).toBe(400);

      // POST /devices/:id/results validates schema & NUL/surrogates BEFORE 404 lookup
      const missingCmd = crypto.randomUUID();
      for (const badBody of [
        { commandId: missingCmd, status: "succeeded", extra: 1 },
        { commandId: missingCmd, status: "failed", error: 123 },
        { commandId: missingCmd, status: "failed", error: "bad\0" },
        { commandId: missingCmd, status: "succeeded", result: { x: "bad\0" } },
        { commandId: missingCmd, status: "succeeded", result: { x: "bad\uD800" } },
      ]) {
        const res = await gateway.handle(
          new Request(`http://localhost/devices/${f.id}/results`, {
            method: "POST",
            headers: { "x-api-key": f.key, "content-type": "application/json" },
            body: JSON.stringify(badBody),
          }),
        );
        expect(res.status, JSON.stringify(badBody)).toBe(400);
      }
      // error: null is allowed and falls through to 404 on missing commandId
      expect(
        (
          await gateway.handle(
            new Request(`http://localhost/devices/${f.id}/results`, {
              method: "POST",
              headers: { "x-api-key": f.key, "content-type": "application/json" },
              body: JSON.stringify({ commandId: missingCmd, status: "succeeded", error: null }),
            }),
          )
        ).status,
      ).toBe(404);

      // POST /devices/:id/events enforces additionalProperties and NUL/surrogates in data
      await gateway.control.grant(f.id, ["voice"]);
      for (const badEvent of [
        { id: crypto.randomUUID(), type: "voice.health", data: {}, extra: 1 },
        { id: crypto.randomUUID(), type: "voice.health", data: { note: "x\0y" } },
        { id: crypto.randomUUID(), type: "voice.health", data: { note: "x\uD800y" } },
      ]) {
        const res = await gateway.handle(
          new Request(`http://localhost/devices/${f.id}/events`, {
            method: "POST",
            headers: { "x-api-key": f.key, "content-type": "application/json" },
            body: JSON.stringify(badEvent),
          }),
        );
        expect(res.status).toBe(400);
      }
    } finally {
      gateway.stop();
    }
  });
});

describe("3-way command validator convergence", () => {
  test("rejects unknown top-level keys, unknown params on voice/sms/mms, non-string DTMF, NUL/surrogates, and enforces code-point lengths", () => {
    expect(() =>
      validateCommand({ type: "voice.preflight", params: {}, idempotencyKey: "k1", zzz: 1 } as any),
    ).toThrow(HttpError);

    // simNumber is NOT allowed on voice.preflight / voice.answer / voice.hangup / voice.dtmf
    expect(() =>
      validateCommand({ type: "voice.preflight", params: { simNumber: 1 }, idempotencyKey: "k2" }),
    ).toThrow(HttpError);
    expect(() =>
      validateCommand({ type: "voice.answer", params: { callId: "c1", mode: "raw", extra: 1 }, idempotencyKey: "k3" }),
    ).toThrow(HttpError);
    expect(() =>
      validateCommand({ type: "voice.hangup", params: { callId: "c1", extra: 1 }, idempotencyKey: "k4" }),
    ).toThrow(HttpError);
    expect(() =>
      validateCommand({ type: "voice.dtmf", params: { callId: "c1", digit: 1 as any }, idempotencyKey: "k5" }),
    ).toThrow(HttpError);
    expect(() =>
      validateCommand({ type: "voice.dial", params: { number: "+48123456789", mode: "raw", extra: 1 }, idempotencyKey: "k6" }),
    ).toThrow(HttpError);
    expect(() =>
      validateCommand({
        type: "voice.configure",
        params: { host: "sip.example.com", username: "u", password: "p", inboundNumber: "+15551234567", extra: 1 },
        idempotencyKey: "k7",
      }),
    ).toThrow(HttpError);

    // sms.send and mms.send reject unknown keys, NUL, lone surrogates, blank recipient
    const smsBase = {
      smsId: crypto.randomUUID(),
      smsBatchId: crypto.randomUUID(),
      message: "hi",
      recipients: ["+15551234567"],
    };
    expect(() => validateCommand({ type: "sms.send", params: { ...smsBase, extra: 1 }, idempotencyKey: "s1" })).toThrow(HttpError);
    expect(() => validateCommand({ type: "sms.send", params: { ...smsBase, message: "hi\0" }, idempotencyKey: "s2" })).toThrow(HttpError);
    expect(() => validateCommand({ type: "sms.send", params: { ...smsBase, message: "hi\uD800" }, idempotencyKey: "s3" })).toThrow(HttpError);
    expect(() => validateCommand({ type: "sms.send", params: { ...smsBase, recipients: ["\u2003\u00a0"] }, idempotencyKey: "s4" })).toThrow(HttpError);
    expect(() => validateCommand({ type: "sms.send", params: { ...smsBase, recipients: ["+1\uD800"] }, idempotencyKey: "s5" })).toThrow(HttpError);

    const mmsBase = {
      ...smsBase,
      attachments: [{ id: crypto.randomUUID(), contentType: "image/png", name: null, size: 4 }],
    };
    expect(() => validateCommand({ type: "mms.send", params: { ...mmsBase, extra: 1 }, idempotencyKey: "m1" })).toThrow(HttpError);
    expect(() => validateCommand({ type: "mms.send", params: { ...mmsBase, subject: "sub\0" }, idempotencyKey: "m2" })).toThrow(HttpError);
    expect(() => validateCommand({ type: "mms.send", params: { ...mmsBase, subject: "sub\uD800" }, idempotencyKey: "m3" })).toThrow(HttpError);
    expect(() => validateCommand({ type: "mms.send", params: { ...mmsBase, recipients: ["   "] }, idempotencyKey: "m4" })).toThrow(HttpError);

    // Code-point length & lone surrogate checks for idempotencyKey, isCleanString, replyText
    const emoji128 = "😀".repeat(128);
    expect(validateCommand({ type: "voice.preflight", params: {}, idempotencyKey: emoji128 })).toBe("voice");
    expect(() => validateCommand({ type: "voice.preflight", params: {}, idempotencyKey: "😀".repeat(129) })).toThrow(HttpError);
    expect(() => validateCommand({ type: "voice.preflight", params: {}, idempotencyKey: "bad\0" })).toThrow(HttpError);
    expect(() => validateCommand({ type: "voice.preflight", params: {}, idempotencyKey: "bad\uD800" })).toThrow(HttpError);

    const emoji2000 = "😀".repeat(2000);
    expect(
      validateCommand({
        type: "notifications.action",
        params: { key: "k", actionIndex: 0, replyText: emoji2000 },
        idempotencyKey: "r1",
      }),
    ).toBe("notifications");
    expect(() =>
      validateCommand({
        type: "notifications.action",
        params: { key: "k", actionIndex: 0, replyText: "😀".repeat(2001) },
        idempotencyKey: "r2",
      }),
    ).toThrow(HttpError);
    expect(() =>
      validateCommand({
        type: "notifications.action",
        params: { key: "k", actionIndex: 0, replyText: "bad\uD800" },
        idempotencyKey: "r3",
      }),
    ).toThrow(HttpError);
    expect(() =>
      validateCommand({
        type: "notifications.action",
        params: { key: "k", actionIndex: 0, replyText: "\u2000\ufeff" },
        idempotencyKey: "r4",
      }),
    ).toThrow(HttpError);

    // Presence health rejects NUL / lone surrogates
    const f = devicesFixture();
    const cp = new ControlPlane(f.devices, memoryState());
    expect(cp.presence(f.id, ["sms"], { a: "x\0y" })).rejects.toBeInstanceOf(HttpError);
    expect(cp.presence(f.id, ["sms"], { a: "x\uD800y" })).rejects.toBeInstanceOf(HttpError);
  });

  test("WS control frames enforce additionalProperties and reject NUL/surrogates in health/result/event", async () => {
    const f = devicesFixture();
    const state = memoryState();
    const gateway = createGateway({
      stores: { devices: f.devices, sms: {} as SmsStore, webhooks: {} as WebhookStore },
      state,
      serverSecret: "secret",
      fcm: { projectId: "p", clientEmail: "c", privateKey: "k" },
    });
    try {
      await gateway.control.grant(f.id, ["voice"]);
      const badFrames = [
        { kind: "hello", capabilities: ["voice"], health: {}, extra: 1 },
        { kind: "heartbeat", capabilities: ["voice"], health: { a: "x\0y" } },
        { kind: "heartbeat", capabilities: ["voice"], health: { a: "x\uD800y" } },
        { kind: "result", commandId: crypto.randomUUID(), status: "succeeded", extra: 1 },
        { kind: "event", id: crypto.randomUUID(), type: "voice.health", data: {}, extra: 1 },
        { kind: "event", id: crypto.randomUUID(), type: "voice.health", data: { note: "x\0y" } },
      ];
      for (const frame of badFrames) {
        const sock = gateway.accept(
          new Request(`http://localhost/devices/${f.id}/socket`, {
            method: "GET",
            headers: { upgrade: "websocket", "x-api-key": f.key },
          }),
        )!;
        expect(await sock.authorize()).toBeUndefined();
        let closeCode: number | undefined;
        sock.open({
          send: () => {},
          close: (code) => {
            closeCode = code;
          },
        });
        sock.message(JSON.stringify(frame));
        await Bun.sleep(20);
        expect(closeCode, JSON.stringify(frame)).toBe(1008);
        sock.close();
      }
    } finally {
      gateway.stop();
    }
  });
});

describe("Round 2 production hardening regressions", () => {
  test("ControlPlane: failed submit rolls back idempotency key, complete expires stale commands first, disabled devices rejected, register cleans up on state failure, and voice.call enforces clean callId", async () => {
    const f = devicesFixture();
    let now = 1_000_000;
    const state = memoryState();
    const cp = new ControlPlane(f.devices, state, () => now);

    // 1. submit failing with 403 (no voice grant) does NOT burn idempotencyKey!
    await expectHttpStatus(
      () =>
        cp.submit(f.id, {
          type: "voice.preflight",
          params: {},
          idempotencyKey: "reuse-after-403",
        }),
      403,
    );
    await cp.grant(f.id, ["sms", "voice"]);
    // Retry same key (even with different command/params!) succeeds instead of 409!
    const afterGrant = await cp.submit(f.id, {
      type: "voice.dial",
      params: { number: "+48123456789", mode: "raw" },
      idempotencyKey: "reuse-after-403",
    });
    expect(afterGrant.status).toBe("pending");

    // 2. submit failing with 400 (capability mismatch) does NOT burn idempotencyKey!
    await cp.grant(f.id, ["sms", "voice", "ui"]);
    await cp.presence(f.id, ["sms", "voice"], {});
    await expectHttpStatus(
      () =>
        cp.submit(f.id, {
          type: "ui.tree",
          params: {},
          idempotencyKey: "reuse-after-400",
        }),
      400,
    );
    await cp.presence(f.id, ["sms", "voice", "ui"], {});
    const afterCap = await cp.submit(f.id, {
      type: "ui.tree",
      params: { format: "compact" },
      idempotencyKey: "reuse-after-400",
    });
    expect(afterCap.status).toBe("pending");

    // 3. complete calls expireStale first so an already-expired command cannot become "succeeded"!
    const shortCmd = await cp.submit(f.id, {
      type: "voice.preflight",
      params: {},
      idempotencyKey: "short-ttl",
      ttlMs: 1000,
    });
    now += 1001;
    const lateComplete = await cp.complete(f.id, {
      commandId: shortCmd.id,
      status: "succeeded",
      result: { late: true },
    });
    expect(lateComplete.status).toBe("expired");
    expect(lateComplete.result).toBeUndefined();

    // 4. complete, presence, and event reject disabled devices with 403.
    await f.devices.update(f.id, { enabled: false });
    await expectHttpStatus(
      () => cp.complete(f.id, { commandId: afterCap.id, status: "succeeded" }),
      403,
    );
    await expectHttpStatus(() => cp.presence(f.id, ["sms"], {}), 403);
    await expectHttpStatus(
      () =>
        cp.event(f.id, {
          id: crypto.randomUUID(),
          type: "voice.call",
          data: { callId: "c1", state: "active", mode: "raw" },
        }),
      403,
    );
    await f.devices.update(f.id, { enabled: true });

    // 5. voice.call rejects dirty callId (\r, \n, \0, lone surrogate, >128 code points).
    for (const badCallId of ["call\n1", "call\r1", "call\0x", "call\uD800", "a".repeat(129)]) {
      await expectHttpStatus(
        () =>
          cp.event(f.id, {
            id: crypto.randomUUID(),
            type: "voice.call",
            data: { callId: badCallId, state: "active", mode: "raw" },
          }),
        400,
      );
    }

    // 6. register disables and revokes apiKeyHash if state.transact throws!
    const failingState = {
      transact: async () => {
        throw new Error("state store unavailable");
      },
      read: state.read.bind(state),
    };
    const brokenCp = new ControlPlane(f.devices, failingState);
    await expect(
      brokenCp.register({ fcmToken: "orphan-tok" }, ["sms", "voice"]),
    ).rejects.toThrow("state store unavailable");
    const createdRows = [...f.rows.values()].filter((r) => r.fcmToken === "orphan-tok");
    expect(createdRows).toHaveLength(1);
    expect(createdRows[0]!.enabled).toBe(false);
    expect(createdRows[0]!.apiKeyHash).toBeNull();
  });

  test("Auth, error redaction, URL percent-decoding, pre-auth WS cap, HTTP voice.call transitions, audio rendezvous/PCM teardown, and FCM timeout signal", async () => {
    // 1. toResponse redacts non-HttpError messages; safeEqual, Bearer case-insensitivity, and apiKey > 256 guard.
    expect(toResponse(new Error("postgres://user:supersecret@db/prod"))).toEqual({
      status: 500,
      body: { success: false, error: "Internal server error" },
    });
    expect(safeEqual("short", "much-longer-secret-value")).toBe(false);
    expect(safeEqual("exact-secret", "exact-secret")).toBe(true);

    expect(
      verifyServerSecret(
        { headers: new Headers({ Authorization: "bearer my-sec" }) },
        "my-sec",
      ),
    ).toBe(true);
    expect(
      verifyServerSecret(
        { headers: new Headers({ Authorization: "BEARER my-sec" }) },
        "my-sec",
      ),
    ).toBe(true);

    let dbLookupCount = 0;
    const countingDevices = {
      getByApiKeyHash: async () => {
        dbLookupCount++;
        return null;
      },
    } as unknown as DeviceStore;
    expect(await resolveDeviceByApiKey(countingDevices, "x".repeat(257))).toBeNull();
    expect(dbLookupCount).toBe(0);

    // 2. FcmClient passes AbortSignal to fetch and isolates timeout/network error per message.
    const origFetch = globalThis.fetch;
    const seenSignals: Array<AbortSignal | null | undefined> = [];
    globalThis.fetch = (async (_input: any, init?: RequestInit) => {
      seenSignals.push(init?.signal);
      return Response.json({ name: "projects/test/messages/1" });
    }) as typeof fetch;
    try {
      const fcm = new FcmClient({ projectId: "test-proj" });
      (fcm as any).auth = {
        getRequestHeaders: async () => ({ Authorization: "Bearer fake" }),
      };
      const fcmRes = await fcm.sendEach([{ token: "t1", data: { a: "1" } }]);
      expect(fcmRes.successCount).toBe(1);
      expect(seenSignals).toHaveLength(1);
      expect(seenSignals[0]).toBeInstanceOf(AbortSignal);
    } finally {
      globalThis.fetch = origFetch;
    }

    // 3. Gateway error envelopes, malformed % URLs, whitespace Content-Length, pre-auth WS frame cap, HTTP voice.call + audio guards.
    const f = devicesFixture();
    let unblockDeviceRead: (() => void) | undefined;
    let delayNextAuth = false;
    const gatedDevices: DeviceStore = {
      ...f.devices,
      async getByApiKeyHash(hash) {
        if (delayNextAuth) {
          delayNextAuth = false;
          await new Promise<void>((r) => {
            unblockDeviceRead = r;
          });
        }
        return f.devices.getByApiKeyHash(hash);
      },
    };
    const gateway = createGateway({
      stores: { devices: gatedDevices, sms: {} as SmsStore, webhooks: {} as WebhookStore },
      state: memoryState(),
      serverSecret: "secret",
      fcm: { projectId: "p", clientEmail: "c", privateKey: "k" },
      audioRendezvousTimeoutMs: 60,
    });
    try {
      await gateway.control.grant(f.id, ["sms", "voice"]);

      // Malformed % path -> 400 JSON with { success: false, error }
      const badUrlRes = await gateway.handle(
        new Request("http://localhost/devices/%E0%A4%A/messages", {
          headers: { "x-server-secret": "secret" },
        }),
      );
      expect(badUrlRes.status).toBe(400);
      expect(await badUrlRes.json()).toEqual({
        success: false,
        error: "Malformed URL path",
      });

      // Percent-encoded valid path decodes cleanly
      const encodedHealth = await gateway.handle(
        new Request("http://localhost/%68ealth"),
      );
      expect(encodedHealth.status).toBe(200);

      // JSON 404 in sms-routes includes { success: false, error }
      const res404 = await gateway.handle(
        new Request("http://localhost/unknown-route", {
          headers: { "x-server-secret": "secret" },
        }),
      );
      expect(res404.status).toBe(404);
      expect(await res404.json()).toEqual({
        success: false,
        error: "Not found",
      });

      // SyntaxError 400 includes { success: false, error: "Invalid JSON" }
      const resSyntax = await gateway.handle(
        new Request("http://localhost/enrollments", {
          method: "POST",
          headers: { "x-server-secret": "secret", "content-type": "application/json" },
          body: "{bad",
        }),
      );
      expect(resSyntax.status).toBe(400);
      expect(await resSyntax.json()).toEqual({
        success: false,
        error: "Invalid JSON",
      });

      // Whitespace-only Content-Length rejected with 400
      const resWsCl = await gateway.handle(
        new Request("http://localhost/enrollments", {
          method: "POST",
          headers: {
            "x-server-secret": "secret",
            "content-type": "application/json",
            "content-length": "   ",
          },
          body: JSON.stringify({ scopes: ["sms"] }),
        }),
      );
      expect(resWsCl.status).toBe(400);
      expect(await resWsCl.json()).toEqual({
        success: false,
        error: "Invalid Content-Length",
      });

      // Pre-authorization WS frame cap (>16 frames before authorize() settles) closes with 1008!
      delayNextAuth = true;
      const preAuthSock = gateway.accept(
        new Request(`http://localhost/devices/${f.id}/socket`, {
          headers: { upgrade: "websocket", "x-api-key": f.key },
        }),
      )!;
      let preAuthCloseCode: number | undefined;
      preAuthSock.open({
        send() {},
        close(code) {
          preAuthCloseCode = code;
        },
      });
      for (let i = 0; i < 17; i++) {
        preAuthSock.message(JSON.stringify({ kind: "heartbeat", health: {} }));
      }
      expect(preAuthCloseCode).toBe(1008);
      unblockDeviceRead?.();
      await Bun.sleep(15);

      // Connect live control socket, then trigger voice.call(active) and voice.call(ended) over HTTP POST /devices/{id}/events!
      const ctrlSock = gateway.accept(
        new Request(`http://localhost/devices/${f.id}/socket`, {
          headers: { upgrade: "websocket", "x-api-key": f.key },
        }),
      )!;
      ctrlSock.open({ send() {}, close() {} });
      await Bun.sleep(15);

      const callId = "call_http_active_1";
      const activeHttpRes = await gateway.handle(
        new Request(`http://localhost/devices/${f.id}/events`, {
          method: "POST",
          headers: { "x-api-key": f.key, "content-type": "application/json" },
          body: JSON.stringify({
            id: crypto.randomUUID(),
            type: "voice.call",
            data: { callId, state: "active", mode: "raw" },
          }),
        }),
      );
      expect(activeHttpRes.status).toBe(200);

      // Orphan audio peer times out after audioRendezvousTimeoutMs (60 ms) with 1008.
      const orphanAudio = gateway.accept(
        new Request(`http://localhost/devices/${f.id}/audio/${callId}`, {
          headers: { upgrade: "websocket", "x-server-secret": "secret" },
        }),
      )!;
      let orphanAudioCode: number | undefined;
      orphanAudio.open({
        send() {},
        close(code) {
          orphanAudioCode = code;
        },
      });
      await Bun.sleep(90);
      expect(orphanAudioCode).toBe(1008);

      // Invalid PCM frame length (!== 320) calls closeAudio, closing BOTH device and consumer peers!
      const devAudio = gateway.accept(
        new Request(`http://localhost/devices/${f.id}/audio/${callId}`, {
          headers: { upgrade: "websocket", "x-api-key": f.key },
        }),
      )!;
      const conAudio = gateway.accept(
        new Request(`http://localhost/devices/${f.id}/audio/${callId}`, {
          headers: { upgrade: "websocket", "x-server-secret": "secret" },
        }),
      )!;
      let devAudioCode: number | undefined;
      let conAudioCode: number | undefined;
      devAudio.open({ send() {}, close(c) { devAudioCode = c; } });
      conAudio.open({ send() {}, close(c) { conAudioCode = c; } });
      await Bun.sleep(15);
      devAudio.message(new Uint8Array(100));
      await Bun.sleep(15);
      expect(devAudioCode).toBe(1008);
      expect(conAudioCode).toBe(1000);

      // Re-attach audio, then end call over HTTP POST /devices/{id}/events -> closes audio!
      const stalePreAuthAudio = gateway.accept(
        new Request(`http://localhost/devices/${f.id}/audio/${callId}`, {
          headers: { upgrade: "websocket", "x-server-secret": "secret" },
        }),
      )!;
      expect(await stalePreAuthAudio.authorize()).toBeUndefined();

      const liveAudio = gateway.accept(
        new Request(`http://localhost/devices/${f.id}/audio/${callId}`, {
          headers: { upgrade: "websocket", "x-api-key": f.key },
        }),
      )!;
      let liveAudioClosedCode: number | undefined;
      liveAudio.open({ send() {}, close(c) { liveAudioClosedCode = c; } });
      await Bun.sleep(15);

      const endHttpRes = await gateway.handle(
        new Request(`http://localhost/devices/${f.id}/events`, {
          method: "POST",
          headers: { "x-api-key": f.key, "content-type": "application/json" },
          body: JSON.stringify({
            id: crypto.randomUUID(),
            type: "voice.call",
            data: { callId, state: "ended", mode: "raw" },
          }),
        }),
      );
      expect(endHttpRes.status).toBe(200);
      expect(liveAudioClosedCode).toBe(1000);

      // Socket that authorized BEFORE call ended is rejected in attach() with 1008!
      let staleAttachCode: number | undefined;
      stalePreAuthAudio.open({ send() {}, close(c) { staleAttachCode = c; } });
      await Bun.sleep(15);
      expect(staleAttachCode).toBe(1008);
    } finally {
      gateway.stop();
    }
  });

  test("Webhooks: URL scheme/host validation, Drizzle claimDueNotifications SKIP LOCKED lease + terminal update guard, and concurrent 8-way delivery", async () => {
    const dummyStore = {
      createSubscription: async (inp: any) => ({ id: crypto.randomUUID(), ...inp }),
      updateSubscription: async (_id: string, inp: any) => ({ id: _id, ...inp }),
    } as unknown as WebhookStore;

    for (const badUrl of [
      "ftp://example.com/hook",
      "javascript:alert(1)",
      "file:///etc/passwd",
      "not-a-url",
      "http://",
      " https://example.com/hook",
      "https://example.com/hook ",
    ]) {
      await expectHttpStatus(
        () =>
          createWebhook(dummyStore, {
            deliveryUrl: badUrl,
            signingSecret: "sec",
            events: ["message.received"],
          }),
        400,
      );
    }

    // Drizzle claimDueNotifications lease + terminal updateNotification guard + bounded concurrent dispatch
    const pg = new PGlite();
    let deliveredCount = 0;
    const slowReceiver = Bun.serve({
      hostname: "127.0.0.1",
      port: 0,
      async fetch() {
        await Bun.sleep(70);
        deliveredCount++;
        return new Response("ok", { status: 200 });
      },
    });
    try {
      const sqlText = readFileSync(new URL("../schema.sql", import.meta.url), "utf8").replace(
        /^\s*create extension\b[^\n]*;\s*$/gim,
        "",
      );
      await pg.exec(sqlText);
      const stores = createStores(drizzle(pg));

      // Verify schema default enabled = true when omitted in raw SQL insert
      await pg.exec("insert into devices (fcm_token) values ('default-enabled-tok')");
      const [insertedDev] = await stores.devices.list();
      expect(insertedDev?.enabled).toBe(true);

      const sub = await stores.webhooks.createSubscription({
        deliveryUrl: slowReceiver.url.href,
        signingSecret: "lease-secret",
        events: ["message.received"],
      });

      const createdNotifs: WebhookNotification[] = [];
      for (let i = 0; i < 8; i++) {
        createdNotifs.push(
          await stores.webhooks.createNotification({
            webhookSubscriptionId: sub.id,
            event: "message.received",
            payload: { event: "message.received", idx: i },
            nextDeliveryAttemptAt: new Date(Date.now() - 1000),
          }),
        );
      }

      // First claim leases all 8; immediate second claim gets 0!
      const claim1 = await stores.webhooks.claimDueNotifications!(10, 60_000);
      expect(claim1).toHaveLength(8);
      const claim2 = await stores.webhooks.claimDueNotifications!(10, 60_000);
      expect(claim2).toHaveLength(0);

      // Reset nextDeliveryAttemptAt to now so startWebhookDelivery delivers all 8 concurrently (< 320 ms total instead of 8*70 = 560 ms+).
      for (const n of createdNotifs) {
        await stores.webhooks.updateNotification(n.id, {
          nextDeliveryAttemptAt: new Date(Date.now() - 500),
        });
      }
      const t0 = Date.now();
      const stop = startWebhookDelivery(stores.webhooks, 0); // clamped to 50 ms
      let listed = await stores.webhooks.listNotifications({ webhookSubscriptionId: sub.id });
      while (
        listed.data.some((n) => n.deliveredAt === null) &&
        Date.now() - t0 < 2000
      ) {
        await Bun.sleep(20);
        listed = await stores.webhooks.listNotifications({ webhookSubscriptionId: sub.id });
      }
      stop();
      const elapsed = Date.now() - t0;
      expect(deliveredCount).toBe(8);
      expect(listed.data.every((n) => n.deliveredAt instanceof Date)).toBe(true);
      expect(elapsed).toBeLessThan(500);

      // Once deliveredAt is set, a stale worker calling updateNotification cannot overwrite deliveredAt or re-schedule nextDeliveryAttemptAt!
      const targetId = createdNotifs[0]!.id;
      await stores.webhooks.updateNotification(targetId, {
        nextDeliveryAttemptAt: new Date(Date.now() - 1000),
        deliveryAttemptCount: 99,
      });
      const listedAfterGuard = await stores.webhooks.listNotifications({ webhookSubscriptionId: sub.id });
      const guarded = listedAfterGuard.data.find((n) => n.id === targetId)!;
      expect(guarded.deliveredAt).toBeInstanceOf(Date);
      expect(guarded.nextDeliveryAttemptAt).toBeNull();
      expect(guarded.deliveryAttemptCount).toBe(1);
    } finally {
      slowReceiver.stop(true);
      await pg.close();
    }
  }, 20000);
});
