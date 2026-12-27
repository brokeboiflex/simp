import { expect, spyOn, test } from "bun:test";
import { readFileSync } from "node:fs";
import { PGlite } from "@electric-sql/pglite";
import { drizzle } from "drizzle-orm/pglite";
import { sql } from "drizzle-orm";
import { createStateStore, createStores } from "../adapters/drizzle";
import { sms as smsTable, smsBatches as smsBatchesTable } from "../adapters/drizzle/schema";
import {
  createGateway,
  createSender,
  FcmClient,
  hasActiveSmsDispatch,
  isSmsDispatchInFlight,
  type Sms,
  type SmsStore,
  type SocketPeer,
  type StateStore,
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
  "250 orphaned pending SENT SMS rows (without commands) reconcile to DISPATCH_INTERRUPTED in one sweep while 20 older command-backed pending rows stay pending",
  async () => {
    const { pg, db } = await createPgliteDb();
    const fcmSpy = spyOn(FcmClient.prototype, "sendEach").mockImplementation(
      async (msgs) => ({
        successCount: msgs.length,
        failureCount: 0,
        responses: msgs.map(() => ({ success: true, messageId: "fcm-wake" })),
      }),
    );

    const secret = "interrupted-send-secret";
    const stores = createStores(db);
    const state = createStateStore(db);
    const observedFailed: Array<{ smsId: string; errorCode: string | null }> = [];
    const gateway = createGateway({
      stores,
      state,
      serverSecret: secret,
      fcm: { projectId: "test-proj", clientEmail: "c", privateKey: "k" },
      onEvent: (event, sms) => {
        if (event === "message.failed") {
          observedFailed.push({ smsId: sms.id, errorCode: sms.errorCode ?? null });
        }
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
        fcmToken: "tok-orphan-recovery",
      });
      expect(regRes.status).toBe(201);
      const device = (
        (await regRes.json()) as { data: { id: string; apiKey: string } }
      ).data;

      const subRes = await req("/webhooks", "POST", {
        deliveryUrl: "https://example.com/orphan-hook",
        signingSecret: "orphan-hook-secret",
        events: ["message.failed", "message.delivered"],
      });
      expect(subRes.status).toBe(201);
      const sub = ((await subRes.json()) as { data: { id: string } }).data;

      // 1. Queue 20 valid command-backed SMS messages FIRST (oldest rows in DB!).
      const validRecipients = Array.from(
        { length: 20 },
        (_, i) => `+1555100${String(i).padStart(4, "0")}`,
      );
      const validSendRes = await req(`/devices/${device.id}/send-sms`, "POST", {
        message: "valid command-backed message",
        recipients: validRecipients,
      });
      expect(validSendRes.status).toBe(200);
      const validSent = (
        (await validSendRes.json()) as {
          data: {
            smsBatchId: string;
            smsIds: string[];
            fcm: { responses: Array<{ messageId: string }> };
          };
        }
      ).data;
      expect(validSent.smsIds).toHaveLength(20);

      // Age the 20 command-backed rows 15s into the past so listStalePendingSent returns them BEFORE orphans!
      const fifteenSecAgo = new Date(Date.now() - 15_000);
      await db
        .update(smsTable)
        .set({ requestedAt: fifteenSecAgo, createdAt: fifteenSecAgo })
        .where(sql`${smsTable.smsBatchId} = ${validSent.smsBatchId}::uuid`);

      // 2. Simulate SIGKILL / server crash right after atomic SMS persistence of 250 messages (0 commands queued).
      const tenSecAgo = new Date(Date.now() - 10_000);
      const orphanCreated = await stores.sms.createBatchWithMessages!(
        {
          deviceId: device.id,
          message: "interrupted 250-msg campaign",
          recipientCount: 250,
          recipientPreview: "+15552000000 (+249)",
        },
        Array.from({ length: 250 }, (_, i) => ({
          deviceId: device.id,
          message: `interrupted msg #${i}`,
          type: "SENT" as const,
          recipient: `+1555200${String(i).padStart(4, "0")}`,
          status: "pending",
          requestedAt: tenSecAgo,
        })),
      );
      expect(orphanCreated.messages).toHaveLength(250);
      await db
        .update(smsTable)
        .set({ createdAt: tenSecAgo })
        .where(sql`${smsTable.smsBatchId} = ${orphanCreated.batch.id}::uuid`);

      // 3. Also insert 1 brand-new orphan inside the 2s grace window and 1 RECEIVED SMS; neither may be touched.
      const freshOrphan = await stores.sms.create({
        deviceId: device.id,
        message: "inside grace window",
        type: "SENT",
        recipient: "+15559990001",
        status: "pending",
        requestedAt: new Date(Date.now() + 30_000),
      });
      const inboundRes = await req(
        `/devices/${device.id}/receive-sms`,
        "POST",
        {
          sender: "+15558880001",
          message: "inbound sms",
          receivedAtInMillis: Date.now() - 20_000,
        },
        device.apiKey,
      );
      expect(inboundRes.status).toBe(200);
      const inboundSms = ((await inboundRes.json()) as { data: { id: string } }).data;

      // 4. Single GET /devices/:id/sms-batch/:orphanBatchId triggers reconcileExpiredSms and drains all 250 orphans!
      const orphanBatchRes = await req(
        `/devices/${device.id}/sms-batch/${orphanCreated.batch.id}`,
      );
      expect(orphanBatchRes.status).toBe(200);
      const orphanBatchData = ((await orphanBatchRes.json()) as any).data;

      expect(orphanBatchData.batch.status).toBe("failed");
      expect(orphanBatchData.batch.failureCount).toBe(250);
      expect(orphanBatchData.batch.successCount).toBe(0);
      expect(orphanBatchData.batch.completedAt).toBeTruthy();
      expect(orphanBatchData.messages).toHaveLength(250);
      for (const m of orphanBatchData.messages) {
        expect(m.status).toBe("failed");
        expect(m.errorCode).toBe("DISPATCH_INTERRUPTED");
        expect(m.errorMessage).toBe(
          "SMS dispatch was interrupted before command queueing completed",
        );
        expect(m.failedAt).toBeTruthy();
      }

      // 5. All 20 older command-backed SMS rows MUST still be `pending`!
      const validBatchRes = await req(
        `/devices/${device.id}/sms-batch/${validSent.smsBatchId}`,
      );
      expect(validBatchRes.status).toBe(200);
      const validBatchData = ((await validBatchRes.json()) as any).data;
      expect(validBatchData.batch.status).toBe("pending");
      expect(validBatchData.batch.failureCount).toBe(0);
      expect(
        validBatchData.messages.every(
          (m: any) => m.status === "pending" && m.errorCode === null,
        ),
      ).toBe(true);

      // Fresh row inside grace window & inbound RECEIVED row remain untouched.
      expect((await stores.sms.getById(freshOrphan.id))?.status).toBe("pending");
      expect((await stores.sms.getById(inboundSms.id))?.status).toBe("received");

      // 6. Verify 250 message.failed webhooks enqueued idempotently even after repeated reads.
      await req(`/devices/${device.id}/messages?type=sent`);
      await req(`/devices/${device.id}/sms-batch/${orphanCreated.batch.id}`);
      const failedNotifs = await stores.webhooks.listNotifications({
        webhookSubscriptionId: sub.id,
        event: "message.failed",
        limit: 1,
      });
      expect(failedNotifs.meta.total).toBe(250);
      expect(observedFailed).toHaveLength(250);
      expect(
        observedFailed.every((e) => e.errorCode === "DISPATCH_INTERRUPTED"),
      ).toBe(true);

      // 7. Verify the 20 command-backed rows still settle normally via carrier delivery and COMMAND_EXPIRED.
      const firstValidId = validSent.smsIds[0]!;
      const deliverRes = await req(
        `/devices/${device.id}/sms-status`,
        "PATCH",
        {
          smsId: firstValidId,
          smsBatchId: validSent.smsBatchId,
          status: "delivered",
          deliveredAtInMillis: Date.now(),
        },
        device.apiKey,
      );
      expect(deliverRes.status).toBe(200);

      const expiredAtMs = Date.now() - 5_000;
      await state.transact(`device:${device.id}`, (s) => {
        for (const c of s.commands ?? []) {
          c.expiresAt = expiredAtMs;
        }
      });
      const settledValidBatch = (
        (await (
          await req(`/devices/${device.id}/sms-batch/${validSent.smsBatchId}`)
        ).json()) as any
      ).data;
      expect(settledValidBatch.batch.status).toBe("completed");
      expect(settledValidBatch.batch.successCount).toBe(1);
      expect(settledValidBatch.batch.failureCount).toBe(19);
      for (const m of settledValidBatch.messages) {
        if (m.id === firstValidId) {
          expect(m.status).toBe("delivered");
        } else {
          expect(m.status).toBe("failed");
          expect(m.errorCode).toBe("COMMAND_EXPIRED");
        }
      }

      // 8. WebSocket `hello` also triggers orphan reconciliation autonomously without HTTP GETs!
      const helloOrphan = await stores.sms.create({
        deviceId: device.id,
        message: "reconciled on ws hello",
        type: "SENT",
        recipient: "+15557770001",
        status: "pending",
        requestedAt: new Date(Date.now() - 5_000),
      });
      const sock = gateway.accept(
        new Request(`http://localhost/devices/${device.id}/socket`, {
          method: "GET",
          headers: { upgrade: "websocket", "x-api-key": device.apiKey },
        }),
      )!;
      expect(await sock.authorize()).toBeUndefined();
      const peer: SocketPeer = { send() {}, close() {} };
      sock.open(peer);
      sock.message(
        JSON.stringify({ kind: "hello", capabilities: ["sms"], health: {} }),
      );
      const wsDeadline = Date.now() + 2_000;
      while (
        (await stores.sms.getById(helloOrphan.id))?.status === "pending" &&
        Date.now() < wsDeadline
      ) {
        await Bun.sleep(20);
      }
      const afterHello = await stores.sms.getById(helloOrphan.id);
      expect(afterHello?.status).toBe("failed");
      expect(afterHello?.errorCode).toBe("DISPATCH_INTERRUPTED");
      sock.close();
    } finally {
      gateway.stop();
      fcmSpy.mockRestore();
      await pg.close();
    }
  },
  25_000,
);

