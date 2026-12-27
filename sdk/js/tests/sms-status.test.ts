import { expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { PGlite } from "@electric-sql/pglite";
import { drizzle } from "drizzle-orm/pglite";
import { createStores } from "../adapters/drizzle/stores";
import {
  createGateway,
  createSender,
  enqueueWebhook,
  getWebhook,
  hashApiKey,
  HttpError,
  listNotifications,
  requireDeviceAccess,
  updateSMSStatus,
  updateWebhook,
  type Device,
  type DeviceStore,
  type NewWebhookNotification,
  type Sms,
  type SmsBatch,
  type SmsStore,
  type SmsTransport,
  type Stores,
  type WebhookNotification,
  type WebhookStore,
  type WebhookSubscription,
} from "../src";
import { memoryState } from "./fixtures";

/** spec/data-model.md, Sms.status lifecycle: forward only, first terminal status wins. */
function smsFixture() {
  const rows = new Map<string, Sms>();
  const batches = new Map<string, SmsBatch>();
  const events: Array<{ event: string; smsId: string }> = [];
  const store = {
    getById: async (id: string) => structuredClone(rows.get(id.toLowerCase()) ?? null),
    update: async (id: string, input: Partial<Sms>) => {
      const row = rows.get(id.toLowerCase());
      if (!row) return null;
      Object.assign(row, input);
      return structuredClone(row);
    },
    getBatchById: async (id: string) => structuredClone(batches.get(id.toLowerCase()) ?? null),
    listForBatch: async (batchId: string) =>
      [...rows.values()].filter(r => r.smsBatchId?.toLowerCase() === batchId.toLowerCase()),
    updateBatch: async (id: string, input: Partial<SmsBatch>) => {
      const batch = batches.get(id.toLowerCase());
      if (!batch) return null;
      Object.assign(batch, input);
      return structuredClone(batch);
    },
  } as unknown as SmsStore;
  const deviceId = crypto.randomUUID();
  const id = crypto.randomUUID();
  rows.set(id, { id, deviceId, type: "SENT", status: "pending", message: "hi" } as Sms);
  const notify = async (event: string, smsId: string) => {
    events.push({ event, smsId });
  };
  const report = (status: string, at = Date.now()) =>
    updateSMSStatus(store, notify, {
      deviceId,
      smsId: id,
      status,
      sentAtInMillis: at,
      deliveredAtInMillis: at,
      failedAtInMillis: at,
      errorCode: "X",
    });
  return { rows, batches, events, store, deviceId, id, notify, report };
}

test("a late sent after delivered keeps delivered and only fills the missing sentAt", async () => {
  const f = smsFixture();
  await f.report("delivered", 2000);
  expect((await f.report("sent", 1000)).success).toBe(true);
  expect(f.rows.get(f.id)).toMatchObject({ status: "delivered", sentAt: new Date(1000), deliveredAt: new Date(2000) });
});

test("the first terminal status wins and a repeated report is acknowledged", async () => {
  const f = smsFixture();
  await f.report("sent", 1000); await f.report("failed", 2000);
  await f.report("delivered", 3000); await f.report("sent", 4000);
  expect(f.rows.get(f.id)).toMatchObject({ status: "failed", sentAt: new Date(1000), failedAt: new Date(2000) });
  expect(f.rows.get(f.id)?.deliveredAt).toBeUndefined();
  expect((await f.report("failed", 5000)).success).toBe(true);
  expect(f.rows.get(f.id)).toMatchObject({ status: "failed", sentAt: new Date(1000), failedAt: new Date(2000) });
  expect(f.events.filter(e => e.event === "message.failed")).toHaveLength(1);
});

test("rejects missing, non-string, or blank status with 400", async () => {
  const f = smsFixture();
  for (const badStatus of [undefined, null, 123, "", "   "]) {
    let caught: unknown;
    try {
      await updateSMSStatus(f.store, f.notify, {
        deviceId: f.deviceId,
        smsId: f.id,
        status: badStatus as unknown as string,
      });
    } catch (err) {
      caught = err;
    }
    expect(caught).toBeInstanceOf(HttpError);
    expect((caught as HttpError).status).toBe(400);
  }
  expect(f.rows.get(f.id)?.status).toBe("pending");
  expect(f.events).toHaveLength(0);
});

test("rejects status updates on an inbound RECEIVED SMS with 400", async () => {
  const f = smsFixture();
  const inboundId = crypto.randomUUID();
  f.rows.set(inboundId, {
    id: inboundId,
    deviceId: f.deviceId,
    type: "RECEIVED",
    status: "received",
    message: "inbound hello",
    sender: "+15550100",
  } as Sms);

  let caught: unknown;
  try {
    await updateSMSStatus(f.store, f.notify, {
      deviceId: f.deviceId,
      smsId: inboundId,
      status: "delivered",
      deliveredAtInMillis: 3000,
    });
  } catch (err) {
    caught = err;
  }
  expect(caught).toBeInstanceOf(HttpError);
  expect((caught as HttpError).status).toBe(400);
  expect(f.rows.get(inboundId)?.status).toBe("received");
  expect(f.events).toHaveLength(0);
});

test("rejects cross-device smsBatchId with 403 and leaves SMS and foreign batch untouched", async () => {
  const f = smsFixture();
  const batchA = crypto.randomUUID();
  const deviceB = crypto.randomUUID();
  const batchB = crypto.randomUUID();
  f.rows.get(f.id)!.smsBatchId = batchA;
  f.batches.set(batchA, { id: batchA, deviceId: f.deviceId, status: "pending" } as SmsBatch);
  f.batches.set(batchB, { id: batchB, deviceId: deviceB, status: "pending" } as SmsBatch);

  let caught: unknown;
  try {
    await updateSMSStatus(f.store, async () => {}, {
      deviceId: f.deviceId.toUpperCase(),
      smsId: f.id.toUpperCase(),
      smsBatchId: batchB.toUpperCase(),
      status: "failed",
    });
  } catch (err) {
    caught = err;
  }
  expect(caught).toBeInstanceOf(HttpError);
  expect((caught as HttpError).status).toBe(403);
  expect(f.rows.get(f.id)?.status).toBe("pending");
  expect(f.batches.get(batchA)?.status).toBe("pending");
  expect(f.batches.get(batchB)?.status).toBe("pending");

  // Combined RECEIVED SMS + foreign device's smsBatchId enforces 403 cross-device isolation first.
  const inboundId = crypto.randomUUID();
  f.rows.set(inboundId, {
    id: inboundId,
    deviceId: f.deviceId,
    type: "RECEIVED",
    status: "received",
    message: "inbound",
    sender: "+15550100",
  } as Sms);
  let receivedForeignErr: unknown;
  try {
    await updateSMSStatus(f.store, async () => {}, {
      deviceId: f.deviceId.toUpperCase(),
      smsId: inboundId.toUpperCase(),
      smsBatchId: batchB.toUpperCase(),
      status: "delivered",
    });
  } catch (err) {
    receivedForeignErr = err;
  }
  expect(receivedForeignErr).toBeInstanceOf(HttpError);
  expect((receivedForeignErr as HttpError).status).toBe(403);
  expect(f.rows.get(inboundId)?.status).toBe("received");
});

test("rejects mismatched same-device smsBatchId with 400 and leaves SMS and batches untouched", async () => {
  const f = smsFixture();
  const batchA = crypto.randomUUID();
  const otherSameDeviceBatch = crypto.randomUUID();
  f.rows.get(f.id)!.smsBatchId = batchA;
  f.batches.set(batchA, { id: batchA, deviceId: f.deviceId, status: "pending" } as SmsBatch);
  f.batches.set(otherSameDeviceBatch, { id: otherSameDeviceBatch, deviceId: f.deviceId, status: "pending" } as SmsBatch);

  let caught: unknown;
  try {
    await updateSMSStatus(f.store, async () => {}, {
      deviceId: f.deviceId,
      smsId: f.id,
      smsBatchId: otherSameDeviceBatch,
      status: "sent",
    });
  } catch (err) {
    caught = err;
  }
  expect(caught).toBeInstanceOf(HttpError);
  expect((caught as HttpError).status).toBe(400);
  expect(f.rows.get(f.id)?.status).toBe("pending");
  expect(f.batches.get(batchA)?.status).toBe("pending");
  expect(f.batches.get(otherSameDeviceBatch)?.status).toBe("pending");
});

test("omitting optional smsBatchId still rolls up the SMS batch status once all siblings match", async () => {
  const f = smsFixture();
  const batchId = crypto.randomUUID();
  const siblingId = crypto.randomUUID();
  f.rows.get(f.id)!.smsBatchId = batchId;
  f.rows.set(siblingId, {
    id: siblingId,
    deviceId: f.deviceId,
    smsBatchId: batchId,
    type: "SENT",
    status: "pending",
    message: "hi 2",
  } as Sms);
  f.batches.set(batchId, { id: batchId, deviceId: f.deviceId, status: "pending" } as SmsBatch);

  // First sibling delivered (uppercase IDs, smsBatchId omitted) -> batch stays pending.
  await updateSMSStatus(f.store, async () => {}, {
    deviceId: f.deviceId.toUpperCase(),
    smsId: f.id.toUpperCase(),
    status: "delivered",
    deliveredAtInMillis: 1000,
  });
  expect(f.batches.get(batchId)?.status).toBe("pending");

  // Second sibling delivered (smsBatchId omitted) -> batch rolls up to completed.
  await updateSMSStatus(f.store, async () => {}, {
    deviceId: f.deviceId,
    smsId: siblingId,
    status: "delivered",
    deliveredAtInMillis: 2000,
  });
  expect(f.batches.get(batchId)?.status).toBe("completed");
});

test("failed status without failedAtInMillis still persists errorCode and errorMessage and validates types", async () => {
  const f = smsFixture();
  await updateSMSStatus(f.store, f.notify, {
    deviceId: f.deviceId,
    smsId: f.id,
    status: "failed",
    errorCode: "RADIO_OFF",
    errorMessage: "Airplane mode",
  });
  expect(f.rows.get(f.id)).toMatchObject({
    status: "failed",
    errorCode: "RADIO_OFF",
    errorMessage: "Airplane mode",
  });
  expect(f.rows.get(f.id)?.failedAt).toBeUndefined();
  expect(f.events).toEqual([{ event: "message.failed", smsId: f.id }]);

  // Non-string errorCode or errorMessage is rejected with 400.
  const id2 = crypto.randomUUID();
  f.rows.set(id2, { id: id2, deviceId: f.deviceId, type: "SENT", status: "pending", message: "hi 2" } as Sms);
  for (const bad of [
    { errorCode: 42 as unknown as string },
    { errorMessage: { reason: "x" } as unknown as string },
  ]) {
    let caught: unknown;
    try {
      await updateSMSStatus(f.store, f.notify, {
        deviceId: f.deviceId,
        smsId: id2,
        status: "failed",
        ...bad,
      });
    } catch (err) {
      caught = err;
    }
    expect(caught).toBeInstanceOf(HttpError);
    expect((caught as HttpError).status).toBe(400);
  }
  expect(f.rows.get(id2)?.status).toBe("pending");
});

test("preserves Unix epoch 0 timestamps and rejects non-finite or non-numeric timestamps with 400", async () => {
  const f = smsFixture();

  // sentAtInMillis: 0
  await updateSMSStatus(f.store, f.notify, {
    deviceId: f.deviceId,
    smsId: f.id,
    status: "sent",
    sentAtInMillis: 0,
  });
  expect(f.rows.get(f.id)?.sentAt?.getTime()).toBe(0);

  // deliveredAtInMillis: 0
  await updateSMSStatus(f.store, f.notify, {
    deviceId: f.deviceId,
    smsId: f.id,
    status: "delivered",
    deliveredAtInMillis: 0,
  });
  expect(f.rows.get(f.id)?.deliveredAt?.getTime()).toBe(0);

  // failedAtInMillis: 0 on a fresh SMS (also fills default "Unknown error")
  const failedId = crypto.randomUUID();
  f.rows.set(failedId, { id: failedId, deviceId: f.deviceId, type: "SENT", status: "pending", message: "fail0" } as Sms);
  await updateSMSStatus(f.store, f.notify, {
    deviceId: f.deviceId,
    smsId: failedId,
    status: "failed",
    failedAtInMillis: 0,
  });
  expect(f.rows.get(failedId)?.failedAt?.getTime()).toBe(0);
  expect(f.rows.get(failedId)?.errorMessage).toBe("Unknown error");

  // Late sent after delivered with sentAtInMillis: 0 fills missing sentAt
  const lateId = crypto.randomUUID();
  f.rows.set(lateId, { id: lateId, deviceId: f.deviceId, type: "SENT", status: "pending", message: "late0" } as Sms);
  await updateSMSStatus(f.store, f.notify, {
    deviceId: f.deviceId,
    smsId: lateId,
    status: "delivered",
    deliveredAtInMillis: 5000,
  });
  await updateSMSStatus(f.store, f.notify, {
    deviceId: f.deviceId,
    smsId: lateId,
    status: "sent",
    sentAtInMillis: 0,
  });
  expect(f.rows.get(lateId)?.sentAt?.getTime()).toBe(0);

  // Non-finite / NaN / non-number timestamps throw 400
  const badId = crypto.randomUUID();
  f.rows.set(badId, { id: badId, deviceId: f.deviceId, type: "SENT", status: "pending", message: "badts" } as Sms);
  for (const patch of [
    { status: "sent", sentAtInMillis: Number.NaN },
    { status: "delivered", deliveredAtInMillis: Number.POSITIVE_INFINITY },
    { status: "failed", failedAtInMillis: "0" as unknown as number },
  ]) {
    let caught: unknown;
    try {
      await updateSMSStatus(f.store, f.notify, {
        deviceId: f.deviceId,
        smsId: badId,
        ...patch,
      });
    } catch (err) {
      caught = err;
    }
    expect(caught).toBeInstanceOf(HttpError);
    expect((caught as HttpError).status).toBe(400);
  }
  expect(f.rows.get(badId)?.status).toBe("pending");
});

test("rejects blank or non-string smsBatchId with 400", async () => {
  const f = smsFixture();
  for (const badBatch of ["", "   ", 123 as unknown as string]) {
    let caught: unknown;
    try {
      await updateSMSStatus(f.store, f.notify, {
        deviceId: f.deviceId,
        smsId: f.id,
        smsBatchId: badBatch,
        status: "sent",
      });
    } catch (err) {
      caught = err;
    }
    expect(caught).toBeInstanceOf(HttpError);
    expect((caught as HttpError).status).toBe(400);
  }
  expect(f.rows.get(f.id)?.status).toBe("pending");
  expect(f.events).toHaveLength(0);
});

test("createSender canonicalizes uppercase UUIDs against a case-sensitive Map store and gates onEvent on real transitions", async () => {
  // Strictly case-sensitive Map stores: NO `.toLowerCase()` inside lookups!
  const deviceMap = new Map<string, Device>();
  const smsMap = new Map<string, Sms>();
  const batchMap = new Map<string, SmsBatch>();
  const deviceId = crypto.randomUUID().toLowerCase();
  deviceMap.set(deviceId, {
    id: deviceId,
    enabled: true,
    fcmToken: "fake-token",
    sentSmsCount: 0,
    receivedSmsCount: 0,
    createdAt: new Date(),
    updatedAt: new Date(),
  } as Device);

  const assertLower = (id: string, label: string) => {
    expect(id, `${label} must be canonicalized lowercase`).toBe(id.toLowerCase());
  };

  const devicesStore = {
    getById: async (id: string) => {
      assertLower(id, "devices.getById");
      return structuredClone(deviceMap.get(id) ?? null);
    },
    incrementSentCount: async (id: string, delta: number) => {
      assertLower(id, "devices.incrementSentCount");
      const d = deviceMap.get(id);
      if (d) d.sentSmsCount = (d.sentSmsCount ?? 0) + delta;
    },
    incrementReceivedCount: async (id: string, delta: number) => {
      assertLower(id, "devices.incrementReceivedCount");
      const d = deviceMap.get(id);
      if (d) d.receivedSmsCount = (d.receivedSmsCount ?? 0) + delta;
    },
  } as unknown as DeviceStore;

  const smsStore = {
    createBatch: async (input: Partial<SmsBatch>) => {
      assertLower(input.deviceId!, "sms.createBatch.deviceId");
      const batch = {
        id: crypto.randomUUID().toLowerCase(),
        status: "pending",
        createdAt: new Date(),
        updatedAt: new Date(),
        ...input,
      } as SmsBatch;
      batchMap.set(batch.id, batch);
      return structuredClone(batch);
    },
    updateBatch: async (id: string, input: Partial<SmsBatch>) => {
      assertLower(id, "sms.updateBatch");
      const batch = batchMap.get(id);
      if (!batch) return null;
      Object.assign(batch, input);
      return structuredClone(batch);
    },
    getBatchById: async (id: string) => {
      assertLower(id, "sms.getBatchById");
      return structuredClone(batchMap.get(id) ?? null);
    },
    create: async (input: Partial<Sms>) => {
      assertLower(input.deviceId!, "sms.create.deviceId");
      const row = {
        id: crypto.randomUUID().toLowerCase(),
        createdAt: new Date(),
        updatedAt: new Date(),
        ...input,
      } as Sms;
      smsMap.set(row.id, row);
      return structuredClone(row);
    },
    getById: async (id: string) => {
      assertLower(id, "sms.getById");
      return structuredClone(smsMap.get(id) ?? null);
    },
    update: async (id: string, input: Partial<Sms>) => {
      assertLower(id, "sms.update");
      const row = smsMap.get(id);
      if (!row) return null;
      Object.assign(row, input);
      return structuredClone(row);
    },
    listForBatch: async (batchId: string) => {
      assertLower(batchId, "sms.listForBatch");
      return [...smsMap.values()].filter((r) => r.smsBatchId === batchId).map((r) => structuredClone(r));
    },
    listByDevice: async (id: string, opts: { type?: string } = {}) => {
      assertLower(id, "sms.listByDevice");
      const filtered = [...smsMap.values()].filter((r) => {
        if (r.deviceId !== id) return false;
        if (opts.type === "sent") return r.type === "SENT";
        if (opts.type === "received") return r.type === "RECEIVED";
        return true;
      });
      return {
        data: filtered.map((r) => structuredClone(r)),
        meta: { page: 1, limit: 50, total: filtered.length, totalPages: 1 },
      };
    },
  } as unknown as SmsStore;

  const webhooksStore = {
    listActiveSubscriptionsForEvent: async () => [],
  } as unknown as WebhookStore;

  const transport: SmsTransport = {
    sendEach: async (messages) => ({
      successCount: messages.length,
      failureCount: 0,
      responses: messages.map(() => ({ success: true })),
    }),
  };

  const observed: Array<{ event: string; smsId: string; status: string | null | undefined }> = [];
  const sender = createSender({
    stores: { devices: devicesStore, sms: smsStore, webhooks: webhooksStore } as Stores,
    serverSecret: "test-secret",
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
    smsTransport: transport,
    onEvent: (event, sms) => {
      observed.push({ event, smsId: sms.id, status: sms.status });
    },
  });

  // 1. sendSMS with uppercase deviceId
  const sent = await sender.sendSMS({
    deviceId: deviceId.toUpperCase(),
    recipients: ["+15550101"],
    message: "hello uppercase",
  });
  expect(sent.smsIds).toHaveLength(1);
  const sentSmsId = sent.smsIds[0]!;

  // 2. receiveSMS with uppercase deviceId
  const inbound = await sender.receiveSMS({
    deviceId: deviceId.toUpperCase(),
    sender: "+15550102",
    message: "reply uppercase",
    receivedAtInMillis: 0,
  });
  expect(inbound.receivedAt?.getTime()).toBe(0);
  expect(observed).toEqual([{ event: "message.received", smsId: inbound.id, status: "received" }]);

  // 3. getMessages & getReceivedSMS with uppercase deviceId
  const allMsgs = await sender.getMessages(deviceId.toUpperCase());
  expect(allMsgs.data).toHaveLength(2);
  const recvMsgs = await sender.getReceivedSMS(deviceId.toUpperCase());
  expect(recvMsgs.data).toHaveLength(1);
  expect(recvMsgs.data[0]?.id).toBe(inbound.id);

  // 4. updateSMSStatus with uppercase deviceId & smsId fires onEvent on real transition
  await sender.updateSMSStatus({
    deviceId: deviceId.toUpperCase(),
    smsId: sentSmsId.toUpperCase(),
    status: "delivered",
    deliveredAtInMillis: 2000,
  });
  expect(observed).toEqual([
    { event: "message.received", smsId: inbound.id, status: "received" },
    { event: "message.delivered", smsId: sentSmsId, status: "delivered" },
  ]);

  // 5. Duplicate terminal, conflicting terminal, and late regressive reports do NOT re-fire onEvent
  await sender.updateSMSStatus({
    deviceId: deviceId.toUpperCase(),
    smsId: sentSmsId.toUpperCase(),
    status: "delivered",
    deliveredAtInMillis: 3000,
  });
  await sender.updateSMSStatus({
    deviceId: deviceId.toUpperCase(),
    smsId: sentSmsId.toUpperCase(),
    status: "failed",
    failedAtInMillis: 4000,
    errorCode: "LATE",
  });
  await sender.updateSMSStatus({
    deviceId: deviceId.toUpperCase(),
    smsId: sentSmsId.toUpperCase(),
    status: "sent",
    sentAtInMillis: 0,
  });
  expect(smsMap.get(sentSmsId)?.status).toBe("delivered");
  expect(smsMap.get(sentSmsId)?.sentAt?.getTime()).toBe(0);
  expect(observed).toHaveLength(2);
});

test("admin PATCH /devices/:id enabled:false revokes atomically in one write and non-object JSON bodies return 400", async () => {
  const secret = "test-server-secret";
  const deviceId = crypto.randomUUID().toLowerCase();
  const webhookId = crypto.randomUUID().toLowerCase();
  const apiKey = "sk_0123456789abcdef0123456789abcdef";
  const deviceRow: Device = {
    id: deviceId,
    enabled: true,
    fcmToken: "tok-1",
    apiKeyHash: hashApiKey(apiKey),
    model: "Pixel 8",
    sentSmsCount: 0,
    receivedSmsCount: 0,
    createdAt: new Date(),
    updatedAt: new Date(),
  };
  const updateCalls: Array<{ id: string; patch: Record<string, unknown> }> = [];
  const devicesStore = {
    getById: async (id: string) => (id === deviceId ? structuredClone(deviceRow) : null),
    getByApiKeyHash: async (hash: string) =>
      deviceRow.apiKeyHash && deviceRow.apiKeyHash === hash ? structuredClone(deviceRow) : null,
    list: async () => [structuredClone(deviceRow)],
    create: async () => structuredClone(deviceRow),
    update: async (id: string, input: Record<string, unknown>) => {
      updateCalls.push({ id, patch: structuredClone(input) });
      if (id !== deviceId) return null;
      Object.assign(deviceRow, input);
      return structuredClone(deviceRow);
    },
    incrementSentCount: async () => {},
    incrementReceivedCount: async () => {},
    totals: async () => ({ totalSent: 0, totalReceived: 0, totalDevices: 1 }),
  } as unknown as DeviceStore;

  const smsStore = {} as unknown as SmsStore;
  const webhooksStore = {
    getSubscription: async () => null,
    updateSubscription: async () => null,
    createSubscription: async () => {
      throw new Error("should not reach store for non-object body");
    },
    listSubscriptions: async () => [],
    listActiveSubscriptionsForEvent: async () => [],
    listNotifications: async () => ({ data: [], meta: { page: 1, limit: 50, total: 0, totalPages: 0 } }),
  } as unknown as WebhookStore;

  const gateway = createGateway({
    stores: { devices: devicesStore, sms: smsStore, webhooks: webhooksStore },
    state: memoryState(),
    serverSecret: secret,
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
  });

  try {
    let grantsChangedCount = 0;
    const origGrantsChanged = gateway.control.onGrantsChanged;
    gateway.control.onGrantsChanged = (id, grants) => {
      grantsChangedCount++;
      return origGrantsChanged(id, grants);
    };

    // Non-object JSON bodies (null and []) on all POST/PATCH sms-routes must return 400.
    const routes: Array<[string, string]> = [
      ["PATCH", `/devices/${deviceId}`],
      ["POST", `/devices/${deviceId}/send-sms`],
      ["POST", `/devices/${deviceId}/send-bulk-sms`],
      ["POST", `/devices/${deviceId}/receive-sms`],
      ["PATCH", `/devices/${deviceId}/sms-status`],
      ["POST", "/webhooks"],
      ["PATCH", `/webhooks/${webhookId}`],
    ];
    for (const [method, path] of routes) {
      for (const payload of ["null", "[]"]) {
        const res = await gateway.handle(
          new Request(`http://localhost${path}`, {
            method,
            headers: {
              "content-type": "application/json",
              "x-server-secret": secret,
            },
            body: payload,
          }),
        );
        expect(res.status, `${method} ${path} with ${payload}`).toBe(400);
      }
    }
    expect(updateCalls).toHaveLength(0);

    // Admin PATCH /devices/:id with enabled:false revokes atomically in a single update + single grant callback.
    const revokeRes = await gateway.handle(
      new Request(`http://localhost/devices/${deviceId.toUpperCase()}`, {
        method: "PATCH",
        headers: {
          "content-type": "application/json",
          "x-server-secret": secret,
        },
        body: JSON.stringify({ enabled: false, model: "RevokedModel" }),
      }),
    );
    expect(revokeRes.status).toBe(200);
    const body = (await revokeRes.json()) as { data: Device };
    expect(body.data.enabled).toBe(false);
    expect(body.data.model).toBe("RevokedModel");
    expect(deviceRow.enabled).toBe(false);
    expect(deviceRow.apiKeyHash).toBeNull();
    expect(deviceRow.model).toBe("RevokedModel");
    expect(updateCalls).toHaveLength(1);
    expect(updateCalls[0]).toEqual({
      id: deviceId,
      patch: { enabled: false, model: "RevokedModel", apiKeyHash: null },
    });
    expect(grantsChangedCount).toBe(1);
  } finally {
    gateway.stop();
  }
});

test("requireDeviceAccess and webhook core helpers canonicalize uppercase UUIDs and reject invalid IDs", async () => {
  const deviceId = crypto.randomUUID().toLowerCase();
  const webhookId = crypto.randomUUID().toLowerCase();
  const apiKey = "sk_abcdef0123456789abcdef0123456789";

  const devicesStore = {
    getByApiKeyHash: async (hash: string) =>
      hash === hashApiKey(apiKey)
        ? ({ id: deviceId.toUpperCase(), enabled: true, apiKeyHash: hash } as Device)
        : null,
  } as unknown as DeviceStore;

  const identity = await requireDeviceAccess(
    devicesStore,
    { headers: new Headers({ "x-api-key": apiKey }) },
    deviceId.toUpperCase(),
    "other-secret",
  );
  expect(identity).toEqual({ kind: "device", deviceId });

  const subRow: WebhookSubscription = {
    id: webhookId,
    events: ["message.received"],
    deliveryUrl: "https://example.com/hook",
    signingSecret: "sec",
    isActive: true,
    deliverySuccessCount: 0,
    deliveryFailureCount: 0,
    createdAt: new Date(),
    updatedAt: new Date(),
  };
  let getCalls = 0;
  let updateCalls = 0;
  let listNotifFilter: string | undefined;
  const createdNotifications: NewWebhookNotification[] = [];
  const webhooksStore = {
    getSubscription: async (id: string) => {
      getCalls++;
      expect(id).toBe(id.toLowerCase());
      return id === webhookId ? structuredClone(subRow) : null;
    },
    updateSubscription: async (id: string, input: Partial<WebhookSubscription>) => {
      updateCalls++;
      expect(id).toBe(id.toLowerCase());
      if (id !== webhookId) return null;
      Object.assign(subRow, input);
      return structuredClone(subRow);
    },
    listActiveSubscriptionsForEvent: async () => [structuredClone(subRow)],
    createNotification: async (input: NewWebhookNotification) => {
      createdNotifications.push(structuredClone(input));
      return {
        id: crypto.randomUUID().toLowerCase(),
        deliveryAttemptCount: 0,
        createdAt: new Date(),
        updatedAt: new Date(),
        ...input,
      } as WebhookNotification;
    },
    listNotifications: async (opts?: { webhookSubscriptionId?: string }) => {
      listNotifFilter = opts?.webhookSubscriptionId;
      return { data: [], meta: { page: 1, limit: 50, total: 0, totalPages: 0 } };
    },
  } as unknown as WebhookStore;

  // getWebhook: uppercase UUID hits store with canonical lowercase; invalid UUID returns null without calling store.
  expect((await getWebhook(webhooksStore, webhookId.toUpperCase()))?.id).toBe(webhookId);
  expect(getCalls).toBe(1);
  expect(await getWebhook(webhooksStore, "not-a-uuid")).toBeNull();
  expect(getCalls).toBe(1);

  // updateWebhook: uppercase UUID hits store with canonical lowercase; invalid UUID throws 400.
  expect((await updateWebhook(webhooksStore, webhookId.toUpperCase(), { isActive: false })).isActive).toBe(false);
  expect(updateCalls).toBe(1);
  let badUpdateErr: unknown;
  try {
    await updateWebhook(webhooksStore, "not-a-uuid", { isActive: true });
  } catch (err) {
    badUpdateErr = err;
  }
  expect(badUpdateErr).toBeInstanceOf(HttpError);
  expect((badUpdateErr as HttpError).status).toBe(400);
  expect(updateCalls).toBe(1);

  // listNotifications: uppercase webhookSubscriptionId canonicalizes; invalid UUID throws 400.
  await listNotifications(webhooksStore, { webhookSubscriptionId: webhookId.toUpperCase() });
  expect(listNotifFilter).toBe(webhookId);
  let badListErr: unknown;
  try {
    await listNotifications(webhooksStore, { webhookSubscriptionId: "not-a-uuid" });
  } catch (err) {
    badListErr = err;
  }
  expect(badListErr).toBeInstanceOf(HttpError);
  expect((badListErr as HttpError).status).toBe(400);

  // enqueueWebhook: uppercase smsId canonicalizes in both smsId and payload.smsId.
  const smsId = crypto.randomUUID().toLowerCase();
  await enqueueWebhook(webhooksStore, "message.received", smsId.toUpperCase());
  expect(createdNotifications).toHaveLength(1);
  expect(createdNotifications[0]?.smsId).toBe(smsId);
  expect(createdNotifications[0]?.payload).toEqual({ event: "message.received", smsId });
});

test("rejects unknown status strings (e.g. banana/received) with 400 and suppresses duplicate sent webhooks/onEvent", async () => {
  const f = smsFixture();
  for (const bogus of ["banana", "received", "completed", "queued", "SENT_OK"]) {
    let caught: unknown;
    try {
      await updateSMSStatus(f.store, f.notify, {
        deviceId: f.deviceId,
        smsId: f.id,
        status: bogus,
      });
    } catch (err) {
      caught = err;
    }
    expect(caught).toBeInstanceOf(HttpError);
    expect((caught as HttpError).status).toBe(400);
  }
  expect(f.rows.get(f.id)?.status).toBe("pending");
  expect(f.events).toHaveLength(0);

  // Repeated "pending" on "pending" is an idempotent no-op (zero webhooks).
  await updateSMSStatus(f.store, f.notify, {
    deviceId: f.deviceId,
    smsId: f.id,
    status: "pending",
  });
  expect(f.events).toHaveLength(0);

  // First "sent" without timestamp transitions and emits message.sent ONCE.
  await updateSMSStatus(f.store, f.notify, {
    deviceId: f.deviceId,
    smsId: f.id,
    status: "sent",
  });
  expect(f.events).toEqual([{ event: "message.sent", smsId: f.id }]);
  expect(f.rows.get(f.id)?.sentAt).toBeUndefined();

  // Second "sent" with sentAtInMillis fills missing sentAt WITHOUT re-emitting message.sent!
  await updateSMSStatus(f.store, f.notify, {
    deviceId: f.deviceId,
    smsId: f.id,
    status: "sent",
    sentAtInMillis: 1234,
  });
  expect(f.rows.get(f.id)?.sentAt?.getTime()).toBe(1234);
  expect(f.events).toHaveLength(1);

  // Third "sent" with a different timestamp keeps original sentAt and emits nothing.
  await updateSMSStatus(f.store, f.notify, {
    deviceId: f.deviceId,
    smsId: f.id,
    status: "sent",
    sentAtInMillis: 9999,
  });
  expect(f.rows.get(f.id)?.sentAt?.getTime()).toBe(1234);
  expect(f.events).toHaveLength(1);
});

test("Drizzle transactional transitionStatus + batch lifecycle: pending on queue, partial failureCount, MMS sent settlement, and zero duplicate events under concurrency", async () => {
  const pg = new PGlite();
  try {
    const sqlText = readFileSync(new URL("../schema.sql", import.meta.url), "utf8").replace(
      /^\s*create extension\b[^\n]*;\s*$/gim,
      "",
    );
    await pg.exec(sqlText);
    const stores = createStores(drizzle(pg));

    let partialFailFirst = false;
    const transport: SmsTransport = {
      supportsMms: true,
      sendEach: async (messages) => ({
        successCount: partialFailFirst ? messages.length - 1 : messages.length,
        failureCount: partialFailFirst ? 1 : 0,
        responses: messages.map((_, idx) =>
          partialFailFirst && idx === 0
            ? { success: false, error: { code: "UNREGISTERED", message: "First failed" } }
            : { success: true },
        ),
      }),
    };

    const observed: Array<{ event: string; smsId: string }> = [];
    const sender = createSender({
      stores,
      serverSecret: "drizzle-sms-secret",
      fcm: { projectId: "p", clientEmail: "c", privateKey: "k" },
      smsTransport: transport,
      onEvent: (event, sms) => {
        observed.push({ event, smsId: sms.id });
      },
    });

    const { device } = await sender.registerDevice({ fcmToken: "tok-drizzle" });
    await sender.createWebhook({
      deliveryUrl: "https://example.com/sms-hook",
      signingSecret: "secret-1",
      events: ["message.sent", "message.delivered", "message.failed"],
    });

    // 1. sendBulkSMS rejects null / non-string messageTemplate with 400 and defaults undefined to "".
    for (const badTmpl of [null, 42, {}, []]) {
      let err: unknown;
      try {
        await sender.sendBulkSMS({
          deviceId: device.id,
          messageTemplate: badTmpl as any,
          messages: [{ message: "hi", recipients: ["+15550001"] }],
        });
      } catch (e) {
        err = e;
      }
      expect(err).toBeInstanceOf(HttpError);
      expect((err as HttpError).status).toBe(400);
    }
    const defaultTmplRes = await sender.sendBulkSMS({
      deviceId: device.id,
      messages: [
        { message: "one", recipients: ["+15550001"] },
        { message: "two", recipients: ["+15550002"] },
      ],
    });
    const defaultBatchBefore = (await sender.getSmsBatch(device.id, defaultTmplRes.smsBatchId)).batch;
    expect(defaultBatchBefore.message).toBe("");
    expect(defaultBatchBefore.status).toBe("pending");
    expect(defaultBatchBefore.completedAt).toBeNull();

    // 10 concurrent duplicate "sent" updates on the same SMS emit message.sent ONCE!
    observed.length = 0;
    await Promise.all(
      Array.from({ length: 10 }, (_, idx) =>
        sender.updateSMSStatus({
          deviceId: device.id,
          smsId: defaultTmplRes.smsIds[0]!,
          status: "sent",
          sentAtInMillis: 1000 + idx,
        }),
      ),
    );
    expect(observed.filter((e) => e.smsId === defaultTmplRes.smsIds[0] && e.event === "message.sent")).toHaveLength(1);
    const notifsAfterConcurrentSent = await sender.listNotifications({ event: "message.sent" });
    expect(
      notifsAfterConcurrentSent.data.filter((n) => n.smsId === defaultTmplRes.smsIds[0]),
    ).toHaveLength(1);

    // Concurrent terminal updates: 1 delivered + 1 failed -> batch settles to completed (successCount=1, failureCount=1).
    await Promise.all([
      sender.updateSMSStatus({
        deviceId: device.id,
        smsId: defaultTmplRes.smsIds[0]!,
        status: "delivered",
        deliveredAtInMillis: 2000,
      }),
      sender.updateSMSStatus({
        deviceId: device.id,
        smsId: defaultTmplRes.smsIds[1]!,
        status: "failed",
        failedAtInMillis: 2000,
        errorCode: "NO_SERVICE",
      }),
    ]);
    const mixedBatch = (await sender.getSmsBatch(device.id, defaultTmplRes.smsBatchId)).batch;
    expect(mixedBatch.status).toBe("completed");
    expect(mixedBatch.successCount).toBe(1);
    expect(mixedBatch.failureCount).toBe(1);
    expect(mixedBatch.completedAt).toBeInstanceOf(Date);

    // 2. Partial transport failure records initial failureCount=1 while keeping batch.status="pending" until survivor settles.
    partialFailFirst = true;
    const partialRes = await sender.sendSMS({
      deviceId: device.id,
      message: "partial batch message",
      recipients: ["+15550010", "+15550011"],
    });
    partialFailFirst = false;
    const partialBatchInitial = (await sender.getSmsBatch(device.id, partialRes.smsBatchId)).batch;
    expect(partialBatchInitial.message).toBe("partial batch message");
    expect(partialBatchInitial.status).toBe("pending");
    expect(partialBatchInitial.failureCount).toBe(1);
    expect(partialBatchInitial.successCount).toBe(0);

    // Second recipient fails too -> all siblings failed -> batch rolls up to "failed"!
    await sender.updateSMSStatus({
      deviceId: device.id,
      smsId: partialRes.smsIds[1]!,
      status: "failed",
      failedAtInMillis: 3000,
    });
    const allFailedBatch = (await sender.getSmsBatch(device.id, partialRes.smsBatchId)).batch;
    expect(allFailedBatch.status).toBe("failed");
    expect(allFailedBatch.successCount).toBe(0);
    expect(allFailedBatch.failureCount).toBe(2);
    expect(allFailedBatch.completedAt).toBeInstanceOf(Date);

    // 3. MMS batch settles to "completed" when all MMS siblings reach "sent" (MMS never reaches "delivered").
    const mmsRes = await sender.sendSMS({
      deviceId: device.id,
      message: "mms caption",
      recipients: ["+15550020", "+15550021"],
      attachments: [{ contentType: "image/png", name: "dot.png", data: "AAECAw==" }],
    });
    expect((await sender.getSmsBatch(device.id, mmsRes.smsBatchId)).batch.status).toBe("pending");
    await Promise.all(
      mmsRes.smsIds.map((smsId) =>
        sender.updateSMSStatus({
          deviceId: device.id,
          smsId,
          status: "sent",
          sentAtInMillis: 4000,
        }),
      ),
    );
    const mmsBatchAfter = (await sender.getSmsBatch(device.id, mmsRes.smsBatchId)).batch;
    expect(mmsBatchAfter.status).toBe("completed");
    expect(mmsBatchAfter.successCount).toBe(2);
    expect(mmsBatchAfter.failureCount).toBe(0);
    expect(mmsBatchAfter.completedAt).toBeInstanceOf(Date);
  } finally {
    await pg.close();
  }
}, 20000);

test("200-trial concurrent updateSMSStatus races never clobber terminal status, miss batch rollup, or emit duplicate events", async () => {
  for (let trial = 0; trial < 200; trial++) {
    const f = smsFixture();
    const siblingId = crypto.randomUUID().toLowerCase();
    const batchId = crypto.randomUUID().toLowerCase();
    const baseSms = f.rows.get(f.id)!;
    f.rows.set(f.id, { ...baseSms, smsBatchId: batchId });
    f.rows.set(siblingId, {
      ...baseSms,
      id: siblingId,
      recipient: "+48999999999",
      smsBatchId: batchId,
    });
    const batches = new Map<string, SmsBatch>([
      [
        batchId,
        {
          id: batchId,
          deviceId: f.deviceId,
          message: "race",
          recipientCount: 2,
          status: "pending",
          successCount: 0,
          failureCount: 0,
          createdAt: new Date(),
          updatedAt: new Date(),
        },
      ],
    ]);

    // Inject randomized microtask/timer jitter into non-transactional store methods to maximize race pressure.
    const jitter = async (step: number) => {
      if (((trial + step) & 1) === 0) await Promise.resolve();
      else await new Promise((r) => setTimeout(r, 0));
    };
    const racyStore: SmsStore = {
      ...f.store,
      getById: async (id) => {
        await jitter(1);
        const r = f.rows.get(id);
        return r ? structuredClone(r) : null;
      },
      update: async (id, patch) => {
        await jitter(2);
        const cur = f.rows.get(id);
        if (!cur) return null;
        const next = { ...cur, ...patch, updatedAt: new Date() };
        f.rows.set(id, next);
        return structuredClone(next);
      },
      getBatch: async (id) => {
        await jitter(3);
        const b = batches.get(id);
        return b ? structuredClone(b) : null;
      },
      listByBatch: async (id) => {
        await jitter(4);
        return [...f.rows.values()]
          .filter((r) => r.smsBatchId === id)
          .map((r) => structuredClone(r));
      },
      updateBatch: async (id, patch) => {
        await jitter(5);
        const cur = batches.get(id);
        if (!cur) return null;
        const next = { ...cur, ...patch, updatedAt: new Date() };
        batches.set(id, next);
        return structuredClone(next);
      },
    };

    const secondTerminal = trial % 2 === 0 ? "delivered" : "failed";
    await Promise.all([
      updateSMSStatus(racyStore, f.notify, {
        deviceId: f.deviceId,
        smsId: f.id,
        status: "sent",
        sentAtInMillis: 1000 + trial,
      }),
      updateSMSStatus(racyStore, f.notify, {
        deviceId: f.deviceId,
        smsId: f.id,
        status: "sent",
        sentAtInMillis: 2000 + trial,
      }),
      updateSMSStatus(racyStore, f.notify, {
        deviceId: f.deviceId,
        smsId: f.id,
        status: "delivered",
        deliveredAtInMillis: 3000 + trial,
      }),
      updateSMSStatus(racyStore, f.notify, {
        deviceId: f.deviceId,
        smsId: f.id,
        status: "failed",
        failedAtInMillis: 4000 + trial,
        errorCode: "RACE_FAIL",
      }),
      updateSMSStatus(racyStore, f.notify, {
        deviceId: f.deviceId,
        smsId: siblingId,
        status: secondTerminal,
        ...(secondTerminal === "delivered"
          ? { deliveredAtInMillis: 5000 + trial }
          : { failedAtInMillis: 5000 + trial, errorCode: "SIB_FAIL" }),
      }),
    ]);

    const sms1 = f.rows.get(f.id)!;
    const sms2 = f.rows.get(siblingId)!;
    const finalBatch = batches.get(batchId)!;

    // First message reached exactly ONE terminal status (never overwritten by the competing terminal report) and preserved sentAt!
    expect(sms1.status === "delivered" || sms1.status === "failed").toBe(true);
    expect(sms1.sentAt).toBeInstanceOf(Date);
    expect(sms2.status).toBe(secondTerminal);

    // At most ONE message.sent and EXACTLY ONE terminal event for sms1, plus EXACTLY ONE terminal event for siblingId!
    const sms1SentEvents = f.events.filter(
      (e) => e.smsId === f.id && e.event === "message.sent",
    );
    const sms1TermEvents = f.events.filter(
      (e) =>
        e.smsId === f.id &&
        (e.event === "message.delivered" || e.event === "message.failed"),
    );
    const sms2TermEvents = f.events.filter(
      (e) =>
        e.smsId === siblingId &&
        (e.event === "message.delivered" || e.event === "message.failed"),
    );
    expect(sms1SentEvents.length).toBeLessThanOrEqual(1);
    expect(sms1TermEvents).toEqual([
      {
        event:
          sms1.status === "delivered" ? "message.delivered" : "message.failed",
        smsId: f.id,
      },
    ]);
    expect(sms2TermEvents).toEqual([
      {
        event:
          secondTerminal === "delivered"
            ? "message.delivered"
            : "message.failed",
        smsId: siblingId,
      },
    ]);

    // Batch rollup MUST always settle cleanly with exact counts matching final row states!
    const expectedSuccess =
      (sms1.status === "delivered" ? 1 : 0) +
      (sms2.status === "delivered" ? 1 : 0);
    const expectedFail = 2 - expectedSuccess;
    expect(finalBatch.successCount).toBe(expectedSuccess);
    expect(finalBatch.failureCount).toBe(expectedFail);
    expect(finalBatch.status).toBe(expectedFail === 2 ? "failed" : "completed");
    expect(finalBatch.completedAt).toBeInstanceOf(Date);
  }

  // Also run 200 trials directly against Drizzle's transactional transitionStatus on PGlite!
  const pg = new PGlite();
  try {
    const sqlText = readFileSync(new URL("../schema.sql", import.meta.url), "utf8").replace(
      /^\s*create extension\b[^\n]*;\s*$/gim,
      "",
    );
    await pg.exec(sqlText);
    const stores = createStores(drizzle(pg));
    const observed: Array<{ event: string; smsId: string }> = [];
    const sender = createSender({
      stores,
      serverSecret: "race-200-secret",
      fcm: { projectId: "p", clientEmail: "c", privateKey: "k" },
      smsTransport: {
        supportsMms: true,
        sendEach: async (msgs) => ({
          successCount: msgs.length,
          failureCount: 0,
          responses: msgs.map(() => ({ success: true })),
        }),
      },
      onEvent: (event, sms) => {
        observed.push({ event, smsId: sms.id });
      },
    });
    const { device } = await sender.registerDevice({ fcmToken: "tok-race-200" });

    for (let trial = 0; trial < 200; trial++) {
      observed.length = 0;
      const sent = await sender.sendSMS({
        deviceId: device.id,
        message: `trial-${trial}`,
        recipients: ["+15551001", "+15551002"],
      });
      const [id1, id2] = sent.smsIds as [string, string];
      const sibTerminal = trial % 2 === 0 ? "delivered" : "failed";
      await Promise.all([
        sender.updateSMSStatus({
          deviceId: device.id,
          smsId: id1,
          status: "sent",
          sentAtInMillis: 1000 + trial,
        }),
        sender.updateSMSStatus({
          deviceId: device.id,
          smsId: id1,
          status: "sent",
          sentAtInMillis: 1500 + trial,
        }),
        sender.updateSMSStatus({
          deviceId: device.id,
          smsId: id1,
          status: "delivered",
          deliveredAtInMillis: 2000 + trial,
        }),
        sender.updateSMSStatus({
          deviceId: device.id,
          smsId: id1,
          status: "failed",
          failedAtInMillis: 2500 + trial,
          errorCode: "DRIZZLE_RACE",
        }),
        sender.updateSMSStatus({
          deviceId: device.id,
          smsId: id2,
          status: sibTerminal,
          ...(sibTerminal === "delivered"
            ? { deliveredAtInMillis: 3000 + trial }
            : { failedAtInMillis: 3000 + trial, errorCode: "SIB" }),
        }),
      ]);
      const { batch, messages } = await sender.getSmsBatch(device.id, sent.smsBatchId);
      const m1 = messages.find((m) => m.id === id1)!;
      const m2 = messages.find((m) => m.id === id2)!;
      expect(m1.status === "delivered" || m1.status === "failed").toBe(true);
      expect(m2.status).toBe(sibTerminal);
      expect(observed.filter((e) => e.smsId === id1 && e.event === "message.sent").length).toBeLessThanOrEqual(1);
      expect(
        observed.filter(
          (e) => e.smsId === id1 && (e.event === "message.delivered" || e.event === "message.failed"),
        ),
      ).toHaveLength(1);
      const expSucc = (m1.status === "delivered" ? 1 : 0) + (m2.status === "delivered" ? 1 : 0);
      const expFail = 2 - expSucc;
      expect(batch.successCount).toBe(expSucc);
      expect(batch.failureCount).toBe(expFail);
      expect(batch.status).toBe(expFail === 2 ? "failed" : "completed");
      expect(batch.completedAt).toBeInstanceOf(Date);
    }
  } finally {
    await pg.close();
  }
}, 30000);

test("200-trial partial transport failure + concurrent updateSMSStatus race always rolls up exact batch counts and terminal status", async () => {
  // Part A: 200 trials against non-transactional jittered fallback SmsStore
  for (let trial = 0; trial < 200; trial++) {
    const deviceId = crypto.randomUUID().toLowerCase();
    const smsMap = new Map<string, Sms>();
    const batchMap = new Map<string, SmsBatch>();
    const jitter = async (step: number) => {
      if (((trial + step) % 3) === 0) await Promise.resolve();
      else if (((trial + step) % 3) === 1) await new Promise((r) => setTimeout(r, 0));
    };

    const devicesStore = {
      getById: async (id: string) =>
        id === deviceId
          ? ({
              id: deviceId,
              enabled: true,
              fcmToken: "tok-partial-race",
              sentSmsCount: 0,
              receivedSmsCount: 0,
              createdAt: new Date(),
              updatedAt: new Date(),
            } as Device)
          : null,
      incrementSentCount: async () => {
        await jitter(0);
      },
    } as unknown as DeviceStore;

    const racySmsStore = {
      createBatch: async (input: Partial<SmsBatch>) => {
        const row = {
          id: crypto.randomUUID().toLowerCase(),
          status: "pending",
          successCount: 0,
          failureCount: 0,
          completedAt: null,
          createdAt: new Date(),
          updatedAt: new Date(),
          ...input,
        } as SmsBatch;
        batchMap.set(row.id, row);
        return structuredClone(row);
      },
      getBatchById: async (id: string) => {
        await jitter(1);
        return structuredClone(batchMap.get(id) ?? null);
      },
      updateBatch: async (id: string, patch: Partial<SmsBatch>) => {
        await jitter(2);
        const cur = batchMap.get(id);
        if (!cur) return null;
        Object.assign(cur, patch, { updatedAt: new Date() });
        return structuredClone(cur);
      },
      create: async (input: Partial<Sms>) => {
        const row = {
          id: crypto.randomUUID().toLowerCase(),
          createdAt: new Date(),
          updatedAt: new Date(),
          ...input,
        } as Sms;
        smsMap.set(row.id, row);
        return structuredClone(row);
      },
      getById: async (id: string) => {
        await jitter(3);
        return structuredClone(smsMap.get(id) ?? null);
      },
      update: async (id: string, patch: Partial<Sms>) => {
        await jitter(4);
        const cur = smsMap.get(id);
        if (!cur) return null;
        Object.assign(cur, patch, { updatedAt: new Date() });
        return structuredClone(cur);
      },
      listForBatch: async (batchId: string) => {
        await jitter(5);
        return [...smsMap.values()]
          .filter((r) => r.smsBatchId === batchId)
          .map((r) => structuredClone(r));
      },
      saveMedia: async () => {
        throw new Error("unexpected saveMedia");
      },
    } as unknown as SmsStore;

    const webhookEvents: Array<{ event: string; smsId: string | null | undefined }> = [];
    const subRow: WebhookSubscription = {
      id: crypto.randomUUID().toLowerCase(),
      events: ["message.failed"],
      deliveryUrl: "https://example.com/hook",
      signingSecret: "sec-1234567890",
      isActive: true,
      deliverySuccessCount: 0,
      deliveryFailureCount: 0,
      createdAt: new Date(),
      updatedAt: new Date(),
    };
    const webhooksStore = {
      listActiveSubscriptionsForEvent: async (ev: string) =>
        ev === "message.failed" ? [structuredClone(subRow)] : [],
      createNotification: async (input: NewWebhookNotification) => {
        webhookEvents.push({ event: input.event, smsId: input.smsId });
        return {
          id: crypto.randomUUID().toLowerCase(),
          deliveryAttemptCount: 0,
          createdAt: new Date(),
          updatedAt: new Date(),
          ...input,
        } as WebhookNotification;
      },
    } as unknown as WebhookStore;
    let concurrentUpdates: Array<Promise<unknown>> = [];
    let senderRef!: ReturnType<typeof createSender>;

    const transport: SmsTransport = {
      supportsMms: true,
      sendEach: async (messages) => {
        const ids = messages.map((m) => JSON.parse(m.data!.smsData!).smsId as string);
        // Fire 2 concurrent terminal failures for messages[1] and messages[2] BEFORE/AS sendEach returns
        // while messages[0] fails in transport!
        concurrentUpdates = [
          (async () => {
            await jitter(6);
            await senderRef.updateSMSStatus({
              deviceId,
              smsId: ids[1]!,
              status: "failed",
              failedAtInMillis: 1000 + trial,
              errorCode: "RADIO_ERR_1",
            });
          })(),
          (async () => {
            await jitter(7);
            await senderRef.updateSMSStatus({
              deviceId,
              smsId: ids[2]!,
              status: "failed",
              failedAtInMillis: 2000 + trial,
              errorCode: "RADIO_ERR_2",
            });
          })(),
        ];
        await jitter(8);
        return {
          successCount: 2,
          failureCount: 1,
          responses: [
            { success: false, error: { code: "DISPATCH_FAIL", message: "slot 0 failed" } },
            { success: true },
            { success: true },
          ],
        };
      },
    };

    senderRef = createSender({
      stores: {
        devices: devicesStore,
        sms: racySmsStore,
        webhooks: webhooksStore,
      },
      serverSecret: "partial-race-secret",
      fcm: { projectId: "p" },
      smsTransport: transport,
    });

    const sent = await senderRef.sendSMS({
      deviceId,
      message: `partial-race-${trial}`,
      recipients: ["+15550100", "+15550101", "+15550102"],
    });
    await Promise.all(concurrentUpdates);
    // Let fire-and-forget notify().catch(...) microtasks finish enqueueing webhook notifications.
    await new Promise((r) => setTimeout(r, 0));

    const finalBatch = batchMap.get(sent.smsBatchId)!;
    expect(finalBatch.failureCount).toBe(3);
    expect(finalBatch.successCount).toBe(0);
    expect(finalBatch.status).toBe("failed");
    expect(finalBatch.completedAt).toBeInstanceOf(Date);
    for (const id of sent.smsIds) {
      expect(smsMap.get(id)?.status).toBe("failed");
    }
    expect(webhookEvents.filter((e) => e.event === "message.failed")).toHaveLength(3);
    expect(new Set(webhookEvents.map((e) => e.smsId)).size).toBe(3);
  }

  // Part B: 200 trials against Drizzle transactional transitionStatus on PGlite
  const pg = new PGlite();
  try {
    const sqlText = readFileSync(new URL("../schema.sql", import.meta.url), "utf8").replace(
      /^\s*create extension\b[^\n]*;\s*$/gim,
      "",
    );
    await pg.exec(sqlText);
    const stores = createStores(drizzle(pg));
    let concurrentUpdates: Array<Promise<unknown>> = [];
    let sender!: ReturnType<typeof createSender>;
    let targetDeviceId = "";

    const transport: SmsTransport = {
      supportsMms: true,
      sendEach: async (messages) => {
        const ids = messages.map((m) => JSON.parse(m.data!.smsData!).smsId as string);
        concurrentUpdates = [
          sender.updateSMSStatus({
            deviceId: targetDeviceId,
            smsId: ids[1]!,
            status: "failed",
            failedAtInMillis: 3000,
            errorCode: "CARRIER_1",
          }),
          sender.updateSMSStatus({
            deviceId: targetDeviceId,
            smsId: ids[2]!,
            status: "failed",
            failedAtInMillis: 3001,
            errorCode: "CARRIER_2",
          }),
        ];
        return {
          successCount: 2,
          failureCount: 1,
          responses: [
            { success: false, error: { code: "DISPATCH_FAIL", message: "slot 0 failed" } },
            { success: true },
            { success: true },
          ],
        };
      },
    };

    sender = createSender({
      stores,
      serverSecret: "drizzle-partial-race-secret",
      fcm: { projectId: "p" },
      smsTransport: transport,
    });

    const { device } = await sender.registerDevice({ fcmToken: "tok-drizzle-partial-race" });
    targetDeviceId = device.id;
    const sub = await sender.createWebhook({
      deliveryUrl: "https://example.com/partial-race-hook",
      signingSecret: "partial-race-signing-secret",
      events: ["message.failed"],
    });

    for (let trial = 0; trial < 200; trial++) {
      concurrentUpdates = [];
      const sent = await sender.sendSMS({
        deviceId: device.id,
        message: `drizzle-partial-${trial}`,
        recipients: ["+15552001", "+15552002", "+15552003"],
      });
      await Promise.all(concurrentUpdates);
      await new Promise((r) => setTimeout(r, 0));

      const { batch, messages } = await sender.getSmsBatch(device.id, sent.smsBatchId);
      expect(batch.failureCount).toBe(3);
      expect(batch.successCount).toBe(0);
      expect(batch.status).toBe("failed");
      expect(batch.completedAt).toBeInstanceOf(Date);
      expect(messages.every((m) => m.status === "failed")).toBe(true);
    }
    const allFailedNotifs = await sender.listNotifications({
      webhookSubscriptionId: sub.id,
      event: "message.failed",
      limit: 200,
    });
    expect(allFailedNotifs.meta.total).toBe(600);
  } finally {
    await pg.close();
  }
}, 30000);
