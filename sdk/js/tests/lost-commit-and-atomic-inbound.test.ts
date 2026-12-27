import { expect, spyOn, test } from "bun:test";
import { readFileSync } from "node:fs";
import { createServer, request as httpRequest } from "node:http";
import net from "node:net";
import type { AddressInfo } from "node:net";
import { PGlite } from "@electric-sql/pglite";
import { drizzle } from "drizzle-orm/pglite";
import { sql } from "drizzle-orm";
import { createStateStore, createStores } from "../adapters/drizzle";
import {
  sms as smsTable,
  smsMedia as smsMediaTable,
} from "../adapters/drizzle/schema";
import {
  createCommandTransport,
  createGateway,
  createSender,
  FcmClient,
  IndeterminateDispatchError,
  publicData,
  type DeviceEvent,
  type DeviceStore,
  type Sms,
  type SmsStore,
  type StateStore,
  type WebhookStore,
} from "../src";
import { serveBun } from "../src/hosts/bun";
import { nodeListener } from "../src/hosts/node";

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
  "Outbound lost-COMMIT on submitBatch recovers via locked read-back, wakes offline phone, and leaves zero falsely failed SMS rows (plus pre-commit retry & evicted-command idempotency)",
  async () => {
    const { pg, db } = await createPgliteDb();
    const fcmSpy = spyOn(FcmClient.prototype, "sendEach").mockImplementation(
      async (msgs) => ({
        successCount: msgs.length,
        failureCount: 0,
        responses: msgs.map(() => ({ success: true, messageId: "fcm-wake" })),
      }),
    );

    const secret = "lost-commit-outbound-secret";
    const stores = createStores(db);
    const rawState = createStateStore(db);

    let simulateLostCommitOnce = false;
    let simulatePreCommitDropOnce = false;
    let failFirstReadBackOnce = false;
    let readOnlyRollbacks = 0;

    const flakyState: StateStore = {
      async transact(key, mutate) {
        if (key.startsWith("device:") && simulatePreCommitDropOnce) {
          simulatePreCommitDropOnce = false;
          throw new Error("Connection terminated before COMMIT");
        }
        if (key.startsWith("device:") && failFirstReadBackOnce) {
          failFirstReadBackOnce = false;
          throw new Error("Broken pooled connection on first read-back");
        }
        const shouldLoseCommitReply =
          key.startsWith("device:") && simulateLostCommitOnce;
        if (shouldLoseCommitReply) {
          simulateLostCommitOnce = false;
        }
        let result: any;
        try {
          result = await rawState.transact(key, (s) => {
            try {
              return mutate(s);
            } catch (err) {
              if (
                err instanceof Error &&
                err.message === "SIMP_READ_ONLY_ROLLBACK"
              ) {
                readOnlyRollbacks++;
              }
              throw err;
            }
          });
        } catch (err) {
          throw err;
        }
        if (shouldLoseCommitReply) {
          throw new Error("Socket closed while reading COMMIT reply");
        }
        return result;
      },
      read(key, view) {
        return rawState.read(key, view);
      },
    };

    const gateway = createGateway({
      stores,
      state: flakyState,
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
        fcmToken: "tok-lost-commit",
      });
      expect(regRes.status).toBe(201);
      const device = (
        (await regRes.json()) as { data: { id: string; apiKey: string } }
      ).data;
      await gateway.control.grant(device.id, ["sms", "signals"]);

      // 1. Simulated lost-COMMIT reply on submitBatch + broken first pooled connection on read-back:
      // StateStore commits device:<id> and throws; 1st read-back fails, 25ms retry succeeds,
      // wakes offline phone via FCM, returns 200 OK, and leaves 0 falsely failed SMS rows!
      fcmSpy.mockClear();
      simulateLostCommitOnce = true;
      failFirstReadBackOnce = true;
      const sendRes = await req(`/devices/${device.id}/send-sms`, "POST", {
        message: "lost commit recovery",
        recipients: ["+15556000001", "+15556000002", "+15556000003"],
      });
      expect(sendRes.status).toBe(200);
      const sent = (
        (await sendRes.json()) as {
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
      expect(sent.smsIds).toHaveLength(3);
      expect(sent.fcm.successCount).toBe(3);
      expect(sent.fcm.failureCount).toBe(0);
      expect(readOnlyRollbacks).toBe(1);
      // Offline phone still received FCM wake despite submitBatch throwing before its own onQueued!
      expect(fcmSpy).toHaveBeenCalledTimes(1);

      const pendingDeliveries = await gateway.control.pending(device.id);
      expect(pendingDeliveries).toHaveLength(3);
      for (const id of sent.smsIds) {
        const row = await stores.sms.getById(id);
        expect(row?.status).toBe("pending");
        expect(row?.errorCode).toBeNull();
      }
      expect((await stores.devices.getById(device.id))?.sentSmsCount).toBe(3);

      // 2. Simulated pre-commit drop: 1st submitBatch throws BEFORE commit -> locked read-back sees 0 committed ->
      // single retry commits cleanly and returns 200 OK without duplicating commands!
      simulatePreCommitDropOnce = true;
      const retrySendRes = await req(`/devices/${device.id}/send-sms`, "POST", {
        message: "pre-commit retry recovery",
        recipients: ["+15556000004", "+15556000005"],
      });
      expect(retrySendRes.status).toBe(200);
      const retrySent = ((await retrySendRes.json()) as any).data;
      expect(retrySent.fcm.successCount).toBe(2);
      expect(await gateway.control.pending(device.id)).toHaveLength(5);

      // 3. Eviction-proof submitBatch idempotency: complete 1 command (succeeded), fail 1 command
      // (which gateway immediately reconciles -> evicted into dispatchedSmsIds), and expire 1 unreconciled
      // command (evicted into expiredSmsBacklog), then submit & complete 110 signals.status commands to
      // evict all three from s.commands, then re-submit them via submitBatch ->
      // recognized as already committed and NEVER re-inserted into pending!
      const cmdSucceededId = sent.fcm.responses[0]!.messageId;
      const cmdFailedId = sent.fcm.responses[1]!.messageId;
      const cmdExpiredId = sent.fcm.responses[2]!.messageId;
      const smsSucceededId = sent.smsIds[0]!;
      const smsFailedId = sent.smsIds[1]!;
      const smsExpiredId = sent.smsIds[2]!;

      await gateway.control.complete(device.id, {
        commandId: cmdSucceededId,
        status: "succeeded",
        result: { ok: true },
      });
      await gateway.control.complete(device.id, {
        commandId: cmdFailedId,
        status: "failed",
        error: "Radio unavailable",
      });
      await rawState.transact(`device:${device.id}`, (s) => {
        const target = (s.commands ?? []).find(
          (c: any) => c.id === cmdExpiredId,
        );
        if (target) {
          target.status = "expired";
          target.expiresAt = Date.now() - 1_000;
        }
      });
      for (let i = 0; i < 110; i++) {
        const sig = await gateway.control.submit(device.id, {
          type: "signals.status",
          params: {},
          idempotencyKey: `evict-cmd-${i}`,
        });
        await gateway.control.complete(device.id, {
          commandId: sig.id,
          status: "succeeded",
          result: { i },
        });
      }

      const pendingBeforeReplay = await gateway.control.pending(device.id);
      expect(pendingBeforeReplay).toHaveLength(2); // remaining 2 pending SMS commands from retrySent

      const replayBatch = await gateway.control.submitBatch(device.id, [
        {
          type: "sms.send",
          params: {
            smsId: smsSucceededId,
            smsBatchId: sent.smsBatchId,
            message: "lost commit recovery",
            recipients: ["+15556000001"],
          },
          idempotencyKey: `sms:${smsSucceededId}`,
          ttlMs: 86400000,
        },
        {
          type: "sms.send",
          params: {
            smsId: smsFailedId,
            smsBatchId: sent.smsBatchId,
            message: "lost commit recovery",
            recipients: ["+15556000002"],
          },
          idempotencyKey: `sms:${smsFailedId}`,
          ttlMs: 86400000,
        },
        {
          type: "sms.send",
          params: {
            smsId: smsExpiredId,
            smsBatchId: sent.smsBatchId,
            message: "lost commit recovery",
            recipients: ["+15556000003"],
          },
          idempotencyKey: `sms:${smsExpiredId}`,
          ttlMs: 86400000,
        },
      ]);
      expect(replayBatch[0]?.ok).toBe(true);
      if (replayBatch[0]?.ok) {
        expect(replayBatch[0].record.status).toBe("succeeded");
      }
      expect(replayBatch[1]?.ok).toBe(true);
      if (replayBatch[1]?.ok) {
        expect(replayBatch[1].record.status).toBe("failed");
        expect(replayBatch[1].record.error).toBe("Radio unavailable");
      }
      expect(replayBatch[2]?.ok).toBe(true);
      if (replayBatch[2]?.ok) {
        expect(replayBatch[2].record.status).toBe("expired");
      }
      // Pending queue length did NOT grow!
      expect(await gateway.control.pending(device.id)).toHaveLength(2);
    } finally {
      gateway.stop();
      fcmSpy.mockRestore();
      await pg.close();
    }
  },
  25_000,
);

