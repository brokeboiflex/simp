import { expect, spyOn, test } from "bun:test";
import { readFileSync } from "node:fs";
import { PGlite } from "@electric-sql/pglite";
import { drizzle } from "drizzle-orm/pglite";
import { createStateStore, createStores } from "../adapters/drizzle";
import {
  createGateway,
  FcmClient,
  startWebhookDelivery,
  type NewWebhookNotification,
  type SocketPeer,
  type WebhookNotification,
  type WebhookStore,
  type WebhookSubscription,
} from "../src";

async function createPgliteDb() {
  const pg = new PGlite();
  const sqlText = readFileSync(
    new URL("../schema.sql", import.meta.url),
    "utf8",
  ).replace(/^\s*create extension\b[^\n]*;\s*$/gim, "");
  await pg.exec(sqlText);
  return { pg, db: drizzle(pg) };
}

test(
  "Per-subscriber fair webhook claiming prevents hanging subscriber from starving healthy subscribers and fast-refills 120-row backlog in < 2s",
  async () => {
    const { pg, db } = await createPgliteDb();
    let releaseSubA!: () => void;
    const subAGate = new Promise<void>((resolve) => {
      releaseSubA = resolve;
    });
    let subAInFlight = 0;
    let subAMaxInFlight = 0;
    let subACompleted = 0;
    let subBDeliveredAt = 0;
    let subBResolve!: () => void;
    const subBDelivered = new Promise<void>((resolve) => {
      subBResolve = resolve;
    });
    let subCFirstAt = 0;
    let subCLastAt = 0;
    let subCDeliveredCount = 0;
    let subCAllResolve!: () => void;
    const subCAllDelivered = new Promise<void>((resolve) => {
      subCAllResolve = resolve;
    });

    const receiver = Bun.serve({
      hostname: "127.0.0.1",
      port: 0,
      async fetch(req) {
        const path = new URL(req.url).pathname;
        await req.text();
        if (path === "/sub-a") {
          subAInFlight++;
          if (subAInFlight > subAMaxInFlight) subAMaxInFlight = subAInFlight;
          await subAGate;
          subAInFlight--;
          subACompleted++;
          return new Response("ok-a", { status: 200 });
        }
        if (path === "/sub-b") {
          subBDeliveredAt = performance.now();
          subBResolve();
          return new Response("ok-b", { status: 200 });
        }
        if (path === "/sub-c") {
          const ts = performance.now();
          if (subCFirstAt === 0) subCFirstAt = ts;
          subCLastAt = ts;
          subCDeliveredCount++;
          if (subCDeliveredCount === 120) subCAllResolve();
          return new Response("ok-c", { status: 200 });
        }
        return new Response("not found", { status: 404 });
      },
    });

    let stopLoop: (() => void) | undefined;
    try {
      const stores = createStores(db);
      const subA = await stores.webhooks.createSubscription({
        deliveryUrl: `${receiver.url.origin}/sub-a`,
        signingSecret: "secret-sub-a",
        events: ["message.received"],
      });
      const subB = await stores.webhooks.createSubscription({
        deliveryUrl: `${receiver.url.origin}/sub-b`,
        signingSecret: "secret-sub-b",
        events: ["message.received"],
      });
      const subC = await stores.webhooks.createSubscription({
        deliveryUrl: `${receiver.url.origin}/sub-c`,
        signingSecret: "secret-sub-c",
        events: ["message.received"],
      });

      // Verify direct Drizzle claimDueNotifications round-robin + maxPerSubscription + excludeSubscriptionIds
      const directSeedDue = new Date(Date.now() - 10_000);
      const seedIds: string[] = [];
      for (let i = 0; i < 4; i++) {
        seedIds.push(
          (
            await stores.webhooks.createNotification({
              webhookSubscriptionId: subA.id,
              event: "message.received",
              payload: { sub: "A", i },
              nextDeliveryAttemptAt: directSeedDue,
            })
          ).id,
        );
      }
      for (let i = 0; i < 3; i++) {
        seedIds.push(
          (
            await stores.webhooks.createNotification({
              webhookSubscriptionId: subB.id,
              event: "message.received",
              payload: { sub: "B", i },
              nextDeliveryAttemptAt: directSeedDue,
            })
          ).id,
        );
      }
      for (let i = 0; i < 3; i++) {
        seedIds.push(
          (
            await stores.webhooks.createNotification({
              webhookSubscriptionId: subC.id,
              event: "message.received",
              payload: { sub: "C", i },
              nextDeliveryAttemptAt: directSeedDue,
            })
          ).id,
        );
      }

      const fairClaim = await stores.webhooks.claimDueNotifications!(
        10,
        60_000,
        {
          maxPerSubscription: 2,
          excludeSubscriptionIds: [subA.id],
        },
      );
      expect(fairClaim).toHaveLength(4);
      expect(
        fairClaim.filter((n) => n.webhookSubscriptionId === subB.id),
      ).toHaveLength(2);
      expect(
        fairClaim.filter((n) => n.webhookSubscriptionId === subC.id),
      ).toHaveLength(2);
      expect(fairClaim[0]!.webhookSubscriptionId).not.toBe(
        fairClaim[1]!.webhookSubscriptionId,
      );
      expect(fairClaim[2]!.webhookSubscriptionId).not.toBe(
        fairClaim[3]!.webhookSubscriptionId,
      );

      // Mark seed notifications delivered so the live scheduler test starts with a clean slate.
      for (const id of seedIds) {
        await stores.webhooks.updateNotification(id, {
          deliveredAt: new Date(),
          nextDeliveryAttemptAt: null,
        });
      }

      // Queue 120 due rows for stalling Subscriber A FIRST.
      const dueTime = new Date(Date.now() - 2_000);
      for (let i = 0; i < 120; i++) {
        await stores.webhooks.createNotification({
          webhookSubscriptionId: subA.id,
          event: "message.received",
          payload: { event: "message.received", seq: i },
          nextDeliveryAttemptAt: dueTime,
        });
      }

      // Start scheduler with 400ms tick interval so Tick 1 claims Subscriber A first.
      stopLoop = startWebhookDelivery(stores.webhooks, 400);

      // Wait until Tick 1 has saturated Subscriber A's 4 concurrent slots.
      const stallDeadline = Date.now() + 3_000;
      while (subAInFlight < 4 && Date.now() < stallDeadline) {
        await Bun.sleep(15);
      }
      expect(subAInFlight).toBe(4);
      expect(subAMaxInFlight).toBe(4);
      expect(subACompleted).toBe(0);

      // Confirm Drizzle leased at most 8 rows of Subscriber A (leaving >= 112 due rows untouched, not 50 leased!).
      const unleasedA = await stores.webhooks.listDueNotifications(200);
      expect(unleasedA.filter((n) => n.webhookSubscriptionId === subA.id).length).toBe(
        112,
      );

      // 50ms later, Subscriber B receives 1 healthy message.received notification.
      await Bun.sleep(50);
      const subBQueuedAt = performance.now();
      const subBNotif = await stores.webhooks.createNotification({
        webhookSubscriptionId: subB.id,
        event: "message.received",
        payload: { event: "message.received", healthy: true },
        nextDeliveryAttemptAt: new Date(),
      });

      await subBDelivered;
      const subBLatencyMs = subBDeliveredAt - subBQueuedAt;
      // Delivered within 1 tick (~350-450ms) while Subscriber A is still completely stalled on its first 4 rows!
      expect(subBLatencyMs).toBeLessThan(800);
      expect(subACompleted).toBe(0);
      expect(subAInFlight).toBe(4);

      const dbWriteDeadline = Date.now() + 1_000;
      let subBDeliveredRow: WebhookNotification | undefined;
      while (Date.now() < dbWriteDeadline) {
        const subBRows = await stores.webhooks.listNotifications({
          webhookSubscriptionId: subB.id,
          limit: 10,
        });
        subBDeliveredRow = subBRows.data.find((n) => n.id === subBNotif.id);
        if (subBDeliveredRow?.deliveredAt instanceof Date) break;
        await Bun.sleep(10);
      }
      expect(subBDeliveredRow?.deliveredAt).toBeInstanceOf(Date);

      // Now queue 120 due rows for healthy Subscriber C while Subscriber A is STILL stalled on its 4 POSTs!
      // Restart with intervalMs = 1000ms: without 10ms fast refill, 120 rows at 8/tick would take 15,000ms (15 ticks).
      // With fast refill, all 120 rows drain in < 2,000ms total (< 800ms after first wave)!
      stopLoop();
      stopLoop = undefined;

      for (let i = 0; i < 120; i++) {
        await stores.webhooks.createNotification({
          webhookSubscriptionId: subC.id,
          event: "message.received",
          payload: { event: "message.received", batchSeq: i },
          nextDeliveryAttemptAt: new Date(Date.now() - 1_000),
        });
      }

      const subCStart = performance.now();
      stopLoop = startWebhookDelivery(stores.webhooks, 1_000);
      await subCAllDelivered;
      const subCTotalMs = performance.now() - subCStart;
      const subCDrainSpanMs = subCLastAt - subCFirstAt;

      expect(subCDeliveredCount).toBe(120);
      expect(subCTotalMs).toBeLessThan(2_000);
      expect(subCDrainSpanMs).toBeLessThan(1_000);
      // Subscriber A was STILL stalled the entire time!
      expect(subACompleted).toBe(0);

      const subCStatsDeadline = Date.now() + 2_000;
      while (Date.now() < subCStatsDeadline) {
        const subCAfter = await stores.webhooks.getSubscription(subC.id);
        if ((subCAfter?.successfulDeliveryCount ?? 0) >= 120) break;
        await Bun.sleep(15);
      }
      expect(
        (await stores.webhooks.getSubscription(subC.id))
          ?.successfulDeliveryCount,
      ).toBe(120);
    } finally {
      stopLoop?.();
      releaseSubA();
      const drainDeadline = Date.now() + 1_000;
      while (subAInFlight > 0 && Date.now() < drainDeadline) {
        await Bun.sleep(10);
      }
      await Bun.sleep(40);
      await receiver.stop(true);
      await pg.close();
    }
  },
  20_000,
);

