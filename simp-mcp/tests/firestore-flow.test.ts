// Firestore adapter contract tests. They mirror the PGlite tests in
// sdk/js/tests/state-store.test.ts and server/tests/sms-flow.test.ts and run
// only against the Firestore emulator:
//   FIRESTORE_EMULATOR_HOST=127.0.0.1:8085 bun test simp-mcp/tests
import { afterAll, beforeEach, expect, test } from "bun:test";
import { createHmac } from "node:crypto";
import { initializeApp, deleteApp } from "firebase-admin/app";
import { getFirestore } from "firebase-admin/firestore";
import { ControlPlane, MAX_MMS_BYTES, startWebhookDelivery } from "@brokeboiflex/simp";
import { createGateway, MAX_REQUEST_BODY_BYTES } from "@anytech/simp-server";
import { createStores } from "../src/firestore";
import { createStateStore } from "../src/firestore/state-store";
import { devicesFixture } from "../../sdk/js/tests/fixtures";

const emulator = process.env.FIRESTORE_EMULATOR_HOST;
const projectId = "demo-simp-contract";
const app = emulator
  ? initializeApp({ projectId }, "firestore-contract")
  : undefined;
const db = app ? getFirestore(app) : undefined;
afterAll(async () => {
  if (app) await deleteApp(app);
});
beforeEach(async () => {
  if (emulator)
    await fetch(
      `http://${emulator}/emulator/v1/projects/${projectId}/databases/(default)/documents`,
      { method: "DELETE" },
    );
});

test.skipIf(!emulator)(
  "Firestore state store serializes mutations, rolls back failures and keeps idempotency",
  async () => {
    const state = createStateStore(db!);
    await Promise.all(
      Array.from({ length: 20 }, () =>
        state.transact("counter", (s) => {
          s.value = (s.value ?? 0) + 1;
        }),
      ),
    );
    expect(await state.transact("counter", (s) => s.value)).toBe(20);
    await expect(
      state.transact("counter", (s) => {
        s.value = 0;
        throw Error("rollback");
      }),
    ).rejects.toThrow();
    expect(await state.transact("counter", (s) => s.value)).toBe(20);
    const f = devicesFixture();
    let now = 1000000;
    const cp = new ControlPlane(f.devices, state, () => now);
    await cp.grant(f.id, ["voice"]);
    const input = {
      type: "voice.preflight",
      params: {},
      idempotencyKey: "stable",
      ttlMs: 1000,
    };
    const original = await cp.submit(f.id, input);
    await cp.complete(f.id, { commandId: original.id, status: "succeeded" });
    await state.transact(`device:${f.id}`, (s) => {
      s.commands = [];
    });
    now += 2000;
    const retry = await new ControlPlane(f.devices, state, () => now).submit(
      f.id,
      input,
    );
    expect(retry.id).toBe(original.id);
    expect(retry.status).toBe("expired");
    expect(await cp.pending(f.id)).toHaveLength(0);
  },
  30000,
);

test.skipIf(!emulator)(
  "Firestore enrollment is one-use and simultaneous retries create one command",
  async () => {
    const f = devicesFixture();
    const cp = new ControlPlane(f.devices, createStateStore(db!));
    const { token } = await cp.enrollment(["sms", "voice"]);
    const consumed = await Promise.allSettled([
      cp.consumeEnrollment(token),
      cp.consumeEnrollment(token),
    ]);
    expect(consumed.filter((r) => r.status === "fulfilled")).toHaveLength(1);
    await cp.grant(f.id, ["voice"]);
    const input = {
      type: "voice.dial",
      params: { number: "+48123456789", mode: "raw" },
      idempotencyKey: "once",
    };
    const results = await Promise.all(
      Array.from({ length: 10 }, () => cp.submit(f.id, input)),
    );
    expect(new Set(results.map((c) => c.id)).size).toBe(1);
  },
  30000,
);