test(
  "500-message bulk send commits all commands in 1 StateStore transaction and dispatchedSmsIds protects evicted succeeded commands from false DISPATCH_INTERRUPTED",
  async () => {
    const { pg, db } = await createPgliteDb();
    const fcmSpy = spyOn(FcmClient.prototype, "sendEach").mockImplementation(
      async (msgs) => ({
        successCount: msgs.length,
        failureCount: 0,
        responses: msgs.map(() => ({ success: true, messageId: "fcm-wake" })),
      }),
    );

    const secret = "bulk-500-ledger-secret";
    const stores = createStores(db);
    const rawState = createStateStore(db);
    let deviceTxCount = 0;
    let spillPageTxCount = 0;
    const countingState: StateStore = {
      transact(key, mutate) {
        if (key.startsWith("device:")) deviceTxCount++;
        if (key.startsWith("sms_dispatched:")) spillPageTxCount++;
        return rawState.transact(key, mutate);
      },
      read(key, view) {
        return rawState.read(key, view);
      },
    };

    const gateway = createGateway({
      stores,
      state: countingState,
      serverSecret: secret,
      fcm: { projectId: "test-proj", clientEmail: "c", privateKey: "k" },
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
        fcmToken: "tok-500-bulk",
      });
      expect(regRes.status).toBe(201);
      const device = (
        (await regRes.json()) as { data: { id: string; apiKey: string } }
      ).data;
      await gateway.control.grant(device.id, ["sms", "signals"]);

      // Reset transaction counter right before the 500-message bulk send.
      deviceTxCount = 0;
      spillPageTxCount = 0;
      const bulkRes = await req(
        `/devices/${device.id}/send-bulk-sms`,
        "POST",
        {
          messageTemplate: "campaign",
          messages: Array.from({ length: 500 }, (_, i) => ({
            message: `hello #${i}`,
            recipients: [`+1555300${String(i).padStart(4, "0")}`],
          })),
        },
      );
      expect(bulkRes.status).toBe(200);
      const bulk = (
        (await bulkRes.json()) as {
          data: {
            smsBatchId: string;
            smsIds: string[];
            fcm: {
              successCount: number;
              failureCount: number;
              responses: Array<{ success: boolean; messageId: string }>;
            };
          };
        }
      ).data;
      expect(bulk.smsIds).toHaveLength(500);
      expect(bulk.fcm.successCount).toBe(500);
      expect(bulk.fcm.failureCount).toBe(0);
      // All 500 commands committed in ONE single batch transaction (+ 3 L1->L2 spillover page commits of 150 IDs each)!
      expect(spillPageTxCount).toBe(3);
      expect(deviceTxCount).toBe(1 + spillPageTxCount);
      expect(fcmSpy).toHaveBeenCalledTimes(1);

      // Device completes commands #1..#300 with status: "succeeded", while carrier sms-status
      // has NOT arrived yet (so all 500 Sms rows in Postgres remain status === "pending"!).
      const cmdIds = bulk.fcm.responses.map((r) => r.messageId);
      for (let i = 0; i < 300; i++) {
        const res = await req(
          `/devices/${device.id}/results`,
          "POST",
          {
            commandId: cmdIds[i],
            status: "succeeded",
            result: { dispatched: true },
          },
          device.apiKey,
        );
        expect(res.status).toBe(200);
      }

      // Confirm completed ring buffer holds at most 100 completed commands while all 500 committed
      // outbound smsIds remain durably tracked across L1 dispatchedSmsIds (50) + 3 spilled L2 pages (450).
      const stateSnapshot = await rawState.read(`device:${device.id}`, (s) => ({
        doneCount: (s.commands ?? []).filter((c: any) => c.status !== "pending")
          .length,
        pendingCount: (s.commands ?? []).filter(
          (c: any) => c.status === "pending",
        ).length,
        dispatchedCount: Array.isArray(s.dispatchedSmsIds)
          ? s.dispatchedSmsIds.length
          : 0,
        spilledPagesCount: Array.isArray(s.dispatchedSmsPages)
          ? s.dispatchedSmsPages.length
          : 0,
      }));
      expect(stateSnapshot.doneCount).toBe(100);
      expect(stateSnapshot.pendingCount).toBe(200);
      expect(stateSnapshot.dispatchedCount).toBe(50);
      expect(stateSnapshot.spilledPagesCount).toBe(3);
      expect(
        await gateway.control.filterOrphanSmsIds(device.id, bulk.smsIds),
      ).toEqual([]);

      // Submit & complete 210 non-SMS commands so ALL 300 succeeded sms.send commands are evicted from s.commands!
      for (let i = 0; i < 210; i++) {
        const sigCmd = await gateway.control.submit(device.id, {
          type: "signals.status",
          params: {},
          idempotencyKey: `evict-sig-${i}`,
        });
        await gateway.control.complete(device.id, {
          commandId: sigCmd.id,
          status: "succeeded",
          result: { ok: true },
        });
      }

      const afterFullEvict = await rawState.read(`device:${device.id}`, (s) => ({
        smsDoneInCommands: (s.commands ?? []).filter(
          (c: any) => c.type === "sms.send" && c.status !== "pending",
        ).length,
        dispatchedCount: Array.isArray(s.dispatchedSmsIds)
          ? s.dispatchedSmsIds.length
          : 0,
        spilledPagesCount: Array.isArray(s.dispatchedSmsPages)
          ? s.dispatchedSmsPages.length
          : 0,
      }));
      expect(afterFullEvict.smsDoneInCommands).toBe(0);
      expect(afterFullEvict.dispatchedCount).toBe(50);
      expect(afterFullEvict.spilledPagesCount).toBe(3);
      expect(
        await gateway.control.filterOrphanSmsIds(device.id, bulk.smsIds),
      ).toEqual([]);

      // Age all 500 pending Sms rows 60s into the past so listStalePendingSent scans them all!
      const sixtySecAgo = new Date(Date.now() - 60_000);
      await db
        .update(smsTable)
        .set({ requestedAt: sixtySecAgo, createdAt: sixtySecAgo })
        .where(sql`${smsTable.smsBatchId} = ${bulk.smsBatchId}::uuid`);

      // Trigger full reconciliation via GET /sms-batch/:batchId and GET /messages?type=sent.
      const batchRes = await req(
        `/devices/${device.id}/sms-batch/${bulk.smsBatchId}`,
      );
      expect(batchRes.status).toBe(200);
      const batchBody = ((await batchRes.json()) as any).data;
      expect(batchBody.batch.status).toBe("pending");
      expect(batchBody.batch.failureCount).toBe(0);
      expect(batchBody.messages).toHaveLength(500);
      expect(
        batchBody.messages.every(
          (m: any) => m.status === "pending" && m.errorCode === null,
        ),
      ).toBe(true);

      // Verify dispatchedSmsIds is never leaked in capabilities or command responses.
      const capsBody = (
        await (await req(`/devices/${device.id}/capabilities`)).json()
      ) as Record<string, any>;
      expect("dispatchedSmsIds" in capsBody.data).toBe(false);
      const cmdBody = (
        await (
          await req(`/devices/${device.id}/commands/${cmdIds[300]}`)
        ).json()
      ) as Record<string, any>;
      expect("dispatchedSmsIds" in cmdBody.data).toBe(false);
    } finally {
      gateway.stop();
      fcmSpy.mockRestore();
      await pg.close();
    }
  },
  30_000,
);