test(
  "Total DB outage during submitBatch + read-back throws IndeterminateDispatchError (HTTP 500) and leaves SMS rows pending, while transient incrementSentCount failures still return 200 OK",
  async () => {
    const { pg, db } = await createPgliteDb();
    const fcmSpy = spyOn(FcmClient.prototype, "sendEach").mockImplementation(
      async (msgs) => ({
        successCount: msgs.length,
        failureCount: 0,
        responses: msgs.map(() => ({ success: true, messageId: "fcm-wake" })),
      }),
    );

    const secret = "indeterminate-outage-secret";
    const baseStores = createStores(db);
    const rawState = createStateStore(db);

    let stateTotalOutage = false;
    let stateCommitThenTotalOutage = false;
    const outageState: StateStore = {
      async transact(key, mutate) {
        if (key.startsWith("device:")) {
          if (stateCommitThenTotalOutage) {
            stateCommitThenTotalOutage = false;
            stateTotalOutage = true;
            await rawState.transact(key, mutate);
            throw new Error("DB connection severed right after COMMIT");
          }
          if (stateTotalOutage) {
            throw new Error("DB completely unreachable");
          }
        }
        return rawState.transact(key, mutate);
      },
      read(key, view) {
        if (key.startsWith("device:") && stateTotalOutage) {
          throw new Error("DB completely unreachable");
        }
        return rawState.read(key, view);
      },
    };

    let failIncrementCountRemaining = 0;
    const wrappedDevices: DeviceStore = {
      ...baseStores.devices,
      async incrementSentCount(id, by) {
        if (failIncrementCountRemaining > 0) {
          failIncrementCountRemaining--;
          throw new Error("Transient counter update drop");
        }
        return baseStores.devices.incrementSentCount(id, by);
      },
    };

    const gateway = createGateway({
      stores: { ...baseStores, devices: wrappedDevices },
      state: outageState,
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
        fcmToken: "tok-outage",
      });
      expect(regRes.status).toBe(201);
      const device = (
        (await regRes.json()) as { data: { id: string; apiKey: string } }
      ).data;

      // Direct transport check: throws IndeterminateDispatchError when submitBatch + read-back both fail
      const transport = createCommandTransport(gateway.control);
      stateTotalOutage = true;
      await expect(
        transport.sendEach(
          [
            {
              token: "tok-outage",
              data: {
                smsData: JSON.stringify({
                  smsId: crypto.randomUUID(),
                  smsBatchId: crypto.randomUUID(),
                  message: "direct check",
                  recipients: ["+15557000001"],
                }),
              },
              android: { priority: "high" },
            },
          ],
          device.id,
        ),
      ).rejects.toBeInstanceOf(IndeterminateDispatchError);
      stateTotalOutage = false;

      // Case A: Commit succeeded before total DB outage severed read-back -> HTTP 500, SMS row stays PENDING!
      stateCommitThenTotalOutage = true;
      const committedOutageRes = await req(
        `/devices/${device.id}/send-sms`,
        "POST",
        {
          message: "committed before outage",
          recipients: ["+15557000002"],
        },
      );
      expect(committedOutageRes.status).toBe(500);
      stateTotalOutage = false;

      const [committedRow] = (
        (await db.select().from(smsTable)) as Sms[]
      ).filter((r) => r.message === "committed before outage");
      expect(committedRow).toBeDefined();
      expect(committedRow!.status).toBe("pending"); // NEVER falsely marked failed!
      // Once DB recovers, phone sees the queued command and delivers it!
      expect(await gateway.control.pending(device.id)).toHaveLength(1);
      const deliverRes = await req(
        `/devices/${device.id}/sms-status`,
        "PATCH",
        {
          smsId: committedRow!.id,
          status: "delivered",
          deliveredAtInMillis: Date.now(),
        },
        device.apiKey,
      );
      expect(deliverRes.status).toBe(200);
      expect((await baseStores.sms.getById(committedRow!.id))?.status).toBe(
        "delivered",
      );

      // Case B: Uncommitted before total DB outage -> HTTP 500, SMS row stays pending,
      // and reconciles to DISPATCH_INTERRUPTED once DB recovers!
      stateTotalOutage = true;
      const uncommittedOutageRes = await req(
        `/devices/${device.id}/send-sms`,
        "POST",
        {
          message: "uncommitted during outage",
          recipients: ["+15557000003"],
        },
      );
      expect(uncommittedOutageRes.status).toBe(500);
      stateTotalOutage = false;

      const [uncommittedRow] = (
        (await db.select().from(smsTable)) as Sms[]
      ).filter((r) => r.message === "uncommitted during outage");
      expect(uncommittedRow).toBeDefined();
      expect(uncommittedRow!.status).toBe("pending");

      const fiveSecAgo = new Date(Date.now() - 5_000);
      await db
        .update(smsTable)
        .set({ requestedAt: fiveSecAgo, createdAt: fiveSecAgo })
        .where(sql`${smsTable.id} = ${uncommittedRow!.id}::uuid`);

      const reconciledRes = await req(
        `/devices/${device.id}/sms/${uncommittedRow!.id}`,
      );
      expect(reconciledRes.status).toBe(200);
      const reconciledSms = ((await reconciledRes.json()) as any).data;
      expect(reconciledSms.status).toBe("failed");
      expect(reconciledSms.errorCode).toBe("DISPATCH_INTERRUPTED");

      // Case C: Transient DB failures on incrementSentCount after submitBatch succeeds:
      // 1 failure -> 20ms retry succeeds (sentSmsCount increments and returns 200 OK);
      // 2 failures -> swallowed cleanly so send-sms STILL returns 200 OK!
      failIncrementCountRemaining = 1;
      const oneDropRes = await req(`/devices/${device.id}/send-sms`, "POST", {
        message: "counter retry recovers",
        recipients: ["+15557000004"],
      });
      expect(oneDropRes.status).toBe(200);
      expect((await baseStores.devices.getById(device.id))?.sentSmsCount).toBe(
        1,
      );

      failIncrementCountRemaining = 2;
      const twoDropRes = await req(`/devices/${device.id}/send-sms`, "POST", {
        message: "counter double drop still 200",
        recipients: ["+15557000005"],
      });
      expect(twoDropRes.status).toBe(200);
      expect((await baseStores.devices.getById(device.id))?.sentSmsCount).toBe(
        1,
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
  "Atomic inbound receive-sms + sms-status webhooks, lost-COMMIT recovery, retry deduplication (smsId, timestamp, uncertain bare body), and wrapped WebhookStore spy compatibility",
  async () => {
    const { pg, db } = await createPgliteDb();
    const fcmSpy = spyOn(FcmClient.prototype, "sendEach").mockImplementation(
      async (msgs) => ({
        successCount: msgs.length,
        failureCount: 0,
        responses: msgs.map(() => ({ success: true, messageId: "fcm-wake" })),
      }),
    );

    const secret = "atomic-inbound-secret";
    const baseStores = createStores(db);
    const state = createStateStore(db);

    let loseReceiveCommitOnce = false;
    let totalReceiveOutage = false;
    let saveMediaCalls = 0;

    const wrappedSms: SmsStore = {
      ...baseStores.sms,
      async saveMedia(input) {
        saveMediaCalls++;
        return baseStores.sms.saveMedia(input);
      },
      async getById(id) {
        if (totalReceiveOutage) {
          throw new Error("DB unreachable during getById");
        }
        return baseStores.sms.getById(id);
      },
      async receiveInbound(input) {
        if (totalReceiveOutage) {
          throw new Error("DB unreachable during receiveInbound");
        }
        if (loseReceiveCommitOnce) {
          loseReceiveCommitOnce = false;
          await baseStores.sms.receiveInbound!(input);
          throw new Error("Socket dropped while reading receiveInbound COMMIT");
        }
        return baseStores.sms.receiveInbound!(input);
      },
    };

    const observedEvents: Array<{ event: string; smsId: string }> = [];
    const gateway = createGateway({
      stores: { ...baseStores, sms: wrappedSms },
      state,
      serverSecret: secret,
      fcm: { projectId: "test-proj", clientEmail: "c", privateKey: "k" },
      onEvent: (event, sms) => {
        observedEvents.push({ event, smsId: sms.id });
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
        fcmToken: "tok-inbound-1",
      });
      expect(regRes.status).toBe(201);
      const device = (
        (await regRes.json()) as { data: { id: string; apiKey: string } }
      ).data;

      const regRes2 = await req("/devices", "POST", {
        enabled: true,
        fcmToken: "tok-inbound-2",
      });
      const otherDevice = (
        (await regRes2.json()) as { data: { id: string; apiKey: string } }
      ).data;

      const subRes = await req("/webhooks", "POST", {
        deliveryUrl: "https://example.com/inbound-hook",
        signingSecret: "inbound-hook-secret",
        events: ["message.received", "message.delivered"],
      });
      expect(subRes.status).toBe(201);
      const sub = ((await subRes.json()) as { data: { id: string } }).data;

      // 1. Validate smsId strictly while allowing Android's extra SMSDTO fields (e.g. sentAtInMillis: 0)
      for (const badSmsId of [null, 123, "", "   ", "not-a-uuid"]) {
        const badRes = await req(
          `/devices/${device.id}/receive-sms`,
          "POST",
          {
            smsId: badSmsId,
            sender: "+15558000001",
            message: "bad id",
          },
          device.apiKey,
        );
        expect(badRes.status).toBe(400);
      }

      // 2. Lost-COMMIT reply on receiveInbound (commits sms + count + webhook_notifications then throws) ->
      // recovered immediately inside receiveSMS to 200 OK, 1 row, receivedSmsCount == 1, 1 webhook!
      loseReceiveCommitOnce = true;
      const lostCommitRes = await req(
        `/devices/${device.id}/receive-sms`,
        "POST",
        {
          sender: "+15558000001",
          message: "lost commit inbound",
          sentAtInMillis: 0, // extra Android SMSDTO property must NOT be rejected!
        },
        device.apiKey,
      );
      expect(lostCommitRes.status).toBe(200);
      const lostCommitSms = ((await lostCommitRes.json()) as { data: Sms })
        .data;
      expect(
        (await baseStores.devices.getById(device.id))?.receivedSmsCount,
      ).toBe(1);
      expect(
        (
          await baseStores.webhooks.listNotifications({
            webhookSubscriptionId: sub.id,
            event: "message.received",
          })
        ).meta.total,
      ).toBe(1);
      expect(observedEvents).toEqual([
        { event: "message.received", smsId: lostCommitSms.id },
      ]);

      // 3. Explicit smsId deduplication (including MMS media pre-check + 409 cross-device/outbound conflict)
      const explicitMmsId = crypto.randomUUID();
      saveMediaCalls = 0;
      const mmsBody = {
        smsId: explicitMmsId.toUpperCase(),
        sender: "+15558000002",
        message: "mms photo",
        subject: "Photo",
        attachments: [
          { contentType: "image/png", name: "p.png", data: "AAECAw==" },
        ],
        receivedAtInMillis: 1700000100000,
      };
      const mmsRes1 = await req(
        `/devices/${device.id}/receive-sms`,
        "POST",
        mmsBody,
        device.apiKey,
      );
      expect(mmsRes1.status).toBe(200);
      expect(saveMediaCalls).toBe(1);

      // Retry with lowercase smsId -> deduplicated BEFORE saveMedia (saveMediaCalls stays 1, 1 media row in DB)!
      const mmsRes2 = await req(
        `/devices/${device.id}/receive-sms`,
        "POST",
        { ...mmsBody, smsId: explicitMmsId.toLowerCase() },
        device.apiKey,
      );
      expect(mmsRes2.status).toBe(200);
      expect(((await mmsRes2.json()) as any).data.id).toBe(
        explicitMmsId.toLowerCase(),
      );
      expect(saveMediaCalls).toBe(1);
      expect((await db.select().from(smsMediaTable)).length).toBe(1);
      expect(
        (await baseStores.devices.getById(device.id))?.receivedSmsCount,
      ).toBe(2);
      expect(
        (
          await baseStores.webhooks.listNotifications({
            webhookSubscriptionId: sub.id,
            event: "message.received",
          })
        ).meta.total,
      ).toBe(2);
      expect(
        observedEvents.filter((e) => e.smsId === explicitMmsId.toLowerCase()),
      ).toHaveLength(1);

      // Cross-device reuse of explicitMmsId -> 409 Conflict!
      const crossDevConflict = await req(
        `/devices/${otherDevice.id}/receive-sms`,
        "POST",
        {
          smsId: explicitMmsId,
          sender: "+15558000002",
          message: "hijack",
        },
        otherDevice.apiKey,
      );
      expect(crossDevConflict.status).toBe(409);

      // Outbound SENT SMS id reused as inbound smsId -> 409 Conflict!
      const outboundSend = await req(`/devices/${device.id}/send-sms`, "POST", {
        message: "outbound for status",
        recipients: ["+15558000099"],
      });
      expect(outboundSend.status).toBe(200);
      const outboundSmsId = ((await outboundSend.json()) as any).data
        .smsIds[0] as string;
      const outboundIdConflict = await req(
        `/devices/${device.id}/receive-sms`,
        "POST",
        {
          smsId: outboundSmsId,
          sender: "+15558000099",
          message: "collide with SENT",
        },
        device.apiKey,
      );
      expect(outboundIdConflict.status).toBe(409);

      // 4. Retry with explicit receivedAtInMillis (no smsId) -> 1 row, 1 webhook, +1 receivedSmsCount!
      const tsPayload = {
        sender: "+15558000003",
        message: "timestamped retry",
        receivedAtInMillis: 1700000200000,
      };
      const tsRes1 = await req(
        `/devices/${device.id}/receive-sms`,
        "POST",
        tsPayload,
        device.apiKey,
      );
      expect(tsRes1.status).toBe(200);
      const tsSms1 = ((await tsRes1.json()) as any).data;
      const tsRes2 = await req(
        `/devices/${device.id}/receive-sms`,
        "POST",
        tsPayload,
        device.apiKey,
      );
      expect(tsRes2.status).toBe(200);
      const tsSms2 = ((await tsRes2.json()) as any).data;
      expect(tsSms2.id).toBe(tsSms1.id);
      expect(
        (await baseStores.devices.getById(device.id))?.receivedSmsCount,
      ).toBe(3);
      expect(
        (
          await baseStores.webhooks.listNotifications({
            webhookSubscriptionId: sub.id,
            event: "message.received",
          })
        ).meta.total,
      ).toBe(3);

      // 5. Bare { sender, message } (no smsId, no receivedAt) after uncertain DB failure:
      // Commit row in DB right before totalReceiveOutage makes both receiveInbound's caller and getById fail with 500,
      // OR total outage during attempt #1 -> retry reuses uncertainInboundIds -> 1 row, 1 webhook, +1 count!
      let commitThenFailGetById = true;
      const origReceiveInbound = wrappedSms.receiveInbound!;
      wrappedSms.receiveInbound = async (inp) => {
        if (commitThenFailGetById) {
          commitThenFailGetById = false;
          await baseStores.sms.receiveInbound!(inp);
          totalReceiveOutage = true;
          throw new Error("Connection lost after COMMIT during outage");
        }
        return origReceiveInbound(inp);
      };

      const bareUncertainPayload = {
        sender: "+15558000004",
        message: "bare uncertain retry",
      };
      const bareFailRes = await req(
        `/devices/${device.id}/receive-sms`,
        "POST",
        bareUncertainPayload,
        device.apiKey,
      );
      expect(bareFailRes.status).toBe(500);
      totalReceiveOutage = false;

      // Phone retries identical bare { sender, message } after DB recovers -> deduplicates via uncertainInboundIds!
      const bareRetryRes = await req(
        `/devices/${device.id}/receive-sms`,
        "POST",
        bareUncertainPayload,
        device.apiKey,
      );
      expect(bareRetryRes.status).toBe(200);
      expect(
        (await baseStores.devices.getById(device.id))?.receivedSmsCount,
      ).toBe(4);
      expect(
        (
          await baseStores.webhooks.listNotifications({
            webhookSubscriptionId: sub.id,
            event: "message.received",
          })
        ).meta.total,
      ).toBe(4);

      // 6. Two normal 200 OK calls with identical bare { sender, message } create 2 distinct rows and 2 webhooks!
      const bareNormalPayload = {
        sender: "+15558000005",
        message: "ok",
      };
      const bareOk1 = await req(
        `/devices/${device.id}/receive-sms`,
        "POST",
        bareNormalPayload,
        device.apiKey,
      );
      const bareOk2 = await req(
        `/devices/${device.id}/receive-sms`,
        "POST",
        bareNormalPayload,
        device.apiKey,
      );
      expect(bareOk1.status).toBe(200);
      expect(bareOk2.status).toBe(200);
      const bareData1 = ((await bareOk1.json()) as any).data;
      const bareData2 = ((await bareOk2.json()) as any).data;
      expect(bareData1.id).not.toBe(bareData2.id);
      expect(
        (await baseStores.devices.getById(device.id))?.receivedSmsCount,
      ).toBe(6);
      expect(
        (
          await baseStores.webhooks.listNotifications({
            webhookSubscriptionId: sub.id,
            event: "message.received",
          })
        ).meta.total,
      ).toBe(6);

      // 7. PATCH /devices/:id/sms-status atomic webhook + config.onEvent firing!
      const statusRes = await req(
        `/devices/${device.id}/sms-status`,
        "PATCH",
        {
          smsId: outboundSmsId,
          status: "delivered",
          deliveredAtInMillis: Date.now(),
        },
        device.apiKey,
      );
      expect(statusRes.status).toBe(200);
      const deliveredNotifs = await baseStores.webhooks.listNotifications({
        webhookSubscriptionId: sub.id,
        event: "message.delivered",
      });
      expect(deliveredNotifs.meta.total).toBe(1);
      expect(
        observedEvents.some(
          (e) => e.event === "message.delivered" && e.smsId === outboundSmsId,
        ),
      ).toBe(true);

      // 8. Wrapped WebhookStore spy (`{ ...baseStores.webhooks, createNotification: spy }`):
      // canEnqueueWebhooksWith returns false, spy IS called, and non-atomic webhook errors are NOT swallowed (500 -> retry 200)!
      let spyCalls = 0;
      let failSpyOnce = true;
      const spiedWebhooks: WebhookStore = {
        ...baseStores.webhooks,
        async createNotification(inp) {
          spyCalls++;
          if (failSpyOnce) {
            failSpyOnce = false;
            throw new Error("Webhook queue temporarily unavailable");
          }
          return baseStores.webhooks.createNotification(inp);
        },
      };
      expect(baseStores.sms.canEnqueueWebhooksWith!(baseStores.webhooks)).toBe(
        true,
      );
      expect(baseStores.sms.canEnqueueWebhooksWith!(spiedWebhooks)).toBe(false);

      const spiedSender = createSender({
        stores: { ...baseStores, webhooks: spiedWebhooks },
        serverSecret: secret,
        fcm: { projectId: "test-proj" },
      });
      await expect(
        spiedSender.receiveSMS({
          deviceId: device.id,
          sender: "+15558000006",
          message: "spy failure propagates",
        }),
      ).rejects.toThrow("Webhook queue temporarily unavailable");
      expect(spyCalls).toBe(1);

      // Retry with same bare { sender, message } reuses uncertainInboundIds and retries notify via spy!
      const recoveredSpySms = await spiedSender.receiveSMS({
        deviceId: device.id,
        sender: "+15558000006",
        message: "spy failure propagates",
      });
      expect(recoveredSpySms.message).toBe("spy failure propagates");
      expect(spyCalls).toBe(2);
      // Only 1 SMS row created across the failed attempt + retry!
      expect(
        (await baseStores.devices.getById(device.id))?.receivedSmsCount,
      ).toBe(7);
    } finally {
      gateway.stop();
      fcmSpy.mockRestore();
      await pg.close();
    }
  },
  25_000,
);

test(
  "serveBun sets requestTimeout = 0, Node stream handler zeroes default 300s requestTimeout, and slowloris non-stream JSON bodies time out with 408",
  async () => {
    const { pg, db } = await createPgliteDb();
    const stores = createStores(db);
    const state = createStateStore(db);
    const secret = "timeout-host-secret";
    const gateway = createGateway({
      stores,
      state,
      serverSecret: secret,
      fcm: { projectId: "test", clientEmail: "c", privateKey: "k" },
    });

    const bunServer = await serveBun(gateway, {
      hostname: "127.0.0.1",
      port: 0,
    });
    const nodeServer = createServer(
      nodeListener(gateway, { bodyReadTimeoutMs: 80 }),
    );
    await new Promise<void>((resolve) =>
      nodeServer.listen(0, "127.0.0.1", resolve),
    );
    const nodePort = (nodeServer.address() as AddressInfo).port;

    try {
      // Node's default requestTimeout starts at 300_000 ms (5 minutes).
      expect(nodeServer.requestTimeout).toBe(300_000);

      // Register device + grant data scope for /streams/
      const regRes = await bunServer.fetch(
        new Request("http://localhost/devices", {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            "x-server-secret": secret,
          },
          body: JSON.stringify({ enabled: true, fcmToken: "tok-timeout" }),
        }),
      );
      expect(regRes.status).toBe(201);
      const device = (
        (await regRes.json()) as { data: { id: string; apiKey: string } }
      ).data;
      await gateway.control.grant(device.id, ["sms", "data"]);

      // 1. Slowloris non-stream JSON body exceeding bodyReadTimeoutMs (80ms) returns 408 JSON cleanly!
      const slowJsonReply = await new Promise<string>((resolve, reject) => {
        const chunks: Buffer[] = [];
        let done = false;
        const finish = () => {
          if (done) return;
          done = true;
          if (!sock.destroyed) sock.destroy();
          resolve(Buffer.concat(chunks).toString("utf8"));
        };
        const sock = net.createConnection(
          { host: "127.0.0.1", port: nodePort },
          () => {
            sock.write(
              `POST /devices/${device.id}/receive-sms HTTP/1.1\r\n` +
                `Host: localhost\r\n` +
                `x-api-key: ${device.apiKey}\r\n` +
                `Content-Type: application/json\r\n` +
                `Content-Length: 50\r\n\r\n` +
                `{"sender":"+1"`,
            );
          },
        );
        sock.on("data", (c) => {
          chunks.push(c);
          const text = Buffer.concat(chunks).toString("utf8");
          if (text.includes('"Request timeout"')) finish();
        });
        sock.on("end", finish);
        sock.on("close", finish);
        sock.on("error", (err) => {
          if (chunks.length > 0) finish();
          else reject(err);
        });
      });
      expect(slowJsonReply).toMatch(/^HTTP\/1\.1 408 /);
      expect(slowJsonReply).toContain('"Request timeout"');

      // 2. Hitting /devices/:id/streams/:streamId zeroes Node's default 300_000 requestTimeout
      // and transfers slow streaming chunks extending well past bodyReadTimeoutMs (80ms)!
      const streamId = "stream_timeout_check_0001";
      const getPromise = fetch(
        `http://127.0.0.1:${nodePort}/devices/${device.id}/streams/${streamId}`,
        {
          method: "GET",
          headers: { "x-server-secret": secret, Connection: "close" },
        },
      );

      const putReply = await new Promise<{ status: number; body: string }>(
        (resolve, reject) => {
          const putReq = httpRequest(
            {
              host: "127.0.0.1",
              port: nodePort,
              method: "PUT",
              path: `/devices/${device.id}/streams/${streamId}`,
              headers: {
                "x-api-key": device.apiKey,
                "Content-Type": "application/octet-stream",
                "Content-Length": "8",
                Connection: "close",
              },
            },
            (res) => {
              const chunks: Buffer[] = [];
              res.on("data", (c) => chunks.push(Buffer.from(c)));
              res.on("end", () =>
                resolve({
                  status: res.statusCode ?? 0,
                  body: Buffer.concat(chunks).toString("utf8"),
                }),
              );
            },
          );
          putReq.on("error", reject);
          putReq.write("abcd");
          // Wait 160ms (> 2x bodyReadTimeoutMs) before sending second half of stream!
          setTimeout(() => {
            putReq.end("efgh");
          }, 160);
        },
      );

      expect(nodeServer.requestTimeout).toBe(0);
      expect(putReply.status).toBe(200);
      expect(JSON.parse(putReply.body)).toEqual({
        data: { streamId, bytes: 8 },
      });
      const getRes = await getPromise;
      expect(getRes.status).toBe(200);
      expect(await getRes.text()).toBe("abcdefgh");
    } finally {
      gateway.stop();
      await bunServer.stop(true);
      nodeServer.closeAllConnections?.();
      await new Promise<void>((resolve) => nodeServer.close(() => resolve()));
      await pg.close();
    }
  },
  20_000,
);

test(
  "POST /devices/{id}/commands (voice.dial & sms.send) preserves idempotency across lost-COMMIT replies and >100-command ring eviction without double execution",
  async () => {
    const { pg, db } = await createPgliteDb();
    const fcmSpy = spyOn(FcmClient.prototype, "sendEach").mockImplementation(
      async (msgs) => ({
        successCount: msgs.length,
        failureCount: 0,
        responses: msgs.map(() => ({ success: true, messageId: "fcm-wake" })),
      }),
    );

    const secret = "cmd-lost-commit-eviction-secret";
    const stores = createStores(db);
    const rawState = createStateStore(db);

    let loseNextDeviceCommitOnly = false;
    let loseNextDeviceCommitAndOutageReadBack = false;
    let readBackDropsRemaining = 0;
    let failBeforeDeviceCommitOnce = false;

    const flakyState: StateStore = {
      async transact(key, mutate) {
        if (key.startsWith("device:")) {
          if (readBackDropsRemaining > 0) {
            readBackDropsRemaining--;
            throw new Error("DB unreachable during read-back");
          }
          if (failBeforeDeviceCommitOnce) {
            failBeforeDeviceCommitOnce = false;
            throw new Error("Connection reset before BEGIN/COMMIT");
          }
          if (loseNextDeviceCommitOnly) {
            loseNextDeviceCommitOnly = false;
            await rawState.transact(key, mutate);
            throw new Error("Socket closed while reading COMMIT reply");
          }
          if (loseNextDeviceCommitAndOutageReadBack) {
            loseNextDeviceCommitAndOutageReadBack = false;
            readBackDropsRemaining = 2;
            await rawState.transact(key, mutate);
            throw new Error("Socket closed after COMMIT before total outage");
          }
        }
        return rawState.transact(key, mutate);
      },
      read(key, view) {
        return rawState.read(key, view);
      },
    };

    const gateway = createGateway({
      stores,
      state: flakyState,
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
        fcmToken: "tok-cmd-idemp",
      });
      expect(regRes.status).toBe(201);
      const device = (
        (await regRes.json()) as { data: { id: string; apiKey: string } }
      ).data;
      await gateway.control.grant(device.id, ["sms", "voice", "signals"]);

      // 1. Pre-commit drop on POST /devices/{id}/commands: locked read-back proves uncommitted,
      // cleans up idempKey so different params or a clean retry is not poisoned.
      failBeforeDeviceCommitOnce = true;
      const preDropRes = await req(`/devices/${device.id}/commands`, "POST", {
        type: "voice.dial",
        params: { number: "+15559000001", mode: "raw" },
        idempotencyKey: "pre-drop-dial",
      });
      expect(preDropRes.status).toBe(500);
      expect(await gateway.control.pending(device.id)).toHaveLength(0);

      // 2. voice.dial with lost COMMIT reply + immediate locked read-back recovery -> 202 Accepted + FCM wake!
      fcmSpy.mockClear();
      loseNextDeviceCommitOnly = true;
      const dialAttempt1 = await req(`/devices/${device.id}/commands`, "POST", {
        type: "voice.dial",
        params: { number: "+15559000011", mode: "raw" },
        idempotencyKey: "dial-key-A",
      });
      expect(dialAttempt1.status).toBe(202);
      const dialRecord1 = ((await dialAttempt1.json()) as { data: any }).data;
      expect(dialRecord1.status).toBe("pending");
      expect(fcmSpy).toHaveBeenCalledTimes(1);

      // 3. sms.send via POST /devices/{id}/commands with lost COMMIT reply AND read-back outage (500 to caller,
      // while Command A actually committed in device:<id> and idempKey was preserved!).
      const smsCmdId = crypto.randomUUID();
      const smsBatchId = crypto.randomUUID();
      loseNextDeviceCommitAndOutageReadBack = true;
      const smsAttempt1 = await req(`/devices/${device.id}/commands`, "POST", {
        type: "sms.send",
        params: {
          smsId: smsCmdId,
          smsBatchId,
          message: "once only",
          recipients: ["+15559000022"],
        },
        idempotencyKey: "sms-key-A",
        ttlMs: 86400000,
      });
      expect(smsAttempt1.status).toBe(500);

      // Both voice.dial and sms.send committed in pending queue! Phone executes and completes both.
      const pendingBeforeExec = await gateway.control.pending(device.id);
      expect(pendingBeforeExec).toHaveLength(2);
      const decodedEnvelopes = pendingBeforeExec.map((d) =>
        JSON.parse(Buffer.from(d.payload, "base64url").toString("utf8")),
      );
      const committedSmsEnvelope = decodedEnvelopes.find(
        (e) => e.idempotencyKey === "sms-key-A",
      );
      expect(committedSmsEnvelope).toBeDefined();

      await gateway.control.complete(device.id, {
        commandId: dialRecord1.id,
        status: "succeeded",
        result: { dialed: true },
      });
      await gateway.control.complete(device.id, {
        commandId: committedSmsEnvelope.id,
        status: "succeeded",
        result: { dispatched: true },
      });

      // Execute and complete 120 subsequent commands so BOTH Command As are evicted from s.commands!
      for (let i = 0; i < 120; i++) {
        const filler = await gateway.control.submit(device.id, {
          type: "signals.status",
          params: {},
          idempotencyKey: `filler-evict-${i}`,
        });
        await gateway.control.complete(device.id, {
          commandId: filler.id,
          status: "succeeded",
          result: { idx: i },
        });
      }

      // Confirm both Command As were genuinely evicted from s.commands (GET /commands/:id returns 404).
      expect(
        (await req(`/devices/${device.id}/commands/${dialRecord1.id}`)).status,
      ).toBe(404);
      expect(
        (
          await req(
            `/devices/${device.id}/commands/${committedSmsEnvelope.id}`,
          )
        ).status,
      ).toBe(404);
      expect(await gateway.control.pending(device.id)).toHaveLength(0);

      // Retry BOTH commands with the same idempotencyKey:
      // Must return each Command A's original ID with status: "succeeded", queue 0 duplicate commands, and send 0 FCM wakes!
      fcmSpy.mockClear();
      const dialRetry = await req(`/devices/${device.id}/commands`, "POST", {
        type: "voice.dial",
        params: { number: "+15559000011", mode: "raw" },
        idempotencyKey: "dial-key-A",
      });
      expect(dialRetry.status).toBe(202);
      const dialRetryBody = ((await dialRetry.json()) as { data: any }).data;
      expect(dialRetryBody.id).toBe(dialRecord1.id);
      expect(dialRetryBody.status).toBe("succeeded");
      expect("evictedCommands" in dialRetryBody).toBe(false);

      const smsRetry = await req(`/devices/${device.id}/commands`, "POST", {
        type: "sms.send",
        params: {
          smsId: smsCmdId,
          smsBatchId,
          message: "once only",
          recipients: ["+15559000022"],
        },
        idempotencyKey: "sms-key-A",
        ttlMs: 86400000,
      });
      expect(smsRetry.status).toBe(202);
      const smsRetryBody = ((await smsRetry.json()) as { data: any }).data;
      expect(smsRetryBody.id).toBe(committedSmsEnvelope.id);
      expect(smsRetryBody.status).toBe("succeeded");

      expect(await gateway.control.pending(device.id)).toHaveLength(0);
      expect(fcmSpy).toHaveBeenCalledTimes(0);

      // Retrying either evicted idempotencyKey with different params MUST return 409 Conflict!
      const dialConflict = await req(`/devices/${device.id}/commands`, "POST", {
        type: "voice.dial",
        params: { number: "+15559999999", mode: "raw" },
        idempotencyKey: "dial-key-A",
      });
      expect(dialConflict.status).toBe(409);

      const smsConflict = await req(`/devices/${device.id}/commands`, "POST", {
        type: "sms.send",
        params: {
          smsId: smsCmdId,
          smsBatchId,
          message: "mutated text",
          recipients: ["+15559000022"],
        },
        idempotencyKey: "sms-key-A",
        ttlMs: 86400000,
      });
      expect(smsConflict.status).toBe(409);

      // Verify GET /capabilities and publicData never leak evictedCommands
      const capRes = await req(`/devices/${device.id}/capabilities`);
      expect(capRes.status).toBe(200);
      const capJson = await capRes.text();
      expect(capJson).not.toContain("evictedCommands");
      expect(
        "evictedCommands" in
          publicData({ id: "x", evictedCommands: [{ id: "y" }] }),
      ).toBe(false);
    } finally {
      gateway.stop();
      fcmSpy.mockRestore();
      await pg.close();
    }
  },
  25_000,
);