test.skipIf(!emulator)(
  "SMS REST flow persists the signed queue, phone statuses and received reply in Firestore",
  async () => {
    const stores = createStores(db!);
    const gateway = createGateway({
      stores,
      state: createStateStore(db!),
      serverSecret: "test-server",
      fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
    });
    gateway.control.onQueued = async () => {
      throw Error("push offline");
    };
    const server = Bun.serve({
      hostname: "127.0.0.1",
      port: 0,
      fetch: gateway.fetch,
      websocket: gateway.websocket,
    });
    const request = (
      path: string,
      method: string,
      body: unknown,
      key?: string,
    ) =>
      fetch(new URL(path, server.url), {
        method,
        headers: {
          "Content-Type": "application/json",
          ...(key
            ? { "x-api-key": key }
            : { "x-server-secret": "test-server" }),
        },
        body: body === undefined ? undefined : JSON.stringify(body),
      });
    try {
      const device = (
        (await (
          await request("/devices", "POST", {
            enabled: true,
            fcmToken: "fake-token",
          })
        ).json()) as any
      ).data;
      const queued = await request(`/devices/${device.id}/send-sms`, "POST", {
        recipients: ["+48123456789"],
        message: "contract test",
        simNumber: 2,
      });
      expect(queued.status).toBe(200);
      const sent: any = await queued.json();
      const pending: any = await (
        await request(
          `/devices/${device.id}/commands`,
          "GET",
          undefined,
          device.apiKey,
        )
      ).json();
      expect(pending.data).toHaveLength(1);
      const envelope = JSON.parse(
        Buffer.from(pending.data[0].payload, "base64url").toString(),
      );
      expect(envelope.type).toBe("sms.send");
      expect(envelope.params.smsId).toBe(sent.data.smsIds[0]);
      expect(
        (
          await request(
            `/devices/${device.id}/sms-status`,
            "PATCH",
            {
              smsId: sent.data.smsIds[0],
              smsBatchId: sent.data.smsBatchId,
              status: "delivered",
              deliveredAtInMillis: Date.now(),
            },
            device.apiKey,
          )
        ).status,
      ).toBe(200);
      expect((await stores.sms.getById(sent.data.smsIds[0]))?.status).toBe(
        "delivered",
      );
      expect(
        (
          await request(
            `/devices/${device.id}/receive-sms`,
            "POST",
            {
              sender: "+48123456789",
              message: "reply",
              receivedAtInMillis: Date.now(),
            },
            device.apiKey,
          )
        ).status,
      ).toBe(200);
      expect((await stores.devices.getById(device.id))?.receivedSmsCount).toBe(
        1,
      );
      await stores.devices.update(device.id, { enabled: false });
      expect(
        (
          await request(
            `/devices/${device.id}/capabilities`,
            "GET",
            undefined,
            device.apiKey,
          )
        ).status,
      ).toBe(403);
    } finally {
      gateway.stop();
      await server.stop(true);
    }
  },
  30000,
);

// spec/storage-contract.md, media: 5 MiB split across documents under Firestore's 1 MiB limit.
test.skipIf(!emulator)(
  "MMS media round-trips through chunked Firestore documents",
  async () => {
    const stores = createStores(db!);
    const gateway = createGateway({
      stores,
      state: createStateStore(db!),
      serverSecret: "test-server",
      fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
    });
    gateway.control.onQueued = async () => {};
    const server = Bun.serve({
      hostname: "127.0.0.1",
      port: 0,
      maxRequestBodySize: MAX_REQUEST_BODY_BYTES,
      fetch: gateway.fetch,
      websocket: gateway.websocket,
    });
    const request = (path: string, method = "GET", body?: unknown, key?: string) =>
      fetch(new URL(path, server.url), {
        method,
        headers: {
          "Content-Type": "application/json",
          ...(key ? { "x-api-key": key } : { "x-server-secret": "test-server" }),
        },
        body: body === undefined ? undefined : JSON.stringify(body),
      });
    try {
      const device = (
        (await (
          await request("/devices", "POST", { enabled: true, fcmToken: "fake" })
        ).json()) as any
      ).data;
      const big = Buffer.from(
        Uint8Array.from({ length: MAX_MMS_BYTES }, (_, i) => (i * 13 + (i >> 9)) & 0xff),
      );
      const sent = await request(`/devices/${device.id}/send-sms`, "POST", {
        recipients: ["+48123456789"],
        subject: "Big",
        attachments: [{ contentType: "video/mp4", name: "clip.mp4", data: big.toString("base64") }],
      });
      expect(sent.status).toBe(200);
      const smsId = ((await sent.json()) as any).data.smsIds[0];
      const sms = await stores.sms.getById(smsId);
      expect(sms?.subject).toBe("Big");
      const [attachment] = sms!.attachments!;
      expect(attachment).toEqual({
        id: expect.any(String),
        contentType: "video/mp4",
        name: "clip.mp4",
        size: MAX_MMS_BYTES,
      });
      const chunks = await db!
        .collection("sms_media")
        .doc(attachment!.id)
        .collection("chunks")
        .get();
      expect(chunks.size).toBe(10);
      const media: any = (
        (await (
          await request(`/devices/${device.id}/media/${attachment!.id}`, "GET", undefined, device.apiKey)
        ).json()) as any
      ).data;
      expect(media.size).toBe(MAX_MMS_BYTES);
      expect(Buffer.from(media.data, "base64").equals(big)).toBe(true);

      const received = await request(
        `/devices/${device.id}/receive-sms`,
        "POST",
        {
          sender: "+48123456789",
          subject: "Hi",
          attachments: [{ contentType: "image/png", data: "AAEC" }],
        },
        device.apiKey,
      );
      expect(received.status).toBe(200);
      const row = ((await received.json()) as any).data;
      expect(row.subject).toBe("Hi");
      const small = await stores.sms.getMedia(row.attachments[0].id);
      expect(small).toMatchObject({ deviceId: device.id, contentType: "image/png", name: null, size: 3 });
      expect(Buffer.from(small!.data).equals(Buffer.from([0, 1, 2]))).toBe(true);
      expect(await stores.sms.getMedia(crypto.randomUUID())).toBeNull();
    } finally {
      gateway.stop();
      await server.stop(true);
    }
  },
  60000,
);

