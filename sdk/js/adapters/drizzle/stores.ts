/**
 * Drizzle + Postgres adapter for the Anytech Sender `Stores` interfaces.
 *
 * This is one possible backend. Anything that implements `Stores` works —
 * see `src/abstractions.ts` for the contract.
 */

import {
  and,
  asc,
  count,
  desc,
  eq,
  inArray,
  isNotNull,
  isNull,
  lte,
  notInArray,
  sql,
} from "drizzle-orm";
import type { PgDatabase, PgQueryResultHKT } from "drizzle-orm/pg-core";

/**
 * Any Drizzle Postgres client works — `postgres-js`, `node-postgres`, `neon`,
 * `pglite`, etc. The adapter only depends on the schema and the query API,
 * not the driver.
 */
export type DrizzleDb = PgDatabase<PgQueryResultHKT, Record<string, unknown>>;
import type {
  ClaimDueWebhookOptions,
  DeviceStore,
  DeviceUpdate,
  ListNotificationsOptions,
  ListSmsOptions,
  NewDevice,
  NewMedia,
  NewSms,
  NewSmsBatch,
  NewWebhookNotification,
  NewWebhookSubscription,
  ReceiveInboundSmsInput,
  ReceiveInboundSmsResult,
  SmsBatchUpdate,
  SmsStore,
  SmsUpdate,
  StalePendingSmsCursor,
  StatsTotals,
  StoredMedia,
  Stores,
  TransitionSmsStatusInput,
  TransitionSmsStatusResult,
  WebhookNotificationUpdate,
  WebhookSubscriptionUpdate,
  WebhookStore,
} from "../../src/abstractions.js";
import type {
  Device,
  MmsAttachment,
  Paginated,
  Sms,
  SmsBatch,
  WebhookNotification,
  WebhookSubscription,
} from "../../src/domain.js";
import { badRequest, HttpError, notFound } from "../../src/errors.js";
import { computeSmsBatchRollup } from "../../src/sms.js";
import { canonicalId, isUuid } from "../../src/utils.js";
import {
  devices as devicesTable,
  sms as smsTable,
  smsBatches as smsBatchesTable,
  smsMedia as smsMediaTable,
  webhookNotifications as webhookNotificationsTable,
  webhookSubscriptions as webhookSubscriptionsTable,
} from "./schema.js";
import {
  createPostgresClient,
  ensureSafeDrizzleDb,
  type PostgresClient,
} from "./safe-db.js";

// --- DeviceStore ---

export function createDeviceStore(db: DrizzleDb): DeviceStore {
  db = ensureSafeDrizzleDb(db);
  return {
    async create(input: NewDevice): Promise<Device> {
      const [row] = await db
        .insert(devicesTable)
        .values({
          enabled: input.enabled,
          fcmToken: input.fcmToken,
          apiKeyHash: input.apiKeyHash,
          brand: input.brand ?? null,
          manufacturer: input.manufacturer ?? null,
          model: input.model ?? null,
          serial: input.serial ?? null,
          buildId: input.buildId ?? null,
          os: input.os ?? null,
          osVersion: input.osVersion ?? null,
          appVersionName: input.appVersionName ?? null,
          appVersionCode: input.appVersionCode ?? null,
          simCardCount: input.simCardCount ?? null,
          sentSmsCount: 0,
          receivedSmsCount: 0,
          updatedAt: new Date(),
        })
        .returning();
      if (!row) throw new Error("insert devices returned no row");
      return row as Device;
    },
    async getById(id: string): Promise<Device | null> {
      const [row] = await db
        .select()
        .from(devicesTable)
        .where(eq(devicesTable.id, id))
        .limit(1);
      return (row as Device) ?? null;
    },
    async getByApiKeyHash(apiKeyHash: string): Promise<Device | null> {
      const [row] = await db
        .select()
        .from(devicesTable)
        .where(eq(devicesTable.apiKeyHash, apiKeyHash))
        .limit(1);
      return (row as Device) ?? null;
    },
    async update(id: string, input: DeviceUpdate): Promise<Device | null> {
      const patch: Record<string, unknown> = { updatedAt: new Date() };
      for (const [k, v] of Object.entries(input)) {
        if (v !== undefined) patch[k] = v;
      }
      if (patch.enabled === true) {
        const [row] = await db
          .update(devicesTable)
          .set(patch)
          .where(and(eq(devicesTable.id, id), isNotNull(devicesTable.apiKeyHash)))
          .returning();
        if (row) return row as Device;
        const [existing] = await db
          .select({ id: devicesTable.id })
          .from(devicesTable)
          .where(eq(devicesTable.id, id))
          .limit(1);
        if (!existing) return null;
        throw new HttpError(409, "The device key was revoked; enroll the phone again");
      }
      const [row] = await db
        .update(devicesTable)
        .set(patch)
        .where(eq(devicesTable.id, id))
        .returning();
      return (row as Device) ?? null;
    },
    async list(): Promise<Device[]> {
      return (await db
        .select()
        .from(devicesTable)
        .orderBy(asc(devicesTable.createdAt))) as Device[];
    },
    async incrementSentCount(id: string, by: number): Promise<void> {
      await db
        .update(devicesTable)
        .set({
          sentSmsCount: sql`${devicesTable.sentSmsCount} + ${by}`,
          updatedAt: new Date(),
        })
        .where(eq(devicesTable.id, id));
    },
    async incrementReceivedCount(id: string, by: number): Promise<void> {
      await db
        .update(devicesTable)
        .set({
          receivedSmsCount: sql`${devicesTable.receivedSmsCount} + ${by}`,
          updatedAt: new Date(),
        })
        .where(eq(devicesTable.id, id));
    },
    async totals(): Promise<StatsTotals> {
      const [row] = await db
        .select({
          totalSent: sql<number>`coalesce(sum(${devicesTable.sentSmsCount}), 0)`,
          totalReceived: sql<number>`coalesce(sum(${devicesTable.receivedSmsCount}), 0)`,
          totalDevices: count(),
        })
        .from(devicesTable);
      return {
        totalSent: Number(row?.totalSent ?? 0),
        totalReceived: Number(row?.totalReceived ?? 0),
        totalDevices: Number(row?.totalDevices ?? 0),
      };
    },
  };
}