test(
  "Fallback listDueNotifications path (without claimDueNotifications) also enforces per-subscriber cap, saturation skip, and fast refill",
  async () => {
    let releaseStall!: () => void;
    const stallGate = new Promise<void>((resolve) => {
      releaseStall = resolve;
    });
    let stalledInFlight = 0;
    let healthyCount = 0;
    let allHealthyResolve!: () => void;
    const allHealthyDone = new Promise<void>((resolve) => {
      allHealthyResolve = resolve;
    });

    const receiver = Bun.serve({
      hostname: "127.0.0.1",
      port: 0,
      async fetch(req) {
        const path = new URL(req.url).pathname;
        await req.text();
        if (path === "/stall") {
          stalledInFlight++;
          await stallGate;
          stalledInFlight--;
          return new Response("ok", { status: 200 });
        }
        healthyCount++;
        if (healthyCount === 40) allHealthyResolve();
        return new Response("ok", { status: 200 });
      },
    });

    const subStallId = crypto.randomUUID();
    const subFastId = crypto.randomUUID();
    const subs = new Map<string, WebhookSubscription>([
      [
        subStallId,
        {
          id: subStallId,
          isActive: true,
          events: ["message.received"],
          deliveryUrl: `${receiver.url.origin}/stall`,
          signingSecret: "s1",
          successfulDeliveryCount: 0,
          deliveryFailureCount: 0,
          deliveryAttemptCount: 0,
          lastDeliveryAttemptAt: null,
          lastDeliverySuccessAt: null,
          lastDeliveryFailureAt: null,
          createdAt: new Date(),
          updatedAt: new Date(),
        },
      ],
      [
        subFastId,
        {
          id: subFastId,
          isActive: true,
          events: ["message.received"],
          deliveryUrl: `${receiver.url.origin}/fast`,
          signingSecret: "s2",
          successfulDeliveryCount: 0,
          deliveryFailureCount: 0,
          deliveryAttemptCount: 0,
          lastDeliveryAttemptAt: null,
          lastDeliverySuccessAt: null,
          lastDeliveryFailureAt: null,
          createdAt: new Date(),
          updatedAt: new Date(),
        },
      ],
    ]);

    const notifs = new Map<string, WebhookNotification>();
    const baseMs = Date.now() - 5_000;
    for (let i = 0; i < 120; i++) {
      const id = crypto.randomUUID();
      notifs.set(id, {
        id,
        webhookSubscriptionId: subStallId,
        event: "message.received",
        payload: { i },
        smsId: null,
        deliveredAt: null,
        lastDeliveryAttemptAt: null,
        nextDeliveryAttemptAt: new Date(baseMs + i),
        deliveryAttemptCount: 0,
        deliveryAttemptAbortedAt: null,
        createdAt: new Date(baseMs + i),
        updatedAt: new Date(baseMs + i),
      });
    }
    for (let i = 0; i < 40; i++) {
      const id = crypto.randomUUID();
      notifs.set(id, {
        id,
        webhookSubscriptionId: subFastId,
        event: "message.received",
        payload: { fast: i },
        smsId: null,
        deliveredAt: null,
        lastDeliveryAttemptAt: null,
        nextDeliveryAttemptAt: new Date(baseMs + 1_000 + i),
        deliveryAttemptCount: 0,
        deliveryAttemptAbortedAt: null,
        createdAt: new Date(baseMs + 1_000 + i),
        updatedAt: new Date(baseMs + 1_000 + i),
      });
    }

    const fallbackStore: WebhookStore = {
      createSubscription: async () => {
        throw new Error("unused");
      },
      getSubscription: async (id) => subs.get(id) ?? null,
      listSubscriptions: async () => [...subs.values()],
      updateSubscription: async () => null,
      listActiveSubscriptionsForEvent: async () => [],
      incrementSubscriptionDeliveryStats: async () => {},
      createNotification: async (inp: NewWebhookNotification) => {
        throw new Error(`unused ${inp.event}`);
      },
      listNotifications: async () => ({
        meta: { page: 1, limit: 50, total: notifs.size, totalPages: 1 },
        data: [...notifs.values()],
      }),
      listDueNotifications: async (limit) =>
        [...notifs.values()]
          .filter(
            (n) =>
              n.deliveredAt == null &&
              n.deliveryAttemptAbortedAt == null &&
              n.nextDeliveryAttemptAt != null &&
              n.nextDeliveryAttemptAt.getTime() <= Date.now(),
          )
          .sort(
            (a, b) =>
              a.nextDeliveryAttemptAt!.getTime() -
              b.nextDeliveryAttemptAt!.getTime(),
          )
          .slice(0, limit),
      updateNotification: async (id, patch) => {
        const cur = notifs.get(id);
        if (cur && cur.deliveredAt == null && cur.deliveryAttemptAbortedAt == null) {
          Object.assign(cur, patch);
        }
      },
    };

    const t0 = performance.now();
    const stop = startWebhookDelivery(fallbackStore, 800);
    try {
      await allHealthyDone;
      expect(performance.now() - t0).toBeLessThan(1_600);
      expect(healthyCount).toBe(40);
      expect(stalledInFlight).toBe(4);
    } finally {
      stop();
      releaseStall();
      await receiver.stop(true);
    }
  },
  15_000,
);

