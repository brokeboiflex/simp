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
  lte,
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
  SmsBatchUpdate,
  SmsStore,
  SmsUpdate,
  StatsTotals,
  StoredMedia,
  Stores,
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
import {
  devices as devicesTable,
  sms as smsTable,
  smsBatches as smsBatchesTable,
  smsMedia as smsMediaTable,
  webhookNotifications as webhookNotificationsTable,
  webhookSubscriptions as webhookSubscriptionsTable,
} from "./schema.js";

// --- DeviceStore ---

export function createDeviceStore(db: DrizzleDb): DeviceStore {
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

export function createSmsStore(db: DrizzleDb): SmsStore {
  return {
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

    async listByDevice(
      deviceId: string,
      opts: ListSmsOptions = {},
    ): Promise<Paginated<Sms>> {
      const page = Math.max(1, opts.page ?? 1);
      const limit = Math.min(100, Math.max(1, opts.limit ?? 50));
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
        .orderBy(desc(smsTable.createdAt))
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
        .orderBy(desc(smsTable.createdAt))) as Sms[];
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
  return {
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
      const limit = Math.min(100, Math.max(1, opts.limit ?? 50));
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
        .orderBy(desc(webhookNotificationsTable.createdAt))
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
            sql`${webhookNotificationsTable.deliveredAt} IS NULL`,
            sql`${webhookNotificationsTable.deliveryAttemptAbortedAt} IS NULL`,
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
        .where(eq(webhookNotificationsTable.id, id));
    },
  };
}

/**
 * Convenience: build all three stores from a single Drizzle client.
 */
export function createStores(db: DrizzleDb): Stores {
  return {
    devices: createDeviceStore(db),
    sms: createSmsStore(db),
    webhooks: createWebhookStore(db),
  };
}