// --- SmsStore ---

const STATUS_RANK: Record<string, number> = {
  pending: 0,
  sent: 1,
  delivered: 2,
  failed: 2,
};
const TERMINAL_STATUSES = new Set(["delivered", "failed"]);
const drizzleWebhookInstances = new WeakMap<WebhookStore, DrizzleDb>();
const clientLockCleanups = new WeakMap<object, Set<() => void>>();

function registerClientLockCleanup(
  pgClient: Record<string, any>,
  cleanup: () => void,
): void {
  let set = clientLockCleanups.get(pgClient);
  if (!set) {
    set = new Set();
    clientLockCleanups.set(pgClient, set);
    if (typeof pgClient.end === "function") {
      const origEnd = pgClient.end.bind(pgClient);
      pgClient.end = (opts?: { timeout?: number }) => {
        for (const fn of set!) {
          try {
            fn();
          } catch {
            // Ignore cleanup errors during pool shutdown.
          }
        }
        return origEnd(opts);
      };
    }
  }
  set.add(cleanup);
}

const DISPATCH_GUARD_TIMEOUT_MS = 2_000;
const DISPATCH_GUARD_ATTEMPT_TIMEOUT_MS = 950;
const GUARD_KEEPER_INTERVAL_MS = 150;
const GUARD_KEEPER_ATTEMPT_TIMEOUT_MS = 450;

function withGuardTimeout<T>(promise: Promise<T>, ms: number): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | undefined;
  promise.catch(() => {});
  const timeoutPromise = new Promise<never>((_, reject) => {
    timer = setTimeout(() => {
      reject(new Error(`Advisory dispatch guard timed out after ${ms}ms`));
    }, ms);
    (timer as { unref?: () => void }).unref?.();
  });
  return Promise.race([promise, timeoutPromise]).finally(() => {
    if (timer !== undefined) clearTimeout(timer);
  });
}

export function getWebhookStoreDb(
  webhooks: WebhookStore | undefined,
): DrizzleDb | undefined {
  return webhooks ? drizzleWebhookInstances.get(webhooks) : undefined;
}

function attachmentsSig(
  attachments: ReadonlyArray<MmsAttachment> | null | undefined,
): string {
  if (!attachments || attachments.length === 0) return "[]";
  return JSON.stringify(
    attachments.map((a) => [
      a.contentType,
      a.name ?? null,
      a.size,
    ]),
  );
}

