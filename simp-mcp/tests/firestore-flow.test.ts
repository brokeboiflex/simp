// Firestore adapter contract tests. They mirror the PGlite tests in
// sdk/js/tests/state-store.test.ts and server/tests/sms-flow.test.ts and run
// only against the Firestore emulator:
//   FIRESTORE_EMULATOR_HOST=127.0.0.1:8085 bun test simp-mcp/tests
import { afterAll, beforeEach, expect, test } from "bun:test";
import { createHmac } from "node:crypto";
import { initializeApp, deleteApp } from "firebase-admin/app";
import { getFirestore } from "firebase-admin/firestore";
import { ControlPlane, MAX_MMS_BYTES, startWebhookDelivery } from "@brokeboiflex/simp";
import { createGateway, MAX_REQUEST_BODY_BYTES, serveBun } from "@anytech/simp-server";
import { createStores } from "../src/firestore";
import { createStateStore } from "../src/firestore/state-store";
import {
  createWebhookStore,
  deterministicDeviceEventNotificationId,
} from "../src/firestore/webhook-store";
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
    expect(retry.status).toBe("succeeded");
    expect(retry.finishedAt).toBe(1000000);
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
    const server = await serveBun(gateway, {
      hostname: "127.0.0.1",
      port: 0,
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
    const server = await serveBun(gateway, {
      hostname: "127.0.0.1",
      port: 0,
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

test.skipIf(!emulator)(
  "Firestore createBatchWithMessages and listStalePendingSent reconcile interrupted sends without extra composite indexes",
  async () => {
    const stores = createStores(db!);
    const device = await stores.devices.create({
      enabled: true,
      fcmToken: "fake-tok",
      apiKeyHash: "a".repeat(64),
    });
    const staleDate = new Date(Date.now() - 10_000);
    const created = await stores.sms.createBatchWithMessages!(
      {
        deviceId: device.id,
        message: "firestore batch",
        recipientCount: 3,
        recipientPreview: "+15550001 (+2)",
      },
      [
        {
          deviceId: device.id,
          message: "m1",
          type: "SENT",
          recipient: "+15550001",
          status: "pending",
          requestedAt: new Date(staleDate.getTime() - 1_000),
        },
        {
          deviceId: device.id,
          message: "m2",
          type: "SENT",
          recipient: "+15550002",
          status: "pending",
          requestedAt: staleDate,
        },
        {
          deviceId: device.id,
          message: "fresh",
          type: "SENT",
          recipient: "+15550003",
          status: "pending",
          requestedAt: new Date(Date.now() + 60_000),
        },
      ],
    );
    expect(created.messages).toHaveLength(3);
    expect(created.messages.every((m) => m.smsBatchId === created.batch.id)).toBe(
      true,
    );

    const stale = await stores.sms.listStalePendingSent!(
      device.id,
      new Date(Date.now() - 2_000),
      200,
    );
    expect(stale.map((m) => m.recipient).sort()).toEqual([
      "+15550001",
      "+15550002",
    ]);

    const page1 = await stores.sms.listStalePendingSent!(
      device.id,
      new Date(Date.now() - 2_000),
      1,
    );
    expect(page1).toHaveLength(1);
    const page2 = await stores.sms.listStalePendingSent!(
      device.id,
      new Date(Date.now() - 2_000),
      1,
      { createdAt: page1[0]!.createdAt, id: page1[0]!.id },
    );
    expect(page2).toHaveLength(1);
    expect(page2[0]!.id).not.toBe(page1[0]!.id);
    expect([page1[0]!.recipient, page2[0]!.recipient].sort()).toEqual([
      "+15550001",
      "+15550002",
    ]);
    const page3 = await stores.sms.listStalePendingSent!(
      device.id,
      new Date(Date.now() - 2_000),
      1,
      { createdAt: page2[0]!.createdAt, id: page2[0]!.id },
    );
    expect(page3).toHaveLength(0);
  },
  30000,
);

test("Firestore transactWithDeviceEventWebhook performs all reads before writes, commits atomic deterministic notification IDs, and deduplicates replays", async () => {
  const docs = new Map<string, Record<string, any>>();
  let runTransactionCalls = 0;

  const makeDocRef = (colName: string, id: string) => ({
    id,
    path: `${colName}/${id}`,
  });

  const mockFirestore: any = {
    collection(colName: string) {
      return {
        _col: colName,
        doc(id: string) {
          return makeDocRef(colName, id);
        },
        where(field1: string, op1: string, val1: any) {
          return {
            where(field2: string, op2: string, val2: any) {
              return {
                _col: colName,
                _filters: [
                  [field1, op1, val1],
                  [field2, op2, val2],
                ],
              };
            },
          };
        },
      };
    },
    async runTransaction<T>(fn: (tx: any) => Promise<T>): Promise<T> {
      runTransactionCalls++;
      let sawWrite = false;
      const stagedWrites: Array<{ path: string; data: Record<string, any> }> =
        [];
      const tx = {
        async get(target: any) {
          if (sawWrite) {
            throw new Error(
              "Firestore transactions require all reads to be executed before all writes",
            );
          }
          if (typeof target.path === "string") {
            const existing = docs.get(target.path);
            return {
              id: target.id,
              exists: existing !== undefined,
              data: () =>
                existing ? structuredClone(existing) : undefined,
            };
          }
          // Query snapshot for webhook_subscriptions
          const matchingDocs: any[] = [];
          for (const [path, data] of docs.entries()) {
            if (!path.startsWith(`${target._col}/`)) continue;
            const id = path.slice(target._col.length + 1);
            const ok = (target._filters as Array<[string, string, any]>).every(
              ([f, op, v]) => {
                if (op === "==") return data[f] === v;
                if (op === "array-contains")
                  return Array.isArray(data[f]) && data[f].includes(v);
                return false;
              },
            );
            if (ok) {
              matchingDocs.push({
                id,
                data: () => structuredClone(data),
              });
            }
          }
          return { docs: matchingDocs };
        },
        set(ref: { path: string }, data: Record<string, any>) {
          sawWrite = true;
          stagedWrites.push({ path: ref.path, data: structuredClone(data) });
        },
      };
      const out = await fn(tx);
      for (const w of stagedWrites) {
        docs.set(w.path, w.data);
      }
      return out;
    },
  };

  const subId = crypto.randomUUID();
  docs.set(`webhook_subscriptions/${subId}`, {
    isActive: true,
    events: ["notifications.posted"],
    deliveryUrl: "https://example.com/fs-hook",
    signingSecret: "fs-secret",
  });

  const f = devicesFixture();
  const state = createStateStore(mockFirestore);
  const webhooks = createWebhookStore(mockFirestore);
  const cp = new ControlPlane(f.devices, state);
  cp.webhooks = webhooks;
  await cp.grant(f.id, ["notifications"]);

  runTransactionCalls = 0;
  const eventId = crypto.randomUUID();
  const stored = await cp.event(f.id, {
    id: eventId.toUpperCase(),
    type: "notifications.posted",
    data: { key: "0|com.app|1", packageName: "com.app", postTime: 1234 },
  });
  expect(stored.id).toBe(eventId.toLowerCase());
  expect("webhooksEnqueued" in (stored as any)).toBe(false);
  // Both simp_state and webhook_notifications committed in 1 atomic runTransaction!
  expect(runTransactionCalls).toBe(1);

  const expectedNotifId = deterministicDeviceEventNotificationId(
    subId,
    eventId,
  );
  const notifDoc = docs.get(`webhook_notifications/${expectedNotifId}`);
  expect(notifDoc).toBeDefined();
  expect(notifDoc?.webhookSubscriptionId).toBe(subId);
  expect(notifDoc?.payload).toBeUndefined();
  expect(typeof notifDoc?.payloadJson).toBe("string");
  expect(JSON.parse(notifDoc!.payloadJson).eventId).toBe(eventId.toLowerCase());

  // Mark notification delivered, then replay same event -> must NOT overwrite deliveredAt!
  notifDoc!.deliveredAt = new Date();
  const replayed = await cp.event(f.id, {
    id: eventId.toLowerCase(),
    type: "notifications.posted",
    data: { key: "0|com.app|1", packageName: "com.app", postTime: 1234 },
  });
  expect(replayed).toEqual(stored);
  expect(
    docs.get(`webhook_notifications/${expectedNotifId}`)?.deliveredAt,
  ).toBeInstanceOf(Date);
});

function buildNestedUiTreeNode(depth: number, level = 1): Record<string, any> {
  const node: Record<string, any> = {
    id: level,
    className: "android.widget.FrameLayout",
    resourceId: `com.example:id/level_${level}`,
    bounds: [0, 0, 1080, 2400],
    clickable: level === depth,
  };
  if (level < depth) {
    node.children = [buildNestedUiTreeNode(depth, level + 1)];
  } else {
    node.text = `leaf-depth-${depth}`;
  }
  return node;
}

function measureNestedUiTreeDepth(node: Record<string, any>): number {
  let d = 1;
  let cur: any = node;
  while (Array.isArray(cur?.children) && cur.children.length > 0) {
    d++;
    cur = cur.children[0];
  }
  return d;
}

test.skipIf(!emulator)(
  "Firestore handles ui.tree results nested 12, 30, and 50 levels deep over both HTTP POST /results and WebSocket {kind:'result'}, deeply nested device-event webhooks, and legacy native-map docs",
  async () => {
    const stores = createStores(db!);
    const state = createStateStore(db!);
    const gateway = createGateway({
      stores,
      state,
      serverSecret: "test-server",
      fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
    });
    gateway.control.onQueued = async () => {};

    const receivedWebhooks: Array<{
      event: string | null;
      sig: string | null;
      raw: string;
      body: any;
    }> = [];
    const webhookReceiver = Bun.serve({
      hostname: "127.0.0.1",
      port: 0,
      async fetch(req) {
        const raw = await req.text();
        receivedWebhooks.push({
          event: req.headers.get("x-anytech-event"),
          sig: req.headers.get("x-anytech-signature"),
          raw,
          body: JSON.parse(raw),
        });
        return new Response("ok", { status: 200 });
      },
    });

    const server = await serveBun(gateway, {
      hostname: "127.0.0.1",
      port: 0,
    });
    const request = (
      path: string,
      method = "GET",
      body?: unknown,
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

    const stopDelivery = startWebhookDelivery(stores.webhooks, 40);
    let ws: WebSocket | undefined;
    try {
      const enroll: any = (
        (await (
          await request("/enrollments", "POST", {
            scopes: ["sms", "ui", "notifications"],
          })
        ).json()) as any
      ).data;
      const devRes = await fetch(new URL("/devices", server.url), {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "x-enrollment-token": enroll.token,
        },
        body: JSON.stringify({ enabled: true, fcmToken: "fake-ui-tok" }),
      });
      expect(devRes.status).toBe(201);
      const device = ((await devRes.json()) as any).data;

      // Verify backward compatibility with a pre-existing native-map simp_state document
      await db!.collection("simp_state").doc("legacy_map_doc").set({
        counter: 41,
        nested: { ok: true },
      });
      expect(await state.read("legacy_map_doc", (s) => s.counter)).toBe(41);
      await state.transact("legacy_map_doc", (s) => {
        s.counter = (s.counter ?? 0) + 1;
      });
      expect(await state.read("legacy_map_doc", (s) => s.counter)).toBe(42);
      const migratedRaw = (
        await db!.collection("simp_state").doc("legacy_map_doc").get()
      ).data();
      expect(typeof migratedRaw?.__simpStateJson).toBe("string");

      // 1. Complete ui.tree commands nested 12, 30, and 50 levels deep over HTTP POST /devices/:id/results
      for (const depth of [12, 30, 50] as const) {
        const submitRes = await request(
          `/devices/${device.id}/commands`,
          "POST",
          {
            type: "ui.tree",
            params: { format: "json", maxDepth: depth },
            idempotencyKey: `http-ui-tree-depth-${depth}`,
          },
        );
        expect(submitRes.status).toBe(202);
        const cmd = ((await submitRes.json()) as any).data;

        const treeRoot = buildNestedUiTreeNode(depth);
        const completeRes = await request(
          `/devices/${device.id}/results`,
          "POST",
          {
            commandId: cmd.id,
            status: "succeeded",
            result: {
              format: "json",
              snapshotId: `snap-http-${depth}`,
              capturedAt: Date.now(),
              windowCount: 1,
              nodeCount: depth,
              truncated: false,
              root: treeRoot,
            },
          },
          device.apiKey,
        );
        expect(completeRes.status).toBe(200);

        const fetchedRes = await request(
          `/devices/${device.id}/commands/${cmd.id}`,
        );
        expect(fetchedRes.status).toBe(200);
        const fetched = ((await fetchedRes.json()) as any).data;
        expect(fetched.status).toBe("succeeded");
        expect(fetched.result.snapshotId).toBe(`snap-http-${depth}`);
        expect(measureNestedUiTreeDepth(fetched.result.root)).toBe(depth);
      }

      // 2. Complete ui.tree commands nested 12, 30, and 50 levels deep over WebSocket {kind:"result"}
      const wsUrl = new URL(`/devices/${device.id}/socket`, server.url);
      wsUrl.protocol = "ws:";
      const wsFrames: any[] = [];
      let onFrame: (() => void) | undefined;
      const waitForFrame = async (
        predicate: (f: any) => boolean,
        timeoutMs = 5_000,
      ) => {
        const deadline = Date.now() + timeoutMs;
        while (Date.now() < deadline) {
          const hit = wsFrames.find(predicate);
          if (hit) return hit;
          await new Promise<void>((resolve) => {
            const t = setTimeout(resolve, 40);
            onFrame = () => {
              clearTimeout(t);
              resolve();
            };
          });
        }
        throw new Error("Timed out waiting for WebSocket frame");
      };

      ws = new WebSocket(wsUrl.toString(), {
        headers: { "x-api-key": device.apiKey },
      } as any);
      ws.addEventListener("message", (ev: any) => {
        wsFrames.push(JSON.parse(String(ev.data)));
        onFrame?.();
      });
      await new Promise<void>((resolve, reject) => {
        ws!.onopen = () => resolve();
        ws!.onerror = () => reject(new Error("WebSocket upgrade failed"));
        ws!.onclose = () => reject(new Error("WebSocket closed before open"));
      });
      ws.send(
        JSON.stringify({
          kind: "hello",
          capabilities: ["sms", "ui", "notifications"],
          health: {},
        }),
      );
      await waitForFrame((f) => f.kind === "ready");

      for (const depth of [12, 30, 50] as const) {
        const submitRes = await request(
          `/devices/${device.id}/commands`,
          "POST",
          {
            type: "ui.tree",
            params: { format: "json", maxDepth: depth },
            idempotencyKey: `ws-ui-tree-depth-${depth}`,
          },
        );
        expect(submitRes.status).toBe(202);
        const cmd = ((await submitRes.json()) as any).data;

        const treeRoot = buildNestedUiTreeNode(depth);
        ws.send(
          JSON.stringify({
            kind: "result",
            commandId: cmd.id,
            status: "succeeded",
            result: {
              format: "json",
              snapshotId: `snap-ws-${depth}`,
              capturedAt: Date.now(),
              windowCount: 1,
              nodeCount: depth,
              truncated: false,
              root: treeRoot,
            },
          }),
        );
        await waitForFrame(
          (f) => f.kind === "result.ack" && f.commandId === cmd.id,
        );

        const fetchedRes = await request(
          `/devices/${device.id}/commands/${cmd.id}`,
        );
        expect(fetchedRes.status).toBe(200);
        const fetched = ((await fetchedRes.json()) as any).data;
        expect(fetched.status).toBe("succeeded");
        expect(fetched.result.snapshotId).toBe(`snap-ws-${depth}`);
        expect(measureNestedUiTreeDepth(fetched.result.root)).toBe(depth);
      }

      // 3. Deeply nested device-event (28 levels + __reserved__ key) fans out to Firestore webhook_notifications and delivers cleanly
      const secret = "deep-firestore-webhook-secret";
      const subRes = await request("/webhooks", "POST", {
        deliveryUrl: webhookReceiver.url.toString(),
        events: ["notifications.posted"],
        signingSecret: secret,
        isActive: true,
      });
      expect(subRes.status).toBe(201);
      const sub = ((await subRes.json()) as any).data;

      let deepExtras: Record<string, any> = {
        leaf: "bottom-28",
        __dunderMeta__: "preserved",
      };
      for (let lvl = 27; lvl >= 1; lvl--) {
        deepExtras = { lvl, child: deepExtras };
      }
      const deepEventId = crypto.randomUUID();
      const evRes = await request(
        `/devices/${device.id}/events`,
        "POST",
        {
          id: deepEventId,
          type: "notifications.posted",
          data: {
            key: "0|com.example.deep|1|null|1000",
            packageName: "com.example.deep",
            postTime: 1700000999000,
            extrasTree: deepExtras,
          },
        },
        device.apiKey,
      );
      expect(evRes.status).toBe(200);

      const whDeadline = Date.now() + 10_000;
      while (receivedWebhooks.length < 1 && Date.now() < whDeadline) {
        await Bun.sleep(40);
      }
      expect(receivedWebhooks).toHaveLength(1);
      const delivered = receivedWebhooks[0]!;
      const expectedSig = createHmac("sha256", secret)
        .update(delivered.raw)
        .digest("hex");
      expect(delivered.sig).toBe(expectedSig);
      expect(delivered.body.eventId).toBe(deepEventId);
      let cursor = delivered.body.data.extrasTree;
      for (let lvl = 1; lvl <= 27; lvl++) {
        expect(cursor.lvl).toBe(lvl);
        cursor = cursor.child;
      }
      expect(cursor).toEqual({
        leaf: "bottom-28",
        __dunderMeta__: "preserved",
      });

      // Also verify legacy webhook_notifications document with native `payload` map still decodes cleanly
      const legacyNotifId = crypto.randomUUID();
      await db!.collection("webhook_notifications").doc(legacyNotifId).set({
        webhookSubscriptionId: sub.id,
        event: "notifications.posted",
        payload: { event: "notifications.posted", legacy: true },
        smsId: null,
        deliveredAt: new Date(),
        lastDeliveryAttemptAt: new Date(),
        nextDeliveryAttemptAt: null,
        deliveryAttemptCount: 1,
        deliveryAttemptAbortedAt: null,
        createdAt: new Date(),
        updatedAt: new Date(),
      });
      const listedNotifs = await stores.webhooks.listNotifications({
        webhookSubscriptionId: sub.id,
      });
      const legacyDecoded = listedNotifs.data.find(
        (n) => n.id === legacyNotifId,
      );
      expect(legacyDecoded?.payload).toEqual({
        event: "notifications.posted",
        legacy: true,
      });
    } finally {
      ws?.close();
      stopDelivery();
      gateway.stop();
      await server.stop(true);
      await webhookReceiver.stop(true);
    }
  },
  60_000,
);

test.skipIf(!emulator)(
  "Firestore receive-sms deduplicates 160 distinct inbound messages without smsId from the same sender on full replay (exact total = 160)",
  async () => {
    const stores = createStores(db!);
    const gateway = createGateway({
      stores,
      state: createStateStore(db!),
      serverSecret: "test-server",
      fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
    });
    gateway.control.onQueued = async () => {};
    const server = await serveBun(gateway, {
      hostname: "127.0.0.1",
      port: 0,
    });
    const request = (
      path: string,
      method = "GET",
      body?: unknown,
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
            fcmToken: "fake-dedup-tok",
          })
        ).json()) as any
      ).data;

      const senderNumber = "+15551234567";
      const baseTs = 1715000000000;
      // All 160 distinct texts share the EXACT SAME sender and timestamp (stressing >100 same-timestamp candidates).
      const payloads = Array.from({ length: 160 }, (_, idx) => ({
        sender: senderNumber,
        message: `inbound message #${idx} without smsId`,
        receivedAtInMillis: baseTs,
      }));

      // Send all 160 distinct inbound messages without smsId from the same sender
      const firstPassIds: string[] = [];
      for (const body of payloads) {
        const res = await request(
          `/devices/${device.id}/receive-sms`,
          "POST",
          body,
          device.apiKey,
        );
        expect(res.status).toBe(200);
        firstPassIds.push(((await res.json()) as any).data.id as string);
      }
      expect(new Set(firstPassIds).size).toBe(160);

      // Replay all 160 messages (both oldest #0..#99 and newest #100..#159 beyond the old 100-row scan window)
      const replayIds: string[] = [];
      for (let offset = 0; offset < payloads.length; offset += 8) {
        const chunk = payloads.slice(offset, offset + 8);
        const batchRes = await Promise.all(
          chunk.map(async (body) => {
            const res = await request(
              `/devices/${device.id}/receive-sms`,
              "POST",
              body,
              device.apiKey,
            );
            expect(res.status).toBe(200);
            return ((await res.json()) as any).data.id as string;
          }),
        );
        replayIds.push(...batchRes);
      }
      expect(replayIds).toEqual(firstPassIds);

      const stored = await stores.sms.listByDevice(device.id, {
        type: "received",
        limit: 200,
      });
      expect(stored.meta.total).toBe(160);
      expect(stored.data).toHaveLength(160);
      expect((await stores.devices.getById(device.id))?.receivedSmsCount).toBe(
        160,
      );
    } finally {
      gateway.stop();
      await server.stop(true);
    }
  },
  60_000,
);

