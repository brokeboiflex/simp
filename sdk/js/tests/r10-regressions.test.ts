import { expect, spyOn, test } from "bun:test";
import { readFileSync } from "node:fs";
import * as net from "node:net";
import { join, resolve } from "node:path";
import { PGlite } from "@electric-sql/pglite";
import { drizzle as drizzlePglite } from "drizzle-orm/pglite";
import { sql } from "drizzle-orm";
import {
  createPostgresClient,
  createStateStore,
  createStores,
  openPostgresAdapter,
} from "../adapters/drizzle";
import { sms as smsTable } from "../adapters/drizzle/schema";
import { createGateway, FcmClient, publicData } from "../src";

const SDK_JS_DIR = resolve(import.meta.dir, "..");
const SCHEMA_SQL_PATH = join(SDK_JS_DIR, "schema.sql");

const ADMIN_PG_URL =
  process.env.SIMP_TEST_DATABASE_URL ??
  "postgresql://simp:simp@127.0.0.1:55439/postgres";

function buildDbUrl(baseUrl: string, dbName: string): string {
  const u = new URL(baseUrl);
  u.pathname = `/${dbName}`;
  return u.toString();
}

async function detectLivePostgres(): Promise<boolean> {
  if (process.env.SIMP_TEST_DATABASE_URL) return true;
  const probe = createPostgresClient(ADMIN_PG_URL, {
    max: 1,
    connect_timeout: 2,
  });
  try {
    const rows = await probe`SELECT 1 AS ok`;
    return rows[0]?.ok === 1;
  } catch {
    return false;
  } finally {
    await probe.end({ timeout: 1 }).catch(() => {});
  }
}

const HAS_LIVE_POSTGRES = await detectLivePostgres();

async function createPgliteDb() {
  const pg = new PGlite();
  const sqlText = readFileSync(SCHEMA_SQL_PATH, "utf8").replace(
    /^\s*create extension\b[^\n]*;\s*$/gim,
    "",
  );
  await pg.exec(sqlText);
  return { pg, db: drizzlePglite(pg) };
}

test.skipIf(!HAS_LIVE_POSTGRES)(
  "R10 Defect 1A: saturated max:2 createPostgresClient pool + queued client.reserve() under pg_terminate_backend settles in < 2s across 10/10 runs",
  async () => {
    const scratchDb = `simp_r10_res_${crypto.randomUUID().replace(/-/g, "").slice(0, 12)}`;
    const adminSql = createPostgresClient(ADMIN_PG_URL, { max: 2 });

    try {
      await adminSql.unsafe(`CREATE DATABASE "${scratchDb}"`);
      const dbUrl = buildDbUrl(ADMIN_PG_URL, scratchDb);

      for (let run = 0; run < 10; run++) {
        const pool = createPostgresClient(dbUrl, {
          max: 2,
          fetch_types: run % 2 === 0,
          connect_timeout: 3,
          backoff: () => 0.02,
        });

        try {
          // Saturate both pool slots with active pg_sleep(5) queries
          const slow1 = pool.unsafe("SELECT pg_sleep(5)");
          const slow2 = pool.unsafe("SELECT pg_sleep(5)");
          const slow1Handled = slow1.then(
            () => "ok",
            () => "killed",
          );
          const slow2Handled = slow2.then(
            () => "ok",
            () => "killed",
          );

          // Wait until both backends are actively visible in pg_stat_activity
          const activeDeadline = Date.now() + 2_000;
          while (Date.now() < activeDeadline) {
            const active = await adminSql.unsafe(
              `SELECT count(*)::int AS c FROM pg_stat_activity WHERE datname = $1 AND state = 'active' AND query LIKE '%pg_sleep%'`,
              [scratchDb],
            );
            if ((active[0]?.c ?? 0) >= 2) break;
            await Bun.sleep(15);
          }

          // On odd runs, also queue a fast query ahead of reserve() to exercise onopen queue ordering
          const aheadHandled =
            run % 2 === 1
              ? pool.unsafe("SELECT 1 AS ok").then(
                  () => "ok",
                  () => "killed",
                )
              : Promise.resolve("skipped");

          const startedAt = Date.now();
          const reserveOutcomePromise = pool
            .reserve()
            .then(async (reserved) => {
              try {
                const rows = await reserved`SELECT 42::int AS answer`;
                expect(rows[0]?.answer).toBe(42);
              } finally {
                reserved.release();
              }
              return "resolved" as const;
            })
            .catch(() => "rejected" as const);

          // Terminate active backends in scratchDb while reserve() is queued/connecting
          await Bun.sleep(20);
          await adminSql.unsafe(
            `SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = $1 AND pid <> pg_backend_pid()`,
            [scratchDb],
          );

          let timer: ReturnType<typeof setTimeout> | undefined;
          const outcome = await Promise.race([
            reserveOutcomePromise,
            new Promise<"timeout">((r) => {
              timer = setTimeout(() => r("timeout"), 2_000);
              (timer as { unref?: () => void }).unref?.();
            }),
          ]).finally(() => {
            if (timer !== undefined) clearTimeout(timer);
          });

          const elapsedMs = Date.now() - startedAt;
          expect(outcome).not.toBe("timeout");
          expect(elapsedMs).toBeLessThan(2_000);

          await Promise.all([slow1Handled, slow2Handled, aheadHandled]);

          // Pool must remain healthy for subsequent queries
          const check = await pool`SELECT 1 AS ok`;
          expect(check[0]?.ok).toBe(1);
        } finally {
          await pool.end({ timeout: 1 }).catch(() => {});
        }
      }
    } finally {
      await adminSql
        .unsafe(
          `SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = $1 AND pid <> pg_backend_pid()`,
          [scratchDb],
        )
        .catch(() => {});
      await adminSql
        .unsafe(`DROP DATABASE IF EXISTS "${scratchDb}"`)
        .catch(() => {});
      await adminSql.end({ timeout: 2 }).catch(() => {});
    }
  },
  45_000,
);