export function createSmsStore(db: DrizzleDb): SmsStore {
  db = ensureSafeDrizzleDb(db);
  const pgClient = (db as unknown as Record<string, any>)?.$client ??
    (db as unknown as Record<string, any>)?.session?.client;
  const supportsAdvisoryGuard =
    typeof pgClient?.reserve === "function" &&
    Boolean(pgClient?.options) &&
    typeof pgClient.options === "object" &&
    "max_pipeline" in pgClient.options &&
    "fetch_types" in pgClient.options &&
    Boolean(pgClient.options.shared) &&
    typeof pgClient.options.shared === "object" &&
    (pgClient.options?.max ?? 10) > 1;

  let lockSql: PostgresClient | null = null;
  let totalActiveDispatches = 0;
  const deviceRefCounts = new Map<string, number>();
  const lockedOnConn = new Set<string>();
  let guardMutex: Promise<void> = Promise.resolve();
  let guardKeeperTimer: ReturnType<typeof setInterval> | undefined;
  let keeperInFlight = false;
  let keeperRerunRequested = false;
  let shuttingDown = false;

  const runWithGuardMutex = <T>(fn: () => Promise<T>): Promise<T> => {
    const prev = guardMutex;
    let releaseMutex!: () => void;
    const gate = new Promise<void>((resolve) => {
      releaseMutex = resolve;
    });
    guardMutex = prev.then(() => gate);
    return prev.then(async () => {
      try {
        return await fn();
      } finally {
        releaseMutex();
      }
    });
  };

  const stopGuardKeeper = () => {
    if (guardKeeperTimer !== undefined) {
      clearInterval(guardKeeperTimer);
      guardKeeperTimer = undefined;
    }
    keeperRerunRequested = false;
  };

  const discardLockSql = () => {
    const client = lockSql;
    lockSql = null;
    lockedOnConn.clear();
    if (client) {
      void client.end({ timeout: 0 }).catch(() => {});
    }
  };

  const shutdownGuard = () => {
    shuttingDown = true;
    stopGuardKeeper();
    discardLockSql();
  };

  if (supportsAdvisoryGuard && pgClient && typeof pgClient === "object") {
    registerClientLockCleanup(pgClient, shutdownGuard);
  }

  const openDedicatedLockSql = (): PostgresClient => {
    const created = createPostgresClient({
      ...pgClient.options,
      max: 1,
      fetch_types: false,
      idle_timeout: null,
      max_lifetime: null,
      connect_timeout: 3,
      no_subscribe: true,
      backoff: () => 0.05,
      onclose: () => {
        if (lockSql === created) {
          lockSql = null;
          lockedOnConn.clear();
          void created.end({ timeout: 0 }).catch(() => {});
          if (!shuttingDown && totalActiveDispatches > 0) {
            runKeeperPass();
          }
        }
      },
      onnotify: undefined,
      onparameter: undefined,
      parsers: { ...(pgClient.options.parsers ?? {}) },
      serializers: { ...(pgClient.options.serializers ?? {}) },
      parameters: {},
      shared: { retries: 0, typeArrayMap: {} },
    });
    return created;
  };

  const ensureLocksOnClient = async (
    extraDevId?: string,
    attemptTimeoutMs = DISPATCH_GUARD_ATTEMPT_TIMEOUT_MS,
  ): Promise<void> => {
    await withGuardTimeout(
      (async () => {
        if (!lockSql) {
          lockSql = openDedicatedLockSql();
          lockedOnConn.clear();
        }
        const currentClient = lockSql;
        const unsafeClient = currentClient as unknown as {
          unsafe: (q: string, a?: unknown[]) => Promise<unknown>;
        };
        const needed = new Set<string>();
        for (const [activeDev, refCount] of deviceRefCounts) {
          if (refCount > 0 && !lockedOnConn.has(activeDev)) {
            needed.add(activeDev);
          }
        }
        if (extraDevId && !lockedOnConn.has(extraDevId)) {
          needed.add(extraDevId);
        }
        if (needed.size === 0) {
          await unsafeClient.unsafe("SELECT 1");
          return;
        }
        for (const targetDev of needed) {
          await unsafeClient.unsafe(
            "SELECT pg_advisory_lock_shared(hashtext('simp_sms_dispatch'), hashtext($1::text))",
            [targetDev],
          );
          if (lockSql === currentClient) {
            lockedOnConn.add(targetDev);
          }
        }
      })(),
      attemptTimeoutMs,
    );
  };

  const runKeeperPass = (): void => {
    if (shuttingDown || totalActiveDispatches <= 0) {
      stopGuardKeeper();
      return;
    }
    if (keeperInFlight) {
      keeperRerunRequested = true;
      return;
    }
    keeperInFlight = true;
    keeperRerunRequested = false;
    void runWithGuardMutex(async () => {
      if (shuttingDown || totalActiveDispatches <= 0) {
        stopGuardKeeper();
        return;
      }
      try {
        await ensureLocksOnClient(undefined, GUARD_KEEPER_ATTEMPT_TIMEOUT_MS);
      } catch {
        discardLockSql();
        if (!shuttingDown && totalActiveDispatches > 0) {
          try {
            await ensureLocksOnClient(
              undefined,
              GUARD_KEEPER_ATTEMPT_TIMEOUT_MS,
            );
          } catch {
            discardLockSql();
          }
        }
      }
    }).finally(() => {
      keeperInFlight = false;
      if (shuttingDown || totalActiveDispatches <= 0) {
        stopGuardKeeper();
      } else if (keeperRerunRequested) {
        keeperRerunRequested = false;
        queueMicrotask(runKeeperPass);
      }
    });
  };

  const startGuardKeeper = () => {
    if (
      shuttingDown ||
      totalActiveDispatches <= 0 ||
      guardKeeperTimer !== undefined
    ) {
      return;
    }
    guardKeeperTimer = setInterval(runKeeperPass, GUARD_KEEPER_INTERVAL_MS);
    (guardKeeperTimer as { unref?: () => void }).unref?.();
  };

  return {
    ...(supportsAdvisoryGuard
      ? {
          async acquireDispatchGuard(
            deviceId: string,
          ): Promise<() => Promise<void>> {
            const devId = canonicalId(deviceId);
            await runWithGuardMutex(async () => {
              try {
                await withGuardTimeout(
                  (async () => {
                    try {
                      await ensureLocksOnClient(
                        devId,
                        DISPATCH_GUARD_ATTEMPT_TIMEOUT_MS,
                      );
                    } catch {
                      discardLockSql();
                      await ensureLocksOnClient(
                        devId,
                        DISPATCH_GUARD_ATTEMPT_TIMEOUT_MS,
                      );
                    }
                  })(),
                  DISPATCH_GUARD_TIMEOUT_MS,
                );
              } catch {
                discardLockSql();
              }

              totalActiveDispatches++;
              deviceRefCounts.set(devId, (deviceRefCounts.get(devId) ?? 0) + 1);
              startGuardKeeper();
            });

            let released = false;
            return async () => {
              if (released) return;
              released = true;
              await runWithGuardMutex(async () => {
                const nextDevCount = Math.max(
                  0,
                  (deviceRefCounts.get(devId) ?? 1) - 1,
                );
                if (nextDevCount === 0) {
                  deviceRefCounts.delete(devId);
                } else {
                  deviceRefCounts.set(devId, nextDevCount);
                }
                totalActiveDispatches = Math.max(0, totalActiveDispatches - 1);

                if (totalActiveDispatches === 0) {
                  stopGuardKeeper();
                }

                if (
                  nextDevCount === 0 &&
                  lockSql &&
                  lockedOnConn.has(devId)
                ) {
                  const currentClient = lockSql;
                  try {
                    await withGuardTimeout(
                      (async () => {
                        await (currentClient as unknown as {
                          unsafe: (q: string, a?: unknown[]) => Promise<unknown>;
                        }).unsafe(
                          "SELECT pg_advisory_unlock_shared(hashtext('simp_sms_dispatch'), hashtext($1::text))",
                          [devId],
                        );
                      })(),
                      DISPATCH_GUARD_TIMEOUT_MS,
                    );
                    lockedOnConn.delete(devId);
                  } catch {
                    // Connection dropped or timed out: tear down dedicated lock session.
                    discardLockSql();
                  }
                }

                if (totalActiveDispatches === 0 && lockSql) {
                  discardLockSql();
                }
              });
            };
          },

          async hasActiveDispatch(deviceId: string): Promise<boolean> {
            if (!isUuid(deviceId)) return false;
            const devId = canonicalId(deviceId);
            const res = (await db.execute(sql`
              SELECT CASE
                WHEN pg_try_advisory_lock(hashtext('simp_sms_dispatch'), hashtext(${devId}))
                THEN NOT pg_advisory_unlock(hashtext('simp_sms_dispatch'), hashtext(${devId}))
                ELSE TRUE
              END AS active
            `)) as unknown as
              | Array<{ active?: unknown }>
              | { rows?: Array<{ active?: unknown }> };
            const row = Array.isArray(res) ? res[0] : res?.rows?.[0];
            return (
              row?.active === true ||
              row?.active === "t" ||
              row?.active === "true"
            );
          },
        }
      : {}),
    canEnqueueWebhooksWith(webhooks: WebhookStore): boolean {
      return Boolean(webhooks) && drizzleWebhookInstances.get(webhooks) === db;
    },
    async createBatch(input: NewSmsBatch): Promise<SmsBatch> {
      const [row] = await db
        .insert(smsBatchesTable)
        .values({
          deviceId: input.deviceId,
          message: input.message,
          recipientCount: input.recipientCount,
          recipientPreview: input.recipientPreview,
          status: input.status ?? "pending",
          successCount: 0,
          failureCount: 0,
          updatedAt: new Date(),
        })
        .returning();
      if (!row) throw new Error("insert sms_batches returned no row");
      return row as SmsBatch;
    },

    async getBatchById(id: string): Promise<SmsBatch | null> {
      const [row] = await db
        .select()
        .from(smsBatchesTable)
        .where(eq(smsBatchesTable.id, id))
        .limit(1);
      return (row as SmsBatch) ?? null;
    },

    async updateBatch(
      id: string,
      input: SmsBatchUpdate,
    ): Promise<SmsBatch | null> {
      const patch: Record<string, unknown> = { updatedAt: new Date() };
      for (const [k, v] of Object.entries(input)) {
        if (v !== undefined) patch[k] = v;
      }
      const [row] = await db
        .update(smsBatchesTable)
        .set(patch)
        .where(eq(smsBatchesTable.id, id))
        .returning();
      return (row as SmsBatch) ?? null;
    },

    async create(input: NewSms): Promise<Sms> {
      const [row] = await db
        .insert(smsTable)
        .values({
          ...(input.id ? { id: canonicalId(input.id) } : {}),
          deviceId: input.deviceId,
          smsBatchId: input.smsBatchId ?? null,
          message: input.message,
          subject: input.subject ?? null,
          attachments: input.attachments ?? null,
          type: input.type,
          recipient: input.recipient ?? null,
          sender: input.sender ?? null,
          status: input.status ?? "pending",
          metadata: input.metadata ?? null,
          receivedAt: input.receivedAt ?? null,
          requestedAt: input.requestedAt ?? null,
          updatedAt: new Date(),
        })
        .returning();
      if (!row) throw new Error("insert sms returned no row");
      return row as Sms;
    },

    async receiveInbound(
      input: ReceiveInboundSmsInput,
    ): Promise<ReceiveInboundSmsResult> {
      const targetDeviceId = canonicalId(input.deviceId);
      const targetId = canonicalId(input.id);
      return db.transaction(async (tx) => {
        const [dev] = await tx
          .select({ id: devicesTable.id })
          .from(devicesTable)
          .where(eq(devicesTable.id, targetDeviceId))
          .limit(1)
          .for("update");
        if (!dev) throw notFound("Device not found");

        const [byId] = await tx
          .select()
          .from(smsTable)
          .where(eq(smsTable.id, targetId))
          .limit(1);
        if (byId) {
          if (
            canonicalId(byId.deviceId) !== targetDeviceId ||
            byId.type !== "RECEIVED"
          ) {
            throw new HttpError(409, "smsId already exists");
          }
          return {
            sms: byId as Sms,
            created: false,
            webhooksEnqueued: Boolean(input.atomicWebhookEvent),
          };
        }

        if (!input.explicitSmsId && input.deduplicateByTimestamp) {
          const wantSig = attachmentsSig(input.attachments);
          const [matched] = (await tx
            .select()
            .from(smsTable)
            .where(
              and(
                eq(smsTable.deviceId, targetDeviceId),
                eq(smsTable.type, "RECEIVED"),
                eq(smsTable.receivedAt, input.receivedAt),
                eq(smsTable.sender, input.sender),
                sql`COALESCE(${smsTable.message}, '') = ${input.message}`,
                sql`COALESCE(${smsTable.subject}, '') = ${input.subject ?? ""}`,
                sql`COALESCE(
                  (
                    SELECT jsonb_agg(
                      jsonb_build_array(
                        elem->'contentType',
                        COALESCE(elem->'name', 'null'::jsonb),
                        elem->'size'
                      )
                      ORDER BY ord
                    )
                    FROM jsonb_array_elements(
                      CASE
                        WHEN jsonb_typeof(${smsTable.attachments}) = 'array' THEN ${smsTable.attachments}
                        ELSE '[]'::jsonb
                      END
                    ) WITH ORDINALITY AS att_elem(elem, ord)
                  ),
                  '[]'::jsonb
                ) = ${wantSig}::jsonb`,
              ),
            )
            .orderBy(asc(smsTable.createdAt), asc(smsTable.id))
            .limit(1)) as Sms[];
          if (matched) {
            return {
              sms: matched,
              created: false,
              webhooksEnqueued: Boolean(input.atomicWebhookEvent),
            };
          }
        }

        const now = new Date();
        const [created] = await tx
          .insert(smsTable)
          .values({
            id: targetId,
            deviceId: targetDeviceId,
            smsBatchId: null,
            message: input.message,
            subject: input.subject ?? null,
            attachments: input.attachments ?? null,
            type: "RECEIVED",
            recipient: null,
            sender: input.sender,
            status: "received",
            metadata: null,
            receivedAt: input.receivedAt,
            requestedAt: null,
            createdAt: now,
            updatedAt: now,
          })
          .returning();
        if (!created) throw new Error("insert sms returned no row");

        await tx
          .update(devicesTable)
          .set({
            receivedSmsCount: sql`${devicesTable.receivedSmsCount} + 1`,
            updatedAt: now,
          })
          .where(eq(devicesTable.id, targetDeviceId));

        let webhooksEnqueued = false;
        if (input.atomicWebhookEvent) {
          const activeSubs = (await tx
            .select()
            .from(webhookSubscriptionsTable)
            .where(
              eq(webhookSubscriptionsTable.isActive, true),
            )) as WebhookSubscription[];
          const matchingSubs = activeSubs.filter((s) =>
            s.events.includes(input.atomicWebhookEvent!),
          );
          if (matchingSubs.length > 0) {
            const canonicalSmsId = canonicalId(created.id);
            await tx.insert(webhookNotificationsTable).values(
              matchingSubs.map((sub) => ({
                webhookSubscriptionId: sub.id,
                event: input.atomicWebhookEvent!,
                payload: {
                  event: input.atomicWebhookEvent!,
                  smsId: canonicalSmsId,
                },
                smsId: canonicalSmsId,
                nextDeliveryAttemptAt: now,
                deliveryAttemptCount: 0,
                createdAt: now,
                updatedAt: now,
              })),
            );
          }
          webhooksEnqueued = true;
        }

        return {
          sms: created as Sms,
          created: true,
          webhooksEnqueued,
        };
      });
    },

    async createBatchWithMessages(
      batchInput: NewSmsBatch,
      messageInputs: NewSms[],
    ): Promise<{ batch: SmsBatch; messages: Sms[] }> {
      return db.transaction(async (tx) => {
        const now = new Date();
        const [batchRow] = await tx
          .insert(smsBatchesTable)
          .values({
            deviceId: batchInput.deviceId,
            message: batchInput.message,
            recipientCount: batchInput.recipientCount,
            recipientPreview: batchInput.recipientPreview,
            status: batchInput.status ?? "pending",
            successCount: 0,
            failureCount: 0,
            updatedAt: now,
          })
          .returning();
        if (!batchRow) throw new Error("insert sms_batches returned no row");
        const batch = batchRow as SmsBatch;
        if (messageInputs.length === 0) {
          return { batch, messages: [] };
        }
        const messages: Sms[] = [];
        const CHUNK_SIZE = 250;
        for (let offset = 0; offset < messageInputs.length; offset += CHUNK_SIZE) {
          const slice = messageInputs.slice(offset, offset + CHUNK_SIZE);
          const rows = await tx
            .insert(smsTable)
            .values(
              slice.map((input) => ({
                ...(input.id ? { id: canonicalId(input.id) } : {}),
                deviceId: input.deviceId,
                smsBatchId: input.smsBatchId ?? batch.id,
                message: input.message,
                subject: input.subject ?? null,
                attachments: input.attachments ?? null,
                type: input.type,
                recipient: input.recipient ?? null,
                sender: input.sender ?? null,
                status:
                  input.status ??
                  (input.type === "RECEIVED" ? "received" : "pending"),
                metadata: input.metadata ?? null,
                receivedAt: input.receivedAt ?? null,
                requestedAt: input.requestedAt ?? null,
                updatedAt: now,
              })),
            )
            .returning();
          if (rows.length !== slice.length) {
            throw new Error("insert sms returned unexpected row count");
          }
          messages.push(...(rows as Sms[]));
        }
        return { batch, messages };
      });
    },

    async getById(id: string): Promise<Sms | null> {
      const [row] = await db
        .select()
        .from(smsTable)
        .where(eq(smsTable.id, id))
        .limit(1);
      return (row as Sms) ?? null;
    },

    async update(id: string, input: SmsUpdate): Promise<Sms | null> {
      const patch: Record<string, unknown> = { updatedAt: new Date() };
      for (const [k, v] of Object.entries(input)) {
        if (v !== undefined) patch[k] = v;
      }
      const [row] = await db
        .update(smsTable)
        .set(patch)
        .where(eq(smsTable.id, id))
        .returning();
      return (row as Sms) ?? null;
    },

    async transitionStatus(
      input: TransitionSmsStatusInput,
    ): Promise<TransitionSmsStatusResult> {
      return db.transaction(async (tx) => {
        const [rawExisting] = await tx
          .select()
          .from(smsTable)
          .where(eq(smsTable.id, input.smsId))
          .limit(1)
          .for("update");
        const existing = (rawExisting as Sms | undefined) ?? null;
        if (!existing) throw notFound("SMS not found");
        if (canonicalId(existing.deviceId) !== input.deviceId) {
          throw new HttpError(403, "SMS does not belong to this device");
        }

        const existingBatchId = existing.smsBatchId
          ? canonicalId(existing.smsBatchId)
          : null;
        if (input.requestedBatchId !== null) {
          const [reqBatch] = await tx
            .select()
            .from(smsBatchesTable)
            .where(eq(smsBatchesTable.id, input.requestedBatchId))
            .limit(1);
          if (
            reqBatch &&
            canonicalId((reqBatch as SmsBatch).deviceId) !== input.deviceId
          ) {
            throw new HttpError(
              403,
              "SMS batch does not belong to this device",
            );
          }
        }

        if (
          existing.type === "RECEIVED" ||
          (existing.status ?? "").toLowerCase() === "received"
        ) {
          throw badRequest("Cannot update status of a received SMS");
        }
        if (
          input.requestedBatchId !== null &&
          (!existingBatchId || existingBatchId !== input.requestedBatchId)
        ) {
          throw badRequest("smsBatchId does not match SMS batch");
        }

        const batchId = input.requestedBatchId ?? existingBatchId;
        const current = (existing.status ?? "").toLowerCase();
        const rank = (status: string) => STATUS_RANK[status] ?? 0;
        if (
          (input.onlyFromPending && current !== "pending") ||
          rank(input.status) <= rank(current) ||
          TERMINAL_STATUSES.has(current)
        ) {
          if (
            input.status === "sent" &&
            input.sentAt !== undefined &&
            !existing.sentAt
          ) {
            const [filled] = await tx
              .update(smsTable)
              .set({ sentAt: input.sentAt, updatedAt: new Date() })
              .where(eq(smsTable.id, input.smsId))
              .returning();
            return {
              sms: ((filled as Sms | undefined) ?? existing),
              transitioned: false,
            };
          }
          return { sms: existing, transitioned: false };
        }

        let lockedBatch: SmsBatch | undefined;
        if (batchId) {
          const [b] = await tx
            .select()
            .from(smsBatchesTable)
            .where(eq(smsBatchesTable.id, batchId))
            .limit(1)
            .for("update");
          lockedBatch = b as SmsBatch | undefined;
        }

        const now = new Date();
        const patch: Record<string, unknown> = { updatedAt: now };
        for (const [k, v] of Object.entries(input.patch)) {
          if (v !== undefined) patch[k] = v;
        }
        const targetDeviceId = canonicalId(input.deviceId);
        const guardNoActiveDispatch =
          Boolean(input.onlyFromPending) &&
          input.patch.errorCode === "DISPATCH_INTERRUPTED";
        const updateWhere = guardNoActiveDispatch
          ? and(
              eq(smsTable.id, input.smsId),
              eq(smsTable.status, "pending"),
              sql`pg_try_advisory_xact_lock(hashtext('simp_sms_dispatch'), hashtext(${targetDeviceId}))`,
            )
          : eq(smsTable.id, input.smsId);
        const [updated] = await tx
          .update(smsTable)
          .set(patch)
          .where(updateWhere)
          .returning();
        if (!updated) {
          if (guardNoActiveDispatch) {
            return { sms: existing, transitioned: false };
          }
          throw notFound("SMS not found");
        }

        if (batchId && lockedBatch) {
          const siblings = (await tx
            .select()
            .from(smsTable)
            .where(eq(smsTable.smsBatchId, batchId))) as Sms[];
          const rollup = computeSmsBatchRollup(
            siblings,
            lockedBatch.completedAt,
            now,
          );
          if (rollup) {
            const batchPatch: Record<string, unknown> = { updatedAt: now };
            for (const [k, v] of Object.entries(rollup)) {
              if (v !== undefined) batchPatch[k] = v;
            }
            await tx
              .update(smsBatchesTable)
              .set(batchPatch)
              .where(eq(smsBatchesTable.id, batchId));
          }
        }

        let webhooksEnqueued = false;
        if (input.atomicWebhookEvent) {
          const activeSubs = (await tx
            .select()
            .from(webhookSubscriptionsTable)
            .where(
              eq(webhookSubscriptionsTable.isActive, true),
            )) as WebhookSubscription[];
          const matchingSubs = activeSubs.filter((s) =>
            s.events.includes(input.atomicWebhookEvent!),
          );
          if (matchingSubs.length > 0) {
            const canonicalSmsId = canonicalId(updated.id);
            await tx.insert(webhookNotificationsTable).values(
              matchingSubs.map((sub) => ({
                webhookSubscriptionId: sub.id,
                event: input.atomicWebhookEvent!,
                payload: {
                  event: input.atomicWebhookEvent!,
                  smsId: canonicalSmsId,
                },
                smsId: canonicalSmsId,
                nextDeliveryAttemptAt: now,
                deliveryAttemptCount: 0,
                createdAt: now,
                updatedAt: now,
              })),
            );
          }
          webhooksEnqueued = true;
        }

        return { sms: updated as Sms, transitioned: true, webhooksEnqueued };
      });
    },

    async listByDevice(
      deviceId: string,
      opts: ListSmsOptions = {},
    ): Promise<Paginated<Sms>> {
      const page = Math.max(1, opts.page ?? 1);
      const limit = Math.min(200, Math.max(1, opts.limit ?? 50));
      const offset = (page - 1) * limit;

      const where =
        opts.type === "sent"
          ? and(eq(smsTable.deviceId, deviceId), eq(smsTable.type, "SENT"))
          : opts.type === "received"
            ? and(
                eq(smsTable.deviceId, deviceId),
                eq(smsTable.type, "RECEIVED"),
              )
            : eq(smsTable.deviceId, deviceId);

      const [countRow] = await db
        .select({ c: count() })
        .from(smsTable)
        .where(where);
      const total = Number(countRow?.c ?? 0);

      const rows = await db
        .select()
        .from(smsTable)
        .where(where)
        .orderBy(desc(smsTable.createdAt), desc(smsTable.id))
        .limit(limit)
        .offset(offset);

      return {
        meta: { page, limit, total, totalPages: Math.ceil(total / limit) },
        data: rows as Sms[],
      };
    },

    async listForBatch(batchId: string): Promise<Sms[]> {
      return (await db
        .select()
        .from(smsTable)
        .where(eq(smsTable.smsBatchId, batchId))
        .orderBy(desc(smsTable.createdAt), desc(smsTable.id))) as Sms[];
    },

    async listStalePendingSent(
      deviceId: string,
      olderThan: Date,
      limit = 200,
      cursor?: StalePendingSmsCursor,
    ): Promise<Sms[]> {
      if (!isUuid(deviceId)) return [];
      const effectiveLimit = Math.max(1, Math.min(Math.trunc(limit), 500));
      const cutoffIso = olderThan.toISOString();
      const conditions = [
        eq(smsTable.deviceId, canonicalId(deviceId)),
        eq(smsTable.type, "SENT"),
        eq(smsTable.status, "pending"),
        sql`COALESCE(${smsTable.requestedAt}, ${smsTable.createdAt}) <= ${cutoffIso}::timestamptz`,
      ];
      if (cursor && cursor.createdAt && isUuid(cursor.id)) {
        const cursorDate =
          cursor.createdAt instanceof Date
            ? cursor.createdAt
            : new Date(cursor.createdAt);
        if (!Number.isNaN(cursorDate.getTime())) {
          const cursorIso = cursorDate.toISOString();
          const cursorId = canonicalId(cursor.id);
          const cursorTs = sql`COALESCE((SELECT s_cur.created_at FROM ${smsTable} s_cur WHERE s_cur.id = ${cursorId}::uuid AND date_trunc('milliseconds', s_cur.created_at) = date_trunc('milliseconds', ${cursorIso}::timestamptz)), ${cursorIso}::timestamptz)`;
          conditions.push(
            sql`(${smsTable.createdAt} > ${cursorTs} OR (${smsTable.createdAt} = ${cursorTs} AND ${smsTable.id} > ${cursorId}::uuid))`,
          );
        }
      }
      const rows = await db
        .select()
        .from(smsTable)
        .where(and(...conditions))
        .orderBy(asc(smsTable.createdAt), asc(smsTable.id))
        .limit(effectiveLimit);
      return rows as Sms[];
    },

    async saveMedia(input: NewMedia): Promise<MmsAttachment> {
      const [row] = await db
        .insert(smsMediaTable)
        .values({
          deviceId: input.deviceId,
          contentType: input.contentType,
          name: input.name,
          size: input.data.byteLength,
          data: input.data,
        })
        .returning({
          id: smsMediaTable.id,
          contentType: smsMediaTable.contentType,
          name: smsMediaTable.name,
          size: smsMediaTable.size,
        });
      if (!row) throw new Error("insert sms_media returned no row");
      return row;
    },

    async getMedia(id: string): Promise<StoredMedia | null> {
      const [row] = await db
        .select()
        .from(smsMediaTable)
        .where(eq(smsMediaTable.id, id))
        .limit(1);
      return row ?? null;
    },
  };
}