test(
  "Expired sms.send and mms.send commands reconcile pending SMS rows to failed (COMMAND_EXPIRED), roll up SmsBatch, and enqueue message.failed idempotently",
  async () => {
    const { pg, db } = await createPgliteDb();
    const fcmSpy = spyOn(FcmClient.prototype, "sendEach").mockImplementation(
      async (msgs) => ({
        successCount: msgs.length,
        failureCount: 0,
        responses: msgs.map(() => ({ success: true, messageId: "fcm-wake" })),
      }),
    );

    const secret = "expiry-reconcile-secret";
    const stores = createStores(db);
    const state = createStateStore(db);
    const observedEvents: Array<{ event: string; smsId: string; errorCode: string | null }> = [];
    const gateway = createGateway({
      stores,
      state,
      serverSecret: secret,
      fcm: { projectId: "test-proj", clientEmail: "c", privateKey: "k" },
      onEvent: (event, sms) => {
        observedEvents.push({
          event,
          smsId: sms.id,
          errorCode: sms.errorCode ?? null,
        });
      },
    });

    const req = (
      path: string,
      method = "GET",
      body?: unknown,
      apiKey?: string,
    ) =>
      gateway.handle(
        new Request(`http://localhost${path}`, {
          method,
          headers: {
            "Content-Type": "application/json",
            ...(apiKey
              ? { "x-api-key": apiKey }
              : { "x-server-secret": secret }),
          },
          body: body === undefined ? undefined : JSON.stringify(body),
        }),
      );

    try {
      const regRes = await req("/devices", "POST", {
        enabled: true,
        fcmToken: "tok-expiry-device",
      });
      expect(regRes.status).toBe(201);
      const device = ((await regRes.json()) as { data: { id: string; apiKey: string } }).data;

      const subRes = await req("/webhooks", "POST", {
        deliveryUrl: "https://example.com/sms-expired-hook",
        signingSecret: "hook-secret-123",
        events: ["message.failed", "message.sent"],
      });
      expect(subRes.status).toBe(201);
      const sub = ((await subRes.json()) as { data: { id: string } }).data;

      // 1. Queue 2 SMS messages in one batch.
      const sendRes = await req(`/devices/${device.id}/send-sms`, "POST", {
        message: "otp code 123456",
        recipients: ["+15550101", "+15550102"],
      });
      expect(sendRes.status).toBe(200);
      const sent = (
        (await sendRes.json()) as {
          data: {
            smsBatchId: string;
            smsIds: [string, string];
            fcm: { responses: Array<{ messageId: string }> };
          };
        }
      ).data;
      expect(sent.smsIds).toHaveLength(2);
      const cmdIds = sent.fcm.responses.map((r) => r.messageId);

      // Before expiry: messages are pending, batch is pending, 0 failed webhooks.
      const beforeBatch = (
        (await (
          await req(`/devices/${device.id}/sms-batch/${sent.smsBatchId}`)
        ).json()) as any
      ).data;
      expect(beforeBatch.batch.status).toBe("pending");
      expect(beforeBatch.messages.every((m: any) => m.status === "pending")).toBe(
        true,
      );

      // Advance expiresAt into the past directly in StateStore (simulating direct DB aging while status === "pending").
      const expiredAtMs = Date.now() - 15_000;
      await state.transact(`device:${device.id}`, (s) => {
        for (const c of s.commands ?? []) {
          if (cmdIds.includes(c.id)) {
            c.expiresAt = expiredAtMs;
          }
        }
      });

      // Verify GET /devices/:id/messages immediately reconciles and reports failed + COMMAND_EXPIRED.
      const msgsRes = await req(`/devices/${device.id}/messages?type=sent`);
      expect(msgsRes.status).toBe(200);
      const msgsBody = ((await msgsRes.json()) as any).data;
      const batchMsgs = msgsBody.data.filter((m: any) =>
        sent.smsIds.includes(m.id),
      );
      expect(batchMsgs).toHaveLength(2);
      for (const m of batchMsgs) {
        expect(m.status).toBe("failed");
        expect(m.errorCode).toBe("COMMAND_EXPIRED");
        expect(m.errorMessage).toBe(
          "SMS command expired before device dispatch",
        );
        expect(new Date(m.failedAt).getTime()).toBe(expiredAtMs);
      }

      // Verify GET /devices/:id/sms-batch/:batchId reports rolled-up failed batch with failureCount: 2.
      const afterBatchRes = await req(
        `/devices/${device.id}/sms-batch/${sent.smsBatchId}`,
      );
      expect(afterBatchRes.status).toBe(200);
      const afterBatch = ((await afterBatchRes.json()) as any).data;
      expect(afterBatch.batch.status).toBe("failed");
      expect(afterBatch.batch.failureCount).toBe(2);
      expect(afterBatch.batch.successCount).toBe(0);
      expect(afterBatch.batch.completedAt).toBeTruthy();

      // Verify GET /devices/:id/commands returns [] and GET /devices/:id/commands/:cmdId returns expired without leaking internal flags.
      const pendingCmds = (
        (await (
          await req(`/devices/${device.id}/commands`, "GET", undefined, device.apiKey)
        ).json()) as any
      ).data;
      expect(pendingCmds).toEqual([]);

      for (const cmdId of cmdIds) {
        const cmdRecord = (
          (await (
            await req(`/devices/${device.id}/commands/${cmdId}`)
          ).json()) as any
        ).data;
        expect(cmdRecord.status).toBe("expired");
        expect("smsExpiredReconciled" in cmdRecord).toBe(false);
      }

      // Verify exactly 2 message.failed webhook notifications were queued and remain idempotent across 10 concurrent reads!
      await Promise.all([
        req(`/devices/${device.id}/messages`),
        req(`/devices/${device.id}/messages?type=sent`),
        req(`/devices/${device.id}/sms-batch/${sent.smsBatchId}`),
        req(`/devices/${device.id}/sms/${sent.smsIds[0]}`),
        req(`/devices/${device.id}/sms/${sent.smsIds[1]}`),
        req(`/devices/${device.id}/commands`, "GET", undefined, device.apiKey),
        req(`/devices/${device.id}/commands/${cmdIds[0]}`),
        req(`/devices/${device.id}/commands/${cmdIds[1]}`),
      ]);

      const failedNotifs = await stores.webhooks.listNotifications({
        webhookSubscriptionId: sub.id,
        event: "message.failed",
      });
      expect(failedNotifs.meta.total).toBe(2);
      expect(new Set(failedNotifs.data.map((n) => n.smsId))).toEqual(
        new Set(sent.smsIds),
      );
      expect(
        observedEvents.filter((e) => e.event === "message.failed"),
      ).toHaveLength(2);

      // 2. Partial batch: SMS 1 already reported "sent" by phone before command expiry; SMS 2 still "pending".
      // Calling GET /devices/:id/sms-batch/:batchId FIRST reconciles ONLY SMS 2 and never clobbers SMS 1!
      const partialSend = (
        (await (
          await req(`/devices/${device.id}/send-sms`, "POST", {
            message: "partial batch",
            recipients: ["+15550201", "+15550202"],
          })
        ).json()) as any
      ).data;
      const [sentSmsId, pendingSmsId] = partialSend.smsIds as [string, string];
      const partialCmdIds = partialSend.fcm.responses.map(
        (r: any) => r.messageId,
      );

      const reportSentRes = await req(
        `/devices/${device.id}/sms-status`,
        "PATCH",
        {
          smsId: sentSmsId,
          smsBatchId: partialSend.smsBatchId,
          status: "sent",
          sentAtInMillis: Date.now() - 5_000,
        },
        device.apiKey,
      );
      expect(reportSentRes.status).toBe(200);

      // Flip commands in StateStore to status: "expired" with past expiresAt (simulating prior expireStale without reconciliation).
      const secondExpiredAt = Date.now() - 2_000;
      await state.transact(`device:${device.id}`, (s) => {
        for (const c of s.commands ?? []) {
          if (partialCmdIds.includes(c.id)) {
            c.expiresAt = secondExpiredAt;
            c.status = "expired";
          }
        }
      });

      const partialBatchData = (
        (await (
          await req(`/devices/${device.id}/sms-batch/${partialSend.smsBatchId}`)
        ).json()) as any
      ).data;
      const mSent = partialBatchData.messages.find((m: any) => m.id === sentSmsId);
      const mExpired = partialBatchData.messages.find(
        (m: any) => m.id === pendingSmsId,
      );
      expect(mSent.status).toBe("sent");
      expect(mSent.errorCode).toBeNull();
      expect(mExpired.status).toBe("failed");
      expect(mExpired.errorCode).toBe("COMMAND_EXPIRED");
      expect(partialBatchData.batch.failureCount).toBe(1);
      expect(partialBatchData.batch.status).toBe("pending");

      // 3. MMS (mms.send) command expiry reconciled on GET /devices/:id/sms/:smsId!
      const mmsSend = (
        (await (
          await req(`/devices/${device.id}/send-sms`, "POST", {
            message: "",
            recipients: ["+15550301"],
            attachments: [
              {
                contentType: "image/png",
                name: "dot.png",
                data: Buffer.from([137, 80, 78, 71]).toString("base64"),
              },
            ],
          })
        ).json()) as any
      ).data;
      const mmsSmsId = mmsSend.smsIds[0] as string;
      const mmsCmdId = mmsSend.fcm.responses[0].messageId as string;

      await state.transact(`device:${device.id}`, (s) => {
        for (const c of s.commands ?? []) {
          if (c.id === mmsCmdId) {
            expect(c.type).toBe("mms.send");
            c.expiresAt = Date.now() - 3_000;
          }
        }
      });

      const mmsRow = (
        (await (await req(`/devices/${device.id}/sms/${mmsSmsId}`)).json()) as any
      ).data;
      expect(mmsRow.status).toBe("failed");
      expect(mmsRow.errorCode).toBe("COMMAND_EXPIRED");

      const mmsBatch = (
        (await (
          await req(`/devices/${device.id}/sms-batch/${mmsSend.smsBatchId}`)
        ).json()) as any
      ).data.batch;
      expect(mmsBatch.status).toBe("failed");
      expect(mmsBatch.failureCount).toBe(1);

      const allFailedNotifs = await stores.webhooks.listNotifications({
        webhookSubscriptionId: sub.id,
        event: "message.failed",
      });
      // 2 from batch 1 + 1 from partial batch + 1 from MMS = 4 total
      expect(allFailedNotifs.meta.total).toBe(4);

      // 4. Background 5s sweep timer reconciles expired sms.send autonomously with ZERO HTTP GET reads!
      const bgSend = (
        (await (
          await req(`/devices/${device.id}/send-sms`, "POST", {
            message: "background sweep check",
            recipients: ["+15550401"],
          })
        ).json()) as any
      ).data;
      const bgSmsId = bgSend.smsIds[0] as string;
      const bgCmdId = bgSend.fcm.responses[0].messageId as string;
      await state.transact(`device:${device.id}`, (s) => {
        for (const c of s.commands ?? []) {
          if (c.id === bgCmdId) {
            c.expiresAt = Date.now() - 1_000;
          }
        }
      });

      const sweepDeadline = Date.now() + 6_500;
      let bgRow = await stores.sms.getById(bgSmsId);
      while (bgRow?.status === "pending" && Date.now() < sweepDeadline) {
        await Bun.sleep(100);
        bgRow = await stores.sms.getById(bgSmsId);
      }
      expect(bgRow?.status).toBe("failed");
      expect(bgRow?.errorCode).toBe("COMMAND_EXPIRED");
      const bgBatch = await stores.sms.getBatchById(bgSend.smsBatchId);
      expect(bgBatch?.status).toBe("failed");
      expect(bgBatch?.failureCount).toBe(1);
    } finally {
      gateway.stop();
      fcmSpy.mockRestore();
      await pg.close();
    }
  },
  20_000,
);