test(
  "POST /devices/{id}/events & WS {kind:'event'} enqueue device-event webhooks atomically, recover lost-COMMIT & failed webhook writes on replay without duplicates, and strip private fields",
  async () => {
    const { pg, db } = await createPgliteDb();
    const secret = "atomic-device-event-webhook-secret";
    const baseStores = createStores(db);
    const rawState = createStateStore(db);

    let loseAtomicEventCommitOnce = false;
    let loseAtomicCommitWithReadBackOutage = false;
    let eventReadBackDrops = 0;

    const flakyAtomicState: StateStore = {
      transact(key, mutate) {
        if (key.startsWith("device:") && eventReadBackDrops > 0) {
          eventReadBackDrops--;
          return Promise.reject(new Error("Read-back connection down"));
        }
        return rawState.transact(key, mutate);
      },
      async transactWithDeviceEventWebhook(key, webhooks, mutate) {
        if (key.startsWith("device:") && loseAtomicEventCommitOnce) {
          loseAtomicEventCommitOnce = false;
          await rawState.transactWithDeviceEventWebhook!(key, webhooks, mutate);
          throw new Error("Socket closed while reading atomic event COMMIT");
        }
        if (key.startsWith("device:") && loseAtomicCommitWithReadBackOutage) {
          loseAtomicCommitWithReadBackOutage = false;
          eventReadBackDrops = 2;
          await rawState.transactWithDeviceEventWebhook!(key, webhooks, mutate);
          throw new Error("Socket closed after COMMIT before read-back outage");
        }
        return rawState.transactWithDeviceEventWebhook!(key, webhooks, mutate);
      },
      read(key, view) {
        return rawState.read(key, view);
      },
    };

    const observed: Array<{ deviceId: string; event: DeviceEvent }> = [];
    const gateway = createGateway({
      stores: baseStores,
      state: flakyAtomicState,
      serverSecret: secret,
      fcm: { projectId: "test-proj", clientEmail: "c", privateKey: "k" },
      onDeviceEvent: (deviceId, event) => {
        observed.push({ deviceId, event });
      },
    });

    const server = await serveBun(gateway, {
      hostname: "127.0.0.1",
      port: 0,
    });

    const req = (
      path: string,
      method = "GET",
      body?: unknown,
      apiKey?: string,
    ) =>
      fetch(new URL(path, server.url), {
        method,
        headers: {
          "Content-Type": "application/json",
          ...(apiKey ? { "x-api-key": apiKey } : { "x-server-secret": secret }),
        },
        body: body === undefined ? undefined : JSON.stringify(body),
      });

    try {
      const regRes = await req("/devices", "POST", {
        enabled: true,
        fcmToken: "tok-evt-wh",
      });
      expect(regRes.status).toBe(201);
      const device = (
        (await regRes.json()) as { data: { id: string; apiKey: string } }
      ).data;
      await gateway.control.grant(device.id, ["notifications", "signals"]);

      const subRes = await req("/webhooks", "POST", {
        deliveryUrl: "https://example.com/device-events",
        signingSecret: "device-event-signing-secret",
        events: ["notifications.posted", "signals.status"],
      });
      expect(subRes.status).toBe(201);
      const sub = ((await subRes.json()) as { data: { id: string } }).data;

      // 1A. Lost COMMIT reply on POST /devices/{id}/events (recovered immediately via read-back) + retry ->
      // 200 OK, exactly 1 WebhookNotification row, onDeviceEvent fired once, no private fields!
      const httpLostId1 = crypto.randomUUID();
      loseAtomicEventCommitOnce = true;
      const evRes1 = await req(
        `/devices/${device.id}/events`,
        "POST",
        {
          id: httpLostId1,
          type: "notifications.posted",
          data: { key: "0|com.app|1", packageName: "com.app", postTime: 100 },
        },
        device.apiKey,
      );
      expect(evRes1.status).toBe(200);
      const evRes1Text = await evRes1.text();
      expect(evRes1Text).not.toContain("webhooksEnqueued");
      expect(evRes1Text).not.toContain("evictedCommands");

      const evRes1Retry = await req(
        `/devices/${device.id}/events`,
        "POST",
        {
          id: httpLostId1.toUpperCase(),
          type: "notifications.posted",
          data: { key: "0|com.app|1", packageName: "com.app", postTime: 100 },
        },
        device.apiKey,
      );
      expect(evRes1Retry.status).toBe(200);
      const notifsAfter1 = await baseStores.webhooks.listNotifications({
        webhookSubscriptionId: sub.id,
      });
      expect(
        notifsAfter1.data.filter(
          (n) => (n.payload as any)?.eventId === httpLostId1,
        ),
      ).toHaveLength(1);
      expect(observed.filter((o) => o.event.id === httpLostId1)).toHaveLength(
        1,
      );

      // 1B. Lost COMMIT reply + read-back outage (returns 500 on attempt 1) -> retry on attempt 2 returns 200
      // with EXACTLY 1 WebhookNotification row and onDeviceEvent fired once!
      const httpLostId2 = crypto.randomUUID();
      loseAtomicCommitWithReadBackOutage = true;
      const evRes2Fail = await req(
        `/devices/${device.id}/events`,
        "POST",
        {
          id: httpLostId2,
          type: "notifications.posted",
          data: { key: "0|com.app|2", packageName: "com.app", postTime: 200 },
        },
        device.apiKey,
      );
      expect(evRes2Fail.status).toBe(500);

      const evRes2Retry = await req(
        `/devices/${device.id}/events`,
        "POST",
        {
          id: httpLostId2,
          type: "notifications.posted",
          data: { key: "0|com.app|2", packageName: "com.app", postTime: 200 },
        },
        device.apiKey,
      );
      expect(evRes2Retry.status).toBe(200);
      const notifsAfter2 = await baseStores.webhooks.listNotifications({
        webhookSubscriptionId: sub.id,
      });
      expect(
        notifsAfter2.data.filter(
          (n) => (n.payload as any)?.eventId === httpLostId2,
        ),
      ).toHaveLength(1);
      expect(observed.filter((o) => o.event.id === httpLostId2)).toHaveLength(
        1,
      );

      // 2A. SQL trigger failure on webhook_notifications inside SAVEPOINT on attempt 1 (returns 200,
      // commits event with webhooksEnqueued=false, fires onDeviceEvent once, 0 webhook rows) ->
      // drop trigger & replay on attempt 2 -> returns 200, backfills EXACTLY 1 webhook row, onDeviceEvent NOT re-fired!
      await pg.exec(`
        CREATE OR REPLACE FUNCTION simp_fail_wh_insert() RETURNS trigger AS $$
        BEGIN
          RAISE EXCEPTION 'simulated webhook_notifications constraint error';
        END;
        $$ LANGUAGE plpgsql;
        CREATE TRIGGER trg_fail_wh_insert
          BEFORE INSERT ON webhook_notifications
          FOR EACH ROW EXECUTE FUNCTION simp_fail_wh_insert();
      `);

      const savepointEventId = crypto.randomUUID();
      const spAttempt1 = await req(
        `/devices/${device.id}/events`,
        "POST",
        {
          id: savepointEventId,
          type: "signals.status",
          data: {
            collectedAt: 300,
            reason: "battery",
            battery: { level: 80 },
            network: { connected: true },
            sims: [],
          },
        },
        device.apiKey,
      );
      expect(spAttempt1.status).toBe(200);
      expect(
        observed.filter((o) => o.event.id === savepointEventId),
      ).toHaveLength(1);
      expect(
        (
          await baseStores.webhooks.listNotifications({
            webhookSubscriptionId: sub.id,
          })
        ).data.filter((n) => (n.payload as any)?.eventId === savepointEventId),
      ).toHaveLength(0);

      await pg.exec(`
        DROP TRIGGER trg_fail_wh_insert ON webhook_notifications;
        DROP FUNCTION simp_fail_wh_insert();
      `);

      const spAttempt2 = await req(
        `/devices/${device.id}/events`,
        "POST",
        {
          id: savepointEventId,
          type: "signals.status",
          data: {
            collectedAt: 300,
            reason: "battery",
            battery: { level: 80 },
            network: { connected: true },
            sims: [],
          },
        },
        device.apiKey,
      );
      expect(spAttempt2.status).toBe(200);
      expect(
        (
          await baseStores.webhooks.listNotifications({
            webhookSubscriptionId: sub.id,
          })
        ).data.filter((n) => (n.payload as any)?.eventId === savepointEventId),
      ).toHaveLength(1);
      expect(
        observed.filter((o) => o.event.id === savepointEventId),
      ).toHaveLength(1);

      // 2B. WebSocket {kind:"event"} with lost COMMIT reply -> acked cleanly and produces EXACTLY 1 webhook row!
      const wsUrl = new URL(
        `/devices/${device.id}/socket`,
        server.url,
      ).toString().replace(/^http/, "ws");
      const ws = new WebSocket(wsUrl, {
        headers: { "x-api-key": device.apiKey },
      } as any);
      const wsMessages: any[] = [];
      let wsWaiter: ((msg: any) => void) | undefined;
      ws.onmessage = (ev) => {
        const parsed = JSON.parse(String(ev.data));
        if (wsWaiter) {
          const resolve = wsWaiter;
          wsWaiter = undefined;
          resolve(parsed);
        } else {
          wsMessages.push(parsed);
        }
      };
      const nextWs = () =>
        wsMessages.length > 0
          ? Promise.resolve(wsMessages.shift()!)
          : new Promise<any>((resolve) => {
              wsWaiter = resolve;
            });
      await new Promise<void>((resolve, reject) => {
        ws.onopen = () => resolve();
        ws.onerror = (e) => reject(e);
      });

      ws.send(
        JSON.stringify({
          kind: "hello",
          capabilities: ["notifications", "signals"],
          health: {},
        }),
      );
      expect((await nextWs()).kind).toBe("ready");

      const wsLostId = crypto.randomUUID();
      loseAtomicEventCommitOnce = true;
      ws.send(
        JSON.stringify({
          kind: "event",
          id: wsLostId,
          type: "notifications.posted",
          data: { key: "0|com.app|ws", packageName: "com.app", postTime: 400 },
        }),
      );
      expect(await nextWs()).toEqual({ kind: "event.ack", id: wsLostId });

      // Replay same WS event -> acked again, still EXACTLY 1 webhook row and 1 onDeviceEvent!
      ws.send(
        JSON.stringify({
          kind: "event",
          id: wsLostId,
          type: "notifications.posted",
          data: { key: "0|com.app|ws", packageName: "com.app", postTime: 400 },
        }),
      );
      expect(await nextWs()).toEqual({ kind: "event.ack", id: wsLostId });
      ws.close();

      expect(
        (
          await baseStores.webhooks.listNotifications({
            webhookSubscriptionId: sub.id,
          })
        ).data.filter((n) => (n.payload as any)?.eventId === wsLostId),
      ).toHaveLength(1);
      expect(observed.filter((o) => o.event.id === wsLostId)).toHaveLength(1);

      // 2C. Non-coupled / wrapped WebhookStore failure on attempt 1 (200 OK) + replay on attempt 2 (200 OK) ->
      // deduplicates already-enqueued subscriber and backfills failed subscriber -> 1 row per subscriber, 1 onDeviceEvent!
      const sub2Res = await req("/webhooks", "POST", {
        deliveryUrl: "https://example.com/device-events-2",
        signingSecret: "device-event-signing-secret-2",
        events: ["notifications.posted"],
      });
      expect(sub2Res.status).toBe(201);
      const sub2 = ((await sub2Res.json()) as { data: { id: string } }).data;

      let failSub2Once = true;
      const wrappedWebhooks: WebhookStore = {
        ...baseStores.webhooks,
        async createNotification(inp) {
          if (failSub2Once && inp.webhookSubscriptionId === sub2.id) {
            failSub2Once = false;
            throw new Error("Transient webhook insert failure on sub2");
          }
          return baseStores.webhooks.createNotification(inp);
        },
      };
      const observedWrapped: DeviceEvent[] = [];
      const wrappedGateway = createGateway({
        stores: { ...baseStores, webhooks: wrappedWebhooks },
        state: rawState,
        serverSecret: secret,
        fcm: { projectId: "test-proj", clientEmail: "c", privateKey: "k" },
        onDeviceEvent: (_devId, ev) => {
          observedWrapped.push(ev);
        },
      });
      try {
        const partialFailId = crypto.randomUUID();
        const wrapRes1 = await wrappedGateway.handle(
          new Request(`http://localhost/devices/${device.id}/events`, {
            method: "POST",
            headers: {
              "Content-Type": "application/json",
              "x-api-key": device.apiKey,
            },
            body: JSON.stringify({
              id: partialFailId,
              type: "notifications.posted",
              data: {
                key: "0|com.app|wrap",
                packageName: "com.app",
                postTime: 500,
              },
            }),
          }),
        );
        expect(wrapRes1.status).toBe(200);
        expect(observedWrapped).toHaveLength(1);
        // Sub 1 succeeded on attempt 1, sub 2 failed on attempt 1
        expect(
          (
            await baseStores.webhooks.listNotifications({
              webhookSubscriptionId: sub.id,
            })
          ).data.filter((n) => (n.payload as any)?.eventId === partialFailId),
        ).toHaveLength(1);
        expect(
          (
            await baseStores.webhooks.listNotifications({
              webhookSubscriptionId: sub2.id,
            })
          ).data.filter((n) => (n.payload as any)?.eventId === partialFailId),
        ).toHaveLength(0);

        // Replay attempt 2 -> backfills sub 2 without duplicating sub 1, and does NOT re-fire onDeviceEvent!
        const wrapRes2 = await wrappedGateway.handle(
          new Request(`http://localhost/devices/${device.id}/events`, {
            method: "POST",
            headers: {
              "Content-Type": "application/json",
              "x-api-key": device.apiKey,
            },
            body: JSON.stringify({
              id: partialFailId,
              type: "notifications.posted",
              data: {
                key: "0|com.app|wrap",
                packageName: "com.app",
                postTime: 500,
              },
            }),
          }),
        );
        expect(wrapRes2.status).toBe(200);
        expect(observedWrapped).toHaveLength(1);
        expect(
          (
            await baseStores.webhooks.listNotifications({
              webhookSubscriptionId: sub.id,
            })
          ).data.filter((n) => (n.payload as any)?.eventId === partialFailId),
        ).toHaveLength(1);
        expect(
          (
            await baseStores.webhooks.listNotifications({
              webhookSubscriptionId: sub2.id,
            })
          ).data.filter((n) => (n.payload as any)?.eventId === partialFailId),
        ).toHaveLength(1);
      } finally {
        wrappedGateway.stop();
      }

      // 3. Verify webhooksEnqueued and evictedCommands NEVER appear in GET /events, GET /capabilities, or observer payloads!
      const getEventsRes = await req(`/devices/${device.id}/events?after=0`);
      expect(getEventsRes.status).toBe(200);
      const getEventsRaw = await getEventsRes.text();
      expect(getEventsRaw).not.toContain("webhooksEnqueued");
      expect(getEventsRaw).not.toContain("evictedCommands");

      const getCapsRes = await req(`/devices/${device.id}/capabilities`);
      expect(getCapsRes.status).toBe(200);
      const getCapsRaw = await getCapsRes.text();
      expect(getCapsRaw).not.toContain("webhooksEnqueued");
      expect(getCapsRaw).not.toContain("evictedCommands");

      for (const item of observed) {
        expect("webhooksEnqueued" in (item.event as any)).toBe(false);
      }
      expect(
        "webhooksEnqueued" in
          publicData({ id: "e1", webhooksEnqueued: true }),
      ).toBe(false);
    } finally {
      gateway.stop();
      await server.stop(true);
      await pg.close();
    }
  },
  25_000,
);