test(
  "Transient DB errors during createBatchWithMessages, custom SmsStore.create, and post-sendEach compensation leave zero stuck pending rows, while in-flight dispatches and gateway.drain() are protected",
  async () => {
    const { pg, db } = await createPgliteDb();
    const fcmSpy = spyOn(FcmClient.prototype, "sendEach").mockImplementation(
      async (msgs) => ({
        successCount: msgs.length,
        failureCount: 0,
        responses: msgs.map(() => ({ success: true, messageId: "fcm-wake" })),
      }),
    );

    const secret = "transient-db-recovery-secret";
    const baseStores = createStores(db);
    const state = createStateStore(db);

    let failAtomicCreate = false;
    let disableAtomicCreate = false;
    let failFallbackCreateAtCall = -1;
    let fallbackCreateCalls = 0;
    let failTransitionOnceForIndex = -1;
    let transitionCallIndex = 0;

    const wrappedSmsStore: SmsStore = {
      ...baseStores.sms,
      get createBatchWithMessages() {
        if (disableAtomicCreate) return undefined;
        return async (batchInput, messageInputs) => {
          if (failAtomicCreate) {
            return db.transaction(async (tx) => {
              await tx.insert(smsBatchesTable).values({
                deviceId: batchInput.deviceId,
                message: batchInput.message,
                recipientCount: batchInput.recipientCount,
                recipientPreview: batchInput.recipientPreview,
                status: "pending",
              });
              throw new Error("Simulated transient error mid-transaction");
            });
          }
          return baseStores.sms.createBatchWithMessages!(
            batchInput,
            messageInputs,
          );
        };
      },
      async create(input) {
        fallbackCreateCalls++;
        if (
          failFallbackCreateAtCall > 0 &&
          fallbackCreateCalls === failFallbackCreateAtCall
        ) {
          throw new Error("Simulated transient error on fallback create #4");
        }
        return baseStores.sms.create(input);
      },
      async transitionStatus(input) {
        transitionCallIndex++;
        if (
          failTransitionOnceForIndex > 0 &&
          transitionCallIndex === failTransitionOnceForIndex
        ) {
          throw new Error("Simulated transient error during failure compensation");
        }
        return baseStores.sms.transitionStatus!(input);
      },
    };

    const gateway = createGateway({
      stores: { ...baseStores, sms: wrappedSmsStore },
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
        fcmToken: "tok-transient-db",
      });
      expect(regRes.status).toBe(201);
      const device = ((await regRes.json()) as { data: { id: string } }).data;

      // 3a. Atomic createBatchWithMessages rollback on mid-transaction failure -> 0 batches & 0 sms rows!
      failAtomicCreate = true;
      await expect(
        gateway.sender.sendSMS({
          deviceId: device.id,
          message: "atomic rollback check",
          recipients: ["+15554000001", "+15554000002", "+15554000003"],
        }),
      ).rejects.toThrow("Simulated transient error mid-transaction");
      failAtomicCreate = false;
      expect(hasActiveSmsDispatch(device.id)).toBe(false);

      const rowsAfterRollback = await db.select().from(smsTable);
      const batchesAfterRollback = await db.select().from(smsBatchesTable);
      expect(rowsAfterRollback).toHaveLength(0);
      expect(batchesAfterRollback).toHaveLength(0);

      // 3b. Custom SmsStore (without createBatchWithMessages) failing on create #4 of 6:
      // rows #1..#3 are immediately compensated to failed (DISPATCH_INTERRUPTED) and batch is failed!
      disableAtomicCreate = true;
      fallbackCreateCalls = 0;
      failFallbackCreateAtCall = 4;
      await expect(
        gateway.sender.sendSMS({
          deviceId: device.id,
          message: "fallback mid-loop failure",
          recipients: [
            "+15554000011",
            "+15554000012",
            "+15554000013",
            "+15554000014",
            "+15554000015",
            "+15554000016",
          ],
        }),
      ).rejects.toThrow("Simulated transient error on fallback create #4");
      disableAtomicCreate = false;
      failFallbackCreateAtCall = -1;
      expect(hasActiveSmsDispatch(device.id)).toBe(false);

      const rowsAfterFallback = (await db.select().from(smsTable)) as Sms[];
      expect(rowsAfterFallback).toHaveLength(3);
      for (const r of rowsAfterFallback) {
        expect(r.status).toBe("failed");
        expect(r.errorCode).toBe("DISPATCH_INTERRUPTED");
      }
      const [fallbackBatch] = await db.select().from(smsBatchesTable);
      expect(fallbackBatch?.status).toBe("failed");
      expect(fallbackBatch?.failureCount).toBe(3);
      expect(fallbackBatch?.error).toContain("fallback create #4");

      // 3c. Post-sendEach failure compensation encountering a transient DB error on item #2 of 5:
      // items #1, #3, #4, #5 still compensate immediately, and survivor #2 is caught by reconcileExpiredSms!
      let failTransport = true;
      const flakySender = createSender({
        stores: { ...baseStores, sms: wrappedSmsStore },
        serverSecret: secret,
        fcm: { projectId: "test-proj" },
        smsTransport: {
          supportsMms: true,
          async sendEach(msgs) {
            if (failTransport) {
              throw new Error("Transport unreachable");
            }
            return {
              successCount: msgs.length,
              failureCount: 0,
              responses: msgs.map(() => ({ success: true, messageId: "ok" })),
            };
          },
        },
      });

      transitionCallIndex = 0;
      failTransitionOnceForIndex = 2;
      await expect(
        flakySender.sendSMS({
          deviceId: device.id,
          message: "partial compensation survival",
          recipients: [
            "+15554000021",
            "+15554000022",
            "+15554000023",
            "+15554000024",
            "+15554000025",
          ],
        }),
      ).rejects.toThrow("Simulated transient error during failure compensation");
      failTransitionOnceForIndex = -1;
      failTransport = false;

      const allSmsNow = (await db.select().from(smsTable)) as Sms[];
      const compRows = allSmsNow.filter(
        (r) => r.message === "partial compensation survival",
      );
      expect(compRows).toHaveLength(5);
      // 4 of the 5 rows were compensated immediately despite item #2 throwing!
      expect(compRows.filter((r) => r.status === "failed")).toHaveLength(4);
      const [survivor] = compRows.filter((r) => r.status === "pending");
      expect(survivor).toBeDefined();

      // Age survivor past 2s grace window -> gateway reconciles survivor to failed (DISPATCH_INTERRUPTED) and rolls up batch!
      const fiveSecAgo = new Date(Date.now() - 5_000);
      await db
        .update(smsTable)
        .set({ requestedAt: fiveSecAgo, createdAt: fiveSecAgo })
        .where(sql`${smsTable.id} = ${survivor!.id}::uuid`);

      const survivorBatchData = (
        (await (
          await req(`/devices/${device.id}/sms-batch/${survivor!.smsBatchId}`)
        ).json()) as any
      ).data;
      expect(survivorBatchData.batch.status).toBe("failed");
      expect(survivorBatchData.batch.failureCount).toBe(5);
      expect(
        survivorBatchData.messages.every((m: any) => m.status === "failed"),
      ).toBe(true);
      const reconciledSurvivor = survivorBatchData.messages.find(
        (m: any) => m.id === survivor!.id,
      );
      expect(reconciledSurvivor.errorCode).toBe("DISPATCH_INTERRUPTED");

      // Zero stuck pending rows anywhere in the database!
      const remainingPending = ((await db.select().from(smsTable)) as Sms[]).filter(
        (r) => r.status === "pending",
      );
      expect(remainingPending).toHaveLength(0);

      // 3d. In-flight dispatch guard + gateway.drain():
      // Pause submitBatch right AFTER createBatchWithMessages persisted the pending row (before command commit),
      // backdate requestedAt by 30s, run reconciliation concurrently -> row MUST NOT be marked DISPATCH_INTERRUPTED!
      const origSubmitBatch = gateway.control.submitBatch.bind(gateway.control);
      let enteredSubmitBatch!: () => void;
      const submitBatchEntered = new Promise<void>((resolve) => {
        enteredSubmitBatch = resolve;
      });
      let releaseSubmitBatch!: () => void;
      const submitBatchGate = new Promise<void>((resolve) => {
        releaseSubmitBatch = resolve;
      });
      gateway.control.submitBatch = async (devId, inputs) => {
        enteredSubmitBatch();
        await submitBatchGate;
        return origSubmitBatch(devId, inputs);
      };

      const inFlightSendPromise = req(
        `/devices/${device.id}/send-sms`,
        "POST",
        {
          message: "slow in-flight send",
          recipients: ["+15554000099"],
        },
      );
      await submitBatchEntered;

      expect(hasActiveSmsDispatch(device.id)).toBe(true);
      const [inFlightRow] = ((await db.select().from(smsTable)) as Sms[]).filter(
        (r) => r.message === "slow in-flight send",
      );
      expect(inFlightRow).toBeDefined();
      expect(isSmsDispatchInFlight(inFlightRow!.id)).toBe(true);

      // Backdate in-flight row 45s into the past (beyond even the 30s active-dispatch grace window)
      // to verify isSmsDispatchInFlight(id) directly protects it!
      const fortyFiveSecAgo = new Date(Date.now() - 45_000);
      await db
        .update(smsTable)
        .set({ requestedAt: fortyFiveSecAgo, createdAt: fortyFiveSecAgo })
        .where(sql`${smsTable.id} = ${inFlightRow!.id}::uuid`);

      const checkDuringFlight = await req(
        `/devices/${device.id}/sms/${inFlightRow!.id}`,
      );
      expect(((await checkDuringFlight.json()) as any).data.status).toBe(
        "pending",
      );

      // Start gateway.drain(5000) while the POST /send-sms request is still in flight, then release it.
      let drained = false;
      const drainPromise = gateway.drain!(5_000).then(() => {
        drained = true;
      });
      await Bun.sleep(20);
      expect(drained).toBe(false);

      releaseSubmitBatch();
      const finishedSendRes = await inFlightSendPromise;
      expect(finishedSendRes.status).toBe(200);
      await drainPromise;
      expect(drained).toBe(true);
      expect(hasActiveSmsDispatch(device.id)).toBe(false);
      expect(isSmsDispatchInFlight(inFlightRow!.id)).toBe(false);

      // Now that submitBatch committed the command, even post-flight reconciliation keeps it pending!
      const checkAfterFlight = await req(
        `/devices/${device.id}/sms/${inFlightRow!.id}`,
      );
      expect(((await checkAfterFlight.json()) as any).data.status).toBe(
        "pending",
      );
    } finally {
      gateway.stop();
      fcmSpy.mockRestore();
      await pg.close();
    }
  },
  25_000,
);