test(
  "Pre-hello WebSocket connect race gates command push until ready is sent, including on reconnect",
  async () => {
    const { pg, db } = await createPgliteDb();
    const fcmSpy = spyOn(FcmClient.prototype, "sendEach").mockImplementation(
      async (msgs) => ({
        successCount: msgs.length,
        failureCount: 0,
        responses: msgs.map(() => ({ success: true, messageId: "fcm-wake" })),
      }),
    );

    const secret = "pre-hello-race-secret";
    const stores = createStores(db);
    const state = createStateStore(db);
    const gateway = createGateway({
      stores,
      state,
      serverSecret: secret,
      fcm: { projectId: "test-proj", clientEmail: "c", privateKey: "k" },
    });

    const req = (path: string, method = "GET", body?: unknown) =>
      gateway.handle(
        new Request(`http://localhost${path}`, {
          method,
          headers: {
            "Content-Type": "application/json",
            "x-server-secret": secret,
          },
          body: body === undefined ? undefined : JSON.stringify(body),
        }),
      );

    try {
      const regRes = await req("/devices", "POST", {
        enabled: true,
        fcmToken: "tok-pre-hello-device",
      });
      expect(regRes.status).toBe(201);
      const device = (
        (await regRes.json()) as { data: { id: string; apiKey: string } }
      ).data;

      // 1. Open /devices/:id/socket (`open(peer)` called, `hello` NOT sent yet).
      const frames1: any[] = [];
      let resolveTwoFrames1!: () => void;
      const twoFrames1 = new Promise<void>((resolve) => {
        resolveTwoFrames1 = resolve;
      });
      const peer1: SocketPeer = {
        send(data) {
          frames1.push(
            JSON.parse(
              typeof data === "string"
                ? data
                : Buffer.from(data).toString("utf8"),
            ),
          );
          if (frames1.length >= 2) resolveTwoFrames1();
        },
        close() {},
      };

      const sock1 = gateway.accept(
        new Request(`http://localhost/devices/${device.id}/socket`, {
          method: "GET",
          headers: { upgrade: "websocket", "x-api-key": device.apiKey },
        }),
      )!;
      expect(await sock1.authorize()).toBeUndefined();
      sock1.open(peer1);
      await Bun.sleep(20);

      // Device is NOT online until hello -> ready completes.
      const capsBeforeHello = (
        (await (
          await req(`/devices/${device.id}/capabilities`)
        ).json()) as any
      ).data;
      expect(capsBeforeHello.online).toBe(false);

      // Queue SMS while socket is open but hello has NOT been sent: 0 command frames pushed!
      const sendRes1 = await gateway.sender.sendSMS({
        deviceId: device.id,
        message: "queued before hello",
        recipients: ["+15550901"],
      });
      expect(sendRes1.smsIds).toHaveLength(1);
      await Bun.sleep(20);
      expect(frames1).toHaveLength(0);
      expect(fcmSpy).toHaveBeenCalledTimes(1);

      // Now send hello -> ready MUST arrive FIRST, followed immediately by command!
      sock1.message(
        JSON.stringify({ kind: "hello", capabilities: ["sms"], health: {} }),
      );
      await twoFrames1;
      expect(frames1).toHaveLength(2);
      expect(frames1[0].kind).toBe("ready");
      expect(frames1[1].kind).toBe("command");
      const decoded1 = JSON.parse(
        Buffer.from(frames1[1].payload, "base64url").toString("utf8"),
      );
      expect(decoded1.params.smsId).toBe(sendRes1.smsIds[0]);

      const capsAfterHello = (
        (await (
          await req(`/devices/${device.id}/capabilities`)
        ).json()) as any
      ).data;
      expect(capsAfterHello.online).toBe(true);

      // Complete command 1 so queue is clean for reconnect check.
      await gateway.control.complete(device.id, {
        commandId: decoded1.id,
        status: "succeeded",
      });

      // 2. Reconnect with a fresh socket (even though lastSeenAt is recent!):
      // commands queued before the new socket's hello MUST wait for ready on the new socket!
      const frames2: any[] = [];
      let resolveTwoFrames2!: () => void;
      const twoFrames2 = new Promise<void>((resolve) => {
        resolveTwoFrames2 = resolve;
      });
      const peer2: SocketPeer = {
        send(data) {
          frames2.push(
            JSON.parse(
              typeof data === "string"
                ? data
                : Buffer.from(data).toString("utf8"),
            ),
          );
          if (frames2.length >= 2) resolveTwoFrames2();
        },
        close() {},
      };
      const sock2 = gateway.accept(
        new Request(`http://localhost/devices/${device.id}/socket`, {
          method: "GET",
          headers: { upgrade: "websocket", "x-api-key": device.apiKey },
        }),
      )!;
      expect(await sock2.authorize()).toBeUndefined();
      sock2.open(peer2);
      await Bun.sleep(20);

      const capsReconnectPreHello = (
        (await (
          await req(`/devices/${device.id}/capabilities`)
        ).json()) as any
      ).data;
      expect(capsReconnectPreHello.online).toBe(false);

      const sendRes2 = await gateway.sender.sendSMS({
        deviceId: device.id,
        message: "queued during reconnect pre-hello",
        recipients: ["+15550902"],
      });
      await Bun.sleep(20);
      expect(frames2).toHaveLength(0);

      sock2.message(
        JSON.stringify({ kind: "hello", capabilities: ["sms"], health: {} }),
      );
      await twoFrames2;
      expect(frames2[0].kind).toBe("ready");
      expect(frames2[1].kind).toBe("command");
      const decoded2 = JSON.parse(
        Buffer.from(frames2[1].payload, "base64url").toString("utf8"),
      );
      expect(decoded2.params.smsId).toBe(sendRes2.smsIds[0]);
    } finally {
      gateway.stop();
      fcmSpy.mockRestore();
      await pg.close();
    }
  },
  15_000,
);

