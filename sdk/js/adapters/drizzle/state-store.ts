import { eq, sql } from "drizzle-orm";
import type { WebhookSubscription } from "../../src/domain.js";
import type { StateStore } from "../../src/core/control.js";
import { hasActiveSmsDispatch } from "../../src/sms.js";
import { canonicalId, isUuid } from "../../src/utils.js";
import {
  simpState as state,
  webhookNotifications as webhookNotificationsTable,
  webhookSubscriptions as webhookSubscriptionsTable,
} from "./schema.js";
import { getWebhookStoreDb, type DrizzleDb } from "./stores.js";
import { ensureSafeDrizzleDb } from "./safe-db.js";

const STATE_TX_TIMEOUT_MS = 25_000;

function withStateTxTimeout<T>(promise: Promise<T>): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | undefined;
  return Promise.race([
    promise,
    new Promise<never>((_, reject) => {
      timer = setTimeout(() => {
        reject(new Error("StateStore transaction timed out"));
      }, STATE_TX_TIMEOUT_MS);
      (timer as { unref?: () => void }).unref?.();
    }),
  ]).finally(() => {
    if (timer !== undefined) clearTimeout(timer);
  });
}

function extractDeviceLockUuid(key: string): string | null {
  if (!key.startsWith("device:")) return null;
  const suffix = key.slice("device:".length);
  return isUuid(suffix) ? canonicalId(suffix) : null;
}

export function createStateStore(db: DrizzleDb): StateStore {
  db = ensureSafeDrizzleDb(db);
  return {
    transact: (key, mutate) => withStateTxTimeout(db.transaction(async tx => {
      const devId = extractDeviceLockUuid(key);
      if (devId && hasActiveSmsDispatch(devId)) {
        await tx.execute(
          sql`SELECT pg_advisory_xact_lock_shared(hashtext('simp_sms_dispatch'), hashtext(${devId}))`,
        );
      }
      await tx.insert(state).values({ id: key, data: {} }).onConflictDoNothing();
      const [row] = await tx.select().from(state).where(eq(state.id, key)).for("update");
      const data = row.data as Record<string, any>;
      const result = mutate(data);
      await tx.update(state).set({ data }).where(eq(state.id, key));
      return result;
    })),
    transactWithDeviceEventWebhook: (key, webhooks, mutate) =>
      withStateTxTimeout(db.transaction(async tx => {
        const devId = extractDeviceLockUuid(key);
        if (devId && hasActiveSmsDispatch(devId)) {
          await tx.execute(
            sql`SELECT pg_advisory_xact_lock_shared(hashtext('simp_sms_dispatch'), hashtext(${devId}))`,
          );
        }
        await tx.insert(state).values({ id: key, data: {} }).onConflictDoNothing();
        const [row] = await tx.select().from(state).where(eq(state.id, key)).for("update");
        const data = row.data as Record<string, any>;
        const out = mutate(data);
        if (out.webhookEvent && webhooks && getWebhookStoreDb(webhooks) === db) {
          const { deviceId, event: ev, markEnqueued } = out.webhookEvent;
          await tx.execute(sql.raw("SAVEPOINT simp_evt_wh"));
          try {
            const activeSubs = (await tx
              .select()
              .from(webhookSubscriptionsTable)
              .where(
                eq(webhookSubscriptionsTable.isActive, true),
              )) as WebhookSubscription[];
            const matchingSubs = activeSubs.filter(s =>
              s.events.includes(ev.type),
            );
            if (matchingSubs.length > 0) {
              const nowIso = new Date().toISOString();
              const payloadJson = JSON.stringify({
                event: ev.type,
                deviceId: canonicalId(deviceId),
                eventId: ev.id,
                sequence: ev.sequence,
                data: ev.data,
                createdAt: ev.createdAt,
              });
              for (const sub of matchingSubs) {
                await tx.execute(sql`
                  INSERT INTO ${webhookNotificationsTable} (
                    webhook_subscription_id,
                    event,
                    payload,
                    sms_id,
                    next_delivery_attempt_at,
                    delivery_attempt_count,
                    created_at,
                    updated_at
                  )
                  SELECT
                    ${sub.id}::uuid,
                    ${ev.type},
                    ${payloadJson}::jsonb,
                    NULL,
                    ${nowIso}::timestamptz,
                    0,
                    ${nowIso}::timestamptz,
                    ${nowIso}::timestamptz
                  WHERE NOT EXISTS (
                    SELECT 1
                    FROM ${webhookNotificationsTable} wn
                    WHERE wn.webhook_subscription_id = ${sub.id}::uuid
                      AND wn.event = ${ev.type}
                      AND wn.payload->>'eventId' = ${ev.id}
                  )
                `);
              }
            }
            await tx.execute(sql.raw("RELEASE SAVEPOINT simp_evt_wh"));
            markEnqueued();
          } catch (whErr) {
            // If ROLLBACK TO SAVEPOINT fails (dropped DB connection), let that error
            // abort the transaction so simp_state and webhook_notifications never diverge.
            // If ROLLBACK TO SAVEPOINT succeeds (live connection, e.g. SQL trigger/constraint
            // failure on webhook_notifications), keep simp_state committed with webhooksEnqueued=false.
            await tx.execute(sql.raw("ROLLBACK TO SAVEPOINT simp_evt_wh"));
            console.error(
              "SIMP atomic webhook fan-out failed:",
              whErr instanceof Error ? whErr.name : "unknown",
            );
          }
        }
        await tx.update(state).set({ data }).where(eq(state.id, key));
        return out.result;
      })),
    read: async (key, view) => {
      const [row] = await db.select({ data: state.data }).from(state).where(eq(state.id, key));
      return view(structuredClone((row?.data ?? {}) as Record<string, any>));
    },
  };
}