test(
  "serveBun stops promptly (< 1s) after a phone WebSocket upgrade without hanging on srv.close()",
  async () => {
    const { pg, db } = await createPgliteDb();
    const secret = "test-bun-stop-secret";
    const fcmSpy = spyOn(FcmClient.prototype, "sendEach").mockImplementation(
      async (messages) => ({
        successCount: messages.length,
        failureCount: 0,
        responses: messages.map((_, idx) => ({
          success: true,
          messageId: `fcm-bun-stop-${idx}`,
        })),
      }),
    );

    const { serveBun } = await import("../src/hosts/bun.js");
    const gateway = createGateway({
      stores: createStores(db),
      state: createStateStore(db),
      serverSecret: secret,
      fcm: { projectId: "test-proj" },
    });
    const server = await serveBun(gateway, { hostname: "127.0.0.1", port: 0 });
    try {
      const enrRes = await fetch(`${server.url}enrollments`, {
        method: "POST",
        headers: {
          "x-server-secret": secret,
          "Content-Type": "application/json",
        },
        body: JSON.stringify({ scopes: ["sms"] }),
      });
      const enr = ((await enrRes.json()) as any).data;
      const regRes = await fetch(`${server.url}devices`, {
        method: "POST",
        headers: {
          "x-enrollment-token": enr.token,
          "Content-Type": "application/json",
        },
        body: JSON.stringify({ fcmToken: "ws-stop-tok" }),
      });
      const device = ((await regRes.json()) as any).data;

      const wsUrl = `ws://127.0.0.1:${server.port}/devices/${device.id}/socket`;
      const ws = new WebSocket(wsUrl, {
        headers: { "x-api-key": device.apiKey },
      } as any);
      await new Promise<void>((resolve, reject) => {
        ws.addEventListener("open", () => resolve());
        ws.addEventListener("error", (e) => reject(e));
      });
      const readyPromise = new Promise<void>((resolve) => {
        ws.addEventListener("message", (ev) => {
          const parsed = JSON.parse(String(ev.data));
          if (parsed.kind === "ready") resolve();
        });
      });
      ws.send(JSON.stringify({ kind: "hello", capabilities: ["sms"], health: {} }));
      await readyPromise;

      const t0 = Date.now();
      await server.stop(false);
      await gateway.drain?.(1_000);
      gateway.stop();
      await server.stop(true);
      const elapsedMs = Date.now() - t0;
      expect(elapsedMs).toBeLessThan(1_000);
    } finally {
      gateway.stop();
      await server.stop(true);
      fcmSpy.mockRestore();
      await pg.close();
    }
  },
  15_000,
);