test(
  "sms.send & mms.send failed results immediately reconcile pending Sms to COMMAND_FAILED, and indeterminate results wait until expiresAt for COMMAND_INDETERMINATE",
  async () => {
    const { pg, db } = await createPgliteDb();
    const fcmSpy = spyOn(FcmClient.prototype, "sendEach").mockImplementation(
      async (msgs) => ({
        successCount: msgs.length,
        failureCount: 0,
        responses: msgs.map(() => ({ success: true, messageId: "fcm-wake" })),
      }),
    );

    const secret = "cmd-result-reconcile-secret";
    const stores = createStores(db);
    const state = createStateStore(db);
    const observedEvents: Array<{
      event: string;
      smsId: string;
      errorCode: string | null;
      errorMessage: string | null;
    }> = [];
    const gateway = createGateway({
      stores,
      state,
      serverSecret: secret,
      fcm: { projectId: "test-proj", clientEmail: "c", privateKey: "k" },
      onEvent: (event, sms) => {
        observedEvents.push({
          event,
          smsId: sms.id,
          errorCode: sms.errorCode ?? null,
          errorMessage: sms.errorMessage ?? null,
        });
      },
    });

    const req = (
      path: string,
      method = "GET",
      body?: unknown,
      apiKey?: string,
    ) =>
      gateway.handle(
        new Request(`http://localhost${path}`, {
          method,
          headers: {
            "Content-Type": "application/json",
            ...(apiKey
              ? { "x-api-key": apiKey }
              : { "x-server-secret": secret }),
          },
          body: body === undefined ? undefined : JSON.stringify(body),
        }),
      );

    try {
      const regRes = await req("/devices", "POST", {
        enabled: true,
        fcmToken: "tok-result-device",
      });
      expect(regRes.status).toBe(201);
      const device = (
        (await regRes.json()) as { data: { id: string; apiKey: string } }
      ).data;

      const subRes = await req("/webhooks", "POST", {
        deliveryUrl: "https://example.com/result-reconcile-hook",
        signingSecret: "hook-secret-456",
        events: ["message.failed", "message.sent", "message.delivered"],
      });
      expect(subRes.status).toBe(201);
      const sub = ((await subRes.json()) as { data: { id: string } }).data;

      // 1. sms.send completed via HTTP POST /devices/:id/results with status: "failed"
      const smsSend = (
        (await (
          await req(`/devices/${device.id}/send-sms`, "POST", {
            message: "fail via http result",
            recipients: ["+15551001"],
          })
        ).json()) as any
      ).data;
      const smsId1 = smsSend.smsIds[0] as string;
      const cmdId1 = smsSend.fcm.responses[0].messageId as string;

      const failHttpRes = await req(
        `/devices/${device.id}/results`,
        "POST",
        {
          commandId: cmdId1,
          status: "failed",
          error: "Capability is not available or granted",
        },
        device.apiKey,
      );
      expect(failHttpRes.status).toBe(200);

      const smsRow1 = (
        (await (await req(`/devices/${device.id}/sms/${smsId1}`)).json()) as any
      ).data;
      expect(smsRow1.status).toBe("failed");
      expect(smsRow1.errorCode).toBe("COMMAND_FAILED");
      expect(smsRow1.errorMessage).toBe(
        "Capability is not available or granted",
      );
      expect(smsRow1.failedAt).toBeTruthy();

      const batch1 = (
        (await (
          await req(`/devices/${device.id}/sms-batch/${smsSend.smsBatchId}`)
        ).json()) as any
      ).data.batch;
      expect(batch1.status).toBe("failed");
      expect(batch1.failureCount).toBe(1);

      const cmdRec1 = (
        (await (
          await req(`/devices/${device.id}/commands/${cmdId1}`)
        ).json()) as any
      ).data;
      expect(cmdRec1.status).toBe("failed");
      expect("smsExpiredReconciled" in cmdRec1).toBe(false);

      // 2. mms.send completed via WebSocket `{kind:"result"}` with status: "failed"
      const mmsSend = (
        (await (
          await req(`/devices/${device.id}/send-sms`, "POST", {
            message: "",
            recipients: ["+15551002"],
            attachments: [
              {
                contentType: "image/png",
                name: "mms.png",
                data: Buffer.from([137, 80, 78, 71]).toString("base64"),
              },
            ],
          })
        ).json()) as any
      ).data;
      const mmsSmsId = mmsSend.smsIds[0] as string;
      const mmsCmdId = mmsSend.fcm.responses[0].messageId as string;

      let ackResolve!: () => void;
      const ackPromise = new Promise<void>((resolve) => {
        ackResolve = resolve;
      });
      const sock = gateway.accept(
        new Request(`http://localhost/devices/${device.id}/socket`, {
          method: "GET",
          headers: { upgrade: "websocket", "x-api-key": device.apiKey },
        }),
      )!;
      expect(await sock.authorize()).toBeUndefined();
      sock.open({
        send(data) {
          const parsed = JSON.parse(
            typeof data === "string"
              ? data
              : Buffer.from(data).toString("utf8"),
          );
          if (parsed.kind === "result.ack" && parsed.commandId === mmsCmdId) {
            ackResolve();
          }
        },
        close() {},
      });
      sock.message(
        JSON.stringify({
          kind: "result",
          commandId: mmsCmdId,
          status: "failed",
          error: "Unknown SMS command",
        }),
      );
      await ackPromise;

      const mmsRow = (
        (await (
          await req(`/devices/${device.id}/sms/${mmsSmsId}`)
        ).json()) as any
      ).data;
      expect(mmsRow.status).toBe("failed");
      expect(mmsRow.errorCode).toBe("COMMAND_FAILED");
      expect(mmsRow.errorMessage).toBe("Unknown SMS command");
      const mmsBatch = (
        (await (
          await req(`/devices/${device.id}/sms-batch/${mmsSend.smsBatchId}`)
        ).json()) as any
      ).data.batch;
      expect(mmsBatch.status).toBe("failed");
      expect(mmsBatch.failureCount).toBe(1);
      sock.close();

      // 3. An already-`sent` Sms stays `sent` when sms.send completes with status: "failed"!
      const alreadySentSend = (
        (await (
          await req(`/devices/${device.id}/send-sms`, "POST", {
            message: "already sent before failed result",
            recipients: ["+15551003"],
          })
        ).json()) as any
      ).data;
      const sentSmsId = alreadySentSend.smsIds[0] as string;
      const sentCmdId = alreadySentSend.fcm.responses[0].messageId as string;

      expect(
        (
          await req(
            `/devices/${device.id}/sms-status`,
            "PATCH",
            {
              smsId: sentSmsId,
              smsBatchId: alreadySentSend.smsBatchId,
              status: "sent",
              sentAtInMillis: Date.now() - 1_000,
            },
            device.apiKey,
          )
        ).status,
      ).toBe(200);

      await gateway.control.complete(device.id, {
        commandId: sentCmdId,
        status: "failed",
        error: "Late spurious failure",
      });

      const stayedSentRow = (
        (await (
          await req(`/devices/${device.id}/sms/${sentSmsId}`)
        ).json()) as any
      ).data;
      expect(stayedSentRow.status).toBe("sent");
      expect(stayedSentRow.errorCode).toBeNull();
      expect(stayedSentRow.failedAt).toBeNull();

      // Verify failed webhooks so far: exactly 2 (smsId1 + mmsSmsId; NOT sentSmsId).
      const failedSoFar = await stores.webhooks.listNotifications({
        webhookSubscriptionId: sub.id,
        event: "message.failed",
      });
      expect(failedSoFar.meta.total).toBe(2);
      expect(new Set(failedSoFar.data.map((n) => n.smsId))).toEqual(
        new Set([smsId1, mmsSmsId]),
      );

      // 4. sms.send completed with status: "indeterminate" + carrier delivers BEFORE expiresAt -> delivered!
      const indetDeliveredSend = (
        (await (
          await req(`/devices/${device.id}/send-sms`, "POST", {
            message: "indeterminate then delivered",
            recipients: ["+15551004"],
          })
        ).json()) as any
      ).data;
      const indetDelivSmsId = indetDeliveredSend.smsIds[0] as string;
      const indetDelivCmdId =
        indetDeliveredSend.fcm.responses[0].messageId as string;

      expect(
        (
          await req(
            `/devices/${device.id}/results`,
            "POST",
            {
              commandId: indetDelivCmdId,
              status: "indeterminate",
              error: "Process restarted after dispatch claim",
            },
            device.apiKey,
          )
        ).status,
      ).toBe(200);

      // Immediately after indeterminate (before expiresAt): Sms MUST stay pending!
      const stillPendingRow = (
        (await (
          await req(`/devices/${device.id}/sms/${indetDelivSmsId}`)
        ).json()) as any
      ).data;
      expect(stillPendingRow.status).toBe("pending");
      expect(stillPendingRow.errorCode).toBeNull();

      // Carrier PATCH /sms-status delivered arrives before expiresAt and succeeds!
      expect(
        (
          await req(
            `/devices/${device.id}/sms-status`,
            "PATCH",
            {
              smsId: indetDelivSmsId,
              smsBatchId: indetDeliveredSend.smsBatchId,
              status: "delivered",
              deliveredAtInMillis: Date.now(),
            },
            device.apiKey,
          )
        ).status,
      ).toBe(200);

      const deliveredAfterIndet = (
        (await (
          await req(`/devices/${device.id}/sms/${indetDelivSmsId}`)
        ).json()) as any
      ).data;
      expect(deliveredAfterIndet.status).toBe("delivered");
      const deliveredBatch = (
        (await (
          await req(
            `/devices/${device.id}/sms-batch/${indetDeliveredSend.smsBatchId}`,
          )
        ).json()) as any
      ).data.batch;
      expect(deliveredBatch.status).toBe("completed");
      expect(deliveredBatch.successCount).toBe(1);

      // 5. sms.send completed with status: "indeterminate" and NO sms-status arrives by expiresAt ->
      // transitions to failed (COMMAND_INDETERMINATE) + batch rollup + message.failed while CommandRecord.status stays "indeterminate"!
      const indetExpiredSend = (
        (await (
          await req(`/devices/${device.id}/send-sms`, "POST", {
            message: "indeterminate then expired",
            recipients: ["+15551005"],
          })
        ).json()) as any
      ).data;
      const indetExpSmsId = indetExpiredSend.smsIds[0] as string;
      const indetExpCmdId =
        indetExpiredSend.fcm.responses[0].messageId as string;

      expect(
        (
          await req(
            `/devices/${device.id}/results`,
            "POST",
            {
              commandId: indetExpCmdId,
              status: "indeterminate",
              error: "Crashed during SmsManager dispatch",
            },
            device.apiKey,
          )
        ).status,
      ).toBe(200);

      // Still pending before expiresAt!
      expect(
        (
          (await (
            await req(`/devices/${device.id}/sms/${indetExpSmsId}`)
          ).json()) as any
        ).data.status,
      ).toBe("pending");

      // Advance expiresAt into the past.
      const indetExpiredAtMs = Date.now() - 5_000;
      await state.transact(`device:${device.id}`, (s) => {
        for (const c of s.commands ?? []) {
          if (c.id === indetExpCmdId) {
            c.expiresAt = indetExpiredAtMs;
          }
        }
      });

      const reconciledIndetSms = (
        (await (
          await req(`/devices/${device.id}/sms/${indetExpSmsId}`)
        ).json()) as any
      ).data;
      expect(reconciledIndetSms.status).toBe("failed");
      expect(reconciledIndetSms.errorCode).toBe("COMMAND_INDETERMINATE");
      expect(reconciledIndetSms.errorMessage).toBe(
        "Crashed during SmsManager dispatch",
      );
      expect(new Date(reconciledIndetSms.failedAt).getTime()).toBe(
        indetExpiredAtMs,
      );

      const reconciledIndetBatch = (
        (await (
          await req(
            `/devices/${device.id}/sms-batch/${indetExpiredSend.smsBatchId}`,
          )
        ).json()) as any
      ).data.batch;
      expect(reconciledIndetBatch.status).toBe("failed");
      expect(reconciledIndetBatch.failureCount).toBe(1);

      // CommandRecord.status MUST stay "indeterminate" (never overwritten to "expired")!
      const indetCmdRecord = (
        (await (
          await req(`/devices/${device.id}/commands/${indetExpCmdId}`)
        ).json()) as any
      ).data;
      expect(indetCmdRecord.status).toBe("indeterminate");
      expect("smsExpiredReconciled" in indetCmdRecord).toBe(false);

      // And cmdId1 ("failed") ALSO kept status === "failed" even if its expiresAt passes!
      await state.transact(`device:${device.id}`, (s) => {
        for (const c of s.commands ?? []) {
          if (c.id === cmdId1) c.expiresAt = Date.now() - 10_000;
        }
      });
      await req(`/devices/${device.id}/messages?type=sent`);
      const failedCmdAfterExpiry = (
        (await (
          await req(`/devices/${device.id}/commands/${cmdId1}`)
        ).json()) as any
      ).data;
      expect(failedCmdAfterExpiry.status).toBe("failed");

      const finalFailedNotifs = await stores.webhooks.listNotifications({
        webhookSubscriptionId: sub.id,
        event: "message.failed",
      });
      expect(finalFailedNotifs.meta.total).toBe(3);
      expect(new Set(finalFailedNotifs.data.map((n) => n.smsId))).toEqual(
        new Set([smsId1, mmsSmsId, indetExpSmsId]),
      );
      expect(
        observedEvents.filter((e) => e.event === "message.failed"),
      ).toHaveLength(3);
    } finally {
      gateway.stop();
      fcmSpy.mockRestore();
      await pg.close();
    }
  },
  20_000,
);