// --- WebhookStore ---

export function createWebhookStore(db: DrizzleDb): WebhookStore {
  db = ensureSafeDrizzleDb(db);
  const store: WebhookStore = {
    async createSubscription(
      input: NewWebhookSubscription,
    ): Promise<WebhookSubscription> {
      const [row] = await db
        .insert(webhookSubscriptionsTable)
        .values({
          events: input.events,
          deliveryUrl: input.deliveryUrl,
          signingSecret: input.signingSecret,
          isActive: input.isActive ?? true,
          successfulDeliveryCount: 0,
          deliveryFailureCount: 0,
          deliveryAttemptCount: 0,
          updatedAt: new Date(),
        })
        .returning();
      if (!row) throw new Error("insert webhook_subscriptions returned no row");
      return row as WebhookSubscription;
    },

    async getSubscription(id: string): Promise<WebhookSubscription | null> {
      const [row] = await db
        .select()
        .from(webhookSubscriptionsTable)
        .where(eq(webhookSubscriptionsTable.id, id))
        .limit(1);
      return (row as WebhookSubscription) ?? null;
    },

    async listSubscriptions(): Promise<WebhookSubscription[]> {
      return (await db
        .select()
        .from(webhookSubscriptionsTable)
        .orderBy(
          asc(webhookSubscriptionsTable.createdAt),
        )) as WebhookSubscription[];
    },

    async updateSubscription(
      id: string,
      input: WebhookSubscriptionUpdate,
    ): Promise<WebhookSubscription | null> {
      const patch: Record<string, unknown> = { updatedAt: new Date() };
      for (const [k, v] of Object.entries(input)) {
        if (v !== undefined) patch[k] = v;
      }
      const [row] = await db
        .update(webhookSubscriptionsTable)
        .set(patch)
        .where(eq(webhookSubscriptionsTable.id, id))
        .returning();
      return (row as WebhookSubscription) ?? null;
    },

    async listActiveSubscriptionsForEvent(
      event: string,
    ): Promise<WebhookSubscription[]> {
      const subs = await db
        .select()
        .from(webhookSubscriptionsTable)
        .where(eq(webhookSubscriptionsTable.isActive, true));
      return (subs as WebhookSubscription[]).filter((s) =>
        s.events.includes(event),
      );
    },

    async incrementSubscriptionDeliveryStats(
      id: string,
      ok: boolean,
    ): Promise<void> {
      const now = new Date();
      const patch: Record<string, unknown> = {
        deliveryAttemptCount: sql`${webhookSubscriptionsTable.deliveryAttemptCount} + 1`,
        lastDeliveryAttemptAt: now,
        updatedAt: now,
      };
      if (ok) {
        patch.successfulDeliveryCount = sql`${webhookSubscriptionsTable.successfulDeliveryCount} + 1`;
        patch.lastDeliverySuccessAt = now;
      } else {
        patch.deliveryFailureCount = sql`${webhookSubscriptionsTable.deliveryFailureCount} + 1`;
        patch.lastDeliveryFailureAt = now;
      }
      await db
        .update(webhookSubscriptionsTable)
        .set(patch)
        .where(eq(webhookSubscriptionsTable.id, id));
    },

    async createNotification(
      input: NewWebhookNotification,
    ): Promise<WebhookNotification> {
      const [row] = await db
        .insert(webhookNotificationsTable)
        .values({
          webhookSubscriptionId: input.webhookSubscriptionId,
          event: input.event,
          payload: input.payload,
          smsId: input.smsId ?? null,
          nextDeliveryAttemptAt: input.nextDeliveryAttemptAt ?? null,
          deliveryAttemptCount: 0,
          updatedAt: new Date(),
        })
        .returning();
      if (!row) throw new Error("insert webhook_notifications returned no row");
      return row as WebhookNotification;
    },

    async listNotifications(
      opts: ListNotificationsOptions = {},
    ): Promise<Paginated<WebhookNotification>> {
      const page = Math.max(1, opts.page ?? 1);
      const limit = Math.min(200, Math.max(1, opts.limit ?? 50));
      const offset = (page - 1) * limit;
      const where = and(
        opts.webhookSubscriptionId
          ? eq(
              webhookNotificationsTable.webhookSubscriptionId,
              opts.webhookSubscriptionId,
            )
          : undefined,
        opts.event
          ? eq(webhookNotificationsTable.event, opts.event)
          : undefined,
      );
      const [countRow] = await db
        .select({ c: count() })
        .from(webhookNotificationsTable)
        .where(where);
      const total = Number(countRow?.c ?? 0);
      const rows = await db
        .select()
        .from(webhookNotificationsTable)
        .where(where)
        .orderBy(
          desc(webhookNotificationsTable.createdAt),
          desc(webhookNotificationsTable.id),
        )
        .limit(limit)
        .offset(offset);
      return {
        meta: { page, limit, total, totalPages: Math.ceil(total / limit) },
        data: rows as WebhookNotification[],
      };
    },

    async listDueNotifications(limit: number): Promise<WebhookNotification[]> {
      const rows = await db
        .select()
        .from(webhookNotificationsTable)
        .where(
          and(
            isNotNull(webhookNotificationsTable.nextDeliveryAttemptAt),
            lte(webhookNotificationsTable.nextDeliveryAttemptAt, new Date()),
            isNull(webhookNotificationsTable.deliveredAt),
            isNull(webhookNotificationsTable.deliveryAttemptAbortedAt),
            inArray(
              webhookNotificationsTable.webhookSubscriptionId,
              // We can't filter by `is_active` here without a join; subscriptions are checked
              // individually in the delivery loop and skipped if inactive.
              db
                .select({ id: webhookSubscriptionsTable.id })
                .from(webhookSubscriptionsTable),
            ),
          ),
        )
        .orderBy(asc(webhookNotificationsTable.nextDeliveryAttemptAt))
        .limit(limit);
      return rows as WebhookNotification[];
    },

    async claimDueNotifications(
      limit: number,
      leaseMs = 180_000,
      options?: ClaimDueWebhookOptions,
    ): Promise<WebhookNotification[]> {
      if (limit <= 0) return [];
      const effectiveLimit = Math.trunc(limit);
      if (effectiveLimit <= 0) return [];
      const maxPerSub = Math.max(
        1,
        Math.trunc(options?.maxPerSubscription ?? effectiveLimit),
      );
      const excludeIds = (options?.excludeSubscriptionIds ?? [])
        .filter((id) => isUuid(id))
        .map((id) => canonicalId(id));
      return db.transaction(async (tx) => {
        const now = new Date();
        const leaseUntil = new Date(now.getTime() + leaseMs);
        const subRn =
          sql<number>`row_number() over (partition by ${webhookNotificationsTable.webhookSubscriptionId} order by ${webhookNotificationsTable.nextDeliveryAttemptAt} asc, ${webhookNotificationsTable.createdAt} asc, ${webhookNotificationsTable.id} asc)`.as(
            "sub_rn",
          );
        const rankedDue = tx
          .select({
            id: webhookNotificationsTable.id,
            nextDeliveryAttemptAt:
              webhookNotificationsTable.nextDeliveryAttemptAt,
            createdAt: webhookNotificationsTable.createdAt,
            subRn,
          })
          .from(webhookNotificationsTable)
          .where(
            and(
              isNotNull(webhookNotificationsTable.nextDeliveryAttemptAt),
              lte(webhookNotificationsTable.nextDeliveryAttemptAt, now),
              isNull(webhookNotificationsTable.deliveredAt),
              isNull(webhookNotificationsTable.deliveryAttemptAbortedAt),
              inArray(
                webhookNotificationsTable.webhookSubscriptionId,
                tx
                  .select({ id: webhookSubscriptionsTable.id })
                  .from(webhookSubscriptionsTable),
              ),
              excludeIds.length > 0
                ? notInArray(
                    webhookNotificationsTable.webhookSubscriptionId,
                    excludeIds,
                  )
                : undefined,
            ),
          )
          .as("ranked_due");

        const candidateRows = await tx
          .select({ id: rankedDue.id })
          .from(rankedDue)
          .where(sql`${rankedDue.subRn} <= ${maxPerSub}`)
          .orderBy(
            asc(rankedDue.subRn),
            asc(rankedDue.nextDeliveryAttemptAt),
            asc(rankedDue.createdAt),
            asc(rankedDue.id),
          )
          .limit(effectiveLimit);
        if (candidateRows.length === 0) return [];
        const candidateIds = candidateRows.map((r) => r.id);

        const dueIds = await tx
          .select({ id: webhookNotificationsTable.id })
          .from(webhookNotificationsTable)
          .where(
            and(
              inArray(webhookNotificationsTable.id, candidateIds),
              isNotNull(webhookNotificationsTable.nextDeliveryAttemptAt),
              lte(webhookNotificationsTable.nextDeliveryAttemptAt, now),
              isNull(webhookNotificationsTable.deliveredAt),
              isNull(webhookNotificationsTable.deliveryAttemptAbortedAt),
            ),
          )
          .for("update", { skipLocked: true });
        if (dueIds.length === 0) return [];
        const ids = dueIds.map((r) => r.id);
        const claimed = await tx
          .update(webhookNotificationsTable)
          .set({
            nextDeliveryAttemptAt: leaseUntil,
            updatedAt: now,
          })
          .where(
            and(
              inArray(webhookNotificationsTable.id, ids),
              isNull(webhookNotificationsTable.deliveredAt),
              isNull(webhookNotificationsTable.deliveryAttemptAbortedAt),
            ),
          )
          .returning();
        const order = new Map(candidateIds.map((id, idx) => [id, idx]));
        claimed.sort((a, b) => (order.get(a.id) ?? 0) - (order.get(b.id) ?? 0));
        return claimed as WebhookNotification[];
      });
    },

    async updateNotification(
      id: string,
      input: WebhookNotificationUpdate,
    ): Promise<void> {
      const patch: Record<string, unknown> = { updatedAt: new Date() };
      for (const [k, v] of Object.entries(input)) {
        if (v !== undefined) patch[k] = v;
      }
      await db
        .update(webhookNotificationsTable)
        .set(patch)
        .where(
          and(
            eq(webhookNotificationsTable.id, id),
            isNull(webhookNotificationsTable.deliveredAt),
            isNull(webhookNotificationsTable.deliveryAttemptAbortedAt),
          ),
        );
    },
  };
  drizzleWebhookInstances.set(store, db);
  return store;
}

/**
 * Convenience: build all three stores from a single Drizzle client.
 */
export function createStores(db: DrizzleDb): Stores {
  db = ensureSafeDrizzleDb(db);
  return {
    devices: createDeviceStore(db),
    sms: createSmsStore(db),
    webhooks: createWebhookStore(db),
  };
}