test(
  "500-message bulk send paginates all 500 distinct rows across 25x20 pages and evicted WS result replays ack cleanly without 1008 disconnect",
  async () => {
    const { pg, db } = await createPgliteDb();
    const secret = "test-page-ack-secret";
    const fcmSpy = spyOn(FcmClient.prototype, "sendEach").mockImplementation(
      async (messages) => ({
        successCount: messages.length,
        failureCount: 0,
        responses: messages.map((_, idx) => ({
          success: true,
          messageId: `fcm-page-${idx}`,
        })),
      }),
    );

    const gateway = createGateway({
      stores: createStores(db),
      state: createStateStore(db),
      serverSecret: secret,
      fcm: { projectId: "test-proj" },
    });
    try {
      const enrRes = await gateway.handle(
        new Request("http://test/enrollments", {
          method: "POST",
          headers: {
            "x-server-secret": secret,
            "Content-Type": "application/json",
          },
          body: JSON.stringify({ scopes: ["sms"] }),
        }),
      );
      const enr = ((await enrRes.json()) as any).data;
      const regRes = await gateway.handle(
        new Request("http://test/devices", {
          method: "POST",
          headers: {
            "x-enrollment-token": enr.token,
            "Content-Type": "application/json",
          },
          body: JSON.stringify({ fcmToken: "page-tok" }),
        }),
      );
      const device = ((await regRes.json()) as any).data;

      const recipients = Array.from(
        { length: 500 },
        (_, i) => `+1555700${String(i).padStart(4, "0")}`,
      );
      const sendRes = await gateway.handle(
        new Request(`http://test/devices/${device.id}/send-sms`, {
          method: "POST",
          headers: {
            "x-server-secret": secret,
            "Content-Type": "application/json",
          },
          body: JSON.stringify({ recipients, message: "bulk-page-500" }),
        }),
      );
      expect(sendRes.status).toBe(200);

      const seenIds = new Set<string>();
      for (let page = 1; page <= 25; page++) {
        const listRes = await gateway.handle(
          new Request(
            `http://test/devices/${device.id}/messages?limit=20&page=${page}`,
            { headers: { "x-server-secret": secret } },
          ),
        );
        expect(listRes.status).toBe(200);
        const rows = ((await listRes.json()) as any).data.data as Sms[];
        expect(rows).toHaveLength(20);
        for (const r of rows) seenIds.add(r.id);
      }
      expect(seenIds.size).toBe(500);

      // Attach control WS and send {kind:"result"} for a valid UUID that already aged out of history:
      // WS must emit result.ack and keep the socket alive (while HTTP POST /results still returns 404).
      const evictedCmdId = crypto.randomUUID();
      const httpRes404 = await gateway.handle(
        new Request(`http://test/devices/${device.id}/results`, {
          method: "POST",
          headers: {
            "x-api-key": device.apiKey,
            "Content-Type": "application/json",
          },
          body: JSON.stringify({
            commandId: evictedCmdId,
            status: "succeeded",
            result: { submitted: true },
          }),
        }),
      );
      expect(httpRes404.status).toBe(404);

      const wsSock = gateway.accept(
        new Request(`http://test/devices/${device.id}/socket`, {
          headers: {
            upgrade: "websocket",
            "x-api-key": device.apiKey,
          },
        }),
      )!;
      expect(await wsSock.authorize()).toBeUndefined();
      const outbound: any[] = [];
      let closedCode: number | undefined;
      const peer: SocketPeer = {
        send: (d) => outbound.push(JSON.parse(String(d))),
        close: (code) => {
          closedCode = code ?? 1000;
        },
      };
      wsSock.open(peer);
      wsSock.message(
        JSON.stringify({ kind: "hello", capabilities: ["sms"], health: {} }),
      );
      await Bun.sleep(25);
      wsSock.message(
        JSON.stringify({
          kind: "result",
          commandId: evictedCmdId,
          status: "succeeded",
          result: { submitted: true },
        }),
      );
      await Bun.sleep(25);
      expect(closedCode).toBeUndefined();
      expect(
        outbound.some(
          (f) => f.kind === "result.ack" && f.commandId === evictedCmdId,
        ),
      ).toBe(true);
      wsSock.close();
    } finally {
      gateway.stop();
      fcmSpy.mockRestore();
      await pg.close();
    }
  },
  20_000,
);