test.skipIf(!HAS_LIVE_POSTGRES)(
  "R10 Defect 1B: 6 concurrent devices sending SMS under 4s pg_terminate_backend storm (every 250ms) never wedge acquireDispatchGuard; post-storm send-sms returns 200 OK in < 2s",
  async () => {
    const scratchDb = `simp_r10_storm_${crypto.randomUUID().replace(/-/g, "").slice(0, 12)}`;
    const adminSql = createPostgresClient(ADMIN_PG_URL, { max: 2 });
    const fcmSpy = spyOn(FcmClient.prototype, "sendEach").mockImplementation(
      async (msgs) => ({
        successCount: msgs.length,
        failureCount: 0,
        responses: msgs.map(() => ({ success: true, messageId: "fcm-r10" })),
      }),
    );

    let adapter: Awaited<ReturnType<typeof openPostgresAdapter>> | undefined;
    let gateway: ReturnType<typeof createGateway> | undefined;
    let blackholeServer: net.Server | undefined;

    try {
      await adminSql.unsafe(`CREATE DATABASE "${scratchDb}"`);
      const dbUrl = buildDbUrl(ADMIN_PG_URL, scratchDb);
      const setupSql = createPostgresClient(dbUrl, {
        max: 1,
        onnotice: () => {},
      });
      try {
        await setupSql.unsafe(readFileSync(SCHEMA_SQL_PATH, "utf8"));
      } finally {
        await setupSql.end({ timeout: 2 });
      }

      const secret = "r10-storm-secret";
      adapter = await openPostgresAdapter(dbUrl, {
        max: 4,
        connect_timeout: 3,
        backoff: () => 0.02,
      });
      gateway = createGateway({
        stores: adapter.stores,
        state: adapter.state,
        serverSecret: secret,
        fcm: { projectId: "r10-proj", clientEmail: "c", privateKey: "k" },
      });

      const req = (path: string, method = "GET", body?: unknown) =>
        gateway!.handle(
          new Request(`http://localhost${path}`, {
            method,
            headers: {
              "Content-Type": "application/json",
              "x-server-secret": secret,
            },
            body: body === undefined ? undefined : JSON.stringify(body),
          }),
        );

      // Register 6 concurrent sender devices
      const devices: Array<{ id: string; apiKey: string }> = [];
      for (let i = 0; i < 6; i++) {
        const res = await req("/devices", "POST", {
          enabled: true,
          fcmToken: `tok-storm-${i}`,
        });
        expect(res.status).toBe(201);
        devices.push(((await res.json()) as any).data);
      }

      let stormActive = true;
      const workers = devices.map((dev, workerIdx) =>
        (async () => {
          let seq = 0;
          while (stormActive) {
            seq++;
            let timer: ReturnType<typeof setTimeout> | undefined;
            try {
              await Promise.race([
                req(`/devices/${dev.id}/send-sms`, "POST", {
                  message: `storm #${workerIdx}-${seq}`,
                  recipients: [
                    `+15551${workerIdx}${String(seq % 10000).padStart(4, "0")}`,
                  ],
                }),
                new Promise((_, rej) => {
                  timer = setTimeout(
                    () => rej(new Error("worker request cap")),
                    6_000,
                  );
                  (timer as { unref?: () => void }).unref?.();
                }),
              ]);
            } catch {
              // Transient 57P01 errors during active backend kills are expected.
            } finally {
              if (timer !== undefined) clearTimeout(timer);
            }
            await Bun.sleep(15);
          }
        })(),
      );

      // Kill active/idle backends every 250ms for 4s (16 waves)
      const stormStart = Date.now();
      let waves = 0;
      while (Date.now() - stormStart < 4_000) {
        await Bun.sleep(250);
        waves++;
        await adminSql
          .unsafe(
            `SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = $1 AND pid <> pg_backend_pid()`,
            [scratchDb],
          )
          .catch(() => {});
      }
      expect(waves).toBeGreaterThanOrEqual(14);

      stormActive = false;
      await Promise.all(workers);

      // Register a brand-new device after the storm and verify POST /send-sms finishes in < 2s with 200 OK!
      const newDevRes = await req("/devices", "POST", {
        enabled: true,
        fcmToken: "tok-post-storm",
      });
      expect(newDevRes.status).toBe(201);
      const newDevice = ((await newDevRes.json()) as any).data;

      const postStormStart = Date.now();
      let postTimer: ReturnType<typeof setTimeout> | undefined;
      const postSendRes = await Promise.race([
        req(`/devices/${newDevice.id}/send-sms`, "POST", {
          message: "post-storm healthy SMS",
          recipients: ["+15559876543"],
        }),
        new Promise<never>((_, rej) => {
          postTimer = setTimeout(
            () => rej(new Error("post-storm send-sms hung > 2s")),
            2_000,
          );
          (postTimer as { unref?: () => void }).unref?.();
        }),
      ]).finally(() => {
        if (postTimer !== undefined) clearTimeout(postTimer);
      });

      const postStormElapsed = Date.now() - postStormStart;
      expect(postSendRes.status).toBe(200);
      expect(postStormElapsed).toBeLessThan(2_000);
      const postSentBody = ((await postSendRes.json()) as any).data;
      expect(postSentBody.smsIds).toHaveLength(1);
      expect(postSentBody.fcm.successCount).toBe(1);

      // Verify 0 leaked advisory locks remain after send-sms completes
      const remainingLocks =
        await adminSql`SELECT count(*)::int AS c FROM pg_locks l JOIN pg_database d ON d.oid = l.database WHERE d.datname = ${scratchDb} AND l.locktype = 'advisory'`;
      expect(remainingLocks[0]?.c).toBe(0);

      // Also verify strict 2_000ms graceful degradation when advisory lock backend blackholes TCP handshakes
      const sockets = new Set<net.Socket>();
      blackholeServer = net.createServer((sock) => {
        sockets.add(sock);
        sock.on("close", () => sockets.delete(sock));
      });
      await new Promise<void>((res) =>
        blackholeServer!.listen(0, "127.0.0.1", () => res()),
      );
      const bhPort = (blackholeServer.address() as net.AddressInfo).port;
      const bhSql = createPostgresClient(
        `postgresql://simp:simp@127.0.0.1:${bhPort}/${scratchDb}`,
        { max: 4, connect_timeout: 10 },
      );
      try {
        const bhStores = createStores({
          $client: bhSql,
          session: { client: bhSql },
        } as any);
        const degradeStart = Date.now();
        const noopRelease = await bhStores.sms.acquireDispatchGuard!(
          newDevice.id,
        );
        const degradeElapsed = Date.now() - degradeStart;
        expect(degradeElapsed).toBeLessThan(2_500);
        await noopRelease();
      } finally {
        for (const s of sockets) s.destroy();
        await bhSql.end({ timeout: 0 }).catch(() => {});
      }
    } finally {
      fcmSpy.mockRestore();
      gateway?.stop();
      if (blackholeServer) {
        await new Promise<void>((r) => blackholeServer!.close(() => r()));
      }
      await adapter?.sql.end({ timeout: 2 }).catch(() => {});
      await adminSql
        .unsafe(
          `SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = $1 AND pid <> pg_backend_pid()`,
          [scratchDb],
        )
        .catch(() => {});
      await adminSql
        .unsafe(`DROP DATABASE IF EXISTS "${scratchDb}"`)
        .catch(() => {});
      await adminSql.end({ timeout: 2 }).catch(() => {});
    }
  },
  45_000,
);