test.skipIf(!emulator)(
  "Firestore round-trips deeply nested, dunder-key, and empty-key Sms.metadata and preserves executed command status after TTL expiry and ring eviction",
  async () => {
    const stores = createStores(db!);
    let nowMs = 1_720_000_000_000;
    const state = createStateStore(db!);
    const gateway = createGateway({
      stores,
      state,
      serverSecret: "test-server",
      fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
    });
    (gateway.control as any).now = () => nowMs;
    gateway.control.onQueued = async () => {};
    const server = await serveBun(gateway, {
      hostname: "127.0.0.1",
      port: 0,
    });
    const request = (
      path: string,
      method = "GET",
      body?: unknown,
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
      const enroll: any = (
        (await (
          await request("/enrollments", "POST", {
            scopes: ["sms", "ui", "signals"],
          })
        ).json()) as any
      ).data;
      const devRes = await fetch(new URL("/devices", server.url), {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "x-enrollment-token": enroll.token,
        },
        body: JSON.stringify({ enabled: true, fcmToken: "fake-meta-tok" }),
      });
      expect(devRes.status).toBe(201);
      const device = ((await devRes.json()) as any).data;

      // 1. Arbitrary JSON Sms.metadata cases: 30 levels deep, {"__x__":1}, {"":1}
      let deepMeta: Record<string, any> = { leaf: "level-30", __inner__: 42, "": "empty" };
      for (let lvl = 29; lvl >= 1; lvl--) {
        deepMeta = { lvl, next: deepMeta };
      }
      const protoMeta: Record<string, unknown> = {};
      Object.defineProperty(protoMeta, "__proto__", {
        value: { preserved: true },
        enumerable: true,
        configurable: true,
        writable: true,
      });
      protoMeta.normal = "ok";
      const metadataCases: Array<Record<string, unknown>> = [
        deepMeta,
        { __x__: 1, __reserved__: [true, null] },
        { "": 1, "a.b": { "": "nested-empty-key" } },
        protoMeta,
      ];

      for (const [idx, meta] of metadataCases.entries()) {
        const sendRes = await request(
          `/devices/${device.id}/send-sms`,
          "POST",
          {
            recipients: [`+1555777000${idx}`],
            message: `meta case ${idx}`,
            metadata: meta,
          },
        );
        expect(sendRes.status).toBe(200);
        const smsId = ((await sendRes.json()) as any).data.smsIds[0] as string;
        const msgList = (
          (await (
            await request(`/devices/${device.id}/messages?limit=20`)
          ).json()) as any
        ).data.data as any[];
        const found = msgList.find((m) => m.id === smsId);
        expect(found?.metadata).toEqual(meta);
      }

      // Legacy native-map metadata backward compatibility
      const legacySmsId = crypto.randomUUID();
      await db!.collection("sms").doc(legacySmsId).set({
        deviceId: device.id,
        smsBatchId: null,
        message: "legacy",
        subject: null,
        attachments: null,
        type: "SENT",
        sender: null,
        recipient: "+15557779999",
        status: "sent",
        receivedAt: null,
        requestedAt: new Date(),
        sentAt: new Date(),
        deliveredAt: null,
        failedAt: null,
        errorCode: null,
        errorMessage: null,
        metadata: { legacyKey: "still-readable" },
        createdAt: new Date(),
        updatedAt: new Date(),
      });
      expect((await stores.sms.getById(legacySmsId))?.metadata).toEqual({
        legacyKey: "still-readable",
      });

      // 2. Complete command as succeeded, let TTL pass, evict with 105 more commands, replay idempotencyKey -> succeeded + finishedAt!
      const cmdRes = await request(
        `/devices/${device.id}/commands`,
        "POST",
        {
          type: "ui.global",
          params: { action: "home" },
          idempotencyKey: "r14-exec-then-ttl-evict",
          ttlMs: 2_000,
        },
      );
      expect(cmdRes.status).toBe(202);
      const origCmd = ((await cmdRes.json()) as any).data;

      nowMs += 500;
      const expectedFinishedAt = nowMs;
      const doneRes = await request(
        `/devices/${device.id}/results`,
        "POST",
        {
          commandId: origCmd.id,
          status: "succeeded",
          result: { ok: true },
        },
        device.apiKey,
      );
      expect(doneRes.status).toBe(200);

      // Advance past TTL (2,000 ms) and push out of 100-command ring with 105 filler commands
      nowMs += 5_000;
      for (let i = 0; i < 105; i++) {
        const fCmd = await gateway.control.submit(device.id, {
          type: "signals.status",
          params: {},
          idempotencyKey: `r14-filler-${i}`,
        });
        await gateway.control.complete(device.id, {
          commandId: fCmd.id,
          status: "succeeded",
        });
      }

      const replayRes = await request(
        `/devices/${device.id}/commands`,
        "POST",
        {
          type: "ui.global",
          params: { action: "home" },
          idempotencyKey: "r14-exec-then-ttl-evict",
          ttlMs: 2_000,
        },
      );
      expect(replayRes.status).toBe(202);
      const replayed = ((await replayRes.json()) as any).data;
      expect(replayed.id).toBe(origCmd.id);
      expect(replayed.status).toBe("succeeded");
      expect(replayed.finishedAt).toBe(expectedFinishedAt);
    } finally {
      gateway.stop();
      await server.stop(true);
    }
  },
  60_000,
);