test.skipIf(!emulator)(
  "Phase 2 device events fan out to Firestore webhooks with HMAC delivery and stats tracking",
  async () => {
    const stores = createStores(db!);
    const gateway = createGateway({
      stores,
      state: createStateStore(db!),
      serverSecret: "test-server",
      fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
    });
    gateway.control.onQueued = async () => {};
    const received: Array<{ event: string | null; sig: string | null; raw: string; body: any }> = [];
    let failMode = false;
    const receiver = Bun.serve({
      hostname: "127.0.0.1",
      port: 0,
      async fetch(req) {
        const raw = await req.text();
        if (failMode) {
          return new Response("boom", { status: 500 });
        }
        received.push({
          event: req.headers.get("x-anytech-event"),
          sig: req.headers.get("x-anytech-signature"),
          raw,
          body: JSON.parse(raw),
        });
        return new Response("ok", { status: 200 });
      },
    });
    const server = Bun.serve({
      hostname: "127.0.0.1",
      port: 0,
      fetch: gateway.fetch,
      websocket: gateway.websocket,
    });
    const request = (path: string, method = "GET", body?: unknown, key?: string) =>
      fetch(new URL(path, server.url), {
        method,
        headers: {
          "Content-Type": "application/json",
          ...(key ? { "x-api-key": key } : { "x-server-secret": "test-server" }),
        },
        body: body === undefined ? undefined : JSON.stringify(body),
      });
    const stopDelivery = startWebhookDelivery(stores.webhooks, 50);
    try {
      const enroll: any = (
        (await (await request("/enrollments", "POST", { scopes: ["notifications", "signals"] })).json()) as any
      ).data;
      const deviceRes = await fetch(new URL("/devices", server.url), {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "x-enrollment-token": enroll.token,
        },
        body: JSON.stringify({ enabled: true, fcmToken: "fake-token" }),
      });
      expect(deviceRes.status).toBe(201);
      const device = ((await deviceRes.json()) as any).data;

      const secret = "fs-webhook-secret-123456";
      const subRes = await request("/webhooks", "POST", {
        deliveryUrl: receiver.url.toString(),
        events: ["notifications.posted", "signals.status"],
        signingSecret: secret,
        isActive: true,
      });
      expect(subRes.status).toBe(201);
      const sub = ((await subRes.json()) as any).data;

      const ev1Id = crypto.randomUUID();
      const ev1 = await request(
        `/devices/${device.id}/events`,
        "POST",
        {
          id: ev1Id,
          type: "notifications.posted",
          data: {
            key: "0|com.example.chat|1|null|1000",
            packageName: "com.example.chat",
            title: "Alice",
            text: "Ping",
            postTime: 1700000000000,
            ongoing: false,
            clearable: true,
            actions: [{ index: 0, title: "Reply", replyable: true, replyLabel: "Message" }],
          },
        },
        device.apiKey,
      );
      expect(ev1.status).toBe(200);

      const ev2Id = crypto.randomUUID();
      const ev2 = await request(
        `/devices/${device.id}/events`,
        "POST",
        {
          id: ev2Id,
          type: "signals.status",
          data: {
            collectedAt: 1700000001000,
            reason: "battery",
            battery: { level: 92, charging: false },
            network: { connected: true, transport: "wifi" },
            sims: [],
          },
        },
        device.apiKey,
      );
      expect(ev2.status).toBe(200);

      // Filtered events query over HTTP
      const filtered: any = (
        (await (await request(`/devices/${device.id}/events?after=0&type=notifications.posted`)).json()) as any
      ).data;
      expect(filtered).toHaveLength(1);
      expect(filtered[0].id).toBe(ev1Id);

      // Wait for webhook delivery loop to deliver both events
      const deadline = Date.now() + 10000;
      while (received.length < 2 && Date.now() < deadline) {
        await Bun.sleep(50);
      }
      expect(received).toHaveLength(2);
      for (const item of received) {
        const expectedSig = createHmac("sha256", secret).update(item.raw).digest("hex");
        expect(item.sig).toBe(expectedSig);
        expect(item.event).toBe(item.body.event);
        expect(item.body.deviceId).toBe(device.id);
      }

      // Verify Firestore cleared nextDeliveryAttemptAt, recorded stats, and produces zero due rows
      const deliveredRows = await stores.webhooks.listNotifications({
        webhookSubscriptionId: sub.id,
      });
      expect(deliveredRows.meta.total).toBe(2);
      for (const row of deliveredRows.data) {
        expect(row.smsId).toBeNull();
        expect(row.deliveredAt).toBeInstanceOf(Date);
        expect(row.nextDeliveryAttemptAt).toBeNull();
      }
      expect(await stores.webhooks.listDueNotifications(10)).toHaveLength(0);

      const filteredNotifs = await stores.webhooks.listNotifications({
        webhookSubscriptionId: sub.id,
        event: "notifications.posted",
      });
      expect(filteredNotifs.meta.total).toBe(1);

      const afterOk = await stores.webhooks.getSubscription(sub.id);
      expect(afterOk?.successfulDeliveryCount).toBe(2);
      expect(afterOk?.deliveryFailureCount).toBe(0);
      expect(afterOk?.deliveryAttemptCount).toBe(2);
      expect(afterOk?.lastDeliverySuccessAt).toBeInstanceOf(Date);
      expect(afterOk?.lastDeliveryAttemptAt).toBeInstanceOf(Date);

      // Verify failure path updates deliveryFailureCount and schedules retry
      failMode = true;
      const ev3Id = crypto.randomUUID();
      const ev3 = await request(
        `/devices/${device.id}/events`,
        "POST",
        {
          id: ev3Id,
          type: "signals.status",
          data: {
            collectedAt: 1700000002000,
            reason: "network",
            battery: { level: 91, charging: false },
            network: { connected: true, transport: "wifi" },
            sims: [],
          },
        },
        device.apiKey,
      );
      expect(ev3.status).toBe(200);
      const failDeadline = Date.now() + 10000;
      let afterFail = await stores.webhooks.getSubscription(sub.id);
      while ((afterFail?.deliveryFailureCount ?? 0) < 1 && Date.now() < failDeadline) {
        await Bun.sleep(50);
        afterFail = await stores.webhooks.getSubscription(sub.id);
      }
      expect(afterFail?.successfulDeliveryCount).toBe(2);
      expect(afterFail?.deliveryFailureCount).toBe(1);
      expect(afterFail?.deliveryAttemptCount).toBe(3);
      expect(afterFail?.lastDeliveryFailureAt).toBeInstanceOf(Date);

      const allNotifs = await stores.webhooks.listNotifications({
        webhookSubscriptionId: sub.id,
      });
      const failedRow = allNotifs.data.find((n) => (n.payload as any)?.eventId === ev3Id);
      expect(failedRow).toBeDefined();
      expect(failedRow?.deliveredAt).toBeNull();
      expect(failedRow?.deliveryAttemptCount).toBe(1);
      expect(failedRow?.nextDeliveryAttemptAt).toBeInstanceOf(Date);
      expect(failedRow!.nextDeliveryAttemptAt!.getTime()).toBeGreaterThan(Date.now());
      expect(await stores.webhooks.listDueNotifications(10)).toHaveLength(0);
    } finally {
      stopDelivery();
      gateway.stop();
      await server.stop(true);
      await receiver.stop(true);
    }
  },
  60000,
);