test(
  "R10 Defects 2 & 3: 50 events + 5 delayed-callback SMS + 2,200 bulk SMS + 20 events + 10 data.apps.list commands preserve all 5 SMS (0 false DISPATCH_INTERRUPTED), all 70 events, and all 10 commands while still failing genuine orphans",
  async () => {
    const { pg, db } = await createPgliteDb();
    const fcmSpy = spyOn(FcmClient.prototype, "sendEach").mockImplementation(
      async (msgs) => ({
        successCount: msgs.length,
        failureCount: 0,
        responses: msgs.map(() => ({ success: true, messageId: "fcm-r10-d23" })),
      }),
    );

    const secret = "r10-spillover-compaction-secret";
    const stores = createStores(db);
    const state = createStateStore(db);
    const failedSmsIds: Array<{ smsId: string; errorCode: string | null }> = [];
    const gateway = createGateway({
      stores,
      state,
      serverSecret: secret,
      fcm: { projectId: "r10-proj", clientEmail: "c", privateKey: "k" },
      onEvent: (ev, sms) => {
        if (ev === "message.failed") {
          failedSmsIds.push({ smsId: sms.id, errorCode: sms.errorCode ?? null });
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
        fcmToken: "tok-r10-2200",
      });
      expect(regRes.status).toBe(201);
      const device = (
        (await regRes.json()) as { data: { id: string; apiKey: string } }
      ).data;
      await gateway.control.grant(device.id, [
        "sms",
        "notifications",
        "signals",
        "data",
      ]);

      // 1. Publish 50 device events
      const expectedEventIds: string[] = [];
      for (let i = 0; i < 50; i++) {
        const evId = crypto.randomUUID();
        expectedEventIds.push(evId);
        const evRes = await req(
          `/devices/${device.id}/events`,
          "POST",
          {
            id: evId,
            type: "notifications.posted",
            data: {
              key: `0|com.app.early|${i}`,
              packageName: "com.app.early",
              postTime: 1710000000000 + i,
              title: `Early notification #${i}`,
            },
          },
          device.apiKey,
        );
        expect(evRes.status).toBe(200);
      }

      // 2. Send 5 initial SMS whose commands succeed on the phone while carrier PATCH /sms-status is delayed!
      const initialSendRes = await req(
        `/devices/${device.id}/send-sms`,
        "POST",
        {
          message: "delayed carrier callback SMS",
          recipients: [
            "+15550100001",
            "+15550100002",
            "+15550100003",
            "+15550100004",
            "+15550100005",
          ],
        },
      );
      expect(initialSendRes.status).toBe(200);
      const initialSent = (
        (await initialSendRes.json()) as {
          data: {
            smsBatchId: string;
            smsIds: string[];
            fcm: { responses: Array<{ messageId: string }> };
          };
        }
      ).data;
      expect(initialSent.smsIds).toHaveLength(5);

      for (const r of initialSent.fcm.responses) {
        const doneRes = await req(
          `/devices/${device.id}/results`,
          "POST",
          {
            commandId: r.messageId,
            status: "succeeded",
            result: { handedToRadio: true },
          },
          device.apiKey,
        );
        expect(doneRes.status).toBe(200);
      }

      // Age the 5 pending Sms rows 30s into the past (well beyond the 2s orphan cutoff)
      const thirtySecAgo = new Date(Date.now() - 30_000);
      await db
        .update(smsTable)
        .set({ requestedAt: thirtySecAgo, createdAt: thirtySecAgo })
        .where(sql`${smsTable.smsBatchId} = ${initialSent.smsBatchId}::uuid`);

      // 3. Send 2,200 more SMS via 11 send-bulk-sms batches of 200 and complete all commands!
      for (let b = 0; b < 11; b++) {
        const bulkRes = await req(
          `/devices/${device.id}/send-bulk-sms`,
          "POST",
          {
            messageTemplate: `high-volume batch ${b}`,
            messages: Array.from({ length: 200 }, (_, idx) => ({
              message: `high-volume batch ${b} msg ${idx}`,
              recipients: [
                `+15552${String(b).padStart(2, "0")}${String(idx).padStart(4, "0")}`,
              ],
            })),
          },
        );
        expect(bulkRes.status).toBe(200);
        const bulkData = (
          (await bulkRes.json()) as {
            data: {
              smsBatchId: string;
              smsIds: string[];
              fcm: { responses: Array<{ messageId: string }> };
            };
          }
        ).data;
        expect(bulkData.smsIds).toHaveLength(200);

        for (let idx = 0; idx < bulkData.fcm.responses.length; idx++) {
          const cmdId = bulkData.fcm.responses[idx]!.messageId;
          await gateway.control.complete(device.id, {
            commandId: cmdId,
            status: "succeeded",
            result: { ok: true },
          });
        }
      }

      // 4. Publish 20 more device events
      for (let i = 0; i < 20; i++) {
        const evId = crypto.randomUUID();
        expectedEventIds.push(evId);
        const evRes = await req(
          `/devices/${device.id}/events`,
          "POST",
          {
            id: evId,
            type: "notifications.posted",
            data: {
              key: `0|com.app.late|${i}`,
              packageName: "com.app.late",
              postTime: 1710005000000 + i,
              title: `Late notification #${i}`,
            },
          },
          device.apiKey,
        );
        expect(evRes.status).toBe(200);
      }

      // 5. Submit & complete 10 data.apps.list commands
      const appsListCmdIds: string[] = [];
      for (let i = 0; i < 10; i++) {
        const cmdRes = await req(`/devices/${device.id}/commands`, "POST", {
          type: "data.apps.list",
          params: { limit: 20, offset: i * 20 },
          idempotencyKey: `r10-apps-list-${i}`,
        });
        expect(cmdRes.status).toBe(202);
        const cmd = ((await cmdRes.json()) as { data: { id: string } }).data;
        appsListCmdIds.push(cmd.id);

        const completeRes = await req(
          `/devices/${device.id}/results`,
          "POST",
          {
            commandId: cmd.id,
            status: "succeeded",
            result: {
              apps: [{ packageName: `com.example.app${i}`, versionName: "1.0" }],
            },
          },
          device.apiKey,
        );
        expect(completeRes.status).toBe(200);
      }

      // 6. Insert 1 genuinely uncommitted pending SENT orphan row aged > 2s (15s ago)
      const fifteenSecAgo = new Date(Date.now() - 15_000);
      const genuineOrphan = await stores.sms.create({
        deviceId: device.id,
        message: "genuinely crashed before command commit",
        type: "SENT",
        recipient: "+15559998888",
        status: "pending",
        requestedAt: fifteenSecAgo,
      });
      await db
        .update(smsTable)
        .set({ createdAt: fifteenSecAgo })
        .where(sql`${smsTable.id} = ${genuineOrphan.id}::uuid`);

      // Verify steady-state device:<id> document size and spillover pages
      const stateDiag = await state.read(`device:${device.id}`, (raw) => ({
        docBytes: Buffer.byteLength(JSON.stringify(raw), "utf8"),
        l1Count: Array.isArray(raw.dispatchedSmsIds)
          ? raw.dispatchedSmsIds.length
          : 0,
        pagesCount: Array.isArray(raw.dispatchedSmsPages)
          ? raw.dispatchedSmsPages.length
          : 0,
        evictedCount: Array.isArray(raw.evictedCommands)
          ? raw.evictedCommands.length
          : 0,
        eventsCount: Array.isArray(raw.events) ? raw.events.length : 0,
        commandsCount: Array.isArray(raw.commands) ? raw.commands.length : 0,
      }));
      expect(stateDiag.pagesCount).toBe(14);
      expect(stateDiag.l1Count).toBeLessThan(200);
      expect(stateDiag.evictedCount).toBeLessThanOrEqual(300);
      expect(stateDiag.docBytes).toBeLessThan(300_000);

      // Verify recoverCommittedSmsCommands also finds spilled IDs in sms_dispatched:<id>:1
      const recoveredInitial =
        await gateway.control.recoverCommittedSmsCommands(
          device.id,
          initialSent.smsIds,
        );
      expect(recoveredInitial.size).toBe(5);

      // 7. Run GET /messages?type=sent & GET /sms-batch/:initialBatchId to trigger full orphan reconciliation!
      const listMsgsRes = await req(
        `/devices/${device.id}/messages?type=sent&limit=20`,
      );
      expect(listMsgsRes.status).toBe(200);

      const initialBatchRes = await req(
        `/devices/${device.id}/sms-batch/${initialSent.smsBatchId}`,
      );
      expect(initialBatchRes.status).toBe(200);
      const initialBatchBody = ((await initialBatchRes.json()) as any).data;
      expect(initialBatchBody.batch.status).toBe("pending");
      expect(initialBatchBody.batch.failureCount).toBe(0);
      for (const m of initialBatchBody.messages) {
        expect(m.status).toBe("pending");
        expect(m.errorCode).toBeNull();
      }

      // Meanwhile, the genuinely uncommitted orphan row IS reconciled to failed / DISPATCH_INTERRUPTED!
      const orphanRow = await stores.sms.getById(genuineOrphan.id);
      expect(orphanRow?.status).toBe("failed");
      expect(orphanRow?.errorCode).toBe("DISPATCH_INTERRUPTED");
      expect(failedSmsIds).toEqual([
        { smsId: genuineOrphan.id, errorCode: "DISPATCH_INTERRUPTED" },
      ]);

      // 8. Delayed carrier PATCH /sms-status (status: "SENT") arrives for all 5 initial SMS -> all 5 transition to "sent"!
      for (const smsId of initialSent.smsIds) {
        const patchRes = await req(
          `/devices/${device.id}/sms-status`,
          "PATCH",
          {
            smsId,
            smsBatchId: initialSent.smsBatchId,
            status: "SENT",
            sentAtInMillis: Date.now(),
          },
          device.apiKey,
        );
        expect(patchRes.status).toBe(200);
        const updated = await stores.sms.getById(smsId);
        expect(updated?.status).toBe("sent");
        expect(updated?.errorCode).toBeNull();
      }

      // 9. All 70 device events (50 + 20) are still readable via GET /devices/{id}/events!
      const eventsRes = await req(`/devices/${device.id}/events`);
      expect(eventsRes.status).toBe(200);
      const eventsText = await eventsRes.text();
      expect(eventsText).not.toContain("dispatchedSmsPages");
      expect(eventsText).not.toContain("dispatchedSmsNextPage");
      const eventsList = (JSON.parse(eventsText) as { data: Array<{ id: string; sequence: number }> }).data;
      expect(eventsList).toHaveLength(70);
      expect(eventsList.map((e) => e.id)).toEqual(expectedEventIds);
      expect(eventsList[0]?.sequence).toBe(1);
      expect(eventsList[69]?.sequence).toBe(70);

      // 10. All 10 completed data.apps.list commands are still readable (200 OK, never 404)!
      for (let i = 0; i < appsListCmdIds.length; i++) {
        const cmdGetRes = await req(
          `/devices/${device.id}/commands/${appsListCmdIds[i]}`,
        );
        expect(cmdGetRes.status).toBe(200);
        const cmdData = ((await cmdGetRes.json()) as any).data;
        expect(cmdData.id).toBe(appsListCmdIds[i]);
        expect(cmdData.type).toBe("data.apps.list");
        expect(cmdData.status).toBe("succeeded");
      }

      // Verify publicData strips dispatchedSmsPages & dispatchedSmsNextPage
      const stripped = publicData({
        id: "dev",
        dispatchedSmsPages: [{ page: 1, createdAt: 1 }],
        dispatchedSmsNextPage: 2,
      });
      expect("dispatchedSmsPages" in stripped).toBe(false);
      expect("dispatchedSmsNextPage" in stripped).toBe(false);
    } finally {
      gateway.stop();
      fcmSpy.mockRestore();
      await pg.close();
    }
  },
  60_000,
);

test(
  "R10 Defect 3 compaction priority: >700 KB state trims internal metadata FIRST before dropping any completed commands or retained events",
  async () => {
    const { pg, db } = await createPgliteDb();
    const secret = "r10-priority-secret";
    const stores = createStores(db);
    const state = createStateStore(db);
    const gateway = createGateway({
      stores,
      state,
      serverSecret: secret,
      fcm: { projectId: "r10-proj", clientEmail: "c", privateKey: "k" },
    });

    try {
      const registered = await gateway.control.register(
        { enabled: true, fcmToken: "tok-prio" },
        ["sms", "notifications", "data"],
      );
      const devId = registered.device.id;

      // Publish 85 large (~7.2 KB) events (~612 KB)
      const pad = "x".repeat(7_000);
      for (let i = 0; i < 85; i++) {
        await gateway.control.event(devId, {
          id: crypto.randomUUID(),
          type: "notifications.posted",
          data: {
            key: `0|com.heavy|${i}`,
            packageName: "com.heavy",
            postTime: 1710000000000 + i,
            body: pad,
          },
        });
      }

      // Submit & complete 15 data.apps.list commands
      const cmdIds: string[] = [];
      for (let i = 0; i < 15; i++) {
        const c = await gateway.control.submit(devId, {
          type: "data.apps.list",
          params: { limit: 10, offset: i },
          idempotencyKey: `prio-cmd-${i}`,
        });
        cmdIds.push(c.id);
        await gateway.control.complete(devId, {
          commandId: c.id,
          status: "succeeded",
          result: { ok: true, i },
        });
      }

      // Seed synthetic oversized internal metadata (~140 KB) so the next tx crosses 700,000 bytes,
      // plus expired evictedCommands entries that must be filtered out automatically.
      const futureExp = Date.now() + 300_000;
      const pastExp = Date.now() - 1_000;
      const seeded1500Ids = Array.from({ length: 1_500 }, () =>
        crypto.randomUUID(),
      );
      await state.transact(`device:${devId}`, (raw) => {
        raw.evictedCommands = [
          ...Array.from({ length: 50 }, (_, i) => ({
            id: crypto.randomUUID(),
            idempotencyKey: `expired-evicted-${i}`,
            type: "signals.status",
            scope: "signals",
            paramsHash: "a".repeat(64),
            createdAt: pastExp - 5_000,
            expiresAt: pastExp,
            status: "succeeded",
          })),
          ...Array.from({ length: 280 }, (_, i) => ({
            id: crypto.randomUUID(),
            idempotencyKey: `active-evicted-${i}`,
            type: "signals.status",
            scope: "signals",
            paramsHash: "b".repeat(64),
            createdAt: Date.now(),
            expiresAt: futureExp,
            status: "succeeded",
          })),
        ];
        raw.dispatchedSmsIds = [...seeded1500Ids];
      });

      // Trigger one more event (~7.2 KB) pushing raw above 700,000 bytes BEFORE internal trim + L2 spill
      await gateway.control.event(devId, {
        id: crypto.randomUUID(),
        type: "notifications.posted",
        data: {
          key: "0|com.heavy|85",
          packageName: "com.heavy",
          postTime: 1710000000085,
          body: pad,
        },
      });

      // Internal metadata was trimmed first (evictedCommands -> 100, 0 expired tombstones), while ALL 1,500
      // seeded dispatchedSmsIds were durably spilled to sms_dispatched:<devId>:<page> (ZERO lost IDs!),
      // dropping total bytes below 700,000 so ALL 86 events and ALL 15 completed commands survive intact!
      const after = await state.read(`device:${devId}`, (raw) => ({
        bytes: Buffer.byteLength(JSON.stringify(raw), "utf8"),
        evictedLen: (raw.evictedCommands ?? []).length,
        hasExpiredEvicted: (raw.evictedCommands ?? []).some(
          (e: any) => e.expiresAt <= Date.now(),
        ),
        dispatchedLen: (raw.dispatchedSmsIds ?? []).length,
        pagesLen: (raw.dispatchedSmsPages ?? []).length,
      }));
      expect(after.bytes).toBeLessThanOrEqual(700_000);
      expect(after.evictedLen).toBeLessThanOrEqual(100);
      expect(after.hasExpiredEvicted).toBe(false);
      expect(after.dispatchedLen).toBeLessThan(200);
      expect(after.pagesLen).toBe(9);
      expect(
        await gateway.control.filterOrphanSmsIds(devId, seeded1500Ids),
      ).toEqual([]);
      expect(
        (
          await gateway.control.recoverCommittedSmsCommands(
            devId,
            seeded1500Ids,
          )
        ).size,
      ).toBe(1_500);

      const retainedEvents = await gateway.control.events(devId);
      expect(retainedEvents).toHaveLength(86);
      for (const id of cmdIds) {
        const rec = await gateway.control.command(devId, id);
        expect(rec.status).toBe("succeeded");
      }
    } finally {
      gateway.stop();
      await pg.close();
    }
  },
  25_000,
);

test.skipIf(!HAS_LIVE_POSTGRES)(
  "R11 regression: 500 notifications.posted events (>700 KB device:<id>) + 12 x 60 send-sms (720 executed SMS with delayed carrier PATCH /sms-status) spill all IDs cleanly so 0 of 720 are marked failed / DISPATCH_INTERRUPTED",
  async () => {
    const scratchDb = `simp_r11_spill_${crypto.randomUUID().replace(/-/g, "").slice(0, 12)}`;
    const adminSql = createPostgresClient(ADMIN_PG_URL, { max: 2 });
    const fcmSpy = spyOn(FcmClient.prototype, "sendEach").mockImplementation(
      async (msgs) => ({
        successCount: msgs.length,
        failureCount: 0,
        responses: msgs.map(() => ({ success: true, messageId: "fcm-r11" })),
      }),
    );

    let adapter: Awaited<ReturnType<typeof openPostgresAdapter>> | undefined;
    let gateway: ReturnType<typeof createGateway> | undefined;

    try {
      await adminSql.unsafe(`CREATE DATABASE "${scratchDb}"`);
      const dbUrl = buildDbUrl(ADMIN_PG_URL, scratchDb);
      const setupSql = createPostgresClient(dbUrl, {
        max: 1,
        onnotice: () => {},
      });
      try {
        await setupSql.unsafe(readFileSync(SCHEMA_SQL_PATH, "utf8"));
      } finally {
        await setupSql.end({ timeout: 2 });
      }

      const secret = "r11-heavy-events-sms-secret";
      adapter = await openPostgresAdapter(dbUrl, { max: 4 });
      const failedSmsEvents: Array<{ smsId: string; errorCode: string | null }> =
        [];
      gateway = createGateway({
        stores: adapter.stores,
        state: adapter.state,
        serverSecret: secret,
        fcm: { projectId: "r11-proj", clientEmail: "c", privateKey: "k" },
        onEvent: (ev, sms) => {
          if (ev === "message.failed") {
            failedSmsEvents.push({
              smsId: sms.id,
              errorCode: sms.errorCode ?? null,
            });
          }
        },
      });

      const req = (
        path: string,
        method = "GET",
        body?: unknown,
        auth?: { apiKey?: string; enrollmentToken?: string },
      ) =>
        gateway!.handle(
          new Request(`http://localhost${path}`, {
            method,
            headers: {
              "Content-Type": "application/json",
              ...(auth?.apiKey
                ? { "x-api-key": auth.apiKey }
                : auth?.enrollmentToken
                  ? { "x-enrollment-token": auth.enrollmentToken }
                  : { "x-server-secret": secret }),
            },
            body: body === undefined ? undefined : JSON.stringify(body),
          }),
        );

      // Register a message.failed webhook subscription so we also verify persisted webhook_notifications
      const hookRes = await req("/webhooks", "POST", {
        deliveryUrl: "https://example.com/r11-failed-hook",
        signingSecret: "r11-webhook-signing-secret",
        events: ["message.failed"],
      });
      expect(hookRes.status).toBe(201);

      // 1. Enroll a device with ["sms", "notifications"]
      const enrollRes = await req("/enrollments", "POST", {
        scopes: ["sms", "notifications"],
      });
      expect(enrollRes.status).toBe(200);
      const enrollment = (
        (await enrollRes.json()) as { data: { token: string } }
      ).data;

      const regRes = await req(
        "/devices",
        "POST",
        {
          name: "R11-phone",
          enabled: true,
          fcmToken: "tok-r11-heavy",
        },
        { enrollmentToken: enrollment.token },
      );
      expect(regRes.status).toBe(201);
      const device = (
        (await regRes.json()) as { data: { id: string; apiKey: string } }
      ).data;

      // 2. Publish 500 notifications.posted events with 500-char text and 500-char bigText (pushing device:<id> to ~700+ KB)
      const text500 = "t".repeat(500);
      const bigText500 = "b".repeat(500);
      let peakDeviceBytes = 0;
      for (let i = 0; i < 500; i++) {
        const evRes = await req(
          `/devices/${device.id}/events`,
          "POST",
          {
            id: crypto.randomUUID(),
            type: "notifications.posted",
            data: {
              key: `0|com.messenger.r11|${i}|tag`,
              packageName: "com.messenger.r11",
              postTime: 1715000000000 + i,
              title: `Incoming notification title #${String(i).padStart(4, "0")}`,
              subText: "Conversation thread",
              category: "msg",
              channelId: "messages_high_importance",
              ongoing: false,
              clearable: true,
              text: text500,
              bigText: bigText500,
              actions: [
                { index: 0, title: "Reply", acceptsText: true },
                { index: 1, title: "Mark as read", acceptsText: false },
              ],
            },
          },
          { apiKey: device.apiKey },
        );
        expect(evRes.status).toBe(200);
      }

      const bytesAfter500Events = await adapter.state.read(
        `device:${device.id}`,
        (raw) => Buffer.byteLength(JSON.stringify(raw), "utf8"),
      );
      expect(bytesAfter500Events).toBeGreaterThan(690_000);

      // 3. Send 12 POST /devices/{id}/send-sms calls of 60 recipients each (720 SMS total),
      // completing all 720 commands as succeeded while withholding carrier PATCH /sms-status.
      const executedBatches: Array<{ smsBatchId: string; smsIds: string[] }> =
        [];
      const allExecutedSmsIds: string[] = [];
      for (let b = 0; b < 12; b++) {
        const recipients = Array.from(
          { length: 60 },
          (_, idx) =>
            `+15558${String(b).padStart(2, "0")}${String(idx).padStart(4, "0")}`,
        );
        const sendRes = await req(`/devices/${device.id}/send-sms`, "POST", {
          message: `R11 campaign batch #${b}`,
          recipients,
        });
        expect(sendRes.status).toBe(200);
        const sentData = (
          (await sendRes.json()) as {
            data: {
              smsBatchId: string;
              smsIds: string[];
              fcm: { responses: Array<{ messageId: string }> };
            };
          }
        ).data;
        expect(sentData.smsIds).toHaveLength(60);
        executedBatches.push({
          smsBatchId: sentData.smsBatchId,
          smsIds: sentData.smsIds,
        });
        allExecutedSmsIds.push(...sentData.smsIds);

        const batchPeak = await adapter.state.read(
          `device:${device.id}`,
          (raw) => Buffer.byteLength(JSON.stringify(raw), "utf8"),
        );
        if (batchPeak > peakDeviceBytes) peakDeviceBytes = batchPeak;

        for (const r of sentData.fcm.responses) {
          const res = await req(
            `/devices/${device.id}/results`,
            "POST",
            {
              commandId: r.messageId,
              status: "succeeded",
              result: { handedToRadio: true },
            },
            { apiKey: device.apiKey },
          );
          expect(res.status).toBe(200);
        }
      }
      expect(allExecutedSmsIds).toHaveLength(720);
      expect(peakDeviceBytes).toBeGreaterThan(695_000);
      expect(peakDeviceBytes).toBeLessThanOrEqual(700_000);

      // 4. Age all 720 sms rows past the 2s grace window (15 seconds ago) and insert 1 genuinely
      // uncommitted pending SENT orphan row (15 seconds ago), then run reconciliation (GET /devices/{id}/messages).
      const fifteenSecAgo = new Date(Date.now() - 15_000);
      const fifteenSecAgoIso = fifteenSecAgo.toISOString();
      await adapter.sql`
        UPDATE sms
        SET requested_at = ${fifteenSecAgoIso}::timestamptz, created_at = ${fifteenSecAgoIso}::timestamptz
        WHERE device_id = ${device.id}::uuid
      `;

      const genuineOrphan = await adapter.stores.sms.create({
        deviceId: device.id,
        message: "genuinely uncommitted orphan before command commit",
        type: "SENT",
        recipient: "+15559997777",
        status: "pending",
        requestedAt: fifteenSecAgo,
      });
      await adapter.sql`
        UPDATE sms
        SET requested_at = ${fifteenSecAgoIso}::timestamptz, created_at = ${fifteenSecAgoIso}::timestamptz
        WHERE id = ${genuineOrphan.id}::uuid
      `;

      const msgsRes = await req(
        `/devices/${device.id}/messages?type=sent&limit=50`,
      );
      expect(msgsRes.status).toBe(200);

      // 5. Assert 0 of 720 executed SMS are marked failed (0 message.failed webhooks for them,
      // all 720 still pending, and subsequent PATCH /sms-status SENT transitions them to sent),
      // while the 1 true uncommitted orphan IS marked failed / DISPATCH_INTERRUPTED!
      const executedCounts = await adapter.sql`
        SELECT status, error_code, count(*)::int AS c
        FROM sms
        WHERE device_id = ${device.id}::uuid AND id <> ${genuineOrphan.id}::uuid
        GROUP BY status, error_code
      `;
      expect(executedCounts.map((r: any) => ({ ...r }))).toEqual([
        { status: "pending", error_code: null, c: 720 },
      ]);

      const orphanAfter = await adapter.stores.sms.getById(genuineOrphan.id);
      expect(orphanAfter?.status).toBe("failed");
      expect(orphanAfter?.errorCode).toBe("DISPATCH_INTERRUPTED");

      expect(failedSmsEvents).toEqual([
        { smsId: genuineOrphan.id, errorCode: "DISPATCH_INTERRUPTED" },
      ]);
      const webhookRows = await adapter.sql`
        SELECT event, payload
        FROM webhook_notifications
      `;
      expect(webhookRows).toHaveLength(1);
      expect(webhookRows[0]?.event).toBe("message.failed");
      const rawPayload = webhookRows[0]?.payload;
      const parsedPayload =
        typeof rawPayload === "string" ? JSON.parse(rawPayload) : rawPayload;
      expect(parsedPayload?.smsId).toBe(genuineOrphan.id);

      // Subsequent delayed carrier PATCH /sms-status SENT transitions all 720 executed SMS to "sent"!
      const sentAtInMillis = Date.now();
      for (const batch of executedBatches) {
        for (const smsId of batch.smsIds) {
          const patchRes = await req(
            `/devices/${device.id}/sms-status`,
            "PATCH",
            {
              smsId,
              smsBatchId: batch.smsBatchId,
              status: "SENT",
              sentAtInMillis,
            },
            { apiKey: device.apiKey },
          );
          expect(patchRes.status).toBe(200);
        }
        const batchCheck = await req(
          `/devices/${device.id}/sms-batch/${batch.smsBatchId}`,
        );
        expect(batchCheck.status).toBe(200);
        const batchPayload = ((await batchCheck.json()) as any).data;
        expect(batchPayload.batch.status).toBe("pending");
        expect(batchPayload.batch.failureCount).toBe(0);
        expect(batchPayload.messages).toHaveLength(60);
        expect(
          batchPayload.messages.every(
            (m: any) => m.status === "sent" && m.errorCode === null,
          ),
        ).toBe(true);
      }

      const finalExecutedCounts = await adapter.sql`
        SELECT status, error_code, count(*)::int AS c
        FROM sms
        WHERE device_id = ${device.id}::uuid AND id <> ${genuineOrphan.id}::uuid
        GROUP BY status, error_code
      `;
      expect(finalExecutedCounts.map((r: any) => ({ ...r }))).toEqual([
        { status: "sent", error_code: null, c: 720 },
      ]);
    } finally {
      fcmSpy.mockRestore();
      gateway?.stop();
      await adapter?.sql.end({ timeout: 2 }).catch(() => {});
      await adminSql
        .unsafe(
          `SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = $1 AND pid <> pg_backend_pid()`,
          [scratchDb],
        )
        .catch(() => {});
      await adminSql
        .unsafe(`DROP DATABASE IF EXISTS "${scratchDb}"`)
        .catch(() => {});
      await adminSql.end({ timeout: 2 }).catch(() => {});
    }
  },
  60_000,
);