test(
  "Keyset cursor pagination reconciles 30 orphaned pending SENT rows past 500 older command-backed pending rows in one sweep, and storage SyntaxError maps to 500 (not 400 Invalid JSON)",
  async () => {
    const { pg, db } = await createPgliteDb();
    const fcmSpy = spyOn(FcmClient.prototype, "sendEach").mockImplementation(
      async (msgs) => ({
        successCount: msgs.length,
        failureCount: 0,
        responses: msgs.map(() => ({ success: true, messageId: "fcm-wake" })),
      }),
    );

    const secret = "cursor-500-orphan-sweep-secret";
    const baseStores = createStores(db);
    const state = createStateStore(db);
    let throwStorageSyntaxError = false;
    let disableStaleQuery = false;

    const wrappedSmsStore: SmsStore = {
      ...baseStores.sms,
      get listStalePendingSent() {
        if (disableStaleQuery) return undefined;
        return baseStores.sms.listStalePendingSent?.bind(baseStores.sms);
      },
      async getById(id) {
        if (throwStorageSyntaxError) {
          throw new SyntaxError("Simulated corrupted JSON inside storage adapter");
        }
        return baseStores.sms.getById(id);
      },
    };

    const gateway = createGateway({
      stores: { ...baseStores, sms: wrappedSmsStore },
      state,
      serverSecret: secret,
      fcm: { projectId: "test-proj", clientEmail: "c", privateKey: "k" },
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
        fcmToken: "tok-cursor-500",
      });
      expect(regRes.status).toBe(201);
      const device = (
        (await regRes.json()) as { data: { id: string; apiKey: string } }
      ).data;

      // 1. Offline phone accumulates 500 valid queued sms.send commands (#1..#500, status = "pending").
      const validRecipients = Array.from(
        { length: 500 },
        (_, i) => `+1555600${String(i).padStart(4, "0")}`,
      );
      const validSendRes = await req(`/devices/${device.id}/send-sms`, "POST", {
        message: "offline backlog 500 valid commands",
        recipients: validRecipients,
      });
      expect(validSendRes.status).toBe(200);
      const validSent = (
        (await validSendRes.json()) as {
          data: { smsBatchId: string; smsIds: string[] };
        }
      ).data;
      expect(validSent.smsIds).toHaveLength(500);

      // Shift by SQL interval (preserving Postgres microsecond timestamps on created_at!) so #1..#500 are 20s old.
      await db
        .update(smsTable)
        .set({
          requestedAt: sql`${smsTable.requestedAt} - interval '20 seconds'`,
          createdAt: sql`${smsTable.createdAt} - interval '20 seconds'`,
        })
        .where(sql`${smsTable.smsBatchId} = ${validSent.smsBatchId}::uuid`);

      // 2. Subsequent interrupted send leaves 30 orphaned pending SENT rows (#501..#530, no commands, 10s old).
      const orphanCreated = await baseStores.sms.createBatchWithMessages!(
        {
          deviceId: device.id,
          message: "interrupted 30-msg send behind 500 queued commands",
          recipientCount: 30,
          recipientPreview: "+15558000000 (+29)",
        },
        Array.from({ length: 30 }, (_, i) => ({
          deviceId: device.id,
          message: `orphan behind 500 #${i}`,
          type: "SENT" as const,
          recipient: `+1555800${String(i).padStart(4, "0")}`,
          status: "pending",
          requestedAt: new Date(Date.now() - 10_000),
        })),
      );
      expect(orphanCreated.messages).toHaveLength(30);
      await db
        .update(smsTable)
        .set({
          createdAt: sql`${smsTable.createdAt} - interval '10 seconds'`,
        })
        .where(sql`${smsTable.smsBatchId} = ${orphanCreated.batch.id}::uuid`);

      // 3. Single reconciliation sweep paginates past all 500 command-backed rows and fails all 30 orphans!
      const orphanBatchRes = await req(
        `/devices/${device.id}/sms-batch/${orphanCreated.batch.id}`,
      );
      expect(orphanBatchRes.status).toBe(200);
      const orphanBatchData = ((await orphanBatchRes.json()) as any).data;
      expect(orphanBatchData.batch.status).toBe("failed");
      expect(orphanBatchData.batch.failureCount).toBe(30);
      expect(orphanBatchData.batch.successCount).toBe(0);
      expect(orphanBatchData.messages).toHaveLength(30);
      for (const m of orphanBatchData.messages) {
        expect(m.status).toBe("failed");
        expect(m.errorCode).toBe("DISPATCH_INTERRUPTED");
      }

      // 4. All 500 older command-backed pending rows remain pending!
      const validBatchRes = await req(
        `/devices/${device.id}/sms-batch/${validSent.smsBatchId}`,
      );
      expect(validBatchRes.status).toBe(200);
      const validBatchData = ((await validBatchRes.json()) as any).data;
      expect(validBatchData.batch.status).toBe("pending");
      expect(validBatchData.batch.failureCount).toBe(0);
      expect(validBatchData.messages).toHaveLength(500);
      expect(
        validBatchData.messages.every(
          (m: any) => m.status === "pending" && m.errorCode === null,
        ),
      ).toBe(true);

      // 5. Fallback custom SmsStore (without listStalePendingSent) also paginates listByDevice across >2 pages (500+ rows).
      disableStaleQuery = true;
      const fallbackOrphan = await baseStores.sms.create({
        deviceId: device.id,
        message: "older orphan behind 530 newer SENT rows",
        type: "SENT",
        recipient: "+15558990001",
        status: "pending",
        requestedAt: new Date(Date.now() - 30_000),
      });
      await db
        .update(smsTable)
        .set({ createdAt: sql`${smsTable.createdAt} - interval '30 seconds'` })
        .where(sql`${smsTable.id} = ${fallbackOrphan.id}::uuid`);

      const fallbackCheckRes = await req(
        `/devices/${device.id}/sms/${fallbackOrphan.id}`,
      );
      expect(fallbackCheckRes.status).toBe(200);
      const fallbackData = ((await fallbackCheckRes.json()) as any).data;
      expect(fallbackData.status).toBe("failed");
      expect(fallbackData.errorCode).toBe("DISPATCH_INTERRUPTED");
      disableStaleQuery = false;

      // 6. Malformed/empty HTTP JSON request bodies return 400 Invalid JSON,
      // while a SyntaxError thrown inside a storage adapter returns 500 Internal server error.
      const malformedRes = await gateway.handle(
        new Request(`http://localhost/devices/${device.id}/send-sms`, {
          method: "POST",
          headers: {
            "x-server-secret": secret,
            "content-type": "application/json",
          },
          body: "{broken",
        }),
      );
      expect(malformedRes.status).toBe(400);
      expect(await malformedRes.json()).toEqual({
        success: false,
        error: "Invalid JSON",
      });

      const emptyBodyRes = await gateway.handle(
        new Request(`http://localhost/devices/${device.id}/send-sms`, {
          method: "POST",
          headers: {
            "x-server-secret": secret,
            "content-type": "application/json",
          },
        }),
      );
      expect(emptyBodyRes.status).toBe(400);
      expect(await emptyBodyRes.json()).toEqual({
        success: false,
        error: "Invalid JSON",
      });

      const errSpy = spyOn(console, "error").mockImplementation(() => {});
      try {
        throwStorageSyntaxError = true;
        const storageSyntaxRes = await req(
          `/devices/${device.id}/sms/${validSent.smsIds[0]}`,
        );
        expect(storageSyntaxRes.status).toBe(500);
        expect(await storageSyntaxRes.json()).toEqual({
          success: false,
          error: "Internal server error",
        });
      } finally {
        throwStorageSyntaxError = false;
        errSpy.mockRestore();
      }
    } finally {
      gateway.stop();
      fcmSpy.mockRestore();
      await pg.close();
    }
  },
  30_000,
);