test(
  "2 simultaneously hanging webhook subscribers (60 due rows each, 10s stall) never starve a healthy subscriber draining 40 due rows in < 2s",
  async () => {
    const { pg, db } = await createPgliteDb();
    let releaseStall!: () => void;
    const stallGate = new Promise<void>((resolve) => {
      releaseStall = resolve;
    });
    let stall1InFlight = 0;
    let stall2InFlight = 0;
    let stallCompleted = 0;
    let healthyDelivered = 0;
    let resolveHealthyDone!: () => void;
    const healthyDone = new Promise<void>((resolve) => {
      resolveHealthyDone = resolve;
    });

    const receiver = Bun.serve({
      hostname: "127.0.0.1",
      port: 0,
      async fetch(req) {
        const path = new URL(req.url).pathname;
        await req.text();
        if (path === "/hang-1") {
          stall1InFlight++;
          await Promise.race([stallGate, Bun.sleep(10_000)]);
          stall1InFlight--;
          stallCompleted++;
          return new Response("hang-1", { status: 200 });
        }
        if (path === "/hang-2") {
          stall2InFlight++;
          await Promise.race([stallGate, Bun.sleep(10_000)]);
          stall2InFlight--;
          stallCompleted++;
          return new Response("hang-2", { status: 200 });
        }
        if (path === "/healthy") {
          healthyDelivered++;
          if (healthyDelivered === 40) resolveHealthyDone();
          return new Response("ok", { status: 200 });
        }
        return new Response("not found", { status: 404 });
      },
    });

    let stopLoop: (() => void) | undefined;
    try {
      const stores = createStores(db);
      const subHang1 = await stores.webhooks.createSubscription({
        deliveryUrl: `${receiver.url.origin}/hang-1`,
        signingSecret: "hang-secret-1",
        events: ["message.received"],
      });
      const subHang2 = await stores.webhooks.createSubscription({
        deliveryUrl: `${receiver.url.origin}/hang-2`,
        signingSecret: "hang-secret-2",
        events: ["message.received"],
      });
      const subHealthy = await stores.webhooks.createSubscription({
        deliveryUrl: `${receiver.url.origin}/healthy`,
        signingSecret: "healthy-secret",
        events: ["message.received"],
      });

      const baseDue = Date.now() - 5_000;
      for (let i = 0; i < 60; i++) {
        await stores.webhooks.createNotification({
          webhookSubscriptionId: subHang1.id,
          event: "message.received",
          payload: { sub: "hang-1", seq: i },
          nextDeliveryAttemptAt: new Date(baseDue + i),
        });
        await stores.webhooks.createNotification({
          webhookSubscriptionId: subHang2.id,
          event: "message.received",
          payload: { sub: "hang-2", seq: i },
          nextDeliveryAttemptAt: new Date(baseDue + i),
        });
      }
      for (let i = 0; i < 40; i++) {
        await stores.webhooks.createNotification({
          webhookSubscriptionId: subHealthy.id,
          event: "message.received",
          payload: { sub: "healthy", seq: i },
          nextDeliveryAttemptAt: new Date(baseDue + 500 + i),
        });
      }

      const t0 = performance.now();
      // Start with 100ms initial poll; fast 10ms refill drains all 40 healthy rows while both hanging subs hold 4 slots each!
      stopLoop = startWebhookDelivery(stores.webhooks, 100);
      await healthyDone;
      const elapsedMs = performance.now() - t0;

      expect(healthyDelivered).toBe(40);
      expect(elapsedMs).toBeLessThan(2_000);
      expect(stall1InFlight).toBe(4);
      expect(stall2InFlight).toBe(4);
      expect(stallCompleted).toBe(0);

      const statsDeadline = Date.now() + 1_500;
      while (Date.now() < statsDeadline) {
        const subAfter = await stores.webhooks.getSubscription(subHealthy.id);
        if ((subAfter?.successfulDeliveryCount ?? 0) >= 40) break;
        await Bun.sleep(15);
      }
      expect(
        (await stores.webhooks.getSubscription(subHealthy.id))
          ?.successfulDeliveryCount,
      ).toBe(40);
    } finally {
      stopLoop?.();
      releaseStall();
      const drainDeadline = Date.now() + 1_000;
      while ((stall1InFlight > 0 || stall2InFlight > 0) && Date.now() < drainDeadline) {
        await Bun.sleep(10);
      }
      await Bun.sleep(30);
      await receiver.stop(true);
      await pg.close();
    }
  },
  20_000,
);
